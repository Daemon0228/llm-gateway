# 设计决策

依据设计文档 v0.4 修订原有 7 条 ADR。下文区分已落地的 M0、M1 与后续里程碑的设计约束；没有实测的性能和并发效果不作结论。

## ADR-01：用整数微元表示金额

保留整数表示，单位统一为人民币微元，1 元 = 1,000,000 微元。Java 使用 long，MySQL 使用 BIGINT。Flyway 已按定稿结构建表；计价计算与舍入测试在 M2 完成。

## ADR-02：条件更新预扣，两个短事务

替换原来的 version 重试方案。M2 将在一个短事务内按 account_id 升序预扣全部账户并写账单、流水，调用上游前提交；另开短事务结算。结算先通过账单 PENDING 状态的条件更新竞争处理权。管理员调整额度仍使用 version。原始实现的并发行为尚未在 M0 复现，不预先宣称会出现多少冲突。

实际花费超过预扣时，照实扣除，允许可用额度暂时为负；冻结额度不允许为负。否则把扣费截断到零会隐去真实花费，账和上游 usage 无法对应。业务实现与测试属于 M2。

## ADR-03：按 v0.4 的三级账户取代原无限额度标志

原 ADR 讨论的 unlimited_quota 不属于定稿表结构，不带入新工程。部门与个人预算是各自独立的上限；Key 的 account_id 为 NULL 时只省略 Key 一级限制，不绕过部门和个人预算。M0 仅建立定稿表，业务校验在 M2 落地。

## ADR-04：Redis Lua 同时判断 RPM 与 TPM

保留双维度原子检查的方向，M4 逐行复核原 Lua 后迁移。默认使用真实 Redis；Redis 不可用时限流放行并告警。M0 只验证 Redis 连接与读写，没有实现或声称验证限流。

## ADR-05：优先级内加权路由与三态熔断

保留该方案，M5 复核半开试探和并发状态转换。第一阶段先使用单实例内存熔断状态，避免为渠道状态额外引入同步协议与 Redis 依赖。多实例各自发现故障会增加探测次数，后续以实测决定是否共享；当前尚无权重或故障切换测试结果。

## ADR-06：结算以数据库幂等为准

原子标志只限制同一进程中的重复回调，不能代替账单状态条件更新和流水唯一键。M1 已通过独立 mock 的活跃流计数验证连接关闭；M2 增加结算和补偿任务，补偿与正常结算竞争同一个数据库状态。退款策略到 M2 按设计文档要求明确并记录，目前不提前实现。

## ADR-07：日志分阶段实现，游标包含时间和 ID

M1 已在转发结束的 finally 中同步调用 MyBatis 写日志，M7 实现 `(created_at, id)` 游标查询，M8 才改为有界队列异步批量写。账单、流水始终留在同步事务内。日志只使用定稿的 request_logs 表；旧 call_logs 表不进入运行工程。响应已经发出后的日志落库失败只记录 request_id 与错误类别，不能把第二份 JSON 拼进 SSE；计费凭据不依赖日志。M1 的 cost 为 0，不代表实际免费调用。

## ADR-08：原始提交保留基线，按里程碑迁移

首个提交 caea0f5 保存原始代码。M0 只启用新的 gateway、mock-upstream 模块，旧业务源码不参与编译，也不暴露旧的未鉴权管理接口。后续逐模块读取原实现，避免为了保留旧功能同时维持两套不兼容的表结构。没有把旧功能或旧测试数量计为新工程的完成量。

## ADR-09：Spring MVC 与虚拟线程

选择 Java 21 + MVC，沿用易读的阻塞式写法，由 Spring Boot 开启虚拟线程。M0 使用真实 HTTP 请求在测试专用路由中检查 Thread.isVirtual()，该路由不打包到生产应用。M1 使用 StreamingResponseBody，连接在异步任务内建立，以便尚未执行的任务不持有上游资源；虚拟线程不会取消数据库连接池的容量限制，HikariCP 设为最多 20 个连接。

## ADR-10：Flyway 作为唯一建表入口

V1 迁移直接提取自 v0.4 第 3 节的第一阶段 SQL，未修改字段、索引和约束。Flyway 自己维护的 schema_history 是框架元数据；不添加业务表。关闭 Spring SQL 初始化，不在 MySQL 镜像初始化目录放建表 SQL。MyBatis 使用 STATEMENT 本地缓存，避免后续同一会话读取旧的账户快照；数据库隔离级别本身仍需在 M2 验证。

依赖选择使用 Spring Boot 3.5.16、MyBatis starter 3.0.5。3.0 系列对 Boot 3.2–3.5 的兼容范围见 [MyBatis 官方文档](https://mybatis.org/spring-boot-starter/mybatis-spring-boot-autoconfigure/)。虚拟线程配置参见 [Spring Boot 官方文档](https://docs.spring.io/spring-boot/3.5/reference/features/spring-application.html)。

## ADR-11：M1 保留请求字段，分开保存与使用两类 Key

用 JsonNode 保留 tools、tool_choice 等扩展字段，仅对流式请求补上 include_usage。网关 Key 只参与 SHA-256 鉴权，渠道 Key 从数据库读取 AES-GCM 密文并在发送上游时解密，授权头重新构造。上游错误正文可能包含敏感信息，因此错误响应使用固定的 OpenAI 形式消息，不回显上游正文。

鉴权缓存只存账户标识、限制和过期时间，TTL 60 秒；每次命中仍检查过期时间。缓存损坏或不可用时查询 MySQL。禁用流程需要先修改数据库，再调用 TokenCache.evict；M1 没有管理接口，M7 必须接入这个失效步骤。直接修改数据库不等于完成缓存失效。

## ADR-12：一个响应体由一个取消对象管理

RelayCancellation 用原子引用接管上游 InputStream。下游写入失败、异步超时或请求结束都关闭同一个响应体，防止重复关闭与“取消之后连接才建立”的竞态。JDK 请求超时之外另设响应体截止任务；任务完成后取消计时器并从队列移除，避免残留定时任务。

流式响应发出后不重试、不拼入另一份错误 JSON。客户端断开时日志记 499；这是内部结果标记，不是向已断开客户端再发送 499。没有最终 usage 时用 jtokkit 估算，在现有 error_type 字段记 usage_estimated 或 client_abort_estimated，没有增加表字段。估算属于 M1 日志能力，计费在 M2 实现。

官方 SDK 只作为测试依赖，运行应用不依赖它；网关调上游仍使用 JDK HttpClient。SDK 使用方式见 [官方 Java SDK](https://github.com/openai/openai-java)，响应体关闭约定见 [JDK 21 文档](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpResponse.BodyHandlers.html)。
