# AGENT.md — Penstock 多 Agent 协同开发规范

> 本文件为 AI Coding Agent（及人类协作者）提供 Penstock 项目的全局上下文、架构约束、模块边界、并行开发分工与质量门禁。**任何 Agent 在修改代码前必须先阅读本文件及 `docs/` 下对应设计文档。**

## 协作入口

- 先核对任务范围、现有工作树、分支和 PR。按 §2 分配模块与共享文件的写入责任，避免重复开发。
- 开发者负责实现、验证和修复，协调者按 §6–§7 审查、合并并核对主干。仅执行已授权的步骤。
- [并行开发与交付规范](./docs/12-collaboration.md)说明任务交接、并行修改、CI 验收和工作树清理。个人计划、派工指令和本机会话记录保留在本地。

---

## 1. 项目概览与核心目标

- **项目名称**：Penstock（云原生 Java AI & MCP 统一流量网关）
- **核心技术栈**：
  - 后端数据面 & 控制面：Java 21 + Spring Boot 4.x + Spring WebFlux (Reactor Netty) + Caffeine + Redis (Lua / PubSub / Stream) + PostgreSQL 16 (`pgvector`) + Flyway + Resilience4j + JTokkit + Micrometer/OTel
  - 管理控制台前端：Vue 3 + TypeScript + Vite + Vue Router + Pinia；UI 组件库在首个前端增量中从 Naive UI / Element Plus 选定其一，图表使用 ECharts
  - API 契约：REST + OpenAPI 3；前端 API 类型从 OpenAPI 生成，不重复维护手写契约
- **工程基线**：JDK 21、Maven 3.9+（使用 Maven Wrapper）、Node.js 20+ / npm、Docker（本地依赖服务）
- **文档索引**：
  - 文档中心：`docs/README.md`
  - 功能需求：`docs/01-functional-requirements.md`
  - 技术方案：`docs/02-technical-design.md`
  - UI/UX 设计：`docs/03-ui-ux-design.md`
  - API 规范：`docs/04-api-design.md`
  - 数据模型：`docs/05-data-model.md`
  - 部署运维：`docs/06-deployment-operations.md`
  - 测试策略：`docs/07-testing-strategy.md`
  - 架构决策：`docs/adr/`
  - 同类项目参考：`docs/08-reference-projects.md`
  - [Java 全栈开发路线与验收清单](./docs/11-fullstack-development-roadmap.md)，多 Agent 分支分工见 §7

---

## 2. 工程目录与多 Agent 并行分工边界（Ownership Matrix）

为支持多 Agent 并行开发且避免合并冲突，严格按 Maven 模块与前端目录划分职责边界：

| 模块 / 目录 | 职责范围 | 典型 Agent 角色 | 边界约束 |
| :--- | :--- | :--- | :--- |
| `penstock-common/` | Canonical IR、统一错误码、SPI 接口、通用 DTO/VO | **Core Architect Agent** | 禁止引入 WebFlux/DB 具体实现依赖；IR/SPI 变更须经主协调 Agent 评审 |
| `penstock-protocol/` | OpenAI / Anthropic / Gemini 协议编解码与 SSE 状态机 | **Protocol Agent** | 禁止直接操作 Redis / PostgreSQL；只依赖 `penstock-common` |
| `penstock-core/` | 响应式 Filter Pipeline、四层路由引擎、负载均衡、TTFT/Fallback、熔断 | **Gateway Core Agent** | 禁止直接编写业务逻辑或控制面 CRUD；只依赖 `penstock-common` |
| `penstock-governance/` | Virtual Key 鉴权、Redis Lua 限流、两阶段预扣结算、AC 护栏、pgvector 语义缓存、账单事件 | **Governance Agent** | 禁止修改协议解析细节；只依赖 `penstock-common` |
| `penstock-mcp/` | MCP Streamable HTTP / SSE 代理、JSON-RPC 2.0 拦截、Tool ACL 与审计 | **MCP Agent** | 禁止修改 LLM 计费与路由核心；只依赖 `penstock-common` |
| `penstock-control/` | 控制面 REST API、渠道/模型/Key 管理、Pub/Sub 广播、统计聚合、管理面鉴权 | **Control Plane Agent** | 禁止在数据面路径引入阻塞 JDBC 调用 |
| `penstock-bootstrap/` | Spring Boot 主入口、自动装配、Prometheus/OTel 暴露、Flyway 装配、E2E 测试 | **Infra & QA Agent** | 仅负责装配与端到端测试 |
| `penstock-ui/` | Vue 3 管理控制台（大盘、渠道、Key、MCP、Playground、审计） | **Frontend Agent** | 严禁修改后端 Java 代码；接口以 OpenAPI 契约为准 |

