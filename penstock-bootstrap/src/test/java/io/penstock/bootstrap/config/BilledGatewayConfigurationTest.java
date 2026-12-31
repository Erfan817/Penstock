package io.penstock.bootstrap.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.reactive.RedisReactiveCommands;
import io.penstock.common.chat.Protocol;
import io.penstock.common.protocol.ProtocolCodec;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import reactor.core.scheduler.Schedulers;

class BilledGatewayConfigurationTest {
    private final BilledGatewayConfiguration config = new BilledGatewayConfiguration(new MockEnvironment());
    private final List<ProtocolCodec> codecs = List.of(config.billedOpenAiCodec(), config.billedAnthropicCodec());
    private final BilledGatewayProperties.Store store = new BilledGatewayProperties.Store("127.0.0.1", 6543, "test", "test-pass", false);
    private final BilledGatewayProperties.Price price = new BilledGatewayProperties.Price("model", "fixed", "v1", 10, 0L, 10L);
    private final BilledGatewayProperties.Limit limit = new BilledGatewayProperties.Limit(UUID.randomUUID(), UUID.randomUUID(), 1L, 50L);
    private final DevelopmentGatewayProperties.Channel channel = new DevelopmentGatewayProperties.Channel(
            "fixed", Protocol.OPENAI, "http://127.0.0.1", "physical", "test-upstream");

    private BilledGatewayProperties billing(List<BilledGatewayProperties.Price> prices) {
        return new BilledGatewayProperties("test-pepper".repeat(4), "test", store, store, prices, List.of(limit));
    }

    private DevelopmentGatewayProperties settings(List<DevelopmentGatewayProperties.Channel> channels) {
        var timeout = Duration.ofSeconds(1);
        return new DevelopmentGatewayProperties("", 10, timeout, timeout, timeout, 3, 5, 8,
                List.of(new DevelopmentGatewayProperties.Model("model", 20, channels)));
    }

    @Test void optInOnlyAndMutuallyExclusiveBeforeOpeningStores() {
        var runner = new ReactiveWebApplicationContextRunner().withUserConfiguration(BilledGatewayConfiguration.class);
        runner.run(context -> assertThat(context).doesNotHaveBean(BilledGatewayConfiguration.class)
                .doesNotHaveBean(DevelopmentGatewayProperties.class));
        runner.withPropertyValues("penstock.gateway.billed-enabled=true", "penstock.gateway.development-enabled=true")
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseMessage("Billed and development gateways are mutually exclusive"));
        runner.withPropertyValues("penstock.gateway.billed-enabled=true", "server.port=8181", "management.server.port=8181")
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseMessage("Billed gateway requires a separate management listener"));
        runner.withPropertyValues("penstock.gateway.billed-enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test void refusesAmbiguousRoutesMissingPricesAndMissingLimits() {
        assertThatThrownBy(() -> config.billedTransport(settings(List.of(channel, channel)), codecs))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BilledGatewayProperties.Price("model", "fixed", "v1", 10, 1L, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BilledGatewayProperties.Limit(limit.tenantId(), limit.keyId(), null, 10L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BilledGatewayProperties.Store("example.invalid", 5432, "test", "test", false))
                .isInstanceOf(IllegalArgumentException.class);
        var settings = settings(List.of(channel));
        try (var transport = config.billedTransport(settings, codecs)) {
            var bad = new BilledGatewayProperties.Price("model", "other", "v1", 10, 1L, 2L);
            for (var prices : List.of(List.of(price, price), List.of(bad))) {
                assertThatThrownBy(() -> billing(prices).routes(settings, transport, Schedulers.immediate()))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test @SuppressWarnings("unchecked") void fixedSnapshotBuildsWithoutDevelopmentKeyOrStorageIo() {
        var settings = settings(List.of(channel));
        var billing = billing(List.of(price));
        assertThat(billing.toString() + store).doesNotContain("test-pass", "test-pepper");
        var pool = config.billedPool(billing);
        var client = config.billedRedisClient(billing);
        var scheduler = config.billedCodecs();
        StatefulRedisConnection<String, String> redis = mock(StatefulRedisConnection.class);
        when(redis.getOptions()).thenReturn(client.getOptions());
        when(redis.reactive()).thenReturn(mock(RedisReactiveCommands.class));
        try (var transport = config.billedTransport(settings, codecs);
                var service = config.billedService(settings, billing, transport, pool, redis, scheduler)) {
            assertThat(client.getOptions().isAutoReconnect()).isFalse();
            assertThat(client.getOptions().getDisconnectedBehavior()).isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
            assertThat(config.billedRoutes(config.billedCompletion(service), codecs, settings, scheduler)).isNotNull();
            assertThat(config.billedSecurity(ServerHttpSecurity.http(), new MockEnvironment())).isNotNull();
            assertThat(config.billedMetadata()).isNotNull();
        } finally {
            scheduler.dispose();
            client.shutdown();
            pool.dispose();
        }
    }
}
