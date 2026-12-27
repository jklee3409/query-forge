package io.queryforge.backend.rag.retrieval.rerank.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class CohereRerankServiceTest {

    private static final List<RetrievalDoc> DOCS = List.of(
            new RetrievalDoc("doc-a", "chunk-a", "first text", 0.9d),
            new RetrievalDoc("doc-b", "chunk-b", "second text", 0.1d)
    );
    private final AtomicInteger calls = new AtomicInteger();
    private HttpServer server;
    private int status = 200;
    private String body;

    @BeforeEach
    void startProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/rerank", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
    }

    @AfterEach
    void stopProvider() {
        server.stop(0);
    }

    @Test
    void recordsCohereWhenItsOrderIsUsed() {
        body = "{\"results\":[{\"index\":1,\"relevance_score\":0.8},{\"index\":0,\"relevance_score\":0.2}]}";

        var result = service("fixture-key").rerankWithModel("query", DOCS, 2);

        assertThat(result.modelName()).isEqualTo("cohere-rerank-v2");
        assertThat(result.docs()).extracting(RetrievalDoc::chunkId).containsExactly("chunk-b", "chunk-a");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "401 | {}", "429 | {}", "503 | {}", "200 | {}", "200 | not json",
            "200 | {\"results\":[{\"index\":9,\"relevance_score\":0.8}]}"
    })
    void recordsTheLocalFallbackWhenCohereFails(int failedStatus, String failedBody) {
        status = failedStatus;
        body = failedBody;

        var result = service("fixture-key").rerankWithModel("query", DOCS, 2);

        assertThat(calls).hasValue(1);
        assertThat(result.modelName()).isEqualTo("local-rerank-fallback");
        assertThat(result.docs()).containsExactlyElementsOf(DOCS);
    }

    @Test
    void recordsTheLocalFallbackWithoutAKeyOrDocuments() {
        var withoutKey = service("").rerankWithModel("query", DOCS, 1);
        var withoutDocs = service("fixture-key").rerankWithModel("query", List.of(), 1);

        assertThat(withoutKey.modelName()).isEqualTo("local-rerank-fallback");
        assertThat(withoutKey.docs()).containsExactly(DOCS.getFirst());
        assertThat(withoutDocs.modelName()).isEqualTo("local-rerank-fallback");
        assertThat(withoutDocs.docs()).isEmpty();
        assertThat(calls).hasValue(0);
    }

    // The service reads its settings from environment variables.
    private CohereRerankService service(String apiKey) {
        CohereRerankService service = new CohereRerankService(new ObjectMapper());
        ReflectionTestUtils.setField(service, "apiKey", apiKey);
        ReflectionTestUtils.setField(service, "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        ReflectionTestUtils.setField(service, "maxRetries", 1);
        return service;
    }
}
