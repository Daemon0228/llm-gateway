package dev.daemon.gateway.billing;

import com.fasterxml.jackson.databind.JsonNode;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.relay.ChatRequest;
import dev.daemon.gateway.relay.TokenEstimator;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
@EnableConfigurationProperties(PriceService.Limits.class)
public class PriceService {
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

    private final PriceMapper prices;
    private final TokenEstimator estimator;
    private final Limits limits;

    public PriceService(PriceMapper prices, TokenEstimator estimator, Limits limits) {
        this.prices = prices;
        this.estimator = estimator;
        this.limits = limits;
    }

    public Quote quote(ChatRequest request) {
        var body = request.body();
        int fallback = limits.modelMaxTokens().getOrDefault(request.model(), limits.defaultMaxTokens());
        int max = positive(body, "max_completion_tokens", positive(body, "max_tokens", fallback));
        int choices = positive(body, "n", 1);
        var price = prices.find(request.model());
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

    private int positive(JsonNode body, String field, int fallback) {
        if (!body.hasNonNull(field)) { return fallback; }
        var value = body.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() <= 0) {
            throw new GatewayException(400, "invalid_request", field + " must be a positive integer");
        }
        return value.intValue();
    }
}
