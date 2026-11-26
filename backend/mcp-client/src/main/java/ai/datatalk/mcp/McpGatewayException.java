package ai.datatalk.mcp;

public final class McpGatewayException extends RuntimeException {
    private final String code;

    public McpGatewayException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
