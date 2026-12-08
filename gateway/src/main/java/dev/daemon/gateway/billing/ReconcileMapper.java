package dev.daemon.gateway.billing;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ReconcileMapper {
    @Select("""
            SELECT a.id AS accountId,
                   'AVAILABLE_MISMATCH' AS kind,
                   COALESCE(l.total_available, 0) AS expected,
                   a.quota AS actual
              FROM quota_accounts a
              LEFT JOIN (
                  SELECT account_id, SUM(delta_available) AS total_available
                    FROM quota_ledger
                   GROUP BY account_id
              ) l ON l.account_id = a.id
             WHERE a.quota <> COALESCE(l.total_available, 0)
             ORDER BY a.id
            """)
    List<ReconcileDiff.Candidate> findAvailableMismatches();

    @Select("""
            SELECT a.id AS accountId,
                   'FROZEN_MISMATCH' AS kind,
                   CASE
                       WHEN a.frozen_quota <> COALESCE(l.total_frozen, 0) THEN COALESCE(l.total_frozen, 0)
                       ELSE COALESCE(p.total_pending, 0)
                   END AS expected,
                   a.frozen_quota AS actual
              FROM quota_accounts a
              LEFT JOIN (
                  SELECT account_id, SUM(delta_frozen) AS total_frozen
                    FROM quota_ledger
                   GROUP BY account_id
              ) l ON l.account_id = a.id
              LEFT JOIN (
                  SELECT rl.account_id, SUM(b.pre_charged) AS total_pending
                    FROM billing_records b
                    JOIN quota_ledger rl ON rl.request_id = b.request_id AND rl.type = 'RESERVE'
                   WHERE b.status = 1
                   GROUP BY rl.account_id
              ) p ON p.account_id = a.id
             WHERE a.frozen_quota <> COALESCE(l.total_frozen, 0)
                OR a.frozen_quota <> COALESCE(p.total_pending, 0)
             ORDER BY a.id
            """)
    List<ReconcileDiff.Candidate> findFrozenMismatches();

    @Select("""
            SELECT rl.account_id AS accountId,
                   'STALE_PENDING' AS kind,
                   0 AS expected,
                   COALESCE(SUM(b.pre_charged), 0) AS actual
              FROM billing_records b
              JOIN quota_ledger rl ON rl.request_id = b.request_id AND rl.type = 'RESERVE'
             WHERE b.status = 1
               AND b.created_at < NOW(3) - INTERVAL 10 MINUTE
             GROUP BY rl.account_id
             ORDER BY rl.account_id
            """)
    List<ReconcileDiff.Candidate> findStalePending();

    @Select("""
            SELECT d.account_id AS accountId,
                   'DEPT_SETTLE_MISMATCH' AS kind,
                   COALESCE(us.total_settled, 0) AS expected,
                   COALESCE(ds.total_settled, 0) AS actual
              FROM departments d
              LEFT JOIN (
                  SELECT a.owner_id AS dept_id, SUM(-(l.delta_available + l.delta_frozen)) AS total_settled
                    FROM quota_accounts a
                    JOIN quota_ledger l ON l.account_id = a.id
                   WHERE a.owner_type = 1
                     AND l.type = 'SETTLE'
                     AND l.created_at >= #{start}
                     AND l.created_at < #{end}
                   GROUP BY a.owner_id
              ) ds ON ds.dept_id = d.id
              LEFT JOIN (
                  SELECT u.dept_id, SUM(-(l.delta_available + l.delta_frozen)) AS total_settled
                    FROM users u
                    JOIN quota_ledger l ON l.account_id = u.account_id
                   WHERE l.type = 'SETTLE'
                     AND l.created_at >= #{start}
                     AND l.created_at < #{end}
                   GROUP BY u.dept_id
              ) us ON us.dept_id = d.id
             WHERE COALESCE(ds.total_settled, 0) <> COALESCE(us.total_settled, 0)
             ORDER BY d.account_id
            """)
    List<ReconcileDiff.Candidate> findDepartmentSettleMismatches(@Param("start") LocalDateTime start,
                                                                 @Param("end") LocalDateTime end);

    @Insert("""
            INSERT INTO reconcile_diffs (biz_date, account_id, kind, expected, actual)
            VALUES (#{bizDate}, #{diff.accountId}, #{diff.kind}, #{diff.expected}, #{diff.actual})
            AS incoming
            ON DUPLICATE KEY UPDATE
                status = IF(reconcile_diffs.expected <> incoming.expected OR reconcile_diffs.actual <> incoming.actual,
                            0, reconcile_diffs.status),
                expected = incoming.expected,
                actual = incoming.actual
            """)
    void upsertDiff(@Param("bizDate") LocalDate bizDate, @Param("diff") ReconcileDiff.Candidate diff);

    @Select("""
            SELECT id, biz_date, account_id, kind, expected, actual, status, created_at
              FROM reconcile_diffs
             WHERE biz_date = #{bizDate}
             ORDER BY id
            """)
    List<ReconcileDiff> findByDate(LocalDate bizDate);
}
