# ADR-0005：Caffeine L1 + 版本化 Pub/Sub 广播 + 周期对账

- 状态：Accepted
- 日期：2026-12-22
- 关联需求：FR-2.7、FR-6.2、NFR-5

## 背景

数据面读取路由、Virtual Key、护栏、MCP ACL 等配置必须零网络开销（走本地内存）。控制面修改配置后需要在所有网关节点毫秒级生效。Redis Pub/Sub 是即发即弃的，订阅者离线或网络抖动会丢消息，导致节点配置陈旧。

## 决策

- PostgreSQL 为配置权威源；每个配置实体带 `version`，全局维护 `pen:config:epoch`。
- 控制面事务提交后递增 epoch 并发布 `{type, id, version, epoch}` 到 `pen:config:events`。
- 网关节点订阅消息并按 key 失效 Caffeine 缓存或重建不可变 `RoutingSnapshot`；每个节点每 60 秒对比本地 epoch 与 `pen:config:epoch`，不一致则全量重新加载。
- 单次请求读取一次路由快照并在请求内保持一致。

## 后果

**正面**

- 热更新毫秒级生效；消息丢失可在 60 秒内自愈。
- 请求内配置视图一致，避免 Fallback 期间配置变化导致的不一致。

**负面**

- 存在最长 60 秒的配置陈旧窗口（仅在消息丢失时）。
- 节点冷启动必须完成全量加载后才就绪，启动时间受配置规模影响。

## 备选方案

- **每次请求查 Redis/DB**：增加延迟，违背零同步 IO 目标。
- **仅 Pub/Sub 无对账**：消息丢失不可恢复，放弃。
- **配置中心（Nacos/Apollo）**：引入额外组件与依赖，首期自建足够。
