# Penstock 测试策略

> 状态：Draft · 版本：v0.3 · 更新：2026-12-31
> 目标：用自动化测试守住需求（`01-functional-requirements.md`）、架构约束（`AGENT.md`）与性能红线（NFR）。
>
> 说明：已实现与已验证范围以 `10-mvp-progress.md` 为准。本文未注明“已实现/已覆盖/已加入”的条目是后续测试计划，不代表测试已覆盖；与 ADR-0012 冲突的 Redis 账务、预扣 TTL 与 LedgerWriter 均为已废止的旧设计。

---

## 1. 测试金字塔与工具链

| 层级 | 范围 | 工具 | 运行时机 |
| :--- | :--- | :--- | :--- |
| 单元测试 | 纯函数、IR 转换、路由算法、错误码映射、状态机 | JUnit 5、AssertJ、Reactor `StepVerifier`、jqwik（可选属性测试） | 每次提交 |
| 协议契约测试 | 三协议两两组合 × 流式/非流式 × 特性矩阵 | JUnit 5 + 录制/构造的厂商 SSE 样本 + JSON Schema 校验 | 每次提交 |
| 组件集成测试 | 已实现：Redis 限流、PostgreSQL 账务与迁移；Caffeine 热更新待实现；LedgerWriter 属已废止旧 Redis 账务设计 | Testcontainers（`pgvector/pgvector:pg16`、`redis:7`） | 每次提交 |
| 上游模拟测试 | 上游 429/5xx/超时/断流/畸形 SSE、Fallback、熔断 | WireMock 或 MockWebServer（支持流式延迟与断开） | 每次提交 |
| 模块约束测试 | 编译期依赖规则、数据面无阻塞调用 | ArchUnit | 每次提交 |
| 端到端测试 | 完整网关启动 + 模拟上游 + 管理 API | Spring Boot Test + Testcontainers + WebTestClient | PR / CI |
| 性能与泄漏测试 | 10k 并发 SSE、TTFT 额外损耗、堆外泄漏 | Gatling 或 k6 + `-Dio.netty.leakDetection.level=paranoid` | Nightly / 发布前 |
| 混沌/故障注入 | Redis 宕机、PG 宕机、上游抖动、节点崩溃 | Toxiproxy / 测试容器启停 | Nightly / 发布前 |

---

## 2. 关键测试场景清单

### 2.1 协议编解码（FR-1）

- 当前协议测试共 358 项（含 356 项契约测试与 2 项协议架构测试），覆盖 OpenAI / Anthropic 文本请求、响应及 SSE 的字段边界、重复键、深度、超限、结束标记、usage、会话隔离与关键能力拒绝。协议模块单独强制分支覆盖率不低于 85%。
- 开发入口组件测试覆盖协议错误封装、首帧前 JSON 状态、提交后错误事件、10MB 请求上限、UUIDv7 与追踪元数据。真实随机端口测试覆盖两种入口 × 两种上游的文本与碎片化 Unicode SSE、实际渠道鉴权头替换、Fallback、无效 Key、Cookie/查询参数拒绝和敏感路径隔离。
- core 组件测试使用桩 codec 隔离传输行为，覆盖首字与空闲/总时长超时、Fallback 预算、提交后不重试、元数据前缀上限和取消传播。它们不能替代后续真实 HTTP 入口与模拟上游端到端测试。
- 当前仅 OpenAI / Anthropic 文本协议：两种入口 × 两种上游 × 流式/非流式八种组合，覆盖纯文本、多轮对话、system 提示、停止词、usage 映射、结束原因映射。工具定义与工具调用、工具结果、多模态图片、思考链、`tool_choice` 等尚未实现，相关测试只验证显式拒绝，不是已覆盖。
- 已实现的文本流式事件序列测试覆盖目标协议规范、跨分片 UTF-8、空流与仅 usage 流；多分片工具参数属于尚未实现的后续能力，当前只验证关键能力被拒绝。
- 当前测试验证关键能力无法转换时返回 `UNSUPPORTED_CONVERSION`；不支持字段降级指标属于尚未实现的后续设计。
- 错误响应在 OpenAI / Anthropic 两种文本入口协议下格式正确且带 `x-penstock-error-code`。

