package dev.daemon.gateway.relay;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.http.HttpHeaders;
import java.util.List;

final class AttemptCapture {
    private static final List<String> REQUEST_ID_HEADERS = List.of(
            "x-request-id", "openai-request-id", "anthropic-request-id", "request-id");

    private final long startedNanos;
    private Integer httpStatus;
    private String upstreamRequestId;
    private Integer ttftMs;
    private int promptTokens;
    private int completionTokens;
    private int cachedTokens;

    AttemptCapture(long startedNanos) {
        this.startedNanos = startedNanos;
    }

    void recordResponseHeaders(int statusCode, HttpHeaders headers) {
        this.httpStatus = statusCode;
        if (headers == null) { return; }
        for (String name : REQUEST_ID_HEADERS) {
            var found = headers.firstValue(name).map(String::trim).filter(v -> !v.isEmpty());
            if (found.isPresent()) {
                this.upstreamRequestId = found.get();
                return;
            }
        }
    }

    void recordBodyIdIfAbsent(JsonNode envelope) {
        if (this.upstreamRequestId == null && envelope != null) {
            String id = envelope.path("id").asText("").trim();
            if (!id.isEmpty()) {
                this.upstreamRequestId = id;
            }
        }
    }

    void recordFirstTokenIfAbsent() {
        if (this.ttftMs == null) {
            this.ttftMs = RequestUsage.elapsed(startedNanos);
        }
    }

    void recordUsage(int prompt, int completion, int cached) {
        this.promptTokens = prompt;
        this.completionTokens = completion;
        this.cachedTokens = cached;
    }

    Integer httpStatus() { return httpStatus; }
    String upstreamRequestId() { return upstreamRequestId; }
    Integer ttftMs() { return ttftMs; }
    int promptTokens() { return promptTokens; }
    int completionTokens() { return completionTokens; }
    int cachedTokens() { return cachedTokens; }
    int elapsedMs() { return RequestUsage.elapsed(startedNanos); }
}
