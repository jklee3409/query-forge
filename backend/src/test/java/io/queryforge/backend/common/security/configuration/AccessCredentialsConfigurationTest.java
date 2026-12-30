package io.queryforge.backend.common.security.configuration;

import io.queryforge.backend.common.security.model.AccessCredentials;
import io.queryforge.backend.rag.provider.environment.service.RuntimeEnvService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class AccessCredentialsConfigurationTest {

    private final AccessCredentialsConfiguration configuration = new AccessCredentialsConfiguration();
    private final PasswordEncoder encoder = configuration.passwordEncoder();
    private final RuntimeEnvService environment = mock(RuntimeEnvService.class);

    @Test
    void locksEverythingAndExplainsTheSettingsWhenNothingIsSet(CapturedOutput output) {
        AccessCredentials credentials = create("", "", "", "");

        assertThat(credentials.loginConfigured()).isFalse();
        assertThat(credentials.mcpToken()).isNull();
        assertThat(credentials.adminUsername()).isEqualTo("admin");
        assertThat(output).contains("QUERY_FORGE_ADMIN_PASSWORD is not set", "QUERY_FORGE_MCP_TOKEN is not set");
    }

    @Test
    void generatesADifferentPipelineTokenForEveryStart() {
        assertThat(create("", "", "", "").pipelineToken())
                .hasSizeGreaterThanOrEqualTo(43)
                .isNotEqualTo(create("", "", "", "").pipelineToken());
    }

    @Test
    void keepsOnlyTheHashOfThePasswordAndPrintsNoSecret(CapturedOutput output) {
        AccessCredentials credentials = create("owner", "test-password", "test-mcp", "test-pipeline");

        assertThat(credentials.adminPasswordHash()).startsWith("{bcrypt}").doesNotContain("test-password");
        assertThat(encoder.matches("test-password", credentials.adminPasswordHash())).isTrue();
        assertThat(credentials.pipelineToken()).isEqualTo("test-pipeline");
        assertThat(credentials.toString()).doesNotContain("test-mcp", "test-pipeline", "bcrypt");
        assertThat(output).doesNotContain("test-password", "test-mcp", "test-pipeline");
    }

    @Test
    void readsTheEnvFileWhenThePropertyIsEmpty() {
        when(environment.get("QUERY_FORGE_MCP_TOKEN")).thenReturn("from-env-file");

        assertThat(create("", "", "", "").mcpToken()).isEqualTo("from-env-file");
    }

    @Test
    void startsWithoutARepository() {
        when(environment.get(anyString())).thenThrow(new IllegalStateException("no repository"));

        assertThat(create("", "", "", "").loginConfigured()).isFalse();
    }

    private AccessCredentials create(String username, String password, String mcpToken, String pipelineToken) {
        return configuration.accessCredentials(username, password, mcpToken, pipelineToken, true, environment, encoder);
    }
}
