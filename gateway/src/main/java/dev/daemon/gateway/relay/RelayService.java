package dev.daemon.gateway.relay;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.billing.PriceService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.config.OpenAiErrors;
import dev.daemon.gateway.config.UpstreamConfiguration;
import dev.daemon.gateway.log.RequestLog;
import dev.daemon.gateway.mapper.ChannelMapper;
import dev.daemon.gateway.mapper.RequestLogMapper;
import dev.daemon.gateway.ratelimit.RateLimiter;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Service
public class RelayService {
    private static final Logger LOG = LoggerFactory.getLogger(RelayService.class);
    private final ChannelMapper channels;
    private final UpstreamClient upstream;
    private final RequestLogMapper logs;
    private final ObjectMapper json;
    private final OpenAiErrors errors;
    private final TokenEstimator estimator;
    private final ScheduledExecutorService deadlines;
    private final UpstreamConfiguration.Settings settings;
    private final Clock clock;
    private final PriceService prices;
    private final ChargeService charges;
    private final RateLimiter limiter;

    public RelayService(ChannelMapper channels, UpstreamClient upstream, RequestLogMapper logs, ObjectMapper json,
                        OpenAiErrors errors, TokenEstimator estimator, ScheduledExecutorService deadlines,
                        UpstreamConfiguration.Settings settings, Clock clock, PriceService prices, ChargeService charges,
                        RateLimiter limiter) {
        this.prices = prices;
        this.charges = charges;
        this.limiter = limiter;
        this.channels = channels;
        this.upstream = upstream;
        this.logs = logs;
        this.json = json;
        this.errors = errors;
        this.estimator = estimator;
        this.deadlines = deadlines;
        this.settings = settings;
        this.clock = clock;
    }

