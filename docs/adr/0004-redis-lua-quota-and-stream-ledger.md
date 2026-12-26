# ADR-0004：Redis Lua 原子预扣结算 + Redis Stream 持久化账单缓冲

- 状态：Superseded by ADR-0012（账务权威、预扣和结算部分，Redis 限流设计保留）
- 日期：2026-12-22
- 关联需求：FR-3.3、FR-3.4、FR-3.5、FR-3.8、NFR-3

## 背景

高并发下额度扣减必须防超卖；流式请求可能在任意时刻被客户端断开或上游异常，需要幂等结算；账单事件需要持久化缓冲并支持消费者崩溃恢复。数据面同时要求零同步 DB IO。该 ADR 的原方案仍存在 Reconcile 与 XADD 之间的故障窗口，端到端账单 RPO 和恢复保证由 Proposed ADR-0009 重新评估。

## 决策

- 使用单个 Redis Lua 脚本原子完成：TPM 窗口检查 + 余额检查 + 预扣 + 写带 TTL 的预扣键；Reconcile 使用另一个幂等 Lua 脚本按实际用量多退少补并删除预扣键。
- 预扣键 TTL（600s）大于单请求最大时长（300s），节点崩溃时自动失效作为兜底。
- 结算成功后把账单事件 `XADD` 到 Redis Stream `pen:ledger:stream`；独立 `LedgerWriter` 以消费者组批量读取并写入 PostgreSQL，使用 `XAUTOCLAIM` 处理崩溃节点的 pending 消息，落库按 `request_id` 幂等。
- Redis 作为热余额权威源；PostgreSQL `tenant.balance_micros` 为周期快照，日终对账任务校验漂移。
- 多键 Lua 使用 `{tenantId}` Hash Tag 保证同槽。

## 后果

**正面**

- 并发扣费无超卖；结算幂等；节点崩溃不丢已结算账单。
- 数据面不直接访问 PostgreSQL，满足零同步 DB IO。

**负面**

- 依赖 Redis 持久化（AOF + 副本）；Redis 完全丢失时需要从 PG 快照 + 账单重建余额。
- Lua 脚本需要针对真实 Redis 做边界测试，脚本复杂度需控制。
- 预扣与 `XADD` 非同一原子操作，极端情况下存在结算成功但账单事件丢失的窗口（有重试与告警，影响有界）。

## 备选方案

- **数据库事务扣减**：与零同步 DB IO 冲突，放弃。
- **内存队列 + 定时刷盘**：节点崩溃丢账单，放弃。
- **Kafka 作为账单缓冲**：运维成本高，Redis Stream 已满足首期需求。
