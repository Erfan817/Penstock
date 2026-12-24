package io.penstock.governance;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.jspecify.annotations.Nullable;

/** Explicitly unbilled local-development access only, not the production Virtual Key system. */
public final class DevelopmentKeyVerifier {
    private final byte[] expectedHash;

    public DevelopmentKeyVerifier(String configuredKey) {
        if (configuredKey.length() < 24 || configuredKey.length() > 4096 || configuredKey.isBlank()
                || configuredKey.contains("\r") || configuredKey.contains("\n")) {
            throw new IllegalArgumentException("Development access key must contain 24 to 4096 characters");
        }
        expectedHash = hash(configuredKey);
    }

    public boolean matches(@Nullable String suppliedKey) {
        return suppliedKey != null && !suppliedKey.isEmpty() && suppliedKey.length() <= 4096
                && MessageDigest.isEqual(expectedHash, hash(suppliedKey));
    }

    private static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Required digest is unavailable", exception);
        }
    }
}
