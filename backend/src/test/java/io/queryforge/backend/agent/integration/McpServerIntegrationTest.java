package io.queryforge.backend.agent.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.queryforge.backend.agent.analysis.repository.ExperimentReadRepository;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.retrieval.rerank.service.CohereRerankService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

import static io.queryforge.backend.agent.integration.ExperimentFixture.BASE;
import static io.queryforge.backend.agent.integration.ExperimentFixture.DOMAIN;
import static io.queryforge.backend.agent.integration.ExperimentFixture.TARGET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "QUERY_FORGE_MCP_ENABLED=true",
                "QUERY_FORGE_MCP_EXPERIMENT_TOOLS_ENABLED=true",
                "query-forge.security.mcp-token=" + McpServerIntegrationTest.TOKEN
        }
)
@Testcontainers(disabledWithoutDocker = true)
class McpServerIntegrationTest {

    static final String TOKEN = "test-mcp-token";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private NamedParameterJdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoSpyBean
    private ExperimentReadRepository repository;

    @MockitoBean
    private ChatModelGateway chatModelGateway;

    @MockitoBean
    private CohereRerankService rerankService;

    @MockitoBean(name = "llmJobExecutor")
    private ExecutorService executor;

    private McpSyncClient client;

    @BeforeEach
    void connect() {
        ExperimentFixture.store(jdbcTemplate);
        ExperimentFixture.storeChunk(jdbcTemplate);
        client = McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + TOKEN))
                .build()).build();
        client.initialize();
    }

    @AfterEach
    void disconnect() {
        client.close();
    }

    @Test
    void exposesOnlyTheReadOnlyTools() {
        var tools = client.listTools().tools();

        assertThat(tools).extracting(McpSchema.Tool::name).containsExactlyInAnyOrder(
                "list_experiments", "get_experiment", "compare_experiments", "list_regressed_queries",
                "list_domains", "search_documents", "get_chunk");
        assertThat(tools).allSatisfy(tool -> {
            assertThat(tool.annotations().readOnlyHint()).isTrue();
            assertThat(tool.annotations().destructiveHint()).isFalse();
        });
    }

    @Test
    void answersFromStoredResultsWithoutWritingOrCallingAModel() throws Exception {
        Map<String, Long> before = rowCounts();

        JsonNode list = call("list_experiments", Map.of("limit", 1));
        assertThat(list.path("items").path(0).path("runId").asText()).isEqualTo(TARGET.toString());
        assertThat(list.path("items").path(0).path("createdAt").asText()).startsWith("2026-01-02T");
        assertThat(list.path("totalCount").asInt()).isEqualTo(2);
        assertThat(list.path("truncated").asBoolean()).isTrue();

        assertThat(call("get_experiment", Map.of("runId", BASE.toString()))
                .path("settings").path("rewrite_threshold").asDouble()).isEqualTo(0.05);

        Map<String, Object> pair = Map.of("baseRunId", BASE.toString(), "targetRunId", TARGET.toString());
        JsonNode comparison = call("compare_experiments", pair);
        assertThat(comparison.path("settings").path("singleVariable").asBoolean()).isTrue();
        assertThat(comparison.path("modes").path(0).path("metrics").path(1).path("delta").asDouble()).isEqualTo(-0.333333);

        JsonNode regressed = call("list_regressed_queries", pair).path("queries").path("items").path(0);
        assertThat(regressed.path("expectedChunkIds").path(0).asText()).isEqualTo("chk-1");
        assertThat(regressed.path("observations").path(0).asText()).isEqualTo("expected_chunk_missing");

        JsonNode domains = call("list_domains", Map.of("limit", 50));
        assertThat(domains.path("items")).anySatisfy(domain -> {
            assertThat(domain.path("domainKey").asText()).isEqualTo("spring");
            assertThat(domain.path("documentLanguage").asText()).isEqualTo("en");
        });

        JsonNode search = call("search_documents",
                Map.of("domainId", DOMAIN.toString(), "query", "FilterChainProxy order", "topK", 50));
        assertThat(search.path("topK").asInt()).isEqualTo(10);
        assertThat(search.path("reranked").asBoolean(true)).isFalse();
        assertThat(search.path("hits").path("truncated").asBoolean()).isTrue();
        assertThat(search.path("hits").path("items").path(0).path("chunkId").asText()).isEqualTo("chk-1");

        assertThat(call("get_chunk", Map.of("chunkId", "chk-1")).path("content").asText()).contains("FilterChainProxy");

        assertThat(rowCounts()).isEqualTo(before);
        verifyNoInteractions(chatModelGateway, rerankService, executor);
    }

    @Test
    void reportsProblemsWithoutInternalDetails() throws Exception {
        assertThat(errorCode("get_experiment", Map.of("runId", UUID.randomUUID().toString()))).isEqualTo("not_found");
        assertThat(errorCode("get_chunk", Map.of("chunkId", "chk-unknown"))).isEqualTo("not_found");
        assertThat(errorCode("get_experiment", Map.of("runId", "latest"))).isEqualTo("invalid_argument");
        assertThat(errorCode("list_experiments", Map.of("limit", 0))).isEqualTo("invalid_argument");
        assertThat(errorCode("list_experiments", Map.of("limit", 99_999_999_999L))).isEqualTo("invalid_argument");

        assertThat(client.callTool(request("get_experiment", Map.of())).isError()).isTrue();

        doThrow(new IllegalStateException("SELECT secret FROM C:\\data")).when(repository).findExperiment(any());
        var result = client.callTool(request("get_experiment", Map.of("runId", BASE.toString())));
        assertThat(text(result)).contains("\"unavailable\"").doesNotContain("SELECT", "C:", "Exception");
    }

    @Test
    void rejectsRequestsSentByOtherWebPages() throws Exception {
        assertThat(status("http://localhost:" + port, null)).isEqualTo(200);
        assertThat(status("http://localhost:" + port, "http://localhost:6274")).isEqualTo(200);
        assertThat(status("http://localhost:" + port, "https://example.com")).isEqualTo(403);
    }

    private int status(String baseUrl, String origin) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + TOKEN)
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
        if (origin != null) {
            request.header("Origin", origin);
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private JsonNode call(String tool, Map<String, Object> arguments) throws Exception {
        var result = client.callTool(request(tool, arguments));
        assertThat(result.isError()).as(text(result)).isNotEqualTo(true);
        return objectMapper.readTree(text(result));
    }

    private String errorCode(String tool, Map<String, Object> arguments) throws Exception {
        var result = client.callTool(request(tool, arguments));
        assertThat(result.isError()).isTrue();
        return objectMapper.readTree(text(result)).path("error").path("code").asText();
    }

    private McpSchema.CallToolRequest request(String tool, Map<String, Object> arguments) {
        return McpSchema.CallToolRequest.builder(tool).arguments(arguments).build();
    }

    private String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().getFirst()).text();
    }

    private Map<String, Long> rowCounts() {
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE'",
                Map.of(), String.class);
        Map<String, Long> counts = new TreeMap<>();
        tables.forEach(table -> counts.put(table, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"" + table + "\"", Map.of(), Long.class)));
        return counts;
    }
}
