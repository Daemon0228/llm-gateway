package dev.daemon.gateway.billing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Component
public class ReconcileJob {
    private static final Logger LOG = LoggerFactory.getLogger(ReconcileJob.class);
    private final ReconcileMapper mapper;
    private final Clock clock;
    private final TransactionTemplate readSnapshot;
    private final TransactionTemplate writeDiffs;

    public ReconcileJob(ReconcileMapper mapper, Clock clock, PlatformTransactionManager transactions) {
        this.mapper = mapper;
        this.clock = clock;
        this.readSnapshot = new TransactionTemplate(transactions);
        // 用只读快照统一四项核对的观测时点，避免把正在提交的在线请求误判成差异，也不对账户和流水加锁。
        this.readSnapshot.setReadOnly(true);
        this.writeDiffs = new TransactionTemplate(transactions);
    }

    @Scheduled(cron = "${gateway.billing.reconcile-cron:0 0 3 * * *}", zone = "UTC")
    public void reconcileScheduled() {
        reconcile(LocalDate.now(clock).minusDays(1));
    }

    public int reconcile(LocalDate bizDate) {
        Objects.requireNonNull(bizDate, "bizDate is required");
        LocalDateTime start = bizDate.atStartOfDay();
        LocalDateTime end = bizDate.plusDays(1).atStartOfDay();
        List<ReconcileDiff.Candidate> diffs = readSnapshot.execute(status -> {
            var collected = new ArrayList<ReconcileDiff.Candidate>();
            collected.addAll(mapper.findAvailableMismatches());
            collected.addAll(mapper.findFrozenMismatches());
            collected.addAll(mapper.findStalePending());
            collected.addAll(mapper.findDepartmentSettleMismatches(start, end));
            return collected;
        });
        if (diffs == null || diffs.isEmpty()) {
            LOG.info("Reconciliation completed cleanly bizDate={}", bizDate);
            return 0;
        }
        writeDiffs.executeWithoutResult(status -> {
            for (var diff : diffs) {
                mapper.upsertDiff(bizDate, diff);
            }
        });
        LOG.warn("Reconciliation detected discrepancies bizDate={} count={}", bizDate, diffs.size());
        return diffs.size();
    }
}
