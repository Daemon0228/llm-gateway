package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

// 仅由 CI 和 README 中的显式命令执行；常规 verify 使用独立的 Testcontainers 测试。
class ComposeSmokeCheck {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static Path root;
    private static HttpClient client;
    private static String gateway;
    private static String mock;
    private static String databasePassword;

    @BeforeAll
    static void awaitComposeServices() throws Exception {
        root = Path.of("").toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("docker-compose.yml"))) {
            root = root.getParent();
        }
        assertNotNull(root, "Run from the repository");
        Properties environment = new Properties();
        try (var reader = Files.newBufferedReader(root.resolve(".env"), StandardCharsets.UTF_8)) {
            environment.load(reader);
        }
        gateway = "http://127.0.0.1:" + port(environment, "GATEWAY_PORT", "18080");
        mock = "http://127.0.0.1:" + port(environment, "MOCK_PORT", "18081");
        databasePassword = System.getenv().getOrDefault("DB_PASSWORD", environment.getProperty("DB_PASSWORD"));
        assertNotNull(databasePassword, "Database credentials must be configured");
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        awaitHealth(gateway);
        awaitHealth(mock);
    }

    @AfterAll
    static void closeClient() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void fourComposeServicesAreRunning() throws Exception {
        String services = compose("ps", "--all", "--services", "--filter", "status=running");
        assertEquals(Set.of("mysql", "redis", "gateway", "mock-upstream"),
                new HashSet<>(Arrays.asList(services.split("\\R"))));
    }

    @Test
    void mysqlContainsFlywayMigration() throws Exception {
        assertEquals("1", compose("exec", "-T", "--env", "MYSQL_PWD", "mysql", "mysql",
                "--user=gateway", "--database=llm_gateway", "--skip-column-names", "--batch",
                "--execute=SELECT COUNT(*) FROM flyway_schema_history WHERE version=1 AND success=1;"));
    }

    @Test
    void realRedisResponds() throws Exception {
        assertEquals("PONG", compose("exec", "-T", "redis", "redis-cli", "ping"));
    }

    @Test
    void gatewayAndMockServeHttp() throws Exception {
        assertEquals("UP", get(gateway + "/actuator/health").path("status").asText());
        var request = HttpRequest.newBuilder(URI.create(mock + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"model":"mock-model","messages":[{"role":"user","content":"hello"}],"stream":false}
                        """)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var body = JSON.readTree(response.body());
        assertEquals("chat.completion", body.path("object").asText());
        assertEquals(8, body.path("usage").path("total_tokens").asInt());
    }

    private static String port(Properties environment, String key, String fallback) {
        return System.getenv().getOrDefault(key, environment.getProperty(key, fallback));
    }

    private static JsonNode get(String url) throws Exception {
        var response = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Health response status: " + response.statusCode());
        }
        return JSON.readTree(response.body());
    }

    private static void awaitHealth(String base) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        Exception lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                if (get(base + "/actuator/health").path("status").asText().equals("UP")) {
                    return;
                }
            } catch (Exception error) {
                lastError = error;
            }
            Thread.sleep(1000);
        }
        throw new IllegalStateException("Service did not become healthy: " + base, lastError);
    }

    private static String compose(String... arguments) throws Exception {
        var command = new java.util.ArrayList<>(Arrays.asList("docker", "compose"));
        command.addAll(Arrays.asList(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile());
        builder.environment().put("MYSQL_PWD", databasePassword);
        Process process = builder.start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Compose command timed out");
        }
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, process.exitValue(), stderr);
        return stdout;
    }
}
