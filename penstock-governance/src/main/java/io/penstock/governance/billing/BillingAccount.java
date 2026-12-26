package io.penstock.governance.billing;

import java.util.UUID;

public record BillingAccount(UUID tenantId, long balanceMicros, long heldMicros) {
    public long availableMicros() { return Math.subtractExact(balanceMicros, heldMicros); }
}
