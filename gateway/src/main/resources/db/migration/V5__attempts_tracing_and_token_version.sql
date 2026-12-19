ALTER TABLE tokens
  ADD COLUMN auth_version BIGINT NOT NULL DEFAULT 1 AFTER status;

ALTER TABLE request_logs
  ADD COLUMN trace_id CHAR(32) NULL AFTER request_id,
  ADD KEY idx_request_id (request_id);

CREATE TABLE upstream_attempts (
  attempt_id          CHAR(32) PRIMARY KEY,
  request_id          CHAR(32) NOT NULL,
  trace_id            CHAR(32) NULL,
  attempt_no          TINYINT NOT NULL,
  channel_id          BIGINT NOT NULL,
  model               VARCHAR(64) NOT NULL,
  protocol            VARCHAR(16) NOT NULL DEFAULT 'openai',
  is_stream           TINYINT NOT NULL DEFAULT 0,
  status              VARCHAR(24) NOT NULL,          -- DISPATCHING / SUCCEEDED / RETRYABLE_ERROR / CLIENT_ERROR / STREAM_ABORTED / UNKNOWN_OUTCOME
  http_status         SMALLINT NULL,
  error_type          VARCHAR(48) NULL,
  upstream_request_id VARCHAR(128) NULL,
  prompt_tokens       INT NOT NULL DEFAULT 0,
  completion_tokens   INT NOT NULL DEFAULT 0,
  cached_tokens       INT NOT NULL DEFAULT 0,
  estimated_cost      BIGINT NOT NULL DEFAULT 0,
  ttft_ms             INT NULL,
  latency_ms          INT NULL,
  started_at          DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at         DATETIME(3) NULL,
  KEY idx_request_attempt (request_id, attempt_no),
  KEY idx_channel_started (channel_id, started_at),
  KEY idx_status_started (status, started_at),
  KEY idx_upstream_req_id (upstream_request_id)
);
