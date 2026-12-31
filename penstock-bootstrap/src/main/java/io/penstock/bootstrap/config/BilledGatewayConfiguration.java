package io.penstock.bootstrap.config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.penstock.common.chat.BilledChatCompletion;
import io.penstock.common.protocol.ProtocolCodec;
import io.penstock.core.GatewayOptions;
import io.penstock.core.HttpChatGateway;
import io.penstock.core.http.BilledChatRoutes;
import io.penstock.core.http.RequestMetadataFilter;
import io.penstock.governance.billing.BilledCompletionService;
import io.penstock.governance.billing.PostgresBillingLedger;
import io.penstock.governance.identity.PostgresVirtualKeyService;
import io.penstock.governance.ratelimit.RedisRateLimiter;
import io.penstock.protocol.codec.AnthropicCodec;
import io.penstock.protocol.codec.OpenAiCodec;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.postgresql.PostgresqlConnectionConfiguration;
import io.r2dbc.postgresql.PostgresqlConnectionFactory;
import io.r2dbc.postgresql.client.SSLMode;
import io.r2dbc.spi.Connection;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "penstock.gateway", name = "billed-enabled", havingValue = "true")
@EnableConfigurationProperties({DevelopmentGatewayProperties.class, BilledGatewayProperties.class})
class BilledGatewayConfiguration {
    private static final Duration CONNECT = Duration.ofSeconds(2);

    BilledGatewayConfiguration(Environment environment) {
        if (environment.getProperty("penstock.gateway.development-enabled", Boolean.class, false)) {
            throw new IllegalStateException("Billed and development gateways are mutually exclusive");
        }
        int port = environment.getProperty("server.port", Integer.class, 8080);
        if (port > 0 && port == environment.getProperty("management.server.port", Integer.class, 9090)) {
            throw new IllegalStateException("Billed gateway requires a separate management listener");
        }
    }

    @Bean ProtocolCodec billedOpenAiCodec() { return new OpenAiCodec(); }
    @Bean ProtocolCodec billedAnthropicCodec() { return new AnthropicCodec(); }

    @Bean(destroyMethod = "dispose")
    Scheduler billedCodecs() { return Schedulers.newBoundedElastic(2, 16, "penstock-billed-codecs"); }

    @Bean(destroyMethod = "close")
    HttpChatGateway billedTransport(DevelopmentGatewayProperties settings, List<ProtocolCodec> codecs) {
        var models = settings.models().stream().map(BilledGatewayProperties::fixedModel).toList();
        return new HttpChatGateway(models, codecs, new GatewayOptions(settings.firstTokenTimeout(), settings.idleTimeout(),
                settings.maxDuration(), 1, settings.maxConnections(), settings.pendingAcquireLimit()));
    }

    @Bean(destroyMethod = "dispose")
    ConnectionPool billedPool(BilledGatewayProperties billing) {
        var pg = billing.postgres();
        var driver = new PostgresqlConnectionFactory(PostgresqlConnectionConfiguration.builder()
                .host(pg.host()).port(pg.port()).database(billing.database()).username(pg.username()).password(pg.password())
                .sslMode(pg.tls() ? SSLMode.VERIFY_FULL : SSLMode.DISABLE).connectTimeout(CONNECT)
                .statementTimeout(Duration.ofSeconds(4)).lockWaitTimeout(CONNECT).preparedStatementCacheQueries(32).build());
        return new ConnectionPool(ConnectionPoolConfiguration.builder(driver).initialSize(0).maxSize(16)
                .customizer(pool -> pool.maxPendingAcquire(32)).acquireRetry(0).maxCreateConnectionTime(CONNECT)
                .maxAcquireTime(Duration.ofSeconds(3)).maxIdleTime(Duration.ofMinutes(5))
                .postAllocate(BilledGatewayConfiguration::checkRuntimeRole).build());
    }

