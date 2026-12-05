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
        if (envelope.path("usage").isObject()) {
            JsonNode usage = envelope.path("usage");
            prompt = Math.max(0, usage.path("prompt_tokens").asInt());
            completion = Math.max(0, usage.path("completion_tokens").asInt());
            cached = Math.max(0, usage.path("prompt_tokens_details").path("cached_tokens").asInt(
                    usage.path("prompt_cache_hit_tokens").asInt()));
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

    boolean estimateIfMissing(ChatRequest request, TokenEstimator estimator) {
        if (received) { return false; }
        prompt = estimator.count(request.model(), request.body().path("messages").toString());
        completion = estimator.count(request.model(), output.toString());
        return true;
    }

    int prompt() { return prompt; }
    int completion() { return completion; }
    int cached() { return cached; }
    Integer ttft() { return ttft; }

    static int elapsed(long started) { return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - started) / 1_000_000); }
}
