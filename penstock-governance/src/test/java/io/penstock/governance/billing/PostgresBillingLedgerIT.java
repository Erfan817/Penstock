package io.penstock.governance.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.penstock.common.chat.*;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.governance.identity.IssueVirtualKeyCommand;
import io.penstock.governance.identity.IssuedVirtualKey;
import io.penstock.governance.ratelimit.KeyRatePolicies;
import io.penstock.governance.ratelimit.RedisRateLimiter;
import org.junit.jupiter.api.AfterAll;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import reactor.adapter.JdkFlowAdapter;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Real transactions on a durable PostgreSQL primary. Enabled by -Pbilling-integration. */
@Testcontainers
class PostgresBillingLedgerIT {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("billing_test").withUsername("test_billing")
            .withPassword(UUID.randomUUID().toString())
            .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on");
    private static final String RUNTIME_PASSWORD = UUID.randomUUID().toString();
    private static final String OPERATOR_PASSWORD = UUID.randomUUID().toString();
    static PostgresBillingLedger ledger;
    private static final String REDIS_PASSWORD = UUID.randomUUID().toString();
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", REDIS_PASSWORD);
    private static RedisClient client;
    private static StatefulRedisConnection<String, String> redis;
    private static RedisRateLimiter limiter;

    @BeforeAll static void connectRedis() {
        client = RedisClient.create(RedisURI.Builder.redis(REDIS.getHost(), REDIS.getMappedPort(6379))
                .withPassword(REDIS_PASSWORD.toCharArray()).withTimeout(Duration.ofSeconds(2)).build());
        client.setOptions(ClientOptions.builder().autoReconnect(false).requestQueueSize(128)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS).build());
        redis = client.connect();
        limiter = new RedisRateLimiter(redis);
    }

    @AfterAll static void closeRedis() {
        if (redis != null) { redis.close(); }
        if (client != null) { client.shutdown(); }
    }

    private static KeyRatePolicies policies(IssuedVirtualKey issued, long rpm, long tpm) {
        return new KeyRatePolicies(List.of(new KeyRatePolicies.Policy(issued.tenantId(), issued.keyId(), rpm, tpm)));
    }

    private static long window(IssuedVirtualKey issued, String dimension) {
        var name = "pen:{" + issued.tenantId() + "}:rl:" + issued.keyId() + ":" + dimension;
        return redis.sync().hvals(name).stream().mapToLong(Long::parseLong).sum();
    }

    private static org.flywaydb.core.Flyway migrations(String target) {
        return migrations(POSTGRES.getDatabaseName(), target);
    }

    private static org.flywaydb.core.Flyway migrations(String database, String target) {
        var configuration = org.flywaydb.core.Flyway.configure()
                .dataSource("jdbc:postgresql://" + POSTGRES.getHost() + ":" + mappedPort() + "/" + database,
                        POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/billing").defaultSchema("public").cleanDisabled(true);
        if (target != null) { configuration.target(target); }
        return configuration.load();
    }

    @BeforeAll
    static void migrate() throws Exception {
        // Exercise a real V1 -> latest upgrade and retain checksummed schema history.
        assertThat(migrations("1").migrate().migrationsExecuted).isEqualTo(1);
        assertThat(migrations(null).migrate().migrationsExecuted).isEqualTo(6);
        migrations(null).validate();
        assertThat(migrations(null).migrate().migrationsExecuted).isZero();
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("CREATE ROLE test_runtime LOGIN PASSWORD '" + RUNTIME_PASSWORD + "' NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT");
            statement.execute("CREATE ROLE test_operator LOGIN PASSWORD '" + OPERATOR_PASSWORD + "' NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT");
            statement.execute("CREATE ROLE test_untrusted NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT");
            String grants = java.nio.file.Files.readString(java.nio.file.Path.of(System.getProperty("penstock.project-root"))
                    .resolve("deploy/billing-grants.sql"));
            grants = grants.lines().filter(line -> !line.startsWith("\\")).collect(java.util.stream.Collectors.joining("\n"))
                    .replace(":\"runtime_role\"", "\"test_runtime\"").replace(":\"operator_role\"", "\"test_operator\"");
            statement.execute(grants);
        }
        ledger = newLedger();
        StepVerifier.setDefaultTimeout(Duration.ofSeconds(20));
    }

    @Test
    void runtimeRoleUsesFunctionsButCannotChangeBalancesOrPerformManualOperations() throws Exception {
        UUID tenant = funded(100), request = UUID.randomUUID();
        var runtime = newLedger("test_runtime", RUNTIME_PASSWORD);
        assertThat(runtime.reserve(command(tenant, request, 10, 20, 600)).block().reservedMicros()).isEqualTo(30);
        runtime.dispatch(tenant, request).block();
        runtime.checkpoint(tenant, request, 1, 5, 3, true).block();
        assertThat(runtime.settle(tenant, request).block().costMicros()).isEqualTo(8);
        assertThat(runtime.account(tenant).block().balanceMicros()).isEqualTo(92);
        expect(runtime.credit(tenant, UUID.randomUUID(), 1), BillingException.Code.UNAVAILABLE);
        expect(runtime.openAccount(UUID.randomUUID()), BillingException.Code.UNAVAILABLE);
        expect(runtime.recoverExpired(10).then(), BillingException.Code.UNAVAILABLE);
        expect(runtime.resolve(new ResolutionCommand(tenant, request, UUID.randomUUID(), UUID.randomUUID(),
                ResolutionCommand.Action.WAIVE, ResolutionCommand.Reason.CUSTOMER_WAIVER, "c".repeat(64), 5, 3)),
                BillingException.Code.UNAVAILABLE);
        try (var connection = jdbcAs("test_runtime", RUNTIME_PASSWORD); var statement = connection.createStatement()) {
            for (var sql : List.of("UPDATE billing.account SET balance_micros=1000000",
                    "INSERT INTO billing.event(tenant_id,operation_id,kind) VALUES ('" + tenant + "','" + UUID.randomUUID() + "','CREDIT')",
                    "DELETE FROM billing.event", "ALTER TABLE billing.account DISABLE TRIGGER ALL",
                    "SELECT billing.lock_account('" + tenant + "')", "CREATE TABLE billing.evil(id int)")) {
                assertThatThrownBy(() -> statement.execute(sql)).isInstanceOf(java.sql.SQLException.class);
            }
            // A malicious search_path cannot redirect the definer's table access.
            statement.execute("CREATE TEMP TABLE account(tenant_id uuid, balance_micros bigint, held_micros bigint)");
            statement.execute("SET search_path=pg_temp,public");
            UUID isolated = UUID.randomUUID();
            try (var result = statement.executeQuery("SELECT * FROM billing.reserve('" + tenant + "','" + isolated
                    + "','" + "a".repeat(64) + "',1,1,1000000,1000000,600)")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getLong("reserved_micros")).isEqualTo(2);
            }
            try (var result = statement.executeQuery("SELECT count(*) FROM pg_temp.account")) {
                result.next(); assertThat(result.getInt(1)).isZero();
            }
        }
        invariant(tenant);
    }

    @Test
    void operatorAndPublicPermissionsAreSeparatedAndMigrationHistoryIsValidated() throws Exception {
        var operator = newLedger("test_operator", OPERATOR_PASSWORD);
        UUID tenant = UUID.randomUUID();
        operator.openAccount(tenant).block();
        operator.credit(tenant, UUID.randomUUID(), 100).block();
        expect(operator.reserve(command(tenant, UUID.randomUUID(), 1, 1, 600)), BillingException.Code.UNAVAILABLE);
        UUID request = UUID.randomUUID();
        ledger.reserve(command(tenant, request, 1, 1, 600)).block();
        ledger.dispatch(tenant, request).block();
        ledger.markUnknown(tenant, request).block();
        assertThat(operator.resolve(new ResolutionCommand(tenant, request, UUID.randomUUID(), UUID.randomUUID(),
                ResolutionCommand.Action.WAIVE, ResolutionCommand.Reason.CUSTOMER_WAIVER, "c".repeat(64), 0, 0))
                .block().state()).isEqualTo(BillingReservation.State.RELEASED);
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("SET ROLE test_untrusted");
            assertThatThrownBy(() -> statement.execute("SELECT billing.open_account('" + UUID.randomUUID() + "')"))
                    .isInstanceOf(java.sql.SQLException.class);
            statement.execute("RESET ROLE");
            try (var result = statement.executeQuery("SELECT count(*) FROM public.flyway_schema_history WHERE success")) {
                result.next(); assertThat(result.getInt(1)).isEqualTo(7);
            }
        }
        migrations(null).validate();
        invariant(tenant);
    }

    @Test
    void v6ToV7UpgradeInstallsSkipLockedRecoveryAndPreservesExistingAuthorization() throws Exception {
        String database = "billing_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
        try {
            assertThat(migrations(database, "6").migrate().migrationsExecuted).isEqualTo(6);
            String beforeDefinition;
            String beforeAcl;
            try (var connection = jdbc(database); var statement = connection.createStatement()) {
                try (var result = statement.executeQuery("SELECT pg_get_functiondef('billing.recover(integer)'::regprocedure),"
                        + " prosecdef, array_to_string(proconfig, ',') FROM pg_proc"
                        + " WHERE oid='billing.recover(integer)'::regprocedure")) {
                    assertThat(result.next()).isTrue();
                    beforeDefinition = result.getString(1);
                    assertThat(result.getBoolean(2)).isTrue();
                    assertThat(result.getString(3)).contains("search_path=pg_catalog, billing, pg_temp");
                }
                assertThat(beforeDefinition).doesNotContain("SKIP LOCKED");
                String grants = java.nio.file.Files.readString(java.nio.file.Path.of(System.getProperty("penstock.project-root"))
                        .resolve("deploy/billing-grants.sql"));
                statement.execute(grants.lines().filter(line -> !line.startsWith("\\"))
                        .collect(java.util.stream.Collectors.joining("\n"))
                        .replace(":\"runtime_role\"", "\"test_runtime\"").replace(":\"operator_role\"", "\"test_operator\""));
                try (var result = statement.executeQuery("SELECT has_function_privilege('test_operator','billing.recover(integer)','EXECUTE'),"
                        + " has_function_privilege('test_runtime','billing.recover(integer)','EXECUTE'),"
                        + " coalesce((SELECT proacl::text FROM pg_proc WHERE oid='billing.recover(integer)'::regprocedure),'')")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getBoolean(1)).isTrue();
                    assertThat(result.getBoolean(2)).isFalse();
                    beforeAcl = result.getString(3);
                }
            }
            assertThat(migrations(database, null).migrate().migrationsExecuted).isEqualTo(1);
            migrations(database, null).validate();
            try (var connection = jdbc(database); var statement = connection.createStatement()) {
                try (var result = statement.executeQuery("SELECT pg_get_functiondef('billing.recover(integer)'::regprocedure),"
                        + " prosecdef, array_to_string(proconfig, ',') FROM pg_proc"
                        + " WHERE oid='billing.recover(integer)'::regprocedure")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getString(1)).contains("FOR UPDATE OF a SKIP LOCKED");
                    assertThat(result.getBoolean(2)).isTrue();
                    assertThat(result.getString(3)).contains("search_path=pg_catalog, billing, pg_temp");
                }
                try (var result = statement.executeQuery("SELECT has_function_privilege('test_operator','billing.recover(integer)','EXECUTE'),"
                        + " has_function_privilege('test_runtime','billing.recover(integer)','EXECUTE'),"
                        + " coalesce((SELECT proacl::text FROM pg_proc WHERE oid='billing.recover(integer)'::regprocedure),''),"
                        + " (SELECT count(*) FROM public.flyway_schema_history WHERE success)")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getBoolean(1)).isTrue();
                    assertThat(result.getBoolean(2)).isFalse();
                    assertThat(result.getString(3)).isEqualTo(beforeAcl);
                    assertThat(result.getInt(4)).isEqualTo(7);
                }
            }
            assertThat(migrations(database, null).migrate().migrationsExecuted).isZero();
        } finally {
            try (var connection = jdbc(); var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
            }
        }
    }

    @Test
    void reconciliationReportsDriftAndAttentionWithoutChangingFinancialState() throws Exception {
        UUID tenant = funded(100), request = UUID.randomUUID();
        var operator = newLedger("test_operator", OPERATOR_PASSWORD);
        ledger.reserve(command(tenant, request, 10, 20, 600)).block();
        var healthy = operator.reconcileAccount(tenant).block();
        assertThat(healthy.consistent()).isTrue();
        assertThat(healthy.requiresAttention()).isFalse();
        ledger.dispatch(tenant, request).block();
        ledger.markUnknown(tenant, request).block();
        var unknown = operator.reconcileAccount(tenant).block();
        assertThat(unknown.consistent()).isTrue();
        assertThat(unknown.unknownRequests()).isEqualTo(1);
        assertThat(unknown.requiresAttention()).isTrue();
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("UPDATE billing.account SET balance_micros=101 WHERE tenant_id='" + tenant + "'");
        }
        var drift = operator.reconcileAccount(tenant).block();
        assertThat(drift.balanceMicros()).isEqualTo(101);
        assertThat(drift.eventBalance()).isEqualByComparingTo("100");
        assertThat(drift.consistent()).isFalse();
        assertThat(operator.account(tenant).block().balanceMicros()).isEqualTo(101);
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("UPDATE billing.account SET balance_micros=100 WHERE tenant_id='" + tenant + "'");
        }
        invariant(tenant);
        assertThat(operator.reconcileAccount(UUID.randomUUID()).block()).isNull();
        expect(newLedger("test_runtime", RUNTIME_PASSWORD).reconcileAccount(tenant), BillingException.Code.UNAVAILABLE);
        expect(operator.reconcilePage(null, 0).then(), BillingException.Code.INVALID);
        expect(operator.reconcilePage(null, 257).then(), BillingException.Code.INVALID);
    }

    @Test
    void reconciliationPaginationIncludesHealthyAccountsAndFlagsExpiredHolds() throws Exception {
        var operator = newLedger("test_operator", OPERATOR_PASSWORD);
        UUID first = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID second = UUID.fromString("00000000-0000-0000-0000-000000000002");
        operator.openAccount(first).block(); operator.openAccount(second).block();
        var page = operator.reconcilePage(null, 1).collectList().block();
        assertThat(page).hasSize(1);
        assertThat(page.getFirst().tenantId()).isEqualTo(first);
        assertThat(page.getFirst().requiresAttention()).isFalse();
        assertThat(operator.reconcilePage(first, 1).blockFirst().tenantId()).isEqualTo(second);
        ledger.credit(second, UUID.randomUUID(), 10).block();
        ledger.reserve(command(second, UUID.randomUUID(), 1, 1, 600)).block();
        expire(second);
        assertThat(operator.reconcileAccount(second).block().expiredRequests()).isEqualTo(1);
        assertThat(operator.reconcileAccount(second).block().consistent()).isTrue();
        assertThat(operator.reconcileAccount(second).block().requiresAttention()).isTrue();
        ledger.recoverExpired(256).collectList().block();
        invariant(second);
    }

    @Test
    void persistentKeysAuthenticateWithTenantModelAndProtocolAllowlist() throws Exception {
        UUID tenant = funded(100), actor = UUID.randomUUID();
        var pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var operator = keys("test_operator", OPERATOR_PASSWORD, pepper);
        var runtime = keys("test_runtime", RUNTIME_PASSWORD, pepper);
        var issued = operator.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                List.of("model-a"), List.of(io.penstock.common.chat.Protocol.OPENAI), null)).block();
        assertThat(issued.plainKey()).matches("sk-pen-[0-9a-f]{16}_[0-9a-f]{64}");
        assertThat(issued.toString()).doesNotContain(issued.plainKey(), issued.keyPrefix());
        var principal = runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model-a").block();
        assertThat(principal.tenantId()).isEqualTo(tenant);
        assertThat(principal.keyId()).isEqualTo(issued.keyId());
        assertThat(principal.allowedModels()).containsExactly("model-a");
        assertThat(principal.version()).isEqualTo(1);
        gatewayError(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.ANTHROPIC, "model-a"),
                io.penstock.common.error.GatewayErrorCode.PERMISSION_DENIED);
        gatewayError(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model-b"),
                io.penstock.common.error.GatewayErrorCode.PERMISSION_DENIED);
        String wrong = issued.plainKey().substring(0, issued.plainKey().length()-1)
                + (issued.plainKey().endsWith("a") ? "b" : "a");
        gatewayError(runtime.authenticate(wrong, io.penstock.common.chat.Protocol.OPENAI, "model-a"),
                io.penstock.common.error.GatewayErrorCode.AUTHENTICATION_FAILED);
        var otherPepper = pepper.clone(); otherPepper[0] ^= 1;
        gatewayError(keys("test_runtime", RUNTIME_PASSWORD, otherPepper).authenticate(issued.plainKey(),
                io.penstock.common.chat.Protocol.OPENAI, "model-a"), io.penstock.common.error.GatewayErrorCode.AUTHENTICATION_FAILED);
        gatewayError(runtime.authenticate("sk-pen-" + "0".repeat(16) + "_" + "0".repeat(64),
                io.penstock.common.chat.Protocol.OPENAI, null), io.penstock.common.error.GatewayErrorCode.AUTHENTICATION_FAILED);
        assertThat(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, null).block().allowedModels())
                .containsExactly("model-a");
        try (var connection = jdbc(); var statement = connection.prepareStatement(
                "SELECT key_hash FROM identity.virtual_key WHERE key_id=?")) {
            statement.setObject(1, issued.keyId());
            try (var result = statement.executeQuery()) {
                result.next();
                var digest = java.security.MessageDigest.getInstance("SHA-256");
                digest.update(issued.plainKey().getBytes(StandardCharsets.UTF_8));
                assertThat(result.getBytes(1)).isEqualTo(digest.digest(pepper));
            }
        }
    }

    @Test
    void disabledExpiredAndSuspendedKeysFailClosedAndAreAudited() throws Exception {
        UUID tenant = funded(100), actor = UUID.randomUUID();
        byte[] pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var operator = keys("test_operator", OPERATOR_PASSWORD, pepper);
        var runtime = keys("test_runtime", RUNTIME_PASSWORD, pepper);
        var command = new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                List.of("model"), List.of(io.penstock.common.chat.Protocol.OPENAI), null);
        var issued = operator.issue(command).block();
        UUID suspend = UUID.randomUUID();
        operator.setTenantEnabled(tenant, suspend, actor, false).block();
        operator.setTenantEnabled(tenant, suspend, actor, false).block();
        gatewayError(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model"),
                io.penstock.common.error.GatewayErrorCode.PERMISSION_DENIED);
        StepVerifier.create(operator.setTenantEnabled(tenant, suspend, actor, true))
                .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
        operator.setTenantEnabled(tenant, UUID.randomUUID(), actor, true).block();
        assertThat(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model").block()).isNotNull();
        UUID disable = UUID.randomUUID();
        operator.disable(tenant, issued.keyId(), disable, actor, 1).block();
        operator.disable(tenant, issued.keyId(), disable, actor, 1).block();
        StepVerifier.create(operator.disable(tenant, issued.keyId(), disable, actor, 2))
                .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
        gatewayError(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model"),
                io.penstock.common.error.GatewayErrorCode.KEY_DISABLED);
        var expiring = operator.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                List.of("model"), List.of(io.penstock.common.chat.Protocol.OPENAI), java.time.Instant.now().plusSeconds(600))).block();
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("UPDATE identity.virtual_key SET expires_at=clock_timestamp()-interval '1 second' WHERE key_id='" + expiring.keyId() + "'");
            assertThatThrownBy(() -> statement.execute("DELETE FROM identity.audit WHERE tenant_id='" + tenant + "'"))
                    .isInstanceOf(java.sql.SQLException.class);
        }
        gatewayError(runtime.authenticate(expiring.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model"),
                io.penstock.common.error.GatewayErrorCode.KEY_EXPIRED);
        StepVerifier.create(operator.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                List.of("model"), List.of(io.penstock.common.chat.Protocol.OPENAI), java.time.Instant.now().minusSeconds(1))))
                .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
    }

    @Test
    void emptyKeyPermissionsAndDatabaseRoleEscalationAreRejected() throws Exception {
        UUID tenant = funded(100), actor = UUID.randomUUID();
        var pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var operator = keys("test_operator", OPERATOR_PASSWORD, pepper);
        var runtime = keys("test_runtime", RUNTIME_PASSWORD, pepper);
        var issued = operator.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                List.of(), List.of(io.penstock.common.chat.Protocol.OPENAI), null)).block();
        gatewayError(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model"),
                io.penstock.common.error.GatewayErrorCode.PERMISSION_DENIED);
        var noProtocol = operator.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                List.of("model"), List.of(), null)).block();
        gatewayError(runtime.authenticate(noProtocol.plainKey(), io.penstock.common.chat.Protocol.OPENAI, null),
                io.penstock.common.error.GatewayErrorCode.PERMISSION_DENIED);
        StepVerifier.create(runtime.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                List.of("model"), List.of(io.penstock.common.chat.Protocol.OPENAI), null)))
                .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
        StepVerifier.create(runtime.disable(tenant, issued.keyId(), UUID.randomUUID(), actor, 1))
                .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
        StepVerifier.create(runtime.setTenantEnabled(tenant, UUID.randomUUID(), actor, false))
                .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
        gatewayError(operator.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, null),
                io.penstock.common.error.GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
        for (String user : List.of("test_runtime", "test_operator")) {
            try (var connection = jdbcAs(user, user.equals("test_runtime") ? RUNTIME_PASSWORD : OPERATOR_PASSWORD);
                    var statement = connection.createStatement()) {
                assertThatThrownBy(() -> statement.execute("SELECT key_hash FROM identity.virtual_key"))
                        .isInstanceOf(java.sql.SQLException.class);
                assertThatThrownBy(() -> statement.execute("UPDATE identity.virtual_key SET enabled=true"))
                        .isInstanceOf(java.sql.SQLException.class);
            }
        }
    }

    @Test
    void keyManagementRejectsCrossTenantChangesAndAuditFailuresRollBack() throws Exception {
        UUID tenant = funded(100), other = funded(100), actor = UUID.randomUUID();
        byte[] pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var operator = keys("test_operator", OPERATOR_PASSWORD, pepper);
        var runtime = keys("test_runtime", RUNTIME_PASSWORD, pepper);
        var issued = operator.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                List.of("model"), List.of(io.penstock.common.chat.Protocol.OPENAI), null)).block();
        StepVerifier.create(operator.disable(other, issued.keyId(), UUID.randomUUID(), actor, 1))
                .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
        assertThat(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model").block().tenantId())
                .isEqualTo(tenant);
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("CREATE FUNCTION identity.test_reject_audit() RETURNS trigger LANGUAGE plpgsql AS $$ "
                    + "BEGIN RAISE EXCEPTION 'test audit failure'; END $$");
            statement.execute("CREATE TRIGGER test_audit_failure BEFORE INSERT ON identity.audit FOR EACH ROW "
                    + "EXECUTE FUNCTION identity.test_reject_audit()");
            try {
                StepVerifier.create(operator.disable(tenant, issued.keyId(), UUID.randomUUID(), actor, 1))
                        .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
                assertThat(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model").block().version())
                        .isEqualTo(1);
                StepVerifier.create(operator.setTenantEnabled(tenant, UUID.randomUUID(), actor, false))
                        .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
                assertThat(runtime.authenticate(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, "model").block())
                        .isNotNull();
                StepVerifier.create(operator.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, actor,
                        List.of("model"), List.of(io.penstock.common.chat.Protocol.OPENAI), null)))
                        .expectError(io.penstock.governance.identity.KeyManagementException.class).verify();
                try (var count = statement.executeQuery("SELECT count(*) FROM identity.virtual_key WHERE tenant_id='" + tenant + "'")) {
                    count.next(); assertThat(count.getInt(1)).isEqualTo(1);
                }
            } finally {
                statement.execute("DROP TRIGGER test_audit_failure ON identity.audit");
                statement.execute("DROP FUNCTION identity.test_reject_audit()");
            }
        }
    }

    private static void gatewayError(Mono<?> operation, io.penstock.common.error.GatewayErrorCode code) {
        StepVerifier.create(operation).expectErrorSatisfies(error -> {
            assertThat(error).isInstanceOf(io.penstock.common.error.GatewayException.class).hasNoCause();
            assertThat(((io.penstock.common.error.GatewayException)error).code()).isEqualTo(code);
        }).verify();
    }

    private static io.penstock.governance.identity.PostgresVirtualKeyService keys(String user, String password, byte[] pepper) {
        var options = ConnectionFactoryOptions.builder().option(ConnectionFactoryOptions.DRIVER, "postgresql")
                .option(ConnectionFactoryOptions.HOST, POSTGRES.getHost()).option(ConnectionFactoryOptions.PORT, mappedPort())
                .option(ConnectionFactoryOptions.DATABASE, POSTGRES.getDatabaseName()).option(ConnectionFactoryOptions.USER, user)
                .option(ConnectionFactoryOptions.PASSWORD, password).build();
        return new io.penstock.governance.identity.PostgresVirtualKeyService(ConnectionFactories.get(options), pepper);
    }

    private static IssuedVirtualKey issue(byte[] pepper) {
        return keys("test_operator", OPERATOR_PASSWORD, pepper).issue(new IssueVirtualKeyCommand(funded(100),
                UUID.randomUUID(), List.of("model"), List.of(Protocol.OPENAI), null)).block();
    }

    private static byte[] testPepper() {
        byte[] pepper = new byte[32];
        new java.security.SecureRandom().nextBytes(pepper);
        return pepper;
    }

    private static BilledCompletionService pricedService(byte[] pepper, KeyRatePolicies snapshot,
            RedisRateLimiter rates, List<CompletionBillingRoute> routes) {
        return new BilledCompletionService(connections("test_runtime", RUNTIME_PASSWORD),
                keys("test_runtime", RUNTIME_PASSWORD, pepper), newLedger("test_runtime", RUNTIME_PASSWORD),
                snapshot, rates, routes, Duration.ofSeconds(30));
    }

    private static ChatRequest pricedChat() {
        return new ChatRequest("model", billingChat().messages(), false, true, 200, null, null, List.of());
    }

    @Test
    void missingPolicyRpmTpmAndRedisFailureNeverReserveOrSendAPost() throws Exception {
        var pepper = testPepper();
        var issued = issue(pepper);
        var tenant = issued.tenantId();
        try (var upstream = new LoopbackAttempts()) {
            var routes = List.of(new CompletionBillingRoute("model", "a", "v1", 1000, 500, 1500L, 2500L, upstream.channel("a")));
            RedisRateLimiter disconnected;
            try (var connection = client.connect()) { disconnected = new RedisRateLimiter(connection); }
            record Scenario(KeyRatePolicies policies, RedisRateLimiter rates, GatewayErrorCode code, long rpm) {}
            var wrongTenant = new KeyRatePolicies(List.of(new KeyRatePolicies.Policy(UUID.randomUUID(), issued.keyId(), 1, 1200)));
            for (var test : List.of(
                    new Scenario(wrongTenant, limiter, GatewayErrorCode.DEPENDENCY_UNAVAILABLE, 0),
                    new Scenario(policies(issued, 1, 1200), disconnected, GatewayErrorCode.DEPENDENCY_UNAVAILABLE, 0),
                    new Scenario(policies(issued, 1, 1199), limiter, GatewayErrorCode.TPM_LIMIT_EXCEEDED, 1),
                    new Scenario(policies(issued, 1, 1200), limiter, GatewayErrorCode.RPM_LIMIT_EXCEEDED, 1))) {
                var id = UUID.randomUUID();
                try (var service = pricedService(pepper, test.policies(), test.rates(), routes)) {
                    gatewayError(service.complete(issued.plainKey(), Protocol.OPENAI, id, pricedChat()), test.code());
                }
                assertThat(window(issued, "rpm")).isEqualTo(test.rpm());
                assertThat(window(issued, "tpm")).isZero();
                assertThat(ledger.request(tenant, id).block()).isNull();
                assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 0));
                assertThat(count(tenant, "kind='RESERVE'")).isZero();
                assertThat(upstream.a).hasValue(0);
                assertThat(upstream.b).hasValue(0);
            }
            // Fail the second Redis step after a successful RPM admission.
            var tpmKey = "pen:{" + tenant + "}:rl:" + issued.keyId() + ":tpm";
            redis.sync().setex(tpmKey, 120, "invalid-type");
            var id = UUID.randomUUID();
            try (var service = pricedService(pepper, policies(issued, 2, 1200), limiter, routes)) {
                gatewayError(service.complete(issued.plainKey(), Protocol.OPENAI, id, pricedChat()),
                        GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            assertThat(window(issued, "rpm")).isEqualTo(2);
            assertThat(redis.sync().get(tpmKey)).isEqualTo("invalid-type");
            assertThat(ledger.request(tenant, id).block()).isNull();
            assertThat(count(tenant, "kind='RESERVE'")).isZero();
            assertThat(upstream.a).hasValue(0);
            assertThat(upstream.b).hasValue(0);
        }
        invariant(tenant);
    }

    @Test
    void reservationAndFinalUsageKeepOriginalPricesWhileNewSnapshotCanExplicitlyBeFree() throws Exception {
        var pepper = testPepper();
        var issued = issue(pepper);
        var tenant = issued.tenantId();
        var id = UUID.randomUUID();
        var started = reactor.core.publisher.Sinks.<Boolean>one();
        var resume = reactor.core.publisher.Sinks.<Boolean>one();
        try (var upstream = new LoopbackAttempts()) {
            var transport = upstream.channel("b");
            ChatCompletionAttempt gated = incoming -> JdkFlowAdapter.publisherToFlowPublisher(
                    JdkFlowAdapter.flowPublisherToFlux(transport.complete(incoming)).single().flatMap(reply -> {
                        started.tryEmitValue(true);
                        return resume.asMono().thenReturn(reply);
                    }));
            var routes = new java.util.ArrayList<>(List.of(new CompletionBillingRoute("model", "b", "v1",
                    1000, 500, 1500L, 2500L, gated)));
            var snapshot = policies(issued, 2, 2400);
            try (var service = pricedService(pepper, snapshot, limiter, routes)) {
                var result = service.complete(issued.plainKey(), Protocol.OPENAI, id, pricedChat()).toFuture();
                try {
                    assertThat(started.asMono().block(Duration.ofSeconds(10))).isTrue();
                    assertThat(window(issued, "tpm")).isEqualTo(1200);
                    assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 3));
                    assertThat(ledger.request(tenant, id).block().state()).isEqualTo(BillingReservation.State.DISPATCHED);
                    try (var connection = jdbc(); var statement = connection.createStatement();
                            var row = statement.executeQuery("SELECT input_limit, output_limit, input_price, output_price, channel_id, pricing_version, key_id "
                                    + "FROM billing.request JOIN billing.invocation USING (tenant_id, request_id) "
                                    + "WHERE tenant_id='" + tenant + "' AND request_id='" + id + "'")) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getLong("input_limit")).isEqualTo(1000);
                        assertThat(row.getLong("output_limit")).isEqualTo(200);
                        assertThat(row.getLong("input_price")).isEqualTo(1500);
                        assertThat(row.getLong("output_price")).isEqualTo(2500);
                        assertThat(row.getString("channel_id")).isEqualTo("b");
                        assertThat(row.getString("pricing_version")).isEqualTo("v1");
                        assertThat(row.getObject("key_id")).isEqualTo(issued.keyId());
                    }
                    routes.set(0, new CompletionBillingRoute("model", "b", "v2", 1000, 500, 0L, 0L, transport));
                } finally { resume.tryEmitValue(true); }
                assertThat(result.get(10, java.util.concurrent.TimeUnit.SECONDS).usage()).isEqualTo(new Usage(400, 100));
                assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 98, 0));
                assertThat(count(tenant, "kind='SETTLE' AND balance_delta=-2 AND held_delta=-3")).isOne();
                assertThat(window(issued, "tpm")).isEqualTo(1200);
            }
            try (var free = pricedService(pepper, snapshot, limiter, routes)) {
                var freeId = UUID.randomUUID();
                free.complete(issued.plainKey(), Protocol.OPENAI, freeId, pricedChat()).block();
                assertThat(ledger.request(tenant, freeId).block().state()).isEqualTo(BillingReservation.State.SETTLED);
                assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 98, 0));
                assertThat(count(tenant, "kind='SETTLE' AND balance_delta=0 AND held_delta=0")).isOne();
                assertThat(window(issued, "tpm")).isEqualTo(2400);
                assertThat(upstream.b).hasValue(2);
            }
        }
        invariant(tenant);
    }

    @Test
    void dispatched429FreezesOnceAndReplayConsumesWindowButDoesNotResendOrBlockAnotherTenant() throws Exception {
        var pepper = testPepper();
        var first = issue(pepper);
        var second = issue(pepper);
        var id = UUID.randomUUID();
        var snapshot = new KeyRatePolicies(List.of(
                new KeyRatePolicies.Policy(first.tenantId(), first.keyId(), 2, 2400),
                new KeyRatePolicies.Policy(second.tenantId(), second.keyId(), 1, 1200)));
        try (var upstream = new LoopbackAttempts();
                var service = pricedService(pepper, snapshot, limiter, List.of(
                        new CompletionBillingRoute("model", "a", "v1", 1000, 500, 1500L, 2500L, upstream.channel("a")),
                        new CompletionBillingRoute("other", "b", "v1", 1000, 500, 1500L, 2500L, upstream.channel("b"))))) {
            var operation = service.complete(first.plainKey(), Protocol.OPENAI, id, pricedChat());
            gatewayError(operation, GatewayErrorCode.UPSTREAM_UNAVAILABLE);
            assertThat(upstream.a).hasValue(1);
            assertThat(upstream.b).hasValue(0);
            gatewayError(operation, GatewayErrorCode.BILLING_REQUEST_CONFLICT);
            assertThat(upstream.a).hasValue(1);
            assertThat(upstream.b).hasValue(0);
            assertThat(ledger.request(first.tenantId(), id).block().state()).isEqualTo(BillingReservation.State.UNKNOWN);
            assertThat(ledger.account(first.tenantId()).block()).isEqualTo(new BillingAccount(first.tenantId(), 100, 3));
            assertThat(count(first.tenantId(), "kind='DISPATCH'")).isOne();
            assertThat(count(first.tenantId(), "kind='UNKNOWN'")).isOne();
            assertThat(window(first, "rpm")).isEqualTo(2);
            assertThat(window(first, "tpm")).isEqualTo(2400);
            assertThat(window(second, "rpm")).isZero();
            gatewayError(service.complete(second.plainKey(), Protocol.OPENAI, id, pricedChat()), GatewayErrorCode.UPSTREAM_UNAVAILABLE);
            assertThat(upstream.a).hasValue(2);
            assertThat(upstream.b).hasValue(0);
            assertThat(window(second, "rpm")).isOne();
            assertThat(window(second, "tpm")).isEqualTo(1200);
            assertThat(ledger.request(second.tenantId(), id).block().state()).isEqualTo(BillingReservation.State.UNKNOWN);
        }
        invariant(first.tenantId());
        invariant(second.tenantId());
    }

    @Test
    void billedCompletionPersistsDispatchEvidenceAndSettlementBeforeReturning() throws Exception {
        UUID tenant = funded(100), requestId = UUID.randomUUID();
        byte[] pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var issued = keys("test_operator",OPERATOR_PASSWORD,pepper).issue(
                new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant,UUID.randomUUID(),List.of("model"),
                        List.of(io.penstock.common.chat.Protocol.OPENAI),null)).block();
        var runtimeLedger = newLedger("test_runtime",RUNTIME_PASSWORD);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        io.penstock.common.chat.ChatCompletionAttempt attempt = incoming -> reactor.adapter.JdkFlowAdapter.publisherToFlowPublisher(
                runtimeLedger.request(tenant,requestId).map(snapshot -> {
                    assertThat(snapshot.state()).isEqualTo(BillingReservation.State.DISPATCHED);
                    calls.incrementAndGet();
                    return new io.penstock.common.chat.ChatResponse("response","test reply",io.penstock.common.chat.FinishReason.STOP,
                            new io.penstock.common.chat.Usage(5,3));
                }));
        try (var service = completionService(issued, pepper,runtimeLedger,attempt)) {
            var response = service.complete(issued.plainKey(),io.penstock.common.chat.Protocol.OPENAI,requestId,billingChat()).block();
            assertThat(response.text()).isEqualTo("test reply");
            assertThat(runtimeLedger.request(tenant,requestId).block().state()).isEqualTo(BillingReservation.State.SETTLED);
            assertThat(runtimeLedger.account(tenant).block()).isEqualTo(new BillingAccount(tenant,92,0));
            gatewayError(service.complete(issued.plainKey(),io.penstock.common.chat.Protocol.OPENAI,requestId,billingChat()),
                    io.penstock.common.error.GatewayErrorCode.BILLING_REQUEST_CONFLICT);
            assertThat(calls).hasValue(1);
        }
        invariant(tenant);
    }

    @Test
    void billedCompletionRejectsCallerTransactionWithoutDispatchingUpstream() throws Exception {
        UUID tenant = funded(100), requestId = UUID.randomUUID();
        byte[] pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var issued = keys("test_operator", OPERATOR_PASSWORD, pepper).issue(
                new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, UUID.randomUUID(), List.of("model"),
                        List.of(io.penstock.common.chat.Protocol.OPENAI), null)).block();
        var runtimeLedger = newLedger("test_runtime", RUNTIME_PASSWORD);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        io.penstock.common.chat.ChatCompletionAttempt attempt = incoming -> {
            calls.incrementAndGet();
            return reactor.adapter.JdkFlowAdapter.publisherToFlowPublisher(Mono.just(
                    new io.penstock.common.chat.ChatResponse("id", "text", io.penstock.common.chat.FinishReason.STOP,
                            new io.penstock.common.chat.Usage(1, 1))));
        };
        var connections = connections("test_runtime", RUNTIME_PASSWORD);
        try (var service = completionService(issued, org.springframework.r2dbc.core.DatabaseClient.create(connections), pepper, runtimeLedger, attempt)) {
            var transactionManager = new org.springframework.r2dbc.connection.R2dbcTransactionManager(connections);
            var transactional = org.springframework.transaction.reactive.TransactionalOperator.create(transactionManager);
            gatewayError(transactional.execute(status -> service.complete(issued.plainKey(),
                            io.penstock.common.chat.Protocol.OPENAI, requestId, billingChat())).single(),
                    io.penstock.common.error.GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
            assertThat(calls).hasValue(0);
            assertThat(runtimeLedger.request(tenant, requestId).block()).isNull();
            assertThat(runtimeLedger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 0));
        }
        invariant(tenant);
    }

    @Test
    void billedCompletionMissingUsageAndErrorsRetainUnknownHolds() throws Exception {
        for (boolean missingUsage : List.of(true,false)) {
            UUID tenant=funded(100), requestId=UUID.randomUUID();
            byte[] pepper=new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
            var issued=keys("test_operator",OPERATOR_PASSWORD,pepper).issue(
                    new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant,UUID.randomUUID(),List.of("model"),
                            List.of(io.penstock.common.chat.Protocol.OPENAI),null)).block();
            var runtimeLedger=newLedger("test_runtime",RUNTIME_PASSWORD);
            io.penstock.common.chat.ChatCompletionAttempt attempt=incoming -> reactor.adapter.JdkFlowAdapter.publisherToFlowPublisher(
                    missingUsage ? Mono.just(new io.penstock.common.chat.ChatResponse("id","text",io.penstock.common.chat.FinishReason.STOP,null))
                            : Mono.error(new io.penstock.common.error.GatewayException(io.penstock.common.error.GatewayErrorCode.UPSTREAM_ERROR)));
            try(var service=completionService(issued, pepper,runtimeLedger,attempt)) {
                gatewayError(service.complete(issued.plainKey(),io.penstock.common.chat.Protocol.OPENAI,requestId,billingChat()),
                        missingUsage ? io.penstock.common.error.GatewayErrorCode.DEPENDENCY_UNAVAILABLE
                                : io.penstock.common.error.GatewayErrorCode.UPSTREAM_ERROR);
                assertThat(runtimeLedger.request(tenant,requestId).block().state()).isEqualTo(BillingReservation.State.UNKNOWN);
                assertThat(runtimeLedger.account(tenant).block()).isEqualTo(new BillingAccount(tenant,100,30));
            }
            invariant(tenant);
        }
    }

    @Test
    void concurrentBilledReplayCannotAbortTheActiveOwnerAndCancellationFreezesItsHold() throws Exception {
        UUID tenant=funded(100), requestId=UUID.randomUUID();
        byte[] pepper=new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var issued=keys("test_operator",OPERATOR_PASSWORD,pepper).issue(
                new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant,UUID.randomUUID(),List.of("model"),
                        List.of(io.penstock.common.chat.Protocol.OPENAI),null)).block();
        var runtimeLedger=newLedger("test_runtime",RUNTIME_PASSWORD);
        var started=new java.util.concurrent.CountDownLatch(1);
        var cancelled=new java.util.concurrent.CountDownLatch(1);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        io.penstock.common.chat.ChatCompletionAttempt attempt=incoming -> reactor.adapter.JdkFlowAdapter.publisherToFlowPublisher(
                Mono.<io.penstock.common.chat.ChatResponse>never().doOnSubscribe(ignored -> { calls.incrementAndGet(); started.countDown(); })
                        .doOnCancel(cancelled::countDown));
        try(var service=completionService(issued, pepper,runtimeLedger,attempt)) {
            var subscription=service.complete(issued.plainKey(),io.penstock.common.chat.Protocol.OPENAI,requestId,billingChat())
                    .subscribe(ignored -> {}, ignored -> {});
            try {
                assertThat(started.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                gatewayError(service.complete(issued.plainKey(),io.penstock.common.chat.Protocol.OPENAI,requestId,billingChat()),
                        io.penstock.common.error.GatewayErrorCode.BILLING_REQUEST_CONFLICT);
                assertThat(runtimeLedger.request(tenant,requestId).block().state()).isEqualTo(BillingReservation.State.DISPATCHED);
                assertThat(calls).hasValue(1);
            } finally { subscription.dispose(); }
            assertThat(cancelled.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            // Provider cancellation precedes usingWhen's asynchronous database cleanup.
            // Await the committed state instead of asking ducttape to retry an AssertionError.
            var recovered = Mono.defer(() -> runtimeLedger.request(tenant,requestId))
                    .repeatWhen(completed -> completed.delayElements(Duration.ofMillis(25)))
                    .filter(snapshot -> snapshot.state() == BillingReservation.State.UNKNOWN)
                    .next().block(Duration.ofSeconds(10));
            assertThat(recovered).isNotNull();
            assertThat(recovered.state()).isEqualTo(BillingReservation.State.UNKNOWN);
            assertThat(runtimeLedger.account(tenant).block().heldMicros()).isEqualTo(30);
            assertThat(window(issued, "rpm")).isEqualTo(2);
            assertThat(window(issued, "tpm")).isEqualTo(60);
        }
        invariant(tenant);
    }

    @Test
    void dispatchRechecksRevokedKeyAndOwnedAbortCannotTouchAnotherRequest() throws Exception {
        UUID tenant=funded(100), requestId=UUID.randomUUID(), owner=UUID.randomUUID(), actor=UUID.randomUUID();
        byte[] pepper=new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var operator=keys("test_operator",OPERATOR_PASSWORD,pepper);
        var issued=operator.issue(new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant,actor,List.of("model"),
                List.of(io.penstock.common.chat.Protocol.OPENAI),null)).block();
        try(var connection=jdbcAs("test_runtime",RUNTIME_PASSWORD); var statement=connection.createStatement()) {
            statement.execute("SELECT billing.prepare_invocation('"+tenant+"','"+requestId+"','"+owner+"','"+issued.keyId()
                    +"',1,'model','OPENAI','channel','v1','"+"a".repeat(64)+"',10,20,1000000,1000000,600)");
            operator.disable(tenant,issued.keyId(),UUID.randomUUID(),actor,1).block();
            assertThatThrownBy(() -> statement.execute("SELECT billing.dispatch_invocation('"+tenant+"','"+requestId+"','"+owner+"')"))
                    .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("GATEWAY_KEY_DISABLED");
            statement.execute("SELECT billing.abort_invocation('"+tenant+"','"+requestId+"','"+UUID.randomUUID()+"')");
            assertThat(ledger.request(tenant,requestId).block().state()).isEqualTo(BillingReservation.State.RESERVED);
            statement.execute("SELECT billing.abort_invocation('"+tenant+"','"+requestId+"','"+owner+"')");
        }
        assertThat(ledger.request(tenant,requestId).block().state()).isEqualTo(BillingReservation.State.RELEASED);
        invariant(tenant);
    }

    @Test
    void billedQuotaFailureDoesNotInvokeProvider() throws Exception {
        UUID tenant=funded(1), requestId=UUID.randomUUID();
        byte[] pepper=new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var issued=keys("test_operator",OPERATOR_PASSWORD,pepper).issue(
                new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant,UUID.randomUUID(),List.of("model"),
                        List.of(io.penstock.common.chat.Protocol.OPENAI),null)).block();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        io.penstock.common.chat.ChatCompletionAttempt attempt=incoming -> { calls.incrementAndGet(); throw new AssertionError("Unexpected call"); };
        try(var service=completionService(issued, pepper,newLedger("test_runtime",RUNTIME_PASSWORD),attempt)) {
            gatewayError(service.complete(issued.plainKey(),io.penstock.common.chat.Protocol.OPENAI,requestId,billingChat()),
                    io.penstock.common.error.GatewayErrorCode.QUOTA_EXHAUSTED);
            assertThat(calls).hasValue(0);
            assertThat(ledger.request(tenant,requestId).block()).isNull();
            assertThat(window(issued, "rpm")).isOne();
            assertThat(window(issued, "tpm")).isEqualTo(30);
        }
        invariant(tenant);
    }

    @Test
    void committedPrepareWithoutAcknowledgementReleasesOnlyItsOwnerAndNeverCallsProvider() throws Exception {
        UUID tenant = funded(100), requestId = UUID.randomUUID();
        byte[] pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var issued = keys("test_operator", OPERATOR_PASSWORD, pepper).issue(
                new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, UUID.randomUUID(), List.of("model"),
                        List.of(io.penstock.common.chat.Protocol.OPENAI), null)).block();
        var runtimeLedger = newLedger("test_runtime", RUNTIME_PASSWORD);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var faults = new java.util.concurrent.atomic.AtomicInteger();
        var database = completionDatabaseWithFaults("prepare_invocation", false, faults);
        io.penstock.common.chat.ChatCompletionAttempt attempt = incoming -> {
            calls.incrementAndGet();
            return reactor.adapter.JdkFlowAdapter.publisherToFlowPublisher(Mono.empty());
        };
        try (var service = completionService(issued, database, pepper, runtimeLedger, attempt)) {
            gatewayError(service.complete(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, requestId, billingChat()),
                    io.penstock.common.error.GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
            assertThat(faults).hasValue(1);
            assertThat(runtimeLedger.request(tenant, requestId).block().state()).isEqualTo(BillingReservation.State.RELEASED);
            assertThat(runtimeLedger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 0));
            gatewayError(service.complete(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, requestId, billingChat()),
                    io.penstock.common.error.GatewayErrorCode.BILLING_REQUEST_CONFLICT);
            assertThat(calls).hasValue(0);
            assertThat(count(tenant, "kind='RELEASE'")).isEqualTo(1);
        }
        invariant(tenant);
    }

    @Test
    void committedDispatchWithoutAcknowledgementAndFailedCleanupRecoversAsUnknown() throws Exception {
        UUID tenant = funded(100), requestId = UUID.randomUUID();
        byte[] pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
        var issued = keys("test_operator", OPERATOR_PASSWORD, pepper).issue(
                new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, UUID.randomUUID(), List.of("model"),
                        List.of(io.penstock.common.chat.Protocol.OPENAI), null)).block();
        var runtimeLedger = newLedger("test_runtime", RUNTIME_PASSWORD);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var faults = new java.util.concurrent.atomic.AtomicInteger();
        var database = completionDatabaseWithFaults("dispatch_invocation", true, faults);
        io.penstock.common.chat.ChatCompletionAttempt attempt = incoming -> {
            calls.incrementAndGet();
            return reactor.adapter.JdkFlowAdapter.publisherToFlowPublisher(Mono.empty());
        };
        try (var service = completionService(issued, database, pepper, runtimeLedger, attempt)) {
            gatewayError(service.complete(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, requestId, billingChat()),
                    io.penstock.common.error.GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
            assertThat(faults).hasValue(2);
            assertThat(runtimeLedger.request(tenant, requestId).block().state()).isEqualTo(BillingReservation.State.DISPATCHED);
            assertThat(runtimeLedger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 30));
            expire(tenant);
            newLedger("test_operator", OPERATOR_PASSWORD).recoverExpired(256).collectList().block();
            assertThat(runtimeLedger.request(tenant, requestId).block().state()).isEqualTo(BillingReservation.State.UNKNOWN);
            gatewayError(service.complete(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, requestId, billingChat()),
                    io.penstock.common.error.GatewayErrorCode.BILLING_REQUEST_CONFLICT);
            assertThat(calls).hasValue(0);
            assertThat(count(tenant, "kind='DISPATCH'")).isEqualTo(1);
            assertThat(count(tenant, "kind='UNKNOWN'")).isEqualTo(1);
            assertThat(runtimeLedger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 30));
        }
        invariant(tenant);
    }

    @Test
    void committedEvidenceOrSettlementWithoutAcknowledgementRecoversWithoutDoubleCharging() throws Exception {
        for (boolean loseSettlement : List.of(false, true)) {
            UUID tenant = funded(100), requestId = UUID.randomUUID();
            byte[] pepper = new byte[32]; new java.security.SecureRandom().nextBytes(pepper);
            var issued = keys("test_operator", OPERATOR_PASSWORD, pepper).issue(
                    new io.penstock.governance.identity.IssueVirtualKeyCommand(tenant, UUID.randomUUID(), List.of("model"),
                            List.of(io.penstock.common.chat.Protocol.OPENAI), null)).block();
            var runtimeLedger = newLedger("test_runtime", RUNTIME_PASSWORD);
            var faultyLedger = org.mockito.Mockito.spy(runtimeLedger);
            // Inject failure only after the real transaction has completed successfully.
            if (loseSettlement) {
                org.mockito.Mockito.doReturn(runtimeLedger.settle(tenant, requestId)
                        .then(Mono.error(new BillingException(BillingException.Code.UNAVAILABLE))))
                        .when(faultyLedger).settle(tenant, requestId);
            } else {
                org.mockito.Mockito.doReturn(runtimeLedger.checkpoint(tenant, requestId, 1, 5, 3, true)
                        .then(Mono.error(new BillingException(BillingException.Code.UNAVAILABLE))))
                        .when(faultyLedger).checkpoint(tenant, requestId, 1, 5, 3, true);
            }
            var faults = new java.util.concurrent.atomic.AtomicInteger();
            var database = completionDatabaseWithFaults("", true, faults);
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            io.penstock.common.chat.ChatCompletionAttempt attempt = incoming -> {
                calls.incrementAndGet();
                return reactor.adapter.JdkFlowAdapter.publisherToFlowPublisher(Mono.just(
                        new io.penstock.common.chat.ChatResponse("id", "test reply", io.penstock.common.chat.FinishReason.STOP,
                                new io.penstock.common.chat.Usage(5, 3))));
            };
            try (var service = completionService(issued, database, pepper, faultyLedger, attempt)) {
                gatewayError(service.complete(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, requestId, billingChat()),
                        io.penstock.common.error.GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
                assertThat(faults).hasValue(1);
                assertThat(runtimeLedger.request(tenant, requestId).block().state()).isEqualTo(loseSettlement
                        ? BillingReservation.State.SETTLED : BillingReservation.State.EVIDENCED);
                expire(tenant);
                var operator = newLedger("test_operator", OPERATOR_PASSWORD);
                // Recovery, owned abort and a repeated settlement race on the same final evidence.
                // The operator can inspect invocation ownership. Runtime intentionally cannot.
                UUID owner;
                try (var connection = jdbcAs("test_operator", OPERATOR_PASSWORD); var statement = connection.createStatement();
                        var result = statement.executeQuery("SELECT owner_id FROM billing.invocation WHERE tenant_id='" + tenant + "' AND request_id='" + requestId + "'")) {
                    assertThat(result.next()).isTrue(); owner = result.getObject(1, UUID.class);
                }
                var abort = org.springframework.r2dbc.core.DatabaseClient.create(connections("test_runtime", RUNTIME_PASSWORD))
                        .sql("SELECT billing.abort_invocation(:tenant,:request,:owner)")
                        .bind("tenant", tenant).bind("request", requestId).bind("owner", owner).fetch().one().then();
                Mono.when(operator.recoverExpired(256).then(), abort, runtimeLedger.settle(tenant, requestId).then()).block();
                operator.recoverExpired(256).then().block();
                assertThat(runtimeLedger.request(tenant, requestId).block().state()).isEqualTo(BillingReservation.State.SETTLED);
                assertThat(runtimeLedger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 92, 0));
                assertThat(count(tenant, "kind='SETTLE'")).isEqualTo(1);
                assertThat(count(tenant, "kind='CHECKPOINT'")).isEqualTo(1);
                gatewayError(service.complete(issued.plainKey(), io.penstock.common.chat.Protocol.OPENAI, requestId, billingChat()),
                        io.penstock.common.error.GatewayErrorCode.BILLING_REQUEST_CONFLICT);
                assertThat(calls).hasValue(1);
            }
            invariant(tenant);
        }
    }

    /** Simulate lost acknowledgements above real PG transactions, not a network fault proxy. */
    private static org.springframework.r2dbc.core.DatabaseClient completionDatabaseWithFaults(String lostFunction,
            boolean failAbort, java.util.concurrent.atomic.AtomicInteger faults) {
        var real = org.springframework.r2dbc.core.DatabaseClient.create(connections("test_runtime", RUNTIME_PASSWORD));
        var database = org.mockito.Mockito.mock(org.springframework.r2dbc.core.DatabaseClient.class);
        org.mockito.Mockito.when(database.sql(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            var delegate = new java.util.concurrent.atomic.AtomicReference<>(real.sql(sql));
            return org.mockito.Mockito.mock(org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec.class, invocation -> {
                var method = invocation.getMethod();
                if (method.getName().equals("fetch")) {
                    var rows = delegate.get().fetch();
                    var result = org.mockito.Mockito.mock(org.springframework.r2dbc.core.FetchSpec.class);
                    Mono<java.util.Map<String, Object>> outcome;
                    if (failAbort && sql.contains("billing.abort_invocation(")) {
                        outcome = Mono.defer(() -> {
                            faults.incrementAndGet();
                            return Mono.error(new IllegalStateException("test cleanup unavailable"));
                        });
                    } else if (!lostFunction.isEmpty() && sql.contains("billing." + lostFunction + "(")) {
                        outcome = rows.one().then(Mono.defer(() -> {
                            faults.incrementAndGet();
                            return Mono.error(new IllegalStateException("test acknowledgement lost"));
                        }));
                    } else { outcome = rows.one(); }
                    org.mockito.Mockito.when(result.one()).thenReturn(outcome);
                    return result;
                }
                var result = method.invoke(delegate.get(), invocation.getArguments());
                if (result instanceof org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec updated) {
                    delegate.set(updated); return invocation.getMock();
                }
                return result;
            });
        });
        return database;
    }

    private static BilledCompletionService completionService(IssuedVirtualKey issued,
            org.springframework.r2dbc.core.DatabaseClient database, byte[] pepper, PostgresBillingLedger runtimeLedger,
            ChatCompletionAttempt attempt) {
        var route = new CompletionBillingRoute("model", "channel", "v1", 10, 20, 1_000_000L, 1_000_000L, attempt);
        return new BilledCompletionService(database, keys("test_runtime", RUNTIME_PASSWORD, pepper), runtimeLedger,
                policies(issued, 10, 300), limiter, List.of(route), Duration.ofSeconds(30));
    }

    private static io.penstock.common.chat.ChatRequest billingChat() {
        return new io.penstock.common.chat.ChatRequest("model",List.of(new io.penstock.common.chat.ChatMessage(
                io.penstock.common.chat.ChatMessage.Role.USER,"test prompt")),false,true,20,null,null,List.of());
    }

    private static BilledCompletionService completionService(IssuedVirtualKey issued, byte[] pepper,
            PostgresBillingLedger runtimeLedger, ChatCompletionAttempt attempt) {
        var database = org.springframework.r2dbc.core.DatabaseClient.create(connections("test_runtime", RUNTIME_PASSWORD));
        return completionService(issued, database, pepper, runtimeLedger, attempt);
    }

    @Test
    void accountCreditAndReserveAreDurableAndIdempotent() throws Exception {
        UUID tenant = funded(100);
        UUID credit = UUID.randomUUID();
        assertThat(ledger.credit(tenant, credit, 20).block().balanceMicros()).isEqualTo(120);
        assertThat(ledger.credit(tenant, credit, 20).block().balanceMicros()).isEqualTo(120);
        expect(ledger.credit(tenant, credit, 21), BillingException.Code.CONFLICT);
        var command = command(tenant, UUID.randomUUID(), 10, 20, 600);
        assertThat(ledger.reserve(command).block().reservedMicros()).isEqualTo(30);
        assertThat(newLedger().reserve(command).block().reservedMicros()).isEqualTo(30);
        assertThat(newLedger().account(tenant).block().availableMicros()).isEqualTo(90);
        expect(ledger.reserve(new ReserveCommand(tenant, command.requestId(), "b".repeat(64), 10, 20,
                1_000_000, 1_000_000, 600)), BillingException.Code.CONFLICT);
        invariant(tenant);
    }

    @Test
    void concurrentReservationsCannotOverspendAndSettlementIsIdempotent() throws Exception {
        UUID tenant = funded(100);
        var results = Flux.range(0, 30).flatMap(index -> ledger.reserve(command(tenant, UUID.randomUUID(), 0, 10, 600))
                .map(value -> true).onErrorResume(error -> {
                    assertCode(error, BillingException.Code.QUOTA);
                    return Mono.just(false);
                }), 12).collectList().block();
        assertThat(results.stream().filter(Boolean::booleanValue).count()).isEqualTo(10);
        assertThat(ledger.account(tenant).block().availableMicros()).isZero();
        invariant(tenant);
    }

    @Test
    void finalEvidenceAndSettlementAreAtomicAndReplaysCannotDoubleCharge() throws Exception {
        UUID tenant = funded(100);
        var command = command(tenant, UUID.randomUUID(), 10, 20, 600);
        ledger.reserve(command).block();
        ledger.dispatch(tenant, command.requestId()).block();
        expect(ledger.dispatch(tenant, command.requestId()), BillingException.Code.CONFLICT);
        ledger.checkpoint(tenant, command.requestId(), 1, 5, 2, false).block();
        ledger.checkpoint(tenant, command.requestId(), 1, 5, 2, false).block();
        expect(ledger.checkpoint(tenant, command.requestId(), 1, 5, 3, false), BillingException.Code.CONFLICT);
        expect(ledger.checkpoint(tenant, command.requestId(), 3, 5, 3, false), BillingException.Code.CONFLICT);
        expect(ledger.checkpoint(tenant, command.requestId(), 2, 4, 3, false), BillingException.Code.CONFLICT);
        expect(ledger.checkpoint(tenant, command.requestId(), 2, 5, 21, true), BillingException.Code.CONFLICT);
        ledger.checkpoint(tenant, command.requestId(), 2, 5, 3, true).block();
        var settlements = Flux.range(0, 20).flatMap(index -> newLedger().settle(tenant, command.requestId()), 8)
                .collectList().block();
        assertThat(settlements).allSatisfy(result -> assertThat(result.costMicros()).isEqualTo(8));
        assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 92, 0));
        assertThat(count(tenant, "kind='SETTLE'")).isEqualTo(1);
        invariant(tenant);
    }

    @Test
    void releaseOnlyAppliesBeforeDispatchAndDoesNotDeleteRecoveryEvidence() throws Exception {
        UUID tenant = funded(100);
        UUID request = UUID.randomUUID();
        ledger.reserve(command(tenant, request, 10, 20, 600)).block();
        assertThat(ledger.release(tenant, request).block().state()).isEqualTo(BillingReservation.State.RELEASED);
        assertThat(ledger.release(tenant, request).block().state()).isEqualTo(BillingReservation.State.RELEASED);
        expect(ledger.dispatch(tenant, request), BillingException.Code.CONFLICT);
        UUID dispatched = UUID.randomUUID();
        ledger.reserve(command(tenant, dispatched, 10, 20, 600)).block();
        ledger.dispatch(tenant, dispatched).block();
        expect(ledger.release(tenant, dispatched), BillingException.Code.CONFLICT);
        expect(ledger.settle(tenant, dispatched), BillingException.Code.CONFLICT);
        assertThat(ledger.request(tenant, request).block().costMicros()).isZero();
        invariant(tenant);
    }

    @Test
    void unknownRequestsKeepHoldsAndBlockNewCallsWithoutAffectingOtherTenants() throws Exception {
        UUID tenant = funded(100);
        UUID request = UUID.randomUUID();
        ledger.reserve(command(tenant, request, 10, 20, 600)).block();
        ledger.dispatch(tenant, request).block();
        ledger.markUnknown(tenant, request).block();
        ledger.markUnknown(tenant, request).block();
        assertThat(ledger.request(tenant, request).block().state()).isEqualTo(BillingReservation.State.UNKNOWN);
        assertThat(ledger.account(tenant).block().heldMicros()).isEqualTo(30);
        expect(ledger.reserve(command(tenant, UUID.randomUUID(), 0, 1, 600)), BillingException.Code.UNCERTAIN);
        expect(ledger.checkpoint(tenant, request, 1, 0, 0, true), BillingException.Code.CONFLICT);
        UUID other = funded(100);
        assertThat(ledger.reserve(command(other, request, 0, 1, 600)).block().state()).isEqualTo(BillingReservation.State.RESERVED);
        assertThat(ledger.request(other, UUID.randomUUID()).block()).isNull();
        invariant(tenant);
        invariant(other);
    }

    @Test
    void unknownOrExpiredPeerBlocksPreviouslyReservedDispatch() throws Exception {
        UUID tenant = funded(100);
        UUID uncertain = UUID.randomUUID(), pending = UUID.randomUUID();
        ledger.reserve(command(tenant, uncertain, 2, 3, 600)).block();
        ledger.reserve(command(tenant, pending, 2, 3, 600)).block();
        ledger.dispatch(tenant, uncertain).block();
        ledger.markUnknown(tenant, uncertain).block();
        expect(ledger.dispatch(tenant, pending), BillingException.Code.UNCERTAIN);
        assertThat(ledger.request(tenant, pending).block().state()).isEqualTo(BillingReservation.State.RESERVED);
        ledger.release(tenant, pending).block();
        invariant(tenant);

        UUID other = funded(100), expired = UUID.randomUUID(), ready = UUID.randomUUID();
        ledger.reserve(command(other, expired, 2, 3, 600)).block();
        ledger.reserve(command(other, ready, 2, 3, 600)).block();
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("UPDATE billing.request SET expires_at=clock_timestamp()-interval '1 second' WHERE tenant_id='"
                    + other + "' AND request_id='" + expired + "'");
        }
        expect(ledger.dispatch(other, ready), BillingException.Code.UNCERTAIN);
        ledger.release(other, expired).block();
        assertThat(ledger.dispatch(other, ready).block().state()).isEqualTo(BillingReservation.State.DISPATCHED);
        invariant(other);
    }

    @Test
    void providerConfirmedResolutionIsAuditedIdempotentAndUnfreezesOnlyResolvedTenant() throws Exception {
        UUID tenant = funded(100), request = UUID.randomUUID(), operation = UUID.randomUUID(), actor = UUID.randomUUID();
        ledger.reserve(command(tenant, request, 10, 20, 600)).block();
        ledger.dispatch(tenant, request).block();
        ledger.checkpoint(tenant, request, 1, 5, 2, false).block();
        ledger.markUnknown(tenant, request).block();
        var resolution = new ResolutionCommand(tenant, request, operation, actor, ResolutionCommand.Action.SETTLE,
                ResolutionCommand.Reason.PROVIDER_CONFIRMED, "c".repeat(64), 5, 3);
        var results = Flux.range(0, 12).flatMap(index -> newLedger().resolve(resolution), 6).collectList().block();
        assertThat(results).allSatisfy(value -> {
            assertThat(value.state()).isEqualTo(BillingReservation.State.SETTLED);
            assertThat(value.costMicros()).isEqualTo(8);
        });
        assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 92, 0));
        assertThat(count(tenant, "kind='SETTLE'")).isEqualTo(1);
        assertThat(count(tenant, "kind='RESOLVE'")).isEqualTo(1);
        expect(ledger.resolve(new ResolutionCommand(tenant, request, operation, actor, ResolutionCommand.Action.SETTLE,
                ResolutionCommand.Reason.PROVIDER_CONFIRMED, "d".repeat(64), 5, 3)), BillingException.Code.CONFLICT);
        expect(ledger.resolve(new ResolutionCommand(tenant, request, UUID.randomUUID(), actor, ResolutionCommand.Action.SETTLE,
                ResolutionCommand.Reason.PROVIDER_CONFIRMED, "c".repeat(64), 5, 3)), BillingException.Code.CONFLICT);
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.execute("UPDATE billing.resolution SET input_tokens=0 WHERE tenant_id='" + tenant + "'"))
                    .isInstanceOf(java.sql.SQLException.class);
            assertThatThrownBy(() -> statement.execute("DELETE FROM billing.resolution WHERE tenant_id='" + tenant + "'"))
                    .isInstanceOf(java.sql.SQLException.class);
        }
        assertThat(ledger.reserve(command(tenant, UUID.randomUUID(), 1, 1, 600)).block()).isNotNull();
        invariant(tenant);
    }

    @Test
    void explicitWaiverRetainsUsageAndOtherUnknownsStillBlockDispatch() throws Exception {
        UUID tenant = funded(100), first = UUID.randomUUID(), second = UUID.randomUUID(), pending = UUID.randomUUID();
        for (UUID id : List.of(first, second, pending)) { ledger.reserve(command(tenant, id, 10, 20, 600)).block(); }
        ledger.dispatch(tenant, first).block();
        ledger.dispatch(tenant, second).block();
        ledger.checkpoint(tenant, first, 1, 5, 2, false).block();
        ledger.markUnknown(tenant, first).block();
        ledger.markUnknown(tenant, second).block();
        UUID operation = UUID.randomUUID(), actor = UUID.randomUUID();
        expect(ledger.resolve(new ResolutionCommand(tenant, first, operation, actor, ResolutionCommand.Action.WAIVE,
                ResolutionCommand.Reason.CUSTOMER_WAIVER, "c".repeat(64), 5, 3)), BillingException.Code.CONFLICT);
        expect(ledger.resolve(new ResolutionCommand(tenant, first, operation, actor, ResolutionCommand.Action.SETTLE,
                ResolutionCommand.Reason.PROVIDER_CONFIRMED, "c".repeat(64), 4, 2)), BillingException.Code.CONFLICT);
        var waiver = new ResolutionCommand(tenant, first, operation, actor, ResolutionCommand.Action.WAIVE,
                ResolutionCommand.Reason.CUSTOMER_WAIVER, "c".repeat(64), 5, 2);
        assertThat(ledger.resolve(waiver).block().costMicros()).isZero();
        assertThat(ledger.resolve(waiver).block().inputTokens()).isEqualTo(5);
        expect(ledger.dispatch(tenant, pending), BillingException.Code.UNCERTAIN);
        expect(ledger.resolve(new ResolutionCommand(tenant, second, operation, actor, ResolutionCommand.Action.WAIVE,
                ResolutionCommand.Reason.CUSTOMER_WAIVER, "c".repeat(64), 0, 0)), BillingException.Code.CONFLICT);
        assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 60));
        invariant(tenant);
    }

    @Test
    void resolutionEventFailureRollsBackDecisionAndFinancialEffects() throws Exception {
        UUID tenant = funded(100), request = UUID.randomUUID(), operation = UUID.randomUUID();
        ledger.reserve(command(tenant, request, 10, 20, 600)).block();
        ledger.dispatch(tenant, request).block();
        ledger.markUnknown(tenant, request).block();
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("INSERT INTO billing.event(tenant_id,operation_id,kind) VALUES ('" + tenant + "','" + operation + "','RESOLVE')");
        }
        expect(ledger.resolve(new ResolutionCommand(tenant, request, operation, UUID.randomUUID(), ResolutionCommand.Action.SETTLE,
                ResolutionCommand.Reason.PROVIDER_CONFIRMED, "c".repeat(64), 5, 3)), BillingException.Code.UNAVAILABLE);
        assertThat(ledger.request(tenant, request).block().state()).isEqualTo(BillingReservation.State.UNKNOWN);
        assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 30));
        try (var connection = jdbc(); var statement = connection.createStatement(); var result = statement.executeQuery(
                "SELECT count(*) FROM billing.resolution WHERE tenant_id='" + tenant + "'")) {
            result.next(); assertThat(result.getInt(1)).isZero();
        }
        invariant(tenant);
    }

    @Test
    void recoveryReleasesUndispatchedSettlesEvidenceAndFreezesUnknowns() throws Exception {
        UUID tenant = funded(100);
        UUID undispatched = UUID.randomUUID(), dispatched = UUID.randomUUID(), evidenced = UUID.randomUUID();
        for (UUID id : List.of(undispatched, dispatched, evidenced)) { ledger.reserve(command(tenant, id, 2, 3, 600)).block(); }
        ledger.dispatch(tenant, dispatched).block();
        ledger.dispatch(tenant, evidenced).block();
        ledger.checkpoint(tenant, evidenced, 1, 1, 2, true).block();
        expire(tenant);
        expect(ledger.reserve(command(tenant, UUID.randomUUID(), 0, 1, 600)), BillingException.Code.UNCERTAIN);
        assertThat(ledger.recoverExpired(1).collectList().block()).hasSize(1);
        ledger.recoverExpired(256).collectList().block();
        assertThat(ledger.recoverExpired(256).collectList().block()).isEmpty();
        assertThat(ledger.request(tenant, undispatched).block().state()).isEqualTo(BillingReservation.State.RELEASED);
        assertThat(ledger.request(tenant, dispatched).block().state()).isEqualTo(BillingReservation.State.UNKNOWN);
        assertThat(ledger.request(tenant, evidenced).block().state()).isEqualTo(BillingReservation.State.SETTLED);
        assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 97, 5));
        invariant(tenant);
    }

    @Test
    void recoverySkipsAnAccountLockedByAnotherTransactionAndRecoversTheNextTenantWithinBound() throws Exception {
        UUID first = UUID.randomUUID(), next = UUID.randomUUID();
        // PostgreSQL uuid order is canonical lowercase hex order, matching toString().
        if (first.toString().compareTo(next.toString()) > 0) {
            UUID swap = first; first = next; next = swap;
        }
        assertThat(first.toString()).isLessThan(next.toString());
        UUID firstRequest = UUID.randomUUID(), nextRequest = UUID.randomUUID();
        ledger.openAccount(first).block();
        ledger.credit(first, UUID.randomUUID(), 100).block();
        ledger.openAccount(next).block();
        ledger.credit(next, UUID.randomUUID(), 100).block();
        try (var connection = jdbc(); var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT tenant_id FROM billing.account WHERE tenant_id IN ('"
                        + first + "','" + next + "') ORDER BY tenant_id")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getObject(1, UUID.class)).isEqualTo(first);
        }
        ledger.reserve(command(first, firstRequest, 10, 20, 600)).block();
        ledger.reserve(command(next, nextRequest, 10, 20, 600)).block();
        expire(first);
        expire(next);
        var firstBefore = ledger.request(first, firstRequest).block();
        var firstAccountBefore = ledger.account(first).block();
        long firstEventsBefore = count(first, "true");

        try (var holder = jdbc()) {
            holder.setAutoCommit(false);
            try {
                // Hold the earlier tenant's account lock for the whole recovery attempt.
                try (var lock = holder.prepareStatement("SELECT 1 FROM billing.account WHERE tenant_id=? FOR UPDATE")) {
                    lock.setObject(1, first);
                    try (var result = lock.executeQuery()) {
                        assertThat(result.next()).isTrue();
                    }
                }
                var recovered = ledger.recoverExpired(1).collectList().block(Duration.ofSeconds(2));
                assertThat(recovered).extracting(BillingReservation::requestId).containsExactly(nextRequest);
                assertThat(ledger.request(next, nextRequest).block().state()).isEqualTo(BillingReservation.State.RELEASED);
                assertThat(ledger.account(next).block()).isEqualTo(new BillingAccount(next, 100, 0));
                assertThat(ledger.request(first, firstRequest).block()).isEqualTo(firstBefore);
                assertThat(ledger.account(first).block()).isEqualTo(firstAccountBefore);
                assertThat(count(first, "true")).isEqualTo(firstEventsBefore);
            } finally {
                holder.rollback();
            }
        }
        assertThat(ledger.request(first, firstRequest).block().state()).isEqualTo(BillingReservation.State.RESERVED);
        assertThat(ledger.recoverExpired(1).collectList().block())
                .extracting(BillingReservation::requestId).containsExactly(firstRequest);
        assertThat(ledger.request(first, firstRequest).block().state()).isEqualTo(BillingReservation.State.RELEASED);
        invariant(first);
        invariant(next);
    }

    @Test
    void appendOnlyHistoryRejectsMutationAndFailedEventRollsBackAccount() throws Exception {
        UUID tenant = funded(100);
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.execute("UPDATE billing.event SET balance_delta=0 WHERE tenant_id='" + tenant + "'"))
                    .isInstanceOf(java.sql.SQLException.class);
            assertThatThrownBy(() -> statement.execute("DELETE FROM billing.credit WHERE tenant_id='" + tenant + "'"))
                    .isInstanceOf(java.sql.SQLException.class);
            // Inject a deliberate event uniqueness conflict after the account update in reserve.
            UUID request = UUID.randomUUID();
            statement.execute("INSERT INTO billing.event(tenant_id,operation_id,kind) VALUES ('" + tenant + "','" + request + "','RESERVE')");
            expect(ledger.reserve(command(tenant, request, 10, 20, 600)), BillingException.Code.UNAVAILABLE);
            assertThat(ledger.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 0));
            assertThat(ledger.request(tenant, request).block()).isNull();
        }
    }

    @Test
    void connectionTerminationRollsBackUncommittedChangesButPreservesConfirmedWrites() throws Exception {
        UUID tenant = funded(100);
        UUID request = UUID.randomUUID();
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT * FROM billing.reserve('" + tenant + "','" + request + "','" + "a".repeat(64)
                    + "',10,20,1000000,1000000,600)");
            int pid;
            try (var result = statement.executeQuery("SELECT pg_backend_pid()")) { result.next(); pid = result.getInt(1); }
            try (var killer = jdbc(); var kill = killer.createStatement()) { kill.execute("SELECT pg_terminate_backend(" + pid + ")"); }
            assertThatThrownBy(connection::commit).isInstanceOf(java.sql.SQLException.class);
        }
        assertThat(newLedger().request(tenant, request).block()).isNull();
        assertThat(newLedger().account(tenant).block().heldMicros()).isZero();
        ledger.reserve(command(tenant, request, 10, 20, 600)).block();
        assertThat(newLedger().request(tenant, request).block().reservedMicros()).isEqualTo(30);
        invariant(tenant);
    }

    @Test
    void databaseProcessRestartRetainsConfirmedCreditHoldAndUsage() throws Exception {
        UUID tenant = funded(100);
        UUID request = UUID.randomUUID();
        ledger.reserve(command(tenant, request, 10, 20, 600)).block();
        ledger.dispatch(tenant, request).block();
        ledger.checkpoint(tenant, request, 1, 5, 3, true).block();
        // SIGKILL forces crash recovery on the same durable container filesystem.
        POSTGRES.getDockerClient().killContainerCmd(POSTGRES.getContainerId()).withSignal("KILL").exec();
        try {
            expect(ledger.credit(tenant, UUID.randomUUID(), 1), BillingException.Code.UNAVAILABLE);
        } finally {
            POSTGRES.getDockerClient().startContainerCmd(POSTGRES.getContainerId()).exec();
        }
        // Docker may remap the published random port on container restart.
        // Query fresh inspection data rather than Testcontainers' cached startup mapping.
        org.rnorth.ducttape.unreliables.Unreliables.retryUntilSuccess(30, java.util.concurrent.TimeUnit.SECONDS, () -> {
            try (var connection = jdbc(); var statement = connection.createStatement()) { statement.execute("SELECT 1"); }
            return true;
        });
        var restored = newLedger();
        ledger = restored;
        assertThat(restored.account(tenant).block()).isEqualTo(new BillingAccount(tenant, 100, 30));
        assertThat(restored.request(tenant, request).block().state()).isEqualTo(BillingReservation.State.EVIDENCED);
        assertThat(restored.settle(tenant, request).block().costMicros()).isEqualTo(8);
        invariant(tenant);
    }

    @Test
    void boundedParametersAndMissingRecordsReturnStableErrors() throws Exception {
        UUID tenant = funded(10);
        expect(ledger.credit(tenant, UUID.randomUUID(), 0), BillingException.Code.INVALID);
        expect(ledger.credit(UUID.randomUUID(), UUID.randomUUID(), 1), BillingException.Code.ACCOUNT_MISSING);
        expect(ledger.dispatch(tenant, UUID.randomUUID()), BillingException.Code.REQUEST_MISSING);
        expect(ledger.checkpoint(tenant, UUID.randomUUID(), 0, 0, 0, false), BillingException.Code.INVALID);
        expect(ledger.recoverExpired(0).then(), BillingException.Code.INVALID);
        expect(ledger.recoverExpired(257).then(), BillingException.Code.INVALID);
        UUID request = UUID.randomUUID();
        var rounding = new ReserveCommand(tenant, request, "a".repeat(64), 1, 1, 1, 1, 600);
        assertThat(ledger.reserve(rounding).block().reservedMicros()).isEqualTo(2);
        ledger.dispatch(tenant, request).block();
        ledger.checkpoint(tenant, request, 1, 1, 1, true).block();
        assertThat(ledger.markUnknown(tenant, request).block().state()).isEqualTo(BillingReservation.State.SETTLED);
        assertThat(ledger.settle(tenant, request).block().costMicros()).isEqualTo(2);
        expect(ledger.reserve(new ReserveCommand(tenant, UUID.randomUUID(), "a".repeat(64), 1_000_000, 1_000_000,
                Long.MAX_VALUE, Long.MAX_VALUE, 600)), BillingException.Code.INVALID);
        invariant(tenant);
    }

    private static UUID funded(long amount) {
        UUID tenant = UUID.randomUUID();
        ledger.openAccount(tenant).block();
        ledger.openAccount(tenant).block();
        ledger.credit(tenant, UUID.randomUUID(), amount).block();
        return tenant;
    }

    private static ReserveCommand command(UUID tenant, UUID request, long input, long output, int lease) {
        return new ReserveCommand(tenant, request, "a".repeat(64), input, output, 1_000_000, 1_000_000, lease);
    }

    private static Connection jdbc() throws Exception { return jdbc(POSTGRES.getDatabaseName()); }

    private static Connection jdbc(String database) throws Exception {
        return DriverManager.getConnection("jdbc:postgresql://" + POSTGRES.getHost() + ":" + mappedPort()
                + "/" + database + "?connectTimeout=2&socketTimeout=5", POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static int mappedPort() {
        var info = POSTGRES.getDockerClient().inspectContainerCmd(POSTGRES.getContainerId()).exec();
        var bindings = info.getNetworkSettings().getPorts().getBindings()
                .get(com.github.dockerjava.api.model.ExposedPort.tcp(5432));
        return Integer.parseInt(bindings[0].getHostPortSpec());
    }

    private static Connection jdbcAs(String user, String password) throws Exception {
        return DriverManager.getConnection("jdbc:postgresql://" + POSTGRES.getHost() + ":" + mappedPort()
                + "/" + POSTGRES.getDatabaseName() + "?connectTimeout=2&socketTimeout=5", user, password);
    }

    private static PostgresBillingLedger newLedger() {
        return newLedger(POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static PostgresBillingLedger newLedger(String user, String password) {
        return new PostgresBillingLedger(connections(user, password));
    }

    private static io.r2dbc.spi.ConnectionFactory connections(String user, String password) {
        var options = ConnectionFactoryOptions.builder().option(ConnectionFactoryOptions.DRIVER, "postgresql")
                .option(ConnectionFactoryOptions.HOST, POSTGRES.getHost()).option(ConnectionFactoryOptions.PORT, mappedPort())
                .option(ConnectionFactoryOptions.DATABASE, POSTGRES.getDatabaseName()).option(ConnectionFactoryOptions.USER, user)
                .option(ConnectionFactoryOptions.PASSWORD, password).build();
        return ConnectionFactories.get(options);
    }

    private static void expire(UUID tenant) throws Exception {
        try (var connection = jdbc(); var statement = connection.createStatement()) {
            statement.execute("UPDATE billing.request SET expires_at=clock_timestamp()-interval '1 second' WHERE tenant_id='" + tenant + "'");
        }
    }

    private static long count(UUID tenant, String predicate) throws Exception {
        try (var connection = jdbc(); var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT count(*) FROM billing.event WHERE tenant_id='" + tenant + "' AND " + predicate)) {
            result.next(); return result.getLong(1);
        }
    }

    private static void invariant(UUID tenant) throws Exception {
        try (var connection = jdbc(); var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT a.balance_micros,a.held_micros,"
                        + "(SELECT coalesce(sum(balance_delta),0) FROM billing.event e WHERE e.tenant_id=a.tenant_id),"
                        + "(SELECT coalesce(sum(held_delta),0) FROM billing.event e WHERE e.tenant_id=a.tenant_id),"
                        + "(SELECT coalesce(sum(reserved_micros),0) FROM billing.request r WHERE r.tenant_id=a.tenant_id AND r.state NOT IN ('SETTLED','RELEASED')) "
                        + "FROM billing.account a WHERE tenant_id='" + tenant + "'")) {
            result.next();
            assertThat(result.getLong(1)).isEqualTo(result.getLong(3));
            assertThat(result.getLong(2)).isEqualTo(result.getLong(4)).isEqualTo(result.getLong(5));
        }
    }

    private static void expect(Mono<?> result, BillingException.Code code) {
        StepVerifier.create(result).expectErrorSatisfies(error -> assertCode(error, code)).verify();
    }

    private static void assertCode(Throwable failure, BillingException.Code code) {
        assertThat(failure).isInstanceOf(BillingException.class).hasNoCause();
        assertThat(((BillingException) failure).code()).isEqualTo(code);
    }
}
