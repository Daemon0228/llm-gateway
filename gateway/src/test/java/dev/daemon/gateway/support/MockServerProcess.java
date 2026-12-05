package dev.daemon.gateway.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class MockServerProcess implements AutoCloseable {
    private final Process process;
    private final String baseUrl;

    private MockServerProcess(Process process, int port) {
        this.process = process;
        this.baseUrl = "http://127.0.0.1:" + port;
    }

    public static MockServerProcess start(String label, String... configuration) throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("docker-compose.yml"))) { root = root.getParent(); }
        if (root == null) { throw new IllegalStateException("Repository root was not found"); }
        Path jar = root.resolve("mock-upstream/target/mock-upstream-0.1.0-SNAPSHOT.jar");
        if (!Files.exists(jar)) { throw new IllegalStateException("Package mock-upstream before running gateway integration tests"); }
        String credential = System.getenv("M1_TEST_UPSTREAM_API_KEY");
        if (credential == null || credential.isBlank()) {
            throw new IllegalStateException("Set M1_TEST_UPSTREAM_API_KEY in the test process environment");
        }
        int port;
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-Xmx192m", "-Dfile.encoding=UTF-8", "-jar", jar.toString(), "--server.port=" + port,
                "--mock.delay-ms=0", "--spring.lifecycle.timeout-per-shutdown-phase=3s"));
        command.addAll(List.of(configuration));
        Files.createDirectories(root.resolve("work"));
        var builder = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true)
                .redirectOutput(root.resolve("work/M1-mock-" + label + ".log").toFile());
        builder.environment().put("MOCK_UPSTREAM_API_KEY", credential);
        var server = new MockServerProcess(builder.start(), port);
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()) {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (server.process.isAlive() && System.nanoTime() < deadline) {
                try {
                    var response = client.send(HttpRequest.newBuilder(URI.create(server.baseUrl + "/actuator/health"))
                            .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() == 200) { return server; }
                } catch (java.io.IOException unavailable) { }
                Thread.sleep(100);
            }
        }
        server.close();
        throw new IllegalStateException("Mock service did not start; inspect work/M1-mock-" + label + ".log");
    }

    public String baseUrl() { return baseUrl; }

    public JsonNode activity() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/actuator/health"))
                    .timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
            return new ObjectMapper().readTree(response.body()).path("components").path("streams").path("details");
        }
    }

    @Override
    public void close() throws InterruptedException {
        process.destroy();
        if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroyForcibly().waitFor(5, TimeUnit.SECONDS); }
    }
}
