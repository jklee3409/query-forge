package io.queryforge.backend.rag.chat.integration;

import io.queryforge.backend.common.security.AdminMockMvc;
import io.queryforge.backend.rag.embedding.service.DenseEmbeddingService;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.Failure;
import io.queryforge.backend.rag.provider.chat.dto.ChatCompletionResult.FailureType;
import io.queryforge.backend.rag.provider.chat.dto.ChatTransport;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs the real service and every exception handler together. The corpus is empty, so nothing is sent to the reranker. */
@SpringBootTest
@AdminMockMvc
@Testcontainers(disabledWithoutDocker = true)
class ChatErrorResponseIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    );

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private ChatModelGateway chatModelGateway;

    @MockitoBean
    private DenseEmbeddingService denseEmbeddingService;

    private UUID domainId;

    @BeforeEach
    void findDomain() {
        jdbcTemplate.update("DELETE FROM chat_runtime_config");
        domainId = jdbcTemplate.queryForObject(
                "SELECT domain_id FROM tech_doc_domain WHERE domain_key = 'spring'", UUID.class);
    }

    @Test
    void unknownDomainIsNotFound() throws Exception {
        ask(UUID.randomUUID())
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("chat_domain_not_found"));
    }

    @Test
    void domainWithoutSavedConfigIsAConflict() throws Exception {
        ask(domainId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("chat_not_configured"));
    }

    @Test
    void disabledChatIsAConflict() throws Exception {
        saveConfig(false, "raw_only");

        ask(domainId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("chat_disabled"));
    }

    @Test
    void chatThatIsNotReadyListsWhatIsMissing() throws Exception {
        saveConfig(true, "selective_rewrite");

        ask(domainId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("chat_not_ready"))
                .andExpect(jsonPath("$.blockingReasons")
                        .value(hasItem("at least one source_gating_batch_id is required for rewrite-backed chat")));
        verifyNoInteractions(chatModelGateway);
    }

    @Test
    void providerFailureIsABadGateway() throws Exception {
        saveConfig(true, "raw_only");
        when(chatModelGateway.complete(any())).thenReturn(new ChatCompletionResult(
                null, null, ChatTransport.SPRING_AI, 1,
                new Failure(FailureType.HTTP_STATUS, 401, null, "API_KEY_INVALID")));

        ask(domainId)
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("answer_generation_failed"))
                .andExpect(content().string(not(containsString("401"))));
    }

    @Test
    void unexpectedFailureDoesNotExposeItsMessage() throws Exception {
        saveConfig(true, "raw_only");
        when(chatModelGateway.complete(any())).thenThrow(new IllegalStateException("failed at C:\\repo\\pipeline"));

        ask(domainId)
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("chat_failed"))
                .andExpect(content().string(not(containsString("pipeline"))));
    }

    private void saveConfig(boolean enabled, String mode) {
        jdbcTemplate.update("INSERT INTO chat_runtime_config (domain_id, enabled, mode) VALUES (?, ?, ?)",
                domainId, enabled, mode);
    }

    private ResultActions ask(UUID domainId) throws Exception {
        return mockMvc.perform(post("/api/chat/ask")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"query": "필터 체인 순서가 궁금해요", "domainId": "%s"}
                        """.formatted(domainId)));
    }
}
