package io.queryforge.backend.rag.retrieval.rewrite.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.CandidateGeneration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RewriteGenerationDiagnosticsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void distinguishesSkippedProviderFromUnusableResponse() {
        var skipped = observe(failed(FailureType.CONFIGURATION, 0));
        assertThat(skipped.diagnostics().attempted()).isFalse();
        assertThat(skipped.diagnostics().transport()).isNull();
        assertThat(skipped.diagnostics().failureType()).isEqualTo("CONFIGURATION");

        var result = observe(failed(FailureType.EMPTY_CONTENT, 1));

        assertThat(result.diagnostics().attempted()).isTrue();
        assertThat(result.diagnostics().attemptCount()).isEqualTo(1);
        assertThat(result.diagnostics().heuristicFallback()).isTrue();
        assertThat(result.diagnostics().failureReason()).isEqualTo("provider_response_unusable");
        assertThat(result.diagnostics().transport()).isEqualTo(ChatTransport.HTTP);
        assertThat(result.candidates()).isNotEmpty();
    }

    @Test
    void tracksRequestedModelForSuccessfulGeneration() {
        var result = observe(succeeded("""
                {"candidates":[{"label":"expanded","query":"FilterChainProxy order configuration"}]}
                """));

        assertThat(result.diagnostics().succeeded()).isTrue();
        assertThat(result.diagnostics().heuristicFallback()).isFalse();
        assertThat(result.diagnostics().model()).isEqualTo("requested-model");
        assertThat(result.diagnostics().promptAssetId()).isNotBlank();
        assertThat(result.diagnostics().failureReason()).isNull();
        assertThat(result.diagnostics().failureType()).isNull();
        assertThat(result.candidates()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(ChatTransport.class)
    void recordsTransportUsedForGeneration(ChatTransport transport) {
        var result = observe(new ChatCompletionResult("{}", "response-model", transport, 1, null));

        assertThat(result.diagnostics().transport()).isEqualTo(transport);
        assertThat(mapper.valueToTree(result.diagnostics()).path("transport").asText())
                .isEqualTo(transport == ChatTransport.HTTP ? "http" : "spring_ai");
    }

    @Test
    void recordsAnchorHintsOnlyWhenTheyAreInTheProviderPrompt() {
        var glossary = mapper.createArrayNode().add("FilterChainProxy");
        var metadata = mapper.createObjectNode();
        metadata.putArray("canonical_anchors").addObject().put("canonical_form", "SecurityFilterChain");
        var memory = new MemoryCandidate(null, "How do I configure filters?", "doc", null, glossary, metadata,
                0.5d, "A", null, null, null, null, "batch");
        var service = serviceReturning(succeeded("""
                {"candidates":[{"label":"expanded","query":"FilterChainProxy order configuration"}]}
                """));

        var off = service.buildObservedCandidates("How are filters ordered?", mapper.createObjectNode(),
                List.of(memory), 1, "compact_anchor", false, mapper.createObjectNode());
        var on = service.buildObservedCandidates("How are filters ordered?", mapper.createObjectNode(),
                List.of(memory), 1, "compact_anchor", true, mapper.createObjectNode());

        var offMemory = off.promptMemories().get(0);
        var onMemory = on.promptMemories().get(0);
        assertThat(offMemory.has("glossary_terms")).isFalse();
        assertThat(offMemory.has("canonical_anchors")).isFalse();
        assertThat(onMemory.path("glossary_terms")).isEqualTo(glossary);
        assertThat(onMemory.path("canonical_anchors")).isEqualTo(metadata.path("canonical_anchors"));
        assertThat(offMemory.path("source_gating_batch_id")).isEqualTo(onMemory.path("source_gating_batch_id"));
        assertThat(off.candidates()).isEqualTo(on.candidates());
    }

    private ChatCompletionResult succeeded(String text) {
        return new ChatCompletionResult(text, "response-model", ChatTransport.HTTP, 1, null);
    }

    private ChatCompletionResult failed(FailureType type, int httpCalls) {
        return new ChatCompletionResult(null, null, ChatTransport.HTTP, httpCalls, new Failure(type, null, null));
    }

    private CandidateGeneration observe(ChatCompletionResult result) {
        return serviceReturning(result).buildObservedCandidates(
                "FilterChainProxy", mapper.createObjectNode(), List.of(), 1,
                "compact_anchor", false, mapper.createObjectNode()
        );
    }

    private RewriteCandidateService serviceReturning(ChatCompletionResult result) {
        RuntimeEnvService environment = mock(RuntimeEnvService.class);
        when(environment.getOrDefault(anyString(), anyString())).thenAnswer(call -> call.getArgument(1));
        when(environment.getOrDefault(eq("QUERY_FORGE_LLM_REWRITE_MODEL"), anyString())).thenReturn("requested-model");
        ChatModelGateway gateway = mock(ChatModelGateway.class);
        when(gateway.complete(any(ChatCompletionRequest.class))).thenReturn(result);
        return new RewriteCandidateService(mapper, environment, gateway);
    }
}
