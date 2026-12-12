package dev.daemon.gateway;

import dev.daemon.gateway.billing.ReconcileJob;
import dev.daemon.gateway.billing.SweepJob;
import dev.daemon.gateway.config.ClusterJobs;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.*;

@TestPropertySource(properties = {"gateway.billing.reconcile-cron=-", "gateway.billing.sweep-cron=-"})
class ClusterJobsIT extends DatabaseIntegrationSupport {
    @Autowired RedisConnectionFactory redis;
    @Autowired SweepJob sweep;
    @MockitoSpyBean ReconcileJob reconcile;

    @Test
    void independentSchedulersShareOneReconciliationSlot() throws Exception {
        var first = new ClusterJobs(redis, sweep, reconcile);
        var second = new ClusterJobs(redis, sweep, reconcile);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); first.reconcile(); return null; });
            var b = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); second.reconcile(); return null; });
            a.get(15, TimeUnit.SECONDS);
            b.get(15, TimeUnit.SECONDS);
        }
        verify(reconcile, times(1)).reconcileScheduled();
    }
}
