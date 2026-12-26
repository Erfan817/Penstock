# Penstock 术语表

| 术语 | 英文 / 标识符 | 定义 |
| :--- | :--- | :--- |
| 规范中间表示 | Canonical IR | 与厂商协议无关的统一请求/响应/流式分片模型，位于 `penstock-common` |
| 协议编解码器 | `ProtocolCodec` | 负责入口/上游协议与 Canonical IR 之间转换的 SPI 实现 |
| 编解码会话 | `CodecSession` | 单次流式响应绑定的有状态翻译器，维护块索引、工具调用索引与用量累积 |
| 逻辑模型 | Logical Model | 对外暴露的模型别名（如 `coding-fast`），绑定路由策略与多个上游渠道 |
| 上游渠道 | Channel | 具体的厂商物理接入配置（`provider`、`baseUrl`、加密 Key、物理模型名、价格、权重、超时） |
| 提交点 | Commit Point | 向客户端发出首个内容字节/分片的时刻；越过提交点后禁止重试与 Fallback |
| 首字时间 | TTFT (Time To First Token) | 从网关收到完整请求体到上游返回首个有效内容分片的时间 |
| 首字前超时 | TTFT Timeout | 等待上游首个有效内容分片的最大时长 |
| 分片静默超时 | Chunk Idle Timeout | 上游相邻两个有效事件之间的最大静默时长 |
| 两阶段预扣结算 | Reserve / Reconcile | 请求前按预估上限冻结额度，结束时按实际用量多退少补 |
| 预扣键 | Reserve Key | Redis 中记录单次请求预扣金额与归属的键，带 TTL 兜底自动退还 |
| 账单缓冲流 | Ledger Stream | Redis Stream，持久化承载待落库的 `usage_ledger` 事件 |
| Virtual Key | Virtual Key / `virtual_key` | 网关签发给调用方的 API Key，映射租户、模型白名单、限流与过期策略 |
| 租户 | Tenant | 额度与隔离的最小归属单位，余额与语义缓存均按租户隔离 |
| 护栏 | Guardrail | 输入侧敏感词拦截/告警与 PII 脱敏、输出侧占位符还原机制 |
| 语义缓存 | Semantic Cache | 基于 `pgvector` 余弦相似度、按租户/模型/系统提示/上下文/参数严格隔离的响应缓存 |
| 命名空间前缀 | Namespace Prefix | MCP 工具聚合时附加的 `{serverCode}__{toolName}` 前缀，避免工具名冲突 |
| 工具级权限控制 | Tool ACL | 按 Virtual Key 控制可发现、可调用的 MCP 工具，默认拒绝 |
| 工作区 | Workspace | MCP 聚合入口 `/mcp/{workspace}` 下的 Server 集合 |
| 熔断器 | Circuit Breaker | 渠道级故障隔离，状态 `CLOSED / OPEN / HALF_OPEN` |
| 配置纪元 | Config Epoch | 全局单调递增的配置版本号，用于检测 Pub/Sub 消息丢失并触发全量对账 |
| 配置快照 | Routing Snapshot | 不可变的路由配置快照，单次请求内保持一致视图 |
| 微美元 | Micro-USD / `micros` | 金额的最小存储单位，1 USD = 1,000,000 micros，整数运算 |
| 令牌桶哈希 | Bucket Hash | Redis Hash，以 1 秒为桶字段记录 RPM/TPM，实现 60 秒滑动窗口 |
| 提示词注入 | Prompt Injection | 通过输入操纵模型行为的攻击；本网关只提供规则护栏，不承诺完全防御 |
