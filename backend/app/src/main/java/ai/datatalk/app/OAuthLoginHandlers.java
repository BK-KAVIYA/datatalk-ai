package ai.datatalk.app;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Turns a completed provider sign-in into a DataTalk session, a linked identity, or a {@code /login?error=} redirect. */
@Component
class OAuthLoginHandlers implements AuthenticationSuccessHandler, AuthenticationFailureHandler {
    static final String AUTHORIZATION_BASE = "/api/v1/auth/oauth2/authorization";
    static final String CALLBACK_BASE = "/api/v1/auth/oauth2/callback/*";
    private static final Logger log = LoggerFactory.getLogger(OAuthLoginHandlers.class);

    private final OAuthAccounts accounts;
    private final AuthService auth;
    private final WorkspaceStore store;
    private final RateLimiter limiter;
    private final boolean secureCookie;

    OAuthLoginHandlers(OAuthAccounts accounts, AuthService auth, WorkspaceStore store, RateLimiter limiter,
                       @Value("${AUTH_COOKIE_SECURE:true}") boolean secureCookie) {
        this.accounts = accounts;
        this.auth = auth;
        this.store = store;
        this.limiter = limiter;
        this.secureCookie = secureCookie;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) throws IOException {
        long start = System.nanoTime();
        OAuthAccounts.ProviderIdentity identity = identity(authentication);
        if (identity == null) {
            clearLinkCookie(response);
            refuse(response, "oauth_failed", start);
            return;
        }
        String ip = request.getRemoteAddr();
        try {
            var outcome = accounts.resolve(identity, linkUserId(request, response, identity.provider()),
                () -> limiter.check("signup", ip, 5, Duration.ofHours(1)));
            switch (outcome) {
                case OAuthAccounts.SignIn signIn -> {
                    var session = auth.openSession(signIn.account());
                    response.addHeader(HttpHeaders.SET_COOKIE, AuthController.refreshCookie(session.refreshToken(),
                        session.cookieLifetime(), secureCookie).toString());
                    store.audit(session.user(), signIn.created()
                        ? "SIGNUP_" + identity.provider().toUpperCase(java.util.Locale.ROOT) : "OAUTH_LOGIN",
                        null, true, elapsed(start));
                    redirect(response, "/auth/complete");
                }
                case OAuthAccounts.Linked linked -> {
                    store.audit(linked.account().identity(), "IDENTITY_LINKED", null, true, elapsed(start));
                    redirect(response, "/settings?linked=" + identity.provider());
                }
                case OAuthAccounts.Refused refused -> refuse(response, refused.errorCode(), start);
            }
        } catch (ApiException failure) {
            refuse(response, "RATE_LIMITED".equals(failure.code()) ? "rate_limited" : "oauth_failed", start);
        } catch (RuntimeException failure) {
            log.warn("Provider sign-in failed provider={} type={}", identity.provider(), failure.getClass().getSimpleName());
            refuse(response, "oauth_failed", start);
        }
    }

    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
                                        AuthenticationException exception) throws IOException {
        log.info("Provider sign-in rejected type={}", exception.getClass().getSimpleName());
        clearLinkCookie(response);
        refuse(response, "oauth_failed", System.nanoTime());
    }

    /**
     * The account a link request targets, or null for an ordinary sign-in. Redeems the {@code datatalk_link} ticket
     * at most once (valid, unexpired and for this provider) and always clears the cookie.
     */
    String linkUserId(HttpServletRequest request, HttpServletResponse response, String provider) {
        clearLinkCookie(response);
        String ticket = null;
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if (AuthController.LINK_COOKIE.equals(cookie.getName())) {
                    ticket = cookie.getValue();
                }
            }
        }
        return ticket == null ? null : auth.redeemLinkTicket(ticket, provider).orElse(null);
    }

    private void clearLinkCookie(HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, AuthController.linkCookie("", Duration.ZERO, secureCookie).toString());
    }

    static OAuthAccounts.ProviderIdentity identity(Authentication authentication) {
        if (!(authentication instanceof OAuth2AuthenticationToken token)) {
            return null;
        }
        Map<String, Object> attributes = token.getPrincipal() instanceof OidcUser oidc
            ? oidc.getClaims() : token.getPrincipal().getAttributes();
        return switch (token.getAuthorizedClientRegistrationId()) {
            case "google" -> OAuthAccounts.ProviderIdentity.google(attributes);
            case "github" -> OAuthAccounts.ProviderIdentity.github(attributes);
            default -> null;
        };
    }

    private void refuse(HttpServletResponse response, String code, long start) throws IOException {
        store.audit(null, "OAUTH_LOGIN", null, false, elapsed(start));
        redirect(response, "/login?error=" + code);
    }

    /** A relative 302, so the browser stays on the origin it came from; tokens never go in the URL. */
    private static void redirect(HttpServletResponse response, String path) {
        response.setStatus(HttpServletResponse.SC_FOUND);
        response.setHeader(HttpHeaders.LOCATION, path);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    private static long elapsed(long start) {
        return Duration.ofNanos(System.nanoTime() - start).toMillis();
    }

    /** Limits OAuth starts to 20 a minute per client IP; runs before the authorization request redirect. */
    static OncePerRequestFilter startRateLimit(RateLimiter limiter) {
        return new OncePerRequestFilter() {
            @Override
            protected boolean shouldNotFilter(HttpServletRequest request) {
                return !request.getRequestURI().startsWith(request.getContextPath() + AUTHORIZATION_BASE + "/");
            }

            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
                try {
                    limiter.check("oauth-start", request.getRemoteAddr(), 20, Duration.ofMinutes(1));
                } catch (ApiException limited) {
                    redirect(response, "/login?error=rate_limited");
                    return;
                }
                chain.doFilter(request, response);
            }
        };
    }
}
