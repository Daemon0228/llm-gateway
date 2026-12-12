# 监控与问题定位

从 [GatewayMetrics](../../gateway/src/main/java/dev/daemon/gateway/metrics/GatewayMetrics.java) 的 `recordRequest` 看请求量、总耗时和流式首个 Token 时间。先按渠道看超时、429、5xx 和连接错误，再看熔断状态（0 关闭、1 半开、2 打开）。熔断按实例独立计算。未知模型归到 unknown，用户、Key、请求号不进标签。

[计费](../../gateway/src/main/java/dev/daemon/gateway/billing/ChargeService.java) 在预扣与结算时更新在途数，`refreshGauges` 周期性从 MySQL 校准。数据库短暂失联时保留上次读数，不能据此判定账单已清零。追查单次请求要用 X-Request-Id 查账单、流水与调用日志。

## 本机复现

先按 README 准备数据库和网关密钥。旧 .env 缺少看板密码时单独设置进程变量 GRAFANA_ADMIN_PASSWORD。仅运行核心栈不需要这个密码。

```sh
docker compose --profile observability up --build -d
curl http://127.0.0.1:18080/actuator/prometheus
```

[Prometheus](http://127.0.0.1:19090/targets) 每隔一段时间抓取网关。[Grafana](http://127.0.0.1:13000/) 启动时加载 [看板](../../deploy/grafana/dashboards/llm-gateway.json)。匿名只读入口只绑定本机。

![上次演示留存的网关监控看板](assets/s2-grafana-dashboard.png)

2026-12-12 复测 `ObservabilityIT` 与 `RateLimiterIT` 共 5 项通过，包含指标抓取、未知模型、在途账单、熔断与 100 并发下放行 60、拒绝 40。截图沿用 12 月 9 日留档。
