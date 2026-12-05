package dev.daemon.gateway.logging;

import dev.daemon.gateway.config.GatewayProperties;
import dev.daemon.gateway.model.CallLogEntry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded non-blocking async call-log buffer that batches writes to SQL without stalling request threads.
 */
@Service
public class AsyncCallLogService {

    private static final Logger log = LoggerFactory.getLogger(AsyncCallLogService.class);

    private final CallLogRepository repository;
    private final BlockingQueue<CallLogEntry> queue;
    private final int batchSize;
    private final long flushIntervalMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong droppedCount = new AtomicLong(0L);
    private Thread workerThread;

    public AsyncCallLogService(CallLogRepository repository, GatewayProperties properties) {
        this.repository = repository;
        GatewayProperties.Logging cfg = properties.getLogging();
        this.queue = new LinkedBlockingQueue<>(Math.max(1, cfg.getQueueCapacity()));
        this.batchSize = Math.max(1, cfg.getBatchSize());
        this.flushIntervalMs = Math.max(20L, cfg.getFlushIntervalMs());
    }

    @PostConstruct
    public void start() {
        if (running.compareAndSet(false, true)) {
            workerThread = new Thread(this::drainLoop, "call-log-flusher");
            workerThread.setDaemon(true);
            workerThread.start();
        }
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        if (workerThread != null) {
            workerThread.interrupt();
            try {
                workerThread.join(2000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        flushNow();
    }

    public boolean enqueue(CallLogEntry entry) {
        boolean offered = queue.offer(entry);
        if (!offered) {
            droppedCount.incrementAndGet();
        }
        return offered;
    }

    public synchronized int flushNow() {
        int totalFlushed = 0;
        List<CallLogEntry> batch = new ArrayList<>(batchSize);
        while (!queue.isEmpty()) {
            batch.clear();
            queue.drainTo(batch, batchSize);
            if (!batch.isEmpty()) {
                repository.batchInsert(batch);
                totalFlushed += batch.size();
            }
        }
        return totalFlushed;
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }

    public int getPendingCount() {
        return queue.size();
    }

    private void drainLoop() {
        List<CallLogEntry> batch = new ArrayList<>(batchSize);
        while (running.get()) {
            try {
                CallLogEntry first = queue.poll(flushIntervalMs, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.clear();
                batch.add(first);
                queue.drainTo(batch, batchSize - 1);
                repository.batchInsert(batch);
            } catch (InterruptedException ex) {
                if (!running.get()) {
                    break;
                }
            } catch (Exception ex) {
                log.error("Failed to batch-flush call logs", ex);
            }
        }
    }
}
