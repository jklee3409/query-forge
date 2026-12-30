package io.queryforge.backend.rag.embedding.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class DenseEmbeddingServiceTest {

    private static final String E5 = "intfloat/multilingual-e5-small";
    private static final String CLIENT_KEY = "QUERY_FORGE_DENSE_EMBEDDING_CLIENT";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PythonEmbeddingWorker worker = mock(PythonEmbeddingWorker.class);
    private final RuntimeEnvService environment = mock(RuntimeEnvService.class);
    private final DenseEmbeddingService service = new DenseEmbeddingService(null, objectMapper, worker, environment);

    @BeforeEach
    void setUp() {
        when(worker.enabled()).thenReturn(true);
        when(environment.getOrDefault(anyString(), anyString())).thenAnswer(call -> call.getArgument(1));
    }

    @Test
    void queryIsEmbeddedByPythonOnceAndThenCached() throws Exception {
        when(worker.embed(eq("filter order"), eq("hybrid"), eq(E5), any())).thenReturn(answer(E5, 384));

        List<Double> first = service.embedQuery("filter order", "hybrid", E5);
        List<Double> second = service.embedQuery("filter order", "hybrid", E5);

        assertThat(first).hasSize(384).isEqualTo(second);
        verify(worker, times(1)).embed(anyString(), anyString(), anyString(), any());
    }

    @Test
    void failureOrAnotherModelIsAnErrorInsteadOfAnotherVector() throws Exception {
        when(worker.embed(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IOException("worker stopped"))
                .thenReturn(answer("another-model", 384));

        assertThatThrownBy(() -> service.embedQuery("filter order", "hybrid", E5))
                .isInstanceOf(IllegalStateException.class).hasRootCauseMessage("worker stopped");
        assertThatThrownBy(() -> service.embedQuery("filter order", "hybrid", E5))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("model mismatch");
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring_ai", "spring-ai", " SPRING_AI "})
    void removedClientSettingIsReportedAtStartup(String client, CapturedOutput output) {
        when(environment.getOrDefault(eq(CLIENT_KEY), anyString())).thenReturn(client);

        service.warnAboutRemovedClient();

        assertThat(output).contains(CLIENT_KEY, "no longer supported");
    }

    @Test
    void nothingIsReportedWithoutTheRemovedSetting(CapturedOutput output) {
        service.warnAboutRemovedClient();

        assertThat(output).doesNotContain(CLIENT_KEY);
    }

    private ObjectNode answer(String model, int dimension) {
        ObjectNode answer = objectMapper.createObjectNode().put("model", model).put("fallback", false);
        ArrayNode embedding = answer.putArray("embedding");
        for (int index = 0; index < dimension; index++) {
            embedding.add(index / 384.0d);
        }
        return answer;
    }
}
