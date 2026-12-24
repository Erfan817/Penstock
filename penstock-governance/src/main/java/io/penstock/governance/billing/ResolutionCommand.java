package io.penstock.governance.billing;

import java.util.Objects;
import java.util.UUID;

/** Internal authorized recovery instruction. Never log evidence, actor or customer data. */
public record ResolutionCommand(UUID tenantId, UUID requestId, UUID operationId, UUID actorId,
        Action action, Reason reason, String evidenceDigest, long inputTokens, long outputTokens) {
    public enum Action { SETTLE, WAIVE }
    public enum Reason { PROVIDER_CONFIRMED, CUSTOMER_WAIVER }

    public ResolutionCommand {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(requestId);
        Objects.requireNonNull(operationId);
        Objects.requireNonNull(actorId);
        Objects.requireNonNull(action);
        Objects.requireNonNull(reason);
        Objects.requireNonNull(evidenceDigest);
        if (!evidenceDigest.matches("[0-9a-f]{64}") || inputTokens < 0 || inputTokens > 1_000_000
                || outputTokens < 0 || outputTokens > 1_000_000
                || (action == Action.SETTLE && reason != Reason.PROVIDER_CONFIRMED)
                || (action == Action.WAIVE && reason != Reason.CUSTOMER_WAIVER)) {
            throw new BillingException(BillingException.Code.INVALID);
        }
    }

    @Override public String toString() { return "ResolutionCommand[redacted]"; }
}
