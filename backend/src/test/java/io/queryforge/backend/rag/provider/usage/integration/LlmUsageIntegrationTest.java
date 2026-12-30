package io.queryforge.backend.rag.provider.usage.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionRequest;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Usage;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.provider.chat.gateway.HttpChatClient;
import io.queryforge.backend.rag.provider.chat.gateway.SpringAiChatClient;
import io.queryforge.backend.rag.provider.environment.model.ChatModelSettings.Stage;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException;
import io.queryforge.backend.rag.provider.usage.exception.LlmCallBlockedException.Reason;
import io.queryforge.backend.rag.provider.usage.model.LlmUsagePolicy;
import io.queryforge.backend.rag.provider.usage.repository.LlmUsageRepository;
import io.queryforge.backend.rag.provider.usage.service.LlmUsageService;
import io.queryforge.backend.rag.retrieval.agentic.planning.service.AgenticQueryPlannerService;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos.ChatRuntimeConfigResponse;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers(disabledWithoutDocker = true)
class LlmUsageIntegrationTest {

    // One request reserves 2 input and 1,000,000 output tokens: 2 * $1 + 1,000,000 * $0.2 per million.
    private static final BigDecimal RESERVED = new BigDecimal("0.20000200");
    private static final String POLICY = """
            daily_cost_limit_usd: 1.0
            timezone: Asia/Seoul
            model_prices:
              priced-model:
                input_usd_per_million_tokens: 1
                output_usd_per_million_tokens: 0.2
              unpriced-model:
                input_usd_per_million_tokens:
            """;

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    private static DriverManagerDataSource dataSource;

    @TempDir
    Path directory;
    private final RuntimeEnvService environment = mock(RuntimeEnvService.class);
    private NamedParameterJdbcTemplate jdbc;
    private DataSourceTransactionManager transactionManager;
    private LlmUsageService service;

