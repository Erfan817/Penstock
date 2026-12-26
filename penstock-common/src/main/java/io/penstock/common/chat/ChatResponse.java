package io.penstock.common.chat;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** A completed upstream response. Absent usage is unknown, not zero. */
public record ChatResponse(String id, String text, FinishReason finishReason, @Nullable Usage usage) {
    public ChatResponse {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(finishReason, "finishReason");
        if (id.isBlank() || id.length() > 256) {
            throw new IllegalArgumentException("Invalid response identifier");
        }
    }

    @Override
    public String toString() {
        return "ChatResponse[textLength=" + text.length() + ",finishReason=" + finishReason + "]";
    }
}
