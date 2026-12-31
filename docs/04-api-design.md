# Penstock API 设计规范

> 状态：Draft · 版本：v0.3 · 更新：2026-12-31
> 本文档定义数据面（`/v1/**`、`/v1beta/**`、`/mcp/**`）与管理面（`/admin/api/v1/**`）的接口契约。实现与前端类型以本文档与 OpenAPI 为准。

---

## 1. 通用约定

默认关闭业务调用入口，仅 GET `/actuator/health`、`/actuator/health/liveness`、`/actuator/health/readiness` 及独立管理监听的 `/actuator/prometheus` 可公开读取。开发网关和 §5 的单实例管理登录须分别显式启用。可选非流式收费入口与开发模式互斥。部署边界见运维手册 §3.5、§3.6、§3.11、§3.12。

- 数据面端点协议格式尽量与对应厂商原生 API 保持兼容，便于现有 SDK 直接接入；网关特有错误码通过协议错误体中的 `code` 字段与响应头 `x-penstock-error-code` 暴露。
- 请求/响应编码：`application/json; charset=utf-8`；流式为 `text/event-stream`。
- 响应头：
  - `x-request-id`：网关生成的请求 ID（UUIDv7），所有响应都返回。
  - `traceparent`：W3C Trace Context（网关生成或透传）。
  - `x-penstock-error-code`：仅错误响应返回。
  - `Retry-After`：当前收费入口仅在本地 RPM/TPM 拒绝时返回（秒），不转发上游建议。
- 请求体大小上限 10MB，超限返回 `413 PAYLOAD_TOO_LARGE`。请求体须在 30 秒内完整送达，否则取消读取并返回 `400 INVALID_REQUEST`。
- SSE 响应头：`Content-Type: text/event-stream`、`Cache-Control: no-cache`、`X-Accel-Buffering: no`；无数据时每 15 秒发送注释行 `: ping\n\n`。

---

### 1.1 当前可用的文本开发入口

本节属于 MVP 文本链路增量，不表示完整 MVP 已验收。显式开发模式仅实现 GET `/v1/models`、POST `/v1/chat/completions` 和 POST `/v1/messages`。响应携带 `x-penstock-mode: unbilled-development`。访问 Key 从运行环境注入，OpenAI 入口读取 Bearer，Anthropic 入口读取 x-api-key 并要求 `anthropic-version=2023-06-01`，不接受 Cookie、Basic 或查询参数鉴权。该入口不接入生产 Virtual Key、租户、限流或账务，也不接受 §5 的管理身份。

支持文本、开头的 system 消息、非流式与 SSE、max_tokens、temperature、top_p、停止词与真实 provider usage。逻辑模型通过启动配置绑定上游，响应返回逻辑模型别名，客户端凭证不透传。图片、工具、推理字段与结构化输出被明确拒绝，能力详情见技术设计 §5。

当前限制包括 Anthropic message_start 在未知 usage 时省略该字段，最终 message_delta 补已知计数，不承诺严格依赖初始 usage 的 SDK 兼容。OpenAI 流式上游必须支持 stream_options.include_usage，暂不对该字段执行自动降级重试。当前不主动生成 SSE 心跳。缺省首字 5 秒、空闲 15 秒和总时长 300 秒，错误在首帧前返回协议 JSON 状态，提交后 Anthropic 输出 error 事件，OpenAI 结束异常流，不伪造成功结束标记。

开发入口不收费，不提供 RPM/TPM 保护。开发配置和独立 JAR 验证见运维手册 §3.6。

### 收费请求契约

[ADR-0019](./adr/0019-billed-http-boundary.md) 的非流式入口仅在业务监听提供。收费模式须显式启用，与开发模式互斥。仅接受 `POST /v1/chat/completions` 和 `POST /v1/messages` 的非流式文本请求，OpenAI 使用单个 `Authorization: Bearer <Virtual Key>`，Anthropic 使用单个 `x-api-key` 与 `anthropic-version: 2023-06-01`。不读取管理会话、查询参数、客户端租户或限额声明。`stream: true` 返回 `400 UNSUPPORTED_CONVERSION`。

