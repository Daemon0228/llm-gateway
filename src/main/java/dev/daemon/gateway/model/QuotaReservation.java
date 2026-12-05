package dev.daemon.gateway.model;

import java.time.Instant;

public record QuotaReservation(
        String requestId,
        long userId,
        long tokenId,
        String model,
        long reservedQuota,
        long actualQuota,
        String status,
        Instant createdAt,
        Instant settledAt
) {
}
