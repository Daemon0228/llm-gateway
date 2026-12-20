# 设计决策

依据设计文档 v0.4 修订原有 7 条 ADR。下文区分已落地的第一阶段 M0 至 M8 与第二阶段演进设计约束；没有实测的性能和并发效果不作结论。

## ADR-01：用整数微元表示金额

保留整数表示，单位统一为人民币微元，1 元 = 1,000,000 微元。Java 使用 long，MySQL 使用 BIGINT。Flyway 已按定稿结构建表；计价计算与舍入测试在 M2 完成。

## ADR-02：条件更新预扣，两个短事务

替换原来的 version 重试方案。M2 在一个短事务内按 account_id 升序预扣全部账户并写账单、流水，调用上游前提交；另开短事务结算。结算先通过账单 PENDING 状态的条件更新竞争处理权。管理员调整额度仍使用 version。原版和新版的 100 线程实验条件、结果与复现方法见 [M2](milestones/M2.md)。

实际花费超过预扣时，照实扣除，允许可用额度暂时为负；冻结额度不允许为负。否则把扣费截断到零会隐去真实花费，账和上游 usage 无法对应。业务实现与测试属于 M2。

## ADR-03：按 v0.4 的三级账户取代原无限额度标志

原 ADR 讨论的 unlimited_quota 不属于定稿表结构，不带入新工程。部门与个人预算是各自独立的上限；Key 的 account_id 为 NULL 时只省略 Key 一级限制，不绕过部门和个人预算。M0 仅建立定稿表，业务校验在 M2 落地。

## ADR-04：Redis Lua 同时判断 RPM 与 TPM

M4 采用两个 ZSET，在一段 Lua 内清理过期成员、判断 RPM 和 TPM、放行后记录两个维度。Redis 提供时钟。TPM 用每笔请求的成员求和，保留毫秒粒度，热点大窗口的计算耗时随成员数增长。按秒分桶可将窗口聚合成本限制在约 60 个桶，代价是窗口边界精度降低。首阶段保留 ZSET。

TPM 复用预扣时的输入和输出 Token 预估。结算不回写 Redis，接受估算和实际用量之间的偏差，以减少请求结束后的 Redis 交互。模型报价先读取，Redis 检查在额度预扣事务之前。Redis 故障时放行并告警，随后仍由 MySQL 判断余额和记账。验收与复跑方法见 [M4](milestones/M4.md)。

## ADR-05：优先级内加权路由与三态熔断

M5 将能力候选在内存中缓存 30 秒，熔断状态按渠道实时读取。仅在抽到某个渠道后领取调用资格，避免遍历时占用未选渠道的半开探测。默认按最近 10 次可判定结果统计，5 个样本起判，达到 50% 熔断。初始冷却 5 秒，半开失败翻倍，上限 1 分钟。每个调用记录所处的状态代数，迟到结果不能改变更新后的状态。

第一阶段使用进程内状态。重启会清除状态，多实例各自发现故障也会增加半开探测次数。共享状态需要额外处理状态版本、探测资格租约与 Redis 故障，等多实例有实测压力后再决定。重试排除已试渠道，SSE 开始写出后停止重试，所有尝试共用同一账单。上游阶段仍有 30 秒总预算，每个渠道起始响应另设 10 秒上限。测试结果见 [M5](milestones/M5.md)。

## ADR-06：结算以数据库幂等为准

原子标志只限制同一进程中的重复回调，不能代替账单状态条件更新和流水唯一键。M1 已通过独立 mock 的活跃流计数验证连接关闭；M2 增加结算和补偿任务，补偿与正常结算竞争同一个数据库状态。超过十分钟仍处于 PENDING 的请求全额退还。定稿表没有持久化预扣时的价格和完整用量，无法可靠重建费用。平台承担已调用但无法确认的成本。

## ADR-07：日志分阶段实现，游标包含时间和 ID

M1 在转发收尾时同步写日志，M7 增加 `(created_at, id)` 游标查询，M8 改为在同一收尾路径提交到有界队列。队列和批写沿用定稿 `request_logs` 表。写入发生在异步工作线程，只汇报丢弃计数和故障类别。账单和流水保留同步事务与原有幂等保护。

## ADR-08：原始提交保留基线，按里程碑迁移

首个提交 caea0f5 保存原始代码。M0 只启用新的 gateway、mock-upstream 模块，旧业务源码不参与编译，也不暴露旧的未鉴权管理接口。后续逐模块读取原实现，避免为了保留旧功能同时维持两套不兼容的表结构。没有把旧功能或旧测试数量计为新工程的完成量。

## ADR-09：Spring MVC 与虚拟线程

选择 Java 21 + MVC，沿用易读的阻塞式写法，由 Spring Boot 开启虚拟线程。M0 使用真实 HTTP 请求在测试专用路由中检查 Thread.isVirtual()，该路由不打包到生产应用。M1 使用 StreamingResponseBody，连接在异步任务内建立，以便尚未执行的任务不持有上游资源；虚拟线程不会取消数据库连接池的容量限制，HikariCP 设为最多 20 个连接。

M5 用另一条测试路由直接检查 StreamingResponseBody 回调的线程。上游超时调度器作为 Executor 会触发 Spring Boot 自动配置回退，普通 MVC 请求用虚拟线程时异步执行器仍可能缺失。设置 `spring.task.execution.mode=force` 以启用 MVC 异步执行器，专用超时调度器仍管理上游截止时间。

虚拟线程上的 JDBC 读操作可能因 MVC 取消流式任务而中断。计费收尾和同步日志在独立虚拟线程任务中完成，流式回调等待任务结束。这样仍保留原有事务顺序和单条日志语义。验证记录见 [M5](milestones/M5.md)。

## ADR-10：Flyway 作为唯一建表入口

V1 迁移直接提取自 v0.4 第 3 节的第一阶段 SQL，未修改字段、索引和约束。Flyway 自己维护的 schema_history 是框架元数据；不添加业务表。关闭 Spring SQL 初始化，不在 MySQL 镜像初始化目录放建表 SQL。MyBatis 使用 STATEMENT 本地缓存，避免后续同一会话读取旧的账户快照；M2 验证容器数据库的实际隔离级别为 REPEATABLE-READ。

