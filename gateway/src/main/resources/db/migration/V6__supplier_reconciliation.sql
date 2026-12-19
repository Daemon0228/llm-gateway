CREATE TABLE supplier_bill_imports (
  id               BIGINT PRIMARY KEY AUTO_INCREMENT,
  channel_id       BIGINT NOT NULL,
  biz_date         DATE NOT NULL,
  filename         VARCHAR(128) NULL,
  total_rows       INT NOT NULL DEFAULT 0,
  matched_rows     INT NOT NULL DEFAULT 0,
  discrepancy_rows INT NOT NULL DEFAULT 0,
  operator         VARCHAR(64) NOT NULL,
  created_at       DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_channel_date (channel_id, biz_date)
);

CREATE TABLE supplier_reconcile_diffs (
  id                  BIGINT PRIMARY KEY AUTO_INCREMENT,
  import_id           BIGINT NOT NULL,
  channel_id          BIGINT NOT NULL,
  biz_date            DATE NOT NULL,
  upstream_request_id VARCHAR(128) NULL,
  attempt_id          CHAR(32) NULL,
  request_id          CHAR(32) NULL,
  diff_kind           VARCHAR(40) NOT NULL,          -- UPSTREAM_BILLED_ON_UNKNOWN / COST_MISMATCH / MISSING_LOCAL_ATTEMPT / UNBILLED_LOCAL_SUCCESS
  gateway_cost        BIGINT NOT NULL DEFAULT 0,
  supplier_cost       BIGINT NOT NULL DEFAULT 0,
  delta_cost          BIGINT NOT NULL DEFAULT 0,     -- supplier_cost - gateway_cost (正值表示平台多承担上游费用)
  status              VARCHAR(16) NOT NULL DEFAULT 'OPEN', -- OPEN / RESOLVED / WRITTEN_OFF
  resolution_note     VARCHAR(255) NULL,
  resolved_by         VARCHAR(64) NULL,
  resolved_at         DATETIME(3) NULL,
  created_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_import (import_id),
  KEY idx_status_date (status, biz_date),
  KEY idx_request (request_id)
);
