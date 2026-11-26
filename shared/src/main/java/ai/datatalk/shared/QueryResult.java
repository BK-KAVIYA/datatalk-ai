package ai.datatalk.shared;

import java.util.List;
import java.util.Map;

public record QueryResult(
    List<String> columns, List<Map<String, Object>> rows, String nativeQuery, long durationMs, boolean truncated
) {}
