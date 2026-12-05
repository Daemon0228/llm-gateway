package dev.daemon.gateway.pricing;

import dev.daemon.gateway.model.ChatCompletionRequest;
import dev.daemon.gateway.model.ChatMessage;
import dev.daemon.gateway.model.TokenUsage;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * Deterministic micro-USD pricing engine supporting segmented long-context tiers
 * and Prompt Cache read discounts / write surcharges (inspired by New-API v0.13.0 & v1.0.0-rc.21).
 */
@Service
public class PricingEngine {

    private static final long ONE_MILLION = 1_000_000L;

    private static final ModelPricing DEFAULT_PRICING = new ModelPricing(
            "default",
            1_000_000L,   // $1.00 / 1M input
            32_768L,
            2_000_000L,   // $2.00 / 1M long-context input (>32k)
            250_000L,     // $0.25 / 1M cached read
            1_250_000L,   // $1.25 / 1M cache write
            4_000_000L    // $4.00 / 1M output
    );

    private final Map<String, ModelPricing> catalog = Map.of(
            "gpt-4o", new ModelPricing(
                    "gpt-4o",
                    2_500_000L,   // $2.50 / 1M
                    32_768L,
                    5_000_000L,   // $5.00 / 1M (>32k)
                    1_250_000L,   // $1.25 / 1M cached read
                    2_500_000L,
                    10_000_000L   // $10.00 / 1M output
            ),
            "gpt-4o-mini", new ModelPricing(
                    "gpt-4o-mini",
                    150_000L,     // $0.15 / 1M
                    32_768L,
                    300_000L,
                    75_000L,
                    150_000L,
                    600_000L
            ),
            "deepseek-chat", new ModelPricing(
                    "deepseek-chat",
                    280_000L,     // $0.28 / 1M miss
                    64_000L,
                    560_000L,
                    28_000L,      // $0.028 / 1M cache hit
                    350_000L,     // cache write
                    420_000L      // $0.42 / 1M output
            ),
            "deepseek-reasoner", new ModelPricing(
                    "deepseek-reasoner",
                    550_000L,
                    64_000L,
                    1_100_000L,
                    140_000L,
                    687_500L,
                    2_190_000L
            ),
            "mock-fast", new ModelPricing(
                    "mock-fast",
                    1_000_000L,
                    32_768L,
                    2_000_000L,
                    100_000L,
                    1_250_000L,
                    2_000_000L
            )
    );

    public ModelPricing getPricing(String model) {
        if (model == null) {
            return DEFAULT_PRICING;
        }
        return catalog.getOrDefault(model.trim(), DEFAULT_PRICING);
    }

    public long calculateCost(String model, TokenUsage usage) {
        if (usage == null) {
            return 0L;
        }
        ModelPricing p = getPricing(model);

        int uncachedInput = Math.max(0, usage.promptTokens() - usage.cachedPromptTokens());
        long inputRate = usage.promptTokens() > p.longContextThresholdTokens()
                ? p.longContextInputMicroPerMillion()
                : p.inputMicroPerMillion();

        long rawMicro =
                (long) uncachedInput * inputRate
                        + (long) usage.cachedPromptTokens() * p.cachedInputMicroPerMillion()
                        + (long) usage.cacheWriteTokens() * p.cacheWriteMicroPerMillion()
                        + (long) usage.completionTokens() * p.outputMicroPerMillion();

        if (rawMicro <= 0L) {
            return 0L;
        }
        // Ceiling division to micro-USD so non-zero usage never bills 0
        return (rawMicro + ONE_MILLION - 1L) / ONE_MILLION;
    }

    public long estimateMaxQuota(String model, int estimatedPromptTokens, int maxCompletionTokens) {
        ModelPricing p = getPricing(model);
        long inputRate = estimatedPromptTokens > p.longContextThresholdTokens()
                ? p.longContextInputMicroPerMillion()
                : p.inputMicroPerMillion();
        long rawMicro =
                (long) Math.max(1, estimatedPromptTokens) * inputRate
                        + (long) Math.max(1, maxCompletionTokens) * p.outputMicroPerMillion();
        return Math.max(1L, (rawMicro + ONE_MILLION - 1L) / ONE_MILLION);
    }

    public int estimatePromptTokens(ChatCompletionRequest request) {
        if (request == null || request.messages() == null || request.messages().isEmpty()) {
            return 16;
        }
        int chars = 0;
        for (ChatMessage msg : request.messages()) {
            if (msg != null && msg.content() != null) {
                chars += msg.content().length() + 12;
            }
        }
        // Conservative ~2 chars/token + message framing overhead
        return Math.max(16, (chars + 1) / 2);
    }
}
