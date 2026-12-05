-- Production MySQL 8.0 InnoDB Schema for llm-gateway-java
-- Currency unit: 1 USD = 1,000,000 micro-USD (BIGINT, zero floating-point rounding error)

CREATE DATABASE IF NOT EXISTS llm_gateway
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_0900_ai_ci;

USE llm_gateway;

CREATE TABLE IF NOT EXISTS users (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(64) NOT NULL,
    quota_balance BIGINT NOT NULL DEFAULT 0 COMMENT 'Available micro-USD quota',
    frozen_quota BIGINT NOT NULL DEFAULT 0 COMMENT 'In-flight TCC reserved micro-USD quota',
    unlimited_quota TINYINT(1) NOT NULL DEFAULT 0 COMMENT '1=bypass quota checks (One-API #898)',
    status TINYINT NOT NULL DEFAULT 1 COMMENT '1=enabled, 0=disabled',
    version INT NOT NULL DEFAULT 0 COMMENT 'Optimistic lock version',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_users_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS api_tokens (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    name VARCHAR(64) NOT NULL,
    token_hash VARCHAR(64) NOT NULL COMMENT 'SHA-256 hex digest of bearer key',
    token_prefix VARCHAR(24) NOT NULL COMMENT 'Masked display prefix e.g. sk-gw-1a2b',
    rpm_limit INT NOT NULL DEFAULT 60,
    tpm_limit INT NOT NULL DEFAULT 100000,
    remain_quota BIGINT NOT NULL DEFAULT 0,
    unlimited_quota TINYINT(1) NOT NULL DEFAULT 1,
    status TINYINT NOT NULL DEFAULT 1,
    expires_at DATETIME(3) NULL,
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_api_tokens_hash (token_hash),
    KEY idx_api_tokens_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS channels (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    provider_type VARCHAR(32) NOT NULL COMMENT 'OPENAI | DEEPSEEK | MOCK',
    base_url VARCHAR(255) NOT NULL,
    api_key VARCHAR(255) NOT NULL,
    models VARCHAR(1024) NOT NULL COMMENT 'Comma-separated supported model IDs',
    priority INT NOT NULL DEFAULT 0 COMMENT 'Higher value = higher priority tier',
    weight INT NOT NULL DEFAULT 100 COMMENT 'Weighted random weight inside same priority tier',
    status TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_channels_status_priority (status, priority)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS quota_reservations (
    request_id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    token_id BIGINT NOT NULL,
    model VARCHAR(64) NOT NULL,
    reserved_quota BIGINT NOT NULL,
    actual_quota BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(24) NOT NULL COMMENT 'RESERVED | SETTLED | REFUNDED | TIMEOUT_RECOVERED',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    settled_at DATETIME(3) NULL,
    KEY idx_reservations_status_created (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- High-volume audit & billing ledger.
-- Production scaling notes (inspired by New-API v1.0.0-rc.6):
-- 1. For multi-million row tables, partition monthly by RANGE(TO_DAYS(created_at))
--    (note: MySQL partitioned tables require partition key in every UNIQUE/PRIMARY KEY).
-- 2. Adding nullable columns on live traffic uses Online DDL:
--    ALTER TABLE call_logs ADD COLUMN trace_id VARCHAR(64) NULL, ALGORITHM=INPLACE, LOCK=NONE;
--    Or gh-ost / pt-online-schema-change to avoid metadata lock stalls.
CREATE TABLE IF NOT EXISTS call_logs (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    request_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    token_id BIGINT NOT NULL,
    channel_id BIGINT NOT NULL,
    model VARCHAR(64) NOT NULL,
    stream TINYINT(1) NOT NULL DEFAULT 0,
    prompt_tokens INT NOT NULL DEFAULT 0,
    cached_prompt_tokens INT NOT NULL DEFAULT 0,
    cache_write_tokens INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    cost_quota BIGINT NOT NULL DEFAULT 0,
    latency_ms BIGINT NOT NULL DEFAULT 0,
    http_status INT NOT NULL DEFAULT 200,
    error_message VARCHAR(512) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_call_logs_request_id (request_id),
    KEY idx_call_logs_user_created_id (user_id, created_at DESC, id DESC),
    KEY idx_call_logs_model_created (model, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
