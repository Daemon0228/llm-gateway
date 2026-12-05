package dev.daemon.gateway.model;

import java.time.Instant;

public record CallLogEntry(
        Long id,
        String requestId,
        long userId,
        long tokenId,
        long channelId,
        String model,
        boolean stream,
        int promptTokens,
        int cachedPromptTokens,
        int cacheWriteTokens,
        int completionTokens,
        long costQuota,
        long latencyMs,
        int httpStatus,
        String errorMessage,
        Instant createdAt
) {
}
