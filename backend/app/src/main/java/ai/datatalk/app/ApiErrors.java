package ai.datatalk.app;

import ai.datatalk.mcp.McpGatewayException;
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.filter.OncePerRequestFilter;

@RestControllerAdvice
public class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorBody> expected(ApiException error) {
        return error(error.status(), error.code(), error.getMessage());
    }

    @ExceptionHandler({
        MethodArgumentNotValidException.class,
        HttpMessageNotReadableException.class,
        org.springframework.web.bind.ServletRequestBindingException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class
    })
    ResponseEntity<ErrorBody> invalidInput(Exception error) {
        String message = "Check the request fields and try again.";
        if (error instanceof MethodArgumentNotValidException validation && validation.getFieldError() != null) {
            message = "Check the value of " + validation.getFieldError().getField() + ".";
        }
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    @ExceptionHandler(McpGatewayException.class)
    ResponseEntity<ErrorBody> databaseFailure(McpGatewayException error) {
        HttpStatus status = switch (error.code()) {
            case "CONNECTION_NOT_FOUND" -> HttpStatus.NOT_FOUND;
            case "QUERY_TIMEOUT" -> HttpStatus.GATEWAY_TIMEOUT;
            case "INVALID_QUERY", "DATABASE_HOST_FORBIDDEN", "DATABASE_AUTH_FAILED", "RESPONSE_TOO_LARGE" ->
                HttpStatus.BAD_REQUEST;
            default -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        return error(status, error.code(), error.getMessage());
    }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ErrorBody> unsupportedBody() {
        return error(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "Send the request body as JSON.");
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ErrorBody> storeUnavailable(DataAccessException error) {
        log.warn("Metadata store failure type={}", error.getClass().getSimpleName());
        return error(HttpStatus.SERVICE_UNAVAILABLE, "METADATA_UNAVAILABLE", "Application storage is temporarily unavailable.");
    }

    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    ResponseEntity<ErrorBody> routeMissing() {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", "This endpoint does not exist.");
    }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ErrorBody> wrongMethod() {
        return error(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "This endpoint does not accept that request method.");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unexpected(Exception error) {
        log.error("Request failed type={}", error.getClass().getSimpleName());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "The request could not be completed.");
    }

    private static ResponseEntity<ErrorBody> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body(code, message));
    }

    static ErrorBody body(String code, String message) {
        return new ErrorBody(code, message, MDC.get("correlationId"));
    }

    public record ErrorBody(String code, String message, String correlationId) {}
}

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws IOException, ServletException {
        String correlationId = UUID.randomUUID().toString();
        MDC.put("correlationId", correlationId);
        response.setHeader("X-Correlation-Id", correlationId);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove("correlationId");
        }
    }
}
