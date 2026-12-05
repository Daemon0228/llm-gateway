package dev.daemon.gateway.protocol;

import dev.daemon.gateway.model.ChatCompletionResponse;
import dev.daemon.gateway.model.TokenUsage;

public record UpstreamResult(
        ChatCompletionResponse response,
        TokenUsage usage,
        int httpStatus
) {
}
