# Penstock

**云原生 AI & MCP 统一流量网关** — 基于 Java 21 + Spring Boot 4.2.1 + Spring WebFlux (Reactor Netty) 构建。

Penstock 位于业务应用、AI Agent 与异构大模型（OpenAI / Anthropic / Gemini / DeepSeek 等）及下游 MCP Server 之间，提供协议双向流式互转、四层智能路由、TTFT 感知高可用、分布式双维限流与两阶段预扣结算、MCP 统一聚合与 Tool ACL 治理、Prompt 护栏及 `pgvector` 多租户语义缓存。

> 当前处于 **MVP 开发阶段**。M0 已通过本地与远程验收，双协议文本编解码和有界转发已交付。默认只开放探针与指标，可显式启用未计费开发入口或固定渠道非流式收费入口，二者互斥。控制台已接入可选的单实例管理登录，尚无业务管理页面。生产鉴权计费、完整路由治理尚未交付，以下能力表描述产品目标。

---

## 核心能力

| 能力域 | 说明 |
| :--- | :--- |
| 多协议统一接入 | OpenAI `/v1/chat/completions`、`/v1/embeddings`、`/v1/models`；Anthropic `/v1/messages`；Gemini `/v1beta/models/{model}:generateContent` / `:streamGenerateContent` |
| 双向流式互转 | 任意入口协议 ↔ 任意上游厂商，支持 SSE、`tool_calls` / `function_calling`、多模态、思考链字段与 `usage` 映射 |
| 四层路由与高可用 | `Category → Endpoint → Logical Model → Channel`，支持加权轮询 / 成本优先 / 延迟 EMA；TTFT 与 Chunk Idle 双超时、首字前跨厂商 Fallback、渠道级熔断 |
| 鉴权、限流与计费 | Virtual Key（前缀 + 哈希）、Redis Lua 滑动窗口 RPM/TPM、两阶段 Reserve/Reconcile、PostgreSQL 权威事件与恢复（ADR-0012） |
| MCP 统一治理 | `/mcp/{workspace}` 聚合多个下游 MCP Server、命名空间前缀、`tools/list` ACL 过滤、`tools/call` 限流/规则拦截/审计 |
| 护栏与语义缓存 | Aho-Corasick 敏感词、PII 脱敏与流式还原；租户/模型/上下文/参数严格隔离的 `pgvector` 语义缓存与 SSE 回放 |
| 控制面与可观测 | 配置热更新（版本化 + Pub/Sub + 定期对账）、Prometheus 指标、OTel Trace、管理控制台 |

---

## 架构总览

```mermaid
flowchart LR
    subgraph Clients["调用方"]
        APP["业务应用 / AI Agent"]
        SDK["OpenAI / Anthropic / Gemini SDK"]
        CONSOLE["管理控制台 (penstock-ui)"]
    end

    subgraph Gateway["Penstock 网关节点 (penstock-bootstrap)"]
        direction TB
        DP["数据面<br/>Filter Pipeline · 协议编解码 · 路由 · Fallback<br/>MCP 代理 · 护栏 · 语义缓存"]
        CP["控制面<br/>/admin/api/v1/** · 配置 CRUD · 热更新广播 · 统计聚合"]
        LEDGER["持久账务<br/>PostgreSQL 事务与权威事件"]
    end

    subgraph Infra["基础设施"]
        REDIS[("Redis<br/>Lua 限流 · Pub/Sub · Stream")]
        PG[("PostgreSQL 16 + pgvector<br/>配置 · 账单 · 审计 · 语义缓存")]
    end

    subgraph Upstreams["上游"]
        LLM["LLM Providers<br/>OpenAI · Anthropic · Gemini · DeepSeek"]
        MCP["下游 MCP Servers<br/>Streamable HTTP / SSE"]
    end

    APP --> DP
    SDK --> DP
    CONSOLE --> CP
    DP --> REDIS
    DP --> PG
    DP --> LLM
    DP --> MCP
    CP --> PG
    CP --> REDIS
    LEDGER --> PG
```

