package dev.daemon.gateway.config;

import dev.daemon.gateway.billing.ReconcileJob;
import dev.daemon.gateway.billing.SweepJob;
import net.javacrumbs.shedlock.core.DefaultLockingTaskExecutor;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.provider.redis.spring.RedisLockProvider;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
public class ClusterJobs {
    private final DefaultLockingTaskExecutor locks;
    private final SweepJob sweep;
    private final ReconcileJob reconcile;

    public ClusterJobs(RedisConnectionFactory redis, SweepJob sweep, ReconcileJob reconcile) {
        this.locks = new DefaultLockingTaskExecutor(new RedisLockProvider(redis, "llm-gateway"));
        this.sweep = sweep;
        this.reconcile = reconcile;
    }

    public void once(String name, Runnable job) {
        // 极短任务也保留一段锁时间，避免另一节点稍晚触发时再次执行。
        locks.executeWithLock(job, new LockConfiguration(Instant.now(), name,
                Duration.ofMinutes(15), Duration.ofSeconds(5)));
    }

    @Scheduled(cron = "${gateway.billing.sweep-cron:0 * * * * *}")
    public void sweep() { once("sweep", sweep::sweep); }

    @Scheduled(cron = "${gateway.billing.reconcile-cron:0 0 3 * * *}", zone = "UTC")
    public void reconcile() { once("reconcile", reconcile::reconcileScheduled); }
}
