package dev.daemon.gateway.log;

import dev.daemon.gateway.mapper.RequestLogMapper;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class RequestLogWriterIT extends DatabaseIntegrationSupport {
    @Autowired private RequestLogMapper mapper;

    @Test
    void writesAtTwoHundredAndFlushesTheTailOnTheTimer() throws Exception {
        var sizes = new CopyOnWriteArrayList<Integer>();
        var twoBatches = new CountDownLatch(2);
        var writer = new RequestLogWriter(records -> {
            mapper.insertBatch(records);
            sizes.add(records.size());
            twoBatches.countDown();
        });
        writer.start();
        try {
            for (int index = 0; index < 201; index++) {
                writer.enqueue(record(1, index, 200));
            }
            assertTrue(twoBatches.await(5, SECONDS));
            assertEquals(List.of(200, 1), sizes);
            assertEquals(201, count(1));
        } finally {
            writer.stop();
        }
    }

    @Test
    void fullQueueDropsTheNewestRecordAndShutdownDrainsAcceptedRecords() throws Exception {
        var first = new AtomicBoolean(true);
        var writing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var writer = new RequestLogWriter(records -> {
            if (first.getAndSet(false)) {
                writing.countDown();
                try {
                    assertTrue(resume.await(8, SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            mapper.insertBatch(records);
        }, 2);
        writer.start();
        try {
            writer.enqueue(record(2, 0, 200));
            assertTrue(writing.await(5, SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                writer.enqueue(record(2, 1, 200));
                writer.enqueue(record(2, 2, 200));
                writer.enqueue(record(2, 3, 200));
            });
            var stopped = new CountDownLatch(1);
            writer.stop(stopped::countDown);
            writer.enqueue(record(2, 4, 200));
            assertEquals(1, stopped.getCount());
            resume.countDown();
            assertTrue(stopped.await(5, SECONDS));
            assertEquals(3, count(2));
            assertEquals(List.of(id(2, 0), id(2, 1), id(2, 2)),
                    jdbc.queryForList("SELECT request_id FROM request_logs WHERE token_id=2 ORDER BY id", String.class));
        } finally {
            resume.countDown();
            writer.stop();
        }
    }

    @Test
    void failedBatchDoesNotPreventLaterWrites() throws Exception {
        var firstAttempt = new CountDownLatch(1);
        var writer = new RequestLogWriter(records -> {
            try {
                mapper.insertBatch(records);
            } finally {
                firstAttempt.countDown();
            }
        });
        writer.start();
        try {
            writer.enqueue(record(3, 0, 100_000));
            assertTrue(firstAttempt.await(5, SECONDS));
            writer.enqueue(record(3, 1, 200));
        } finally {
            writer.stop();
        }
        assertEquals(List.of(id(3, 1)),
                jdbc.queryForList("SELECT request_id FROM request_logs WHERE token_id=3", String.class));
    }

    private int count(long token) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM request_logs WHERE token_id=?", Integer.class, token);
    }

    private static RequestLog record(long token, int index, int status) {
        return new RequestLog(id(token, index), 1, token, null, "writer-test", false,
                3, 5, 0, 13, status, null, 0, null, 200, LocalDateTime.of(2026, 1, 1, 12, 0));
    }

    private static String id(long token, int index) {
        return "%016x%016x".formatted(token, index);
    }
}
