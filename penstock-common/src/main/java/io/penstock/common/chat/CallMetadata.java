package io.penstock.common.chat;

import java.util.Objects;
import java.util.UUID;

/** Explicit correlation across async libraries. Identifiers are never accepted as billing idempotency keys. */
public record CallMetadata(String requestId, String traceparent) {
    public CallMetadata {
        Objects.requireNonNull(requestId);
        Objects.requireNonNull(traceparent);
        if (!requestId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                || UUID.fromString(requestId).version() != 7 || UUID.fromString(requestId).variant() != 2
                || !traceparent.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
                || traceparent.substring(3, 35).equals("0".repeat(32))
                || traceparent.substring(36, 52).equals("0".repeat(16))) {
            throw new IllegalArgumentException("Invalid call metadata");
        }
    }
}