    @BeforeAll
    static void migrate() {
        dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @BeforeEach
    void setUp() throws Exception {
        jdbc = new NamedParameterJdbcTemplate(dataSource);
        jdbc.update("DELETE FROM llm_usage", Map.of());
        transactionManager = new DataSourceTransactionManager(dataSource);
        service = new LlmUsageService(new LlmUsageRepository(jdbc), environment, transactionManager);
        usePolicy(POLICY);
    }

    @Test
    void replacesTheReservedCostWithTheReportedTokens() {
        var reservation = service.reserve(request("priced-model"));
        assertThat(row()).containsEntry("status", "reserved").containsEntry("purpose", "rewrite")
                .containsEntry("estimated", true).containsEntry("cost_usd", RESERVED);

        service.settle(reservation, new ChatCompletionResult(
                "{}", "model", ChatTransport.HTTP, 1, null, new Usage(1_000, 5_000)));

        assertThat(row()).containsEntry("status", "succeeded").containsEntry("input_tokens", 1_000L)
                .containsEntry("output_tokens", 5_000L).containsEntry("estimated", false)
                .containsEntry("cost_usd", new BigDecimal("0.00200000"));
    }

    @Test
    void keepsTheEstimateWhenTheProviderReportsNoUsage() {
        service.settle(service.reserve(request("priced-model")),
                new ChatCompletionResult("{}", "model", ChatTransport.HTTP, 1, null));

        assertThat(row()).containsEntry("status", "succeeded").containsEntry("estimated", true)
                .containsEntry("cost_usd", RESERVED);
    }

    @ParameterizedTest
    @EnumSource(FailureType.class)
    void countsFailedCallsOnlyWhenTheyMayHaveBeenBilled(FailureType type) {
        Integer status = type == FailureType.HTTP_STATUS ? 402 : null;
        int calls = type == FailureType.CONFIGURATION ? 0 : 1;

        service.settle(service.reserve(request("priced-model")), new ChatCompletionResult(
                null, null, ChatTransport.HTTP, calls, new Failure(type, status, null)));

        boolean free = type == FailureType.HTTP_STATUS || type == FailureType.CONFIGURATION;
        assertThat(row()).containsEntry("status", "failed").containsEntry("http_status", status)
                .containsEntry("cost_usd", free ? new BigDecimal("0E-8") : RESERVED);
    }

    @Test
    void blocksTheCallThatCouldExceedTheLimitAndRecordsWhy() {
        for (int call = 0; call < 4; call++) {
            service.reserve(request("priced-model"));
        }

        assertBlocked(request("priced-model"), Reason.DAILY_LIMIT_REACHED);

        assertThat(jdbc.queryForMap("SELECT * FROM llm_usage WHERE status = 'blocked'", Map.of()))
                .containsEntry("block_reason", "llm_daily_limit_reached").containsEntry("call_count", 0)
                .containsEntry("cost_usd", new BigDecimal("0E-8"));
    }

    @Test
    void parallelCallsStayWithinTheLimit() throws Exception {
        List<Callable<Boolean>> calls = new ArrayList<>();
        for (int call = 0; call < 12; call++) {
            calls.add(() -> {
                try {
                    service.reserve(request("priced-model"));
                    return true;
                } catch (LlmCallBlockedException exception) {
                    return false;
                }
            });
        }
        int allowed = 0;
        try (var executor = Executors.newFixedThreadPool(6)) {
            for (Future<Boolean> call : executor.invokeAll(calls)) {
                allowed += call.get() ? 1 : 0;
            }
        }
        assertThat(allowed).isEqualTo(4);
    }

    @Test
    void costsOfThePreviousDayDoNotCount() {
        jdbc.update("""
                INSERT INTO llm_usage (purpose, provider, model, status, cost_usd, created_at)
                VALUES ('answer', 'openai', 'priced-model', 'succeeded', 1,
                        date_trunc('day', NOW(), 'Asia/Seoul') - INTERVAL '1 second')
                """, Map.of());

        service.reserve(request("priced-model"));
        jdbc.update("UPDATE llm_usage SET created_at = date_trunc('day', NOW(), 'Asia/Seoul')", Map.of());

        assertBlocked(request("priced-model"), Reason.DAILY_LIMIT_REACHED);
    }

    @Test
    void theRecordSurvivesARollbackOfTheCaller() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            service.reserve(request("priced-model"));
            status.setRollbackOnly();
        });

        assertThat(row()).containsEntry("status", "reserved");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unpriced-model", "unknown-model"})
    void blocksModelsWithoutAPrice(String model) {
        assertBlocked(request(model), Reason.PRICE_NOT_CONFIGURED);
        assertThat(row()).containsEntry("block_reason", "llm_price_not_configured").containsEntry("model", model);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "daily_cost_limit_usd:\ntimezone: Asia/Seoul", "daily_cost_limit_usd: none\ntimezone: Asia/Seoul",
            "daily_cost_limit_usd: -1\ntimezone: Asia/Seoul", "daily_cost_limit_usd: 1"})
    void blocksEveryCallWithoutAUsableLimit(String policy) throws Exception {
        usePolicy(policy);
        assertBlocked(request("priced-model"), Reason.LIMIT_NOT_CONFIGURED);
    }

    @Test
    void theEnvironmentVariableReplacesTheLimitOfTheFile() {
        when(environment.get("QUERY_FORGE_LLM_DAILY_COST_LIMIT_USD")).thenReturn("0");
        assertBlocked(request("priced-model"), Reason.DAILY_LIMIT_REACHED);
    }

    @Test
    void blocksWhenTheUsageCannotBeRecorded() {
        var unreachable = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/none", "none", "none");
        service = new LlmUsageService(new LlmUsageRepository(new NamedParameterJdbcTemplate(unreachable)), environment,
                new DataSourceTransactionManager(unreachable));

        assertBlocked(request("priced-model"), Reason.USAGE_STORE_UNAVAILABLE);
    }

    @Test
    void theCommittedPolicyHasALimitAndThePriceOfTheDefaultModel() throws Exception {
        LlmUsagePolicy policy = LlmUsagePolicy.parse(Files.readString(Path.of("..", LlmUsagePolicy.FILE)), null);

        assertThat(policy.dailyLimitUsd()).isEqualByComparingTo("1");
        assertThat(policy.price("gemini-2.5-flash-lite")).isPresent();
        assertThat(policy.price("models/Gemini-2.5-Flash-Lite")).isPresent();
    }

    private void assertBlocked(ChatCompletionRequest request, Reason reason) {
        assertThatThrownBy(() -> service.reserve(request))
                .isInstanceOfSatisfying(LlmCallBlockedException.class,
                        exception -> assertThat(exception.getReason()).isEqualTo(reason));
    }

    @Test
    void recordsOnePlannerCallWhenItsReplyCannotBeUsed() {
        when(environment.getOrDefault(anyString(), anyString())).thenAnswer(call -> call.getArgument(1));
        when(environment.getOrDefault("QUERY_FORGE_LLM_PROVIDER", "gemini")).thenReturn("openai");
        when(environment.getOrDefault("QUERY_FORGE_LLM_CLIENT", "")).thenReturn("http");
        when(environment.getOrDefault("OPENAI_API_KEY", "")).thenReturn("fixture-key");
        when(environment.getOrDefault("QUERY_FORGE_LLM_PLANNER_MODEL", "gpt-4o-mini")).thenReturn("priced-model");
        HttpChatClient client = mock(HttpChatClient.class);
        when(client.complete(any())).thenReturn(new ChatCompletionResult(
                "not JSON", "model", ChatTransport.HTTP, 1, null, new Usage(1_000, 5_000)));
        var planner = new AgenticQueryPlannerService(new ObjectMapper(), environment,
                new ChatModelGateway(environment, client, mock(SpringAiChatClient.class), service, new SimpleMeterRegistry()), new SimpleMeterRegistry());

        var plan = planner.plan("query", mock(ChatRuntimeConfigResponse.class), null, List.of(), 2);

        assertThat(plan.fallbackApplied()).isTrue();
        assertThat(row()).containsEntry("purpose", "planner").containsEntry("status", "succeeded")
                .containsEntry("cost_usd", new BigDecimal("0.00200000"));
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT * FROM llm_usage", Map.of());
    }

    private void usePolicy(String content) throws Exception {
        Path file = Files.writeString(directory.resolve("policy.yml"), content);
        when(environment.projectFile(anyString())).thenReturn(file);
    }

    private ChatCompletionRequest request(String model) {
        return new ChatCompletionRequest(Stage.REWRITE, "openai", model, "http://127.0.0.1:1", "fixture-key",
                "a", "b", 0.2d, 1_000_000, Duration.ofSeconds(1));
    }
}
