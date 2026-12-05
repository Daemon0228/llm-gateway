# Architecture Decision Records (`docs/decisions.md`)

This document records the core engineering trade-offs behind **llm-gateway-java** (inspired by New-API / One-API).

---

## ADR-01: Integer Micro-USD Accounting (`BIGINT`) Instead of `DOUBLE` / `DECIMAL`

- **Decision**: Represent all balances, frozen amounts, and per-token costs as integer `BIGINT` micro-USD (`1 USD = 1_000_000` units) using ceiling division.
- **Why**: Floating-point arithmetic (`double`) accumulates rounding drift across millions of small token bills (`$0.000014`). Integer arithmetic guarantees exact conservation: `initial_balance == remaining_balance + SUM(cost_quota)` under 50-thread concurrency.

## ADR-02: TCC Pre-Deduct + Optimistic Locking Instead of Pessimistic `SELECT ... FOR UPDATE`

- **Decision**: Use a 3-phase **Try (`reserve`) → Confirm (`settle`) / Cancel (`refund`)** workflow with `version`-guarded conditional `UPDATE` (`WHERE id = ? AND version = ? AND quota_balance >= ?`) and bounded retries.
- **Why**:
  1. Billing after an LLM response completes risks negative balances when 20 concurrent requests arrive simultaneously against a `$0.10` balance.
  2. Holding a MySQL pessimistic row lock (`FOR UPDATE`) across an entire 10–30 second LLM HTTP/SSE call starves connection pools and serializes all requests for the same tenant.
  3. TCC keeps database transactions sub-millisecond: move `estimated_quota` to `frozen_quota` before the HTTP call, release & settle the exact difference afterwards, and enforce idempotency via `WHERE status = 'RESERVED'`.

## ADR-03: Explicit `unlimited_quota` Guard Before Balance Checks (One-API Issue #898)

- **Decision**: Check `user.unlimitedQuota()` *before* comparing `quotaBalance < reserveAmount`.
- **Why**: Reproduces and prevents the classic One-API #898 bug where a user marked unlimited still had `quota_balance = 0` and was wrongly rejected with `insufficient_quota`.

## ADR-04: Atomic Redis Lua Dual-ZSET Sliding Window + Configurable Failure Policy (One-API Issue #761)

- **Decision**: Enforce RPM and TPM atomically in a single Redis Lua script (`lua/sliding_window_dual.lua`) rather than separate `INCR`/`ZADD` round-trips, and handle `DataAccessException` via `gateway.ratelimit.redis-fallback` (`FAIL_OPEN` or `FAIL_CLOSED`).
- **Why**: Checking RPM first and TPM second in separate commands leaks half-recorded entries when TPM rejects, and introduces TOCTOU race conditions. Catching Redis timeouts prevents unhandled `500` outages (One-API #761) while letting operators choose availability (`FAIL_OPEN`) vs strict protection (`FAIL_CLOSED`).

## ADR-05: Priority-Tiered Weighted Routing with 3-State Circuit Breaker

- **Decision**: Group healthy channels by descending `priority`, apply weighted random selection within the highest healthy tier, and protect each channel with a `CLOSED -> OPEN -> HALF_OPEN -> CLOSED` circuit breaker.
- **Why**: Strict priority lets primary accounts absorb normal traffic while automatically failing over to backup tiers only when primaries trip open; weighted random spreads load evenly across peer keys without needing distributed coordination.

## ADR-06: Exactly-Once SSE Stream Settlement + Stale Reservation Sweeper

- **Decision**: Guard stream settlement (`settle` on completion/usage, partial `settle` on mid-stream abort after chunks, `refund` on zero-chunk failure) with an `AtomicBoolean settled` flag across `SseEmitter` completion, `onTimeout`, and `onError`; pair with a `@Scheduled` `ReservationSweeper` that refunds `RESERVED` rows older than `reservation-timeout-sec`.
- **Why**: Prevents double-billing or permanent `frozen_quota` leaks when clients disconnect mid-stream or a gateway pod crashes mid-flight.

## ADR-07: Non-Blocking Batch Call Logging + Keyset Cursor Pagination

- **Decision**: Buffer `call_logs` in a bounded `LinkedBlockingQueue` drained by a daemon worker via `JdbcTemplate.batchUpdate`, and paginate `/admin/logs` with `(created_at, id)` keyset cursors instead of `OFFSET`.
- **Why**: Decouples MySQL insert latency from LLM P99 latency (applying backpressure via `droppedCount` rather than OOMing the JVM), and keeps page 10,000 query time `O(log N)` using the `(user_id, created_at, id)` composite index.
