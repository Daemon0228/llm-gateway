package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

// 由 integrations/harness/Verify-Harness.ps1 显式运行，需要独立的 Python 和 Harness 源码。
class HarnessGatewayCheck extends DatabaseIntegrationSupport {
    private static final long BUDGET = 100_000;
    @Autowired ChannelKeyCipher cipher;
    @Autowired ObjectMapper json;

    @Test
    void originalHarnessEvaluationMatchesNonStreamingUsageAndBills() throws Exception {
        evaluate("m6-json", false);
    }

    @Test
    void streamedToolEvaluationHonorsRetryAfterAndMatchesUsageAndBills() throws Exception {
        evaluate("m6-sse", true);
    }

    private void evaluate(String tag, boolean stream) throws Exception {
        Path source = Path.of(required("M6_HARNESS_DIR"));
        Path output = source.getParent().resolve(tag + ".log");
        String upstreamKey = required("M6_UPSTREAM_KEY");
        String model = "mock-" + tag;
        try (var upstream = new HarnessFixtureUpstream(json, upstreamKey, stream)) {
            var identity = identity(model);
            var accounts = fund(identity, stream ? 1 : 60);
            long channel = insert("INSERT INTO channels (name,type,base_url,api_key_enc) VALUES (?,'mock',?,?)",
                    tag, upstream.baseUrl(), cipher.encrypt(upstreamKey));
            jdbc.update("INSERT INTO abilities (group_name,model,channel_id,priority,weight) VALUES ('default',?,?,0,1)",
                    model, channel);
            jdbc.update("""
                    INSERT INTO model_prices(model,input_price,output_price,cached_input_price)
                    VALUES (?,1000000,2000000,500000)
                    """, model);
            runHarness(source, output, identity, model, tag, stream);
            Path results = source.resolve("runs/eval").resolve(tag);
            var summaries = Files.readAllLines(results.resolve("results.jsonl"), StandardCharsets.UTF_8);
            assertEquals(1, summaries.size());
            var summary = json.readTree(summaries.getFirst());
            assertEquals("t01_discount_rounding", summary.path("task").asText());
            assertTrue(summary.path("hidden_pass").asBoolean());
            assertTrue(summary.path("suite_pass").asBoolean());
            assertTrue(summary.path("resolved").asBoolean());
            assertFalse(summary.path("tests_modified").asBoolean());
            assertEquals("done", summary.path("stopped").asText());
            assertEquals(2, summary.path("steps").asInt());
            assertEquals(0, summary.path("tool_errors").asInt());

            List<JsonNode> replies;
            try (var lines = Files.lines(results.resolve("baseline/t01_discount_rounding.trace.jsonl"))) {
                var events = lines.toList();
                var parsed = new java.util.ArrayList<JsonNode>();
                for (String line : events) {
                    JsonNode event = json.readTree(line);
                    if (event.path("type").asText().equals("llm_call")) { parsed.add(event); }
                }
                replies = List.copyOf(parsed);
            }
            assertEquals(2, replies.size());
            assertEquals(2, upstream.accepted());
            long cost = checkSuccessfulCall(replies.getFirst(), identity, stream, 24, 8, 4, 38)
                    + checkSuccessfulCall(replies.getLast(), identity, stream, 30, 7, 6, 41);
            var usage = summary.path("usage");
            assertEquals(2, usage.path("calls").asInt());
            assertEquals(54, usage.path("prompt_tokens").asInt());
            assertEquals(15, usage.path("completion_tokens").asInt());
            assertEquals(10, usage.path("cached_tokens").asInt());
            assertEquals(79, cost);
            assertEquals(2L, number("SELECT COUNT(*) FROM billing_records WHERE token_id=?", identity.token()));

            for (long account : accounts) {
                assertEquals(1L, number("""
                        SELECT COUNT(*) FROM quota_accounts
                        WHERE id=? AND quota=? AND frozen_quota=0 AND used_quota=?
                        """, account, BUDGET - cost, cost));
            }
            var retries = replies.getLast().path("gateway_retries");
            if (stream) {
                assertEquals(1, retries.size());
                var retry = retries.get(0);
                assertEquals(429, retry.path("status").asInt());
                int seconds = retry.path("retry_after_seconds").asInt();
                long waited = retry.path("waited_ms").asLong();
                assertTrue(seconds > 0 && seconds <= 60);
                assertTrue(waited >= seconds * 1000L);
                String denied = requestId(retry.path("request_id"));
                assertEquals(1, awaitNumber("""
                        SELECT COUNT(*) FROM request_logs
                        WHERE request_id=? AND status_code=429 AND error_type='rate_limit_exceeded' AND channel_id IS NULL
                        """, denied));
                assertEquals(0, number("SELECT COUNT(*) FROM billing_records WHERE request_id=?", denied));
                assertEquals(0, number("SELECT COUNT(*) FROM quota_ledger WHERE request_id=?", denied));
                System.out.printf("M6_RETRY retry_after_seconds=%d waited_ms=%d rejected_bills=0%n", seconds, waited);
            } else {
                assertEquals(0, retries.size());
            }
            assertEquals(stream ? 3L : 2L, number("SELECT COUNT(*) FROM request_logs WHERE token_id=?", identity.token()));
            System.out.printf("M6_EVAL mode=%s task=t01_discount_rounding resolved=true calls=2 "
                    + "prompt=54 completion=15 cached=10 billed_micro=%d ledger_rows=12%n", tag, cost);
        }
    }