CI 同时使用 `scripts/smoke_gateway.py` 启动最终 JAR 与回环模拟上游，独立验证未计费开发模式的八种入口/上游/流式组合，临时生成测试 Key，不调用真实厂商。

### 2.2 路由与高可用（FR-2）

> 除首段“固定渠道单次调用”的现有测试外，以下条目是尚未实现的路由与高可用测试计划，不代表当前已覆盖。

固定渠道单次调用另有独立测试，验证 429 / 5xx / 超时不会 Fallback，流式或模型不匹配在网络前拒绝，真实服务器收齐请求后断开连接也只收到一次 POST。Reactor Netty 自动重试已关闭。普通开发入口的显式 Fallback 测试仍需通过。

- SWRR 权重比例统计测试（偏差 ±5%）；`COST_FIRST` 与 `LATENCY_EMA` 选择结果。
- 提交前 429/5xx/连接错误/TTFT 超时触发 Fallback；提交后错误不重试；全部候选失败返回 `503 UPSTREAM_UNAVAILABLE` / `504 UPSTREAM_TIMEOUT`（开发入口未计费）。
- 熔断状态机转换（CLOSED → OPEN → HALF_OPEN → CLOSED/OPEN）。
- 未计费非流式请求在提交前遇到可重试错误可切换渠道，总时长上限触发取消。内部收费路径按 ADR-0016 测试单次调用及无最终证据时的冻结。
- 同一请求内路由快照一致性（配置在请求中途变更不影响当前请求的候选集合）。

### 2.3 鉴权、限流与计费（FR-3）

Redis 限流组件以真实 Redis 7 验证并发 RPM / TPM 准入不超限、拒绝不计数、租户和 Key 隔离、Redis TIME、保守窗口、足量桶过期后的重试时间、TTL、非法/超大/未来状态不部分修改及断连拒绝。普通单元测试验证连接队列与重放约束、输入上限、响应格式、超时和取消，不依赖 Docker。`-Pratelimit-integration` 单独运行 Redis 集成，既有 `-Pbilling-integration` 包含全部 IT，可同时验证 PG 和 Redis。未完成 Redis Cluster、Sentinel 故障转移和生产规模性能验收。

