package io.queryforge.backend.rag.embedding.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.embedding.configuration.EmbeddingWorkerProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Python 대신 같은 방식으로 답하는 Java 프로세스를 띄운다. */
class PythonEmbeddingWorkerTest {

    /** 전체 클래스 경로는 Windows의 명령 길이 제한을 넘는다. */
    private static final String FAKE_WORKER_CLASSPATH = Stream.of(
                    FakeWorker.class, ObjectMapper.class, JsonFactory.class, JsonProperty.class)
            .map(type -> new File(type.getProtectionDomain().getCodeSource().getLocation().getPath()).getPath())
            .collect(Collectors.joining(File.pathSeparator));

    private final List<List<String>> starts = new ArrayList<>();
    private final PythonEmbeddingWorker worker = new PythonEmbeddingWorker(
            new EmbeddingWorkerProperties(true, Duration.ofSeconds(20), Duration.ofSeconds(1), Duration.ofMinutes(10)),
            new ObjectMapper()
    );

    @AfterEach
    void stopWorker() throws Exception {
        worker.close();
    }

    @Test
    void oneProcessAnswersEveryQuestion() throws Exception {
        long first = ask("첫 번째 질문").path("pid").asLong();

        assertThat(ask("두 번째 질문").path("pid").asLong()).isEqualTo(first);
        assertThat(ask("한국어 질문").path("query").asText()).isEqualTo("한국어 질문");
        assertThat(starts).containsExactly(
                List.of("-m", "pipeline.common.embedding_worker", "--idle-seconds", "600"));
    }

    @Test
    void concurrentQuestionsGetTheirOwnAnswers() {
        var answers = new ConcurrentLinkedQueue<Boolean>();
        IntStream.range(0, 40).parallel().forEach(index -> {
            try {
                answers.add(("q" + index).equals(ask("q" + index).path("query").asText()));
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });

        assertThat(answers).hasSize(40).containsOnly(true);
        assertThat(starts).hasSize(1);
    }

    @Test
    void exitedProcessIsStartedAgain() throws Exception {
        long first = ask("질문").path("pid").asLong();
        ProcessHandle.of(first).ifPresent(ProcessHandle::destroyForcibly);

        assertThat(ask("질문").path("pid").asLong()).isNotEqualTo(first);
        assertThat(starts).hasSize(2);
    }

    @Test
    void processThatKeepsDyingFailsAfterOneRestart() {
        assertThatThrownBy(() -> ask("exit")).isInstanceOf(IllegalStateException.class).hasMessageContaining("worker exited");
        assertThat(starts).hasSize(2);
    }

    @Test
    void slowAnswerTimesOutAndIsNotUsedForTheNextQuestion() throws Exception {
        long first = ask("질문").path("pid").asLong();

        assertThatThrownBy(() -> ask("sleep")).hasMessageContaining("timed out");
        assertThat(ask("다음 질문").path("query").asText()).isEqualTo("다음 질문");
        assertThat(isAlive(first)).isFalse();
    }

    @Test
    void errorAnswerIsReportedWithoutRestart() throws Exception {
        ask("질문");

        assertThatThrownBy(() -> ask("error")).hasMessageContaining("dense query embedding failed: broken");
        assertThat(starts).hasSize(1);
    }

    @Test
    void closingStopsTheProcessAndDoesNotStartAnother() throws Exception {
        long pid = ask("질문").path("pid").asLong();

        worker.close();

        assertThat(isAlive(pid)).isFalse();
        assertThatThrownBy(() -> ask("질문")).hasMessageContaining("shutting down");
    }

    private boolean isAlive(long pid) throws Exception {
        var process = ProcessHandle.of(pid);
        if (process.isPresent()) {
            process.get().onExit().get(5, TimeUnit.SECONDS);
        }
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private JsonNode ask(String query) throws Exception {
        return worker.embed(query, "hybrid", "model", arguments -> {
            starts.add(arguments);
            return new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", FAKE_WORKER_CLASSPATH,
                    FakeWorker.class.getName()
            );
        });
    }

    static class FakeWorker {
        public static void main(String[] args) throws Exception {
            var mapper = new ObjectMapper();
            var requests = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            for (String line = requests.readLine(); line != null; line = requests.readLine()) {
                JsonNode request = mapper.readTree(line);
                String query = request.path("query").asText();
                if ("exit".equals(query)) {
                    System.exit(1);
                }
                if ("sleep".equals(query)) {
                    Thread.sleep(10_000);
                }
                var response = mapper.createObjectNode()
                        .put("id", request.path("id").asLong())
                        .put("pid", ProcessHandle.current().pid())
                        .put("query", query);
                if ("error".equals(query)) {
                    response.put("error", "broken");
                }
                System.out.write((mapper.writeValueAsString(response) + "\n").getBytes(StandardCharsets.UTF_8));
                System.out.flush();
            }
        }
    }
}
