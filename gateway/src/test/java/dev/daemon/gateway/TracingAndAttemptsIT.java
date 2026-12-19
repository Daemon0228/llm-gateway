package dev.daemon.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.auth.JwtService;
import dev.daemon.gateway.log.RequestLogWriter;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.relay.ChannelSelector;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@AutoConfigureObservability
@Import(TracingAndAttemptsIT.CapturingTracingConfiguration.class)
@TestPropertySource(properties = {
        "gateway.billing.sweep-cron=-",
        "gateway.billing.reconcile-cron=-",
        "gateway.upstream.response-start-timeout=1200ms",
        "gateway.routing.minimum-calls=10"
})
class TracingAndAttemptsIT extends DatabaseIntegrationSupport {
    @Autowired ChannelKeyCipher cipher;
    @Autowired ChannelSelector selector;
    @Autowired TokenMapper tokens;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;
    @Autowired RequestLogWriter logWriter;
    @Autowired CapturingSpanExporter spanExporter;

    @BeforeEach
    void clearSpans() {
        spanExporter.spans.clear();
    }

    @Test
    void recordsTwoPhaseAttemptsAcrossFailoverPropagatesTraceparentAndEnforcesUserIsolation() throws Exception {
        String model = "trace-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", model);

        var primaryHeaders = new AtomicReference<Map<String, String>>();
        var backupHeaders = new AtomicReference<Map<String, String>>();

