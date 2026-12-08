package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.daemon.gateway.support.DatabaseIntegrationSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AdminConsoleIT extends DatabaseIntegrationSupport {
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;

    @Test
    void swaggerListsDocumentedManagementApisAndWritesRequireJwt() throws Exception {
        var spec = read(http("GET", "/v3/api-docs", null, null), 200);
        assertTrue(spec.path("components").path("securitySchemes").has("managementJwt"));
        var paths = spec.path("paths");
        assertTrue(paths.path("/api/admin/departments").has("patch"));
        assertTrue(paths.path("/api/admin/channels").has("patch"));
        assertTrue(paths.path("/api/tokens").has("post"));
        assertTrue(paths.path("/api/stats/usage").has("get"));
        assertFalse(paths.has("/v1/chat/completions"));
        assertEquals(200, http("GET", "/swagger-ui/index.html", null, null).statusCode());
        assertEquals(401, http("GET", "/api/tokens", null, null).statusCode());
        var employee = login(1);
        assertEquals(403, http("GET", "/api/admin/channels", employee.jwt(), null).statusCode());
        assertEquals(403, http("PUT", "/api/admin/prices", employee.jwt(), Map.of()).statusCode());
    }

    @Test
    void enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints() throws Exception {
        var employee = login(1);
        var leader = login(5);
        var foreignUser = login(1);
        long deptId = employee.identity().department();

        for (String jwt : List.of(employee.jwt(), leader.jwt())) {
            assertForbidden(http("POST", "/api/admin/departments", jwt,
                    Map.of("name", "unauth-" + requestId(), "initialQuota", 1000L)));
            assertForbidden(http("PATCH", "/api/admin/departments", jwt,
                    Map.of("id", deptId, "version", 0, "delta", 100L)));
            assertForbidden(http("PATCH", "/api/admin/departments/" + deptId + "/quota", jwt,
                    Map.of("version", 0, "delta", 100L)));
            assertForbidden(http("GET", "/api/admin/channels", jwt, null));
            assertForbidden(http("POST", "/api/admin/channels", jwt, Map.of(
                    "name", "unauth-ch", "type", "mock", "baseUrl", "http://127.0.0.1:18081/v1",
                    "apiKey", "sk-upstream", "abilities", List.of(Map.of("groupName", "default", "model", "mock")))));
            assertForbidden(http("PATCH", "/api/admin/channels", jwt,
                    Map.of("id", 1L, "status", 2)));
            assertForbidden(http("POST", "/api/admin/channels/1/test", jwt, null));
            assertForbidden(http("GET", "/api/admin/prices", jwt, null));
            assertForbidden(http("PUT", "/api/admin/prices", jwt,
                    Map.of("model", "mock", "inputPrice", "1000", "outputPrice", "2000")));
            assertForbidden(http("GET", "/api/admin/reconcile/diffs", jwt, null));
        }

        assertForbidden(http("PATCH", "/api/dept/users/" + employee.identity().user() + "/quota",
                employee.jwt(), Map.of("version", 0, "delta", 100L)));
        assertForbidden(http("PATCH", "/api/dept/users/" + foreignUser.identity().user() + "/quota",
                leader.jwt(), Map.of("version", 0, "delta", 100L)));
    }

    @Test
    void createsKeyOnceScopesOwnershipAndRevokesWarmCacheDuringRedisOutage() throws Exception {
        var employee = login(1);
        var other = login(1);
        var created = read(http("POST","/api/tokens",employee.jwt(),
                Map.of("name","eval key","quota","1000","rpmLimit",31,"models",List.of("mock"))), 201);
        String key = created.path("key").asText();
        assertTrue(key.matches("sk-[0-9a-f]{48}"));
        long id = created.path("token").path("id").asLong();
        assertEquals("1000", created.path("token").path("quota").asText());
        var response = http("GET", "/api/tokens", employee.jwt(), null);
        assertEquals(200, response.statusCode());
        assertFalse(response.body().contains(key));
        assertFalse(response.body().contains("keyHash"));
        assertEquals(404, http("PATCH", "/api/tokens", other.jwt(), Map.of("id", id, "status", 0)).statusCode());
        assertEquals(200, http("GET", "/v1/models", key, null).statusCode());
        assertEquals(200, http("GET", "/v1/models", key, null).statusCode());
        var docker = REDIS.getDockerClient();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            read(http("PATCH", "/api/tokens", employee.jwt(), Map.of("id", id, "status", 0)), 200);
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        assertEquals(401, http("GET", "/v1/models", key, null).statusCode());
        assertEquals(0, read(http("GET", "/api/tokens", employee.jwt(), null), 200).get(0).path("status").asInt());
    }

    @Test
    void channelChangesUpdateAbilitiesAndRouteImmediatelyWithoutExposingSecrets() throws Exception {
        var admin = login(10);
        var user = login(1);
        String model = "m7-" + requestId();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                byte[] body = """
                        {"choices":[{"message":{"content":"hello"}}],"usage":{"prompt_tokens":3,"completion_tokens":5}}
                        """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var price = read(http("PUT","/api/admin/prices", admin.jwt(),
                    Map.of("model", model, "inputPrice", "1000000", "outputPrice","2000000")), 200);
            assertEquals("1000000", price.path("inputPrice").asText());
            assertEquals(400, http("PUT","/api/admin/prices", admin.jwt(),
                    Map.of("model", model, "inputPrice", 1.5, "outputPrice", 2)).statusCode());

            var created = read(http("POST", "/api/tokens", user.jwt(), Map.of("name","route-check","quota","10000")), 201);
            String key = created.path("key").asText();
            fund(user.identity());
            Object prompt = Map.of("model",model,"messages",List.of(Map.of("role","user","content","hi")), "max_tokens",8);
            assertEquals(503, http("POST","/v1/chat/completions",key,prompt).statusCode());
            String secret = System.getenv("M1_TEST_UPSTREAM_API_KEY");
            var channel = read(http("POST", "/api/admin/channels", admin.jwt(), Map.of(
                    "name","route-check","type","mock","baseUrl","http://127.0.0.1:"+server.getAddress().getPort()+"/v1",
                    "apiKey",secret,"priority",4,"weight",5,
                    "abilities",List.of(Map.of("groupName","default","model",model)))),201);
            long channelId = channel.path("id").asLong();
            var list = http("GET", "/api/admin/channels", admin.jwt(), null);
            assertEquals(200, list.statusCode());
            assertFalse(list.body().contains(secret));
            assertFalse(list.body().contains("apiKeyEnc"));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM abilities WHERE channel_id=? AND priority=4 AND weight=5",
                    Integer.class, channelId));
            assertTrue(read(http("POST","/api/admin/channels/"+channelId+"/test",admin.jwt(),null),200).path("reachable").asBoolean());
            assertEquals(200, http("POST","/v1/chat/completions",key,prompt).statusCode());
            var updated = read(http("PATCH", "/api/admin/channels", admin.jwt(), Map.of("id",channelId,"weight",12,"status",2)), 200);
            assertEquals(2, updated.path("status").asInt());
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM abilities WHERE channel_id=? AND weight=12",
                    Integer.class, channelId));
            assertEquals(503, http("POST","/v1/chat/completions",key,prompt).statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void paginatesEqualTimestampsAndScopesLogsUsageAndLedgerByUser() throws Exception {
        var current = login(1);
        var other = login(1);
        String first = requestId(), second = requestId(), foreign = requestId();
        for (var row : List.of(Map.entry(current.identity(), first), Map.entry(current.identity(), second), Map.entry(other.identity(), foreign))) {
            jdbc.update("""
                    INSERT INTO request_logs(request_id,user_id,token_id,model,is_stream,prompt_tokens,completion_tokens,
                                             cached_tokens,cost,status_code,latency_ms,created_at)
                    VALUES(?,?,?,'mock',0,3,5,1,12,200,10,'2026-01-05 12:05:06.123')
                    """, row.getValue(), row.getKey().user(), row.getKey().token());
        }
        var one = read(http("GET","/api/logs?limit=1", current.jwt(), null),200);
        assertEquals(second, one.path("items").path(0).path("requestId").asText());
        var two = read(http("GET","/api/logs?limit=1&cursor="+one.path("nextCursor").asText(), current.jwt(),null),200);
        assertEquals(first, two.path("items").path(0).path("requestId").asText());
        assertTrue(two.path("nextCursor").isNull());
        assertEquals(0, read(http("GET","/api/logs?requestId="+foreign, current.jwt(),null),200).path("items").size());
        assertEquals(400, http("GET","/api/logs?cursor=garbage",current.jwt(),null).statusCode());
        var usage = read(http("GET","/api/stats/usage?from=2026-01-05&to=2026-01-05",current.jwt(),null),200);
        assertEquals(1, usage.size());
        assertEquals(2, usage.path(0).path("calls").asInt());
        assertEquals("24", usage.path(0).path("cost").asText());
        fund(current.identity());
        fund(other.identity());
        var ledger = read(http("GET","/api/ledger?limit=1",current.jwt(),null),200);
        assertEquals(1, ledger.path("items").size());
        assertEquals(2, ledger.path("items").path(0).path("ownerType").asInt());
        assertEquals("10000", ledger.path("items").path(0).path("balanceAfter").asText());
        assertTrue(ledger.path("nextCursor").isNull());
    }

    private void fund(Identity id) {
        for (var account : jdbc.queryForList("""
                SELECT id FROM quota_accounts WHERE (owner_type=1 AND owner_id=?) OR (owner_type=2 AND owner_id=?)
                """, Long.class,id.department(),id.user())) {
            allocate(account,10000);
        }
    }

    private record Session(Identity identity, String jwt) { }

    private Session login(int role) throws Exception {
        var who = identity(null);
        String password = UUID.randomUUID().toString();
        jdbc.update("UPDATE users SET role=?,password_hash=? WHERE id=?",role,passwords.encode(password),who.user());
        String name = jdbc.queryForObject("SELECT username FROM users WHERE id=?",String.class,who.user());
        String jwt = read(http("POST", "/api/auth/login",null,Map.of("username",name,"password",password)),200).path("token").asText();
        return new Session(who,jwt);
    }

    private String requestId() { return UUID.randomUUID().toString().replace("-",""); }

    private JsonNode read(HttpResponse<String> response, int code) throws Exception {
        assertEquals(code, response.statusCode());
        return json.readTree(response.body());
    }

    private void assertForbidden(HttpResponse<String> response) throws Exception {
        assertEquals(403, response.statusCode());
        assertEquals("forbidden", json.readTree(response.body()).path("error").path("code").asText());
    }

    private HttpResponse<String> http(String method, String path, String token, Object input) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(10));
        if(token != null) { req.header("Authorization","Bearer "+token); }
        var body = input == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(input));
        if(input != null) { req.header("Content-Type","application/json"); }
        try(var client = HttpClient.newHttpClient()){
            return client.send(req.method(method,body).build(),HttpResponse.BodyHandlers.ofString());
        }
    }
}
