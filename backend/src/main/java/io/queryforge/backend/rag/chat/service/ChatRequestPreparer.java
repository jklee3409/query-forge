package io.queryforge.backend.rag.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.chat.dto.ChatDtos;
import io.queryforge.backend.rag.chat.exception.ChatUnavailableException;
import io.queryforge.backend.rag.chat.exception.ChatUnavailableException.Reason;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos.RetrievalRuntime;
import io.queryforge.backend.rag.retrieval.candidate.service.DomainScopedRetrievalService;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos.ChatRuntimeConfigResponse;
import io.queryforge.backend.rag.runtime.configuration.model.RagExecutionSettings;
import io.queryforge.backend.rag.runtime.configuration.service.ChatRuntimeConfigService;
import io.queryforge.backend.rag.runtime.readiness.dto.ChatReadinessDtos.ChatDomainReadinessResponse;
import io.queryforge.backend.rag.runtime.readiness.service.ChatReadinessService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Locale;

/** Decides what a request runs with. Nothing is stored or searched yet. */
@Component
@RequiredArgsConstructor
class ChatRequestPreparer {

    private final ChatRuntimeConfigService chatRuntimeConfigService;
    private final ChatReadinessService chatReadinessService;
    private final DomainScopedRetrievalService domainScopedRetrievalService;
    private final ObjectMapper objectMapper;

    PreparedChat prepare(ChatDtos.AskRequest request) {
        ChatRuntimeConfigResponse config = chatRuntimeConfigService.getConfig(request.domainId());
        ChatDomainReadinessResponse readiness = chatReadinessService.evaluateReadiness(config);
        if (!readiness.activeConfigPresent()) {
            throw new ChatUnavailableException(Reason.NOT_CONFIGURED);
        }
        if (!config.enabled()) {
            throw new ChatUnavailableException(Reason.DISABLED);
        }
        String mode = normalize(config.mode(), "selective_rewrite");
        boolean useSessionContext = config.useSessionContext() || "selective_rewrite_with_session".equals(mode);
        JsonNode sessionContext = useSessionContext && request.sessionContext() != null
                ? request.sessionContext() : objectMapper.createObjectNode();
        return new PreparedChat(
                request.query() == null ? "" : request.query().trim(),
                request.sessionId(),
                sessionContext,
                useSessionContext,
                config,
                readiness,
                mode,
                "detailed_intent".equals(normalize(config.rewriteQueryProfile(), "")) ? "detailed_intent" : "compact_anchor",
                normalize(config.gatingPreset(), "full_gating"),
                domainScopedRetrievalService.retrievalRuntime(config)
        );
    }

    private String normalize(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim().toLowerCase(Locale.ROOT);
    }

    /** Fixed for the whole request. Results of later steps do not belong here. */
    record PreparedChat(
            String rawQuery,
            String sessionId,
            JsonNode sessionContext,
            boolean useSessionContext,
            ChatRuntimeConfigResponse config,
            ChatDomainReadinessResponse readiness,
            String mode,
            String rewriteQueryProfile,
            String gatingPreset,
            RetrievalRuntime retrievalRuntime
    ) {
        RagExecutionSettings settings() {
            return config.executionSettings();
        }

        boolean rawOnlyMode() {
            return "raw_only".equals(mode);
        }

        /** The settings API does not accept this mode, so in practice only the router starts an agentic chat. */
        boolean agenticMode() {
            return "agentic_multi_query".equals(mode);
        }

        String memoryPreset() {
            return "memory_only_ungated".equals(mode) ? "ungated" : gatingPreset;
        }
    }
}
