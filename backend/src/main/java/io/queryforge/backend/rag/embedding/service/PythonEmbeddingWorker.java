package io.queryforge.backend.rag.embedding.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.embedding.configuration.EmbeddingWorkerProperties;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 임베딩 모델을 올린 Python 프로세스 하나를 띄워 두고 질문을 차례로 보낸다.
 *
 * <p>프로세스는 표준 입력이 닫히면 끝나므로 앱이 비정상 종료돼도 남지 않는다. 쓰지 않는 동안에는 프로세스가
 * 스스로 끝나고, 다음 질문이 오면 다시 띄운다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PythonEmbeddingWorker {

    private static final int MAX_ERROR_CHARS = 1000;

    private final EmbeddingWorkerProperties properties;
    private final ObjectMapper objectMapper;
    private volatile Worker worker;
    private volatile boolean closed;
    private long lastRequestId;

    public boolean enabled() {
        return properties.enabled();
    }

    /**
     * @param launcher Python 인자를 받아 실행할 프로세스를 만든다
     */
    public synchronized JsonNode embed(
            String query,
            String retrieverMode,
            String model,
            Function<List<String>, ProcessBuilder> launcher
    ) throws IOException, InterruptedException {
        long requestId = ++lastRequestId;
        String request = objectMapper.writeValueAsString(objectMapper.createObjectNode()
                .put("id", requestId)
                .put("query", query)
                .put("retriever_mode", retrieverMode)
                .put("model", model));
        // 한가해서 끝났거나 갑자기 죽은 프로세스는 한 번만 다시 띄운다.
        Optional<String> answer = send(request, launcher);
        if (answer.isEmpty()) {
            answer = send(request, launcher);
        }
        JsonNode response = objectMapper.readTree(answer.orElseThrow(
                () -> new IllegalStateException("dense query embedding failed: worker exited")));
        if (response.path("id").asLong() != requestId) {
            stop(worker);
            throw new IllegalStateException("dense query embedding failed: response does not match the request");
        }
        if (response.hasNonNull("error")) {
            throw new IllegalStateException("dense query embedding failed: " + response.path("error").asText());
        }
        return response;
    }

    /** 프로세스가 응답 없이 끝났으면 빈 값을 돌려준다. */
    private Optional<String> send(String request, Function<List<String>, ProcessBuilder> launcher)
            throws IOException, InterruptedException {
        Worker current = worker;
        if (current == null || !current.process.isAlive()) {
            current = start(launcher);
        }
        try {
            current.process.getOutputStream().write((request + "\n").getBytes(StandardCharsets.UTF_8));
            current.process.getOutputStream().flush();
        } catch (IOException exception) {
            stop(current);
            return Optional.empty();
        }
        Duration timeout = current.answered ? properties.requestTimeout() : properties.startTimeout();
        Optional<String> line;
        try {
            line = current.responses.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            // 늦게 도착한 응답이 다음 질문의 응답으로 읽히지 않게 한다.
            stop(current);
            throw exception;
        }
        if (line == null) {
            stop(current);
            throw new IllegalStateException("dense query embedding timed out after " + timeout.toSeconds() + "s");
        }
        if (line.isEmpty()) {
            log.warn("Embedding worker exited before answering: {}", current.errorTail());
            stop(current);
        }
        current.answered = true;
        return line;
    }

    private Worker start(Function<List<String>, ProcessBuilder> launcher) throws IOException {
        Worker started = new Worker(launcher.apply(List.of(
                "-m",
                "pipeline.common.embedding_worker",
                "--idle-seconds",
                String.valueOf(properties.idleTimeout().toSeconds())
        )).start());
        worker = started;
        if (closed) {
            stop(started);
            throw new IllegalStateException("dense query embedding failed: application is shutting down");
        }
        readLines(started.process.getInputStream(), started, line -> started.responses.add(Optional.of(line)));
        readLines(started.process.getErrorStream(), started, started::appendError);
        log.info("Embedding worker started: pid={}", started.process.pid());
        return started;
    }

    private void readLines(InputStream stream, Worker owner, Consumer<String> consumer) {
        Thread reader = new Thread(() -> {
            try (var lines = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    consumer.accept(line);
                }
            } catch (IOException exception) {
                log.debug("Embedding worker stream closed: {}", exception.getMessage());
            } finally {
                if (stream == owner.process.getInputStream()) {
                    owner.responses.add(Optional.empty());
                }
            }
        }, "embedding-worker-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /** 가상환경의 python은 실제 python을 자식으로 띄우므로 자식까지 끝낸다. */
    private void stop(Worker target) {
        if (target == null) {
            return;
        }
        if (worker == target) {
            worker = null;
        }
        target.process.descendants().forEach(ProcessHandle::destroyForcibly);
        target.process.destroyForcibly();
    }

    @PreDestroy
    void close() throws InterruptedException {
        closed = true;
        Worker current = worker;
        if (current != null) {
            stop(current);
            current.process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static final class Worker {
        private final Process process;
        private final BlockingQueue<Optional<String>> responses = new LinkedBlockingQueue<>();
        private final StringBuffer errors = new StringBuffer();
        private volatile boolean answered;

        private Worker(Process process) {
            this.process = process;
        }

        private void appendError(String line) {
            errors.append(line).append('\n');
            errors.delete(0, Math.max(0, errors.length() - MAX_ERROR_CHARS));
        }

        private String errorTail() {
            return errors.toString().trim();
        }
    }
}
