package dev.daemon.gateway.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record ChatCompletionRequest(
        String model,
        List<ChatMessage> messages,
        Boolean stream,
        Double temperature,
        @JsonProperty("max_tokens") Integer maxTokens
) {
    public boolean isStream() {
        return Boolean.TRUE.equals(stream);
    }

    public int effectiveMaxTokens() {
        return maxTokens != null && maxTokens > 0 ? maxTokens : 1024;
    }
}
