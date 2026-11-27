package ai.datatalk.app;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class AuthController {
    private static final String REFRESH_COOKIE = "datatalk_refresh";
    private static final int FAILURES_PER_ACCOUNT = 10;
    private static final Duration ACCOUNT_LOCK_WINDOW = Duration.ofMinutes(15);
    private final AuthService auth;
    private final GoogleSignIn google;
    private final DemoConnections demo;
    private final WorkspaceStore store;
    private final boolean secureCookie;
    private final int attemptsPerMinute;
    private final Map<String, Attempts> attempts = new ConcurrentHashMap<>();
    private final Map<String, Attempts> accountFailures = new ConcurrentHashMap<>();

    AuthController(AuthService auth, GoogleSignIn google, DemoConnections demo, WorkspaceStore store,
                   @Value("${AUTH_COOKIE_SECURE:true}") boolean secureCookie,
                   @Value("${AUTH_RATE_LIMIT_PER_MINUTE:30}") int attemptsPerMinute) {
        this.attemptsPerMinute = attemptsPerMinute;
        this.auth = auth;
        this.google = google;
        this.demo = demo;
        this.store = store;
        this.secureCookie = secureCookie;
    }

    @GetMapping("/auth/setup")
    Map<String, Boolean> status() {
        return Map.of("required", auth.setupRequired());
    }

    /** What the sign-in screens may offer on this instance. */
    @GetMapping("/auth/providers")
    Map<String, Boolean> providers() {
        var result = new LinkedHashMap<String, Boolean>();
        result.put("setupRequired", auth.setupRequired());
        result.put("registration", auth.registrationEnabled());
        result.put("google", google.enabled());
        result.put("emailVerification", auth.verificationRequired());
        result.put("passwordReset", auth.passwordResetAvailable());
        result.put("demo", demo.available());
        return result;
    }

    @PostMapping(path = "/auth/setup", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginResponse> setup(@Valid @RequestBody SetupInput input, HttpServletRequest request) {
        allowAuthentication(request);
        var session = auth.setup(input.email(), input.password(), input.displayName(), input.setupToken(), client(request));
        store.audit(session.user(), "ADMIN_SETUP", null, true, 0);
        return loginResponse(session, HttpStatus.CREATED);
    }

    @PostMapping(path = "/auth/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> register(@Valid @RequestBody RegisterInput input, HttpServletRequest request) {
        allowAuthentication(request);
        var registration = auth.register(input.email(), input.password(), input.displayName(),
            Boolean.TRUE.equals(input.rememberMe()), client(request));
        if (registration.session() == null) {
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .body(Map.of("verificationRequired", true));
        }
        store.audit(registration.session().user(), "REGISTERED", null, true, 0);
        return loginResponse(registration.session(), HttpStatus.CREATED);
    }

    @PostMapping(path = "/auth/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginInput input, HttpServletRequest request) {
        allowAuthentication(request);
        String account = AuthService.normalizeEmail(input.email());
        Attempts failures = accountFailures.get(account);
        if (failures != null && failures.count() >= FAILURES_PER_ACCOUNT
            && System.currentTimeMillis() - failures.since() < ACCOUNT_LOCK_WINDOW.toMillis()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "ACCOUNT_LOCKED",
                "Too many failed sign-in attempts for this account. Try again in 15 minutes or reset your password.");
        }
        long start = System.nanoTime();
        try {
            var session = auth.login(input.email(), input.password(), Boolean.TRUE.equals(input.rememberMe()), client(request));
            accountFailures.remove(account);
            store.audit(session.user(), "LOGIN", null, true, elapsed(start));
            return loginResponse(session, HttpStatus.OK);
        } catch (ApiException denied) {
            if (denied.status() == HttpStatus.UNAUTHORIZED) {
                recordFailure(account);
            }
            store.audit(null, "LOGIN", null, false, elapsed(start));
            throw denied;
        }
    }

    @PostMapping(path = "/auth/verify-email", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginResponse> verifyEmail(@Valid @RequestBody TokenInput input, HttpServletRequest request) {
        allowAuthentication(request);
        var session = auth.verifyEmail(input.token(), client(request));
        store.audit(session.user(), "EMAIL_VERIFIED", null, true, 0);
        return loginResponse(session, HttpStatus.OK);
    }

    @PostMapping(path = "/auth/verification/resend", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String, Boolean>> resendVerification(@Valid @RequestBody EmailInput input, HttpServletRequest request) {
        allowAuthentication(request);
        auth.resendVerification(input.email());
        return ResponseEntity.accepted().body(Map.of("accepted", true));
    }

    @PostMapping(path = "/auth/password/forgot", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String, Boolean>> forgotPassword(@Valid @RequestBody EmailInput input, HttpServletRequest request) {
        allowAuthentication(request);
        auth.forgotPassword(input.email());
        return ResponseEntity.accepted().body(Map.of("accepted", true));
    }

    @PostMapping(path = "/auth/password/reset", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> resetPassword(@Valid @RequestBody ResetInput input, HttpServletRequest request) {
        allowAuthentication(request);
        auth.resetPassword(input.token(), input.password());
        return ResponseEntity.noContent().build();
    }

    @PutMapping(path = "/auth/password", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> changePassword(@AuthenticationPrincipal AuthenticatedUser actor,
                                        @Valid @RequestBody ChangePasswordInput input, HttpServletRequest request) {
        allowAuthentication(request);
        auth.changePassword(actor, input.currentPassword(), input.newPassword(), auth.sessionId(SecurityConfig.bearer(request)));
        store.audit(actor, "PASSWORD_CHANGED", null, true, 0);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/auth/google/start")
    ResponseEntity<Void> googleStart(@RequestParam(defaultValue = "false") boolean remember, HttpServletRequest request) {
        requireSameSite(request);
        allowAuthentication(request);
        var start = google.start(remember);
        // Lax, because the callback arrives as a top-level navigation from Google.
        var state = ResponseCookie.from(GoogleSignIn.STATE_COOKIE, start.state()).path("/api/v1/auth/google")
            .httpOnly(true).secure(secureCookie).sameSite("Lax").maxAge(start.lifetime()).build();
        return ResponseEntity.status(HttpStatus.FOUND).location(start.location()).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE, state.toString()).build();
    }

    @GetMapping("/auth/google/callback")
    ResponseEntity<Void> googleCallback(@RequestParam(required = false) String state, @RequestParam(required = false) String code,
                                        @RequestParam(required = false) String error,
                                        @CookieValue(value = GoogleSignIn.STATE_COOKIE, required = false) String cookieState,
                                        HttpServletRequest request) {
        var clearState = ResponseCookie.from(GoogleSignIn.STATE_COOKIE, "").path("/api/v1/auth/google")
            .httpOnly(true).secure(secureCookie).sameSite("Lax").maxAge(Duration.ZERO).build();
        try {
            rateLimit(request); // a cross-site navigation from Google by design; the state cookie binds it to this browser
            if (error != null) {
                return redirect("/login?error=google_cancelled", clearState, null);
            }
            var identity = google.complete(state, cookieState, code);
            var session = auth.googleSignIn(identity.subject(), identity.email(), identity.name(), identity.remember(),
                client(request));
            store.audit(session.user(), "LOGIN_GOOGLE", null, true, 0);
            return redirect("/", clearState, cookie(session.refreshToken(), session.cookieLifetime()));
        } catch (ApiException failure) {
            store.audit(null, "LOGIN_GOOGLE", null, false, 0);
            String reason = "REGISTRATION_DISABLED".equals(failure.code()) ? "registration_disabled"
                : "GOOGLE_EMAIL_UNVERIFIED".equals(failure.code()) ? "google_unverified" : "google_failed";
            return redirect("/login?error=" + reason, clearState, null);
        }
    }

    @PostMapping("/auth/refresh")
    ResponseEntity<LoginResponse> refresh(@CookieValue(value = REFRESH_COOKIE, required = false) String token,
                                           HttpServletRequest request) {
        requireSameSite(request);
        return loginResponse(auth.refresh(token, client(request)), HttpStatus.OK);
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

    @PutMapping("/auth/me")
    AuthenticatedUser updateProfile(@AuthenticationPrincipal AuthenticatedUser actor, @Valid @RequestBody ProfileInput input) {
        return auth.updateProfile(actor, input.displayName());
    }

    @GetMapping("/auth/sessions")
    List<AuthService.SessionView> sessions(@AuthenticationPrincipal AuthenticatedUser actor, HttpServletRequest request) {
        return auth.sessions(actor, auth.sessionId(SecurityConfig.bearer(request)));
    }

    @DeleteMapping("/auth/sessions/{id}")
    ResponseEntity<Void> revokeSession(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String id) {
        auth.revokeSession(actor, id);
        store.audit(actor, "SESSION_REVOKED", null, true, 0);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/auth/sessions/revoke-others")
    Map<String, Long> revokeOtherSessions(@AuthenticationPrincipal AuthenticatedUser actor, HttpServletRequest request) {
        long revoked = auth.revokeOtherSessions(actor, auth.sessionId(SecurityConfig.bearer(request)));
        store.audit(actor, "SESSIONS_REVOKED", null, true, 0);
        return Map.of("revoked", revoked);
    }

    @GetMapping("/workspace")
    AuthService.WorkspaceView workspace(@AuthenticationPrincipal AuthenticatedUser actor) {
        return auth.workspace(actor);
    }

    @PostMapping("/onboarding/complete")
    AuthenticatedUser completeOnboarding(@AuthenticationPrincipal AuthenticatedUser actor) {
        return auth.completeOnboarding(actor);
    }

    @PostMapping("/onboarding/demo")
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.CREATED)
    List<ConnectionService.ConnectionView> provisionDemo(@AuthenticationPrincipal AuthenticatedUser actor) {
        var created = demo.provision(actor);
        store.audit(actor, "DEMO_CONNECTIONS_ADDED", null, true, 0);
        return created;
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

    private ResponseEntity<Void> redirect(String path, ResponseCookie state, ResponseCookie session) {
        var response = ResponseEntity.status(HttpStatus.FOUND).location(URI.create(path)).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE, state.toString());
        if (session != null) {
            response.header(HttpHeaders.SET_COOKIE, session.toString());
        }
        return response.build();
    }

    /** A null lifetime makes a browser-session cookie (no "remember me"). */
    private ResponseCookie cookie(String value, Duration duration) {
        var builder = ResponseCookie.from(REFRESH_COOKIE, value)
            .path("/api/v1/auth").httpOnly(true).secure(secureCookie).sameSite("Strict");
        if (duration != null) {
            builder.maxAge(duration);
        }
        return builder.build();
    }

    private static AuthService.Client client(HttpServletRequest request) {
        String agent = request.getHeader(HttpHeaders.USER_AGENT);
        return new AuthService.Client(agent == null ? null : agent.substring(0, Math.min(agent.length(), 300)),
            request.getRemoteAddr());
    }

    private void recordFailure(String account) {
        long now = System.currentTimeMillis();
        if (accountFailures.size() >= 50_000) {
            accountFailures.entrySet().removeIf(entry -> now - entry.getValue().since() > ACCOUNT_LOCK_WINDOW.toMillis());
        }
        accountFailures.compute(account, (key, previous) -> previous == null
            || now - previous.since() > ACCOUNT_LOCK_WINDOW.toMillis() ? new Attempts(now, 1)
            : new Attempts(previous.since(), previous.count() + 1));
    }

    private void allowAuthentication(HttpServletRequest request) {
        requireSameSite(request);
        rateLimit(request);
    }

    private void rateLimit(HttpServletRequest request) {
        long minute = System.currentTimeMillis() / 60_000;
        if (attempts.size() >= 10_000) {
            attempts.entrySet().removeIf(entry -> entry.getValue().since() != minute);
        }
        String address = request.getRemoteAddr();
        if (attempts.size() >= 10_000 && !attempts.containsKey(address)) {
            throw throttle();
        }
        Attempts current = attempts.compute(address, (key, previous) -> previous == null || previous.since() != minute
            ? new Attempts(minute, 1) : new Attempts(minute, previous.count() + 1));
        if (current.count() > attemptsPerMinute) {
            throw throttle();
        }
    }

    private static ApiException throttle() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many sign-in attempts. Try again shortly.");
    }

    /**
     * CSRF defence for cookie-authenticated endpoints: the refresh cookie is SameSite=Strict and scoped to /api/v1/auth,
     * and these requests must come from the application's own origin. All other API calls use bearer tokens, which
     * browsers never attach automatically.
     */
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

    private record Attempts(long since, int count) {}
    record LoginResponse(String accessToken, AuthenticatedUser user) {}
    record LoginInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                      Boolean rememberMe) {}
    record RegisterInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                         @NotBlank @Size(max = 120) String displayName, Boolean rememberMe) {}
    record SetupInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                      @NotBlank @Size(max = 120) String displayName, @NotBlank @Size(max = 512) String setupToken) {}
    record TokenInput(@NotBlank @Size(max = 128) String token) {}
    record EmailInput(@NotBlank @Email @Size(max = 254) String email) {}
    record ResetInput(@NotBlank @Size(max = 128) String token, @NotBlank @Size(max = 256) String password) {}
    record ChangePasswordInput(@Size(max = 256) String currentPassword, @NotBlank @Size(max = 256) String newPassword) {}
    record ProfileInput(@NotBlank @Size(max = 120) String displayName) {}
    record MemberInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                       @NotBlank @Size(max = 120) String displayName, @NotNull AuthService.Role role) {}
    record RoleInput(@NotNull AuthService.Role role) {}
}
