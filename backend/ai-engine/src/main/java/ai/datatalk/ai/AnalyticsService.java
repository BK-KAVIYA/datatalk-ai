package ai.datatalk.ai;

import ai.datatalk.ai.AnalyticsResult.Chart;
import ai.datatalk.mcp.DatabaseMcpClient;
import ai.datatalk.mcp.DatabaseMcpClient.BusinessMetric;
import ai.datatalk.mcp.McpGatewayException;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

@Service
public class AnalyticsService {
    private static final Logger log = LoggerFactory.getLogger(AnalyticsService.class);
    private final ModelProvider provider;
    private final DatabaseMcpClient mcp;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private final String planPrompt = resource("plan.txt");
    private final String summaryPrompt = resource("summarize.txt");
    private final JsonNode outputFormat;
    private final String jsonModePrompt;
    private final int retries;
    private final boolean modelSummaries;
    private final ZoneId businessZone;
    private final Semaphore concurrentRequests;

    public AnalyticsService(ModelProvider provider, DatabaseMcpClient mcp, ObjectMapper mapper, MeterRegistry metrics,
                            @Value("${AI_MAX_QUERY_RETRIES:2}") int retries,
                            @Value("${AI_MAX_CONCURRENT_REQUESTS:6}") int concurrentRequests,
                            @Value("${AI_SEND_RESULT_SAMPLE:false}") boolean modelSummaries,
                            @Value("${APP_TIME_ZONE:UTC}") String timeZone) throws IOException {
        this.provider = provider;
        this.mcp = mcp;
        this.mapper = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
            DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.mapper.coercionConfigFor(LogicalType.Integer)
            .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        this.metrics = metrics;
        this.outputFormat = mapper.readTree(resource("plan.schema.json"));
        this.jsonModePrompt = planPrompt + "\nThe response JSON schema is: " + outputFormat;
        this.retries = Math.clamp(retries, 0, 5);
        this.modelSummaries = modelSummaries;
        this.businessZone = ZoneId.of(timeZone);
        this.concurrentRequests = new Semaphore(Math.clamp(concurrentRequests, 1, 64));
    }

    public String defaultModel() {
        return provider.defaultModel();
    }

    public List<String> models() {
        return provider.availableModels();
    }

