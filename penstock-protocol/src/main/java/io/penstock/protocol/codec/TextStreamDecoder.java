package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.CodecJson.*;
import static io.penstock.common.error.GatewayErrorCode.PROTOCOL_CONVERSION_ERROR;

import java.util.List;
import io.penstock.common.chat.ChatEvent;
import io.penstock.common.protocol.SseEvent;
import io.penstock.common.protocol.StreamDecoder;

abstract class TextStreamDecoder implements StreamDecoder {
    boolean started;
    boolean finished;
    boolean done;
    private boolean failed;

    @Override
    public final List<ChatEvent> accept(SseEvent event) {
        return safe(PROTOCOL_CONVERSION_ERROR, () -> {
            if (failed) { throw protocol(); }
            try {
                bounded(event.event().length(), 256);
                bounded(event.data().length(), EVENT_LIMIT);
                return decode(event);
            } catch (RuntimeException failure) {
                failed = true;
                throw failure;
            }
        });
    }

    abstract List<ChatEvent> decode(SseEvent event);

    @Override
    public final void verifyComplete() {
        if (failed || !done) { throw protocol(); }
    }
}
