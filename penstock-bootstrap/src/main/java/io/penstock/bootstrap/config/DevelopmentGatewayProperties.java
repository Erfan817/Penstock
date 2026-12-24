package io.penstock.bootstrap.config;

import java.time.Duration;
import java.util.List;
import io.penstock.common.chat.Protocol;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Startup configuration for an opt-in, explicitly unbilled development gateway. */
@ConfigurationProperties("penstock.gateway")
public record DevelopmentGatewayProperties(
        @DefaultValue("") String accessKey,
        @DefaultValue("1024") int defaultMaxTokens,
        @DefaultValue("5s") Duration firstTokenTimeout,
        @DefaultValue("15s") Duration idleTimeout,
        @DefaultValue("300s") Duration maxDuration,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue("128") int maxConnections,
        @DefaultValue("256") int pendingAcquireLimit,
        List<Model> models) {
    public DevelopmentGatewayProperties {
        models = models == null ? List.of() : List.copyOf(models);
    }

    @Override public String toString() {
        return "DevelopmentGatewayProperties[modelCount=" + models.size() + "]";
    }

    public record Model(String name, @DefaultValue("1024") int maxOutputTokens, List<Channel> channels) {
        public Model { channels = channels == null ? List.of() : List.copyOf(channels); }
    }

    public record Channel(String id, Protocol protocol, String baseUrl, String physicalModel, String apiKey) {
        @Override public String toString() { return "Channel[protocol=" + protocol + "]"; }
    }
}
