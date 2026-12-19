# 学习问题清单（自行作答）

每做完一个模块，先不看代码，把对应的题口头讲一遍。讲不出来的题，说明这个模块还没吃透。

**计费 / MySQL**
1. 预扣为什么用条件 UPDATE，不用 `SELECT ... FOR UPDATE`？两种做法各自的加锁范围和持锁时间有什么区别？
2. `UPDATE ... WHERE quota >= x` 在 InnoDB 里加的是什么锁？`id` 是主键时，会不会锁住间隙？
3. 预扣和写账单在同一个事务里。账单 INSERT 失败时会怎样？如果事务隔离级别是 RC 而不是 RR，结果会不会不同？
4. 结算为什么是幂等的？同一个 request_id 被结算两次会怎样？
5. 进程在预扣之后、结算之前崩溃了，钱去了哪里？补偿任务多久跑一次，按什么规则退款？
6. 乐观锁和条件 UPDATE 的区别是什么？乐观锁在什么场景下必须用？冲突率很高时怎么办？
7. 金额为什么不用 DECIMAL 或 float？
8. 日志表到了一亿行，"查某用户最近 7 天的日志"怎么保证快？深分页（OFFSET 很大）为什么慢？游标分页怎么解决？
9. `idx_user_time (user_id, created_at, id)` 这个索引，`WHERE created_at > ?` 能不能用上？为什么？（最左前缀）
10. 给一亿行的表加一列、加一个索引，怎么做才不锁表？（Online DDL、gh-ost 或 pt-osc）

**限流 / Redis**
11. 滑动窗口、固定窗口、令牌桶、漏桶有什么区别？你为什么选滑动窗口？
12. Lua 脚本为什么能保证原子性？脚本执行时间很长会有什么问题？
13. ZSET 做滑动窗口的内存开销是多少？一个令牌 RPM 是 10 万时还能用吗？要换成什么方案？
14. TPM 在请求时还不知道实际 Token 数，你是怎么处理的？会造成哪种偏差？
15. Redis 挂了以后，限流和鉴权缓存分别怎么处理？为什么限流选择放行（fail-open）？
16. 鉴权缓存在令牌被禁用后多久失效？想做到立即失效怎么办？缓存穿透（用不存在的 Key 刷接口）怎么防？

**路由 / 熔断 / 流式**
17. 加权随机怎么实现？权重是 [5, 3, 2] 时，怎么验证分布是对的？
18. 熔断器的三种状态是怎么转换的？阈值、窗口大小、冷却时间怎么定？多实例部署时状态怎么共享？
19. 哪些错误重试、哪些不重试？流式响应为什么开始写之后就不能重试？
20. SSE 和 WebSocket 有什么区别？为什么 OpenAI 用 SSE？nginx 不关缓冲会出现什么现象？
21. 客户端中途断开时，你怎么发现？上游连接会不会泄漏？这次请求怎么计费？
22. HttpClient 的连接和超时怎么设？上游很慢时，网关的线程、数据库连接池（HikariCP）会不会被占满？超时分哪几种，分别怎么设？

**Java / 工程**
23. 为什么用虚拟线程而不是 WebFlux？虚拟线程的原理是什么？什么情况下会被"钉住"？
24. 虚拟线程很便宜，那 HikariCP 连接池还要不要限制大小？一万个虚拟线程同时抢 20 个数据库连接会怎样？
25. 日志用阻塞队列异步写，进程被 kill 时会丢多少条？优雅停机能保证什么、保证不了什么？账单为什么不能这么写？
26. 压测时网关自身增加的延迟主要花在哪里？你是怎么定位的？
27. 要扩到 10 个实例，哪些状态需要外置？当前实现中，熔断器、渠道缓存、鉴权缓存和限流分别放在哪里？
28. 和 new-api 比，你的实现缺了什么？new-api 用 Go 写，Go 的 goroutine 和 Java 虚拟线程有什么异同？

**设计开放题**
29. 渠道价格不同，怎么做"在满足延迟要求的前提下选最便宜的渠道"？
30. 怎么支持 Prompt Cache 的计费？缓存命中的输入 Token 怎么从 usage 里拿到，怎么按另一个价格计费？

