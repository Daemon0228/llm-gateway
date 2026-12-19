package dev.daemon.gateway.auth;

import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.config.OpenAiErrors;
import dev.daemon.gateway.metrics.GatewayMetrics;
import dev.daemon.gateway.metrics.GatewayTracing;
import io.micrometer.tracing.Span;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@Component
public class SkKeyFilter extends OncePerRequestFilter {
    public static final String PRINCIPAL = "gateway.principal";
    public static final String REQUEST_ID = "gateway.requestId";
    public static final String STARTED = "gateway.started";
    public static final String TRACE_ID = "gateway.traceId";
    public static final String TRACE_SPAN = "gateway.traceSpan";
    private final TokenAuthService authentication;
    private final OpenAiErrors errors;
    private final GatewayMetrics metrics;
    private final GatewayTracing tracing;

    public SkKeyFilter(TokenAuthService authentication, OpenAiErrors errors,
                       GatewayMetrics metrics, GatewayTracing tracing) {
        this.authentication = authentication;
        this.errors = errors;
        this.metrics = metrics;
        this.tracing = tracing;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getServletPath().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = UUID.randomUUID().toString().replace("-", "");
        long started = System.nanoTime();
        Span parentSpan = tracing.currentSpan();
        String traceId = tracing.traceIdOf(parentSpan);
        request.setAttribute(STARTED, started);
        request.setAttribute(REQUEST_ID, requestId);
        if (parentSpan != null) { request.setAttribute(TRACE_SPAN, parentSpan); }
        if (traceId != null) {
            request.setAttribute(TRACE_ID, traceId);
            response.setHeader("X-Trace-Id", traceId);
        }
        response.setHeader("X-Request-Id", requestId);
        boolean anthropic = "/v1/messages".equals(request.getServletPath());
        String authHeader = request.getHeader("Authorization");
        if (anthropic && (authHeader == null || authHeader.isBlank())) {
            String apiKey = request.getHeader("x-api-key");
            if (apiKey != null && !apiKey.isBlank()) {
                authHeader = "Bearer " + apiKey.trim();
            }
        }
        final String effectiveAuth = authHeader;
        try {
            TokenPrincipal principal = tracing.inChildSpan("gateway.auth", parentSpan,
                    () -> authentication.authenticate(effectiveAuth));
            request.setAttribute(PRINCIPAL, principal);
        } catch (GatewayException error) {
            recordRejectedCompletion(request, started, error.status());
            writeError(response, error, anthropic);
            return;
        } catch (DataAccessException unavailable) {
            recordRejectedCompletion(request, started, 503);
            writeError(response,
                    new GatewayException(503, "database_unavailable", "Authentication database is unavailable"),
                    anthropic);
            return;
        }
        chain.doFilter(request, response);
    }

    private void writeError(HttpServletResponse response, GatewayException error, boolean anthropic) throws IOException {
        if (anthropic) {
            errors.writeAnthropic(response, response.getOutputStream(), error);
        } else {
            errors.write(response, response.getOutputStream(), error);
        }
    }

    private void recordRejectedCompletion(HttpServletRequest request, long started, int status) {
        String path = request.getServletPath();
        if ("/v1/chat/completions".equals(path) || "/v1/messages".equals(path)) {
            metrics.recordRequest("unknown", null, status, System.nanoTime() - started, null);
        }
    }
}
