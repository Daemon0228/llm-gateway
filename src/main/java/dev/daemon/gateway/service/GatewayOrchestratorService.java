package dev.daemon.gateway.service;

import dev.daemon.gateway.auth.TokenAuthService;
import dev.daemon.gateway.billing.QuotaService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.logging.AsyncCallLogService;
import dev.daemon.gateway.model.CallLogEntry;
import dev.daemon.gateway.model.Channel;
import dev.daemon.gateway.model.ChatCompletionRequest;
import dev.daemon.gateway.model.ChatCompletionResponse;
import dev.daemon.gateway.model.TokenUsage;
import dev.daemon.gateway.pricing.PricingEngine;
import dev.daemon.gateway.protocol.StreamChunkListener;
import dev.daemon.gateway.protocol.UpstreamAdapter;
import dev.daemon.gateway.protocol.UpstreamResult;
import dev.daemon.gateway.ratelimit.RateLimitDecision;
import dev.daemon.gateway.ratelimit.RateLimiter;
import dev.daemon.gateway.routing.ChannelRouter;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class GatewayOrchestratorService {

    private static final int MAX_CHANNEL_ATTEMPTS = 3;

    private final TokenAuthService authService;
    private final RateLimiter rateLimiter;
    private final PricingEngine pricingEngine;
    private final QuotaService quotaService;
    private final ChannelRouter channelRouter;
    private final List<UpstreamAdapter> adapters;
    private final AsyncCallLogService callLogService;
    private final ExecutorService streamExecutor = Executors.newCachedThreadPool();

    public GatewayOrchestratorService(
            TokenAuthService authService,
            RateLimiter rateLimiter,
            PricingEngine pricingEngine,
            QuotaService quotaService,
            ChannelRouter channelRouter,
            List<UpstreamAdapter> adapters,
            AsyncCallLogService callLogService
    ) {
        this.authService = authService;
        this.rateLimiter = rateLimiter;
        this.pricingEngine = pricingEngine;
        this.quotaService = quotaService;
        this.channelRouter = channelRouter;
        this.adapters = adapters;
        this.callLogService = callLogService;
    }

    @PreDestroy
    public void shutdown() {
        streamExecutor.shutdownNow();
    }

    public ChatCompletionResponse executeSync(String authorizationHeader, ChatCompletionRequest request) {
        validateRequest(request);
        String requestId = UUID.randomUUID().toString();
        long startNs = System.nanoTime();

        TokenAuthService.AuthContext auth = authService.authenticate(authorizationHeader);
        int estPrompt = pricingEngine.estimatePromptTokens(request);
        enforceRateLimit(auth, estPrompt);

        long reservedQuota = pricingEngine.estimateMaxQuota(request.model(), estPrompt, request.effectiveMaxTokens());
        quotaService.reserve(requestId, auth.user().id(), auth.token().id(), request.model(), reservedQuota);

        Set<Long> triedChannels = new HashSet<>();
        long lastChannelId = 0L;
        Exception lastError = null;

        for (int attempt = 0; attempt < MAX_CHANNEL_ATTEMPTS; attempt++) {
            Channel channel = channelRouter.selectChannel(request.model(), triedChannels).orElse(null);
            if (channel == null) {
                break;
            }
            triedChannels.add(channel.id());
            lastChannelId = channel.id();

            try {
                UpstreamAdapter adapter = findAdapter(channel.providerType());
                UpstreamResult result = adapter.invokeSync(channel, request);
                channelRouter.recordSuccess(channel.id());

                TokenUsage usage = result.usage();
                long actualCost = pricingEngine.calculateCost(request.model(), usage);
                quotaService.settle(requestId, actualCost);

                long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
                callLogService.enqueue(new CallLogEntry(
                        null, requestId, auth.user().id(), auth.token().id(), channel.id(),
                        request.model(), false, usage.promptTokens(), usage.cachedPromptTokens(),
                        usage.cacheWriteTokens(), usage.completionTokens(), actualCost,
                        latencyMs, 200, null, Instant.now()
                ));
                return result.response();
            } catch (Exception ex) {
                lastError = ex;
                channelRouter.recordFailure(channel.id());
            }
        }

        quotaService.refund(requestId);
        long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
        String errMsg = lastError != null ? lastError.getMessage() : "No healthy channel available for model " + request.model();
        callLogService.enqueue(new CallLogEntry(
                null, requestId, auth.user().id(), auth.token().id(), lastChannelId,
                request.model(), false, 0, 0, 0, 0, 0L, latencyMs, 502, truncate(errMsg, 500), Instant.now()
        ));

        if (lastError instanceof GatewayException ge) {
            throw ge;
        }
        throw new GatewayException(HttpStatus.BAD_GATEWAY, "no_available_channel", errMsg);
    }

    public SseEmitter executeStream(String authorizationHeader, ChatCompletionRequest request) {
        validateRequest(request);
        String requestId = UUID.randomUUID().toString();
        long startNs = System.nanoTime();

        TokenAuthService.AuthContext auth = authService.authenticate(authorizationHeader);
        int estPrompt = pricingEngine.estimatePromptTokens(request);
        enforceRateLimit(auth, estPrompt);

        long reservedQuota = pricingEngine.estimateMaxQuota(request.model(), estPrompt, request.effectiveMaxTokens());
        quotaService.reserve(requestId, auth.user().id(), auth.token().id(), request.model(), reservedQuota);

        Channel channel = channelRouter.selectChannel(request.model(), Set.of())
                .orElse(null);
        if (channel == null) {
            quotaService.refund(requestId);
            throw new GatewayException(HttpStatus.BAD_GATEWAY, "no_available_channel", "No healthy channel available for model " + request.model());
        }

        SseEmitter emitter = new SseEmitter(120_000L);
        AtomicBoolean settled = new AtomicBoolean(false);
        AtomicInteger emittedChunks = new AtomicInteger(0);
        AtomicReference<TokenUsage> observedUsage = new AtomicReference<>(null);

        Runnable settlePartialOrRefund = () -> {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            TokenUsage u = observedUsage.get();
            if (u != null) {
                long cost = pricingEngine.calculateCost(request.model(), u);
                quotaService.settle(requestId, cost);
                enqueueStreamLog(requestId, auth, channel.id(), request.model(), u, cost, startNs, 200, null);
                return;
            }
            int chunks = emittedChunks.get();
            if (chunks > 0) {
                TokenUsage partial = new TokenUsage(estPrompt, 0, 0, chunks * 4);
                long cost = pricingEngine.calculateCost(request.model(), partial);
                quotaService.settle(requestId, cost);
                enqueueStreamLog(requestId, auth, channel.id(), request.model(), partial, cost, startNs, 499, "Stream interrupted after " + chunks + " chunks");
            } else {
                quotaService.refund(requestId);
                enqueueStreamLog(requestId, auth, channel.id(), request.model(), TokenUsage.ZERO, 0L, startNs, 502, "Stream failed before first chunk");
            }
        };

        emitter.onTimeout(settlePartialOrRefund);
        emitter.onError(ex -> settlePartialOrRefund.run());

        streamExecutor.submit(() -> {
            try {
                UpstreamAdapter adapter = findAdapter(channel.providerType());
                adapter.invokeStream(channel, request, new StreamChunkListener() {
                    @Override
                    public void onDataChunk(String sseDataJson) {
                        try {
                            emitter.send(SseEmitter.event().data(sseDataJson, MediaType.APPLICATION_JSON));
                            emittedChunks.incrementAndGet();
                        } catch (IOException ioEx) {
                            throw new IllegalStateException("Client disconnected during SSE stream", ioEx);
                        }
                    }

                    @Override
                    public void onUsage(TokenUsage usage) {
                        observedUsage.set(usage);
                    }
                });

                channelRouter.recordSuccess(channel.id());
                try {
                    emitter.send(SseEmitter.event().data("[DONE]"));
                    emitter.complete();
                } catch (IOException ignored) {
                    // Client closed right before [DONE]
                }

                if (settled.compareAndSet(false, true)) {
                    TokenUsage finalUsage = observedUsage.get() != null
                            ? observedUsage.get()
                            : new TokenUsage(estPrompt, 0, 0, Math.max(1, emittedChunks.get() * 4));
                    long actualCost = pricingEngine.calculateCost(request.model(), finalUsage);
                    quotaService.settle(requestId, actualCost);
                    enqueueStreamLog(requestId, auth, channel.id(), request.model(), finalUsage, actualCost, startNs, 200, null);
                }
            } catch (Exception ex) {
                channelRouter.recordFailure(channel.id());
                settlePartialOrRefund.run();
                emitter.completeWithError(ex);
            }
        });

        return emitter;
    }

    private void enqueueStreamLog(
            String requestId,
            TokenAuthService.AuthContext auth,
            long channelId,
            String model,
            TokenUsage usage,
            long cost,
            long startNs,
            int status,
            String errMsg
    ) {
        long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
        callLogService.enqueue(new CallLogEntry(
                null, requestId, auth.user().id(), auth.token().id(), channelId, model, true,
                usage.promptTokens(), usage.cachedPromptTokens(), usage.cacheWriteTokens(),
                usage.completionTokens(), cost, latencyMs, status, truncate(errMsg, 500), Instant.now()
        ));
    }

    private void validateRequest(ChatCompletionRequest request) {
        if (request == null || request.model() == null || request.model().isBlank()) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_model", "Field 'model' is required");
        }
        if (request.messages() == null || request.messages().isEmpty()) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "invalid_messages", "Field 'messages' must not be empty");
        }
    }

    private void enforceRateLimit(TokenAuthService.AuthContext auth, int estimatedPromptTokens) {
        RateLimitDecision decision = rateLimiter.tryAcquire(
                "tok:" + auth.token().id(),
                auth.token().rpmLimit(),
                auth.token().tpmLimit(),
                estimatedPromptTokens
        );
        if (!decision.allowed()) {
            throw new GatewayException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "rate_limit_exceeded",
                    decision.reason(),
                    decision.retryAfterSeconds()
            );
        }
    }

    private UpstreamAdapter findAdapter(String providerType) {
        return adapters.stream()
                .filter(a -> a.supports(providerType))
                .findFirst()
                .orElseThrow(() -> new GatewayException(
                        HttpStatus.BAD_GATEWAY,
                        "unsupported_provider",
                        "Unsupported channel provider_type: " + providerType
                ));
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
