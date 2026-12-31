# Penstock 文档中心

> 本目录是 Penstock 的设计基线。**任何代码实现与测试验收均以本文档集合为准；文档与实现不一致时，以文档为评审依据并在同一 PR 中修正。**

## 1. 文档清单

| 编号 | 文档 | 状态 | 主要内容 |
| :--- | :--- | :--- | :--- |
| — | [README.md](../README.md) | 生效 | 项目概览、架构总览图、快速开始、路线图 |
| — | [AGENT.md](../AGENT.md) | 生效 | 多 Agent 分工边界、编码红线、提交与质量门禁 |
| 01 | [功能需求规格说明书 (PRD)](./01-functional-requirements.md) | Draft v0.3 | MVP 分层、角色与用例、带编号的需求与验收标准、非目标、指标定义 |
| 02 | [技术方案设计](./02-technical-design.md) | Draft v0.3 | 请求生命周期、协议、路由预览、可信限额、收费边界、MCP、缓存与故障矩阵 |
| 03 | [管理控制台 UI/UX 设计](./03-ui-ux-design.md) | Draft v0.3 | 信息架构、页面规范、设计令牌、组件与状态、可访问性 |
| 04 | [API 设计规范](./04-api-design.md) | Draft v0.3 | 数据面端点、错误码、协议错误格式、SSE 约定、管理 API 概览 |
| 05 | [数据模型与 Redis 键空间](./05-data-model.md) | Draft v0.2 | PostgreSQL DDL 草案、索引/分区、Redis Key、Lua 脚本设计与待定账务/配置版本约束 |
| 06 | [部署与运维手册](./06-deployment-operations.md) | Draft v0.2 | 本地编排、配置参考、默认超时/限额、优雅停机、SLO 与 Runbook |
| 07 | [测试策略](./07-testing-strategy.md) | Draft v0.3 | 测试金字塔、工具链、中转站场景回归、泄漏/压测/混沌测试、CI 门禁 |
| 08 | [同类项目参考与借鉴记录](./08-reference-projects.md) | Draft v0.2 | New API、Sub2API、One API、One Hub、LiteLLM、Bifrost 对照与优化顺序，既有架构参考 |
| 09 | [M0 工程说明](./09-development-baseline.md) | 本地与远程基线已验证 | M0 交付范围与历史验收 |
| 10 | [MVP 增量交付](./10-mvp-progress.md) | 开发中 | 文本链路、独立持久账务、当前测试和未交付边界 |
| 11 | [Java 全栈开发路线](./11-fullstack-development-roadmap.md) | Draft v0.3 | 全栈技术基线、阶段路线、验收点、作品集与多 Agent 分支分工 |
| 12 | [并行开发与交付规范](./12-collaboration.md) | Draft v0.1 | 任务认领、共享文件、PR 审查、CI 验收与安全清理 |
| — | [术语表](./GLOSSARY.md) | 生效 | 中英文术语与缩写统一口径 |
| ADR | [架构决策记录](./adr/README.md) | 生效 | 关键选型的背景、决策、后果与替代方案 |

## 2. 推荐阅读路径

- **多 Agent 协作**：[协作入口](../AGENT.md#协作入口) → [并行开发与交付](./12-collaboration.md) → [分支分工、依赖与交接](./11-fullstack-development-roadmap.md#7-多-agent-分支分工)

- **首次了解项目**：`README.md` → `11-fullstack-development-roadmap.md` → `01-functional-requirements.md` §1.4（阶段边界）→ `02-technical-design.md` §1–§3 → 对应 ADR
- **后端开发**：`AGENT.md` → `11-fullstack-development-roadmap.md` 对应阶段 → `02-technical-design.md` → `05-data-model.md` → `07-testing-strategy.md`
- **协议/网关核心开发**：`02-technical-design.md` §3–§6 → `04-api-design.md` §1–§4
- **治理/MCP 开发**：`02-technical-design.md` §7–§9 → `05-data-model.md` §2–§3
- **前端开发**：`03-ui-ux-design.md` → `04-api-design.md` §5
- **SRE/运维**：`06-deployment-operations.md` → `02-technical-design.md` §12–§13
- **评审/架构变更**：`docs/08-reference-projects.md` → `docs/adr/` → `02-technical-design.md` §16

## 3. 文档约定

1. **需求与规则用 RFC 2119 语气词**：`必须`（MUST）、`禁止`（MUST NOT）、`应该`（SHOULD）、`可以`（MAY）。
2. **需求编号**：`FR-<域>.<序号>`、`NFR-<序号>`；设计与测试必须引用编号（例如 `FR-2.4`、`NFR-3`）。
3. **ADR 编号**：四位递增序号，`docs/adr/0001-<slug>.md`；已被替代的 ADR 保留原文并标注 `Superseded by ADR-xxxx`。
4. **图表**：统一使用 Mermaid，GitHub / IDE 可直接渲染；复杂图需在图下附一句话说明。
5. **默认值单一来源**：超时、限额、熔断阈值等默认值以 `06-deployment-operations.md` §3 的配置参考表为准，其他文档只引用不重复定义。
6. **术语**：首次出现使用 `GLOSSARY.md` 中的标准译名，代码标识符保持英文原样。

## 4. 变更流程

| 变更类型 | 必须同步更新 |
| :--- | :--- |
| 新增/修改数据面端点、请求/响应结构、错误码 | `04-api-design.md`、`02-technical-design.md` 对应章节、OpenAPI 注解 |
| 修改 Canonical IR 或 SPI | `02-technical-design.md` §5、`penstock-common`、受影响的模块设计、ADR（如属架构级） |
| 新增数据库表 / Redis Key / Lua 脚本 | `05-data-model.md` §2–§4、Flyway 迁移脚本 |
| 新增管理页面或交互变更 | `03-ui-ux-design.md`、`04-api-design.md` §5 |
| 修改默认超时/限额/阈值 | `06-deployment-operations.md` §3、相关章节引用处 |
| 架构级选型变更（存储、通信、线程模型、一致性策略） | 新增 ADR 并在 `docs/adr/README.md` 登记 |
| 配置发布/回滚、账务故障保证、协议能力矩阵变更 | 同步技术设计、数据模型、API、测试文档；未完成验证的方案保持 Proposed ADR |

## 5. 文档元信息

每篇文档头部包含状态、版本、最后更新日期。发布 1.0 前保持 `Draft`；代码合入 `main` 并通过评审后状态更新为 `Approved`。
