# Penstock 技术方案设计文档（Technical Design）

## 1. 总体架构与技术栈

Penstock 采用**数据面（Data Plane）与控制面（Control Plane）分离**的响应式微服务/模块化单体架构，基于 **Java 21 + Spring Boot 3.4+ + Spring WebFlux (Reactor Netty)** 构建。

### 1.1 核心组件分工
- **数据面（EventLoop 全异步非阻塞）**：处理 `/v1/**`、`/v1beta/**`、`/mcp/**` 流量。严禁任何阻塞 JDBC、睡眠或同步锁；配置读取 100% 走 `Caffeine` L1 缓存；分布式限流与额度预扣走 `Redis` Lua；日志与账单通过 `Sinks.Many` + 批量异步协程/定时刷盘写入 PostgreSQL。
- **控制面（Management API）**：提供 `/admin/api/v1/**` 管理接口，使用 PostgreSQL 存储持久化配置，任何变更均通过 **Redis Pub/Sub** 广播至所有网关节点，实现毫秒级 L1 缓存热更新。

### 1.2 技术栈选型
| 层次 | 选型 | 说明 |
| :--- | :--- | :--- |
| 运行时与框架 | Java 21, Spring Boot 3.4+, Spring WebFlux | 使用 `record`、`sealed interface`、`switch` 模式匹配建模协议 IR |
| 网络客户端 | Reactor Netty `WebClient` | 共享 EventLoop 连接池，精细控制连接超时、TTFT 超时与 Chunk Idle 超时 |
| 数据库与向量 | PostgreSQL 16 + `pgvector` | 关系型元数据、账单流水、语义缓存 HNSW 向量检索 |
| 缓存与原子协同 | Caffeine + Redis (Lettuce Reactive + Lua) | L1 本地路由缓存 + L2 分布式滑动窗口限流与两阶段预扣 |
| 容错与 Token | Resilience4j Reactive + JTokkit | 渠道级熔断器、BPE 离线 Token 计数兜底 |
| 安全与可观测 | Aho-Corasick + Micrometer + OTel + Prometheus | \(O(N)\) 敏感词扫描、TTFT/TPOT/TPM/Cache 指标暴露 |

---

## 2. Maven 多模块依赖拓扑

```text
penstock-bootstrap  (启动入口、自动装配、Prometheus/OTel、E2E 测试)
 ├── penstock-control     (控制面 REST API、MyBatis-Plus/jOOQ CRUD、Pub/Sub 广播)
 ├── penstock-core        (Filter Pipeline、四层路由引擎、负载均衡、TTFT Fallback)
 │    ├── penstock-protocol    (Canonical IR、OpenAI/Anthropic/Gemini 编解码与 SSE 状态机)
 │    └── penstock-governance  (Virtual Key 鉴权、Redis Lua 限流、预扣结算、AC 护栏、pgvector 缓存)
 ├── penstock-mcp         (MCP Streamable HTTP/SSE 代理、JSON-RPC 2.0 拦截、Tool ACL 与审计)
 └── penstock-common      (Canonical IR 定义、SPI 接口、统一错误码、公共 DTO)
```

---

## 3. 核心模块详细设计

### 3.1 四层路由元数据模型
1. `Category`：能力分类（`chat` / `embedding` / `mcp`）。
2. `Endpoint`：对外暴露路径（`/v1/chat/completions`、`/v1/messages` 等）。
3. `LogicalModel`：对外逻辑模型名（如 `gpt-4o`、`coding-fast`），绑定路由策略（`WEIGHTED_RR` / `COST_FIRST` / `LATENCY_EMA`）。
4. `Channel`：上游物理渠道，包含 `provider`（`OPENAI` / `ANTHROPIC` / `GEMINI` / `DEEPSEEK`）、`baseUrl`、加密的 `apiKey`、`physicalModel`、`inputPricePerMillion`、`outputPricePerMillion`、`weight`、`ttftTimeoutMs`、`idleTimeoutMs`、`enabled`。

### 3.2 Canonical IR 与流式状态机（`penstock-protocol`）
- **Canonical IR**：
  - `UnifiedChatRequest`：`model`, `messages`（支持多模态 `ContentPart`）, `tools`, `toolChoice`, `temperature`, `maxTokens`, `stream`, `extraParams`。
  - `UnifiedStreamChunk`：`id`, `deltaText`, `deltaReasoning`, `toolCallDeltas`, `finishReason`, `usage`。
- **SSE 状态机**：
  - 每个上游响应流绑定一个轻量级有状态 `CodecSession`（如 Anthropic `content_block_start` / `content_block_delta` / `message_delta` 映射为 OpenAI `choices[0].delta` 或反向映射）。
  - 使用 `Flux<DataBuffer>` 边收边转，配合 `doFinally` / `onDiscard` 确保异常或客户端取消时释放 Netty `DataBuffer` 引用计数，杜绝堆外内存泄漏。

