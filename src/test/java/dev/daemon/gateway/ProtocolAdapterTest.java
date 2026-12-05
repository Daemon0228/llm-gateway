package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.config.GatewayProperties;
import dev.daemon.gateway.model.Channel;
import dev.daemon.gateway.model.ChatCompletionRequest;
import dev.daemon.gateway.model.ChatMessage;
import dev.daemon.gateway.model.TokenUsage;
import dev.daemon.gateway.protocol.DeepSeekAdapter;
import dev.daemon.gateway.protocol.MockUpstreamAdapter;
import dev.daemon.gateway.protocol.OpenAiAdapter;
import dev.daemon.gateway.protocol.StreamChunkListener;
import dev.daemon.gateway.protocol.UpstreamResult;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProtocolAdapterTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final GatewayProperties props = new GatewayProperties();

    @Test
    void deepSeekAndOpenAiUsageParsersMapCacheFieldsCorrectly() throws Exception {
        OpenAiAdapter openAi = new OpenAiAdapter(mapper, props);
        JsonNode oaiNode = mapper.readTree("""
                {"prompt_tokens": 500, "completion_tokens": 80, "prompt_tokens_details": {"cached_tokens": 300}}
                """);
        TokenUsage oaiUsage = openAi.extractUsage(oaiNode);
        assertEquals(500, oaiUsage.promptTokens());
        assertEquals(300, oaiUsage.cachedPromptTokens());
        assertEquals(80, oaiUsage.completionTokens());

        DeepSeekAdapter deepSeek = new DeepSeekAdapter(mapper, props);
        JsonNode dsNode = mapper.readTree("""
                {"prompt_cache_hit_tokens": 400, "prompt_cache_miss_tokens": 100, "completion_tokens": 60}
                """);
        TokenUsage dsUsage = deepSeek.extractUsage(dsNode);
        assertEquals(500, dsUsage.promptTokens());
        assertEquals(400, dsUsage.cachedPromptTokens());
        assertEquals(60, dsUsage.completionTokens());
    }

    @Test
    void mockAdapterSupportsSyncStreamAndMidStreamAbort() throws Exception {
        MockUpstreamAdapter mock = new MockUpstreamAdapter(mapper);
        ChatCompletionRequest req = new ChatCompletionRequest("mock-fast", List.of(new ChatMessage("user", "hi")), true, null, 64);

        Channel okCh = new Channel(1L, "ok", "MOCK", "mock://ok", "k", "mock-fast", 10, 100, 1, Instant.now());
        UpstreamResult syncRes = mock.invokeSync(okCh, req);
        assertEquals(200, syncRes.httpStatus());
        assertTrue(syncRes.usage().totalTokens() > 0);

        List<String> chunks = new ArrayList<>();
        AtomicReference<TokenUsage> usageRef = new AtomicReference<>();
        mock.invokeStream(okCh, req, new StreamChunkListener() {
            @Override
            public void onDataChunk(String sseDataJson) {
                chunks.add(sseDataJson);
            }

            @Override
            public void onUsage(TokenUsage usage) {
                usageRef.set(usage);
            }
        });
        assertTrue(chunks.size() >= 4);
        assertTrue(usageRef.get() != null && usageRef.get().completionTokens() > 0);

        Channel abortCh = new Channel(2L, "abort", "MOCK", "mock://stream-abort", "k", "mock-fast", 10, 100, 1, Instant.now());
        List<String> partialChunks = new ArrayList<>();
        assertThrows(GatewayException.class, () -> mock.invokeStream(abortCh, req, new StreamChunkListener() {
            @Override
            public void onDataChunk(String sseDataJson) {
                partialChunks.add(sseDataJson);
            }

            @Override
            public void onUsage(TokenUsage usage) {
            }
        }));
        assertEquals(2, partialChunks.size());
    }
}
