package dev.daemon.gateway.admin;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.billing.SupplierReconcileMapper;
import dev.daemon.gateway.billing.SupplierReconcileService;
import dev.daemon.gateway.config.GatewayException;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

@RestController
@RequestMapping("/api/admin/reconcile/supplier")
@SecurityRequirement(name = "managementJwt")
public class AdminSupplierReconcileController {
    private final SupplierReconcileService service;
    private final Clock clock;

    public AdminSupplierReconcileController(SupplierReconcileService service, Clock clock) {
        this.service = service;
        this.clock = clock;
    }

    @PostMapping("/import")
    public SupplierReconcileService.ImportResult importCsv(@AuthenticationPrincipal AdminPrincipal caller,
                                                           @RequestBody ImportRequest body) {
        if (body == null || body.channelId() == null) {
            throw AdminInput.invalid("channelId is required");
        }
        LocalDate date = parseDate(body.bizDate(), LocalDate.now(clock));
        return service.importCsv(body.channelId(), date, body.filename(), body.csv(), caller.username());
    }

    @GetMapping("/diffs")
    public List<SupplierReconcileMapper.DiffView> diffs(
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(name = "status", required = false) String status) {
        LocalDate target = date == null || date.isBlank() ? null : parseDate(date, null);
        return service.listDiffs(target, status);
    }

    @GetMapping("/summary")
    public SupplierReconcileService.DailySummary summary(@RequestParam(name = "date", required = false) String date) {
        return service.summary(parseDate(date, LocalDate.now(clock)));
    }

    @PatchMapping("/diffs/{id}")
    public SupplierReconcileMapper.DiffView resolve(@AuthenticationPrincipal AdminPrincipal caller,
                                                    @PathVariable long id,
                                                    @RequestBody ResolveRequest body) {
        if (body == null) { throw AdminInput.invalid("Resolution payload is required"); }
        return service.resolve(id, body.status(), body.note(), caller.username());
    }

    private LocalDate parseDate(String raw, LocalDate fallback) {
        if (raw == null || raw.isBlank()) { return fallback; }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException bad) {
            throw new GatewayException(400, "invalid_date", "Date must be YYYY-MM-DD");
        }
    }

    public record ImportRequest(Long channelId, String bizDate, String filename, String csv) { }
    public record ResolveRequest(String status, String note) { }
}
