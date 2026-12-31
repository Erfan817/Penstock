package io.penstock.governance.billing;

import java.util.Objects;
import io.penstock.common.chat.ChatCompletionAttempt;

/** Trusted immutable route and price snapshot. inputTokenLimit is a conservative configured cap, not a token estimate. */
public record CompletionBillingRoute(String model, String channelId, String pricingVersion,
        long inputTokenLimit, int maxOutputTokens, Long inputPrice, Long outputPrice,
        ChatCompletionAttempt attempt) {
    public CompletionBillingRoute {
        // Keep configured prices boxed until presence is checked: absent is not free.
        if (inputPrice == null || outputPrice == null) {
            throw new IllegalArgumentException("Missing completion billing price");
        }
        Objects.requireNonNull(model);
        Objects.requireNonNull(channelId);
        Objects.requireNonNull(pricingVersion);
        Objects.requireNonNull(attempt);
        if (model.isBlank() || model.length() > 128 || !channelId.matches("[A-Za-z0-9_-]{1,64}")
                || !pricingVersion.matches("[A-Za-z0-9_-]{1,64}") || inputTokenLimit < 0 || inputTokenLimit > 1_000_000
                || maxOutputTokens < 1 || maxOutputTokens > 1_000_000 || inputPrice < 0 || outputPrice < 0) {
            throw new IllegalArgumentException("Invalid completion billing route");
        }
    }

    @Override public String toString() { return "CompletionBillingRoute[redacted]"; }
}
