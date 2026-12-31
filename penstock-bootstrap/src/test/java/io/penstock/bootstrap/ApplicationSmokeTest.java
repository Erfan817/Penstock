package io.penstock.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.reactive.server.WebTestClient;

/** M0 / FR-7 operational probes and fail-closed HTTP boundary. */
@org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.server.port=0")
class ApplicationSmokeTest {

    @LocalServerPort
    int applicationPort;

    @Value("${local.management.port}")
    int managementPort;

    WebTestClient application;
    WebTestClient management;

    @BeforeEach
    void clients() {
        application = client(applicationPort);
        management = client(managementPort);
    }

    @Test
    void probesReportUpWithoutLeakingDetails() {
        for (var path : new String[]{"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"}) {
            management.get().uri(path).exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.status").isEqualTo("UP")
                    .jsonPath("$.components").doesNotExist()
                    .jsonPath("$.details").doesNotExist();
        }
    }

    @Test
    void prometheusIsOnlyAvailableOnManagementListener() {
        assertThat(managementPort).isNotEqualTo(applicationPort);
        management.get().uri("/actuator/prometheus").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(body -> assertThat(body).contains("jvm_memory_used_bytes"));
        application.get().uri("/actuator/prometheus").exchange().expectStatus().is4xxClientError().expectBody().returnResult();
    }

    @Test
    void applicationAndSensitiveActuatorPathsAreDenied() {
        for (var client : new WebTestClient[]{application, management}) {
            for (var path : new String[]{"/admin/api/v1/channels", "/v1/models", "/actuator/env", "/actuator/configprops"}) {
                client.get().uri(path).exchange().expectStatus().is4xxClientError().expectBody().returnResult();
            }
            client.get().uri("/admin/api/v1/auth/me").exchange().expectStatus().is4xxClientError().expectBody().returnResult();
            client.post().uri("/admin/api/v1/auth/login").header("X-CSRF-Token", "login")
                    .bodyValue("{}").exchange().expectStatus().isForbidden().expectBody().returnResult();
            client.post().uri("/v1/chat/completions").bodyValue("{}")
                    .exchange().expectStatus().isForbidden().expectBody().returnResult();
        }
    }

    @Test
    void probesDoNotAllowWriteMethods() {
        for (var method : new HttpMethod[]{HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE}) {
            management.method(method).uri("/actuator/health").exchange().expectStatus().isForbidden().expectBody().returnResult();
        }
    }

    private static WebTestClient client(int port) {
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port)
                .responseTimeout(Duration.ofSeconds(10)).build();
    }
}
