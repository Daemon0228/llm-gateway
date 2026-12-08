package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.billing.ReconcileJob;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@TestPropertySource(properties = {
        "gateway.billing.sweep-cron=-",
        "gateway.billing.reconcile-cron=-",
        "gateway.billing.dept-shards=1"
})
class AdminM3IT extends DatabaseIntegrationSupport {
    private static final String TEST_JWT_SECRET;

    static {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        TEST_JWT_SECRET = Base64.getEncoder().encodeToString(random);
    }

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry properties) {
        properties.add("gateway.jwt.secret", () -> TEST_JWT_SECRET);
    }

    @Autowired PasswordEncoder passwordEncoder;
    @Autowired ObjectMapper json;
    @Autowired ReconcileJob reconcileJob;
    @Autowired Clock clock;

    @BeforeEach
    void cleanDatabase() {
        jdbc.update("DELETE FROM reconcile_diffs");
        jdbc.update("DELETE FROM quota_ledger");
        jdbc.update("DELETE FROM billing_records");
        jdbc.update("DELETE FROM tokens");
        jdbc.update("DELETE FROM users");
        jdbc.update("DELETE FROM departments");
        jdbc.update("DELETE FROM quota_accounts");
    }

    @Test
    void loginIssuesJwtAndEnforcesImmediateRevocationAndKeySeparation() throws Exception {
        var skIdentity = identity(null);
        long deptId = createDepartmentFixture("platform");
        String password = "pw-" + UUID.randomUUID();
        var admin = createUserFixture(deptId, "platform-admin", password, 10);

        assertEquals(401, get("/api/admin/reconcile/diffs", null).statusCode());
        assertEquals(401, get("/api/admin/reconcile/diffs", "Bearer " + skIdentity.key()).statusCode());
        assertEquals(401, post("/api/auth/login", Map.of("username", admin.username(), "password", "wrong"), null)
                .statusCode());

        var loginResp = post("/api/auth/login", Map.of("username", admin.username(), "password", password), null);
        assertEquals(200, loginResp.statusCode());
        assertFalse(loginResp.body().contains(password));
        JsonNode loginJson = json.readTree(loginResp.body());
        String jwt = loginJson.path("token").asText();
        assertFalse(jwt.isBlank());
        assertEquals(admin.id(), loginJson.path("user").path("id").asLong());
        assertEquals(10, loginJson.path("user").path("role").asInt());

        assertEquals(200, get("/api/admin/reconcile/diffs", "Bearer " + jwt).statusCode());

        jdbc.update("UPDATE users SET status = 0 WHERE id = ?", admin.id());
        assertEquals(401, get("/api/admin/reconcile/diffs", "Bearer " + jwt).statusCode());
    }

    @Test
    void platformAdminCreatesDepartmentAndAdjustsBudgetWithOptimisticLocking() throws Exception {
        long rootDept = createDepartmentFixture("ops");
        String adminJwt = loginNewUser(rootDept, "root-admin", 10);

        var createdResp = post("/api/admin/departments",
                Map.of("name", "研发部", "initialQuota", 100_000_000L), "Bearer " + adminJwt);
        assertEquals(201, createdResp.statusCode());
        JsonNode created = json.readTree(createdResp.body());
        long deptId = created.path("id").asLong();
        long deptAccountId = created.path("accountId").asLong();
        assertEquals(100_000_000L, created.path("quota").asLong());
        assertEquals(0, created.path("version").asInt());

        var duplicateResp = post("/api/admin/departments",
                Map.of("name", "研发部", "initialQuota", 0L), "Bearer " + adminJwt);
        assertEquals(409, duplicateResp.statusCode());

        var adjustResp = patch("/api/admin/departments/" + deptId + "/quota",
                Map.of("version", 0, "delta", 50_000_000L), "Bearer " + adminJwt);
        assertEquals(200, adjustResp.statusCode());
        JsonNode adjusted = json.readTree(adjustResp.body());
        assertEquals(150_000_000L, adjusted.path("quota").asLong());
        assertEquals(1, adjusted.path("version").asInt());

        var staleVersionResp = patch("/api/admin/departments/" + deptId + "/quota",
                Map.of("version", 0, "delta", 10_000_000L), "Bearer " + adminJwt);
        assertEquals(409, staleVersionResp.statusCode());
        assertEquals("quota_version_conflict",
                json.readTree(staleVersionResp.body()).path("error").path("code").asText());

        var adjustRow = jdbc.queryForMap(
                "SELECT delta_available, balance_after, operator FROM quota_ledger WHERE account_id = ? AND type = 'ADJUST'",
                deptAccountId);
        assertEquals(50_000_000L, adjustRow.get("delta_available"));
        assertEquals(150_000_000L, adjustRow.get("balance_after"));
        assertEquals("root-admin", adjustRow.get("operator"));

        assertEquals(0, reconcileJob.reconcile(LocalDate.now(clock)));
    }

    @Test
    void departmentLeaderIsScopedToOwnDepartmentAndRegularUserCannotAdjustQuota() throws Exception {
        long deptA = createDepartmentFixture("dept-a");
        long deptB = createDepartmentFixture("dept-b");
        String leaderJwt = loginNewUser(deptA, "leader-a", 5);
        String employeeJwt = loginNewUser(deptA, "member-a", 1);
        var targetInA = createUserFixture(deptA, "engineer-a", "pw-" + UUID.randomUUID(), 1);
        var targetInB = createUserFixture(deptB, "engineer-b", "pw-" + UUID.randomUUID(), 1);

        var okResp = patch("/api/dept/users/" + targetInA.id() + "/quota",
                Map.of("version", 0, "delta", 30_000_000L), "Bearer " + leaderJwt);
        assertEquals(200, okResp.statusCode());
        assertEquals(30_000_000L, json.readTree(okResp.body()).path("quota").asLong());
        assertEquals("leader-a", jdbc.queryForObject(
                "SELECT operator FROM quota_ledger WHERE account_id = ? AND type = 'ADJUST'",
                String.class, targetInA.accountId()));

        assertEquals(403, patch("/api/dept/users/" + targetInB.id() + "/quota",
                Map.of("version", 0, "delta", 30_000_000L), "Bearer " + leaderJwt).statusCode());
        assertEquals(403, post("/api/admin/departments",
                Map.of("name", "illegal"), "Bearer " + leaderJwt).statusCode());
        assertEquals(403, get("/api/admin/reconcile/diffs", "Bearer " + leaderJwt).statusCode());
        assertEquals(403, patch("/api/dept/users/" + targetInA.id() + "/quota",
                Map.of("version", 1, "delta", 10_000_000L), "Bearer " + employeeJwt).statusCode());
    }

    @Test
    void adminQueriesReconcileDiffsByDateAndValidatesDateFormat() throws Exception {
        long dept = createDepartmentFixture("audit-dept");
        String adminJwt = loginNewUser(dept, "auditor", 10);
        var user = createUserFixture(dept, "worker", "pw-" + UUID.randomUUID(), 1);
        allocate(user.accountId(), 2_000);
        jdbc.update("UPDATE quota_accounts SET quota = 1500 WHERE id = ?", user.accountId());

        LocalDate today = LocalDate.now(clock);
        assertEquals(1, reconcileJob.reconcile(today));

        var resp = get("/api/admin/reconcile/diffs?date=" + today, "Bearer " + adminJwt);
        assertEquals(200, resp.statusCode());
        JsonNode body = json.readTree(resp.body());
        assertEquals(today.toString(), body.path("date").asText());
        assertEquals(1, body.path("diffs").size());
        JsonNode diff = body.path("diffs").get(0);
        assertEquals(user.accountId(), diff.path("accountId").asLong());
        assertEquals("AVAILABLE_MISMATCH", diff.path("kind").asText());
        assertEquals(2_000L, diff.path("expected").asLong());
        assertEquals(1_500L, diff.path("actual").asLong());

        assertEquals(400, get("/api/admin/reconcile/diffs?date=2026-99-99", "Bearer " + adminJwt).statusCode());
    }

    private long createDepartmentFixture(String prefix) {
        String name = prefix + "-" + UUID.randomUUID();
        long deptId = insert("INSERT INTO departments (name, account_id) VALUES (?, 0)", name);
        long accountId = insert("INSERT INTO quota_accounts (owner_type, owner_id) VALUES (1, ?)", deptId);
        jdbc.update("UPDATE departments SET account_id = ? WHERE id = ?", accountId, deptId);
        return deptId;
    }

    private UserFixture createUserFixture(long deptId, String username, String rawPassword, int role) {
        String hash = passwordEncoder.encode(rawPassword);
        long userId = insert(
                "INSERT INTO users (username, password_hash, role, dept_id, account_id) VALUES (?, ?, ?, ?, 0)",
                username, hash, role, deptId);
        long accountId = insert("INSERT INTO quota_accounts (owner_type, owner_id) VALUES (2, ?)", userId);
        jdbc.update("UPDATE users SET account_id = ? WHERE id = ?", accountId, userId);
        return new UserFixture(userId, username, accountId);
    }

    private String loginNewUser(long deptId, String username, int role) throws Exception {
        String password = "pw-" + UUID.randomUUID();
        createUserFixture(deptId, username, password, role);
        var resp = post("/api/auth/login", Map.of("username", username, "password", password), null);
        assertEquals(200, resp.statusCode());
        return json.readTree(resp.body()).path("token").asText();
    }

    private HttpResponse<String> get(String path, String authorization) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .GET();
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> post(String path, Object body, String authorization) throws Exception {
        return sendWithBody("POST", path, body, authorization);
    }

    private HttpResponse<String> patch(String path, Object body, String authorization) throws Exception {
        return sendWithBody("PATCH", path, body, authorization);
    }

    private HttpResponse<String> sendWithBody(String method, String path, Object body, String authorization)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private record UserFixture(long id, String username, long accountId) { }
}
