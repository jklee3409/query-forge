package io.queryforge.backend.agent.analysis.dto;

import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.Page;

import java.util.UUID;

public final class DocumentLookupDtos {

    private DocumentLookupDtos() {
    }

    public record DomainEntry(
            UUID domainId,
            String domainKey,
            String name,
            String documentLanguage,
            long documentCount,
            long chunkCount
    ) {
    }

    public record DocumentHit(String chunkId, String documentId, double score, String content) {
    }

    /** {@code reranked} is always false: the order is the retriever's own and may differ from chat and evaluation. */
    public record DocumentSearchResult(
            UUID domainId,
            String query,
            int topK,
            String retriever,
            boolean reranked,
            Page<DocumentHit> hits
    ) {
    }

    public record ChunkContent(
            String chunkId,
            String documentId,
            String productName,
            String versionLabel,
            String sectionPath,
            String previousChunkId,
            String nextChunkId,
            boolean contentTruncated,
            String content
    ) {
    }
}
