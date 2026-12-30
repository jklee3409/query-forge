package io.queryforge.backend.agent.mcp.configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.queryforge.backend.agent.analysis.service.DocumentLookupService;
import io.queryforge.backend.agent.analysis.service.ExperimentAnalysisService;
import io.queryforge.backend.agent.domainbuild.service.DocumentSiteRegistrationService;
import io.queryforge.backend.agent.domainbuild.service.DomainBuildService;
import io.queryforge.backend.agent.mcp.tool.McpBuildTools;
import io.queryforge.backend.agent.mcp.tool.McpDocumentTools;
import io.queryforge.backend.agent.mcp.tool.McpExperimentTools;
import io.queryforge.backend.agent.mcp.tool.McpToolResponses;
import org.springframework.ai.mcp.annotation.spring.SyncMcpAnnotationProviders;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

/** Registers exactly the tools listed here. The starter's own scanning is switched off in application.yml. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "enabled", havingValue = "true")
public class McpServerConfiguration {

    @Bean
    List<SyncToolSpecification> mcpToolSpecifications(
            ExperimentAnalysisService experiments,
            DocumentLookupService documents,
            DocumentSiteRegistrationService sites,
            DomainBuildService builds,
            ObjectMapper objectMapper,
            @Value("${query-forge.mcp.experiment-tools-enabled:false}") boolean experimentToolsEnabled
    ) {
        McpToolResponses responses = new McpToolResponses(objectMapper);
        List<Object> tools = new ArrayList<>(List.of(
                new McpDocumentTools(documents, responses), new McpBuildTools(sites, builds, responses)));
        if (experimentToolsEnabled) {
            tools.add(new McpExperimentTools(experiments, responses));
        }
        return SyncMcpAnnotationProviders.statelessToolSpecifications(tools).stream()
                .map(McpToolResponses::withArgumentErrors)
                .toList();
    }

    /**
     * The default transport accepts any Origin and Host, so a web page opened in a browser could reach the local server.
     */
    @Bean
    WebMvcStatelessServerTransport webMvcStatelessServerTransport(
            @Qualifier("mcpServerJsonMapper") JsonMapper jsonMapper,
            McpServerStreamableHttpProperties properties
    ) {
        return WebMvcStatelessServerTransport.builder()
                .jsonMapper(new JacksonMcpJsonMapper(jsonMapper))
                .messageEndpoint(properties.getMcpEndpoint())
                .securityValidator(DefaultServerTransportSecurityValidator.builder()
                        .allowedOrigins(List.of("http://localhost:*", "http://127.0.0.1:*", "http://[::1]:*"))
                        .allowedHosts(List.of("localhost:*", "127.0.0.1:*", "[::1]:*"))
                        .build())
                .build();
    }
}
