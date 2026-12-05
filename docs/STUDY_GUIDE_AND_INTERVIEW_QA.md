# 代码学习路线 & Java/MySQL/Redis 面试精讲手册

> 这份手册专门为你读懂 `llm-gateway-java` 的每一层设计，并把代码里的并发、事务、SQL 与 Redis 知识点转化成一线大厂（字节 / 美团 / 阿里 / 腾讯）一面能直接答穿的高分回答。

---

## 一、推荐代码精读顺序（由浅入深，约 2 小时吃透全仓）

1. **数据结构先行**：先看 [`schema.sql`](../src/main/resources/schema.sql) 和 [`001_init.sql`](../deploy/mysql/001_init.sql)，搞清楚 5 张表的主键、唯一索引、联合索引（特别是 `users.version`、`users.frozen_quota`、`call_logs(user_id, created_at, id)`）。
2. **计价与精度**：读 [`PricingEngine.java`](../src/main/java/dev/daemon/gateway/pricing/PricingEngine.java) —— 理解为什么用 `long` 微美元避免精度漂移，以及分段计价（>32k）和 Prompt Cache 命中折扣。
3. **核心并发防线（重中之重）**：
   - 读 [`QuotaRepository.java`](../src/main/java/dev/daemon/gateway/billing/QuotaRepository.java) 和 [`QuotaService.java`](../src/main/java/dev/daemon/gateway/billing/QuotaService.java) —— 看懂 TCC 三阶段（预扣 `reserve` → 结算 `settle` → 退款 `refund`）、`WHERE version = ?` 乐观锁 CAS 重试、幂等状态迁移 `WHERE status = 'RESERVED'`，以及 `ReservationSweeper` 兜底回收。
4. **双维限流与 Lua 原子性**：
   - 先看内存版 [`InMemorySlidingWindowRateLimiter.java`](../src/main/java/dev/daemon/gateway/ratelimit/InMemorySlidingWindowRateLimiter.java) 理解滑动窗口计算 `Retry-After`；
   - 再看 [`sliding_window_dual.lua`](../src/main/resources/lua/sliding_window_dual.lua) 和 [`RedisSlidingWindowRateLimiter.java`](../src/main/java/dev/daemon/gateway/ratelimit/RedisSlidingWindowRateLimiter.java) —— 理解为什么 RPM + TPM 必须放进同一个 Lua 脚本原子执行，以及 Redis 超时降级策略。
5. **三态熔断与加权容灾**：
   - 读 [`CircuitBreaker.java`](../src/main/java/dev/daemon/gateway/routing/CircuitBreaker.java) 和 [`ChannelRouter.java`](../src/main/java/dev/daemon/gateway/routing/ChannelRouter.java)。
6. **异步日志与游标分页**：
   - 读 [`AsyncCallLogService.java`](../src/main/java/dev/daemon/gateway/logging/AsyncCallLogService.java) 和 [`CallLogRepository.java`](../src/main/java/dev/daemon/gateway/logging/CallLogRepository.java)。
7. **请求总编排 & SSE 流式计费**：
   - 最后看 [`GatewayOrchestratorService.java`](../src/main/java/dev/daemon/gateway/service/GatewayOrchestratorService.java)，把上面 6 个模块串联起来，重点看 `SseEmitter` 的 `AtomicBoolean settled` 防重入结算。
8. **对着测试验证理解**：跑通 `mvn test`，重点读 [`QuotaServiceConcurrencyTest.java`](../src/test/java/dev/daemon/gateway/QuotaServiceConcurrencyTest.java)（50 线程压测）和 [`GatewayEndToEndTest.java`](../src/test/java/dev/daemon/gateway/GatewayEndToEndTest.java)。

---

## 二、大厂面试高频深挖 Q&A（直接对应本仓库代码）

### Q1：为什么不用请求结束后再扣费，非要做 TCC（预扣冻结 + 结算多退少补）？
- **后扣费的致命漏洞**：假设用户余额只剩 `$0.01`，同时并发发来 20 个高成本请求；因为 LLM 推理耗时 5–15 秒，20 个请求在进入上游前查余额都够，全放行后集中扣费就会把余额扣成严重负数（超扣逃费）。
- **为什么不用 MySQL 悲观锁 `SELECT ... FOR UPDATE` 锁完整次请求**：如果一个请求耗时 10 秒，行锁和数据库连接就会被占满 10 秒，同账号并发直接排队雪崩甚至打死连接池。
- **本仓库做法（TCC + 乐观锁）**：请求进上游前通过 1 毫秒内的本地事务把预估最大费用从 `quota_balance` 转入 `frozen_quota`；上游返回后通过 `settle(requestId, actualCost)` 退还差额；全链路数据库锁持有时间从“秒级”降到“毫秒级”。

