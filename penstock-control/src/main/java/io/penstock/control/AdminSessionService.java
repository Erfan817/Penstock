package io.penstock.control;

import static io.penstock.common.error.GatewayErrorCode.*;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import io.penstock.common.error.GatewayException;
import io.penstock.control.AdminAccounts.Account;
import org.jspecify.annotations.Nullable;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/** Process-local authority. Only short state transitions hold the monitor, never password work. */
public final class AdminSessionService implements AutoCloseable {
    static final Duration TTL = Duration.ofMinutes(30);
    private static final Duration LOCK = Duration.ofMinutes(15);
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Map<String, Account> accounts;
    private final Map<String, Failures> failures = new HashMap<>();
    private final Map<String, Session> sessions = new HashMap<>();
    private final ArrayDeque<Instant> attempts = new ArrayDeque<>();
    private final Clock clock;
    private final Scheduler workers;
    private final Argon2PasswordEncoder passwords = new Argon2PasswordEncoder(16, 32, 1, 19456, 2);

    public AdminSessionService(String accounts, Clock clock) {
        this(AdminAccounts.parse(accounts), clock, Schedulers.newBoundedElastic(2, 4, "admin-password"));
    }

    AdminSessionService(Map<String, Account> accounts, Clock clock, Scheduler workers) {
        this.accounts = accounts;
        this.clock = clock;
        this.workers = workers;
    }

    private record Failures(int count, Instant until) {}

    record Session(String id, AdminIdentity identity, String csrf, Instant expiresAt) {
        @Override public String toString() { return "Session[redacted]"; }
    }

    Mono<Session> login(String username, String password, @Nullable String previous) {
        return Mono.defer(() -> {
            admit(username);
            var account = accounts.get(username);
            // Unknown names pay the same cost but never allocate per-name state or authenticate.
            String hash = (account == null ? accounts.values().iterator().next() : account).passwordHash();
            return Mono.fromCallable(() -> {
                boolean matches = passwords.matches(password, hash);
                if (account == null) { throw new GatewayException(AUTHENTICATION_FAILED); }
                return complete(account, matches, previous);
            }).subscribeOn(workers);
        }).onErrorMap(RejectedExecutionException.class, e -> new GatewayException(DEPENDENCY_UNAVAILABLE));
    }

    private synchronized void admit(String username) {
        var now = clock.instant();
        var failed = failures.get(username);
        if (failed != null && failed.count >= 5 && now.isBefore(failed.until)) {
            throw new GatewayException(RPM_LIMIT_EXCEEDED);
        }
        while (!attempts.isEmpty() && !attempts.getFirst().isAfter(now.minusSeconds(60))) { attempts.removeFirst(); }
        if (attempts.size() >= 60) { throw new GatewayException(RPM_LIMIT_EXCEEDED); }
        attempts.addLast(now);
    }

    private synchronized Session complete(Account account, boolean matches, @Nullable String previous) {
        var now = clock.instant();
        var name = account.username();
        var failed = failures.get(name);
        if (failed != null && !now.isBefore(failed.until)) { failed = null; }
        if (failed != null && failed.count >= 5) { throw new GatewayException(RPM_LIMIT_EXCEEDED); }
        if (!matches) {
            int count = failed == null ? 1 : failed.count + 1;
            failures.put(name, new Failures(count, now.plus(LOCK)));
            throw new GatewayException(count >= 5 ? RPM_LIMIT_EXCEEDED : AUTHENTICATION_FAILED);
        }
        failures.remove(name);
        sessions.values().removeIf(session -> !now.isBefore(session.expiresAt));
        sessions.remove(previous);
        if (sessions.size() >= 1024) { throw new GatewayException(DEPENDENCY_UNAVAILABLE); }
        var identity = new AdminIdentity(name, AdminIdentity.Role.valueOf(account.role()),
                account.tenantId() == null ? null : UUID.fromString(account.tenantId()));
        var session = new Session(randomToken(), identity, randomToken(), now.plus(TTL));
        sessions.put(session.id, session);
        return session;
    }

    synchronized Session require(@Nullable String id) {
        var session = sessions.get(id);
        if (session == null || !clock.instant().isBefore(session.expiresAt)) {
            sessions.remove(id);
            throw new GatewayException(AUTHENTICATION_FAILED);
        }
        return session;
    }

    synchronized void logout(Session session) { sessions.remove(session.id); }

    private static String randomToken() {
        byte[] value = new byte[32];
        RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    @Override public void close() { workers.dispose(); }
}
