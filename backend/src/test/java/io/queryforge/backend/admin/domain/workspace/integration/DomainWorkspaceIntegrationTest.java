package io.queryforge.backend.admin.domain.workspace.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class DomainWorkspaceIntegrationTest {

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

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void chatUsesCatalogDefaultsUntilDomainSettingsAreSaved() throws Exception {
        var domain = mockMvc.perform(post("/api/admin/domains")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "domainKey": "chat-execution-settings-test",
                                  "displayName": "Chat Settings Contract",
                                  "primaryLanguage": "ko",
                                  "sourceLanguage": "en"
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String domainId = objectMapper.readTree(domain.getResponse().getContentAsString())
                .at("/domain/domainId").asText();
        var catalog = mockMvc.perform(get("/api/admin/console/runtime/options"))
                .andExpect(status().isOk())
                .andReturn();
        int defaultTopK = objectMapper.readTree(catalog.getResponse().getContentAsString())
                .at("/defaultParameterRanges/retrieval_top_k/defaultValue").asInt();

        mockMvc.perform(get("/api/chat/config").param("domain_id", domainId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retrievalTopK").value(defaultTopK))
                .andExpect(jsonPath("$.executionSettings").doesNotExist());

        mockMvc.perform(put("/api/admin/chat/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"domainId":"%s", "mode":"raw_only", "retrievalTopK":12, "rewriteThreshold":0}
                                """.formatted(domainId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retrievalTopK").value(12))
                .andExpect(jsonPath("$.rewriteThreshold").value(0.0));

        mockMvc.perform(get("/api/chat/config").param("domain_id", domainId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retrievalTopK").value(12))
                .andExpect(jsonPath("$.rewriteThreshold").value(0.0));
    }

    @Test
    void workspaceRoutesReturnIdentityMembershipAndPolicyAfterMutations() throws Exception {
        String domainKey = "workspace-contract-test";
        String sourceId = "workspace-contract-source";
        MvcResult result = mockMvc.perform(post("/api/admin/domains")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "domainKey": "workspace-contract-test",
                                  "displayName": "Workspace Contract",
                                  "primaryLanguage": "ko",
                                  "sourceLanguage": "en",
                                  "metadata": {"category": "technical"}
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.domain.domainKey").value(domainKey))
                .andExpect(jsonPath("$.sources").isEmpty())
                .andExpect(jsonPath("$.methodPolicies[*].methodCode", contains("A", "B", "C", "D", "E")))
                .andExpect(jsonPath("$.methodPolicies[*].defaultQueryLanguage", contains("ko", "ko", "ko", "ko", "en")))
                .andReturn();
        UUID domainId = UUID.fromString(objectMapper.readTree(result.getResponse().getContentAsString())
                .at("/domain/domainId").asText());

        jdbcTemplate.update("""
                INSERT INTO corpus_sources (source_id, source_type, product_name, source_name, base_url)
                VALUES (?, 'html', 'Workspace Contract', 'Workspace Source', 'https://example.com/docs')
                """, sourceId);

        mockMvc.perform(get("/api/admin/domains"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].domainKey", hasItem(domainKey)));

        mockMvc.perform(patch("/api/admin/domains/{domainRef}", domainKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"displayName": "Updated Workspace"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.domain.displayName").value("Updated Workspace"))
                .andExpect(jsonPath("$.domain.metadata.category").value("technical"))
                .andExpect(jsonPath("$.methodPolicies[0].metadata.origin").value("domain-created"));

        mockMvc.perform(post("/api/admin/domains/{domainRef}/sources", domainId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceId": "workspace-contract-source"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.domain.sourceCount").value(1))
                .andExpect(jsonPath("$.sources[0].sourceId").value(sourceId))
                .andExpect(jsonPath("$.sources[0].sourceRole").value("primary"))
                .andExpect(jsonPath("$.methodPolicies[0].methodCode").value("A"));
        assertThat(sourceDomain(sourceId)).isEqualTo(domainId);

        mockMvc.perform(get("/api/admin/domains/{domainRef}", domainKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.domain.domainId").value(domainId.toString()))
                .andExpect(jsonPath("$.sources[0].active").value(true))
                .andExpect(jsonPath("$.methodPolicies[0].defaultQueryLanguage").value("ko"));

        mockMvc.perform(get("/api/admin/domains/{domainRef}/summary", domainKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.domainId").value(domainId.toString()))
                .andExpect(jsonPath("$.sourceCount").value(1));

        mockMvc.perform(delete("/api/admin/domains/{domainRef}/sources/{sourceId}", domainKey, sourceId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.domain.sourceCount").value(0))
                .andExpect(jsonPath("$.sources").isEmpty())
                .andExpect(jsonPath("$.methodPolicies[0].methodCode").value("A"));
        assertThat(sourceDomain(sourceId)).isNull();
    }

    @Test
    void koreanDocumentsGetTheMethodsForKoreanSources() throws Exception {
        createDomain("korean-docs", "ko")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.methodPolicies[*].methodCode", contains("F", "G")))
                .andExpect(jsonPath("$.methodPolicies[*].defaultQueryLanguage", contains("en", "ko")));
    }

    @Test
    void rejectsDocumentLanguagesWithoutAGenerationMethod() throws Exception {
        createDomain("french-docs", "fr").andExpect(status().isBadRequest());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tech_doc_domain WHERE domain_key = 'french-docs'", Integer.class)).isZero();
    }

    private ResultActions createDomain(String domainKey, String sourceLanguage) throws Exception {
        return mockMvc.perform(post("/api/admin/domains")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"domainKey":"%s", "displayName":"Language", "primaryLanguage":"ko", "sourceLanguage":"%s"}
                        """.formatted(domainKey, sourceLanguage)));
    }

    private UUID sourceDomain(String sourceId) {
        return jdbcTemplate.queryForObject(
                "SELECT domain_id FROM corpus_sources WHERE source_id = ?",
                UUID.class,
                sourceId
        );
    }
}