- 每个新操作由客户端生成随机 UUIDv4，使用单个 `Idempotency-Key` 头（小写、带连字符的标准形式）。缺失、重复或格式不符返回 `400 INVALID_REQUEST`。重试复用原值，不能用 `x-request-id` 或 `traceparent` 代替。
- 每次尝试独立鉴权和限流。准入后若同租户请求号已持久占用，即使参数不同也返回 `409 BILLING_REQUEST_CONFLICT`，不重发、不回放、不披露原请求状态。预扣前被拒绝不会占号。超时、断线或冲突均不能据此判定是否扣费；换号是新操作。未提供请求状态查询。
- 本地 RPM/TPM 超限返回 `429` 和 `Retry-After`（Redis 计算的整秒数，1–61）。单次预留超过策略上限时需调整请求，等待本身不能保证放行。余额不足返回 `402`，依赖故障拒绝。已派发后不重试、不切换上游；无完整可信用量时不返回成功。上游 429 映射为 `503 UPSTREAM_UNAVAILABLE`，不转发其头或错误正文。

---

## 2. 数据面端点

下表包括目标能力。当前收费入口只开放上述两个 POST，不支持流式或 `/v1/models`。

### 2.1 OpenAI 兼容

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| `POST` | `/v1/chat/completions` | 聊天补全，支持 `stream=true`；认证 `Authorization: Bearer sk-pen-...` |
| `POST` | `/v1/embeddings` | 文本向量，非流式 |
| `GET` | `/v1/models` | 返回当前 Key 可见的逻辑模型列表（OpenAI `list` 格式）。生产目标按技术设计 §6.6 过滤并去重，不返回物理渠道、价格或健康状态 |

### 2.2 Anthropic 兼容

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| `POST` | `/v1/messages` | 消息补全，支持 `stream=true`；认证 `x-api-key: sk-pen-...` 与 `anthropic-version` 头（透传/校验） |

### 2.3 Gemini 兼容

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| `POST` | `/v1beta/models/{model}:generateContent` | 非流式生成 |
| `POST` | `/v1beta/models/{model}:streamGenerateContent` | 流式生成；支持 `?alt=sse`；认证 `x-goog-api-key` 或查询参数 `key` |

### 2.4 通用请求头（可选）

| 请求头 | 说明 |
| :--- | :--- |
| `x-penstock-cache: off` | 本次请求跳过语义缓存（仅对允许的 Key 生效） |
| `x-request-id` | 调用方自带的请求 ID（仅用于日志关联，不保证唯一性，网关仍生成内部 ID） |

### 2.5 MCP 端点

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| `POST` | `/mcp/{workspace}` | JSON-RPC 2.0 请求；响应为 `application/json` 或 `text/event-stream`；认证 `Authorization: Bearer sk-pen-...` |
| `GET` | `/mcp/{workspace}` | 服务端推送 SSE 流（需携带 `Mcp-Session-Id`） |

---

## 3. 统一错误码

### 3.1 错误码表

| 错误码 | HTTP | 默认消息 | 触发场景 |
| :--- | :---: | :--- | :--- |
| `INVALID_REQUEST` | 400 | Invalid request | 请求体非法、缺少必填字段、参数越界 |
| `UNSUPPORTED_CONVERSION` | 400 | Unsupported protocol conversion | 关键能力无法在目标协议表达（如多模态发往纯文本模型） |
| `CONTEXT_LENGTH_EXCEEDED` | 400 | Context length exceeded | 输入超过逻辑模型上下文限制 |
| `GUARDRAIL_BLOCKED` | 400 | Request blocked by guardrail | 敏感词 `BLOCK` 策略命中 |
| `AUTHENTICATION_FAILED` | 401 | Invalid or missing API key | Key 缺失/格式错误/校验失败 |
| `KEY_EXPIRED` | 401 | API key expired | Key 已过期 |
| `KEY_DISABLED` | 401 | API key disabled | Key 被禁用 |
| `QUOTA_EXHAUSTED` | 402 | Insufficient quota | 余额不足以完成预扣 |
| `PERMISSION_DENIED` | 403 | Model not allowed for this key | 模型不在白名单或端点无权限 |
| `MODEL_NOT_FOUND` | 404 | Model not found | 逻辑模型不存在或未启用 |
| `BILLING_REQUEST_CONFLICT` | 409 | Billing request already exists | 收费预扣确认同租户请求号已存在，两种文本协议均使用 `invalid_request_error` |
| `PAYLOAD_TOO_LARGE` | 413 | Payload too large | 请求体或 SSE 行超限 |
| `RPM_LIMIT_EXCEEDED` | 429 | RPM limit exceeded | RPM 超限 |
| `TPM_LIMIT_EXCEEDED` | 429 | TPM limit exceeded | TPM 超限 |
| `UPSTREAM_REJECTED` | 400 / 502 | Upstream rejected request | 上游返回不可重试的 4xx（不透传正文） |
| `UPSTREAM_ERROR` | 502 | Upstream error | 上游返回 5xx 且全部重试失败 |
| `UPSTREAM_UNAVAILABLE` | 503 | No healthy upstream channel | 无可用渠道 / 全部 Fallback 失败 |
| `UPSTREAM_TIMEOUT` | 504 | Upstream timeout | 全部候选均超时 |
| `PROTOCOL_CONVERSION_ERROR` | 502 | Protocol conversion failed | 编解码内部异常 |
| `DEPENDENCY_UNAVAILABLE` | 503 | Dependency unavailable | Redis 等关键依赖不可用（fail-closed） |
| `INTERNAL_ERROR` | 500 | Internal error | 未预期异常 |