更完整的 C4 视图、请求生命周期与状态机见 [技术方案设计文档](./docs/02-technical-design.md)。

---

## 文档导航

| 文档 | 内容 | 主要读者 |
| :--- | :--- | :--- |
| [docs/README.md](./docs/README.md) | 文档索引、阅读路径与维护约定 | 所有人 |
| [AGENT.md](./AGENT.md) | 多 Agent 协同规范、模块边界、编码红线、质量门禁 | AI Coding Agent / 协作者 |
| [01 功能需求规格说明书 (PRD)](./docs/01-functional-requirements.md) | 需求编号、验收标准、非目标与指标定义 | 产品 / 研发 / 测试 |
| [02 技术方案设计](./docs/02-technical-design.md) | 架构视图、请求生命周期、协议/路由/治理/MCP 设计、故障矩阵 | 后端 / 架构 |
| [03 管理控制台 UI/UX 设计](./docs/03-ui-ux-design.md) | 信息架构、页面交互、设计令牌、状态与可访问性规范 | 前端 / 设计 |
| [04 API 设计规范](./docs/04-api-design.md) | 数据面端点、错误码与协议错误格式、SSE 约定、管理 API | 后端 / 前端 / 接入方 |
| [05 数据模型与 Redis 键空间](./docs/05-data-model.md) | PostgreSQL 表结构、索引/分区、Redis Key 与 Lua 设计 | 后端 / DBA |
| [06 部署与运维手册](./docs/06-deployment-operations.md) | 本地编排、配置参考、优雅停机、SLO 与运维 Runbook | SRE / 运维 |
| [07 测试策略](./docs/07-testing-strategy.md) | 测试金字塔、泄漏/压测/混沌方案、CI 门禁 | QA / 后端 |
| [08 同类项目参考](./docs/08-reference-projects.md) | New API、Sub2API 等中转站的路由、限额与审计设计对照及改进建议 | 架构 / 研发 |
| [09 M0 工程说明](./docs/09-development-baseline.md) | M0 交付范围与历史验收记录 | 后端 / QA |
| [10 MVP 增量交付](./docs/10-mvp-progress.md) | 当前 MVP 增量、验证结果与未交付边界 | 后端 / QA |
| [11 产品开发路线图](./docs/11-fullstack-development-roadmap.md) | 网关、管理控制台和运维能力的开发阶段与验收条件 | 全体开发者 |
| [12 并行开发与交付规范](./docs/12-collaboration.md) | 任务分工、变更审查、CI 验收与交接 | 全体开发者 |
| [术语表](./docs/GLOSSARY.md) | 统一术语与缩写 | 所有人 |
| [架构决策记录 (ADR)](./docs/adr/README.md) | 关键选型的背景、决策与取舍 | 架构 / 评审 |

---

## 模块规划

