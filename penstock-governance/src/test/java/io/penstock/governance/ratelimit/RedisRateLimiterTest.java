package io.penstock.governance.ratelimit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class RedisRateLimiterTest {
    private final UUID tenant = UUID.randomUUID(), key = UUID.randomUUID();
    private final io.lettuce.core.api.reactive.RedisReactiveCommands<String, String> commands = mock(io.lettuce.core.api.reactive.RedisReactiveCommands.class);

    private RedisRateLimiter limiter() { return new RedisRateLimiter(commands, "script", Duration.ofSeconds(2)); }
    private void result(Flux<Object> result) {
        when(commands.eval(anyString(), eq(ScriptOutputType.MULTI), any(String[].class), any(String[].class))).thenReturn(result);
    }
    private static void unavailable(Throwable error) {
        assertThat(error).isInstanceOf(GatewayException.class).hasNoCause();
        assertThat(((GatewayException)error).code()).isEqualTo(GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
        assertThat(error.getMessage()).doesNotContain("private-redis");
    }

    @Test void acceptsStrictDecisionAndBindsOnlyUuidScopedKeys() {
        result(Flux.just(List.of(1L, 0L)));
        StepVerifier.create(limiter().checkRpm(tenant, key, 10)).expectNext(new RateLimitDecision(true, 0)).verifyComplete();
        verify(commands).eval("script", ScriptOutputType.MULTI,
                new String[]{"pen:{" + tenant + "}:rl:" + key + ":rpm"}, "10", "1");
        result(Flux.just(List.of(0L, 17L)));
        StepVerifier.create(limiter().reserveTpm(tenant, key, 100, 30)).expectNext(new RateLimitDecision(false, 17)).verifyComplete();
        verify(commands).eval("script", ScriptOutputType.MULTI,
                new String[]{"pen:{" + tenant + "}:rl:" + key + ":tpm"}, "100", "30");
    }

    @Test void malformedResultsAndDriverErrorsFailClosedWithoutCauses() {
        for (Object response : List.of("private-redis", List.of(), List.of(1L), List.of(1L, 0L, 0L),
                List.of("1", 0L), List.of(1L, "0"), List.of(-1L, 0L), List.of(2L, 0L),
                List.of(0L, -1L), List.of(0L, 62L), List.of(1L, 1L), List.of(0L, 0L))) {
            result(Flux.just(response));
            StepVerifier.create(limiter().checkRpm(tenant, key, 10)).expectErrorSatisfies(RedisRateLimiterTest::unavailable).verify();
        }
        for (Flux<Object> invalid : List.<Flux<Object>>of(Flux.empty(), Flux.just(List.of(1L, 0L), List.of(1L, 0L)),
                Flux.error(new IllegalStateException("private-redis")))) {
            result(invalid);
            StepVerifier.create(limiter().checkRpm(tenant, key, 10)).expectErrorSatisfies(RedisRateLimiterTest::unavailable).verify();
        }
    }

    @Test void timeoutsAndDownstreamCancellationCancelPendingCommands() {
        var cancelled = new AtomicBoolean();
        result(Flux.never().doOnCancel(() -> cancelled.set(true)));
        StepVerifier.withVirtualTime(() -> limiter().checkRpm(tenant, key, 1)).thenAwait(Duration.ofSeconds(2))
                .expectErrorSatisfies(RedisRateLimiterTest::unavailable).verify();
        assertThat(cancelled).isTrue();
        cancelled.set(false);
        StepVerifier.create(limiter().checkRpm(tenant, key, 1)).thenCancel().verify();
        assertThat(cancelled).isTrue();
    }

    @Test void rejectsInvalidBoundsBeforeRedis() {
        for (long limit : new long[]{-1, RedisRateLimiter.MAX_LIMIT + 1}) {
            assertThatThrownBy(() -> limiter().checkRpm(tenant, key, limit)).isInstanceOf(IllegalArgumentException.class);
        }
        for (long amount : new long[]{-1, 0, RedisRateLimiter.MAX_LIMIT + 1}) {
            assertThatThrownBy(() -> limiter().reserveTpm(tenant, key, 100, amount)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> limiter().checkRpm(null, key, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> limiter().checkRpm(tenant, null, 1)).isInstanceOf(NullPointerException.class);
        for (var timeout : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(3))) {
            assertThatThrownBy(() -> new RedisRateLimiter(commands, "script", timeout)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new RateLimitDecision(true, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitDecision(false, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimitDecision(false, 62)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(commands);
    }

    @Test void connectionConfigurationMustRejectDisconnectedAndReplayAndBoundQueue() {
        var connection = mock(StatefulRedisConnection.class);
        for (var options : List.of(ClientOptions.create(),
                ClientOptions.builder().autoReconnect(false).requestQueueSize(257)
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS).build(),
                ClientOptions.builder().autoReconnect(false).requestQueueSize(0).build(),
                ClientOptions.builder().autoReconnect(false).requestQueueSize(32)
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.ACCEPT_COMMANDS).build(),
                ClientOptions.builder().requestQueueSize(32)
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS).build())) {
            when(connection.getOptions()).thenReturn(options);
            assertThatThrownBy(() -> new RedisRateLimiter(connection)).isInstanceOf(IllegalArgumentException.class);
        }
        when(connection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).requestQueueSize(32)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS).build());
        when(connection.reactive()).thenReturn(commands);
        assertThat(new RedisRateLimiter(connection)).isNotNull();
    }
}
