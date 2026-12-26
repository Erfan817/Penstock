package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.CodecJson.*;
import static io.penstock.protocol.codec.TextCodec.*;

import java.util.ArrayList;
import java.util.List;
import io.penstock.common.chat.ChatEvent;
import io.penstock.common.chat.Usage;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.SseEvent;
import tools.jackson.databind.JsonNode;

final class OpenAiDecoder extends TextStreamDecoder {
    private String identifier = "";
    private final UsageAccumulator usage = new UsageAccumulator(true);
    private boolean choiceSeen;

    @Override
    List<ChatEvent> decode(SseEvent event) {
        if (event.data().isEmpty() && event.event().isEmpty()) { return List.of(); }
        require(!done);
        require(event.event().isEmpty() || event.event().equals("message"));
        if (event.data().equals("[DONE]")) {
            require(started && finished);
            done = true;
            return List.of(new ChatEvent.Done());
        }
        JsonNode root = readEvent(event.data());
        if (root.has("error")) { throw new GatewayException(GatewayErrorCode.UPSTREAM_ERROR); }
        validateEnvelope(root, true, true);
        String nextId = id(root.path("id"));
        List<ChatEvent> events = new ArrayList<>();
        if (!started) {
            started = true;
            identifier = nextId;
            events.add(new ChatEvent.Start(identifier));
        }
        require(identifier.equals(nextId));
        JsonNode choices = array(root.path("choices"));
        if (choices.isEmpty()) {
            require(finished && root.hasNonNull("usage"));
        } else {
            require(!finished);
            JsonNode choice = singleChoice(root);
            JsonNode delta = choice.path("delta");
            assistantFields(delta);
            if (delta.has("role")) {
                require(!choiceSeen && text(delta.path("role")).equals("assistant"));
            }
            choiceSeen = true;
            if (delta.hasNonNull("content")) {
                String value = text(delta.path("content"));
                if (!value.isEmpty()) { events.add(new ChatEvent.TextDelta(value)); }
            }
            if (choice.hasNonNull("finish_reason")) {
                events.add(new ChatEvent.Finish(finish(choice.path("finish_reason"), true)));
                finished = true;
            }
        }
        usage.read(root.path("usage"));
        Usage current = usage.known();
        if (current != null && root.hasNonNull("usage")) { events.add(new ChatEvent.UsageUpdate(current)); }
        return List.copyOf(events);
    }
}
