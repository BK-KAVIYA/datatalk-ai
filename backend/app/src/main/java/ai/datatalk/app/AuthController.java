package ai.datatalk.app;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class AuthController {
    private static final String REFRESH_COOKIE = "datatalk_refresh";
    private final AuthService auth;
    private final WorkspaceStore store;
    private final boolean secureCookie;
    private final Map<String, Attempts> attempts = new ConcurrentHashMap<>();

    AuthController(AuthService auth, WorkspaceStore store, @Value("${AUTH_COOKIE_SECURE:true}") boolean secureCookie) {
        this.auth = auth;
        this.store = store;
        this.secureCookie = secureCookie;
    }

    @GetMapping("/auth/setup")
    Map<String, Boolean> status() {
        return Map.of("required", auth.setupRequired());
    }

    @PostMapping(path = "/auth/setup", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginResponse> setup(@Valid @RequestBody SetupInput input, HttpServletRequest request) {
        allowAuthentication(request);
        var session = auth.setup(input.email(), input.password(), input.displayName(), input.setupToken());
        store.audit(session.user(), "ADMIN_SETUP", null, true, 0);
        return loginResponse(session, HttpStatus.CREATED);
    }

    @PostMapping(path = "/auth/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginInput input, HttpServletRequest request) {
        allowAuthentication(request);
        long start = System.nanoTime();
        try {
            var session = auth.login(input.email(), input.password());
            store.audit(session.user(), "LOGIN", null, true, elapsed(start));
            return loginResponse(session, HttpStatus.OK);
        } catch (ApiException denied) {
            store.audit(null, "LOGIN", null, false, elapsed(start));
            throw denied;
        }
    }

    @PostMapping("/auth/refresh")
    ResponseEntity<LoginResponse> refresh(@CookieValue(value = REFRESH_COOKIE, required = false) String token,
                                           HttpServletRequest request) {
        requireSameSite(request);
        return loginResponse(auth.refresh(token), HttpStatus.OK);
    }

    @PostMapping("/auth/logout")
    ResponseEntity<Void> logout(@CookieValue(value = REFRESH_COOKIE, required = false) String token,
                               HttpServletRequest request) {
        requireSameSite(request);
        auth.logout(SecurityConfig.bearer(request), token);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    @GetMapping("/auth/me")
    ResponseEntity<AuthenticatedUser> currentUser(@AuthenticationPrincipal AuthenticatedUser actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(actor);
    }

    @GetMapping("/workspace/users")
    List<AuthenticatedUser> members(@AuthenticationPrincipal AuthenticatedUser actor) {
        return auth.members(actor);
    }

    @PostMapping("/workspace/users")
    ResponseEntity<AuthenticatedUser> addMember(@AuthenticationPrincipal AuthenticatedUser actor,
                                                 @Valid @RequestBody MemberInput member) {
        var result = auth.addMember(actor, member.email(), member.password(), member.displayName(), member.role());
        store.audit(actor, "MEMBER_CREATED", null, true, 0);
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PutMapping("/workspace/users/{id}/role")
    AuthenticatedUser role(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id,
                           @Valid @RequestBody RoleInput input) {
        AuthenticatedUser result = auth.setRole(actor, id, input.role());
        store.audit(actor, "MEMBER_ROLE_UPDATED", null, true, 0);
        return result;
    }

    private ResponseEntity<LoginResponse> loginResponse(AuthService.SessionResponse session, HttpStatus status) {
        return ResponseEntity.status(status)
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE, cookie(session.refreshToken(), session.cookieLifetime()).toString())
            .body(new LoginResponse(session.accessToken(), session.user()));
    }

    private ResponseCookie cookie(String value, Duration duration) {
        return ResponseCookie.from(REFRESH_COOKIE, value)
            .path("/api/v1/auth").httpOnly(true).secure(secureCookie).sameSite("Strict").maxAge(duration).build();
    }

    private void allowAuthentication(HttpServletRequest request) {
        requireSameSite(request);
        long minute = System.currentTimeMillis() / 60_000;
        if (attempts.size() >= 10_000) {
            attempts.entrySet().removeIf(entry -> entry.getValue().minute() != minute);
        }
        String address = request.getRemoteAddr();
        if (attempts.size() >= 10_000 && !attempts.containsKey(address)) {
            throw throttle();
        }
        Attempts current = attempts.compute(address, (key, previous) -> previous == null || previous.minute() != minute
            ? new Attempts(minute, 1) : new Attempts(minute, previous.count() + 1));
        if (current.count() > 30) {
            throw throttle();
        }
    }

    private static ApiException throttle() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many sign-in attempts. Try again shortly.");
    }

    private void requireSameSite(HttpServletRequest request) {
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        if ("cross-site".equals(fetchSite) || "same-site".equals(fetchSite) || !originMatches(request)) {
            throw ApiException.forbidden("Use the application's own site to authenticate.");
        }
    }

    private boolean originMatches(HttpServletRequest request) {
        String originHeader = request.getHeader(HttpHeaders.ORIGIN);
        if (originHeader == null) {
            return true;
        }
        try {
            URI origin = URI.create(originHeader);
            String authority = origin.getRawAuthority();
            boolean allowedScheme = "https".equals(origin.getScheme())
                || (!secureCookie && "http".equals(origin.getScheme()));
            return allowedScheme && authority != null && authority.equalsIgnoreCase(request.getHeader(HttpHeaders.HOST))
                && origin.getRawUserInfo() == null && origin.getRawPath().isEmpty()
                && origin.getRawQuery() == null && origin.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static long elapsed(long start) {
        return Duration.ofNanos(System.nanoTime() - start).toMillis();
    }

    private record Attempts(long minute, int count) {}
    record LoginResponse(String accessToken, AuthenticatedUser user) {}
    record LoginInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password) {}
    record SetupInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                      @NotBlank @Size(max = 120) String displayName, @NotBlank @Size(max = 512) String setupToken) {}
    record MemberInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                       @NotBlank @Size(max = 120) String displayName, @NotNull AuthService.Role role) {}
    record RoleInput(@NotNull AuthService.Role role) {}
}
