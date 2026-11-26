package ai.datatalk.app;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import ai.datatalk.mcp.DatabaseMcpClient;
import ai.datatalk.shared.Uql;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/reports")
class ReportsController {
    private static final String REPORTS = "reports";
    private static final Duration REPORT_RETENTION = Duration.ofDays(90);
    private final MongoTemplate mongo;
    private final WorkspaceStore store;
    private final ConnectionService connections;
    private final DatabaseMcpClient mcp;
    private final ReportRenderer renderer;

    ReportsController(MongoTemplate mongo, WorkspaceStore store, ConnectionService connections, DatabaseMcpClient mcp,
                      ReportRenderer renderer) {
        this.mongo = mongo;
        this.store = store;
        this.connections = connections;
        this.mcp = mcp;
        this.renderer = renderer;
    }

    @GetMapping
    List<Report> list(@AuthenticationPrincipal AuthenticatedUser actor,
                      @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "100") int size) {
        return mongo.find(WorkspaceStore.paginate(query(where("workspaceId").is(actor.workspaceId())
            .and("expiresAt").gt(Instant.now())), "createdAt", page, size), Report.class, REPORTS);
    }

    @PostMapping("/generate")
    @ResponseStatus(HttpStatus.CREATED)
    Report create(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody ReportInput input) {
        actor.requireAnalyst();
        var execution = store.queryRun(actor, input.queryId());
        connections.requireActive(actor, execution.connectionId());
        mcp.validate(actor.workspaceId(), execution.connectionId(), execution.query());
        Instant now = Instant.now();
        var report = mongo.insert(new Report(WorkspaceStore.id(), actor.workspaceId(), actor.id(), input.queryId(),
            execution.connectionId(), store.encode(execution.query()), WorkspaceStore.displayTitle(input.title(), execution.question()),
            input.format(), now, now.plus(REPORT_RETENTION)), REPORTS);
        store.audit(actor, "REPORT_CREATED", report.connectionId(), true, 0);
        return report;
    }

    @GetMapping("/{id}/download")
    ResponseEntity<byte[]> download(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        var report = mongo.findOne(query(where("workspaceId").is(actor.workspaceId()).and("_id").is(id)
            .and("expiresAt").gt(Instant.now())), Report.class, REPORTS);
        if (report == null) {
            throw ApiException.notFound("This report does not exist or has expired.");
        }
        var connection = connections.requireActive(actor, report.connectionId());
        Uql plan = store.parse(report.queryJson(), Uql.class);
        long start = System.nanoTime();
        boolean success = false;
        try {
            var result = mcp.execute(actor.workspaceId(), report.connectionId(), plan);
            byte[] bytes = renderer.render(report.format(), report.title(), connection.name(), result);
            success = true;
            return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(report.format().mediaType))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                    .filename("datatalk-report." + report.format().extension).build().toString())
                .body(bytes);
        } finally {
            store.audit(actor, "REPORT_DOWNLOAD", report.connectionId(), success, (System.nanoTime() - start) / 1_000_000);
        }
    }

    enum Format {
        CSV("csv", "text/csv;charset=UTF-8"),
        EXCEL("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        PDF("pdf", "application/pdf");

        final String extension;
        final String mediaType;

        Format(String extension, String mediaType) {
            this.extension = extension;
            this.mediaType = mediaType;
        }
    }

    record ReportInput(@NotBlank @Size(max = 100) String queryId, @NotNull Format format,
                       @Size(max = 120) String title) {}
    record Report(@Id String id, @JsonIgnore String workspaceId, @JsonIgnore String ownerId, String queryId,
                  String connectionId, @JsonIgnore String queryJson, String title, Format format,
                  Instant createdAt, Instant expiresAt) {}
}
