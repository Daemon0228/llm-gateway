package dev.daemon.gateway.billing;

import java.time.LocalDate;
import java.time.LocalDateTime;

public record ReconcileDiff(
        long id,
        LocalDate bizDate,
        long accountId,
        String kind,
        long expected,
        long actual,
        int status,
        LocalDateTime createdAt
) {
    public record Candidate(long accountId, String kind, long expected, long actual) { }
}
