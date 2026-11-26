package ai.datatalk.mcp.database;

public class DatabaseFailure extends RuntimeException {
    private final String code;

    public DatabaseFailure(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static DatabaseFailure invalid(String message) {
        return new DatabaseFailure("INVALID_QUERY", message);
    }
}
