package io.penstock.bootstrap;

import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockUser;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.reactive.server.WebTestClient;

/** Authorization must reject writes even with a valid CSRF token and authenticated user. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class AuthorizationBoundaryTest {

    @Autowired
    ApplicationContext context;

    WebTestClient client;

    @BeforeEach
    void client() {
        client = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity()).configureClient().build()
                .mutateWith(mockUser()).mutateWith(csrf());
    }

    @Test
    void authenticatedWritesWithValidCsrfRemainForbidden() {
        for (var path : new String[]{"/v1/chat/completions", "/admin/api/v1/channels", "/actuator/health"}) {
            for (var method : new HttpMethod[]{HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE}) {
                client.method(method).uri(path).exchange()
                        .expectStatus().isForbidden().expectBody().returnResult();
            }
        }
    }

    @Test
    void trailingSlashesCannotExpandOperationalAllowlist() {
        for (var path : new String[]{"/actuator/health/", "/actuator/health/liveness/",
                "/actuator/prometheus/", "/actuator/env/"}) {
            client.get().uri(path).exchange()
                    .expectStatus().isForbidden().expectBody().returnResult();
        }
    }

    @Test
    void authenticatedReadsCannotBypassDefaultDenial() {
        for (var path : new String[]{"/v1/models", "/admin/api/v1/channels", "/actuator/env"}) {
            client.get().uri(path).exchange()
                    .expectStatus().isForbidden().expectBody().returnResult();
        }
    }
}
