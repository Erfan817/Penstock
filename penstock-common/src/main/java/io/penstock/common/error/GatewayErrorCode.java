package io.penstock.common.error;

/** Stable gateway error codes from docs/04-api-design.md section 3.1. */
public enum GatewayErrorCode {
    INVALID_REQUEST(400, "Invalid request"),
    UNSUPPORTED_CONVERSION(400, "Unsupported protocol conversion"),
    CONTEXT_LENGTH_EXCEEDED(400, "Context length exceeded"),
    GUARDRAIL_BLOCKED(400, "Request blocked by guardrail"),
    AUTHENTICATION_FAILED(401, "Invalid or missing API key"),
    KEY_EXPIRED(401, "API key expired"),
    KEY_DISABLED(401, "API key disabled"),
    QUOTA_EXHAUSTED(402, "Insufficient quota"),
    PERMISSION_DENIED(403, "Model not allowed for this key"),
    MODEL_NOT_FOUND(404, "Model not found"),
    BILLING_REQUEST_CONFLICT(409, "Billing request already exists"),
    PAYLOAD_TOO_LARGE(413, "Payload too large"),
    RPM_LIMIT_EXCEEDED(429, "RPM limit exceeded"),
    TPM_LIMIT_EXCEEDED(429, "TPM limit exceeded"),
    UPSTREAM_REJECTED(502, "Upstream rejected request"),
    UPSTREAM_ERROR(502, "Upstream error"),
    UPSTREAM_UNAVAILABLE(503, "No healthy upstream channel"),
    UPSTREAM_TIMEOUT(504, "Upstream timeout"),
    PROTOCOL_CONVERSION_ERROR(502, "Protocol conversion failed"),
    DEPENDENCY_UNAVAILABLE(503, "Dependency unavailable"),
    INTERNAL_ERROR(500, "Internal error");

    private final int httpStatus;
    private final String defaultMessage;

    GatewayErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    /** Default status. Protocol adapters may map UPSTREAM_REJECTED to 400 for invalid input. */
    public int httpStatus() {
        return httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
