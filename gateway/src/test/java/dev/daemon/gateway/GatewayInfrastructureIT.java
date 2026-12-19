package dev.daemon.gateway;

import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.web.servlet.function.RequestPredicates.GET;
import static org.springframework.web.servlet.function.RouterFunctions.route;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(GatewayInfrastructureIT.ProbeConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class GatewayInfrastructureIT {
    private static final String LEGACY_BATCH_ID = "a".repeat(32);

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("llm_gateway");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureDependencies(DynamicPropertyRegistry properties) throws SQLException {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .target("3").load().migrate();
        try (var connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             var insert = connection.prepareStatement("""
                     INSERT INTO batch_jobs (id,user_id,token_id,idempotency_key,status,total,succeeded)
                     VALUES (?,42,1,'legacy-batch','COMPLETED',1,1)
                     """)) {
            insert.setString(1, LEGACY_BATCH_ID);
            assertEquals(1, insert.executeUpdate());
        }
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired DataSource dataSource;
    @Autowired Flyway flyway;
    @Autowired SqlSessionFactory sqlSessionFactory;
    @Autowired StringRedisTemplate redis;
    @LocalServerPort int port;

    @AfterAll
    static void closeRedisBeforeContainers(@Autowired LettuceConnectionFactory connectionFactory) {
        // 先关闭连接池，避免容器退出后 Lettuce 仍尝试重连。
        connectionFactory.stop();
    }

    @Test
    void migratesExactlyTheGatewayDesignTablesOnMySql8() throws Exception {
        assertEquals("6", flyway.info().current().getVersion().getVersion());
        Set<String> tables = new HashSet<>();
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(
                     "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()");
             var result = statement.executeQuery()) {
            assertTrue(connection.getMetaData().getDatabaseProductVersion().startsWith("8.0."));
            while (result.next()) {
                tables.add(result.getString(1));
            }
        }
        assertEquals(Set.of("departments", "users", "quota_accounts", "tokens", "channels", "abilities",
                "model_prices", "billing_records", "request_logs", "quota_ledger", "reconcile_diffs",
                "batch_jobs", "batch_items", "outbox_events", "upstream_attempts",
                "supplier_bill_imports", "supplier_reconcile_diffs", "flyway_schema_history"), tables);
        flyway.validate();
    }

    @Test
    void doesNotReapplyAnAppliedMigration() {
        assertEquals(0, flyway.migrate().migrationsExecuted);
        assertEquals(6, flyway.info().applied().length);
    }

    @Test
    void batchHistoryMigrationPreservesV3DataAndAddsOrderedIndex() throws SQLException {
        try (var connection = dataSource.getConnection();
             var batch = connection.prepareStatement("SELECT status,succeeded FROM batch_jobs WHERE id=?")) {
            batch.setString(1, LEGACY_BATCH_ID);
            try (var row = batch.executeQuery()) {
                assertTrue(row.next());
                assertEquals("COMPLETED", row.getString("status"));
                assertEquals(1, row.getInt("succeeded"));
            }
            try (var index = connection.prepareStatement("""
                    SELECT column_name FROM information_schema.statistics
                    WHERE table_schema=DATABASE() AND table_name='batch_jobs' AND index_name='idx_batch_user_created_id'
                    ORDER BY seq_in_index
                    """); var rows = index.executeQuery()) {
                var columns = new ArrayList<String>();
                while (rows.next()) { columns.add(rows.getString(1)); }
                assertEquals(List.of("user_id", "created_at", "id"), columns);
            }
        }
    }

    @Test
    void executesMyBatisQueriesOnRealMySql() {
        sqlSessionFactory.getConfiguration().addMapper(DatabaseProbeMapper.class);
        try (var session = sqlSessionFactory.openSession()) {
            assertTrue(session.getMapper(DatabaseProbeMapper.class).version().startsWith("8.0."));
        }
    }

    @Test
    void readsAndWritesRealRedis7() {
        String key = "m0:probe:" + UUID.randomUUID();
        try {
            redis.opsForValue().set(key, "ready", Duration.ofSeconds(30));
            assertEquals("ready", redis.opsForValue().get(key));
            try (var connection = redis.getConnectionFactory().getConnection()) {
                assertTrue(connection.serverCommands().info("server").getProperty("redis_version").startsWith("7."));
            }
        } finally {
            redis.delete(key);
        }
    }

    @Test
    void servesHealthyHttpRequestsOnVirtualThreads() throws Exception {
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            var health = get(client, "/actuator/health");
            assertEquals(200, health.statusCode());
            assertTrue(health.body().contains("UP"));
            var probe = get(client, "/__test/virtual-thread");
            assertEquals(200, probe.statusCode());
            assertEquals("true", probe.body());
        }
    }

    @Test
    void streamsResponsesOnVirtualThreads() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var probe = get(client, "/__test/virtual-stream");
            assertEquals(200, probe.statusCode());
            assertEquals("true", probe.body());
        }
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    interface DatabaseProbeMapper {
        @Select("SELECT VERSION()")
        String version();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeConfiguration {
        @Bean
        StreamProbe streamProbe() { return new StreamProbe(); }

        @Bean
        RouterFunction<ServerResponse> virtualThreadProbe() {
            return route(GET("/__test/virtual-thread"), request ->
                    ServerResponse.ok().body(Boolean.toString(Thread.currentThread().isVirtual())));
        }
    }

    @RestController
    @TestComponent
    static class StreamProbe {
        @GetMapping("/__test/virtual-stream")
        StreamingResponseBody stream() {
            return output -> output.write(Boolean.toString(Thread.currentThread().isVirtual())
                    .getBytes(StandardCharsets.UTF_8));
        }
    }
}
