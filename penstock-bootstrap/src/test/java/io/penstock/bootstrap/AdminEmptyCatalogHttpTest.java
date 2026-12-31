package io.penstock.bootstrap;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.penstock.control.AdminAccessFilter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0", "penstock.admin.enabled=true", "penstock.admin.origin=https://console.example",
        "penstock.gateway.development-enabled=false", "penstock.gateway.models[0].name=dormant"})
class AdminEmptyCatalogHttpTest {
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String COOKIE = "__Host-penstock-admin";

    @DynamicPropertySource
    static void accounts(DynamicPropertyRegistry registry) {
        String hash = new Argon2PasswordEncoder(16, 32, 1, 19456, 2).encode(PASSWORD);
        registry.add("penstock.admin.accounts", () -> JsonMapper.builder().build().writeValueAsString(List.of(
                Map.of("username", "admin", "role", "ADMIN", "passwordHash", hash))));
    }

    @Test void dormantPropertiesDoNotEnableOrPopulateCatalog(@LocalServerPort int port) {
        var client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port + AdminAccessFilter.BASE).build();
        String session = client.post().uri("/auth/login").header("X-CSRF-Token", "login")
                .bodyValue(Map.of("username", "admin", "password", PASSWORD)).exchange().expectStatus().isOk()
                .expectBody().returnResult().getResponseCookies().getFirst(COOKIE).getValue();
        for (String path : List.of("/logical-models", "/channels")) {
            client.get().uri(path).cookie(COOKIE, session).exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.data.items").isEmpty().jsonPath("$.data.total").isEqualTo(0)
                    .jsonPath("$.data.size").isEqualTo(20).jsonPath("$.data.page").isEqualTo(1);
            client.get().uri(path + "/missing").cookie(COOKIE, session).exchange().expectStatus().isNotFound()
                    .expectBody().jsonPath("$.code").isEqualTo("RESOURCE_NOT_FOUND");
        }
    }
}
