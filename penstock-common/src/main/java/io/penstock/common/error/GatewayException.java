package io.penstock.common.error;

import java.util.Objects;

/** Only stable, public error messages cross protocol boundaries. */
public final class GatewayException extends RuntimeException {
    private final GatewayErrorCode code;

    public GatewayException(GatewayErrorCode code) {
        super(Objects.requireNonNull(code).defaultMessage());
        this.code = code;
    }

    public GatewayErrorCode code() {
        return code;
    }
}
