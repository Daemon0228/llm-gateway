CREATE TABLE departments (
  id         BIGINT PRIMARY KEY AUTO_INCREMENT,
  name       VARCHAR(64) NOT NULL UNIQUE,
  account_id BIGINT NOT NULL,                    -- 部门额度账户
  status     TINYINT NOT NULL DEFAULT 1,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);

CREATE TABLE users (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  username      VARCHAR(64) NOT NULL UNIQUE,
  password_hash VARCHAR(255) NOT NULL,           -- argon2 或 bcrypt
  role          TINYINT NOT NULL DEFAULT 1,      -- 1 员工, 5 部门负责人, 10 平台管理员
  dept_id       BIGINT NOT NULL,
  account_id    BIGINT NOT NULL,                 -- 个人额度账户
  group_name    VARCHAR(32) NOT NULL DEFAULT 'default',
  status        TINYINT NOT NULL DEFAULT 1,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_dept (dept_id)
);

CREATE TABLE quota_accounts (                    -- 三级额度账户
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  owner_type   TINYINT NOT NULL,                 -- 1 部门, 2 个人, 3 Key
  owner_id     BIGINT NOT NULL,
  quota        BIGINT NOT NULL DEFAULT 0,        -- 可用额度，结算超支时允许短暂为负
  frozen_quota BIGINT NOT NULL DEFAULT 0,        -- 已预扣、还没结算的额度
  used_quota   BIGINT NOT NULL DEFAULT 0,
  version      INT NOT NULL DEFAULT 0,           -- 乐观锁，管理员和部门负责人调额度时用
  created_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_owner (owner_type, owner_id),
  CHECK (frozen_quota >= 0)
);

CREATE TABLE tokens (                            -- 用户的 API Key
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id     BIGINT NOT NULL,
  key_hash    CHAR(64) NOT NULL UNIQUE,          -- 只存 SHA-256，明文只在创建时显示一次
  key_prefix  VARCHAR(12) NOT NULL,              -- 例如 sk-ab12，方便在后台认出是哪个 Key
  name        VARCHAR(64) NOT NULL,
  account_id  BIGINT NULL,                       -- Key 级额度账户；NULL 表示不单独限额
  rpm_limit   INT NOT NULL DEFAULT 60,
  tpm_limit   INT NOT NULL DEFAULT 100000,
  models      VARCHAR(512) NULL,                 -- 允许的模型，逗号分隔，NULL 表示全部
  expires_at  DATETIME NULL,
  status      TINYINT NOT NULL DEFAULT 1,
  created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_user (user_id)
);

CREATE TABLE channels (                          -- 上游渠道
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  name        VARCHAR(64) NOT NULL,
  type        VARCHAR(16) NOT NULL,              -- openai / deepseek / mock
  base_url    VARCHAR(255) NOT NULL,
  api_key_enc VARBINARY(512) NOT NULL,           -- 加密存储，密钥放环境变量
  priority    INT NOT NULL DEFAULT 0,            -- 数字大的先选
  weight      INT NOT NULL DEFAULT 1,            -- 同一优先级内按权重随机
  status      TINYINT NOT NULL DEFAULT 1,        -- 1 启用, 2 手动禁用, 3 自动禁用
  created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);

CREATE TABLE abilities (                         -- 渠道能服务哪些 (分组, 模型)
  group_name VARCHAR(32) NOT NULL,
  model      VARCHAR(64) NOT NULL,
  channel_id BIGINT NOT NULL,
  priority   INT NOT NULL,                       -- 从 channels 冗余过来，路由查询不用 JOIN
  weight     INT NOT NULL,
  enabled    TINYINT NOT NULL DEFAULT 1,
  PRIMARY KEY (group_name, model, channel_id),
  KEY idx_channel (channel_id)
);

CREATE TABLE model_prices (
  model                VARCHAR(64) PRIMARY KEY,
  input_price          BIGINT NOT NULL,          -- 每百万输入 Token 多少微元
  output_price         BIGINT NOT NULL,
  cached_input_price   BIGINT NULL,              -- 缓存命中的输入价，NULL 表示按普通输入价算
  updated_at           DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
);

CREATE TABLE billing_records (                   -- 每次请求一条，预扣和结算都靠它
  request_id     CHAR(32) PRIMARY KEY,           -- 网关生成，同时用作幂等键
  user_id        BIGINT NOT NULL,
  dept_id        BIGINT NOT NULL,
  token_id       BIGINT NOT NULL,
  model          VARCHAR(64) NOT NULL,
  pre_charged    BIGINT NOT NULL,
  actual_cost    BIGINT NULL,
  status         TINYINT NOT NULL,               -- 1 PENDING, 2 SETTLED, 3 REFUNDED
  created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  settled_at     DATETIME(3) NULL,
  KEY idx_status_created (status, created_at)    -- 补偿任务按这个扫超时未结算的记录
);

CREATE TABLE request_logs (
  id                BIGINT PRIMARY KEY AUTO_INCREMENT,
  request_id        CHAR(32) NOT NULL,
  user_id           BIGINT NOT NULL,
  token_id          BIGINT NOT NULL,
  channel_id        BIGINT NULL,
  model             VARCHAR(64) NOT NULL,
  is_stream         TINYINT NOT NULL,
  prompt_tokens     INT NOT NULL DEFAULT 0,
  completion_tokens INT NOT NULL DEFAULT 0,
  cached_tokens     INT NOT NULL DEFAULT 0,
  cost              BIGINT NOT NULL DEFAULT 0,
  status_code       SMALLINT NOT NULL,
  error_type        VARCHAR(32) NULL,
  retry_count       TINYINT NOT NULL DEFAULT 0,
  ttft_ms           INT NULL,                    -- 首 Token 延迟
  latency_ms        INT NOT NULL,
  created_at        DATETIME(3) NOT NULL,
  KEY idx_user_time (user_id, created_at, id),   -- 用户查自己的日志，游标分页
  KEY idx_time (created_at),
  KEY idx_channel_time (channel_id, created_at)
);

CREATE TABLE quota_ledger (                      -- 额度流水：只追加，不修改、不删除
  id              BIGINT PRIMARY KEY AUTO_INCREMENT,
  account_id      BIGINT NOT NULL,               -- quota_accounts.id
  request_id      CHAR(32) NULL,                 -- 分配预算和管理员调整时为 NULL
  type            VARCHAR(16) NOT NULL,          -- ALLOCATE / ADJUST / RESERVE / SETTLE / RELEASE
  delta_available BIGINT NOT NULL,               -- 对 quota_accounts.quota 的变动
  delta_frozen    BIGINT NOT NULL,               -- 对 quota_accounts.frozen_quota 的变动
  balance_after   BIGINT NOT NULL,               -- 变动后的可用额度，查问题用
  operator        VARCHAR(64) NULL,              -- 管理员调整时记录操作人
  created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_req_type_acct (request_id, type, account_id), -- 同一请求的同一步在同一账户只记一次
  KEY idx_account_time (account_id, created_at)
);

CREATE TABLE reconcile_diffs (                   -- 对账发现的不一致
  id         BIGINT PRIMARY KEY AUTO_INCREMENT,
  biz_date   DATE NOT NULL,
  account_id BIGINT NOT NULL,
  kind       VARCHAR(32) NOT NULL,               -- AVAILABLE_MISMATCH / FROZEN_MISMATCH / STALE_PENDING
  expected   BIGINT NOT NULL,
  actual     BIGINT NOT NULL,
  status     TINYINT NOT NULL DEFAULT 0,         -- 0 待处理, 1 已处理
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_date_acct_kind (biz_date, account_id, kind)
);
