package io.penstock.common.protocol;

import java.util.Objects;
import io.penstock.common.chat.Protocol;

/** Explicit capability limits, not a claim of complete provider compatibility. */
public record CapabilityProfile(Protocol protocol, boolean text, boolean streaming,
        boolean images, boolean tools, boolean structuredOutput, boolean reasoning) {
    public CapabilityProfile {
        Objects.requireNonNull(protocol, "protocol");
    }

    public static CapabilityProfile textOnly(Protocol protocol) {
        return new CapabilityProfile(protocol, true, true, false, false, false, false);
    }
}
