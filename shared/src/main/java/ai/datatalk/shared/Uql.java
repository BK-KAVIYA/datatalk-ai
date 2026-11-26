package ai.datatalk.shared;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

public record Uql(
    String version,
    String source,
    Operation operation,
    List<String> fields,
    List<String> dimensions,
    List<Metric> metrics,
    List<Filter> filters,
    List<Sort> sort,
    Integer limit,
    Integer offset,
    Logic filterLogic,
    List<DateGroup> dateGroups,
    List<Join> joins
) {
    public Uql {
        fields = emptyIfMissing(fields);
        dimensions = emptyIfMissing(dimensions);
        metrics = emptyIfMissing(metrics);
        filters = emptyIfMissing(filters);
        sort = emptyIfMissing(sort);
        dateGroups = emptyIfMissing(dateGroups);
        joins = emptyIfMissing(joins);
        filterLogic = filterLogic == null ? Logic.AND : filterLogic;
    }

    private static <T> List<T> emptyIfMissing(List<T> items) {
        return items == null ? List.of() : List.copyOf(items);
    }

    public enum Operation { SELECT, FIND, COUNT, DISTINCT, AGGREGATE }
    public enum Function { COUNT, SUM, AVG, MIN, MAX }
    public enum Operator {
        EQ, NE, GT, GTE, LT, LTE, IN, NOT_IN, BETWEEN, IS_NULL, IS_NOT_NULL,
        CONTAINS, STARTS_WITH, ENDS_WITH
    }
    public enum Direction { ASC, DESC }
    public enum Logic { AND, OR }
    public enum DateUnit { YEAR, QUARTER, MONTH, WEEK, DAY }
    public record Metric(String field, Function function, String alias) {}
    public record Filter(String field, Operator operator, JsonNode value) {}
    public record Sort(String field, Direction direction) {}
    public record DateGroup(String field, DateUnit unit, String alias) {}
    public record Join(String field, String targetEntity, String targetField) {}
}