    private long checkSuccessfulCall(JsonNode call, Identity identity, boolean stream,
                                     int prompt, int output, int cached, long expectedCost) throws Exception {
        String id = requestId(call.path("gateway_request_id"));
        assertEquals(prompt, call.path("prompt_tokens").asInt());
        assertEquals(output, call.path("completion_tokens").asInt());
        assertEquals(cached, call.path("cached_tokens").asInt());
        assertEquals(1, awaitNumber("""
                SELECT COUNT(*) FROM request_logs WHERE request_id=? AND token_id=? AND status_code=200
                    AND is_stream=? AND prompt_tokens=? AND completion_tokens=? AND cached_tokens=? AND cost=?
                """, id, identity.token(), stream, prompt, output, cached, expectedCost));
        assertEquals(expectedCost, number("""
                SELECT actual_cost FROM billing_records WHERE request_id=? AND token_id=? AND status=2
                """, id, identity.token()));
        assertEquals(3, number("SELECT COUNT(*) FROM quota_ledger WHERE request_id=? AND type='RESERVE'", id));
        assertEquals(3, number("""
                SELECT COUNT(*) FROM quota_ledger
                WHERE request_id=? AND type='SETTLE' AND -(delta_available+delta_frozen)=?
                """, id, expectedCost));
        return expectedCost;
    }

    private void runHarness(Path source, Path output, Identity identity, String model,
                            String tag, boolean stream) throws Exception {
        var builder = new ProcessBuilder(required("M6_PYTHON"), "eval/run_eval.py",
                "--tag", tag, "--tasks", "t01_discount_rounding", "--configs", "baseline", "--max-steps", "3")
                .directory(source.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
        var env = builder.environment();
        env.put("LLM_BASE_URL", "http://127.0.0.1:" + port + "/v1");
        env.put("LLM_API_KEY", identity.key());
        env.put("LLM_MODEL", model);
        env.put("LLM_GATEWAY_MODE", "1");
        env.put("LLM_STREAM", stream ? "1" : "0");
        env.put("LLM_MAX_TOKENS", "128");
        env.put("NO_PROXY", "127.0.0.1,localhost");
        env.put("PYTHONUTF8", "1");
        env.put("PYTHON_DOTENV_DISABLED", "1");
        env.put("PYTEST_DISABLE_PLUGIN_AUTOLOAD", "1");
        env.remove("ENCRYPTION_KEY");
        env.remove("JWT_SECRET");
        env.remove("M6_UPSTREAM_KEY");
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(160, TimeUnit.SECONDS), "Harness timeout, see " + output);
            assertEquals(0, process.exitValue(), "Harness failed, see " + output);
            assertTrue(Files.isRegularFile(source.resolve("runs/eval").resolve(tag).resolve("results.jsonl")),
                    "Harness did not write an evaluation result, see " + output);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    private List<Long> fund(Identity identity, int rpm) {
        long dept = number("SELECT account_id FROM departments WHERE id=?", identity.department());
        long user = number("SELECT account_id FROM users WHERE id=?", identity.user());
        long key = insert("INSERT INTO quota_accounts(owner_type,owner_id) VALUES (3,?)", identity.token());
        jdbc.update("UPDATE tokens SET account_id=?, rpm_limit=? WHERE id=?", key, rpm, identity.token());
        var accounts = List.of(dept, user, key);
        accounts.forEach(account -> allocate(account, BUDGET));
        return accounts;
    }

    private long number(String sql, Object... values) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, values));
    }

    private long awaitNumber(String sql, Object... values) throws InterruptedException {
        long expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        long count;
        while ((count = number(sql, values)) == 0 && System.nanoTime() < expires) { Thread.sleep(20); }
        return count;
    }

    private String requestId(JsonNode node) {
        String id = node.asText();
        assertTrue(id.matches("[0-9a-f]{32}"), "Expected the gateway's X-Request-Id");
        return id;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) { throw new IllegalStateException("Missing " + name); }
        return value;
    }
}
