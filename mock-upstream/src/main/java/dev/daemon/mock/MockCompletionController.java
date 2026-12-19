package dev.daemon.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@RestController
public class MockCompletionController {
    private static final List<String> PIECES = List.of("Hello", " from", " the", " mock", " upstream.");
    private final MockSettings settings;
    private final ObjectMapper json;
    private final MockActivity activity;
    private final String expectedAuthorization;

    public MockCompletionController(MockSettings settings, ObjectMapper json, MockActivity activity) {
        this.settings = settings;
        this.json = json;
        this.activity = activity;
        String key = System.getenv("MOCK_UPSTREAM_API_KEY");
        this.expectedAuthorization = key == null || key.isBlank() ? null : "Bearer " + key;
    }

    @PostMapping("/v1/chat/completions")
    public ResponseEntity<StreamingResponseBody> complete(@RequestBody JsonNode request,
            @RequestHeader(value = "Authorization", required = false) String authorization) throws InterruptedException {
        if (expectedAuthorization != null && (authorization == null || !MessageDigest.isEqual(
                expectedAuthorization.getBytes(StandardCharsets.UTF_8), authorization.getBytes(StandardCharsets.UTF_8)))) {
            return jsonResponse(401, Map.of("error", Map.of("message", "Mock authorization failed",
                    "type", "invalid_request_error", "code", "invalid_api_key")));
        }
        Thread.sleep(settings.delayMs());
        if (ThreadLocalRandom.current().nextDouble() < settings.errorRate()) {
            activity.failed();
            return jsonResponse(503, Map.of("error", Map.of(
                    "message", "Configured mock failure", "type", "server_error", "code", "mock_failure")));
        }
        String model = request.path("model").asText("mock-model");
        String id = "chatcmpl-" + UUID.randomUUID();
        long created = Instant.now().getEpochSecond();
        if (!request.path("stream").asBoolean(false)) {
            Map<String, Object> response = envelope(id, created, model, false);
            response.put("choices", List.of(Map.of("index", 0, "message", Map.of(
                    "role", "assistant", "content", IntStream.range(0, settings.streamChunks())
                            .mapToObj(index -> PIECES.get(index % PIECES.size())).collect(Collectors.joining())), "finish_reason", "stop")));
            if (!settings.omitUsage()) { response.put("usage", usage()); }
            return ResponseEntity.status(200).contentType(MediaType.APPLICATION_JSON)
                    .header("X-Request-Id", id)
                    .body(output -> output.write(json.writeValueAsBytes(response)));
        }

        boolean includeUsage = request.path("stream_options").path("include_usage").asBoolean(false);
        StreamingResponseBody stream = output -> {
            activity.opened();
            boolean finished = false;
            try {
                for (int index = 0; index < settings.streamChunks(); index++) {
                    String piece = PIECES.get(index % PIECES.size());
                    Thread.sleep(settings.streamIntervalMs());
                    Map<String, Object> choice = new LinkedHashMap<>();
                    choice.put("index", 0);
                    choice.put("delta", index == 0 ? Map.of("role", "assistant", "content", piece) : Map.of("content", piece));
                    choice.put("finish_reason", null);
                    Map<String, Object> chunk = envelope(id, created, model, true);
                    chunk.put("choices", List.of(choice));
                    writeEvent(output, chunk);
                }
                Map<String, Object> end = envelope(id, created, model, true);
                end.put("choices", List.of(Map.of("index", 0, "delta", Map.of(), "finish_reason", "stop")));
                writeEvent(output, end);
                if (includeUsage && !settings.omitUsage()) {
                    Map<String, Object> chunk = envelope(id, created, model, true);
                    chunk.put("choices", List.of());
                    chunk.put("usage", usage());
                    writeEvent(output, chunk);
                }
                output.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
                finished = true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Mock stream interrupted", interrupted);
            } finally {
                activity.closed(finished);
            }
        };
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header("X-Request-Id", id)
                .header("X-Accel-Buffering", "no").body(stream);
    }

    private Map<String, Object> envelope(String id, long created, String model, boolean stream) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id);
        value.put("object", stream ? "chat.completion.chunk" : "chat.completion");
        value.put("created", created);
        value.put("model", model);
        return value;
    }

    private ResponseEntity<StreamingResponseBody> jsonResponse(int status, Object value) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(output -> output.write(json.writeValueAsBytes(value)));
    }

    private Map<String, Integer> usage() {
        // 固定合成用量使测试可重复；不把 mock 的分片数量冒充真实模型的分词结果。
        return Map.of("prompt_tokens", 3, "completion_tokens", settings.streamChunks(), "total_tokens", 3 + settings.streamChunks());
    }

    private void writeEvent(OutputStream output, Object value) throws IOException {
        output.write(("data: " + json.writeValueAsString(value) + "\n\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }
}
