# AGENT.md — Penstock 多 Agent 协同开发规范

> 本文件为 AI Coding Agent（及人类协作者）提供 Penstock 项目的全局上下文、架构约束、模块边界、并行开发分工与质量门禁。**任何 Agent 在修改代码前必须先阅读本文件及 `docs/` 下对应设计文档。**

---

## 1. 项目概览与核心目标

- **项目名称**：Penstock（云原生 Java AI & MCP 统一流量网关）
- **核心技术栈**：
  - 后端数据面 & 控制面：Java 21 + Spring Boot 3.4+ + Spring WebFlux (Reactor Netty) + Caffeine + Redis (Lua / PubSub) + PostgreSQL 16 (`pgvector`) + Resilience4j + JTokkit + Micrometer/OTel
  - 管理控制台前端：Vue 3 + TypeScript + Vite + Tailwind CSS / Naive UI（或 ECharts）
- **文档索引**：
  - 功能需求：`docs/01-functional-requirements.md`
  - 技术方案：`docs/02-technical-design.md`
  - UI/UX 设计：`docs/03-ui-ux-design.md`

---

## 2. 工程目录与多 Agent 并行分工边界（Ownership Matrix）

为支持多 Agent 并行开发且避免合并冲突，严格按 Maven 模块与前端目录划分职责边界：

| 模块 / 目录 | 职责范围 | 典型 Agent 角色 | 禁止越界修改 |
| :--- | :--- | :--- | :--- |
| `penstock-common/` | Canonical IR、统一错误码、SPI 接口、通用 DTO/VO | **Core Architect Agent** | 禁止引入 WebFlux/DB 具体实现依赖 |
| `penstock-protocol/` | OpenAI / Anthropic / Gemini 协议编解码与 SSE 状态机 | **Protocol Agent** | 禁止直接操作 Redis / PostgreSQL |
| `penstock-core/` | 响应式 Filter Pipeline、四层路由引擎、负载均衡、TTFT/Fallback | **Gateway Core Agent** | 禁止直接编写业务逻辑或控制面 CRUD |
| `penstock-governance/` | Virtual Key 鉴权、Redis Lua 限流、两阶段预扣结算、AC 护栏、pgvector 语义缓存 | **Governance Agent** | 禁止修改协议解析细节 |
| `penstock-mcp/` | MCP Streamable HTTP / SSE 代理、JSON-RPC 2.0 拦截、Tool ACL 与审计 | **MCP Agent** | 禁止修改 LLM 计费与路由核心 |
| `penstock-control/` | 控制面 REST API、渠道/模型/Key 管理、Pub/Sub 广播、统计聚合 | **Control Plane Agent** | 禁止在数据面路径引入阻塞 JDBC 调用 |
| `penstock-bootstrap/` | Spring Boot 主入口、自动装配、Prometheus/OTel 暴露、集成测试 | **Infra & QA Agent** | 仅负责装配与端到端测试 |
| `penstock-ui/` | Vue 3 管理控制台（大盘、渠道、Key、MCP、Playground、审计） | **Frontend Agent** | 严禁修改后端 Java 代码；接口以 OpenAPI 契约为准 |

### 跨模块协作铁律
1. **契约先行**：涉及 `penstock-common` 中的 Canonical IR 或 SPI 接口变更，必须由主协调 Agent 统一修改并提交，再通知下游 Agent 拉取。
2. **接口隔离**：模块间只通过 `penstock-common` 定义的接口通信，禁止跨模块直接注入内部实现类。

---

## 3. 数据面性能与编码铁律（红线）

所有编写数据面代码（`penstock-core`、`penstock-protocol`、`penstock-governance`、`penstock-mcp`）的 Agent **必须严格遵守**：

1. **零阻塞原则**：数据面运行在 Reactor Netty EventLoop 线程上，**严禁**调用 `Thread.sleep()`、同步 JDBC、`.block()`、同步文件 IO 或阻塞锁。
2. **零堆外内存泄漏**：处理 `Flux<DataBuffer>` 时，凡被丢弃、转换或异常中断的 `DataBuffer` 必须确保正确 `DataBufferUtils.release()`，并在测试中启用 Netty `ResourceLeakDetector.Level.PARANOID` 验证。
3. **全链路响应式**：所有 IO（Redis、WebClient、R2DBC/异步批量队列）均返回 `Mono<T>` 或 `Flux<T>`。
4. **断流计费保障**：流式响应必须挂载 `doOnCancel` 与 `doOnError` 钩子，确保客户端主动断开时依然触发两阶段额度结算（Reconcile）。
5. **Java 21 现代语法**：优先使用 `record`、`sealed interface` 和 `switch` 模式匹配建模 Canonical IR 与状态机事件。

---

## 4. Git 工作流与提交规范

- **分支策略**：
  - `main`：受保护主干，始终保持可编译、测试通过状态。
  - `feat/<module>-<desc>`：各 Agent 独立特性分支（如 `feat/protocol-anthropic-sse`、`feat/ui-dashboard`）。
  - `fix/<module>-<desc>`：缺陷修复分支。
- **Commit Message 规范（Conventional Commits）**：
  - `<type>(<scope>): <subject>`
  - `type`：`feat` | `fix` | `docs` | `refactor` | `perf` | `test` | `chore`
  - `scope`：`common` | `protocol` | `core` | `governance` | `mcp` | `control` | `ui` | `infra`
- **合并前自检**：
  - 后端改动必须通过 `mvn test`。
  - 前端改动必须通过 `npm run build` 与类型检查。

---

## 5. 文档与变更同步

- 新增 API 端点或修改请求/响应结构时，同步更新控制面 OpenAPI 注解及 `docs/02-technical-design.md`。
- 新增管理页面或交互变更时，同步更新 `docs/03-ui-ux-design.md`。
