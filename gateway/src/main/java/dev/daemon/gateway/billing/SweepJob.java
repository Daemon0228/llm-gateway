package dev.daemon.gateway.billing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class SweepJob {
    private static final Logger LOG = LoggerFactory.getLogger(SweepJob.class);
    private final BillingMapper bills;
    private final ChargeService charges;

    public SweepJob(BillingMapper bills, ChargeService charges) {
        this.bills = bills;
        this.charges = charges;
    }

    @Scheduled(cron = "${gateway.billing.sweep-cron:0 * * * * *}")
    public void sweep() {
        String cursor = "";
        while (true) {
            var batch = bills.stale(cursor);
            if (batch.isEmpty()) { return; }
            for (String requestId : batch) {
                try {
                    // 没有可验证的已提交费用时全额退还，一笔坏账不阻塞后面的请求。
                    if (charges.release(requestId)) {
                        LOG.warn("Released stale reservation requestId={}", requestId);
                    }
                } catch (RuntimeException failure) {
                    LOG.error("Stale reservation remains pending requestId={}", requestId);
                }
            }
            cursor = batch.getLast();
        }
    }
}
