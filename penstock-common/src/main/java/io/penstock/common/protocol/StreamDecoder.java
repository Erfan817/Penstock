package io.penstock.common.protocol;

import java.util.List;
import io.penstock.common.chat.ChatEvent;

/** A fresh instance is required for every upstream attempt. */
public interface StreamDecoder {
    List<ChatEvent> accept(SseEvent event);

    /** Fails if the transport ended without a valid provider terminal marker. */
    void verifyComplete();
}
