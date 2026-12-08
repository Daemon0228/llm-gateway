# 第一阶段安全自查记录

本文档记录 `llm-gateway` 第一阶段收尾时的四项安全自查结果、对应代码位置与自动化测试证据。自查命令与测试于 2026-12-08 在真实 MySQL 8 与 Redis 7 Testcontainers 环境下实跑验证通过。

## 1. 管理与部门接口的角色检查及越权防护

### 鉴权链路与权限矩阵

1. **认证入口隔离**：`SecurityConfiguration` 关闭表单登录、HTTP Basic 与 HTTP Session（`STATELESS`），将 `/api/admin/**` 限定为 `hasRole("ADMIN")`（`role = 10`），将 `/api/dept/**` 限定为 `hasAnyRole("DEPT_LEADER", "ADMIN")`（`role = 5` 或 `10`），其余除 `POST /api/auth/login` 外的 `/api/**` 均要求已认证身份；未命中白名单的路径由 `anyRequest().denyAll()` 兜底拒绝。
2. **每次请求按主键复核状态与角色**：`JwtAuthenticationFilter` 验签提取 `sub`（`userId`）后，不信任令牌载荷中的缓存角色或部门字段，而是调用 `AdminUserMapper.findById(userId)` 实时联查 `users` 与 `departments`：当用户或所属部门 `status != 1` 时立即返回 `401 invalid_token`，权限以数据库当前 `role` 和 `dept_id` 为准。
3. **部门负责人本部门边界**：`DepartmentService.adjustUserQuota` 按目标用户主键读取 `target.deptId()`，当调用者 `caller.role() != 10 && target.deptId() != caller.deptId()` 时抛出 `403 forbidden`，阻止跨部门调额。
4. **普通登录接口的数据隔离**：`/api/tokens`、`/api/logs`、`/api/ledger`、`/api/stats/usage` 全部从 `@AuthenticationPrincipal AdminPrincipal` 取当前 `caller.userId()` 作为 SQL 过滤条件，不接受客户端传入他人 `userId`；其中 `ReportingMapper.ledger` 对部门级流水（`owner_type = 1`）额外要求 `EXISTS (SELECT 1 FROM billing_records b WHERE b.request_id = l.request_id AND b.user_id = #{user})`，防止同部门成员通过部门账户流水反推他人调用。

### 全量 `/api/admin/**` 与 `/api/dept/**` 接口越权 403 测试清单

