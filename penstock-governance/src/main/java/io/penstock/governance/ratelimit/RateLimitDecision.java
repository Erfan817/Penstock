package io.penstock.governance.ratelimit;

/** Admission result. Retry delay is in whole seconds for a future HTTP adapter. */
public record RateLimitDecision(boolean allowed, int retryAfterSeconds) {
    public RateLimitDecision {
        if (allowed ? retryAfterSeconds != 0 : retryAfterSeconds < 1 || retryAfterSeconds > 61) {
            throw new IllegalArgumentException("Invalid rate limit decision");
        }
    }
}
