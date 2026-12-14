# llm-gateway

[![CI](https://github.com/Daemon0228/llm-gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/Daemon0228/llm-gateway/actions/workflows/ci.yml)

OpenAI-compatible internal LLM gateway built with **Java 21**, **Spring Boot 3.5**, **MyBatis**, **Flyway**, **MySQL 8**, **Redis 7**, **RabbitMQ 3.13**, and **Vue 3**. Designed around strict multi-level quota accounting, MySQL hot-row sharding, multi-channel failover, asynchronous Outbox Batch execution, and verifiable fault behavior.

[简体中文](README_ZH.md) · [Architecture](#architecture) · [Hot-Account Benchmark](#hot-department-sharding-benchmark) · [Fault Injection](#fault-injection-toxiproxy) · [Quick Start](#quick-start) · [Docs & Milestones](#documentation--milestones)

## Architecture

```mermaid
flowchart LR
    Clients["OpenAI SDK / Coding Agent Harness / Vue 3 Console"] --> Edge["Nginx Reverse Proxy<br/>(unbuffered SSE)"]
    Edge --> GW1["Gateway Node 1<br/>(Spring Boot 3.5 / Java 21)"]
    Edge --> GW2["Gateway Node 2<br/>(Spring Boot 3.5 / Java 21)"]

    GW1 & GW2 --> MySQL[("MySQL 8 (Flyway V1–V4)<br/>3-Level Sharded Quotas · Ledger · Outbox")]
    GW1 & GW2 --> Redis[("Redis 7<br/>60s Sliding Window · 5s Auth Cache · ShedLock")]
    GW1 & GW2 --> MQ[("RabbitMQ 3.13<br/>Batch Workers · 1s/10s/60s TTL DLX")]
    GW1 & GW2 --> Up["Upstream Channels<br/>(Priority/Weight · Circuit Breaker · Bulkhead)"]

    Prom["Prometheus"] -. "/actuator/prometheus" .-> GW1 & GW2
    Graf["Grafana Dashboard"] --> Prom
```

## Where to Read the Code

| Area | Entry Points | What It Solves |
| --- | --- | --- |
| **3-Level Quota & 8-Shard Rebalancing** | [ChargeService.java](gateway/src/main/java/dev/daemon/gateway/billing/ChargeService.java) · [V2__dept_quota_shards.sql](gateway/src/main/resources/db/migration/V2__dept_quota_shards.sql) · [HotDepartmentQuotaIT.java](gateway/src/test/java/dev/daemon/gateway/HotDepartmentQuotaIT.java) | Reserve/settle/release across department, user, and optional key accounts in ascending `account_id` lock order. Hashes reservations across 8 department shards; on shard exhaustion, rolls back the fast path before locking all shards in ascending order to rebalance with zero deadlocks and zero stranded budget. |
| **Daily Reconciliation & Optimistic Lock Adjustments** | [ReconcileJob.java](gateway/src/main/java/dev/daemon/gateway/billing/ReconcileJob.java) · [DepartmentService.java](gateway/src/main/java/dev/daemon/gateway/admin/DepartmentService.java) · [ReconcileIT.java](gateway/src/test/java/dev/daemon/gateway/ReconcileIT.java) | Verifies available balance, frozen-vs-`PENDING` match, stale unsettled bills (>10 min), and cross-level department-vs-user daily settlement totals. Admin quota edits use optimistic locking (`version`) and peak-shaving reduction without forcing positive shards negative. |
| **Auth, Key Encryption & Sliding-Window Rate Limit** | [TokenCache.java](gateway/src/main/java/dev/daemon/gateway/auth/TokenCache.java) · [RateLimiter.java](gateway/src/main/java/dev/daemon/gateway/ratelimit/RateLimiter.java) · [AuthenticationIT.java](gateway/src/test/java/dev/daemon/gateway/AuthenticationIT.java) | SHA-256 gateway key auth with Redis caching (5 s TTL in cluster mode), AES-GCM encrypted upstream keys, and Redis 60 s sliding-window RPM/TPM enforcement (`429` + `Retry-After`) before quota reservation. Fails open to MySQL quota enforcement if Redis is unavailable. |
| **Routing, Failover, Circuit Breaker & Bulkhead** | [ChannelSelector.java](gateway/src/main/java/dev/daemon/gateway/relay/ChannelSelector.java) · [CircuitBreaker.java](gateway/src/main/java/dev/daemon/gateway/relay/CircuitBreaker.java) · [RelayService.java](gateway/src/main/java/dev/daemon/gateway/relay/RelayService.java) | Highest-priority weighted channel selection, up to 2 upstream retries on connect/timeout/429/5xx (never switching after SSE bytes are flushed), per-channel circuit breaker with half-open probe, and per-channel Semaphore bulkhead isolation. |
| **Batch API (Outbox + RabbitMQ + Fencing)** | [OutboxPublisher.java](gateway/src/main/java/dev/daemon/gateway/batch/OutboxPublisher.java) · [BatchWorker.java](gateway/src/main/java/dev/daemon/gateway/batch/BatchWorker.java) · [BatchQueues.java](gateway/src/main/java/dev/daemon/gateway/batch/BatchQueues.java) · [BatchAndFaultIT.java](gateway/src/test/java/dev/daemon/gateway/batch/BatchAndFaultIT.java) | `/v1/batches` persists jobs, items, and outbox rows in MySQL (`V3`/`V4`). Publishers poll with `FOR UPDATE SKIP LOCKED` + RabbitMQ publisher confirms; workers enforce monotonic lease fencing, 3-tier TTL/DLX retries (`1s` / `10s` / `60s`), cancellation races, and idempotency keys. |
| **Dual-Instance Coordination & Observability** | [compose.cluster.yml](compose.cluster.yml) · [GatewayMetrics.java](gateway/src/main/java/dev/daemon/gateway/metrics/GatewayMetrics.java) · [ClusterJobsIT.java](gateway/src/test/java/dev/daemon/gateway/ClusterJobsIT.java) | Redis ShedLock coordinates scheduled jobs (`reconcile`, timeout refund sweep, outbox recovery) across gateway replicas; Micrometer exports Prometheus metrics to a provisioned Grafana dashboard. |
| **Async Logging, Admin Console & Harness Integration** | [RequestLogWriter.java](gateway/src/main/java/dev/daemon/gateway/log/RequestLogWriter.java) · [web/src](web/src) · [integrations/harness](integrations/harness) | Bounded async batch log writer decoupled from synchronous billing transactions, Vue 3 RBAC console (channels, prices, quotas, cursor-paginated logs/ledger, batch workspace with CSV/JSON export & disconnect recovery), and OpenAI-compatible integration patch for [coding-agent-harness](https://github.com/Daemon0228/coding-agent-harness). |

## Hot-Department Sharding Benchmark

When 16 users in the same department sent concurrent requests, every reservation contended on a single MySQL department row, preventing InnoDB group commit under default durability (`innodb_flush_log_at_trx_commit=1`, `sync_binlog=1`). A controlled diagnostic temporarily setting `innodb_flush_log_at_trx_commit=2` raised single-department peak throughput from `24.19` to `52.57 QPS`, confirming row-lock serialization against synchronous redo flushes as the bottleneck ([M8 analysis](docs/milestones/M8.md)).

Keeping default durability intact and splitting the department account into **8 shards** produced the following same-scenario local k6 results (`--departments 1 --users-per-dept 16`, 200 ms mock upstream, 5-chunk SSE):

| Metric (`1 dept · 16 users · flush=1`) | 1 Shard | 8 Shards | Change |
| --- | ---: | ---: | ---: |
| Highest passing target rate | 20 req/s | **80 req/s** | **4.0×** |
| Max observed non-streaming throughput | 22.55 QPS (`rate-30` dropped 85) | **89.41 QPS** (`rate-80` 1,601/1,601) | **3.96×** |
| 20 req/s gateway-added latency (P50 / P99) | 61.6 / 237.6 ms | **46.1 / 134.8 ms** | P99 **−43.3%** |
| 128-VU SSE streaming throughput | 24.84 QPS (P50 5,081 ms) | **86.33 QPS** (P50 1,457 ms) | **3.48×** |
| 100-VU tight budget race (`250` micro-CNY) | 24.89 QPS | **42.74 QPS** | **+71.7%** |
| Mean InnoDB row-lock wait / settled bill | 512.1 ms | **100.9 ms** | **−80.3%** |
| Overcharges / Ledger diffs / Dropped logs | 0 / 0 / 0 | **0 / 0 / 0** | Clean |

**Known trade-offs & boundaries** ([full report & raw JSON](docs/milestones/S3-hot-account.md)):
- **Tail rebalance cost**: Under ample budget, slow-path rebalancing fired **0.00%** (`0 / 14,730`). Once remaining department balance dropped below `(k + 1) × pre`, **54%** of tail requests entered the slow path (locking `k + 2` rows) to avoid false `402`s on stranded shard remnants.
- **Single-user / single-key ceiling**: Personal and key accounts are unsharded; one user hammering one key still tops out around `~24 QPS` locally (`local-2026-12-09-1dept-1user-8shards.json`), well above normal per-key RPM limits.
- **Local scope**: Measured on a single local Docker host with a 200 ms mock upstream; not a production capacity claim.

## Fault Injection (Toxiproxy)

Six failure modes were verified in [BatchAndFaultIT.java](gateway/src/test/java/dev/daemon/gateway/batch/BatchAndFaultIT.java) against real MySQL 8, Redis 7, RabbitMQ 3.13, and Toxiproxy 2.12 containers ([full log](docs/fault-injection.md)):

| Scenario | Verified Behavior |
| --- | --- |
| Upstream 10 s delay | Primary channel times out and opens its circuit breaker; backup serves all 3 calls (2 retries total). |
| Mid-stream SSE truncation | Downstream capped at 1,300 bytes; zero retries after headers flush; billed strictly on estimated prompt + received output. |
| Redis disconnect | Falls back to MySQL key auth, logs rate-limiter warning, admits funded calls, and settles cleanly. |
| MySQL disconnect | Rejects with `503` before touching upstream even with warm Redis auth cache (fail-closed billing). |
| RabbitMQ disconnect | `/v1/batches` still commits outbox rows in MySQL; pending events drain automatically on reconnect. |
| Gateway JVM hard kill | **Observed deviation from Design §4.9**: `PENDING` reservation stays frozen until the 10-min timeout sweep executes a single idempotent full refund (`actual=0`, zero reconciliation diffs) rather than charging the full pre-charge without verifiable upstream usage. |

## Verification & UI Preview

- **Automated test suite**: **123/123** Maven tests passing (`88` Testcontainers integration tests + `31` gateway unit tests + `4` mock tests) + **5/5** Vue unit tests + Playwright dual-instance cluster browser & DB verification ([S2-verification.md](docs/milestones/S2-verification.md)).

<p>
  <img src="docs/milestones/assets/s2-grafana-dashboard.png" alt="Grafana dashboard monitoring dual gateway nodes" width="49%" />
  <img src="docs/milestones/assets/s2-batch-results.png" alt="Vue 3 Batch workspace results and billing verification" width="49%" />
</p>

## Quick Start

### 1. Run Full Verification Suite (JDK 21, Maven 3.9, Docker)

Tests require three ephemeral environment variables (`ENCRYPTION_KEY`: 32-byte Base64, `JWT_SECRET`: ≥32 bytes, `M1_TEST_UPSTREAM_API_KEY`: non-empty).

```powershell
# PowerShell example
$rng = [Security.Cryptography.RandomNumberGenerator]::Create()
$b32a = New-Object byte[] 32; $b32b = New-Object byte[] 32; $b24 = New-Object byte[] 24
$rng.GetBytes($b32a); $rng.GetBytes($b32b); $rng.GetBytes($b24); $rng.Dispose()
$env:ENCRYPTION_KEY = [Convert]::ToBase64String($b32a)
$env:JWT_SECRET = [Convert]::ToBase64String($b32b)
$env:M1_TEST_UPSTREAM_API_KEY = [Convert]::ToBase64String($b24)

mvn -B -ntp verify
npm --prefix web ci && npm --prefix web test && npm --prefix web run build
```

### 2. Single-Instance Compose + Admin Console

```sh
java deploy/PrepareEnvironment.java
docker compose --profile console up --build --detach
mvn -B -ntp -pl gateway -am test-compile failsafe:integration-test failsafe:verify -Dit.test=ComposeSmokeCheck -Dfailsafe.failIfNoSpecifiedTests=false
```

- Gateway health: `http://localhost:18080/actuator/health` · Swagger UI: `http://localhost:18080/swagger-ui/index.html`
- Admin Console: `http://localhost:18082/`

### 3. Dual-Instance Cluster + Batch + Prometheus / Grafana

```sh
docker compose -p gateway-cluster -f docker-compose.yml -f compose.cluster.yml --profile observability up --build -d
```

- Cluster Console (Nginx): `http://127.0.0.1:18084/` · Prometheus: `http://127.0.0.1:19090/targets` · Grafana: `http://127.0.0.1:13000/`

### 4. Local k6 Load Test

```powershell
mvn -B -ntp -pl gateway -am package '-DskipTests'
python -u loadtest/run.py --k6 $k6Binary --departments 1 --users-per-dept 16 --dept-shards 1 --dept-quota-stage --output work/1shard.json
python -u loadtest/run.py --k6 $k6Binary --departments 1 --users-per-dept 16 --dept-shards 8 --dept-quota-stage --skip-build --output work/8shards.json
```

## Documentation & Milestones

- **Specifications & Decisions**: [PRODUCT.md](PRODUCT.md) · [DESIGN.md](DESIGN.md) · [Architecture Decisions (ADR-01..21+)](docs/decisions.md) · [Security Review](docs/security-review.md)
- **Benchmarks & Fault Verification**: [S3 Hot-Account Sharding](docs/milestones/S3-hot-account.md) · [Toxiproxy Fault Injection](docs/fault-injection.md) · [S2 Dual-Instance Verification](docs/milestones/S2-verification.md) · [S2 Batch API](docs/milestones/S2-batch.md) · [S2 Cluster & Bulkhead](docs/milestones/S2-cluster.md) · [S2 Observability](docs/milestones/S2-observability.md)
- **Stage 1 Milestones**: [M0](docs/milestones/M0.md) · [M1](docs/milestones/M1.md) · [M2](docs/milestones/M2.md) · [M3](docs/milestones/M3.md) · [M4](docs/milestones/M4.md) · [M5](docs/milestones/M5.md) · [M6 Harness](docs/milestones/M6.md) · [M7 Console](docs/milestones/M7.md) · [M8 Async Logs & k6](docs/milestones/M8.md)
- **Study Questions**: [62 Architecture & Concurrency Questions (source-linked, self-answered)](docs/STUDY_GUIDE_AND_INTERVIEW_QA.md)

> **Build provenance note**: Commit `caea0f5` preserves an initial single-module prototype whose in-memory tests could not validate MySQL lock semantics (reproduced in [`experiments/m2`](experiments/m2)). All runnable modules (`gateway/`, `mock-upstream/`, `web/`) were built cleanly from M0 onward against real containers.

## License

[MIT](LICENSE)
