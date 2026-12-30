package io.queryforge.backend.common.security.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Real HTTP requests, so that cookies, CSRF and forwards behave as they do for a browser. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "QUERY_FORGE_MCP_ENABLED=true",
                "query-forge.security.admin-username=tester",
                "query-forge.security.admin-password=" + SecurityIntegrationTest.PASSWORD,
                "query-forge.security.mcp-token=" + SecurityIntegrationTest.MCP_TOKEN,
                "query-forge.security.pipeline-token=" + SecurityIntegrationTest.PIPELINE_TOKEN
        }
)
@Testcontainers(disabledWithoutDocker = true)
class SecurityIntegrationTest {

    static final String PASSWORD = "test-password";
    static final String MCP_TOKEN = "test-mcp-token";
    static final String PIPELINE_TOKEN = "test-pipeline-token";

    private static final String DOMAINS = "/api/admin/domains";
    private static final String EVAL = "/api/rag/eval/retrieval";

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
    private ObjectMapper objectMapper;

    private final CookieManager cookies = new CookieManager();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();

    @ParameterizedTest
    @ValueSource(strings = {"/", "/admin", "/admin/pipeline", "/admin/domains/fastapi/build", "/react/index.html", "/actuator/health"})
    void opensTheScreensWithoutLogin(String path) throws Exception {
        assertThat(get(path).statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {DOMAINS, "/api/admin/console/runtime/options", "/api/chat/domains", "/actuator/info", "/actuator/metrics"})
    void asksForALoginBeforeReturningData(String path) throws Exception {
        var response = get(path);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(code(response)).isEqualTo("LOGIN_REQUIRED");
    }

    @Test
    void logsInAndOut() throws Exception {
        JsonNode before = objectMapper.readTree(get("/api/auth/session").body());
        assertThat(before.path("authenticated").asBoolean()).isFalse();
        assertThat(before.path("loginConfigured").asBoolean()).isTrue();

        assertThat(login("tester", PASSWORD).statusCode()).isEqualTo(204);
        assertThat(objectMapper.readTree(get("/api/auth/session").body()).path("username").asText()).isEqualTo("tester");
        assertThat(get(DOMAINS).statusCode()).isEqualTo(200);

        assertThat(post("/api/auth/logout", "", "X-XSRF-TOKEN", csrfToken()).statusCode()).isEqualTo(204);
        assertThat(get(DOMAINS).statusCode()).isEqualTo(401);
    }

    @Test
    void showsMetricsToTheAdministrator() throws Exception {
        login("tester", PASSWORD);

        assertThat(get("/actuator/metrics/http.server.requests").statusCode()).isEqualTo(200);
        assertThat(get("/actuator/env").statusCode()).isEqualTo(404);
    }

    @ParameterizedTest
    @CsvSource({"tester,wrong", "admin," + PASSWORD, "tester,''"})
    void rejectsWrongCredentials(String username, String password) throws Exception {
        var response = login(username, password);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(code(response)).isEqualTo("LOGIN_FAILED");
        assertThat(get(DOMAINS).statusCode()).isEqualTo(401);
    }

    @Test
    void rejectsChangesWithoutTheCsrfTokenOfTheSession() throws Exception {
        login("tester", PASSWORD);

        var forged = post(DOMAINS, "{}", "Content-Type", "application/json");
        assertThat(forged.statusCode()).isEqualTo(403);
        assertThat(code(forged)).isEqualTo("REQUEST_FORBIDDEN");

        // The empty body passes security and fails in the controller.
        assertThat(post(DOMAINS, "{}", "Content-Type", "application/json", "X-XSRF-TOKEN", csrfToken()).statusCode())
                .isEqualTo(400);
    }

    @Test
    void letsThePipelineTokenCallOnlyTheRetrievalEvaluation() throws Exception {
        assertThat(evaluate(PIPELINE_TOKEN).statusCode()).isEqualTo(400);

        assertThat(evaluate("wrong").statusCode()).isEqualTo(401);
        assertThat(code(evaluate(MCP_TOKEN))).isEqualTo("ACCESS_TOKEN_REQUIRED");
        assertThat(code(post(EVAL, "{}", "Content-Type", "application/json"))).isEqualTo("LOGIN_REQUIRED");
        assertThat(get(DOMAINS, "Authorization", "Bearer " + PIPELINE_TOKEN).statusCode()).isEqualTo(401);
    }

    @Test
    void acceptsMcpRequestsOnlyWithTheMcpToken() throws Exception {
        assertThat(listTools("Bearer " + MCP_TOKEN).statusCode()).isEqualTo(200);

        assertThat(listTools("Bearer " + PIPELINE_TOKEN).statusCode()).isEqualTo(401);
        assertThat(code(listTools("Bearer wrong"))).isEqualTo("ACCESS_TOKEN_REQUIRED");
        assertThat(listTools("").statusCode()).isEqualTo(401);
        login("tester", PASSWORD);
        assertThat(listTools("").statusCode()).as("the browser session does not open /mcp").isEqualTo(401);
    }

    @Test
    void letsOnlyALoggedInAdministratorApproveABuild() throws Exception {
        String approve = "/api/admin/builds/00000000-0000-0000-0000-000000000001/approve";
        String[] json = {"Content-Type", "application/json"};

        for (String token : List.of(MCP_TOKEN, PIPELINE_TOKEN)) {
            assertThat(post(approve, "{}", "Content-Type", "application/json", "Authorization", "Bearer " + token)
                    .statusCode()).isIn(401, 403);
        }
        assertThat(post(approve, "{}", json).statusCode()).isIn(401, 403);

        login("tester", PASSWORD);
        assertThat(post(approve, "{}", json).statusCode()).as("without the CSRF token").isEqualTo(403);
        var unknown = post(approve, "{}", "Content-Type", "application/json", "X-XSRF-TOKEN", csrfToken());
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertThat(code(unknown)).isEqualTo("not_found");
    }

    private HttpResponse<String> login(String username, String password) throws Exception {
        get("/api/auth/session");
        return post("/api/auth/login", "username=" + username + "&password=" + password,
                "Content-Type", "application/x-www-form-urlencoded", "X-XSRF-TOKEN", csrfToken());
    }

    private HttpResponse<String> evaluate(String token) throws Exception {
        return post(EVAL, "{}", "Content-Type", "application/json", "Authorization", "Bearer " + token);
    }

    private HttpResponse<String> listTools(String authorization) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
        String accept = "application/json, text/event-stream";
        return authorization.isEmpty()
                ? post("/mcp", body, "Content-Type", "application/json", "Accept", accept)
                : post("/mcp", body, "Content-Type", "application/json", "Accept", accept, "Authorization", authorization);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).GET();
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).POST(HttpRequest.BodyPublishers.ofString(body))
                .headers(headers).build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private String csrfToken() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                .map(HttpCookie::getValue).findFirst().orElseThrow();
    }

    private String code(HttpResponse<String> response) throws Exception {
        return objectMapper.readTree(response.body()).path("code").asText();
    }
}
