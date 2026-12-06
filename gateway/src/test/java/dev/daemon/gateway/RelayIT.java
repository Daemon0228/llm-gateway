package dev.daemon.gateway;

import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import dev.daemon.gateway.support.MockServerProcess;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class RelayIT extends DatabaseIntegrationSupport {
    static MockServerProcess regular;
    static MockServerProcess slow;
    static MockServerProcess failing;
    static MockServerProcess noUsage;
    @Autowired ChannelKeyCipher cipher;

    @BeforeAll
    static void startUpstreams() throws Exception {
        regular = MockServerProcess.start("regular");
        slow = MockServerProcess.start("slow", "--mock.stream-chunks=10000", "--mock.stream-interval-ms=50");
        failing = MockServerProcess.start("failing", "--mock.error-rate=1");
        noUsage = MockServerProcess.start("no-usage", "--mock.omit-usage=true");
    }

    @AfterAll
    static void closeUpstreams() throws Exception {
        for (var server : new MockServerProcess[]{regular, slow, failing, noUsage}) {
            if (server != null) { server.close(); }
        }
    }

    @Test
    void officialSdkNonStreamingCallWorksWithOnlyTheGatewayBaseUrl() throws Exception {
        String model = model();
        var identity = funded(model);
        long channel = channel(model, regular);
        var client = sdk(identity);
        try {
            var result = client.chat().completions().create(params(model));
            assertEquals("Hello from the mock upstream.", result.choices().getFirst().message().content().orElseThrow());
            assertEquals(3L, result.usage().orElseThrow().promptTokens());
            assertEquals(5L, result.usage().orElseThrow().completionTokens());
            assertEquals(List.of(model), client.models().list().data().stream().map(value -> value.id()).toList());
        } finally {
            client.close();
        }
        Map<String, Object> log = awaitLog(identity);
        assertEquals(channel, ((Number) log.get("channel_id")).longValue());
        assertEquals(200, ((Number) log.get("status_code")).intValue());
        assertEquals(3, ((Number) log.get("prompt_tokens")).intValue());
        assertEquals(5, ((Number) log.get("completion_tokens")).intValue());
        assertNull(log.get("error_type"));
        assertFalse(log.toString().contains(identity.key()));
        assertFalse(log.toString().contains(System.getenv("M1_TEST_UPSTREAM_API_KEY")));
        assertBill(log, 13L, "SETTLE");
    }

    @Test
    void officialSdkStreamingCallPreservesChunksAndLogsTheFinalUsage() throws Exception {
        String model = model();
        var identity = funded(model);
        channel(model, regular);
        long completed = regular.activity().path("completed").asLong();
        var client = sdk(identity);
        try (var stream = client.chat().completions().createStreaming(params(model))) {
            var chunks = stream.stream().toList();
            String text = chunks.stream().flatMap(chunk -> chunk.choices().stream())
                    .map(choice -> choice.delta().content().orElse("")).collect(Collectors.joining());
            assertEquals("Hello from the mock upstream.", text);
            assertTrue(chunks.stream().anyMatch(chunk -> chunk.usage().isPresent()));
        } finally {
            client.close();
        }
        var log = awaitLog(identity);
        assertEquals(3, ((Number) log.get("prompt_tokens")).intValue());
        assertEquals(5, ((Number) log.get("completion_tokens")).intValue());
        assertNotNull(log.get("ttft_ms"));
        assertBill(log, 13L, "SETTLE");
        assertNull(log.get("error_type"));
        assertEquals(0, regular.activity().path("active").asInt());
        assertEquals(completed + 1, regular.activity().path("completed").asLong());
    }

    @Test
    void closingTheSdkStreamClosesTheUpstreamBeforeItCanFinish() throws Exception {
        String model = model();
        var identity = funded(model);
        channel(model, slow);
        long completed = slow.activity().path("completed").asLong();
        long disconnected = slow.activity().path("disconnected").asLong();
        assertEquals(0, slow.activity().path("active").asInt());
        long started = System.nanoTime();
        var client = sdk(identity);
        try {
            try (var stream = client.chat().completions().createStreaming(params(model))) {
                assertTrue(stream.stream().findFirst().isPresent());
                assertEquals(1, slow.activity().path("active").asInt());
                // 另一个连接必须能看到已提交账单，并可立即取得全部账户行锁。
                assertEquals(1, jdbc.queryForObject("SELECT status FROM billing_records WHERE token_id=?",
                        Integer.class, identity.token()));
                assertEquals(2, jdbc.queryForList("""
                        SELECT id FROM quota_accounts WHERE (owner_type=1 AND owner_id=?)
                         OR (owner_type=2 AND owner_id=?) FOR UPDATE NOWAIT
                        """, identity.department(), identity.user()).size());
                jdbc.update("UPDATE model_prices SET output_price=0 WHERE model=?", model);
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (slow.activity().path("active").asInt() != 0 && System.nanoTime() < deadline) { Thread.sleep(25); }
        } finally {
            client.close();
        }
        var activity = slow.activity();
        assertEquals(0, activity.path("active").asInt());
        assertEquals(completed, activity.path("completed").asLong());
        assertEquals(disconnected + 1, activity.path("disconnected").asLong());
        var log = awaitLog(identity);
        assertEquals(499, ((Number) log.get("status_code")).intValue());
        assertEquals("client_abort_estimated", log.get("error_type"));
        assertEstimatedBill(log);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM request_logs WHERE token_id=?", Integer.class, identity.token()));
        System.out.println("M1_CANCEL_OBSERVED active=0->1->0 completed_delta=0 disconnected_delta=1 elapsed_ms="
                + (System.nanoTime() - started) / 1_000_000);
    }

    @Test
    void forbiddenModelIsRejectedBeforeOpeningAChannelAndIsLogged() throws Exception {
        String model = model();
        var identity = funded(model);
        var response = raw(identity, model + "-other", false);
        assertEquals(403, response.statusCode());
        var log = awaitLog(identity);
        assertEquals("model_not_allowed", log.get("error_type"));
        assertNull(log.get("channel_id"));
    }

    @Test
    void missingChannelReturns503AndIsLoggedOnce() throws Exception {
        String model = model();
        var identity = funded(model);
        var response = raw(identity, model, false);
        assertEquals(503, response.statusCode());
        assertTrue(response.body().contains("no_available_channel"));
        var log = awaitLog(identity);
        assertEquals("no_available_channel", log.get("error_type"));
        assertBill(log, 0, "RELEASE");
    }

    @Test
    void upstreamFailureReturnsASafeOpenAiErrorAndOneLog() throws Exception {
        String model = model();
        var identity = funded(model);
        channel(model, failing);
        var response = raw(identity, model, false);
        assertEquals(502, response.statusCode());
        assertTrue(response.body().contains("\"error\""));
        assertFalse(response.body().contains(System.getenv("M1_TEST_UPSTREAM_API_KEY")));
        var log = awaitLog(identity);
        assertEquals("upstream_error", log.get("error_type"));
        assertBill(log, 0, "RELEASE");
    }

    @Test
    void missingUsageIsEstimatedAndExplicitlyMarked() throws Exception {
        String model = model();
        var identity = funded(model);
        channel(model, noUsage);
        var response = raw(identity, model, true);
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("[DONE]"));
        var log = awaitLog(identity);
        assertEquals("usage_estimated", log.get("error_type"));
        assertTrue(((Number) log.get("prompt_tokens")).intValue() > 0);
        assertTrue(((Number) log.get("completion_tokens")).intValue() > 0);
        assertEstimatedBill(log);
    }

    @Test
    void corruptedEncryptedCredentialsFailClosed() throws Exception {
        String model = model();
        var identity = funded(model);
        long channel = channel(model, regular);
        byte[] stored = jdbc.queryForObject("SELECT api_key_enc FROM channels WHERE id=?", byte[].class, channel);
        stored[stored.length - 1] ^= 1;
        jdbc.update("UPDATE channels SET api_key_enc=? WHERE id=?", stored, channel);
        var response = raw(identity, model, false);
        assertEquals(503, response.statusCode());
        assertEquals("channel_key_error", awaitLog(identity).get("error_type"));
    }

    @Test
    void insufficientDepartmentReturns402WithoutOpeningStreamOrCreatingBill() throws Exception {
        String model = model();
        var identity = identity(model);
        price(model);
        channel(model, regular);
        allocate(account("users", identity.user()), 10000);
        var before = regular.activity();
        var response = raw(identity, model, true);
        assertEquals(402, response.statusCode());
        assertTrue(response.body().contains("insufficient_department_quota"));
        assertNull(awaitLog(identity).get("channel_id"));
        assertEquals(before, regular.activity());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM billing_records WHERE token_id=?", Integer.class, identity.token()));
    }

    @Test
    void missingPriceFailsBeforeReservation() throws Exception {
        String model = model();
        var identity = identity(model);
        channel(model, regular);
        var response = raw(identity, model, false);
        assertEquals(503, response.statusCode());
        assertTrue(response.body().contains("price_unavailable"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM billing_records WHERE token_id=?", Integer.class, identity.token()));
    }

    @Test
    void rpmRejectionIncludesRetryAfterAndDoesNotReserveOrOpenUpstream() throws Exception {
        String model = model();
        var identity = funded(model);
        channel(model, regular);
        jdbc.update("UPDATE tokens SET rpm_limit=1 WHERE id=?", identity.token());
        assertEquals(200, raw(identity, model, true).statusCode());
        assertBill(awaitLog(identity), 13, "SETTLE");
        var before = regular.activity();
        var rejected = raw(identity, model, true);
        assertRateLimited(rejected);
        assertEquals(before, regular.activity());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM billing_records WHERE token_id=?",
                Integer.class, identity.token()));
    }

    @Test
    void tpmUsesEstimatedOutputAndAppliesAgainAfterRedisRecovers() throws Exception {
        String model = model();
        var identity = funded(model);
        channel(model, regular);
        // 默认 1024 个输出 Token 已超过上限，mock 的实际用量只有 8 个 Token。
        jdbc.update("UPDATE tokens SET tpm_limit=100 WHERE id=?", identity.token());
        var before = regular.activity();
        assertRateLimited(raw(identity, model, true));
        var docker = REDIS.getDockerClient();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        HttpResponse<String> admitted;
        try {
            admitted = raw(identity, model, true);
            assertEquals(200, admitted.statusCode());
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        assertBill(awaitLog("request_id", requestId(admitted)), 13, "SETTLE");
        assertRateLimited(raw(identity, model, true));
        assertEquals(before.path("completed").asLong() + 1, regular.activity().path("completed").asLong());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM billing_records WHERE token_id=?",
                Integer.class, identity.token()));
    }

    private void assertRateLimited(HttpResponse<String> response) throws Exception {
        assertEquals(429, response.statusCode());
        long seconds = Long.parseLong(response.headers().firstValue("Retry-After").orElseThrow());
        assertTrue(seconds >= 1 && seconds <= 60);
        assertTrue(response.body().contains("\"code\":\"rate_limit_exceeded\""));
        String requestId = requestId(response);
        var log = awaitLog("request_id", requestId);
        assertEquals("rate_limit_exceeded", log.get("error_type"));
        assertNull(log.get("channel_id"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM billing_records WHERE request_id=?",
                Integer.class, requestId));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE request_id=?",
                Integer.class, requestId));
    }

    private String requestId(HttpResponse<String> response) {
        return response.headers().firstValue("X-Request-Id").orElseThrow();
    }

    private void assertEstimatedBill(Map<String, Object> log) {
        long completion = ((Number) log.get("completion_tokens")).longValue();
        assertTrue(completion > 0);
        assertBill(log, ((Number) log.get("prompt_tokens")).longValue() + 2 * completion, "SETTLE");
    }

    private void assertBill(Map<String, Object> log, long cost, String type) {
        Object id = log.get("request_id");
        assertEquals(cost, ((Number) log.get("cost")).longValue());
        assertEquals(cost, jdbc.queryForObject("SELECT actual_cost FROM billing_records WHERE request_id=?", Long.class, id));
        assertEquals(type.equals("RELEASE") ? 3 : 2, jdbc.queryForObject(
                "SELECT status FROM billing_records WHERE request_id=?", Integer.class, id));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quota_ledger l JOIN quota_accounts a ON l.account_id=a.id
                 WHERE l.request_id=? AND l.type=? AND a.frozen_quota=0 AND a.used_quota=?
                   AND a.quota=? AND l.balance_after=a.quota
                """, Integer.class, id, type, cost, 10000-cost));
    }

    private long account(String table, long owner) {
        return jdbc.queryForObject("SELECT account_id FROM " + table + " WHERE id=?", Long.class, owner);
    }

    private void price(String model) {
        jdbc.update("INSERT INTO model_prices(model,input_price,output_price) VALUES(?,1000000,2000000)", model);
    }

    private Identity funded(String model) {
        var identity = identity(model);
        price(model);
        allocate(account("departments", identity.department()), 10000);
        allocate(account("users", identity.user()), 10000);
        return identity;
    }

    private String model() { return "m2-" + UUID.randomUUID(); }

    private long channel(String model, MockServerProcess server) {
        long id = insert("INSERT INTO channels (name,type,base_url,api_key_enc) VALUES (?,'mock',?,?)", model,
                server.baseUrl() + "/v1", cipher.encrypt(System.getenv("M1_TEST_UPSTREAM_API_KEY")));
        jdbc.update("INSERT INTO abilities (group_name,model,channel_id,priority,weight) VALUES ('default',?,?,0,1)", model, id);
        return id;
    }

    private OpenAIClient sdk(Identity identity) {
        return OpenAIOkHttpClient.builder().apiKey(identity.key()).baseUrl("http://127.0.0.1:" + port + "/v1").build();
    }

    private ChatCompletionCreateParams params(String model) {
        return ChatCompletionCreateParams.builder().model(model).addUserMessage("hello").build();
    }

    private HttpResponse<String> raw(Identity identity, String model, boolean stream) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                    .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + identity.key())
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("""
                            {"model":"%s","messages":[{"role":"user","content":"hello"}],"stream":%s}
                            """.formatted(model, stream))).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private Map<String, Object> awaitLog(Identity identity) throws Exception {
        return awaitLog("token_id", identity.token());
    }

    private Map<String, Object> awaitLog(String column, Object value) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            var rows = jdbc.queryForList("SELECT * FROM request_logs WHERE " + column + "=?", value);
            if (!rows.isEmpty()) { assertEquals(1, rows.size()); return rows.getFirst(); }
            Thread.sleep(25);
        }
        throw new AssertionError("The request log was not written");
    }
}
