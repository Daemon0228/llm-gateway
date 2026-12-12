package dev.daemon.gateway.auth;

import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.config.OpenAiErrors;
import dev.daemon.gateway.metrics.GatewayMetrics;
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
    private final TokenAuthService authentication;
    private final OpenAiErrors errors;
    private final GatewayMetrics metrics;

    public SkKeyFilter(TokenAuthService authentication, OpenAiErrors errors, GatewayMetrics metrics) {
        this.authentication = authentication;
        this.errors = errors;
        this.metrics = metrics;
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
        request.setAttribute(STARTED, started);
        request.setAttribute(REQUEST_ID, requestId);
        response.setHeader("X-Request-Id", requestId);
        try {
            request.setAttribute(PRINCIPAL, authentication.authenticate(request.getHeader("Authorization")));
        } catch (GatewayException error) {
            recordRejectedCompletion(request, started, error.status());
            errors.write(response, response.getOutputStream(), error);
            return;
        } catch (DataAccessException unavailable) {
            recordRejectedCompletion(request, started, 503);
            errors.write(response, response.getOutputStream(),
                    new GatewayException(503, "database_unavailable", "Authentication database is unavailable"));
            return;
        }
        chain.doFilter(request, response);
    }

    private void recordRejectedCompletion(HttpServletRequest request, long started, int status) {
        if ("/v1/chat/completions".equals(request.getServletPath())) {
            metrics.recordRequest("unknown", null, status, System.nanoTime() - started, null);
        }
    }
}