### 跨模块协作铁律
1. **契约先行**：涉及 `penstock-common` 中的 Canonical IR 或 SPI 接口变更，必须由主协调 Agent 统一修改并提交，再通知下游 Agent 拉取。
2. **接口隔离**：模块间只通过 `penstock-common` 定义的接口通信，禁止跨模块直接注入内部实现类；编译期依赖关系由 ArchUnit 测试固化。
3. **单一职责**：不在自己的模块内“顺手”修改其他模块的文件；需要变更时提交 issue/说明由对应 Owner 处理。
4. **文档同步**：新增/修改 API、表结构、Redis Key、配置默认值时，在同一 PR 更新 `docs/` 对应文档。

---

## 3. 当前阶段与开发顺序

- M0 工程基线和多个 MVP 内部组件已交付，但完整 MVP 主链路、管理 API 与控制台仍未完成。精确状态以 `docs/10-mvp-progress.md`、模块源码和已验证测试为准，不能把规划功能写成已交付能力。
- 新开发任务先对照 `docs/11-fullstack-development-roadmap.md` 选定阶段，并标注阶段、对应 FR、非目标和验收条件。全栈目标是在保留网关定位的基础上补齐控制台、管理 API、端到端用户旅程和可复现演示。
- 优先交付可独立验收的纵向链路：HTTP 入口 → 身份/租户授权 → 路由与上游调用 → 计量/结算 → 管理查询与审计 → 前端展示。MVP 收费链路必须遵守对应 ADR，不能把独立组件视为已经接入。
- UI 使用 Vue 3 + TypeScript + Vite。管理 API 以 OpenAPI 契约为准，前端生成类型；关键权限和租户隔离始终在服务端实施。
- 不为简历关键词引入未解决架构负担。阶段外协议、MCP、PII、语义缓存、微服务拆分或额外中间件需有明确产品目标、故障边界与验收依据。
- 协议和渠道接入按能力逐项交付。实现者必须更新 `CapabilityProfile`、映射/降级表和契约测试，不得仅因 HTTP 请求成功就标记协议兼容。
- 新增功能前先写清故障行为、资源上限、权限边界和验收测试。未决账务 RPO、配置发布原子性或协议语义问题不得由实现者静默拍板，应新增/更新 Proposed ADR 并在交付说明中列出。

---

## 4. 数据面性能与编码铁律（红线）

所有编写数据面代码（`penstock-core`、`penstock-protocol`、`penstock-governance`、`penstock-mcp`）的 Agent **必须严格遵守**：

1. **零阻塞原则**：数据面运行在 Reactor Netty EventLoop 线程上，**严禁**调用 `Thread.sleep()`、同步 JDBC、`.block()`、同步文件 IO、阻塞锁（`synchronized` 在热路径上）或长时间 CPU 计算。CPU 密集操作（如 JTokkit 计数）必须通过有界调度器切换。
2. **零堆外内存泄漏**：处理 `Flux<DataBuffer>` 时，凡被丢弃、转换或异常中断的 `DataBuffer` 必须确保正确 `DataBufferUtils.release()`（或使用 `doOnDiscard`/`handle` 语义），并在测试中启用 Netty `ResourceLeakDetector.Level.PARANOID` 验证。
3. **全链路响应式**：所有 IO（Redis、WebClient、R2DBC/异步批量队列）均返回 `Mono<T>` 或 `Flux<T>`；禁止无界缓冲队列。
4. **断流结算保障**：流式响应必须挂载取消、错误和完成路径，并用幂等状态确保 Reconcile 最多生效一次；同时记录结算状态与账单事件状态。除非账务 ADR 已证明跨 Reconcile/事件写入的恢复语义，不得宣称端到端“恰好一次”或“100% 不丢账”。
5. **提交点不可逆**：向客户端写出首个内容分片后禁止重试或切换上游；提交前失败才允许 Fallback。
6. **Java 21 现代语法**：优先使用 `record`、`sealed interface` 和 `switch` 模式匹配建模 Canonical IR 与状态机事件。
7. **错误不泄漏**：错误响应与日志禁止包含上游 Key、Virtual Key 明文、原始 prompt/响应正文；使用 `penstock-common` 的统一错误码。
8. **幂等与原子**：预扣、结算、账单写入、配置版本更新必须可重入、幂等；跨键 Redis 操作放入单个 Lua 脚本并使用 `{tenantId}` Hash Tag。

