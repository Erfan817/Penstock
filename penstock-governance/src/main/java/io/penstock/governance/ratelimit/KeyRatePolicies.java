package io.penstock.governance.ratelimit;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;

/** Server-configured, immutable snapshot. No wildcard, model override or unlimited default. */
public final class KeyRatePolicies {
    public static final int MAX_ENTRIES = 4096;
    private final Map<Subject, Policy> policies;

    private record Subject(UUID tenantId, UUID keyId) {}

    /** Zero explicitly denies admission for the dimension. */
    public record Policy(UUID tenantId, UUID keyId, long rpm, long tpm) {
        public Policy {
            Objects.requireNonNull(tenantId);
            Objects.requireNonNull(keyId);
            if (rpm < 0 || rpm > RedisRateLimiter.MAX_LIMIT || tpm < 0 || tpm > RedisRateLimiter.MAX_LIMIT) {
                throw new IllegalArgumentException("Invalid key rate limits");
            }
        }

        @Override public String toString() { return "Policy[redacted]"; }
    }

    public KeyRatePolicies(List<Policy> entries) {
        if (entries.size() > MAX_ENTRIES) { throw new IllegalArgumentException("Too many key rate policies"); }
        var snapshot = new HashMap<Subject, Policy>();
        for (var entry : entries) {
            if (snapshot.putIfAbsent(new Subject(entry.tenantId(), entry.keyId()), entry) != null) {
                throw new IllegalArgumentException("Duplicate key rate policy");
            }
        }
        policies = Map.copyOf(snapshot);
    }

    public Policy require(UUID tenantId, UUID keyId) {
        var policy = policies.get(new Subject(tenantId, keyId));
        if (policy == null) { throw new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE); }
        return policy;
    }
}
