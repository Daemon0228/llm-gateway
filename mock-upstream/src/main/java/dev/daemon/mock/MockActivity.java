package dev.daemon.mock;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Component("streams")
public class MockActivity implements HealthIndicator {
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong disconnected = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    public void opened() { active.incrementAndGet(); }
    public void failed() { failed.incrementAndGet(); }

    public void closed(boolean finished) {
        active.decrementAndGet();
        if (finished) { completed.incrementAndGet(); }
        else { disconnected.incrementAndGet(); }
    }

    @Override
    public Health health() {
        return Health.up().withDetail("active", active.get()).withDetail("completed", completed.get())
                .withDetail("disconnected", disconnected.get()).withDetail("failed", failed.get()).build();
    }
}
