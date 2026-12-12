# 双实例与并发隔离

[Compose 覆盖文件](../../compose.cluster.yml) 从同一镜像启动 gateway、gateway-peer。两者共享 MySQL、Redis 和 RabbitMQ。[Nginx](../../deploy/cluster.conf) 提供管理台和同源 API，关闭流式缓冲，并保留已发出 POST 的默认重试保护。两个实例都能独立处理批量任务。Prometheus 分别抓取两个节点，账单和队列读数来自共享存储，看板使用最大值，避免重复累加。

- [ChannelSelector.select](../../gateway/src/main/java/dev/daemon/gateway/relay/ChannelSelector.java) 使用每实例、每渠道独立的信号量。批量最多占一半。达到上限直接尝试其他渠道，全部不可用返回 503。容量不足不记为上游故障，取得的许可在 `RelayService.exchange` 的 finally 中释放。
- [ClusterJobs.once](../../gateway/src/main/java/dev/daemon/gateway/config/ClusterJobs.java) 用共享 Redis 上的 ShedLock 协调补偿、对账和过期 outbox 清理。Redis 不可用时跳过当次执行。锁至少保留 5 秒，最长 15 分钟，极慢任务仍需防范租约超时。事件领取使用数据库行锁，允许多节点并行。
- [TokenCache.evict](../../gateway/src/main/java/dev/daemon/gateway/auth/TokenCache.java) 主动删除共享条目并以 5 秒 TTL 限制失效延迟。新缓存使用 v2 前缀。熔断器、渠道与价格缓存各自留在实例内，变更后另一个节点的本地缓存最长可能滞后约 30 秒。

## 复测

```sh
mvn -B -ntp -pl gateway test failsafe:integration-test failsafe:verify \
  -Dtest=ChannelSelectorTest,CircuitBreakerTest -Dit.test=ClusterJobsIT,AuthenticationIT
```

12 月 12 日 7 项单元测试与 8 项容器集成测试通过。两个独立调度器同时竞争一个真实 Redis 锁，底层对账方法执行一次。渠道容量测试持有批量和实时许可，验证后备渠道可选、全部饱和时选路为空、释放后可再次选中主渠道。该锁测试在一个 JVM 内构造两个调度器，真实双 JVM 部署另由 [集群演示](../../deploy/verify-cluster.py) 验证。
