CREATE TABLE batch_jobs (
  id              CHAR(32) PRIMARY KEY,
  user_id         BIGINT NOT NULL,
  token_id        BIGINT NOT NULL,
  idempotency_key VARCHAR(64) NOT NULL,
  status          VARCHAR(16) NOT NULL,          -- RUNNING / COMPLETED / PARTIAL / CANCELLED
  total           INT NOT NULL,
  succeeded       INT NOT NULL DEFAULT 0,
  failed          INT NOT NULL DEFAULT 0,
  created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at     DATETIME(3) NULL,
  UNIQUE KEY uk_user_idem (user_id, idempotency_key)
);

CREATE TABLE batch_items (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  job_id      CHAR(32) NOT NULL,
  request_id  CHAR(32) NOT NULL,                 -- 计费用，重投时不变
  body        JSON NOT NULL,
  status      VARCHAR(16) NOT NULL,              -- PENDING / RUNNING / SUCCEEDED / FAILED / CANCELLED
  attempts    INT NOT NULL DEFAULT 0,
  lease_owner VARCHAR(64) NULL,
  lease_until DATETIME(3) NULL,
  result      JSON NULL,
  error       VARCHAR(512) NULL,
  UNIQUE KEY uk_request (request_id),
  KEY idx_job_status (job_id, status)
);

CREATE TABLE outbox_events (
  id              BIGINT PRIMARY KEY AUTO_INCREMENT,
  aggregate_id    VARCHAR(64) NOT NULL,          -- batch_items.id
  event_type      VARCHAR(32) NOT NULL,
  payload         JSON NOT NULL,
  status          TINYINT NOT NULL DEFAULT 0,    -- 0 待发, 1 已发
  attempts        INT NOT NULL DEFAULT 0,
  next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_status_next (status, next_attempt_at)
);
