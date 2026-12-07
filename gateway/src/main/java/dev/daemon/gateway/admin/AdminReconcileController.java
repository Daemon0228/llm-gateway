package dev.daemon.gateway.admin;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;

import dev.daemon.gateway.billing.ReconcileDiff;
import dev.daemon.gateway.billing.ReconcileMapper;
import dev.daemon.gateway.config.GatewayException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

@RestController
@SecurityRequirement(name="managementJwt")
public class AdminReconcileController {
    private final ReconcileMapper reconcileMapper;
    private final Clock clock;

    public AdminReconcileController(ReconcileMapper reconcileMapper, Clock clock) {
        this.reconcileMapper = reconcileMapper;
        this.clock = clock;
    }

    @GetMapping("/api/admin/reconcile/diffs")
    public ReconcileDiffsResponse listDiffs(@RequestParam(name = "date", required = false) String date) {
        LocalDate target = resolveDate(date);
        return new ReconcileDiffsResponse(target, reconcileMapper.findByDate(target));
    }

    private LocalDate resolveDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return LocalDate.now(clock).minusDays(1);
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException malformed) {
            throw new GatewayException(400, "invalid_date", "Query parameter date must be YYYY-MM-DD");
        }
    }

    public record ReconcileDiffsResponse(LocalDate date, List<ReconcileDiff> diffs) { }
}
