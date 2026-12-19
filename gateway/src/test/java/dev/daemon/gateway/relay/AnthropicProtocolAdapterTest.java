package dev.daemon.gateway.relay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnthropicProtocolAdapterTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AnthropicProtocolAdapter adapter = new AnthropicProtocolAdapter(json);

    @Test
    void convertsSystemBlocksMultiTurnToolUseAndToolResultIntoOpenAiChatRequest() throws Exception {
        JsonNode anthropicReq = json.readTree("""
                {
                  "model": "claude-sonnet",
                  "max_tokens": 512,
                  "temperature": 0.2,
                  "stop_sequences": ["END"],
                  "system": [{"type": "text", "text": "You are a coding assistant."}],
                  "tools": [{
                    "name": "read_file",
                    "description": "Read a file",
                    "input_schema": {"type": "object", "properties": {"path": {"type": "string"}}, "required": ["path"]}
                  }],
                  "tool_choice": {"type": "tool", "name": "read_file"},
                  "messages": [
                    {"role": "user", "content": "Open README"},
                    {"role": "assistant", "content": [
                      {"type": "text", "text": "Reading README."},
                      {"type": "tool_use", "id": "toolu_1", "name": "read_file", "input": {"path": "README.md"}}
                    ]},
                    {"role": "user", "content": [
                      {"type": "tool_result", "tool_use_id": "toolu_1", "content": [{"type": "text", "text": "# Hello"}]},
                      {"type": "text", "text": "Summarize it."}
                    ]}
                  ]
                }
                """);

        ChatRequest chat = adapter.toChatRequest(anthropicReq);
        assertEquals("claude-sonnet", chat.model());
        assertFalse(chat.stream());

        JsonNode body = chat.upstreamBody();
        assertEquals(512, body.path("max_tokens").asInt());
        assertEquals("END", body.path("stop").path(0).asText());
        assertEquals("function", body.path("tool_choice").path("type").asText());
        assertEquals("read_file", body.path("tool_choice").path("function").path("name").asText());
        assertEquals("read_file", body.path("tools").path(0).path("function").path("name").asText());

        JsonNode msgs = body.path("messages");
        assertEquals(5, msgs.size());
        assertEquals("system", msgs.get(0).path("role").asText());
        assertEquals("You are a coding assistant.", msgs.get(0).path("content").asText());
        assertEquals("user", msgs.get(1).path("role").asText());
        assertEquals("assistant", msgs.get(2).path("role").asText());
        assertEquals("toolu_1", msgs.get(2).path("tool_calls").path(0).path("id").asText());
        assertEquals("{\"path\":\"README.md\"}", msgs.get(2).path("tool_calls").path(0).path("function").path("arguments").asText());
        assertEquals("tool", msgs.get(3).path("role").asText());
        assertEquals("toolu_1", msgs.get(3).path("tool_call_id").asText());
        assertEquals("# Hello", msgs.get(3).path("content").asText());
        assertEquals("user", msgs.get(4).path("role").asText());
        assertEquals("Summarize it.", msgs.get(4).path("content").asText());
    }

    @Test
    void translatesMixedTextAndParallelToolCallStreamWithUsageIntoAnthropicSseSequence() throws Exception {
        var translator = adapter.newSseTranslator("0123456789abcdef0123456789abcdef", "claude-sonnet");
        var usage = new RequestUsage(System.nanoTime());
        List<String> frames = new ArrayList<>();

        List<String> chunks = List.of(
                """
                {"id":"chatcmpl-1","choices":[{"index":0,"delta":{"role":"assistant","content":"Let me check."},"finish_reason":null}]}
                """,
                """
                {"id":"chatcmpl-1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":"}}]},"finish_reason":null}]}
                """,
                """
                {"id":"chatcmpl-1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"a.txt\\"}"}}]},"finish_reason":null}]}
                """,
                """
                {"id":"chatcmpl-1","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_b","type":"function","function":{"name":"list_dir","arguments":"{}"}}]},"finish_reason":null}]}
                """,
                """
                {"id":"chatcmpl-1","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}
                """,
                """
                {"id":"chatcmpl-1","choices":[],"usage":{"prompt_tokens":100,"completion_tokens":25,"prompt_tokens_details":{"cached_tokens":40}}}
                """
        );

        for (String raw : chunks) {
            JsonNode node = json.readTree(raw);
            usage.accept(node, true);
            for (byte[] frame : translator.onChunk(node)) {
                frames.add(new String(frame, StandardCharsets.UTF_8));
            }
        }
        for (byte[] frame : translator.onDone(usage)) {
            frames.add(new String(frame, StandardCharsets.UTF_8));
        }

        List<String> eventNames = frames.stream()
                .map(f -> f.lines().findFirst().orElseThrow())
                .toList();
        assertEquals(List.of(
                "event: message_start",
                "event: content_block_start",
                "event: content_block_delta",
                "event: content_block_stop",
                "event: content_block_start",
                "event: content_block_delta",
                "event: content_block_delta",
                "event: content_block_stop",
                "event: content_block_start",
                "event: content_block_delta",
                "event: content_block_stop",
                "event: message_delta",
                "event: message_stop"
        ), eventNames);

        String messageDeltaFrame = frames.get(frames.size() - 2);
        String payload = messageDeltaFrame.lines().filter(l -> l.startsWith("data:")).findFirst().orElseThrow().substring(5).trim();
        JsonNode delta = json.readTree(payload);
        assertEquals("tool_use", delta.path("delta").path("stop_reason").asText());
        assertEquals(60, delta.path("usage").path("input_tokens").asInt());
        assertEquals(40, delta.path("usage").path("cache_read_input_tokens").asInt());
        assertEquals(25, delta.path("usage").path("output_tokens").asInt());
    }
}