    // Check on checkout, not just at startup: a missing evidence/settle grant must not allow dispatch.
    private static Mono<Void> checkRuntimeRole(Connection connection) {
        String sql = """
                SELECT NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls)
                  AND NOT pg_is_in_recovery() AND current_setting('fsync') = 'on' AND current_setting('full_page_writes') = 'on'
                  AND has_schema_privilege('billing','USAGE') AND has_schema_privilege('identity','USAGE')
                  AND NOT has_schema_privilege('billing','CREATE') AND NOT has_schema_privilege('identity','CREATE')
                  AND NOT EXISTS (SELECT FROM pg_class WHERE relnamespace IN ('billing'::regnamespace, 'identity'::regnamespace)
                      AND relkind = 'r' AND has_table_privilege(oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE'))
                  AND (SELECT count(*) = 6 AND bool_and(oid IN (
                      'identity.lookup_key(text)'::regprocedure,
                      'billing.prepare_invocation(uuid,uuid,uuid,uuid,bigint,text,text,text,text,text,bigint,bigint,bigint,bigint,integer)'::regprocedure,
                      'billing.dispatch_invocation(uuid,uuid,uuid)'::regprocedure,
                      'billing.abort_invocation(uuid,uuid,uuid)'::regprocedure,
                      'billing.record_usage(uuid,uuid,integer,bigint,bigint,boolean)'::regprocedure,
                      'billing.settle(uuid,uuid)'::regprocedure)) FROM pg_proc
                      WHERE pronamespace IN ('billing'::regnamespace, 'identity'::regnamespace) AND has_function_privilege(oid,'EXECUTE'))
                FROM pg_roles WHERE rolname = current_user
                """;
        return Mono.from(connection.createStatement(sql).execute())
                .flatMapMany(result -> result.map((row, metadata) -> Boolean.TRUE.equals(row.get(0, Boolean.class))))
                .single().filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(new IllegalStateException("Invalid billing runtime grants"))).then();
    }

    @Bean(destroyMethod = "shutdown")
    RedisClient billedRedisClient(BilledGatewayProperties billing) {
        var redis = billing.redis();
        var client = RedisClient.create(RedisURI.Builder.redis(redis.host(), redis.port()).withSsl(redis.tls())
                .withAuthentication(redis.username(), redis.password()).withTimeout(CONNECT).build());
        client.setOptions(ClientOptions.builder().socketOptions(SocketOptions.builder().connectTimeout(CONNECT).build())
                .autoReconnect(false).requestQueueSize(128)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS).build());
        return client;
    }

    @Bean(destroyMethod = "close")
    StatefulRedisConnection<String, String> billedRedisConnection(RedisClient client) {
        // Establish once on the application startup thread, never from an HTTP request.
        try { return client.connect(); }
        catch (RuntimeException failure) { throw new IllegalStateException("Billing limiter unavailable"); }
    }

    @Bean(destroyMethod = "close")
    BilledCompletionService billedService(DevelopmentGatewayProperties settings, BilledGatewayProperties billing,
            HttpChatGateway transport, ConnectionPool pool, StatefulRedisConnection<String, String> redis, Scheduler billedCodecs) {
        return new BilledCompletionService(pool, new PostgresVirtualKeyService(pool, billing.pepper().getBytes(StandardCharsets.UTF_8)),
                new PostgresBillingLedger(pool), billing.policies(), new RedisRateLimiter(redis),
                billing.routes(settings, transport, billedCodecs), settings.maxDuration());
    }

    @Bean BilledChatCompletion billedCompletion(BilledCompletionService service) {
        return (key, protocol, operation, request) -> JdkFlowAdapter.publisherToFlowPublisher(
                service.complete(key, protocol, operation, request));
    }

    @Bean RouterFunction<ServerResponse> billedRoutes(BilledChatCompletion completion, List<ProtocolCodec> codecs,
            DevelopmentGatewayProperties settings, Scheduler billedCodecs) {
        return new BilledChatRoutes(completion, codecs, settings.defaultMaxTokens(), billedCodecs).routes();
    }

    @Bean @Order(Ordered.HIGHEST_PRECEDENCE)
    RequestMetadataFilter billedMetadata() { return RequestMetadataFilter.billed(); }

    @Bean @Order(-2)
    SecurityWebFilterChain billedSecurity(ServerHttpSecurity http, Environment environment) {
        // Authentication requires the decoded model and is performed by the billed SPI, not by an admin session.
        return http.securityMatcher(exchange -> {
                    var request = exchange.getRequest();
                    var local = request.getLocalAddress();
                    var path = request.getPath().value();
                    return local != null && local.getPort() == environment.getProperty("local.server.port", Integer.class, -1)
                            && request.getMethod() == HttpMethod.POST
                            && (path.equals("/v1/chat/completions") || path.equals("/v1/messages"))
                            ? MatchResult.match() : MatchResult.notMatch();
                }).securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .authorizeExchange(exchanges -> exchanges.anyExchange().permitAll()).build();
    }
}
