package dev.daemon.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"mock.delay-ms=0", "mock.stream-interval-ms=0"})
class MockUpstreamTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;

    @Test
    void servesHealthOverRealHttp() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                    .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("UP", json.readTree(response.body()).path("status").asText());
        }
    }

    @Test
    void returnsOpenAiJsonWithDeterministicUsage() throws Exception {
        var response = complete(false);
        assertEquals(200, response.statusCode());
        var body = json.readTree(response.body());
        assertEquals("chat.completion", body.path("object").asText());
        assertEquals("mock-model", body.path("model").asText());
        assertEquals("Hello from the mock upstream.", body.path("choices").get(0).path("message").path("content").asText());
        assertEquals(8, body.path("usage").path("total_tokens").asInt());
    }

    @Test
    void emitsSseChunksUsageAndDone() throws Exception {
        var response = complete(true);
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("content-type").orElseThrow().startsWith("text/event-stream"));
        assertTrue(response.body().contains("chat.completion.chunk"));
        assertTrue(response.body().contains("\"total_tokens\":8"));
        assertTrue(response.body().endsWith("data: [DONE]\n\n"));
    }

    private HttpResponse<String> complete(boolean stream) throws Exception {
        String body = """
                {"model":"mock-model","messages":[{"role":"user","content":"hello"}],
                 "stream":%s,"stream_options":{"include_usage":true}}
                """.formatted(stream);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/chat/completions"))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
