package dev.daemon.gateway;

import com.sun.net.httpserver.HttpServer;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.metrics.GatewayMetrics;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.relay.ChannelSelector;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.test.context.TestPropertySource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@AutoConfigureObservability
@TestPropertySource(properties = {
        "gateway.billing.sweep-cron=-",
        "gateway.billing.reconcile-cron=-",
        "gateway.routing.window=2",
        "gateway.routing.minimum-calls=2",
        "gateway.routing.failure-percent=50",
        "gateway.routing.cooldown=20s"
})
class ObservabilityIT extends DatabaseIntegrationSupport {
    @Autowired ChannelKeyCipher cipher;
    @Autowired ChannelSelector selector;
    @Autowired ChargeService charges;
    @Autowired TokenMapper tokens;
    @Autowired GatewayMetrics gatewayMetrics;

    @Test
    void exposesAllPrometheusMetricsEnforcesFiniteLabelCardinalityAndTracksBreakerAndPendingState() throws Exception {
        String model = "obs-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", model);

        var upstreamMode = new AtomicInteger(200);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int code = upstreamMode.get();
                if (code != 200) {
                    byte[] err = "{\"error\":{\"message\":\"fail\"}}".getBytes(StandardCharsets.UTF_8);
                    if (code == 429) {
                        exchange.getResponseHeaders().add("Retry-After", "2");
                    }
                    exchange.sendResponseHeaders(code, err.length);
                    exchange.getResponseBody().write(err);
                    return;
                }
                if (reqBody.contains("\"stream\":true")) {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    byte[] sse = ("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
                            + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5}}\n\n"
                            + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, sse.length);
                    exchange.getResponseBody().write(sse);
                } else {
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"hi\"}}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5}}"
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, ok.length);
                    exchange.getResponseBody().write(ok);
                }
            }
        });
        server.start();
        try {
            long okChannel = insertChannel("obs-ok", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    model, 100);
            selector.configurationChanged(okChannel);

            var user = identity(null);
            var principal = tokens.findByHash(user.hash());
            allocate(principal.deptAccountId(), 100_000L);
            allocate(principal.userAccountId(), 100_000L);

            // 1. 普通请求与流式请求（产生 duration 与 ttft 直方图）
            var jsonResp = postChat(user.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            assertEquals(200, jsonResp.statusCode());
            String observedRequestId = jsonResp.headers().firstValue("X-Request-Id").orElseThrow();

            var sseResp = postChat(user.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":5,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            assertEquals(200, sseResp.statusCode());

            // 2. RPM 与 TPM 限流拒绝指标
            var rpmLimited = identity(null);
            jdbc.update("UPDATE tokens SET rpm_limit=1, tpm_limit=100000 WHERE id=?", rpmLimited.token());
            var rpmP = tokens.findByHash(rpmLimited.hash());
            allocate(rpmP.deptAccountId(), 50_000L);
            allocate(rpmP.userAccountId(), 50_000L);
            assertEquals(200, postChat(rpmLimited.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"1\"}]}").statusCode());
            assertEquals(429, postChat(rpmLimited.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"2\"}]}").statusCode());

            var tpmLimited = identity(null);
            jdbc.update("UPDATE tokens SET rpm_limit=100, tpm_limit=4 WHERE id=?", tpmLimited.token());
            assertEquals(429, postChat(tpmLimited.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"tpm\"}]}").statusCode());

            // 3. 非法随机模型名不得进入 Prometheus 标签（防高基数攻击）
            String randomBogusModel = "bogus-" + UUID.randomUUID();
            assertEquals(503, postChat(user.key(),
                    "{\"model\":\"" + randomBogusModel + "\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}").statusCode());

            // 4. 在途 PENDING 账单 Gauge
            String pendingReq = UUID.randomUUID().toString().replace("-", "");
            charges.reserve(pendingReq, principal, model, 20L);
            gatewayMetrics.refreshGauges();
            String withPending = scrapePrometheus();
            assertTrue(metricValue(withPending, "gateway_billing_pending") >= 1.0,
                    "Expected gateway_billing_pending >= 1.0 while bill is PENDING");
            assertTrue(charges.settle(pendingReq, 10L));
            gatewayMetrics.refreshGauges();

            // 5. 上游 429 与 5xx 错误指标及熔断器 OPEN (2.0) 状态指标
            String badModel = "obs-bad-" + UUID.randomUUID().toString().substring(0, 8);
            jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", badModel);
            long badChannel = insertChannel("obs-bad", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    badModel, 50);
            selector.configurationChanged(badChannel);

            upstreamMode.set(429);
            assertEquals(429, postChat(user.key(),
                    "{\"model\":\"" + badModel + "\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"e1\"}]}").statusCode());
            upstreamMode.set(500);
            assertEquals(502, postChat(user.key(),
                    "{\"model\":\"" + badModel + "\",\"max_tokens\":5,\"messages\":[{\"role\":\"user\",\"content\":\"e2\"}]}").statusCode());

            String metricsText = scrapePrometheus();
            assertTrue(metricsText.contains("gateway_requests_total{"));
            assertTrue(metricsText.contains("gateway_request_duration_seconds_bucket{"));
            assertTrue(metricsText.contains("gateway_ttft_seconds_bucket{"));
            assertTrue(metricsText.contains("gateway_upstream_errors_total{channel=\"" + badChannel + "\",reason=\"429\"}"));
            assertTrue(metricsText.contains("gateway_upstream_errors_total{channel=\"" + badChannel + "\",reason=\"5xx\"}"));
            assertTrue(metricsText.contains("gateway_breaker_state{channel=\"" + badChannel + "\"} 2.0"),
                    "Expected opened breaker state 2.0 in:\n" + metricsText);
            assertTrue(metricsText.contains("gateway_breaker_state{channel=\"" + okChannel + "\"} 0.0"));
            assertTrue(metricsText.contains("gateway_ratelimit_rejected_total{kind=\"rpm\"}"));
            assertTrue(metricsText.contains("gateway_ratelimit_rejected_total{kind=\"tpm\"}"));
            assertTrue(metricsText.contains("gateway_billing_pending "));
            assertTrue(metricsText.contains("gateway_outbox_backlog "));
            assertTrue(metricsText.contains("gateway_dlq_messages "));
            assertTrue(metricsText.contains("gateway_billing_shard_reservations_total{path=\"fast\"}"));

            // 高基数标签与敏感信息自检
            assertFalse(metricsText.contains("user_id"));
            assertFalse(metricsText.contains("token_id"));
            assertFalse(metricsText.contains("request_id"));
            assertFalse(metricsText.contains(observedRequestId));
            assertFalse(metricsText.contains(randomBogusModel));
            assertFalse(metricsText.contains(user.key()));
        } finally {
            server.stop(0);
        }
    }

    private long insertChannel(String name, String baseUrl, String model, int priority) {
        byte[] enc = cipher.encrypt("sk-upstream-obs");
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

    private HttpResponse<String> postChat(String skKey, String jsonBody) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + skKey)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }

    private String scrapePrometheus() throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/prometheus"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        try (var client = HttpClient.newHttpClient()) {
            var resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            return resp.body();
        }
    }

    private static double metricValue(String exposition, String metricName) {
        for (String line : exposition.split("\\R")) {
            if (line.startsWith(metricName + " ")) {
                return Double.parseDouble(line.substring(metricName.length() + 1).trim());
            }
        }
        throw new AssertionError("Metric not found: " + metricName);
    }
}
