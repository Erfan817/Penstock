package io.penstock.governance.identity;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import io.penstock.common.chat.Protocol;
import org.jspecify.annotations.Nullable;

/** Caller must authorize tenant and actor before issuance. Empty allowlists deny access. */
public record IssueVirtualKeyCommand(UUID tenantId, UUID actorId, List<String> allowedModels,
        List<Protocol> allowedProtocols, @Nullable Instant expiresAt) {
    public IssueVirtualKeyCommand {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(actorId);
        allowedModels = List.copyOf(allowedModels);
        allowedProtocols = List.copyOf(allowedProtocols);
        if (allowedModels.size() > 128 || allowedModels.stream().anyMatch(m -> m.isBlank() || m.length() > 128)
                || allowedModels.stream().distinct().count() != allowedModels.size()
                || allowedProtocols.size() > 2 || allowedProtocols.stream().distinct().count() != allowedProtocols.size()) {
            throw new IllegalArgumentException("Invalid Virtual Key permissions");
        }
    }
    @Override public String toString() { return "IssueVirtualKeyCommand[redacted]"; }
}
