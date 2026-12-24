package io.penstock.governance.billing;

import java.util.Objects;
import java.util.UUID;

/** Prices and bounds are immutable for this request. Fingerprint must never contain raw content. */
public record ReserveCommand(UUID tenantId, UUID requestId, String fingerprint, long inputLimit,
        long outputLimit, long inputPrice, long outputPrice, int leaseSeconds) {
    public ReserveCommand {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(requestId);
        Objects.requireNonNull(fingerprint);
        if (!fingerprint.matches("[0-9a-f]{64}") || inputLimit < 0 || inputLimit > 1_000_000
                || outputLimit < 0 || outputLimit > 1_000_000 || inputPrice < 0 || outputPrice < 0
                || leaseSeconds < 1 || leaseSeconds > 3600) {
            throw new BillingException(BillingException.Code.INVALID);
        }
    }

    @Override public String toString() { return "ReserveCommand[redacted]"; }
}
