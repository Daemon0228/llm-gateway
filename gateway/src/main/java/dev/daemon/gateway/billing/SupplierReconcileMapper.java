package dev.daemon.gateway.billing;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface SupplierReconcileMapper {
    @Insert("""
            INSERT INTO supplier_bill_imports(channel_id, biz_date, filename, total_rows, matched_rows, discrepancy_rows, operator)
            VALUES(#{channelId}, #{bizDate}, #{filename}, #{totalRows}, #{matchedRows}, #{discrepancyRows}, #{operator})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insertImport(BillImport record);

    @Update("""
            UPDATE supplier_bill_imports
               SET total_rows = #{totalRows}, matched_rows = #{matchedRows}, discrepancy_rows = #{discrepancyRows}
             WHERE id = #{id}
            """)
    void updateImportCounts(@Param("id") long id, @Param("totalRows") int totalRows,
                            @Param("matchedRows") int matchedRows, @Param("discrepancyRows") int discrepancyRows);

    @Select("""
            SELECT attempt_id, request_id, channel_id, status, upstream_request_id, estimated_cost
              FROM upstream_attempts
             WHERE attempt_id = #{attemptId}
            """)
    LocalAttempt findAttemptById(@Param("attemptId") String attemptId);

    @Select("""
            SELECT attempt_id, request_id, channel_id, status, upstream_request_id, estimated_cost
              FROM upstream_attempts
             WHERE channel_id = #{channelId} AND upstream_request_id = #{upstreamRequestId}
             ORDER BY started_at DESC LIMIT 1
            """)
    LocalAttempt findAttemptByUpstreamId(@Param("channelId") long channelId,
                                         @Param("upstreamRequestId") String upstreamRequestId);

    @Select("""
            SELECT attempt_id, request_id, channel_id, status, upstream_request_id, estimated_cost
              FROM upstream_attempts
             WHERE channel_id = #{channelId}
               AND status = 'SUCCEEDED'
               AND estimated_cost > 0
               AND started_at >= #{start} AND started_at < #{end}
             ORDER BY started_at ASC
            """)
    List<LocalAttempt> findSucceededAttemptsForDay(@Param("channelId") long channelId,
                                                   @Param("start") LocalDateTime start,
                                                   @Param("end") LocalDateTime end);

    @Insert("""
            INSERT INTO supplier_reconcile_diffs
              (import_id, channel_id, biz_date, upstream_request_id, attempt_id, request_id,
               diff_kind, gateway_cost, supplier_cost, delta_cost, status)
            VALUES
              (#{importId}, #{channelId}, #{bizDate}, #{upstreamRequestId}, #{attemptId}, #{requestId},
               #{diffKind}, #{gatewayCost}, #{supplierCost}, #{deltaCost}, 'OPEN')
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insertDiff(DiffWrite diff);

    @Select("""
            <script>
            SELECT id, import_id, channel_id, biz_date, upstream_request_id, attempt_id, request_id,
                   diff_kind, gateway_cost, supplier_cost, delta_cost, status,
                   resolution_note, resolved_by, resolved_at, created_at
              FROM supplier_reconcile_diffs
             WHERE 1 = 1
            <if test="bizDate != null">AND biz_date = #{bizDate}</if>
            <if test="status != null">AND status = #{status}</if>
             ORDER BY id DESC LIMIT 200
            </script>
            """)
    List<DiffView> listDiffs(@Param("bizDate") LocalDate bizDate, @Param("status") String status);

    @Select("""
            SELECT id, import_id, channel_id, biz_date, upstream_request_id, attempt_id, request_id,
                   diff_kind, gateway_cost, supplier_cost, delta_cost, status,
                   resolution_note, resolved_by, resolved_at, created_at
              FROM supplier_reconcile_diffs
             WHERE id = #{id}
            """)
    DiffView findDiff(@Param("id") long id);

    @Update("""
            UPDATE supplier_reconcile_diffs
               SET status = #{status}, resolution_note = #{note}, resolved_by = #{operator}, resolved_at = #{resolvedAt}
             WHERE id = #{id} AND status = 'OPEN'
            """)
    int resolveDiff(@Param("id") long id, @Param("status") String status, @Param("note") String note,
                    @Param("operator") String operator, @Param("resolvedAt") LocalDateTime resolvedAt);

    @Select("""
            SELECT COALESCE(SUM(actual_cost), 0)
              FROM billing_records
             WHERE status = 2 AND created_at >= #{start} AND created_at < #{end}
            """)
    long sumUserBilled(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Select("""
            SELECT COALESCE(SUM(estimated_cost), 0)
              FROM upstream_attempts
             WHERE started_at >= #{start} AND started_at < #{end}
            """)
    long sumGatewayAttemptsEstimated(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Select("""
            SELECT COALESCE(SUM(delta_cost), 0)
              FROM supplier_reconcile_diffs
             WHERE biz_date = #{bizDate}
            """)
    long sumSupplierDelta(@Param("bizDate") LocalDate bizDate);

    @Select("""
            SELECT COUNT(*) FROM supplier_reconcile_diffs WHERE biz_date = #{bizDate} AND status = 'OPEN'
            """)
    int countOpenDisputes(@Param("bizDate") LocalDate bizDate);

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN delta_cost > 0 THEN delta_cost ELSE 0 END), 0)
              FROM supplier_reconcile_diffs
             WHERE biz_date = #{bizDate} AND status = 'OPEN'
            """)
    long sumOpenDisputeLoss(@Param("bizDate") LocalDate bizDate);

    record LocalAttempt(String attemptId, String requestId, long channelId, String status,
                        String upstreamRequestId, long estimatedCost) { }

    final class BillImport {
        public Long id;
        public final long channelId;
        public final LocalDate bizDate;
        public final String filename;
        public int totalRows;
        public int matchedRows;
        public int discrepancyRows;
        public final String operator;

        public BillImport(long channelId, LocalDate bizDate, String filename, String operator) {
            this.channelId = channelId;
            this.bizDate = bizDate;
            this.filename = filename;
            this.operator = operator;
        }
    }

    final class DiffWrite {
        public Long id;
        public final long importId;
        public final long channelId;
        public final LocalDate bizDate;
        public final String upstreamRequestId;
        public final String attemptId;
        public final String requestId;
        public final String diffKind;
        public final long gatewayCost;
        public final long supplierCost;
        public final long deltaCost;

        public DiffWrite(long importId, long channelId, LocalDate bizDate, String upstreamRequestId,
                         String attemptId, String requestId, String diffKind,
                         long gatewayCost, long supplierCost) {
            this.importId = importId;
            this.channelId = channelId;
            this.bizDate = bizDate;
            this.upstreamRequestId = upstreamRequestId;
            this.attemptId = attemptId;
            this.requestId = requestId;
            this.diffKind = diffKind;
            this.gatewayCost = gatewayCost;
            this.supplierCost = supplierCost;
            this.deltaCost = Math.subtractExact(supplierCost, gatewayCost);
        }
    }

    record DiffView(long id, long importId, long channelId, LocalDate bizDate, String upstreamRequestId,
                    String attemptId, String requestId, String diffKind,
                    @JsonSerialize(using = ToStringSerializer.class) long gatewayCost,
                    @JsonSerialize(using = ToStringSerializer.class) long supplierCost,
                    @JsonSerialize(using = ToStringSerializer.class) long deltaCost,
                    String status, String resolutionNote, String resolvedBy,
                    LocalDateTime resolvedAt, LocalDateTime createdAt) { }
}
