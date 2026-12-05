package dev.daemon.gateway.controller;

import dev.daemon.gateway.auth.TokenAuthService;
import dev.daemon.gateway.billing.QuotaRepository;
import dev.daemon.gateway.logging.AsyncCallLogService;
import dev.daemon.gateway.logging.CallLogRepository;
import dev.daemon.gateway.model.CallLogEntry;
import dev.daemon.gateway.model.Channel;
import dev.daemon.gateway.model.CursorPage;
import dev.daemon.gateway.model.UsageAnalyticsSummary;
import dev.daemon.gateway.model.UserAccount;
import dev.daemon.gateway.routing.ChannelRepository;
import dev.daemon.gateway.routing.ChannelRouter;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class AdminController {

    public record CreateUserRequest(String username, long quotaBalance, boolean unlimitedQuota) {
    }

    public record CreateTokenRequest(long userId, String name, int rpmLimit, int tpmLimit) {
    }

    public record CreateChannelRequest(
            String name,
            String providerType,
            String baseUrl,
            String apiKey,
            String models,
            int priority,
            int weight
    ) {
    }

    private final QuotaRepository quotaRepository;
    private final TokenAuthService tokenAuthService;
    private final ChannelRepository channelRepository;
    private final ChannelRouter channelRouter;
    private final CallLogRepository callLogRepository;
    private final AsyncCallLogService asyncCallLogService;

    public AdminController(
            QuotaRepository quotaRepository,
            TokenAuthService tokenAuthService,
            ChannelRepository channelRepository,
            ChannelRouter channelRouter,
            CallLogRepository callLogRepository,
            AsyncCallLogService asyncCallLogService
    ) {
        this.quotaRepository = quotaRepository;
        this.tokenAuthService = tokenAuthService;
        this.channelRepository = channelRepository;
        this.channelRouter = channelRouter;
        this.callLogRepository = callLogRepository;
        this.asyncCallLogService = asyncCallLogService;
    }

    @GetMapping("/healthz")
    public Map<String, Object> healthz() {
        return Map.of("status", "ok", "pendingLogs", asyncCallLogService.getPendingCount());
    }

    @PostMapping("/admin/users")
    public UserAccount createUser(@RequestBody CreateUserRequest req) {
        return quotaRepository.createUser(req.username(), req.quotaBalance(), req.unlimitedQuota());
    }

    @GetMapping("/admin/users/{userId}")
    public ResponseEntity<UserAccount> getUser(@PathVariable long userId) {
        return quotaRepository.findUserById(userId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/admin/tokens")
    public Map<String, Object> createToken(@RequestBody CreateTokenRequest req) {
        int rpm = req.rpmLimit() > 0 ? req.rpmLimit() : 60;
        int tpm = req.tpmLimit() > 0 ? req.tpmLimit() : 100_000;
        TokenAuthService.CreatedToken created = tokenAuthService.createToken(req.userId(), req.name(), rpm, tpm);
        return Map.of(
                "token", created.token(),
                "apiKey", created.plaintextKey()
        );
    }

    @PostMapping("/admin/channels")
    public Channel createChannel(@RequestBody CreateChannelRequest req) {
        int weight = req.weight() > 0 ? req.weight() : 100;
        return channelRepository.create(
                req.name(),
                req.providerType(),
                req.baseUrl(),
                req.apiKey() == null ? "mock-key" : req.apiKey(),
                req.models(),
                req.priority(),
                weight
        );
    }

    @GetMapping("/admin/channels")
    public List<Map<String, Object>> listChannels() {
        return channelRepository.findAll().stream().map(ch -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", ch.id());
            item.put("name", ch.name());
            item.put("providerType", ch.providerType());
            item.put("baseUrl", ch.baseUrl());
            item.put("models", ch.models());
            item.put("priority", ch.priority());
            item.put("weight", ch.weight());
            item.put("status", ch.status());
            item.put("circuitState", channelRouter.getBreakerState(ch.id()).name());
            return item;
        }).toList();
    }

    @GetMapping("/admin/logs")
    public CursorPage<CallLogEntry> getLogs(
            @RequestParam long userId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit
    ) {
        asyncCallLogService.flushNow();
        return callLogRepository.findByUserCursor(userId, cursor, limit);
    }

    @GetMapping("/admin/analytics/usage")
    public UsageAnalyticsSummary getUsageAnalytics(
            @RequestParam long userId,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to
    ) {
        asyncCallLogService.flushNow();
        Instant end = to != null ? to : Instant.now().plus(1, ChronoUnit.DAYS);
        Instant start = from != null ? from : Instant.now().minus(30, ChronoUnit.DAYS);
        return callLogRepository.aggregateUsage(userId, start, end);
    }
}
