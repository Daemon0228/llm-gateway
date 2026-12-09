WITH ledger_totals AS (
    SELECT account_id, SUM(delta_available) AS available, SUM(delta_frozen) AS frozen,
           SUM(CASE WHEN type = 'SETTLE' THEN -(delta_available + delta_frozen) ELSE 0 END) AS used
    FROM quota_ledger GROUP BY account_id
), settlement_totals AS (
    SELECT l.request_id, COUNT(*) AS entries, COUNT(DISTINCT a.owner_type) AS levels,
           MIN(-(l.delta_available + l.delta_frozen)) AS min_cost,
           MAX(-(l.delta_available + l.delta_frozen)) AS max_cost
    FROM quota_ledger l JOIN quota_accounts a ON l.account_id = a.id
    WHERE l.type = 'SETTLE' GROUP BY l.request_id
)
SELECT 'settled_bills', COUNT(*) FROM billing_records WHERE status = 2
UNION ALL SELECT 'pending_bills', COUNT(*) FROM billing_records WHERE status = 1
UNION ALL SELECT 'refunded_bills', COUNT(*) FROM billing_records WHERE status = 3
UNION ALL SELECT 'settled_cost_micro', COALESCE(SUM(actual_cost), 0) FROM billing_records WHERE status = 2
UNION ALL SELECT 'wrong_bill_costs', COUNT(*) FROM billing_records
    WHERE status = 2 AND (actual_cost IS NULL OR actual_cost <> 5)
UNION ALL SELECT 'insufficient_mock_reservations', COUNT(*) FROM billing_records
    WHERE status = 2 AND pre_charged < actual_cost
UNION ALL SELECT 'settlement_bill_mismatches', COUNT(*)
    FROM billing_records b LEFT JOIN settlement_totals s ON s.request_id = b.request_id
    WHERE b.status = 2 AND (s.entries IS NULL OR s.entries <> 3 OR s.levels <> 3
        OR s.min_cost <> b.actual_cost OR s.max_cost <> b.actual_cost)
UNION ALL SELECT 'orphan_request_entries', COUNT(*)
    FROM quota_ledger l LEFT JOIN billing_records b ON b.request_id = l.request_id
    WHERE l.request_id IS NOT NULL AND b.request_id IS NULL
UNION ALL SELECT 'negative_account_balances', COUNT(*) FROM quota_accounts WHERE quota < 0
UNION ALL SELECT 'negative_intermediate_balances', COUNT(*) FROM quota_ledger WHERE balance_after < 0
UNION ALL SELECT 'nonzero_frozen_accounts', COUNT(*) FROM quota_accounts WHERE frozen_quota <> 0
UNION ALL SELECT 'account_ledger_mismatches', COUNT(*)
    FROM quota_accounts a LEFT JOIN ledger_totals l ON l.account_id = a.id
    WHERE a.quota <> COALESCE(l.available, 0) OR a.frozen_quota <> COALESCE(l.frozen, 0)
        OR a.used_quota <> COALESCE(l.used, 0)
UNION ALL SELECT 'dept_user_settle_mismatches', COUNT(*)
    FROM departments d
    LEFT JOIN (
        SELECT a.owner_id AS dept_id, SUM(-(l.delta_available + l.delta_frozen)) AS total_settled
        FROM quota_accounts a JOIN quota_ledger l ON l.account_id = a.id
        WHERE a.owner_type = 1 AND l.type = 'SETTLE' GROUP BY a.owner_id
    ) ds ON ds.dept_id = d.id
    LEFT JOIN (
        SELECT u.dept_id, SUM(-(l.delta_available + l.delta_frozen)) AS total_settled
        FROM users u JOIN quota_ledger l ON l.account_id = u.account_id
        WHERE l.type = 'SETTLE' GROUP BY u.dept_id
    ) us ON us.dept_id = d.id
    WHERE COALESCE(ds.total_settled, 0) <> COALESCE(us.total_settled, 0)
UNION ALL SELECT 'request_logs', COUNT(*) FROM request_logs
UNION ALL SELECT 'success_logs', COUNT(*) FROM request_logs WHERE status_code = 200
UNION ALL SELECT 'success_logs_without_matching_bill', COUNT(*)
    FROM request_logs l LEFT JOIN billing_records b ON l.request_id = b.request_id
    WHERE l.status_code = 200 AND (b.request_id IS NULL OR b.status <> 2 OR b.actual_cost <> l.cost)
UNION ALL SELECT 'duplicate_request_logs', COUNT(*) - COUNT(DISTINCT request_id) FROM request_logs
UNION ALL SELECT 'settled_bills_without_logs', COUNT(*)
    FROM billing_records b LEFT JOIN request_logs l ON b.request_id = l.request_id
    WHERE b.status = 2 AND l.request_id IS NULL;
