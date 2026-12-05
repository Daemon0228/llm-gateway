package dev.daemon.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.billing.QuotaRepository;
import dev.daemon.gateway.model.UserAccount;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class GatewayEndToEndTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private QuotaRepository quotaRepository;

    private record ProvisionedClient(long userId, String apiKey) {
    }

    private ProvisionedClient provisionClient(long quotaBalance, boolean unlimited, int rpmLimit, int tpmLimit) throws Exception {
        String uname = "e2e-" + UUID.randomUUID();
        MvcResult uRes = mockMvc.perform(post("/admin/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","quotaBalance":%d,"unlimitedQuota":%s}
                                """.formatted(uname, quotaBalance, unlimited)))
                .andExpect(status().isOk())
                .andReturn();
        long userId = mapper.readTree(uRes.getResponse().getContentAsString()).get("id").asLong();

        MvcResult tRes = mockMvc.perform(post("/admin/tokens")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":%d,"name":"key1","rpmLimit":%d,"tpmLimit":%d}
                                """.formatted(userId, rpmLimit, tpmLimit)))
                .andExpect(status().isOk())
                .andReturn();
        String apiKey = mapper.readTree(tRes.getResponse().getContentAsString()).get("apiKey").asText();
        return new ProvisionedClient(userId, apiKey);
    }

    private void addChannel(String name, String baseUrl, String models, int priority) throws Exception {
        mockMvc.perform(post("/admin/channels")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"%s","providerType":"MOCK","baseUrl":"%s","apiKey":"k","models":"%s","priority":%d,"weight":100}
                                """.formatted(name, baseUrl, models, priority)))
                .andExpect(status().isOk());
    }

    @Test
    void rejectsMissingOrInvalidApiKeyWith401() throws Exception {
        mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"mock-fast","messages":[{"role":"user","content":"hello"}]}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("missing_api_key"));

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer sk-invalid-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"mock-fast","messages":[{"role":"user","content":"hello"}]}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("invalid_api_key"));
    }

    @Test
    void syncCompletionFailoverBillingLogsAndAnalyticsWorkEndToEnd() throws Exception {
        // Primary failing channel (priority 100) + healthy backup (priority 50)
        String model = "e2e-failover-" + UUID.randomUUID().toString().substring(0, 6);
        addChannel("primary-down", "mock://fail-500", model, 100);
        addChannel("backup-ok", "mock://ok", model, 50);

        ProvisionedClient client = provisionClient(500_000L, false, 60, 100_000);

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + client.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"%s","messages":[{"role":"user","content":"Test failover and TCC billing"}],"max_tokens":64,"stream":false}
                                """.formatted(model)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.choices[0].message.content", containsString("backup-ok")))
                .andExpect(jsonPath("$.usage.total_tokens").isNumber());

        UserAccount after = quotaRepository.findUserById(client.userId()).orElseThrow();
        assertEquals(0L, after.frozenQuota());
        assertTrue(after.quotaBalance() < 500_000L);

        // Verify cursor logs & SQL usage analytics reconcile exact billed cost
        MvcResult logRes = mockMvc.perform(get("/admin/logs").param("userId", String.valueOf(client.userId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].model").value(model))
                .andReturn();
        JsonNode logNode = mapper.readTree(logRes.getResponse().getContentAsString());
        long loggedCost = logNode.get("items").get(0).get("costQuota").asLong();
        assertEquals(500_000L - loggedCost, after.quotaBalance());

        mockMvc.perform(get("/admin/analytics/usage").param("userId", String.valueOf(client.userId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCalls").value(1))
                .andExpect(jsonPath("$.totalCostQuota").value(loggedCost));
    }

    @Test
    void streamingSseCompletionForwardsChunksAndSettlesQuota() throws Exception {
        String model = "e2e-stream-" + UUID.randomUUID().toString().substring(0, 6);
        addChannel("stream-ok", "mock://ok", model, 10);
        ProvisionedClient client = provisionClient(500_000L, false, 60, 100_000);

        MvcResult mvcResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + client.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"%s","messages":[{"role":"user","content":"Stream response please"}],"max_tokens":64,"stream":true}
                                """.formatted(model)))
                .andExpect(request().asyncStarted())
                .andReturn();

        MvcResult finalRes = mockMvc.perform(asyncDispatch(mvcResult))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andReturn();

        String body = finalRes.getResponse().getContentAsString();
        assertTrue(body.contains("chat.completion.chunk"));
        assertTrue(body.contains("[DONE]"));

        UserAccount after = quotaRepository.findUserById(client.userId()).orElseThrow();
        assertEquals(0L, after.frozenQuota());
        assertTrue(after.quotaBalance() < 500_000L);
    }

    @Test
    void enforcesRateLimit429WithRetryAfterAndQuota402() throws Exception {
        String model = "e2e-rl-" + UUID.randomUUID().toString().substring(0, 6);
        addChannel("rl-ok", "mock://ok", model, 10);

        // 1 RPM limit -> 2nd request must return 429 + Retry-After
        ProvisionedClient limited = provisionClient(500_000L, false, 1, 100_000);
        String body = """
                {"model":"%s","messages":[{"role":"user","content":"ping"}],"max_tokens":16}
                """.formatted(model);

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + limited.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + limited.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", notNullValue()))
                .andExpect(jsonPath("$.error.code").value("rate_limit_exceeded"));

        // Zero-balance non-unlimited user must get 402 insufficient_quota
        ProvisionedClient broke = provisionClient(0L, false, 60, 100_000);
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + broke.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error.code").value("insufficient_quota"));
    }

    @Test
    void midStreamAbortSettlesOnlyPartialChunksAndLeavesZeroFrozenQuota() throws Exception {
        String model = "e2e-abort-" + UUID.randomUUID().toString().substring(0, 6);
        addChannel("stream-abort", "mock://stream-abort", model, 10);
        ProvisionedClient client = provisionClient(500_000L, false, 60, 100_000);

        MvcResult mvcResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + client.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"%s","messages":[{"role":"user","content":"Abort test"}],"max_tokens":64,"stream":true}
                                """.formatted(model)))
                .andExpect(request().asyncStarted())
                .andReturn();

        try {
            mockMvc.perform(asyncDispatch(mvcResult));
        } catch (Exception ignored) {
            // Expected ServletException wrapping simulated mid-stream upstream error
        }

        UserAccount after = quotaRepository.findUserById(client.userId()).orElseThrow();
        assertEquals(0L, after.frozenQuota());
        assertTrue(after.quotaBalance() < 500_000L && after.quotaBalance() > 490_000L);
    }

    @Test
    void healthzAndAdminChannelsEndpointsWork() throws Exception {
        mockMvc.perform(get("/healthz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        mockMvc.perform(get("/admin/channels"))
                .andExpect(status().isOk());
    }
}
