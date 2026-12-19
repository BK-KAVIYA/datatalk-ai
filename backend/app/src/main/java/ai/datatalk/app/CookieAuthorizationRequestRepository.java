package ai.datatalk.app;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.stereotype.Component;

/** Keeps the in-flight OAuth authorization request in a sealed cookie, so the server stays stateless. */
@Component
class CookieAuthorizationRequestRepository implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {
    static final String COOKIE = "datatalk_oauth";
    private static final String PATH = "/api/v1/auth/oauth2";
    private static final Duration LIFETIME = Duration.ofSeconds(300);
    private static final ObjectInputFilter FILTER = ObjectInputFilter.Config.createFilter(
        "org.springframework.security.**;java.util.**;java.lang.**;java.time.**;"
            + "maxdepth=20;maxarray=1000;maxrefs=1000;maxbytes=16384;!*");

    private final SealedCookies sealed;
    private final boolean secure;

    CookieAuthorizationRequestRepository(SealedCookies sealed, @Value("${AUTH_COOKIE_SECURE:true}") boolean secure) {
        this.sealed = sealed;
        this.secure = secure;
    }

    @Override
    public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
        if (request.getCookies() == null) {
            return null;
        }
        for (Cookie cookie : request.getCookies()) {
            if (COOKIE.equals(cookie.getName())) {
                return sealed.open(cookie.getValue()).map(this::deserialize).orElse(null);
            }
        }
        return null;
    }

    @Override
    public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorizationRequest,
                                         HttpServletRequest request, HttpServletResponse response) {
        if (authorizationRequest == null) {
            clear(response);
            return;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(authorizationRequest);
        } catch (IOException error) {
            throw new IllegalStateException("Could not serialize the authorization request.", error);
        }
        response.addHeader(HttpHeaders.SET_COOKIE, cookie(sealed.seal(bytes.toByteArray()), LIFETIME).toString());
    }

    @Override
    public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request, HttpServletResponse response) {
        OAuth2AuthorizationRequest loaded = loadAuthorizationRequest(request);
        clear(response);
        return loaded;
    }

    private void clear(HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString());
    }

    private ResponseCookie cookie(String value, Duration maxAge) {
        return ResponseCookie.from(COOKIE, value).path(PATH).httpOnly(true).secure(secure).sameSite("Lax")
            .maxAge(maxAge).build();
    }

    /** Called only on bytes that passed AES-GCM authentication; the filter is a second line of defence. */
    private OAuth2AuthorizationRequest deserialize(byte[] bytes) {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            in.setObjectInputFilter(FILTER);
            return in.readObject() instanceof OAuth2AuthorizationRequest found ? found : null;
        } catch (IOException | ClassNotFoundException | RuntimeException error) {
            return null;
        }
    }
}
