package io.queryforge.backend.common.security.configuration;

import io.queryforge.backend.common.security.model.AccessCredentials;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.keygen.Base64StringKeyGenerator;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Base64;

@Slf4j
@Configuration(proxyBeanMethods = false)
public class AccessCredentialsConfiguration {

    private static final int GENERATED_TOKEN_BYTES = 32;

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    AccessCredentials accessCredentials(
            @Value("${query-forge.security.admin-username:}") String username,
            @Value("${query-forge.security.admin-password:}") String password,
            @Value("${query-forge.security.mcp-token:}") String mcpToken,
            @Value("${query-forge.security.pipeline-token:}") String pipelineToken,
            @Value("${spring.ai.mcp.server.enabled:false}") boolean mcpEnabled,
            RuntimeEnvService environment,
            PasswordEncoder passwordEncoder
    ) {
        username = firstSet(username, environment, "QUERY_FORGE_ADMIN_USERNAME");
        password = firstSet(password, environment, "QUERY_FORGE_ADMIN_PASSWORD");
        mcpToken = firstSet(mcpToken, environment, "QUERY_FORGE_MCP_TOKEN");
        pipelineToken = firstSet(pipelineToken, environment, "QUERY_FORGE_PIPELINE_TOKEN");
        if (password == null) {
            log.warn("QUERY_FORGE_ADMIN_PASSWORD is not set, so nobody can log in and the screens and APIs stay locked. "
                    + "Set it as an environment variable or in .env and start the backend again.");
        }
        if (mcpEnabled && mcpToken == null) {
            log.warn("QUERY_FORGE_MCP_TOKEN is not set, so /mcp rejects every request. "
                    + "Set it as an environment variable or in .env and start the backend again.");
        }
        return new AccessCredentials(
                username == null ? "admin" : username,
                password == null ? null : passwordEncoder.encode(password),
                mcpToken,
                // Jobs started by the backend receive this value, so it only has to be set for manual pipeline runs.
                pipelineToken == null
                        ? new Base64StringKeyGenerator(Base64.getUrlEncoder().withoutPadding(), GENERATED_TOKEN_BYTES).generateKey()
                        : pipelineToken
        );
    }

    private String firstSet(String property, RuntimeEnvService environment, String key) {
        if (!property.isBlank()) {
            return property.trim();
        }
        try {
            return environment.get(key);
        } catch (IllegalStateException exception) {
            // The container image has no repository and therefore no .env.
            return null;
        }
    }
}
