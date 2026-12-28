package io.queryforge.backend.agent.analysis.service;

import io.queryforge.backend.admin.console.runtime.service.AdminRuntimeOptionsService;
import io.queryforge.backend.admin.corpus.document.dto.CorpusDocumentDtos;
import io.queryforge.backend.admin.corpus.document.service.CorpusDocumentService;
import io.queryforge.backend.admin.domain.identity.dto.DomainIdentityDtos.DomainSummary;
import io.queryforge.backend.admin.domain.identity.service.DomainIdentityService;
import io.queryforge.backend.agent.analysis.exception.AnalysisException;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos.RetrievalRuntime;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.candidate.service.DomainScopedRetrievalService;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import io.queryforge.backend.rag.runtime.configuration.repository.ChatRuntimeConfigRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DocumentLookupServiceTest {

    private static final UUID DOMAIN = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    private final ChatRuntimeConfigRepository configs = mock(ChatRuntimeConfigRepository.class);
    private final DomainScopedRetrievalService retrieval = mock(DomainScopedRetrievalService.class);
    private final CorpusDocumentService documents = mock(CorpusDocumentService.class);
    private final DomainIdentityService domains = mock(DomainIdentityService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final DocumentLookupService service = new DocumentLookupService(
            configs, mock(AdminRuntimeOptionsService.class), retrieval, documents, domains, transactions);
    private final RetrievalRuntime runtime = new RetrievalRuntime("db_ann", "model", "hybrid", 50, 0.6, 0.32, 0.08);

    @BeforeEach
    void configureDomain() {
        var config = mock(ChatConfigDtos.ChatRuntimeConfigResponse.class);
        when(configs.findConfig(eq(DOMAIN), any())).thenReturn(Optional.of(config));
        when(retrieval.retrievalRuntime(config)).thenReturn(runtime);
        when(retrieval.embeddingLiteral("필터 순서", runtime)).thenReturn("[1]");
    }

    @Test
    void listsActiveDomainsAndSaysWhenMoreExist() {
        when(domains.listDomains()).thenReturn(List.of(domain("a", "active"), domain("b", "archived"), domain("c", "active")));

        var page = service.listDomains(1);

        assertThat(page.items()).extracting("domainKey").containsExactly("a");
        assertThat(page.totalCount()).isEqualTo(2);
        assertThat(page.truncated()).isTrue();
        assertThat(service.listDomains(20).truncated()).isFalse();
    }

    private DomainSummary domain(String key, String status) {
        return new DomainSummary(DOMAIN, key, key, null, "ko", "en", status, null, 1, 2, 3, 0, 0, 0, null, null);
    }

    @Test
    void searchesTheOriginalQueryAndShortensText() {
        when(retrieval.retrieveChunks("필터 순서", "[1]", 3, DOMAIN, runtime))
                .thenReturn(List.of(new RetrievalDoc("doc-1", "chk-1", "a".repeat(500), 0.7)));

        var result = service.search(DOMAIN, " 필터 순서 ", 3);

        InOrder order = inOrder(transactions, retrieval);
        order.verify(transactions).commit(any());
        order.verify(retrieval).embeddingLiteral("필터 순서", runtime);
        order.verify(transactions).getTransaction(argThat(TransactionDefinition::isReadOnly));
        order.verify(retrieval).retrieveChunks("필터 순서", "[1]", 3, DOMAIN, runtime);
        assertThat(result.retriever()).isEqualTo("db-ann:hybrid:model");
        assertThat(result.reranked()).isFalse();
        assertThat(result.hits().items().getFirst().chunkId()).isEqualTo("chk-1");
        assertThat(result.hits().items().getFirst().content()).hasSize(300);
    }

    @Test
    void hidesTheCauseWhenTheQueryCannotBeEmbedded() {
        when(retrieval.embeddingLiteral("필터 순서", runtime))
                .thenThrow(new IllegalStateException("Traceback C:\\repo\\pipeline"));

        assertThatThrownBy(() -> service.search(DOMAIN, "필터 순서", 3))
                .isInstanceOfSatisfying(AnalysisException.class,
                        exception -> assertThat(exception.code()).isEqualTo(AnalysisException.Code.UNAVAILABLE))
                .hasMessageNotContaining("Traceback");
    }

    @Test
    void distinguishesMissingDataFromInvalidArguments() {
        when(documents.getChunk("chk-x")).thenThrow(new EmptyResultDataAccessException(1));

        assertCode(AnalysisException.Code.NOT_FOUND, () -> service.getChunk("chk-x"));
        assertCode(AnalysisException.Code.NOT_FOUND, () -> service.search(UUID.randomUUID(), "필터 순서", 3));
        assertCode(AnalysisException.Code.INVALID_ARGUMENT, () -> service.search(DOMAIN, " ", 3));
        assertCode(AnalysisException.Code.INVALID_ARGUMENT, () -> service.search(DOMAIN, "a".repeat(1_001), 3));
    }

    @Test
    void limitsChunkContent() {
        when(documents.getChunk("chk-1")).thenReturn(new CorpusDocumentDtos.ChunkDetail(
                "chk-1", "doc-1", null, 1, 1, "Security > Filters", "b".repeat(5_000), 5_000, 900, 0,
                "chk-0", "chk-2", false, false, false, "spring", "7", "sum", null, null, null, null));

        var chunk = service.getChunk("chk-1");

        assertThat(chunk.content()).hasSize(4_000);
        assertThat(chunk.contentTruncated()).isTrue();
        assertThat(chunk.previousChunkId()).isEqualTo("chk-0");
        assertThat(chunk.sectionPath()).isEqualTo("Security > Filters");
    }

    private void assertCode(AnalysisException.Code code, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(AnalysisException.class,
                exception -> assertThat(exception.code()).isEqualTo(code));
    }
}