    void forward(TokenPrincipal principal, ChatRequest request, String requestId, long started,
                 RelayCancellation cancellation, HttpServletResponse response, OutputStream output) {
        var usage = new RequestUsage(started);
        LocalDateTime createdAt = LocalDateTime.now(clock).minusNanos(System.nanoTime() - started);
        Long channelId = null;
        int status = 200;
        String errorType = null;
        PriceService.Quote reservation = null;
        ScheduledFuture<?> deadline = null;
        try {
            if (!principal.allows(request.model())) {
                throw new GatewayException(403, "model_not_allowed", "This API key cannot use the requested model");
            }
            var quote = prices.quote(request);
            long retryAfter = limiter.retryAfterSeconds(principal.tokenId(), principal.rpmLimit(), principal.tpmLimit(),
                    quote.estimatedTokens(), requestId);
            if (retryAfter > 0) {
                response.setHeader("Retry-After", Long.toString(retryAfter));
                throw new GatewayException(429, "rate_limit_exceeded", "API key request or token rate limit exceeded");
            }
            charges.reserve(requestId, principal, request.model(), quote.pre());
            reservation = quote;
            Channel channel = channels.findSingle(principal.groupName(), request.model());
            if (channel == null) {
                throw new GatewayException(503, "no_available_channel", "No channel is available for the requested model");
            }
            channelId = channel.id();
            deadline = deadlines.schedule(() -> cancellation.cancel("upstream_timeout"),
                    settings.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
            var result = upstream.open(channel, request, requestId);
            cancellation.attach(result.body());
            if (result.statusCode() != 200) {
                int code = Set.of(400, 401, 403, 429).contains(result.statusCode()) ? result.statusCode() : 502;
                result.headers().firstValue("Retry-After").filter(value -> value.matches("[0-9]+"))
                        .ifPresent(value -> response.setHeader("Retry-After", value));
                throw new GatewayException(code, "upstream_error", "The upstream service rejected or failed the request");
            }
            response.setStatus(200);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            if (request.stream()) {
                if (!result.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                    throw new GatewayException(502, "upstream_protocol", "The upstream service did not return an SSE stream");
                }
                response.setContentType("text/event-stream");
                response.setHeader("X-Accel-Buffering", "no");
                response.setHeader("Cache-Control", "no-cache");
                stream(result.body(), usage, output, cancellation);
            } else {
                byte[] body = result.body().readAllBytes();
                try {
                    var envelope = json.readTree(body);
                    if (envelope == null || !envelope.path("choices").isArray()) {
                        throw new IOException();
                    }
                    usage.accept(envelope, false);
                } catch (IOException invalid) {
                    throw new GatewayException(502, "upstream_protocol", "The upstream service returned an invalid response");
                }
                response.setContentType("application/json");
                write(output, body, cancellation);
            }
        } catch (GatewayException failure) {
            status = failure.status();
            errorType = failure.code().equals("channel_key_unavailable") ? "channel_key_error" : failure.code();
            respondIfPossible(response, output, failure, cancellation);
        } catch (DataAccessException | TransactionException unavailable) {
            status = 503;
            errorType = "database_unavailable";
            respondIfPossible(response, output, new GatewayException(status, errorType, "Database is unavailable"), cancellation);
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            errorType = cancellation.reason() != null ? cancellation.reason()
                    : failure instanceof HttpTimeoutException ? "upstream_timeout" : "upstream_io";
            status = errorType.equals("client_abort") ? 499 : 502;
            respondIfPossible(response, output, new GatewayException(status, errorType, "The model request was interrupted"), cancellation);
        } finally {
            if (deadline != null) { deadline.cancel(false); }
            cancellation.close();
            long cost = 0;
            if (reservation != null) {
                try {
                    if (status != 200 && !usage.hasOutput()) {
                        charges.release(requestId);
                    } else {
                        if (usage.estimateIfMissing(request.model(), reservation.estimatedPrompt(), estimator)) {
                            errorType = errorType == null ? "usage_estimated" : errorType + "_estimated";
                        }
                        long actual = reservation.price().cost(usage.prompt(), usage.completion(), usage.cached());
                        if (charges.settle(requestId, actual)) { cost = actual; }
                    }
                } catch (RuntimeException failure) {
                    // 响应可能已经提交，保留待处理账单供补偿扫描，不能再给客户端拼接错误。
                    errorType = "settlement_failed";
                    LOG.error("Settlement failed requestId={} cause={}", requestId, failure.getClass().getSimpleName());
                }
            }
            var record = new RequestLog(requestId, principal.userId(), principal.tokenId(), channelId, request.model(),
                    request.stream(), usage.prompt(), usage.completion(), usage.cached(), cost, status, errorType,
                    0, usage.ttft(), RequestUsage.elapsed(started), createdAt);
            try {
                logs.insert(record);
            } catch (DataAccessException unavailable) {
                // 响应可能已发出；不在 SSE 末尾拼接另一份错误，也不把日志当作计费凭据。
                LOG.error("Request log persistence failed; requestId={}", requestId);
            }
        }
    }

    private void stream(InputStream input, RequestUsage usage, OutputStream output, RelayCancellation cancellation) throws IOException {
        try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                boolean done = false;
                if (line.startsWith("data:")) {
                    String payload = line.substring(5).strip();
                    done = payload.equals("[DONE]");
                    if (!done && !payload.isEmpty()) {
                        try { usage.accept(json.readTree(payload), true); }
                        catch (IOException invalid) {
                            throw new GatewayException(502, "upstream_protocol", "The upstream service returned an invalid SSE event");
                        }
                    }
                }
                write(output, (line + (done ? "\n\n" : "\n")).getBytes(StandardCharsets.UTF_8), cancellation);
                if (done) { return; }
            }
        }
        throw new IOException("Upstream stream ended without a completion marker");
    }

    private void write(OutputStream output, byte[] bytes, RelayCancellation cancellation) throws IOException {
        try {
            output.write(bytes);
            output.flush();
        } catch (IOException disconnected) {
            cancellation.cancel("client_abort");
            throw disconnected;
        }
    }

    private void respondIfPossible(HttpServletResponse response, OutputStream output, GatewayException failure,
                                  RelayCancellation cancellation) {
        if (!response.isCommitted() && !"client_abort".equals(cancellation.reason())) {
            try { errors.write(response, output, failure); }
            catch (IOException disconnected) { cancellation.cancel("client_abort"); }
        }
    }
}
