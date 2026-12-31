# Penstock 技术方案设计文档（Technical Design）

> 状态：Draft · 版本：v0.3 · 更新：2026-12-31
> 适用读者：后端 / 架构 / SRE / 测试。需求编号见 `01-functional-requirements.md`，默认配置值见 `06-deployment-operations.md` §3。
>
> 时效说明：本文早期草案中的 Redis 余额、预扣键 TTL 自动失效与 Redis Stream 账单缓冲等账务设计均已被 Accepted 的 [ADR-0012](./adr/0012-postgresql-durable-billing.md) 取代，仅作历史记录，不是当前架构。当前 PostgreSQL 权威账务的已实现边界见 §7.3 与 `10-mvp-progress.md`，仅非流式收费入口可显式装配。

---

## 1. 范围与设计原则

### 1.1 目标

Penstock 是一个**模块化单体、数据面与控制面分离**的云原生 AI & MCP 统一流量网关，满足：

- **FR-1** 多协议统一接入与双向流式互转（OpenAI / Anthropic / Gemini / DeepSeek）。
- **FR-2** 四层路由、多策略负载均衡、TTFT 感知高可用与跨厂商无感 Fallback。
- **FR-3** Virtual Key 鉴权、Redis Lua 双维限流、两阶段预扣结算与账单落库。
- **FR-4** MCP 多 Server 聚合、命名空间隔离、Tool ACL、调用限流与审计。
- **FR-5** Prompt 护栏（AC 敏感词 + PII 脱敏还原）与多租户语义缓存。
- **FR-6** 控制面 REST API、配置热更新、管理控制台。
- **FR-7** 可观测性（指标、日志、Trace）与运维友好性。

### 1.2 非目标（Non-Goals）

- 不做模型训练、微调或推理引擎；不替代厂商 SDK 的高级专有能力。
- 不做支付/发票系统；额度只做预充值记账。
- 不做多币种结算；金额统一以微美元（micros）存储。
- 不承诺防御所有提示词注入；护栏只覆盖规则类敏感词与 PII。
- 不做跨区域多活；首期以单 Region 多副本高可用为目标。

### 1.3 设计原则

1. **零阻塞数据面**：EventLoop 上禁止同步 DB、`.block()`、`Thread.sleep`、阻塞锁与同步文件 IO（NFR-1）。
2. **提交点不可逆**：向客户端发出首个内容字节后，禁止重试或切换上游（FR-2.3）。
3. **接口隔离**：模块间只通过 `penstock-common` 的 SPI 协作，运行时由 `penstock-bootstrap` 装配。
4. **状态显式化**：请求、流、熔断、预扣结算都有明确状态机，异常路径同样走状态迁移。
5. **故障显式降级**：每种依赖故障都有确定的降级策略、错误码与指标，不允许静默失败。
6. **可审计与幂等**：预扣、结算、账单写入均幂等；关键路径数据可追溯。

### 1.4 术语

统一术语见 [`GLOSSARY.md`](./GLOSSARY.md)。

---

## 2. 总体架构

M0 已建立 §2.3 的七个后端模块及启动装配，当前运行能力为 WebFlux、健康探针、独立管理端口 Prometheus 和默认拒绝访问的安全边界。模型协议、路由、治理、控制面及存储均尚未实现，工程交付范围见 `09-development-baseline.md`。管理监听默认值见部署手册 §3.5。

### 2.1 系统上下文（C4 Level 1）

```mermaid
flowchart TB
    subgraph Actors["参与者"]
        DEV["接入开发者 / AI Agent"]
        ADMIN["平台管理员 / 租户负责人"]
    end

    PS["Penstock<br/>AI & MCP 统一流量网关"]

    subgraph Ext["外部系统"]
        LLM["LLM 厂商<br/>OpenAI / Anthropic / Gemini / DeepSeek"]
        MCPS["下游 MCP Server"]
        OBS["Prometheus / OTel Collector"]
    end

    DEV -->|"OpenAI / Anthropic / Gemini 协议<br/>MCP JSON-RPC"| PS
    ADMIN -->|"管理控制台 / 管理 API"| PS
    PS -->|"厂商协议"| LLM
    PS -->|"Streamable HTTP / SSE"| MCPS
    PS -->|"指标 / Trace"| OBS
```

### 2.2 模块/容器视图

```mermaid
flowchart TB
    subgraph Bootstrap["penstock-bootstrap（启动入口 · 自动装配 · 可观测性）"]
        direction TB
        subgraph DataPlane["数据面（Reactor Netty EventLoop，全异步）"]
            CORE["penstock-core<br/>Filter Pipeline · 路由 · LB · Fallback · 熔断"]
            PROTO["penstock-protocol<br/>ProtocolCodec · SSE 状态机"]
            GOV["penstock-governance<br/>鉴权 · 限流 · 预扣结算 · 护栏 · 语义缓存"]
            MCP["penstock-mcp<br/>MCP 代理 · JSON-RPC 拦截 · ACL · 审计"]
        end
        subgraph ControlPlane["控制面（独立线程池，允许阻塞 JDBC）"]
            CTRL["penstock-control<br/>/admin/api/v1/** · 配置热更新 · 统计聚合"]
        end
        COMMON["penstock-common<br/>Canonical IR · SPI · 错误码 · DTO"]
        WRITER["旧 Redis 账务设计（ADR-0012 已取代）<br/>LedgerWriter<br/>Redis Stream → PostgreSQL 批量写入"]
    end

    UI["penstock-ui<br/>Vue 3 管理控制台"] --> CTRL
    CORE --> COMMON
    PROTO --> COMMON
    GOV --> COMMON
    MCP --> COMMON
    CTRL --> COMMON
    WRITER --> COMMON

    CORE -. "SPI 实现注入" .-> PROTO
    CORE -. "SPI 实现注入" .-> GOV
    MCP -. "SPI 实现注入" .-> GOV
    GOV -. "EmbeddingGenerator" .-> CORE
    CTRL -. "UpstreamProbe" .-> CORE

    REDIS[("Redis")]
    PG[("PostgreSQL 16 + pgvector")]

    GOV --> REDIS
    CORE --> REDIS
    CTRL --> PG
    CTRL --> REDIS
    WRITER --> REDIS
    WRITER --> PG
    GOV --> PG
    CORE -->|"HTTPS"| UP["LLM 上游"]
    MCP -->|"HTTPS"| MCPS2["MCP Servers"]
```

> 说明：实线表示编译期依赖（仅 `penstock-common`）；虚线表示运行时通过 SPI 接口装配的具体实现，模块之间没有直接编译依赖。

### 2.3 模块职责与依赖规则

| 模块 | 核心包（`io.penstock.*`） | 职责 | 编译期允许依赖 |
| :--- | :--- | :--- | :--- |
| `penstock-common` | `ir`、`spi`、`error`、`dto` | Canonical IR、SPI 接口、统一错误码、公共 DTO | 仅 JDK / 注解库 |
| `penstock-protocol` | `codec.openai`、`codec.anthropic`、`codec.gemini`、`sse` | 请求/响应/流式编解码、`CodecSession` 状态机 | `penstock-common` |
| `penstock-core` | `filter`、`routing`、`upstream`、`fallback`、`breaker` | Filter Pipeline、路由与负载均衡、TTFT/Idle 超时、Fallback、熔断 | `penstock-common` |
| `penstock-governance` | `auth`、`ratelimit`、`quota`、`guardrail`、`cache`、`ledger` | Virtual Key 鉴权、限流、两阶段结算、护栏、语义缓存、账单事件生产 | `penstock-common` |
| `penstock-mcp` | `proxy`、`jsonrpc`、`acl`、`audit` | MCP 会话、JSON-RPC 拦截、命名空间聚合、Tool ACL、审计 | `penstock-common` |
| `penstock-control` | `api`、`service`、`repo`、`event` | 管理 API、配置持久化、版本广播、统计聚合、管理面鉴权 | `penstock-common` |
| `penstock-bootstrap` | `config`、`wiring`、`observability` | Spring Boot 入口、自动装配、健康检查、指标暴露、E2E 测试 | 全部模块 |
| `penstock-ui` | — | 管理控制台 | OpenAPI 契约（非 Maven 模块） |

**铁律**：

- Canonical IR 的唯一定义位置是 `penstock-common`（修正早期草稿中 `penstock-protocol` 重复声明的歧义）。
- 任何模块不得直接依赖其他业务模块的内部实现类；由 `penstock-bootstrap` 通过 Spring 装配 SPI 实现。
- 用 ArchUnit 测试固化依赖规则（见 `07-testing-strategy.md` §3）。

### 2.4 SPI 清单（`penstock-common`）

| SPI | 实现模块 | 消费方 | 说明 |
| :--- | :--- | :--- | :--- |
| `ProtocolCodec` / `ProtocolCodecRegistry` | `penstock-protocol` | `core`、`control`（连通性测试） | 按 `Protocol` 查找编解码器 |
| `VirtualKeyAuthenticator` | `penstock-governance` | `core`、`mcp` | 校验 Key、返回 `AuthPrincipal` |
| `RateLimiter` | `penstock-governance` | `core`、`mcp` | RPM/TPM/工具 QPS 滑动窗口 |
| `QuotaLedger` | `penstock-governance` | `core` | `reserve` / `reconcile` / `emitUsage` |
| `GuardrailEngine` | `penstock-governance` | `core` | 输入扫描、PII 脱敏与还原 |
| `SemanticCache` | `penstock-governance` | `core` | 查询、写入、回放素材 |
| `EmbeddingGenerator` | `penstock-core` | `penstock-governance` | 调用配置的 embedding 逻辑模型生成向量 |
| `ConfigProvider` | `penstock-governance`（L1 缓存） | 所有数据面模块 | 路由、Key、护栏、缓存配置的只读快照 |
| `UsageAuditSink` | `penstock-governance` | `core`、`mcp` | 账单事件与 MCP 审计事件入队 |
| `UpstreamProbe` | `penstock-core` | `control` | 渠道连通性测试（TTFT 探测） |

---

## 3. 数据面请求生命周期

### 3.1 Filter Pipeline 顺序

> 下表为分阶段目标。首条非流式收费链路按 §7.2.1 接入，不使用 Key 缓存或开发入口的 Fallback，结算成功后才返回响应。§3.2–§3.4 的流式时序不构成流式收费授权。

聊天补全类请求（`/v1/chat/completions`、`/v1/messages`、`:generateContent` / `:streamGenerateContent`）按以下顺序执行，任何一步失败即短路并返回入口协议格式的错误（见 `04-api-design.md` §2）：

