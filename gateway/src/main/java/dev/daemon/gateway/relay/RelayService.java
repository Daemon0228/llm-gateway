package dev.daemon.gateway.relay;

import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.billing.PriceService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.config.OpenAiErrors;
import dev.daemon.gateway.config.UpstreamConfiguration;
import dev.daemon.gateway.log.RequestLog;
import dev.daemon.gateway.log.RequestLogWriter;
import dev.daemon.gateway.metrics.GatewayMetrics;
import dev.daemon.gateway.ratelimit.RateLimiter;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.io.IOException;
import java.io.OutputStream;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Service
public class RelayService {
    private static final Logger LOG = LoggerFactory.getLogger(RelayService.class);
    private static final int MAX_ATTEMPTS = 3;
    private final ChannelSelector channels;
    private final UpstreamRelay upstream;
    private final RequestLogWriter logs;
    private final OpenAiErrors errors;
    private final TokenEstimator estimator;
    private final ScheduledExecutorService deadlines;
    private final UpstreamConfiguration.Settings settings;
    private final Clock clock;
    private final PriceService prices;
    private final ChargeService charges;
    private final RateLimiter limiter;
    private final GatewayMetrics metrics;
    private final Executor completionExecutor;

    public RelayService(ChannelSelector channels, UpstreamRelay upstream, RequestLogWriter logs,
                        OpenAiErrors errors, TokenEstimator estimator, ScheduledExecutorService deadlines,
                        UpstreamConfiguration.Settings settings, Clock clock, PriceService prices, ChargeService charges,
                        RateLimiter limiter, GatewayMetrics metrics,
                        @Qualifier("applicationTaskExecutor") Executor completionExecutor) {
        this.prices = prices;
        this.charges = charges;
        this.limiter = limiter;
        this.metrics = metrics;
        this.completionExecutor = completionExecutor;
        this.channels = channels;
        this.upstream = upstream;
        this.logs = logs;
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
        var progress = new Progress();
        int status = 200;
        String errorType = null;
        PriceService.Quote reservation = null;
        boolean interrupted = false;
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
            relay(principal, request, requestId, cancellation, new RelayTarget(response, output), usage, progress);
        } catch (GatewayException failure) {
            status = failure.status();
            errorType = failure.code().equals("channel_key_unavailable") ? "channel_key_error" : failure.code();
            if (failure instanceof UpstreamRelay.Rejected rejected && rejected.retryAfter() != null) {
                response.setHeader("Retry-After", rejected.retryAfter());
            }
            respondIfPossible(response, output, failure, cancellation);
        } catch (DataAccessException | TransactionException unavailable) {
            status = 503;
            errorType = "database_unavailable";
            respondIfPossible(response, output, new GatewayException(status, errorType, "Database is unavailable"), cancellation);
        } catch (InterruptedException failure) {
            interrupted = true;
            var error = ioFailure(cancellation, null, failure);
            status = error.status();
            errorType = error.code();
            respondIfPossible(response, output, error, cancellation);
        } finally {
            cancellation.close();
            var completion = new Completion(status, errorType, reservation);
            try {
                // MVC 会中断流式任务，不能让同一个取消信号关闭结算使用的 JDBC 连接。
                CompletableFuture.runAsync(() -> finish(principal, request, requestId, started, createdAt,
                        usage, progress, completion), completionExecutor).join();
            } catch (RejectedExecutionException shuttingDown) {
                LOG.error("Request completion could not be started; requestId={}", requestId);
            } finally {
                if (interrupted) { Thread.currentThread().interrupt(); }
            }
        }
    }

    public record BatchResult(String body, RequestLog log) {}

    public BatchResult forwardBatch(TokenPrincipal principal, ChatRequest request, String requestId,
                                    PriceService.Quote quote) {
        if (request.stream()) { throw new IllegalArgumentException("Batch stream not supported"); }
        var started = System.nanoTime();
        var created = LocalDateTime.now(clock);
        var usage = new RequestUsage(started);
        var progress = new Progress();
        var buffer = new java.io.ByteArrayOutputStream();
        int status = 200;
        try (var cancellation = new RelayCancellation()) {
            relay(principal, request, requestId, cancellation, new RelayTarget(null, buffer), usage, progress);
            boolean estimated = usage.estimateIfMissing(request.model(), quote.estimatedPrompt(), estimator);
            long cost = quote.price().cost(usage.prompt(), usage.completion(), usage.cached());
            var record = new RequestLog(requestId, principal.userId(), principal.tokenId(), progress.channelId,
                    request.model(), false, usage.prompt(), usage.completion(), usage.cached(), cost, status,
                    estimated ? "usage_estimated" : null, progress.attempts - 1, usage.ttft(),
                    RequestUsage.elapsed(started), created);
            return new BatchResult(buffer.toString(java.nio.charset.StandardCharsets.UTF_8), record);
        } catch (GatewayException error) {
            status = error.status();
            throw error;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            status = 503;
            throw new GatewayException(status, "interrupted", "Batch worker interrupted");
        } catch (ArithmeticException error) {
            status = 502;
            throw new GatewayException(status, "invalid_usage", "Invalid usage");
        } finally {
            metrics.recordRequest(request.model(), progress.channelId, status, System.nanoTime() - started, usage.ttft());
        }
    }

    private record Completion(int status, String errorType, PriceService.Quote reservation) { }

    private void finish(TokenPrincipal principal, ChatRequest request, String requestId, long started,
                        LocalDateTime createdAt, RequestUsage usage, Progress progress, Completion completion) {
        long cost = 0;
        String errorType = completion.errorType();
        var reservation = completion.reservation();
        if (reservation != null) {
            try {
                if (completion.status() != 200 && !usage.hasOutput()) {
                    charges.release(requestId);
                } else {
                    if (usage.estimateIfMissing(request.model(), reservation.estimatedPrompt(), estimator)) {
                        errorType = errorType == null ? "usage_estimated" : errorType + "_estimated";
                    }
                    long actual = reservation.price().cost(usage.prompt(), usage.completion(), usage.cached());
                    if (charges.settle(requestId, actual)) { cost = actual; }
                }
            } catch (RuntimeException failure) {
                // 响应可能已经提交，保留待处理账单供补偿扫描。
                errorType = "settlement_failed";
                LOG.error("Settlement failed requestId={} cause={}", requestId, failure.getClass().getSimpleName());
            }
        }
        long durationNanos = System.nanoTime() - started;
        String safeModel = "unknown";
        if (reservation != null) {
            safeModel = request.model();
        } else if (!"database_unavailable".equals(errorType)) {
            try {
                if (prices.isKnownModel(request.model())) { safeModel = request.model(); }
            } catch (DataAccessException unavailable) {
                // 指标降级不能掩盖原请求的错误。
            }
        }
        metrics.recordRequest(safeModel, progress.channelId, completion.status(), durationNanos, usage.ttft());
        var record = new RequestLog(requestId, principal.userId(), principal.tokenId(), progress.channelId, request.model(),
                request.stream(), usage.prompt(), usage.completion(), usage.cached(), cost, completion.status(), errorType,
                Math.max(0, progress.attempts - 1), usage.ttft(), RequestUsage.elapsed(started), createdAt);
        logs.enqueue(record);
    }

    private void relay(TokenPrincipal principal, ChatRequest request, String requestId, RelayCancellation cancellation,
                       RelayTarget target, RequestUsage usage, Progress progress)
            throws InterruptedException {
        long budget = settings.requestTimeout().toNanos();
        long began = System.nanoTime();
        var deadline = deadlines.schedule(() -> cancellation.cancel("upstream_timeout"), budget, TimeUnit.NANOSECONDS);
        var tried = new HashSet<Long>();
        GatewayException lastFailure = null;
        try {
            for (int index = 0; index < MAX_ATTEMPTS && cancellation.reason() == null; index++) {
                var selection = channels.select(principal.groupName(), request.model(), tried,
                        java.util.concurrent.ThreadLocalRandom.current(), target.batch());
                if (selection == null) { break; }
                tried.add(selection.channel().id());
                lastFailure = exchange(selection, request, requestId, cancellation, target, usage,
                        progress, began + budget);
                if (lastFailure == null) { return; }
            }
            if (cancellation.reason() != null) { throw ioFailure(cancellation, null, null); }
            if (lastFailure != null) { throw lastFailure; }
            throw new GatewayException(503, "no_available_channel", "No channel is available for the requested model");
        } finally {
            deadline.cancel(false);
        }
    }

    private GatewayException exchange(ChannelSelector.Selection selection, ChatRequest request, String requestId,
                                      RelayCancellation cancellation, RelayTarget target, RequestUsage usage, Progress progress, long endsAt)
            throws InterruptedException {
        var outcome = CircuitBreaker.Outcome.NEUTRAL;
        RelayCancellation.Attempt attempt = null;
        ScheduledFuture<?> timeout = null;
        try {
            long remaining = endsAt - System.nanoTime();
            if (remaining <= 0) {
                cancellation.cancel("upstream_timeout");
                throw new IOException("Upstream time budget exhausted");
            }
            var active = cancellation.beginAttempt();
            attempt = active;
            long allowance = Math.min(remaining, settings.responseStartTimeout().toNanos());
            timeout = deadlines.schedule(active::timeout, allowance, TimeUnit.NANOSECONDS);
            var channel = selection.channel();
            progress.channelId = channel.id();
            progress.attempts++;
            upstream.exchange(channel, request, requestId, Duration.ofNanos(allowance), cancellation,
                    active, target, usage);
            outcome = CircuitBreaker.Outcome.SUCCESS;
            return null;
        } catch (IOException | GatewayException failure) {
            recordUpstreamFailureMetric(selection.channel().id(), failure, cancellation, attempt);
            var error = failure instanceof GatewayException gateway ? gateway : ioFailure(cancellation, attempt, failure);
            boolean retryable = error instanceof UpstreamRelay.Rejected rejected
                    ? rejected.retryable() : error.status() >= 500;
            if (attempt != null && retryable && !"client_abort".equals(cancellation.reason())) {
                outcome = CircuitBreaker.Outcome.FAILURE;
            }
            // 一旦尝试写下游，响应可能已有部分字节送出，即使 Servlet 尚未报告提交。
            if (!retryable || cancellation.reason() != null || target.committed()
                    || attempt != null && attempt.startedWriting()) {
                throw error;
            }
            return error;
        } finally {
            if (timeout != null) { timeout.cancel(false); }
            if (attempt != null) { cancellation.endAttempt(attempt); }
            selection.complete(outcome);
        }
    }

    private void recordUpstreamFailureMetric(long channelId,
                                             Exception failure,
                                             RelayCancellation cancellation,
                                             RelayCancellation.Attempt attempt) {
        if ("client_abort".equals(cancellation.reason())) {
            return;
        }
        if (failure instanceof UpstreamRelay.Rejected rejected) {
            if (rejected.upstreamStatus() == 429) {
                metrics.recordUpstreamError(channelId, "429");
            } else if (rejected.upstreamStatus() >= 500) {
                metrics.recordUpstreamError(channelId, "5xx");
            }
            return;
        }
        if (failure instanceof HttpTimeoutException
                || attempt != null && attempt.timedOut()
                || "upstream_timeout".equals(cancellation.reason())) {
            metrics.recordUpstreamError(channelId, "timeout");
            return;
        }
        if (failure instanceof GatewayException gw && "upstream_protocol".equals(gw.code())) {
            metrics.recordUpstreamError(channelId, "5xx");
            return;
        }
        if (failure instanceof IOException) {
            metrics.recordUpstreamError(channelId, "conn");
        }
    }

    private GatewayException ioFailure(RelayCancellation cancellation, RelayCancellation.Attempt attempt, Exception failure) {
        String reason = cancellation.reason();
        if (reason == null) {
            reason = failure instanceof HttpTimeoutException || attempt != null && attempt.timedOut()
                    ? "upstream_timeout" : "upstream_io";
        }
        return new GatewayException(reason.equals("client_abort") ? 499 : 502, reason, "The model request was interrupted");
    }

    private static final class Progress {
        private Long channelId;
        private int attempts;
    }

    private void respondIfPossible(HttpServletResponse response, OutputStream output, GatewayException failure,
                                  RelayCancellation cancellation) {
        if (!response.isCommitted() && !"client_abort".equals(cancellation.reason())) {
            try { errors.write(response, output, failure); }
            catch (IOException disconnected) { cancellation.cancel("client_abort"); }
        }
    }
}
