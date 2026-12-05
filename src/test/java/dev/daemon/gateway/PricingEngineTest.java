package dev.daemon.gateway;

import dev.daemon.gateway.model.ChatCompletionRequest;
import dev.daemon.gateway.model.ChatMessage;
import dev.daemon.gateway.model.TokenUsage;
import dev.daemon.gateway.pricing.PricingEngine;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PricingEngineTest {

    private final PricingEngine engine = new PricingEngine();

    @Test
    void standardAndPromptCachePricingUsesMicroUsdAccuracy() {
        // gpt-4o: input $2.50/1M, cached $1.25/1M, cache_write $2.50/1M, output $10.00/1M
        TokenUsage uncached = new TokenUsage(1000, 0, 0, 500);
        // 1000 * 2.5 + 500 * 10 = 2500 + 5000 = 7500 micro-USD
        assertEquals(7500L, engine.calculateCost("gpt-4o", uncached));

        TokenUsage cached = new TokenUsage(1000, 800, 0, 500);
        // 200 * 2.5 + 800 * 1.25 + 500 * 10 = 500 + 1000 + 5000 = 6500 micro-USD
        assertEquals(6500L, engine.calculateCost("gpt-4o", cached));

        TokenUsage cacheWrite = new TokenUsage(1000, 0, 400, 100);
        // 1000 * 2.5 + 400 * 2.5 + 100 * 10 = 2500 + 1000 + 1000 = 4500 micro-USD
        assertEquals(4500L, engine.calculateCost("gpt-4o", cacheWrite));
    }

    @Test
    void segmentedLongContextAppliesHigherTierRateAboveThreshold() {
        // gpt-4o threshold is 32_768; 40_000 uncached input tokens switches to $5.00 / 1M
        long cost = engine.calculateCost("gpt-4o", new TokenUsage(40_000, 0, 0, 0));
        assertEquals(200_000L, cost);
    }

    @Test
    void estimateUpperBoundCoversTypicalResponse() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "mock-fast",
                List.of(new ChatMessage("user", "Explain TCC billing with optimistic locks")),
                false,
                0.2,
                512
        );
        int promptEst = engine.estimatePromptTokens(req);
        long reserve = engine.estimateMaxQuota("mock-fast", promptEst, req.effectiveMaxTokens());
        assertTrue(promptEst >= 16);
        assertTrue(reserve > 0);
    }

    @Test
    void zeroAndUnknownModelFallbackAreDeterministic() {
        assertEquals(0L, engine.calculateCost("unknown-model", TokenUsage.ZERO));
        assertTrue(engine.calculateCost("unknown-model", new TokenUsage(100, 0, 0, 50)) > 0L);
    }
}