---

## 5. 代码规范与工程约定

### 5.1 命名与包结构

- 基础包名：`io.penstock.<module>`，例如 `io.penstock.core.filter`、`io.penstock.protocol.codec.openai`、`io.penstock.governance.quota`。
- Maven 坐标：`io.penstock:penstock-<module>`；版本由父 POM 统一管理。
- 类命名：`*Filter`、`*Codec`、`*Session`、`*Service`、`*Repository`、`*Controller`、`*Properties`。
- 数据库表/列使用 `snake_case`；Java 字段 `camelCase`；JSON 字段遵循各协议原生 `snake_case`。
- 可空性使用 JSpecify 注解（`@Nullable` / `@NonNull`），公共 API 必须标注。

### 5.2 日志与错误

- 使用 SLF4J + 结构化字段（MDC 或 key-value），字段规范见 `02-technical-design.md` §12.2。
- 禁止 `System.out` / `printStackTrace()`；异常必须携带上下文并保留 cause。
- 数据面错误通过 `GatewayError`（错误码 + HTTP 状态 + 协议错误体）返回；不得把内部异常栈返回客户端。

### 5.3 配置与密钥

- 配置项集中在 `application.yml` 与 `@ConfigurationProperties`，默认值以 `docs/06-deployment-operations.md` §3 为准。
- 密钥只从环境变量/KMS 注入，禁止写入代码、测试固定值、配置文件或日志。
- 测试中的密钥使用占位值（如 `test-master-key`），不得使用真实凭证。

### 5.4 依赖管理

- 依赖版本由父 POM `dependencyManagement` 统一锁定；新增第三方依赖需在 PR 中说明理由并评估许可证与安全漏洞。
- 禁止在 `penstock-common` 引入 Spring WebFlux、R2DBC、Redis、JDBC 等实现依赖。

---

## 6. 测试与质量门禁

### 6.1 最低测试要求

- 新增/修改的业务逻辑必须有单元测试（JUnit 5 + AssertJ + Reactor `StepVerifier`）。
- 协议编解码必须覆盖能力矩阵契约测试（请求/响应/流式事件序列、差异降级和关键能力拒绝）。
- 数据面流处理必须覆盖慢客户端、取消、上游中断、背压、超限载荷和 `DataBuffer` 释放路径；不得只测正常完成。
- Redis Lua 必须针对真实 Redis（Testcontainers）测试。按 ADR-0012 实现的持久账务使用真实 PostgreSQL，必须覆盖并发预扣、重复操作、事件失败事务回滚、连接中断、主库重启、用量证据与恢复对账。Redis 重启不得丢失权威财务事实。未证明故障边界前不得声称账单“恰好一次”或“不丢失”。
- 配置发布必须测试校验失败不影响当前快照、并发版本冲突、通知丢失恢复、部分节点未应用和回滚。
- 性能结论必须附带可复现的测试脚本、环境参数与原始结果；不得把未经复现的外部 benchmark 写成项目承诺。
- 数据面流处理测试必须开启 PARANOID 泄漏检测。
- 模块依赖规则由 ArchUnit 测试验证。

### 6.2 命令

```bash
# 后端全量测试
./mvnw clean verify

# 单模块测试
./mvnw -pl penstock-protocol -am test

# 前端构建与类型检查
cd penstock-ui && npm run build && npx vue-tsc --noEmit
```

### 6.3 合并前自检（Definition of Done）

- [ ] `./mvnw clean verify` 通过（前端改动：`npm run build` 与类型检查通过）。
- [ ] 新增/修改逻辑有对应测试；未降低既有覆盖率门禁。
- [ ] 无阻塞调用、无未释放 `DataBuffer`、无未处理异常路径。
- [ ] 错误码、API、表结构、配置默认值变更已同步更新 `docs/`。
- [ ] 架构级变更已新增 ADR。
- [ ] 无密钥、无原始 prompt/响应正文进入日志或测试。
- [ ] Commit Message 符合规范。

---

## 7. Git 工作流与提交规范

