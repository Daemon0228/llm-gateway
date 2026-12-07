package dev.daemon.gateway.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.relay.ChatRequest;
import dev.daemon.gateway.relay.TokenEstimator;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PriceServiceTest {
    @Test
    void roundsOnceAndDiscountsOnlyCachedInput() {
        var price = new ModelPrice(800_000, 300_000, 100_000L);
        assertEquals(1, price.cost(1, 1, 1));
        assertEquals(6, price.cost(10, 2, 5));
        assertEquals(9, new ModelPrice(800_000, 300_000, null).cost(10, 2, 5));
        assertEquals(0, price.cost(0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> price.cost(1, 2, 3));
    }

    @Test
    void supportsLargeRatesAndRejectsOverflow() {
        var price = new ModelPrice(Long.MAX_VALUE, 1_000_000, null);
        assertEquals(Long.MAX_VALUE, price.cost(1_000_000, 0, 0));
        assertThrows(ArithmeticException.class, () -> price.cost(1_000_000, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new ModelPrice(1, -1, null));
    }

    @Test
    void quotesModelDefaultsExplicitLimitsAndMultipleChoices() throws Exception {
        var price = new ModelPrice(1_000_000, 2_000_000, null);
        var service = new PriceService(model -> price, new TokenEstimator(),
                new PriceService.Limits(1024, Map.of("mock", 20)));
        var request = ChatRequest.parse(new ObjectMapper().readTree("""
                {"model":"mock","messages":[{"role":"user","content":"hello"}]}
                """));
        var quote = service.quote(request);
        assertEquals(quote.estimatedPrompt() + 40L, quote.pre());
        assertEquals(quote.estimatedPrompt() + 20L, quote.estimatedTokens());
        request.body().put("max_tokens", 7).put("n", 2);
        assertEquals(quote.estimatedPrompt() + 28L, service.quote(request).pre());
        assertEquals(quote.estimatedPrompt() + 14L, service.quote(request).estimatedTokens());
        request.body().remove("max_tokens");
        request.body().put("max_completion_tokens", 3);
        assertEquals(quote.estimatedPrompt() + 12L, service.quote(request).pre());
        request.body().put("n", 0);
        assertEquals(400, assertThrows(GatewayException.class, () -> service.quote(request)).status());
    }

    @Test
    void cachesConfiguredPriceAndReloadsOnInvalidationOrExpiry() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var current = new java.util.concurrent.atomic.AtomicReference<>(new ModelPrice(1_000_000, 2_000_000, null));
        var nanos = new java.util.concurrent.atomic.AtomicLong(1_000L);
        var service = new PriceService(model -> {
            calls.incrementAndGet();
            return current.get();
        }, new TokenEstimator(), new PriceService.Limits(10, Map.of()), nanos::get);
        var request = ChatRequest.parse(new ObjectMapper().readTree("""
                {"model":"mock","messages":[{"role":"user","content":"hi"}]}
                """));

        long first = service.quote(request).pre();
        assertEquals(first, service.quote(request).pre());
        assertEquals(1, calls.get());

        current.set(new ModelPrice(1_000_000, 5_000_000, null));
        assertEquals(first, service.quote(request).pre());
        assertEquals(1, calls.get());

        service.invalidate("mock");
        long updated = service.quote(request).pre();
        assertTrue(updated > first);
        assertEquals(2, calls.get());

        nanos.addAndGet(java.time.Duration.ofSeconds(31).toNanos());
        service.quote(request);
        assertEquals(3, calls.get());
    }
}
