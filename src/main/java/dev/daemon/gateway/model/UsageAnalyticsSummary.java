package dev.daemon.gateway.model;

import java.util.List;

public record UsageAnalyticsSummary(
        long userId,
        long totalCalls,
        long totalPromptTokens,
        long totalCachedPromptTokens,
        long totalCompletionTokens,
        long totalCostQuota,
        double cacheHitRate,
        List<ModelBreakdown> byModel
) {
    public record ModelBreakdown(
            String model,
            long calls,
            long promptTokens,
            long cachedPromptTokens,
            long completionTokens,
            long costQuota
    ) {
    }
}
