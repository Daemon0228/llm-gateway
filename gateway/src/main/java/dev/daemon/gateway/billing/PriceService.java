package dev.daemon.gateway.billing;

import com.fasterxml.jackson.databind.JsonNode;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.relay.ChatRequest;
import dev.daemon.gateway.relay.TokenEstimator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

@Service
@EnableConfigurationProperties(PriceService.Limits.class)
public class PriceService {
    private static final long CACHE_TTL_NANOS = Duration.ofSeconds(30).toNanos();

    @ConfigurationProperties("gateway.billing")
    public record Limits(int defaultMaxTokens, Map<String, Integer> modelMaxTokens) {
        public Limits {
            modelMaxTokens = modelMaxTokens == null ? Map.of() : Map.copyOf(modelMaxTokens);
            if (defaultMaxTokens <= 0 || modelMaxTokens.values().stream().anyMatch(n -> n <= 0)) {
                throw new IllegalArgumentException("Invalid model output limit");
            }
        }
    }

    public record Quote(ModelPrice price, int estimatedPrompt, int estimatedCompletion, long pre) {
        public long estimatedTokens() { return (long) estimatedPrompt + estimatedCompletion; }
    }

    private record CachedPrice(long loadedAt, long revision, ModelPrice price) { }

    private final PriceMapper prices;
    private final TokenEstimator estimator;
    private final Limits limits;
    private final LongSupplier time;
    private final ConcurrentHashMap<String, CachedPrice> cache = new ConcurrentHashMap<>();
    private final AtomicLong revision = new AtomicLong();

    @Autowired
    public PriceService(PriceMapper prices, TokenEstimator estimator, Limits limits) {
        this(prices, estimator, limits, System::nanoTime);
    }

    PriceService(PriceMapper prices, TokenEstimator estimator, Limits limits, LongSupplier time) {
        this.prices = prices;
        this.estimator = estimator;
        this.limits = limits;
        this.time = time;
    }

    public Quote quote(ChatRequest request) {
        var body = request.body();
        int fallback = limits.modelMaxTokens().getOrDefault(request.model(), limits.defaultMaxTokens());
        int max = positive(body, "max_completion_tokens", positive(body, "max_tokens", fallback));
        int choices = positive(body, "n", 1);
        var price = lookupPrice(request.model());
        if (price == null) { throw new GatewayException(503, "price_unavailable", "Model price is unavailable"); }
        try {
            int prompt = estimator.count(request.model(), body.path("messages").toString());
            if (body.hasNonNull("tools")) {
                prompt = Math.addExact(prompt, estimator.count(request.model(), body.get("tools").toString()));
            }
            // 同一请求保留预扣时的价格，避免流式输出期间调价改变结算依据。
            int completion = Math.multiplyExact(max, choices);
            return new Quote(price, prompt, completion, price.cost(prompt, completion, 0));
        } catch (ArithmeticException overflow) {
            throw new GatewayException(400, "invalid_request", "Requested usage exceeds the billing range");
        }
    }

    public void invalidate(String model) {
        revision.incrementAndGet();
        if (model != null) {
            cache.remove(model);
        } else {
            cache.clear();
        }
    }

    public boolean isKnownModel(String model) {
        if (model == null || model.isBlank() || model.length() > 64) { return false; }
        return lookupPrice(model) != null;
    }

    private ModelPrice lookupPrice(String model) {
        long now = time.getAsLong();
        long snapshot = revision.get();
        var cached = cache.get(model);
        if (cached != null && cached.revision() == snapshot && now - cached.loadedAt() < CACHE_TTL_NANOS) {
            return cached.price();
        }
        // 只缓存非空价格，新上架模型首次调用即可命中数据库，无需等待空值过期。
        var loaded = prices.find(model);
        if (loaded != null) {
            cache.put(model, new CachedPrice(now, snapshot, loaded));
        }
        return loaded;
    }

    @Scheduled(fixedDelay = 30000)
    void evictExpiredPrices() {
        long now = time.getAsLong();
        cache.entrySet().removeIf(entry -> now - entry.getValue().loadedAt() >= CACHE_TTL_NANOS);
    }

    private int positive(JsonNode body, String field, int fallback) {
        if (!body.hasNonNull(field)) { return fallback; }
        var value = body.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() <= 0) {
            throw new GatewayException(400, "invalid_request", field + " must be a positive integer");
        }
        return value.intValue();
    }
}
