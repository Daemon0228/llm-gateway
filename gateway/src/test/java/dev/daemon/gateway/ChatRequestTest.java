package dev.daemon.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.relay.ChatRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChatRequestTest {
    @Test
    void preservesToolDefinitionsAndExtraOptionsWhileRequestingUsage() throws Exception {
        var body = new ObjectMapper().readTree("""
                {"model":"mock-model","messages":[{"role":"user","content":"hello"}],"stream":true,
                 "temperature":0.2,"max_tokens":16,"parallel_tool_calls":false,
                 "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}],
                 "stream_options":{"include_usage":false,"include_obfuscation":false}}
                """);
        var upstream = ChatRequest.parse(body).upstreamBody();
        assertEquals(body.path("tools"), upstream.path("tools"));
        assertEquals(body.path("temperature"), upstream.path("temperature"));
        assertEquals(body.path("max_tokens"), upstream.path("max_tokens"));
        assertFalse(upstream.path("parallel_tool_calls").asBoolean());
        assertFalse(upstream.path("stream_options").path("include_obfuscation").asBoolean());
        assertTrue(upstream.path("stream_options").path("include_usage").asBoolean());
        assertFalse(body.path("stream_options").path("include_usage").asBoolean());
    }
}
