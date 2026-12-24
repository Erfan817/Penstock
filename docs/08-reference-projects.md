# 同类项目参考与借鉴记录

> 状态：Draft · 版本：v0.1 · 更新：2026-12-23
> 本文记录 Penstock 参考的公开项目及其对本项目的启发。外部项目的性能数字、商业版能力和未经过源码/官方文档验证的实现细节，不直接构成本项目承诺。

## 1. 参考原则

- 借鉴边界、接口和验证方法，不复制与 Penstock 运行模型不匹配的实现。
- 外部项目 README 中的 benchmark 仅作为测试设计参考，不能直接写入 Penstock 的 SLO。
- 每个借鉴点必须落到需求、技术设计、ADR、测试或运维文档中，避免形成没有验收标准的功能清单。
- 引入独立组件、插件运行时或新的持久化系统前，必须评估数据面延迟、运维成本、故障域和安全边界。

## 2. 项目对照

| 项目 | 公开资料中值得参考的方向 | Penstock 的采用方式 | 当前不采用的部分 |
| :--- | :--- | :--- | :--- |
| [LiteLLM](https://github.com/BerriAI/litellm) | 统一模型入口、逻辑模型/模型别名、Fallback、Virtual Key、成本归属、MCP/A2A 生态 | 保留 Canonical IR、Logical Model、渠道路由、租户/Key/成本审计作为核心主线；把协议能力矩阵补进路由前校验 | 不直接复制其 provider 数量、自动复杂度路由或部署形态 |
| [Kong Gateway](https://github.com/Kong/kong) | 网关插件边界、控制面/数据面部署选择、声明式配置、认证/限流/观测扩展 | 采用清晰的模块/SPI 边界，补充配置发布、审计、回滚和扩展点约束 | 首期不实现任意第三方插件加载和独立插件沙箱 |
| [Bifrost](https://github.com/maximhq/bifrost) | 低开销数据面、provider adapter、模块化 middleware、重试/Fallback、成本与限流治理 | 将网关额外延迟设为可复现的基准目标，增加慢客户端/取消/背压/资源泄漏测试 | 不把项目方报告的微秒级数字直接当作 Penstock SLO |
| [Higress](https://github.com/alibaba/higress) | Envoy/Istio 网关基础、Wasm 扩展、SSE 流式处理、AI 与 MCP 治理结合 | 借鉴流式边界、MCP ACL、审计和扩展能力的分层思路 | 首期保持 Java 模块化单体，不引入 Envoy/Istio/Wasm 运行时 |
| [Envoy Gateway](https://gateway.envoyproxy.io/docs/concepts/architecture/) | 控制面把声明配置转换为数据面可执行配置，策略化路由、重试和熔断，配置校验与发布边界 | 强化 `RoutingSnapshot`、`CapabilityProfile`、配置版本、节点应用状态和回滚设计 | 首期不复制 xDS 控制面和 Kubernetes Gateway API 全套实现 |

## 3. 已落到 Penstock 的改进

### 3.1 可靠主链路优先

MVP 先交付协议入口、鉴权、路由、上游调用、流式转发、计量结算和可观测闭环。MCP、语义缓存、PII 还原和更多协议按阶段交付。见 [功能需求 §1.4](./01-functional-requirements.md#14-交付分层与-mvp-边界)。

### 3.2 能力声明代替模糊兼容

路由候选通过 `CapabilityProfile` 评估文本、多模态、工具调用、并行工具、结构化输出、思考字段、流式支持和 usage 可信度。协议兼容分为 `NATIVE`、`MAPPED`、`DROPPED` 和 `UNSUPPORTED`。见 [技术设计 §5.6](./02-technical-design.md#56-协议能力声明与协商)。

### 3.3 配置从“热更新”升级为“可发布配置”

配置变更需要校验、版本、审计、节点应用状态和回滚。Redis Pub/Sub 仍可作为快速广播，但不能替代持久化 Outbox 与周期对账。见 [ADR-0010](./adr/0010-config-release-and-rollback.md)。

### 3.4 流式数据面以故障路径为验收重点

测试必须覆盖慢客户端、取消、上游断流、背压、超限载荷、`DataBuffer` 释放和长连接资源占用。外部项目的吞吐数字不能替代本项目的固定测试方法。见 [测试策略 §4](./07-testing-strategy.md#4-性能泄漏与混沌测试)。

### 3.5 账务保证先定义故障边界

Redis Lua、Stream 和批量写入器可以组成高并发方案，但 Reconcile 与事件写入之间的窗口必须单独建模。Penstock 暂不宣称端到端“不丢账”或“恰好一次”，由 [ADR-0009](./adr/0009-ledger-event-atomicity.md) 定义待验证方案。

## 4. 外部资料的证据边界

- LiteLLM、Kong、Bifrost、Higress 的项目能力以其公开仓库和官方文档为准。
- 项目的 Star 数、benchmark、企业版能力和运行时内部细节会变化，引用时应记录访问日期并重新核验。
- 本文使用的是架构借鉴记录，不代表 Penstock 与这些项目存在代码、协议或商业合作关系。
