package io.penstock.governance.ratelimit;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.reactive.RedisScriptingReactiveCommands;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import reactor.core.publisher.Mono;

/** Independent fail-closed limiter. Callers own the connection and authenticate tenant/key identities. */
public final class RedisRateLimiter {
    public static final long MAX_LIMIT = 1_000_000_000_000L;
    private final RedisScriptingReactiveCommands<String, String> commands;
    private final String script;
    private final Duration timeout;

    /** Uses an embedded script with no file IO. The caller retains connection ownership. */
    public RedisRateLimiter(StatefulRedisConnection<String, String> connection) {
        this(validated(connection), RateLimitScript.SOURCE, Duration.ofSeconds(2));
    }

    RedisRateLimiter(RedisScriptingReactiveCommands<String, String> commands, String script, Duration timeout) {
        this.commands = Objects.requireNonNull(commands);
        this.script = Objects.requireNonNull(script);
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(2)) > 0) {
            throw new IllegalArgumentException("Invalid rate limit timeout");
        }
        this.timeout = timeout;
    }

    public Mono<RateLimitDecision> checkRpm(UUID tenantId, UUID keyId, long limit) {
        return acquire(tenantId, keyId, "rpm", limit, 1);
    }

    /** Tokens are a trusted reservation estimate. No refund is made when later billing or invocation fails. */
    public Mono<RateLimitDecision> reserveTpm(UUID tenantId, UUID keyId, long limit, long reservedTokens) {
        return acquire(tenantId, keyId, "tpm", limit, reservedTokens);
    }

    private Mono<RateLimitDecision> acquire(UUID tenantId, UUID keyId, String dimension, long limit, long amount) {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(keyId);
        if (limit < 0 || limit > MAX_LIMIT || amount < 1 || amount > MAX_LIMIT) {
            throw new IllegalArgumentException("Invalid rate limit parameters");
        }
        String key = "pen:{" + tenantId + "}:rl:" + keyId + ":" + dimension;
        return Mono.defer(() -> commands.<Object>eval(script, ScriptOutputType.MULTI,
                        new String[]{key}, Long.toString(limit), Long.toString(amount)).single())
                .map(RedisRateLimiter::decode).timeout(timeout)
                .onErrorMap(error -> new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    private static RateLimitDecision decode(Object value) {
        if (!(value instanceof List<?> fields) || fields.size() != 2
                || !(fields.get(0) instanceof Long allowed) || !(fields.get(1) instanceof Long retry)
                || allowed < 0 || allowed > 1 || retry < 0 || retry > 61) {
            throw new IllegalStateException("Invalid rate limit result");
        }
        return new RateLimitDecision(allowed == 1, retry.intValue());
    }

    private static RedisScriptingReactiveCommands<String, String> validated(StatefulRedisConnection<String, String> connection) {
        var options = Objects.requireNonNull(connection).getOptions();
        if (options.getRequestQueueSize() < 1 || options.getRequestQueueSize() > 256
                || options.getDisconnectedBehavior() != ClientOptions.DisconnectedBehavior.REJECT_COMMANDS) {
            throw new IllegalArgumentException("Rate limit connection must bound its queue and reject disconnected commands");
        }
        // Predicate inspection cannot establish replay safety. autoReconnect=false excludes reconnect replay.
        if (options.isAutoReconnect()) {
            throw new IllegalArgumentException("Rate limit connection must disable automatic reconnection replay");
        }
        return connection.reactive();
    }

}