        var primary = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        primary.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                primaryHeaders.set(Map.of(
                        "x-request-id", first(ex.getRequestHeaders().get("X-Request-Id")),
                        "x-attempt-id", first(ex.getRequestHeaders().get("X-Gateway-Attempt-Id")),
                        "traceparent", first(ex.getRequestHeaders().get("traceparent"))));
                byte[] err = "{\"error\":{\"message\":\"overloaded\"}}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("X-Request-Id", "up-fail-001");
                ex.sendResponseHeaders(503, err.length);
                ex.getResponseBody().write(err);
            }
        });
        primary.start();

        var backup = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backup.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                backupHeaders.set(Map.of(
                        "x-request-id", first(ex.getRequestHeaders().get("X-Request-Id")),
                        "x-attempt-id", first(ex.getRequestHeaders().get("X-Gateway-Attempt-Id")),
                        "traceparent", first(ex.getRequestHeaders().get("traceparent"))));
                byte[] ok = """
                        {"id":"chatcmpl-backup-002","choices":[{"message":{"role":"assistant","content":"ok"}}],
                         "usage":{"prompt_tokens":3,"completion_tokens":5}}
                        """.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.getResponseHeaders().add("X-Request-Id", "up-ok-002");
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
            }
        });
        backup.start();

        try {
            long ch1 = insertChannel("trace-primary", "http://127.0.0.1:" + primary.getAddress().getPort() + "/v1", model, 100);
            long ch2 = insertChannel("trace-backup", "http://127.0.0.1:" + backup.getAddress().getPort() + "/v1", model, 50);
            selector.configurationChanged(ch1);
            selector.configurationChanged(ch2);

            var owner = fundedIdentity();
            var otherUser = fundedIdentity();

            var resp = postChat(owner.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}");
            assertEquals(200, resp.statusCode());
            String requestId = resp.headers().firstValue("X-Request-Id").orElseThrow();
            String traceId = resp.headers().firstValue("X-Trace-Id").orElseThrow();
            assertTrue(traceId.matches("[0-9a-f]{32}"), "Invalid X-Trace-Id: " + traceId);

            // 验证两路均收到相同 X-Request-Id、各自唯一 X-Gateway-Attempt-Id 与匹配 W3C traceparent
            assertNotNull(primaryHeaders.get());
            assertNotNull(backupHeaders.get());
            assertEquals(requestId, primaryHeaders.get().get("x-request-id"));
            assertEquals(requestId, backupHeaders.get().get("x-request-id"));
            assertNotEquals(primaryHeaders.get().get("x-attempt-id"), backupHeaders.get().get("x-attempt-id"));
            assertTrue(primaryHeaders.get().get("traceparent").startsWith("00-" + traceId + "-"),
                    "Primary traceparent mismatch: " + primaryHeaders.get().get("traceparent"));
            assertTrue(backupHeaders.get().get("traceparent").startsWith("00-" + traceId + "-"),
                    "Backup traceparent mismatch: " + backupHeaders.get().get("traceparent"));

            // 验证 upstream_attempts 同步落库 2 条，billing_records 仅 1 条（用户账单与上游尝试解耦）
            var rows = jdbc.queryForList("""
                    SELECT attempt_no, channel_id, status, http_status, upstream_request_id, trace_id,
                           prompt_tokens, completion_tokens, estimated_cost, finished_at
                      FROM upstream_attempts
                     WHERE request_id = ?
                     ORDER BY attempt_no ASC
                    """, requestId);
            assertEquals(2, rows.size());
            assertEquals(1, ((Number) rows.get(0).get("attempt_no")).intValue());
            assertEquals(ch1, ((Number) rows.get(0).get("channel_id")).longValue());
            assertEquals("RETRYABLE_ERROR", rows.get(0).get("status"));
            assertEquals(503, ((Number) rows.get(0).get("http_status")).intValue());
            assertEquals("up-fail-001", rows.get(0).get("upstream_request_id"));
            assertEquals(traceId, rows.get(0).get("trace_id"));
            assertNotNull(rows.get(0).get("finished_at"));

            assertEquals(2, ((Number) rows.get(1).get("attempt_no")).intValue());
            assertEquals(ch2, ((Number) rows.get(1).get("channel_id")).longValue());
            assertEquals("SUCCEEDED", rows.get(1).get("status"));
            assertEquals(200, ((Number) rows.get(1).get("http_status")).intValue());
            assertEquals("up-ok-002", rows.get(1).get("upstream_request_id"));
            assertEquals(traceId, rows.get(1).get("trace_id"));
            assertEquals(3, ((Number) rows.get(1).get("prompt_tokens")).intValue());
            assertEquals(5, ((Number) rows.get(1).get("completion_tokens")).intValue());
            assertEquals(8L, ((Number) rows.get(1).get("estimated_cost")).longValue());

            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM billing_records WHERE request_id = ? AND status = 2", Integer.class, requestId));

            // 异步 request_logs 落库后也包含 trace_id
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                var logTrace = jdbc.queryForList(
                        "SELECT trace_id FROM request_logs WHERE request_id = ?", requestId);
                assertEquals(1, logTrace.size());
                assertEquals(traceId, logTrace.get(0).get("trace_id"));
            });

            // 验证 /api/logs/{requestId}/attempts 归属者可见，其他用户严禁越权查看
            String ownerJwt = jwt.issue(new AdminPrincipal(owner.user(), "owner", 1, owner.department()));
            String otherJwt = jwt.issue(new AdminPrincipal(otherUser.user(), "other", 1, otherUser.department()));
            var ownerResp = getWithJwt("/api/logs/" + requestId + "/attempts", ownerJwt);
            assertEquals(200, ownerResp.statusCode());
            var ownerList = json.readTree(ownerResp.body());
            assertEquals(2, ownerList.size());
            assertEquals("RETRYABLE_ERROR", ownerList.get(0).path("status").asText());
            assertEquals("SUCCEEDED", ownerList.get(1).path("status").asText());

            var otherResp = getWithJwt("/api/logs/" + requestId + "/attempts", otherJwt);
            assertEquals(200, otherResp.statusCode());
            assertEquals(0, json.readTree(otherResp.body()).size(), "Other user must not see another user's attempts");

            // 验证 OTel 业务 Span 完整采集且共享同一 traceId
            List<SpanData> matching = spanExporter.spans.stream()
                    .filter(s -> traceId.equals(s.getTraceId()))
                    .toList();
            var names = matching.stream().map(SpanData::getName).toList();
            assertTrue(names.contains("gateway.auth"), "Missing gateway.auth in " + names);
            assertTrue(names.contains("gateway.ratelimit"), "Missing gateway.ratelimit in " + names);
            assertTrue(names.contains("gateway.quota.reserve"), "Missing gateway.quota.reserve in " + names);
            assertEquals(2, names.stream().filter("gateway.upstream.attempt"::equals).count(),
                    "Expected 2 upstream attempt spans in " + names);
            assertTrue(names.contains("gateway.quota.settle"), "Missing gateway.quota.settle in " + names);
        } finally {
            primary.stop(0);
            backup.stop(0);
        }
    }

    @Test
    void persistsDispatchingBeforeUpstreamRespondsAndMarksTimeoutAsUnknownOutcome() throws Exception {
        String model = "timeout-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", model);

        var reachedSlow = new CountDownLatch(1);
        var releaseSlow = new CountDownLatch(1);

        var slowPrimary = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowPrimary.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                reachedSlow.countDown();
                releaseSlow.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        slowPrimary.start();

        var fastBackup = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fastBackup.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                byte[] ok = """
                        {"id":"chatcmpl-fast","choices":[{"message":{"role":"assistant","content":"recovered"}}],
                         "usage":{"prompt_tokens":2,"completion_tokens":3}}
                        """.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
            }
        });
        fastBackup.start();

        try (var pool = Executors.newSingleThreadExecutor()) {
            long ch1 = insertChannel("slow-ch", "http://127.0.0.1:" + slowPrimary.getAddress().getPort() + "/v1", model, 100);
            long ch2 = insertChannel("fast-ch", "http://127.0.0.1:" + fastBackup.getAddress().getPort() + "/v1", model, 50);
            selector.configurationChanged(ch1);
            selector.configurationChanged(ch2);

            var user = fundedIdentity();
            var future = pool.submit(() -> postChat(user.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"wait\"}]}"));

            // 主渠道阻塞期间，证明 Phase 1 DISPATCHING 已提前同步落库
            assertTrue(reachedSlow.await(5, TimeUnit.SECONDS));
            int dispatchingCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM upstream_attempts WHERE channel_id = ? AND status = 'DISPATCHING'",
                    Integer.class, ch1);
            assertEquals(1, dispatchingCount, "DISPATCHING row must already be committed while upstream is in-flight");

            // 不释放 slowPrimary，等待 response-start-timeout (1.2s) 触发超时并切到 fastBackup
            var resp = future.get(10, TimeUnit.SECONDS);
            releaseSlow.countDown();
            assertEquals(200, resp.statusCode());
            String requestId = resp.headers().firstValue("X-Request-Id").orElseThrow();

            var rows = jdbc.queryForList("""
                    SELECT attempt_no, channel_id, status, upstream_request_id
                      FROM upstream_attempts WHERE request_id = ? ORDER BY attempt_no ASC
                    """, requestId);
            assertEquals(2, rows.size());
            assertEquals("UNKNOWN_OUTCOME", rows.get(0).get("status"));
            assertNull(rows.get(0).get("upstream_request_id"));
            assertEquals("SUCCEEDED", rows.get(1).get("status"));
            assertEquals("chatcmpl-fast", rows.get(1).get("upstream_request_id"));
        } finally {
            releaseSlow.countDown();
            slowPrimary.stop(0);
            fastBackup.stop(0);
        }
    }

    @Test
    void midStreamSseTruncationMarksStreamAbortedWithoutRetryingBackup() throws Exception {
        String model = "sse-abort-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", model);

        var backupCalls = new AtomicInteger();
        var primary = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        primary.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                ex.getResponseHeaders().add("X-Request-Id", "up-sse-partial");
                byte[] partial = "data: {\"id\":\"chatcmpl-sse\",\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, partial.length);
                ex.getResponseBody().write(partial);
                // 刻意不写 [DONE] 直接关闭连接模拟中途截断
            }
        });
        primary.start();

        var backup = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backup.createContext("/v1/chat/completions", ex -> {
            backupCalls.incrementAndGet();
            ex.close();
        });
        backup.start();

        try {
            long ch1 = insertChannel("sse-ch1", "http://127.0.0.1:" + primary.getAddress().getPort() + "/v1", model, 100);
            long ch2 = insertChannel("sse-ch2", "http://127.0.0.1:" + backup.getAddress().getPort() + "/v1", model, 50);
            selector.configurationChanged(ch1);
            selector.configurationChanged(ch2);

            var user = fundedIdentity();
            var resp = postChat(user.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":10,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            String requestId = resp.headers().firstValue("X-Request-Id").orElseThrow();
            assertEquals(0, backupCalls.get(), "Must never retry backup after SSE bytes have been sent");

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                var rows = jdbc.queryForList(
                        "SELECT status, upstream_request_id FROM upstream_attempts WHERE request_id = ?", requestId);
                assertEquals(1, rows.size());
                assertEquals("STREAM_ABORTED", rows.get(0).get("status"));
                assertEquals("up-sse-partial", rows.get(0).get("upstream_request_id"));
            });
        } finally {
            primary.stop(0);
            backup.stop(0);
        }
    }

    private Identity fundedIdentity() {
        var id = identity(null);
        var p = tokens.findByHash(id.hash());
        allocate(p.deptAccountId(), 100_000L);
        allocate(p.userAccountId(), 100_000L);
        return id;
    }

    private long insertChannel(String name, String baseUrl, String model, int priority) {
        byte[] enc = cipher.encrypt("sk-upstream-trace");
        long id = insert("""
                INSERT INTO channels(name, type, base_url, api_key_enc, priority, weight, status)
                VALUES (?, 'mock', ?, ?, ?, 1, 1)
                """, name, baseUrl, enc, priority);
        jdbc.update("""
                INSERT INTO abilities(group_name, model, channel_id, priority, weight, enabled)
                VALUES ('default', ?, ?, ?, 1, 1)
                """, model, id, priority);
        return id;
    }

    private HttpResponse<String> postChat(String skKey, String body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + skKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> getWithJwt(String path, String bearer) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + bearer)
                .GET()
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String first(List<String> values) {
        return values == null || values.isEmpty() ? "" : values.get(0);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CapturingTracingConfiguration {
        @Bean
        CapturingSpanExporter capturingSpanExporter() {
            return new CapturingSpanExporter();
        }

        @Bean
        SpanProcessor capturingSpanProcessor(CapturingSpanExporter exporter) {
            return SimpleSpanProcessor.create(exporter);
        }
    }

    static final class CapturingSpanExporter implements SpanExporter {
        final CopyOnWriteArrayList<SpanData> spans = new CopyOnWriteArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> data) {
            spans.addAll(data);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
