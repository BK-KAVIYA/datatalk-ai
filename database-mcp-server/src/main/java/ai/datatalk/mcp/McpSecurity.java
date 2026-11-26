package ai.datatalk.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Configuration(proxyBeanMethods = false)
class McpSecurity {
    static final String WORKSPACE_HEADER = "X-DataTalk-Workspace";
    static final String WORKSPACE_ATTRIBUTE = "ai.datatalk.mcp.authenticatedWorkspace";
    static final int MAX_REQUEST_BYTES = 256 * 1024;

    @Bean
    SecurityFilterChain mcpSecurityChain(HttpSecurity http, McpSettings settings) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                .addFilterBefore(new ServiceFilter(settings.serviceCredential()), AnonymousAuthenticationFilter.class)
                .build();
    }

    private static final class ServiceFilter extends OncePerRequestFilter {
        private final byte[] expected;

        private ServiceFilter(String secret) {
            expected = ("Bearer " + secret).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            String path = request.getServletPath();
            return path.equals("/actuator/health") || path.equals("/actuator/health/readiness") ||
                    path.equals("/actuator/health/liveness");
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (request.getHeader("Origin") != null) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
            String bearer = request.getHeader("Authorization");
            if (bearer == null || !MessageDigest.isEqual(expected, bearer.getBytes(StandardCharsets.UTF_8))) {
                response.setHeader("WWW-Authenticate", "Bearer");
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            if (request.getServletPath().equals("/actuator/prometheus")) {
                chain.doFilter(request, response);
                return;
            }
            String workspace = request.getHeader(WORKSPACE_HEADER);
            if (workspace == null || !workspace.matches("[A-Za-z0-9_-]{1,96}")) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
            if (request.getContentLengthLong() > MAX_REQUEST_BYTES) {
                response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
                return;
            }
            request.setAttribute(WORKSPACE_ATTRIBUTE, workspace);
            chain.doFilter(request, response);
        }
    }
}
