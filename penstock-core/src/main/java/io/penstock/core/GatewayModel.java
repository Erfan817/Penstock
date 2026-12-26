package io.penstock.core;

import java.util.List;
import java.util.Objects;

/** An immutable request-level route snapshot with ordered initial fallback. */
public record GatewayModel(String name, int maxOutputTokens, List<UpstreamChannel> channels) {
    public GatewayModel {
        Objects.requireNonNull(name);
        channels = List.copyOf(channels);
        if (name.isBlank() || name.length() > 128 || maxOutputTokens < 1 || maxOutputTokens > 1_000_000
                || channels.isEmpty() || channels.size() > 16
                || channels.stream().map(UpstreamChannel::id).distinct().count() != channels.size()) {
            throw new IllegalArgumentException("Invalid model route");
        }
    }
}
