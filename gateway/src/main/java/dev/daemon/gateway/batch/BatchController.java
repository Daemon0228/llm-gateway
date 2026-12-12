package dev.daemon.gateway.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.auth.SkKeyFilter;
import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.relay.ChatRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/v1/batches")
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "gatewayKey")
@ConditionalOnProperty(name = "gateway.batch.enabled", havingValue = "true")
public class BatchController {
    private final BatchMapper batches;
    private final ChargeService charges;
    private final ObjectMapper json;

    public BatchController(BatchMapper batches, ChargeService charges, ObjectMapper json) {
        this.batches = batches;
        this.charges = charges;
        this.json = json;
    }

    public record ItemView(String requestId, String status, int attempts, JsonNode result, String error) {}
    public record Progress(String id, String status, int total, int succeeded, int failed, List<ItemView> items) {}

    @io.swagger.v3.oas.annotations.Operation(summary = "提交 1 到 100 条非流式请求，同一用户的幂等键复用原作业")
    @PostMapping
    @Transactional
    public Map<String, String> submit(@RequestAttribute(SkKeyFilter.PRINCIPAL) TokenPrincipal principal,
             @io.swagger.v3.oas.annotations.Parameter(required = true)
             @RequestHeader(value = "Idempotency-Key", required = false) String key, @RequestBody JsonNode input) {
        JsonNode requests = input.path("requests");
        if (key == null || !key.matches("[!-~]{1,64}") || !requests.isArray() || requests.isEmpty()
                || requests.size() > 100 || input.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1048576) {
            throw new GatewayException(400, "invalid_batch", "Provide an idempotency key and 1 to 100 requests (1 MiB max)");
        }
        for (var body : requests) {
            var request = ChatRequest.parse(body);
            if (request.stream()) {
                throw new GatewayException(400, "invalid_batch", "Batch requests do not support streaming");
            }
            if (!principal.allows(request.model())) {
                throw new GatewayException(403, "model_not_allowed", "This API key cannot use the requested model");
            }
        }
        String id = uuid();
        batches.create(id, principal.userId(), principal.tokenId(), key, requests.size());
        String existing = batches.existing(principal.userId(), key);
        if (id.equals(existing)) {
            for (var body : requests) { batches.add(id, uuid(), body.toString()); }
            batches.enqueueAll(id);
        }
        return Map.of("id", existing);
    }

    @io.swagger.v3.oas.annotations.Operation(summary = "获取本人批次进度与结果")
    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public Progress progress(@RequestAttribute(SkKeyFilter.PRINCIPAL) TokenPrincipal principal,
                             @PathVariable String id) {
        var job = batches.owned(id, principal.userId());
        if (job == null) { throw missing(); }
        var views = new ArrayList<ItemView>();
        for (var item : batches.items(id)) {
            try {
                views.add(new ItemView(item.requestId(), item.status(), item.attempts(),
                        item.result() == null ? null : json.readTree(item.result()), item.error()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new IllegalStateException("Invalid stored batch result");
            }
        }
        return new Progress(job.id(), job.status(), job.total(), job.succeeded(), job.failed(), views);
    }

    @io.swagger.v3.oas.annotations.Operation(summary = "取消未开始的请求，运行中的请求仍会结算")
    @PostMapping("/{id}/cancel")
    @Transactional
    public Map<String, String> cancel(@RequestAttribute(SkKeyFilter.PRINCIPAL) TokenPrincipal principal,
                                      @PathVariable String id) {
        var job = batches.lock(id);
        if (job == null || job.userId() != principal.userId()) { throw missing(); }
        if (batches.cancel(id) == 0) { return Map.of("id", job.id(), "status", job.status()); }
        // 已进入重试队列的子项还可能持有冻结额度。
        for (var item : batches.items(id)) {
            if ("PENDING".equals(item.status()) && item.attempts() > 0) { charges.release(item.requestId()); }
        }
        batches.cancelPending(id);
        return Map.of("id", job.id(), "status", "CANCELLED");
    }

    private static GatewayException missing() { return new GatewayException(404, "batch_not_found", "Batch not found"); }
    private static String uuid() { return UUID.randomUUID().toString().replace("-", ""); }
}
