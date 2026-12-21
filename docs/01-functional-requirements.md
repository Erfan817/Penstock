# Penstock 功能需求规格说明书（PRD）

## 1. 产品概述

**Penstock** 是一款基于 Java 21 + Spring WebFlux 构建的**云原生 AI & MCP 统一流量网关**。它作为企业业务应用、AI Agent 与异构大模型（OpenAI / Anthropic / Gemini / DeepSeek 等）及下游 MCP Server 之间的承压调度中枢，提供统一协议转换、智能路由、企业级流控计费、安全护栏与全链路可观测能力。

---

## 2. 用户角色

| 角色 | 核心诉求 |
| :--- | :--- | 
| **平台管理员（Admin）** | 配置上游厂商渠道（Channel）、管理逻辑模型映射、监控全局健康度与成本支出、配置全局安全策略 |
| **租户/项目负责人（Tenant Owner）** | 申请与管理 Virtual API Key、查看本租户额度余额与调用账单、配置 MCP 工具访问权限 |
| **接入开发者 / AI Agent** | 使用单一协议（如 OpenAI SDK 或 Anthropic SDK）无缝调用多厂商模型及受控 MCP 工具，无需关心底层异构差异 |

---

## 3. 核心功能需求清单

### 3.1 数据面：多协议统一接入与流式互转（P0）
1. **统一接入端点**：
   - OpenAI 兼容端点：`/v1/chat/completions`、`/v1/embeddings`、`/v1/models`
   - Anthropic 兼容端点：`/v1/messages`
   - Gemini 兼容端点：`/v1beta/models/{model}:generateContent` / `:streamGenerateContent`
2. **双向协议互转**：
   - 支持任意入口协议与任意上游厂商渠道之间的请求/响应无损转换。
   - 完整支持 **SSE 流式传输**、`tool_calls` / `function_calling`、多模态图像输入、思考链字段（`reasoning_content` / `thinking`）以及 `usage` 统计映射。

### 3.2 数据面：四层路由与智能调度（P0）
1. **四层元数据模型**：`Category（能力分类）` → `Endpoint（对外端点）` → `Logical Model（逻辑模型/别名）` → `Channel（上游物理渠道）`。
2. **负载均衡与动态路由策略**：
   - 支持加权轮询（Weighted Round-Robin）、最低成本优先（Cost-First）、最低延迟优先（基于滑动窗口 EMA 延迟）。
3. **LLM 专属高可用**：
   - 区分 **TTFT（首字时间）超时** 与 **Chunk Idle（流间静默）超时**。
   - 触发 429/5xx 或 TTFT 超时（且尚未向客户端发送首字）时，自动**跨厂商无感 Fallback** 至备用渠道；首字发出后严格禁止重试。
   - 支持渠道级熔断器（Circuit Breaker）与自动半开探测恢复。

### 3.3 数据面：企业级鉴权、限流与两阶段计费（P0/P1）
1. **Virtual API Key 体系**：
   - 支持 Key 级绑定租户、允许访问的模型白名单、过期时间与禁用开关。
   - 下游真实厂商 API Key 由网关托管加密存储，绝不暴露给调用方。
2. **分布式双维限流**：
   - 基于 Redis Lua 的滑动窗口限流，同时支持 **RPM（每分钟请求数）** 与 **TPM（每分钟 Token 数）**。
3. **两阶段预扣与结算**：
   - **Reserve（预扣）**：请求前按输入 Token + 预估输出上限原子冻结额度。
   - **Reconcile（结算）**：流结束（含正常结束、上游异常、客户端主动断流 `doOnCancel`）时按实际消耗多退少补；上游未返回 `usage` 时由内置 Tokenizer（JTokkit）兜底计算。
   - 按渠道独立配置的 Input/Output 百万 Token 单价自动折算费用并异步批量落账单表。

### 3.4 数据面：MCP 统一治理网关（P1）
1. **MCP 多 Server 聚合**：支持将多个下游 MCP Server（Streamable HTTP / SSE）聚合为统一入口 `/mcp/{workspace}`。
2. **命名空间隔离**：自动为不同 Server 的工具名附加前缀（如 `github__create_issue`），防止工具名冲突。
3. **Tool ACL（工具级权限控制）**：拦截 `tools/list` 请求，根据当前 Virtual Key 的 RBAC 策略动态过滤返回的工具列表。
4. **调用限流与审计**：拦截 `tools/call`，执行工具级 QPS 限流、高危参数规则拦截，并将入参、出参、耗时与调用状态完整审计落库。

### 3.5 数据面：Prompt 护栏与语义缓存（P2）
1. **Prompt 安全护栏**：
   - 基于 AC 自动机的敏感词拦截（支持自定义词库与拦截/告警动作）。
   - 基于正则引擎的 PII 脱敏（手机号、身份证、邮箱、常见 API Key 模式），支持请求侧脱敏与响应侧可选还原。
2. **多租户语义缓存**：
   - 针对低温度（`temperature <= 0.2`）、非工具调用、无敏感词的请求开启。
   - 使用 `tenant_id + logical_model + system_prompt_hash` 严格隔离，结合 `pgvector` 余弦相似度阈值（如 `>= 0.95`）命中缓存。
   - 命中时若客户端请求 `stream=true`，将缓存文本切分为标准 SSE 事件流平滑回放。

### 3.6 控制面与可观测性（P0/P1）
1. **管理 API & 控制台**：渠道 CRUD 与连通性测试、逻辑模型与路由策略配置、Virtual Key 发放与额度充值、MCP Server 注册与 ACL 配置、调用审计与账单统计查询、在线 Playground 调试。
2. **配置热更新**：控制面任何配置修改后，毫秒级广播至所有网关节点刷新内存缓存，无需重启。
3. **可观测性**：暴露 Prometheus 指标（TTFT P50/P95/P99、TPOT、TPM/RPM、错误码分布、Cache 命中率、渠道熔断状态）及 OpenTelemetry TraceId 透传。

---

## 4. 非功能性需求与验收指标

| 维度 | 目标指标 |
| :--- | :--- |
| **额外延迟损耗** | 数据面核心路径 0 同步 DB IO；网关引入的额外 TTFT P99 延迟 `< 10ms` |
| **并发能力** | 单机支持 `10,000+` 并发 SSE 长连接，压测下堆外内存零泄漏 |
| **数据一致性** | 并发扣费无超卖（额度不出现非预期负值），断流场景 100% 触发结算 |
| **可用性** | 单一上游厂商故障/限流时，备用渠道自动接管，请求级可用性 `>= 99.9%` |
