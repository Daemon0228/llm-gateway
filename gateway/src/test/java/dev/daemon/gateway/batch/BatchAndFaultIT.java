package dev.daemon.gateway.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.billing.ReconcileJob;
import dev.daemon.gateway.billing.SweepJob;
import dev.daemon.gateway.mapper.TokenMapper;
import dev.daemon.gateway.relay.ChannelKeyCipher;
import dev.daemon.gateway.relay.ChannelSelector;
import dev.daemon.gateway.support.GatewayFixtures;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.*;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.*;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.batch.enabled=true", "gateway.batch.consume=false", "gateway.batch.start-ms=3600000",
        "gateway.billing.reconcile-cron=-", "gateway.billing.sweep-cron=-", "gateway.metrics.refresh-ms=3600000",
        "gateway.upstream.response-start-timeout=1500ms", "gateway.routing.minimum-calls=2",
        "gateway.routing.cooldown=30s", "spring.datasource.hikari.connection-timeout=2000",
        "spring.datasource.hikari.validation-timeout=500", "spring.rabbitmq.requested-heartbeat=3s"
})
class BatchAndFaultIT extends GatewayFixtures {
    static final Network NET = Network.newNetwork();
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("llm_gateway").withNetwork(NET).withNetworkAliases("db");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withNetwork(NET).withNetworkAliases("cache").withExposedPorts(6379);
    @Container static final RabbitMQContainer MQ = new RabbitMQContainer("rabbitmq:3.13-alpine")
            .withAdminUser("worker").withAdminPassword(UUID.randomUUID().toString())
            .withNetwork(NET).withNetworkAliases("mq")
            .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));
    @Container static final ToxiproxyContainer TOXI = new ToxiproxyContainer(
            DockerImageName.parse("ghcr.io/shopify/toxiproxy:2.12.0")).withNetwork(NET);
    @Container static final GenericContainer<?> MOCK = new GenericContainer<>("eclipse-temurin:21-jre-jammy")
            .withNetwork(NET).withNetworkAliases("model").withExposedPorts(8081)
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../mock-upstream/target/mock-upstream-0.1.0-SNAPSHOT.jar")
                    .toAbsolutePath().normalize()), "/mock.jar")
            .withEnv("MOCK_DELAY_MS", "30").withEnv("MOCK_STREAM_CHUNKS", "25")
            .withEnv("MOCK_STREAM_INTERVAL_MS", "60")
            .withCommand("java", "-Xmx192m", "-jar", "/mock.jar")
            .waitingFor(Wait.forHttp("/actuator/health"));
    static ToxiproxyContainer.ContainerProxy db, cache, broker, model;
    static String url;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        db = TOXI.getProxy("db", 3306);
        cache = TOXI.getProxy("cache", 6379);
        broker = TOXI.getProxy("mq", 5672);
        model = TOXI.getProxy("model", 8081);
        url = "jdbc:mysql://" + TOXI.getHost() + ":" + db.getProxyPort()
                + "/llm_gateway?allowPublicKeyRetrieval=true&useSSL=false&socketTimeout=2000&connectTimeout=1000";
        properties.add("spring.datasource.url", () -> url);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.data.redis.host", TOXI::getHost);
        properties.add("spring.data.redis.port", cache::getProxyPort);
        properties.add("spring.rabbitmq.host", TOXI::getHost);
        properties.add("spring.rabbitmq.port", broker::getProxyPort);
        properties.add("spring.rabbitmq.username", MQ::getAdminUsername);
        properties.add("spring.rabbitmq.password", MQ::getAdminPassword);
    }

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    dev.daemon.gateway.relay.UpstreamClient upstream;
    @Autowired BatchMapper batches;
    @Autowired BatchWorker worker;
    @Autowired OutboxPublisher publisher;
    @Autowired OutboxMapper events;
    @Autowired RabbitTemplate rabbit;
    @Autowired RabbitAdmin admin;
    @Autowired RabbitListenerEndpointRegistry listeners;
    @Autowired CachingConnectionFactory connection;
    @Autowired TokenMapper tokens;
    @Autowired ChannelKeyCipher cipher;
    @Autowired ChannelSelector selector;
    @Autowired ObjectMapper json;
    @Autowired ReconcileJob reconcile;
    @Autowired SweepJob sweep;
    @Autowired dev.daemon.gateway.billing.PriceService prices;
    private final HttpClient http = HttpClient.newHttpClient();
    private Identity user;
    private String name;
    private String chat;
    private long primary;

    @BeforeEach
    void setup() {
        user = identity(null);
        var principal = tokens.findByHash(user.hash());
        allocate(principal.deptAccountId(), 500000);
        allocate(principal.userAccountId(), 500000);
        name = "job-" + UUID.randomUUID();
        chat = "{\"model\":\"" + name + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
        jdbc.update("INSERT INTO model_prices(model,input_price,output_price) VALUES(?,1000000,1000000)", name);
        primary = channel("http://" + TOXI.getHost() + ":" + model.getProxyPort(), 100);
        admin.initialize();
        // 此测试按场景手动推进发布和消费，不能跨场景读取遗留的投递。
        jdbc.update("DELETE FROM outbox_events");
        admin.purgeQueue(BatchQueues.MAIN, false);
    }

    long channel(String base, int priority) {
        long id = insert("INSERT INTO channels(name,type,base_url,api_key_enc,priority,weight,status) VALUES(?,'mock',?,?,?,1,1)",
                UUID.randomUUID().toString(), base, cipher.encrypt(System.getenv("M1_TEST_UPSTREAM_API_KEY")), priority);
        jdbc.update("INSERT INTO abilities(group_name,model,channel_id,priority,weight,enabled) VALUES('default',?,?,?,1,1)",
                name, id, priority);
        selector.configurationChanged(id);
        return id;
    }

    @AfterEach void close() { http.close(); }
    @AfterAll static void shutdown(@Autowired LettuceConnectionFactory redis,
                                    @Autowired CachingConnectionFactory amqp) {
        redis.stop();
        amqp.destroy();
    }

    HttpResponse<String> call(String path, String body, String key, String idem) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/" + path))
                .timeout(Duration.ofSeconds(18)).header("Content-Type","application/json")
                .header("Authorization","Bearer " + key);
        if (idem != null) { builder.header("Idempotency-Key", idem); }
        if (body != null) { builder.POST(HttpRequest.BodyPublishers.ofString(body)); }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    String submit(String... bodies) throws Exception {
        var response = call("batches", "{\"requests\":[" + String.join(",", bodies) + "]}", user.key(), name);
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body()).required("id").asText();
    }

    JsonNode progress(String job) throws Exception {
        var response = call("batches/" + job, null, user.key(), null);
        assertEquals(200, response.statusCode());
        return json.readTree(response.body());
    }

    BatchMapper.Ticket take() throws Exception {
        var message = rabbit.receive(BatchQueues.MAIN, 5000);
        assertNotNull(message);
        return json.readValue(message.getBody(), BatchMapper.Ticket.class);
    }

    long count(String query, Object... params) {
        return jdbc.queryForObject(query, Long.class, params);
    }

    @Test
    void submissionIsAtomicIdempotentAndScopedToUser() throws Exception {
        assertEquals(400, call("batches", "{\"requests\":[" + chat + "]}", user.key(), null).statusCode());
        assertEquals(400, call("batches", "{\"requests\":[" + chat + ",{}]}", user.key(), name).statusCode());
        assertEquals(0, count("SELECT COUNT(*) FROM batch_jobs WHERE user_id=?", user.user()));
        var id = submit(chat, chat);
        assertEquals(id, submit(chat, chat));
        assertEquals(2, batches.itemProgress(id, false).size());
        assertEquals(2, events.pending());
        var other = identity(null);
        assertEquals(404, call("batches/" + id, null, other.key(), null).statusCode());
        assertEquals(404, call("batches/" + id + "/cancel", "{}", other.key(), null).statusCode());
        var listener = listeners.getListenerContainer("batchWorker");
        listener.start();
        try {
            publisher.publish();
            await().atMost(Duration.ofSeconds(20)).until(() -> "COMPLETED".equals(progress(id).path("status").asText()));
        } finally { listener.stop(); }
        var result = progress(id);
        assertEquals(2, result.path("succeeded").asInt());
        assertTrue(result.at("/items/0/result/choices").isArray());
        var unchanged = call("batches/" + id + "?knownSucceeded=2", null, user.key(), null);
        assertEquals(200, unchanged.statusCode(), unchanged.body());
        var compact = json.readTree(unchanged.body());
        assertEquals("SUCCEEDED", compact.at("/items/0/status").asText());
        assertTrue(compact.at("/items/0/result").isNull());
        assertEquals("56", compact.required("costMicro").textValue());
        assertEquals("0", compact.required("frozenMicro").textValue());
        assertEquals("28", compact.at("/items/0/costMicro").textValue());
        assertEquals("SETTLED", compact.at("/items/0/billingStatus").asText());
        var changed = call("batches/" + id + "?knownSucceeded=1", null, user.key(), null);
        assertEquals(200, changed.statusCode(), changed.body());
        assertEquals(result, json.readTree(changed.body()));
        assertEquals(2, count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=2 AND actual_cost=28", user.user()));
        assertEquals(0, reconcile.reconcile(java.time.LocalDate.now(java.time.ZoneOffset.UTC)));
    }

    @Test
    void historyIsPaginatedAndScopedToUser() throws Exception {
        var first = submit(chat);
        var second = submitAs(user, name + "-second");
        jdbc.update("UPDATE batch_jobs SET created_at='2026-01-01 12:00:00.123' WHERE user_id=?", user.user());
        var expected = java.util.stream.Stream.of(first, second).sorted(java.util.Comparator.reverseOrder()).toList();
        var otherId = submitAs(identity(null), name);

        var page = call("batches?limit=1", null, user.key(), null);
        assertEquals(200, page.statusCode(), page.body());
        var body = json.readTree(page.body());
        assertEquals(1, body.required("items").size());
        assertEquals(expected.get(0), body.at("/items/0/id").asText());
        assertEquals("RUNNING", body.at("/items/0/status").asText());
        assertEquals(1, body.at("/items/0/total").asInt());
        assertEquals("2026-01-01T12:00:00.123", body.at("/items/0/createdAt").asText());
        assertTrue(body.at("/items/0/items").isMissingNode());
        assertEquals(expected.get(0), body.required("nextCursor").asText());

        var next = call("batches?limit=1&before=" + expected.get(0), null, user.key(), null);
        assertEquals(200, next.statusCode(), next.body());
        var nextBody = json.readTree(next.body());
        assertEquals(1, nextBody.required("items").size());
        assertEquals(expected.get(1), nextBody.at("/items/0/id").asText());
        assertTrue(nextBody.required("nextCursor").isNull());
        assertEquals(404, call("batches?before=" + otherId, null, user.key(), null).statusCode());
        assertEquals(400, call("batches?limit=101", null, user.key(), null).statusCode());
        assertEquals(400, call("batches?before=bad", null, user.key(), null).statusCode());
        assertEquals(401, call("batches", null, "invalid", null).statusCode());
    }

    private String submitAs(Identity identity, String idem) throws Exception {
        var response = call("batches", "{\"requests\":[" + chat + "]}", identity.key(), idem);
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body()).required("id").asText();
    }

    @Test
    void partialFailureAndRepeatedCancellationAreTerminal() throws Exception {
        String invalid = chat.replace("\"messages\"", "\"max_tokens\":-1,\"messages\"");
        var id = submit(chat, invalid);
        publisher.publish();
        worker.process(take());
        worker.process(take());
        var result = progress(id);
        assertEquals("PARTIAL", result.path("status").asText());
        assertEquals(1, result.path("failed").asInt());
        assertEquals(1, result.path("succeeded").asInt());
        assertEquals(200, call("batches/" + id + "/cancel", "{}", user.key(), null).statusCode());
        assertEquals("PARTIAL", progress(id).path("status").asText());
    }

    @Test
    void cancellingBeforeDeliveryCannotReserveMoney() throws Exception {
        var id = submit(chat);
        for (int n = 0; n < 2; n++) {
            assertEquals(200, call("batches/" + id + "/cancel", "{}", user.key(), null).statusCode());
        }
        publisher.publish();
        worker.process(take());
        assertEquals("CANCELLED", progress(id).at("/items/0/status").asText());
        assertEquals(0, count("SELECT COUNT(*) FROM billing_records WHERE user_id=?", user.user()));
    }

    @Test
    void lostAckRedeliversAfterCommitWithoutRepeatingSettlement() throws Exception {
        var id = submit(chat);
        publisher.publish();
        var channel = connection.createConnection().createChannel(false);
        var delivery = channel.basicGet(BatchQueues.MAIN, false);
        assertNotNull(delivery);
        worker.process(json.readValue(delivery.getBody(), BatchMapper.Ticket.class));
        // 丢弃实际连接，broker 必须重投未确认消息。
        connection.resetConnection();
        worker.process(take());
        assertEquals(1, progress(id).path("succeeded").asInt());
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=2", user.user()));
        assertEquals(2, count("SELECT COUNT(*) FROM quota_ledger WHERE request_id=? AND type='SETTLE'",
                batches.itemProgress(id, false).getFirst().requestId()));
    }

    @Test
    void expiredOwnerCannotWriteAfterTakeover() throws Exception {
        var id = submit(chat);
        publisher.publish();
        var first = worker.claim(take());
        jdbc.update("UPDATE batch_items SET lease_until=NOW(3)-INTERVAL 1 SECOND WHERE job_id=?", id);
        publisher.recover();
        publisher.publish();
        var next = worker.claim(take());
        assertNotNull(next);
        worker.fail(first, "obsolete", false);
        assertEquals("RUNNING", progress(id).at("/items/0/status").asText());
        worker.fail(next, "test_failure", false);
        assertEquals(1, progress(id).path("failed").asInt());
    }

    @Test
    void cancellationRefundsOnlyPendingRetryWhileInFlightCallSettles() throws Exception {
        var id = submit(chat, chat, chat);
        publisher.publish();
        var retryDelay = model.toxics().latency("cancel-pending-retry", ToxicDirection.DOWNSTREAM, 10000);
        try { worker.process(take()); }
        finally { retryDelay.remove(); }
        var retryIds = batches.pendingReservations(id);
        assertEquals(1, retryIds.size());
        var inFlight = take();
        var delay = model.toxics().latency("cancel", ToxicDirection.DOWNSTREAM, 600);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var running = pool.submit(() -> worker.process(inFlight));
            await().pollInterval(Duration.ofMillis(15)).atMost(Duration.ofSeconds(5))
                    .until(() -> count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=1", user.user()) == 2);
            assertEquals(200, call("batches/" + id + "/cancel", "{}", user.key(), null).statusCode());
            assertEquals(200, call("batches/" + id + "/cancel", "{}", user.key(), null).statusCode());
            running.get(6, TimeUnit.SECONDS);
        } finally { delay.remove(); }
        worker.process(take());
        assertEquals("CANCELLED", progress(id).path("status").asText());
        assertEquals(1, progress(id).path("succeeded").asInt());
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=2", user.user()));
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE request_id=? AND status=3", retryIds.getFirst()));
        assertEquals(2, count("SELECT COUNT(*) FROM billing_records WHERE user_id=?", user.user()));
        assertEquals(2, count("SELECT COUNT(*) FROM quota_ledger WHERE request_id=? AND type='RELEASE'", retryIds.getFirst()));
        assertEquals(0, reconcile.reconcile(java.time.LocalDate.now(java.time.ZoneOffset.UTC)));
    }

    @Test
    void offlineBrokerKeepsOutboxAndRecoversAfterReconnect() throws Exception {
        broker.setConnectionCut(true);
        connection.resetConnection();
        String id;
        try {
            id = submit(chat);
            publisher.publish();
            assertEquals(1, events.pending());
        } finally {
            broker.setConnectionCut(false);
            connection.resetConnection();
        }
        await().atMost(Duration.ofSeconds(15)).until(() -> { publisher.publish(); return events.pending() == 0; });
        worker.process(take());
        assertEquals("COMPLETED", progress(id).path("status").asText());
    }

    @Test
    void tenSecondDelayTripsOnlyPrimaryAndRetriesBackup() throws Exception {
        long backup = channel("http://" + MOCK.getHost() + ":" + MOCK.getMappedPort(8081), 10);
        var lag = model.toxics().latency("lag", ToxicDirection.DOWNSTREAM, 10000);
        try {
            for (int i = 0; i < 3; i++) {
                var response = call("chat/completions", chat, user.key(), null);
                assertEquals(200, response.statusCode(), response.body());
            }
            assertEquals("OPEN", selector.circuitState(primary));
            assertEquals("CLOSED", selector.circuitState(backup));
            await().atMost(Duration.ofSeconds(6)).until(() ->
                    count("SELECT COUNT(*) FROM request_logs WHERE channel_id=? AND status_code=200", backup) == 3);
            assertEquals(2, count("SELECT SUM(retry_count) FROM request_logs WHERE channel_id=?", backup));
        } finally { lag.remove(); }
    }

    @Test
    void interruptedStreamSettlesOnlyReceivedOutputAndNeverSwitches() throws Exception {
        channel("http://" + MOCK.getHost() + ":" + MOCK.getMappedPort(8081), 10);
        var cut = model.toxics().limitData("mid-stream", ToxicDirection.DOWNSTREAM, 1300);
        try {
            var response = call("chat/completions", chat.replace("\"messages\"", "\"stream\":true,\"messages\""),
                    user.key(), null);
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("delta"));
            assertFalse(response.body().contains("[DONE]"));
            String request = response.headers().firstValue("X-Request-Id").orElseThrow();
            await().atMost(Duration.ofSeconds(8)).until(() ->
                    count("SELECT COUNT(*) FROM request_logs WHERE request_id=?", request) == 1);
            assertEquals(1, count("""
                    SELECT COUNT(*) FROM request_logs l JOIN billing_records b ON b.request_id=l.request_id
                     WHERE l.request_id=? AND l.retry_count=0 AND l.channel_id=? AND l.status_code=502
                       AND l.error_type LIKE '%estimated' AND l.completion_tokens>0 AND b.status=2
                       AND b.actual_cost=l.prompt_tokens+l.completion_tokens
                    """, request, primary));
        } finally { cut.remove(); }
    }

    @Test
    void unavailableRedisFallsBackToMysqlAndAdmitsFundedCalls() throws Exception {
        cache.setConnectionCut(true);
        try {
            var response = call("chat/completions", chat, user.key(), null);
            assertEquals(200, response.statusCode(), response.body());
            await().atMost(Duration.ofSeconds(5)).until(() -> count(
                    "SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=2", user.user()) == 1);
        } finally { cache.setConnectionCut(false); }
    }

    @Test
    void unavailableMysqlRejectsBeforeUpstreamEvenWithWarmCredentials() throws Exception {
        assertEquals(200, call("chat/completions", chat, user.key(), null).statusCode());
        await().atMost(Duration.ofSeconds(5)).until(() -> count(
                "SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=2", user.user()) == 1);
        org.mockito.Mockito.clearInvocations(upstream);
        var reset = db.toxics().resetPeer("unavailable", ToxicDirection.DOWNSTREAM, 0);
        try {
            var response = call("chat/completions", chat, user.key(), null);
            assertEquals(503, response.statusCode(), response.body());
            org.mockito.Mockito.verifyNoInteractions(upstream);
        } finally { reset.remove(); }
        await().ignoreExceptions().atMost(Duration.ofSeconds(15)).until(() -> count("SELECT 1") == 1);
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE user_id=?", user.user()));
        assertEquals(1, count("SELECT COUNT(*) FROM quota_ledger l JOIN billing_records b ON l.request_id=b.request_id "
                + "WHERE b.user_id=? AND l.type='SETTLE' AND account_id=?", user.user(),
                tokens.findByHash(user.hash()).userAccountId()));
    }

    @Test
    void killedGatewayLeavesPendingUntilExistingRefundSweep() throws Exception {
        int childPort;
        try (var portProbe = new ServerSocket(0)) { childPort = portProbe.getLocalPort(); }
        String javaBinary = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var process = new ProcessBuilder(javaBinary, "-Xms48m", "-Xmx192m", "-XX:+UseSerialGC",
                "-jar", "target/gateway-0.1.0-SNAPSHOT.jar",
                "--server.address=127.0.0.1", "--server.port=" + childPort, "--gateway.billing.sweep-cron=-",
                "--gateway.billing.reconcile-cron=-", "--gateway.batch.enabled=false");
        process.environment().put("DB_URL", url);
        process.environment().put("DB_USERNAME", MYSQL.getUsername());
        process.environment().put("DB_PASSWORD", MYSQL.getPassword());
        process.environment().put("REDIS_HOST", TOXI.getHost());
        process.environment().put("REDIS_PORT", String.valueOf(cache.getProxyPort()));
        var childLog = Path.of("target", "fault-process.log");
        var child = process.redirectErrorStream(true).redirectOutput(childLog.toFile()).start();
        var delay = model.toxics().latency("hold", ToxicDirection.DOWNSTREAM, 10000);
        try {
            String base = "http://127.0.0.1:" + childPort;
            var health = HttpRequest.newBuilder(URI.create(base + "/actuator/health")).timeout(Duration.ofSeconds(3)).build();
            await().failFast("Gateway child exited before health check; see " + childLog.toAbsolutePath(),
                    () -> !child.isAlive()).ignoreExceptions().atMost(Duration.ofSeconds(65)).until(() ->
                    http.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() == 200);
            var chatCall = HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions"))
                    .header("Authorization", "Bearer " + user.key()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(chat)).build();
            http.sendAsync(chatCall, HttpResponse.BodyHandlers.discarding());
            await().atMost(Duration.ofSeconds(15)).until(() ->
                    count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=1", user.user()) == 1
                 && count("SELECT COUNT(*) FROM upstream_attempts a JOIN billing_records b ON a.request_id=b.request_id "
                        + "WHERE b.user_id=? AND a.status='DISPATCHING'", user.user()) == 1);
        } finally {
            child.destroyForcibly();
            child.waitFor(10, TimeUnit.SECONDS);
            delay.remove();
        }
        assertEquals(1, count("SELECT COUNT(*) FROM upstream_attempts a JOIN billing_records b ON a.request_id=b.request_id "
                + "WHERE b.user_id=? AND a.status='DISPATCHING'", user.user()));
        assertEquals(1, jdbc.update("UPDATE billing_records SET created_at=NOW()-INTERVAL 11 MINUTE WHERE user_id=? AND status=1", user.user()));
        sweep.sweep();
        sweep.sweep();
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=3 AND actual_cost=0", user.user()));
        assertEquals(0, reconcile.reconcile(java.time.LocalDate.now(java.time.ZoneOffset.UTC)));
    }

    @Test
    void retryBudgetEndsInDeadLetterAndOldGenerationCannotSkipDelay() throws Exception {
        var job = submit(chat);
        publisher.publish();
        var ticket = take();
        for (int generation = 0; generation <= 3; generation++) {
            var current = worker.claim(new BatchMapper.Ticket(ticket.id(), generation));
            assertNotNull(current);
            worker.fail(current, "upstream_timeout", true);
            assertNull(worker.claim(ticket));
        }
        assertEquals("PARTIAL", progress(job).path("status").asText());
        assertEquals(1, progress(job).path("failed").asInt());
        assertEquals(3, count("SELECT COUNT(*) FROM outbox_events WHERE event_type LIKE 'retry.%'"));
        // 只发布最终死信。三档等待使用同一拓扑，真实 1 秒回流由另一个用例验证。
        jdbc.update("DELETE FROM outbox_events WHERE event_type LIKE 'retry.%'");
        publisher.publish();
        var dead = rabbit.receive(BatchQueues.DLQ, 5000);
        assertNotNull(dead);
        assertEquals(ticket.id(), json.readTree(dead.getBody()).path("id").asLong());
    }

    @Test
    void cancellationReleasesPendingRetryReservation() throws Exception {
        String job = submit(chat, chat);
        publisher.publish();
        var delay = model.toxics().latency("cancel-retry", ToxicDirection.DOWNSTREAM, 10000);
        try {
            worker.process(take());
        } finally { delay.remove(); }
        var items = batches.itemProgress(job, false);
        assertTrue(items.stream().allMatch(item -> "PENDING".equals(item.status())));
        var retryId = items.stream().filter(item -> item.attempts() == 1).findFirst().orElseThrow().requestId();
        assertEquals(java.util.List.of(retryId), batches.pendingReservations(job));
        long amount = count("SELECT pre_charged FROM billing_records WHERE request_id=?", retryId);
        assertTrue(amount > 0);
        var pending = progress(job);
        assertEquals(Long.toString(amount), pending.required("frozenMicro").textValue());
        assertEquals("0", pending.required("costMicro").textValue());
        assertEquals(200, call("batches/" + job + "/cancel", "{}", user.key(), null).statusCode());
        assertEquals(200, call("batches/" + job + "/cancel", "{}", user.key(), null).statusCode());
        assertTrue(batches.itemProgress(job, false).stream().allMatch(item -> "CANCELLED".equals(item.status())));
        assertTrue(batches.pendingReservations(job).isEmpty());
        var cancelled = progress(job);
        assertEquals("0", cancelled.required("frozenMicro").textValue());
        assertEquals("0", cancelled.required("costMicro").textValue());
        for (var item : cancelled.required("items")) {
            assertEquals(item.get("requestId").asText().equals(retryId) ? "RELEASED" : "NONE",
                    item.required("billingStatus").asText());
            assertTrue(item.required("costMicro").isNull());
        }
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE user_id=?", user.user()));
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=3", user.user()));
        assertEquals(2, count("SELECT COUNT(*) FROM quota_ledger WHERE request_id=? AND type='RELEASE'", retryId));
        assertEquals(0, reconcile.reconcile(java.time.LocalDate.now(java.time.ZoneOffset.UTC)));
    }

    @Test
    void retryQueueReusesOneReservationAndInitialPrice() throws Exception {
        String id = submit(chat);
        publisher.publish();
        var delay = model.toxics().latency("retry", ToxicDirection.DOWNSTREAM, 10000);
        try {
            worker.process(take());
        } finally { delay.remove(); }
        assertEquals("PENDING", progress(id).at("/items/0/status").asText());
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=1", user.user()));
        jdbc.update("UPDATE model_prices SET output_price=9000000 WHERE model=?", name);
        prices.invalidate(name);
        publisher.publish();
        worker.process(take());
        assertEquals("COMPLETED", progress(id).path("status").asText());
        assertEquals(1, count("SELECT COUNT(*) FROM billing_records WHERE user_id=? AND status=2 AND actual_cost=28", user.user()));
        assertEquals(2, count("SELECT COUNT(*) FROM quota_ledger WHERE request_id=? AND type='RESERVE'",
                batches.itemProgress(id, false).getFirst().requestId()));
    }

}
