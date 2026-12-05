package dev.daemon.gateway.model;

import java.time.Instant;

public record UserAccount(
        long id,
        String username,
        long quotaBalance,
        long frozenQuota,
        boolean unlimitedQuota,
        int status,
        int version,
        Instant createdAt,
        Instant updatedAt
) {
}
