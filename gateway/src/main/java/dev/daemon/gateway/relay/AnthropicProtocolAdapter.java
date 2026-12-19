package dev.daemon.gateway.relay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.daemon.gateway.config.GatewayException;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class AnthropicProtocolAdapter {
    private final ObjectMapper json;

    public AnthropicProtocolAdapter(ObjectMapper json) {
        this.json = json;
    }

    /**
     * 将 Anthropic Messages API 请求翻译为内部统一 OpenAI 兼容 ChatRequest，
     * 完整复用既有鉴权、计价、限流、三级分片计费与多渠道转发链路。
     */
    public ChatRequest toChatRequest(JsonNode input) {
        if (!(input instanceof ObjectNode req)
                || !req.path("model").isTextual()
                || req.path("model").asText().isBlank()
                || req.path("model").asText().length() > 64
                || !req.path("messages").isArray()
                || req.path("messages").isEmpty()
                || !req.path("max_tokens").isIntegralNumber()
                || req.path("max_tokens").asInt() <= 0
                || (req.hasNonNull("stream") && !req.get("stream").isBoolean())) {
            throw new GatewayException(400, "invalid_request",
                    "Provide model, positive max_tokens, messages array, and valid stream flag");
        }

        String model = req.path("model").asText();
        boolean stream = req.path("stream").asBoolean(false);
        ObjectNode out = json.createObjectNode();
        out.put("model", model);
        out.put("max_tokens", req.path("max_tokens").asInt());
        out.put("stream", stream);

        if (req.hasNonNull("temperature")) { out.set("temperature", req.get("temperature")); }
        if (req.hasNonNull("top_p")) { out.set("top_p", req.get("top_p")); }
        if (req.hasNonNull("stop_sequences") && req.get("stop_sequences").isArray()) {
            out.set("stop", req.get("stop_sequences").deepCopy());
        }

        ArrayNode messages = out.putArray("messages");
        String systemText = extractTextContent(req.get("system"));
        if (!systemText.isEmpty()) {
            ObjectNode sys = messages.addObject();
            sys.put("role", "system");
            sys.put("content", systemText);
        }

        for (JsonNode msg : req.path("messages")) {
            if (!msg.isObject() || !msg.path("role").isTextual()) {
                throw new GatewayException(400, "invalid_request", "Each message must include a role");
            }
            String role = msg.path("role").asText();
            JsonNode content = msg.get("content");
            if (content == null || content.isNull()) {
                throw new GatewayException(400, "invalid_request", "Each message must include content");
            }
            if (content.isTextual()) {
                ObjectNode m = messages.addObject();
                m.put("role", role);
                m.put("content", content.asText());
                continue;
            }
            if (!content.isArray()) {
                throw new GatewayException(400, "invalid_request", "Message content must be a string or block array");
            }

            if ("assistant".equals(role)) {
                appendAssistantMessage(messages, content);
            } else if ("user".equals(role)) {
                appendUserMessage(messages, content);
            } else {
                ObjectNode m = messages.addObject();
                m.put("role", role);
                m.put("content", extractTextContent(content));
            }
        }

        if (req.hasNonNull("tools") && req.get("tools").isArray()) {
            ArrayNode tools = out.putArray("tools");
            for (JsonNode t : req.get("tools")) {
                if (!t.isObject() || !t.path("name").isTextual()) {
                    throw new GatewayException(400, "invalid_request", "Each tool requires a name");
                }
                ObjectNode wrapped = tools.addObject();
                wrapped.put("type", "function");
                ObjectNode fn = wrapped.putObject("function");
                fn.put("name", t.path("name").asText());
                if (t.hasNonNull("description")) { fn.put("description", t.path("description").asText()); }
                if (t.hasNonNull("input_schema")) { fn.set("parameters", t.get("input_schema").deepCopy()); }
            }
        }

        if (req.hasNonNull("tool_choice") && req.get("tool_choice").isObject()) {
            JsonNode tc = req.get("tool_choice");
            String type = tc.path("type").asText("");
            switch (type) {
                case "auto" -> out.put("tool_choice", "auto");
                case "any" -> out.put("tool_choice", "required");
                case "none" -> out.put("tool_choice", "none");
                case "tool" -> {
                    String name = tc.path("name").asText("");
                    if (name.isBlank()) {
                        throw new GatewayException(400, "invalid_request", "tool_choice type=tool requires name");
                    }
                    ObjectNode specific = out.putObject("tool_choice");
                    specific.put("type", "function");
                    specific.putObject("function").put("name", name);
                }
                default -> throw new GatewayException(400, "invalid_request", "Unsupported tool_choice type: " + type);
            }
        }

        return new ChatRequest(out, model, stream);
    }

    private void appendAssistantMessage(ArrayNode messages, JsonNode blocks) {
        var textParts = new ArrayList<String>();
        ArrayNode toolCalls = json.createArrayNode();
        for (JsonNode block : blocks) {
            String type = block.path("type").asText("");
            if ("text".equals(type)) {
                String text = block.path("text").asText("");
                if (!text.isEmpty()) { textParts.add(text); }
            } else if ("tool_use".equals(type)) {
                String id = block.path("id").asText("");
                String name = block.path("name").asText("");
                if (id.isBlank() || name.isBlank()) {
                    throw new GatewayException(400, "invalid_request", "tool_use block requires id and name");
                }
                ObjectNode tc = toolCalls.addObject();
                tc.put("id", id);
                tc.put("type", "function");
                ObjectNode fn = tc.putObject("function");
                fn.put("name", name);
                JsonNode input = block.get("input");
                try {
                    fn.put("arguments", input == null || input.isNull() ? "{}" : json.writeValueAsString(input));
                } catch (JsonProcessingException failure) {
                    throw new GatewayException(400, "invalid_request", "Invalid tool_use input");
                }
            }
        }
        ObjectNode assistant = messages.addObject();
        assistant.put("role", "assistant");
        if (!textParts.isEmpty()) {
            assistant.put("content", String.join("\n", textParts));
        } else {
            assistant.putNull("content");
        }
        if (!toolCalls.isEmpty()) {
            assistant.set("tool_calls", toolCalls);
        }
    }

    private void appendUserMessage(ArrayNode messages, JsonNode blocks) {
        var userTexts = new ArrayList<String>();
        for (JsonNode block : blocks) {
            String type = block.path("type").asText("");
            if ("tool_result".equals(type)) {
                String toolUseId = block.path("tool_use_id").asText("");
                if (toolUseId.isBlank()) {
                    throw new GatewayException(400, "invalid_request", "tool_result block requires tool_use_id");
                }
                ObjectNode toolMsg = messages.addObject();
                toolMsg.put("role", "tool");
                toolMsg.put("tool_call_id", toolUseId);
                toolMsg.put("content", extractTextContent(block.get("content")));
            } else if ("text".equals(type)) {
                String text = block.path("text").asText("");
                if (!text.isEmpty()) { userTexts.add(text); }
            }
        }
        if (!userTexts.isEmpty()) {
            ObjectNode userMsg = messages.addObject();
            userMsg.put("role", "user");
            userMsg.put("content", String.join("\n", userTexts));
        }
    }

    private String extractTextContent(JsonNode node) {
        if (node == null || node.isNull()) { return ""; }
        if (node.isTextual()) { return node.asText(); }
        if (node.isArray()) {
            var parts = new ArrayList<String>();
            for (JsonNode item : node) {
                if (item.isTextual()) {
                    parts.add(item.asText());
                } else if ("text".equals(item.path("type").asText("")) && item.path("text").isTextual()) {
                    parts.add(item.path("text").asText());
                }
            }
            return String.join("\n", parts);
        }
        return node.toString();
    }

    /**
     * 将 OpenAI 非流式响应翻译为 Anthropic Messages JSON 响应。
     */
    public byte[] fromOpenAiResponse(JsonNode envelope, String requestId, String model, RequestUsage usage)
            throws JsonProcessingException {
        JsonNode choice = envelope.path("choices").path(0);
        JsonNode message = choice.path("message");
        String finishReason = choice.path("finish_reason").asText(null);

        List<Map<String, Object>> contentBlocks = new ArrayList<>();
        String text = message.path("content").asText("");
        if (!text.isEmpty()) {
            contentBlocks.add(Map.of("type", "text", "text", text));
        }
        JsonNode toolCalls = message.path("tool_calls");
        if (toolCalls.isArray()) {
            for (JsonNode tc : toolCalls) {
                String id = tc.path("id").asText("toolu_" + requestId);
                String name = tc.path("function").path("name").asText("");
                String argsRaw = tc.path("function").path("arguments").asText("{}");
                JsonNode parsedInput = parseToolArgs(argsRaw);
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "tool_use");
                block.put("id", id);
                block.put("name", name);
                block.put("input", parsedInput);
                contentBlocks.add(block);
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", "msg_" + requestId);
        response.put("type", "message");
        response.put("role", "assistant");
        response.put("model", model);
        response.put("content", contentBlocks);
        response.put("stop_reason", mapStopReason(finishReason, toolCalls.isArray() && !toolCalls.isEmpty()));
        response.put("stop_sequence", null);
        response.put("usage", anthropicUsage(usage.prompt(), usage.completion(), usage.cached()));
        return json.writeValueAsBytes(response);
    }

    public SseTranslator newSseTranslator(String requestId, String model) {
        return new SseTranslator(json, requestId, model);
    }

    static String mapStopReason(String openAiReason, boolean hasToolCalls) {
        if ("tool_calls".equals(openAiReason) || (openAiReason == null && hasToolCalls)) {
            return "tool_use";
        }
        if ("length".equals(openAiReason)) {
            return "max_tokens";
        }
        return "end_turn";
    }

    static Map<String, Object> anthropicUsage(int prompt, int completion, int cached) {
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("input_tokens", Math.max(0, prompt - cached));
        if (cached > 0) {
            u.put("cache_read_input_tokens", cached);
        }
        u.put("output_tokens", Math.max(0, completion));
        return u;
    }

    private JsonNode parseToolArgs(String raw) {
        if (raw == null || raw.isBlank()) {
            return json.createObjectNode();
        }
        try {
            JsonNode node = json.readTree(raw);
            return node != null && node.isObject() ? node : json.createObjectNode().set("value", node);
        } catch (JsonProcessingException invalid) {
            return json.createObjectNode().put("_raw", raw);
        }
    }

    /**
     * 确定性 SSE 状态机：将 OpenAI chat.completion.chunk 序列翻译为 Anthropic Messages SSE 事件流。
     */
    public static final class SseTranslator {
        private final ObjectMapper json;
        private final String messageId;
        private final String model;
        private boolean messageStarted;
        private boolean finished;
        private int nextBlockIndex;
        private Integer openBlockIndex;
        private String openBlockType; // "text" | "tool_use"
        private Integer activeToolIndex;
        private boolean sawToolCall;
        private String stopReason;

        SseTranslator(ObjectMapper json, String requestId, String model) {
            this.json = json;
            this.messageId = "msg_" + requestId;
            this.model = model;
        }

        public List<byte[]> onChunk(JsonNode chunk) throws JsonProcessingException {
            var events = new ArrayList<byte[]>();
            ensureMessageStarted(events);

            JsonNode choice = chunk.path("choices").path(0);
            if (choice.isObject()) {
                JsonNode delta = choice.path("delta");
                if (delta.isObject()) {
                    String text = delta.path("content").asText("");
                    if (!text.isEmpty()) {
                        ensureTextBlock(events);
                        var textDelta = new LinkedHashMap<String, Object>();
                        textDelta.put("type", "text_delta");
                        textDelta.put("text", text);
                        var evt = new LinkedHashMap<String, Object>();
                        evt.put("type", "content_block_delta");
                        evt.put("index", openBlockIndex);
                        evt.put("delta", textDelta);
                        events.add(sse("content_block_delta", evt));
                    }
                    JsonNode toolCalls = delta.path("tool_calls");
                    if (toolCalls.isArray()) {
                        for (JsonNode tc : toolCalls) {
                            int idx = tc.path("index").asInt(0);
                            String id = tc.path("id").asText("");
                            String name = tc.path("function").path("name").asText("");
                            String partialArgs = tc.path("function").path("arguments").asText("");
                            if (!"tool_use".equals(openBlockType) || activeToolIndex == null || activeToolIndex != idx) {
                                closeCurrentBlock(events);
                                int blockIdx = nextBlockIndex++;
                                openBlockIndex = blockIdx;
                                openBlockType = "tool_use";
                                activeToolIndex = idx;
                                sawToolCall = true;
                                Map<String, Object> block = new LinkedHashMap<>();
                                block.put("type", "tool_use");
                                block.put("id", id.isEmpty() ? ("toolu_" + blockIdx) : id);
                                block.put("name", name);
                                block.put("input", Map.of());
                                Map<String, Object> startEvt = new LinkedHashMap<>();
                                startEvt.put("type", "content_block_start");
                                startEvt.put("index", blockIdx);
                                startEvt.put("content_block", block);
                                events.add(sse("content_block_start", startEvt));
                            }
                            if (!partialArgs.isEmpty()) {
                                Map<String, Object> jsonDelta = new LinkedHashMap<>();
                                jsonDelta.put("type", "input_json_delta");
                                jsonDelta.put("partial_json", partialArgs);
                                Map<String, Object> deltaEvt = new LinkedHashMap<>();
                                deltaEvt.put("type", "content_block_delta");
                                deltaEvt.put("index", openBlockIndex);
                                deltaEvt.put("delta", jsonDelta);
                                events.add(sse("content_block_delta", deltaEvt));
                            }
                        }
                    }
                }
                String reason = choice.path("finish_reason").asText(null);
                if (reason != null && !reason.isBlank()) {
                    this.stopReason = mapStopReason(reason, sawToolCall);
                }
            }
            return events;
        }

        public List<byte[]> onDone(RequestUsage usage) throws JsonProcessingException {
            var events = new ArrayList<byte[]>();
            if (finished) { return events; }
            finished = true;
            ensureMessageStarted(events);
            closeCurrentBlock(events);

            Map<String, Object> delta = new LinkedHashMap<>();
            delta.put("stop_reason", stopReason != null ? stopReason : (sawToolCall ? "tool_use" : "end_turn"));
            delta.put("stop_sequence", null);
            Map<String, Object> msgDelta = new LinkedHashMap<>();
            msgDelta.put("type", "message_delta");
            msgDelta.put("delta", delta);
            msgDelta.put("usage", anthropicUsage(usage.prompt(), usage.completion(), usage.cached()));
            events.add(sse("message_delta", msgDelta));
            events.add(sse("message_stop", Map.of("type", "message_stop")));
            return events;
        }

        private void ensureMessageStarted(List<byte[]> events) throws JsonProcessingException {
            if (messageStarted) { return; }
            messageStarted = true;
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("id", messageId);
            msg.put("type", "message");
            msg.put("role", "assistant");
            msg.put("content", List.of());
            msg.put("model", model);
            msg.put("stop_reason", null);
            msg.put("stop_sequence", null);
            msg.put("usage", Map.of("input_tokens", 0, "output_tokens", 0));
            events.add(sse("message_start", Map.of("type", "message_start", "message", msg)));
        }

        private void ensureTextBlock(List<byte[]> events) throws JsonProcessingException {
            if ("text".equals(openBlockType) && openBlockIndex != null) { return; }
            closeCurrentBlock(events);
            int idx = nextBlockIndex++;
            openBlockIndex = idx;
            openBlockType = "text";
            activeToolIndex = null;
            Map<String, Object> textBlock = new LinkedHashMap<>();
            textBlock.put("type", "text");
            textBlock.put("text", "");
            Map<String, Object> startEvt = new LinkedHashMap<>();
            startEvt.put("type", "content_block_start");
            startEvt.put("index", idx);
            startEvt.put("content_block", textBlock);
            events.add(sse("content_block_start", startEvt));
        }

        private void closeCurrentBlock(List<byte[]> events) throws JsonProcessingException {
            if (openBlockIndex == null) { return; }
            Map<String, Object> stopEvt = new LinkedHashMap<>();
            stopEvt.put("type", "content_block_stop");
            stopEvt.put("index", openBlockIndex);
            events.add(sse("content_block_stop", stopEvt));
            openBlockIndex = null;
            openBlockType = null;
            activeToolIndex = null;
        }

        private byte[] sse(String eventName, Object payload) throws JsonProcessingException {
            String frame = "event: " + eventName + "\ndata: " + json.writeValueAsString(payload) + "\n\n";
            return frame.getBytes(StandardCharsets.UTF_8);
        }
    }
}
