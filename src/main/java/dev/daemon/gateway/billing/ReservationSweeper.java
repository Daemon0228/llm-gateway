package dev.daemon.gateway.billing;

import dev.daemon.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Periodically sweeps orphaned RESERVED quota records caused by process crashes or ungraceful disconnects.
 */
@Component
public class ReservationSweeper {

    private static final Logger log = LoggerFactory.getLogger(ReservationSweeper.class);

    private final QuotaService quotaService;
    private final GatewayProperties properties;

    public ReservationSweeper(QuotaService quotaService, GatewayProperties properties) {
        this.quotaService = quotaService;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${gateway.billing.sweep-interval-ms:60000}")
    public void sweepStaleReservations() {
        Instant cutoff = Instant.now().minusSeconds(properties.getBilling().getReservationTimeoutSec());
        int recovered = quotaService.recoverStaleReservations(cutoff);
        if (recovered > 0) {
            log.warn("Recovered {} stale quota reservations older than {}", recovered, cutoff);
        }
    }
}
