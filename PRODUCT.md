# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Stack

Vue 3、TypeScript、Vite。后台通过同源请求连接 Spring Boot 管理 API。

## Users

开发者用网关 Key 调用模型，随后查调用记录、费用和额度流水。部门负责人为组员分配额度，平台管理员配置渠道、模型价格、部门预算并查看对账差异。

## Operating Context

中文管理后台用于内部操作与现场演示。权限由后端 JWT 和角色检查决定。货币以整数微元存储，表格按人民币展示。一次调用以请求 ID 贯穿日志和流水。

## Capabilities and Constraints

沿用 v0.4 第 5 节接口和既有表结构。Key 明文创建时展示一次，渠道凭据提交后加密存储。榜单和图表读取真实聚合数据。
