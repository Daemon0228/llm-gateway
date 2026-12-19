package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.auth.JwtService;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.relay.ChannelSelector;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@TestPropertySource(properties = {
        "gateway.billing.sweep-cron=-",
        "gateway.billing.reconcile-cron=-",
        "gateway.upstream.response-start-timeout=800ms",
        "gateway.routing.minimum-calls=10"
})
class SupplierReconcileIT extends DatabaseIntegrationSupport {
    @Autowired ChannelKeyCipher cipher;
    @Autowired ChannelSelector selector;
    @Autowired TokenMapper tokens;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;

    @Test
    void reconcilesTimeoutDoubleSpendDisputeCalculatesNetMarginAndEnforcesAdminRbac() throws Exception {
        String model = "sup-rec-" + UUID.randomUUID().toString().substring(0, 8);
        // 1 微元/token，方便手算：prompt=10 + completion=10 => 用户实付 20 微元
        jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", model);

        var releaseSlow = new CountDownLatch(1);
        var channelAServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        channelAServer.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                // 渠道 A 超时（模拟上游实际推理完成但网关未收到回包）
                releaseSlow.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        channelAServer.start();

        var channelBServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        channelBServer.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                byte[] ok = """
                        {"id":"chatcmpl-b-ok","choices":[{"message":{"role":"assistant","content":"ok"}}],
                         "usage":{"prompt_tokens":10,"completion_tokens":10}}
                        """.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.getResponseHeaders().add("X-Request-Id", "up-ch-b-001");
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
            }
        });
        channelBServer.start();

        try {
            long chA = insertChannel("supplier-A", "http://127.0.0.1:" + channelAServer.getAddress().getPort() + "/v1", model, 100);
            long chB = insertChannel("supplier-B", "http://127.0.0.1:" + channelBServer.getAddress().getPort() + "/v1", model, 50);
            selector.configurationChanged(chA);
            selector.configurationChanged(chB);

            var user = identity(null);
            var p = tokens.findByHash(user.hash());
            allocate(p.deptAccountId(), 100_000L);
            allocate(p.userAccountId(), 100_000L);

            // 创建一名平台管理员（role=10）用于供应商对账权限验证
            String adminName = "admin-" + UUID.randomUUID().toString().substring(0, 8);
            long adminUser = insert(
                    "INSERT INTO users(username,password_hash,role,dept_id,account_id) VALUES (?,'unused',10,?,?)",
                    adminName, user.department(), p.userAccountId());
            String adminJwt = jwt.issue(new AdminPrincipal(adminUser, adminName, 10, user.department()));
            String staffJwt = jwt.issue(new AdminPrincipal(user.user(), "staff-user", 1, user.department()));

            // 1. 发起用户请求 R001：渠道 A 超时（UNKNOWN_OUTCOME），自动重试渠道 B 成功（用户实付 20 微元）
            var resp = postChat(user.key(),
                    "{\"model\":\"" + model + "\",\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}");
            releaseSlow.countDown();
            assertEquals(200, resp.statusCode());
            String requestId = resp.headers().firstValue("X-Request-Id").orElseThrow();

            var attempts = jdbc.queryForList(
                    "SELECT attempt_id, attempt_no, channel_id, status, estimated_cost FROM upstream_attempts WHERE request_id = ? ORDER BY attempt_no",
                    requestId);
            assertEquals(2, attempts.size());
            String attemptA = (String) attempts.get(0).get("attempt_id");
            assertEquals("UNKNOWN_OUTCOME", attempts.get(0).get("status"));
            assertEquals("SUCCEEDED", attempts.get(1).get("status"));
            assertEquals(20L, ((Number) attempts.get(1).get("estimated_cost")).longValue());

            String today = LocalDate.now(ZoneOffset.UTC).toString();

            // 2. 普通员工越权访问供应商对账接口必须全部返回 403
            assertEquals(403, postJson("/api/admin/reconcile/supplier/import", staffJwt,
                    "{\"channelId\":" + chA + ",\"bizDate\":\"" + today + "\",\"csv\":\"attempt_id,supplier_cost_micro\\n\"}").statusCode());
            assertEquals(403, get("/api/admin/reconcile/supplier/summary?date=" + today, staffJwt).statusCode());
            assertEquals(403, get("/api/admin/reconcile/supplier/diffs?date=" + today, staffJwt).statusCode());

            // 3. 管理员导入渠道 A 账单：渠道 A 虽然在网关超时，但供应商按 15 微元计费
            String csvA = "upstream_request_id,attempt_id,supplier_cost_micro\nsup-a-999," + attemptA + ",15\n";
            var impA = postJson("/api/admin/reconcile/supplier/import", adminJwt,
                    json.writeValueAsString(java.util.Map.of("channelId", chA, "bizDate", today, "filename", "a.csv", "csv", csvA)));
            assertEquals(200, impA.statusCode());
            JsonNode impABody = json.readTree(impA.body());
            assertEquals(1, impABody.path("totalRows").asInt());
            assertEquals(0, impABody.path("matchedRows").asInt());
            assertEquals(1, impABody.path("discrepancyRows").asInt());

            // 4. 管理员导入渠道 B 账单：attempt B 精确匹配 20 微元 + 1 条本地无记录的幽灵扣费 5 微元
            String csvB = "upstream_request_id,supplier_cost_micro\nup-ch-b-001,20\nup-phantom-002,5\n";
            var impB = postJson("/api/admin/reconcile/supplier/import", adminJwt,
                    json.writeValueAsString(java.util.Map.of("channelId", chB, "bizDate", today, "filename", "b.csv", "csv", csvB)));
            assertEquals(200, impB.statusCode());
            JsonNode impBBody = json.readTree(impB.body());
            assertEquals(2, impBBody.path("totalRows").asInt());
            assertEquals(1, impBBody.path("matchedRows").asInt());
            assertEquals(1, impBBody.path("discrepancyRows").asInt());

            // 5. 查询差异明细：精确归类为 UPSTREAM_BILLED_ON_UNKNOWN (delta=+15) 与 MISSING_LOCAL_ATTEMPT (delta=+5)
            var diffsResp = get("/api/admin/reconcile/supplier/diffs?date=" + today + "&status=OPEN", adminJwt);
            assertEquals(200, diffsResp.statusCode());
            JsonNode diffs = json.readTree(diffsResp.body());
            assertEquals(2, diffs.size());
            JsonNode unknownDiff = null;
            for (JsonNode d : diffs) {
                if ("UPSTREAM_BILLED_ON_UNKNOWN".equals(d.path("diffKind").asText())) { unknownDiff = d; }
            }
            assertNotNull(unknownDiff);
            assertEquals(requestId, unknownDiff.path("requestId").asText());
            assertEquals(attemptA, unknownDiff.path("attemptId").asText());
            assertEquals("15", unknownDiff.path("deltaCost").asText());

            // 6. 当日毛利汇总：用户实付 20、本地估算 20、争议多付 20 (15+5)、实际供应商总成本 40、净毛利 -20
            var sumResp = get("/api/admin/reconcile/supplier/summary?date=" + today, adminJwt);
            assertEquals(200, sumResp.statusCode());
            JsonNode sum = json.readTree(sumResp.body());
            assertEquals("20", sum.path("userBilledTotal").asText());
            assertEquals("20", sum.path("gatewayAttemptEstimatedTotal").asText());
            assertEquals("20", sum.path("supplierDeltaTotal").asText());
            assertEquals("40", sum.path("effectiveSupplierCostTotal").asText());
            assertEquals("-20", sum.path("netMargin").asText());
            assertEquals(2, sum.path("openDisputeCount").asInt());
            assertEquals("20", sum.path("openDisputeLoss").asText());

            // 7. 管理员核销超时争议账单并保留操作人审计痕迹；重复核销返回 409
            long diffId = unknownDiff.path("id").asLong();
            var resolveResp = patchJson("/api/admin/reconcile/supplier/diffs/" + diffId, adminJwt,
                    "{\"status\":\"WRITTEN_OFF\",\"note\":\"Verified upstream timeout cost absorbed by platform\"}");
            assertEquals(200, resolveResp.statusCode());
            JsonNode resolved = json.readTree(resolveResp.body());
            assertEquals("WRITTEN_OFF", resolved.path("status").asText());
            assertEquals(adminName, resolved.path("resolvedBy").asText());
            assertNotNull(resolved.path("resolvedAt").asText(null));

            assertEquals(409, patchJson("/api/admin/reconcile/supplier/diffs/" + diffId, adminJwt,
                    "{\"status\":\"RESOLVED\",\"note\":\"duplicate\"}").statusCode());
            assertEquals(1, json.readTree(get("/api/admin/reconcile/supplier/summary?date=" + today, adminJwt).body())
                    .path("openDisputeCount").asInt());
        } finally {
            releaseSlow.countDown();
            channelAServer.stop(0);
            channelBServer.stop(0);
        }
    }

    private long insertChannel(String name, String baseUrl, String model, int priority) {
        byte[] enc = cipher.encrypt("sk-upstream-sup");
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

    private HttpResponse<String> postJson(String path, String jwtToken, String body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + jwtToken)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> patchJson(String path, String jwtToken, String body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + jwtToken)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> get(String path, String jwtToken) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + jwtToken)
                .GET()
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }
}
