package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.Cookie;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

class CookieAuthorizationRequestRepositoryTest {
    private final SealedCookies sealed = new SealedCookies("secret-one");
    private final CookieAuthorizationRequestRepository repo = new CookieAuthorizationRequestRepository(sealed, true);

    private static OAuth2AuthorizationRequest request() {
        return OAuth2AuthorizationRequest.authorizationCode()
            .authorizationUri("https://github.com/login/oauth/authorize").clientId("cid")
            .redirectUri("https://app.example/api/v1/auth/oauth2/callback/github")
            .scopes(java.util.Set.of("read:user", "user:email")).state("state-1")
            .attributes(Map.of("registration_id", "github")).build();
    }

    private static MockHttpServletRequest withCookie(String value) {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("datatalk_oauth", value));
        return request;
    }

    @Test
    void saveThenLoadReturnsSameStateAndAttributes() {
        var response = new MockHttpServletResponse();
        repo.saveAuthorizationRequest(request(), new MockHttpServletRequest(), response);
        String value = response.getCookie("datatalk_oauth").getValue();

        var loaded = repo.loadAuthorizationRequest(withCookie(value));
        assertThat(loaded).isNotNull();
        assertThat(loaded.getState()).isEqualTo("state-1");
        assertThat(loaded.getAttributes()).containsEntry("registration_id", "github");
        assertThat(loaded.getScopes()).containsExactlyInAnyOrder("read:user", "user:email");
        assertThat(loaded.getRedirectUri()).endsWith("/callback/github");
    }

    @Test
    void cookieAttributesAreLaxHttpOnlyScoped() {
        var response = new MockHttpServletResponse();
        repo.saveAuthorizationRequest(request(), new MockHttpServletRequest(), response);
        String header = response.getHeader("Set-Cookie");
        assertThat(header).contains("datatalk_oauth=", "HttpOnly", "Secure", "SameSite=Lax",
            "Path=/api/v1/auth/oauth2", "Max-Age=300");

        var insecure = new MockHttpServletResponse();
        new CookieAuthorizationRequestRepository(sealed, false)
            .saveAuthorizationRequest(request(), new MockHttpServletRequest(), insecure);
        assertThat(insecure.getHeader("Set-Cookie")).doesNotContain("Secure");
    }

    @Test
    void removeClearsCookie() {
        var response = new MockHttpServletResponse();
        repo.saveAuthorizationRequest(request(), new MockHttpServletRequest(), response);
        String value = response.getCookie("datatalk_oauth").getValue();

        var removal = new MockHttpServletResponse();
        var removed = repo.removeAuthorizationRequest(withCookie(value), removal);
        assertThat(removed).isNotNull();
        assertThat(removed.getState()).isEqualTo("state-1");
        assertThat(removal.getHeader("Set-Cookie")).contains("datatalk_oauth=;", "Max-Age=0", "Path=/api/v1/auth/oauth2");
    }

    @Test
    void forgedCookieIgnored() throws Exception {
        assertThat(repo.loadAuthorizationRequest(withCookie("garbage"))).isNull();
        // Validly sealed under another key: must be ignored.
        var out = new ByteArrayOutputStream();
        try (var oos = new ObjectOutputStream(out)) {
            oos.writeObject(request());
        }
        String foreign = new SealedCookies("other").seal(out.toByteArray());
        assertThat(repo.loadAuthorizationRequest(withCookie(foreign))).isNull();
        // Sealed under the right key but not an allowed type: must be rejected by the filter.
        out = new ByteArrayOutputStream();
        try (var oos = new ObjectOutputStream(out)) {
            oos.writeObject(new java.io.File("/tmp/x"));
        }
        assertThat(repo.loadAuthorizationRequest(withCookie(sealed.seal(out.toByteArray())))).isNull();
        assertThat(repo.loadAuthorizationRequest(new MockHttpServletRequest())).isNull();
    }
}
