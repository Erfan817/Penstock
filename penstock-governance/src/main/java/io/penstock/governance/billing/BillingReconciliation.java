package io.penstock.governance.billing;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/** Read-only comparison from one database statement snapshot. No repair is implied. */
public record BillingReconciliation(UUID tenantId, long balanceMicros, long heldMicros,
        BigDecimal eventBalance, BigDecimal eventHeld, BigDecimal requestHeld,
        long unknownRequests, long expiredRequests) {
    public BillingReconciliation {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(eventBalance);
        Objects.requireNonNull(eventHeld);
        Objects.requireNonNull(requestHeld);
    }

    public boolean consistent() {
        return eventBalance.compareTo(BigDecimal.valueOf(balanceMicros)) == 0
                && eventHeld.compareTo(BigDecimal.valueOf(heldMicros)) == 0
                && requestHeld.compareTo(BigDecimal.valueOf(heldMicros)) == 0;
    }

    public boolean requiresAttention() {
        return !consistent() || unknownRequests > 0 || expiredRequests > 0;
    }
}
