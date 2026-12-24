package io.penstock.common.chat;

import java.util.Objects;

/** Plain text only. Rich content must be rejected explicitly by ingress codecs. */
public record ChatMessage(Role role, String text) {
    public enum Role { SYSTEM, USER, ASSISTANT }

    public ChatMessage {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(text, "text");
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Empty message");
        }
    }

    @Override
    public String toString() {
        return "ChatMessage[role=" + role + ",textLength=" + text.length() + "]";
    }
}
