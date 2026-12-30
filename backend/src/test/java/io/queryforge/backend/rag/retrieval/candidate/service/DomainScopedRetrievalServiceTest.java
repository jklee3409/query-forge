package io.queryforge.backend.rag.retrieval.candidate.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.embedding.service.DenseEmbeddingService;
import io.queryforge.backend.rag.embedding.service.HashEmbeddingService;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.candidate.repository.ChunkRetrievalRepository;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.memory.repository.RagMemoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DomainScopedRetrievalServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UUID domainId = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private final UUID sourceGatingRunId = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private final UUID sourceGatingBatchId = UUID.fromString("33333333-3333-3333-3333-333333333333");

    @Mock
    private ChunkRetrievalRepository chunkRepository;
    @Mock
    private RagMemoryRepository memoryRepository;
    @Mock
    private HashEmbeddingService embeddingService;
    @Mock
    private DenseEmbeddingService denseEmbeddingService;

    private DomainScopedRetrievalService service;

    @BeforeEach
    void setUp() {
        service = new DomainScopedRetrievalService(chunkRepository, memoryRepository, embeddingService, denseEmbeddingService);
    }

    @Test
    void localChunkRetrievalPassesDomainAndUsesCandidatePool() {
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        List<RetrievalDoc> docs = List.of(new RetrievalDoc(
                "doc-1",
                "chunk-1",
                "Spring Security FilterChainProxy documentation",
                0.8d
        ));
        when(chunkRepository.findTopChunksByEmbedding("embedding", 20, domainId)).thenReturn(docs);

        List<RetrievalDoc> result = service.retrieveChunks(
                "FilterChainProxy order",
                "embedding",
                3,
                domainId,
                runtime
        );

        assertThat(result).extracting(RetrievalDoc::chunkId).containsExactly("chunk-1");
        assertThat(result.getFirst().score()).isEqualTo(0.8d);
        verify(chunkRepository).findTopChunksByEmbedding("embedding", 20, domainId);
        verify(chunkRepository, never()).findChunkTextPool(anyList(), anyInt(), any());
    }

    @Test
    void localMemoryRetrievalPreservesDomainSnapshotAndStrategyFilters() {
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(50);
        List<MemoryCandidate> memories = List.of(memory());
        when(memoryRepository.findMemoryTopN(
                eq("embedding"),
                eq(5),
                eq("full_gating"),
                eq(domainId),
                eq(List.of("C")),
                eq(List.of(sourceGatingRunId)),
                eq(List.of(sourceGatingBatchId))
        )).thenReturn(memories);

        List<MemoryCandidate> result = service.findMemoryCandidates(
                "FilterChainProxy order",
                "embedding",
                5,
                "full_gating",
                domainId,
                List.of("C"),
                List.of(sourceGatingRunId),
                List.of(sourceGatingBatchId),
                runtime
        );

        assertThat(result).isEqualTo(memories);
        verify(memoryRepository).findMemoryTopN(
                "embedding",
                5,
                "full_gating",
                domainId,
                List.of("C"),
                List.of(sourceGatingRunId),
                List.of(sourceGatingBatchId)
        );
        verify(memoryRepository, never()).findMemoryDensePool(anyString(), anyString(), anyInt(), anyString(), any(), anyList(), anyList(), anyList());
        verify(memoryRepository, never()).findMemoryTextPool(anyString(), anyString(), anyList(), anyInt(), anyString(), any(), anyList(), anyList(), anyList());
    }

    @Test
    void emptyChunkRetrievalReturnsEmptyList() {
        RetrievalDtos.RetrievalRuntime runtime = localDenseRuntime(20);
        when(chunkRepository.findTopChunksByEmbedding("embedding", 20, domainId)).thenReturn(List.of());

        List<RetrievalDoc> result = service.retrieveChunks(
                "FilterChainProxy order",
                "embedding",
                3,
                domainId,
                runtime
        );

        assertThat(result).isEmpty();
        verify(chunkRepository).findTopChunksByEmbedding("embedding", 20, domainId);
    }

    @Test
    void hybridOrderComesFromBothRankingsWhileTheScoreStaysTheFusedScore() {
        // "both" is only second in each search, yet 0.6/62 + 0.4/62 beats 0.6/61 and 0.4/61.
        rankings(
                List.of(doc("dense-first", 0.9d), doc("both", 0.5d)),
                List.of(doc("text-first", 0.1d), doc("both", 0.5d))
        );

        List<RetrievalDoc> result = service.retrieveChunks("pod", "embedding", 10, domainId, dbAnnRuntime("hybrid"));

        assertThat(result).extracting(RetrievalDoc::chunkId).containsExactly("both", "dense-first", "text-first");
        // The text has no query token, so only the dense part counts: 2 * 0.6 * (cosine + 1) / 2 - 1.
        assertThat(result).extracting(RetrievalDoc::score)
                .usingElementComparator((left, right) -> Math.abs(left - right) < 1e-9 ? 0 : Double.compare(left, right))
                .containsExactly(-0.1d, 0.14d, -0.34d);
    }

    @Test
    void chunkFoundByOneSearchKeepsItsPlaceByThatRankAlone() {
        rankings(
                List.of(doc("dense-1", 0.9d), doc("dense-2", 0.8d)),
                List.of(doc("text-1", 0.7d), doc("text-2", 0.6d))
        );

        List<RetrievalDoc> result = service.retrieveChunks("pod", "embedding", 3, domainId, dbAnnRuntime("hybrid"));

        assertThat(result).extracting(RetrievalDoc::chunkId).containsExactly("dense-1", "dense-2", "text-1");
    }

    @Test
    void equalRankScoresAreOrderedByChunkId() {
        RetrievalDtos.RetrievalRuntime evenWeights = new RetrievalDtos.RetrievalRuntime(
                "db_ann", "intfloat/multilingual-e5-small", "hybrid", 50, 0.5d, 0.5d, 0.0d);
        rankings(List.of(doc("chunk-b", 0.9d)), List.of(doc("chunk-a", 0.1d)));

        List<RetrievalDoc> result = service.retrieveChunks("pod", "embedding", 10, domainId, evenWeights);

        assertThat(result).extracting(RetrievalDoc::chunkId).containsExactly("chunk-a", "chunk-b");
    }

    @Test
    void singleSearchModesFollowTheirOwnRanking() {
        // Scores and chunk ids both run against the ranking on purpose: only the rank may decide.
        List<RetrievalDoc> ranking = List.of(doc("chunk-c", 0.1d), doc("chunk-b", 0.5d), doc("chunk-a", 0.9d));
        when(chunkRepository.findDbAnnChunkDensePool(anyString(), anyString(), anyInt(), any())).thenReturn(ranking);
        when(chunkRepository.findDbAnnChunkTextPool(anyString(), anyString(), anyList(), anyInt(), any())).thenReturn(ranking);

        for (String mode : List.of("dense_only", "bm25_only")) {
            assertThat(service.retrieveChunks("pod", "embedding", 10, domainId, dbAnnRuntime(mode)))
                    .extracting(RetrievalDoc::chunkId)
                    .containsExactly("chunk-c", "chunk-b", "chunk-a");
        }
        verify(chunkRepository).findDbAnnChunkDensePool(anyString(), anyString(), anyInt(), any());
        verify(chunkRepository).findDbAnnChunkTextPool(anyString(), anyString(), anyList(), anyInt(), any());
    }

    private void rankings(List<RetrievalDoc> dense, List<RetrievalDoc> text) {
        when(chunkRepository.findDbAnnChunkDensePool(anyString(), anyString(), anyInt(), any())).thenReturn(dense);
        when(chunkRepository.findDbAnnChunkTextPool(anyString(), anyString(), anyList(), anyInt(), any())).thenReturn(text);
    }

    private RetrievalDoc doc(String chunkId, double score) {
        return new RetrievalDoc("doc-1", chunkId, "unrelated text", score);
    }

    private RetrievalDtos.RetrievalRuntime dbAnnRuntime(String mode) {
        return switch (mode) {
            case "dense_only" -> new RetrievalDtos.RetrievalRuntime("db_ann", "intfloat/multilingual-e5-small", mode, 50, 1.0d, 0.0d, 0.0d);
            case "bm25_only" -> new RetrievalDtos.RetrievalRuntime("db_ann", "intfloat/multilingual-e5-small", mode, 50, 0.0d, 1.0d, 0.0d);
            default -> new RetrievalDtos.RetrievalRuntime("db_ann", "intfloat/multilingual-e5-small", mode, 50, 0.6d, 0.32d, 0.08d);
        };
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
                UUID.fromString("44444444-4444-4444-4444-444444444444"),
                "FilterChainProxy SecurityFilterChain order",
                "doc-1",
                objectMapper.createArrayNode().add("chunk-1"),
                objectMapper.createArrayNode().add("FilterChainProxy"),
                objectMapper.createObjectNode(),
                0.72d,
                "C",
                UUID.fromString("55555555-5555-5555-5555-555555555555"),
                domainId,
                "gated-query-1",
                sourceGatingRunId.toString(),
                sourceGatingBatchId.toString()
        );
    }
}