| 步骤 | Filter | 关键动作 | 失败返回 |
| :---: | :--- | :--- | :--- |
| 1 | `RequestDecodeFilter` | 校验 Content-Type/大小（默认 10MB）；解析 JSON 并经 `ProtocolCodec` 转为 `UnifiedChatRequest`；生成 `requestId`（UUIDv7）、提取/生成 W3C `traceparent` | `400 INVALID_REQUEST` / `413 PAYLOAD_TOO_LARGE` |
| 2 | `AuthFilter` | 按入口协议提取 Key；前缀查 L1 缓存 + 哈希常量时间比对；校验启用/过期/模型白名单/端点权限 | `401` / `403` |
| 3 | `RpmFilter` | RPM 滑动窗口检查并计数（被护栏拦截的请求也计入 RPM） | `429 RPM_LIMIT_EXCEEDED` + `Retry-After` |
| 4 | `GuardrailInputFilter` | AC 敏感词扫描；按策略拦截或告警；PII 占位符替换并保存还原映射 | `400 GUARDRAIL_BLOCKED` |
| 5 | `SemanticCacheFilter` | 判断准入条件；命中则直接回放 SSE/JSON 并短路（计 RPM、不计 TPM/额度，账单 `cost=0`、`cache_hit=true`） | — |
| 6 | `RoutingFilter` | 解析 `Endpoint → LogicalModel → Channel` 候选列表；按策略排序；排除不可用渠道 | `404 MODEL_NOT_FOUND` / `503 UPSTREAM_UNAVAILABLE` |
| 7 | `QuotaReserveFilter` | 计算输入 Token 与预扣上限；单 Lua 原子完成 TPM 窗口检查 + 余额检查 + 预扣 + 写预扣键 | `429 TPM_LIMIT_EXCEEDED` / `402 QUOTA_EXHAUSTED` |
| 8 | `UpstreamInvokeFilter` | 按候选顺序调用上游；执行 TTFT 超时、Chunk Idle 超时、总时长上限、熔断与 Fallback（见 §6） | `503 UPSTREAM_UNAVAILABLE` / `504 UPSTREAM_TIMEOUT` |
| 9 | `ResponseEncodeFilter` | 将上游响应/流经 `CodecSession` 转为 IR 再编码为入口协议；首个内容分片写出即越过提交点 | — |
| 10 | `ReconcileFilter` | 在 `doFinally` 中挂接一次性结算：正常结束 / 上游错误 / 客户端断开统一触发 | — |

> 表中 `QuotaReserveFilter` 的 Redis 预扣键描述及本节的 Redis 账务步骤属于 ADR-0012 前的旧设计，已废止；当前 PostgreSQL 权威账务见 §7.3。

其他端点：

- **`/v1/embeddings`**：跳过 Guardrail 输出还原与语义缓存；TTFT 语义等价于总耗时；提交点 = 向客户端写出首个响应字节。
- **`/v1/models`**：仅 Auth → 从配置快照返回当前 Key 可见的逻辑模型列表，不计额度、不计 RPM（可选配置）。
- **MCP `/mcp/{workspace}`**：见 §9。

### 3.2 流式请求时序（含首字前 Fallback）

> 本图与 §3.3 中的 Redis Lua Reserve/Reconcile 与 Ledger Stream 步骤是 ADR-0012 前的旧 Redis 账务设计，已被取代，不是当前架构。

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant G as Gateway (EventLoop)
    participant R as Redis
    participant U1 as Channel A (OpenAI)
    participant U2 as Channel B (Anthropic)
    participant S as Ledger Stream

    C->>G: POST /v1/messages (stream=true)
    G->>G: Decode → UnifiedChatRequest
    G->>G: Auth (L1) + RPM 滑动窗口
    G->>G: Guardrail 扫描 + PII 脱敏
    G->>G: Semantic Cache 查询（未命中）
    G->>G: 路由选择 → 候选 [A, B]
    G->>R: Lua Reserve（TPM + Balance）
    R-->>G: OK
    G->>U1: Encode 为 OpenAI 协议并发送
    U1-->>G: 429 Too Many Requests（未提交）
    G->>G: 记录失败、熔断计数，firstChunkEmitted=false
    G->>U2: Encode 为 Anthropic 协议并发送
    U2-->>G: 首个内容 Chunk（message_start 不计）
    G->>G: firstChunkEmitted=true，记录 TTFT
    G-->>C: 转码为 Anthropic SSE 写出
    U2-->>G: 后续 Chunk + usage
    G-->>C: 转码 SSE Chunk
    U2-->>G: message_stop
    G-->>C: message_stop / [DONE]
    G->>R: Lua Reconcile（多退少补，幂等）
    G->>S: XADD usage_ledger 事件
```

### 3.3 客户端断流结算时序

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant G as Gateway
    participant U as Upstream
    participant R as Redis
    participant S as Ledger Stream

    C->>G: 已接收部分 SSE
    C--xG: TCP 断开（取消订阅）
    G->>U: cancel 上游订阅并释放 DataBuffer
    G->>G: doFinally → 原子标记 settled，仅执行一次
    G->>G: 用上游 usage 或 JTokkit 估算已下发文本
    G->>R: Lua Reconcile（按实际用量多退少补）
    G->>S: XADD usage_ledger（status=CANCELLED）
```

### 3.4 请求与流生命周期状态机

```mermaid
stateDiagram-v2
    [*] --> RECEIVED
    RECEIVED --> AUTHENTICATED: Auth 通过
    AUTHENTICATED --> ADMITTED: RPM 通过
    ADMITTED --> RESERVED: 护栏/缓存未短路 + Reserve 成功
    ADMITTED --> SHORT_CIRCUITED: 缓存命中 / 护栏拦截
    RESERVED --> ATTEMPTING: 选中候选渠道
    ATTEMPTING --> ATTEMPTING: 可重试失败且未提交且仍有候选
    ATTEMPTING --> COMMITTED: 首个内容分片写出客户端
    ATTEMPTING --> REFUNDED: 候选耗尽 / 不可重试失败
    COMMITTED --> COMPLETED: 正常结束
    COMMITTED --> ABORTED: 上游错误 / 空闲超时 / 总时长超限
    COMMITTED --> CANCELLED: 客户端断开
    COMPLETED --> SETTLED
    ABORTED --> SETTLED
    CANCELLED --> SETTLED
    REFUNDED --> [*]
    SETTLED --> [*]
    SHORT_CIRCUITED --> [*]
```

> 上图为已被 ADR-0012 取代的旧 Redis 账务状态机，非当前实现。旧释义：`SETTLED` 表示已执行 Reconcile Lua 并生成账单事件；`REFUNDED` 表示全额退还预扣并生成失败账单事件（`cost=0`）。

### 3.5 提交点（Commit Point）与重试边界

> 下表只讨论允许重试的传输。收费路径还受 §6.5 的单次调用约束，即使尚未向客户端写出字节也不能重新派发。

| 场景 | 提交点定义 | 提交前可重试 | 提交后行为 |
| :--- | :--- | :--- | :--- |
| 流式响应 | 首个**有效内容分片**被写入客户端连接 | 是（408 / 429 / 5xx / 连接错误 / TTFT 超时 / 提交前 Idle 超时） | 禁止重试；错误透传或按协议发出错误事件；结算已下发用量 |
| 非流式响应 | 首个响应字节被写入客户端（网关需完整解码并转码后再写出，因此上游中途失败仍可重试） | 是（同上，且包含上游响应体读取中途失败） | 禁止重试；已写出部分无法撤回 |
| Embeddings | 首个响应字节写出 | 是 | 同上 |

**“有效内容分片”判定**：上游返回的、可能改变客户端可见内容的 IR 分片——包括非空文本增量、非空思考链增量、工具调用增量；协议层的角色声明、`message_start`、心跳注释、仅含 `usage` 的分片不计入。若上游整个流没有任何内容分片即结束，TTFT 取流结束时刻并记 `content_empty` 指标。

**非可重试错误**：上游 `400 / 401 / 403 / 404 / 422`（请求或凭证问题，切换渠道无意义）——直接按入口协议返回，不触发 Fallback，不计入熔断失败率（`401/403` 额外记录 `channel_auth_error` 指标并告警，用于发现失效的渠道 Key）。

---

## 4. 并发、线程与背压模型

| 线程池 / 调度器 | 用途 | 约束 |
| :--- | :--- | :--- |
| Reactor Netty EventLoop（`reactor.netty.ioWorkerCount`，默认 = CPU 核数） | 所有数据面 IO、编解码、流转换 | 严禁阻塞调用；单次操作保持在毫秒级 |
| `penstock-tokenizer`（有界并行调度器，线程数 = CPU 核数） | JTokkit 计数与估算（CPU 密集） | 通过 `subscribeOn` 切入；有界队列满时拒绝并降级为字符估算（`chars/4`），记录指标 |
| `penstock-control-db`（虚拟线程执行器，固定并发上限） | 控制面阻塞 JDBC（jOOQ/MyBatis）与配置加载 | 与 EventLoop 完全隔离；通过 `Mono.fromCallable(...).subscribeOn(...)` 桥接 |
| `penstock-embedding`（WebClient，共享 EventLoop） | 语义缓存 embedding 调用 | 超时 800ms，失败 fail-open 跳过缓存 |
| 旧 Redis 账务设计（ADR-0012 已取代）：`LedgerWriter`（独立消费线程） | Redis Stream `XREADGROUP` → PostgreSQL 批量写入 | 批量 500 条或 200ms；失败重试 + `XAUTOCLAIM` 认领 |

**背压**：上游 `Flux<DataBuffer>` → 解析 → IR 分片 → 编码 → 客户端，全链路使用 Reactor 请求信号传播；客户端变慢时自然反压到上游连接，不引入无界缓冲。唯一的有界队列是账单/审计事件缓冲（见 §7.6）。

**内存与堆外**：

- 所有 `Flux<DataBuffer>` 转换使用 `flatMap`/`map` 时必须在异常与取消路径释放；推荐使用 `DataBufferUtils.join` 与 `handle`/`doOnDiscard`，并启用 `-Dio.netty.leakDetection.level=paranoid` 做测试验证（NFR-2）。
- 单条 SSE 行长度上限 1MB；单请求体上限 10MB；超限返回 `413`。
- 流式转换不缓存整条响应；仅 `CodecSession` 维护轻量索引状态与累计用量计数器。

---

## 5. 协议层：Canonical IR 与流式状态机

### 5.1 Canonical IR（位于 `penstock-common`）

MVP 首个增量已定义 `common.chat` 中的 `ChatRequest`、`ChatMessage`、`ChatResponse`、`Usage` 与密封增量事件 `ChatEvent`，以及 `common.protocol` 的传输无关 `ProtocolCodec`、`StreamDecoder`、`StreamEncoder`、`SseEvent` 与 `CapabilityProfile`。当前契约仅覆盖文本、system/user/assistant 消息、流式、temperature、top_p、max_tokens、最多 4 个停止词与可选的上游 usage。工具、图片、结构化输出和思考字段在当前能力声明中均为不支持，协议适配器必须显式拒绝关键能力，不得静默转成文本。缺失 usage 保持 unknown，不视为零用量。

公共异步边界使用 JDK `Flow.Publisher`，common 不引入 Reactor、Spring 或厂商 JSON 类型。`ChatCompletionAttempt` 表示固定渠道的单次非流式调用，禁止内部重试与 Fallback，供持久账务编排使用，不能以普通开发网关替代该契约。`CallMetadata` 将网关生成的请求 ID 与校验后的 traceparent 显式附着于 `ChatRequest`，不依赖 Reactor Context 自动跨越 JDK Flow 桥接，也不把关联 ID 当作计费幂等键。每次上游尝试创建独立解码会话，`Done` 表示明确的协议结束标记，不能用传输断开代替。请求集合防御性复制并校验边界，包含正文的诊断字符串仅保留长度。下列更完整 IR 与响应式示例仍是后续能力设计，当前可执行契约以源码为准。

```java
// 示意，最终以代码为准
public record UnifiedChatRequest(
    String model,
    List<UnifiedMessage> messages,
    List<UnifiedTool> tools,
    ToolChoice toolChoice,
    Double temperature,
    Double topP,
    Integer maxTokens,
    List<String> stop,
    ResponseFormat responseFormat,
    boolean stream,
    Map<String, Object> extraParams
) {}

public sealed interface ContentPart permits TextPart, ImagePart, ThinkingPart, ToolUsePart, ToolResultPart {}

public record UnifiedStreamChunk(
    String id,
    String deltaText,            // 文本增量
    String deltaReasoning,       // 思考链增量
    List<ToolCallDelta> toolCallDeltas,
    FinishReason finishReason,   // 可为 null
    Usage usage,                 // 可为 null；通常仅在末帧出现
    boolean firstVisible          // 是否构成客户端可见的首个内容
) {}

public record Usage(long inputTokens, long outputTokens, Long cachedInputTokens) {}
```

