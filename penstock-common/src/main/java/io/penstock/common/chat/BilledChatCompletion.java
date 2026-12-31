package io.penstock.common.chat;

import java.util.UUID;
import java.util.concurrent.Flow;

/**
 * One non-streaming billed operation. The caller subscribes once and propagates cancellation.
 * The implementation authenticates the key and scopes the operation ID to the verified tenant;
 * the ID is independent of tracing metadata. Never log the key or retain it in the request IR.
 */
@FunctionalInterface
public interface BilledChatCompletion {
    Flow.Publisher<ChatResponse> complete(String virtualKey, Protocol protocol, UUID operationId, ChatRequest request);
}
