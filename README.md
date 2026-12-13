# llm-gateway

这是一个用于学习和简历展示的 Java 后端项目，业务背景是假设的企业内部统一模型服务平台。第一阶段 M0 至 M8 覆盖转发、计费、对账、限流、渠道容错、Harness 接入、管理后台与异步日志压测。当前分支还包含部门额度分片、双实例部署、监控看板和异步批量请求。Flyway 最新迁移为 V4。

[批量任务与账单](docs/milestones/S2-batch.md) · [双实例部署](#双实例与批量任务) · [监控](docs/milestones/S2-observability.md) · [故障实测](docs/fault-injection.md) · [本地验收](docs/milestones/S2-verification.md)

## 来源与当前状态

初始实现由 Antigravity 于 2026-11-30 生成。提交 `caea0f5` 原样保存了 62 个文件，未包含 `target/`。原始源码目录保持只读。原始测试使用的数据库和测试方式不能证明 MySQL 并发账务正确性，因此不沿用原 README 的并发和性能结论。

M0 由 Codex 建立 Java 21、Spring Boot 3.5.16 的 Maven 双模块工程，引入 MyBatis、Flyway、真实 MySQL 8 / Redis 7 集成测试和独立 mock 服务。旧业务代码尚未迁移到运行模块，避免旧表、旧接口与 v0.4 混用；后续按里程碑从首个提交读取、复核和重写。M2 已保留原版预扣的复现实验。

M1 由 Codex 实现网关 Key 的 SHA-256 鉴权、Redis 鉴权缓存（集群版改为 5 秒）、渠道 Key 的 AES-GCM 加密、`/v1/models`、单渠道普通与 SSE 转发、同步调用日志。官方 OpenAI Java SDK 4.119.0 在集成测试中实际调用网关，再通过网络访问独立的 mock 进程。验证记录见 [M1](docs/milestones/M1.md)。

M2 已接入 MySQL 计价、部门和个人及可选 Key 额度、预扣与结算、超时释放。模型缺价时返回 503，任一级额度不足返回 402。普通转发保留上游 JSON，流式转发保留 SSE 事件，并请求最终 usage；缺失 usage 时用 jtokkit 估算，在日志中标记。

M3 已实现乐观锁调额与 `ADJUST` 流水、每日对账任务 `ReconcileJob`（核对可用余额、冻结余额与 PENDING 账单、超时未决账单以及部门与员工当日结算跨级一致性），并接入 Spring Security + JWT 登录及部门预算、本部门员工调额、对账差异查询接口。

M4 对 `/v1/chat/completions` 按 Key 应用 Redis 60 秒滑动窗口，读取 `tokens.rpm_limit` 和 `tokens.tpm_limit`。超限返回 429 和 `Retry-After`，在预扣额度之前结束请求。Redis 不可用时放行并告警，请求继续按 MySQL 额度计费。

M5 按分组和模型读 `abilities`，优先在最高可用优先级内按权重选路。上游连接故障、超时、429 和 5xx 可换渠道，最多重试两次。每个渠道有独立熔断状态，冷却后放行一次试探。SSE 开始写出后保持原渠道。

M6 通过 `integrations/harness/gateway.patch` 给 Coding Agent Harness 提供流式工具调用、网关请求 ID 和按 `Retry-After` 重试。按 [M6 验收命令](docs/milestones/M6.md#复现) 在独立副本运行原项目的评测，使用 MySQL 日志、账单和流水逐笔核对。

M7 提供 Swagger 和 Vue 3 管理台。平台管理员管理渠道、价格和部门预算，部门负责人调整本部门员工额度，每个用户管理自己的 Key、查看调用日志、额度流水和用量。用真实 Harness 跑完整操作的命令见 [M7 演示](docs/milestones/M7.md#复现)。

M8 在请求结算后把调用日志放入内存队列，由后台批写 MySQL。日志和用量页会短暂延迟，额度与账单仍随同步事务提交。

S2 在集群配置下开放 `/v1/batches`。MySQL 保存作业、每条请求和待发布事件，RabbitMQ 分发任务与延迟重试。管理台支持一行一个问题、按账号查历史、筛选、逐条查账和 JSON / CSV 导出。提交回执丢失时可以沿用原标识重试，已拿到批次 ID 后只自动重试查询。仅保留在当前页面的未扣款失败项可生成重试草稿，提交前需要本人确认。

S3 把同一部门的预算分散到多个子账户。默认分为 8 份，配置和再平衡规则见 [部门额度分片](docs/milestones/S3-hot-account.md)。

## 本地 k6 压测

在 PowerShell 仓库根目录准备 JDK 21、Maven、Docker、Python 和 k6。将 `$k6Binary` 设为本机 k6 的路径，运行以下命令。

```powershell
mvn -B -ntp -pl gateway -am package '-DskipTests'
python -u loadtest/run.py --k6 $k6Binary --departments 1 --output work/M8-single-dept.json
python -u loadtest/run.py --k6 $k6Binary --departments 16 --skip-build --output work/M8-16depts.json
```

此命令自动构建隔离环境，运行延迟对照、吞吐阶梯、流式并发及 100 并发请求争抢限额。结果包括实际成功 QPS、请求量、P50/P99、活跃流采样和 MySQL 账务核对。复跑细节见 [M8 讲解与验收记录](docs/milestones/M8.md)。

2026-12-08 优化合并三级流水写入、模型价格 30 秒缓存、无锁读入队与连接队列后，本机同配置复测结果如下：
- **单部门同场景优化前后对比（`--departments 1`）**：所有并发请求争用同一组三级账户行锁，最高完整通过档仍为 20 请求/秒（单档最高实测完成速率由 23.39 QPS 微升至 **25.50 QPS**），稳态 `rate-20` P99 由 354.680 毫秒降至 **295.061 毫秒**，128 VU 流式活跃上游流采样峰值由 14 条升至 **34 条**，100 并发争抢限额中位耗时由 1502.7 毫秒降至 **1068.3 毫秒**，4758 笔结算账单零差异。[单部门优化前](loadtest/results/local-2026-12-07.json) · [单部门优化后](loadtest/results/local-2026-12-08.json)
- **单部门刷盘策略对照实验（`--departments 1 --mysql-flush-log-at-trx-commit 2`）**：仅在一次性压测覆盖文件中把 `innodb_flush_log_at_trx_commit` 临时设为 `2`（保留 `sync_binlog=1`，不改默认配置）后，单部门最高完整通过档由 20 升至 **40 请求/秒**，非流式峰值由 24.19 升至 **52.57 QPS**，256 VU 流式 1,224/1,224 全过（**51.52 QPS**），20 请求/秒网关增量 P99 由 213.543 毫秒降至 **86.855 毫秒**，证实单部门瓶颈主因是单行排他锁串行化阻碍事务日志组提交。[单部门 flush=2 对照](loadtest/results/local-2026-12-08-flush2.json)
- **不同场景对照：16 部门负载分散（`--departments 16`，非单部门优化效果）**：将流量均匀分散到 16 个独立部门账户后，最高完整通过档为 **160 请求/秒**（非流式实际成功 **157.74 QPS**，流式 128 VU 达 **165.50 QPS**、采样活跃流峰值 **87 条**、P50 **752.5 毫秒**）。20 请求/秒端到端对照中网关路径增量为 P50 **47.609 毫秒**、P99 **134.600 毫秒**；每笔账单平均行锁等待为 **21.1 毫秒**。整轮核对 **25,965 笔已结算账单（129,825 微元）** 与 **26,015 条异步日志**，超扣、账务差异与日志丢弃均为 0。[16 部门实测 JSON](loadtest/results/local-2026-12-08-16depts.json)

## M2 计费准备

有权使用的模型需要在 model_prices 中配置每百万 Token 的微元价格，部门和个人需要有预算。Key 可以不绑定独立账户。各次初始预算分配和 ALLOCATE 流水一起提交。平台管理员可在管理台配置价格和部门预算。开发库启动时只执行建表迁移，账号需要预置。

没有指定输出上限时，预扣读取 gateway.billing.model-max-tokens 中对应模型的值，缺省取 gateway.billing.default-max-tokens（1024）。这项配置只用于预估，实际费用按返回用量计算。超出预扣仍按实扣款。中途断开且没有最终用量时，按已收到内容估算。每分钟扫描超过十分钟的待结算账单并全额退回，原因及代价见 [M2 学习说明](docs/milestones/M2.md)。

## 本地验证

需要 JDK 21、Maven 3.9、正在运行的 Linux Docker 引擎及 Compose。部署辅助检查复用 Java 和 Maven。

```sh
java -version
mvn -version
docker info
```

测试需要只存在于进程环境中的临时值：Base64 编码的 32 字节 `ENCRYPTION_KEY`、至少 32 字节的 `JWT_SECRET`，以及非空的 `M1_TEST_UPSTREAM_API_KEY`。Windows PowerShell 示例：

```powershell
$random = [Security.Cryptography.RandomNumberGenerator]::Create()
$encryption = New-Object byte[] 32
$jwt = New-Object byte[] 32
$upstream = New-Object byte[] 24
$random.GetBytes($encryption)
$random.GetBytes($jwt)
$random.GetBytes($upstream)
$env:ENCRYPTION_KEY = [Convert]::ToBase64String($encryption)
$env:JWT_SECRET = [Convert]::ToBase64String($jwt)
$env:M1_TEST_UPSTREAM_API_KEY = [Convert]::ToBase64String($upstream)
$random.Dispose()
mvn -B -ntp verify
```

测试密钥不打印、不写入源码或配置；一次性测试数据库随容器销毁。持久数据库中的渠道密文应使用稳定的环境加密密钥。CI 通过 `java deploy/PrepareEnvironment.java --ci` 向 GitHub 的临时环境导出文件写入随机测试值。

Surefire 执行普通单元测试和 mock 的 HTTP 测试；Failsafe 执行真实 MySQL 8 / Redis 7 集成测试，批量与故障测试还使用 RabbitMQ 3.13 和 Toxiproxy。`RelayIT` 启动打包后的独立 mock JVM，验证官方 SDK、同步日志和客户端断开。根工程先打包 mock，再执行网关测试；首次只测 gateway 时应先运行 `mvn -B -ntp -pl mock-upstream package`。没有 Docker 会报错，不会跳过容器验收。

## Compose 部署

在仓库根目录执行：

```sh
java deploy/PrepareEnvironment.java
docker compose up --build --detach
mvn -B -ntp -pl gateway -am test-compile failsafe:integration-test failsafe:verify '-Dit.test=ComposeSmokeCheck' '-Dfailsafe.failIfNoSpecifiedTests=false'
docker compose ps
```

初始化脚本为新 `.env` 生成数据库口令、JWT 密钥、RabbitMQ 口令和 Grafana 管理密码。已有 `.env` 时跳过初始化命令，保留旧库的凭据。使用渠道密文需要从进程环境设置稳定的 `ENCRYPTION_KEY`，管理台登录需要 `JWT_SECRET`。SDK 验收在一次性容器内准备账号、Key 哈希和加密渠道。

默认访问地址：[网关健康检查](http://localhost:18080/actuator/health)、[mock 健康检查](http://localhost:18081/actuator/health)。MySQL 和 Redis 分别绑定本机 13306、16379，避免占用常见的本地服务端口。端口可通过 `.env` 修改。表只由网关启动时的 Flyway 迁移创建。

启动管理台时启用 Compose 的 `console` profile。

```sh
docker compose --profile console up --build --detach
```

管理台默认绑定本机 18082，可用 `CONSOLE_PORT` 修改。Swagger 可从管理台的 API 文档入口访问，也可直接通过网关访问。浏览器按部署地址请求同源管理 API。使用预置账号登录，或者按 M7 文档在隔离环境演示。

- [管理台](http://localhost:18082/)
- [Swagger UI](http://localhost:18080/swagger-ui/index.html)
- [OpenAPI JSON](http://localhost:18080/v3/api-docs)

mock 提供 `POST /v1/chat/completions`，支持 JSON、SSE、可配置延迟、错误率和分片间隔。`MOCK_DELAY_MS` 默认 200，`MOCK_ERROR_RATE` 默认 0，`MOCK_STREAM_INTERVAL_MS` 默认 20，`MOCK_STREAM_CHUNKS` 默认 5。`MOCK_OMIT_USAGE` 可模拟缺失用量；独立测试进程通过环境变量 `MOCK_UPSTREAM_API_KEY` 要求鉴权。默认 usage 是合成数据：3 个输入、5 个输出，用于可复现测试，不代表真实模型分词。mock 健康检查的 `components.streams.details` 返回活跃、正常完成与断开流计数。

停止服务并保留数据库卷：

```sh
docker compose down
```

## 双实例与批量任务

基础 Compose 仍默认关闭批量任务。首次运行时按上节准备本地配置。确认 `ENCRYPTION_KEY`、`JWT_SECRET`、`RABBITMQ_PASSWORD` 和 `GRAFANA_ADMIN_PASSWORD` 已设置。旧环境缺失的变量可单独从进程环境传入。以下命令用单独的项目名隔离数据卷，启动前确保本机端口空闲。已有数据库上升级前应先备份，单实例启动也会执行 V3、V4 迁移。

```sh
docker compose -p gateway-cluster -f docker-compose.yml -f compose.cluster.yml --profile observability build gateway mock-upstream edge
docker compose -p gateway-cluster -f docker-compose.yml -f compose.cluster.yml --profile observability up --no-build -d
docker compose -p gateway-cluster -f docker-compose.yml -f compose.cluster.yml --profile observability ps
```

[集群管理台](http://127.0.0.1:18084/) 使用 Nginx 同源转发给两个网关。[Prometheus](http://127.0.0.1:19090/targets) 分别展示两个节点，[Grafana](http://127.0.0.1:13000/) 提供本机只读看板。空库需要预置用户并配置渠道、模型价格和额度。想直接用本地模拟数据体验，可按 [验收说明](docs/milestones/S2-verification.md) 启动一次性演示。

```sh
docker compose -p gateway-cluster -f docker-compose.yml -f compose.cluster.yml --profile observability down
```

## CI 与学习材料

GitHub Actions 配置执行 Java 21 的 `mvn verify`，随后构建 Compose 并执行冒烟检查。按任务要求未推送远程仓库，所以没有远程 CI 绿色结论。

- [M0 讲解与验收记录](docs/milestones/M0.md)
- [M1 讲解与验收记录](docs/milestones/M1.md)
- [M2 讲解与验收记录](docs/milestones/M2.md)
- [M3 讲解与验收记录](docs/milestones/M3.md)
- [M4 讲解与验收记录](docs/milestones/M4.md)
- [M5 讲解与验收记录](docs/milestones/M5.md)
- [M6 讲解与验收记录](docs/milestones/M6.md)
- [M7 讲解与验收记录](docs/milestones/M7.md)
- [M8 讲解与验收记录](docs/milestones/M8.md)
- [S2 双实例与并发隔离](docs/milestones/S2-cluster.md)
- [S2 批量任务、历史与导出](docs/milestones/S2-batch.md)
- [S2 监控与问题定位](docs/milestones/S2-observability.md)
- [S2 本地验收](docs/milestones/S2-verification.md)
- [S3 部门热点额度子账户拆分与再平衡](docs/milestones/S3-hot-account.md)
- [第一阶段安全自查记录](docs/security-review.md)
- [设计决策](docs/decisions.md)
- [58 道自行作答的学习问题](docs/STUDY_GUIDE_AND_INTERVIEW_QA.md)

每次运行的吞吐、延迟、流式并发和对账结论与测试环境一同记录。
