<div align="center">

# llm-gateway-java

**基于 Java 17 + Spring Boot 3.2 的精简版大模型 API 网关（参考 New-API / One-API 设计）：内置 TCC 乐观锁预扣费、Redis Lua 双维滑动窗口限流、三态熔断路由、SSE 流式计费结算与异步批量日志。**

<p>
  <a href="README.md">English</a> ·
  <a href="docs/decisions.md">架构决策记录 (ADR)</a> ·
  <a href="docs/STUDY_GUIDE_AND_INTERVIEW_QA.md">源码精读与面试 10 问</a> ·
  <a href="#系统架构">系统架构</a>
</p>

<p>
  <img src="https://img.shields.io/badge/Java-17-ea580c?style=flat-square" alt="Java 17" />
  <img src="https://img.shields.io/badge/Spring_Boot-3.2.4-16a34a?style=flat-square" alt="Spring Boot 3" />
  <img src="https://img.shields.io/badge/Persistence-MySQL_8_%2F_H2-2563eb?style=flat-square" alt="MySQL 8" />
  <img src="https://img.shields.io/badge/Rate_Limit-Redis_Lua_(RPM%2BTPM)-dc2626?style=flat-square" alt="Redis Lua" />
  <img src="https://img.shields.io/badge/License-MIT-475569?style=flat-square" alt="MIT License" />
</p>

</div>

---

## 系统架构

```mermaid
flowchart TB
    Client["客户端 / Agent / k6 压测<br/>POST /v1/chat/completions"] --> Auth["TokenAuthService<br/>(SHA-256 密钥哈希与过期校验)"]
    Auth --> RL["双维滑动窗口限流器<br/>(Redis + Lua ZSET / 本地内存)<br/>RPM + TPM + FAIL_OPEN/CLOSED 降级"]
    RL --> TCC["QuotaService (TCC + 乐观锁)<br/>reserve(余额转冻结) -> settle / refund"]
    TCC --> Router["ChannelRouter<br/>优先级分层 · 同层加权随机 · 三态熔断器"]

    Router --> OA["OpenAI 协议适配器<br/>(SSE 流式 + cached_tokens)"]
    Router --> DS["DeepSeek 协议适配器<br/>(prompt_cache_hit_tokens)"]
    Router --> MK["Mock 上游适配器<br/>(零外部 Key 本地测试与压测)"]

    TCC -.-> Sweeper["@Scheduled 巡检器<br/>回收崩溃遗留的 RESERVED 冻结单"]
    Router --> Logger["AsyncCallLogService<br/>有界阻塞队列 -> JDBC batchUpdate"]
    Logger --> DB[("MySQL 8.0 / H2<br/>游标分页 + 半开区间 SQL 聚合")]
```

---

## 核心工程模块一览

| 模块 | 核心实现亮点 |
| :--- | :--- |
| **微美元分段计价** | 采用 `BIGINT` 微美元（`1 USD = 1_000_000`）彻底规避浮点精度丢失；支持 >32k 长上下文分段计价与 Prompt Cache 读写差异化费率 |
| **TCC 计费 + 乐观锁** | 请求前将预估最大消费转入 `frozen_quota`（`WHERE version = ?` CAS 重试），结束后幂等结算退还多扣额度；显式修复 One-API #898 无限额度误拦截问题，并配定时任务回收崩溃冻结单 |
| **Redis Lua 双维限流** | 单段 Lua 脚本同时清理过期窗口并原子校验 RPM + TPM，返回精确 `Retry-After`；捕获 Redis 超时异常并按 `FAIL_OPEN` / `FAIL_CLOSED` 降级（One-API #761） |
| **三态熔断与故障转移** | 高优先级分层 + 同层加权随机 + `CLOSED -> OPEN -> HALF_OPEN -> CLOSED` 熔断器，上游 5xx 自动切换备用渠道 |
| **SSE 流式代理与结算** | Java 17 `HttpClient` 逐行解析 SSE 并通过 `SseEmitter`（`X-Accel-Buffering: no`）转发；`AtomicBoolean` 保证正常结束、断线或超时只结算一次 |
| **异步批量日志与游标分页** | 有界 `LinkedBlockingQueue` + 后台批量入库；采用 `(created_at, id)` 游标分页规避深翻页 `OFFSET` 性能雪崩 |

---

## 快速启动与验证

```powershell
# 1. 运行全套 JUnit 5 单元测试与 50 线程并发压测（默认零外部依赖 H2 MySQL 模式）
mvn test

# 2. 启动本地网关服务（默认端口 8080）
mvn spring-boot:run

# 3. 生产全栈启动（MySQL 8.0 + Redis 7 + Gateway）与 k6 守恒压测
docker compose up --build
k6 run loadtest/k6_gateway_bench.js
```

## 学习指南与文档

- [`docs/STUDY_GUIDE_AND_INTERVIEW_QA.md`](docs/STUDY_GUIDE_AND_INTERVIEW_QA.md) — 推荐代码精读顺序、10 道大厂高频后端/网关深挖题与 5 道手写 SQL 训练题
- [`docs/decisions.md`](docs/decisions.md) — 7 项核心架构决策记录（ADR）
- [`deploy/mysql/001_init.sql`](deploy/mysql/001_init.sql) — 生产 MySQL 8.0 建表脚本（含分区与在线 DDL 注释）

## License

[MIT License](LICENSE)
