package io.penstock.governance.ratelimit;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

@Testcontainers
class RedisRateLimiterIT {
    private static final String PASSWORD = UUID.randomUUID().toString();
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", PASSWORD);
    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connection;
    private static RedisRateLimiter limiter;

    @BeforeAll static void connect() {
        var uri = RedisURI.Builder.redis(REDIS.getHost(), REDIS.getMappedPort(6379)).withPassword(PASSWORD.toCharArray())
                .withTimeout(Duration.ofSeconds(2)).build();
        client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder().autoReconnect(false).requestQueueSize(128)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS).build());
        connection = client.connect();
        limiter = new RedisRateLimiter(connection);
        StepVerifier.setDefaultTimeout(Duration.ofSeconds(10));
    }
    @AfterAll static void close() {
        if (connection != null) { connection.close(); }
        if (client != null) { client.shutdown(); }
    }
    private static String key(UUID tenant, UUID key, String dimension) { return "pen:{" + tenant + "}:rl:" + key + ":" + dimension; }
    private static long now() { return Long.parseLong(connection.sync().time().getFirst()); }

    @Test void concurrentRpmAdmissionsNeverExceedLimitAndRejectionDoesNotCount() {
        UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
        var results = Flux.range(0, 100).flatMap(i -> limiter.checkRpm(tenant, id, 50), 32).collectList().block();
        assertThat(results.stream().filter(RateLimitDecision::allowed).count()).isEqualTo(50);
        assertThat(results.stream().filter(d -> !d.allowed()).toList()).allSatisfy(d -> assertThat(d.retryAfterSeconds()).isBetween(1, 61));
        assertThat(connection.sync().hvals(key(tenant, id, "rpm")).stream().mapToLong(Long::parseLong).sum()).isEqualTo(50);
        assertThat(connection.sync().ttl(key(tenant, id, "rpm"))).isBetween(115L, 120L);
        assertThat(connection.sync().hlen(key(tenant, id, "rpm"))).isLessThanOrEqualTo(61);
    }

    @Test void tpmReservationsAreAtomicAndIsolatedFromRpmTenantsAndOtherKeys() {
        UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
        var results = Flux.range(0, 40).flatMap(i -> limiter.reserveTpm(tenant, id, 100, 10), 16).collectList().block();
        assertThat(results.stream().filter(RateLimitDecision::allowed).count()).isEqualTo(10);
        assertThat(limiter.checkRpm(tenant, id, 1).block().allowed()).isTrue();
        assertThat(limiter.reserveTpm(UUID.randomUUID(), id, 100, 100).block().allowed()).isTrue();
        assertThat(limiter.reserveTpm(tenant, UUID.randomUUID(), 100, 100).block().allowed()).isTrue();
        assertThat(limiter.reserveTpm(tenant, id, 100, 101).block()).isEqualTo(new RateLimitDecision(false, 61));
        assertThat(limiter.checkRpm(tenant, UUID.randomUUID(), 0).block()).isEqualTo(new RateLimitDecision(false, 61));
        UUID large = UUID.randomUUID();
        assertThat(limiter.reserveTpm(tenant, large, RedisRateLimiter.MAX_LIMIT, RedisRateLimiter.MAX_LIMIT).block().allowed()).isTrue();
        assertThat(limiter.reserveTpm(tenant, large, RedisRateLimiter.MAX_LIMIT, 1).block().allowed()).isFalse();
    }

    @Test void conservativeBoundaryAndRetryDelayFollowRedisTimeAndEnoughReleasedTokens() {
        UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
        String redisKey = key(tenant, id, "tpm");
        // Seed relative to TIME inside a single atomic script, with no client-clock assumption.
        connection.sync().eval("local n=tonumber(redis.call('TIME')[1]); redis.call('HSET',KEYS[1],n-60,4,n-50,4,n,2); return 1",
                ScriptOutputType.INTEGER, new String[]{redisKey});
        var denied = limiter.reserveTpm(tenant, id, 10, 7).block();
        // Releasing just the oldest four tokens is insufficient. The second bucket must also expire.
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isBetween(9, 11);
        assertThat(connection.sync().hvals(redisKey).stream().mapToLong(Long::parseLong).sum()).isEqualTo(10);
        connection.sync().del(redisKey);
        connection.sync().eval("local n=tonumber(redis.call('TIME')[1]); redis.call('HSET',KEYS[1],n-61,10); return 1",
                ScriptOutputType.INTEGER, new String[]{redisKey});
        assertThat(limiter.reserveTpm(tenant, id, 10, 10).block().allowed()).isTrue();
        assertThat(connection.sync().hlen(redisKey)).isEqualTo(1);
        long seconds = now();
        assertThat(connection.sync().hkeys(redisKey).stream().mapToLong(Long::parseLong).findFirst().orElseThrow()).isBetween(seconds - 1, seconds);
    }

    @Test void allSixtyOneBucketsAreBoundedAndExpiredBucketsAreRemovedBeforeIncrement() {
        UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
        String redisKey = key(tenant, id, "rpm");
        connection.sync().eval("local n=tonumber(redis.call('TIME')[1]); for i=0,60 do redis.call('HSET',KEYS[1],n-i,1) end; return 1",
                ScriptOutputType.INTEGER, new String[]{redisKey});
        assertThat(limiter.checkRpm(tenant, id, 100).block().allowed()).isTrue();
        assertThat(connection.sync().hlen(redisKey)).isLessThanOrEqualTo(61);
    }

    @Test void corruptOrOversizedStateFailsClosedWithoutPartialMutation() {
        for (String corrupt : List.of("invalid", "-1", "1.5", "1000000000001", "0001")) {
            UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
            String redisKey = key(tenant, id, "rpm");
            long seconds = now();
            var data = Map.of(Long.toString(seconds - 100), "1", corrupt, "1");
            connection.sync().hset(redisKey, data);
            unavailable(limiter.checkRpm(tenant, id, 10));
            assertThat(connection.sync().hgetall(redisKey)).isEqualTo(data);
        }
        for (String value : List.of("text", "0", "-1", "1.1", "1000000000001")) {
            UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
            String redisKey = key(tenant, id, "rpm");
            var data = Map.of(Long.toString(now()), value);
            connection.sync().hset(redisKey, data);
            unavailable(limiter.checkRpm(tenant, id, 10));
            assertThat(connection.sync().hgetall(redisKey)).isEqualTo(data);
        }
        UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
        String redisKey = key(tenant, id, "rpm");
        connection.sync().hset(redisKey, Long.toString(now() + 100), "1");
        unavailable(limiter.checkRpm(tenant, id, 10));
        connection.sync().del(redisKey);
        connection.sync().eval("local n=tonumber(redis.call('TIME')[1]); for i=0,61 do redis.call('HSET',KEYS[1],n-i,1) end; return 1",
                ScriptOutputType.INTEGER, new String[]{redisKey});
        unavailable(limiter.checkRpm(tenant, id, 100));
        assertThat(connection.sync().hlen(redisKey)).isEqualTo(62);
        connection.sync().del(redisKey);
        connection.sync().set(redisKey, "wrong-type");
        unavailable(limiter.checkRpm(tenant, id, 100));
        assertThat(connection.sync().get(redisKey)).isEqualTo("wrong-type");
    }

    @Test void disconnectedConnectionRefusesAdmissionWithoutRetry() {
        try (var isolated = client.connect()) {
            var disconnected = new RedisRateLimiter(isolated);
            isolated.close();
            unavailable(disconnected.checkRpm(UUID.randomUUID(), UUID.randomUUID(), 10));
        }
    }
    @Test void serverTerminatedConnectionRejectsSubsequentCommandsWithoutReplaying() {
        try (var isolated = client.connect()) {
            var disconnected = new RedisRateLimiter(isolated);
            long clientId = isolated.sync().clientId();
            assertThat(connection.sync().clientKill(io.lettuce.core.KillArgs.Builder.id(clientId))).isEqualTo(1);
            UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
            unavailable(disconnected.checkRpm(tenant, id, 10));
            unavailable(disconnected.checkRpm(tenant, id, 10));
            assertThat(connection.sync().exists(key(tenant, id, "rpm"))).isZero();
        }
    }

    @Test void rejectedCallsPreserveExpiryAndCorruptTotalsCannotResetCounters() {
        UUID tenant = UUID.randomUUID(), id = UUID.randomUUID();
        String redisKey = key(tenant, id, "rpm");
        connection.sync().eval("local n=redis.call('TIME')[1]; redis.call('HSET',KEYS[1],n,1); redis.call('EXPIRE',KEYS[1],30); return 1",
                ScriptOutputType.INTEGER, new String[]{redisKey});
        long before = connection.sync().pttl(redisKey);
        assertThat(limiter.checkRpm(tenant, id, 1).block().allowed()).isFalse();
        assertThat(connection.sync().pttl(redisKey)).isBetween(1L, before);
        connection.sync().del(redisKey);
        connection.sync().eval("local n=tonumber(redis.call('TIME')[1]); redis.call('HSET',KEYS[1],n,1000000000000,n-1,1); return 1",
                ScriptOutputType.INTEGER, new String[]{redisKey});
        var state = connection.sync().hgetall(redisKey);
        unavailable(limiter.checkRpm(tenant, id, RedisRateLimiter.MAX_LIMIT));
        assertThat(connection.sync().hgetall(redisKey)).isEqualTo(state);
    }

    private static void unavailable(reactor.core.publisher.Mono<?> operation) {
        StepVerifier.create(operation).expectErrorSatisfies(error -> {
            assertThat(error).isInstanceOf(GatewayException.class).hasNoCause();
            assertThat(((GatewayException)error).code()).isEqualTo(GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
        }).verify();
    }
}
