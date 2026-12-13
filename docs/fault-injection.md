# 网关故障注入记录

2026-12-12 在本机 Docker Desktop 上运行 [BatchAndFaultIT](../gateway/src/test/java/dev/daemon/gateway/batch/BatchAndFaultIT.java)。测试使用 MySQL 8、Redis 7、RabbitMQ 3.13、Toxiproxy 2.12 及独立 mock。准备 README 中的三项测试环境变量后运行。

```sh
mvn -B -ntp -pl gateway,mock-upstream -am package -DskipTests
mvn -B -ntp -pl gateway test-compile failsafe:integration-test failsafe:verify -Dit.test=BatchAndFaultIT
```

| 场景与测试方法 | 设计预期 | 实测 |
| --- | --- | --- |
| 上游延迟 10 秒 · `tenSecondDelayTripsOnlyPrimaryAndRetriesBackup` | 超时切换，故障渠道熔断 | 测试把响应起始超时调到 1.5 秒，最少样本调到 2。3 次调用均由备用渠道成功返回，重试总数 2。主渠道 OPEN，备用 CLOSED |
| SSE 截断 · `interruptedStreamSettlesOnlyReceivedOutputAndNeverSwitches` | 已写出的流不重试，按收到的内容计费 | 下行限定 1300 字节，客户端收到部分 delta，无 DONE。已送出的 HTTP 头为 200，日志为 502，重试 0，账单按估算的输入与已收输出结算 |
| Redis 断开 · `unavailableRedisFallsBackToMysqlAndAdmitsFundedCalls` | 回源鉴权，限流告警放行 | 新 Key 回源成功，出现缓存与限流告警，返回 200，账单已结算 |
| MySQL 断开 · `unavailableMysqlRejectsBeforeUpstreamEvenWithWarmCredentials` | 拒绝调用，不能先消费后记账 | 预热后重置数据库连接，返回 503。上游客户端没有新增调用，只有预热时的账单 |
| RabbitMQ 断开 · `offlineBrokerKeepsOutboxAndRecoversAfterReconnect` | 提交仍然可用，恢复后补发 | 发布超时保留 1 条待发事件。重连后待发数归零，子项完成 |
| 网关进程终止 · `killedGatewayLeavesPendingUntilExistingRefundSweep` | 设计 4.9 期望按预扣额结算 | **与 4.9 不同**。延迟上游回包，确认子进程已预扣后强制终止该 JVM。测试将账单时间前移 11 分钟模拟超时，两次扫描只退还一次，最终实扣 0，四项对账无差异 |

当前实现沿用 M2 已验收的全额退款策略。缺少可验证的最终用量时，由平台承担可能已发生的上游费用。未把退款写成按预扣额收费，也没有变更生产计费政策。

本轮测试类共 16 项通过，包含取消待重试请求后释放冻结并核对批次金额。首轮普通批量成功用例错误地按默认 5 个输出 Token 计算，报错 `expected: <2> but was: <0>`。流式故障夹具实际配置 25 个输出 Token，按每 Token 1 微元，3 个输入加 25 个输出为 28 微元。修正夹具对应的断言后复测通过。
