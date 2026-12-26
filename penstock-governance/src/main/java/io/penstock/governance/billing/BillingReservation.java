package io.penstock.governance.billing;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A durable state snapshot. DISPATCHED must never authorize a second provider invocation. */
public record BillingReservation(UUID tenantId, UUID requestId, State state, long reservedMicros,
        Instant expiresAt, int lastSequence, long inputTokens, long outputTokens, @Nullable Long costMicros) {
    public enum State { RESERVED, DISPATCHED, EVIDENCED, SETTLED, RELEASED, UNKNOWN }
}