| 接口 | 允许角色 | 额外数据边界 | 403 越权集成测试 |
| --- | --- | --- | --- |
| `POST /api/admin/departments` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403）、`AdminM3IT.departmentLeaderIsScopedToOwnDepartmentAndRegularUserCannotAdjustQuota` |
| `PATCH /api/admin/departments` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403） |
| `PATCH /api/admin/departments/{id}/quota` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403） |
| `GET /api/admin/channels` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403） |
| `POST /api/admin/channels` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403） |
| `PATCH /api/admin/channels` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403） |
| `POST /api/admin/channels/{id}/test` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403） |
| `GET /api/admin/prices` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403） |
| `PUT /api/admin/prices` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403） |
| `GET /api/admin/reconcile/diffs` | `role = 10` | 仅平台管理员 | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`（`role=1`、`role=5` 均返回 403）、`AdminM3IT.departmentLeaderIsScopedToOwnDepartmentAndRegularUserCannotAdjustQuota` |
| `PATCH /api/dept/users/{id}/quota` | `role = 5`、`role = 10` | `role = 5` 仅限 `target.deptId == caller.deptId` | `AdminConsoleIT.enforcesRoleAndDepartmentBoundariesAcrossAllAdminAndDeptEndpoints`、`AdminM3IT.departmentLeaderIsScopedToOwnDepartmentAndRegularUserCannotAdjustQuota`（`role=1` 调自己或同部门返回 403；`role=5` 调其他部门员工返回 403，调本部门员工返回 200） |

## 2. JWT 密钥、过期时间与固定签名算法

检查位置：[JwtService.java](../gateway/src/main/java/dev/daemon/gateway/auth/JwtService.java)、[JwtServiceTest.java](../gateway/src/test/java/dev/daemon/gateway/auth/JwtServiceTest.java)。

1. **密钥来源与长度校验**：密钥仅从配置/环境变量 `${gateway.jwt.secret:${JWT_SECRET:}}` 读取，代码中不存在默认兜底密钥。未配置时 `signingKey == null`，调用签发或验签均失败关闭返回 `503 jwt_unavailable`；已配置但 UTF-8 字节长度小于 32 字节时，构造期直接抛出 `IllegalStateException("JWT_SECRET must be at least 32 UTF-8 bytes")`。
2. **过期时间校验**：`gateway.jwt.ttl-seconds` 默认 `28800` 秒（8 小时），构造期要求 `ttlSeconds > 0`。签发时写入 `iat` 与 `exp = issuedAt + ttlSeconds`；验签时强制要求 `exp` 字段存在且可转为整数，满足 `exp <= now` 时立即拒绝并返回 `401 expired_token`。
3. **固定 `HS256` 算法与拒绝 `none` / 令牌混用**：
   - 明确拒绝空 Bearer 或 `sk-` 前缀的网关调用 Key 访问管理接口（`401 invalid_token`）。
   - 强制要求 JWT 由 3 段非空 Base64URL 组成（直接拦截空签名段 `<header>.<payload>.` 的 `alg=none` 报文）。
   - 使用服务端 `HmacSHA256` 密钥重算签名并通过常量时间 `MessageDigest.isEqual` 比对。
   - 解析 Header 后显式写死 `"HS256".equals(header.path("alg").asText(null))`，即使攻击者构造其他 `alg`（包括 `"none"`）均返回 `401 invalid_token`。
   - 单元测试 `JwtServiceTest` 覆盖正常签发与到期失效、篡改载荷、混用 `sk-` Key、带签名与空签名的 `alg=none`、过短密钥及未配置密钥场景。

## 3. 密钥单次返回、密文存储与日志脱敏

1. **网关 `sk-` Key 只在创建时返回一次**：
   - `TokenAdminController.create` 使用 `SecureRandom` 生成 24 字节随机数拼装 `sk-` + 48 位十六进制明文，数据库仅落盘 SHA-256 `key_hash` 与前 10 位展示前缀 `key_prefix`，创建响应设置 `Cache-Control: no-store`。
   - `GET /api/tokens` 与 `PATCH /api/tokens` 返回的 `TokenAdminMapper.View` 不含明文列，且对内部缓存失效使用的 `keyHash` 字段标注 `@JsonIgnore`。`AdminConsoleIT.createsKeyOnceScopesOwnershipAndRevokesWarmCacheDuringRedisOutage` 已断言列表响应不包含明文 Key 与 `keyHash`。
2. **上游渠道 API Key 加密与响应屏蔽**：
   - `ChannelKeyCipher` 仅从进程环境变量 `ENCRYPTION_KEY` 读取 Base64 编码的 32 字节密钥，采用 `AES/GCM/NoPadding`（每次加密生成 12 字节随机 Nonce + 128 位认证标签）加密后存入 `channels.api_key_enc`。
   - `ChannelAdminController.Input.apiKey` 标注 `@JsonProperty(access = WRITE_ONLY)`，`ChannelAdminMapper.Row.apiKeyEnc` 标注 `@JsonIgnore`，任何渠道查询、创建、修改或探测接口均不回显上游密钥或密文。`AdminConsoleIT.channelChangesUpdateAbilitiesAndRouteImmediatelyWithoutExposingSecrets` 已断言响应中不含上游密钥明文与 `apiKeyEnc`。
   - 此外，`UpstreamClient.completionsUri` 校验渠道 `baseUrl` 仅允许 `http`/`https` 且禁止 URL 内嵌 `userInfo` 凭据、查询串与片段。
3. **日志与持久化记录不出现敏感内容**：
   - 扫描 `gateway/src/main` 全部 15 处 `LOG.*` 调用（同时确认无 `System.out`、`System.err`、`printStackTrace` 或开启 MyBatis SQL 参数调试日志）：日志仅打印 `requestId`、`bizDate`、队列统计计数及异常简单类名（`getClass().getSimpleName()`），不打印请求头、客户端 `sk-` Key、JWT、用户口令、上游 API Key 或异常原始栈消息。
   - 异步落库实体 `RequestLog` 与 `request_logs` 表只保存 `request_id`、`user_id`、`token_id`、`channel_id`、`model`、分词计数、微元费用、状态码、错误类型枚举和耗时，不保存对话 Prompt 或上游返回正文。

## 4. MyBatis SQL 注入自查

对 `gateway/src/main` 全目录执行 `\$\{` 正则扫描并逐一核查全部 13 个 MyBatis `@Mapper` 接口（仓库 `src/main/resources` 下无 XML Mapper，SQL 全部位于注解中）：

1. 扫描命中的 10 处 `${...}` 全部位于 Spring 配置注入（`JwtService` 的 `@Value`、`ReconcileJob` 与 `SweepJob` 的 `@Scheduled(cron = ...)`）和 `application.yml` 环境变量占位符中，**MyBatis SQL 语句中 `${}` 出现次数为 0**。
2. 所有条件查询、分页游标、动态 `<if>`（`ReportingMapper`）和批量 `<foreach>`（`LedgerMapper.appendAll`、`RequestLogMapper.insertBatch`）均严格使用 `#{}` `PreparedStatement` 参数绑定。
3. `ChannelAdminMapper.COLUMNS` 与 `TokenAdminMapper.VIEW` 为编译期静态常量列名片段，不拼装任何外部输入。

## 5. 本次验证结果

```text
mvn -B -ntp -pl gateway test-compile surefire:test failsafe:integration-test failsafe:verify \
  '-Dtest=JwtServiceTest,ChannelKeyCipherTest' \
  '-Dit.test=AdminConsoleIT,AdminM3IT,AuthenticationIT' \
  '-Dsurefire.failIfNoSpecifiedTests=false' '-Dfailsafe.failIfNoSpecifiedTests=false'
```

- Surefire 单元测试：`5` 项通过（`JwtServiceTest` 3 项、`ChannelKeyCipherTest` 2 项），`0` 失败。
- Failsafe 集成测试：`16` 项通过（`AdminConsoleIT` 5 项、`AdminM3IT` 4 项、`AuthenticationIT` 7 项），`0` 失败。
