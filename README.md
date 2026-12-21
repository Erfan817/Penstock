# Penstock

**Penstock** 是一款基于 **Java 21 + Spring Boot 3.4+ + Spring WebFlux (Reactor Netty)** 构建的云原生 **AI & MCP 统一流量网关**。

项目面向高并发流式 AI 网关与 Agent 治理场景，提供异构大模型协议双向流式互转（OpenAI / Anthropic / Gemini）、四层智能路由与 TTFT 感知高可用、Redis Lua 分布式双维限流与两阶段预扣结算、MCP 统一聚合与 Tool ACL 治理、AC 自动机护栏及 `pgvector` 多租户语义缓存。

---

## 核心文档

- **多 Agent 协同开发规范**：[AGENT.md](./AGENT.md)
- **功能需求规格说明书（PRD）**：[docs/01-functional-requirements.md](./docs/01-functional-requirements.md)
- **技术方案设计文档**：[docs/02-technical-design.md](./docs/02-technical-design.md)
- **管理控制台 UI/UX 设计规范**：[docs/03-ui-ux-design.md](./docs/03-ui-ux-design.md)

---

## 模块规划

- `penstock-common`：Canonical IR、SPI 接口、统一错误码与公共 DTO
- `penstock-protocol`：OpenAI / Anthropic / Gemini 协议编解码与增量 SSE 状态机
- `penstock-core`：响应式 Filter Pipeline、四层路由引擎、负载均衡与 TTFT Fallback
- `penstock-governance`：Virtual Key 鉴权、Redis Lua RPM/TPM 限流、两阶段预扣结算、护栏与语义缓存
- `penstock-mcp`：MCP Streamable HTTP / SSE 代理、JSON-RPC 2.0 拦截、Tool ACL 与审计
- `penstock-control`：控制面 REST API、配置热更新广播与统计聚合
- `penstock-bootstrap`：Spring Boot 启动入口、自动装配与可观测性暴露
- `penstock-ui`：Vue 3 + TypeScript 管理控制台
