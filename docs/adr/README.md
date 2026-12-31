# 架构决策记录（ADR）

架构决策记录（Architecture Decision Record）用于记录对项目结构、技术选型、数据一致性或运行模型有长期影响的关键决策。

## 索引

| 编号 | 标题 | 状态 | 日期 |
| :--- | :--- | :---: | :--- |
| [0001](./0001-modular-monolith-and-spi.md) | 模块化单体 + Maven 多模块 + SPI 隔离 | Accepted | 2026-12-22 |
| [0002](./0002-reactive-data-plane-blocking-control-plane.md) | 数据面全响应式，控制面阻塞 JDBC 且线程隔离 | Accepted | 2026-12-22 |
| [0003](./0003-canonical-ir-and-protocol-codecs.md) | Canonical IR 置于 `penstock-common`，每协议有状态编解码会话 | Accepted | 2026-12-22 |
| [0004](./0004-redis-lua-quota-and-stream-ledger.md) | Redis Lua 原子预扣结算 + Redis Stream 持久化账单缓冲 | 账务部分被 0012 取代 | 2026-12-22 |
| [0005](./0005-config-hot-reload.md) | Caffeine L1 + 版本化 Pub/Sub 广播 + 周期对账 | Accepted | 2026-12-22 |
| [0006](./0006-commit-point-fallback.md) | 以“首个内容分片写出”为提交点，之前可跨厂商重试 | Accepted | 2026-12-22 |
| [0007](./0007-semantic-cache-isolation.md) | 语义缓存严格作用域隔离 + pgvector | Accepted | 2026-12-22 |
| [0008](./0008-offline-tokenizer-jtokkit.md) | JTokkit 离线计数兜底，上游 usage 优先 | Accepted | 2026-12-22 |
| [0009](./0009-ledger-event-atomicity.md) | 账务事件原子性与恢复边界 | 被 0012 取代，完整收费链路待验收 | 2026-12-23 |
| [0010](./0010-config-release-and-rollback.md) | 配置验证、发布与回滚 | Proposed | 2026-12-23 |
| [0011](./0011-supported-runtime-security-baseline.md) | 受支持运行时与跨平台构建校验 | Accepted | 2026-12-24 |
| [0012](./0012-postgresql-durable-billing.md) | 持久账务采用 PostgreSQL 权威事务 | Accepted，组件已测试，收费接入待实现 | 2026-12-24 |
| [0013](./0013-audited-unknown-resolution.md) | 未知账务处置须审计并保持调用冻结 | Accepted，内部组件，不开放 HTTP | 2026-12-24 |
| [0014](./0014-billing-migration-and-service-roles.md) | 账务版本迁移与服务权限分离 | Accepted，显式授权模板，未自动装配 | 2026-12-24 |
| [0015](./0015-persistent-virtual-key-component.md) | 持久 Virtual Key 先交付独立鉴权组件 | Accepted，未接入 HTTP | 2026-12-24 |
| [0016](./0016-nonstreaming-billed-coordination.md) | 非流式收费先交付内部单次调用编排 | Accepted，未接入 HTTP | 2026-12-24 |
| [0017](./0017-bounded-redis-rate-limits.md) | Redis 限流使用有界秒桶与失败拒绝 | Accepted，独立组件，未接入 HTTP | 2026-12-24 |
| [0018](./0018-admin-session-boundary.md) | 单实例管理登录与离线 OpenAPI | Proposed，默认关闭 | 2026-12-31 |
| [0019](./0019-billed-http-boundary.md) | 非流式收费入口的请求号与公共边界 | Proposed，契约先行 | 2026-12-31 |

## 模板

```markdown
# ADR-XXXX：标题

- 状态：Proposed | Accepted | Superseded by ADR-YYYY | Deprecated
- 日期：YYYY-MM-DD
- 关联需求：FR-x.y / NFR-x

## 背景
## 决策
## 后果（正面 / 负面）
## 备选方案与未选原因
```

## 规则

- 任何架构级变更（存储、通信、线程模型、一致性策略、模块边界）必须先新增或更新 ADR。
- 已接受的 ADR 不直接改写结论；变更时新增 ADR 并将旧 ADR 状态标注为 `Superseded by ADR-XXXX`。
