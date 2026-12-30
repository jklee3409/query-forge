package io.queryforge.backend.rag.experiment.command.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.queryforge.backend.admin.pipeline.configuration.AdminPipelineProperties;
import io.queryforge.backend.common.security.model.AccessCredentials;
import io.queryforge.backend.rag.experiment.command.dto.ExperimentCommandDtos;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
@Slf4j
public class ExperimentPipelineService {

    private static final Set<String> ALLOWED_COMMANDS = Set.of(
            "generate-queries",
            "gate-queries",
            "build-memory",
            "materialize-chunk-embeddings",
            "eval-retrieval",
            "eval-answer"
    );
    private final AdminPipelineProperties properties;
    private final ObjectMapper objectMapper;
    private final AccessCredentials accessCredentials;
    private final Map<String, Process> runningProcesses = new ConcurrentHashMap<>();

    public ExperimentCommandDtos.ExperimentCommandResponse run(ExperimentCommandDtos.ExperimentCommandRequest request) {
        return run(request, null);
    }

    public ExperimentCommandDtos.ExperimentCommandResponse run(ExperimentCommandDtos.ExperimentCommandRequest request, String executionKey) {
        return run(request, executionKey, null);
    }

    public ExperimentCommandDtos.ExperimentCommandResponse run(
            ExperimentCommandDtos.ExperimentCommandRequest request, String executionKey, UUID retrievalRunId
    ) {
        String command = normalizedCommand(request.command());
        if (!ALLOWED_COMMANDS.contains(command)) {
            throw new IllegalArgumentException("unsupported command: " + request.command());
        }
        if (retrievalRunId != null && !"eval-answer".equals(command)) {
            throw new IllegalArgumentException("retrievalRunId is only supported for eval-answer");
        }
        String experiment = request.experiment() == null || request.experiment().isBlank()
                ? "exp4"
                : request.experiment().trim();

        Path repoRoot = resolveRepoRoot();
        List<String> commandLine = new ArrayList<>(List.of(
                properties.pythonCommand(),
                repoRoot.resolve("pipeline/cli.py").normalize().toString(),
                command,
                "--experiment",
                experiment
        ));
        if (retrievalRunId != null) {
            commandLine.add("--retrieval-run-id");
            commandLine.add(retrievalRunId.toString());
        }

        ProcessBuilder processBuilder = new ProcessBuilder(commandLine)
                .directory(repoRoot.toFile());
        applyDotEnvForProcess(processBuilder, repoRoot);
        String normalizedExecutionKey = normalizeExecutionKey(executionKey);
        if (normalizedExecutionKey != null) {
            // The execution key is the job ID. The pipeline links its LLM usage to the job.
            processBuilder.environment().put("QUERY_FORGE_LLM_JOB_ID", normalizedExecutionKey);
        }
        // The evaluation commands call this backend back.
        processBuilder.environment().put("QUERY_FORGE_PIPELINE_TOKEN", accessCredentials.pipelineToken());
        try {
            Process process = processBuilder.start();
            if (normalizedExecutionKey != null) {
                runningProcesses.put(normalizedExecutionKey, process);
            }
            CompletableFuture<String> stdoutFuture = CompletableFuture.supplyAsync(
                    () -> readStream(process.getInputStream())
            );
            CompletableFuture<String> stderrFuture = CompletableFuture.supplyAsync(
                    () -> readStream(process.getErrorStream())
            );
            long timeoutSeconds = Math.max(60L, properties.experimentCommandTimeoutSeconds());
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                destroyProcess(process);
                String stdout = stdoutFuture.join();
                String stderr = stderrFuture.join();
                String timeoutMessage = "command timed out after " + timeoutSeconds + " seconds";
                JsonNode summary = parseSummary(stdout);
                return new ExperimentCommandDtos.ExperimentCommandResponse(
                        command,
                        experiment,
                        124,
                        summary,
                        trim(stdout),
                        trim(timeoutMessage + System.lineSeparator() + stderr)
                );
            }
            int exitCode = process.exitValue();
            String stdout = stdoutFuture.join();
            String stderr = stderrFuture.join();
            JsonNode summary = parseSummary(stdout);
            return new ExperimentCommandDtos.ExperimentCommandResponse(
                    command,
                    experiment,
                    exitCode,
                    summary,
                    trim(stdout),
                    trim(stderr)
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("failed to run experiment command", exception);
        } catch (CompletionException exception) {
            throw new IllegalStateException("failed to read experiment command output", exception);
        } catch (IOException exception) {
            throw new IllegalStateException("failed to run experiment command", exception);
        } finally {
            if (normalizedExecutionKey != null) {
                runningProcesses.remove(normalizedExecutionKey);
            }
        }
    }

