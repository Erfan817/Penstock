package io.penstock.common.chat;

/** Provider-reported cumulative usage, never an implicit estimate. */
public record Usage(long inputTokens, long outputTokens) {
    public Usage {
        if (inputTokens < 0 || outputTokens < 0 || inputTokens > Long.MAX_VALUE - outputTokens) {
            throw new IllegalArgumentException("Invalid token usage");
        }
    }

    public long totalTokens() {
        return inputTokens + outputTokens;
    }
}
