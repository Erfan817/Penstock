package io.penstock.common.chat;

import java.util.concurrent.Flow;

/** One non-streaming invocation of one fixed configured channel. Never retries or falls back. */
@FunctionalInterface
public interface ChatCompletionAttempt {
    Flow.Publisher<ChatResponse> complete(ChatRequest request);
}
