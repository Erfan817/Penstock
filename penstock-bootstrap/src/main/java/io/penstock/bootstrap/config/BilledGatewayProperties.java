package io.penstock.bootstrap.config;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import io.penstock.core.GatewayModel;
import io.penstock.core.HttpChatGateway;
import io.penstock.core.UpstreamChannel;
import io.penstock.governance.billing.CompletionBillingRoute;
import io.penstock.governance.ratelimit.KeyRatePolicies;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import reactor.core.scheduler.Scheduler;

/** Billing metadata joins the existing gateway snapshot by exact model and channel ID. */
@ConfigurationProperties("penstock.billing")
record BilledGatewayProperties(String pepper, String database, Store postgres, Store redis, List<Price> prices, List<Limit> limits) {
    BilledGatewayProperties {
        if (database == null || database.isBlank() || pepper == null || pepper.isBlank() || pepper.getBytes(StandardCharsets.UTF_8).length < 32
                || pepper.getBytes(StandardCharsets.UTF_8).length > 1024 || postgres == null || redis == null
                || prices == null || prices.isEmpty() || prices.size() > 128 || limits == null || limits.isEmpty()
                || limits.size() > KeyRatePolicies.MAX_ENTRIES) {
            throw new IllegalArgumentException("Invalid billing configuration");
        }
        prices = List.copyOf(prices);
        limits = List.copyOf(limits);
    }

    record Store(String host, int port, String username, String password, @DefaultValue("true") boolean tls) {
        Store {
            if (host == null || !host.matches("[A-Za-z0-9.-]{1,253}") || port < 1 || port > 65535
                    || username == null || username.isBlank() || password == null || password.isBlank()
                    || (!tls && !host.equals("127.0.0.1"))) {
                throw new IllegalArgumentException("Invalid billing store configuration");
            }
        }
        @Override public String toString() { return "Store[redacted]"; }
    }

    record Price(String model, String channelId, String version, long inputTokenLimit, Long inputPrice, Long outputPrice) {
        Price {
            if (model == null || channelId == null || version == null || inputTokenLimit < 1
                    || inputPrice == null || outputPrice == null) {
                throw new IllegalArgumentException("Incomplete billed price");
            }
        }
    }

    record Limit(UUID tenantId, UUID keyId, Long rpm, Long tpm) {
        Limit {
            if (tenantId == null || keyId == null || rpm == null || tpm == null) {
                throw new IllegalArgumentException("Incomplete billed limit");
            }
        }
    }

    KeyRatePolicies policies() {
        return new KeyRatePolicies(limits.stream().map(limit -> new KeyRatePolicies.Policy(
                limit.tenantId(), limit.keyId(), limit.rpm(), limit.tpm())).toList());
    }

    List<CompletionBillingRoute> routes(DevelopmentGatewayProperties settings, HttpChatGateway gateway, Scheduler scheduler) {
        if (settings.models().size() != prices.size()) { throw new IllegalArgumentException("Invalid billed price count"); }
        return settings.models().stream().map(model -> {
            String channel = model.channels().getFirst().id();
            var price = prices.stream().filter(p -> p.model().equals(model.name()) && p.channelId().equals(channel))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Missing fixed channel price"));
            return new CompletionBillingRoute(model.name(), channel, price.version(), price.inputTokenLimit(),
                    model.maxOutputTokens(), price.inputPrice(), price.outputPrice(), gateway.singleAttempt(model.name(), channel, scheduler));
        }).toList();
    }

    static GatewayModel fixedModel(DevelopmentGatewayProperties.Model model) {
        if (model.channels().size() != 1) { throw new IllegalArgumentException("Exactly one billed channel is required"); }
        var channel = model.channels().getFirst();
        URI origin;
        try { origin = URI.create(channel.baseUrl()); }
        catch (IllegalArgumentException exception) { throw new IllegalArgumentException("Invalid billed upstream origin"); }
        return new GatewayModel(model.name(), model.maxOutputTokens(), List.of(new UpstreamChannel(channel.id(),
                channel.protocol(), origin, channel.physicalModel(), channel.apiKey())));
    }

    @Override public String toString() { return "BilledGatewayProperties[redacted]"; }
}
