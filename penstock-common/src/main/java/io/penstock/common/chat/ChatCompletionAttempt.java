package io.penstock.common.chat;

import java.util.concurrent.Flow;

/** One non-streaming invocation of one fixed configured channel. Never retries or falls back. */
@FunctionalInterface
public interface ChatCompletionAttempt {
    Flow.Publisher<ChatResponse> complete(ChatRequest request);

    /**
     * Rejects a request that this attempt can never accept before any durable state is prepared.
     * The default implementation is a no-op, so lambda-based attempts remain valid.
     */
    default void validate(ChatRequest request) {
    }
}
