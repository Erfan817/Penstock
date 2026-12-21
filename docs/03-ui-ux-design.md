# Penstock 管理控制台 UI/UX 设计规范

## 1. 设计目标与风格定位

Penstock 管理控制台（`penstock-ui/`）面向平台管理员、租户负责人与接入开发者，定位为**高信息密度、工业级精确、低视觉疲劳的现代云原生可观测与网关控制台**。

- **视觉基调**：深浅双主题支持（默认推荐 Crisp Light 专业浅色工作台，可选 Dark Slate 夜间运维模式）；主色调采用深水电蓝（`#0F4C81` / `#2563EB`），语义状态色严格区分健康（Emerald `#10B981`）、降级/告警（Amber `#F59E0B`）、熔断/拦截（Rose `#EF4444`）。
- **字体与排版**：正文使用 `Inter` / 系统无衬线字体；**模型名、API Key、TraceId、Token 数、延迟（ms）、费用（$）等所有技术与数值字段强制使用等宽字体（`JetBrains Mono` + `tabular-nums`）**，保证列表与指标卡片纵向对齐。
- **技术栈建议**：Vue 3 + TypeScript + Vite + Tailwind CSS + Naive UI（或 Element Plus）+ ECharts。

---

## 2. 信息架构与全局导航

采用经典**左侧固定导航栏（220px，支持折叠）+ 顶部面包屑与全局筛选栏 + 右侧工作区**布局：

1. **Overview（流量与性能大盘）** — `/dashboard`
2. **Routing & Channels（四层路由与渠道）** — `/routing`
3. **Virtual Keys & Quotas（密钥与额度）** — `/keys`
4. **MCP Hub（MCP 聚合与工具权限）** — `/mcp`
5. **Guardrails & Cache（安全护栏与语义缓存）** — `/governance`
6. **Audit & Billing（调用审计与账单）** — `/audit`
7. **Playground（多协议在线调试台）** — `/playground`

顶部全局栏常驻：**时间范围选择器**（15m / 1h / 24h / 7d）、**租户切换器**（Admin 视角）、**网关节点健康状态指示灯**。

---

## 3. 核心页面交互与原型设计

### 3.1 Overview（流量与性能大盘）
- **顶部 4 联 KPI 卡片**：
  1. 总请求数 & 成功率（含 Fallback 挽回率标注）
  2. **TTFT P50 / P95 / P99**（带微趋势折线 Sparkline）
  3. 总 Token 吞吐（Input / Output 占比条）与预估总成本
  4. 语义缓存命中率（含节省金额估算）
- **核心图表区**：
  - 左 2/3：双轴时序图（RPM/TPM 流量趋势 vs TTFT P99 延迟曲线）。
  - 右 1/3：上游渠道健康度矩阵（实时展示各 Channel 熔断状态：`CLOSED` / `OPEN` / `HALF_OPEN` 及实时 EMA 延迟）。
- **底部**：最近异常/Fallback 事件流（支持点击 TraceId 跳转审计详情）。

### 3.2 Routing & Channels（四层路由与渠道配置）
- **交互亮点**：采用**主从联动视图**，直观呈现 `Endpoint → Logical Model → Channel` 的映射关系。
- **Logical Model 列表**：支持配置路由策略标签（`权重轮询` / `成本优先` / `最低延迟 EMA`）及 Fallback 优先级拖拽排序。
- **Channel 抽屉表单**：
  - Provider 选择（OpenAI / Anthropic / Gemini / DeepSeek）自动带出默认 Base URL 与协议适配器。
  - 敏感字段（Upstream API Key）默认掩码显示，仅支持重置。
  - 内置 **「连通性测试（Test Connection）」** 按钮：直接触发后端探测并展示真实首字延迟（TTFT ms）与返回状态。

### 3.3 Virtual Keys & Quotas（密钥与额度管理）
- **Key 列表**：展示 Key 前缀（`sk-pen-****abcd`）、所属租户、允许模型标签、RPM/TPM 限制、已用额度/总额度进度条、状态开关。
- **安全创建弹窗**：新建 Key 时**明文仅展示一次**，提供一键复制按钮及环境变量示例（`OPENAI_API_KEY=...` / `ANTHROPIC_API_KEY=...`），关闭后永久脱敏。
- **快速充值/调整**：支持行内弹窗调整租户额度与限流阈值，保存后提示“已通过 Redis Pub/Sub 实时生效”。

### 3.4 MCP Hub（MCP 统一治理中心）
- **Server 聚合视图**：展示已注册的下游 MCP Server（名称、传输协议 `Streamable HTTP` / `SSE`、命名空间前缀、在线状态、暴露工具数）。
- **Tool ACL 权限矩阵**：
  - 左侧选择 Virtual Key / 角色，右侧以树形或表格勾选允许访问的命名空间工具（如 `github__search_code` 允许，`github__delete_repo` 禁用）。
  - 支持为单个工具配置 QPS 限流与高危参数拦截规则标签。

### 3.5 Guardrails & Cache（安全护栏与语义缓存）
- **护栏配置**：分 Tab 管理「敏感词库（支持批量导入与阻断/告警策略）」与「PII 脱敏规则（手机号/身份证/邮箱/API Key 开关与响应还原开关）」。
- **语义缓存控制台**：展示当前缓存条目数、平均相似度、命中次数排行，支持按租户/模型一键清理缓存，以及调整相似度阈值滑块（0.85 ~ 0.99）。

### 3.6 Audit & Billing（调用审计与账单）
- **多维检索**：支持按 `TraceId`、`Virtual Key`、`Logical Model`、`Channel`、状态（成功 / Fallback / 拦截 / 限流）、是否命中缓存过滤。
- **调用详情抽屉**：展示请求时间轴拆解（鉴权耗时 → 护栏耗时 → 缓存检索 → **TTFT** → 总流式耗时）、Token 明细（预扣 vs 实扣）、协议转换前后摘要（需脱敏）及 MCP 工具调用入参/出参审计。

### 3.7 Playground（多协议在线调试台）
- **核心卖点**：左右分栏对比或单栏协议切换。
- 支持在界面上直接选择**入口协议（OpenAI / Anthropic / Gemini）**与 **Logical Model**，实时发送流式对话请求。
- 右侧实时渲染 SSE 流式输出（支持展开 `thinking / reasoning_content` 折叠块与 `tool_calls` JSON 卡片），底部实时显示本次请求的 **TTFT、TPOT、实际路由渠道、是否命中语义缓存及精确费用**。

---

## 4. 交互与状态规范

- **空状态（Empty State）**：首次部署无渠道或无数据时，提供清晰的引导卡片与“一键导入演示配置”入口。
- **流式反馈**：Playground 与连通性测试必须支持流式打字机渲染及「停止生成（Abort）」按钮，点击停止时可直观验证网关 `doOnCancel` 断流计费是否准确触发。
- **错误提示**：所有表单校验与后端错误均展示统一错误码与可操作建议（如 `429 TPM_LIMIT_EXCEEDED` 提示当前窗口剩余重置时间）。
