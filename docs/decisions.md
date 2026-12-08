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
