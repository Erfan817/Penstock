package io.penstock.bootstrap.config;

import java.time.Clock;
import java.util.List;
import io.penstock.control.AdminAccessFilter;
import io.penstock.control.AdminSessionService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;

/** Only the admin chain uses the local session and synchronizer-token filter. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "penstock.admin", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(AdminSecurityConfiguration.Settings.class)
public class AdminSecurityConfiguration {
    @ConfigurationProperties("penstock.admin")
    record Settings(String origin, String accounts) {
        @Override public String toString() { return "Settings[redacted]"; }
    }

    @Bean Clock adminClock() { return Clock.systemUTC(); }

    @Bean(destroyMethod = "close")
    AdminSessionService adminSessions(Settings settings, Clock adminClock) {
        return new AdminSessionService(settings.accounts(), adminClock);
    }

    @Bean
    @Order(-3)
    SecurityWebFilterChain adminSecurity(ServerHttpSecurity http, Settings settings, AdminSessionService sessions,
            List<AdminAccessFilter.Resource> resources, Environment environment) {
        var adminPaths = ServerWebExchangeMatchers.pathMatchers(AdminAccessFilter.BASE + "/**");
        // Actuator's child context shares security filters, not business handlers.
        return http.securityMatcher(exchange -> {
                    var local = exchange.getRequest().getLocalAddress();
                    if (local == null || local.getPort() != environment.getProperty("local.server.port", Integer.class, -1)) {
                        return MatchResult.notMatch();
                    }
                    return adminPaths.matches(exchange);
                })
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .addFilterAt(new AdminAccessFilter(sessions, settings.origin(), resources), SecurityWebFiltersOrder.AUTHORIZATION)
                .build();
    }
}