### 3.2 各协议错误响应格式

错误响应必须按**入口协议**格式返回，并同时携带 `x-penstock-error-code` 响应头。

**OpenAI 格式**

```json
{
  "error": {
    "message": "TPM limit exceeded. Retry after 12 seconds.",
    "type": "rate_limit_error",
    "param": null,
    "code": "TPM_LIMIT_EXCEEDED"
  }
}
```

`type` 映射：`invalid_request_error`（400/409/413）、`authentication_error`（401）、`permission_error`（402/403）、`not_found_error`（404）、`rate_limit_error`（429）、`server_error`（5xx）。

**Anthropic 格式**

```json
{
  "type": "error",
  "error": {
    "type": "rate_limit_error",
    "message": "TPM limit exceeded. Retry after 12 seconds.",
    "code": "TPM_LIMIT_EXCEEDED"
  }
}
```

`type` 映射：`invalid_request_error`、`authentication_error`、`permission_error`、`not_found_error`、`rate_limit_error`、`api_error`、`overloaded_error`。

**Gemini 格式**

```json
{
  "error": {
    "code": 429,
    "message": "TPM limit exceeded. Retry after 12 seconds.",
    "status": "RESOURCE_EXHAUSTED",
    "details": [
      { "@type": "type.googleapis.com/penstock.error.v1.ErrorDetail", "reason": "TPM_LIMIT_EXCEEDED", "retryAfterSeconds": 12 }
    ]
  }
}
```

`status` 映射：`INVALID_ARGUMENT`（400）、`UNAUTHENTICATED`（401）、`PERMISSION_DENIED`（403）、`NOT_FOUND`（404）、`RESOURCE_EXHAUSTED`（429）、`FAILED_PRECONDITION`（402）、`INTERNAL`（500）、`UNAVAILABLE`（503）、`DEADLINE_EXCEEDED`（504）。

### 3.3 流内错误

提交点之后上游出错时：Anthropic 入口按规范发送 `event: error` 事件；OpenAI 与 Gemini 入口关闭流（已发出的 HTTP 状态无法更改），并通过日志、指标与审计记录 `status=ABORTED` 与错误码。流开始前的所有错误都使用 §3.2 的非流式错误响应。

---

## 4. SSE 约定

- 每个事件以 `\n\n` 结束；`data:` 行内为单行 JSON。
- OpenAI 流：`data: {chat.completion.chunk}\n\n` … `data: [DONE]\n\n`。
- Anthropic 流：`event: <type>\ndata: {json}\n\n`，事件顺序遵循 Anthropic 规范。
- Gemini 流：每条 `data: {GenerateContentResponse}\n\n`，末条包含 `finishReason` 与 `usageMetadata`。
- 语义缓存命中回放时，事件序列必须与真实上游流的结构一致（包括 usage 分片与结束标记）。
- 心跳注释 `: ping` 可以被任何时刻插入，不改变事件序列。

---

## 5. 管理 API（`/admin/api/v1/**`）

### 5.1 认证与权限

