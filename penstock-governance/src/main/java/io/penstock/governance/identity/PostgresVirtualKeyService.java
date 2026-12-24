package io.penstock.governance.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.r2dbc.spi.ConnectionFactory;
import org.jspecify.annotations.Nullable;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

/** Uncached, fail-closed credential verification. Never pass plaintext to SQL or diagnostics. */
public final class PostgresVirtualKeyService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final DatabaseClient database;
    private final byte[] pepper;

    public PostgresVirtualKeyService(ConnectionFactory connections, byte[] pepper) {
        if (pepper.length < 32 || pepper.length > 1024) { throw new IllegalArgumentException("Invalid key pepper length"); }
        database = DatabaseClient.create(Objects.requireNonNull(connections));
        this.pepper = pepper.clone();
    }

    /** Each subscription creates a different key. A lost creation response cannot be recovered as plaintext. */
    public Mono<IssuedVirtualKey> issue(IssueVirtualKeyCommand command) {
        return Mono.defer(() -> {
            UUID keyId = UUID.randomUUID();
            String prefix = "sk-pen-" + randomHex(8);
            String plaintext = prefix + "_" + randomHex(32);
            var query = database.sql("SELECT * FROM identity.issue_key(:tenant,:key,:actor,:prefix,:hash,:models,:protocols,:expires)")
                    .bind("tenant", command.tenantId()).bind("key", keyId).bind("actor", command.actorId())
                    .bind("prefix", prefix).bind("hash", hash(plaintext))
                    .bind("models", command.allowedModels().toArray(String[]::new))
                    .bind("protocols", command.allowedProtocols().stream().map(Enum::name).toArray(String[]::new));
            query = command.expiresAt() == null ? query.bindNull("expires", OffsetDateTime.class)
                    : query.bind("expires", command.expiresAt().atOffset(ZoneOffset.UTC));
            return query.map((row, metadata) -> new IssuedVirtualKey(command.tenantId(), keyId, prefix, plaintext,
                    command.expiresAt(), Objects.requireNonNull(row.get("version", Long.class)))).one()
                    .switchIfEmpty(Mono.error(new KeyManagementException(KeyManagementException.Code.UNAVAILABLE)));
        }).timeout(TIMEOUT).onErrorMap(PostgresVirtualKeyService::managementError);
    }

    public Mono<VirtualKeyIdentity> authenticate(@Nullable String plaintext, Protocol protocol, @Nullable String model) {
        if (plaintext == null || plaintext.length() != 88 || !plaintext.matches("sk-pen-[0-9a-f]{16}_[0-9a-f]{64}")) {
            return Mono.error(new GatewayException(GatewayErrorCode.AUTHENTICATION_FAILED));
        }
        return Mono.defer(() -> database.sql("SELECT * FROM identity.lookup_key(:prefix)")
                .bind("prefix", plaintext.substring(0, 23)).map((row, metadata) -> {
                    byte[] stored = Objects.requireNonNull(row.get("key_hash", byte[].class));
                    if (stored.length != 32) {
                        throw new IllegalStateException("Invalid stored key state");
                    }
                    boolean keyEnabled = Objects.requireNonNull(row.get("key_enabled", Boolean.class));
                    boolean expired = Objects.requireNonNull(row.get("expired", Boolean.class));
                    boolean tenantEnabled = Objects.requireNonNull(row.get("tenant_enabled", Boolean.class));
                    if (!MessageDigest.isEqual(stored, hash(plaintext))) {
                        throw new GatewayException(GatewayErrorCode.AUTHENTICATION_FAILED);
                    }
                    if (!keyEnabled) {
                        throw new GatewayException(GatewayErrorCode.KEY_DISABLED);
                    }
                    if (expired) {
                        throw new GatewayException(GatewayErrorCode.KEY_EXPIRED);
                    }
                    var models = List.of(Objects.requireNonNull(row.get("allowed_models", String[].class)));
                    var protocols = Arrays.stream(Objects.requireNonNull(row.get("allowed_protocols", String[].class)))
                            .map(Protocol::valueOf).toList();
                    if (!tenantEnabled || !protocols.contains(protocol)
                            || (model != null && !models.contains(model))) {
                        throw new GatewayException(GatewayErrorCode.PERMISSION_DENIED);
                    }
                    return new VirtualKeyIdentity(Objects.requireNonNull(row.get("tenant_id", UUID.class)),
                            Objects.requireNonNull(row.get("key_id", UUID.class)), models, protocols,
                            Objects.requireNonNull(row.get("version", Long.class)));
                }).one().switchIfEmpty(Mono.error(new GatewayException(GatewayErrorCode.AUTHENTICATION_FAILED))))
                .timeout(TIMEOUT).onErrorMap(error -> error instanceof GatewayException ? error
                        : new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    public Mono<Void> disable(UUID tenant, UUID keyId, UUID operation, UUID actor, long expectedVersion) {
        return Mono.defer(() -> database.sql("SELECT identity.disable_key(:tenant,:key,:operation,:actor,:version)")
                .bind("tenant", tenant).bind("key", keyId).bind("operation", operation).bind("actor", actor)
                .bind("version", expectedVersion).fetch().one().then())
                .timeout(TIMEOUT).onErrorMap(PostgresVirtualKeyService::managementError);
    }

    public Mono<Void> setTenantEnabled(UUID tenant, UUID operation, UUID actor, boolean enabled) {
        return Mono.defer(() -> database.sql("SELECT identity.set_tenant_access(:tenant,:operation,:actor,:enabled)")
                .bind("tenant", tenant).bind("operation", operation).bind("actor", actor).bind("enabled", enabled)
                .fetch().one().then()).timeout(TIMEOUT).onErrorMap(PostgresVirtualKeyService::managementError);
    }

    private byte[] hash(String plaintext) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(plaintext.getBytes(StandardCharsets.UTF_8));
            return digest.digest(pepper);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Required digest unavailable", exception);
        }
    }

    private static String randomHex(int bytes) {
        var value = new byte[bytes];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private static KeyManagementException managementError(Throwable failure) {
        if (failure instanceof KeyManagementException management) { return management; }
        Throwable cause = failure;
        for (int i = 0; i < 12 && cause != null; i++, cause = cause.getCause()) {
            if (cause instanceof io.r2dbc.spi.R2dbcException driver && "P0001".equals(driver.getSqlState())) {
                if ("KEY_INVALID".equals(driver.getMessage())) { return new KeyManagementException(KeyManagementException.Code.INVALID); }
                if ("KEY_CONFLICT".equals(driver.getMessage())) { return new KeyManagementException(KeyManagementException.Code.CONFLICT); }
            }
        }
        return new KeyManagementException(KeyManagementException.Code.UNAVAILABLE);
    }
}
