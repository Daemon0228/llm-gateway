package dev.daemon.gateway.admin;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.auth.TokenCache;
import dev.daemon.gateway.auth.TokenHash;
import dev.daemon.gateway.billing.QuotaAdjustmentService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.mapper.TokenAdminMapper;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;

import static dev.daemon.gateway.admin.AdminInput.*;

@RestController
@RequestMapping("/api/tokens")
@SecurityRequirement(name="managementJwt")
public class TokenAdminController {
    private final TokenAdminMapper mapper;
    private final TokenCache cache;
    private final QuotaAdjustmentService adjustments;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();

    public TokenAdminController(TokenAdminMapper mapper, TokenCache cache, QuotaAdjustmentService adjustments,
                                org.springframework.transaction.PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.cache = cache;
        this.adjustments = adjustments;
        tx = new TransactionTemplate(manager);
    }

    @GetMapping
    public List<TokenAdminMapper.View> list(@AuthenticationPrincipal AdminPrincipal caller) {
        return mapper.list(caller.userId());
    }

    @PostMapping
    public ResponseEntity<Created> create(@AuthenticationPrincipal AdminPrincipal caller, @RequestBody Create body) {
        String name = required(body.name(), 64, "Key name");
        if (body.quota() != null && body.quota() < 0) { throw invalid("Initial quota must be non-negative"); }
        var raw = new byte[24];
        random.nextBytes(raw);
        String key = "sk-" + HexFormat.of().formatHex(raw);
        var token = new TokenAdminMapper.NewToken(caller.userId(), name, TokenHash.sha256(key),
                key.substring(0, 10), nonnegative(body.rpmLimit(), 60, "RPM"),
                nonnegative(body.tpmLimit(), 100000, "TPM"), models(body.models()),
                body.expiresAt());
        var result = tx.execute(status -> {
            mapper.create(token);
            if (body.quota() != null) {
                var account = new TokenAdminMapper.NewAccount(token.id, body.quota());
                mapper.createAccount(account);
                mapper.bind(token.id, account.id);
                if (account.quota > 0) { mapper.allocate(account.id, account.quota, caller.username()); }
            }
            return new Created(key, mapper.owned(caller.userId(), token.id));
        });
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(result);
    }

    @PatchMapping
    public TokenAdminMapper.View update(@AuthenticationPrincipal AdminPrincipal caller, @RequestBody Edit body) {
        if (body.id() == null || body.id() <= 0) { throw invalid("Key id is required"); }
        var result = tx.execute(status -> {
            if (mapper.lockOwned(caller.userId(), body.id()) == null) {
                throw new GatewayException(404, "token_not_found", "Key does not exist");
            }
            var current = mapper.owned(caller.userId(), body.id());
            int enabled = body.status() == null ? current.status() : body.status();
            if (enabled != 0 && enabled != 1) { throw invalid("Status must be 0 or 1"); }
            var expiry = Boolean.TRUE.equals(body.clearExpiry()) ? null
                    : body.expiresAt() != null ? body.expiresAt() : current.expiresAt();
            mapper.update(caller.userId(), current.id(),
                    body.name() == null ? current.name() : required(body.name(), 64, "Key name"),
                    nonnegative(body.rpmLimit(), current.rpmLimit(), "RPM"),
                    nonnegative(body.tpmLimit(), current.tpmLimit(), "TPM"),
                    body.models() == null ? current.models() : models(body.models()), expiry, enabled);
            if (body.quotaDelta() != null) {
                if (body.quotaDelta() == 0) {
                    throw invalid("A non-zero quota delta is required");
                }
                if (current.accountId() == null || body.quotaVersion() == null || body.quotaVersion() < 0) {
                    throw invalid("An existing Key quota and version are required");
                }
                adjustments.adjust(current.accountId(), body.quotaVersion(), body.quotaDelta(), caller.username());
            }
            return mapper.owned(caller.userId(), current.id());
        });
        cache.evict(result.keyHash(), result.authVersion());
        return result;
    }

    private String models(List<String> input) {
        if (input == null || input.isEmpty()) { return null; }
        String value = String.join(",", names(input, 64, 64, "Model"));
        if (value.length() > 512) { throw invalid("Combined model list is too long"); }
        return value;
    }

    public record Create(String name, Integer rpmLimit, Integer tpmLimit, List<String> models,
                         LocalDateTime expiresAt, Long quota) { }
    public record Edit(Long id, String name, Integer rpmLimit, Integer tpmLimit, List<String> models,
                       LocalDateTime expiresAt, Boolean clearExpiry, Integer status, Long quotaDelta,
                       Integer quotaVersion) { }
    public record Created(String key, TokenAdminMapper.View token) { }
}
