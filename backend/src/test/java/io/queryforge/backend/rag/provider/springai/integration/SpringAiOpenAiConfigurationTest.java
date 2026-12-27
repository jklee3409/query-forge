package io.queryforge.backend.rag.provider.springai.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import io.queryforge.backend.rag.provider.springai.gateway.SpringAiEmbeddingGateway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpringAiOpenAiConfigurationTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @AfterEach
    void stopProvider() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void embeddingRequestUsesVersionedPathFromDefaultBaseUrl() throws Exception {
        var defaults = applicationDefaults();
        String baseUrl = defaults.getProperty("spring.ai.openai.base-url");
        assertThat(baseUrl).isEqualTo("https://api.openai.com/v1");
        String fakeBaseUrl = startProvider() + URI.create(baseUrl).getPath();
        var environment = mock(RuntimeEnvService.class);
        when(environment.getOrDefault(anyString(), anyString())).thenAnswer(call -> call.getArgument(1));

        new ApplicationContextRunner()
                .withPropertyValues(
                        "spring.ai.model.embedding=openai",
                        "spring.ai.openai.api-key=fixture-key",
                        "spring.ai.openai.base-url=" + fakeBaseUrl,
                        property(defaults, "spring.ai.openai.embedding.model"),
                        property(defaults, "spring.ai.openai.embedding.dimensions"))
                .withConfiguration(AutoConfigurations.of(OpenAiEmbeddingAutoConfiguration.class))
                .run(context -> {
                    var gateway = new SpringAiEmbeddingGateway(
                            context.getBeanProvider(EmbeddingModel.class), environment);

                    assertThat(gateway.embedQuery("filter order", "spring-ai:text-embedding-3-small"))
                            .contains(List.of(0.25d, 0.5d));
                });

        assertThat(requests).extracting(CapturedRequest::path).containsExactly("/v1/embeddings");
        JsonNode payload = mapper.readTree(requests.getFirst().body());
        assertThat(payload.path("model").asText()).isEqualTo("text-embedding-3-small");
        assertThat(payload.path("dimensions").asInt()).isEqualTo(384);
    }

    @Test
    void defaultConfigurationDoesNotCreateChatModel() throws Exception {
        var defaults = applicationDefaults();
        assertThat(defaults.getProperty("spring.ai.model.chat")).isEqualTo("none");

        new ApplicationContextRunner()
                .withPropertyValues(property(defaults, "spring.ai.model.chat"))
                .withConfiguration(AutoConfigurations.of(
                        OpenAiChatAutoConfiguration.class, ChatClientAutoConfiguration.class))
                .run(context -> assertThat(context).hasNotFailed()
                        .doesNotHaveBean(ChatModel.class)
                        .doesNotHaveBean(ChatClient.class));
        assertThat(ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader()).getCandidates())
                .noneMatch(name -> name.contains("google.genai"));
    }

    private MockEnvironment applicationDefaults() throws IOException {
        var environment = new MockEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        return environment;
    }

    private String property(MockEnvironment environment, String key) {
        return key + "=" + environment.getRequiredProperty(key);
    }

    private String startProvider() throws IOException {
        byte[] response = """
                {"object":"list","model":"text-embedding-3-small",
                 "data":[{"object":"embedding","index":0,"embedding":[0.25,0.5]}],
                 "usage":{"prompt_tokens":2,"total_tokens":2}}
                """.getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> capture(exchange, 404, "{}".getBytes(StandardCharsets.UTF_8)));
        server.createContext("/v1/embeddings", exchange -> capture(exchange, 200, response));
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void capture(HttpExchange exchange, int status, byte[] response) throws IOException {
        try (exchange) {
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new CapturedRequest(exchange.getRequestURI().getPath(), body));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private record CapturedRequest(String path, String body) {
    }
}
