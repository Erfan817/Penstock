# ADR-0007：语义缓存严格作用域隔离 + pgvector

- 状态：Accepted
- 日期：2026-12-22
- 关联需求：FR-5.4、FR-5.5、FR-5.6

## 背景

低温度、无工具的重复请求可以通过语义相似度复用响应，降低成本与延迟。但语义缓存若仅按向量相似度匹配，会出现跨租户泄露、多轮上下文不同却命中同一问题、参数不同（如 `max_tokens`/`stop`）却复用响应等错误命中。

## 决策

- 仅对满足准入条件的请求启用：逻辑模型开启缓存、`temperature <= 0.2`、`tools` 为空、未被护栏阻断、请求头未关闭缓存。
- 使用严格相等过滤维度：`tenant_id`、`logical_model`、`system_prompt_hash`、`context_hash`（除 system 与最后一条 user 外的全部消息）、`params_hash`（temperature/top_p/max_tokens/stop/response_format）。
- 语义维度仅对最后一条 user 消息做 embedding；使用 PostgreSQL + `pgvector` HNSW 索引计算余弦相似度，阈值默认 0.95 且可按模型配置。
- Embedding 调用失败或超时（800ms）时 fail-open 跳过缓存，不阻塞主流程。
- 缓存命中流式请求时按切片间隔回放标准 SSE 事件序列；缓存文本保存含 PII 占位符的版本，回放时用当前请求映射还原。
- 仅缓存正常完成（`finish_reason=stop`、非工具调用、非空）的响应，TTL 默认 24h。

## 后果

**正面**

- 防止跨租户与上下文错配；命中结果可安全复用。
- 复用现有 PostgreSQL，无需额外向量数据库。

**负面**

- 严格过滤维度会降低命中率（属于预期权衡）。
- Embedding 调用增加一次上游延迟与平台成本（不向租户计费，见未决问题）。
- `vector(1536)` 固定维度，更换不同维度 embedding 模型需要迁移。

## 备选方案

- **仅按最新问题相似度缓存**：多轮上下文不同会误命中，放弃。
- **独立向量数据库（Milvus/Qdrant）**：引入额外组件与运维成本，首期不必要。
- **精确匹配缓存（Prompt Hash）**：命中率低，可作为后续低成本补充。
