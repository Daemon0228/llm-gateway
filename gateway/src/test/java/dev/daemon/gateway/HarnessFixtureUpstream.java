package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

final class HarnessFixtureUpstream implements AutoCloseable {
    private static final String TOOL_ID = "call_discount_rounding";
    private static final String FINAL = "Percentage discounts now use half-up rounding.";
    private static final String OLD = "return (Decimal(amount) * Decimal(str(percent)) / Decimal(100)).quantize(CENT, rounding=ROUND_DOWN)";
    private static final String NEW = "return to_money(Decimal(amount) * Decimal(str(percent)) / Decimal(100))";
    private final ObjectMapper json;
    private final HttpServer server;
    private final String expectedAuth;
    private final boolean stream;
    private final AtomicInteger accepted = new AtomicInteger();

    HarnessFixtureUpstream(ObjectMapper json, String key, boolean stream) throws IOException {
        this.json = json;
        this.stream = stream;
        expectedAuth = "Bearer " + key;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::complete);
        server.start();
    }

    String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"; }
    int accepted() { return accepted.get(); }

    private void complete(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode request = json.readTree(exchange.getRequestBody());
            if (!expectedAuth.equals(exchange.getRequestHeaders().getFirst("Authorization"))
                    || request.path("stream").asBoolean() != stream
                    || stream && !request.path("stream_options").path("include_usage").asBoolean()
                    || request.path("max_tokens").asInt() != 128
                    || !offersEditTool(request)) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            int step = accepted.get();
            var messages = request.path("messages");
            var last = messages.path(messages.size() - 1);
            boolean toolFinished = "tool".equals(last.path("role").asText())
                    && TOOL_ID.equals(last.path("tool_call_id").asText())
                    && last.path("content").asText().contains("edited minishop/money.py");
            if (step > 1 || (step == 1) != toolFinished) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            accepted.incrementAndGet();
            var model = request.path("model").asText();
            String arguments = json.createObjectNode().put("path", "minishop/money.py")
                    .put("old_string", OLD).put("new_string", NEW).toString();
            if (stream) {
                writeStream(exchange, model, step, arguments);
            } else {
                var message = json.createObjectNode().put("role", "assistant");
                if (step == 0) {
                    message.putNull("content");
                    message.putArray("tool_calls").add(tool(true, arguments, false));
                } else {
                    message.put("content", FINAL);
                }
                var reply = envelope(model, step, false);
                reply.putArray("choices").add(choice("message", message, finishReason(step)));
                reply.set("usage", usage(step));
                byte[] body = json.writeValueAsBytes(reply);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        }
    }

    private boolean offersEditTool(JsonNode request) {
        for (var tool : request.path("tools")) {
            if ("edit_file".equals(tool.path("function").path("name").asText())) { return true; }
        }
        return false;
    }

    private void writeStream(HttpExchange exchange, String model, int step, String args) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        var output = exchange.getResponseBody();
        var first = json.createObjectNode().put("role", "assistant");
        var second = json.createObjectNode();
        if (step == 0) {
            // 一段分片本身不是可执行 JSON，必须按 tool index 重新拼接。
            int split = args.length() / 2;
            first.putArray("tool_calls").add(tool(true, args.substring(0, split), true));
            second.putArray("tool_calls").add(tool(false, args.substring(split), true));
        } else {
            int split = FINAL.length() / 2;
            first.put("content", FINAL.substring(0, split));
            second.put("content", FINAL.substring(split));
        }
        for (var delta : new ObjectNode[]{first, second}) {
            event(output, model, step, json.createArrayNode().add(choice("delta", delta, null)), null);
        }
        event(output, model, step, json.createArrayNode().add(choice("delta", json.createObjectNode(), finishReason(step))), null);
        event(output, model, step, json.createArrayNode(), usage(step));
        output.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private ObjectNode choice(String label, ObjectNode body, String reason) {
        var choice = json.createObjectNode().put("index", 0).put("finish_reason", reason);
        choice.set(label, body);
        return choice;
    }

    private ObjectNode tool(boolean first, String arguments, boolean fragmented) {
        var tool = json.createObjectNode();
        if (fragmented) { tool.put("index", 0); }
        var function = tool.putObject("function").put("arguments", arguments);
        if (first) {
            tool.put("id", TOOL_ID).put("type", "function");
            function.put("name", "edit_file");
        }
        return tool;
    }

    private ObjectNode envelope(String model, int step, boolean stream) {
        return json.createObjectNode().put("id", "chatcmpl-m6-" + step).put("created", 1L)
                .put("model", model).put("object", stream ? "chat.completion.chunk" : "chat.completion");
    }

    private ObjectNode usage(int step) {
        int prompt = step == 0 ? 24 : 30;
        int output = step == 0 ? 8 : 7;
        var usage = json.createObjectNode().put("prompt_tokens", prompt).put("completion_tokens", output)
                .put("total_tokens", prompt + output);
        if (step == 0) {
            usage.putObject("prompt_tokens_details").put("cached_tokens", 4);
        } else {
            usage.put("prompt_cache_hit_tokens", 6);
        }
        return usage;
    }

    private String finishReason(int step) { return step == 0 ? "tool_calls" : "stop"; }

    private void event(OutputStream output, String model, int step, ArrayNode choices, ObjectNode usage) throws IOException {
        var chunk = envelope(model, step, true);
        chunk.set("choices", choices);
        if (usage != null) { chunk.set("usage", usage); }
        output.write(("data: " + json.writeValueAsString(chunk) + "\n\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    @Override public void close() { server.stop(0); }
}