- 持久 Virtual Key 真实 PG 测试覆盖摘要存储、前缀定位、pepper 不匹配、空模型/协议白名单拒绝、过期/禁用、租户暂停/恢复、跨租户禁用拒绝、身份表权限及审计失败整笔回滚。普通单元测试检查无明文 SQL 绑定、诊断字符串脱敏、超时拒绝、数据库错误映射与创建唯一性。当前组件未接入 HTTP，不能视为生产端点权限已完成。
- 内部非流式收费编排单测验证每次订阅仅鉴权一次，按 `(tenantId, keyId)` 查不可变快照，拒绝重复、越界、超量、缺失和读取失败。RPM 先于路由选择，编码不兼容不进入 TPM；单价缺失时路由不能构造，显式零价允许。请求模型不接受限额参数。
- `-pl penstock-governance -am -Pbilling-integration clean verify` 在 `PostgresBillingLedgerIT` 中联合运行 PostgreSQL 16、Redis 7 和测试用回环传输，覆盖 §2.7 的本地拒绝、价格快照、按租户隔离同号请求和已派发 429。无匹配策略、Redis 断连、RPM 或 TPM 拒绝时均无预扣事件、无请求记录、无上游 POST；另核对 Redis 各维实际计数。
- 内部非流式收费编排使用真实 PG 验证上游开始前已 DISPATCHED、响应返回前已结算、重复请求号只调用一次、并发重放不能清理在途所有者、取消后最终 UNKNOWN 且冻结额不变、缺失 usage 或上游错误不返回成功、余额不足不调用上游，以及预扣后禁用 Key 阻止 dispatch。取消测试等待数据库清理提交，不把上游取消通知等同于清理完成。该测试尚不包含收费 HTTP。
- 收费编排的提交确认丢失测试在真实 PG 操作成功完成后于适配层注入失败，分别覆盖 prepare、dispatch、最终检查点和 settle。验证未收到成功响应时不重复调用上游，清理不可用后持久状态仍可恢复，并发 recover / abort / settle 只产生一次扣款和 SETTLE 事件。该注入不模拟 TCP 故障或数据库驱动收到部分协议消息的时序，不替代网络层故障验收。
- 已废止旧 Redis 设计的 Lua Reserve：RPM/TPM/余额边界（恰好等于限额、超出 1 个、并发 100 请求仅 50 个成功）；不属于当前 PostgreSQL 权威账务。
- 持久账务采用 ADR-0012。真实 PG 测试覆盖账户/请求/事件共同提交、并发额度边界、重复预扣/入账/结算、检查点回退/乱序拒绝、跨租户隔离、未知状态保留冻结额、过期有界恢复与同快照对账。查询不到请求不能等同于已结算。
- 客户端断流（`doOnCancel`）与上游异常（`doOnError`）不触发成功结算：DISPATCHED 请求进入 UNKNOWN，保留冻结额并阻止该租户新预扣。
- 尚未实现：上游无 usage 时 JTokkit 估算；`stream_options.include_usage` 的自动降级。当前测试只覆盖 OpenAI 流式编码设置 `include_usage`。
- LedgerWriter：已废止的旧 Redis 账务设计（ADR-0012 已取代），不属于当前组件；不得当作当前测试覆盖。
- Flyway 真实测试覆盖 V1 升级到最新迁移、历史校验与重复执行无变更。可信调用角色的事务必须成功，但直接写表、改触发器、充值、人工处置及辅助函数调用必须失败。人工操作角色不得预扣，PUBLIC 无账务访问权限，临时表及调用者 search_path 不得改变特权函数的财务目标。
- 只读对账测试覆盖一致账户、事件差异、UNKNOWN 与过期预扣提示、单租户缺失、分页推进及运行账号拒绝访问。对账使用单条 SQL 快照，不修改财务数据，不自动修复。
- UNKNOWN 人工处置测试覆盖确认用量结算、显式费用豁免、操作者/操作号/证据摘要固定、并发重复处置、审计不可修改、事件失败整体回滚。租户存在 UNKNOWN 或过期未恢复请求时，之前取得的预扣也不能开始新 DISPATCH。
- 账务依赖不可用或提交结果不明时拒绝新计费请求。真实 PG 测试终止未提交事务连接、制造事件唯一约束冲突并强制停止数据库进程，验证回滚和恢复。只读返回、元数据错误映射与超时取消另有单元测试。账务不提供 FAIL_OPEN。Redis 限流故障策略另行验证。

### 2.4 MCP（FR-4）

> 以下为尚未实现的 MCP 测试计划，不代表当前已覆盖。

- `initialize` 扇出与 `Mcp-Session-Id` 映射；节点重启后会话从 Redis 恢复。
- `tools/list` 聚合、分页、命名空间前缀、长度超限跳过、ACL 默认拒绝。
- `tools/call` ACL/QPS/参数规则拦截与对应 JSON-RPC 错误码；审计落库与脱敏。
- 下游 Server 不可用/超时不影响其他 Server。

### 2.5 护栏与语义缓存（FR-5）

> 以下为尚未实现的护栏与语义缓存测试计划，不代表当前已覆盖。

