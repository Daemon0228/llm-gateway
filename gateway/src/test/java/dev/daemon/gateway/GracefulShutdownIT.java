package dev.daemon.gateway;

import com.sun.net.httpserver.HttpServer;
import dev.daemon.gateway.billing.ReconcileJob;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GracefulShutdownIT extends DatabaseIntegrationSupport {
    @Autowired ChannelKeyCipher cipher;
    @Autowired TokenMapper tokens;
    @Autowired ReconcileJob reconcile;

    @Test
    void gracefulShutdownDrainsInFlightSseRequestSettlesBillingAndFlushesAsyncLog() throws Exception {
        String model = "drain-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", model);

        var firstChunkSent = new CountDownLatch(1);
        var allowFinish = new CountDownLatch(1);

        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                ex.getResponseHeaders().add("X-Request-Id", "up-graceful-001");
                ex.sendResponseHeaders(200, 0);
                var out = ex.getResponseBody();
                out.write("data: {\"id\":\"chatcmpl-grace\",\"choices\":[{\"delta\":{\"content\":\"part1\"}}]}\n\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                firstChunkSent.countDown();
                allowFinish.await(8, TimeUnit.SECONDS);
                out.write("data: {\"id\":\"chatcmpl-grace\",\"choices\":[{\"delta\":{\"content\":\"part2\"}}]}\n\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.write("data: {\"id\":\"chatcmpl-grace\",\"choices\":[],\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":6}}\n\n"
                        .getBytes(StandardCharsets.UTF_8));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        upstream.start();

        var user = identity(null);
        var principal = tokens.findByHash(user.hash());
        allocate(principal.deptAccountId(), 100_000L);
        allocate(principal.userAccountId(), 100_000L);
        byte[] enc = cipher.encrypt("sk-upstream-drain");
        long ch = insert("""
                INSERT INTO channels(name, type, base_url, api_key_enc, priority, weight, status)
                VALUES ('drain-ch', 'mock', ?, ?, 100, 1, 1)
                """, "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1", enc);
        jdbc.update("""
                INSERT INTO abilities(group_name, model, channel_id, priority, weight, enabled)
                VALUES ('default', ?, ?, 100, 1, 1)
                """, model, ch);

        // 启动独立子 Spring Context 指向同一 MySQL/Redis，验证 server.shutdown=graceful 平滑排空在途 SSE
        var app = new SpringApplication(GatewayApplication.class);
        ServletWebServerApplicationContext childCtx = (ServletWebServerApplicationContext) app.run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--server.shutdown=graceful",
                "--spring.lifecycle.timeout-per-shutdown-phase=15s",
                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                "--spring.datasource.username=" + MYSQL.getUsername(),
                "--spring.datasource.password=" + MYSQL.getPassword(),
                "--spring.data.redis.host=" + REDIS.getHost(),
                "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                "--gateway.billing.sweep-cron=-",
                "--gateway.billing.reconcile-cron=-",
                "--gateway.batch.enabled=false");

        int childPort = childCtx.getWebServer().getPort();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var sseFuture = pool.submit(() -> {
                var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + childPort + "/v1/chat/completions"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + user.key())
                        .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"" + model
                                + "\",\"max_tokens\":10,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"drain\"}]}"))
                        .build();
                try (var client = HttpClient.newHttpClient()) {
                    return client.send(req, HttpResponse.BodyHandlers.ofString());
                }
            });

            // 等首片 SSE 写出后立刻触发优雅停机，再在停机期间放行上游收尾
            assertTrue(firstChunkSent.await(8, TimeUnit.SECONDS));
            var shutdownFuture = pool.submit(() -> {
                childCtx.close();
                return null;
            });
            Thread.sleep(300);
            allowFinish.countDown();

            var resp = sseFuture.get(15, TimeUnit.SECONDS);
            shutdownFuture.get(15, TimeUnit.SECONDS);

            assertEquals(200, resp.statusCode());
            assertTrue(resp.body().contains("part1"));
            assertTrue(resp.body().contains("part2"));
            assertTrue(resp.body().contains("data: [DONE]"));
            String requestId = resp.headers().firstValue("X-Request-Id").orElseThrow();

            // 断言账单已结算、上游尝试为 SUCCEEDED、异步日志也在停机前刷盘、对账零差异
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM billing_records WHERE request_id = ? AND status = 2 AND actual_cost = 10",
                    Integer.class, requestId));
            assertEquals("SUCCEEDED", jdbc.queryForObject(
                    "SELECT status FROM upstream_attempts WHERE request_id = ?", String.class, requestId));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM request_logs WHERE request_id = ? AND status_code = 200",
                    Integer.class, requestId));
            assertEquals(0, reconcile.reconcile(LocalDate.now(ZoneOffset.UTC)));
        } finally {
            allowFinish.countDown();
            if (childCtx.isActive()) { childCtx.close(); }
            upstream.stop(0);
        }
    }
}
