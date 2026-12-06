package dev.daemon.gateway.relay;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RequestUsageTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void readsOpenAiAndDeepSeekCacheHitsWithoutDoubleCounting() throws Exception {
        var usage = new RequestUsage(System.nanoTime());
        usage.accept(json.readTree("""
                {"usage":{"prompt_tokens":10,"completion_tokens":4,
                          "prompt_tokens_details":{"cached_tokens":6},"prompt_cache_hit_tokens":6}}
                """), true);
        assertEquals(6, usage.cached());
        usage.accept(json.readTree("""
                {"usage":{"prompt_tokens":10,"completion_tokens":4,"prompt_cache_hit_tokens":3}}
                """), false);
        assertEquals(3, usage.cached());
        assertEquals(10, usage.prompt());
        assertEquals(4, usage.completion());
    }

    @Test
    void incompleteUsageFallsBackToReceivedText() throws Exception {
        var usage = new RequestUsage(System.nanoTime());
        usage.accept(json.readTree("""
                {"usage":{},"choices":[{"delta":{"content":"hello"}}]}
                """), true);
        assertTrue(usage.estimateIfMissing("mock", 11, new TokenEstimator()));
        assertEquals(11, usage.prompt());
        assertEquals(1, usage.completion());
    }
}
