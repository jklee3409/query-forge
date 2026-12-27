package io.queryforge.backend.rag.retrieval.execution.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.embedding.service.DenseEmbeddingService;
import io.queryforge.backend.rag.embedding.service.HashEmbeddingService;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.candidate.repository.ChunkRetrievalRepository;
import io.queryforge.backend.rag.retrieval.candidate.service.DomainScopedRetrievalService;
import io.queryforge.backend.rag.retrieval.execution.dto.RetrievalExecutionDtos;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.memory.repository.RagMemoryRepository;
import io.queryforge.backend.rag.retrieval.rerank.service.CohereRerankService;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos;
import io.queryforge.backend.rag.retrieval.rewrite.service.RewriteCandidateService;
import io.queryforge.backend.rag.trace.write.repository.RagTraceRepository;
import io.queryforge.backend.rag.trace.write.service.RagTracePersistenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagRetrievalExecutionServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UUID domainId = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    private ChunkRetrievalRepository chunkRepository;
    @Mock
    private RagMemoryRepository memoryRepository;
    @Mock
    private HashEmbeddingService embeddingService;
    @Mock
    private DenseEmbeddingService denseEmbeddingService;
    @Mock
    private CohereRerankService cohereRerankService;
    @Mock
    private RewriteCandidateService rewriteCandidateService;

    private RagRetrievalExecutionService service;

    @BeforeEach
    void setUp() {
        DomainScopedRetrievalService domainScopedRetrievalService = new DomainScopedRetrievalService(
                chunkRepository,
                memoryRepository,
                embeddingService,
                denseEmbeddingService
        );
        service = new RagRetrievalExecutionService(
                domainScopedRetrievalService,
                cohereRerankService,
                rewriteCandidateService,
                objectMapper
        );
    }

    @Test
    void rawOnlyExecutionRetrievesWithinDomainAndKeepsOriginalQuery() {
        String query = "FilterChainProxy order";
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        List<RetrievalDoc> localDocs = List.of(new RetrievalDoc(
                "doc-1",
                "chunk-1",
                "Spring Security FilterChainProxy documentation",
                0.8d
        ));
        List<RetrievalDoc> rerankedDocs = List.of(new RetrievalDoc(
                "doc-1",
                "chunk-1",
                "Spring Security FilterChainProxy documentation",
                0.9d
        ));
        when(chunkRepository.findTopChunksByEmbedding("embedding", 20, domainId)).thenReturn(localDocs);
        when(cohereRerankService.rerankWithModel(query, localDocs, 3)).thenReturn(new CohereRerankService.RerankResult(
                rerankedDocs, "local-rerank-fallback"));

        RetrievalExecutionDtos.RawOnlyExecutionResult result = service.executeRawOnly(
                new RetrievalExecutionDtos.RawRetrievalRequest(
                        query,
                        "embedding",
                        3,
                        3,
                        domainId,
                        runtime
                )
        );

        assertThat(result.originalQuery()).isEqualTo(query);
        assertThat(result.finalQuery()).isEqualTo(query);
        assertThat(result.localRetrievedDocs()).extracting(RetrievalDoc::chunkId)
                .containsExactly("chunk-1");
        assertThat(result.rerankedDocs()).isEqualTo(rerankedDocs);
        assertThat(result.rawRetrievalConfidence()).isGreaterThan(0.0d);
        assertThat(result.retrieverName()).isEqualTo("local:dense_only:hash-embedding-v1");
        assertThat(result.retrievalMetadata().path("retriever_mode").asText()).isEqualTo("dense_only");
        assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0L);
        assertThat(result.rawRetrieval().query()).isEqualTo(query);
        assertThat(result.rawRetrieval().rerankerModel()).isEqualTo("local-rerank-fallback");
        assertThat(result.rawRetrieval().rerankedChunkIds()).containsExactly("chunk-1");

        verify(chunkRepository).findTopChunksByEmbedding("embedding", 20, domainId);
        verify(memoryRepository, never()).findMemoryTopN(anyString(), anyInt(), anyString(), any(), anyList(), anyList(), anyList());
        verifyNoRepositoryWrites();
    }

    @Test
    void originalQueryRetrievalUsesMemorySimilarityInConfidence() {
        String query = "FilterChainProxy order";
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        List<RetrievalDoc> docs = List.of(new RetrievalDoc("doc-1", "chunk-1", "Spring Security", 0.75d));
        when(chunkRepository.findTopChunksByEmbedding("embedding", 20, domainId)).thenReturn(docs);
        when(cohereRerankService.rerankWithModel(query, docs, 3)).thenReturn(new CohereRerankService.RerankResult(
                docs, "local-rerank-fallback"));
        var request = new RetrievalExecutionDtos.RawRetrievalRequest(query, "embedding", 3, 3, domainId, runtime);

        double rawOnlyConfidence = service.executeRawOnly(request).rawRetrievalConfidence();
        RetrievalExecutionDtos.RetrievalMaterial retrieval = service.executeRawRetrieval(request, 0.8d);

        assertThat(retrieval.rerankedDocs()).isEqualTo(docs);
        assertThat(retrieval.confidence()).isCloseTo(rawOnlyConfidence + 0.04d, offset(0.000001d));
    }

    @Test
    void memoryQueryRetrievalUsesItsOwnEmbeddingAndOriginalRerankCount() {
        MemoryCandidate memory = memory();
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(10);
        List<RetrievalDoc> docs = List.of(new RetrievalDoc("doc-1", "chunk-1", "Spring Security", 0.75d));
        when(embeddingService.embed(memory.queryText())).thenReturn(List.of(1.0d, 0.0d));
        when(embeddingService.toHalfvecLiteral(List.of(1.0d, 0.0d))).thenReturn("memory-embedding");
        when(chunkRepository.findTopChunksByEmbedding("memory-embedding", 20, domainId)).thenReturn(docs);
        when(cohereRerankService.rerankWithModel(memory.queryText(), docs, 0)).thenReturn(new CohereRerankService.RerankResult(
                docs, "local-rerank-fallback"));

        RetrievalExecutionDtos.RetrievalMaterial retrieval = service.executeMemoryRetrieval(memory, 0, domainId, runtime);

        assertThat(retrieval.query()).isEqualTo(memory.queryText());
        assertThat(retrieval.rerankedDocs()).isEqualTo(docs);
    }

    @Test
    void emptyRawOnlyExecutionReturnsEmptyDocsAndZeroConfidence() {
        String query = "FilterChainProxy order";
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        when(chunkRepository.findTopChunksByEmbedding("embedding", 20, domainId)).thenReturn(List.of());
        when(cohereRerankService.rerankWithModel(query, List.of(), 3)).thenReturn(new CohereRerankService.RerankResult(
                List.of(), "local-rerank-fallback"));

        RetrievalExecutionDtos.RawOnlyExecutionResult result = service.executeRawOnly(
                new RetrievalExecutionDtos.RawRetrievalRequest(
                        query,
                        "embedding",
                        3,
                        3,
                        domainId,
                        runtime
                )
        );

        assertThat(result.originalQuery()).isEqualTo(query);
        assertThat(result.finalQuery()).isEqualTo(query);
        assertThat(result.localRetrievedDocs()).isEmpty();
        assertThat(result.rerankedDocs()).isEmpty();
        assertThat(result.rawRetrievalConfidence()).isZero();
        assertThat(result.rawRetrieval().rerankedChunkIds()).isEmpty();
        verify(chunkRepository).findTopChunksByEmbedding("embedding", 20, domainId);
        verifyNoRepositoryWrites();
    }

    @Test
    void selectiveRewriteExecutionBuildsCandidatesAndRetrievesWithinDomain() {
        String query = "spring filter order";
        String rewrittenQuery = "FilterChainProxy SecurityFilterChain order";
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        List<MemoryCandidate> memories = List.of(memory());
        List<RetrievalDoc> localDocs = List.of(new RetrievalDoc(
                "doc-1",
                "chunk-1",
                "Spring Security FilterChainProxy documentation",
                0.8d
        ));
        List<RetrievalDoc> rerankedDocs = List.of(new RetrievalDoc(
                "doc-1",
                "chunk-1",
                "Spring Security FilterChainProxy documentation",
                0.92d
        ));
        when(rewriteCandidateService.buildCandidates(
                eq(query),
                any(),
                eq(memories),
                eq(2),
                eq("compact_anchor"),
                eq(false),
                any(),
                isNull()
        )).thenReturn(List.of(new RewriteDtos.CandidateTemplate("candidate-1", rewrittenQuery)));
        when(embeddingService.embed(rewrittenQuery)).thenReturn(List.of(1.0d, 0.0d));
        when(embeddingService.toHalfvecLiteral(List.of(1.0d, 0.0d))).thenReturn("embedding");
        when(chunkRepository.findTopChunksByEmbedding("embedding", 20, domainId)).thenReturn(localDocs);
        when(cohereRerankService.rerankWithModel(rewrittenQuery, localDocs, 3)).thenReturn(new CohereRerankService.RerankResult(
                rerankedDocs, "local-rerank-fallback"));

        RetrievalExecutionDtos.RewriteExecutionResult result = service.executeRewrite(
                new RetrievalExecutionDtos.RewriteExecutionRequest(
                        query,
                        objectMapper.createObjectNode(),
                        memories,
                        2,
                        "compact_anchor",
                        objectMapper.createObjectNode(),
                        3,
                        3,
                        domainId,
                        runtime,
                        0.72d,
                        false
                )
        );

        assertThat(result.executionKind()).isEqualTo(RetrievalExecutionDtos.NonAgenticExecutionKind.SELECTIVE_REWRITE);
        assertThat(result.anchorInjectionApplied()).isFalse();
        assertThat(result.candidates()).hasSize(1);
        RetrievalExecutionDtos.ExecutedRewriteCandidate candidate = result.candidates().getFirst();
        assertThat(candidate.index()).isEqualTo(1);
        assertThat(candidate.label()).isEqualTo("candidate-1");
        assertThat(candidate.query()).isEqualTo(rewrittenQuery);
        assertThat(candidate.metadata().path("candidate_index").asInt()).isEqualTo(1);
        assertThat(candidate.metadata().path("label").asText()).isEqualTo("candidate-1");
        assertThat(candidate.localRetrievedDocs()).isEqualTo(localDocs);
        assertThat(candidate.rerankedDocs()).isEqualTo(rerankedDocs);
        assertThat(candidate.rerankedChunkIds()).containsExactly("chunk-1");
        assertThat(candidate.confidence()).isGreaterThan(0.0d);
        assertThat(candidate.retrieverName()).isEqualTo("local:dense_only:hash-embedding-v1");
        assertThat(candidate.rerankerModel()).isEqualTo("local-rerank-fallback");
        assertThat(candidate.retrievalMetadata().path("retriever_mode").asText()).isEqualTo("dense_only");
        assertThat(candidate.latencyMs()).isGreaterThanOrEqualTo(0L);
        assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0L);

        verify(rewriteCandidateService).buildCandidates(
                eq(query),
                any(),
                eq(memories),
                eq(2),
                eq("compact_anchor"),
                eq(false),
                any(),
                isNull()
        );
        verify(chunkRepository).findTopChunksByEmbedding("embedding", 20, domainId);
        verifyNoRepositoryWrites();
    }

    @Test
    void anchorAwareRewriteExecutionBuildsCandidatesWithAnchorInjectionAndRetrievesWithinDomain() {
        String query = "FilterChainProxy SecurityFilterChain order";
        String rewrittenQuery = "FilterChainProxy SecurityFilterChain order in Spring Security";
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        List<MemoryCandidate> memories = List.of(memory());
        List<RetrievalDoc> localDocs = List.of(new RetrievalDoc(
                "doc-1",
                "chunk-1",
                "Spring Security FilterChainProxy documentation",
                0.8d
        ));
        List<RetrievalDoc> rerankedDocs = List.of(new RetrievalDoc(
                "doc-1",
                "chunk-1",
                "Spring Security FilterChainProxy documentation",
                0.94d
        ));
        when(rewriteCandidateService.buildCandidates(
                eq(query),
                any(),
                eq(memories),
                eq(2),
                eq("compact_anchor"),
                eq(true),
                any(),
                isNull()
        )).thenReturn(List.of(new RewriteDtos.CandidateTemplate("anchor-aware", rewrittenQuery)));
        when(embeddingService.embed(rewrittenQuery)).thenReturn(List.of(1.0d, 0.0d));
        when(embeddingService.toHalfvecLiteral(List.of(1.0d, 0.0d))).thenReturn("embedding");
        when(chunkRepository.findTopChunksByEmbedding("embedding", 20, domainId)).thenReturn(localDocs);
        when(cohereRerankService.rerankWithModel(rewrittenQuery, localDocs, 3)).thenReturn(new CohereRerankService.RerankResult(
                rerankedDocs, "local-rerank-fallback"));

        RetrievalExecutionDtos.RewriteExecutionResult result = service.executeRewrite(
                new RetrievalExecutionDtos.RewriteExecutionRequest(
                        query,
                        objectMapper.createObjectNode(),
                        memories,
                        2,
                        "compact_anchor",
                        objectMapper.createObjectNode(),
                        3,
                        3,
                        domainId,
                        runtime,
                        0.72d,
                        true
                )
        );

        assertThat(result.executionKind()).isEqualTo(RetrievalExecutionDtos.NonAgenticExecutionKind.ANCHOR_AWARE_REWRITE);
        assertThat(result.anchorInjectionApplied()).isTrue();
        assertThat(result.candidates()).hasSize(1);
        RetrievalExecutionDtos.ExecutedRewriteCandidate candidate = result.candidates().getFirst();
        assertThat(candidate.index()).isEqualTo(1);
        assertThat(candidate.label()).isEqualTo("anchor-aware");
        assertThat(candidate.query()).isEqualTo(rewrittenQuery);
        assertThat(candidate.metadata().path("candidate_index").asInt()).isEqualTo(1);
        assertThat(candidate.metadata().path("label").asText()).isEqualTo("anchor-aware");
        assertThat(candidate.localRetrievedDocs()).isEqualTo(localDocs);
        assertThat(candidate.rerankedDocs()).isEqualTo(rerankedDocs);
        assertThat(candidate.rerankedChunkIds()).containsExactly("chunk-1");
        assertThat(candidate.confidence()).isGreaterThan(0.0d);
        assertThat(candidate.retrieverName()).isEqualTo("local:dense_only:hash-embedding-v1");
        assertThat(candidate.rerankerModel()).isEqualTo("local-rerank-fallback");
        assertThat(candidate.retrievalMetadata().path("retriever_mode").asText()).isEqualTo("dense_only");
        assertThat(candidate.latencyMs()).isGreaterThanOrEqualTo(0L);
        assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0L);

        verify(rewriteCandidateService).buildCandidates(
                eq(query),
                any(),
                eq(memories),
                eq(2),
                eq("compact_anchor"),
                eq(true),
                any(),
                isNull()
        );
        verify(chunkRepository).findTopChunksByEmbedding("embedding", 20, domainId);
        verifyNoRepositoryWrites();
    }

    @Test
    void anchorAwareRewriteExecutionReturnsEmptyCandidatesWithoutRetrieval() {
        String query = "FilterChainProxy SecurityFilterChain order";
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        List<MemoryCandidate> memories = List.of(memory());
        when(rewriteCandidateService.buildCandidates(
                eq(query),
                any(),
                eq(memories),
                eq(2),
                eq("compact_anchor"),
                eq(true),
                any(),
                isNull()
        )).thenReturn(List.of());

        RetrievalExecutionDtos.RewriteExecutionResult result = service.executeRewrite(
                new RetrievalExecutionDtos.RewriteExecutionRequest(
                        query,
                        objectMapper.createObjectNode(),
                        memories,
                        2,
                        "compact_anchor",
                        objectMapper.createObjectNode(),
                        3,
                        3,
                        domainId,
                        runtime,
                        0.72d,
                        true
                )
        );

        assertThat(result.anchorInjectionApplied()).isTrue();
        assertThat(result.candidates()).isEmpty();
        verify(chunkRepository, never()).findTopChunksByEmbedding(anyString(), anyInt(), any());
        verifyNoRepositoryWrites();
    }

    @Test
    void selectiveRewriteExecutionReturnsEmptyCandidatesWithoutRetrieval() {
        String query = "spring filter order";
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        List<MemoryCandidate> memories = List.of(memory());
        when(rewriteCandidateService.buildCandidates(
                eq(query),
                any(),
                eq(memories),
                eq(2),
                eq("compact_anchor"),
                eq(false),
                any(),
                isNull()
        )).thenReturn(List.of());

        RetrievalExecutionDtos.RewriteExecutionResult result = service.executeRewrite(
                new RetrievalExecutionDtos.RewriteExecutionRequest(
                        query,
                        objectMapper.createObjectNode(),
                        memories,
                        2,
                        "compact_anchor",
                        objectMapper.createObjectNode(),
                        3,
                        3,
                        domainId,
                        runtime,
                        0.72d,
                        false
                )
        );

        assertThat(result.candidates()).isEmpty();
        verify(chunkRepository, never()).findTopChunksByEmbedding(anyString(), anyInt(), any());
        verifyNoRepositoryWrites();
    }

    private RetrievalDtos.RetrievalRuntime localDenseRuntime(int candidatePoolK) {
        return new RetrievalDtos.RetrievalRuntime(
                "local",
                "intfloat/multilingual-e5-small",
                "dense_only",
                candidatePoolK,
                1.0d,
                0.0d,
                0.0d
        );
    }

    private MemoryCandidate memory() {
        return new MemoryCandidate(
                UUID.fromString("22222222-2222-2222-2222-222222222222"),
                "FilterChainProxy SecurityFilterChain order",
                "doc-1",
                objectMapper.createArrayNode().add("chunk-1"),
                objectMapper.createArrayNode().add("FilterChainProxy"),
                objectMapper.createObjectNode(),
                0.72d,
                "C",
                UUID.fromString("33333333-3333-3333-3333-333333333333"),
                domainId,
                "gated-query-1",
                "44444444-4444-4444-4444-444444444444",
                "55555555-5555-5555-5555-555555555555"
        );
    }

    private void verifyNoRepositoryWrites() {
        assertThat(java.util.stream.Stream.of(RagRetrievalExecutionService.class, DomainScopedRetrievalService.class)
                .flatMap(type -> java.util.Arrays.stream(type.getDeclaredFields()))
                .map(java.lang.reflect.Field::getType)
                .toList()).doesNotContain(RagTraceRepository.class, RagTracePersistenceService.class);
    }
}
