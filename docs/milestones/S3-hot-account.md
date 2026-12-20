# S3 部门热点额度子账户拆分与再平衡

第一阶段收尾的刷盘实验（[M8 表 3](M8.md#表-3单部门刷盘策略对照实验验证瓶颈归因)）已证实：默认持久化配置（`innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`）下，同一部门所有请求串行等待单行排他锁，无法通过 MySQL 组提交摊薄每次提交的同步刷盘耗时，导致单部门吞吐卡在约 25 QPS。本模块在不放宽数据库持久化保证、不改变对外接口契约与账务不变量的前提下，将部门额度拆分为 $N$ 个子账户（`gateway.billing.dept-shards`，默认 `8`），消除同部门多员工并发调用的单行热点。

```mermaid
flowchart TD
    A["收到预扣请求 (requestId, pre)"] --> B["按 requestId 哈希选子账户 idx"]
    B --> C["快路径事务：按 account_id 升序条件 UPDATE (选中子账户, 个人, Key)"]
    C -->|"全部成功"| D["同事务写 PENDING 账单与 RESERVE 流水并提交"]
    C -->|"个人或 Key 不足 / k=1 部门不足"| E["回滚并返回对应层级 402"]
    C -->|"选中部门子账户不足且 k > 1"| F["先完整回滚快路径事务，释放全部已持行锁"]
    F --> G["慢路径事务：按 account_id 升序逐行 FOR UPDATE 锁 (全部 k 个子账户, 个人, Key)"]
    G -->|"部门总额 < pre 或个人/Key < pre"| E
    G -->|"三级总额均够用"| H["目标子账户保底 pre + 剩余 R=T-pre 重新均分，写 REBALANCE 流水"]
    H --> D
```

## 从哪里读代码

| 入口 | 设计选择和故障表现 |
| --- | --- |
| [V2__dept_quota_shards.sql](../../gateway/src/main/resources/db/migration/V2__dept_quota_shards.sql) | 在 `quota_accounts` 新增 `shard_index`（默认 `0`），唯一键改为 `(owner_type, owner_id, shard_index)`，并约束非部门账户 `shard_index = 0`。V2 不自动拆分存量部门（存量部门保持 $k = 1$）；修改 `dept-shards` 只影响此后新建的部门。 |
| [ChargeService.reserve 与 rebalanceAndReserve](../../gateway/src/main/java/dev/daemon/gateway/billing/ChargeService.java) | 快路径只锁哈希选中的 1 个部门子账户 + 个人 + Key（按 `account_id` 升序）。若选中的子账户不足且 $k > 1$，先将快路径事务完整回滚（杜绝持锁逆序补锁死锁），再开启新事务按 `account_id` 升序逐行主键等值 `FOR UPDATE`（纯记录锁，无间隙锁），完成均分再平衡与预扣。`REBALANCE` 更新/流水与 `billing_records` 插入处于同一事务内，重复 `request_id` 由账单主键冲突触发整事务回滚。 |
| [DepartmentService.createDepartment 与 adjustDepartmentQuota](../../gateway/src/main/java/dev/daemon/gateway/admin/DepartmentService.java) | 新建部门时按 `dept-shards` 均摊初始预算并写 `ALLOCATE` 流水，`departments.account_id` 指向 0 号子账户。调额时按 `account_id` 升序锁全部子账户并核对乐观锁版本，统一递增 `version + 1`；增额均摊，减额先在正余额子账户上按余额从高到低逐级削峰（保证总余额非负时不把任何子账户扣成负数），超出全部正余额的负值部分再均摊。 |
| [DepartmentMapper](../../gateway/src/main/java/dev/daemon/gateway/mapper/DepartmentMapper.java) 与 [ReportingMapper.ledger](../../gateway/src/main/java/dev/daemon/gateway/mapper/ReportingMapper.java) | 部门视图汇总该部门全部子账户的 `SUM(quota)`、`SUM(frozen_quota)`、`SUM(used_quota)`；流水查询将部门归属扩展至该部门全部子账户（保留 `EXISTS billing_records` 本人调用校验），保证任意分片承接的请求都能在管理台查齐三级流水。 |
| [ReconcileMapper.findDepartmentSettleMismatches](../../gateway/src/main/java/dev/daemon/gateway/billing/ReconcileMapper.java) | 前 3 项单账户核对（可用余额、冻结额与 `PENDING` 账单、超 10 分钟未决）SQL 不变，对每个子账户逐行严格成立；跨级核对改为汇总该部门全部子账户当日 `SETTLE` 总额与该部门全部员工当日 `SETTLE` 总额比对。 |
| [HotDepartmentQuotaIT](../../gateway/src/test/java/dev/daemon/gateway/HotDepartmentQuotaIT.java) | 覆盖 8 分片 100 线程抢额度（验证慢路径大量触发且 Java 与 InnoDB 死锁均为 0）、单分片均不够但部门总额刚好够的碎片归集、慢路径下重复 `request_id` 整事务回滚、部门预算调减双场景及对账零差异。 |

## 复现

### 1. 集成测试

```powershell
mvn -B -ntp -pl gateway test-compile failsafe:integration-test failsafe:verify '-Dit.test=ChargeIT,HotDepartmentQuotaIT,QuotaAdjustmentIT,ReconcileIT,AdminM3IT,AdminConsoleIT' '-Dfailsafe.failIfNoSpecifiedTests=false'
```

### 2. 单部门同场景压测对比

```powershell
mvn -B -ntp -pl gateway -am package '-DskipTests'
$k6Binary = (Get-ChildItem work/k6-v2.4.0 -Recurse -Filter k6.exe | Select-Object -First 1).FullName
# 同一场景（1 个部门、16 名同部门员工各自持 Key）：拆分前 (dept-shards=1) vs 拆分后 (dept-shards=8)
python -u loadtest/run.py --k6 $k6Binary --departments 1 --users-per-dept 16 --dept-shards 1 --dept-quota-stage --output loadtest/results/local-2026-12-09-1dept-16users-1shard.json
python -u loadtest/run.py --k6 $k6Binary --departments 1 --users-per-dept 16 --dept-shards 8 --dept-quota-stage --skip-build --output loadtest/results/local-2026-12-09-1dept-16users-8shards.json
# 物理边界对照：1 个部门、1 名员工、1 把 Key (dept-shards=8)
python -u loadtest/run.py --k6 $k6Binary --departments 1 --users-per-dept 1 --dept-shards 8 --skip-build --output loadtest/results/local-2026-12-09-1dept-1user-8shards.json
```

## 验收

| 验收项 | 验证结果 |
| --- | --- |
| `N = 1` 与存量测试不改断言全部通过 | 通过。`ChargeIT`（11 项）、`QuotaAdjustmentIT`（3 项）、`ReconcileIT`（5 项）、`AdminM3IT`（`dept-shards=1`，4 项）、`AdminConsoleIT`（5 项）共 28 项原有集成测试未改一行断言全部通过。 |
| 1 部门 8 子账户 100 线程并发抢额度 + 零死锁 | 通过。`HotDepartmentQuotaIT.oneHundredThreadsAcrossEightShardsExhaustExactBudgetWithHeavySlowPathAndZeroDeadlocks`：总预算 3,700 微元（每片 462~463 微元）、单次预扣 100 微元，37 笔成功、63 笔返回 402，触发慢路径尝试 72 次、实际再平衡 7 次，`DeadlockLoserDataAccessException` 与 `SHOW ENGINE INNODB STATUS` 死锁记录增量均为 0，结算后对账零差异。 |
| 部门总额刚好够但任意单个子账户不够 | 通过。`HotDepartmentQuotaIT.exactDepartmentTotalSucceedsWhenEverySingleShardHasLessThanPreCharge`：100 微元拆到 8 个子账户（每片 12~13 微元），单笔预扣 100 微元归集成功，`REBALANCE` 流水代数和为 0，管理台流水接口跨分片取回完整 6 条三级流水。 |
| 慢路径下重复 `request_id` 整事务回滚 | 通过。`HotDepartmentQuotaIT.duplicateRequestIdInSlowPathRollsBackRebalanceWithoutChangingShardsOrLedger`：分片余额处于慢路径区间时，同一 `request_id` 二次预扣抛 `DuplicateKeyException`，`REBALANCE` 流水条数、慢路径成功计数与全部 8 个子账户余额零变化。 |
| 调减部门预算双场景 | 通过。`HotDepartmentQuotaIT.budgetReductionShavesPositivePeaksWithoutNegativeShardsAndSplitsOverflowWhenNegative`：调减后总额仍为正（+150 微元）时全部 8 个子账户均 `>= 0`；调减超过全部正余额（总额 -45 微元）时正余额清零后均摊为 5 片 `-6`、3 片 `-5`，对账零差异。 |

## 同场景压测结果与慢路径代价分析

测试环境与 M8 一致：Windows 本机 AMD Ryzen 7 6800H（8 核 16 线程），Docker Engine 29.10.1（16 逻辑 CPU、7.89 GB 内存），MySQL 8 保持生产默认持久化参数（`innodb_flush_log_at_trx_commit=1`、`log_bin=ON`、`sync_binlog=1`），mock 延迟 200 毫秒，SSE 5 片 × 50 毫秒，单笔实扣 5 微元。运行代码见提交 `619413c`。

### 表 1：同一场景（1 个部门、16 名同部门员工各自持 Key）拆分前后对比

两轮运行的工作负载、员工数、Key 数、数据库刷盘策略完全一致，仅将 `DEPT_SHARDS` 从 `1` 改为 `8`。原始数据见 [拆分前 1 分片](../../loadtest/results/local-2026-12-09-1dept-16users-1shard.json) 与 [拆分后 8 分片](../../loadtest/results/local-2026-12-09-1dept-16users-8shards.json)。

| 指标（`--departments 1 --users-per-dept 16`，`flush=1`） | 拆分前 `dept-shards=1` | 拆分后 `dept-shards=8` | 同场景变化 |
| --- | ---: | ---: | ---: |
| 最高完整通过到达率档位 | 20 请求/秒 | **80 请求/秒**（`rate-80` 1,601/1,601 全过，78.75 QPS） | **4.0×** |
| 非流式最高实测成功 QPS | 22.55（`rate-30` 丢 85 次） | **89.41**（`rate-120` 丢 440 次） | **3.96×** |
| 20 请求/秒网关路径增量（P50 / P99） | 61.574 / 237.563 ms | **46.102 / 134.797 ms** | P99 **−43.3%** |
| 稳态 `rate-20` 总响应（P50 / P99） | 251.979 / 298.492 ms | **246.978 / 297.839 ms** | 持平略优 |
| 稳态 `rate-80` 总响应（P50 / P99） | 未到达（30 档已饱和） | **372.306 / 880.706 ms** | 新增通过档 |
| 128 VU 流式成功数与吞吐 | 600（24.84 QPS） | **1,820（86.33 QPS）** | **3.48×** |
| 128 VU 流式响应（P50 / P99） | 5,081.0 / 7,272.9 ms | **1,457.1 / 2,055.7 ms** | P50 **−71.3%** / P99 **−71.7%** |
| 128 VU 活跃上游 SSE 采样峰值 | 15 | **50** | **3.33×** |
| 100 VU 争抢 250 微元部门限额（`dept-quota`） | 24.89 QPS（P50 1,055.4 ms） | **42.74 QPS（P50 856.7 ms）** | 吞吐 **+71.7%** |
| 已结算账单 / 异步落库日志 | 4,613 / 4,713 | **14,780 / 14,880** | — |
| 每笔账单平均 InnoDB 行锁等待 | 512.1 ms | **100.9 ms** | **−80.3%** |
| 超扣 / 单户及跨级账实差异 / 日志丢弃 | 0 / 0 / 0 | **0 / 0 / 0** | 零差错 |

### 慢路径触发频率与已知尾段代价分析

在拆分后（`dept-shards=8`）的整轮 `14,830` 次预扣尝试中，`ChargeService` 优雅停机汇总计数（见 `local-2026-12-09-1dept-16users-8shards.json` 的 `audit.chargeShards`、`primaryDepartment` 与 `tightDepartment`）：

- **快路径成功（`fastPath`）**：`14,776` 次（占全部预扣尝试的 **99.636%**）
- **慢路径总尝试（`slowPathAttempts`）**：`54` 次（占整轮全部预扣尝试的 **0.364%**）
- **慢路径完成归集再平衡并预扣成功（`slowPathRebalances`）**：`4` 次（共写入 `23` 条 `REBALANCE` 流水，代数和为 `0`；其余 `50` 次慢路径尝试为部门预算归零后的 `402 insufficient_department_quota` 精确拒绝）

按部门剩余余额水平拆解：

1. **常规充足预算阶段（主压测部门 `10,000,000` 微元，共完成 `14,680` 笔调用 + `quota` 阶段 `50` 笔，期末剩余 `9,926,350` 微元）**：`REBALANCE` 流水为 **`0` 条**，**慢路径触发率为 `0.00%`（`0 / 14,730`）**。因为各分片余额（约 `124 万` 微元）远大于单次预扣额 `pre = 5` 微元，请求 100% 走单分片快路径。
2. **尾段耗尽阶段（`dept-quota` 边界测试部门：初始总预算 `250` 微元拆为 8 片 `[32, 32, 31, 31, 31, 31, 31, 31]`，`pre = 5` 微元，100 并发请求）**：
   - 前 **`46` 笔**成功请求走快路径，将部门剩余总额 $T$ 从 `250` 微元消耗至 `20` 微元。
   - **频繁触发阈值**：当部门剩余可用总额降至 $T \le k \cdot \text{pre}$（本例中 $8 \times 5 = 40$ 微元；更一般地，一旦触发首次再平衡后剩余额 $R = T - \text{pre}$ 满足 $R / k < \text{pre}$，即 $T < (k + 1) \cdot \text{pre} = 45$ 微元）时，再平衡会把每个子账户摊到 $\lfloor R / k \rfloor < \text{pre}$。此后在管理员补充预算前，**几乎每一笔请求（本轮尾段剩余 `4` 笔成功请求 + 耗尽后的 `50` 笔 `402` 请求，占该尾段 100 笔请求的 `54%`）都会进入慢路径**，按 `account_id` 升序锁定 $k + 2 = 10$ 行（8 个部门子账户 + 个人 + Key）。
   - 这是均分再平衡换取“尾段最后一微元也不误报 402（零死钱）”的已知设计代价。即便包含这 54 次慢路径锁，由于前 46 笔在 8 个分片上并行完成，100 并发争抢 250 微元部门限额的整体完成吞吐仍从拆分前的 `24.89 QPS`（P50 `1,055.4 ms`）提升至 `42.74 QPS`（P50 `856.7 ms`）。

### 表 2：单员工、单 Key 物理上限对照（1 个部门、1 名员工、1 把 Key，`dept-shards=8`）

由于个人账户（`owner_type = 2`）与 Key 账户（`owner_type = 3`）不拆分，当所有并发请求全部共用**同一名员工和同一把 Key**（`--departments 1 --users-per-dept 1 --dept-shards 8`，原始数据见 [单员工 8 分片对照](../../loadtest/results/local-2026-12-09-1dept-1user-8shards.json)）时，虽然部门子账户已分散到 8 行，但每次预扣与结算仍需更新该员工唯一的 `user_account` 与 `token_account` 单行：

| 指标（`--departments 1 --users-per-dept 1`） | 单员工 `dept-shards=1`（`local-2026-12-08.json`） | 单员工 `dept-shards=8`（`local-2026-12-09-1dept-1user-8shards.json`） |
| --- | ---: | ---: |
| 最高完整通过到达率档位 | 20 请求/秒 | 20 请求/秒 |
| 非流式最高实测成功 QPS | 24.19 | 23.51 |
| 128 VU 流式吞吐 | 25.50 QPS | 24.78 QPS |
| 每笔账单平均 InnoDB 行锁等待 | 482.9 ms | 491.2 ms |
| 超扣 / 账实差异 / 日志丢弃 | 0 / 0 / 0 | 0 / 0 / 0 |

这印证了三级计费的数据行锁边界：单名员工/单把 Key 的物理并发上限仍约为 25 QPS（生产环境中单把 Key 默认受 `60 RPM = 1 请求/秒` 限流约束，远低于 25 QPS）；而部门子账户拆分解决的正是“同一部门下数十名员工各自持 Key 并发调用时，在部门汇总账户上撞锁排队”的真实业务瓶颈。
