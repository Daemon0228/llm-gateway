package dev.daemon.gateway.billing;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import dev.daemon.gateway.config.GatewayException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class SupplierReconcileService {
    private static final Set<String> AMBIGUOUS_ATTEMPT_STATUSES = Set.of(
            "DISPATCHING", "UNKNOWN_OUTCOME", "RETRYABLE_ERROR");

    private final SupplierReconcileMapper mapper;
    private final TransactionTemplate tx;
    private final Clock clock;

    public SupplierReconcileService(SupplierReconcileMapper mapper,
                                    PlatformTransactionManager transactions,
                                    Clock clock) {
        this.mapper = mapper;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /**
     * 导入某渠道某业务日的供应商对账 CSV 并逐笔核对本地 upstream_attempts，
     * 精确归类“超时/断联但上游实际计费”等争议差异。
     */
    public ImportResult importCsv(long channelId, LocalDate bizDate, String filename, String csvBody, String operator) {
        if (channelId <= 0) {
            throw new GatewayException(400, "invalid_channel", "Channel id must be positive");
        }
        List<CsvRow> rows = parseCsv(csvBody);
        return tx.execute(status -> {
            var bill = new SupplierReconcileMapper.BillImport(channelId, bizDate,
                    truncate(filename, 128), truncate(operator, 64));
            mapper.insertImport(bill);

            var matchedAttemptIds = new HashSet<String>();
            int matched = 0;
            int discrepancies = 0;

            for (CsvRow row : rows) {
                SupplierReconcileMapper.LocalAttempt local = null;
                if (row.attemptId() != null) {
                    var candidate = mapper.findAttemptById(row.attemptId());
                    if (candidate != null && candidate.channelId() == channelId) {
                        local = candidate;
                    }
                }
                if (local == null && row.upstreamRequestId() != null) {
                    local = mapper.findAttemptByUpstreamId(channelId, row.upstreamRequestId());
                }

                if (local == null) {
                    mapper.insertDiff(new SupplierReconcileMapper.DiffWrite(
                            bill.id, channelId, bizDate, row.upstreamRequestId(), row.attemptId(), null,
                            "MISSING_LOCAL_ATTEMPT", 0L, row.supplierCost()));
                    discrepancies++;
                    continue;
                }

                matchedAttemptIds.add(local.attemptId());
                if (AMBIGUOUS_ATTEMPT_STATUSES.contains(local.status())) {
                    // 核心争议场景：本地超时/断联/崩溃未向用户收该次费用，但供应商账单显示已计费
                    mapper.insertDiff(new SupplierReconcileMapper.DiffWrite(
                            bill.id, channelId, bizDate,
                            row.upstreamRequestId() != null ? row.upstreamRequestId() : local.upstreamRequestId(),
                            local.attemptId(), local.requestId(),
                            "UPSTREAM_BILLED_ON_UNKNOWN", local.estimatedCost(), row.supplierCost()));
                    discrepancies++;
                } else if (local.estimatedCost() != row.supplierCost()) {
                    mapper.insertDiff(new SupplierReconcileMapper.DiffWrite(
                            bill.id, channelId, bizDate,
                            row.upstreamRequestId() != null ? row.upstreamRequestId() : local.upstreamRequestId(),
                            local.attemptId(), local.requestId(),
                            "COST_MISMATCH", local.estimatedCost(), row.supplierCost()));
                    discrepancies++;
                } else {
                    matched++;
                }
            }

            // 反向检查：本地当天 SUCCEEDED 且有估算成本、但未出现在供应商完整日账单中的调用
            LocalDateTime start = bizDate.atStartOfDay();
            LocalDateTime end = bizDate.plusDays(1).atStartOfDay();
            for (var local : mapper.findSucceededAttemptsForDay(channelId, start, end)) {
                if (!matchedAttemptIds.contains(local.attemptId())) {
                    mapper.insertDiff(new SupplierReconcileMapper.DiffWrite(
                            bill.id, channelId, bizDate, local.upstreamRequestId(),
                            local.attemptId(), local.requestId(),
                            "UNBILLED_LOCAL_SUCCESS", local.estimatedCost(), 0L));
                    discrepancies++;
                }
            }

            mapper.updateImportCounts(bill.id, rows.size(), matched, discrepancies);
            return new ImportResult(bill.id, channelId, bizDate, rows.size(), matched, discrepancies);
        });
    }

    public List<SupplierReconcileMapper.DiffView> listDiffs(LocalDate bizDate, String status) {
        String normalized = null;
        if (status != null && !status.isBlank()) {
            normalized = status.trim().toUpperCase(Locale.ROOT);
            if (!Set.of("OPEN", "RESOLVED", "WRITTEN_OFF").contains(normalized)) {
                throw new GatewayException(400, "invalid_status", "Status must be OPEN, RESOLVED, or WRITTEN_OFF");
            }
        }
        return mapper.listDiffs(bizDate, normalized);
    }

    public SupplierReconcileMapper.DiffView resolve(long diffId, String targetStatus, String note, String operator) {
        String next = targetStatus == null ? "" : targetStatus.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("RESOLVED", "WRITTEN_OFF").contains(next)) {
            throw new GatewayException(400, "invalid_status", "Resolution status must be RESOLVED or WRITTEN_OFF");
        }
        String trimmedNote = note == null ? "" : note.trim();
        if (trimmedNote.isEmpty() || trimmedNote.length() > 255) {
            throw new GatewayException(400, "invalid_note", "Resolution note must be 1 to 255 characters");
        }
        var existing = mapper.findDiff(diffId);
        if (existing == null) {
            throw new GatewayException(404, "diff_not_found", "Supplier reconcile diff does not exist");
        }
        int updated = mapper.resolveDiff(diffId, next, trimmedNote, truncate(operator, 64), LocalDateTime.now(clock));
        if (updated == 0) {
            throw new GatewayException(409, "diff_already_resolved", "Supplier reconcile diff is already closed");
        }
        return mapper.findDiff(diffId);
    }

    public DailySummary summary(LocalDate bizDate) {
        LocalDateTime start = bizDate.atStartOfDay();
        LocalDateTime end = bizDate.plusDays(1).atStartOfDay();
        long userBilled = mapper.sumUserBilled(start, end);
        long attemptEstimated = mapper.sumGatewayAttemptsEstimated(start, end);
        long supplierDelta = mapper.sumSupplierDelta(bizDate);
        long effectiveSupplierCost = Math.addExact(attemptEstimated, supplierDelta);
        long netMargin = Math.subtractExact(userBilled, effectiveSupplierCost);
        int openCount = mapper.countOpenDisputes(bizDate);
        long openLoss = mapper.sumOpenDisputeLoss(bizDate);
        return new DailySummary(bizDate, userBilled, attemptEstimated, supplierDelta,
                effectiveSupplierCost, netMargin, openCount, openLoss);
    }

    static List<CsvRow> parseCsv(String csvBody) {
        if (csvBody == null || csvBody.isBlank()) {
            throw new GatewayException(400, "invalid_csv", "Supplier CSV body must not be empty");
        }
        String[] lines = csvBody.replace("\r\n", "\n").replace("\r", "\n").split("\n");
        List<String> nonEmpty = new ArrayList<>();
        for (String line : lines) {
            if (!line.trim().isEmpty()) { nonEmpty.add(line); }
        }
        if (nonEmpty.size() < 2) {
            throw new GatewayException(400, "invalid_csv", "Supplier CSV must include a header row and at least one data row");
        }
        List<String> header = splitCsvLine(nonEmpty.get(0));
        Map<String, Integer> cols = new HashMap<>();
        for (int i = 0; i < header.size(); i++) {
            cols.put(header.get(i).trim().toLowerCase(Locale.ROOT), i);
        }
        Integer costCol = cols.get("supplier_cost_micro");
        if (costCol == null) {
            throw new GatewayException(400, "invalid_csv", "Missing required column supplier_cost_micro");
        }
        Integer upstreamCol = cols.get("upstream_request_id");
        Integer attemptCol = cols.get("attempt_id");
        if (upstreamCol == null && attemptCol == null) {
            throw new GatewayException(400, "invalid_csv", "CSV must include upstream_request_id or attempt_id");
        }

        List<CsvRow> out = new ArrayList<>(nonEmpty.size() - 1);
        for (int rowIndex = 1; rowIndex < nonEmpty.size(); rowIndex++) {
            List<String> fields = splitCsvLine(nonEmpty.get(rowIndex));
            String upId = cell(fields, upstreamCol);
            String attId = cell(fields, attemptCol);
            String costRaw = cell(fields, costCol);
            if (upId == null && attId == null) {
                throw new GatewayException(400, "invalid_csv", "Row " + rowIndex + " missing both upstream_request_id and attempt_id");
            }
            if (costRaw == null) {
                throw new GatewayException(400, "invalid_csv", "Row " + rowIndex + " missing supplier_cost_micro");
            }
            long cost;
            try {
                cost = Long.parseLong(costRaw);
                if (cost < 0) { throw new NumberFormatException("negative"); }
            } catch (NumberFormatException bad) {
                throw new GatewayException(400, "invalid_csv", "Row " + rowIndex + " has invalid supplier_cost_micro");
            }
            out.add(new CsvRow(upId, attId, cost));
        }
        return out;
    }

    private static String cell(List<String> fields, Integer index) {
        if (index == null || index >= fields.size()) { return null; }
        String v = fields.get(index).trim();
        return v.isEmpty() ? null : v;
    }

    private static List<String> splitCsvLine(String line) {
        var result = new ArrayList<String>();
        var current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                result.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        result.add(current.toString());
        return result;
    }

    private static String truncate(String value, int max) {
        if (value == null) { return null; }
        return value.length() <= max ? value : value.substring(0, max);
    }

    record CsvRow(String upstreamRequestId, String attemptId, long supplierCost) { }

    public record ImportResult(long importId, long channelId, LocalDate bizDate,
                               int totalRows, int matchedRows, int discrepancyRows) { }

    public record DailySummary(LocalDate bizDate,
                               @JsonSerialize(using = ToStringSerializer.class) long userBilledTotal,
                               @JsonSerialize(using = ToStringSerializer.class) long gatewayAttemptEstimatedTotal,
                               @JsonSerialize(using = ToStringSerializer.class) long supplierDeltaTotal,
                               @JsonSerialize(using = ToStringSerializer.class) long effectiveSupplierCostTotal,
                               @JsonSerialize(using = ToStringSerializer.class) long netMargin,
                               int openDisputeCount,
                               @JsonSerialize(using = ToStringSerializer.class) long openDisputeLoss) { }
}
