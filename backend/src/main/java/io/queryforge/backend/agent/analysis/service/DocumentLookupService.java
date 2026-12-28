package io.queryforge.backend.agent.analysis.service;

import io.queryforge.backend.admin.console.runtime.service.AdminRuntimeOptionsService;
import io.queryforge.backend.admin.corpus.document.dto.CorpusDocumentDtos;
import io.queryforge.backend.admin.corpus.document.service.CorpusDocumentService;
import io.queryforge.backend.admin.domain.identity.service.DomainIdentityService;
import io.queryforge.backend.agent.analysis.dto.DocumentLookupDtos.ChunkContent;
import io.queryforge.backend.agent.analysis.dto.DocumentLookupDtos.DocumentHit;
import io.queryforge.backend.agent.analysis.dto.DocumentLookupDtos.DocumentSearchResult;
import io.queryforge.backend.agent.analysis.dto.DocumentLookupDtos.DomainEntry;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.Page;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos.RetrievalRuntime;
import io.queryforge.backend.rag.retrieval.candidate.service.DomainScopedRetrievalService;
import io.queryforge.backend.rag.runtime.configuration.repository.ChatRuntimeConfigRepository;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.INVALID_ARGUMENT;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.NOT_FOUND;
import static io.queryforge.backend.agent.analysis.exception.AnalysisException.Code.UNAVAILABLE;

/** Searches the corpus with the original query only. Rewriting, routing and reranking are not involved. */
@Service
public class DocumentLookupService {

    private static final int MAX_QUERY_CHARS = 1_000;
    private static final int PREVIEW_CHARS = 300;
    private static final int CONTENT_CHARS = 4_000;

    private final ChatRuntimeConfigRepository configRepository;

    private final AdminRuntimeOptionsService runtimeOptionsService;

    private final DomainScopedRetrievalService retrievalService;

    private final CorpusDocumentService documentService;

    private final DomainIdentityService domainService;

    private final TransactionTemplate readOnly;

    public DocumentLookupService(
            ChatRuntimeConfigRepository configRepository,
            AdminRuntimeOptionsService runtimeOptionsService,
            DomainScopedRetrievalService retrievalService,
            CorpusDocumentService documentService,
            DomainIdentityService domainService,
            PlatformTransactionManager transactionManager
    ) {
        this.domainService = domainService;
        this.configRepository = configRepository;
        this.runtimeOptionsService = runtimeOptionsService;
        this.retrievalService = retrievalService;
        this.documentService = documentService;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    public Page<DomainEntry> listDomains(int limit) {
        List<DomainEntry> active = readOnly.execute(status -> domainService.listDomains()).stream()
                .filter(domain -> "active".equals(domain.status()))
                .map(domain -> new DomainEntry(
                        domain.domainId(), domain.domainKey(), domain.displayName(), domain.sourceLanguage(),
                        domain.activeDocumentCount(), domain.activeChunkCount()))
                .toList();
        List<DomainEntry> items = active.stream().limit(limit).toList();
        return new Page<>(items, active.size(), items.size() < active.size());
    }

    public DocumentSearchResult search(UUID domainId, String query, int topK) {
        if (query == null || query.isBlank() || query.length() > MAX_QUERY_CHARS) {
            throw new AnalysisException(INVALID_ARGUMENT, "query는 1자 이상 " + MAX_QUERY_CHARS + "자 이하여야 합니다.");
        }
        String text = query.trim();
        var config = readOnly.execute(status -> configRepository.findConfig(domainId,
                        () -> runtimeOptionsService.defaultRagExecutionSettings(runtimeOptionsService.loadRuntimeCatalog())))
                .orElseThrow(() -> new AnalysisException(NOT_FOUND, "활성 도메인을 찾을 수 없습니다: " + domainId));
        RetrievalRuntime runtime = retrievalService.retrievalRuntime(config);
        // Embedding a new query can take more than 30 seconds, so no database connection is held meanwhile.
        String embedding = embedding(text, runtime);
        List<DocumentHit> hits = readOnly
                .execute(status -> retrievalService.retrieveChunks(text, embedding, topK, domainId, runtime)).stream()
                .map(doc -> new DocumentHit(
                        doc.chunkId(), doc.documentId(), doc.score(), shorten(doc.chunkText(), PREVIEW_CHARS)))
                .toList();
        return new DocumentSearchResult(
                domainId, text, topK, runtime.retrieverName(), false, new Page<>(hits, hits.size(), false));
    }

    public ChunkContent getChunk(String chunkId) {
        if (chunkId == null || chunkId.isBlank()) {
            throw new AnalysisException(INVALID_ARGUMENT, "chunkId가 필요합니다.");
        }
        CorpusDocumentDtos.ChunkDetail chunk;
        try {
            chunk = readOnly.execute(status -> documentService.getChunk(chunkId.trim()));
        } catch (EmptyResultDataAccessException exception) {
            throw new AnalysisException(NOT_FOUND, "청크를 찾을 수 없습니다: " + shorten(chunkId.trim(), 100));
        }
        return new ChunkContent(
                chunk.chunkId(), chunk.documentId(), chunk.productName(), chunk.versionLabel(), chunk.sectionPathText(),
                chunk.previousChunkId(), chunk.nextChunkId(),
                chunk.chunkText().length() > CONTENT_CHARS, shorten(chunk.chunkText(), CONTENT_CHARS)
        );
    }

    private String embedding(String query, RetrievalRuntime runtime) {
        try {
            return retrievalService.embeddingLiteral(query, runtime);
        } catch (IllegalStateException exception) {
            throw new AnalysisException(UNAVAILABLE, "질의 임베딩을 만들지 못해 검색할 수 없습니다.", exception);
        }
    }

    private String shorten(String value, int maximum) {
        return value == null || value.length() <= maximum ? value : value.substring(0, maximum);
    }
}
