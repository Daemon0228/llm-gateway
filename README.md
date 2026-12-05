<div align="center">

# llm-gateway-java

**Production-grade Java 17 + Spring Boot 3.2 LLM API Gateway inspired by New-API / One-API — featuring TCC optimistic-lock quota billing, atomic Redis Lua dual-dimension rate limiting, 3-state circuit breaker routing, SSE streaming settlement, and async batch logging.**

<p>
  <a href="README_ZH.md">简体中文</a> ·
  <a href="docs/decisions.md">Architecture Decisions (ADRs)</a> ·
  <a href="docs/STUDY_GUIDE_AND_INTERVIEW_QA.md">Study Guide & Interview Q&A</a> ·
  <a href="#architecture">Architecture</a>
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

## Architecture

```mermaid
flowchart TB
    Client["Client / Agent / k6 Bench<br/>POST /v1/chat/completions"] --> Auth["TokenAuthService<br/>(SHA-256 Key Hash + Expiry)"]
    Auth --> RL["Dual Sliding-Window Rate Limiter<br/>(Redis + Lua ZSET / In-Memory)<br/>RPM + TPM + FAIL_OPEN/CLOSED"]
    RL --> TCC["QuotaService (TCC + Optimistic Lock)<br/>reserve(balance -> frozen) -> settle / refund"]
    TCC --> Router["ChannelRouter<br/>Priority Tiers · Weighted Random · 3-State Circuit Breaker"]

    Router --> OA["OpenAI Adapter<br/>(SSE + cached_tokens)"]
    Router --> DS["DeepSeek Adapter<br/>(prompt_cache_hit_tokens)"]
    Router --> MK["Mock Upstream Adapter<br/>(Zero-key local & k6 testing)"]

    TCC -.-> Sweeper["@Scheduled ReservationSweeper<br/>Recovers stale RESERVED rows"]
    Router --> Logger["AsyncCallLogService<br/>Bounded BlockingQueue -> JDBC batchUpdate"]
    Logger --> DB[("MySQL 8.0 / H2<br/>Cursor Pagination + Half-Open SQL Analytics")]
```

### TCC Pre-Deduct & Streaming Settlement Sequence

```mermaid
sequenceDiagram
    participant C as Client
    participant GW as GatewayOrchestrator
    participant DB as MySQL (users / reservations)
    participant UP as Upstream LLM Channel

    C->>GW: POST /v1/chat/completions (Bearer key)
    GW->>DB: reserve(): balance -= est, frozen += est (WHERE version = v)
    GW->>UP: Forward sync or SSE stream
    alt Upstream succeeds
        UP-->>GW: Response / chunks + actual usage (incl. cached tokens)
        GW->>DB: settle(): frozen -= est, refund (est - actual) idempotently
        GW-->>C: 200 JSON or SSE [DONE]
    else Upstream fails or client aborts mid-stream
        UP-->>GW: Error / disconnect
        GW->>DB: Settle emitted chunks OR refund() full frozen quota
        GW-->>C: 502 / stream termination (zero leaked frozen quota)
    end
```

---

## Key Features & Engineering Highlights

| Module | Implementation Details |
| :--- | :--- |
| **Micro-USD Segmented Pricing** | Integer micro-USD (`1 USD = 1_000_000`) preventing floating-point drift; tiered >32k long-context pricing + Prompt Cache read discounts & cache-write surcharges (`PricingEngine.java`) |
| **TCC Billing + Optimistic Lock** | Pre-reserves worst-case quota into `frozen_quota` with `version`-guarded CAS retries, settles exact difference idempotently (`WHERE status = 'RESERVED'`), fixes One-API #898 (`unlimited_quota`), and recovers orphaned reservations via `ReservationSweeper` |
| **Atomic RPM + TPM Rate Limiter** | Redis + Lua dual-`ZSET` sliding window (`sliding_window_dual.lua`) enforcing both RPM and TPM atomically with `Retry-After` headers and configurable `FAIL_OPEN`/`FAIL_CLOSED` fallback on Redis timeout (One-API #761) |
| **Failover & 3-State Breaker** | Priority-tiered weighted random selection backed by `CLOSED -> OPEN -> HALF_OPEN -> CLOSED` circuit breakers with automatic multi-channel failover |
| **Streaming SSE Proxy** | Java 17 `HttpClient` line-by-line SSE parser + Spring `SseEmitter` (`X-Accel-Buffering: no`) with `AtomicBoolean` single-settlement guard |
| **Async Batch Logs & Cursor API** | Bounded `LinkedBlockingQueue` + daemon `batchUpdate` flusher, `(created_at, id)` keyset cursor pagination, and half-open date-range SQL cost analytics |

---

## Quick Start

### 1. Run Full Test Suite (Zero External Dependencies — H2 MySQL Mode)

```bash
mvn test
```

### 2. Run Locally as a Standalone Server

```bash
mvn spring-boot:run
# Gateway listening on http://localhost:8080
```

### 3. Run Production Stack (MySQL 8.0 + Redis 7 + Gateway) & `k6` Conservation Audit

```bash
docker compose up --build
k6 run loadtest/k6_gateway_bench.js
```

## Documentation

- [`docs/decisions.md`](docs/decisions.md) — Architecture Decision Records (ADRs)
- [`docs/STUDY_GUIDE_AND_INTERVIEW_QA.md`](docs/STUDY_GUIDE_AND_INTERVIEW_QA.md) — Reading order, 10 deep-dive Java/MySQL/Redis interview Q&As, and 5 SQL drills
- [`deploy/mysql/001_init.sql`](deploy/mysql/001_init.sql) — Production MySQL 8.0 InnoDB schema with partitioning & Online DDL notes

## License

Released under the [MIT License](LICENSE).
