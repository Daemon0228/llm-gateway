package dev.daemon.gateway.model;

import java.time.Instant;

public record ApiToken(
        long id,
        long userId,
        String name,
        String tokenHash,
        String tokenPrefix,
        int rpmLimit,
        int tpmLimit,
        long remainQuota,
        boolean unlimitedQuota,
        int status,
        Instant expiresAt,
        int version,
        Instant createdAt
) {
}
