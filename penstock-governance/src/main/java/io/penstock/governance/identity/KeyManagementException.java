package io.penstock.governance.identity;

/** Stable administrative errors. No driver diagnostics or key material are attached. */
public final class KeyManagementException extends RuntimeException {
    public enum Code { INVALID, CONFLICT, UNAVAILABLE }
    private final Code code;

    public KeyManagementException(Code code) {
        super("Virtual Key operation failed: " + code.name());
        this.code = code;
    }

    public Code code() { return code; }
}
