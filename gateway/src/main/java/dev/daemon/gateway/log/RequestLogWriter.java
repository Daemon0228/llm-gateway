package dev.daemon.gateway.log;

import dev.daemon.gateway.mapper.RequestLogMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

@Component
public class RequestLogWriter implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(RequestLogWriter.class);
    private static final int BATCH_SIZE = 200;
    private static final int QUEUE_CAPACITY = 5000;

    private final RequestLogMapper mapper;
    private final ArrayBlockingQueue<RequestLog> queue;
    // 在线请求并发共享读锁入队，仅停机关闭准入时获取写锁，既避免虚拟线程钉住也消除入队互斥。
    private final ReentrantReadWriteLock admission = new ReentrantReadWriteLock();
    private final LongAdder droppedFull = new LongAdder();
    private final LongAdder droppedClosed = new LongAdder();
    private final LongAdder droppedWrite = new LongAdder();
    private final LongAdder written = new LongAdder();
    private volatile boolean accepting;
    private volatile CompletableFuture<Void> stopped = CompletableFuture.completedFuture(null);

    @Autowired
    public RequestLogWriter(RequestLogMapper mapper) {
        this(mapper, QUEUE_CAPACITY);
    }

    RequestLogWriter(RequestLogMapper mapper, int capacity) {
        this.mapper = mapper;
        this.queue = new ArrayBlockingQueue<>(capacity);
    }

    public void enqueue(RequestLog record) {
        var readLock = admission.readLock();
        readLock.lock();
        try {
            if (!accepting) {
                droppedClosed.increment();
            } else if (!queue.offer(record)) {
                droppedFull.increment();
            }
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public int getPhase() {
        // 等 Web 服务器完成在途请求，再停止接收日志。
        return 0;
    }

    @Override
    public void start() {
        var writeLock = admission.writeLock();
        writeLock.lock();
        try {
            if (!stopped.isDone()) { return; }
            var completed = new CompletableFuture<Void>();
            stopped = completed;
            accepting = true;
            Thread.ofPlatform().name("request-log-writer").daemon().start(() -> consume(completed));
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean isRunning() {
        return !stopped.isDone();
    }

    @Override
    public void stop(Runnable callback) {
        closeAdmission().thenRun(callback);
    }

    @Override
    public void stop() {
        closeAdmission().join();
    }

    private CompletableFuture<Void> closeAdmission() {
        var writeLock = admission.writeLock();
        writeLock.lock();
        try {
            accepting = false;
            return stopped;
        } finally {
            writeLock.unlock();
        }
    }

    private void consume(CompletableFuture<Void> completion) {
        var batch = new ArrayList<RequestLog>(BATCH_SIZE);
        long lastOverflow = 0;
        try {
            while (accepting || !queue.isEmpty()) {
                var first = accepting ? queue.poll(1, SECONDS) : queue.poll();
                if (first != null) {
                    batch.add(first);
                    fill(batch);
                    persist(batch);
                    batch.clear();
                }
                long overflow = droppedFull.sum();
                if (overflow != lastOverflow) {
                    LOG.warn("Request log queue overflow; dropped={} total={}", overflow - lastOverflow, overflow);
                    lastOverflow = overflow;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            var writeLock = admission.writeLock();
            writeLock.lock();
            try {
                accepting = false;
            } finally {
                writeLock.unlock();
            }
            LOG.info("Request log writer stopped; written={} droppedFull={} droppedClosed={} droppedWrite={} unflushed={}",
                    written.sum(), droppedFull.sum(), droppedClosed.sum(), droppedWrite.sum(), batch.size() + queue.size());
            completion.complete(null);
        }
    }

    private void fill(List<RequestLog> batch) throws InterruptedException {
        long deadline = System.nanoTime() + SECONDS.toNanos(1);
        queue.drainTo(batch, BATCH_SIZE - batch.size());
        while (accepting && batch.size() < BATCH_SIZE) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) { break; }
            var next = queue.poll(remaining, NANOSECONDS);
            if (next == null) { break; }
            batch.add(next);
        }
    }

    private void persist(List<RequestLog> batch) {
        try {
            mapper.insertBatch(batch);
            written.add(batch.size());
        } catch (RuntimeException failed) {
            // 连接故障可能发生在提交之后，重写同批日志可能生成重复记录。
            droppedWrite.add(batch.size());
            LOG.warn("Request log batch write failed; rows={} cause={}", batch.size(), failed.getClass().getSimpleName());
        }
    }
}
