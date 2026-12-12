package dev.daemon.gateway.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.auth.SkKeyFilter;
import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.relay.ChatRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigInteger;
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

    // 微元按十进制字符串输出，避免浏览器解析大额整数时舍入。
    public record ItemView(String requestId, String status, int attempts, JsonNode result, String error,
                           String billingStatus, String costMicro, String frozenMicro) {}
    public record Progress(String id, String status, int total, int succeeded, int failed, List<ItemView> items,
                           String costMicro, String frozenMicro) {}
    public record History(List<BatchMapper.Summary> items, String nextCursor) {}

    @io.swagger.v3.oas.annotations.Operation(summary = "按时间倒序分页查询本人批次")
    @GetMapping
    @Transactional(readOnly = true)
    public History history(@RequestAttribute(SkKeyFilter.PRINCIPAL) TokenPrincipal principal,
                           @RequestParam(defaultValue = "20") int limit,
                           @RequestParam(required = false) String before) {
        if (limit < 1 || limit > 100 || (before != null && !before.matches("[a-f0-9]{32}"))) {
            throw new GatewayException(400, "invalid_batch_history", "Use a limit of 1 to 100 and a valid cursor");
        }
        long user = principal.userId();
        var beforeTime = before == null ? null : batches.cursorTime(user, before);
        if (before != null && beforeTime == null) { throw missing(); }
        var rows = batches.history(user, beforeTime, before, limit + 1);
        if (rows.size() <= limit) { return new History(rows, null); }
        return new History(rows.subList(0, limit), rows.get(limit - 1).id());
    }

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
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Progress progress(@RequestAttribute(SkKeyFilter.PRINCIPAL) TokenPrincipal principal,
                             @PathVariable String id,
                             @io.swagger.v3.oas.annotations.Parameter(description =
                                     "与当前成功数相同时省略结果正文，仍返回每项状态与最新账务")
                             @RequestParam(required = false) Integer knownSucceeded) {
        if (knownSucceeded != null && (knownSucceeded < 0 || knownSucceeded > 100)) {
            throw new GatewayException(400, "invalid_batch_progress", "Use a knownSucceeded count of 0 to 100");
        }
        var job = batches.owned(id, principal.userId());
        if (job == null) { throw missing(); }
        var views = new ArrayList<ItemView>();
        BigInteger settled = BigInteger.ZERO;
        BigInteger frozen = BigInteger.ZERO;
        boolean includeResults = knownSucceeded == null || knownSucceeded != job.succeeded();
        for (var item : batches.itemProgress(id, includeResults)) {
            if (item.costMicro() != null) { settled = settled.add(BigInteger.valueOf(item.costMicro())); }
            if (item.frozenMicro() != null) { frozen = frozen.add(BigInteger.valueOf(item.frozenMicro())); }
            try {
                views.add(new ItemView(item.requestId(), item.status(), item.attempts(),
                        item.result() == null ? null : json.readTree(item.result()), item.error(),
                        item.billingStatus(), decimal(item.costMicro()), decimal(item.frozenMicro())));
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new IllegalStateException("Invalid stored batch result");
            }
        }
        return new Progress(job.id(), job.status(), job.total(), job.succeeded(), job.failed(), views,
                settled.toString(), frozen.toString());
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
        for (var requestId : batches.pendingReservations(id)) {
            charges.release(requestId);
        }
        batches.cancelPending(id);
        return Map.of("id", job.id(), "status", "CANCELLED");
    }

    private static String decimal(Long amount) { return amount == null ? null : amount.toString(); }
    private static GatewayException missing() { return new GatewayException(404, "batch_not_found", "Batch not found"); }
    private static String uuid() { return UUID.randomUUID().toString().replace("-", ""); }
}
