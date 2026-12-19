package ai.datatalk.app;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Platform-administrator view of all accounts. Public mode only; private installs get 404. */
@RestController
@RequestMapping("/api/v1/admin")
class PlatformAdminController {
    static final int PAGE_SIZE = 25;

    private final MongoTemplate mongo;
    private final PublicSettings settings;
    private final WorkspaceStore store;
    private final Clock clock = Clock.systemUTC();

    PlatformAdminController(MongoTemplate mongo, PublicSettings settings, WorkspaceStore store) {
        this.mongo = mongo;
        this.settings = settings;
        this.store = store;
    }

    @GetMapping("/users")
    List<AdminUser> users(@AuthenticationPrincipal AuthenticatedUser actor,
                          @RequestParam(defaultValue = "") String query,
                          @RequestParam(defaultValue = "0") int page) {
        authorize(actor);
        var search = new Query().with(Sort.by(Sort.Direction.DESC, "createdAt")).skip((long) Math.max(0, page) * PAGE_SIZE)
            .limit(PAGE_SIZE);
        String text = query.strip();
        if (!text.isEmpty()) {
            Pattern literal = Pattern.compile(Pattern.quote(text), Pattern.CASE_INSENSITIVE);
            search.addCriteria(new Criteria().orOperator(Criteria.where("email").regex(literal),
                Criteria.where("displayName").regex(literal)));
        }
        List<Account> accounts = mongo.find(search, Account.class, "users");
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        String todayKey = today.toString();
        String monthPrefix = todayKey.substring(0, 7);
        Map<String, int[]> totals = new HashMap<>();
        if (!accounts.isEmpty()) {
            var usage = Query.query(Criteria.where("userId").in(accounts.stream().map(Account::id).toList())
                .and("day").regex("^" + Pattern.quote(monthPrefix + "-")));
            for (Document document : mongo.find(usage, Document.class, UsageService.COLLECTION)) {
                int questions = document.get("questions") instanceof Number number ? number.intValue() : 0;
                int[] sums = totals.computeIfAbsent(document.getString("userId"), key -> new int[2]);
                sums[1] += questions;
                if (todayKey.equals(document.getString("day"))) {
                    sums[0] += questions;
                }
            }
        }
        return accounts.stream().map(account -> {
            int[] sums = totals.getOrDefault(account.id(), new int[2]);
            return new AdminUser(account.id(), account.email(), account.displayName(),
                account.identitiesOrEmpty().stream().map(Account.Identity::provider).toList(), account.createdAt(),
                account.lastSeenAt(), account.enabled(), sums[0], sums[1]);
        }).toList();
    }

    @PutMapping("/users/{id}/enabled")
    AdminUserState setEnabled(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
                              @RequestBody EnabledInput input) {
        authorize(actor);
        if (!input.enabled() && actor.id().equals(id)) {
            throw ApiException.conflict("You cannot disable your own account.");
        }
        var result = mongo.updateFirst(Query.query(Criteria.where("_id").is(id)), new Update().set("enabled", input.enabled()),
            "users");
        if (result.getMatchedCount() == 0) {
            throw ApiException.notFound("This account does not exist.");
        }
        if (!input.enabled()) {
            mongo.remove(Query.query(Criteria.where("userId").is(id)), "refreshTokens");
        }
        store.audit(actor, input.enabled() ? "ACCOUNT_ENABLED" : "ACCOUNT_DISABLED", null, true, 0);
        return new AdminUserState(id, input.enabled());
    }

    private void authorize(AuthenticatedUser actor) {
        if (!settings.publicMode()) {
            throw ApiException.notFound("This resource does not exist.");
        }
        actor.requirePlatformAdmin();
    }

    record EnabledInput(boolean enabled) {}

    record AdminUserState(String id, boolean enabled) {}

    record AdminUser(String id, String email, String displayName, List<String> providers, Instant createdAt,
                     Instant lastSeenAt, boolean enabled, int questionsToday, int questionsThisMonth) {}
}
