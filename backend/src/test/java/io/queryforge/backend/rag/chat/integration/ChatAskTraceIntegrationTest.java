package io.queryforge.backend.rag.chat.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.queryforge.backend.common.security.AdminMockMvc;
import io.queryforge.backend.rag.chat.answer.exception.AnswerGenerationException;
import io.queryforge.backend.rag.embedding.service.HashEmbeddingService;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.rerank.service.CohereRerankService;
import io.queryforge.backend.rag.retrieval.rerank.service.CohereRerankService.RerankResult;
import io.queryforge.backend.rag.runtime.readiness.dto.ChatReadinessDtos.ChatDomainReadinessResponse;
import io.queryforge.backend.rag.runtime.readiness.service.ChatReadinessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs every chat mode against a real database and checks what it calls, answers and stores. */
@SpringBootTest
@AdminMockMvc
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers(disabledWithoutDocker = true)
class ChatAskTraceIntegrationTest {

    private static final String QUERY = "인증 필터 알려줘";
    private static final String MULTI_INTENT_QUERY = "인증 순서와 필터 흐름의 차이 그리고 단계 비교해줘";
    private static final String API_KEY = "fixture-api-key";
    private static final String CHUNK_TEXT = "FilterChainProxy delegates to SecurityFilterChain in order.";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    );

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private HashEmbeddingService hashEmbeddingService;
    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private ObjectMapper objectMapper;
    @MockitoBean
    private ChatModelGateway chatModelGateway;
    @MockitoBean
    private CohereRerankService cohereRerankService;
    @MockitoBean
    private ChatReadinessService chatReadinessService;

    private final List<Stage> modelCalls = new ArrayList<>();
    private final Map<Stage, ChatCompletionResult> modelResults = new EnumMap<>(Stage.class);
    private UUID domainId;
    private UUID importRunId;

    @BeforeEach
    void seed() {
        domainId = UUID.randomUUID();
        jdbc.update("INSERT INTO tech_doc_domain (domain_id, domain_key, display_name) VALUES (?, ?, 'Spring')",
                domainId, "domain-" + domainId);
        importRunId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO corpus_runs (run_id, run_type, run_status, trigger_type, domain_id)
                VALUES (?, 'import', 'success', 'manual', ?)
                """, importRunId, domainId);
        insertChunk("chk-filter", CHUNK_TEXT);
        insertChunk("chk-other", "Pods run containers on a node.");
        insertMemory("full_gating");
        insertMemory("ungated");

        modelResults.put(Stage.PLANNER, reply("""
                {"subqueries": [{"query": "인증 순서", "intent": "order"}, {"query": "인증 필터", "intent": "filter"}]}"""));
        modelResults.put(Stage.REWRITE, reply("""
                {"candidates": [{"label": "explicit_standalone", "query": "인증 순서"},
                                {"label": "product_version_anchored", "query": "%s"}]}""".formatted(CHUNK_TEXT)));
        modelResults.put(Stage.ANSWER, reply("""
                {"answer": "순서대로 실행합니다.", "used_chunk_ids": [], "used_document_ids": []}"""));
        when(chatModelGateway.complete(any())).thenAnswer(call -> {
            Stage stage = call.<ChatCompletionRequest>getArgument(0).stage();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                    .as("no database transaction during a model call").isFalse();
            modelCalls.add(stage);
            return modelResults.get(stage);
        });
        when(cohereRerankService.rerankWithModel(anyString(), anyList(), anyInt())).thenAnswer(call -> {
            List<RetrievalDoc> docs = call.getArgument(1);
            return new RerankResult(docs.stream().limit(call.<Integer>getArgument(2)).toList(), "test-rerank");
        });
        when(cohereRerankService.rerank(anyString(), anyList(), anyInt())).thenCallRealMethod();
        when(chatReadinessService.evaluateReadiness(any())).thenReturn(new ChatDomainReadinessResponse(
                domainId, "spring", "Spring", "en", true, true, "", true, List.of("C"), "full_gating",
                null, null, 1L, 1L, null, null, true, List.of(), Instant.now()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            // mode, router, model calls, rewrite applied, stored reason, candidates, raw results, candidate results, memories
            "raw_only            | true  | ANSWER         | false | mode_raw_only         | 0 | 2 | 0 | 0",
            "raw_only            | false | ANSWER         | false | raw_only              | 0 | 2 | 0 | 1",
            "memory_only_gated   | false | ANSWER         | true  | memory_only           | 0 | 2 | 0 | 1",
            "memory_only_ungated | true  | ANSWER         | true  | memory_only           | 0 | 2 | 0 | 1",
            "selective_rewrite   | false | REWRITE,ANSWER | true  | delta_above_threshold | 2 | 2 | 4 | 1",
            "rewrite_always      | false | REWRITE,ANSWER | true  | forced                | 2 | 2 | 4 | 1"
    })
    void storesWhatEachModeDid(String mode, boolean router, String calls, boolean rewriteApplied, String reason,
                               int candidates, int rawResults, int candidateResults, int memories) throws Exception {
        saveConfig(mode, router);

        ask(QUERY).andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value("순서대로 실행합니다."))
                .andExpect(jsonPath("$.rewriteApplied").value(rewriteApplied))
                .andExpect(jsonPath("$.rewriteCandidates.length()").value(candidates));

        assertThat(modelCalls).extracting(Stage::name).containsExactly(calls.split(","));
        assertThat(jdbc.queryForMap("""
                SELECT rewrite_applied, selected_reason, final_query_used IS NOT NULL AS decided
                FROM online_queries WHERE domain_id = ?
                """, domainId))
                .containsEntry("rewrite_applied", rewriteApplied)
                .containsEntry("selected_reason", reason)
                .containsEntry("decided", true);
        assertThat(count("rewrite_candidates", "TRUE")).isEqualTo(candidates);
        assertThat(count("rewrite_candidate_log", "TRUE")).isEqualTo(candidates);
        assertThat(count("retrieval_results", "rewrite_candidate_id IS NULL")).isEqualTo(rawResults);
        assertThat(count("retrieval_results", "rewrite_candidate_id IS NOT NULL")).isEqualTo(candidateResults);
        assertThat(count("memory_retrieval_log", "TRUE")).isEqualTo(memories);
        assertThat(count("answers", "TRUE")).isEqualTo(1);
        assertThat(count("online_query_rewrite_log", "TRUE")).isEqualTo(1);
    }

    @Test
    void answersWithoutSearchResults() throws Exception {
        jdbc.update("DELETE FROM query_embeddings WHERE owner_type = 'chunk'");
        saveConfig("raw_only", true);

        ask(QUERY).andExpect(status().isOk()).andExpect(jsonPath("$.retrievedDocs.length()").value(0));

        assertThat(count("retrieval_results", "TRUE")).isZero();
        assertThat(count("rerank_results", "TRUE")).isZero();
        assertThat(count("answers", "TRUE")).isEqualTo(1);
    }

    @Test
    void failedAnswerLeavesTheSearchTraceWithoutADecision() throws Exception {
        saveConfig("selective_rewrite", false);
        modelResults.put(Stage.ANSWER, failure());

        ask(QUERY).andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("answer_generation_failed"));

        assertThat(jdbc.queryForMap("""
                SELECT final_query_used, selected_reason, latency_breakdown::text AS latency
                FROM online_queries WHERE domain_id = ?
                """, domainId))
                .containsEntry("final_query_used", null)
                .containsEntry("selected_reason", null)
                .containsEntry("latency", "{}");
        assertThat(count("rewrite_candidates", "adopted")).isEqualTo(1);
        assertThat(count("rerank_results", "TRUE")).isPositive();
        assertThat(count("answers", "TRUE")).isZero();
        assertThat(count("online_query_rewrite_log", "TRUE")).isZero();
    }

    @Test
    void routerSendsAMultiIntentQuestionToThePlanner() throws Exception {
        saveConfig("selective_rewrite", true);

        ask(MULTI_INTENT_QUERY).andExpect(status().isOk())
                .andExpect(jsonPath("$.agenticMetadata.metadata.fallback_plan").value(false))
                .andExpect(jsonPath("$.rerankedDocs.length()").value(2));

        assertThat(modelCalls).startsWith(Stage.PLANNER).endsWith(Stage.ANSWER);
        assertThat(jdbc.queryForObject("SELECT selected_reason FROM online_queries WHERE domain_id = ?",
                String.class, domainId)).isEqualTo("agentic_multi_query_rrf");
        assertThat(count("answers", "TRUE")).isEqualTo(1);
        assertThat(count("online_query_rewrite_log", "TRUE")).isEqualTo(1);
    }

    @Test
    void subqueriesDoNotRewriteWhenTheModeIgnoresCandidates() throws Exception {
        saveConfig("memory_only_gated", true);

        ask(MULTI_INTENT_QUERY).andExpect(status().isOk())
                .andExpect(jsonPath("$.rewriteApplied").value(true));

        assertThat(modelCalls).containsExactly(Stage.PLANNER, Stage.ANSWER);
        assertThat(count("rewrite_candidates", "TRUE")).isZero();
    }

    @Test
    void failedPlannerFallsBackToItsRules() throws Exception {
        saveConfig("selective_rewrite", true);
        modelResults.put(Stage.PLANNER, failure());

        ask(MULTI_INTENT_QUERY).andExpect(status().isOk())
                .andExpect(jsonPath("$.agenticMetadata.metadata.fallback_plan").value(true));

        assertThat(modelCalls).startsWith(Stage.PLANNER).endsWith(Stage.ANSWER);
        assertThat(count("answers", "TRUE")).isEqualTo(1);
    }

    @Test
    void everyLogLineOfARequestCarriesTheTraceIdOfTheResponse(CapturedOutput output) throws Exception {
        saveConfig("selective_rewrite", true);

        int start = output.getOut().length();
        String first = traceId(ask(MULTI_INTENT_QUERY).andExpect(status().isOk()));
        int firstEnd = output.getOut().length();
        String second = traceId(ask(QUERY).andExpect(status().isOk()));

        assertThat(first).hasSize(32).isNotEqualTo(second);
        assertThat(applicationLines(output.getOut().substring(start, firstEnd))).hasSizeGreaterThan(3)
                .allMatch(line -> line.contains(first));
        assertThat(applicationLines(output.getOut().substring(firstEnd))).hasSizeGreaterThan(3)
                .allMatch(line -> line.contains(second));
        assertThat(jdbc.queryForList("SELECT metadata ->> 'trace_id' FROM online_queries WHERE domain_id = ?",
                String.class, domainId)).containsExactlyInAnyOrder(first, second);
        assertThat(output.getOut().substring(start)).doesNotContain(MULTI_INTENT_QUERY).doesNotContain(QUERY);
    }

    @Test
    void aFailureIsLoggedOnceAndItsTypeIsStored(CapturedOutput output) throws Exception {
        saveConfig("raw_only", false);
        modelResults.put(Stage.ANSWER, failure());

        int start = output.getOut().length();
        String traceId = traceId(ask(QUERY).andExpect(status().isBadGateway()));

        String log = output.getOut().substring(start);
        assertThat(log.lines().filter(line -> line.startsWith(AnswerGenerationException.class.getName())))
                .hasSize(1);
        assertThat(log.lines().filter(line -> line.contains(" ERROR "))).singleElement()
                .asString().contains(traceId);
        assertThat(jdbc.queryForObject("SELECT metadata ->> 'failure_type' FROM online_queries WHERE domain_id = ?",
                String.class, domainId)).isEqualTo("AnswerGenerationException");
        assertThat(log).doesNotContain(QUERY).doesNotContain(API_KEY);
    }

    @Test
    void measuresTheStepsOfAChat() throws Exception {
        saveConfig("raw_only", false);
        long before = stepCount("answerGeneration");
        long plannerBefore = stepCount("agenticPlanning");

        ask(QUERY).andExpect(status().isOk());

        assertThat(stepCount("answerGeneration")).isEqualTo(before + 1);
        assertThat(stepCount("rawRetrieval")).isPositive();
        assertThat(stepCount("agenticPlanning")).isEqualTo(plannerBefore);
        assertThat(meterRegistry.getMeters()).flatExtracting(meter -> meter.getId().getTags())
                .extracting(Tag::getValue).noneMatch(value -> value.contains(QUERY) || value.contains(domainId.toString()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "FilterChainProxy delegates to SecurityFilterChain in order. | true",
            "컨테이너 색상                                                 | false"
    })
    void evaluationReachesTheSameConclusionAsTheChat(String candidate, boolean adopted) throws Exception {
        saveConfig("selective_rewrite", false);
        modelResults.put(Stage.REWRITE, reply("""
                {"candidates": [{"label": "explicit_standalone", "query": "%s"}]}""".formatted(candidate)));

        JsonNode chat = json(ask(QUERY));
        JsonNode evaluation = json(mockMvc.perform(post("/api/rag/eval/retrieval")
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"query": "%s", "domainId": "%s", "forcedMode": "selective_rewrite"}
                        """.formatted(QUERY, domainId))));

        assertThat(chat.path("rewriteApplied").asBoolean()).isEqualTo(adopted);
        assertThat(evaluation.path("finalQuery").asText()).isEqualTo(adopted ? candidate : QUERY)
                .isEqualTo(chat.path("finalQueryUsed").asText());
        assertThat(evaluation.path("retrievedChunkIds")).isNotEmpty().map(JsonNode::asText)
                .isEqualTo(chat.path("rerankedDocs").findValuesAsText("chunkId"));
    }

    private JsonNode json(ResultActions result) throws Exception {
        return objectMapper.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private long stepCount(String step) {
        Timer timer = meterRegistry.find("queryforge.chat.step").tag("step", step).timer();
        return timer == null ? 0 : timer.count();
    }

    private String traceId(ResultActions result) {
        return result.andReturn().getResponse().getHeader("X-Trace-Id");
    }

    private List<String> applicationLines(String output) {
        return output.lines().filter(line -> line.contains("ApplicationLayerLoggingAspect")).toList();
    }

    private ResultActions ask(String query) throws Exception {
        return mockMvc.perform(post("/api/chat/ask").contentType(MediaType.APPLICATION_JSON).content("""
                {"query": "%s", "domainId": "%s", "sessionId": "session-1"}
                """.formatted(query, domainId)));
    }

    private int count(String table, String condition) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE (" + condition + ")"
                + " AND online_query_id IN (SELECT online_query_id FROM online_queries WHERE domain_id = ?)",
                Integer.class, domainId);
    }

    private void saveConfig(String mode, boolean router) {
        jdbc.update("""
                INSERT INTO chat_runtime_config (domain_id, enabled, mode, generation_strategies, retriever_mode, metadata_json)
                VALUES (?, TRUE, ?, '["C"]', 'dense_only', jsonb_build_object('routerEnabled', ?::boolean, 'agenticMultiQueryEnabled', ?::boolean))
                """, domainId, mode, router, router);
    }

    private void insertChunk(String name, String text) {
        String id = name + "-" + domainId;
        jdbc.update("""
                INSERT INTO corpus_sources (source_id, source_type, product_name, source_name, base_url)
                VALUES (?, 'html', 'spring', ?, 'https://example.com')
                """, id, id);
        jdbc.update("""
                INSERT INTO corpus_documents (document_id, source_id, product_name, canonical_url, title, raw_checksum,
                    cleaned_checksum, raw_text, cleaned_text, content_type, domain_id)
                VALUES (?, ?, 'spring', 'https://example.com/' || ?, 'T', 'a', 'a', 'x', 'x', 'html', ?)
                """, id, id, id, domainId);
        jdbc.update("""
                INSERT INTO corpus_chunks (chunk_id, document_id, chunk_index_in_document, chunk_index_in_section,
                    section_path_text, chunk_text, char_len, token_len, product_name, content_checksum, import_run_id, domain_id)
                VALUES (?, ?, 0, 0, 'S', ?, ?, 8, 'spring', 'a', ?, ?)
                """, id, id, text, text.length(), importRunId, domainId);
        insertEmbedding("chunk", id, text);
    }

    private void insertMemory(String preset) {
        UUID memoryId = UUID.randomUUID();
        String queryId = "query-" + memoryId;
        jdbc.update("INSERT INTO synthetic_query_registry (synthetic_query_id, generation_strategy) VALUES (?, 'C')", queryId);
        jdbc.update("""
                INSERT INTO synthetic_queries_gated (gated_query_id, synthetic_query_id, gating_preset, final_decision)
                VALUES (?, ?, ?, TRUE)
                """, queryId, queryId, preset);
        jdbc.update("""
                INSERT INTO memory_entries (memory_id, source_gated_query_id, query_text, query_type, generation_strategy, domain_id)
                VALUES (?, ?, '보안 필터는 어떤 순서로 실행돼?', 'standard', 'C', ?)
                """, memoryId, queryId, domainId);
        insertEmbedding("memory", memoryId.toString(), "보안 필터는 어떤 순서로 실행돼?");
    }

    private void insertEmbedding(String ownerType, String ownerId, String text) {
        jdbc.update("""
                INSERT INTO query_embeddings (owner_type, owner_id, embedding_model, embedding)
                VALUES (?, ?, 'hash-embedding-v1', CAST(? AS halfvec))
                """, ownerType, ownerId, hashEmbeddingService.toHalfvecLiteral(hashEmbeddingService.embed(text)));
    }

    private static ChatCompletionResult reply(String text) {
        return new ChatCompletionResult(text, "test-model", ChatTransport.SPRING_AI, 1, null);
    }

    private static ChatCompletionResult failure() {
        return new ChatCompletionResult(null, null, ChatTransport.SPRING_AI, 1,
                new Failure(FailureType.HTTP_STATUS, 401, new IllegalStateException("401: wrong key " + API_KEY), "API_KEY_INVALID"));
    }
}