### 3.3 分布式双维限流与两阶段预扣结算（`penstock-governance`）
1. **Reserve（请求前预扣）**：
   - 使用 `JTokkit` 计算输入 `promptTokens`，结合 `max_tokens`（或默认预估输出上限）计算最大预扣金额 `reservedCost`。
   - 执行单个 Redis Lua 脚本原子完成：
     - 滑动窗口检查 `RPM` 与 `TPM`（基于 `ZSET` 或时间桶 Hash）；
     - 检查租户/Key 剩余额度 `balance >= reservedCost`，满足则原子扣减 `balance -= reservedCost` 并写入 `reserve:{requestId}`（带 TTL 兜底过期退还）。
2. **Reconcile（流结束结算）**：
   - 无论正常 `[DONE]`、上游报错还是客户端主动断开（`doOnCancel`），均在 `doFinally` 中触发结算。
   - 优先提取上游返回的真实 `usage`；若缺失（如断流场景），则用 `JTokkit` 对已下发的累计文本计算 `completionTokens`。
   - 执行结算 Lua 脚本：计算 `actualCost`，将 `reservedCost - actualCost` 原子退回（或补扣）至 `balance`，并删除 `reserve:{requestId}`。
   - 构造 `UsageAuditEvent` 推入内存有界异步队列，批量写入 PostgreSQL `usage_ledger` 表。

### 3.4 TTFT 首字超时与跨厂商无感 Fallback（`penstock-core`）
- **双超时模型**：
  - `ttftTimeout`（默认 5000ms）：发出上游请求到收到第一个有效内容 Chunk 的最大等待时间。
  - `chunkIdleTimeout`（默认 15000ms）：相邻两个 SSE Chunk 之间的最大静默时间。
- **安全重试边界**：
  - 维护 `AtomicBoolean firstChunkEmitted = new AtomicBoolean(false)`。
  - 若在 `firstChunkEmitted == false` 时触发 `429`、`5xx` 或 `ttftTimeout`，立即取消当前上游订阅，标记该 Channel 短期降权/触发 Resilience4j 熔断，并切换到候选列表中的下一个健康 Channel（支持跨协议重新编码）。
  - 一旦 `firstChunkEmitted == true`，严禁重试，仅透传错误或触发流中断结算。

### 3.5 MCP 统一治理网关（`penstock-mcp`）
- **统一入口**：`/mcp/{workspace}`，支持 MCP Streamable HTTP（POST JSON-RPC + SSE 响应流）及传统 SSE 传输。
- **JSON-RPC 2.0 拦截**：
  - `tools/list`：并发拉取 Workspace 绑定的所有下游 MCP Server 工具列表，附加 `{serverCode}__{toolName}` 命名空间前缀，并根据 Virtual Key 关联的 `mcp_tool_acl` 策略过滤。
  - `tools/call`：剥离命名空间前缀后路由到目标 MCP Server；执行前校验工具级 QPS 限流与高危参数正则规则，执行后将入参、出参摘要、耗时、状态异步写入 `mcp_audit_log`。

### 3.6 Prompt 护栏与多租户语义缓存（`penstock-governance`）
- **Prompt 护栏**：启动时将敏感词库编译为 **Aho-Corasick 自动机**（支持热更新重建），单次 $O(N)$ 扫描完成拦截或告警；PII 引擎识别手机号、身份证、邮箱、主流 API Key 模式并替换为占位符（如 `<PII_PHONE_1>`），可选在响应流中还原。
- **语义缓存**：
  - 准入条件：`temperature <= 0.2`、`tools` 为空、无敏感词拦截、未显式禁用缓存。
  - 查询 PostgreSQL `semantic_cache` 表：`WHERE tenant_id = ? AND logical_model = ? AND system_prompt_hash = ? AND expires_at > NOW()`，使用 `pgvector` HNSW 索引计算余弦相似度 `1 - (embedding <=> ?) >= 0.95`。
  - 命中时若 `stream=true`，将缓存响应按固定步长切分为标准 SSE `Flux` 回放。

---

## 4. 核心数据库表设计（PostgreSQL 16 + pgvector）

- `routing_category` / `routing_endpoint` / `logical_model` / `upstream_channel`：四层路由与渠道价格/超时配置。
- `tenant` / `virtual_key`：租户余额、Virtual Key 哈希、模型白名单、RPM/TPM 阈值、过期时间。
- `usage_ledger`：全链路调用账单（`request_id`, `trace_id`, `tenant_id`, `key_id`, `logical_model`, `channel_id`, `prompt_tokens`, `completion_tokens`, `cost_micros`, `ttft_ms`, `total_ms`, `status`, `cache_hit`, `created_at`）。
- `mcp_server` / `mcp_tool_acl` / `mcp_audit_log`：MCP 下游服务注册、RBAC 工具授权与调用审计。
- `semantic_cache`：`id`, `tenant_id`, `logical_model`, `system_prompt_hash`, `prompt_text`, `embedding vector(1536)`, `response_text`, `expires_at`（建 `HNSW` 索引）。
