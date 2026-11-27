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
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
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
    SecurityFilterChain apiSecurity(HttpSecurity http, AuthService auth, ObjectMapper mapper,
                                    @Value("${MCP_SERVICE_CREDENTIAL:}") String serviceCredential) throws Exception {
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
                .requestMatchers(HttpMethod.GET, "/api/v1/auth/setup", "/api/v1/auth/providers",
                    "/api/v1/auth/google/start", "/api/v1/auth/google/callback", "/actuator/health", "/actuator/health/**",
                    "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/auth/setup", "/api/v1/auth/login", "/api/v1/auth/refresh",
                    "/api/v1/auth/logout", "/api/v1/auth/register", "/api/v1/auth/verify-email",
                    "/api/v1/auth/verification/resend", "/api/v1/auth/password/forgot", "/api/v1/auth/password/reset").permitAll()
                // Metrics are platform-wide, so a workspace role must never unlock them.
                .requestMatchers("/actuator/prometheus").hasRole("SUPER_ADMIN")
                .requestMatchers("/api/v1/**").authenticated()
                .anyRequest().denyAll())
            .addFilterBefore(new BearerFilter(auth, mapper, serviceCredential), AnonymousAuthenticationFilter.class);
        return http.build();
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
                        List.of(new SimpleGrantedAuthority("ROLE_SUPER_ADMIN"))));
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
                    context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + actor.platformRole()),
                            new SimpleGrantedAuthority("WORKSPACE_" + actor.role()))));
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
