package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.daemon.gateway.billing.ReconcileJob;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.relay.ChannelSelector;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AnthropicMessagesIT extends DatabaseIntegrationSupport {
    @Autowired ChannelKeyCipher cipher;
    @Autowired ChannelSelector selector;
    @Autowired TokenMapper tokens;
    @Autowired ReconcileJob reconcile;
    @Autowired ObjectMapper json;

    @Test
    void handlesNonStreamingAnthropicMessageWithXApiKeyToolUsePromptCacheAndBilling() throws Exception {
        String model = "anth-sync-" + UUID.randomUUID().toString().substring(0, 8);
        // 普通输入 1 微元/token，缓存命中 0.5 微元/token，输出 2 微元/token
        jdbc.update("""
                INSERT INTO model_prices(model, input_price, output_price, cached_input_price)
                VALUES (?, 1000000, 2000000, 500000)
                """, model);

        var capturedUpstream = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                capturedUpstream.set(json.readTree(ex.getRequestBody().readAllBytes()));
                byte[] ok = """
                        {
                          "id": "chatcmpl-anth-1",
                          "choices": [{
                            "index": 0,
                            "message": {
                              "role": "assistant",
                              "content": "Checking file.",
                              "tool_calls": [{
                                "id": "call_read_1",
                                "type": "function",
                                "function": {"name": "read_file", "arguments": "{\\"path\\":\\"pom.xml\\"}"}
                              }]
                            },
                            "finish_reason": "tool_calls"
                          }],
                          "usage": {
                            "prompt_tokens": 100,
                            "completion_tokens": 20,
                            "prompt_tokens_details": {"cached_tokens": 60}
                          }
                        }
                        """.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.getResponseHeaders().add("X-Request-Id", "up-anth-sync-1");
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
            }
        });
        server.start();

        try {
            long ch = insertChannel("anth-ch", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", model);
            selector.configurationChanged(ch);

            var user = fundedIdentity(100_000L);
            String reqBody = """
                    {
                      "model": "%s",
                      "max_tokens": 128,
                      "system": "Be terse.",
                      "tools": [{"name": "read_file", "description": "Read", "input_schema": {"type": "object"}}],
                      "messages": [{"role": "user", "content": "Read pom.xml"}]
                    }
                    """.formatted(model);

            var resp = postAnthropic(user.key(), reqBody);
            assertEquals(200, resp.statusCode());
            String requestId = resp.headers().firstValue("X-Request-Id").orElseThrow();
            JsonNode out = json.readTree(resp.body());

            // 校验上游收到的是规范 OpenAI 请求
            assertEquals("system", capturedUpstream.get().path("messages").path(0).path("role").asText());
            assertEquals("Be terse.", capturedUpstream.get().path("messages").path(0).path("content").asText());
            assertEquals("read_file", capturedUpstream.get().path("tools").path(0).path("function").path("name").asText());

            // 校验下游收到的是标准 Anthropic Messages 响应
            assertEquals("message", out.path("type").asText());
            assertEquals("assistant", out.path("role").asText());
            assertEquals("tool_use", out.path("stop_reason").asText());
            assertEquals("text", out.path("content").path(0).path("type").asText());
            assertEquals("Checking file.", out.path("content").path(0).path("text").asText());
            assertEquals("tool_use", out.path("content").path(1).path("type").asText());
            assertEquals("call_read_1", out.path("content").path(1).path("id").asText());
            assertEquals("pom.xml", out.path("content").path(1).path("input").path("path").asText());
            assertEquals(40, out.path("usage").path("input_tokens").asInt());
            assertEquals(60, out.path("usage").path("cache_read_input_tokens").asInt());
            assertEquals(20, out.path("usage").path("output_tokens").asInt());

            // 校验 MySQL 实扣费用：40*1 + 60*0.5 + 20*2 = 110 微元，attempt=SUCCEEDED，对账零差异
            assertEquals(110L, jdbc.queryForObject(
                    "SELECT actual_cost FROM billing_records WHERE request_id = ? AND status = 2",
                    Long.class, requestId));
            assertEquals("SUCCEEDED", jdbc.queryForObject(
                    "SELECT status FROM upstream_attempts WHERE request_id = ?", String.class, requestId));
            assertEquals("up-anth-sync-1", jdbc.queryForObject(
                    "SELECT upstream_request_id FROM upstream_attempts WHERE request_id = ?", String.class, requestId));
            assertEquals(0, reconcile.reconcile(LocalDate.now(ZoneOffset.UTC)));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamsAnthropicSseStateMachineWithToolCallsAndSettlesQuotaCleanly() throws Exception {
        String model = "anth-sse-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", model);

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            try (ex) {
                ex.getRequestBody().readAllBytes();
                ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                ex.getResponseHeaders().add("X-Request-Id", "up-anth-sse-1");
                String sse = """
                        data: {"id":"chatcmpl-s1","choices":[{"index":0,"delta":{"role":"assistant","content":"Hi "},"finish_reason":null}]}

                        data: {"id":"chatcmpl-s1","choices":[{"index":0,"delta":{"content":"there"},"finish_reason":null}]}

                        data: {"id":"chatcmpl-s1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"toolu_x","type":"function","function":{"name":"echo","arguments":"{\\"k\\":\\"v\\"}"}}]},"finish_reason":null}]}

                        data: {"id":"chatcmpl-s1","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                        data: {"id":"chatcmpl-s1","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":7}}

                        data: [DONE]

                        """;
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
            }
        });
        server.start();

        try {
            long ch = insertChannel("anth-sse-ch", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", model);
            selector.configurationChanged(ch);

            var user = fundedIdentity(100_000L);
            String reqBody = """
                    {"model":"%s","max_tokens":64,"stream":true,"messages":[{"role":"user","content":"go"}]}
                    """.formatted(model);
            var resp = postAnthropic(user.key(), reqBody);
            assertEquals(200, resp.statusCode());
            assertTrue(resp.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));
            String body = resp.body();
            assertTrue(body.contains("event: message_start"));
            assertTrue(body.contains("\"type\":\"text_delta\",\"text\":\"Hi \""));
            assertTrue(body.contains("\"type\":\"tool_use\",\"id\":\"toolu_x\",\"name\":\"echo\""));
            assertTrue(body.contains("\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"k\\\":\\\"v\\\"}\""));
            assertTrue(body.contains("\"stop_reason\":\"tool_use\""));
            assertTrue(body.contains("event: message_stop"));

            String requestId = resp.headers().firstValue("X-Request-Id").orElseThrow();
            assertEquals(17L, jdbc.queryForObject(
                    "SELECT actual_cost FROM billing_records WHERE request_id = ? AND status = 2",
                    Long.class, requestId));
            assertEquals(0, reconcile.reconcile(LocalDate.now(ZoneOffset.UTC)));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsAnthropicErrorEnvelopeForAuthValidationAndQuotaFailures() throws Exception {
        // 401 authentication_error
        var unauth = postAnthropic("sk-invalid-key", "{\"model\":\"m\",\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertEquals(401, unauth.statusCode());
        JsonNode unauthBody = json.readTree(unauth.body());
        assertEquals("error", unauthBody.path("type").asText());
        assertEquals("authentication_error", unauthBody.path("error").path("type").asText());

        // 400 invalid_request_error (missing max_tokens)
        var user = fundedIdentity(0L);
        var bad = postAnthropic(user.key(), "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertEquals(400, bad.statusCode());
        JsonNode badBody = json.readTree(bad.body());
        assertEquals("error", badBody.path("type").asText());
        assertEquals("invalid_request_error", badBody.path("error").path("type").asText());

        // 402 insufficient quota in Anthropic error envelope
        String model = "anth-empty-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO model_prices(model, input_price, output_price) VALUES (?, 1000000, 1000000)", model);
        var poor = postAnthropic(user.key(),
                "{\"model\":\"" + model + "\",\"max_tokens\":10,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertEquals(402, poor.statusCode());
        JsonNode poorBody = json.readTree(poor.body());
        assertEquals("error", poorBody.path("type").asText());
        assertEquals("invalid_request_error", poorBody.path("error").path("type").asText());
    }

    private Identity fundedIdentity(long quota) {
        var id = identity(null);
        if (quota > 0) {
            var p = tokens.findByHash(id.hash());
            allocate(p.deptAccountId(), quota);
            allocate(p.userAccountId(), quota);
        }
        return id;
    }

    private long insertChannel(String name, String baseUrl, String model) {
        byte[] enc = cipher.encrypt("sk-upstream-anth");
        long id = insert("""
                INSERT INTO channels(name, type, base_url, api_key_enc, priority, weight, status)
                VALUES (?, 'mock', ?, ?, 100, 1, 1)
                """, name, baseUrl, enc);
        jdbc.update("""
                INSERT INTO abilities(group_name, model, channel_id, priority, weight, enabled)
                VALUES ('default', ?, ?, 100, 1, 1)
                """, model, id);
        return id;
    }

    private HttpResponse<String> postAnthropic(String skKey, String jsonBody) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/messages"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("x-api-key", skKey)
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }
}
