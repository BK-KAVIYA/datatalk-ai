package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import ai.datatalk.mcp.DatabaseMcpClient;
import ai.datatalk.shared.Schema;
import ai.datatalk.shared.Uql;
import ai.datatalk.shared.Uql.Filter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/business-metrics")
class BusinessMetricsController {
    private static final String COLLECTION = "businessMetrics";
    private final MongoTemplate mongo;
    private final WorkspaceStore store;
    private final ConnectionService connections;
    private final DatabaseMcpClient mcp;

    BusinessMetricsController(MongoTemplate mongo, WorkspaceStore store, ConnectionService connections, DatabaseMcpClient mcp) {
        this.mongo = mongo;
        this.store = store;
        this.connections = connections;
        this.mcp = mcp;
    }

    @GetMapping
    List<Metric> list(@AuthenticationPrincipal AuthenticatedUser actor,
                      @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return listMetrics(mongo, actor, page, size);
    }

    static List<Metric> listMetrics(MongoTemplate mongo, AuthenticatedUser actor, int page, int size) {
        return mongo.find(WorkspaceStore.paginate(query(where("workspaceId").is(actor.workspaceId())),
            "createdAt", page, size), Metric.class, COLLECTION);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Metric create(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody MetricInput input) {
        actor.requireAdmin();
        var formula = BusinessFormula.parse(input.formula());
        var schema = connections.schema(actor, input.connectionId(), false);
        var fields = schema.entities().stream().filter(entity -> entity.name().equals(input.source())).findFirst()
            .orElseThrow(() -> ApiException.badRequest("INVALID_METRIC_SOURCE", "Choose an authorized entity."));
        if (!fields.fields().stream().map(Schema.Field::name).toList().containsAll(formula.fields())) {
            throw ApiException.badRequest("INVALID_FORMULA_FIELD", "The formula references fields outside the selected entity.");
        }
        mcp.validate(actor.workspaceId(), input.connectionId(), compile(input.source(), formula, List.of()));
        Metric metric = new Metric(WorkspaceStore.id(), actor.workspaceId(), input.name().strip().toLowerCase(Locale.ROOT),
            input.displayName().strip(), input.source(), input.connectionId(), input.formula().strip(), input.unit().strip(),
            input.aliases() == null ? List.of() : input.aliases().stream().map(String::strip).distinct().toList(), Instant.now());
        try {
            var result = mongo.insert(metric, COLLECTION);
            store.audit(actor, "BUSINESS_METRIC_CREATED", input.connectionId(), true, 0);
            return result;
        } catch (DuplicateKeyException duplicate) {
            throw ApiException.conflict("A metric with this name already exists.");
        }
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        actor.requireAdmin();
        var removed = mongo.findAndRemove(query(where("workspaceId").is(actor.workspaceId()).and("_id").is(id)),
            Metric.class, COLLECTION);
        if (removed == null) {
            throw ApiException.notFound("This business metric does not exist.");
        }
        store.audit(actor, "BUSINESS_METRIC_DELETED", removed.connectionId(), true, 0);
    }

    @PostMapping("/{id}/evaluate")
    MetricValue evaluate(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
                         @Valid @RequestBody(required = false) MetricRequest request) {
        Metric metric = mongo.findOne(query(where("workspaceId").is(actor.workspaceId()).and("_id").is(id)),
            Metric.class, COLLECTION);
        if (metric == null) {
            throw ApiException.notFound("This business metric does not exist.");
        }
        var formula = BusinessFormula.parse(metric.formula());
        var plan = compile(metric.source(), formula, request == null || request.filters() == null ? List.of() : request.filters());
        connections.requireActive(actor, metric.connectionId());
        var result = mcp.execute(actor.workspaceId(), metric.connectionId(), plan);
        Map<String, BigDecimal> values = new HashMap<>();
        if (!result.rows().isEmpty()) {
            for (Uql.Metric field : plan.metrics()) {
                if (result.rows().getFirst().get(field.alias()) instanceof Number number) {
                    values.put(field.field(), new BigDecimal(number.toString()));
                }
            }
        }
        store.audit(actor, "BUSINESS_METRIC_EVALUATED", metric.connectionId(), true, result.durationMs());
        return new MetricValue(metric.id(), metric.name(), formula.evaluate(values), metric.unit());
    }

    private static Uql compile(String source, BusinessFormula formula, List<Uql.Filter> filters) {
        var fields = formula.fields().stream().sorted().toList();
        var metrics = IntStream.range(0, fields.size())
            .mapToObj(i -> new Uql.Metric(fields.get(i), Uql.Function.SUM, "metric_" + i)).toList();
        return new Uql("1.0", source, Uql.Operation.AGGREGATE, List.of(), List.of(), metrics, filters,
            List.of(), 1, null, Uql.Logic.AND, List.of(), List.of());
    }

    record Metric(@Id String id, @JsonIgnore String workspaceId, String name, String displayName, String source,
                  String connectionId, String formula, String unit, List<String> aliases, Instant createdAt) {
        String description() {
            return displayName + " = " + formula + " over field sums from " + source + " (unit: " + unit + ").";
        }
    }
    record MetricInput(@NotBlank @Pattern(regexp = "[A-Za-z][A-Za-z0-9_]{0,63}") String name,
                       @NotBlank @Size(max = 120) String displayName, @NotBlank @Size(max = 256) String source,
                       @NotBlank @Size(max = 100) String connectionId, @NotBlank @Size(max = 500) String formula,
                       @NotBlank @Size(max = 30) String unit, @Size(max = 8) List<@NotBlank @Size(max = 100) String> aliases) {}
    record MetricRequest(@Size(max = 12) List<@jakarta.validation.constraints.NotNull Filter> filters) {}
    record MetricValue(String id, String name, BigDecimal value, String unit) {}
}