设计约束：

- IR 只使用 Java 21 `record` / `sealed interface`，不携带任何厂商私有 JSON 结构。
- 厂商专有字段（如 OpenAI `logprobs`、Anthropic `cache_control`）通过 `extraParams` 透传；目标协议不支持时按 §5.5 处理。
- `UnifiedStreamChunk` 是**增量**语义，不含累计文本；`CodecSession` 负责把厂商的累计/增量差异归一化。

### 5.2 `ProtocolCodec` SPI

首个实现位于 `io.penstock.protocol.codec`，使用 Jackson 3，仅依赖 common、JSpecify 与 JSON 库。覆盖 OpenAI ↔ Anthropic 文本请求、响应和 SSE，拒绝重复 JSON key、深度超过 64、正文超过 10MB 与事件超过 1MB。当前转换限制如下。

| 能力 | 当前行为 |
| --- | --- |
| system 文本 | 保留顺序，目标 Anthropic 时仅支持对话之前的 system 消息，中途 system 显式拒绝 |
| temperature | OpenAI 输入允许 0–2，Anthropic 仅支持 0–1，跨协议无法保留时拒绝 |
| stop / stop_sequences | 最多 4 条，每条最多 256 字符，结束原因 stop_sequence 与 end_turn 归一为 STOP |
| 流式 usage | 仅透传完整、非负且不回退的真实累计计数，缺失保持 unknown。Anthropic message_start 尚未知计数时省略未知 usage，最终 message_delta 补已知计数，因此不承诺该场景完全符合严格的原生 SDK schema |
| 高级字段 | 图片、工具、思考与结构化输出尚未实现，明确返回 UNSUPPORTED_CONVERSION |

当前异步传输位于 core，通过 common SPI 调用 codec。路由为启动时不可变快照与有界的顺序 Fallback，连接池默认 128、等待队列 256，最多 3 次上游尝试。首个可见文本前最多暂存 32 个元数据事件，空文本不累积。首字等待不被角色或 usage 事件延长，空闲与总时长超时独立，取消向上游传播，发出首个内容事件后不再 Fallback。SSE 字节分帧与缓冲释放使用 Spring WebFlux 的有界实现。固定收费传输通过 `singleAttempt(modelName, channelId)` 获取 `ChatCompletionAttempt`，拒绝流式和不匹配模型，固定一次渠道请求，关闭 Reactor Netty 自动连接重试。429、5xx、连接中断与超时均不切换渠道或重发。该能力是非流式收费 HTTP 唯一允许的传输。加权路由、熔断和生产计费仍待后续增量。受控开发 HTTP 入口默认关闭，显式启用时使用独立请求头 Key，不创建租户账务。下列 SPI 示例描述后续完整模型，当前签名以 common 源码为准。

```java
public interface ProtocolCodec {
    Protocol protocol();
    EncodedRequest encodeRequest(UnifiedChatRequest request, ChannelEndpoint channel);
    Mono<UnifiedChatResponse> decodeResponse(byte[] body, ProtocolContext ctx);
    Flux<UnifiedStreamChunk> decodeStream(Flux<DataBuffer> upstream, CodecSession session);
    Flux<DataBuffer> encodeStream(Flux<UnifiedStreamChunk> chunks, CodecSession session);
    Mono<byte[]> encodeResponse(UnifiedChatResponse response, ProtocolContext ctx);
    Mono<byte[]> encodeError(GatewayError error, ProtocolContext ctx);
    long estimateInputTokens(UnifiedChatRequest request);
}
```

- `ProtocolContext` 保存入口协议、请求 ID、模型名、是否流式、目标协议等元数据。
- `CodecSession` 每次上游尝试创建新实例，状态不跨尝试复用；包含：上游流/消息 ID、`toolCallIndex ↔ providerIndex` 映射、`contentBlockIndex` 映射、累计 usage、是否已发送 role 等。
- 流式编码必须遵守目标协议的 SSE 事件序列（见 §5.4）。

### 5.3 字段映射矩阵

| IR 概念 | OpenAI | Anthropic | Gemini |
| :--- | :--- | :--- | :--- |
| System 提示 | `messages[role=system]`（可多条，合并时保序） | 顶层 `system` 字段（多条 system 合并为数组块） | `systemInstruction.parts` |
| 用户消息 | `role=user` + `content`（字符串或 parts） | `role=user` + `content[]` | `contents[role=user].parts[]` |
| 助手消息 | `role=assistant` | `role=assistant` | `contents[role=model].parts[]` |
| 工具定义 | `tools[].function{name,description,parameters}` | `tools[]{name,description,input_schema}` | `tools[].functionDeclarations[]` |
| 工具调用（助手） | `tool_calls[]{id,function.name,arguments(JSON 字符串)}` | `content[]{type=tool_use,id,name,input(JSON 对象)}` | `parts[]{functionCall{name,args}}` |
| 工具结果 | `role=tool,tool_call_id,content` | `content[]{type=tool_result,tool_use_id,content}` | `parts[]{functionResponse{name,response}}` |
| 图片输入 | `content[]{type=image_url,image_url.url}`（URL 或 data URL） | `content[]{type=image,source{type=base64/url,...}}` | `parts[]{inlineData{mimeType,data}}` 或 `fileData` |
| 思考链 | `delta.reasoning_content` / `message.reasoning_content`（DeepSeek 等） | `content[]{type=thinking,thinking}` | `parts[]{text,thought=true}` |
| `temperature` / `top_p` | 同名 | 同名 | `generationConfig.temperature` / `topP` |
| 输出上限 | `max_tokens`（可选） | `max_tokens`（**必填**，缺失时取逻辑模型默认值） | `generationConfig.maxOutputTokens` |
| 停止词 | `stop`（字符串或数组） | `stop_sequences`（数组） | `generationConfig.stopSequences` |
| `tool_choice` | `auto` / `required` / `none` / `{type:function,...}` | `auto` / `any` / `none` / `{type:tool,name}` | `AUTO` / `ANY` / `NONE` / `{allowedFunctionNames}` |
| 结构化输出 | `response_format{type=json_object/json_schema}` | 无原生等价（降级：丢弃并告警） | `responseMimeType=application/json` + `responseSchema`（尽力映射） |
| 结束原因 | `stop` / `length` / `tool_calls` / `content_filter` | `end_turn` / `max_tokens` / `tool_use` / `stop_sequence` / `refusal` | `STOP` / `MAX_TOKENS` / `SAFETY` / `RECITATION` / `OTHER` |
| 用量 | `usage{prompt_tokens,completion_tokens}` | `usage{input_tokens,output_tokens}`（`message_start` 含输入，`message_delta` 含输出） | `usageMetadata{promptTokenCount,candidatesTokenCount}` |
| 流式结束 | `data: [DONE]` | `message_stop` 事件 | 流自然结束（无 `[DONE]`） |
| 流式端点 | `POST /v1/chat/completions` + `stream=true` | `POST /v1/messages` + `stream=true` | `POST /v1beta/models/{model}:streamGenerateContent?alt=sse` |

**映射规则**：

1. **必填补齐**：目标协议必填而 IR 缺失的字段使用逻辑模型配置的默认值（如 Anthropic `max_tokens`）；若请求值超过逻辑模型 `max_output_tokens`，在 Filter 1 直接返回 `400 INVALID_REQUEST`。
2. **工具 ID**：目标协议要求工具调用 ID 时（Anthropic `tool_use.id`），若上游未提供则按 `call_<sessionId>_<index>` 生成，并在同一响应内的工具结果映射中保持一致。
3. **流式工具参数**：OpenAI 的 `arguments` 是分片字符串拼接；Anthropic 是 `input_json_delta` 分片；Gemini 的 `functionCall.args` 为完整对象。`CodecSession` 在编码为 OpenAI 时把对象序列化后按分片输出，在编码为 Anthropic/Gemini 时按目标格式输出。
4. **用量缺失**：OpenAI 流式默认不返回 usage；当入口或上游为 OpenAI 且需要用量时，网关在转发给 OpenAI 上游的请求中注入 `stream_options: {"include_usage": true}`（上游不支持该字段返回 400 时自动移除并重试一次该渠道，记指标）。
5. **系统提示合并**：多条 system 消息按顺序合并；Anthropic 的 `system` 数组块与 OpenAI 多条 system 互转保持语义一致。

### 5.4 SSE 状态机

```mermaid
stateDiagram-v2
    [*] --> INIT
    INIT --> OPEN: 收到上游首个事件
    OPEN --> CONTENT: 文本/思考/工具增量
    CONTENT --> CONTENT: 后续增量
    CONTENT --> FINISH: 收到结束事件/结束原因
    OPEN --> FINISH: 空响应直接结束
    FINISH --> CLOSED: 已发出 usage + 结束标记
    OPEN --> ERROR: 上游错误事件
    CONTENT --> ERROR: 上游错误 / Idle 超时 / 总时长超限
    ERROR --> CLOSED: 按协议发出错误事件（若可能）
```

- 编码到 OpenAI：`data: {chunk}\n\n`，结束时 `data: [DONE]\n\n`。
- 编码到 Anthropic：严格事件顺序 `message_start → content_block_start → content_block_delta* → content_block_stop → message_delta → message_stop`；文本/思考/工具调用各自独立 block index。
- 编码到 Gemini：每个分片为一条 `data: {GenerateContentResponse}\n\n`，末帧带 `finishReason` 与 `usageMetadata`。
- **心跳**：向客户端每 15 秒无数据时发送 SSE 注释行 `: ping\n\n`（不改变协议事件序列），防止中间代理空闲断连。
- **结束标记**：正常完成时目标协议的结束语义必须完整（`[DONE]` / `message_stop` / 自然结束）；上游在提交后出错时，尽量按目标协议发出错误事件（OpenAI 无标准流内错误，直接结束流并在响应头已发的情况下记日志与指标；Anthropic 可发 `error` 事件）。

### 5.5 不支持字段与能力降级策略

| 情况 | 策略 |
| :--- | :--- |
| 源协议字段在目标协议无等价能力（如 `logprobs`、`response_format=json_object` → Anthropic） | 丢弃该字段，记录 `penstock_protocol_field_dropped_total{field}` 指标与 debug 日志；不影响主流程 |
| 源协议字段语义关键且无法丢弃（如多模态输入发往纯文本模型） | 返回 `400 UNSUPPORTED_CONVERSION` |
| 上游返回 400 且疑似因注入字段导致 | 仅对 `stream_options` 自动降级重试一次；其他情况透传 `UPSTREAM_REJECTED` |
| 协议转换内部异常 | 不重试、不提交；返回 `502 PROTOCOL_CONVERSION_ERROR` 并记录完整上下文日志（脱敏） |

### 5.6 协议能力声明与协商

兼容性以具体能力声明为准，不以“支持某协议”作为无损转换承诺。每个逻辑模型/渠道组合应暴露静态 `CapabilityProfile`，至少包含文本、图片输入、工具调用、并行工具、结构化输出、思考字段、usage 可信度、流式支持和最大上下文/输出限制。

| 级别 | 含义 | 运行时行为 |
| :--- | :--- | :--- |
| `NATIVE` | 语义与目标能力一致 | 正常转换 |
| `MAPPED` | 可映射但有已知语义差异 | 转换，并在管理面能力说明中列明差异 |
| `DROPPED` | 非关键字段可丢弃 | 丢弃并增加有界标签指标；响应中不伪造该能力 |
| `UNSUPPORTED` | 关键能力无法保留 | 在发起上游调用前返回 `UNSUPPORTED_CONVERSION` |

