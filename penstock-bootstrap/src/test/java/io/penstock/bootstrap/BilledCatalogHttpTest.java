package io.penstock.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.reactive.RedisReactiveCommands;
import io.penstock.bootstrap.config.DevelopmentGatewayProperties;
import io.penstock.core.HttpChatGateway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.json.JsonMapper;

/** Real HTTP and security chains; catalog projection must not need live storage or an upstream. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0", "penstock.admin.enabled=true", "penstock.admin.origin=https://console.example",
        "penstock.gateway.billed-enabled=true",
        "penstock.billing.prices[0].model=billed-only", "penstock.billing.prices[0].channel-id=fixed",
        "penstock.billing.prices[0].version=private-price", "penstock.billing.prices[0].input-token-limit=100",
        "penstock.billing.prices[0].input-price=1", "penstock.billing.prices[0].output-price=2",
        "penstock.billing.database=test", "penstock.billing.postgres.host=127.0.0.1", "penstock.billing.postgres.port=1",
        "penstock.billing.postgres.username=test", "penstock.billing.redis.host=127.0.0.1",
        "penstock.billing.redis.port=1", "penstock.billing.redis.username=test"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BilledCatalogHttpTest {
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String KEY = UUID.randomUUID().toString();
    private static final String COOKIE = "__Host-penstock-admin";
    @LocalServerPort int port;
    @Value("${local.management.port}") int metrics;
    @Autowired ApplicationContext context;
    @TestBean(enforceOverride = true) StatefulRedisConnection<String, String> billedRedisConnection;

    @SuppressWarnings("unchecked")
    static StatefulRedisConnection<String, String> billedRedisConnection() {
        StatefulRedisConnection<String, String> connection = mock(StatefulRedisConnection.class);
        when(connection.getOptions()).thenReturn(ClientOptions.builder().requestQueueSize(16).autoReconnect(false)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS).build());
        when(connection.reactive()).thenReturn(mock(RedisReactiveCommands.class));
        return connection;
    }

    @DynamicPropertySource static void settings(DynamicPropertyRegistry registry) {
        var hash = new Argon2PasswordEncoder(16, 32, 1, 19456, 2).encode(PASSWORD);
        registry.add("penstock.admin.accounts", () -> JsonMapper.builder().build().writeValueAsString(List.of(
                Map.of("username", "testadmin", "role", "ADMIN", "passwordHash", hash))));
        registry.add("penstock.gateway.models[0].name", () -> "billed-only");
        String prefix = "penstock.gateway.models[0].channels[0].";
        registry.add(prefix + "api-key", () -> KEY);
        registry.add(prefix + "id", () -> "fixed");
        registry.add(prefix + "protocol", () -> "OPENAI");
        registry.add(prefix + "physical-model", () -> "private-target");
        registry.add(prefix + "base-url", () -> "http://127.0.0.1:1");
        registry.add("penstock.billing.limits[0].rpm", () -> 1);
        registry.add("penstock.billing.limits[0].tpm", () -> 10000);
        for (String name : List.of("pepper", "postgres.password", "redis.password", "limits[0].tenant-id", "limits[0].key-id")) {
            String value = UUID.randomUUID().toString();
            registry.add("penstock.billing." + name, () -> value);
        }
    }

    @Test void singleSnapshotFeedsCatalogButAdminCookieCannotBill() {
        assertThat(context.getBeansOfType(DevelopmentGatewayProperties.class)).hasSize(1);
        assertThat(context.getBean(HttpChatGateway.class).models()).containsExactly("billed-only");
        var client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
        var login = client.post().uri("/admin/api/v1/auth/login").header("Origin", "https://console.example")
                .header("X-CSRF-Token", "login").bodyValue(Map.of("username", "testadmin", "password", PASSWORD))
                .exchange().expectStatus().isOk().expectBody().returnResult();
        String cookie = login.getResponseCookies().getFirst(COOKIE).getValue();
        client.get().uri("/admin/api/v1/channels").cookie(COOKIE, cookie).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.data.total").isEqualTo(1)
                .jsonPath("$.data.items[0].logicalModelName").isEqualTo("billed-only")
                .jsonPath("$.data.items[0].channelId").isEqualTo("fixed")
                .consumeWith(result -> assertThat(new String(result.getResponseBody(), java.nio.charset.StandardCharsets.UTF_8))
                        .doesNotContain(KEY, "private-target", "private-price", "127.0.0.1"));
        client.post().uri("/v1/messages").cookie(COOKIE, cookie).header("Idempotency-Key", UUID.randomUUID().toString())
                .exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("x-penstock-error-code", "AUTHENTICATION_FAILED")
                .expectBody().returnResult();
        var management = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + metrics).build();
        management.get().uri("/admin/api/v1/channels").cookie(COOKIE, cookie).exchange().expectStatus().isUnauthorized()
                .expectBody().returnResult();
        management.post().uri("/v1/messages").cookie(COOKIE, cookie).exchange().expectStatus().isForbidden()
                .expectBody().returnResult();
    }
}
