package io.penstock.common.protocol;

import java.util.Objects;

/** One complete SSE event, after bounded UTF-8 line framing. */
public record SseEvent(String event, String data) {
    public SseEvent {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(data, "data");
    }

    @Override
    public String toString() {
        return "SseEvent[dataLength=" + data.length() + "]";
    }
}
