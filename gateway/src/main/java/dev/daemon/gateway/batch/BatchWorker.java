package dev.daemon.gateway.batch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.auth.TokenAuthService;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.billing.PriceService;
import dev.daemon.gateway.config.GatewayException;
import dev.daemon.gateway.log.RequestLogWriter;
import dev.daemon.gateway.ratelimit.RateLimiter;
import dev.daemon.gateway.relay.ChatRequest;
import dev.daemon.gateway.relay.RelayService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "gateway.batch.enabled", havingValue = "true")
public class BatchWorker {
    private static final List<String> RETRIES = List.of("retry.1", "retry.10", "retry.60");
    private final BatchMapper batches;
    private final TokenAuthService tokens;
    private final PriceService prices;
    private final ChargeService charges;
    private final RateLimiter limiter;
    private final RelayService relay;
    private final RequestLogWriter logs;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    public BatchWorker(BatchMapper batches, TokenAuthService tokens, PriceService prices, ChargeService charges,
                       RateLimiter limiter, RelayService relay, RequestLogWriter logs, ObjectMapper json,
                       PlatformTransactionManager manager) {
        this.batches = batches;
        this.tokens = tokens;
        this.prices = prices;
        this.charges = charges;
        this.limiter = limiter;
        this.relay = relay;
        this.logs = logs;
        this.json = json;
        this.tx = new TransactionTemplate(manager);
    }

    record Claim(BatchMapper.Job job, BatchMapper.Item item, String owner) {}

    Claim claim(BatchMapper.Ticket ticket) {
        return tx.execute(status -> {
            String jobId = batches.jobId(ticket.id());
            if (jobId == null) { return null; }
            var job = batches.lock(jobId);
            String owner = UUID.randomUUID().toString();
            if (batches.claim(ticket.id(), ticket.generation(), owner) == 0) { return null; }
            return new Claim(job, batches.item(ticket.id()), owner);
        });
    }

    public void process(BatchMapper.Ticket ticket) {
        Claim current = claim(ticket);
        if (current == null) { return; }
        var item = current.item();
        var job = current.job();
        String id = item.requestId();
        try {
            if (item.attempts() > 4) {
                fail(current, "lease_exhausted", true);
                return;
            }
            var principal = tokens.forBatch(job.tokenId(), job.userId());
            var payload = json.readTree(item.body());
            var request = ChatRequest.parse(payload.get("request"));
            if (!principal.allows(request.model())) {
                throw new GatewayException(403, "model_not_allowed", "Model is no longer allowed");
            }
            var quote = payload.has("quote")
                    ? json.treeToValue(payload.get("quote"), PriceService.Quote.class) : prices.quote(request);
            if (limiter.retryAfterSeconds(principal.tokenId(), principal.rpmLimit(), principal.tpmLimit(),
                    quote.estimatedTokens(), id + "-" + item.attempts()) > 0) {
                throw new GatewayException(429, "rate_limit_exceeded", "Batch rate limit reached");
            }
            // 保留首次预扣价格，不能因重试期间调价改变结算依据。
            if (!payload.has("quote") && batches.snapshot(item.id(), current.owner(), json.writeValueAsString(quote)) == 0) {
                return;
            }
            Integer bill = batches.bill(id);
            if (bill == null) {
                charges.reserve(id, principal, request.model(), quote.pre());
            } else if (bill != 1) {
                fail(current, "billing_closed", false);
                return;
            }
            var result = relay.forwardBatch(principal, request, id, quote);
            if (succeed(current, result)) { logs.enqueue(result.log()); }
        } catch (GatewayException error) {
            fail(current, error.code(), error.status() == 429 || error.status() >= 500);
        } catch (JsonProcessingException invalid) {
            fail(current, "invalid_payload", false);
        }
    }

    boolean succeed(Claim claim, RelayService.BatchResult result) {
        return Boolean.TRUE.equals(tx.execute(txStatus -> {
            var item = claim.item();
            batches.lock(item.jobId());
            if (batches.write(item.id(), claim.owner(), "SUCCEEDED", result.body(), null) != 1) { return false; }
            if (!charges.settle(item.requestId(), result.log().cost())) {
                throw new IllegalStateException("Reservation no longer open");
            }
            batches.addProgress(item.jobId(), 1, 0);
            batches.finish(item.jobId());
            return true;
        }));
    }

    void fail(Claim claim, String code, boolean retryable) {
        tx.executeWithoutResult(txStatus -> {
            var item = claim.item();
            var job = batches.lock(item.jobId());
            boolean retry = retryable && item.attempts() <= RETRIES.size() && "RUNNING".equals(job.status());
            if (batches.write(item.id(), claim.owner(), retry ? "PENDING" : "FAILED", null, code) != 1) { return; }
            if (retry) {
                batches.enqueue(item.id(), item.attempts(), RETRIES.get(item.attempts() - 1));
                return;
            }
            charges.release(item.requestId());
            batches.addProgress(item.jobId(), 0, 1);
            batches.finish(item.jobId());
            if (retryable && item.attempts() > RETRIES.size()) {
                batches.enqueue(item.id(), item.attempts(), "dead");
            }
        });
    }
}
