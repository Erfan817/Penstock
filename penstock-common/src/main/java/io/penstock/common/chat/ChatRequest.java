package io.penstock.common.chat;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Immutable, bounded subset shared by the initial text-only protocol implementations. */
public record ChatRequest(
        String model, List<ChatMessage> messages, boolean stream, boolean includeUsage,
        int maxTokens, @Nullable Double temperature, @Nullable Double topP, List<String> stop,
        @Nullable CallMetadata metadata) {

    public ChatRequest {
        Objects.requireNonNull(model, "model");
        messages = List.copyOf(messages);
        stop = List.copyOf(stop);
        if (model.isBlank() || model.length() > 128 || messages.isEmpty() || messages.size() > 1024
                || maxTokens < 1 || maxTokens > 1_000_000 || stop.size() > 4) {
            throw new IllegalArgumentException("Invalid chat request bounds");
        }
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0 || temperature > 2)) {
            throw new IllegalArgumentException("Invalid temperature");
        }
        if (topP != null && (!Double.isFinite(topP) || topP < 0 || topP > 1)) {
            throw new IllegalArgumentException("Invalid top_p");
        }
        if (stop.stream().anyMatch(value -> value.isEmpty() || value.length() > 256)) {
            throw new IllegalArgumentException("Invalid stop sequence");
        }
    }

    public ChatRequest(String model, List<ChatMessage> messages, boolean stream, boolean includeUsage,
            int maxTokens, @Nullable Double temperature, @Nullable Double topP, List<String> stop) {
        this(model, messages, stream, includeUsage, maxTokens, temperature, topP, stop, null);
    }

    public ChatRequest withMetadata(CallMetadata metadata) {
        return new ChatRequest(model, messages, stream, includeUsage, maxTokens, temperature, topP, stop,
                Objects.requireNonNull(metadata));
    }

    @Override
    public String toString() {
        return "ChatRequest[messageCount=" + messages.size() + ",stream=" + stream + "]";
    }
}
