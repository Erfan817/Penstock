package io.penstock.bootstrap.config;

import java.net.URI;
import java.util.List;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.protocol.ProtocolCodec;
import io.penstock.core.GatewayModel;
import io.penstock.core.GatewayOptions;
import io.penstock.core.HttpChatGateway;
import io.penstock.core.UpstreamChannel;
import io.penstock.core.http.ChatRoutes;
import io.penstock.core.http.GatewayHttpErrors;
import io.penstock.core.http.RequestMetadataFilter;
import io.penstock.governance.DevelopmentKeyVerifier;
import io.penstock.protocol.codec.AnthropicCodec;
import io.penstock.protocol.codec.OpenAiCodec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.AuthenticationWebFilter;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** Assembly only. Production billing and key management are not enabled by this configuration. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "penstock.gateway", name = "development-enabled", havingValue = "true")
@EnableConfigurationProperties(DevelopmentGatewayProperties.class)
public class DevelopmentGatewayConfiguration {
    @Bean ProtocolCodec openAiTextCodec() { return new OpenAiCodec(); }
    @Bean ProtocolCodec anthropicTextCodec() { return new AnthropicCodec(); }

    @Bean(destroyMethod = "close")
    HttpChatGateway developmentGateway(DevelopmentGatewayProperties settings, List<ProtocolCodec> codecs) {
        var models = settings.models().stream().map(model -> new GatewayModel(model.name(), model.maxOutputTokens(),
                model.channels().stream().map(channel -> new UpstreamChannel(channel.id(), channel.protocol(),
                        origin(channel.baseUrl()), channel.physicalModel(), channel.apiKey())).toList())).toList();
        return new HttpChatGateway(models, codecs, new GatewayOptions(settings.firstTokenTimeout(), settings.idleTimeout(),
                settings.maxDuration(), settings.maxAttempts(), settings.maxConnections(), settings.pendingAcquireLimit()));
    }

    @Bean GatewayHttpErrors gatewayHttpErrors(List<ProtocolCodec> codecs) { return new GatewayHttpErrors(codecs); }

    @Bean
    RouterFunction<ServerResponse> developmentChatRoutes(HttpChatGateway gateway, List<ProtocolCodec> codecs,
            GatewayHttpErrors errors, DevelopmentGatewayProperties settings) {
        return new ChatRoutes(gateway, codecs, errors, settings.defaultMaxTokens()).routes();
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    RequestMetadataFilter developmentRequestMetadata() { return new RequestMetadataFilter(); }

    @Bean
    @Order(-2)
    SecurityWebFilterChain developmentGatewaySecurity(ServerHttpSecurity http, DevelopmentGatewayProperties settings,
            GatewayHttpErrors errors) {
        var verifier = new DevelopmentKeyVerifier(settings.accessKey());
        ReactiveAuthenticationManager manager = authentication -> {
            var supplied = authentication.getCredentials();
            if (supplied instanceof String key && verifier.matches(key)) {
                return Mono.just(UsernamePasswordAuthenticationToken.authenticated("development", null,
                        List.of(new SimpleGrantedAuthority("ROLE_DEVELOPMENT"))));
            }
            return Mono.error(new BadCredentialsException("Invalid API key"));
        };
        var authentication = new AuthenticationWebFilter(manager);
        authentication.setSecurityContextRepository(NoOpServerSecurityContextRepository.getInstance());
        authentication.setServerAuthenticationConverter(exchange -> {
            boolean anthropic = exchange.getRequest().getPath().value().equals("/v1/messages");
            var values = exchange.getRequest().getHeaders().get(anthropic ? "x-api-key" : "Authorization");
            if (values == null || values.isEmpty()) { return Mono.empty(); }
            if (values.size() != 1) { return Mono.error(new BadCredentialsException("Invalid API key")); }
            String value = values.getFirst();
            if (!anthropic) {
                if (!value.regionMatches(true, 0, "Bearer ", 0, 7)) {
                    return Mono.error(new BadCredentialsException("Invalid API key"));
                }
                value = value.substring(7);
            }
            return Mono.just(UsernamePasswordAuthenticationToken.unauthenticated("development", value));
        });
        authentication.setAuthenticationFailureHandler((exchange, exception) ->
                errors.write(exchange.getExchange(), GatewayErrorCode.AUTHENTICATION_FAILED));
        return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/v1/models", "/v1/chat/completions", "/v1/messages"))
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .authorizeExchange(exchanges -> exchanges.anyExchange().authenticated())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((exchange, exception) -> errors.write(exchange, GatewayErrorCode.AUTHENTICATION_FAILED))
                        .accessDeniedHandler((exchange, exception) -> errors.write(exchange, GatewayErrorCode.PERMISSION_DENIED)))
                .addFilterAt(authentication, SecurityWebFiltersOrder.AUTHENTICATION).build();
    }

    private static URI origin(String value) {
        try { return URI.create(value); }
        catch (IllegalArgumentException exception) { throw new IllegalArgumentException("Invalid upstream origin"); }
    }
}
