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
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class AuthController {
    private static final String REFRESH_COOKIE = "datatalk_refresh";
    static final String LINK_COOKIE = "datatalk_link";
    private final AuthService auth;
    private final WorkspaceStore store;
    private final boolean secureCookie;
    private final RateLimiter limiter;
    private final PublicSettings settings;
    private final TurnstileVerifier turnstile;
    private final UsageService usage;
    private final AccountDeletion deletion;

    AuthController(AuthService auth, WorkspaceStore store, RateLimiter limiter, PublicSettings settings,
                   TurnstileVerifier turnstile, UsageService usage, AccountDeletion deletion,
                   @Value("${AUTH_COOKIE_SECURE:true}") boolean secureCookie) {
        this.auth = auth;
        this.store = store;
        this.limiter = limiter;
        this.settings = settings;
        this.turnstile = turnstile;
        this.usage = usage;
        this.deletion = deletion;
        this.secureCookie = secureCookie;
    }

    @GetMapping("/auth/setup")
    Map<String, Boolean> status() {
        return Map.of("required", auth.setupRequired());
    }

    @GetMapping("/auth/options")
    AuthOptions options() {
        return new AuthOptions(settings.publicMode(), settings.publicMode() && settings.turnstileConfigured(),
            settings.providers().stream().sorted().toList(), settings.turnstileSiteKey());
    }

    @PostMapping(path = "/auth/setup", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginResponse> setup(@Valid @RequestBody SetupInput input, HttpServletRequest request) {
        allowAuthentication(request);
        var session = auth.setup(input.email(), input.password(), input.displayName(), input.setupToken());
        store.audit(session.user(), "ADMIN_SETUP", null, true, 0);
        return loginResponse(session, HttpStatus.CREATED);
    }

    @PostMapping(path = "/auth/signup", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginResponse> signup(@Valid @RequestBody SignupInput input, HttpServletRequest request) {
        if (!settings.publicMode() || !settings.turnstileConfigured()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SIGNUP_DISABLED", "Sign-up is not available.");
        }
        requireSameSite(request);
        limiter.check("signup", request.getRemoteAddr(), 5, Duration.ofHours(1));
        if (!turnstile.verify(input.captchaToken(), request.getRemoteAddr())) {
            throw ApiException.badRequest("CAPTCHA_FAILED", "Verification failed. Please try again.");
        }
        String hash = auth.hashPassword(input.password());
        var account = auth.createAccount(input.email(), hash, input.displayName(), null);
        var session = auth.openSession(account);
        store.audit(session.user(), "SIGNUP_EMAIL", null, true, 0);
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
    ResponseEntity<CurrentUser> currentUser(@AuthenticationPrincipal AuthenticatedUser actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new CurrentUser(actor.id(),
            actor.workspaceId(), actor.email(), actor.displayName(), actor.role(), actor.platformAdmin(),
            usage.today(actor)));
    }

    /**
     * Starts linking a provider to the signed-in account: the single-use ticket goes on this browser as the
     * {@code datatalk_link} cookie (never in a URL), and the app then navigates to the returned start URL.
     */
    @PostMapping("/auth/oauth2/link/{provider}")
    ResponseEntity<LinkStart> startLink(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String provider,
                                        HttpServletRequest request) {
        if (!settings.providers().contains(provider)) {
            throw ApiException.notFound("This sign-in method is not available.");
        }
        requireSameSite(request);
        String ticket = auth.createLinkTicket(actor.id(), provider);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE, linkCookie(ticket, AuthService.LINK_TICKET_LIFETIME, secureCookie).toString())
            .body(new LinkStart(OAuthLoginHandlers.AUTHORIZATION_BASE + "/" + provider));
    }

    @GetMapping("/auth/identities")
    ResponseEntity<AuthService.SignInMethods> identities(@AuthenticationPrincipal AuthenticatedUser actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(auth.signInMethods(actor.id()));
    }

    @DeleteMapping("/auth/identities/{provider}")
    ResponseEntity<Void> unlink(@AuthenticationPrincipal AuthenticatedUser actor, @PathVariable String provider) {
        auth.unlinkIdentity(actor.id(), provider);
        store.audit(actor, "IDENTITY_UNLINKED", null, true, 0);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/auth/account")
    ResponseEntity<Void> deleteAccount(@AuthenticationPrincipal AuthenticatedUser actor,
                                       @RequestBody(required = false) DeleteAccountInput input, HttpServletRequest request) {
        if (!settings.publicMode()) {
            throw ApiException.notFound("Not found.");
        }
        requireSameSite(request);
        deletion.requireDeletable(actor);
        String confirm = input == null || input.confirmEmail() == null ? "" : input.confirmEmail();
        if (confirm.isBlank()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "Confirm your email address to delete the account.");
        }
        if (!AuthService.normalizeEmail(confirm).equals(AuthService.normalizeEmail(actor.email()))) {
            throw ApiException.badRequest("CONFIRMATION_MISMATCH", "The email address does not match this account.");
        }
        deletion.delete(actor);
        store.audit(actor, "ACCOUNT_DELETED", null, true, 0);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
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
        return refreshCookie(value, duration, secureCookie);
    }

    /** The refresh cookie, shared with the provider sign-in handler so both set it identically. */
    static ResponseCookie refreshCookie(String value, Duration duration, boolean secure) {
        return ResponseCookie.from(REFRESH_COOKIE, value)
            .path("/api/v1/auth").httpOnly(true).secure(secure).sameSite("Strict").maxAge(duration).build();
    }

    /** The link-ticket cookie, shared with the provider sign-in handler, which clears it on every callback. */
    static ResponseCookie linkCookie(String value, Duration duration, boolean secure) {
        return ResponseCookie.from(LINK_COOKIE, value)
            .path("/api/v1/auth/oauth2").httpOnly(true).secure(secure).sameSite("Lax").maxAge(duration).build();
    }

    private void allowAuthentication(HttpServletRequest request) {
        requireSameSite(request);
        limiter.check("auth", request.getRemoteAddr(), 30, Duration.ofMinutes(1));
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

    record CurrentUser(String id, String workspaceId, String email, String displayName, String role,
                       boolean platformAdmin, UsageService.Usage usage) {}

    record AuthOptions(boolean publicSignup, boolean emailSignup, List<String> providers, String turnstileSiteKey) {}
    record LinkStart(String url) {}
    record LoginResponse(String accessToken, AuthenticatedUser user) {}
    record SignupInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                       @NotBlank @Size(min = 1, max = 80) String displayName, @Size(max = 4096) String captchaToken) {}
    record LoginInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password) {}
    record SetupInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                      @NotBlank @Size(max = 120) String displayName, @NotBlank @Size(max = 512) String setupToken) {}
    record MemberInput(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 256) String password,
                       @NotBlank @Size(max = 120) String displayName, @NotNull AuthService.Role role) {}
    record DeleteAccountInput(String confirmEmail) {}
    record RoleInput(@NotNull AuthService.Role role) {}
}
