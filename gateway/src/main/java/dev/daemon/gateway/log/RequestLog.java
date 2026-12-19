package dev.daemon.gateway.log;

import java.time.LocalDateTime;

public record RequestLog(String requestId, long userId, long tokenId, Long channelId, String model, boolean stream,
                         int promptTokens, int completionTokens, int cachedTokens, long cost, int statusCode,
                         String errorType, int retryCount, Integer ttftMs, int latencyMs, LocalDateTime createdAt,
                         String traceId) {
    public RequestLog(String requestId, long userId, long tokenId, Long channelId, String model, boolean stream,
                      int promptTokens, int completionTokens, int cachedTokens, long cost, int statusCode,
                      String errorType, int retryCount, Integer ttftMs, int latencyMs, LocalDateTime createdAt) {
        this(requestId, userId, tokenId, channelId, model, stream, promptTokens, completionTokens, cachedTokens,
                cost, statusCode, errorType, retryCount, ttftMs, latencyMs, createdAt, null);
    }
}