**Java 八股（简历写了 Java，这组一定会被问，要和项目一起准备）**
31. `@Transactional` 在哪些情况下会失效？（同类内部调用、非 public 方法、异常被吞掉、受检异常默认不回滚）你的预扣和结算各在哪个事务里？
32. Spring 事务的传播行为有哪些？补偿任务里逐条处理时，一条失败要不要影响其他条？用哪种传播行为？
33. Spring Bean 的生命周期是什么？三级缓存解决什么问题？
34. JVM 内存区域怎么划分？G1 和 ZGC 有什么区别？压测时怎么看 GC 有没有影响 P99？
35. `ConcurrentHashMap` 在 JDK 8 之后怎么实现？熔断器的状态如果放在 Map 里，怎么保证并发更新正确？
36. 线程池的核心参数和拒绝策略有哪些？用了虚拟线程以后，哪些地方还需要线程池？
37. `synchronized` 和 `ReentrantLock` 有什么区别？AQS 的原理是什么？
38. MyBatis 里 `#{}` 和 `${}` 有什么区别？批量插入怎么写最快？一级缓存和二级缓存会不会让你读到旧的额度？

**额度流水与对账**
39. 有了余额字段，为什么还要流水表？只有流水、没有余额字段行不行？
40. 余额和流水在同一个事务里写。流水写失败了会怎样？如果它们不在同一个库里呢？
41. 唯一键 `(request_id, type, account_id)` 解决什么问题？已经有账单状态判断了，为什么还要它？
42. 对账发现余额比流水少了 10 元，你怎么排查？对账为什么只报告、不自动修？
43. 流水有一亿条时，对账任务怎么跑才不拖慢线上？
44. 三级账户按什么顺序加锁？两个请求以不同顺序锁同一批账户会怎样？预扣先锁账户再插账单，结算先改账单再锁账户，会不会死锁？怎么验证？
45. RR 隔离级别下，事务里先 SELECT 读出 version，再按 version UPDATE，失败后在同一个事务里重读重试，会发生什么？（快照读和当前读的区别，第 10 节的第一个问题就是这个）

**消息队列与 Batch**
46. Outbox 解决什么问题？不用 Outbox 时，先提交数据库再发消息、先发消息再提交数据库，各会出什么问题？
47. 为什么说这是"至少一次"而不是"恰好一次"？消费端怎么做到幂等？
48. RabbitMQ 的 publisher confirm 和消费者 ack 分别保证什么，不保证什么？
49. Worker 处理到一半崩溃，消息会怎样？租约过期后被另一个 Worker 接手，原来的 Worker 又恢复了，它的结果会不会覆盖新结果？
50. 延迟重试怎么用 TTL 和死信交换机实现？为什么要分几档重试队列，而不是在一个队列里给每条消息设不同的 TTL？（提示：队列只检查队头消息是否过期）
51. 取消和执行完成同时发生，最终状态由什么决定？
52. RabbitMQ 和 Kafka、RocketMQ 有什么区别？这个场景为什么选 RabbitMQ？
53. `FOR UPDATE SKIP LOCKED` 是什么？多个发布器实例同时跑，为什么不会重复领取？

**可观测性与故障**
54. 指标的标签里为什么不能放 user_id？
55. P99 比 P50 高很多，你会从哪些方向查？
56. MySQL 挂了，网关为什么选择拒绝请求，而不是先放行、事后补记账？
57. 一个渠道变慢，怎么证明它没有拖垮其他渠道？舱壁为什么用信号量而不是线程池？
58. 两个实例各自维护熔断状态，会有什么问题？什么时候值得把它放到 Redis？

**批次历史与账务**
59. 同一毫秒创建了多个批次，如何避免翻页重复或漏项？换一个用户提交的游标会怎样？
60. 成功数没变时可以跳过哪些字段？取消待重试项会改变哪些金额？
61. 如何区分未记账、已退款与零元结算？金额在 Java 和浏览器之间传递时可能在哪里丢失精度？
62. 什么情况下可以把失败项填入新草稿？如果上游已经成功但响应丢失，重试有哪些风险？

**全链路追踪、异构协议、自适应路由与供应商对账**
63. 为什么 `upstream_attempts` 不能复用 `RequestLogWriter` 异步队列，而且要在发起上游 HTTP 之前先同步 `INSERT DISPATCHING`？
64. 为什么共享 Redis 下的 Key 禁用仍然存在跨实例旧读回写竞态？单调 `auth_version` + Redis Lua 围栏如何同时解决禁用、重启用和乱序淘汰？
65. 正常滚动停机（Graceful Shutdown）、进程强杀（`kill -9`）与 SSE 中途断流三者在“不丢单/不重试/账务恢复”上的边界分别是什么？
66. 入站 Anthropic `/v1/messages` 转 OpenAI 兼容上游时，`user` 消息里的 `tool_result` 块与流式多工具调用 SSE 状态机有哪些结构差异？Prompt Cache token 在两种协议下如何换算而不影响网关计费？
67. EWMA 自适应路由如果不做空闲时间衰减或最小保底探针，慢渠道恢复后会发生什么？保留保底探针为什么会让平均延迟大降但 P99 仍可能采到慢节点？
68. 同一笔用户请求 `R001` 经渠道 A 超时重试渠道 B 成功后，为什么用户账单（`billing_records`）和上游调用记录（`upstream_attempts`）必须解耦？供应商账单导入后如何量化平台净毛利损失？

