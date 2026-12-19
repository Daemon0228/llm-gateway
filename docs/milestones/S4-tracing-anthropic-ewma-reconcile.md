# S4 收官升级：全链路追踪、版本化鉴权缓存、Anthropic 入站、EWMA 路由与供应商对账

本阶段作为 `llm-gateway` 的收官功能升级，围绕 AI Gateway 特有的四大工程难点完成闭环，全部遵循 [ADR-26..28](../decisions.md)，并保留全部既有测试零破坏通过（全量 **138/138** Maven 测试 + **5/5** 前端单元测试通过）。

## 从哪里读代码

| 模块 | 入口文件 | 核心机制 |
| --- | --- | --- |
| **上游尝试两阶段同步记录** | [V5__attempts_tracing_and_token_version.sql](../../gateway/src/main/resources/db/migration/V5__attempts_tracing_and_token_version.sql) · [UpstreamAttemptService.java](../../gateway/src/main/java/dev/daemon/gateway/log/UpstreamAttemptService.java) · [RelayService.java](../../gateway/src/main/java/dev/daemon/gateway/relay/RelayService.java) | 发起上游 HTTP 前同步 `INSERT DISPATCHING`，返回/超时/断流后由独立 `completionExecutor` 同步 `UPDATE` 回填状态与 `upstream_request_id`；进程强杀仍保留外呼痕迹。管理台通过 `/api/logs/{requestId}/attempts` 按用户归属隔离查询。 |
| **Micrometer Tracing + OTel + Tempo** | [GatewayTracing.java](../../gateway/src/main/java/dev/daemon/gateway/metrics/GatewayTracing.java) · [tempo.yml](../../deploy/tempo.yml) · [Records.vue](../../web/src/Records.vue) | 埋点 `gateway.auth`、`gateway.ratelimit`、`gateway.quota.reserve (shard.path)`、`gateway.upstream.attempt`（注入 W3C `traceparent`）、`gateway.quota.settle/release`；响应头返回 `X-Trace-Id`，管理台直接跳转 Grafana Tempo Explore。 |
| **跨实例版本化鉴权缓存** | [TokenCache.java](../../gateway/src/main/java/dev/daemon/gateway/auth/TokenCache.java) · [TokenAdminMapper.java](../../gateway/src/main/java/dev/daemon/gateway/mapper/TokenAdminMapper.java) · [TokenCacheRaceIT.java](../../gateway/src/test/java/dev/daemon/gateway/TokenCacheRaceIT.java) | `tokens.auth_version` 单调递增 + Redis Lua 伴随版本围栏 `auth:v2:ver:<hash>`，原子拦截“实例 A 读库旧有效态 → 实例 B 禁用删缓存 → 实例 A 旧读回写”的跨实例竞态，并支持禁用→重启用与乱序 evict 防倒退。 |
| **入站 Anthropic `/v1/messages`** | [AnthropicMessagesController.java](../../gateway/src/main/java/dev/daemon/gateway/relay/AnthropicMessagesController.java) · [AnthropicProtocolAdapter.java](../../gateway/src/main/java/dev/daemon/gateway/relay/AnthropicProtocolAdapter.java) · [AnthropicMessagesIT.java](../../gateway/src/test/java/dev/daemon/gateway/AnthropicMessagesIT.java) | 兼容 `x-api-key` 与 Anthropic 错误信封，实现 `system`/多轮 `tool_use`/`tool_result`/Prompt Cache 映射与确定性 SSE 多事件状态机（`message_start → content_block_* → message_delta → message_stop`），完整复用既有三级分片计费与多渠道容错。 |
| **EWMA 自适应路由与防饿死恢复** | [ChannelHealth.java](../../gateway/src/main/java/dev/daemon/gateway/relay/ChannelHealth.java) · [ChannelSelector.java](../../gateway/src/main/java/dev/daemon/gateway/relay/ChannelSelector.java) · [EwmaRoutingTest.java](../../gateway/src/test/java/dev/daemon/gateway/relay/EwmaRoutingTest.java) | 同优先级档位内按 EWMA 延迟与错误率动态调权，结合空闲指数衰减（半衰期 15s）与 5% 保底探针防止慢渠道恢复后饿死；`/api/admin/channels` 与 [Channels.vue](../../web/src/Channels.vue) 实时展示每渠道 EWMA 指标。 |
| **供应商成本与争议账单对账** | [V6__supplier_reconciliation.sql](../../gateway/src/main/resources/db/migration/V6__supplier_reconciliation.sql) · [SupplierReconcileService.java](../../gateway/src/main/java/dev/daemon/gateway/billing/SupplierReconcileService.java) · [SupplierReconcileIT.java](../../gateway/src/test/java/dev/daemon/gateway/SupplierReconcileIT.java) | 导入渠道日对账 CSV 核对 `upstream_attempts`，自动识别 `UPSTREAM_BILLED_ON_UNKNOWN`、`COST_MISMATCH`、`MISSING_LOCAL_ATTEMPT`、`UNBILLED_LOCAL_SUCCESS`，计算当日用户实收与上游真实成本净毛利，并支持管理员审计核销。 |

