package io.penstock.control;

import static io.penstock.common.error.GatewayErrorCode.*;
import static org.assertj.core.api.Assertions.*;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

class AdminSessionServiceTest {
    static final String SECRET = UUID.randomUUID().toString();
    static final UUID TENANT = UUID.randomUUID();
    static final String HASH = new Argon2PasswordEncoder(16, 32, 1, 19456, 2).encode(SECRET);
    static final String ACCOUNTS = AdminAccounts.JSON.writeValueAsString(List.of(
            Map.of("username", "a", "role", "ADMIN", "passwordHash", HASH),
            Map.of("username", "b", "role", "TENANT_OWNER", "tenantId", TENANT, "passwordHash", HASH)));

    @Test void rejectInvalidOrAmbiguousConfigurationWithoutEchoingValues() {
        for (String input : List.of("", "[]", "null", "[null]", ACCOUNTS.replace("ADMIN", "TENANT_OWNER"),
                ACCOUNTS.replace("TENANT_OWNER", "ADMIN"), ACCOUNTS.replace(TENANT.toString(), "invalid"),
                ACCOUNTS.replace("\"b\"", "\"a\""), ACCOUNTS.replace(HASH, SECRET), ACCOUNTS.replace("m=19456", "m=99999"))) {
            assertThatIllegalArgumentException().isThrownBy(() -> AdminAccounts.parse(input))
                    .withMessage("Invalid admin account configuration").withNoCause();
        }
        assertThat(AdminAccounts.parse(ACCOUNTS).toString()).doesNotContain(HASH);
    }

    @Test void independentlyBoundCredentialsRolesAndTenant() {
        try (var service = new AdminSessionService(ACCOUNTS, Clock.systemUTC())) {
            StepVerifier.create(service.login("unknown", SECRET, null)).expectErrorMatches(e -> is(e, AUTHENTICATION_FAILED)).verify();
            var session = service.login("b", SECRET, null).block();
            assertThat(session.identity().tenantId()).isEqualTo(TENANT);
            assertThat(session.toString()).doesNotContain(session.csrf(), session.id());
            assertThat(service.require(session.id())).isSameAs(session);
            session.identity().requireTenant(TENANT);
            assertThatThrownBy(() -> session.identity().requireTenant(UUID.randomUUID())).isInstanceOf(GatewayException.class);
            assertThatThrownBy(session.identity()::requireGlobal).isInstanceOf(GatewayException.class);
            var admin = service.login("a", SECRET, session.id()).block();
            assertThatThrownBy(() -> service.require(session.id())).isInstanceOf(GatewayException.class);
            admin.identity().requireGlobal();
            admin.identity().requireTenant(TENANT);
            service.logout(admin);
            assertThatThrownBy(() -> service.require(admin.id())).isInstanceOf(GatewayException.class);
        }
    }

    @Test void fifthFailureLocksEvenValidPassword() {
        try (var service = new AdminSessionService(ACCOUNTS, Clock.systemUTC())) {
            for (int i = 0; i < 4; i++) {
                StepVerifier.create(service.login("a", UUID.randomUUID().toString(), null))
                        .expectErrorMatches(e -> is(e, AUTHENTICATION_FAILED)).verify();
            }
            StepVerifier.create(service.login("a", UUID.randomUUID().toString(), null)).expectErrorMatches(e -> is(e, RPM_LIMIT_EXCEEDED)).verify();
            StepVerifier.create(service.login("a", SECRET, null)).expectErrorMatches(e -> is(e, RPM_LIMIT_EXCEEDED)).verify();
        }
    }

    @Test void saturatedWorkersAndRateBudgetFailClosed() throws Exception {
        var workers = Schedulers.newBoundedElastic(1, 1, "test-password");
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var service = new AdminSessionService(AdminAccounts.parse(ACCOUNTS), Clock.systemUTC(), workers)) {
            workers.schedule(() -> {
                running.countDown();
                try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
            workers.schedule(() -> {});
            for (int i = 0; i < 60; i++) {
                StepVerifier.create(service.login("a", SECRET, null)).expectErrorMatches(e -> is(e, DEPENDENCY_UNAVAILABLE)).verify();
            }
            StepVerifier.create(service.login("a", SECRET, null)).expectErrorMatches(e -> is(e, RPM_LIMIT_EXCEEDED)).verify();
        } finally { release.countDown(); }
    }

    private static boolean is(Throwable e, GatewayErrorCode code) {
        return e instanceof GatewayException failure && failure.code() == code;
    }
}
