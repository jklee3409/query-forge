package io.queryforge.backend.agent.integration;

import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.queryforge.backend.agent.analysis.dto.ExperimentAnalysisDtos.StoredQueryResult;
import io.queryforge.backend.agent.analysis.repository.ExperimentReadRepository;
import io.queryforge.backend.agent.analysis.service.ExperimentAnalysisService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.mcp.server.common.autoconfigure.annotations.McpServerAnnotationScannerAutoConfiguration.ServerAnnotatedMethodBeanPostProcessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

import static io.queryforge.backend.agent.integration.ExperimentFixture.BASE;
import static io.queryforge.backend.agent.integration.ExperimentFixture.DATASET;
import static io.queryforge.backend.agent.integration.ExperimentFixture.TARGET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class ExperimentAnalysisIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private NamedParameterJdbcTemplate jdbcTemplate;

    @Autowired
    private ExperimentAnalysisService service;

    @MockitoSpyBean
    private ExperimentReadRepository repository;

    @MockitoBean(name = "llmJobExecutor")
    private ExecutorService executor;

    @BeforeEach
    void storeExperiments() {
        ExperimentFixture.store(jdbcTemplate);
    }

    @Test
    void mcpServerIsAbsentByDefault() throws Exception {
        assertThat(context.getBeansOfType(McpStatelessSyncServer.class)).isEmpty();
        assertThat(context.getBeansOfType(ServerAnnotatedMethodBeanPostProcessor.class)).isEmpty();
        assertThat(context.getBeansOfType(ChatModel.class)).isEmpty();
        mockMvc.perform(post("/mcp").contentType(APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
    }

    @Test
    void readsStoredResultsAndComparesThem() {
        StoredQueryResult stored = repository.findQueryResults(BASE).getFirst();
        assertThat(stored.rank()).isEqualTo(3);
        assertThat(stored.expectedChunkIds()).containsExactly("chk-1");
        assertThat(stored.retrievedChunkIds()).containsExactly("chk-9", "chk-1");

        var page = service.listExperiments(null, DATASET, 1);
        assertThat(page.items()).extracting("runId").containsExactly(TARGET);
        assertThat(page.totalCount()).isEqualTo(2);
        assertThat(page.truncated()).isTrue();
        assertThat(service.listExperiments(UUID.randomUUID(), null, 10).items()).isEmpty();

        var comparison = service.compare(BASE, TARGET, null);
        assertThat(comparison.settings().variables()).containsExactly("rewrite_threshold");
        assertThat(comparison.modes().getFirst().regressed()).isEqualTo(1);
        assertThat(service.listRegressedQueries(BASE, TARGET, null, 10).queries().items().getFirst().observations())
                .containsExactly("expected_chunk_missing");
    }

    @Test
    void marksResultsWhoseSampleWasRewrittenLater() {
        assertThat(repository.findQueryResults(BASE).getFirst().queryIsCurrent()).isTrue();

        update("UPDATE eval_samples SET user_query_ko = '다른 질문', user_query_en = '필터 순서'", Map.of());
        assertThat(repository.findQueryResults(BASE).getFirst().queryIsCurrent()).isTrue();

        update("UPDATE eval_samples SET user_query_en = NULL", Map.of());
        assertThat(repository.findQueryResults(BASE).getFirst().queryIsCurrent()).isFalse();
        assertThat(service.compare(BASE, TARGET, null).warnings()).extracting("code")
                .contains("expected_chunks_may_differ").doesNotContain("question_changed");
    }

    @Test
    void databaseRejectsWritesInsideTheService() {
        doAnswer(call -> update("UPDATE rag_test_run SET run_label = 'changed'", Map.of()))
                .when(repository).findExperiment(any());

        assertThatThrownBy(() -> service.getExperiment(BASE)).hasMessageContaining("read-only transaction");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rag_test_run WHERE run_label = 'changed'", Map.of(), Integer.class)).isZero();
    }

    private int update(String sql, Map<String, ?> parameters) {
        return jdbcTemplate.update(sql, new MapSqlParameterSource(parameters));
    }
}
