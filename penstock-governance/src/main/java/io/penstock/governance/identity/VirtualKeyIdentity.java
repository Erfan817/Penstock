package io.penstock.governance.identity;

import java.util.List;
import java.util.UUID;
import io.penstock.common.chat.Protocol;

/** Authenticated tenant-scoped principal, without key material. */
public record VirtualKeyIdentity(UUID tenantId, UUID keyId, List<String> allowedModels,
        List<Protocol> allowedProtocols, long version) {
    public VirtualKeyIdentity {
        allowedModels = List.copyOf(allowedModels);
        allowedProtocols = List.copyOf(allowedProtocols);
    }

    @Override public String toString() { return "VirtualKeyIdentity[redacted]"; }
}
