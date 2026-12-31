# 同类项目参考与借鉴记录

> 状态：Draft · 版本：v0.2 · 更新：2026-12-31
> 本文记录 Penstock 参考的公开项目及其对本项目的启发。外部项目的性能数字、商业版能力和未经过源码/官方文档验证的实现细节，不直接构成本项目承诺。

## 1. 参考原则

- 借鉴边界、接口和验证方法，不复制与 Penstock 运行模型不匹配的实现。
- 外部项目 README 中的 benchmark 仅作为测试设计参考，不能直接写入 Penstock 的 SLO。
- 每个借鉴点必须落到需求、技术设计、ADR、测试或运维文档中，避免形成没有验收标准的功能清单。
- 引入独立组件、插件运行时或新的持久化系统前，必须评估数据面延迟、运维成本、故障域和安全边界。

## 2. 中转站与模型网关对照

**先让同一个 Key 的模型列表与调用权限一致，再让每笔费用都能追溯到实际渠道和价格版本。** 管理员在发请求前可以预览路由，失败后可以区分「本地拒绝」「上游失败」「费用待核实」。建议沿用现有 Java 模块和 PostgreSQL 账务，暂不引入账号池、订阅分销或新的调度服务。

### 2.1 本轮核对的六个项目

2026-12-31 查阅。源码链接固定到本次核对的提交，产品文档只说明公开行为。右两列是 Penstock 的设计建议，未对外部项目做部署或性能测试。

| 项目与证据 | 具体做法 | Penstock 借鉴点 | 直接照搬的风险 |
| --- | --- | --- | --- |
| [New API 选路](https://github.com/QuantumNous/new-api/blob/cd0904d974ad675e7f63024f1fc648c33349c81b/model/ability.go#L135-L240) · [渠道测试](https://github.com/QuantumNous/new-api/blob/cd0904d974ad675e7f63024f1fc648c33349c81b/controller/channel-test.go#L113-L181) | 数据库路径按分组、模型和启用状态筛选，大优先级值在前，组内随机选择用到 `Weight + 10`。探测区分模型、端点和流式模式 | 显示优先级方向和权重含义。探测记录实际测试组合 | 本项目小值在前，目标算法为平滑加权轮询。直接搬数字会颠倒主备，照搬加权公式会改变流量比例 |
| [Sub2API 组合路由](https://github.com/Wei-Shaw/sub2api/blob/73c6954c498473e98a166d2143d5653dae8458d3/docs/COMPOSITE_GROUPS.md) · [并发控制](https://github.com/Wei-Shaw/sub2api/blob/73c6954c498473e98a166d2143d5653dae8458d3/backend/internal/service/concurrency_service.go#L342-L419) · [调度评分](https://github.com/Wei-Shaw/sub2api/blob/73c6954c498473e98a166d2143d5653dae8458d3/backend/internal/service/openai_account_scheduler.go#L1022-L1032) | 支持管理员预览模型路由，歧义模型拒绝。区分用户和账号并发，OpenAI 调度考虑负载、等待数、错误率和 TTFT | 先做无网络预览；长流再按租户和渠道分别保护容量 | 账号与渠道并非一一对应。暂缓黏性会话和多因素评分，避免绕过权限或让低样本评分影响选路 |
| [One API 令牌与映射](https://github.com/songquanpeng/one-api/blob/8df4a2670b98266bd287c698243fff327d9748cf/README.md#L102-L111) | 令牌可限制模型，文档指出映射时重构请求可能丢失字段 | 对逻辑模型授权，对实际渠道校验编码能力 | 能改写模型名不代表工具、图片或结构化输出能保真 |
| [One Hub 模型与价格](https://github.com/MartialBE/one-hub/blob/387f8bf16ed0d601fdede7ade378adb10aa1a35a/README.md#L59-L78) | 动态用户模型列表、自选测速模型、可选价格更新策略 | 模型目录按权限过滤，收费配置检查价格是否显式给出，历史请求保留原价格 | 新增上游模型不能自动扩大 Key 权限，缺价不能被解析为免费 |
| [LiteLLM Router](https://docs.litellm.ai/docs/routing) | 同一模型别名可对应多个部署，支持冷却、超时与回退 | 区分可见模型与暂时不可用的渠道，观察冷却对后续请求的影响 | 临时故障不应改写授权或长期配置 |
| [Bifrost 重试与回退](https://docs.getbifrost.ai/features/retries-and-fallbacks) | 区分供应商内重试、换 Key 和跨供应商回退；限速与余额耗尽可能都表现为 429 | 记录错误来源和实际尝试次数，收费调用严格执行单次传输 | 多层重试会放大调用数。仅凭 HTTP 状态无法判断是否发生费用 |

### 2.2 对照当前代码后的优先级

以本地 `87918bd` 为基线，实际交付见 [MVP 进度](./10-mvp-progress.md)。阶段字母对应[产品开发路线图](./11-fullstack-development-roadmap.md)，下表均为待实现建议。

| 顺序 | 已有基础与缺口 | 下一项可独立验收的改进 |
| --- | --- | --- |
| A · 准入与计费 | [收费编排](../penstock-governance/src/main/java/io/penstock/governance/billing/BilledCompletionService.java)每模型绑定一条固定渠道；[限流器](../penstock-governance/src/main/java/io/penstock/governance/ratelimit/RedisRateLimiter.java)尚未接入 | 持久鉴权后解析可信限额，校验渠道与价格，TPM 与预扣使用同一组上限。限流拒绝时预扣和上游调用均为零。见技术设计 §7.2.1 |
| B–C · 模型与渠道 | [开发路由](../penstock-core/src/main/java/io/penstock/core/GatewayModel.java)已有有序渠道；[能力声明](../penstock-common/src/main/java/io/penstock/common/protocol/CapabilityProfile.java)仍是基础布尔值 | 先解释候选及排除原因，再按真实 Key 验证模型列表与调用权限一致。预览不发送请求，手动探测只测指定组合。见技术设计 §6.6 |
| D · 审计 | [单次传输与开发回退](../penstock-core/src/main/java/io/penstock/core/HttpChatGateway.java)已有不同执行路径，尚无管理查询 | 按请求区分拒绝、实际调用和结算。模拟同一个 429，在两条路径核对上游收到的 POST 数和冻结额。见技术设计 §12.2 |
| E–F · 容量保护 | RPM/TPM 限制时间窗口内的消耗，无法限制同时占用的连接 | 先测长流占用和取消回收，再评估并发上限和渠道冷却。见技术设计 §6.7 |

详细规则见[技术设计](./02-technical-design.md)，验收夹具见[测试策略 §2.7](./07-testing-strategy.md#27-中转站场景回归)。

### 2.3 既有架构参考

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

[ADR-0012](./adr/0012-postgresql-durable-billing.md) 已选定 PostgreSQL 权威事务。[ADR-0016](./adr/0016-nonstreaming-billed-coordination.md) 限定内部非流式收费只做固定渠道单次调用。[ADR-0017](./adr/0017-bounded-redis-rate-limits.md) 中的 Redis 只负责窗口准入。客户端尚未收到内容，不能证明上游尚未执行。

## 4. 外部资料的证据边界

- §2.3 保留原有架构参考，本轮核对范围以 §2.1 为准。源码结论限于链接指向的实现路径。
- 项目的 Star 数、benchmark、企业版能力和运行时内部细节会变化，引用时应记录访问日期并重新核验。
- 本文使用的是架构借鉴记录，不代表 Penstock 与这些项目存在代码、协议或商业合作关系。
