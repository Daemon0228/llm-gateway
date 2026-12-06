package dev.daemon.gateway.relay;

import com.fasterxml.jackson.databind.JsonNode;

final class RequestUsage {
    private final StringBuilder output = new StringBuilder();
    private final long started;
    private boolean received;
    private int prompt;
    private int completion;
    private int cached;
    private Integer ttft;

    RequestUsage(long started) { this.started = started; }

    void accept(JsonNode envelope, boolean stream) {
        JsonNode usage = envelope.path("usage");
        if (validCount(usage.path("prompt_tokens")) && validCount(usage.path("completion_tokens"))) {
            prompt = usage.path("prompt_tokens").intValue();
            completion = usage.path("completion_tokens").intValue();
            var hits = usage.path("prompt_tokens_details").path("cached_tokens");
            if (!validCount(hits)) { hits = usage.path("prompt_cache_hit_tokens"); }
            cached = validCount(hits) && hits.intValue() <= prompt ? hits.intValue() : 0;
            received = true;
        }
        for (JsonNode choice : envelope.path("choices")) {
            JsonNode message = choice.path(stream ? "delta" : "message");
            append(message.path("content").asText(""));
            for (JsonNode call : message.path("tool_calls")) {
                append(call.path("function").path("arguments").asText(""));
            }
        }
    }

    private void append(String text) {
        if (!text.isEmpty()) {
            if (ttft == null) { ttft = elapsed(started); }
            output.append(text);
        }
    }

    private boolean validCount(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
    }

    boolean hasOutput() { return !output.isEmpty() || completion > 0; }

    boolean estimateIfMissing(String model, int estimatedPrompt, TokenEstimator estimator) {
        if (received) { return false; }
        prompt = estimatedPrompt;
        completion = estimator.count(model, output.toString());
        return true;
    }

    int prompt() { return prompt; }
    int completion() { return completion; }
    int cached() { return cached; }
    Integer ttft() { return ttft; }

    static int elapsed(long started) { return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - started) / 1_000_000); }
}
