# ADR-0008：JTokkit 离线计数兜底，上游 usage 优先

- 状态：Accepted
- 日期：2026-12-22
- 关联需求：FR-1.8、FR-3.4、FR-3.6

## 背景

预扣需要请求前估算输入 Token 与输出上限；结算需要实际输入/输出 Token。多数上游在非流式或流式末帧返回 usage，但 OpenAI 流式默认不返回 usage，且客户端断流时上游通常不会返回最终 usage。不能依赖外部 Tokenizer 服务（增加延迟与单点依赖）。

## 决策

- 计费结算**优先使用上游返回的 usage**；入口或上游为 OpenAI 流式时，网关注入 `stream_options: {"include_usage": true}`，上游不支持时自动降级移除并重试一次。
- 上游未返回 usage（断流、上游不提供、转换丢失）时，使用内置 JTokkit 对已下发文本估算输出 Token，并标记 `usage_estimated=true`。
- 预扣阶段使用 JTokkit 计算输入 Token；模型编码映射：GPT-4o/o 系列 `o200k_base`，GPT-4/3.5 `cl100k_base`，Anthropic/Gemini 近似使用 `cl100k_base`。
- Tokenizer 为 CPU 密集操作，通过有界并行调度器执行；调度器饱和时降级为字符估算（`chars/4`）并记录指标。
- 未指定 `max_tokens` 时按逻辑模型默认输出上限（默认 1024，封顶 `max_output_tokens`）预扣。

## 后果

**正面**

- 断流与无 usage 场景仍能计费；不依赖外部 Tokenizer 服务。
- 上游 usage 优先保证正常请求计费精确。

**负面**

- 不同厂商 Tokenizer 存在差异，估算值可能与实际有偏差（仅影响兜底场景）。
- 需要在 EventLoop 外执行 Tokenizer，增加调度器管理。

## 备选方案

- **外部 tiktoken 服务**：引入网络依赖与延迟，放弃。
- **仅按字符数估算**：精度不足，仅作为调度器饱和时的降级方案。
- **流式强制要求上游返回 usage**：并非所有上游支持，需要兜底。
