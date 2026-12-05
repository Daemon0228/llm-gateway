package dev.daemon.gateway.billing;

import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.model.QuotaReservation;
import dev.daemon.gateway.model.UserAccount;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * TCC (Try-Confirm-Cancel) Quota Billing Engine with optimistic-locking retries.
 *
 * Key invariants:
 * 1. Unlimited accounts bypass balance checks cleanly even when quota_balance == 0 (One-API Issue #898).
 * 2. Limited accounts move estimatedQuota from quota_balance -> frozen_quota during Try (reserve).
 * 3. Confirm (settle) and Cancel (refund) are idempotent via WHERE status = 'RESERVED'.
 * 4. Optimistic locking retries prevent lost updates under concurrent load without long row locks.
 */
@Service
public class QuotaService {

    private static final int MAX_OPTIMISTIC_RETRIES = 16;

    private final QuotaRepository repo;

    public QuotaService(QuotaRepository repo) {
        this.repo = repo;
    }

    @Transactional
    public QuotaReservation reserve(String requestId, long userId, long tokenId, String model, long estimatedQuota) {
        long reserveAmount = Math.max(0L, estimatedQuota);

        for (int attempt = 0; attempt < MAX_OPTIMISTIC_RETRIES; attempt++) {
            UserAccount user = repo.findUserById(userId)
                    .orElseThrow(() -> new GatewayException(HttpStatus.UNAUTHORIZED, "user_not_found", "User account does not exist"));

            if (user.status() != 1) {
                throw new GatewayException(HttpStatus.FORBIDDEN, "user_disabled", "User account is disabled");
            }

            // Explicit unlimited check BEFORE balance comparison (fixes One-API Issue #898)
            if (user.unlimitedQuota()) {
                repo.insertReservation(requestId, userId, tokenId, model, 0L);
                return repo.findReservation(requestId).orElseThrow();
            }

            if (user.quotaBalance() < reserveAmount) {
                throw new GatewayException(
                        HttpStatus.PAYMENT_REQUIRED,
                        "insufficient_quota",
                        "Insufficient quota balance: required=" + reserveAmount + ", available=" + user.quotaBalance()
                );
            }

            int updated = repo.tryReserveUserQuota(userId, user.version(), reserveAmount);
            if (updated == 1) {
                repo.insertReservation(requestId, userId, tokenId, model, reserveAmount);
                return repo.findReservation(requestId).orElseThrow();
            }
        }

        throw new GatewayException(HttpStatus.CONFLICT, "quota_contention", "Concurrent quota reservation conflict, please retry");
    }

    @Transactional
    public void settle(String requestId, long actualQuota) {
        long finalCost = Math.max(0L, actualQuota);
        QuotaReservation res = repo.findReservation(requestId).orElse(null);
        if (res == null) {
            return;
        }

        int transitioned = repo.transitionReservation(requestId, "RESERVED", "SETTLED", finalCost);
        if (transitioned == 0) {
            // Already settled or refunded -> idempotent no-op
            return;
        }

        if (res.reservedQuota() == 0L) {
            // Unlimited user or zero reservation
            return;
        }

        releaseAndAdjust(res.userId(), res.reservedQuota(), finalCost);
    }

    @Transactional
    public void refund(String requestId) {
        refundWithStatus(requestId, "REFUNDED");
    }

    @Transactional
    public int recoverStaleReservations(Instant cutoff) {
        List<QuotaReservation> stale = repo.findStaleReservations(cutoff, 200);
        int recovered = 0;
        for (QuotaReservation res : stale) {
            if (refundWithStatus(res.requestId(), "TIMEOUT_RECOVERED")) {
                recovered++;
            }
        }
        return recovered;
    }

    private boolean refundWithStatus(String requestId, String targetStatus) {
        QuotaReservation res = repo.findReservation(requestId).orElse(null);
        if (res == null) {
            return false;
        }
        int transitioned = repo.transitionReservation(requestId, "RESERVED", targetStatus, 0L);
        if (transitioned == 0) {
            return false;
        }
        if (res.reservedQuota() > 0L) {
            releaseAndAdjust(res.userId(), res.reservedQuota(), 0L);
        }
        return true;
    }

    private void releaseAndAdjust(long userId, long reservedQuota, long actualQuota) {
        for (int attempt = 0; attempt < MAX_OPTIMISTIC_RETRIES; attempt++) {
            UserAccount user = repo.findUserById(userId).orElse(null);
            if (user == null) {
                return;
            }
            // reserved - actual: positive means refund surplus back to balance;
            // negative means actual exceeded estimate, clamp so quota_balance never drops below 0.
            long rawDelta = reservedQuota - actualQuota;
            long clampedDelta = Math.max(-user.quotaBalance(), rawDelta);

            int updated = repo.trySettleUserQuota(userId, user.version(), reservedQuota, clampedDelta);
            if (updated == 1) {
                return;
            }
        }
        throw new GatewayException(HttpStatus.CONFLICT, "quota_settle_conflict", "Concurrent quota settlement conflict");
    }
}
