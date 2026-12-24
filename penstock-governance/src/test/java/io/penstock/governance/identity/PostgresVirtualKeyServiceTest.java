package io.penstock.governance.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.Result;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import io.r2dbc.spi.Statement;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class PostgresVirtualKeyServiceTest {
    private final UUID tenant = UUID.randomUUID(), key = UUID.randomUUID(), actor = UUID.randomUUID();
    private final byte[] pepper = new byte[32];
    private final String plaintext = "sk-pen-" + "a".repeat(16) + "_" + "b".repeat(64);
    private final ConnectionFactory factory = mock(ConnectionFactory.class);
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private final Result result = mock(Result.class);
    private final Row row = mock(Row.class);
    private final RowMetadata metadata = mock(RowMetadata.class);
    private final AtomicReference<byte[]> boundHash = new AtomicReference<>();
    private final AtomicReference<String> boundPrefix = new AtomicReference<>();

    private PostgresVirtualKeyService service() throws Exception {
        Arrays.fill(pepper, (byte)7);
        var info = mock(ConnectionFactoryMetadata.class);
        when(info.getName()).thenReturn("PostgreSQL");
        when(factory.getMetadata()).thenReturn(info);
        when(factory.create()).thenAnswer(ignored -> Mono.just(connection));
        when(connection.close()).thenReturn(Mono.empty());
        when(connection.createStatement(anyString())).thenReturn(statement);
        org.mockito.stubbing.Answer<Statement> capture = invocation -> {
            Object value = invocation.getArgument(1);
            if (value instanceof io.r2dbc.spi.Parameter parameter) { value = parameter.getValue(); }
            if (value instanceof byte[] hash) { boundHash.set(hash.clone()); }
            if (value instanceof String text && text.matches("sk-pen-[0-9a-f]{16}")) { boundPrefix.set(text); }
            return statement;
        };
        when(statement.bind(anyString(), any())).thenAnswer(capture);
        when(statement.bind(any(Integer.class), any())).thenAnswer(capture);
        when(statement.bindNull(any(Integer.class), any())).thenReturn(statement);
        when(statement.bindNull(anyString(), any())).thenReturn(statement);
        when(statement.execute()).thenAnswer(ignored -> Flux.just(result));
        when(result.map(any(BiFunction.class))).thenAnswer(invocation -> {
            BiFunction<Row, RowMetadata, Object> mapping = invocation.getArgument(0);
            return Flux.defer(() -> Flux.just(mapping.apply(row, metadata)));
        });
        when(row.get("key_hash", byte[].class)).thenReturn(hash(plaintext, pepper));
        when(row.get("key_enabled", Boolean.class)).thenReturn(true);
        when(row.get("tenant_enabled", Boolean.class)).thenReturn(true);
        when(row.get("expired", Boolean.class)).thenReturn(false);
        when(row.get("allowed_models", String[].class)).thenReturn(new String[]{"model"});
        when(row.get("allowed_protocols", String[].class)).thenReturn(new String[]{"OPENAI"});
        when(row.get("tenant_id", UUID.class)).thenReturn(tenant);
        when(row.get("key_id", UUID.class)).thenReturn(key);
        when(row.get("version", Long.class)).thenReturn(1L);
        return new PostgresVirtualKeyService(factory, pepper);
    }

    @Test
    void issueReturnsUniqueCreationOnlyKeysAndBindsOnlyDigests() throws Exception {
        var service = service();
        var command = new IssueVirtualKeyCommand(tenant, actor, List.of("model"), List.of(Protocol.OPENAI), null);
        var first = service.issue(command).block();
        assertThat(first.tenantId()).isEqualTo(tenant);
        assertThat(first.keyId()).isNotNull();
        assertThat(first.plainKey()).startsWith(first.keyPrefix() + "_");
        assertThat(first.plainKey()).matches("sk-pen-[0-9a-f]{16}_[0-9a-f]{64}");
        assertThat(first.expiresAt()).isNull();
        assertThat(first.version()).isEqualTo(1);
        assertThat(first.toString()).doesNotContain(first.plainKey());
        assertThat(boundHash.get()).isEqualTo(hash(first.plainKey(), pepper));
        assertThat(boundPrefix.get()).isEqualTo(first.keyPrefix());
        var expires = Instant.now().plusSeconds(600);
        var second = service.issue(new IssueVirtualKeyCommand(tenant, actor, List.of(), List.of(), expires)).block();
        assertThat(second.expiresAt()).isEqualTo(expires);
        assertThat(second.plainKey()).isNotEqualTo(first.plainKey());
        assertThat(command.toString()).doesNotContain(tenant.toString());
    }

    @Test
    void authenticateReturnsOnlyTenantScopedPermissionsAndPepperIsCopied() throws Exception {
        var service = service();
        Arrays.fill(pepper, (byte)9);
        var principal = service.authenticate(plaintext, Protocol.OPENAI, "model").block();
        assertThat(principal.tenantId()).isEqualTo(tenant);
        assertThat(principal.keyId()).isEqualTo(key);
        assertThat(principal.allowedModels()).containsExactly("model");
        assertThat(principal.allowedProtocols()).containsExactly(Protocol.OPENAI);
        assertThat(principal.version()).isEqualTo(1);
        assertThat(principal.toString()).doesNotContain(tenant.toString(), plaintext);
        assertThatThrownBy(() -> principal.allowedModels().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(service.authenticate(plaintext, Protocol.OPENAI, null).block()).isNotNull();
    }

    @Test
    void invalidCredentialFormsNeverReachDatabase() throws Exception {
        var service = service();
        when(factory.create()).thenAnswer(ignored -> Mono.error(new AssertionError("Unexpected connection")));
        for (String invalid : new String[]{null, "", "Bearer " + plaintext, plaintext + "x", plaintext.toUpperCase()}) {
            authError(service.authenticate(invalid, Protocol.OPENAI, "model"), GatewayErrorCode.AUTHENTICATION_FAILED);
        }
    }

    @Test
    void credentialMismatchAndStatusFailuresUseStablePublicCodes() throws Exception {
        var service = service();
        authError(service.authenticate(plaintext.substring(0,plaintext.length()-1)+"a", Protocol.OPENAI, "model"),
                GatewayErrorCode.AUTHENTICATION_FAILED);
        when(row.get("key_enabled", Boolean.class)).thenReturn(false);
        authError(service.authenticate(plaintext, Protocol.OPENAI, "model"), GatewayErrorCode.KEY_DISABLED);
        when(row.get("key_enabled", Boolean.class)).thenReturn(true);
        when(row.get("expired", Boolean.class)).thenReturn(true);
        authError(service.authenticate(plaintext, Protocol.OPENAI, "model"), GatewayErrorCode.KEY_EXPIRED);
        when(row.get("expired", Boolean.class)).thenReturn(false);
        when(row.get("tenant_enabled", Boolean.class)).thenReturn(false);
        authError(service.authenticate(plaintext, Protocol.OPENAI, "model"), GatewayErrorCode.PERMISSION_DENIED);
        when(row.get("tenant_enabled", Boolean.class)).thenReturn(true);
        authError(service.authenticate(plaintext, Protocol.ANTHROPIC, "model"), GatewayErrorCode.PERMISSION_DENIED);
        authError(service.authenticate(plaintext, Protocol.OPENAI, "other"), GatewayErrorCode.PERMISSION_DENIED);
        when(row.get("allowed_models", String[].class)).thenReturn(new String[0]);
        authError(service.authenticate(plaintext, Protocol.OPENAI, "model"), GatewayErrorCode.PERMISSION_DENIED);
    }

    @Test
    void missingAndUnavailableDatabaseFailsClosed() throws Exception {
        var service = service();
        when(statement.execute()).thenAnswer(ignored -> Flux.empty());
        authError(service.authenticate(plaintext, Protocol.OPENAI, "model"), GatewayErrorCode.AUTHENTICATION_FAILED);
        StepVerifier.create(service.issue(new IssueVirtualKeyCommand(tenant, actor, List.of(), List.of(), null)))
                .expectError(KeyManagementException.class).verify();
        when(statement.execute()).thenAnswer(ignored -> Flux.error(new IllegalStateException("test-sensitive-diagnostic")));
        authError(service.authenticate(plaintext, Protocol.OPENAI, "model"), GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
        StepVerifier.create(service.disable(tenant, key, UUID.randomUUID(), actor, 1)).expectErrorSatisfies(error -> {
            assertThat(error).isInstanceOf(KeyManagementException.class).hasNoCause();
            assertThat(error.getMessage()).doesNotContain("test-sensitive-diagnostic");
            assertThat(((KeyManagementException)error).code()).isEqualTo(KeyManagementException.Code.UNAVAILABLE);
        }).verify();
    }

    @Test
    void missingStatusAndMalformedStoredDigestCannotAuthorize() throws Exception {
        var service = service();
        when(row.get("key_hash", byte[].class)).thenReturn(new byte[31]);
        authError(service.authenticate(plaintext, Protocol.OPENAI, "model"), GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
        when(row.get("key_hash", byte[].class)).thenReturn(hash(plaintext, pepper));
        for (String field : List.of("key_enabled", "expired", "tenant_enabled")) {
            when(row.get(field, Boolean.class)).thenReturn(null);
            authError(service.authenticate(plaintext, Protocol.OPENAI, "model"), GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
            when(row.get(field, Boolean.class)).thenReturn(!field.equals("expired"));
        }
    }

    @Test
    void administrativeCommandsAreMappedAndDriverDiagnosticsAreNotAttached() throws Exception {
        var service = service();
        StepVerifier.create(service.disable(tenant,key,UUID.randomUUID(),actor,1)).verifyComplete();
        StepVerifier.create(service.setTenantEnabled(tenant,UUID.randomUUID(),actor,false)).verifyComplete();
        for (var code : List.of(KeyManagementException.Code.INVALID, KeyManagementException.Code.CONFLICT)) {
            when(statement.execute()).thenAnswer(ignored -> Flux.error(new IllegalStateException(
                    new R2dbcException("KEY_"+code.name(),"P0001",0) {})));
            StepVerifier.create(service.setTenantEnabled(tenant,UUID.randomUUID(),actor,true))
                    .expectErrorSatisfies(error -> assertThat(((KeyManagementException)error).code()).isEqualTo(code)).verify();
        }
        for (var failure : List.of(new R2dbcException("test-diagnostic","08006",0) {},
                new R2dbcException("KEY_UNKNOWN","P0001",0) {})) {
            when(statement.execute()).thenAnswer(ignored -> Flux.error(failure));
            StepVerifier.create(service.disable(tenant,key,UUID.randomUUID(),actor,1))
                    .expectErrorSatisfies(error -> assertThat(((KeyManagementException)error).code())
                            .isEqualTo(KeyManagementException.Code.UNAVAILABLE)).verify();
        }
    }

    @Test
    void databaseCallsHaveFiniteDeadlines() throws Exception {
        var service = service();
        when(statement.execute()).thenAnswer(ignored -> Flux.never());
        StepVerifier.withVirtualTime(() -> service.authenticate(plaintext,Protocol.OPENAI,"model"))
                .thenAwait(Duration.ofSeconds(6)).expectErrorSatisfies(error ->
                        assertThat(((GatewayException)error).code()).isEqualTo(GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
        StepVerifier.withVirtualTime(() -> service.setTenantEnabled(tenant,UUID.randomUUID(),actor,false))
                .thenAwait(Duration.ofSeconds(6)).expectError(KeyManagementException.class).verify();
    }

    @Test
    void issuancePermissionsAndPepperBoundsAreDefensive() throws Exception {
        service();
        for (int size : new int[]{0,31,1025}) {
            assertThatThrownBy(() -> new PostgresVirtualKeyService(factory,new byte[size])).isInstanceOf(IllegalArgumentException.class);
        }
        for (var models : List.of(List.of(""),List.of(" "),List.of("x".repeat(129)),List.of("a","a"),
                java.util.Collections.nCopies(129,"model"))) {
            assertThatThrownBy(() -> new IssueVirtualKeyCommand(tenant,actor,models,List.of(Protocol.OPENAI),null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new IssueVirtualKeyCommand(tenant,actor,List.of("model"),
                List.of(Protocol.OPENAI,Protocol.OPENAI),null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new IssueVirtualKeyCommand(tenant,actor,List.of("model"),List.of(Protocol.OPENAI,Protocol.ANTHROPIC),null))
                .isNotNull();
    }

    private static void authError(Mono<?> operation,GatewayErrorCode code) {
        StepVerifier.create(operation).expectErrorSatisfies(error -> {
            assertThat(error).isInstanceOf(GatewayException.class).hasNoCause();
            assertThat(((GatewayException)error).code()).isEqualTo(code);
        }).verify();
    }

    private static byte[] hash(String plaintext, byte[] pepper) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update(plaintext.getBytes(StandardCharsets.UTF_8));
        return digest.digest(pepper);
    }
}
