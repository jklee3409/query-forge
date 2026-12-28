package io.queryforge.backend.admin.pipeline.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.admin.pipeline.execution.dto.PipelineExecutionDtos.CommandRequest;
import io.queryforge.backend.admin.pipeline.execution.dto.PipelineExecutionDtos.CommandResult;
import io.queryforge.backend.admin.pipeline.execution.service.PipelineCommandRunner;
import io.queryforge.backend.admin.pipeline.source.dto.SourceRegistration;
import io.queryforge.backend.admin.pipeline.source.service.SourceCatalogService;
import io.queryforge.backend.rag.runtime.configuration.service.ChatRuntimeConfigService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "query-forge.admin.pipeline.logs-dir=backend/build/test-pipeline/logs",
        "query-forge.admin.pipeline.registered-source-dir=backend/build/test-pipeline/sources",
        "query-forge.admin.pipeline.artifact-store-dir=backend/build/test-pipeline/artifacts",
        "query-forge.admin.pipeline.raw-output-path=backend/build/test-pipeline/raw.jsonl",
        "query-forge.admin.pipeline.sections-output-path=backend/build/test-pipeline/sections.jsonl",
        "query-forge.admin.pipeline.chunks-output-path=backend/build/test-pipeline/chunks.jsonl",
        "query-forge.admin.pipeline.glossary-output-path=backend/build/test-pipeline/glossary.jsonl"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Sql(scripts = "/sql/corpus_cleanup.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@Sql(scripts = "/sql/corpus_cleanup.sql", executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
class PipelineAdminIntegrationTest {

    private static final String EMBEDDING_MODEL = "intfloat/multilingual-e5-small";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    )
            .withDatabaseName("query_forge_test")
            .withUsername("query_forge")
            .withPassword("query_forge");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SourceCatalogService sourceCatalogService;

    @Autowired
    private ChatRuntimeConfigService chatConfigService;

    @Test
    void fullIngestRunCreatesAndCompletesSteps() throws Exception {
        MvcResult startResult = mockMvc.perform(post("/api/admin/pipeline/full-ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sourceIds": ["spring-framework-reference"],
                                  "createdBy": "test-admin"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runStatus").value("queued"))
                .andReturn();

        JsonNode startPayload = objectMapper.readTree(startResult.getResponse().getContentAsString());
        String runId = startPayload.path("runId").asText();

        JsonNode runDetail = awaitRunCompletion(runId);
        assertThat(runDetail.at("/run/runStatus").asText()).isEqualTo("warning");
        assertThat(runDetail.path("steps")).hasSize(5);
        assertThat(runDetail.at("/steps/0/stepStatus").asText()).isEqualTo("success");
        assertThat(runDetail.at("/steps/1/stepStatus").asText()).isEqualTo("success");
        assertThat(runDetail.at("/steps/2/stepStatus").asText()).isEqualTo("success");
        assertThat(runDetail.at("/steps/3/stepStatus").asText()).isEqualTo("warning");
        assertThat(runDetail.at("/steps/3/metricsJson/reason").asText()).isEqualTo("already_current");
        assertThat(runDetail.at("/steps/4/stepStatus").asText()).isEqualTo("success");
        String repoRoot = detectRepoRoot().toString();
        assertThat(runDetail.at("/steps/0/stdoutLogPath").asText())
                .startsWith(repoRoot)
                .contains("collect.stdout.log");
        assertThat(runDetail.at("/steps/0/outputArtifactPath").asText()).startsWith(repoRoot);

        mockMvc.perform(get("/api/admin/pipeline/runs/{runId}/logs", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps.length()").value(5))
                .andExpect(jsonPath("$.steps[0].stdout").value(org.hamcrest.Matchers.containsString("collect-docs")));
    }

    @Test
    void registeredSiteIsEmbeddedAndSearchableAfterRetry() throws Exception {
        UUID domainId = registerSite("sample-docs");
        try {
            JsonNode failed = awaitRunCompletion(startFullIngest(domainId));
            assertThat(failed.at("/run/runStatus").asText()).isEqualTo("failed");
            assertThat(stepStatuses(failed)).containsExactly(
                    "collect:success", "normalize:success", "chunk:success", "import:success", "embed:failed");
            assertThat(chatConfigService.getConfig(domainId).retrievalBackend()).isEqualTo("local");

            JsonNode retried = awaitRunCompletion(objectMapper.readTree(mockMvc.perform(
                            post("/api/admin/pipeline/runs/{runId}/retry", failed.at("/run/runId").asText()))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("runId").asText());
            assertThat(stepStatuses(retried)).containsExactly(
                    "collect:warning", "normalize:success", "chunk:success", "import:success", "embed:success");
            assertThat(retried.at("/steps/0/commandLine").asText())
                    .contains("--resume-from", failed.at("/run/runId").asText(), "spring_docs_raw.jsonl");
            var config = chatConfigService.getConfig(domainId);
            assertThat(config.mode()).isEqualTo("raw_only");
            assertThat(config.retrievalBackend()).isEqualTo("db_ann");
            assertThat(config.denseEmbeddingModel()).isEqualTo(EMBEDDING_MODEL);

            jdbcTemplate.update("UPDATE chat_runtime_config SET retrieval_backend = 'local' WHERE domain_id = ?", domainId);
            JsonNode unchanged = awaitRunCompletion(startFullIngest(domainId));
            assertThat(unchanged.at("/steps/0/commandLine").asText()).doesNotContain("--resume-from");
            assertThat(stepStatuses(unchanged)).last().isEqualTo("embed:success");
            assertThat(chatConfigService.getConfig(domainId).retrievalBackend()).isEqualTo("local");
        } finally {
            Files.deleteIfExists(Path.of("build/test-pipeline/sources/sample-docs.yaml"));
        }
    }

    private List<String> stepStatuses(JsonNode run) {
        List<String> statuses = new ArrayList<>();
        run.path("steps").forEach(step -> statuses.add(step.path("stepName").asText() + ":" + step.path("stepStatus").asText()));
        return statuses;
    }

    private String startFullIngest(UUID domainId) throws Exception {
        return objectMapper.readTree(mockMvc.perform(post("/api/admin/pipeline/full-ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domainId\": \"%s\"}".formatted(domainId)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("runId").asText();
    }

    /** 가짜 실행기는 DB에 쓰지 않으므로 적재와 색인이 끝난 청크를 미리 넣어 둔다. */
    private UUID registerSite(String sourceId) {
        sourceCatalogService.registerSource(SourceRegistration.builder()
                .sourceId(sourceId).productName(sourceId).enabled(true).maxPages(10)
                .startUrls(List.of("https://docs.example.com/")).allowPrefixes(List.of("https://docs.example.com/"))
                .denyUrlPatterns(List.of()).build());
        UUID domainId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO tech_doc_domain (domain_id, domain_key, display_name) VALUES (?, 'sample', 'Sample')", domainId);
        jdbcTemplate.update("INSERT INTO tech_doc_domain_method_policy (domain_id, method_code, enabled, default_query_language) VALUES (?, 'A', TRUE, 'ko')", domainId);
        jdbcTemplate.update("INSERT INTO tech_doc_domain_source (domain_id, source_id, active) VALUES (?, ?, TRUE)", domainId, sourceId);
        jdbcTemplate.update("INSERT INTO corpus_runs (run_id, run_type, run_status, trigger_type) VALUES (?, 'import', 'success', 'manual')", runId);
        jdbcTemplate.update("""
                INSERT INTO corpus_documents (document_id, source_id, product_name, canonical_url, title, raw_checksum,
                    cleaned_checksum, raw_text, cleaned_text, content_type, domain_id)
                VALUES ('doc_site', ?, 'sample', 'https://docs.example.com/', 'T', 'a', 'a', 'x', 'x', 'html', ?)
                """, sourceId, domainId);
        jdbcTemplate.update("""
                INSERT INTO corpus_chunks (chunk_id, document_id, chunk_index_in_document, chunk_index_in_section,
                    section_path_text, chunk_text, char_len, token_len, product_name, content_checksum, import_run_id, domain_id)
                VALUES ('chk_site', 'doc_site', 0, 0, 'S', 'text', 4, 1, 'sample', 'a', ?, ?)
                """, runId, domainId);
        jdbcTemplate.update("""
                INSERT INTO chunk_embeddings (chunk_id, embedding_model, embedding_dim, embedding)
                VALUES ('chk_site', ?, 384, CAST('[' || array_to_string(array_fill(0.1::float8, ARRAY[384]), ',') || ']' AS halfvec))
                """, EMBEDDING_MODEL);
        return domainId;
    }

    private JsonNode awaitRunCompletion(String runId) throws Exception {
        for (int attempt = 0; attempt < 40; attempt++) {
            MvcResult result = mockMvc.perform(get("/api/admin/pipeline/runs/{runId}", runId))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode payload = objectMapper.readTree(result.getResponse().getContentAsString());
            String runStatus = payload.path("run").path("runStatus").asText();
            if (List.of("success", "warning", "failed", "cancelled").contains(runStatus)) {
                return payload;
            }
            Thread.sleep(150L);
        }
        throw new AssertionError("Run did not reach a terminal status in time.");
    }

    private Path detectRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        if (Files.exists(current.resolve("pipeline/cli.py"))) {
            return current;
        }
        Path parent = current.getParent();
        if (parent != null && Files.exists(parent.resolve("pipeline/cli.py"))) {
            return parent;
        }
        throw new AssertionError("Failed to detect query-forge repo root for integration test.");
    }

    @TestConfiguration
    static class StubPipelineRunnerConfiguration {

        @Bean
        @Primary
        PipelineCommandRunner pipelineCommandRunner() {
            return new PipelineCommandRunner() {
                private final AtomicInteger embedRuns = new AtomicInteger();
                private final String siteContentHash = UUID.randomUUID().toString();
                private volatile String documentId;

                @Override
                public CommandResult run(CommandRequest request, ProcessObserver observer) throws java.io.IOException {
                    observer.onStart(ProcessHandle.current());
                    Files.createDirectories(request.stdoutPath().getParent());
                    Files.createDirectories(request.stderrPath().getParent());
                    List<String> command = request.command();
                    String subCommand = command.get(2);
                    switch (subCommand) {
                        case "collect-docs" -> Files.writeString(outputPath(command, "--output"), """
                                {"document_id":"%s","source_id":"%s","content_hash":"%s"}
                                """.formatted(startDocument(command), optionValue(command, "--source-id"), contentHash(command)));
                        case "preprocess" -> Files.writeString(outputPath(command, "--output"), """
                                {"document_id":"%s","section_id":"sec_fixture","cleaned_text":"Fixture"}
                                """.formatted(documentId));
                        case "chunk-docs" -> {
                            Files.writeString(outputPath(command, "--output-chunks"), """
                                    {"document_id":"%s","chunk_id":"chk_fixture","content":"Fixture"}
                                    """.formatted(documentId));
                            Files.writeString(outputPath(command, "--output-glossary"), "");
                        }
                        default -> { }
                    }
                    boolean failed = "embed-domain-chunks".equals(subCommand) && embedRuns.getAndIncrement() == 0;
                    Files.writeString(
                            request.stdoutPath(),
                            new ObjectMapper().writeValueAsString(Map.of(
                                    "step", subCommand,
                                    "total_chunks", 1,
                                    "embedding_model", EMBEDDING_MODEL,
                                    "output_path", request.stdoutPath().toString()
                            )),
                            StandardCharsets.UTF_8
                    );
                    Files.writeString(request.stderrPath(), "", StandardCharsets.UTF_8);
                    return new CommandResult(
                            failed ? 1 : 0,
                            request.command(),
                            Files.readString(request.stdoutPath(), StandardCharsets.UTF_8),
                            "",
                            request.stdoutPath(),
                            request.stderrPath(),
                            ProcessHandle.current(),
                            Instant.now()
                    );
                }

                @Override
                public boolean cancel(ProcessHandle processHandle) {
                    return true;
                }

                private Path outputPath(List<String> command, String option) {
                    return Path.of(optionValue(command, option));
                }

                private String optionValue(List<String> command, String option) {
                    return command.get(command.indexOf(option) + 1);
                }

                private String startDocument(List<String> command) {
                    documentId = "doc_" + optionValue(command, "--source-id");
                    return documentId;
                }

                /** 등록한 사이트는 다시 수집해도 내용이 같다. */
                private String contentHash(List<String> command) {
                    return "sample-docs".equals(optionValue(command, "--source-id")) ? siteContentHash : optionValue(command, "--run-id");
                }
            };
        }
    }
}
