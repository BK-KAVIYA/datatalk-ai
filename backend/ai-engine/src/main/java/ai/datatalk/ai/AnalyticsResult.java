package ai.datatalk.ai;

import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Uql;

public record AnalyticsResult(
    String summary, Uql query, QueryResult result, Chart chart, String model, long durationMs,
    int attempts, int promptTokens, int completionTokens, String clarification
) {
    public record Chart(String type, String category, String value) {}
}