- AC 自动机敏感词匹配、规范化、动作（BLOCK/ALERT/MASK）、热重建与失败回退旧版本。
- PII 脱敏与占位符还原，覆盖占位符跨 SSE 分片拆分。
- 语义缓存准入条件（温度、tools、header 关闭）；作用域隔离（不同租户/上下文/参数不命中）。
- 缓存命中流式回放契约校验；`cost_micros=0`、`cache_hit=true`；embedding 超时 fail-open。
- 缓存清理与阈值调整。

### 2.6 控制面与可观测性（FR-6/FR-7）

> 以下为尚未实现的控制面与可观测性测试计划，不代表当前已覆盖。

- 配置更新乐观锁冲突（409）、变更广播、节点失效刷新、epoch 对账自愈、冷启动就绪。
- 管理 API 权限矩阵（ADMIN / TENANT_OWNER）与租户隔离；登录限流与锁定。
- 指标名称与标签存在性；TraceId 透传与 `x-request-id` 返回；健康检查状态。

### 2.7 中转站场景回归

以下为[中转站对照](./08-reference-projects.md)衍生的回归场景。内部收费联合测试使用 `ChatCompletionAttempt` 测试适配器分别统计回环 A、B 收到的 POST，用真实 Redis 和 PostgreSQL 核对窗口计数、调用绑定和账务事件。上游成功时由适配器提供固定 usage，不测试厂商协议解析。不同场景隔离租户；开发入口回退、收费 HTTP 及伪造请求头不在此联合测试范围。

**同一个 429，三种预期**（FR-2.3、FR-3.3、FR-3.5、FR-6.1）。A 返回 429，B 正常且有完整用量。开发入口配置 A → B，收费组件只绑定 A。

| 触发条件 | A / B 收到的 POST | 应核对的事实 |
| --- | --- | --- |
| 本地 TPM 拒绝 | 0 / 0 | RPM 已消耗，拒绝的 TPM 不增加，无预扣。装配后应返回 `429 TPM_LIMIT_EXCEEDED` 和 `Retry-After`，不记渠道失败 |
| 开发入口收到 A 的 429 | 1 / 1 | 首个有效内容前切换一次，返回 B 的结果，不产生账务记录 |
| 内部收费已派发，A 返回 429 | 1 / 0 | 无最终证据，清理成功后为 `UNKNOWN`，冻结额保留。同租户同号重放时 A/B 的 POST 数均不变，重放仍消耗已准入的 RPM、TPM |

**可复算的价格样例**（FR-3.4、FR-3.7）。固定输入上限 1000，`maxTokens=200`，输入、输出每百万 Token 分别为 1500、2500 micros。按 [V1 账务函数](../penstock-governance/src/main/resources/db/billing/V1__durable_billing.sql) 分项向上取整。TPM 预留 1200，冻结 `ceil(1.5) + ceil(0.5) = 3` micros。上游实际用量为 400、100 时结算 `ceil(0.6) + ceil(0.25) = 2` micros，解除本次全部冻结，TPM 窗口仍计 1200。预扣后换价不得影响该请求。缺价拒绝，显式零价按零计算。

| 阶段与需求 | 故障或操作 | 断言 |
| --- | --- | --- |
| A · FR-3.1、FR-3.3 | 伪造限额请求头、缺少服务端策略、Redis 断连 | 请求头不能提高限额。策略缺失或依赖失败时无预扣、无上游调用 |
| B–C · FR-2.5、FR-6.1 | 按技术设计 §6.6 的 A/B/C 配置反复预览，再手动探测失败渠道 | 10 组排在 20 组前，B 的能力排除可解释。预览不改变轮询序列或半开名额，POST 为零。探测只访问目标渠道 |
| C · FR-3.1 | 两个租户使用同名模型、不同 Key 白名单，列表返回后禁用 Key | 列表按入口和权限过滤，空白名单无模型，禁用后真实调用被拒绝 |
| D · FR-6.4、NFR-6 | 跨租户查同号请求、导出、丢失部分 Trace | 列表、详情、导出均无越权数据，缺失证据不推算为零次调用或零费用，日志无密钥和正文 |
| E–F · FR-2.4、NFR-2 | 模拟渠道满载、流取消、异常和冷却到期 | 许可最终回到基线且不重复释放，等待队列不增长，冷却到期仍遵守熔断状态 |

