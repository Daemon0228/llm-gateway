# llm-gateway

[![CI](https://github.com/Daemon0228/llm-gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/Daemon0228/llm-gateway/actions/workflows/ci.yml)

基于 **Java 21**、**Spring Boot 3.5**、**MyBatis**、**Flyway**、**MySQL 8**、**Redis 7**、**RabbitMQ 3.13** 与 **Vue 3** 实现的企业内部 OpenAI 兼容大模型网关。核心聚焦于三级额度严密计费、MySQL 热点账户拆分、多渠道容灾熔断、Outbox + RabbitMQ 异步批量任务与可复现的故障注入验证。

[English](README.md) · [系统架构](#系统架构) · [热点拆分压测](#热点部门账户拆分压测) · [故障注入](#故障注入toxiproxy) · [本地验证](#本地验证) · [文档索引](#文档与里程碑索引)

## 系统架构

```mermaid
flowchart LR
    Clients["OpenAI SDK / Coding Agent Harness / Vue 3 管理台"] --> Edge["Nginx 反向代理<br/>(关闭 SSE 缓冲)"]
    Edge --> GW1["Gateway 节点 1<br/>(Spring Boot 3.5 / Java 21)"]
    Edge --> GW2["Gateway 节点 2<br/>(Spring Boot 3.5 / Java 21)"]

    GW1 & GW2 --> MySQL[("MySQL 8 (Flyway V1–V4)<br/>三级分片额度 · 账单流水 · Outbox")]
    GW1 & GW2 --> Redis[("Redis 7<br/>60s 滑动窗口限流 · 5s 鉴权缓存 · ShedLock")]
    GW1 & GW2 --> MQ[("RabbitMQ 3.13<br/>Batch 消费 · 1s/10s/60s 三档延迟重试与死信")]
    GW1 & GW2 --> Up["多上游渠道<br/>(优先级权重路由 · 熔断器 · 信号量舱壁)"]

    Prom["Prometheus"] -. "/actuator/prometheus" .-> GW1 & GW2
    Graf["Grafana 看板"] --> Prom
```

## 核心代码入口

| 模块 | 入口文件 | 解决的问题 |
| --- | --- | --- |
| **三级额度计费与 8 分片再平衡** | [ChargeService.java](gateway/src/main/java/dev/daemon/gateway/billing/ChargeService.java) · [V2__dept_quota_shards.sql](gateway/src/main/resources/db/migration/V2__dept_quota_shards.sql) · [HotDepartmentQuotaIT.java](gateway/src/test/java/dev/daemon/gateway/HotDepartmentQuotaIT.java) | 部门 / 个人 / Key 三级独立上限，按 `account_id` 升序加锁预扣与结算。部门账户默认拆为 8 个子账户；选中分片余额不足时先回滚快路径再升序锁全部分片均分再平衡，兼顾无死锁与尾段零死钱。 |
| **每日对账与乐观锁调额** | [ReconcileJob.java](gateway/src/main/java/dev/daemon/gateway/billing/ReconcileJob.java) · [DepartmentService.java](gateway/src/main/java/dev/daemon/gateway/admin/DepartmentService.java) · [ReconcileIT.java](gateway/src/test/java/dev/daemon/gateway/ReconcileIT.java) | 四项日终核对（可用余额、冻结与 `PENDING` 账单、超 10 分钟未决账单、部门与员工当日结算跨级一致）。后台调额使用乐观锁 `version`，减额按高余额削峰不把正分片扣成负数。 |
| **鉴权加密与滑动窗口限流** | [TokenCache.java](gateway/src/main/java/dev/daemon/gateway/auth/TokenCache.java) · [RateLimiter.java](gateway/src/main/java/dev/daemon/gateway/ratelimit/RateLimiter.java) · [AuthenticationIT.java](gateway/src/test/java/dev/daemon/gateway/AuthenticationIT.java) | SHA-256 网关 Key 鉴权与 Redis 缓存（集群模式 5 秒 TTL），上游 Key 采用 AES-GCM 密文存储；预扣前执行 Redis 60 秒滑动窗口 RPM/TPM 限流（`429` + `Retry-After`），Redis 不可用时告警放行并由 MySQL 兜底扣费。 |
| **路由选路、熔断与舱壁隔离** | [ChannelSelector.java](gateway/src/main/java/dev/daemon/gateway/relay/ChannelSelector.java) · [CircuitBreaker.java](gateway/src/main/java/dev/daemon/gateway/relay/CircuitBreaker.java) · [RelayService.java](gateway/src/main/java/dev/daemon/gateway/relay/RelayService.java) | 最高优先级内按权重选路，连接/超时/429/5xx 最多换渠道重试 2 次（SSE 写出后不切渠道），按渠道独立熔断与半开试探，叠加每渠道信号量舱壁防单渠道慢查询拖垮全局。 |
| **异步 Batch API（Outbox + MQ）** | [OutboxPublisher.java](gateway/src/main/java/dev/daemon/gateway/batch/OutboxPublisher.java) · [BatchWorker.java](gateway/src/main/java/dev/daemon/gateway/batch/BatchWorker.java) · [BatchQueues.java](gateway/src/main/java/dev/daemon/gateway/batch/BatchQueues.java) · [BatchAndFaultIT.java](gateway/src/test/java/dev/daemon/gateway/batch/BatchAndFaultIT.java) | `/v1/batches` 同事务落盘作业与 Outbox 事件（`V3`/`V4`），`FOR UPDATE SKIP LOCKED` + Publisher Confirm 投递；Worker 通过租约围栏防过期覆盖，支持 1s / 10s / 60s 三档 TTL+DLX 重试、死信队列、取消竞态处理与幂等提交。 |
| **双实例协同与可观测性** | [compose.cluster.yml](compose.cluster.yml) · [GatewayMetrics.java](gateway/src/main/java/dev/daemon/gateway/metrics/GatewayMetrics.java) · [ClusterJobsIT.java](gateway/src/test/java/dev/daemon/gateway/ClusterJobsIT.java) | Redis ShedLock 协调双实例定时任务（日终对账、超时退单、Outbox 补发）；Micrometer 暴露 `/actuator/prometheus` 指标并内置 Grafana 监控看板。 |
| **异步日志、管理台与 Harness 接入** | [RequestLogWriter.java](gateway/src/main/java/dev/daemon/gateway/log/RequestLogWriter.java) · [web/src](web/src) · [integrations/harness](integrations/harness) | 结算后日志走有界队列后台批写，与同步计费事务解耦；Vue 3 管理台提供 RBAC 权限、渠道/价格/额度治理、游标分页账单流水、批量工作区（CSV/JSON 导出与断线恢复），并附 [coding-agent-harness](https://github.com/Daemon0228/coding-agent-harness) 适配补丁。 |

## 热点部门账户拆分压测

同部门 16 名员工各自持 Key 并发请求时，所有预扣与结算都在争抢同一行部门额度记录，在 MySQL 默认持久化配置（`innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`）下串行排队，无法借助组提交摊薄刷盘耗时。对照实验中仅将 `innodb_flush_log_at_trx_commit` 临时改为 `2`，单部门峰值即由 `24.19` 升至 `52.57 QPS`，验证了瓶颈归因（见 [M8 压测记录](docs/milestones/M8.md)）。

在**不放宽 MySQL 持久化配置**的前提下，将部门账户拆分为 **8 个子账户**，同场景本地 k6 对比结果如下（`--departments 1 --users-per-dept 16`，200 ms 模拟上游，SSE 5 片）：

| 指标（1 部门 · 16 员工 · `flush=1`） | 拆分前（1 分片） | 拆分后（8 分片） | 变化 |
| --- | ---: | ---: | ---: |
| 最高完整通过到达率档位 | 20 请求/秒 | **80 请求/秒** | **4.0×** |
| 非流式最高实测吞吐 | 22.55 QPS（`rate-30` 丢 85 次） | **89.41 QPS**（`rate-80` 1,601/1,601） | **3.96×** |
| 20 请求/秒网关路径增量（P50 / P99） | 61.6 / 237.6 ms | **46.1 / 134.8 ms** | P99 **−43.3%** |
| 128 VU SSE 流式吞吐 | 24.84 QPS（P50 5,081 ms） | **86.33 QPS**（P50 1,457 ms） | **3.48×** |
| 100 VU 争抢 250 微元部门限额 | 24.89 QPS | **42.74 QPS** | **+71.7%** |
| 每笔账单平均 InnoDB 行锁等待 | 512.1 ms | **100.9 ms** | **−80.3%** |
| 超扣 / 账实差异 / 日志丢弃 | 0 / 0 / 0 | **0 / 0 / 0** | 零差错 |

**已知代价与边界**（完整数据与 JSON 见 [S3-hot-account.md](docs/milestones/S3-hot-account.md)）：
- **尾段再平衡开销**：预算充足阶段慢路径触发率为 **0.00%**（`0 / 14,730`）；当部门剩余余额跌破 `(k + 1) × pre` 后，尾段约 **54%** 请求会进入慢路径（升序锁 `k + 2` 行）以保证零死钱。
- **单员工单 Key 上限**：个人与 Key 账户不拆分，单员工压单 Key 的本地上限仍约 `24 QPS`（远高于常规单 Key RPM 限流）。
- **测试边界**：上述数据均来自单机 Docker + 模拟上游，不代表生产吞吐上限。

## 故障注入（Toxiproxy）

[BatchAndFaultIT.java](gateway/src/test/java/dev/daemon/gateway/batch/BatchAndFaultIT.java) 基于真实 MySQL 8、Redis 7、RabbitMQ 3.13 与 Toxiproxy 2.12 容器实测 6 类故障场景（详见 [docs/fault-injection.md](docs/fault-injection.md)）：

| 故障场景 | 实测结果 |
| --- | --- |
| 上游延迟 10 秒 | 主渠道超时并触发熔断（OPEN），备用渠道接管全部 3 笔请求（累计重试 2 次）。 |
| SSE 中途截断 | 下行限流 1,300 字节；HTTP 头送出后重试 0 次，账单按估算输入与已收输出结算。 |
| Redis 断开 | 回源 MySQL 鉴权，限流模块告警放行，有额度请求正常返回 200 并完成结算。 |
| MySQL 断开 | 即使鉴权缓存命中也直接返回 `503`，上游零调用（计费库不可用时拒绝放行）。 |
| RabbitMQ 断开 | 批次提交仍成功落盘 Outbox，MQ 恢复后自动补发并完成所有子项。 |
| 网关进程强制终止 | **与设计文档 4.9 节的实测差异**：未决预扣保持冻结，待 10 分钟超时扫描执行一次幂等全额退款（实扣 0、四项对账零差异），未在缺少可靠上游用量时直接按预扣全额扣费。 |

## 回归测试与界面预览

- **全量回归**：**123/123** Maven 测试通过（`88` 项真实容器集成测试 + `31` 项网关单测 + `4` 项 mock 测试）+ **5/5** 前端单元测试 + Playwright 双实例集群浏览器与数据库逐笔核对（[S2-verification.md](docs/milestones/S2-verification.md)）。

<p>
  <img src="docs/milestones/assets/s2-grafana-dashboard.png" alt="Grafana 双实例监控看板" width="49%" />
  <img src="docs/milestones/assets/s2-batch-results.png" alt="Vue 3 批量任务结果与逐笔对账界面" width="49%" />
</p>

## 本地验证

需要 JDK 21、Maven 3.9、正在运行的 Linux 容器引擎（Docker）及 Node.js 22+。测试需要进程环境中的 3 个临时变量：`ENCRYPTION_KEY`（32 字节 Base64）、`JWT_SECRET`（至少 32 字节）、`M1_TEST_UPSTREAM_API_KEY`（非空）。

```powershell
$random = [Security.Cryptography.RandomNumberGenerator]::Create()
$encryption = New-Object byte[] 32; $jwt = New-Object byte[] 32; $upstream = New-Object byte[] 24
$random.GetBytes($encryption); $random.GetBytes($jwt); $random.GetBytes($upstream); $random.Dispose()
$env:ENCRYPTION_KEY = [Convert]::ToBase64String($encryption)
$env:JWT_SECRET = [Convert]::ToBase64String($jwt)
$env:M1_TEST_UPSTREAM_API_KEY = [Convert]::ToBase64String($upstream)

mvn -B -ntp verify
npm --prefix web ci; npm --prefix web test; npm --prefix web run build
```

## Compose 部署

### 单实例 + 管理台

```sh
java deploy/PrepareEnvironment.java
docker compose --profile console up --build --detach
mvn -B -ntp -pl gateway -am test-compile failsafe:integration-test failsafe:verify -Dit.test=ComposeSmokeCheck -Dfailsafe.failIfNoSpecifiedTests=false
```

- 网关健康检查：`http://localhost:18080/actuator/health` · Swagger UI：`http://localhost:18080/swagger-ui/index.html`
- 管理台：`http://localhost:18082/`（可用 `CONSOLE_PORT` 覆盖）

### 双实例集群 + Batch + Prometheus / Grafana

```sh
docker compose -p gateway-cluster -f docker-compose.yml -f compose.cluster.yml --profile observability up --build -d
```

- 集群管理台（Nginx）：`http://127.0.0.1:18084/` · Prometheus：`http://127.0.0.1:19090/targets` · Grafana：`http://127.0.0.1:13000/`

### 本地 k6 压测

```powershell
mvn -B -ntp -pl gateway -am package '-DskipTests'
python -u loadtest/run.py --k6 $k6Binary --departments 1 --users-per-dept 16 --dept-shards 1 --dept-quota-stage --output work/1shard.json
python -u loadtest/run.py --k6 $k6Binary --departments 1 --users-per-dept 16 --dept-shards 8 --dept-quota-stage --skip-build --output work/8shards.json
```

## 文档与里程碑索引

- **需求、设计与自查**：[业务需求 PRODUCT.md](PRODUCT.md) · [技术设计 DESIGN.md](DESIGN.md) · [架构决策 ADR](docs/decisions.md) · [安全自查记录](docs/security-review.md)
- **第二/三阶段实测**：[S3 部门热点额度拆分](docs/milestones/S3-hot-account.md) · [Toxiproxy 故障注入](docs/fault-injection.md) · [S2 双实例与批量验收](docs/milestones/S2-verification.md) · [S2 批量任务](docs/milestones/S2-batch.md) · [S2 双实例与舱壁](docs/milestones/S2-cluster.md) · [S2 监控看板](docs/milestones/S2-observability.md)
- **第一阶段里程碑**：[M0](docs/milestones/M0.md) · [M1](docs/milestones/M1.md) · [M2](docs/milestones/M2.md) · [M3](docs/milestones/M3.md) · [M4](docs/milestones/M4.md) · [M5](docs/milestones/M5.md) · [M6 Harness 接入](docs/milestones/M6.md) · [M7 管理台](docs/milestones/M7.md) · [M8 异步日志与压测](docs/milestones/M8.md)
- **自测题单**：[62 道架构与并发自测题（仅附源码定位）](docs/STUDY_GUIDE_AND_INTERVIEW_QA.md)

> **演进说明**：首个提交 `caea0f5` 保留了早期单模块原型，其内存数据库测试无法证明 MySQL 并发锁行为（问题复现见 [`experiments/m2`](experiments/m2)）。当前所有运行模块（`gateway/`、`mock-upstream/`、`web/`）均从 M0 起基于真实容器重新构建并逐阶段验收。

## License

[MIT](LICENSE)