在路由前，入口请求的必需能力集合必须与候选渠道的 `CapabilityProfile` 做交集校验。候选渠道不满足关键能力时直接排除，避免先预扣再发现无法转换。工具调用需要区分声明、调用增量、并行调用与工具结果，不能只用单一 `tool_call=true` 标志概括。契约测试按入口协议 × 上游协议 × 能力级别生成并验证。

---

## 6. 路由与高可用

### 6.1 四层元数据模型

```mermaid
erDiagram
    ROUTING_CATEGORY ||--o{ ROUTING_ENDPOINT : has
    ROUTING_CATEGORY ||--o{ LOGICAL_MODEL : has
    LOGICAL_MODEL }o--o{ ROUTING_ENDPOINT : exposed_on
    LOGICAL_MODEL ||--o{ UPSTREAM_CHANNEL : routes_to
```

- `Category`：`chat` / `embedding` / `mcp`。
- `Endpoint`：`protocol + path`，如 `ANTHROPIC + /v1/messages`。
- `LogicalModel`：对外模型名（别名），绑定路由策略、默认输出上限、语义缓存配置。
- `Channel`：上游物理渠道，含 `provider`、`baseUrl`、加密 `apiKey`、`physicalModel`、输入/输出单价、`weight`、`priority`、`ttftTimeoutMs`、`idleTimeoutMs`、`enabled`。

路由解析：入口 `(protocol, path, model)` → 找到启用的 `LogicalModel` → 校验模型白名单 → 取该模型下启用的 `Channel` 候选集合。找不到模型返回 `404 MODEL_NOT_FOUND`；Key 不允许返回 `403 PERMISSION_DENIED`；无可用渠道返回 `503 UPSTREAM_UNAVAILABLE`。

### 6.2 选择算法

候选先按 `priority` 升序分组（数值越小优先级越高），同组内按策略排序/选择；Fallback 时先耗尽高优先级组再进入下一组。

| 策略 | 算法 | 说明 |
| :--- | :--- | :--- |
| `WEIGHTED_RR` | 平滑加权轮询（Nginx SWRR）：每个渠道维护 `currentWeight`，每次选择后 `currentWeight += weight`，选中者 `currentWeight -= totalWeight` | 状态存于节点本地 `AtomicReference` 快照，无分布式协调；重启后自然重置 |
| `COST_FIRST` | 估算成本 `costScore = inputPrice × avgInputTokens + outputPrice × avgOutputTokens`，升序；同分时按延迟 EMA 升序，再按权重轮询 | `avgInputTokens/avgOutputTokens` 取该逻辑模型最近 15 分钟滚动 EMA，冷启动默认 1000/500 |
| `LATENCY_EMA` | `ema = α × sample + (1 - α) × ema`，α = 0.2；`sample` 为 TTFT（流式）或总耗时（非流式）；选 EMA 最小者 | 无样本渠道使用初始值 1000ms；样本数 < 5 时该渠道降权（权重 × 0.2），避免误选冷启动渠道 |

**健康过滤**：`enabled=false`、熔断器 `OPEN`、本请求已尝试过的渠道从候选中剔除。`HALF_OPEN` 渠道允许被选中用于探测（受 `permittedNumberOfCallsInHalfOpenState` 限制）。

### 6.3 熔断状态机（渠道级）

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN: 滑动窗口内调用数 ≥ 10 且失败率 ≥ 50%
    OPEN --> HALF_OPEN: 等待 30s 后
    HALF_OPEN --> CLOSED: 连续 3 次探测成功
    HALF_OPEN --> OPEN: 任一探测失败