## 自测后定位源码

| 题号 | 代码入口与实验 |
| --- | --- |
| 1–7、39–45 | [ChargeService.reserve / settle / release](../gateway/src/main/java/dev/daemon/gateway/billing/ChargeService.java) · [ChargeIT](../gateway/src/test/java/dev/daemon/gateway/ChargeIT.java) · [ReconcileIT](../gateway/src/test/java/dev/daemon/gateway/ReconcileIT.java) |
| 8–10、59 | [批次游标](../gateway/src/main/java/dev/daemon/gateway/batch/BatchMapper.java) · [历史索引](../gateway/src/main/resources/db/migration/V4__batch_history_index.sql) |
| 11–16 | [RateLimiter](../gateway/src/main/java/dev/daemon/gateway/ratelimit/RateLimiter.java) · [TokenCache](../gateway/src/main/java/dev/daemon/gateway/auth/TokenCache.java) |
| 17–22、57–58 | [ChannelSelector](../gateway/src/main/java/dev/daemon/gateway/relay/ChannelSelector.java) · [CircuitBreaker](../gateway/src/main/java/dev/daemon/gateway/relay/CircuitBreaker.java) · [RelayService](../gateway/src/main/java/dev/daemon/gateway/relay/RelayService.java) |
| 23–38 | [架构决策](decisions.md) · [日志批写](../gateway/src/main/java/dev/daemon/gateway/log/RequestLogWriter.java) · [压测](milestones/M8.md) |
| 46–49、53 | [OutboxMapper.ready](../gateway/src/main/java/dev/daemon/gateway/batch/OutboxMapper.java) · [OutboxPublisher.publish / recover](../gateway/src/main/java/dev/daemon/gateway/batch/OutboxPublisher.java) · [BatchWorker.claim / succeed](../gateway/src/main/java/dev/daemon/gateway/batch/BatchWorker.java) |
| 50–52 | [BatchQueues.topology / receive](../gateway/src/main/java/dev/daemon/gateway/batch/BatchQueues.java) · [BatchAndFaultIT](../gateway/src/test/java/dev/daemon/gateway/batch/BatchAndFaultIT.java) |
| 54–56 | [GatewayMetrics.recordRequest](../gateway/src/main/java/dev/daemon/gateway/metrics/GatewayMetrics.java) · [故障注入](fault-injection.md) |
| 60–62 | [BatchController.progress](../gateway/src/main/java/dev/daemon/gateway/batch/BatchController.java) · [批次查询](../gateway/src/main/java/dev/daemon/gateway/batch/BatchMapper.java) · [结果与草稿](../web/src/batchResults.ts) |
| 63–65 | [UpstreamAttemptService](../gateway/src/main/java/dev/daemon/gateway/log/UpstreamAttemptService.java) · [TokenCache](../gateway/src/main/java/dev/daemon/gateway/auth/TokenCache.java) · [GatewayTracing](../gateway/src/main/java/dev/daemon/gateway/metrics/GatewayTracing.java) · [TracingAndAttemptsIT](../gateway/src/test/java/dev/daemon/gateway/TracingAndAttemptsIT.java) · [TokenCacheRaceIT](../gateway/src/test/java/dev/daemon/gateway/TokenCacheRaceIT.java) · [GracefulShutdownIT](../gateway/src/test/java/dev/daemon/gateway/GracefulShutdownIT.java) |
| 66 | [AnthropicProtocolAdapter](../gateway/src/main/java/dev/daemon/gateway/relay/AnthropicProtocolAdapter.java) · [AnthropicMessagesIT](../gateway/src/test/java/dev/daemon/gateway/AnthropicMessagesIT.java) |
| 67–68 | [ChannelHealth](../gateway/src/main/java/dev/daemon/gateway/relay/ChannelHealth.java) · [ChannelSelector](../gateway/src/main/java/dev/daemon/gateway/relay/ChannelSelector.java) · [EwmaRoutingTest](../gateway/src/test/java/dev/daemon/gateway/relay/EwmaRoutingTest.java) · [SupplierReconcileService](../gateway/src/main/java/dev/daemon/gateway/billing/SupplierReconcileService.java) · [SupplierReconcileIT](../gateway/src/test/java/dev/daemon/gateway/SupplierReconcileIT.java) |
