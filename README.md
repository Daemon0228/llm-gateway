# llm-gateway

这是一个用于学习和简历展示的 Java 后端项目，业务背景是假设的企业内部统一模型服务平台。施工依据是设计文档 v0.4；当前开发范围为 M0 脚手架，后续功能按 M1–M8 分阶段实现。

## 来源与当前状态

初始实现由 Antigravity 于 2026-11-30 生成。提交 `caea0f5` 原样保存了 62 个文件，未包含 `target/`。原始源码目录保持只读。原始测试使用的数据库和测试方式不能证明 MySQL 并发账务正确性，因此不沿用原 README 的并发和性能结论。

M0 由 Codex 建立 Java 21、Spring Boot 3.5.16 的 Maven 双模块工程，引入 MyBatis、Flyway、真实 MySQL 8 / Redis 7 集成测试和独立 mock 服务。旧业务代码尚未迁移到运行模块，避免旧表、旧接口与 v0.4 混用；后续按里程碑从首个提交读取、复核和重写。M2 会先复现原预扣实现的 100 线程行为。

当前网关只提供健康检查。鉴权、网关转发、计费、限流、管理后台均待后续里程碑完成。mock 自己的 JSON / SSE 响应不代表网关已实现转发。

## 本地验证

需要 JDK 21、Maven 3.9、正在运行的 Linux Docker 引擎及 Compose。部署辅助检查复用 Java 和 Maven。

```sh
java -version
mvn -version
docker info
mvn -B -ntp verify
```

普通 HTTP 测试由 Surefire 执行；`GatewayInfrastructureIT` 由 Failsafe 在 `verify` 中运行，必须实际启动 MySQL 8 和 Redis 7 容器。没有 Docker 会报错，不会跳过测试或回退到内存实现。

## Compose 部署

在仓库根目录执行：

```sh
java deploy/PrepareEnvironment.java
docker compose up --build --detach
mvn -B -ntp -pl gateway -am test-compile failsafe:integration-test failsafe:verify '-Dit.test=ComposeSmokeCheck' '-Dfailsafe.failIfNoSpecifiedTests=false'
docker compose ps
```

初始化脚本生成只保存在本地 `.env` 的数据库口令，不打印口令；已存在 `.env` 时会退出并保持原文件。上游 API Key、加密密钥、JWT 密钥只保留环境变量占位，M0 尚不使用它们。

默认访问地址：[网关健康检查](http://localhost:18080/actuator/health)、[mock 健康检查](http://localhost:18081/actuator/health)。MySQL 和 Redis 分别绑定本机 13306、16379，避免占用常见的本地服务端口。端口可通过 `.env` 修改。表只由网关启动时的 Flyway 迁移创建。

mock 提供 `POST /v1/chat/completions`，支持 JSON、SSE、可配置延迟、错误率和分片间隔。`MOCK_DELAY_MS` 默认 200，`MOCK_ERROR_RATE` 默认 0，`MOCK_STREAM_INTERVAL_MS` 默认 20。响应的 usage 是固定合成数据：3 个输入、5 个输出，用于可复现测试，不代表真实模型分词。

停止服务并保留数据库卷：

```sh
docker compose down
```

## CI 与学习材料

GitHub Actions 配置执行 Java 21 的 `mvn verify`，随后构建 Compose 并执行同一个冒烟脚本。按本次任务要求未推送远程仓库，所以没有远程 CI 绿色结论。

- [M0 讲解与验收记录](docs/milestones/M0.md)
- [设计决策](docs/decisions.md)
- [58 道自行作答的学习问题](docs/STUDY_GUIDE_AND_INTERVIEW_QA.md)

只将实际运行结果写入验收记录。尚未执行并发压测，没有 QPS、P99、并发流式连接数结论。
