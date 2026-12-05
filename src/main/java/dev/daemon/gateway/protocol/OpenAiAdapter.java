package dev.daemon.gateway.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.config.GatewayProperties;
import dev.daemon.gateway.model.Channel;
import dev.daemon.gateway.model.ChatCompletionRequest;
import dev.daemon.gateway.model.ChatCompletionResponse;
import dev.daemon.gateway.model.TokenUsage;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OpenAI-compatible protocol adapter using Java 17 HttpClient with real line-by-line SSE streaming.
 */
@Component
public class OpenAiAdapter implements UpstreamAdapter {

    protected final ObjectMapper objectMapper;
    protected final HttpClient httpClient;
    protected final Duration requestTimeout;

    public OpenAiAdapter(ObjectMapper objectMapper, GatewayProperties properties) {
        this.objectMapper = objectMapper;
        this.requestTimeout = Duration.ofMillis(properties.getUpstream().getRequestTimeoutMs());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getUpstream().getConnectTimeoutMs()))
                .build();
    }

    @Override
    public boolean supports(String providerType) {
        return "OPENAI".equalsIgnoreCase(providerType);
    }

    @Override
    public UpstreamResult invokeSync(Channel channel, ChatCompletionRequest request) throws Exception {
        String body = buildRequestBody(request, false);
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(resolveCompletionsUrl(channel.baseUrl())))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + channel.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() >= 400) {
            throw new GatewayException(
                    HttpStatus.BAD_GATEWAY,
                    "upstream_error",
                    "Upstream HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 200)
            );
        }
        JsonNode root = objectMapper.readTree(resp.body());
        ChatCompletionResponse parsed = objectMapper.treeToValue(root, ChatCompletionResponse.class);
        TokenUsage usage = extractUsage(root.get("usage"));
        return new UpstreamResult(parsed, usage, resp.statusCode());
    }

    @Override
    public void invokeStream(Channel channel, ChatCompletionRequest request, StreamChunkListener listener) throws Exception {
        String body = buildRequestBody(request, true);
        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(resolveCompletionsUrl(channel.baseUrl())))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + channel.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> resp = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() >= 400) {
            String errBody = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new GatewayException(
                    HttpStatus.BAD_GATEWAY,
                    "upstream_error",
                    "Upstream HTTP " + resp.statusCode() + ": " + truncate(errBody, 200)
            );
        }

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                if (payload.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(payload)) {
                    break;
                }
                listener.onDataChunk(payload);
                JsonNode chunkNode = objectMapper.readTree(payload);
                if (chunkNode.hasNonNull("usage")) {
                    listener.onUsage(extractUsage(chunkNode.get("usage")));
                }
            }
        }
    }

    protected String buildRequestBody(ChatCompletionRequest request, boolean stream) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", request.model());
        payload.put("messages", request.messages());
        payload.put("stream", stream);
        if (request.temperature() != null) {
            payload.put("temperature", request.temperature());
        }
        if (request.maxTokens() != null) {
            payload.put("max_tokens", request.maxTokens());
        }
        if (stream) {
            payload.put("stream_options", Map.of("include_usage", true));
        }
        return objectMapper.writeValueAsString(payload);
    }

    public TokenUsage extractUsage(JsonNode usageNode) {
        if (usageNode == null || usageNode.isNull()) {
            return TokenUsage.ZERO;
        }
        int prompt = usageNode.path("prompt_tokens").asInt(0);
        int completion = usageNode.path("completion_tokens").asInt(0);
        int cached = usageNode.path("prompt_tokens_details").path("cached_tokens").asInt(0);
        if (cached == 0 && usageNode.has("prompt_cache_hit_tokens")) {
            cached = usageNode.path("prompt_cache_hit_tokens").asInt(0);
        }
        int cacheWrite = usageNode.path("cache_creation_input_tokens").asInt(0);
        return new TokenUsage(prompt, cached, cacheWrite, completion);
    }

    protected String resolveCompletionsUrl(String baseUrl) {
        String clean = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (clean.endsWith("/chat/completions")) {
            return clean;
        }
        if (clean.endsWith("/v1")) {
            return clean + "/chat/completions";
        }
        return clean + "/v1/chat/completions";
    }

    private String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