```

- 实现：Resilience4j `ReactiveCircuitBreaker`，每个 `channelId` 一个实例；计数型滑动窗口 20 次。
- **计入失败**：连接错误、读超时、TTFT 超时、提交前 Idle 超时、上游 5xx、上游 429。
- **不计入失败**：客户端取消、请求方 4xx、上游 400/401/403/404/422（但记录对应指标）。
- 熔断状态导出为 `penstock_circuit_state{channel_id}` 指标（0=CLOSED, 1=HALF_OPEN, 2=OPEN），控制面展示并用于大盘告警。

### 6.4 双超时模型与总时长上限

| 超时 | 默认值 | 作用范围 | 触发后 |
| :--- | :--- | :--- | :--- |
| 上游连接超时 | 3000ms | TCP/TLS 建连 | 提交前：可重试/降级；计入熔断 |
| TTFT 超时 | 5000ms（渠道可配） | 请求发出 → 首个有效内容分片（或非流式完整响应） | 提交前：取消上游、Fallback；计入熔断 |
| Chunk Idle 超时 | 15000ms（渠道可配） | 相邻两个上游事件之间 | 提交前：Fallback；提交后：中止流、按已下发用量结算、发出协议错误事件（若可能） |
| 总时长上限 | 300000ms | 整个请求生命周期（含所有尝试） | 提交前：失败并全额退还；提交后：中止流并结算 |

实现要点：使用 `Flux.switchOnFirst` 在首个元素到达前应用 TTFT 超时，之后切换为 `timeout(idleTimeout)` 实现 Idle 超时；整体使用 `Mono.timeout(maxDuration)` 与 Reactor 的取消传播确保上游连接被释放。

### 6.5 Fallback 与重试预算

**先判断执行模式，再判断响应提交点**（FR-2.3、FR-3.5、NFR-3）。§6.2–§6.4 的候选切换仅适用于允许 Fallback 的路径。

| 路径 | 上游返回 429，客户端尚未收到内容 | 后续处理 |
| --- | --- | --- |
| 未计费开发入口 | 在总时长和尝试次数预算内，可顺序切换到下一候选，按目标协议重新编码 | 写出有效内容后不再切换。没有预扣或退款 |
| 内部非流式收费 | 固定渠道只尝试一次。禁止传输层自动重试、换 Key、换渠道或重订阅整个调用 | 已 `DISPATCHED` 且无最终证据时按 §7.3 转 `UNKNOWN`，保留冻结额。清理失败交给恢复流程 |

同租户、同请求号不能重新获得派发权。后续若要让收费请求在派发后切换渠道，须先用独立 ADR 解决多次执行的用量证据、价格绑定与故障恢复。现有 [ADR-0016](./adr/0016-nonstreaming-billed-coordination.md) 未覆盖该能力。

### 6.6 模型目录、路由预览与真实探测

**阶段 B 已实现：[管理员只读目录](./04-api-design.md#53-资源与端点概览)**（FR-2.1、FR-6.1、FR-6.4）。按 [ADR-0019](./adr/0019-billed-http-boundary.md)，bootstrap 只在管理 API 启用时从可选的 `DevelopmentGatewayProperties` Bean 一次性投影 `penstock.gateway.models`。没有网关 Bean 时目录为空，不能单独绑定未生效的配置。control 只持有不可变的模型名、输出上限、渠道计数、渠道标识、所属模型和协议，不接触网关实现、地址或凭据。沿用每个网关最多 128 个模型、每模型最多 16 个渠道的边界；单次最多返回 100 项。

以 URL 安全的名称编码定位模型，以模型和模型内渠道标识的组合定位渠道，按名称和标识稳定排序。目录只说明启动配置，不表示调用权限、实际选路、健康或计费状态。查询不访问上游或存储，不消耗限额、推进轮询或预扣。暂不提供配置写入、动态发布或完整四层元数据管理。

**阶段 B–C 提案**，另关联 FR-2.5、FR-3.1。参考[中转站对照](./08-reference-projects.md#21-本轮核对的六个项目)。下列三种操作与上述管理目录不同。

| 操作 | 后端如何判断 | 有哪些限制 |
| --- | --- | --- |
| Key 能看到什么 | 持久鉴权后，取模型白名单、协议允许的入口、已启用且有有效静态绑定的逻辑模型的交集，按别名去重 | 空白名单返回空集。临时熔断不删目录项。实际调用重新鉴权并检查请求能力和可用性 |
| 为什么会选这组渠道 | 管理员选定配置版本、入口、逻辑模型、流式标志和所需能力。复用实际选路的纯筛选逻辑，按禁用、能力不符、健康状态等给出首个排除原因 | 不接收正文或明文 Key，不发网络请求、不计限额、不预扣、不占半开探测名额、不推进轮询。缺少健康数据标为未知 |
| 这条渠道现在能否工作 | 管理员单独触发，后端从已保存渠道读取地址与凭据，以固定小样本只测试选定模型、协议和模式 | 限制并发、输出和时长，禁止重定向与回退。可能产生供应商费用，单列操作审计，不使用租户 Key。成功只证明本次组合 |

预览最多检查一个 `GatewayModel` 的渠道集合（当前上限 16）。展示配置版本、观察时间与各优先级组，同组只展示策略及参数。静态预览无法保证下一次轮询结果，也不能代替 `ChatCompletionAttempt.validate` 的实际编码校验。模型别名歧义应在配置校验阶段拒绝。收费模式只展示绑定的固定渠道，不能从开发候选推导收费备选。

例如未计费模型 `chat-demo` 下，A、B 的 `priority=10`，权重分别为 3、1，C 的 `priority=20`。先选 A/B 组，C 的权重再高也不能提前入选。若 B 不支持所需能力，预览显示 A 可选、B 被排除、C 备用。若在预览后禁用 A，实际请求按新快照重新筛选，历史预览不能充当调用授权。

### 6.7 长流并发与渠道冷却

阶段 E–F 候选，关联 FR-2.4、FR-2.6、NFR-2。先测每节点在途流数、连接池等待时间和取消后回收耗时。只有观察到资源争用才增加以下控制，暂不新增 Redis 键、默认阈值或分布式并发保证。

- **并发占用**。首轮仅评估节点内的租户和渠道两级许可。非阻塞获取，不排队。租户许可覆盖整个请求，渠道许可仅覆盖单次传输。第二级失败立即归还不再使用的许可。完成、异常、超时和取消都走幂等清理，切换前释放上一渠道。每节点上限会随副本数放大。
- **渠道冷却**。本地 RPM/TPM 拒绝不影响渠道。上游明确限速时，评估在有界时间内跳过该渠道，合法 `Retry-After` 只能在运维上限内生效；缺失或非法时沿用现有熔断策略。冷却与熔断任一未解除均不可正常选用，冷却到期不能绕过半开探测。401/403 走凭据告警。所有变化仅影响后续选路，不重发收费请求。

---

## 7. 治理层：鉴权、限流与两阶段计费

### 7.1 Virtual Key 体系

ADR-0015 的独立实现位于 `penstock-governance`，V5 迁移建立 `identity` 命名空间，仅在显式开启收费入口时用于模型调用鉴权。开发入口仍使用未计费开发 Key。

- 格式使用 `sk-pen-<16 位小写十六进制随机前缀>_<64 位小写十六进制随机密钥>`，分别由 8 字节和 32 字节 SecureRandom 生成。明文只在创建结果返回，数据库不支持找回。
- 摘要存储为 SHA-256(完整 Key 的 UTF-8 字节 + pepper 字节)，pepper 长度 32–1024 字节，仅从构造参数注入并防御性复制。校验采用 MessageDigest.isEqual。
- 每次直接按前缀查询 PostgreSQL，不加入缓存，先比较摘要，再验证禁用、数据库时间过期、租户暂停及模型/协议白名单。空白名单默认拒绝。model 为空仅供列表查询返回权限集合，入口必须过滤模型。
- 管理创建、版本化禁用和租户暂停/恢复与只追加审计同事务。创建每次订阅生成新 Key，不承诺创建幂等，响应丢失无法再次返回同一明文。查询、轮换和控制面授权待后续实现。
- 运行账号只有凭据查询函数权限，操作账号只有管理函数权限，不直接读取摘要表或写身份表。鉴权与管理数据库调用超时为 5 秒，异常拒绝放行。无效凭据和驱动错误不泄漏 SQL、摘要或明文。
- **入口协议取 Key 方式**：OpenAI `Authorization: Bearer`；Anthropic `x-api-key`；Gemini `x-goog-api-key` 或查询参数 `key`。
- **上游 Key 保护**：渠道 API Key 以 AES-256-GCM 信封加密存储（`api_key_ciphertext` + `api_key_kid`），主密钥来自环境变量/KMS；任何 API、日志、错误响应都不返回明文；客户端请求中的 Authorization **禁止**透传给上游。

### 7.2 分布式双维限流（RPM / TPM）

ADR-0017 的当前组件只实现每 Key 的独立 RPM 与 TPM，按 §7.2.2 接入可选非流式收费入口。下面的实际限流约束覆盖本节旧秒桶边界和可选 fail-open 草案。

- 每个 `(tenantId, keyId, rpm/tpm)` 一个 Redis Hash，使用 Redis TIME 的秒字段。为避免滚动 60 秒窗口提前放行，保留 now-60 到 now 最多 61 桶，起始秒加 61 秒时过期，最多多限制约一秒。成功准入刷新 120 秒 TTL，拒绝不计数或刷新 TTL。
- RPM 每次准入增加 1，TPM 按可信预留 Token 数增加，后续账务失败、取消或用量低于预留不退款。两个步骤独立原子执行，与 PostgreSQL 财务事务没有跨库原子保证。
- `RateLimitDecision` 返回 allowed 与 retryAfterSeconds。拒绝时累计释放桶直到足以容纳本次请求，重试建议为 1–61 秒。单次 Token 大于限额需要缩小请求，单纯等待不会解决。
- 每维限额与增量最多 1,000,000,000,000，零限额拒绝。损坏、未来桶或超过 61 字段的状态拒绝放行，不自动覆盖。Redis 不可用、超时和非法响应返回安全依赖错误，当前组件不提供 fail-open。
- 连接由装配层提供并关闭，必须禁用自动重连、防止未完成命令重放，队列上限 256，断连拒绝新命令，调用超时 2 秒且不重试。下列工具限流与过滤器编排仍待实现。
- 后续 HTTP 编排将拒绝结果分别映射为 `429 RPM_LIMIT_EXCEEDED` 或 `429 TPM_LIMIT_EXCEEDED` 并设置 Retry-After，当前组件仅返回准入结果。MCP 工具 QPS 仍为后续设计，尚不支持任意 scope 或 1 秒窗口。
- Redis 失败时当前组件固定拒绝，返回 `503 DEPENDENCY_UNAVAILABLE`，不提供跳过限流配置。Redis 重启或数据丢失可能缩短限流窗口，账务权威仍在 PostgreSQL。

#### 7.2.1 可信限额如何接入收费编排

阶段 A 已实现内部非流式接入，关联 FR-3.1、FR-3.3、FR-3.4、FR-3.7。`BilledCompletionService` 每次订阅持久鉴权一次，复用鉴权结果调用 `RedisRateLimiter`，数据库在 `prepare` 和 `dispatch` 复查权限。可选收费 HTTP 入口返回本地限流的 `Retry-After`，不开放流式收费或动态策略发布。

1. **确定身份与限额**。用鉴权结果中的 `(tenantId, keyId)` 查服务端 `KeyRatePolicies` 只读快照（最多 4096 条）。首期按 Key 明确配置 RPM/TPM，沿用 §7.2 范围。无匹配、重复、越界或策略读取失败时拒绝，禁止回落到无限额度。请求头、模型别名和客户端分组不能提供或抬高限额。
2. **先检查 RPM**。通过后取得固定 `CompletionBillingRoute`。检查输出上限和目标编码能力。渠道、价格版本及输入输出单价在构造路由时校验，缺价拒绝，显式零价允许。校验失败不进入 TPM 或预扣。
3. **统一预留口径**。按 `inputTokenLimit + request.maxTokens()` 做 TPM 准入，随后将同一对计数分别传给 PostgreSQL 预扣。两个 Redis 操作各自原子，已准入的窗口用量不因下游失败而补偿。不得把限额检查包进数据库事务。
4. **固定价格与派发**。`prepare` 绑定渠道、价格版本与单价，后续变价不重算在途请求。`dispatch` 成功提交后才允许单次传输。最终证据、结算和未知状态沿用 §7.3；开发入口保持未计费。

#### 7.2.2 收费入口的模块边界

[ADR-0019](./adr/0019-billed-http-boundary.md) 定义 `BilledChatCompletion` SPI。`BilledChatRoutes` 仅接受业务端口的两个非流式文本 POST，单次订阅、传递取消。`BilledGatewayConfiguration` 复用 `penstock.gateway.models` 启动快照，每模型恰好一个渠道，按模型与渠道精确绑定 `penstock.billing.prices`，由 `singleAttempt` 创建无重试传输。运行角色及资源上限见[运维 §3.12](./06-deployment-operations.md#312-非流式收费入口)。core 负责解析协议、校验单个收费请求号及输出安全错误，bootstrap 将 JDK Flow 边界适配到 governance，后者保留身份校验和事务所有权。`GatewayException` 可携带本地 RPM/TPM 等待秒数，不包含存储异常、凭据或上游响应。收费请求号不是追踪 ID，冲突不回放、不重发。详见 [API 契约](./04-api-design.md#收费请求契约)。

### 7.3 持久预扣与结算状态机

本节到 §7.6 的原 Redis 账务设计已被 Accepted 的 ADR-0012 取代，以下旧状态图、Reserve/Reconcile 伪代码及旧指标仅供理解历史方案，已废止，不能作为收费实现依据。当前组件使用 PostgreSQL `billing.account`、`billing.request`、`billing.checkpoint`、`billing.credit` 和 `billing.event`，通过 R2DBC 调用数据库事务函数，不依赖 Redis 保存财务事实。开发调用入口仍未接入账务。

当前状态为 `RESERVED → DISPATCHED → EVIDENCED → SETTLED`。未调用上游的 RESERVED 可 RELEASED，调用结果不确定的请求进入 UNKNOWN 并保留冻结额。内部恢复扫描（`billing.recover`，仅人工操作角色可执行，当前未自动装配，周期调度与告警待交付）只释放未 DISPATCHED 的请求、结算完整最终证据或冻结不确定请求，不删除恢复依据。DISPATCH 操作只能成功一次，重试冲突不能解释为允许再次调用上游。

同租户账户锁保护余额、冻结额与追加事件的原子一致性。预扣检查 `balance_micros - held_micros`，结算仅使用不可变价格和已持久化的最终计数。累计用量最多 4096 个连续检查点，不回退、不补零、不超过已冻结的输入与输出上限。超出上限的真实用量需进入不确定处理，当前不会自动负余额扣费。每次事务要求主库、fsync、full_page_writes 和 synchronous_commit=on。完整边界、脚本位置及实测范围见数据模型 §2.0 和运维 §3.7。

ADR-0016 的 `BilledCompletionService` 将持久鉴权、V6 调用绑定、固定渠道 `ChatCompletionAttempt` 和结算串联为内部非流式组件。prepare 同事务保存租户、请求号、订阅所有者、Key 版本、协议、模型、渠道及价格版本，dispatch 在账户锁内重新校验凭据。相同请求号不再次调用上游，不同订阅不能清理在途所有者的请求。输入按配置 Token 上限预扣，完整 usage 必须在上限内，最终检查点与结算完成后才返回响应。上游异常、取消或缺失 usage 保留不确定冻结额，清理失败由过期恢复兜底（内部恢复方法，未自动装配周期调度）。非流式 HTTP 由 `penstock.gateway.billed-enabled` 显式开启，默认关闭，与开发模式互斥。

以下是已被 ADR-0012 取代的旧 Redis 状态图，仅作历史记录，不是当前架构。

```mermaid
stateDiagram-v2
    [*] --> RESERVED: Lua Reserve 成功（扣减余额，写预扣键，TTL 600s）
    RESERVED --> SETTLED: Lua Reconcile（正常/断流/错误，按实际用量多退少补）
    RESERVED --> REFUNDED: Lua Reconcile（未产生上游用量，全额退还）
    RESERVED --> EXPIRED_REFUNDED: 已废止旧设计（ADR-0012 已取代）：预扣键 TTL 到期自动失效（节点崩溃兜底，非当前语义）
    SETTLED --> [*]
    REFUNDED --> [*]
    EXPIRED_REFUNDED --> [*]