### Q2：乐观锁在高并发下大量冲突失败怎么办？为什么你的 `QuotaService` 设了重试？
- `tryReserveUserQuota` 使用 `WHERE id = ? AND version = ? AND quota_balance >= ?`。如果返回影响行数为 `0`，先区分原因：余额真不足直接抛 `402`，版本号撞车则在事务/循环内重读最新行重试（最多 `16` 次），50 线程并发下实现零超扣、零丢账。
- **进一步演进（加分项）**：当单个大租户 QPS 极高（每秒几千次扣费）导致单行 `users` 乐观锁频繁自旋时，可以把用户额度在 Redis 做预扣减桶（或对热点账户分多行子账户 `user_id + shard_id` 散列扣费），再异步对账落库 MySQL。

### Q3：为什么 `settle()` 和 `refund()` 不会在 SSE 断线或超时回调里被重复执行两次？
1. **代码层**：`GatewayOrchestratorService` 为每个流式请求绑定一个 `AtomicBoolean settled = new AtomicBoolean(false)`，无论是正常结束、`emitter.onTimeout`、`emitter.onError` 还是客户端断开抛 `IOException`，都必须先 `compareAndSet(false, true)` 成功才能进入结算。
2. **数据库层兜底**：`QuotaRepository.transitionReservation` 带有条件谓词 `WHERE request_id = ? AND status = 'RESERVED'`，靠数据库行级原子更新保证即便跨实例重复调用，也只有第一次能把状态改成 `SETTLED` 或 `REFUNDED`。

### Q4：如果网关进程刚 `reserve()` 完还没来得及 `settle()` 就直接被 `kill -9` 或 OOM 杀死了，冻结额度岂不是永远锁死？
- 这就是为什么要配 `quota_reservations` 流水表 + [`ReservationSweeper.java`](../src/main/java/dev/daemon/gateway/billing/ReservationSweeper.java)。
- `@Scheduled` 定时任务扫描 `status = 'RESERVED' AND created_at < now - 300s` 的超时挂起单，幂等回滚 `frozen_quota -> quota_balance` 并把状态标记为 `TIMEOUT_RECOVERED`。

### Q5：为什么 Redis 限流必须写进一个 Lua 脚本？两个 ZSET 分别调用 `ZCARD` / `ZADD` 不行吗？
1. **并发竞态（TOCTOU）**：如果不原子执行，并发请求同时读到当前 RPM=59（上限 60），全部放行导致超限。
2. **双维状态污染**：如果先调 RPM 脚本通过并 `ZADD` 了，紧接着查 TPM 超限被拒，刚才记进 RPM 的那条请求就成了脏数据，平白消耗了用户真实可用的 RPM 名额。
3. **Lua 原子性**：Redis 单线程原子执行整段 [`sliding_window_dual.lua`](../src/main/resources/lua/sliding_window_dual.lua)，同时清理过期窗口并检查 RPM 和 TPM，只有**两个维度都放行**才同时写入两个 ZSET 并刷新 `PEXPIRE`。

### Q6：Redis 突然超时或挂了，你的网关是直接全站报错 500，还是怎么处理？（One-API Issue #761）
- 在 [`RedisSlidingWindowRateLimiter.java`](../src/main/java/dev/daemon/gateway/ratelimit/RedisSlidingWindowRateLimiter.java) 中捕获 `DataAccessException`（含连接超时），按配置降级：
  - `FAIL_OPEN`（默认，保可用性）：记告警日志后放行请求，由后续的 MySQL 额度预扣兜底防超额；
  - `FAIL_CLOSED`（保安全）：返回带 `Retry-After` 的 `429`，保护下游上游渠道不被突发流量打穿。

### Q7：为什么调用日志用有界队列异步批量写，而不是同步 `INSERT`？队列满了怎么办？
- 同步写 `call_logs` 会把磁盘 fsync / 网络 RTT 叠加到接口 P99 延迟上，且高并发时迅速打满数据库连接池。
- [`AsyncCallLogService.java`](../src/main/java/dev/daemon/gateway/logging/AsyncCallLogService.java) 使用有界 `LinkedBlockingQueue`（默认 4096）+ 单后台线程按批（100 条或 500ms）执行 JDBC `batchUpdate`，配合 `@PreDestroy` 优雅停机刷盘。队列满时非阻塞 `queue.offer()` 直接丢弃并累加 `droppedCount` 监控指标——**宁可丢部分非核心审计日志，也不阻塞主链路或引发 JVM OOM**。

