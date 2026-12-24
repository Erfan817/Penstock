package io.penstock.governance.identity;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Creation result only. No lookup API can recover plainKey. */
public record IssuedVirtualKey(UUID tenantId, UUID keyId, String keyPrefix, String plainKey,
        @Nullable Instant expiresAt, long version) {
    @Override public String toString() { return "IssuedVirtualKey[redacted]"; }
}