---

### 2.8 最终 JAR 的非流式收费 HTTP

`python -I scripts/smoke_billed.py` 需要 Docker、Python 3.12+ 和已打包的 JAR，独立 CI `billed HTTP integration` 不替代普通构建或 `billing-integration`。脚本只启动临时 PG16、Redis7、回环模拟上游和最终 JAR，运行角色没有表、开户、操作及恢复权限。计数从模拟上游收到 POST 时开始，不以 HTTP 状态推断是否派发。

- 默认安全边界由 `smoke.py` 和 Boot 测试检查。收费模式复核管理监听拒绝、无模型列表、缺失/重复/非法请求号、协议、流式、请求体与输出上限、无效/禁用 Key、暂停租户、越权、缺策略、402、撤销结算授权和 Redis 断连，均无额外预扣或派发。单元测试另核对 UUID 版本与变体、限流秒数和只有 `prepare` 明确冲突才返回 409。
- `BilledCatalogHttpTest` 用真实双监听和管理登录、模拟 Redis 连接验证：网关配置只有一个 bean，目录与收费传输使用同一逻辑模型和固定渠道。目录不展示价格、上游地址、物理模型或凭据，管理会话不能替代 Virtual Key。
- 两协议真实 HTTP 共用固定上游；仅本地限流返回 `Retry-After`。等待上游时核对已提交 `DISPATCHED` 和冻结额，完成后核对最终检查点、余额和单条结算事件。验证并发同号、变更协议及参数重放、不同租户同号。客户端凭据和业务号不得传给上游。
- 上游 429、断连、超时、无用量、超量及客户端关闭连接均只派发一次，保留 UNKNOWN 与冻结额。另用测试触发器模拟清理失败，由夹具推进租期后执行 `billing.recover`，验证未确认执行不退款。测试不证明进程宕机时清理必然成功、自动恢复、真实厂商行为或多副本 RPO。

## 3. 架构约束测试（ArchUnit）

- `penstock-common` 不得依赖 Spring WebFlux、R2DBC、JDBC、Redis、Reactor Netty。
- `penstock-protocol`、`penstock-core`、`penstock-governance`、`penstock-mcp`、`penstock-control` 之间不得互相依赖（仅允许依赖 `penstock-common`）。
- 数据面包（`io.penstock.core..`、`io.penstock.protocol..`、`io.penstock.governance..`、`io.penstock.mcp..`）中不得出现 `.block()`、`Thread.sleep`、`java.sql`、`javax.sql`、`java.io.File` 同步读写等调用。
- Controller 层不得直接访问 Repository；模块间只能通过 SPI 接口交互。

---

## 4. 性能、泄漏与混沌测试

### 4.1 性能

- 场景按当前交付阶段逐步扩大，MVP 先测核心协议主链路、长 SSE、慢客户端、取消和 Fallback，再扩展到缓存/MCP。
- 每份结果记录 CPU/内存/网络、JDK 与依赖版本、并发模型、请求/响应分布、预热方式、持续时间、上游模拟器和测试脚本版本。
- 网关额外 TTFT P99 < 10ms 与 10,000 并发 SSE 是待验证目标，不是未经实测的既成能力。首次基线建立前，不以这些数值作为发布承诺；基线审定后更新 01/06 文档。
- 对照直连上游与经网关的测试时保持请求、上游延迟分布、连接复用和客户端读取速度一致。

### 4.2 堆外内存泄漏

- 所有流式测试启用 `ResourceLeakDetector.Level.PARANOID`。
- 压测后强制 GC 并检查 Netty 泄漏报告与堆外内存回归到基线。

