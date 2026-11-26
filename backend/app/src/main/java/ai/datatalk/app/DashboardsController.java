package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import ai.datatalk.mcp.DatabaseMcpClient;
import ai.datatalk.shared.QueryResult;
import ai.datatalk.shared.Uql;
import ai.datatalk.shared.Uql.Filter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/dashboards")
class DashboardsController {
    private static final String COLLECTION = "dashboards";
    private static final int GRID_WIDTH = 12;
    private static final int MAX_WIDGETS = 24;
    private final MongoTemplate mongo;
    private final WorkspaceStore store;
    private final ConnectionService connections;
    private final DatabaseMcpClient mcp;

    DashboardsController(MongoTemplate mongo, WorkspaceStore store, ConnectionService connections, DatabaseMcpClient mcp) {
        this.mongo = mongo;
        this.store = store;
        this.connections = connections;
        this.mcp = mcp;
    }

    @GetMapping
    List<DashboardView> list(@AuthenticationPrincipal AuthenticatedUser actor,
                         @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return mongo.find(WorkspaceStore.paginate(query(where("workspaceId").is(actor.workspaceId())),
            "updatedAt", page, size), Dashboard.class, COLLECTION).stream().map(this::view).toList();
    }

    @GetMapping("/{id}")
    DashboardView get(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        return view(find(actor, id));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    DashboardView create(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody DashboardInput input) {
        actor.requireAnalyst();
        if (input.widgets() != null && !input.widgets().isEmpty()) {
            throw ApiException.badRequest("INVALID_WIDGETS", "Create the dashboard before adding its saved queries.");
        }
        Instant now = Instant.now();
        return view(mongo.insert(new Dashboard(WorkspaceStore.id(), actor.workspaceId(), actor.id(), input.title().strip(),
            List.of(), encodeFilters(input.filters()), now, now, WorkspaceStore.id()), COLLECTION));
    }

    @PutMapping("/{id}")
    DashboardView update(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
                     @Valid @RequestBody DashboardInput input) {
        Dashboard current = editable(actor, id);
        List<Widget> updated = current.widgets();
        if (input.widgets() != null) {
            Map<String, Widget> prior = current.widgets().stream().collect(Collectors.toMap(Widget::id, Function.identity()));
            var seen = new HashSet<String>();
            updated = input.widgets().stream().map(item -> reconfigure(item, prior, seen)).toList();
        }
        return view(replace(current, input.title().strip(), updated,
            input.filters() == null ? current.filtersJson() : encodeFilters(input.filters())));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        Dashboard current = editable(actor, id);
        if (mongo.remove(workspaceId(actor, id).addCriteria(where("revision").is(current.revision())), COLLECTION)
            .getDeletedCount() != 1) {
            throw ApiException.conflict("The dashboard changed. Reload it and try again.");
        }
    }

    @PostMapping("/{id}/widgets")
    @ResponseStatus(HttpStatus.CREATED)
    DashboardView addWidget(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
                        @Valid @RequestBody AddWidgetInput input) {
        Dashboard current = editable(actor, id);
        if (current.widgets().size() >= MAX_WIDGETS) {
            throw ApiException.badRequest("DASHBOARD_FULL", "A dashboard can contain up to 24 widgets.");
        }
        if ((input.savedQueryId() == null) == (input.queryId() == null)) {
            throw ApiException.badRequest("QUERY_REQUIRED", "Choose a historical execution or a saved query.");
        }
        WorkspaceStore.SavedQueryView saved;
        boolean created = input.savedQueryId() == null;
        if (created) {
            var plan = store.queryRun(actor, input.queryId());
            connections.requireActive(actor, plan.connectionId());
            mcp.validate(actor.workspaceId(), plan.connectionId(), plan.query());
            saved = store.save(actor, input.queryId(), input.title());
        } else {
            saved = store.savedPlan(actor, input.savedQueryId());
            connections.requireActive(actor, saved.connectionId());
            mcp.validate(actor.workspaceId(), saved.connectionId(), saved.query());
        }
        List<Widget> widgets = new ArrayList<>(current.widgets());
        int nextRow = widgets.stream().mapToInt(widget -> widget.y() + widget.h()).max().orElse(0);
        widgets.add(new Widget(WorkspaceStore.id(), saved.queryId(), saved.id(),
            WorkspaceStore.displayTitle(input.title(), saved.title()), 0, nextRow, 6, 4));
        try {
            return view(replace(current, current.title(), List.copyOf(widgets), current.filtersJson()));
        } catch (ApiException conflict) {
            if (created) {
                store.deleteSaved(actor, saved.id());
            }
            throw conflict;
        }
    }

    @PostMapping("/{id}/widgets/{widgetId}/refresh")
    WidgetData refresh(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
                       @PathVariable String widgetId) {
        Dashboard dashboard = find(actor, id);
        Widget widget = dashboard.widgets().stream().filter(item -> item.id().equals(widgetId)).findFirst()
            .orElseThrow(() -> ApiException.notFound("This widget does not exist."));
        var saved = store.dashboardPlan(actor, widget.savedQueryId());
        connections.requireActive(actor, saved.connectionId());
        Uql plan = applyFilters(saved.query(), readFilters(dashboard.filtersJson()));
        var result = mcp.execute(actor.workspaceId(), saved.connectionId(), plan);
        store.audit(actor, "DASHBOARD_REFRESH", saved.connectionId(), true, result.durationMs());
        return new WidgetData(result, saved.chart());
    }

    private Dashboard find(AuthenticatedUser actor, String id) {
        Dashboard dashboard = mongo.findOne(workspaceId(actor, id), Dashboard.class, COLLECTION);
        if (dashboard == null) {
            throw ApiException.notFound("This dashboard does not exist.");
        }
        return dashboard;
    }

    private Dashboard editable(AuthenticatedUser actor, String id) {
        actor.requireAnalyst();
        Dashboard result = find(actor, id);
        if (!Objects.equals(result.ownerId(), actor.id()) && !"ADMIN".equals(actor.role())) {
            throw ApiException.forbidden("Only the dashboard owner or an administrator can edit it.");
        }
        return result;
    }

    private Dashboard replace(Dashboard current, String title, List<Widget> widgets, String filters) {
        Dashboard replacement = new Dashboard(current.id(), current.workspaceId(), current.ownerId(),
            title, widgets, filters, current.createdAt(), Instant.now(), WorkspaceStore.id());
        var changes = new Update().set("title", replacement.title()).set("widgets", replacement.widgets())
            .set("filtersJson", replacement.filtersJson()).set("updatedAt", replacement.updatedAt())
            .set("revision", replacement.revision());
        if (mongo.updateFirst(query(where("_id").is(current.id()).and("workspaceId").is(current.workspaceId())
            .and("revision").is(current.revision())), changes, Dashboard.class, COLLECTION).getMatchedCount() != 1) {
            throw ApiException.conflict("The dashboard changed. Reload it and try again.");
        }
        return replacement;
    }

    private static Widget reconfigure(WidgetInput input, Map<String, Widget> prior, HashSet<String> seen) {
        Widget existing = prior.get(input.id());
        if (existing == null || !existing.queryId().equals(input.queryId()) || !seen.add(input.id())
            || input.x() + input.w() > GRID_WIDTH) {
            throw ApiException.badRequest("INVALID_WIDGET", "A dashboard widget or its position is invalid.");
        }
        return new Widget(existing.id(), existing.queryId(), existing.savedQueryId(), input.title().strip(),
            input.x(), input.y(), input.w(), input.h());
    }

    private static Query workspaceId(AuthenticatedUser actor, String id) {
        return query(where("workspaceId").is(actor.workspaceId()).and("_id").is(id));
    }

    private DashboardView view(Dashboard dashboard) {
        return new DashboardView(dashboard.id(), dashboard.title(), dashboard.widgets(), readFilters(dashboard.filtersJson()),
            dashboard.createdAt(), dashboard.updatedAt());
    }

    private String encodeFilters(List<Uql.Filter> filters) {
        return filters == null || filters.isEmpty() ? null : store.encode(filters);
    }

    private List<Uql.Filter> readFilters(String value) {
        return value == null ? List.of() : List.of(store.parse(value, Uql.Filter[].class));
    }

    private static Uql applyFilters(Uql query, List<Uql.Filter> extra) {
        if (extra.isEmpty()) {
            return query;
        }
        if (query.filterLogic() == Uql.Logic.OR && !query.filters().isEmpty()) {
            throw ApiException.badRequest("INCOMPATIBLE_DASHBOARD_FILTER", "This widget cannot combine its OR conditions with dashboard filters.");
        }
        var filters = new ArrayList<>(query.filters());
        filters.addAll(extra);
        return new Uql(query.version(), query.source(), query.operation(), query.fields(), query.dimensions(),
            query.metrics(), filters, query.sort(), query.limit(), query.offset(), Uql.Logic.AND, query.dateGroups(), query.joins());
    }

    record Dashboard(@Id String id, @JsonIgnore String workspaceId, @JsonIgnore String ownerId, String title,
                     List<Widget> widgets, @JsonIgnore String filtersJson, Instant createdAt, Instant updatedAt,
                     @JsonIgnore String revision) {}
    record DashboardView(String id, String title, List<Widget> widgets, List<Filter> filters, Instant createdAt, Instant updatedAt) {}
    record Widget(String id, String queryId, @JsonIgnore String savedQueryId, String title, int x, int y, int w, int h) {}
    record DashboardInput(@NotBlank @Size(max = 120) String title, @Size(max = MAX_WIDGETS) List<@NotNull @Valid WidgetInput> widgets,
                          @Size(max = 12) List<@NotNull Filter> filters) {}
    record WidgetInput(@NotBlank @Size(max = 100) String id, @NotBlank @Size(max = 100) String queryId,
                       @NotBlank @Size(max = 120) String title, @Min(0) @Max(11) int x, @Min(0) @Max(1000) int y,
                       @Min(1) @Max(12) int w, @Min(1) @Max(12) int h) {}
    record AddWidgetInput(@Size(max = 100) String queryId, @Size(max = 100) String savedQueryId, @Size(max = 120) String title) {}
    record WidgetData(QueryResult result, JsonNode chart) {}
}
