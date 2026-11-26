package ai.datatalk.mcp;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("datatalk.mcp")
public record McpSettings(
        String serviceCredential,
        String encryptionKey,
        int maxRows,
        int maxResponseBytes,
        int schemaSampleSize,
        int maxDatabases,
        int maxConcurrent,
        int timeoutSeconds,
        String allowedHosts
) {
    public McpSettings {
        if (serviceCredential == null || serviceCredential.length() < 32) {
            throw new IllegalArgumentException("MCP_SERVICE_CREDENTIAL must be at least 32 characters");
        }
        if (maxRows < 1 || maxRows > 10_000 || maxResponseBytes < 1024 ||
                schemaSampleSize < 1 || schemaSampleSize > 1000 || maxDatabases < 1 ||
                maxConcurrent < 1 || timeoutSeconds < 1 || timeoutSeconds > 300) {
            throw new IllegalArgumentException("Invalid database MCP limits");
        }
    }

    public int timeout(int requested) {
        return requested > 0 ? Math.min(requested, timeoutSeconds) : timeoutSeconds;
    }
}