```

> 旧图中的 `EXPIRED_REFUNDED` 与“预扣键 TTL 到期自动失效”已被 ADR-0012 明确否定：预扣没有自动删除 TTL，DISPATCHED/UNKNOWN 保留冻结额并阻止该租户新预扣，不会自动退款；不得把该图当作当前故障模型。

**Reserve（单 Lua 脚本，原子执行）**：

1. 计算 `promptTokens`（JTokkit，模型编码映射见下）与 `reservedOutputTokens = request.maxTokens ?? logicalModel.defaultMaxTokens`（封顶 `max_output_tokens`）。
2. `reservedMicros = ceil(promptTokens × inputPrice / 1e6) + ceil(reservedOutputTokens × outputPrice / 1e6)`，其中价格取候选渠道中的**最高单价**。
3. 检查 TPM 窗口与 `balance >= reservedMicros`（RPM 已在 Filter 3 完成，不在此脚本重复计数）。
4. 原子执行：`DECRBY balance reservedMicros`、`HINCRBY tpmBucket reservedTokens`、`HSET reserve:{requestId}`、`PEXPIRE reserve:{requestId} reserveTtl`。
5. 返回 `OK` 或具体拒绝原因（`RPM_LIMIT_EXCEEDED` / `TPM_LIMIT_EXCEEDED` / `QUOTA_EXHAUSTED`）。

**Reconcile（单 Lua 脚本，幂等）**：

1. 若预扣键不存在 → 返回 `ALREADY_SETTLED`（重复调用或已过期，不再扣退）。
2. 读取 `reservedMicros`，计算 `actualMicros = ceil(actualInputTokens × inputPrice / 1e6) + ceil(actualOutputTokens × outputPrice / 1e6)`（按实际渠道单价；上游 usage 优先，缺失时用 JTokkit 对已下发内容估算）。
3. `delta = reservedMicros - actualMicros`；`INCRBY balance delta`（允许短暂为负，见 §7.4）。
4. `DEL reserve:{requestId}`，返回 `SETTLED` 与 `delta`、新余额。
5. 由调用方随后 `XADD pen:ledger:stream` 写入账单事件（含 `reserved_micros`、`cost_micros`、`prompt_tokens`、`completion_tokens`、`ttft_ms`、`total_ms`、`status`、`fallback_count`、`cache_hit`、`error_code` 等）。

**旧 Redis 设计不变式（已被 ADR-0012 取代，非当前语义）**：`maxRequestDuration (300s) < reserveTtl (600s)`，确保正常请求在预扣键过期前完成结算；节点崩溃时未结算的预扣在 TTL 后自动失效（相当于全额退款），由对账任务识别并记录孤儿预扣指标。

**Token 计数策略**：

- 上游返回 usage → 以 usage 为准。
- 上游未返回 usage → 使用 JTokkit 对已下发文本计数：GPT-4o/o 系列映射 `o200k_base`，GPT-4/3.5 映射 `cl100k_base`，Anthropic/Gemini 近似使用 `cl100k_base`；结果记入账单并在 `usage_estimated=true` 标记（明细字段）。
- 估算偏差只影响兜底场景，不影响上游提供 usage 的请求。

### 7.4 计费精度与边界

> §7.4–§7.6 的 Redis 计费、键空间及 LedgerWriter/对账描述均为 ADR-0012 前的旧 Redis 设计，已废止，不得当作当前架构。

| 规则 | 说明 |
| :--- | :--- |
| 金额单位 | `micros`（1 USD = 1,000,000），PostgreSQL `BIGINT`，Redis 整数 |
| 单价配置 | `input_price_micros_per_million` / `output_price_micros_per_million`（每百万 Token 的微美元） |
| 舍入 | 每个请求对输入、输出分别向上取整到 1 micro，避免零成本请求 |
| 缓存命中 | `cost_micros = 0`，仍记录 `saved_micros`（按该逻辑模型默认渠道价格估算的节省金额） |
| 失败/全额退款 | 未产生上游用量（提交前失败、护栏拦截、限流拒绝、缓存命中）→ `cost=0` |
| 断流/部分输出 | 按已下发内容估算输出 Token 计费；状态 `CANCELLED` 或 `ABORTED` |
| 余额可为负 | 仅当 `actual > reserved`（上游超出 `max_tokens` 或估算偏低）时出现，幅度受单请求上限约束；余额 ≤ 0 时后续请求返回 `402 QUOTA_EXHAUSTED` |
| 并发不超卖 | Reserve 在 Lua 内原子检查并扣减；允许预扣后并发导致的“实际略超”，由预扣上限与默认输出上限控制 |
| 预扣上限 | 请求 `max_tokens` 超过逻辑模型 `max_output_tokens` 时在 Filter 1 拒绝，避免预扣失控 |

### 7.5 Redis 键空间与 Lua

完整键空间、TTL 与 Lua 伪代码见 [`05-data-model.md`](./05-data-model.md) §3。摘要：

| Key 模式 | 类型 | TTL | 用途 |
| :--- | :--- | :--- | :--- |
| `pen:{{{tenantId}}}:balance` | String（int64） | 无 | 旧 Redis 设计的租户热余额（ADR-0012 后非权威） |
| `pen:{{{tenantId}}}:rl:{keyId}:rpm` | Hash（秒桶→计数） | 120s | RPM 滑动窗口 |
| `pen:{{{tenantId}}}:rl:{keyId}:tpm` | Hash（秒桶→Token 数） | 120s | TPM 滑动窗口 |
| `pen:{{{tenantId}}}:reserve:{requestId}` | Hash | 600s | 单请求预扣记录 |
| `pen:ledger:stream` | Stream | MAXLEN ~ 1,000,000 | 账单事件持久化缓冲 |
| `pen:mcp:session:{clientSessionId}` | Hash | 1h（滑动） | MCP 会话到下游会话 ID 映射 |
| `pen:config:events` | Pub/Sub | — | 配置变更广播 |
| `pen:config:epoch` | String（int64） | 无 | 全局配置纪元 |
| `pen:node:{nodeId}:heartbeat` | String | 30s | 节点存活心跳 |

> 所有参与 Lua 脚本的多键使用 `{tenantId}` Hash Tag 保证 Redis Cluster 同槽（首期部署以 Sentinel 为主，键设计兼容 Cluster）。

### 7.6 一致性、持久化与对账

```mermaid
flowchart LR
    subgraph Hot["旧 Redis 设计：热路径（Redis 权威，ADR-0012 已取代）"]
        B["balance"] --> R1["Lua Reserve"]
        R1 --> R2["Lua Reconcile"]
        R2 --> ST["pen:ledger:stream"]
    end
    ST -->|"XREADGROUP 批量"| W["LedgerWriter"]
    W -->|"R2DBC batch insert"| PG["usage_ledger (PostgreSQL)"]
    B -. "每 30s 快照" .-> SNAP["tenant.balance_micros"]
    PG --> RECON["日终对账任务"]
    SNAP --> RECON
    RECON -->|"漂移告警 / 修复"| ALERT["指标 + 告警"]
```

- **已废止旧设计的余额权威源**：Redis（AOF `everysec` + 副本）。PostgreSQL `tenant.balance_micros` 只是周期快照（每 30s 由控制面/后台任务从 Redis 批量回写，用于报表与恢复基准）。ADR-0012 已将该权威改为 PostgreSQL。
- **已废止旧设计的账单事件持久化边界（旧 Redis 方案的已知风险）**：Reconcile Lua 与后续 `XADD pen:ledger:stream` 是两个 Redis 操作，不能宣称端到端“不丢账”。若 Reconcile 已成功而 XADD 失败，进程内有界重试只能覆盖短暂故障；进程崩溃仍可能丢失账单事件。该窗口及允许的 RPO 必须在 MVP 前通过 ADR 明确。候选方向包括将结算状态与 outbox 事件在同一 Lua 原子写入，或采用可恢复的预扣/结算流水扫描，方案需验证 Redis Cluster 同槽、Stream 裁剪和恢复语义。
- **已废止旧设计的写入器**：`LedgerWriter` 以消费者组 `penstock-writer` 运行在每个节点；`XREADGROUP COUNT 500 BLOCK 200ms` → 批量插入 `usage_ledger` → `XACK`；崩溃节点遗留的 pending 消息通过 `XAUTOCLAIM`（空闲 > 60s）被其他节点认领，实现至少一次投递；落库要求按稳定业务事件 ID 幂等。当前分区表主键 `(id, created_at)` 与全局 `request_id` 唯一性需要一并设计，不能仅依赖跨分区 `UNIQUE(request_id)`。

> 已废止的旧 Redis 账务故障模型：MVP 账务故障模型应分别记录余额状态、预扣状态、结算状态、账单事件状态与 PostgreSQL 落库状态。Redis 故障期间默认不接受无法保证计量的新请求，直到恢复或明确进入人工处置流程。
- **已废止旧设计的对账**：每日/手动任务按租户计算 `Σ(quota_topup.amount_micros) − Σ(usage_ledger.cost_micros)` 与 Redis 余额对比，漂移超过阈值告警；用于发现 Lua/写入异常。
- **配置一致性**：见 §10。
- **已废止旧设计的 Redis 持久化要求**：开启 AOF（`appendfsync everysec`）与主从复制；Redis 完全丢失时，由最近快照 + `usage_ledger` + `quota_topup` 重建余额（RPO 为快照间隔）。

---

## 8. 护栏与语义缓存

### 8.1 输入护栏（Aho-Corasick）

- 启动时把启用的敏感词库编译为 Aho-Corasick 自动机，存于 `AtomicReference<Automaton>`；词库变更通过 Pub/Sub 触发热重建，构建失败保留旧版本并告警。
- 扫描前对文本做规范化（Unicode NFKC、大小写折叠，可配置），单次 $O(N)$ 扫描；命中后按词条动作执行：`BLOCK`（返回 `400 GUARDRAIL_BLOCKED`）、`ALERT`（记录指标/日志后放行）、`MASK`（替换为固定占位符）。
- 支持全局词库与租户级词库；租户级优先。
- 指标：`penstock_guardrail_blocked_total{action}`、`penstock_guardrail_hits_total`。

### 8.2 PII 脱敏与流式还原

- 规则集：中国手机号、18 位身份证（含校验位验证）、邮箱、常见 API Key 模式（`sk-`、`AKIA`、`ghp_`、`xox[baprs]-` 等），每条规则可独立启停。
- 替换格式：`<PII_{TYPE}_{n}>`，`n` 按该类型在本次请求中的出现顺序从 1 递增；请求上下文保存 `placeholder → 原文` 映射。
- **请求侧**：脱敏在 Guardrail 阶段完成，后续路由、语义缓存 embedding、上游请求均使用脱敏后的文本。
- **响应侧还原（流式）**：解码器维护回退缓冲；遇到 `<` 时暂存至足以判定是否为完整占位符（最长占位符长度上限 32 字符）再输出；流结束时冲刷剩余缓冲。占位符可能被上游拆散在多个分片时仍能正确还原。
- **语义缓存与 PII**：缓存响应中保存的是**含占位符的文本**，回放时用当前请求的映射还原；占位符编号按出现顺序确定，因此跨请求回放一致。
- 响应还原仅作用于网关下发给客户端的文本；日志与审计只记录脱敏后内容。

### 8.3 多租户语义缓存

**准入条件（全部满足）**：

1. 逻辑模型 `cache_enabled = true`；
2. `temperature <= 0.2`（未显式传 temperature 时按协议默认值 1.0 处理，不命中缓存）；
3. `tools` 为空且无 `tool_choice`；
4. 非 embedding 端点、请求未被护栏拦截/掩码阻断（`BLOCK` 不进入缓存）；
5. 请求头未指定 `x-penstock-cache: off`。

**键与隔离维度**（严格相等过滤）：

- `tenant_id`、`logical_model`
- `system_prompt_hash = SHA-256(规范化后的全部 system 消息文本)`
- `context_hash = SHA-256(除 system 与最后一条 user 消息外的全部消息的规范化 JSON)` —— 保证多轮上下文一致，避免“同一句新问题、不同上文”误命中
- `params_hash = SHA-256(temperature, top_p, max_tokens, stop, response_format)`

**语义维度**：对最后一条 user 消息做规范化（NFC、trim、空白折叠）后，经 `EmbeddingGenerator` 调用逻辑模型配置的 embedding 模型（如 `text-embedding-3-small`，1536 维）生成向量。

**查询**：

```sql
SELECT id, response_text, completion_tokens
FROM semantic_cache
WHERE tenant_id = $1 AND logical_model = $2
  AND system_prompt_hash = $3 AND context_hash = $4 AND params_hash = $5
  AND expires_at > now()
  AND 1 - (embedding <=> $6) >= $7
