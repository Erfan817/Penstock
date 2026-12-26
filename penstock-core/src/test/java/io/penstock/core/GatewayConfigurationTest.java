package io.penstock.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import io.penstock.common.chat.Protocol;
import org.junit.jupiter.api.Test;

class GatewayConfigurationTest {
    @Test
    void channelCredentialsNeverAppearInDiagnostics() {
        var channel = channel("primary", Protocol.OPENAI, "https://example.invalid");
        assertThat(channel.toString()).doesNotContain("test-upstream", "example.invalid");
        assertThat(channel.endpoint()).isEqualTo(URI.create("https://example.invalid/v1/chat/completions"));
        assertThat(channel("backup", Protocol.ANTHROPIC, "http://127.0.0.1:1234/").endpoint())
                .isEqualTo(URI.create("http://127.0.0.1:1234/v1/messages"));
        assertThat(channel.physicalModel()).isEqualTo("physical-model");
        assertThat(channel.apiKey()).isEqualTo("test-upstream");
    }

    @Test
    void remoteOriginsRequireHttpsAndCannotContainCredentialsOrPaths() {
        for (var origin : List.of("http://example.invalid", "https://user:password@example.invalid",
                "https://example.invalid/v1", "https://example.invalid?q=1",
                "https://example.invalid#fragment", "file:///tmp/irrelevant", "/relative")) {
            assertThatThrownBy(() -> channel("primary", Protocol.OPENAI, origin))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var origin : List.of("http://localhost:1234", "http://[::1]:1234")) {
            assertThat(channel("local", Protocol.OPENAI, origin)).isNotNull();
        }
    }

    @Test
    void invalidChannelFieldsAreRejectedBeforeNetworkAccess() {
        for (var id : List.of("", "with space", "x".repeat(65))) {
            assertThatThrownBy(() -> channel(id, Protocol.OPENAI, "https://example.invalid"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var key : List.of("", " ", "x".repeat(4097), "line\rbreak", "line\nbreak")) {
            assertThatThrownBy(() -> new UpstreamChannel("id", Protocol.OPENAI, URI.create("https://example.invalid"),
                    "model", key)).isInstanceOf(IllegalArgumentException.class);
        }
        for (var model : List.of("", " ", "x".repeat(129))) {
            assertThatThrownBy(() -> new UpstreamChannel("id", Protocol.OPENAI, URI.create("https://example.invalid"),
                    model, "test-upstream")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void routeSnapshotsAreImmutableAndBounded() {
        var channels = new ArrayList<>(List.of(channel("primary", Protocol.OPENAI, "https://example.invalid")));
        var route = new GatewayModel("logical", 32, channels);
        channels.clear();
        assertThat(route.channels()).hasSize(1);
        assertThatThrownBy(() -> route.channels().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new GatewayModel("", 1, route.channels())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayModel("x".repeat(129), 1, route.channels())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayModel("logical", 0, route.channels())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayModel("logical", 1_000_001, route.channels())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayModel("logical", 32, List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayModel("logical", 32, Collections.nCopies(17, route.channels().getFirst())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayModel("logical", 32, Collections.nCopies(2, route.channels().getFirst())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void timeoutsAndConnectionQueuesAreBounded() {
        var defaults = GatewayOptions.defaults();
        assertThat(defaults.firstTokenTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(defaults.idleTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(defaults.maxDuration()).isEqualTo(Duration.ofMinutes(5));
        assertThat(defaults.maxAttempts()).isEqualTo(3);
        assertThat(defaults.maxConnections()).isEqualTo(128);
        assertThat(defaults.pendingAcquireLimit()).isEqualTo(256);
        for (var timeout : List.of(Duration.ZERO, Duration.ofSeconds(-1))) {
            assertThatThrownBy(() -> new GatewayOptions(timeout, Duration.ofSeconds(1), Duration.ofSeconds(2), 1, 1, 1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var limits : List.of(new int[]{0, 1, 1}, new int[]{17, 1, 1}, new int[]{1, 0, 1},
                new int[]{1, 1025, 1}, new int[]{1, 1, 0}, new int[]{1, 1, 4097})) {
            assertThatThrownBy(() -> new GatewayOptions(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(2),
                    limits[0], limits[1], limits[2])).isInstanceOf(IllegalArgumentException.class);
        }
    }

    static UpstreamChannel channel(String id, Protocol protocol, String baseUrl) {
        return new UpstreamChannel(id, protocol, URI.create(baseUrl), "physical-model", "test-upstream");
    }
}
