package io.queryforge.backend.agent.mcp.configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.queryforge.backend.agent.analysis.service.DocumentLookupService;
import io.queryforge.backend.agent.analysis.service.ExperimentAnalysisService;
import io.queryforge.backend.agent.domainbuild.service.DocumentSiteRegistrationService;
import io.queryforge.backend.agent.domainbuild.service.DomainBuildService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Reads the defaults from application.yml. */
class McpServerConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withPropertyValues("QUERY_FORGE_MCP_ENABLED=true")
            .withUserConfiguration(McpServerConfiguration.class)
            .withBean(ExperimentAnalysisService.class, () -> mock(ExperimentAnalysisService.class))
            .withBean(DocumentLookupService.class, () -> mock(DocumentLookupService.class))
            .withBean(DocumentSiteRegistrationService.class, () -> mock(DocumentSiteRegistrationService.class))
            .withBean(DomainBuildService.class, () -> mock(DomainBuildService.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean("mcpServerJsonMapper", JsonMapper.class, JsonMapper::shared)
            .withBean(McpServerStreamableHttpProperties.class, McpServerStreamableHttpProperties::new);

    @Test
    void offersDocumentAndBuildToolsByDefault() {
        runner.run(context -> assertThat(toolNames(context))
                .containsExactlyInAnyOrder("list_domains", "search_documents", "get_chunk",
                        "register_document_site", "start_build", "get_build_status", "cancel_build"));
    }

    @Test
    void addsExperimentToolsWhenTheyAreEnabled() {
        runner.withPropertyValues("QUERY_FORGE_MCP_EXPERIMENT_TOOLS_ENABLED=true")
                .run(context -> assertThat(toolNames(context)).containsExactlyInAnyOrder(
                        "list_domains", "search_documents", "get_chunk",
                        "register_document_site", "start_build", "get_build_status", "cancel_build",
                        "list_experiments", "get_experiment", "compare_experiments", "list_regressed_queries"));
    }

    @SuppressWarnings("unchecked")
    private List<String> toolNames(ApplicationContext context) {
        return ((List<SyncToolSpecification>) context.getBean("mcpToolSpecifications")).stream()
                .map(specification -> specification.tool().name())
                .toList();
    }
}
