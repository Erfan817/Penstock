# Penstock 管理控制台 UI/UX 设计规范

> 状态：Draft · 版本：v0.4 · 更新：2026-12-31
> 技术栈：Vue 3 + TypeScript + Vite + Vue Router + Pinia；选用 Naive UI（按组件引入、统一深浅主题和中文资源）。本增量不引入图表库。
> 接口契约：以 `04-api-design.md` §5 及 OpenAPI 为准，前端通过 `@hey-api/openapi-ts` 仅生成 TypeScript 类型。

---

## 当前交付边界（阶段 B · FR-2.1 / 6.1 / 6.3 / 6.4）

- [管理认证](./04-api-design.md#51-认证与权限)提供 `/login` 登录和 `/session` 当前身份与到期时间。`ADMIN` 可进入 `/platform` 核对全局访问范围，`TENANT_OWNER` 可进入 `/tenant` 核对绑定的租户 UUID。业务页面仅开放下述只读目录，其余导航、全局筛选、图表及业务操作仍为规划。
- `/routing` 仅 `ADMIN` 可见，通过[管理 API §5.3](./04-api-design.md#53-资源与端点概览) 的四个 GET 查询当前实例启动快照的列表与详情。根据 [ADR-0019](./adr/0019-billed-http-boundary.md)，目录只反映配置，不能据此判断调用权限。页面不修改配置，不发起上游请求。
- 首次导航通过 `/auth/me` 恢复；未登录转登录页，越权转 `/403`，未知路径显示 404。菜单与路由共用角色声明，最终权限及租户归属以服务端为准。登录仅发用户名、密码和固定 `X-CSRF-Token: login`；会话 Cookie 由浏览器管理，登出使用内存中的随机 CSRF 令牌。仅持久化主题偏好，不持久化身份或凭据。
- 单次请求限时 10 秒，不自动重放写操作；恢复失败不显示受保护页面，允许手动重试。登录失败不区分账号与密码；429 按 `Retry-After` 提示。会话到期或已登录后收到 401 清除身份、提示重新登录；登出未确认时明确提示，不宣称撤销成功。
- 验收：从仓库快照生成类型并构建、类型检查、lint、单测；通过真实 JAR 和同源 HTTPS 在浏览器验证双角色、刷新、拒绝、过期和退出。启动与演示见 [README](../README.md#管理控制台)。

## 1. 设计目标与风格定位

Penstock 管理控制台（`penstock-ui/`）面向平台管理员、租户负责人与接入开发者，定位为**高信息密度、工业级精确、低视觉疲劳的现代云原生可观测与网关控制台**。

- **视觉基调**：支持深浅双主题（默认 Crisp Light 专业浅色工作台，可选 Dark Slate 夜间运维模式）；主色调为深水电蓝；语义状态色严格区分健康、降级/告警、熔断/拦截。
- **字体与排版**：正文使用 `Inter` / 系统无衬线字体；**模型名、API Key、TraceId、Token 数、延迟（ms）、费用（$）等所有技术与数值字段强制使用等宽字体（`JetBrains Mono` + `tabular-nums`）**，保证列表与指标卡片纵向对齐。
- **信息密度**：默认紧凑表格密度；所有列表支持列显隐、排序、筛选与分页；关键指标首屏可见。
- **一致性**：所有错误展示统一错误码与可操作建议；所有异步操作有 loading / 空态 / 错误态 / 成功反馈。

---

## 2. 设计令牌（Design Tokens）

| 令牌 | Light | Dark | 用途 |
| :--- | :--- | :--- | :--- |
| `--color-primary` | `#0F4C81` | `#3B82F6` | 主操作、导航选中 |
| `--color-primary-hover` | `#2563EB` | `#60A5FA` | 主操作悬停 |
| `--color-bg` | `#F8FAFC` | `#0B1220` | 页面背景 |
| `--color-surface` | `#FFFFFF` | `#111827` | 卡片/表格背景 |
| `--color-border` | `#E2E8F0` | `#1F2937` | 分割线、边框 |
| `--color-text` | `#0F172A` | `#E5E7EB` | 主文本 |
| `--color-text-muted` | `#64748B` | `#94A3B8` | 次要文本 |
| `--color-success` | `#10B981` | `#34D399` | 健康 / 成功 |
| `--color-warning` | `#F59E0B` | `#FBBF24` | 降级 / 告警 / HALF_OPEN |
| `--color-danger` | `#EF4444` | `#F87171` | 熔断 / 拦截 / 错误 / OPEN |
| `--color-info` | `#2563EB` | `#60A5FA` | 提示信息 |
| `--font-sans` | `Inter, system-ui, sans-serif` | 同左 | 正文 |
| `--font-mono` | `JetBrains Mono, ui-monospace, monospace` | 同左 | 技术字段 |
| `--radius` | `6px` | `6px` | 卡片、输入框 |
| `--space-unit` | `4px` | `4px` | 间距基数 |

- 主题通过 `data-theme="light|dark"` 挂在 `<html>`，偏好存 `localStorage`，默认跟随系统。
- 颜色对比度满足 WCAG 2.1 AA（正文 ≥ 4.5:1，大字号 ≥ 3:1）；状态不得仅靠颜色区分，需配合图标/文本。

---

## 3. 信息架构与全局导航

布局：**左侧固定导航栏（220px，支持折叠至 64px）+ 顶部面包屑与全局筛选栏 + 右侧工作区**。

| 序号 | 页面 | 路由 | 角色可见性 |
| :---: | :--- | :--- | :--- |
| 0 | Login（登录） | `/login` | 未登录 |
| 1 | Overview（流量与性能大盘） | `/dashboard` | Admin、Tenant Owner |
| 2 | 模型与渠道（启动快照，只读） | `/routing` | Admin |
| 3 | Virtual Keys & Quotas（密钥与额度） | `/keys` | Admin、Tenant Owner |
| 4 | MCP Hub（MCP 聚合与工具权限） | `/mcp` | Admin、Tenant Owner（ACL 仅本租户 Key） |
| 5 | Guardrails & Cache（安全护栏与语义缓存） | `/governance` | Admin；Tenant Owner 仅缓存与租户词库 |
| 6 | Audit & Billing（调用审计与账单） | `/audit` | Admin、Tenant Owner（本租户） |
| 7 | Playground（多协议在线调试台） | `/playground` | Admin、Tenant Owner |
| 8 | Tenants（租户管理） | `/tenants` | Admin |
| 9 | Settings（系统与节点） | `/settings` | Admin |

**顶部全局栏常驻**：

- 时间范围选择器（15m / 1h / 24h / 7d，自定义可选）
- 租户切换器（Admin 视角）
- 网关节点健康状态指示灯（来自 `/system/nodes`，异常时点击进入 Settings）
- 主题切换、当前用户菜单（角色、退出登录）

**路由守卫**：未登录跳转 `/login`；无权限路由显示 403 页面；`TENANT_OWNER` 的租户上下文由服务端从会话解析，不由前端添加角色或租户头。

---

## 4. 页面规范

### 4.1 Login

- 用户名 + 密码表单，提交调用 `POST /admin/api/v1/auth/login`。
- 失败展示统一错误（不区分“用户不存在/密码错误”以防枚举）；连续失败提示锁定时间。
- 登录成功写入会话（HttpOnly Cookie，前端不保存 Token）；写操作自动附带 CSRF Token。

### 4.2 Overview（流量与性能大盘）

- **顶部 4 联 KPI 卡片**：
  1. 总请求数 & 成功率（含 Fallback 挽回率标注）
  2. **TTFT P50 / P95 / P99**（带微趋势 Sparkline）
  3. 总 Token 吞吐（Input / Output 占比条）与预估总成本
  4. 语义缓存命中率（含节省金额估算）
- **核心图表区**：
  - 左 2/3：双轴时序图（RPM/TPM 流量趋势 vs TTFT P99 延迟曲线），图例可切换。
  - 右 1/3：上游渠道健康度矩阵（实时展示各 Channel 熔断状态 `CLOSED / OPEN / HALF_OPEN` 及实时 EMA 延迟）。
- **底部**：最近异常/Fallback 事件流（支持点击 TraceId 跳转审计详情）。
- 数据刷新：默认 15 秒轮询，可切换自动刷新；页面隐藏时暂停。

### 4.3 Routing & Channels（四层路由与渠道配置）

**本次只读范围**

- 模型可按名称子串搜索，区分大小写，最多 128 个 UTF-16 单元。列表显示名称、输出 Token 上限和渠道数。选择「查看渠道」按服务端模型 ID 定位，可继续按协议筛选。渠道列表同时显示模型名、模型内渠道 ID 和协议。两个详情均用服务端目录 ID 查询，名称中的斜杠和跨模型同名渠道不参与路径拼接。
- 列表按服务端顺序分页，每页 20、50 或 100 条。区分启动快照为空和筛选无匹配。切换查询或关闭详情取消旧请求，忽略迟到的结果。请求限时 10 秒，网络故障可重试。401 清除会话，403 隐藏目录并复核身份，404 提示资源不存在。结果仅保留在当前页面内存中，离开页面或切换身份后释放。
- `npm run demo` 和 `npm run test:e2e` 用未计费开发模式加载本机示例配置，凭据临时生成，所有渠道指向同一回环端口。演示只代理同源认证和目录查询，检查上游连接数为零。浏览器验收覆盖双角色直接访问、真实目录查询与拒绝、分页和筛选、详情与键盘操作、窄屏长标识、过期与退出。构建后可在 `penstock-ui` 运行 `node scripts/demo.mjs --test --empty-catalog`，关闭开发网关验证空目录。

**后续规划**

- **交互亮点**：采用**主从联动视图**，直观呈现 `Category → Endpoint → Logical Model → Channel` 映射关系。
- **Logical Model 列表**：展示路由策略标签（权重轮询 / 成本优先 / 最低延迟 EMA）、默认输出上限、语义缓存开关；支持 Fallback 优先级拖拽排序（按 `priority` 分组）。
- **路由预览（提案）**。仅管理员可用。标明「数值越小越优先，权重仅在组内生效」，按组列出候选与排除原因。显示执行模式、版本和观察时间，配置变化后提示重新预览。收费模式仅列固定绑定。预览不发起上游调用。
- **Channel 抽屉表单**：
  - Provider 选择（OpenAI / Anthropic / Gemini / DeepSeek）自动带出默认 Base URL 与协议适配器。
  - 敏感字段（Upstream API Key）默认掩码显示，仅支持重置；表单不回显明文。
  - 配置单价（每百万 Token，美元输入，前端换算 micros）、权重、优先级、TTFT/Idle 超时。
  - **连通性测试**单独触发。执行前展示测试模型、协议、流式模式和可能产生的上游费用。执行后展示该组合的状态和实测延迟，无首字样本时显示「未测得」。支持停止探测。
- 渠道状态列实时显示熔断状态与最近错误。

### 4.4 Virtual Keys & Quotas（密钥与额度管理）

- **Key 列表**：展示 Key 前缀（`sk-pen-****abcd`）、所属租户、允许模型标签、RPM/TPM 限制、已用额度/总额度进度条、状态开关、过期时间。
- **安全创建弹窗**：新建 Key 时**明文仅展示一次**，提供一键复制按钮及环境变量示例（`OPENAI_API_KEY=...` / `ANTHROPIC_API_KEY=...` / `GEMINI_API_KEY=...`），关闭后永久脱敏。
- **快速充值/调整**：行内弹窗调整租户额度与限流阈值，保存后提示“已通过 Redis Pub/Sub 实时生效”。
- 删除/禁用 Key 需二次确认；操作记录写入管理审计。

### 4.5 MCP Hub（MCP 统一治理中心）

- **Server 聚合视图**：展示已注册的下游 MCP Server（名称、传输协议 `Streamable HTTP` / `SSE`、工作区、命名空间前缀、在线状态、暴露工具数、最近健康探测时间）。
- **Tool ACL 权限矩阵**：
  - 左侧选择 Virtual Key，右侧以树形或表格勾选允许访问的命名空间工具（如 `github__search_code` 允许，`github__delete_repo` 禁用）；默认全部未勾选（默认拒绝）。
  - 支持为单个工具配置 QPS 限流与高危参数拦截规则标签。
- Server 注册/编辑抽屉含连通性测试。

### 4.6 Guardrails & Cache（安全护栏与语义缓存）

- **护栏配置**：分 Tab 管理「敏感词库（支持批量导入、动作 `BLOCK/ALERT/MASK` 与阻断/告警策略）」与「PII 脱敏规则（手机号/身份证/邮箱/API Key 开关与响应还原开关）」。
- **语义缓存控制台**：展示当前缓存条目数、平均相似度、命中次数排行，支持按租户/模型一键清理缓存，以及调整相似度阈值滑块（0.85–0.99）。

### 4.7 Audit & Billing（调用审计与账单）

- **多维检索**：支持按 `TraceId`、`Virtual Key`、`Logical Model`、`Channel`、状态（成功 / Fallback / 拦截 / 限流 / 断流）、是否命中缓存、时间范围过滤。
- **调用详情抽屉**：展示请求时间轴拆解（鉴权耗时 → 护栏耗时 → 缓存检索 → **TTFT** → 总流式耗时）、Token 明细（预扣 vs 实扣）、协议转换前后摘要（需脱敏）及 MCP 工具调用入参/出参审计。
- **账单导出**：支持当前筛选条件导出 CSV（按权限与租户隔离）。
- **失败定位（提案）**。按「准入 → 上游尝试 → 账务」分段。入口限流显示「未发往上游」，开发请求显示「未计费」，`UNKNOWN` 显示「费用待核实」及冻结额。缺少记录显示「暂无证据」，不能填成零费用。仅管理员可展开物理渠道和各次尝试，租户只能查看自身摘要。

### 4.8 Playground（多协议在线调试台）

- **核心卖点**：左右分栏对比或单栏协议切换。
- 支持在界面上直接选择**入口协议（OpenAI / Anthropic / Gemini）**与 **Logical Model**，实时发送流式对话请求。
- 右侧实时渲染 SSE 流式输出（支持展开 `thinking / reasoning_content` 折叠块与 `tool_calls` JSON 卡片），底部实时显示本次请求的 **TTFT、TPOT、实际路由渠道、是否命中语义缓存及精确费用**。
- 支持「停止生成（Abort）」按钮，点击停止时可直观验证网关 `doOnCancel` 断流计费是否准确触发。
- Playground 使用网关签发的 Virtual Key（由后端代理，不在前端暴露渠道 Key）。

### 4.9 Tenants（租户管理，Admin）

- 租户列表（编码、名称、状态、余额、本月消耗）、创建/禁用租户、额度充值记录。

### 4.10 Settings（系统与节点，Admin）

- 在线节点列表（节点 ID、地址、心跳、配置 epoch、版本）、配置版本与同步状态、全量刷新配置按钮。
- 可观测入口链接（Prometheus / Grafana / OTel）。

---

## 5. 通用组件与交互状态

### 5.1 状态规范

| 状态 | 规范 |
| :--- | :--- |
| 加载中 | 表格/卡片使用骨架屏；按钮内联 loading；超过 300ms 才显示 |
| 空状态 | 首次部署无渠道或无数据时，提供清晰的引导卡片与“一键导入演示配置”入口 |
| 错误态 | 展示统一错误码 + 可读信息 + 重试按钮；表单校验错误定位到字段 |
| 成功反馈 | 全局 Toast（2–3 秒）；危险操作二次确认 |
| 流式反馈 | Playground 与连通性测试支持流式打字机渲染及「停止生成（Abort）」按钮 |

### 5.2 错误提示映射

所有表单校验与后端错误均展示统一错误码与可操作建议，例如：

- `429 TPM_LIMIT_EXCEEDED` → 提示当前窗口剩余重置时间（读取 `Retry-After`）。
- `409 VERSION_CONFLICT` → 提示配置已被他人修改，刷新后重试。
- `503 DEPENDENCY_UNAVAILABLE` → 提示 Redis 不可用并引导至 Settings 查看节点状态。

### 5.3 列表与表格

- 统一分页参数 `page`（从 1 开始）、`size`（默认 20，可选 20/50/100）；后端返回 `{items, total, page, size}`。
- 长列表支持服务端排序；技术字段等宽字体右对齐数值列。
- 批量操作仅对明确勾选的项生效。

### 5.4 可访问性（Accessibility）

- 所有交互元素可键盘操作（Tab 顺序合理，焦点可见），抽屉/弹窗焦点陷阱与 `Esc` 关闭。
- 图标按钮提供 `aria-label`；图表提供数据表格替代视图或摘要文本。
- 表单 label 与错误信息通过 `aria-describedby` 关联。
- 颜色不作为唯一状态载体。

### 5.5 国际化与响应式

- 文案集中管理（`zh-CN` 默认，预留 `en-US` 资源文件）；日期/数字/金额使用 `Intl` 格式化，金额显示保留 2–6 位小数并按需显示 micros 原值 tooltip。
- 响应式断点：`< 1024px` 侧栏折叠为图标；`< 768px` 表格转卡片列表（首期以桌面端为主，保证 1280px 及以上最佳体验）。

---

## 6. 前端工程约定

- **目录**：`src/api`（OpenAPI 生成客户端与类型）、`src/stores`（Pinia）、`src/views`（页面）、`src/components`（通用组件）、`src/composables`、`src/router`、`src/styles`（设计令牌）。
- **状态**：服务端数据通过查询库或 composable 封装缓存；全局仅保存会话、主题、当前租户与时间范围。
- **错误处理**：统一请求拦截器解析管理 API 错误响应，映射为 Toast/表单错误。
- **安全**：不将 Virtual Key 明文或渠道 Key 存入 `localStorage`；启用 CSP；所有写请求携带 CSRF Token；Playground 的 Key 仅存于内存会话。
- **质量门禁**：`npm run build`、`vue-tsc --noEmit`、ESLint、单元测试（Vitest）必须通过。
