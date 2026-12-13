# 批量任务

一批请求可以分散到两个网关实例上执行。前端完成提交后无需保持连接。批次归提交用户所有，查询和取消也要使用该用户的有效网关 Key。后台领取时会再次核对原 Key 所属用户、启用状态、有效期和模型权限。

## 操作

按 [README](../../README.md) 启动集群。在管理台的 API Keys 创建凭据，妥善保存后选择「用此 Key 新建批次」。选模型，每行输入一个问题，空行自动跳过。提交后记录批次 ID。结果页支持刷新、取消等待项、按状态筛选、导出 JSON 或 CSV 和逐条查看流水。离开页面后要重新输入网关 Key。以下 Bash 示例使用演示环境已定价的 `mock-load` 模型。先把本人的网关 Key 放入 `GATEWAY_KEY`，在其他环境使用时替换模型名。

```sh
base=http://127.0.0.1:18084
# 同一业务批次发生网络错误时保留这个键。下一批再生成新键。
idem=$(python -c "import uuid; print(uuid.uuid4().hex)")
curl -fsS "$base/v1/batches" -H "Authorization: Bearer $GATEWAY_KEY" \
  -H "Idempotency-Key: $idem" -H 'Content-Type: application/json' \
  -d '{"requests":[{"model":"mock-load","messages":[{"role":"user","content":"hello"}]}]}'
# 把返回的 id 写入 JOB_ID 后查询，若要取消再执行最后一行。
curl -fsS "$base/v1/batches/$JOB_ID" -H "Authorization: Bearer $GATEWAY_KEY"
curl -fsS "$base/v1/batches?limit=20" -H "Authorization: Bearer $GATEWAY_KEY"
curl -fsS -X POST "$base/v1/batches/$JOB_ID/cancel" -H "Authorization: Bearer $GATEWAY_KEY"
```

在控制台的「查询批次」中可以按当前 Key 所属账号查看历史并打开详情。历史接口仅返回摘要，按创建时间和批次 ID 倒序排列；把 `nextCursor` 作为下次请求的 `before` 参数继续读取，`null` 表示已经到末页。

首次查询详情后，可在轮询时附带 `knownSucceeded`（上一次收到的 `succeeded`）。如果成功数未变化，网关仍返回最新状态、重试次数和错误，但各项 `result` 均为 `null`，客户端应保留之前收到的结果。成功数变化或省略该参数时，接口返回完整结果。

## 提交或查询时断线

| 当时的页面 | 网关和管理台如何处理 | 建议操作 |
| --- | --- | --- |
| 未收到提交回执 | 服务器可能已接收请求。管理台等待 30 秒后超时，或收到连接错误后提示。页面不会自动发送第二次提交 | 保持 Key、模型和问题不变，点击「重试提交」复用同一幂等键。编辑内容、切换页面或刷新后请先查历史 |
| 已显示「批次已提交」和批次 ID | 服务器已确认创建。第一次读取进度遇到临时错误时，页面保留批次 ID，自动重试查询 | 等待自动恢复，或点击「立即查询」 |
| 已显示部分结果 | 页面保留已收到的回复，恢复后继续按请求 ID 合并进度 | 等待完成后再导出最终结果 |

自动重试只发送进度查询。遇到临时断线、超时、限流或网关错误时，首次重试等待 3 秒，之后逐步延长到 30 秒。鉴权失败或批次不存在时停止自动请求。提交标识仅保存在当前页面内存中。

## 核对账单和失败项

批次和各子项的 `costMicro`、`frozenMicro` 均以十进制字符串传输，100 万微元等于 1 元。总额按同一个数据库快照累加。筛选只改变可见行，页面合计及两种导出都覆盖整个批次。JSON 保留结构化回复，CSV 提供可读文本、请求 ID、错误码、尝试次数和金额，按 UTF-8 带 BOM 写入。CSV 对可能被表格软件解释成公式的文本加单引号。超长数字列导入时请指定文本格式。

| 子项 billingStatus | 含义 | 金额字段 |
| --- | --- | --- |
| NONE | 尚无账单，如预扣前额度不足 | 两项为空 |
| RESERVED | 已占用额度，等待结算或退款 | frozenMicro |
| SETTLED | 已结算，包括零元结算 | costMicro |
| RELEASED | 已退还冻结额度 | 两项为空 |

客户端按请求 ID 合并轻量轮询结果，金额和状态总是取最新值。问题仅在当前批次页面内存中用于匹配序号和生成草稿，服务端仍会在数据库保存请求。导出不增加原问题列，但回复本身可能包含敏感信息。切换 Key 或离开页面会清除本地匹配信息。

所有子项停止运行后，页面只把 `FAILED` 且状态为 `NONE` 或 `RELEASED` 的问题填入新草稿。用户自行核对并点击提交后，网关才会创建另一个批次，按新请求计费。已成功、已取消或账务未决的项目不会被带入。

## 从哪里读

代码根目录为 [batch](../../gateway/src/main/java/dev/daemon/gateway/batch)。[表结构](../../gateway/src/main/resources/db/migration/V3__batch_outbox.sql) 与 [ADR-23](../decisions.md#adr-23-批量请求的事务租约和重试边界) 配合阅读。

1. `BatchController.submit` 在一个事务里保存全部非流式请求和对应的 outbox 事件。先校验格式和模型权限，再以用户和幂等键去重。同键换正文不会产生新作业。业务方不要复用键。每批最多 100 项，JSON 总量最多 1 MiB。问题和结果会保存在 MySQL，队列只传子项编号和代次。
2. `OutboxPublisher.publish` 用 SKIP LOCKED 批量领取，先提交短事务再等 RabbitMQ 确认。未确认或被退回会延迟重发。发布后若进程退出，领取的事件过 30 秒可重新发送。已发送事件七天后分批清理。积压和死信读数见 Grafana。
3. `BatchQueues.topology` 绑定主队列、三档重试队列和死信队列。`receive` 在数据库提交后确认消息。工作进程中断时，即使消息提前重投并被跳过，`recover` 仍会扫描过期租约补发事件。旧消息不能跳过本轮等待，旧持有人也不能覆盖新结果。
4. `BatchWorker.process` 每次尝试独立经过限流。第一轮保存价格快照并预扣，后续重用未结算的账单。上游 HTTP 请求不占用数据库事务。结算、结果、成功计数和作业状态在同一事务写回。终态失败或取消待重试项会释放冻结。超时、429 和服务错误进入 1、10、60 秒延迟队列，重试耗尽进入死信队列。一个子项可能多次调用上游，网关只结算一次。
5. `BatchController.cancel` 与写回都先锁作业。取消只清理等待项，仍在执行的项继续结算，作业保持 CANCELLED。完成后再取消不会改写终态。失败项状态看批次详情，成功项的异步调用日志可能略晚出现。

## 验收边界

[BatchAndFaultIT](../../gateway/src/test/java/dev/daemon/gateway/batch/BatchAndFaultIT.java) 走真实 MySQL、Redis、RabbitMQ 和独立 mock。包含数据库提交后断开未确认的消息连接、过期持有人、并发取消、跨用户隔离、重试期间调价、取消释放冻结、部分失败与死信。1 秒延迟实际经过 TTL 回流。耗尽测试直接推进代次，验证三档事件和最终死信，没有逐秒等待 10、60 秒。测试命令见 [故障注入](../fault-injection.md)。

结果按批次整批读取。部分外部服务可能已经执行但响应丢失，若上游本身不支持幂等，重试可能增加上游成本。当前不提供自动重放死信、请求正文脱敏存储或历史批次自动归档。