    public boolean cancelRunningCommand(String executionKey) {
        String normalizedExecutionKey = normalizeExecutionKey(executionKey);
        if (normalizedExecutionKey == null) {
            return false;
        }
        Process process = runningProcesses.get(normalizedExecutionKey);
        if (process == null) {
            return false;
        }
        destroyProcess(process);
        return true;
    }

    private void applyDotEnvForProcess(ProcessBuilder processBuilder, Path repoRoot) {
        Path envPath = repoRoot.resolve(".env").normalize();
        if (!Files.exists(envPath)) {
            return;
        }
        Map<String, String> env = processBuilder.environment();
        try {
            for (String rawLine : Files.readAllLines(envPath, StandardCharsets.UTF_8)) {
                String line = rawLine == null ? "" : rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int separator = line.indexOf('=');
                if (separator <= 0) {
                    continue;
                }
                String key = line.substring(0, separator).trim();
                if (key.isEmpty()) {
                    continue;
                }
                String existing = env.get(key);
                if (existing != null && !existing.isBlank()) {
                    continue;
                }
                String value = line.substring(separator + 1).trim();
                if ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                }
                env.put(key, value);
            }
        } catch (IOException exception) {
            log.warn("failed to load .env for experiment subprocess: {}", envPath, exception);
        }
    }

    public JsonNode latestReport(String type) {
        String normalizedType = type == null ? "retrieval" : type.toLowerCase(Locale.ROOT);
        String prefix = normalizedType.startsWith("answer") ? "answer_summary_" : "retrieval_summary_";
        Path reportsRoot = resolveRepoRoot().resolve("data/reports");
        try {
            if (!Files.exists(reportsRoot)) {
                return objectMapper.createObjectNode();
            }
            Path latest;
            try (Stream<Path> paths = Files.list(reportsRoot)) {
                latest = paths
                        .filter(path -> path.getFileName().toString().startsWith(prefix))
                        .filter(path -> path.getFileName().toString().endsWith(".json"))
                        .max(Comparator.comparingLong(path -> path.toFile().lastModified()))
                        .orElse(null);
            }
            if (latest == null) {
                return objectMapper.createObjectNode();
            }
            return objectMapper.readTree(Files.readString(latest, StandardCharsets.UTF_8));
        } catch (IOException exception) {
            throw new IllegalStateException("failed to read report file", exception);
        }
    }

    private String normalizedCommand(String command) {
        if (command == null) {
            return "";
        }
        return command.trim().toLowerCase(Locale.ROOT);
    }

    private JsonNode parseSummary(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return objectMapper.createObjectNode();
        }
        String trimmed = stdout.trim();
        try {
            return objectMapper.readTree(trimmed);
        } catch (Exception ignored) {
        }
        int jsonStart = trimmed.indexOf('{');
        int jsonEnd = trimmed.lastIndexOf('}');
        if (jsonStart >= 0 && jsonEnd > jsonStart) {
            String candidate = trimmed.substring(jsonStart, jsonEnd + 1);
            try {
                return objectMapper.readTree(candidate);
            } catch (Exception ignored) {
            }
        }
        ObjectNode fallback = objectMapper.createObjectNode();
        fallback.put("raw_stdout", trim(stdout));
        return fallback;
    }

    private String readStream(InputStream inputStream) {
        try (InputStream stream = inputStream) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("failed to read process output stream", exception);
        }
    }

    private void destroyProcess(Process process) {
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private String normalizeExecutionKey(String executionKey) {
        if (executionKey == null) {
            return null;
        }
        String normalized = executionKey.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private String trim(String text) {
        if (text == null) {
            return "";
        }
        String normalized = text.trim();
        if (normalized.length() <= 4000) {
            return normalized;
        }
        return normalized.substring(normalized.length() - 4000);
    }

    private Path resolveRepoRoot() {
        Path configured = Path.of(properties.repoRoot()).toAbsolutePath().normalize();
        if (Files.exists(configured.resolve("pipeline/cli.py"))) {
            return configured;
        }
        Path parent = configured.getParent();
        if (parent != null && Files.exists(parent.resolve("pipeline/cli.py"))) {
            return parent;
        }
        throw new IllegalStateException("Failed to resolve repository root containing pipeline/cli.py");
    }
}