ORDER BY embedding <=> $6
LIMIT 1;
```

- 阈值默认 0.95，可按逻辑模型配置（0.85–0.99）；HNSW 索引参数 `m=16, ef_construction=64`，查询时按需设置 `hnsw.ef_search`（如 40）。
- Embedding 调用超时 800ms；失败或超时 fail-open（跳过缓存继续正常流程），记 `penstock_cache_embedding_failure_total`。
- **写入**：仅当响应正常完成、`finish_reason=stop`、非工具调用、响应非空且未出错时异步写入；TTL 默认 24h；同一作用域内近似重复条目不做主动合并（可后续优化）。
- **命中回放**：流式请求将缓存文本按约 20 个字符（不拆分字素簇）切片，每片间隔 10ms 输出，并补齐协议要求的事件序列（role、content、finish、usage、结束标记）；非流式直接返回完整响应。命中账单 `cost_micros=0`、`cache_hit=true`，`saved_micros` 为估算节省。
- **失效**：TTL 过期；控制面按租户/逻辑模型一键清理；逻辑模型 embedding 模型变更时清空该模型缓存。
- 指标：`penstock_cache_lookup_total`、`penstock_cache_hit_total`、`penstock_cache_saved_micros_total`。

---

## 9. MCP 统一治理网关

### 9.1 传输与会话模型

- 入口：`/mcp/{workspace}`，支持 MCP Streamable HTTP（`POST` JSON-RPC + `GET` 服务端推送 SSE 流）与传统 HTTP+SSE 传输；下游 Server 可按配置选择 `STREAMABLE_HTTP` 或 `SSE`。
- 协议版本：网关对客户端声明支持的 MCP 版本（如 `2025-06-18` / `2025-03-26`），按 `MCP-Protocol-Version` 协商；下游版本不一致时按双方交集协商，无交集则标记该 Server 不兼容。
- 会话：客户端 `initialize` → 网关生成 `clientSessionId`（通过 `Mcp-Session-Id` 返回）→ 并发向工作区内所有启用的下游 Server 发送 `initialize`（超时 5s，失败标记不健康并排除）→ 把 `{serverCode: upstreamSessionId}` 映射写入 Redis `pen:mcp:session:{clientSessionId}`（TTL 1h 滑动）。网关节点无状态，任意节点可处理同一会话的后续请求。
- 能力聚合：只聚合并声明 `tools` 能力（`listChanged` 透传为 false）；`resources` / `prompts` 暂不聚合（首期返回空列表或不声明，后续按需扩展）。
- `notifications/initialized` 扇出到所有下游；下游 `tools/list_changed` 通知触发工具列表缓存失效（本地短缓存 30s）。

### 9.2 JSON-RPC 2.0 拦截

| 方法 | 处理 |
| :--- | :--- |
| `initialize` | 网关作为 MCP Server 响应客户端，同时初始化下游会话（§9.1） |
| `notifications/initialized` | 扇出通知，无响应 |
| `tools/list` | 并发调用各下游 `tools/list`（处理游标分页，合并全部页），加命名空间前缀，按 Tool ACL 过滤后返回；支持网关侧 `nextCursor` 分页 |
| `tools/call` | 解析前缀 → 定位下游 Server → ACL 校验 → 工具级 QPS 限流 → 高危参数正则检查 → 转发 → 审计 |
| `ping` | 网关直接响应 `{}` |
| 其他方法 | 返回 JSON-RPC `-32601 Method not found` |

**命名空间**：工具名 `{serverCode}__{toolName}`；`serverCode` 长度 ≤ 16，且 `len(serverCode) + 2 + len(toolName) ≤ 64`（MCP 工具名约束），超长的工具在注册/发现时跳过并告警 `penstock_mcp_tool_name_too_long`。

**JSON-RPC 错误码**：

| code | 含义 |
| :--- | :--- |
| `-32600` / `-32601` / `-32602` / `-32603` | JSON-RPC 标准错误 |
| `-32001` | `TOOL_NOT_ALLOWED`（ACL 拒绝） |
| `-32002` | `TOOL_RATE_LIMITED`（工具 QPS 超限，`data.retryAfterMs`） |
| `-32003` | `TOOL_BLOCKED_BY_POLICY`（高危参数规则拦截） |
| `-32004` | `UPSTREAM_MCP_UNAVAILABLE`（下游不可用或熔断） |
| `-32005` | `SESSION_EXPIRED`（会话不存在或过期） |

### 9.3 Tool ACL 评估

- 规则表 `mcp_tool_acl`：`(key_id, server_id, tool_name, allowed, qps_limit, deny_patterns)`；`tool_name='*'` 表示该 Server 下全部工具。
- 评估顺序：精确 `tool_name` 规则 → 通配 `*` 规则 → 均无匹配则**默认拒绝**（default deny）。
- `tools/list`：仅返回 `allowed=true` 的工具，且若该工具存在 `deny_patterns` 仍会列出（规则针对参数而非工具本身）。
- `tools/call`：再次按同一规则校验（防止客户端缓存了旧列表或伪造名称）；`deny_patterns` 对 `arguments` 序列化后的 JSON 做正则匹配（大小写不敏感，可配置），命中即 `-32003`。
- 审计：无论成功、拒绝、限流、拦截，均异步写入 `mcp_audit_log`（入参脱敏后的摘要、出参摘要、耗时、状态、错误码）。

### 9.4 MCP 请求时序

```mermaid
sequenceDiagram
    autonumber
    participant C as MCP Client
    participant G as Gateway /mcp/{workspace}
    participant R as Redis
    participant S1 as Server github
    participant S2 as Server jira

    C->>G: initialize
    G->>S1: initialize
    G->>S2: initialize
    S1-->>G: session A
    S2-->>G: session B
    G->>R: HSET pen:mcp:session:{id}
    G-->>C: Mcp-Session-Id + capabilities(tools)

    C->>G: tools/list
    G->>S1: tools/list
    G->>S2: tools/list
    G->>G: 加前缀 + ACL 过滤
    G-->>C: github__search_code, jira__create_issue ...

    C->>G: tools/call github__delete_repo
    G->>G: ACL 校验 → 拒绝
    G-->>C: error -32001 TOOL_NOT_ALLOWED
    G->>R: XADD mcp_audit 事件

    C->>G: tools/call github__search_code
    G->>G: ACL → QPS → 参数规则 通过
    G->>S1: tools/call search_code
    S1-->>G: result
    G-->>C: result
    G->>R: XADD mcp_audit 事件
```

---

## 10. 控制面与配置热更新

### 10.1 配置权威源与版本

- **权威源**：PostgreSQL（`routing_*`、`logical_model`、`upstream_channel`、`virtual_key`、`mcp_*`、`guardrail_*` 等配置表）。
- **版本**：全局 `pen:config:epoch`（每次配置变更递增）与每实体 `version` 列（乐观锁，每次更新 +1）。
- **变更流程**：校验 → 事务写库（`UPDATE ... WHERE version = ?`，失败返回 409）→ 提交后写入可重放的配置变更记录/Outbox → 广播 `pen:config:events {type, id, version, epoch}`。数据库提交与 Redis 广播不能靠进程内顺序保证原子性。Outbox 的表结构、发布器重试、去重和清理策略须在实现前定稿。
- **失败处理**：事务未提交则绝不发布；提交后发布失败由 Outbox 重试与周期 epoch 对账兜底。配置实体须先完成跨字段和引用完整性校验，生成候选不可变快照并检查能力兼容，再将版本标为可发布。
- **发布与回滚**：首版至少支持“验证 → 发布 → 查看各节点已应用版本 → 回滚到上一有效版本”的显式流程。灰度比例和按租户/请求选择版本可后续实现，但发布版本必须不可变、可审计；失败配置不得覆盖当前有效快照。

### 10.2 广播与一致性

```mermaid
sequenceDiagram
    autonumber
    participant A as Admin Console
    participant CP as Control Plane
    participant PG as PostgreSQL
    participant R as Redis Pub/Sub
    participant N1 as Gateway Node 1
    participant N2 as Gateway Node 2

    A->>CP: PUT /admin/api/v1/channels/42
    CP->>PG: UPDATE ... version=version+1 (乐观锁)
    PG-->>CP: OK (version=7)
    CP->>R: INCR pen:config:epoch
    CP->>R: PUBLISH pen:config:events {CHANNEL,42,7,epoch}
    R-->>N1: 消息
    R-->>N2: 消息
    N1->>N1: 版本比较 → 重新加载实体 → 原子替换路由快照
    N2->>N2: 同上