| 模块 | 职责 | 状态 |
| :--- | :--- | :--- |
| `penstock-common` | Canonical IR、SPI 接口、统一错误码、公共 DTO（零框架依赖） | 已建立模块、错误码及首个文本 IR / 协议 SPI 契约，其他能力待实现 |
| `penstock-protocol` | OpenAI / Anthropic / Gemini 编解码与增量 SSE 状态机 | OpenAI / Anthropic 文本编解码及 SSE 已实现，其他能力待实现 |
| `penstock-core` | 响应式 Filter Pipeline、四层路由、负载均衡、TTFT Fallback | 有界文本转发、顺序 Fallback、超时/取消与受控开发入口已实现，完整治理待实现 |
| `penstock-governance` | Virtual Key 鉴权、Redis Lua 限流、两阶段预扣结算、护栏、语义缓存 | 持久 Virtual Key、Redis 按 Key 限流与 PostgreSQL 账务已接入可选的非流式收费入口 |
| `penstock-mcp` | MCP Streamable HTTP / SSE 代理、JSON-RPC 2.0 拦截、Tool ACL 与审计 | 模块骨架 |
| `penstock-control` | 控制面 REST API、配置热更新广播、统计聚合 | 模块骨架 |
| `penstock-bootstrap` | Spring Boot 启动入口、自动装配、可观测性暴露、E2E 测试 | 启动入口、探针、指标与安全边界测试已加入 |
| `penstock-ui` | Vue 3 + TypeScript 管理控制台 | 登录、会话、角色导航和访问范围；[本地演示](#管理控制台) |

编译期依赖规则：业务模块只允许依赖 `penstock-common`，模块间协作一律通过 `penstock-common` 中的 SPI 接口，由 `penstock-bootstrap` 在运行时装配（详见 `AGENT.md`）。

---

## 快速开始

安装 JDK 21 即可构建和启动 M0。Maven Wrapper 首次运行需要联网下载已校验的 Maven 3.9.16 和构建依赖。

```bash
# 构建七个后端模块，运行测试、架构约束、覆盖率检查，生成 SBOM
./mvnw clean verify

# 启动打包后的 WebFlux 应用
java -jar penstock-bootstrap/target/penstock-bootstrap-0.1.0-SNAPSHOT.jar

# 在另一个终端检查服务
curl http://127.0.0.1:9090/actuator/health/readiness
curl http://127.0.0.1:9090/actuator/prometheus
```

Windows PowerShell 使用 `.\mvnw.cmd clean verify` 和 `curl.exe`。M0 不连接数据库、Redis 或真实模型服务，无需提供业务密钥。

业务监听默认为 `127.0.0.1:8080`，独立管理监听默认为 `127.0.0.1:9090`。默认仅公开健康探针和管理端口的 Prometheus，业务调用仍被拒绝。显式开发模式支持 `/v1/models`、`/v1/chat/completions` 与 `/v1/messages`，不启用生产账务，配置与限制见 [运维手册 §3.6](./docs/06-deployment-operations.md#36-显式启用未计费开发网关)。

```bash
# 无需真实 Key，启动最终 JAR 和本地模拟上游，验证八种文本/SSE 组合后自动退出
python -I scripts/smoke_gateway.py
```

### 非流式收费入口

`penstock.gateway.billed-enabled` 默认关闭。显式启用后，只在业务监听接受 `POST /v1/chat/completions`、`POST /v1/messages` 的非流式文本。每次操作须有持久 Virtual Key 和单个小写 UUIDv4 `Idempotency-Key`。重试复用原号，准入后已占号返回 409，不重放响应。每模型只有一个固定渠道，不重试、不回退；派发后缺少完整用量时保留冻结额，不能根据超时或冲突推断扣款结果。

先构建 JAR，再运行 `python -I scripts/smoke_billed.py`。脚本只使用 Docker 临时 PostgreSQL 16、Redis 7 和本机模拟上游，无需真实凭据。部署前必须单独执行迁移、最小授权和业务初始化，详见[运维手册 §3.12](./docs/06-deployment-operations.md#312-非流式收费入口)与[请求契约](./docs/04-api-design.md#收费请求契约)。不提供流式收费、自动对账调度或生产就绪保证。

### 管理控制台

`penstock-ui` 使用 Vue 3、TypeScript、Vite、Vue Router、Pinia 和 Naive UI。只接入[单实例管理认证](./docs/04-api-design.md#51-认证与权限)，不依赖 PostgreSQL、Redis 或模型密钥。业务大盘、渠道和计费页面尚未接入。

先运行上面的 `clean verify` 生成 JAR，无需另起服务。安装 Node.js **24.16.0**（见 `.nvmrc`）、npm **11.13.0**，确保 JDK 21 的 `java`、`keytool` 在 PATH 中。以下命令在仓库根目录开始：

```bash
cd penstock-ui
npm ci
npm run build       # 从 ../penstock-control/openapi.json 生成类型并输出 dist/
npm run typecheck   # 重新生成类型，执行 vue-tsc --noEmit
npm run lint
npm test
npx playwright install chromium  # 首次安装浏览器；已有 Chrome 时见下方
npm run test:e2e    # 自动启动 JAR，以两个临时账号跑真实 HTTPS 浏览器旅程
npm run demo        # 交互演示，需要带图形界面的本地终端
```

已有 Chrome 可跳过浏览器下载，在当前终端设置 `PLAYWRIGHT_CHANNEL=chrome`（PowerShell：`$env:PLAYWRIGHT_CHANNEL='chrome'`；Bash：`export PLAYWRIGHT_CHANNEL=chrome`）。`npm run generate` 可单独运行 `@hey-api/openapi-ts`，`src/api/generated/` 随构建生成，不提交。

1. 演示时按终端提示为 `demo-admin`、`demo-owner` 分别输入不同的临时密码（不回显，不使用真实凭据）。自动化测试改用随机密码。脚本使用 Node 内置 Argon2id 和独立随机盐，仅将哈希账号目录传入 JAR。
2. 在自动打开的独立窗口登录。查看角色与到期时间，切换主题、折叠导航、刷新，再退出并换账号。管理员可查看平台范围；租户负责人只能查看自己的租户 UUID，直接访问 `/platform` 显示 403。选择「重新检查会话」不会续期。关闭窗口结束演示。
3. 脚本只监听本机随机端口，用一次性证书提供 `dist/` 和同源认证代理，保留浏览器的 `Origin`、Cookie 和 CSRF 校验。仅本次启动的浏览器为该证书公钥设置例外，不更改系统信任或常用浏览器配置。请勿在共享主机上运行或对外开放演示端口。

正式部署须自行提供受信任的独立 HTTPS 站点、前端路由回退和不缓存的同源反向代理，管理 API 不得回退到 HTML。按[运维手册 §3.11](./docs/06-deployment-operations.md#311-单实例管理登录)启用服务端认证；不部署本地演示脚本，前端不能替代服务端授权。

---

## 设计原则

1. **契约先行**：Canonical IR 与 SPI 由 `penstock-common` 统一定义，变更必须评审并同步文档。
2. **数据面零阻塞**：EventLoop 上禁止同步 DB、`.block()`、`Thread.sleep`、阻塞锁与同步文件 IO。
3. **提交点不可逆**：一旦向客户端发出首个内容字节，绝不重试，只做断流结算与错误收敛。
4. **额度与账单可审计**：预扣与结算幂等化；权威事件与对应财务变动在同一 PostgreSQL 事务提交，恢复边界见 ADR-0012。
5. **故障显式化**：每一种依赖故障都有明确的降级策略、错误码与可观测信号，不静默失败。
6. **安全默认**：最小权限、密钥不落明文、日志不记正文与密钥、默认拒绝 MCP 工具。

---

## 路线图

按可验收的端到端能力交付，详细 MVP 范围见 [功能需求 §1.4](./docs/01-functional-requirements.md#14-交付分层与-mvp-边界)。

- [x] 需求、架构、UI/UX 基线文档
- [x] M0：工程脚手架、32 项测试、打包 HTTP 冒烟及 Linux / Windows / 密钥 / 漏洞扫描远程验收通过
- [ ] MVP 收尾：把已交付的协议、持久账务、Virtual Key 和限流组件逐步接入经过授权与验证的 HTTP 调用主链路，完成真实存储集成和故障路径验收
- [ ] 全栈首条闭环：Vue 3 + TypeScript 管理控制台、OpenAPI 类型生成、管理 API、Virtual Key/渠道管理、Playground 与调用审计
- [ ] 工程化演示：无真实模型密钥的本地模拟上游、可复现启动流程、前后端 CI、可观测性与部署/恢复说明
- [ ] M1：配置版本发布/回滚、更多协议与渠道、控制台扩展
- [ ] M2：MCP、PII 护栏、语义缓存和高级路由（按产品优先级）
- [ ] 生产化：基准压测、账务故障演练、SLO 和发布演练

完整阶段和验收条件见 [产品开发路线图](./docs/11-fullstack-development-roadmap.md)。

---

## 参与贡献

- 开发规范与提交约定见 [AGENT.md](./AGENT.md)。
- 文档变更需与代码变更同 PR 提交；架构级决策需新增 ADR。
