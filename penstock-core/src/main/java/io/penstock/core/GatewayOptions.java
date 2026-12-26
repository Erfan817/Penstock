package io.penstock.core;

import java.time.Duration;
import java.util.Objects;

/** Resource and timeout limits for the first gateway transport. */
public record GatewayOptions(Duration firstTokenTimeout, Duration idleTimeout, Duration maxDuration,
        int maxAttempts, int maxConnections, int pendingAcquireLimit) {
    public GatewayOptions {
        for (var value : new Duration[]{firstTokenTimeout, idleTimeout, maxDuration}) {
            Objects.requireNonNull(value);
            if (value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException("Timeouts must be positive");
            }
        }
        if (maxAttempts < 1 || maxAttempts > 16 || maxConnections < 1 || maxConnections > 1024
                || pendingAcquireLimit < 1 || pendingAcquireLimit > 4096) {
            throw new IllegalArgumentException("Invalid transport limits");
        }
    }

    public static GatewayOptions defaults() {
        return new GatewayOptions(Duration.ofSeconds(5), Duration.ofSeconds(15),
                Duration.ofMinutes(5), 3, 128, 256);
    }
}
