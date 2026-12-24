package io.penstock.common.chat;

import java.util.List;
import java.util.concurrent.Flow;

/** Async boundary without Reactor or Spring in common. Each subscription is a new call. */
public interface ChatGateway {
    List<String> models();
    Flow.Publisher<ChatResponse> complete(ChatRequest request);
    Flow.Publisher<ChatEvent> stream(ChatRequest request);
}
