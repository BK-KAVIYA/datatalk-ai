package ai.datatalk.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class SecurityConfig {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, AuthService auth, ObjectMapper mapper, PublicSettings settings,
                                    ObjectProvider<ClientRegistrationRepository> registrations,
                                    CookieAuthorizationRequestRepository authorizationRequests,
                                    OAuthLoginHandlers oauthHandlers, RateLimiter limiter,
                                    @Value("${MCP_SERVICE_CREDENTIAL:}") String serviceCredential) throws Exception {
        ClientRegistrationRepository clients = registrations.getIfAvailable();
        if (clients != null) {
            providerSignIn(http, clients, authorizationRequests, oauthHandlers, limiter);
        }
        http
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // Bearer requests carry no ambient credentials. AuthController checks browser origin for cookie operations.
            .csrf(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .headers(headers -> headers
                .frameOptions(frame -> frame.deny())
                .contentTypeOptions(Customizer.withDefaults()))
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, failure) ->
                    writeError(response, mapper, 401, "UNAUTHENTICATED", "Sign in to continue."))
                .accessDeniedHandler((request, response, failure) ->
                    writeError(response, mapper, 403, "FORBIDDEN", "You do not have access to this resource.")))
            .authorizeHttpRequests(routes -> routes
                .dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC, jakarta.servlet.DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/auth/setup", "/api/v1/auth/options", "/actuator/health", "/actuator/health/**",
                    "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/auth/setup", "/api/v1/auth/signup", "/api/v1/auth/login",
                    "/api/v1/auth/refresh", "/api/v1/auth/logout").permitAll()
                .requestMatchers("/actuator/prometheus").hasRole(settings.publicMode() ? "PLATFORM_ADMIN" : "ADMIN")
                .requestMatchers("/api/v1/**").authenticated()
                .anyRequest().denyAll())
            .addFilterBefore(new BearerFilter(auth, mapper, serviceCredential), AnonymousAuthenticationFilter.class);
        return http.build();
    }

    /** Provider sign-in, wired only when at least one provider has credentials. */
    private static void providerSignIn(HttpSecurity http, ClientRegistrationRepository clients,
                                       CookieAuthorizationRequestRepository authorizationRequests,
                                       OAuthLoginHandlers handlers, RateLimiter limiter) throws Exception {
        http
            .oauth2Login(login -> login
                .clientRegistrationRepository(clients)
                // The frontend owns /login; naming it stops Spring generating a login page of its own.
                .loginPage("/login")
                .authorizationEndpoint(endpoint -> endpoint
                    .baseUri(OAuthLoginHandlers.AUTHORIZATION_BASE)
                    .authorizationRequestRepository(authorizationRequests))
                .redirectionEndpoint(endpoint -> endpoint.baseUri(OAuthLoginHandlers.CALLBACK_BASE))
                .userInfoEndpoint(userInfo -> userInfo.userService(GitHubEmails.userService()))
                // The provider access token is not needed after sign-in, so it is never kept.
                .authorizedClientRepository(new DiscardingAuthorizedClients())
                .successHandler(handlers)
                .failureHandler(handlers))
            .authorizeHttpRequests(routes -> routes
                .requestMatchers(HttpMethod.GET, "/api/v1/auth/oauth2/**").permitAll())
            .addFilterBefore(OAuthLoginHandlers.startRateLimit(limiter), OAuth2AuthorizationRequestRedirectFilter.class);
    }

    /** Sign-in uses the provider's token once to read the profile; nothing is stored afterwards. */
    private static final class DiscardingAuthorizedClients implements OAuth2AuthorizedClientRepository {
        @Override
        public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String registrationId, Authentication principal,
                                                                         HttpServletRequest request) {
            return null;
        }

        @Override
        public void saveAuthorizedClient(OAuth2AuthorizedClient client, Authentication principal,
                                         HttpServletRequest request, HttpServletResponse response) {
        }

        @Override
        public void removeAuthorizedClient(String registrationId, Authentication principal,
                                           HttpServletRequest request, HttpServletResponse response) {
        }
    }

    private static void writeError(HttpServletResponse response, ObjectMapper mapper, int status, String code, String message)
        throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), ApiErrors.body(code, message));
    }

    static String bearer(HttpServletRequest request) {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        return authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7) : null;
    }

    private static class BearerFilter extends OncePerRequestFilter {
        private final AuthService auth;
        private final ObjectMapper mapper;
        private final byte[] serviceCredential;

        BearerFilter(AuthService auth, ObjectMapper mapper, String serviceCredential) {
            this.auth = auth;
            this.mapper = mapper;
            this.serviceCredential = serviceCredential.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
            String token = bearer(request);
            if (token != null) {
                if (isMetricsService(request, token)) {
                    var context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("metrics-scraper", null,
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"), new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));
                    SecurityContextHolder.setContext(context);
                    chain.doFilter(request, response);
                    return;
                }
                AuthenticatedUser actor;
                try {
                    actor = auth.authenticate(token);
                } catch (org.springframework.dao.DataAccessException unavailable) {
                    writeError(response, mapper, 503, "METADATA_UNAVAILABLE", "Application storage is temporarily unavailable.");
                    return;
                }
                if (actor != null) {
                    var context = SecurityContextHolder.createEmptyContext();
                    var authorities = new java.util.ArrayList<SimpleGrantedAuthority>();
                    authorities.add(new SimpleGrantedAuthority("ROLE_" + actor.role()));
                    if (actor.platformAdmin()) {
                        authorities.add(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"));
                    }
                    context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null, authorities));
                    SecurityContextHolder.setContext(context);
                }
            }
            chain.doFilter(request, response);
        }

        private boolean isMetricsService(HttpServletRequest request, String token) {
            return "GET".equals(request.getMethod()) && "/actuator/prometheus".equals(request.getServletPath())
                && serviceCredential.length >= 32
                && MessageDigest.isEqual(serviceCredential, token.getBytes(StandardCharsets.UTF_8));
        }
    }
}