```

- **消息丢失自愈**：每个节点每 60 秒对比本地 `epoch` 与 `pen:config:epoch`；不一致则全量重新加载配置并重建快照。
- **冷启动**：节点就绪（readiness）前必须完成全量配置加载与路由快照构建；期间返回 `503`（readiness 未通过）。
- **原子快照**：路由相关配置（category/endpoint/logical_model/channel）构建为不可变 `RoutingSnapshot`，存于 `AtomicReference`；单次请求在 Filter 6 读取一次快照，后续阶段（含 Fallback 重试）使用同一快照，避免配置中途变化导致前后不一致。其他实体（Key、护栏词库、MCP ACL）走 Caffeine 缓存，Pub/Sub 按 key 失效。
- **Caffeine 配置**：`maximumSize` 按实体设置（如 virtual_key 100k、mcp ACL 10k），`expireAfterWrite` 5 分钟作为兜底，变更通过失效主动刷新。

### 10.3 管理面鉴权与权限模型

[ADR-0018](./adr/0018-admin-session-boundary.md) 的单实例增量默认关闭。显式启用后只在业务监听提供[登录、当前用户、登出](./04-api-design.md#51-认证与权限)以及 §6.6 的只读管理目录。独立安全链不复用模型 Key、Basic、Bearer 或其他 Spring 会话。

- **身份**：启动时读取用户名、Argon2id 哈希、角色和租户绑定。`ADMIN` 可操作全局及任一租户；`TENANT_OWNER` 仅可操作自身 UUID 对应的租户资源。过滤器默认拒绝，新增资源须显式注册操作和授权策略，用服务端实际归属校验，不能信任请求中的角色或租户。模型与渠道的列表、详情只允许 `ADMIN` 以 GET 读取，租户资源目前仅在测试中挂载。
- **登录**：请求体最多 4 KiB，30 秒截止。校验 JSON 与专用请求头，有 Origin 时必须同源。专用有界线程池校验密码，未知账号也执行同成本验证。进程级滚动限流、逐账号失败锁定与会话容量见[运维手册](./06-deployment-operations.md#311-单实例管理登录)。
- **会话**：独立随机 256 位标识与 CSRF Token。Cookie 为 HttpOnly + Secure + SameSite=Lax；登录轮换当前 Cookie 对应的会话，登出删除，固定 30 分钟不滑动。其余写请求必须提交本会话 `X-CSRF-Token`。过期、登出或重启后下一次请求拒绝，不撤回已授权的在途操作。
- **审计**：响应提交前输出 `admin.audit` 结构化日志，记录操作、已验证用户名和租户、直连地址、时间、请求号及 HTTP 状态；不记录输入用户名、原始路径、请求体、密码、哈希、Cookie 和 CSRF Token。未提交响应的断连不保证有日志，不保证与状态变化原子落盘。

后续目标包括自动化管理 API Token、业务资源写入和持久化 `admin_audit_log`（含变更前后摘要），本次不开放。

---

## 11. 安全设计

| 威胁 | 缓解措施 |
| :--- | :--- |
| Virtual Key 泄露/爆破 | 高熵随机密钥；仅存哈希；前缀定位 + 常量时间比较；登录/鉴权失败指标与限流 |
| 上游渠道 Key 泄露 | AES-256-GCM 信封加密，主密钥不入库；API 返回掩码；日志/错误响应脱敏 |
| SSRF（渠道/MCP URL 被配置为内网地址） | 仅允许 `https`（开发环境可配 `http`）；禁止解析到回环、链路本地（含 `169.254.169.254`）、私有网段（可配置白名单）；建连时校验解析后的 IP |
| 跨租户数据泄露 | 语义缓存、账单、审计、额度全部按 `tenant_id` 隔离；查询必须带租户条件；管理 API 权限校验 |
| 提示词/PII 泄露到日志 | 默认不记录请求/响应正文；结构化日志只含元数据与摘要；MCP 审计入参/出参脱敏 |
| 请求走私/头注入 | 不透传客户端 `Authorization`、`Host`、hop-by-hop 头；响应头白名单 |
| 管理面接管 | 会话 Cookie 安全属性 + CSRF；密码 Argon2id；管理 API 限流；Token 可吊销；管理操作审计 |
| 资源耗尽（超大请求/慢连接） | 请求体 10MB 上限；SSE 行 1MB 上限；TTFT/Idle/总时长超时；连接数上限；RPM/TPM 限流 |
| 账单篡改 | 按 ADR-0012 使用 PostgreSQL 权威事务、账户锁与只追加事件；管理面额度调整留痕（内部对账只读，不自动修复） |
| 依赖供应链 | 依赖版本锁定；CI 依赖漏洞扫描；镜像最小化与非 root 运行 |

---

## 12. 可观测性

### 12.1 指标（Micrometer / Prometheus）

| 指标 | 类型 | 标签 | 说明 |
| :--- | :--- | :--- | :--- |
| `penstock_requests_total` | Counter | `protocol, endpoint, logical_model, channel, status, fallback` | 请求总数（避免使用 tenant/key 标签以控制基数） |
| `penstock_ttft_seconds` | Histogram | `logical_model, channel, protocol` | 首字时间（桶 0.05–30s） |
| `penstock_tpot_seconds` | Histogram | `logical_model, channel` | 每输出 Token 平均耗时（流式） |
| `penstock_request_duration_seconds` | Histogram | `protocol, endpoint, status` | 总耗时 |
| `penstock_tokens_total` | Counter | `type=input\|output, channel` | Token 吞吐 |
| `penstock_cost_micros_total` | Counter | `tenant`（可选） | 计费金额 |
| `penstock_fallback_total` | Counter | `reason` | Fallback 次数（429/5xx/ttft_timeout/idle_timeout/connect_error） |
| `penstock_circuit_state` | Gauge | `channel_id` | 0 CLOSED / 1 HALF_OPEN / 2 OPEN |
| `penstock_rate_limit_rejected_total` | Counter | `scope=rpm\|tpm\|tool` | 限流拒绝次数 |
| `penstock_guardrail_blocked_total` | Counter | `action` | 护栏拦截次数 |
| `penstock_cache_lookup_total` / `penstock_cache_hit_total` | Counter | `logical_model` | 语义缓存命中率 |
| `penstock_cache_saved_micros_total` | Counter | `logical_model` | 缓存命中节省金额估算 |
| `penstock_ledger_pending_messages` | Gauge | — | 已废止旧 Redis 账务设计的账单流待消费条数（当前不存在） |
| `penstock_ledger_write_lag_seconds` | Gauge | — | 已废止旧 Redis 账务设计的账单落库延迟（当前不存在） |
| `penstock_upstream_active_streams` | Gauge | `channel_id` | 活跃流数 |
| `penstock_redis_errors_total` | Counter | `operation` | Redis 调用错误 |

### 12.2 日志

阶段 D 审计提案（FR-6.1、FR-6.4、FR-7.1）。以租户和内部请求号关联以下证据。租户只看本租户脱敏摘要，渠道标识限管理员。请求号、Key ID 和 Trace ID 不作指标标签。

| 要查的问题 | 证据与限制 |
| --- | --- |
| 谁拒绝了请求 | 准入层记录 RPM、TPM 或余额拒绝。当前 `HttpChatGateway.statusError` 把上游 429 映射为 `UPSTREAM_UNAVAILABLE`，需在映射前记录上游状态类别，不能只从最终错误码反推 |
| 实际调用了几次 | 传输层按序记录已发请求的渠道、耗时和结果。预览和被排除的候选不计次。`DISPATCHED` 只证明已获派发权，缺少传输证据时显示「尝试次数未知」 |
| 费用是否确定 | 从 PostgreSQL 读取价格版本、预扣、最终用量和结算结果，不从 HTTP 状态或 Trace 推算 |

- 结构化 JSON，字段：`ts, level, service, nodeId, traceId, spanId, requestId, tenantId, keyId, logicalModel, channelId, protocolIn, protocolOut, status, errorCode, ttftMs, totalMs, promptTokens, completionTokens, costMicros, fallbackCount, cacheHit`。
- 禁止输出 Virtual Key 明文、渠道 API Key、原始 prompt、响应正文及原始上游错误体。
- 采样：正常请求 info 级摘要；错误请求保留完整上下文（脱敏）。

### 12.3 Trace（OpenTelemetry）

- Span 树：`penstock.request` → `auth` → `rate_limit` → `guardrail` → `cache.lookup` → `route.select` → `quota.reserve` → `upstream.call`（每个渠道尝试一个 span，属性 `channel.id`、`provider`、`upstream.model`、`fallback.attempt`）→ `stream.relay` → `quota.reconcile`。
- 透传 W3C `traceparent` 到上游（若上游支持）与响应头；生成 `x-request-id` 返回客户端。
- 遵循 GenAI 语义约定（`gen_ai.system`、`gen_ai.request.model`、`gen_ai.usage.input_tokens` 等）用于上游 span。

### 12.4 健康检查

- `GET /actuator/health/liveness`：进程存活。
- `GET /actuator/health/readiness`：配置快照已加载 + Redis 可用（收费模式使用，探针未检查其连通性）；PostgreSQL 作为权威账务不可用时收费调用必须 fail-closed（拒绝且不调用上游），收费入口默认关闭；控制面相关端点返回 503。
- 优雅停机期间 readiness 立即置为 `OUT_OF_SERVICE`。

---

## 13. 故障模式与降级矩阵

| 故障 | 检测 | 行为 | 客户端影响 | 恢复 |
| :--- | :--- | :--- | :--- | :--- |
| 单个上游 429/5xx/超时（提交前） | 请求结果 | 依 §6.5 区分未计费回退与收费单次传输。不得仅凭状态码退款 | 开发入口可切换；收费组件返回失败 | 渠道健康与账务恢复分别处理 |
| 上游流中途断开/Idle 超时（提交后） | 流错误/超时 | 不重试；按已下发文本结算；尽量发协议错误事件 | 流中断，已产生费用 | 自动 |
| 客户端断开 | `doOnCancel`/`doFinally` | 取消上游、释放 DataBuffer、结算已下发用量 | — | 自动 |
| 全部渠道熔断 | 路由无候选 | 直接返回 `503 UPSTREAM_UNAVAILABLE`，不预扣 | 503 | 熔断计时后半开探测 |
| Redis 不可用 | 调用异常/超时 | 限流组件（ADR-0017）按 fail-closed 拒绝，不提供 fail-open；Redis 只保存临时限流状态，不是账务依赖。限流仅在收费模式装配，未收费开发入口不受影响 | 限流启用后 `503 DEPENDENCY_UNAVAILABLE` | Redis 恢复后重启收费网关 |
| Redis 重启丢失数据 | 健康检查 | Redis 只保存临时限流状态，丢失计数会缩短限流保护，不影响 PostgreSQL 权威账务；不得以 Redis 重建余额 | 无账务影响 | 从 AOF/副本恢复 |
| PostgreSQL 不可用 | 健康检查/写入失败 | PostgreSQL 是权威账务，收费调用 fail-closed：拒绝且不调用上游，不得放行后补账；控制面写操作失败。收费入口默认关闭，未收费开发入口不受影响 | 收费调用 `503 DEPENDENCY_UNAVAILABLE`；控制台只读/报错 | PG 恢复后先核对数据库与迁移/授权状态 |
| Ledger Stream 积压（已废止旧设计） | — | ADR-0012 已取消 Redis Stream 账单缓冲，当前无此队列或指标；账务写入以 PostgreSQL 为准 | — | — |
| Pub/Sub 消息丢失 | 周期 epoch 对账 | 60s 内全量重新加载配置 | 最长 60s 配置陈旧 | 自动 |
| 语义缓存 embedding 失败 | 超时/异常 | fail-open 跳过缓存 | 无 | 自动 |
| 护栏自动机重建失败 | 构建异常 | 保留旧版本并告警 | 无 | 修复词库后重试 |
| 节点崩溃（流进行中） | 心跳消失 | 没有预扣键 TTL 兜底：DISPATCHED/UNKNOWN 请求保留冻结额并阻止该租户新预扣，不因 Redis 或预扣 TTL 自动失效。内部恢复扫描 `billing.recover` 与人工处置 `billing.resolve_unknown` 仅人工操作角色可执行，当前均为内部方法，未自动装配、未开放管理 HTTP API，周期调度与告警待交付 | 不确定请求保留 UNKNOWN，不自动退款 | 仅内部方法，待装配 |
| 上游返回 401/403 | 响应码 | 不重试、不熔断；记录 `channel_auth_error` 并告警 | 透传 `UPSTREAM_REJECTED` | 管理员轮换渠道 Key |

---

## 14. 部署与运维

部署拓扑、配置项、优雅停机、SLO 与 Runbook 见 [`06-deployment-operations.md`](./06-deployment-operations.md)。

---

## 15. 测试策略

测试金字塔、泄漏/压测/混沌测试与 CI 门禁见 [`07-testing-strategy.md`](./07-testing-strategy.md)。

---

## 16. 关键决策记录（ADR）

| ADR | 决策 | 一句话理由 |
| :--- | :--- | :--- |
| [0001](./adr/0001-modular-monolith-and-spi.md) | 模块化单体 + Maven 多模块 + SPI 隔离 | 低运维成本下保持清晰边界，支持多 Agent 并行 |
| [0002](./adr/0002-reactive-data-plane-blocking-control-plane.md) | 数据面全响应式，控制面允许阻塞 JDBC 但线程隔离 | 数据面延迟与连接密度优先，控制面开发效率优先 |
| [0003](./adr/0003-canonical-ir-and-protocol-codecs.md) | Canonical IR 置于 `penstock-common`，每协议一个有状态编解码会话 | 避免 O(N²) 转换组合，保证流式可增量翻译 |
| [0004](./adr/0004-redis-lua-quota-and-stream-ledger.md) | 已被 [ADR-0012](./adr/0012-postgresql-durable-billing.md) 取代（历史）：Redis Lua 原子预扣结算 + Redis Stream 持久化账单缓冲 | 旧 Redis 账务方案，不得作为当前实现依据 |
| [0005](./adr/0005-config-hot-reload.md) | Caffeine L1 + 版本化 Pub/Sub 广播 + 周期对账 | 毫秒级生效且能自愈消息丢失 |
| [0006](./adr/0006-commit-point-fallback.md) | 以“首个内容分片写出”为提交点，之前可跨厂商重试 | 在不重复输出的前提下最大化请求成功率 |
| [0007](./adr/0007-semantic-cache-isolation.md) | 语义缓存按租户/模型/系统提示/上下文/参数严格隔离 + pgvector | 防止多轮上下文与参数差异导致错误命中 |
| [0008](./adr/0008-offline-tokenizer-jtokkit.md) | JTokkit 离线计数兜底，上游 usage 优先 | 断流/无 usage 时仍可计费，不引入额外网络依赖 |
| [0009](./adr/0009-ledger-event-atomicity.md) | 账务事件原子性与恢复边界（Proposed） | 明确 Reconcile 与账单事件持久化之间的故障窗口 |
| [0010](./adr/0010-config-release-and-rollback.md) | 配置验证、发布与回滚（Proposed） | 让热更新具备可审计版本和安全恢复路径 |
| [0012](./adr/0012-postgresql-durable-billing.md) | PostgreSQL 持久账务采用权威事务（Accepted） | 取代 ADR-0004 的 Redis 权威方案；预扣无自动删除 TTL，UNKNOWN 保留冻结额 |

---

## 17. 未决问题（Open Questions）

| # | 问题 | 当前倾向 | 需确认方 |
| :---: | :--- | :--- | :--- |
| 1 | 语义缓存 embedding 调用是否计入租户费用 | 计入平台成本，不向租户计费 | 产品 |
| 2 | 缓存命中是否应消耗 TPM | 不消耗 TPM，仅计 RPM | 产品 / 架构 |
| 3 | 管理面是否需要对接企业 SSO（OIDC） | 首期本地账号，预留 OIDC 扩展点 | 产品 |
| 4 | `usage_ledger` 是否需要按租户导出/对账 API | 首期提供查询 API，导出后续迭代 | 产品 |
| 5 | MCP resources/prompts 聚合是否纳入 P2 | 暂不聚合 | 架构 |
| 6 | 语义缓存 embedding 维度是否支持多模型 | 首期固定 1536，表结构预留迁移方案 | 架构 |
| 7 | 首发是否要求 MCP 作为差异化能力 | 默认按 PRD MVP 分层；若列为首发核心则等量缩减其他 MVP 范围 | 产品 |
| 8 | MVP 支持哪些入口协议与上游渠道 | OpenAI 兼容入口 + 一个第二协议 + 少量主流上游，具体清单开工前定稿 | 产品 / 架构 |
| 9 | 结算及账单事件允许的 RPO、Redis 故障时服务策略 | 已由 Accepted 的 ADR-0012 解决：PostgreSQL 权威账务，取代 ADR-0004 的 Redis 方案；见 §7.3 | 架构 / 产品 |
| 10 | 配置发布首期是否需要按租户/流量灰度 | 首期全量发布 + 版本状态/回滚，灰度后续评估 | 产品 / 架构 |