    public AnalyticsResult ask(String workspaceId, String connectionId, String question, String model,
                               List<ContextTurn> context, Map<String, String> terms, Consumer<AnalyticsEvent> progress) {
        if (!concurrentRequests.tryAcquire()) {
            throw new AnalyticsException("ANALYTICS_BUSY", "The analytics service is busy. Try again shortly.");
        }
        long start = System.nanoTime();
        String selectedModel = model == null || model.isBlank() ? defaultModel() : model;
        try {
            if (!selectedModel.equals(defaultModel()) && !models().contains(selectedModel)) {
                throw new AnalyticsException("MODEL_NOT_FOUND", "Select an available Ollama model.");
            }
            progress.accept(new AnalyticsEvent("SCHEMA_DISCOVERY_STARTED", "Discovering the database schema"));
            return mcp.withSession(workspaceId, session -> run(session, connectionId, question, selectedModel,
                context, terms, progress, start));
        } catch (McpGatewayException exception) {
            throw new AnalyticsException(exception.code(), exception.getMessage());
        } finally {
            concurrentRequests.release();
            metrics.timer("datatalk.analytics.duration").record(elapsed(start), java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private AnalyticsResult run(DatabaseMcpClient.Session session, String connectionId, String question, String model,
                                List<ContextTurn> context, Map<String, String> terms, Consumer<AnalyticsEvent> progress,
                                long start) {
        Schema schema = session.discover(connectionId, false);
        if (schema.entities().isEmpty()) {
            throw new AnalyticsException("SCHEMA_EMPTY", "No accessible tables or collections were found.");
        }
        progress.accept(new AnalyticsEvent("SCHEMA_DISCOVERY_COMPLETED", "Selected relevant tables and fields"));
        String structure = SchemaQuestions.answer(question, schema);
        if (structure != null) {
            // Structure questions are answered from the authorized schema; no query runs and no model is called.
            progress.accept(new AnalyticsEvent("RESPONSE_TOKEN", "", structure));
            return new AnalyticsResult(structure, null, null, null, model, elapsed(start), 0, 0, 0, null);
        }
        List<BusinessMetric> businessMetrics = session.businessMetrics(connectionId);
        String input = planningInput(question, schema, context, terms, businessMetrics);
        int promptTokens = 0;
        int completionTokens = 0;
        String correction = "";
        boolean jsonMode = false;
        String lastRejection = null;
        // Plain "show me the X details" requests need no model; validation still applies, and the model takes over if it fails.
        Uql direct = SchemaQuestions.recordsRequest(question, schema, context.isEmpty() ? null : context.getLast());
        for (int attempt = 1; attempt <= retries + 1; attempt++) {
            checkCancellation();
            progress.accept(new AnalyticsEvent("QUERY_PLANNING", attempt == 1
                ? "Generating a query plan" : "Revising the query plan"));
            Plan plan;
            if (direct != null) {
                plan = new Plan(direct, null);
                direct = null;
            } else try {
                var generated = generate(prompt(jsonMode ? jsonModePrompt : planPrompt, input + correction), model,
                    jsonMode ? TextNode.valueOf("json") : outputFormat, ignored -> {});
                promptTokens += generated.promptTokens();
                completionTokens += generated.completionTokens();
                plan = readPlan(generated.text());
            } catch (AnalyticsException exception) {
                if (!exception.code().equals("INVALID_MODEL_RESPONSE")) {
                    throw exception;
                }
                metrics.counter("datatalk.model.plan.rejected", "reason", "output").increment();
                jsonMode = true;
                correction = "\nReturn one valid JSON object that follows the response schema.";
                continue;
            }
            if (plan.query() != null) {
                plan = new Plan(normalize(plan.query(), schema), null);
            }
            if (plan.query() == null) {
                return new AnalyticsResult(plan.clarification(), null, null, null, model, elapsed(start),
                    attempt, promptTokens, completionTokens, plan.clarification());
            }
            Uql query = plan.query();
            try {
                progress.accept(new AnalyticsEvent("QUERY_GENERATED", "Validating the query plan"));
                session.validate(connectionId, query);
            } catch (McpGatewayException exception) {
                if (!exception.code().equals("INVALID_QUERY")) {
                    throw exception;
                }
                metrics.counter("datatalk.model.plan.rejected", "reason", "validation").increment();
                jsonMode = true;
                progress.accept(new AnalyticsEvent("QUERY_REJECTED", exception.getMessage()));
                lastRejection = exception.getMessage();
                log.info("Query plan rejected attempt={} source={} operation={} reason={}", attempt, query.source(),
                    query.operation(), exception.getMessage());
                correction = "\nYour previous plan was " + encoded(query) + "\nDatabase validation feedback: "
                    + encoded(exception.getMessage()) + "\nFix that problem and return a corrected plan.";
                continue;
            }
            progress.accept(new AnalyticsEvent("QUERY_VALIDATED", "The query passed validation"));
            progress.accept(new AnalyticsEvent("QUERY_EXECUTING", "Running the validated read-only query"));
            checkCancellation();
            QueryResult result = session.execute(connectionId, query);
            progress.accept(new AnalyticsEvent("QUERY_COMPLETED", "Analyzing the results"));
            Chart chart = chart(query, result, question);
            if (!chart.type().equals("TABLE")) {
                progress.accept(new AnalyticsEvent("VISUALIZATION_GENERATED", "Preparing the chart"));
            }
            String summary = summary(result);
            progress.accept(new AnalyticsEvent("RESPONSE_TOKEN", "", summary));
            if (modelSummaries && !result.rows().isEmpty()) {
                var sample = Map.of("question", question, "columns", result.columns(),
                    "rows", result.rows().stream().limit(8).toList(), "truncated",
                    result.truncated() || result.rows().size() > 8);
                String data = encoded(sample);
                if (data.length() <= 6_000) {
                    try {
                        progress.accept(new AnalyticsEvent("RESPONSE_TOKEN", "Preparing the answer", "\n\n"));
                        var generated = generate(prompt(summaryPrompt, data), model, null,
                            token -> progress.accept(new AnalyticsEvent("RESPONSE_TOKEN", "", token)));
                        if (!generated.text().isBlank()) {
                            summary += "\n\n" + generated.text().strip();
                        }
                        promptTokens += generated.promptTokens();
                        completionTokens += generated.completionTokens();
                    } catch (AnalyticsException exception) {
                        metrics.counter("datatalk.analytics.summary.errors").increment();
                    }
                }
            }
            return new AnalyticsResult(summary, query, result, chart, model, elapsed(start), attempt,
                promptTokens, completionTokens, null);
        }
        throw new AnalyticsException("INVALID_MODEL_RESPONSE", lastRejection == null
            ? "A valid query plan could not be generated. Try rephrasing the question."
            : "A valid query plan could not be generated. Last problem: " + lastRejection);
    }

    private ModelProvider.Completion generate(Prompt prompt, String model, JsonNode format, Consumer<String> delta) {
        long start = System.nanoTime();
        try {
            var result = provider.generate(prompt, model, format, delta);
            metrics.counter("datatalk.model.tokens", "type", "prompt").increment(result.promptTokens());
            metrics.counter("datatalk.model.tokens", "type", "completion").increment(result.completionTokens());
            return result;
        } finally {
            metrics.timer("datatalk.model.duration").record(elapsed(start), java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private Plan readPlan(String text) {
        try {
            JsonNode tree = mapper.readTree(text);
            if (tree == null || !tree.isObject() || !tree.has("query") || !tree.has("clarification")
                || !(tree.get("clarification").isTextual() || tree.get("clarification").isNull())) {
                throw new AnalyticsException("INVALID_MODEL_RESPONSE", "The model returned an invalid query plan.");
            }
            Plan plan = mapper.treeToValue(tree, Plan.class);
            if (plan != null && plan.query() != null && plan.clarification() == null) {
                return plan;
            }
            if (plan != null && plan.query() == null && plan.clarification() != null
                && !plan.clarification().isBlank() && plan.clarification().length() <= 500) {
                return plan;
            }
        } catch (JsonProcessingException exception) {
            // Model output is untrusted and may include content that should stay out of logs.
        }
        throw new AnalyticsException("INVALID_MODEL_RESPONSE", "The model returned an invalid query plan.");
    }

    private String planningInput(String question, Schema schema, List<ContextTurn> context, Map<String, String> terms,
                                 List<BusinessMetric> businessMetrics) {
        String relevance = (question + " " + context.stream().map(ContextTurn::question).toList() + " "
            + context.stream().map(ContextTurn::query).filter(java.util.Objects::nonNull).map(Uql::source).toList())
            .toLowerCase(Locale.ROOT);
        List<Schema.Entity> selected = schema.entities().stream()
            .sorted(Comparator.comparingInt((Schema.Entity entity) -> relevanceScore(relevance, entity)).reversed())
            .limit(12)
            .map(entity -> new Schema.Entity(entity.name(), entity.entityType(), entity.fields().stream()
                .sorted(Comparator.comparing((Schema.Field field) -> relevance.contains(field.name().toLowerCase(Locale.ROOT)))
                    .reversed()).limit(35).toList(), entity.relationships().stream().limit(8).toList()))
            .toList();
        var glossary = terms.entrySet().stream()
            .sorted(Comparator.comparing((Map.Entry<String, String> term) -> mentions(relevance, term.getKey())).reversed())
            .limit(20).map(entry -> Map.of("term", entry.getKey(), "definition", entry.getValue())).toList();
        var relevantMetrics = businessMetrics.stream()
            .sorted(Comparator.comparing((BusinessMetric metric) -> mentions(relevance, metric.name())
                || mentions(relevance, metric.displayName())
                || metric.aliases().stream().anyMatch(alias -> mentions(relevance, alias))).reversed())
            .limit(20).toList();
        return "Current local date: " + LocalDate.now(businessZone) + "\nQuestion (JSON string): " + encoded(question)
            + "\nAuthorized entities (referencedBy lists entities whose foreign keys point here; use them as the source"
            + " to count or sum per row of this entity):\n" + boundedJsonLines(withReferences(selected, schema), 13_000)
            + "\nPrevious turns for this connection, most recent first:\n"
            + boundedJsonLines(context.reversed().stream().limit(3).toList(), 4_000)
            + "\nBusiness terminology:\n" + boundedJsonLines(glossary, 3_000)
            + "\nApproved business metrics:\n" + boundedJsonLines(relevantMetrics, 3_000);
    }

    private static final java.util.Set<String> SCALAR_TYPES = java.util.Set.of(
        "INTEGER", "DECIMAL", "NUMBER", "STRING", "BOOLEAN", "DATE", "DATETIME", "OBJECT_ID");

    /**
     * Repairs two common model slips before validation: naming the source's own fields as "source.field",
     * and a SELECT with no fields, which means "show the details" and gets every scalar field.
     */
    static Uql normalize(Uql query, Schema schema) {
        String prefix = query.source() + ".";
        java.util.function.UnaryOperator<String> local = name -> name != null && name.startsWith(prefix)
            && schema.entities().stream().anyMatch(entity -> entity.name().equals(query.source())
                && entity.fields().stream().anyMatch(field -> field.name().equals(name.substring(prefix.length()))))
            ? name.substring(prefix.length()) : name;
        List<String> fields = query.fields().stream().map(local).distinct().toList();
        if (fields.isEmpty() && query.metrics().isEmpty() && query.dimensions().isEmpty() && query.dateGroups().isEmpty()
            && (query.operation() == Uql.Operation.SELECT || query.operation() == Uql.Operation.FIND)) {
            List<String> all = new java.util.ArrayList<>();
            schema.entities().stream().filter(entity -> entity.name().equals(query.source())).findFirst()
                .ifPresent(entity -> entity.fields().stream().filter(field -> SCALAR_TYPES.contains(field.dataType()))
                    .forEach(field -> all.add(field.name())));
            for (Uql.Join join : query.joins()) {
                schema.entities().stream().filter(entity -> entity.name().equals(join.targetEntity())).findFirst()
                    .ifPresent(entity -> entity.fields().stream().filter(field -> SCALAR_TYPES.contains(field.dataType())
                            && !field.name().equals(join.targetField()))
                        .forEach(field -> all.add(entity.name() + "." + field.name())));
            }
            fields = all.stream().limit(40).toList();
        }
        return new Uql(query.version(), query.source(), query.operation(), fields,
            query.dimensions().stream().map(local).distinct().toList(),
            query.metrics().stream().map(metric -> new Uql.Metric(local.apply(metric.field()), metric.function(), metric.alias())).toList(),
            query.filters().stream().map(filter -> new Uql.Filter(local.apply(filter.field()), filter.operator(), filter.value())).toList(),
            query.sort().stream().map(sort -> new Uql.Sort(local.apply(sort.field()), sort.direction())).toList(),
            query.limit(), query.offset(), query.filterLogic(),
            query.dateGroups().stream().map(group -> new Uql.DateGroup(local.apply(group.field()), group.unit(), group.alias())).toList(),
            query.joins());
    }

    private static List<Map<String, Object>> withReferences(List<Schema.Entity> selected, Schema schema) {
        return selected.stream().map(entity -> {
            Map<String, Object> view = new java.util.LinkedHashMap<>();
            view.put("name", entity.name());
            view.put("entityType", entity.entityType());
            view.put("fields", entity.fields());
            view.put("relationships", entity.relationships());
            var referencedBy = schema.entities().stream().flatMap(other -> other.relationships().stream()
                    .filter(link -> link.targetEntity().equals(entity.name()))
                    .map(link -> Map.of("entity", other.name(), "field", link.field(), "targetField", link.targetField())))
                .limit(8).toList();
            if (!referencedBy.isEmpty()) {
                view.put("referencedBy", referencedBy);
            }
            return view;
        }).toList();
    }

    private String boundedJsonLines(List<?> values, int limit) {
        StringBuilder lines = new StringBuilder();
        for (Object value : values) {
            String entry = encoded(value);
            if (lines.length() + entry.length() + 1 <= limit) {
                lines.append(entry).append('\n');
            }
        }
        return lines.toString();
    }

    private static boolean mentions(String text, String name) {
        return name != null && text.replace('_', ' ').contains(name.toLowerCase(Locale.ROOT).replace('_', ' '));
    }

    private static int relevanceScore(String text, Schema.Entity entity) {
        String name = entity.name().toLowerCase(Locale.ROOT);
        String singular = name.endsWith("s") ? name.substring(0, name.length() - 1) : name;
        int score = text.contains(name) || (!singular.isEmpty() && text.contains(singular)) ? 8 : 0;
        return score + (int) entity.fields().stream().filter(field -> field.name().length() > 2
            && text.contains(field.name().toLowerCase(Locale.ROOT))).count();
    }

    static Chart chart(Uql query, QueryResult result, String question) {
        if (result.rows().isEmpty() || result.columns().size() < 2
            || (query.operation() != Uql.Operation.AGGREGATE && query.operation() != Uql.Operation.DISTINCT)) {
            return new Chart("TABLE", null, null);
        }
        Map<String, Object> first = result.rows().getFirst();
        String value = result.columns().stream().filter(column -> first.get(column) instanceof Number)
            .reduce((earlier, later) -> later).orElse(null);
        String category = result.columns().stream().filter(column -> !column.equals(value)).findFirst().orElse(null);
        if (value == null || category == null) {
            return new Chart("TABLE", null, null);
        }
        String type = query.dateGroups().isEmpty() ? "BAR" : "LINE";
        if (question.toLowerCase(Locale.ROOT).contains("pie chart") && result.rows().size() <= 12
            && result.rows().stream().allMatch(row -> row.get(value) instanceof Number number && number.doubleValue() >= 0)) {
            type = "PIE";
        }
        return new Chart(type, category, value);
    }

    static String summary(QueryResult result) {
        int size = result.rows().size();
        if (size == 0) {
            return "No records matched the query.";
        }
        if (size == 1 && result.columns().size() == 1 && result.rows().getFirst().get(result.columns().getFirst()) instanceof Number value) {
            String label = result.columns().getFirst();
            return "The query returned " + label + " = " + value + ".";
        }
        return "The query returned " + size + (size == 1 ? " row." : " rows.")
            + (result.truncated() ? " The result was limited to the rows shown." : "");
    }

    private String encoded(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new AnalyticsException("ANALYTICS_ERROR", "The analytics request could not be prepared.");
        }
    }

    private static Prompt prompt(String system, String input) {
        return new Prompt(List.of(new SystemMessage(system), new UserMessage(input)));
    }

    private static String resource(String name) {
        try {
            return new ClassPathResource("ai/prompts/" + name).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("An analytics prompt resource is missing", exception);
        }
    }

    private static void checkCancellation() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Query cancelled");
        }
    }

    private static long elapsed(long start) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private record Plan(Uql query, String clarification) {}

    public record ContextTurn(String question, String clarification, Uql query) {}
}
