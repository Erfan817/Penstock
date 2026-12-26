# ADR-0003：Canonical IR 置于 `penstock-common`，每协议有状态编解码会话

- 状态：Accepted
- 日期：2026-12-22
- 关联需求：FR-1.4、FR-1.5、FR-1.7、FR-1.10

## 背景

网关需要支持 OpenAI / Anthropic / Gemini 任意入口与任意上游的组合。若为每对协议写转换器，组合数为 O(N²) 且难以扩展；流式场景下各协议的增量结构差异很大（OpenAI 增量字符串、Anthropic 内容块事件、Gemini 分片 parts），无状态转换无法正确维护工具调用索引、块索引与 usage 累积。

## 决策

- Canonical IR 统一定义在 `penstock-common`（`record` / `sealed interface`），`penstock-protocol` 只负责 IR 与各协议之间的编解码。
- 请求/响应转换通过 `ProtocolCodec` SPI；流式转换使用每次上游尝试新建的 `CodecSession` 有状态翻译器，维护 ID 映射、工具调用索引、内容块索引与累计 usage。
- 跨协议 Fallback 时重新编码请求并新建 `CodecSession`，不复用旧会话状态。

## 后果

**正面**

- 转换组合从 O(N²) 降为 O(N)，新增协议只需实现一个 `ProtocolCodec`。
- 流式增量翻译可处理分片工具参数、跨分片 UTF-8、usage 仅在末帧等复杂情况。
- 契约测试可针对“入口×上游”矩阵系统化覆盖。

**负面**

- IR 需要抽象出各协议共性，厂商专有字段通过 `extraParams` 透传并可能被降级丢弃。
- `CodecSession` 有状态，需要仔细测试取消/错误路径下的资源释放。

## 备选方案

- **点对点转换器**：组合爆炸，放弃。
- **无状态逐分片转换**：无法维护索引与累计状态，放弃。
- **第三方转换库**：难以覆盖流式、思考链与工具调用细节，可控性不足。