### 4.3 混沌场景

| 场景 | 期望 |
| :--- | :--- |
| Redis 宕机 30s | 按 fail-closed 返回 503；恢复后自动恢复；无数据损坏 |
| PostgreSQL 宕机 5 分钟 | 收费链路拒绝新预扣，停止无法持久化证据的计费输出，恢复后按请求状态处理，不通过 Redis 绕过 |
| 上游随机 429/500/延迟 | Fallback 成功；熔断生效；账单 `fallback_count` 正确 |
| 网关节点 SIGKILL | 持久预扣不删除，未调用上游可释放，完整最终证据可结算，结果未知保留冻结额并阻止受影响租户新调用 |
| Pub/Sub 断连 | 60s 内 epoch 对账自愈 |

---

## 5. CI 门禁

M0 的 `.github/workflows/ci.yml` 已配置 Linux / Windows 的 `clean verify`、ArchUnit、JaCoCo 行覆盖率 80%、CycloneDX SBOM，以及 Gitleaks / Trivy 扫描任务。扫描器在 CI 内处理源码和 SBOM，拉取公开漏洞数据库，不上传源码或依赖清单。远程 CI 是否通过以实际运行记录为准。

M0 历史基线未包含业务代码。当前已启用协议契约与分支覆盖率，独立 Ubuntu 账务任务执行 `-pl penstock-governance -am -Pbilling-integration clean verify`，验证真实 PostgreSQL 强制重启恢复、Redis 限流与两者联合的收费编排。普通构建仍不依赖 Docker。控制台对应门禁随功能加入。ArchUnit 对空业务模块允许无匹配类，同时读取子模块 POM 检查声明依赖，避免空骨架被误报为业务边界已充分验证。

本地执行 `./mvnw clean verify`，Windows 使用 `.\mvnw.cmd clean verify`。M0 的 HTTP 冒烟测试启动真实随机端口，不依赖公网或 Docker。另有授权回归测试携带有效 CSRF token 与模拟登录用户，确认写请求由授权规则拒绝，避免仅凭 CSRF 403 判断授权正确。CI 还使用 Python 3.12 执行 `scripts/smoke.py` 启动最终 JAR 并检查 HTTP 边界。

Maven Wrapper 的 UNIX 提取回归由 `python -I scripts/test_mvnw_wrapper.py` 执行：在本地生成 ZIP 并用隔离 PATH 分别覆盖有 `unzip` 的原路径、无 `unzip` 时用 JDK `jar` 提取同一个已校验 ZIP 的路径，以及 SHA 不匹配时必须在解压前拒绝的路径；不访问网络。

| 阶段 | 内容 | 阻断条件 |
| :--- | :--- | :--- |
| 1. 编译 | `./mvnw -q -DskipTests compile`、前端类型检查 | 失败 |
| 2. 单元 + 契约 + 集成 | `./mvnw verify`（Testcontainers） | 失败 |
| 3. 架构约束 | ArchUnit | 失败 |
| 4. 覆盖率 | JaCoCo 行覆盖率 ≥ 80%，协议编解码分支覆盖率 ≥ 85% | 低于阈值 |
| 5. 安全 | 依赖漏洞扫描、密钥扫描 | 高危漏洞或密钥泄露 |
| 6. 前端 | `npm run build`、`vue-tsc --noEmit`、ESLint、Vitest | 失败 |
| 7. Nightly | 性能、泄漏、混沌测试 | 回归超阈值告警 |

---

## 6. 测试数据与夹具

- 未实现计划：协议样本放在 `src/test/resources/fixtures/{protocol}/`，覆盖成功、错误、空流、工具调用、思考链等场景（当前无该 fixtures 目录）。
- 未实现计划：上游模拟使用 WireMock 场景状态机模拟 429 → 200、流中断、延迟超时。
- 测试中禁用真实网络访问；所有密钥使用占位值。
