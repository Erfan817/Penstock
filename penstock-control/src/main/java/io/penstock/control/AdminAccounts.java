package io.penstock.control;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Startup-only directory. Never include configuration values in binding diagnostics. */
final class AdminAccounts {
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(tools.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();
    static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.@-]{1,64}");
    private static final Pattern HASH = Pattern.compile(
            "\\$argon2id\\$v=19\\$m=19456,t=2,p=1\\$[A-Za-z0-9+/]{22}\\$[A-Za-z0-9+/]{43}");

    record Account(String username, String passwordHash, String role, @Nullable String tenantId) {
        @Override public String toString() { return "Account[redacted]"; }
    }

    static Map<String, Account> parse(String source) {
        try {
            if (source.length() > 32768) { throw new IllegalArgumentException(); }
            var accounts = JSON.readValue(source, Account[].class);
            if (accounts == null || accounts.length == 0 || accounts.length > 64) { throw new IllegalArgumentException(); }
            var directory = new HashMap<String, Account>();
            for (var account : accounts) {
                if (account == null || account.username == null || !NAME.matcher(account.username).matches()
                        || account.passwordHash == null || !HASH.matcher(account.passwordHash).matches()
                        || directory.put(account.username, account) != null || !validScope(account)) {
                    throw new IllegalArgumentException();
                }
            }
            return Map.copyOf(directory);
        } catch (JacksonException | IllegalArgumentException e) {
            // Jackson diagnostics may include credential material.
            throw new IllegalArgumentException("Invalid admin account configuration");
        }
    }

    private static boolean validScope(Account account) {
        return ("ADMIN".equals(account.role) && account.tenantId == null)
                || ("TENANT_OWNER".equals(account.role) && account.tenantId != null
                && UUID.fromString(account.tenantId).toString().equals(account.tenantId));
    }
}
