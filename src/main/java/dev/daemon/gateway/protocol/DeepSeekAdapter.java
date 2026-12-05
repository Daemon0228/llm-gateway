package dev.daemon.gateway.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayProperties;
import dev.daemon.gateway.model.TokenUsage;
import org.springframework.stereotype.Component;

/**
 * DeepSeek protocol adapter mapping DeepSeek-specific prompt_cache_hit_tokens / prompt_cache_miss_tokens
 * into the unified TokenUsage model.
 */
@Component
public class DeepSeekAdapter extends OpenAiAdapter {

    public DeepSeekAdapter(ObjectMapper objectMapper, GatewayProperties properties) {
        super(objectMapper, properties);
    }

    @Override
    public boolean supports(String providerType) {
        return "DEEPSEEK".equalsIgnoreCase(providerType);
    }

    @Override
    public TokenUsage extractUsage(JsonNode usageNode) {
        if (usageNode == null || usageNode.isNull()) {
            return TokenUsage.ZERO;
        }
        int cacheHit = usageNode.path("prompt_cache_hit_tokens").asInt(0);
        int cacheMiss = usageNode.path("prompt_cache_miss_tokens").asInt(0);
        int prompt = usageNode.has("prompt_tokens")
                ? usageNode.path("prompt_tokens").asInt(cacheHit + cacheMiss)
                : (cacheHit + cacheMiss);
        int completion = usageNode.path("completion_tokens").asInt(0);
        return new TokenUsage(prompt, cacheHit, 0, completion);
    }
}
