package dev.daemon.gateway.model;

public record TokenUsage(
        int promptTokens,
        int cachedPromptTokens,
        int cacheWriteTokens,
        int completionTokens
) {
    public static final TokenUsage ZERO = new TokenUsage(0, 0, 0, 0);

    public TokenUsage {
        promptTokens = Math.max(0, promptTokens);
        cachedPromptTokens = Math.max(0, Math.min(cachedPromptTokens, promptTokens));
        cacheWriteTokens = Math.max(0, cacheWriteTokens);
        completionTokens = Math.max(0, completionTokens);
    }

    public int totalTokens() {
        return promptTokens + completionTokens;
    }
}
