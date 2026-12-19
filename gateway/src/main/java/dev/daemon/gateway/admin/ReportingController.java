package dev.daemon.gateway.admin;

import dev.daemon.gateway.auth.AdminPrincipal;
import dev.daemon.gateway.mapper.ReportingMapper;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

@RestController
@SecurityRequirement(name="managementJwt")
public class ReportingController {
    private final ReportingMapper reports;
    private final Clock clock;

    public ReportingController(ReportingMapper reports, Clock clock) {
        this.reports = reports;
        this.clock = clock;
    }

    @GetMapping("/api/logs")
    public PageCursor.Page<ReportingMapper.Log> logs(@AuthenticationPrincipal AdminPrincipal caller,
            @RequestParam(required=false) String cursor, @RequestParam(defaultValue="25") int limit,
            @RequestParam(required=false) String requestId) {
        var after = PageCursor.read(cursor);
        int size = PageCursor.limit(limit);
        return PageCursor.page(reports.logs(caller.userId(), filter(requestId), after.time(), after.id(), size + 1),
                size, row -> new PageCursor(row.createdAt(), row.id()));
    }

    @GetMapping("/api/logs/{requestId}/attempts")
    public List<ReportingMapper.Attempt> attempts(@AuthenticationPrincipal AdminPrincipal caller,
            @PathVariable String requestId) {
        String id = filter(requestId);
        if (id == null) { throw AdminInput.invalid("Invalid request ID"); }
        return reports.attempts(caller.userId(), id);
    }

    @GetMapping("/api/ledger")
    public PageCursor.Page<ReportingMapper.Ledger> ledger(@AuthenticationPrincipal AdminPrincipal caller,
            @RequestParam(required=false) String cursor, @RequestParam(defaultValue="25") int limit,
            @RequestParam(required=false) String requestId) {
        var after = PageCursor.read(cursor);
        int size = PageCursor.limit(limit);
        return PageCursor.page(reports.ledger(caller.userId(), filter(requestId), after.time(), after.id(), size + 1),
                size, row -> new PageCursor(row.createdAt(), row.id()));
    }

    @GetMapping("/api/stats/usage")
    public List<ReportingMapper.Usage> usage(@AuthenticationPrincipal AdminPrincipal caller,
            @RequestParam(required=false) LocalDate from, @RequestParam(required=false) LocalDate to) {
        LocalDate last = to == null ? LocalDate.now(clock) : to;
        LocalDate first = from == null ? last.minusDays(6) : from;
        if (last.isBefore(first) || ChronoUnit.DAYS.between(first, last) > 365
                || first.getYear() < 1000 || last.getYear() >= 9999) {
            throw AdminInput.invalid("Usage dates must describe a range of at most 366 days");
        }
        return reports.usage(caller.userId(), first.atStartOfDay(), last.plusDays(1).atStartOfDay());
    }

    private String filter(String value) {
        if (value == null || value.isBlank()) { return null; }
        if (!value.matches("[0-9a-f]{32}")) { throw AdminInput.invalid("Invalid request ID"); }
        return value;
    }
}
