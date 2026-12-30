package io.queryforge.backend.common.security.model;

/**
 * @param adminPasswordHash null locks the login
 * @param mcpToken          null locks the MCP endpoint
 * @param pipelineToken     lets the Python pipeline call the retrieval evaluation API
 */
public record AccessCredentials(
        String adminUsername, String adminPasswordHash, String mcpToken, String pipelineToken
) {
    public boolean loginConfigured() {
        return adminPasswordHash != null;
    }

    /** Keeps the secrets out of logs. */
    @Override
    public String toString() {
        return "AccessCredentials[loginConfigured=" + loginConfigured() + ", mcpConfigured=" + (mcpToken != null) + "]";
    }
}