依赖选择使用 Spring Boot 3.5.16、MyBatis starter 3.0.5。3.0 系列对 Boot 3.2–3.5 的兼容范围见 [MyBatis 官方文档](https://mybatis.org/spring-boot-starter/mybatis-spring-boot-autoconfigure/)。虚拟线程配置参见 [Spring Boot 官方文档](https://docs.spring.io/spring-boot/3.5/reference/features/spring-application.html)。

## ADR-11：M1 保留请求字段，分开保存与使用两类 Key

用 JsonNode 保留 tools、tool_choice 等扩展字段，仅对流式请求补上 include_usage。网关 Key 只参与 SHA-256 鉴权，渠道 Key 从数据库读取 AES-GCM 密文并在发送上游时解密，授权头重新构造。上游错误正文可能包含敏感信息，因此错误响应使用固定的 OpenAI 形式消息，不回显上游正文。

鉴权缓存只存账户标识、限制和过期时间，TTL 60 秒；每次命中仍检查过期时间。缓存损坏或不可用时查询 MySQL。禁用流程需要先修改数据库，再调用 TokenCache.evict；M1 没有管理接口，M7 必须接入这个失效步骤。直接修改数据库不等于完成缓存失效。

## ADR-12：一个响应体由一个取消对象管理

RelayCancellation 用原子引用接管上游 InputStream。下游写入失败、异步超时或请求结束都关闭同一个响应体，防止重复关闭与“取消之后连接才建立”的竞态。JDK 请求超时之外另设响应体截止任务；任务完成后取消计时器并从队列移除，避免残留定时任务。

流式响应发出后不重试、不拼入另一份错误 JSON。客户端断开时日志记 499；这是内部结果标记，不是向已断开客户端再发送 499。没有最终 usage 时用 jtokkit 估算，在现有 error_type 字段记 usage_estimated 或 client_abort_estimated，没有增加表字段。估算属于 M1 日志能力，计费在 M2 实现。

官方 SDK 只作为测试依赖，运行应用不依赖它；网关调上游仍使用 JDK HttpClient。SDK 使用方式见 [官方 Java SDK](https://github.com/openai/openai-java)，响应体关闭约定见 [JDK 21 文档](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpResponse.BodyHandlers.html)。

## ADR-13 以请求开始时的价格和账户结算

预扣和结算共用同一份请求内价格快照。先合并普通输入、命中缓存的输入和输出三部分，再向上取整到微元。价格使用每百万 Token 报价，先按百万拆商和余数，避免中间乘法溢出。模型没有价格时返回 503。默认输出上限沿用原版 1024，可通过配置按模型覆盖，无需扩展价格表。

结算依据 RESERVE 流水的账户 ID 升序更新。即使 Key 在转发中途取消单独限额，也要释放原账户上的冻结。成功的免费调用写 SETTLE，未产出内容的失败和补偿退款写 RELEASE。补偿每分钟运行，每笔独立事务，使用单独的调度线程，避免阻塞上游超时取消。

## ADR-14 热点部门与连接等待

首次多人并发测试中 20 个连接全忙，3 秒内未取得连接。保留 20 个连接，将 Hikari 获取连接的等待上限调至 15 秒，复测通过。代价是过载时可能更晚返回 503，MVC 请求总时间还受异步超时约束。该测试只检查账务结果，无法证明单部门吞吐上限。只有后续压测证实热点瓶颈，才考虑部门额度分片，届时还要解决各分片余额分配及汇总问题。

## ADR-15：每日对账采用两阶段只读快照，后续演进为期末快照加增量流水

M3 的 `ReconcileJob` 把“读取核对”与“写入差异”拆成两个独立的短事务。第一阶段开启 `READ ONLY` 事务，在 MySQL 默认的 `REPEATABLE-READ` 下由首条 `SELECT` 建立统一的 MVCC 快照，依次核对可用额度、冻结额度（同时核对流水 `delta_frozen` 汇总与 PENDING 账单 `pre_charged` 汇总）、超过 10 分钟的 `STALE_PENDING` 账单以及部门与所属员工当日 `SETTLE` 结算总额。这样四项查询看到同一时刻的已提交状态，不会把正在并发执行的预扣或结算误报成差异；同时避免直接写 `INSERT INTO reconcile_diffs SELECT ... FROM quota_accounts ...` 在 `REPEATABLE-READ` 下对业务账户和流水表加共享锁阻塞线上请求。

跨级结算检查按 `-(delta_available + delta_frozen)` 汇总 `SETTLE` 流水，而不只汇总 `delta_available`。当一次请求实际消费恰好等于预扣额（`pre == cost`）时，`SETTLE` 流水的 `delta_available` 为 0、`delta_frozen` 为 `-pre`，仅对 `delta_available` 求和会漏计整笔消费。日期区间使用 `[start, end)` 半开范围以命中 `idx_account_time (account_id, created_at)` 索引。

对账任务只向 `reconcile_diffs` 报告差异，绝不自动修改 `quota_accounts` 或补写流水；同一业务日重跑通过唯一键 `(biz_date, account_id, kind)` 幂等更新。第一阶段数据量小，每次对 `quota_ledger` 全量聚合。流水规模增大后全表聚合会变慢，演进方案是每天对账通过后保存各账户的当日期末余额快照，次日只需计算 `今日期末 = 昨日期末快照 + 今日增量流水之和`，避免扫描历史全表。单实例先用 `@Scheduled` 凌晨定时触发，多实例互斥留到第二阶段接入 ShedLock。

## ADR-16：管理接口独立使用 JWT 鉴权，部门调额路径与员工调额对称

对外转发接口 `/v1/*` 继续由 `SkKeyFilter` 校验 `sk-` 令牌哈希；管理接口 `/api/*` 由 Spring Security 与 `JwtAuthenticationFilter` 独立校验 HS256 JWT，拒绝把 `sk-` 令牌用于管理路由。`JWT_SECRET` 仅从环境读取且要求至少 32 字节；未配置时不启用内置默认密钥，调用登录或验签时以 503 拒绝。管理请求流量低，过滤器验签通过后按用户主键复核 `users.status`、`departments.status` 与当前角色，确保禁用账号或回收权限后已签发的令牌立即失效。

设计文档第 5 节将部门接口简写为 `POST/PATCH /api/admin/departments`。落地时创建部门使用 `POST /api/admin/departments`（若带正数初始预算，同一事务写入 `ALLOCATE` 流水以维持对账不变量），调整部门预算使用 `PATCH /api/admin/departments/{id}/quota`，请求体传 `{version, delta}`，与 `PATCH /api/dept/users/{id}/quota` 保持路径与乐观锁语义对称，也为 M7 后续扩展部门基础属性修改预留空间。调额操作人统一取自当前登录的 JWT 身份，不由客户端自报。

## ADR-17 Harness 的 429 重试与按请求核账

Harness 在网关模式中关闭 SDK 的通用重试，只针对给出有效等待时间的 HTTP 429 按 `Retry-After` 重试。M5 负责同一个网关请求内部的渠道故障切换。客户端主动再次发出请求会生成新的请求 ID，超时、连接中断或 5xx 之后的费用状态可能不明。Harness 成功调用的轨迹记录网关请求 ID，用它连接 `request_logs` 和 `billing_records`，核对 usage 与实扣费用。

适配保存在补丁中。显式验收命令对固定 Harness 版本应用补丁，使用真实 Harness 的原评测脚本、确定性本地上游和 Testcontainers 数据库。默认 Maven 回归无需额外的 Python 仓库。明确指定完整模式时，Maven 会把两个系统的接入用例一起运行。实验范围见 [M6](milestones/M6.md)。

## ADR-18 管理台使用同源部署与按主体授权

Vue 3 管理台通过 Vite 构建静态资源，Compose 的可选 `console` profile 使用 Nginx 同源代理。浏览器中的 JWT 只存于页面内存，刷新时重新登录。管理权限由网关重新确认当前角色，侧栏只是按角色展示可操作入口。Swagger 由 Springdoc 根据管理 Controller 生成，管理写请求仍走原有 JWT 过滤器。依赖兼容范围见 [Springdoc v2 FAQ](https://springdoc.org/v2/faq.html)。

运营修改和鉴权读取共享已有业务表。创建 Key 时只保存 SHA-256 哈希和展示前缀，明文只出现在创建响应。禁用或调整 Key 时先提交数据库事务，再删 Redis 缓存，使用哈希分段锁串行化同一进程的缓存未命中回填。Redis 删除失败时，在当前实例临时跳过该哈希的缓存，直到原条目自然过期。渠道和能力配置同一事务提交，提交后提升路由快照版本并重置被修改渠道的熔断器。

日志和流水按时间和 ID 倒序取下一页，记录范围由登录主体限定。部门流水根据账单中的请求 ID 和用户 ID 判权，避免同部门成员查看彼此的调用。账务金额仍为 Java `long` 微元，M7 的新增金额响应使用十进制字符串供 JavaScript 精确显示。部门调额增加设计文档中的 `PATCH /api/admin/departments` 入口，和 M3 路径调用同一个调额服务。验收与故障说明见 [M7](milestones/M7.md)。

## ADR-19 请求日志采用内存队列和单线程批写

结算收尾后用 `offer` 向容量 5000 的 `ArrayBlockingQueue` 提交日志。工作线程从首条开始收集，到 200 条或等满 1 秒发一条多值 INSERT。队列满时舍弃新来的日志。MySQL 写入失败按批计数并继续，提交结果不明时重试可能造成重复。批大小固定，正常写入只需一个后台 JDBC 连接。

停机时先让 Web 服务器等现有请求完成，再关闭日志队列入口并排空。Spring 给日志阶段 30 秒，Compose 给网关总计 70 秒。突然断电、强制终止或数据库持续不可用都可能丢日志，停机窗口内的日志排空依赖数据库可写。报告以账单和流水作核对依据。

队列保留请求开始时间。网络慢的请求可能在更晚的时间写入较旧的记录，已经打开的日志分页可以刷新以纳入迟到记录。用量图以调用日志为数据源，日志被丢弃时会少计。复跑方式与局部性能数据见 [M8](milestones/M8.md)。

## ADR-20 记录虚拟用户上限、实际吞吐和同部门的锁竞争

吞吐以固定到达率逐级施压，要求已发请求全部成功且无丢弃迭代，报告实际完成速率与场景参数。流式成功条件包含最终用量和结束标记，同时从独立 mock 采样已开始输出的活跃流。性能验收同时检查同步账务，避免接通请求数掩盖超扣或错账。

本机单部门场景（`--departments 1`）中，合并单事务流水写入并增加模型价格缓存前后，最高完整通过档均为 20 请求/秒（优化后单部门峰值完成速率 25.50 QPS，稳态 `rate-20` P99 由 354.7 毫秒降至 295.1 毫秒）。在另一组不同场景（`--departments 16`，负载分散在 16 个独立部门，不是单部门优化效果）下，同一套单实例网关与单 MySQL 8 容器完整通过 160 请求/秒（非流式 157.74 QPS、128 VU 流式 165.50 QPS），每笔账单平均行锁等待 21.1 毫秒，整轮 25,965 笔账单与 26,015 条异步日志零差错。为验证单部门约 25 QPS 上限的成因，仅在一次性压测覆盖文件中把测试库 `innodb_flush_log_at_trx_commit` 临时改为 `2`（保留 `sync_binlog=1`，不改默认 `docker-compose.yml`）重跑 `--departments 1`：单部门最高完整通过档升至 40 请求/秒，非流式实测峰值由 24.19 QPS 升至 52.57 QPS，128 VU 流式升至 51.69 QPS 且 256 VU 档 1,224/1,224 全过，20 请求/秒网关增量 P99 由 213.5 毫秒降至 86.9 毫秒，每笔账单平均行锁等待由 482.9 毫秒降至 223.3 毫秒。实验证实瓶颈主因是同部门请求串行争抢单行排他锁、无法跨并发事务组提交摊薄同步刷盘耗时；生产默认保持 `innodb_flush_log_at_trx_commit=1`，通过将部门热点账户拆分为多个子账户解除单行串行化。原始数据见 [单部门基线](../loadtest/results/local-2026-12-07.json)、[单部门优化后](../loadtest/results/local-2026-12-08.json)、[单部门 flush=2 对照](../loadtest/results/local-2026-12-08-flush2.json) 与 [16 部门不同场景对照](../loadtest/results/local-2026-12-08-16depts.json)。

## ADR-21 部门热点额度账户拆分方案

### 1. 目标与边界

只拆分部门级额度账户（`owner_type = 1`），个人账户（`owner_type = 2`）与 Key 账户（`owner_type = 3`）保持单行不变（生产中单把 Key 受 RPM/TPM 限流保护，热点集中在多人共用的部门账户）。配置项 `gateway.billing.dept-shards` 控制新建部门的子账户数 $N$（默认 `8`，启动期强制校验 $N \ge 1$）。`V2__dept_quota_shards.sql` 迁移不会自动拆分迁移前已存在的存量部门（存量部门保持 $k = 1$）；修改 `gateway.billing.dept-shards` 配置只影响此后新建的部门，运行期间任意已存在部门的子账户数 $k$ 固定不变。

### 2. 表结构改动（Flyway `V2__dept_quota_shards.sql`）

不新增账户表，仍在 `quota_accounts` 内表达子账户，使流水与单账户对账继续复用同一套表结构：

```sql
ALTER TABLE quota_accounts
  ADD COLUMN shard_index INT NOT NULL DEFAULT 0 AFTER owner_id,
  DROP INDEX uk_owner,
  ADD UNIQUE KEY uk_owner_shard (owner_type, owner_id, shard_index),
  ADD CONSTRAINT chk_non_dept_shard_zero CHECK (owner_type = 1 OR shard_index = 0);
```

- **关联约定**：`departments.account_id` 保持不变，始终指向该部门 `shard_index = 0` 的主子账户 `quota_accounts.id`（作为对外 API 响应和对账差异记录中的部门代表账户 ID）。
- **建账分配**：`DepartmentService.createDepartment` 在同一事务中按 `shard_index = 0 .. N-1` 插入 $N$ 条 `owner_type = 1, owner_id = dept.id` 的 `quota_accounts` 记录；初始预算 `initialQuota` 按 `base = initialQuota / N`、`rem = initialQuota % N` 均摊（前 `rem` 个子账户分 `base + 1`，其余分 `base`），所有分得正数预算的子账户同事务各写一条 `ALLOCATE` 流水。
- **`N = 1` 与存量夹具兼容**：运行期按该部门在库中实际存在的子账户列表 `shards`（`SELECT id FROM quota_accounts WHERE owner_type = 1 AND owner_id = #{deptId} ORDER BY shard_index`，长度为 $k$）工作。
  - 当 `gateway.billing.dept-shards = 1` 时，$k = 1$，行为、SQL 往返、流水条数与 `accountId` / `version` 和拆分前完全一致。
  - 现有测试中用原生 SQL 直接插入单行 `quota_accounts(owner_type=1, owner_id=deptId)` 的夹具（`ChargeIT`、`QuotaAdjustmentIT`、`ReconcileIT`、`RelayIT` 等）因 `DEFAULT 0` 自动拥有 $k = 1$ 个子账户，即使全局默认 `N = 8` 也不改一行断言全部通过。
  - 唯一通过 `POST /api/admin/departments` 建部门并按单个 `deptAccountId` 直查 `quota_ledger` 断言整笔调额流水的 `AdminM3IT`，在类头 `@TestPropertySource` 显式配置 `gateway.billing.dept-shards=1`（**不修改任何一行测试断言**），专门承担 `N = 1` 全链路回归；同时新增默认 `N = 8` 的集成测试覆盖多子账户建账、调额、100 线程抢额度、尾段碎片边界与对账。
- **鉴权缓存无侵入**：`TokenPrincipal` 结构不变；因存量与已建部门在运行期间子账户数 $k$ 不会变化，`ChargeService` 可在内存按 `deptId` 安全缓存不可变的子账户 `id` 列表（校验首元素等于 `principal.deptAccountId()` 保证测试清库重建时自动刷新），在线快路径零额外查询。

### 3. 预扣选片、单子账户不足时的策略选择与加锁顺序

#### 3.1 快路径（单子账户条件更新）

1. 按 `request_id` 哈希选定一个子账户：`int h = requestId.hashCode(); int idx = Math.floorMod(h ^ (h >>> 16), k); long targetShardId = shards.get(idx);`。
2. 将 `{targetShardId, userAccountId, [tokenAccountId]}` 放入 `TreeMap<Long, String>` 按 **`account_id` 升序**排列，在同一短事务内依次执行主键等值条件更新：
   `UPDATE quota_accounts SET quota = quota - #{pre}, frozen_quota = frozen_quota + #{pre} WHERE id = #{id} AND quota >= #{pre}`。
3. 全部返回 `1` 时，同事务写入 `billing_records(PENDING)` 与 `INSERT INTO quota_ledger ... SELECT`（2 或 3 条 `RESERVE` 流水）并提交。快路径只锁 1 个部门子账户行，同部门并发请求按 $N$ 路分散。
4. 若个人或 Key 账户返回 `0`：直接回滚并返回 `402 insufficient_user_quota` / `402 insufficient_key_quota`。
5. 若选中的部门子账户返回 `0`：当 $k = 1$ 时直接回滚返回 `402 insufficient_department_quota`；当 $k > 1$ 时，**先完整回滚当前快路径事务（释放已获取的任何主键小于 `targetShardId` 的个人/Key 行锁）**，再进入慢路径事务。

#### 3.2 选中子账户不足时的策略：选“子账户之间再平衡”（慢路径单事务归集均分 + 预扣）

对三种候选做法的取舍：

1. **排除“仅换下一个子账户重试”**：当部门剩余预算进入尾段碎片状态（例如总余额剩 `100` 微元分散在 8 个子账户 `[13,13,13,13,12,12,12,12]`，请求需预扣 `100` 微元），没有任何单个子账户满足 `quota >= 100`，纯轮询重试会全部失败并误报 `402`，无法满足“部门总额刚好够、但单个子账户不够”的正确扣费要求，最多会留下 $N \times (\text{pre} - 1)$ 的死钱；且最坏要连续失败回滚 $N$ 个短事务。
2. **排除“退回到不拆分的路径”**：若让单笔请求跨多个子账户写入多条部分金额的 `RESERVE`/`SETTLE` 流水，会破坏“单笔请求每级恰好一条流水且金额等于账单额”的结构，导致 `ReconcileMapper.findFrozenMismatches`（`JOIN quota_ledger ... SUM(b.pre_charged)` 会按涉及的子账户数重复放大待决账单额）、`ChargeService.finish` 和 `loadtest/audit.sql` 失配；若永久将余额迁回 0 号主账户，则一次尾段请求后热点永久退化回单行。
3. **选定“子账户之间再平衡（目标分片保底 `pre` + 剩余额度重新均分）”**：
   - 慢路径开启一个新事务，将本次可能访问的全部账户 `allIds = TreeSet({shards[0..k-1], userAccountId, [tokenAccountId]})` **合在一起按 `account_id` 严格升序排列**。
   - 按 `allIds` 升序逐行执行主键等值加锁查询：`SELECT id, quota FROM quota_accounts WHERE id = #{id} FOR UPDATE`（主键等值查询只加 `LOCK_REC_NOT_GAP` 记录锁，无间隙锁）。
   - 在写入任何变更前，先在内存校验三级余额：
     - 部门总可用余额 $T = \sum_{i=0}^{k-1} \text{quota}_i < \text{pre}$ $\implies$ 回滚并抛 `402 insufficient_department_quota`；
     - `user.quota < pre` $\implies$ 回滚并抛 `402 insufficient_user_quota`；
     - `tokenAccountId != null && key.quota < pre` $\implies$ 回滚并抛 `402 insufficient_key_quota`。
   - 令预扣后的部门剩余可用总额 $R = T - \text{pre} \ge 0$。对每个子账户 $i \in \{0, \dots, k-1\}$，计算再平衡后（预扣前）的目标可用余额：
     $$\text{desired}_i = \left\lfloor \frac{R}{k} \right\rfloor + \mathbf{1}_{i < (R \bmod k)} + \begin{cases} \text{pre} & i = \text{idx} \\ 0 & i \ne \text{idx} \end{cases}$$
     该公式保证：(a) $\sum_{i=0}^{k-1} (\text{desired}_i - \text{quota}_i) = 0$，部门总额严格守恒；(b) 目标子账户 $\text{desired}_{\text{idx}} \ge \text{pre}$，足以单独承接本笔预扣；(c) 紧接着在同一事务内对 `targetShardId` 预扣 `pre` 后，全部 $k$ 个子账户的可用余额恰好均匀落在 $\lfloor R/k \rfloor$ 或 $\lfloor R/k \rfloor + 1$（全部 $\ge 0$），既能把尾段最后一微元碎片吃干榨净，又能在中段哈希偏斜时一次性把各分片重新拉平，避免后续请求连续触发慢路径。
   - 按 `account_id` 升序，对所有 `rebalanceDelta = desired_i - quota_i != 0` 的子账户执行 `UPDATE quota_accounts SET quota = #{desired} WHERE id = #{id}`（不修改 `frozen_quota`、`used_quota` 和 `version`），并追加一条 `quota_ledger` 流水：`type = 'REBALANCE'`、`request_id = NULL`、`delta_available = rebalanceDelta`、`delta_frozen = 0`、`balance_after = desired_i`、`operator = 'rebalance:' + requestId`（保持 `request_id` 非空的流水严格只对应单笔调用的 `RESERVE`/`SETTLE`/`RELEASE`，同时通过 `operator` 保留触发再平衡的请求追溯链）。
   - 仍在同一事务内，按 `account_id` 升序对 `{targetShardId, userAccountId, [tokenAccountId]}` 执行标准 `RESERVE` 更新、插入 `billing_records(PENDING)` 与 `RESERVE` 流水后提交。
   - **已知的尾段代价与慢路径可观测性**：当部门剩余总额进入尾段（再平衡后单分片余额 $\approx R / k < \text{pre}$，即预扣前部门总可用额 $T < (k + 1)\cdot\text{pre}$ 且已消耗掉初始分片余量后，典型为 $T \le k \cdot \text{pre}$），再平衡会把每个子账户摊到约 $R / k < \text{pre}$，此后在补充预算前几乎每笔请求都会走慢路径并锁住 $k + 1$（或 $k + 2$）行，临界区比不拆分更重。这是均分再平衡换取“尾段零死钱”的已知代价，不为此复杂化设计。`ChargeService` 维护快路径成功数、慢路径尝试数与慢路径再平衡成功数三个原子计数器，在优雅停机日志与压测审计中输出（任务 3 再接入 Micrometer 指标），压测报告如实记录慢路径占比与触发阈值。

#### 3.3 对加锁顺序的影响与无死锁证明

- **为什么快路径失败必须先回滚**：假设 `userAccountId = 50`、`targetShardId = 103`、另一子账户 `shard0 = 20`。快路径按升序先锁了 `50`，在更新 `103` 时发现余额不足；如果不在原事务回滚而直接去锁 `shard0 = 20`，就会产生 `50 -> 20` 的逆序加锁，与正在按 `20 -> 50` 加锁的并发事务形成死锁环。先回滚释放 `50`，再在新事务中按 `{20, ..., 50, ..., 103}` 严格升序加锁，彻底消除逆序。
- **全局偏序**：结算与释放（`ChargeService.finish`）沿用 `reservedSlice(requestId)`（`ORDER BY l.account_id` 升序）只锁当初写 `RESERVE` 的那 1 个部门子账户 + 个人 + Key；管理员部门调额同样按 `account_id` 升序锁全部子账户。全系统所有事务对 `quota_accounts` 的行锁获取顺序均为 `id` 严格递增的子序列，等待图不可能成环，死锁在数学上不可能发生。

### 4. 管理员调额、管理台汇总展示与每日对账改动

1. **管理台与部门查询汇总**：
   - `DepartmentMapper.findById` 及部门调额返回的 `QuotaAccountView` 改为对 `WHERE owner_type = 1 AND owner_id = #{deptId}` 聚合 `SUM(quota)`、`SUM(frozen_quota)`、`SUM(used_quota)`，`version` 取同步递增的 `MIN(version)`，`accountId` 保持返回 `departments.account_id`。现有管理接口签名与前端 `Budget.vue` 字段零破坏改动，展示的部门余额自动为全子账户之和。
   - `ReportingMapper.ledger` 将部门流水归属子查询从 `SELECT d.account_id ...` 改为 `SELECT qa.id FROM users u JOIN quota_accounts qa ON qa.owner_type = 1 AND qa.owner_id = u.dept_id WHERE u.id = #{user}`（保留 `EXISTS billing_records` 本人请求过滤），使员工在管理台“额度流水”页按请求 ID 查询时，无论该请求落在哪个部门子账户都能完整展示部门、个人、Key 三级流水；前端 `Records.vue` 字典补充 `REBALANCE: '分片归集'`。
2. **管理员乐观锁调整部门预算（`DepartmentService.adjustDepartmentQuota`）**：
   - 同一事务内按 `account_id` 升序 `FOR UPDATE` 锁定该部门全部 $k$ 个子账户，逐行核对 `version == expectedVersion`，任一不匹配即抛 `409 quota_version_conflict` 回滚。
   - `delta > 0` 时按 `delta / k` 与 `delta % k` 均摊到 $k$ 个子账户；`delta < 0` 时先在 `quota > 0` 的子账户中按余额从高到低削峰扣减（不低于 `0`），仅当扣减额超过全部正余额之和（部门总余额本身被调为负数）时才把剩余负额均摊到各子账户，避免部门总余额仍为正时个别子账户被扣成负数。
   - 全部 $k$ 个子账户统一执行 `version = version + 1`（保持部门子账户版本号严格一致），所有 `shardDelta != 0` 的子账户同事务各写一条 `ADJUST` 流水。
3. **每日对账（3 项单账户核对 + 1 项跨级核对）**：
   - `AVAILABLE_MISMATCH`（余额 = 流水 `SUM(delta_available)`）、`FROZEN_MISMATCH`（冻结额 = 流水 `SUM(delta_frozen)` = 该账户关联 `PENDING` 账单 `SUM(pre_charged)`）、`STALE_PENDING`（超 10 分钟未决账单）：**SQL 无需修改**，对每个部门子账户、个人账户和 Key 账户逐行独立核对。因为每个子账户都是自洽账本，逐子账户核对通过自然保证部门汇总余额与汇总冻结额零差异，且比仅按部门求和更严格。
   - `DEPT_SETTLE_MISMATCH`（跨级核对）：修改 `ReconcileMapper.findDepartmentSettleMismatches` 的部门侧子查询 `ds`，从仅汇总 `d.account_id` 改为按 `owner_type = 1` 汇总该部门全部子账户当日 `SETTLE` 流水的 `SUM(-(delta_available + delta_frozen))`，与该部门全部员工个人账户当日 `SETTLE` 总额比对；若不一致，仍以 `d.account_id` 作为代表 `accountId` 记入 `reconcile_diffs`。

### 5. 不变量与失败场景清单

- **保留并强化的不变量**：
  1. 任意 `quota_accounts` 行（含每个部门子账户）：`quota == SUM(quota_ledger.delta_available)`。
  2. 任意 `quota_accounts` 行：`frozen_quota == SUM(quota_ledger.delta_frozen) == 该行关联 PENDING 账单的 SUM(pre_charged) >= 0`。
  3. 同一部门各子账户的 `REBALANCE` 流水之和恒为 `0`，部门总可用/冻结/已用额度恒等于其全部子账户对应列之和。
  4. 同一部门全部子账户当日 `SETTLE` 实扣之和恒等于该部门全部个人账户当日 `SETTLE` 实扣之和。
- **失败场景处理**：
  - *并发慢路径争抢最后一点部门预算*：所有进入慢路径的事务按同一 `account_id` 升序集合串行拿锁；前序事务完成归集与预扣后，当剩余总额 $T < \text{pre}$ 时后序事务精确返回 `402 insufficient_department_quota`，不超扣、不死锁。
  - *部门总额够而个人/Key 不够*：慢路径在执行任何 `REBALANCE` 更新前已完成个人与 Key 的余额校验，不足时直接回滚报 `insufficient_user_quota` / `insufficient_key_quota`，不留下无用归集流水。
  - *在途请求结算/超时释放与再平衡并发*：`REBALANCE` 只调整可用额度 `quota`，不动 `frozen_quota` 与 `billing_records`；在途请求结束或 `SweepJob` 扫描时仍按 `RESERVE` 流水记录的原 `account_id` 回写对应子账户，多退少补与冻结扣减完全对齐。
  - *结算超支出现负余额*：某子账户因上游超发 `max_tokens` 结算成负数后，慢路径汇总 $T = \sum \text{quota}_i$ 会如实计入该负值，确保部门整体不会因分片而突破总预算上限；若 $T \ge \text{pre}$，再平衡会用其他子账户正余额将该负值子账户平账。
  - *重复 `request_id` 预扣*：`REBALANCE` 流水的 `request_id` 为 `NULL`，唯一键 `uk_req_type_acct` 不会直接拦截重复归集；防重完全依赖 **`REBALANCE` 更新/流水与 `billing_records` 插入处于同一个数据库事务内**——无论第二次调用走快路径还是慢路径，`billing_records` 主键唯一约束都会触发整事务回滚，确保 `REBALANCE` 流水条数与各子账户余额不发生任何变化（由专门的慢路径重复 `request_id` 集成测试覆盖）。

### 6. 集成测试与压测验证口径

1. **专项集成测试覆盖**：
   - `N = 1` 回归：现有 `ChargeIT`、`QuotaAdjustmentIT`、`ReconcileIT`、`RelayIT` 与显式配置 `dept-shards = 1` 的 `AdminM3IT` 不改任何断言全部通过。
   - `N = 8` 并发与慢路径压力测试：1 个部门、8 个子账户、100 线程并发抢额度，部门总额设为仅够部分请求且迫使尾段单子账户余额小于 `pre`，断言慢路径再平衡被大量触发、Spring 层 `DeadlockLoserDataAccessException` 与 MySQL InnoDB 死锁计数增量均为 `0`、成功数 + `402` 数等于 `100`、不超扣、结算后对账零差异。
   - 边界与异常回滚测试：部门总额刚好够（如 `100` 微元散落在 8 个子账户）而任意单子账户均不够时的归集成功测试；进入慢路径状态后同一 `request_id` 第二次预扣触发主键冲突整事务回滚、断言 `REBALANCE` 流水条数和全部子账户余额零变化的测试；部门预算调减测试（覆盖“总余额仍为正时任何子账户不被扣成负数”以及“调减额超过全部正余额之和时均摊负额且对账零差异”两种情形）。
2. **压测对比口径说明**：
   检查现有 `loadtest/run.py` 发现：`--departments 1` 目前只创建 **1 个部门 + 1 名员工（`m7-staff`）+ 1 把 Key（`throughput`）**。由于只拆部门账户、不拆个人与 Key 账户，若所有压测 VU 共用同一名员工和同一把 Key，请求仍会在该员工唯一的 `user_account` 与 `token_account` 行上串行等待刷盘（吞吐仍约 25 QPS）。真实的“部门热点”是**同一部门下多名员工各自持 Key 并发调用**。因此为 `loadtest/run.py` 增加 `--users-per-dept` 参数（默认 `1`，兼容旧命令）与 `--dept-shards` 覆盖参数：
   - 在固定场景 **`--departments 1 --users-per-dept 16`（1 个部门、16 名同部门员工各自持 Key）** 下，对比 **`dept-shards = 1`（拆分前）** 与 **`dept-shards = 8`（拆分后）**，作为 `docs/milestones/S3-hot-account.md` 的同场景优化效果数据，并统计慢路径占比；
   - 同时如实记录默认 `--departments 1 --users-per-dept 1`（`dept-shards = 8`）的实测值，作为单员工/单 Key 单行物理上限的说明。
   - 实测结果（`innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`）：在 `1 部门 16 员工` 同场景下，`dept-shards` 从 `1` 改为 `8` 后最高完整通过到达率由 `20` 升至 **`80 请求/秒`**，非流式峰值由 `22.55` 升至 **`89.41 QPS`**，128 VU 流式吞吐由 `24.84` 升至 **`86.33 QPS`**（P50 由 `5,081.0 ms` 降至 **`1,457.1 ms`**），每笔账单平均行锁等待由 `512.1 ms` 降至 **`100.9 ms`**；充足预算阶段慢路径触发率为 `0.00%`，`250` 微元尾段耗尽阶段在剩余总额 $T \le k \cdot \text{pre}$ 后触发慢路径占该阶段 100 笔请求的 `54%`（整轮占比 `0.364%`）。详见 [S3-hot-account.md](milestones/S3-hot-account.md)。

## ADR-22 Micrometer + Prometheus 有限基数指标暴露与链路追踪延后

网关通过 `micrometer-registry-prometheus` 在 `/actuator/prometheus` 暴露设计文档 4.8 节的全部指标（`gateway_requests_total`、`gateway_request_duration_seconds`、`gateway_ttft_seconds`、`gateway_upstream_errors_total`、`gateway_breaker_state`、`gateway_ratelimit_rejected_total`、`gateway_billing_pending`、`gateway_outbox_backlog`、`gateway_dlq_messages`）以及部门子账户预扣快慢路径计数 `gateway_billing_shard_reservations_total`。

为防止高基数标签撑爆 Prometheus 时间序列，指标标签严禁出现 `user_id`、`token_id`、`request_id`；`model` 标签仅对已在 `model_prices` 中注册定价的模型保留原名，任何未定价或非法随机模型名统一折叠为 `"unknown"`。`gateway_billing_pending` 同时结合预扣/结算事务提交后的内存增减回调（捕捉突发流量下的瞬时在途账单峰值）与每 5 秒一次的数据库 `SELECT COUNT(*) FROM billing_records WHERE status = 1` 校准（数据库短暂异常时捕获忽略，不阻塞抓取）。Compose 通过 `observability`（及 `full`）profile 启动 Prometheus 与自动加载 `deploy/grafana/dashboards/llm-gateway.json` 的 Grafana，保持默认核心栈冒烟契约兼容。

第二阶段的分布式链路追踪（OpenTelemetry）本次不做，留到以后演进；当前在线与异步请求追踪依靠网关生成的 32 位 `X-Request-Id` 贯穿调用方、`billing_records`、`quota_ledger` 与 `request_logs`。

## ADR-23 批量请求的事务、租约和重试边界

Flyway V3 沿用设计文档第 3 节。作业归属按用户校验，用户与幂等键唯一。每项请求有独立 request_id。请求体和结果只存库，队列仅传 item ID 和预期尝试次数。批次限制 1 到 100 项，只支持普通 JSON 对话。

```sql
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
```

提交在一个事务内生成作业、子项和发件箱事件。发布器每 200 ms 以短事务领取，提交前将 next_attempt_at 推迟并递增 attempts 作为发送代次。发布在锁外进行，只有收到 confirm 且无退回才按代次标记已发。未确认或进程退出，事件到期可重发。已发事件七天后清理。

```sql
SELECT id, aggregate_id, event_type, payload, attempts FROM outbox_events
WHERE status=0 AND next_attempt_at<=NOW(3) ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED;

UPDATE batch_items SET status='RUNNING', lease_owner=:me,
 lease_until=NOW(3)+INTERVAL 2 MINUTE, attempts=attempts+1
WHERE id=:id AND status='PENDING' AND attempts=:generation;

UPDATE batch_items SET lease_owner=:me, lease_until=NOW(3)+INTERVAL 2 MINUTE, attempts=attempts+1
WHERE id=:id AND status='RUNNING' AND lease_until<NOW(3) AND attempts=:generation;

UPDATE batch_items SET status=:status, result=:result, error=:error, lease_owner=NULL, lease_until=NULL
WHERE id=:id AND status='RUNNING' AND lease_owner=:me AND lease_until>=NOW(3);
```

领取、取消和写回先锁 job，再按 item 主键操作。每次领取生成独立 owner，过期结果不能写入也不能扣款。数据库扫描过期项补发，覆盖崩溃后消息立即重投但租约尚未过期的窗口。预扣沿用 ChargeService 的条件扣减、升序锁与短事务。请求在事务外转发。对同一 request_id 重试复用未决账单，终态账单禁止重放。成功写回和结算同一事务，失败或取消待重试项释放冻结。进度计数只在终态变更成功后由持有 job 锁的一方递增，成功数和失败数之和达到总数后封账。取消只处理待领取项，运行中的项允许正常结算，已取消的作业不回到完成态。四项对账沿用原 SQL。

直连交换机 gateway.batch 的 run 路由到主队列。retry.1、retry.10、retry.60 绑定各自的 TTL 队列，到期经死信交换机路由回 run。超时、429、5xx 最多再试三次，耗尽写入 dead，其他错误直接失败。每个消费者 prefetch=1，手动 ack 在事务提交之后。批量并发独立受限，每渠道给实时调用保留容量。外部模型可能被多次调用，只保证网关账单至多结算一次。

## ADR-24 多实例与渠道并发

保留每个实例自己的熔断器。实例到渠道的网络可能不同，独立判断可以避免一个节点的故障让全部节点切流。代价是每个节点都要积累自己的失败样本。每实例每渠道默认 128 个许可，批量最多占一半，实时可使用全部。配置刷新不重置信号量。达到上限跳到下一渠道，全部饱和返回 503。

共享 Redis 存放鉴权结果，撤销后主动删除。新命名空间隔离旧 60 秒条目，删除失败或跨实例旧读取写回时用 5 秒过期限制影响。Redis 不可用时回源 MySQL。ShedLock 复用 Redis，任务执行至少持锁 5 秒，最长 15 分钟，锁服务不可用则本次调度失败，恢复后等下一次触发。对账、退款和已发事件清理保持幂等，超过租约的任务仍可能重叠。

## ADR-25 批次历史与逐项对账

历史查询先验证提交用户，再以创建时间和批次 ID 双列排序。V4 索引支持同一毫秒内的稳定翻页。游标必须属于调用者，列表不读取正文。详情在可重复读事务内获取进度及明细。同一用户的有效 Key 可以查询历史，账单联查仍校验原始用户、原始 Key 和请求 ID。

成功项不可变，因此上次成功数等于当前值时允许省略回复。首次访问或切换批次必须取完整结果。冻结、退款和失败会在成功数未变时发生，任何轮询都要读取最新账务。实扣只计已结算账单，冻结只计未结账单。合计用 BigInteger 避免多项相加溢出，金额以微元字符串输出。页面不会自动重提已结束的请求。

该接口每次最多读取 100 项。若以后要允许修改成功回复，需改用内容版本号再复用缓存。

## ADR-26 上游尝试两阶段同步记录、Micrometer Tracing 链路追踪与版本化鉴权缓存

### 1. 上游尝试记录（`upstream_attempts`）与两阶段同步写入

`RequestLogWriter` 为保护高并发吞吐允许队列满丢弃、关机丢弃与写库失败不重试，适合非账务的调用明细，但**不能承载后续供应商成本对账所需的上游调用记录**。同时，用户逻辑账单（`billing_records`，按 `request_id` 1:1 维护）与真实上游调用（同一 `request_id` 可能重试多个渠道，产生多次上游费用）必须解耦：

- Flyway V5 新增 `upstream_attempts` 表，主键 `attempt_id`（`CHAR(32)`），关联 `request_id`、`trace_id`、`attempt_no`、`channel_id`、`model`、`protocol`、`is_stream`、`status`、`http_status`、`error_type`、`upstream_request_id`、各 token 字段、`estimated_cost`、`ttft_ms`、`latency_ms`、`started_at`、`finished_at`。
- 状态枚举：`DISPATCHING`、`SUCCEEDED`、`RETRYABLE_ERROR`、`CLIENT_ERROR`、`STREAM_ABORTED`、`UNKNOWN_OUTCOME`。
- **两阶段同步持久化**：
  1. 发起上游 HTTP 请求**之前**，同步执行单行 `INSERT`（状态 `DISPATCHING`）并向请求头透传 `X-Gateway-Attempt-Id` 与 W3C `traceparent`。由于每笔都是新主键行，不触碰 `quota_accounts` 热点行，不引入热点行锁争用；即使网关在已发上游请求后被强杀，库内仍保留 `DISPATCHING` 审计行供后续对账排查。
  2. 上游响应结束、超时或断流后，在独立 `completionExecutor` 线程上同步 `UPDATE` 回填终态、`upstream_request_id`（优先读取上游响应头 `x-request-id` / `openai-request-id` / `anthropic-request-id` / `request-id`，缺失时回退响应 JSON `id`）、token 与耗时，避免 MVC 中断流式线程导致 JDBC 更新被取消。
- 管理台开放 `GET /api/logs/{requestId}/attempts`，严格按登录用户 `user_id` 校验 `billing_records` 或 `request_logs` 归属后返回，禁止跨用户越权查看。

### 2. 链路追踪（Micrometer Tracing + OpenTelemetry + Grafana Tempo）

放弃在数据库自建 `request_spans` 表和前端自研瀑布图，直接复用 Spring Boot 3.5 的 Micrometer Tracing + OpenTelemetry 桥接：

- 网关在关键阶段创建低基数业务 Span：`gateway.auth`、`gateway.ratelimit`、`gateway.quota.reserve`（标注 `shard.path=fast|slow`）、`gateway.upstream.attempt`（标注渠道、重试号、终态并向出站 HTTP 注入 `traceparent`）、`gateway.quota.settle` / `gateway.quota.release`。
- 响应头统一返回 `X-Trace-Id`（32 位 W3C Trace ID），并随 `request_logs.trace_id` 与 `upstream_attempts.trace_id` 落库。管理台日志行直接展示 `trace_id` 及上游尝试展开详情，并提供跳转 Grafana Tempo Explore 的快捷入口。
- 默认 `OTLP_EXPORT_ENABLED=false`（本地单测与容器集成测试仍生成真实 W3C Trace ID 与内存 Span，不产生连接本地 4318 端口的噪音错误）；`observability` Compose profile 启用 Tempo 容器并自动配置 Grafana Tempo 数据源，开启 OTLP HTTP 上报。

### 3. 跨实例鉴权缓存防旧读回写竞态（`tokens.auth_version` + Redis Lua）

现有 `TokenCache` 的 `ReentrantLock[] guards` 仅作用于单 JVM，双实例下存在经典 Cache-Aside 竞态：实例 A 读库拿到有效旧态 → 实例 B 禁用 Key 并删 Redis → 实例 A 将旧有效态回写进 Redis 续命 5 秒。

- Flyway V5 为 `tokens` 增加单调递增列 `auth_version BIGINT NOT NULL DEFAULT 1`，`TokenAdminMapper.update` 同事务执行 `auth_version = auth_version + 1`。
- 保持原有缓存值键 `auth:v2:token:<hash>`（JSON 格式与 5 秒 TTL 不变，兼容既有测试与语义），新增伴随版本围栏键 `auth:v2:ver:<hash>`（60 秒 TTL）：
  - `evict(hash, newVersion)` 执行 Redis Lua 脚本：若 `newVersion >= currentVer`（或围栏不存在），原子设置 `ver = newVersion (EX 60)` 并 `DEL token`。
  - `put(hash, principal)` 执行 Redis Lua 脚本：若 `ver` 存在且 `principal.authVersion < currentVer`，原子拒绝旧读回写并返回 `0`；否则写入 `token (EX 5)` 并推进 `ver`。
- 既解决禁用竞态，也覆盖重新启用、改限额、改可用模型列表的乱序写回问题；若更新事务提交后节点崩溃导致 `evict` 未发出，仍由 5 秒 TTL 兜底限制窗口。

### 4. 双实例三类退出场景独立验收

严格区分三类退出场景的正确性边界，不混为一谈：
1. **正常滚动停机（Graceful Shutdown）**：Nginx 摘除节点流量后网关执行 `server.shutdown=graceful`，在途普通/流式请求平滑完成、不丢单。
2. **进程强制终止（Hard Kill）**：在途连接必然中断，验收新请求快速切至健康节点且未决预扣账单由超时扫表幂等恢复，零超扣零悬挂。
3. **SSE 中途断流**：首包已写出后严禁切换渠道重试，按已收内容估算或释放，账务与 `upstream_attempts(STREAM_ABORTED)` 精确一致。

## ADR-27 入站 Anthropic Messages 协议（`/v1/messages`）适配与 SSE 状态机

为优先支持 Anthropic SDK、Claude Code 等客户端接入网关并用现有 OpenAI 兼容上游跑通真实异构转换，本阶段先开放**入站** `POST /v1/messages`，完整复用既有鉴权、限流、三级分片计费、熔断重试、两阶段 `upstream_attempts` 与 OTel 链路追踪：

- **鉴权与错误契约**：`/v1/messages` 兼容标准 Anthropic `x-api-key` 请求头与 `Authorization: Bearer`，所有 400/401/402/403/429/5xx 拒绝响应按 Anthropic `{"type":"error","error":{"type":"...","message":"..."}}` 格式返回，不影响 `/v1/chat/completions` 的 OpenAI 错误格式。
- **请求翻译（Anthropic → OpenAI）**：支持字符串与块数组形式的 `system` 提示词；支持 `assistant` 文本与 `tool_use` 块映射为 `tool_calls`；将 `user` 消息内嵌的 `tool_result` 块拆为独立 `role="tool"` 消息；映射 `tools`、`tool_choice`（`auto`/`any`/`none`/`tool`）与 `stop_sequences`。
- **响应与流式 SSE 状态机（OpenAI → Anthropic）**：
  - 非流式将 `choices[0].message` 的文本与 `tool_calls` 转为 Anthropic `content` 块数组，映射 `stop_reason`（`stop→end_turn`、`length→max_tokens`、`tool_calls→tool_use`），`usage` 映射 `input_tokens = max(0, prompt - cached)`、`cache_read_input_tokens = cached`、`output_tokens = completion`；计费层仍按原始总 prompt / cached / completion 统一核算，不产生双套口径。
  - 流式通过确定性状态机将 OpenAI chunk 序列翻译为 `message_start → content_block_start → content_block_delta (text_delta / input_json_delta) → content_block_stop → message_delta → message_stop`，自动处理文本与多个 `tool_use` 块切换及尾部 `usage` 聚合。
- **边界说明**：当前版本聚焦文本、多轮 Tool Calling 与 Prompt Cache 计费字段，暂不转换 Anthropic 专有多模态二进制图像块与扩展思考签名块；待入站模型经真实流量打磨稳定后再视需要扩展出站 Anthropic 渠道。

## ADR-28 EWMA 自适应延迟/错误率路由与供应商成本对账

### 1. EWMA 自适应路由与慢渠道恢复机制

静态加权路由在渠道“变慢但未达到超时熔断阈值”的亚健康场景下无法主动避让。本阶段在 `ChannelSelector` 同优先级档位内引入可切换策略（`gateway.routing.strategy=ewma|static`，默认 `ewma`）：

- **每渠道健康追踪（`ChannelHealth`）**：在 `ReentrantLock` 保护下维护指数加权移动平均延迟 `ewmaLatencyMs` 与错误率 `ewmaErrorRate`（平滑因子 $\alpha = 0.25$）。失败调用按 $\max(\text{latencyMs}, 2000\text{ ms})$ 计入延迟惩罚并推进错误率。
- **动态权重公式**：以同优先级健康候选中最低衰减延迟为基准 $L_{\text{base}}$，各渠道有效权重为：
  $$w_{\text{eff}} = \max\left(w_{\text{static}} \cdot r_{\min},\; w_{\text{static}} \cdot \frac{L_{\text{base}}}{\max(1, L_{\text{decay}}) \cdot (1 + 4 \cdot E_{\text{decay}})}\right)$$
- **防“饿死不恢复”双保险**：
  1. **空闲时间衰减**：若渠道空闲 $\Delta t$ 秒，历史高延迟与错误率按 $2^{-\Delta t / T_{1/2}} = e^{-\ln 2 \cdot \Delta t / T_{1/2}}$（默认半衰期 $T_{1/2} = 15\text{ s}$）向档位基准 $L_{\text{base}}$ 衰减；
  2. **最小保底探针流量**：未熔断渠道的动态权重不低于静态权重的 $r_{\min} = 5\%$，持续获得小比例探测请求；一旦慢渠道恢复正常延迟，EWMA 迅速回落并自动重新承接流量。
- **可观测与可对比**：`/api/admin/channels` 与 Vue 渠道页展示各渠道实时 `ewmaLatencyMs`、`ewmaErrorRate` 与样本数；通过切换 `strategy=static` 与 `strategy=ewma` 可在受控实验中对比静态权重、静态+熔断与 EWMA+熔断的 P50/P99、流量分布与恢复时间。

### 2. 供应商成本对账与争议账单核销（`V6`）

保持用户侧 1:1 账单表 `billing_records` 不受污染，在 `upstream_attempts` 之上新增 `supplier_bill_imports` 与 `supplier_reconcile_diffs`：

- 管理员通过 `POST /api/admin/reconcile/supplier/import` 导入某渠道某业务日的供应商对账 CSV（`upstream_request_id,attempt_id,prompt_tokens,completion_tokens,cached_tokens,supplier_cost_micro`）。
- 逐行优先按 `attempt_id`、其次按 `(channel_id, upstream_request_id)` 关联本地 `upstream_attempts`，区分四类差异：
  - `UPSTREAM_BILLED_ON_UNKNOWN`：本地记录为 `UNKNOWN_OUTCOME` / `DISPATCHING` / `RETRYABLE_ERROR`（例如渠道 A 超时断联或网关强杀后用户未为该次尝试付费，或已切至渠道 B 成功），但供应商实际计费——精确量化平台隐性成本吸收；
  - `COST_MISMATCH`：本地成功或半流结算记录的估算成本与供应商账单不一致；
  - `MISSING_LOCAL_ATTEMPT`：供应商账单存在而本地无对应调用记录；
  - `UNBILLED_LOCAL_SUCCESS`：本地 `SUCCEEDED` 有费调用未出现在完整日账单中。
- `GET /api/admin/reconcile/supplier/summary` 聚合当日用户实收（`billing_records`）、上游估算成本、争议净损失与净毛利；`PATCH /api/admin/reconcile/supplier/diffs/{id}` 支持管理员按审计留痕标记 `RESOLVED` 或 `WRITTEN_OFF`。
