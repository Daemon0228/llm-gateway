# 批量任务与双实例验收

本机验证日期为 2026-12-12 至 2026-12-13。服务端代码见 `e358966`，管理台代码见 `11cd1c1`。使用本地模拟模型与临时数据，未调用付费模型。

## 全量回归

`mvn -B -ntp verify` 用时 11 分 47 秒，123 项通过，失败、异常和跳过均为 0。包含 mock 模块 4 项、网关单元测试 31 项和网关容器集成测试 88 项。以下按测试类汇总容器测试。

| 集成测试类 | 通过数 |
| --- | ---: |
| AdminConsoleIT | 5 |
| AdminM3IT | 4 |
| AuthenticationIT | 7 |
| BatchAndFaultIT | 16 |
| ChargeIT | 11 |
| ClusterJobsIT | 1 |
| GatewayInfrastructureIT | 7 |
| HotDepartmentQuotaIT | 4 |
| RequestLogWriterIT | 3 |
| ObservabilityIT | 1 |
| QuotaAdjustmentIT | 3 |
| RateLimiterIT | 4 |
| ReconcileIT | 5 |
| RelayIT | 17 |

前端 5 项测试全部通过，批量功能开启时的 Vue 类型检查和 Vite 构建通过。

## 浏览器与数据库核对

| 场景 | 结果 |
| --- | --- |
| 双实例部署 | Prometheus 同时抓取两个健康节点，Grafana 加载看板。MySQL 已执行 V4，批次历史索引列顺序符合预期 |
| 批次进度 | 主动中断首次增量查询后，页面自动恢复。3 条请求分别实扣 5 微元，合计 15 微元，三级账户共 9 条结算流水，冻结和未决账单均为 0 |
| 历史与导出 | 从历史重新打开批次，按请求 ID 查到 6 条预扣与结算流水。筛选至空结果后仍可导出完整 3 行 CSV，逐条请求 ID 和金额与 JSON 一致 |
| 提交回执丢失 | 网关创建批次后，浏览器丢弃回执。手动重试沿用同一幂等键，返回同一批次 ID。随后中断首次详情查询，页面自动恢复，期间没有第三次提交 |
| 未扣款失败项 | 第二个 Key 只有 1 微元额度，预扣失败。生成草稿后数据库仍为 2 个批次、3 笔账单 |
| 单实例管理台 | 批量功能关闭时构建成功。Harness 的 2 次请求共结算 79 微元，备用渠道调用 5 次，额度耗尽返回 402，禁用 Key 返回 401，对账差异为 0 |

[桌面结果页](assets/s2-batch-results.png) · [390 像素宽度的结果页](assets/s2-batch-mobile.png) · [首次查询断线](assets/s2-batch-reconnecting.png) · [额度不足与重试草稿入口](assets/s2-batch-failure.png)

## 复现

在仓库根目录使用 JDK 21、Maven 3.9、Linux 容器模式的 Docker Desktop、Node.js 24、Python 3.10 或更高版本及 Edge。先按 [README_ZH](../../README_ZH.md#本地验证) 准备三个临时环境变量。Maven 会生成演示所需的网关与 mock JAR。

```powershell
mvn -B -ntp verify
npm --prefix web ci
npm --prefix web test
$env:VITE_BATCH_ENABLED = 'true'
npm --prefix web run build
python -m pip install playwright==1.55.0
python -u deploy/verify-cluster.py
```

[集群脚本](../../deploy/verify-cluster.py) 创建随机名称的 Compose 项目，端口仅监听本机。它会构建镜像，启动两个网关、Nginx、MySQL、Redis、RabbitMQ、模拟上游、Prometheus 和 Grafana。演示中单独限制 JVM 堆、RabbitMQ 调度器和 MySQL 缓冲池，默认部署配置不受影响。截图保存在脚本打印的 `work/m8-load-*` 目录。默认结束时会清理本次演示的容器和数据卷。

最后一轮用已构建的新镜像运行 `python -u deploy/verify-cluster.py --skip-build --low-memory`。低内存模式先核对两个监控目标和看板，暂停 Prometheus 和 Grafana 后再启动浏览器。两台网关仍同时运行。只有镜像与当前代码一致时才使用 `--skip-build`。本次数据库核对通过后，自动清理中断，已按临时项目名清理并确认容器、数据卷和网络均无残留。

如需在本机交互体验，先从进程环境设置临时登录密码 `S2_DEMO_PASSWORD`，再运行 `python -u deploy/verify-cluster.py --keep`。成功后使用程序输出的 EDGE 地址和员工账号 `m7-staff` 登录。只清理这次演示时，在 Docker Desktop 中按本次输出的 `llm-gateway-cluster-*` 项目名定位。

单实例管理台回归按 [M7](M7.md#复现) 使用本地 Harness 副本。运行前设 `$env:VITE_BATCH_ENABLED = 'false'` 并重新执行 `npm --prefix web run build`。

## 验收范围

- [批量与故障测试](../fault-injection.md) 在真实数据库和消息队列上验证消息重投、取消、租约失效、补偿和计费。异常退出后长时间未决的预扣按 M2 规则释放。
- [前端单元测试](../../web/test/batchResults.test.mjs) 覆盖大额微元、CSV 引号换行及公式前缀处理、失败草稿匹配与轻量轮询合并。导出仅包含网关结果字段，模型回复有可能复述用户输入。
- 浏览器在本机模拟一次增量查询连接中断。数据库核对使用实际的批次 ID 和请求 ID，避免只凭页面提示判断结算是否正确。
- 这些验证覆盖本地功能与数据一致性。历史 k6 分数对应当时的部署和数据，不能用于推断这一版集群的吞吐量。
