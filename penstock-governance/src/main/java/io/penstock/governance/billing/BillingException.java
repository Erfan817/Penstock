package io.penstock.governance.billing;

/** Stable errors. Driver details, SQL and credentials are never attached. */
public final class BillingException extends RuntimeException {
    public enum Code { INVALID, CONFLICT, QUOTA, UNCERTAIN, ACCOUNT_MISSING, REQUEST_MISSING, UNAVAILABLE }
    private final Code code;

    public BillingException(Code code) {
        super("Billing operation failed: " + code.name());
        this.code = code;
    }

    public Code code() { return code; }
}
