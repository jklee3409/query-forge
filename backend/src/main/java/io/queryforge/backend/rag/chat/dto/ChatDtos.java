package io.queryforge.backend.rag.chat.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.queryforge.backend.rag.retrieval.agentic.dto.AgenticRetrievalDtos.AgenticRetrievalMetadata;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos.ScoredDocumentDto;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.RewriteCandidateDto;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ChatDtos {

    private ChatDtos() {
    }

    public record AskRequest(
            // 1,000 Korean characters are about 390 tokens. The embedding model ignores everything after 512.
            @NotBlank(message = "질문을 입력해 주세요.")
            @Size(max = 1000, message = "질문은 1,000자까지 쓸 수 있습니다.")
            String query,
            @NotNull(message = "도메인을 선택해 주세요.")
            UUID domainId,
            @Size(max = 200, message = "세션 ID는 200자까지 쓸 수 있습니다.")
            String sessionId,
            JsonNode sessionContext,
            String rewriteQueryProfile
    ) {
    }

    public record AskResponse(
            UUID onlineQueryId,
            String answer,
            String finalQueryUsed,
            String rawQuery,
            boolean rewriteApplied,
            List<RewriteCandidateDto> rewriteCandidates,
            List<ScoredDocumentDto> retrievedDocs,
            List<ScoredDocumentDto> rerankedDocs,
            JsonNode memoryTopN,
            String answerModel,
            List<String> citedDocumentIds,
            List<String> citedChunkIds,
            ChatConfigDtos.ChatRuntimeConfigResponse appliedConfig,
            Map<String, Long> latencyBreakdown,
            AgenticRetrievalMetadata agenticMetadata
    ) {
    }
}
