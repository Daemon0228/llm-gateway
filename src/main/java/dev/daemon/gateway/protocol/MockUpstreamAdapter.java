package dev.daemon.gateway.protocol;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.model.Channel;
import dev.daemon.gateway.model.ChatCompletionRequest;
import dev.daemon.gateway.model.ChatCompletionResponse;
import dev.daemon.gateway.model.ChatMessage;
import dev.daemon.gateway.model.TokenUsage;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Zero-dependency deterministic mock upstream adapter for local studies, E2E tests, and k6 benchmarks.
 *
 * Supported channel base_url modes:
 * - mock://ok             -> immediate success with deterministic cached + uncached usage
 * - mock://slow?ms=50     -> sleeps configured ms before responding
 * - mock://fail-500       -> fails with HTTP 502 upstream error to exercise failover & circuit breaker
 * - mock://stream-abort   -> emits 2 SSE chunks then throws mid-stream to exercise partial settlement
 */
@Component
public class MockUpstreamAdapter implements UpstreamAdapter {

    private final ObjectMapper objectMapper;

    public MockUpstreamAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean supports(String providerType) {
        return "MOCK".equalsIgnoreCase(providerType);
    }

    @Override
    public UpstreamResult invokeSync(Channel channel, ChatCompletionRequest request) throws Exception {
        maybeDelayOrFail(channel.baseUrl());

        int promptTokens = estimatePrompt(request);
        int cachedTokens = Math.min(promptTokens / 2, 32);
        int completionTokens = Math.min(request.effectiveMaxTokens(), 24);
        TokenUsage usage = new TokenUsage(promptTokens, cachedTokens, 0, completionTokens);

        ChatCompletionResponse response = new ChatCompletionResponse(
                "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                "chat.completion",
                Instant.now().getEpochSecond(),
                request.model(),
                List.of(new ChatCompletionResponse.Choice(
                        0,
                        new ChatMessage("assistant", "Mock response from channel [" + channel.name() + "] for model " + request.model()),
                        "stop"
                )),
                new ChatCompletionResponse.UsagePayload(
                        usage.promptTokens(),
                        usage.completionTokens(),
                        usage.totalTokens(),
                        new ChatCompletionResponse.UsagePayload.PromptTokensDetails(usage.cachedPromptTokens())
                )
        );
        return new UpstreamResult(response, usage, 200);
    }

    @Override
    public void invokeStream(Channel channel, ChatCompletionRequest request, StreamChunkListener listener) throws Exception {
        maybeDelayOrFail(channel.baseUrl());

        String id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String[] tokens = new String[]{"Hello ", "from ", channel.name(), "!"};

        for (int i = 0; i < tokens.length; i++) {
            if ("mock://stream-abort".equalsIgnoreCase(channel.baseUrl()) && i == 2) {
                throw new GatewayException(HttpStatus.BAD_GATEWAY, "upstream_stream_aborted", "Simulated upstream disconnect mid-stream");
            }
            Map<String, Object> chunk = Map.of(
                    "id", id,
                    "object", "chat.completion.chunk",
                    "created", Instant.now().getEpochSecond(),
                    "model", request.model(),
                    "choices", List.of(Map.of(
                            "index", 0,
                            "delta", Map.of("content", tokens[i]),
                            "finish_reason", i == tokens.length - 1 ? "stop" : ""
                    ))
            );
            listener.onDataChunk(objectMapper.writeValueAsString(chunk));
        }

        int promptTokens = estimatePrompt(request);
        TokenUsage finalUsage = new TokenUsage(promptTokens, Math.min(promptTokens / 2, 32), 0, tokens.length * 4);
        Map<String, Object> usageChunk = Map.of(
                "id", id,
                "object", "chat.completion.chunk",
                "created", Instant.now().getEpochSecond(),
                "model", request.model(),
                "choices", List.of(),
                "usage", Map.of(
                        "prompt_tokens", finalUsage.promptTokens(),
                        "completion_tokens", finalUsage.completionTokens(),
                        "total_tokens", finalUsage.totalTokens(),
                        "prompt_tokens_details", Map.of("cached_tokens", finalUsage.cachedPromptTokens())
                )
        );
        listener.onDataChunk(objectMapper.writeValueAsString(usageChunk));
        listener.onUsage(finalUsage);
    }

    private void maybeDelayOrFail(String baseUrl) throws InterruptedException {
        if (baseUrl == null) {
            return;
        }
        if (baseUrl.startsWith("mock://fail-500")) {
            throw new GatewayException(HttpStatus.BAD_GATEWAY, "upstream_500", "Simulated upstream 500 error");
        }
        if (baseUrl.startsWith("mock://slow?ms=")) {
            long ms = Long.parseLong(baseUrl.substring("mock://slow?ms=".length()));
            Thread.sleep(Math.min(ms, 10_000L));
        }
    }

    private int estimatePrompt(ChatCompletionRequest request) {
        if (request.messages() == null) {
            return 16;
        }
        int len = request.messages().stream()
                .mapToInt(m -> m.content() != null ? m.content().length() : 0)
                .sum();
        return Math.max(16, (len + 3) / 4 + 8);
    }
}
