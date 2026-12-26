package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.CodecJson.*;
import static io.penstock.protocol.codec.TextCodec.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import io.penstock.common.chat.ChatEvent;
import io.penstock.common.chat.Usage;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.SseEvent;
import tools.jackson.databind.JsonNode;

final class AnthropicDecoder extends TextStreamDecoder {
    private final UsageAccumulator usage = new UsageAccumulator(false);
    /** Only a message_delta output counter confirms final usage; the message_start seed does not. */
    private boolean outputConfirmed;
    private boolean blockOpen;
    private long nextBlock;

    @Override
    List<ChatEvent> decode(SseEvent event) {
        if (event.data().isEmpty() && event.event().isEmpty()) { return List.of(); }
        JsonNode root = readEvent(event.data());
        String type = text(root.path("type"));
        require(event.event().equals(type));
        if (type.equals("ping")) { return List.of(); }
        require(!done);
        List<ChatEvent> events = new ArrayList<>();
        switch (type) {
            case "message_start" -> {
                require(!started);
                JsonNode message = object(root.path("message"));
                validateEnvelope(message, false, true);
                require(text(message.path("type")).equals("message"));
                require(text(message.path("role")).equals("assistant"));
                require(array(message.path("content")).isEmpty());
                require(!message.hasNonNull("stop_reason"));
                reject(message, "error");
                events.add(new ChatEvent.Start(id(message.path("id"))));
                started = true;
                // message_start may seed an initial output_tokens count (often zero), but it is not final usage.
                usage.read(message.path("usage"));
            }
            case "content_block_start" -> {
                require(started && !finished && !blockOpen);
                require(integer(root.path("index")) == nextBlock);
                String initial = textBlock(root.path("content_block"));
                blockOpen = true;
                if (!initial.isEmpty()) { events.add(new ChatEvent.TextDelta(initial)); }
            }
            case "content_block_delta" -> {
                require(started && !finished && blockOpen);
                require(integer(root.path("index")) == nextBlock);
                JsonNode delta = object(root.path("delta"));
                if (!text(delta.path("type")).equals("text_delta")) { throw unsupported(); }
                fields(delta, Set.of("type", "text"));
                String value = text(delta.path("text"));
                if (!value.isEmpty()) { events.add(new ChatEvent.TextDelta(value)); }
            }
            case "content_block_stop" -> {
                require(started && !finished && blockOpen);
                require(integer(root.path("index")) == nextBlock);
                blockOpen = false;
                nextBlock++;
            }
            case "message_delta" -> {
                require(started && !blockOpen);
                JsonNode delta = object(root.path("delta"));
                fields(delta, Set.of("stop_reason", "stop_sequence"));
                validateStopSequence(delta);
                JsonNode reportedUsage = root.path("usage");
                usage.read(reportedUsage);
                if (reportedUsage.isObject() && reportedUsage.hasNonNull("output_tokens")) {
                    outputConfirmed = true;
                }
                addUsage(events);
                if (delta.hasNonNull("stop_reason")) {
                    require(!finished);
                    events.add(new ChatEvent.Finish(finish(delta.path("stop_reason"), false)));
                    finished = true;
                } else {
                    require(root.hasNonNull("usage"));
                }
            }
            case "message_stop" -> {
                require(started && finished && !blockOpen);
                done = true;
                events.add(new ChatEvent.Done());
            }
            case "error" -> throw new GatewayException(GatewayErrorCode.UPSTREAM_ERROR);
            default -> throw unsupported();
        }
        return List.copyOf(events);
    }

    private void addUsage(List<ChatEvent> events) {
        if (!outputConfirmed) { return; }
        Usage current = usage.known();
        if (current != null) { events.add(new ChatEvent.UsageUpdate(current)); }
    }
}