- **分支策略**：
  - `main`：受保护主干，始终保持可编译、测试通过状态。
  - `feat/<module>-<desc>`：各 Agent 独立特性分支（如 `feat/protocol-anthropic-sse`、`feat/ui-dashboard`）。
  - `fix/<module>-<desc>`：缺陷修复分支。
  - `docs/<desc>`：文档类变更。
- **Commit Message 规范（Conventional Commits）**：
  - `<type>(<scope>): <subject>`
  - `type`：`feat` | `fix` | `docs` | `refactor` | `perf` | `test` | `chore`
  - `scope`：`common` | `protocol` | `core` | `governance` | `mcp` | `control` | `ui` | `infra` | `docs`
  - 示例：`feat(governance): add atomic reserve/reconcile lua scripts`
- **PR 要求**：描述变更内容、关联需求编号（如 `FR-3.4`）、测试方式与影响范围；跨模块变更需列出受影响模块 Owner。
- **并行任务认领**：先查[分支分工表](./docs/11-fullstack-development-roadmap.md#7-多-agent-分支分工)、现有 PR 和工作树。主协调 Agent 分配负责人、写入目录、共享契约和验收场景。每个开发 Agent 使用独立分支与工作树，避免重复认领或同时改写共享文件。

### 7.1 小增量合并节奏

自 2026-12-26 起，按以下节奏交付，完整 MVP 完成前也持续向 `main` 合并已验证的增量。

1. 每个特性分支只承载一个可独立验收的增量。契约、实现和必要测试可在同一增量中交付，完成后立即进入 PR 与合并流程。
2. 相对最新 `origin/main` 累计达到 5 个未合并提交，或累计开发达到 2 个工作日，也必须进入收尾，以最先触发的条件为准。跨会话继续开发时先核对分支状态和触发条件。阈值用于限制分支积累，不允许因此降低质量门禁。
3. 进入收尾后，仅继续必要的测试、缺陷修复、文档同步和评审修改，不再叠加下一项功能。尚未完成的功能保持关闭或不装配，并明确其边界；无法安全拆分时记录具体阻塞，优先解决。
4. 按用户授权推进 PR、检查与合并，无需对已授权操作重复确认。并行开发时由协调者统一执行合并，任务负责人交付 PR。用户指定的只读、暂停、仅到 PR 等范围优先，遇到需要用户决定的产品范围、权限调整或授权外的破坏性操作时另行确认。
5. 合并后从最新 `origin/main` 创建下一条特性分支。不得继续向已合并分支追加新功能。

### 7.2 合并门禁与当前批次

- 满足 §6.3，并针对实际变更执行相应的真实 PostgreSQL / Redis 集成测试和最终 JAR 冒烟。前端改动执行构建和类型检查。
- PR 的最终提交通过适用的远程 CI，包含构建、测试、密钥与依赖漏洞扫描。评审无未解决的阻断问题，且与最新 `main` 的集成状态已验证；合并队列或合并检查发现问题时先修复再合并。
- 文档准确区分已交付组件、已装配的对外能力和尚未完成的范围。阶段性合并不等于生产发布，也不等于完整 MVP 验收通过。
- 通过 GitHub PR 合并并遵守实际分支保护，不绕过检查、不强推 `main`、不擅自调整保护设置。合并后核对远程 `main` 已包含本批变更，并确认合并后 CI 结果；失败时优先修复。
- `feat/mvp-model-gateway` 已通过 PR #1 合并到 `main`。后续每个增量从最新 `origin/main` 新建特性分支，按 `docs/11-fullstack-development-roadmap.md` 的阶段推进，先在阶段 A 完成 MVP 主链路。
- 本节为人工与 Agent 执行的仓库工作流程，未配置定时任务或无人值守合并机器人。每次恢复开发和交付增量时按上述条件检查并推进。

---

## 8. 文档与变更同步

- 新增 API 端点或修改请求/响应结构时，同步更新 `docs/04-api-design.md`、控制面 OpenAPI 注解及 `docs/02-technical-design.md` 对应章节。
- 新增管理页面或交互变更时，同步更新 `docs/03-ui-ux-design.md`，并在 `docs/11-fullstack-development-roadmap.md` 更新阶段状态或验收结果（如路线有变化）。
- 新增表/Redis Key/Lua 脚本时，同步更新 `docs/05-data-model.md` 并提交 Flyway 迁移。
- 修改默认超时/限额/阈值时，同步更新 `docs/06-deployment-operations.md` §3。