### Q8：日志表千万级数据以后，`LIMIT 100000, 20` 为什么会慢死？你的游标分页是怎么解决的？
- 传统 `OFFSET 100000` 会让 InnoDB 扫描并丢弃前 10 万条记录，回表代价极高。
- [`CallLogRepository.findByUserCursor`](../src/main/java/dev/daemon/gateway/logging/CallLogRepository.java) 使用 `(created_at, id)` 联合游标：`WHERE user_id = ? AND (created_at < ? OR (created_at = ? AND id < ?)) ORDER BY created_at DESC, id DESC LIMIT 21`（多查 1 条判断 `hasMore`）。配合联合索引 `idx_call_logs_user_created_id(user_id, created_at, id)`，直接通过 B+ 树索引定位断点，翻到第 1 万页依然是毫秒级。

### Q9：MySQL 大表 `call_logs` 上线后要加字段怎么办？直接 `ALTER TABLE ADD COLUMN` 会有什么风险？
- 在 [`001_init.sql`](../deploy/mysql/001_init.sql) 里专门标注了生产 DDL 规范：MySQL 8.0 默认会尽量走 `INSTANT` / `INPLACE`，但老版本或特定变更如果触发 `COPY` 表重建，会持元数据锁（MDL）阻塞所有线上读写。应显式指定 `ALGORITHM=INSTANT` 或 `ALGORITHM=INPLACE, LOCK=NONE`，或使用 `gh-ost` / `pt-online-schema-change` 无锁变更；同时可按月对 `created_at` 做 `RANGE` 分区方便冷数据 `DROP PARTITION` 秒级清理。

### Q10：Java 知识点联动——你在这个项目里真正用到了哪些 Java 并发与核心机制？
- **线程安全与同步原语**：`CircuitBreaker` 用 `synchronized` 保护状态机跃迁；`GatewayOrchestratorService` 用 `AtomicBoolean`（CAS 保证 SSE 结算恰好一次）与 `AtomicInteger`；`AsyncCallLogService` 用 `LinkedBlockingQueue`（内部两把 `ReentrantLock` 读写分离锁）+ `AtomicLong`；`ChannelRouter` 用 `ConcurrentHashMap.computeIfAbsent`；
- **Java 17 现代特性**：`record` 不可变领域模型、Text Blocks 多行 SQL、Pattern Matching (`if (lastError instanceof GatewayException ge)`)、`java.net.http.HttpClient` 原生流式读行；
- **Spring 核心**：`@ConfigurationProperties` 类型安全配置、`@ConditionalOnProperty` 按配置切换内存/Redis 限流实现、`@Transactional` 声明式事务、`@Scheduled` 定时巡检、`@RestControllerAdvice` 全局统一异常与 `Retry-After` 响应头。

---

## 三、基于本仓库表结构的 5 道手写 SQL 训练题（对标字节/美团一面）

自己尝试不看 `CallLogRepository.java` 手写一遍，再核对参考答案：

1. **按时间区间聚合统计（防索引失效）**：统计 `user_id = 1` 在 2026 年 11 月按 `model` 分组的调用次数、总费用和缓存命中率。
   - *考点*：必须写 `created_at >= '2026-11-01' AND created_at < '2026-12-01'`，严禁写 `DATE_FORMAT(created_at, ...)`！
2. **游标分页防重防漏**：给定上一页最后一条的 `(created_at, id)`，查下一页 20 条记录。
   - *考点*：`created_at` 可能在同一毫秒重复，必须用 `id` 作为二级 tie-breaker：`WHERE user_id = ? AND (created_at < ? OR (created_at = ? AND id < ?)) ORDER BY created_at DESC, id DESC LIMIT 21`。
3. **统计消费 Top-3 用户**：查询累计消费超过 `$1.00`（`1_000_000`）的用户及总消费，按降序取前 3。
   - *考点*：`JOIN users` + `GROUP BY u.id, u.username` + `HAVING SUM(cost_quota) > 1000000` + `ORDER BY ... LIMIT 3`。
4. **巡检孤儿冻结单**：找出状态为 `RESERVED` 且创建超过 5 分钟、累计冻结金额最高的异常用户。
5. **计算每条渠道的成功率与 P99/平均耗时**：`AVG(latency_ms)` 与 `SUM(CASE WHEN http_status = 200 THEN 1 ELSE 0 END) * 1.0 / COUNT(*)`。
