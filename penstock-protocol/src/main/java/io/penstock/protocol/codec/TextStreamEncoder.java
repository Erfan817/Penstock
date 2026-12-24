package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.CodecJson.*;
import static io.penstock.protocol.codec.TextCodec.*;
import static io.penstock.common.error.GatewayErrorCode.PROTOCOL_CONVERSION_ERROR;

import java.util.ArrayList;
import java.util.List;
import io.penstock.common.chat.ChatEvent;
import io.penstock.common.chat.FinishReason;
import io.penstock.common.chat.Usage;
import io.penstock.common.protocol.StreamEncoder;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/** Emits each text delta immediately and retains only scalar session metadata. */
final class TextStreamEncoder implements StreamEncoder {
    private final String model;
    private final boolean includeUsage;
    private final boolean openAi;
    private String identifier = "";
    private boolean started;
    private boolean blockOpen;
    private boolean done;
    private boolean failed;
    private @Nullable FinishReason reason;
    private @Nullable Usage usage;

    TextStreamEncoder(String model, boolean includeUsage, boolean openAi) {
        this.model = model;
        this.includeUsage = includeUsage;
        this.openAi = openAi;
    }

    @Override
    public List<String> accept(ChatEvent event) {
        return safe(PROTOCOL_CONVERSION_ERROR, () -> {
            require(!failed);
            try {
                require(!done);
                return encode(event);
            } catch (RuntimeException failure) {
                failed = true;
                throw failure;
            }
        });
    }

    private List<String> encode(ChatEvent event) {
        List<String> frames = new ArrayList<>();
        if (event instanceof ChatEvent.Start start) {
            require(!started);
            started = true;
            identifier = start.id();
            if (openAi) {
                ObjectNode root = chunk();
                root.withArrayProperty("choices").path(0).path("delta").asObject().put("role", "assistant");
                frames.add(frame("", root));
            } else {
                ObjectNode root = typed("message_start");
                ObjectNode message = envelope(identifier, model, false, true);
                message.putArray("content");
                message.putNull("stop_reason").putNull("stop_sequence");
                root.set("message", message);
                frames.add(frame("message_start", root));
            }
            return List.copyOf(frames);
        }
        require(started);
        switch (event) {
            case ChatEvent.TextDelta delta -> {
                require(reason == null);
                if (!delta.text().isEmpty()) {
                    if (openAi) {
                        ObjectNode root = chunk();
                        root.path("choices").path(0).path("delta").asObject().put("content", delta.text());
                        frames.add(frame("", root));
                    } else {
                        if (!blockOpen) {
                            ObjectNode root = typed("content_block_start").put("index", 0);
                            root.putObject("content_block").put("type", "text").put("text", "");
                            frames.add(frame("content_block_start", root));
                            blockOpen = true;
                        }
                        ObjectNode root = typed("content_block_delta").put("index", 0);
                        root.putObject("delta").put("type", "text_delta").put("text", delta.text());
                        frames.add(frame("content_block_delta", root));
                    }
                }
            }
            case ChatEvent.UsageUpdate update -> {
                Usage next = update.usage();
                if (usage != null) {
                    require(next.inputTokens() >= usage.inputTokens() && next.outputTokens() >= usage.outputTokens());
                }
                usage = next;
            }
            case ChatEvent.Finish finish -> {
                require(reason == null);
                reason = finish.reason();
                if (openAi) {
                    ObjectNode root = chunk();
                    root.path("choices").path(0).asObject().put("finish_reason", finish(reason, true));
                    frames.add(frame("", root));
                } else if (blockOpen) {
                    frames.add(frame("content_block_stop", typed("content_block_stop").put("index", 0)));
                    blockOpen = false;
                }
            }
            case ChatEvent.Done ignored -> {
                require(reason != null);
                if (openAi) {
                    if (includeUsage && usage != null) {
                        ObjectNode root = envelope(identifier, model, true, true);
                        root.putArray("choices");
                        root.set("usage", usage(usage, true));
                        frames.add(frame("", root));
                    }
                    frames.add("data: [DONE]\n\n");
                } else {
                    ObjectNode root = typed("message_delta");
                    root.putObject("delta").put("stop_reason", finish(reason, false)).putNull("stop_sequence");
                    if (includeUsage && usage != null) { root.set("usage", usage(usage, false)); }
                    frames.add(frame("message_delta", root));
                    frames.add(frame("message_stop", typed("message_stop")));
                }
                done = true;
            }
            case ChatEvent.Start ignored -> throw protocol();
        }
        return List.copyOf(frames);
    }

    private ObjectNode chunk() {
        ObjectNode root = envelope(identifier, model, true, true);
        ObjectNode choice = root.putArray("choices").addObject().put("index", 0).putNull("finish_reason");
        choice.putObject("delta");
        return root;
    }

    private static ObjectNode typed(String type) {
        return obj().put("type", type);
    }
}