## EWMA 亚健康降级与恢复对照实测

[EwmaRoutingTest.java](../../gateway/src/test/java/dev/daemon/gateway/relay/EwmaRoutingTest.java) 在同优先级双渠道（静态权重 1:1）上执行三阶段受控仿真（固定随机种子 `20261219`）：
1. 预热期（100 笔）：双渠道均 200 ms；
2. 亚健康退化期（400 笔）：渠道 1 退化至 1,200 ms（仍返回 HTTP 200，不触发熔断），渠道 2 维持 200 ms；
3. 恢复期（400 笔）：渠道 1 恢复至 200 ms，观察后半段 200 笔流量回流。

| 策略（同优先级 1:1，退化期 1200ms vs 200ms） | 退化期平均延迟 | 退化期 P99 | 退化期慢渠道分流占比 | 恢复期尾段慢渠道回流占比 |
| --- | ---: | ---: | ---: | ---: |
| `strategy=static`（静态加权） | 697.5 ms | 1,200 ms | 49.8% | ~50% |
| `strategy=ewma`（EWMA + 15s 衰减 + 5% 保底探针） | **342.5 ms（−50.9%）** | 1,200 ms | **14.2%** | **53.5%** |

**如实记录的权衡**：因为为防止慢渠道恢复后“饿死”而保留了最低 5% 的保底探针流量（加上衰减回探，退化期实际分流 14.2%），**单请求口径下的 P99（尾部 1%）仍然会落到慢渠道的 1,200 ms**。若线上追求 P99 也彻底避开慢节点，需要将在线探针改为带外异步健康探测（代价是额外上游探测费用与探测延迟）。

## 日常真实流量接入指南（Claude Code / Anthropic SDK）

开启本地 Compose 栈并在管理台为自己的账号配置好**低额度上限 Key**（例如单 Key 限额 5 元）与 OpenAI 兼容上游渠道后，即可直接把 Claude Code 或 Anthropic SDK 指向网关跑真实日常流量：

```bash
export ANTHROPIC_BASE_URL=http://127.0.0.1:18080
export ANTHROPIC_API_KEY=sk-<your-gateway-key>
# 若同时启动 --profile observability 并启用 OTLP 导出：
# MANAGEMENT_OTLP_TRACING_ENDPOINT=http://tempo:4318/v1/traces
```

每笔真实调用都会在 `upstream_attempts` 留下完整上游请求 ID 与耗时，在 Grafana（`http://127.0.0.1:13000`）同时可查 Prometheus 指标与 Tempo 链路瀑布图，日终可导出真实供应商账单 CSV 调 `/api/admin/reconcile/supplier/import` 进行核对。

## 真实流量端到端与可视化实测

在本地全栈容器（Gateway + Vue 管理台 + Prometheus + Tempo + Grafana）接入真实 OpenAI 兼容上游后，完成 9 笔真实请求验证（含 OpenAI 非流式/流式多轮对话、Anthropic `/v1/messages` 非流式/流式与多轮 `tool_use → tool_result` 闭环），全部返回 HTTP 200，三级 8 分片账户余额与流水零差额，并完成真实日账单 CSV 导入（自动识别 `COST_MISMATCH`、`MISSING_LOCAL_ATTEMPT`、`UNBILLED_LOCAL_SUCCESS` 3 类差异并审计核销归零）。

<p>
  <img src="assets/s4-console-logs-attempts.png" alt="Vue 3 管理台调用日志、内联上游尝试明细与一键跳转 Trace" width="49%" />
  <img src="assets/s4-tempo-trace-waterfall.png" alt="Grafana Tempo 真实请求全链路瀑布图（auth、ratelimit、reserve、attempt、settle）" width="49%" />
</p>