当前开放以下三个认证操作和 §5.3 的四个只读目录操作，默认关闭。启用、代理和故障边界见[运维手册 §3.11](./06-deployment-operations.md#311-单实例管理登录)。所有路径相对 `/admin/api/v1`；响应采用 §5.2、`Cache-Control: no-store`，不在 URL 携带凭据。

| 操作 | 请求 | 成功 `data` |
| --- | --- | --- |
| `POST /auth/login` | `Content-Type: application/json`，`X-CSRF-Token: login`；仅接受字符串 `username`（`[A-Za-z0-9_.@-]{1,64}`，区分大小写）、`password`（非空白，最多 256 个 UTF-16 单元） | `identity`（`username`、`role`、仅租户负责人有 `tenantId` UUID）、`csrfToken`、`expiresAt`（UTC）；设置新会话 Cookie |
| `GET /auth/me` | 会话 Cookie | 与登录同形，返回同一 CSRF Token 和到期时间，不续期 |
| `POST /auth/logout` | 会话 Cookie，`X-CSRF-Token` 值为上面返回的 `csrfToken` | `{"loggedOut":true}`，删除服务端会话，Cookie `Max-Age=0` |

`__Host-penstock-admin` 限当前主机，`Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=1800`。登录前没有会话令牌，固定头要求浏览器发起非简单请求，跨域不开放预检；所有写操作若有 `Origin` 必须与服务端配置完全相同。登录后的写操作必须校验随机令牌，不能继续用 `login`。拒绝模型 Key、自动化 Token 或角色头代替 Cookie。

登录格式错、重复或额外字段、读取超过 30 秒返回 `400 INVALID_REQUEST`，超过 4096 字节为 `413 PAYLOAD_TOO_LARGE`。用户名密码不匹配、缺少有效会话或登出后再次访问为 `401 AUTHENTICATION_FAILED`。CSRF 或来源不符、无资源权限为 `403 PERMISSION_DENIED`。登录限流或锁定为 `429 RPM_LIMIT_EXCEEDED`（保守建议 `Retry-After: 900`），队列或会话容量耗尽为 `503 DEPENDENCY_UNAVAILABLE`。错误 `details` 为空对象。`ADMIN` 有全局权限，`TENANT_OWNER` 仅本租户，未声明的操作对两者都拒绝。

[OpenAPI 3.1 快照](../penstock-control/openapi.json) 是类型生成输入。`./mvnw -pl penstock-bootstrap -am test -Dtest=AdminHttpTest -Dsurefire.failIfNoSpecifiedTests=false` 用测试范围 springdoc 读取注解，在 `penstock-bootstrap/target/admin-openapi.json` 导出固定相对服务器地址的契约，并对照真实 HTTP 与快照。契约变化时先审查生成差异，再更新快照并重跑。应用 JAR 不提供 `/v3/api-docs` 或 Swagger UI。

ADR-0015 的持久 Virtual Key 为独立内部组件，创建、禁用、租户暂停/恢复与审计同事务，运行服务只能验证凭据，管理服务只能执行管理函数，不能直接读取摘要表。该组件不验证最终管理员身份，也未接入现有开发入口。创建结果包含一次性明文，响应丢失不能重取同一密钥，列表、轮换和孤儿 Key 处理待管理 API 实现。空模型/协议白名单拒绝，禁用和暂停对下一次数据库鉴权生效，已鉴权的在途调用不会自动取消。下文除认证和只读目录外的管理资源、自动化 Token 和示例请求均为后续设计。

### 5.2 响应封装

成功：

```json
{
  "code": "OK",
  "message": "success",
  "data": { },
  "requestId": "0193..."
}
```

失败（HTTP 状态码同时反映错误类别）：

```json
{
  "code": "VERSION_CONFLICT",
  "message": "Resource was modified by another user",
  "details": { "currentVersion": 8 },
  "requestId": "0193..."
}
```

分页响应 `data`：`{ "items": [], "total": 0, "page": 1, "size": 20 }`。分页参数：`page`（从 1 开始）、`size`（默认 20，最大 100）。

管理面专用错误码：`RESOURCE_NOT_FOUND`（404）；规划 `VERSION_CONFLICT`（409）、`RESOURCE_IN_USE`（409，如删除仍被引用的模型）、`VALIDATION_FAILED`（422，带 `details.fields`）。

### 5.3 资源与端点概览

**已开放的只读目录**（FR-2.1、FR-6.1、FR-6.4）：仅 `ADMIN` 会话可读。未登录 401，`TENANT_OWNER` 403，授权先于参数检查和资源查找。无启用网关时列表为空；详情找不到时返回 `404 RESOURCE_NOT_FOUND`，不回显输入。列表 `data` 按 §5.2 分页，详情 `data` 与单个列表项相同。

| 路径（仅 GET） | 可选过滤条件 | 返回字段 |
| --- | --- | --- |
| `/logical-models`、`/logical-models/{id}` | 列表 `name`：模型名子串，区分大小写，1–128 个 UTF-16 单元 | `id`、`name`、`maxOutputTokens`、`channelCount` |
| `/channels`、`/channels/{id}` | 列表 `logicalModelId`：模型目录 ID；`protocol`：`OPENAI` 或 `ANTHROPIC`。同时提供时取交集 | `id`、`logicalModelId`、`logicalModelName`、`channelId`（模型内标识）、`protocol` |

使用列表返回的 `id` 查询详情，不用原始模型名或 `channelId` 拼路径。模型 ID 为名称的 UTF-8 无填充 Base64url；渠道 ID 为模型 ID、`.` 和模型内标识的组合。标识不作为凭据。按模型名、再按模型内标识以 Java 字符串自然序升序排列，不表示路由优先级。过滤后再分页，`page` 为 1–2147483647，`size` 为 1–100，超出结果集返回空页。非法分页、空白或超长过滤值、未知协议、重复或未声明参数返回 `400 INVALID_REQUEST`。

只投影启动配置，不返回地址、凭据、物理模型、健康或计费信息，不执行预览、连通性测试、模型调用或写操作。下表为整体规划，实际开放范围仅限上述 GET 和 §5.1 认证操作。

| 资源 | 端点 | 说明 |
| :--- | :--- | :--- |
| 认证 | `POST /auth/login`、`POST /auth/logout`、`GET /auth/me` | 会话管理 |
| 租户 | `GET/POST /tenants`、`GET/PUT /tenants/{id}`、`GET /tenants/{id}/balance`、`POST /tenants/{id}/quota-adjustments`、`GET /tenants/{id}/quota-adjustments` | 租户与额度（充值/扣减留痕） |
| Virtual Key | `GET/POST /virtual-keys`、`GET/PUT/DELETE /virtual-keys/{id}` | 创建时响应包含一次性明文 `plainKey` |
| 分类/端点 | `GET/POST /categories`、`GET/POST /endpoints`、`PUT/DELETE /endpoints/{id}` | 四层模型第一、二层 |
| 逻辑模型 | `GET/POST /logical-models`、`GET/PUT/DELETE /logical-models/{id}`、`PUT /logical-models/{id}/endpoints`、`PUT /logical-models/{id}/routing-order` | 路由策略、默认输出上限、语义缓存配置、端点绑定与优先级 |
| 渠道 | `GET/POST /channels`、`GET/PUT/DELETE /channels/{id}`、`POST /channels/{id}/test` | API Key 只写不回显；连通性测试返回 TTFT 与状态 |
| MCP Server | `GET/POST /mcp-servers`、`GET/PUT/DELETE /mcp-servers/{id}`、`POST /mcp-servers/{id}/test` | 工作区、传输协议、URL、命名空间前缀 |
| MCP Tool ACL | `GET/PUT /mcp-tool-acls?keyId=...`、`PUT /mcp-tool-acls/batch` | 按 Key 配置工具允许/拒绝、QPS、参数规则 |
| 护栏 | `GET/POST /guardrail/keywords`、`PUT/DELETE /guardrail/keywords/{id}`、`GET/PUT /guardrail/pii-rules` | 词库与 PII 规则 |
| 语义缓存 | `GET /semantic-cache/stats`、`POST /semantic-cache/purge` | 统计与按租户/模型清理 |
| 调用审计 | `GET /audit/usage`、`GET /audit/usage/{requestId}`、`GET /audit/usage/export` | 多维检索与详情、CSV 导出 |
| MCP 审计 | `GET /audit/mcp`、`GET /audit/mcp/{id}` | 工具调用审计 |
| 统计 | `GET /stats/overview`、`GET /stats/timeseries`、`GET /stats/channels-health` | 大盘数据 |
| Playground | `POST /playground/chat`、`POST /playground/embeddings` | 后端代理调用数据面并返回 SSE/JSON |
| 系统 | `GET /system/nodes`、`GET /system/config-version`、`POST /system/config-sync` | 节点与配置同步状态 |

#### 5.3.1 路由诊断的权限与副作用（提案）

以下约束供后续 OpenAPI 评审使用，不增加已开放的 HTTP 端点。关联 FR-6.1、FR-6.4 与[技术设计 §6.6](./02-technical-design.md#66-模型目录路由预览与真实探测)。

- 路由预览仅限 `ADMIN`。输入只引用配置及能力条件，禁止提交自定义 URL、凭据、Prompt 或指定真实调用要使用的渠道。预览的端点与字段待 OpenAPI 定稿。
- `POST /channels/{id}/test` 仅限 `ADMIN`。测试指定已保存渠道，记录操作者和结果，不允许失败后改测备用渠道。对该操作独立限流，探测状态不授予业务调用权限。
- `/audit/usage` 的列表、详情、导出使用相同的服务端租户约束与字段裁剪。按内部请求号关联，调用方提供的 `x-request-id` 不能单独作为查询凭据。`TENANT_OWNER` 不得获取其他租户的记录、物理渠道或上游原始报错。

### 5.4 关键请求/响应示例

**创建 Virtual Key**

```http
POST /admin/api/v1/virtual-keys
Content-Type: application/json
X-CSRF-Token: ...

{
  "tenantId": 12,
  "name": "prod-agent",
  "allowedModels": ["coding-fast", "chat-default"],
  "rpmLimit": 600,
  "tpmLimit": 200000,
  "expiresAt": "2027-01-31T00:00:00Z"
}
```

```json
{
  "code": "OK",
  "message": "success",
  "data": {
    "id": 101,
    "name": "prod-agent",
    "keyPrefix": "{{VIRTUAL_KEY_PREFIX}}",
    "plainKey": "{{VIRTUAL_KEY_RETURNED_ONCE}}",
    "allowedModels": ["coding-fast", "chat-default"],
    "rpmLimit": 600,
    "tpmLimit": 200000,
    "enabled": true,
    "expiresAt": "2027-01-31T00:00:00Z"
  },
  "requestId": "0193..."
}
```

> `plainKey` 仅在创建响应中出现一次，后续查询不返回。

**渠道连通性测试**

```http
POST /admin/api/v1/channels/42/test
```

```json
{
  "code": "OK",
  "message": "success",
  "data": {
    "reachable": true,
    "statusCode": 200,
    "ttftMs": 412,
    "model": "gpt-4o-mini",
    "probeText": "pong"
  },
  "requestId": "0193..."
}
```

**租户额度调整**

```http
POST /admin/api/v1/tenants/12/quota-adjustments
{
  "amountMicros": 50000000,
  "reason": "月度充值"
}
```

该管理 API 尚未实现。按 ADR-0012，后续调整必须在 PostgreSQL 单事务中更新权威账户并追加稳定操作号的账务记录。同一操作号同参数返回已有结果，参数不同返回冲突。不能跨 Redis 与 PG 补偿后宣称原子完成。当前独立组件提供内部 `credit` 正额入账和 `resolve` 未知请求处置，均没有 HTTP 端点。内部 resolve 要求稳定操作号、操作者 UUID、动作、固定原因及证据摘要，支持确认用量结算或明确费用豁免，语义见 ADR-0013。组件不验证管理员身份或证据真实性，控制面接入时必须先完成授权与审批，不得直接绑定到公开请求体。管理角色、人工调账及负额调整仍待实现。

FR-3.10 的内部只读对账组件支持单账户和最多 256 条的 UUID 游标分页，比较账户余额/冻结额与事件、未结请求总额，并提示 UNKNOWN 和过期请求。它只授予可信人工操作服务，当前没有 HTTP 查询、周期调度或告警端点，也不自动修复财务差异。

---

## 6. 兼容性与版本

- 数据面路径与主流厂商 API 保持一致；网关不改变厂商请求/响应语义，只补充 `x-penstock-*` 头与错误 `code` 字段。
- 管理 API 版本通过路径 `/admin/api/v1` 管理；破坏性变更升级为 `v2`，旧版本至少保留一个 minor 周期。
- 协议映射规则变更必须同步更新契约测试与 `02-technical-design.md` §5.3。
