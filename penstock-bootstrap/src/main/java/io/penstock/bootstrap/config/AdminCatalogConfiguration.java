package io.penstock.bootstrap.config;

import java.util.List;
import java.util.Optional;
import io.penstock.control.AdminCatalog;
import io.penstock.control.AdminCatalog.ChannelSpec;
import io.penstock.control.AdminCatalog.ModelSpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Only an enabled gateway contributes a properties bean. Never bind dormant configuration here. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "penstock.admin", name = "enabled", havingValue = "true")
public class AdminCatalogConfiguration {
    @Bean
    AdminCatalog adminCatalog(Optional<DevelopmentGatewayProperties> gateway) {
        var models = gateway.map(DevelopmentGatewayProperties::models).orElse(List.of());
        return new AdminCatalog(models.stream().map(model -> new ModelSpec(model.name(), model.maxOutputTokens(),
                model.channels().stream().map(channel -> new ChannelSpec(channel.id(), channel.protocol())).toList()
        )).toList());
    }
}
