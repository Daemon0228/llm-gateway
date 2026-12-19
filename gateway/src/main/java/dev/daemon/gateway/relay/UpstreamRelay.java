package dev.daemon.gateway.relay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.config.GatewayException;
import io.micrometer.tracing.Span;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;

@Component
final class UpstreamRelay {
    private final UpstreamClient upstream;
    private final ObjectMapper json;
    private final AnthropicProtocolAdapter anthropic;

    UpstreamRelay(UpstreamClient upstream, ObjectMapper json, AnthropicProtocolAdapter anthropic) {
        this.upstream = upstream;
        this.json = json;
        this.anthropic = anthropic;
    }

    void exchange(Channel channel, ChatRequest request, String requestId, String attemptId, Span attemptSpan,
                  Duration timeout, RelayCancellation cancellation, RelayCancellation.Attempt attempt,
                  RelayTarget target, RequestUsage usage, AttemptCapture capture)
            throws IOException, InterruptedException {
        var result = upstream.open(channel, request, requestId, attemptId, attemptSpan, timeout);
        attempt.attach(result.body());
        int status = result.statusCode();
        capture.recordResponseHeaders(status, result.headers());
        if (status != 200) {
            String retryAfter = status == 429 ? result.headers().firstValue("Retry-After")
                    .filter(value -> value.matches("[0-9]+")).orElse("1") : null;
            throw new Rejected(status, retryAfter);
        }
        if (request.stream()) {
            String type = result.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
            if (!type.equalsIgnoreCase("text/event-stream")) {
                throw protocol("The upstream service did not return an SSE stream");
            }
            stream(result.body(), request, requestId, usage, capture, target, cancellation, attempt);
        } else {
            byte[] body = target.batch() ? result.body().readNBytes(1048577) : result.body().readAllBytes();
            if (target.batch() && body.length > 1048576) {
                throw new GatewayException(413, "batch_result_too_large", "Batch result exceeds 1 MiB");
            }
            JsonNode envelope;
            try {
                envelope = json.readTree(body);
            } catch (IOException invalid) {
                throw protocol("The upstream service returned an invalid response");
            }
            if (envelope == null || !envelope.path("choices").isArray()) {
                throw protocol("The upstream service returned an invalid response");
            }
            capture.recordBodyIdIfAbsent(envelope);
            // 只有取得下游写入资格的响应才能进入账单用量。
            attempt.beginWriting();
            usage.accept(envelope, false);
            capture.recordFirstTokenIfAbsent();
            capture.recordUsage(usage.prompt(), usage.completion(), usage.cached());
            byte[] outgoing = target.anthropic()
                    ? anthropic.fromOpenAiResponse(envelope, requestId, request.model(), usage)
                    : body;
            target.json();
            write(target.output(), outgoing, cancellation);
        }
    }

    private void stream(InputStream input, ChatRequest request, String requestId, RequestUsage usage,
                        AttemptCapture capture, RelayTarget target, RelayCancellation cancellation,
                        RelayCancellation.Attempt attempt) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        var sseTranslator = target.anthropic() ? anthropic.newSseTranslator(requestId, request.model()) : null;
        OutputStream output = target.output();
        HttpServletResponse response = target.response();
        String line;
        while ((line = reader.readLine()) != null) {
            boolean done = false;
            JsonNode chunk = null;
            if (line.startsWith("data:")) {
                String payload = line.substring(5).strip();
                done = payload.equals("[DONE]");
                if (!done && !payload.isEmpty()) {
                    try {
                        chunk = json.readTree(payload);
                        if (chunk == null || !chunk.isObject() || chunk.hasNonNull("error")) {
                            throw protocol("The upstream service returned an invalid SSE event");
                        }
                    } catch (JsonProcessingException invalid) {
                        throw protocol("The upstream service returned an invalid SSE event");
                    }
                }
            }
            if (!attempt.startedWriting()) {
                attempt.beginWriting();
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setContentType("text/event-stream");
                response.setHeader("X-Accel-Buffering", "no");
                response.setHeader("Cache-Control", "no-cache");
            }
            if (chunk != null) {
                capture.recordBodyIdIfAbsent(chunk);
                boolean hadOutput = usage.hasOutput();
                usage.accept(chunk, true);
                if (!hadOutput && usage.hasOutput()) {
                    capture.recordFirstTokenIfAbsent();
                }
                capture.recordUsage(usage.prompt(), usage.completion(), usage.cached());
            }
            if (sseTranslator != null) {
                if (chunk != null) {
                    for (byte[] event : sseTranslator.onChunk(chunk)) {
                        write(output, event, cancellation);
                    }
                }
                if (done) {
                    for (byte[] event : sseTranslator.onDone(usage)) {
                        write(output, event, cancellation);
                    }
                    return;
                }
            } else {
                write(output, (line + (done ? "\n\n" : "\n")).getBytes(StandardCharsets.UTF_8), cancellation);
                if (done) { return; }
            }
        }
        throw new IOException("Upstream stream ended without a completion marker");
    }

    private GatewayException protocol(String message) { return new GatewayException(502, "upstream_protocol", message); }

    private void write(OutputStream output, byte[] bytes, RelayCancellation cancellation) throws IOException {
        try {
            output.write(bytes);
            output.flush();
        } catch (IOException disconnected) {
            cancellation.cancel("client_abort");
            throw disconnected;
        }
    }

    static final class Rejected extends GatewayException {
        private final int upstreamStatus;
        private final String retryAfter;
        private final boolean retryable;

        Rejected(int upstreamStatus, String retryAfter) {
            super(Set.of(400, 401, 403, 429).contains(upstreamStatus) ? upstreamStatus : 502,
                    "upstream_error", "The upstream service rejected or failed the request");
            this.upstreamStatus = upstreamStatus;
            this.retryAfter = retryAfter;
            retryable = upstreamStatus == 429 || upstreamStatus >= 500 && upstreamStatus < 600;
        }

        int upstreamStatus() { return upstreamStatus; }
        String retryAfter() { return retryAfter; }
        boolean retryable() { return retryable; }
    }
}
