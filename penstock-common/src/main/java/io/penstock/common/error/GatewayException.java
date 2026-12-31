package io.penstock.common.error;

import java.util.Objects;

/** Only stable, public error messages cross protocol boundaries. */
public final class GatewayException extends RuntimeException {
    private final GatewayErrorCode code;
    private final int retryAfterSeconds;

    public GatewayException(GatewayErrorCode code) {
        this(code, 0);
    }

    private GatewayException(GatewayErrorCode code, int retryAfterSeconds) {
        super(Objects.requireNonNull(code).defaultMessage());
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** Only for local admission decisions, never for upstream response headers. */
    public static GatewayException rateLimited(GatewayErrorCode code, int seconds) {
        if ((code != GatewayErrorCode.RPM_LIMIT_EXCEEDED && code != GatewayErrorCode.TPM_LIMIT_EXCEEDED)
                || seconds < 1 || seconds > 61) {
            throw new IllegalArgumentException("Invalid rate limit decision");
        }
        return new GatewayException(code, seconds);
    }

    /** Zero means the error carries no retry advice. */
    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public GatewayErrorCode code() {
        return code;
    }
}
