package io.penstock.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import io.penstock.control.AdminAccessFilter;
import io.penstock.control.AdminIdentity;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.servers.Server;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Real Netty requests. Only this context has resource fixtures and an OpenAPI route. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0", "penstock.admin.enabled=true", "penstock.admin.origin=https://console.example",
        "penstock.gateway.development-enabled=true", "springdoc.writer-with-order-by-keys=true",
        "springdoc.paths-to-match=/admin/api/v1/auth/**,/admin/api/v1/logical-models,/admin/api/v1/logical-models/*,/admin/api/v1/channels,/admin/api/v1/channels/*"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminHttpTest {
    private static final String BASE = AdminAccessFilter.BASE;
    private static final String MODELS = BASE + "/logical-models";
    private static final String CHANNELS = BASE + "/channels";
    private static final String ACCESS = UUID.randomUUID().toString();
    private static final String KEY = UUID.randomUUID().toString();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final DisposableServer UPSTREAM = HttpServer.create().host("127.0.0.1").port(0)
            .handle((request, response) -> {
                CALLS.incrementAndGet();
                return response.status(500).send();
            }).bindNow();
    private static final String ORIGIN = "http://127.0.0.1:" + UPSTREAM.port();
    private static final String AUTH = BASE + "/auth/";
    private static final String COOKIE = "__Host-penstock-admin";
    private static final String CSRF = "X-CSRF-Token";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String HASH = new Argon2PasswordEncoder(16, 32, 1, 19456, 2).encode(PASSWORD);
    private static final Path SNAPSHOT = Path.of(System.getProperty("penstock.project-root"), "penstock-control", "openapi.json");

    @AfterAll static void stop() {
        UPSTREAM.disposeNow();
        assertThat(CALLS.get()).isZero();
    }

    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry registry) {
        registry.add("penstock.gateway.access-key", () -> ACCESS);
        for (int index : List.of(0, 1)) {
            String model = "penstock.gateway.models[" + index + "]";
            registry.add(model + ".name", () -> index == 0 ? "z-last" : "a/模型.v1");
            registry.add(model + ".max-output-tokens", () -> 512 + index);
            String channel = model + ".channels[0]";
            registry.add(channel + ".id", () -> "shared");
            registry.add(channel + ".protocol", () -> index == 0 ? "OPENAI" : "ANTHROPIC");
            registry.add(channel + ".physical-model", () -> "private-physical");
            registry.add(channel + ".api-key", () -> KEY);
            registry.add(channel + ".base-url", () -> ORIGIN);
        }
        registry.add("penstock.admin.accounts", () -> JSON.writeValueAsString(List.of(
                Map.of("username", "alice", "role", "ADMIN", "passwordHash", HASH),
                Map.of("username", "locked", "role", "ADMIN", "passwordHash", HASH),
                Map.of("username", "owner", "role", "TENANT_OWNER", "tenantId", TENANT, "passwordHash", HASH))));
    }

    @TestConfiguration(proxyBeanMethods = false)
    @OpenAPIDefinition(info = @Info(title = "Penstock admin", version = "v1"), servers = @Server(url = "/"))
    static class Fixtures {
        @Bean @Primary TestClock testClock() { return new TestClock(); }

        @Bean @Order(-4)
        SecurityWebFilterChain docsOnly(ServerHttpSecurity http) {
            return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/v3/api-docs"))
                    .authorizeExchange(rules -> rules.anyExchange().permitAll()).build();
        }

        @Bean RouterFunction<ServerResponse> resources() {
            return RouterFunctions.route().POST(BASE + "/fixture/{id}", req -> ServerResponse.ok().build()).build();
        }

        @Bean AdminAccessFilter.Resource global() { return policy("global", AdminIdentity::requireGlobal); }
        @Bean AdminAccessFilter.Resource own() { return policy("own", actor -> actor.requireTenant(TENANT)); }
        @Bean AdminAccessFilter.Resource other() { return policy("other", actor -> actor.requireTenant(OTHER)); }

        private AdminAccessFilter.Resource policy(String id, java.util.function.Consumer<AdminIdentity> check) {
            return new AdminAccessFilter.Resource() {
                public boolean matches(HttpMethod method, String path) {
                    return method == HttpMethod.POST && path.equals(BASE + "/fixture/" + id);
                }
                public void authorize(AdminIdentity identity) { check.accept(identity); }
            };
        }
    }

    static final class TestClock extends Clock {
        volatile Instant now = Instant.now();
        public Instant instant() { return now; }
        public ZoneOffset getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId zone) { return Clock.fixed(now, zone); }
    }

    @Autowired TestClock clock;
    @LocalServerPort int port;
    @org.springframework.beans.factory.annotation.Value("${local.management.port}") int managementPort;
    WebTestClient client;

    @BeforeEach void setup() {
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port)
                .responseTimeout(Duration.ofSeconds(20)).build();
    }

    @Test void openApiSnapshotAndWireContract() throws IOException {
        var spec = client.get().uri("/v3/api-docs").exchange().expectStatus().isOk().expectBody(JsonNode.class).returnResult().getResponseBody();
        var generated = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(spec).replace("\r\n", "\n") + "\n";
        Files.writeString(Path.of("target", "admin-openapi.json"), generated);
        assertThat(spec.get("paths").propertyNames()).containsExactlyInAnyOrder(AUTH + "login", AUTH + "logout", AUTH + "me",
                MODELS, MODELS + "/{id}", CHANNELS, CHANNELS + "/{id}");
        assertThat(spec.at("/components/securitySchemes/adminSession/name").asString()).isEqualTo(COOKIE);
        var paths = spec.get("paths");
        assertThat(paths.get(AUTH + "login").at("/post/parameters/0/name").asString()).isEqualTo(CSRF);
        assertThat(paths.get(AUTH + "logout").at("/post/security/0").has("adminSession")).isTrue();
        assertThat(paths.get(AUTH + "me").at("/get/security/0").has("adminSession")).isTrue();
        var login = login("owner", PASSWORD).expectStatus().isOk().expectBody(JsonNode.class).returnResult();
        String id = login.getResponseCookies().getFirst(COOKIE).getValue();
        var me = client.get().uri(AUTH + "me").cookie(COOKIE, id).exchange().expectStatus().isOk().expectBody(JsonNode.class).returnResult();
        var logout = client.post().uri(AUTH + "logout").cookie(COOKIE, id)
                .header(CSRF, me.getResponseBody().at("/data/csrfToken").asString()).exchange().expectStatus().isOk().expectBody(JsonNode.class).returnResult();
        var denied = client.get().uri(AUTH + "me").cookie(COOKIE, id).exchange().expectStatus().isUnauthorized().expectBody(JsonNode.class).returnResult();
        for (var result : List.of(login, me, logout, denied)) {
            var operation = paths.get(result.getUrl().getPath()).get(result.getMethod().name().toLowerCase(java.util.Locale.ROOT));
            var schema = operation.get("responses").get(String.valueOf(result.getStatus().value())).at("/content/application~1json/schema");
            assertShape(spec, schema, result.getResponseBody());
        }
        var admin = signedIn("alice");
        var owner = signedIn("owner");
        for (String path : List.of(MODELS, CHANNELS)) {
            var list = catalogContract(spec, path, get(admin, path), 200).path("data");
            assertThat(list.path("items").size()).isEqualTo(2);
            String detail = path + "/{id}";
            for (var item : list.path("items")) {
                var result = catalogContract(spec, detail, get(admin, path + "/" + item.get("id").asString()), 200);
                assertThat(result.path("data")).isEqualTo(item);
            }
            catalogContract(spec, path, get(admin, path + "?size=101"), 400);
            catalogContract(spec, detail, get(admin, path + "/unknown"), 404);
            for (String template : List.of(path, detail)) {
                String uri = template.replace("{id}", "unknown");
                catalogContract(spec, template, client.get().uri(uri).header("Authorization", "Bearer " + ACCESS).exchange(), 401);
                catalogContract(spec, template, get(owner, uri + "?role=ADMIN"), 403);
            }
        }
        assertThat(CALLS.get()).isZero();
        assertThat(JSON.readTree(Files.readString(SNAPSHOT))).isEqualTo(spec);
    }

    private WebTestClient.ResponseSpec get(Auth auth, String uri) {
        return client.get().uri(uri).cookie(COOKIE, auth.cookie().getValue()).header("X-Role", "ADMIN").exchange();
    }

    private JsonNode catalogContract(JsonNode spec, String template, WebTestClient.ResponseSpec response, int status) {
        var path = spec.path("paths").path(template);
        assertThat(path.propertyNames()).containsExactly("get");
        var op = path.get("get");
        assertThat(op.at("/security/0").has("adminSession")).isTrue();
        var result = response.expectStatus().isEqualTo(status).expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().doesNotExist("x-penstock-mode").expectBody(JsonNode.class).returnResult();
        var body = result.getResponseBody();
        assertShape(spec, op.path("responses").path(String.valueOf(status)).at("/content/application~1json/schema"), body);
        assertThat(body.get("requestId").asString()).isEqualTo(result.getResponseHeaders().getFirst("x-request-id"));
        if (status != 200) {
            assertThat(body.get("code").asString()).isEqualTo(result.getResponseHeaders().getFirst("x-penstock-error-code"));
            assertThat(body.get("details").size()).isZero();
        }
        assertThat(body.toString()).doesNotContain(KEY, ORIGIN, ACCESS, PASSWORD, HASH, "private-physical", "unknown");
        return body;
    }

    private static void assertShape(JsonNode spec, JsonNode schema, JsonNode body) {
        if (schema.has("$ref")) { schema = spec.at(schema.get("$ref").asString().substring(1)); }
        assertThat(schema.isMissingNode()).isFalse();
        if (body.isObject()) {
            for (var field : schema.path("required")) { assertThat(body.has(field.asString())).isTrue(); }
            for (String key : body.propertyNames()) {
                assertShape(spec, schema.path("properties").path(key), body.get(key));
            }
        } else if (body.isArray()) {
            assertThat(schema.path("type").asString()).isEqualTo("array");
            for (var item : body) { assertShape(spec, schema.path("items"), item); }
        } else if (body.isIntegralNumber()) {
            assertThat(schema.path("type").asString()).isEqualTo("integer");
        } else if (body.isBoolean()) {
            assertThat(schema.path("type").asString()).isEqualTo("boolean");
        } else {
            assertThat(schema.path("type").asString()).isEqualTo("string");
            if (schema.has("enum")) { assertThat(schema.get("enum").values()).contains(body); }
        }
    }

    @Test void startupProjectionIsAddressableReadOnlyAndLocalToBusinessPort() {
        var admin = signedIn("alice");
        var models = get(admin, MODELS + "?name=a/&size=1").expectStatus().isOk().expectBody(JsonNode.class)
                .returnResult().getResponseBody().get("data");
        assertThat(models.path("total").asInt()).isOne();
        var first = models.at("/items/0");
        assertThat(first.propertyNames()).containsExactlyInAnyOrder("id", "name", "maxOutputTokens", "channelCount");
        assertThat(first.get("name").asString()).isEqualTo("a/模型.v1");
        assertThat(first.get("maxOutputTokens").asInt()).isEqualTo(513);
        assertThat(first.get("channelCount").asInt()).isOne();
        String id = first.get("id").asString();
        var channel = get(admin, CHANNELS + "?logicalModelId=" + id + "&protocol=ANTHROPIC").expectStatus().isOk()
                .expectBody(JsonNode.class).returnResult().getResponseBody().at("/data/items/0");
        assertThat(channel.propertyNames()).containsExactlyInAnyOrder("id", "logicalModelId", "logicalModelName", "channelId", "protocol");
        assertThat(channel.get("logicalModelName").asString()).isEqualTo("a/模型.v1");
        assertThat(channel.get("logicalModelId").asString()).isEqualTo(id);
        assertThat(channel.get("channelId").asString()).isEqualTo("shared");
        assertThat(channel.get("protocol").asString()).isEqualTo("ANTHROPIC");
        get(admin, CHANNELS + "?logicalModelId=" + id + "&protocol=OPENAI").expectStatus().isOk().expectBody()
                .jsonPath("$.data.total").isEqualTo(0);
        get(admin, CHANNELS + "?size=1&page=2").expectStatus().isOk().expectBody().jsonPath("$.data.total").isEqualTo(2)
                .jsonPath("$.data.items.length()").isEqualTo(1).jsonPath("$.data.items[0].logicalModelName").isEqualTo("z-last")
                .jsonPath("$.data.items[0].channelId").isEqualTo("shared");
        for (String path : List.of(MODELS, CHANNELS, MODELS + "/" + id, CHANNELS + "/" + channel.get("id").asString())) {
            get(admin, "http://127.0.0.1:" + managementPort + path).expectStatus().is4xxClientError().expectBody().returnResult();
            for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE)) {
                denied(client.method(method).uri(path).cookie(COOKIE, admin.cookie().getValue()).header(CSRF, admin.csrf()).exchange());
            }
        }
        denied(get(admin, MODELS + "/" + id + "/preview"));
        denied(client.post().uri(CHANNELS + "/shared/test").cookie(COOKIE, admin.cookie().getValue()).header(CSRF, admin.csrf()).exchange());
        assertThat(CALLS.get()).isZero();
    }

    @Test void cookieCsrfRotationLogoutAndExpiry() {
        var login = signedIn("alice");
        var cookie = login.cookie();
        assertThat(cookie.isHttpOnly() && cookie.isSecure()).isTrue();
        assertThat(cookie.getSameSite()).isEqualTo("Lax");
        assertThat(cookie.getPath()).isEqualTo("/");
        assertThat(cookie.getMaxAge()).isEqualTo(Duration.ofMinutes(30));
        assertThat(cookie.getDomain()).isNull();
        String id = cookie.getValue();
        client.get().uri(AUTH + "me").cookie(COOKIE, id).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.data.identity.role").isEqualTo("ADMIN").jsonPath("$.data.identity.tenantId").doesNotExist()
                .jsonPath("$.data.csrfToken").isEqualTo(login.csrf());
        denied(client.post().uri(AUTH + "logout").cookie(COOKIE, id).exchange());
        denied(client.post().uri(AUTH + "logout").cookie(COOKIE, id).header(CSRF, signedIn("owner").csrf()).exchange());
        denied(client.post().uri(AUTH + "logout").cookie(COOKIE, id).header(CSRF, login.csrf()).header("Origin", "https://other.example").exchange());
        var rotated = client.post().uri(AUTH + "login").cookie(COOKIE, id).header(CSRF, "login")
                .bodyValue(Map.of("username", "alice", "password", PASSWORD)).exchange().expectStatus().isOk().expectBody(JsonNode.class).returnResult();
        String newId = rotated.getResponseCookies().getFirst(COOKIE).getValue();
        assertThat(newId).isNotEqualTo(id);
        unauthorized(client.get().uri(AUTH + "me").cookie(COOKIE, id).exchange());
        client.post().uri(AUTH + "logout").cookie(COOKIE, newId).header(CSRF, rotated.getResponseBody().at("/data/csrfToken").asString())
                .exchange().expectStatus().isOk().expectCookie().maxAge(COOKIE, Duration.ZERO).expectBody().jsonPath("$.data.loggedOut").isEqualTo(true);
        unauthorized(client.get().uri(AUTH + "me").cookie(COOKIE, newId).exchange());
        var expiring = signedIn("alice");
        clock.now = clock.now.plusSeconds(1800);
        unauthorized(client.get().uri(AUTH + "me").cookie(COOKIE, expiring.cookie().getValue()).exchange());
    }

    @Test void managementListenerDoesNotServeAdminLogin() {
        client.post().uri("http://127.0.0.1:" + managementPort + AUTH + "login").header(CSRF, "login")
                .bodyValue(Map.of("username", "alice", "password", PASSWORD)).exchange()
                .expectStatus().is4xxClientError().expectCookie().doesNotExist(COOKIE).expectBody().returnResult();
    }

    @Test void lockAndRelease() {
        for (int i = 0; i < 4; i++) { unauthorized(login("locked", UUID.randomUUID().toString())); }
        login("locked", UUID.randomUUID().toString()).expectStatus().isEqualTo(429).expectHeader().exists("Retry-After").expectBody().returnResult();
        login("locked", PASSWORD).expectStatus().isEqualTo(429).expectBody().returnResult();
        clock.now = clock.now.plusSeconds(900);
        signedIn("locked");
    }

    @Test void auditContainsServerIdentityButNoSecrets() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("admin.audit");
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var auth = signedIn("owner");
            denied(resource(auth, "global"));
            String submitted = UUID.randomUUID().toString();
            unauthorized(login(submitted, PASSWORD));
            denied(get(auth, CHANNELS + "/" + submitted));
            var admin = signedIn("alice");
            get(admin, MODELS + "?name=" + submitted).expectStatus().isOk().expectBody().returnResult();
            get(admin, CHANNELS + "/" + submitted).expectStatus().isNotFound().expectBody().jsonPath("$.code").isEqualTo("RESOURCE_NOT_FOUND");
            var fields = events.list.stream().map(event -> event.getKeyValuePairs().toString()).toList();
            assertThat(fields).hasSize(7);
            assertThat(fields.getFirst()).contains("LOGIN", "owner", TENANT.toString(), "requestId");
            assertThat(fields.get(1)).contains("403", "owner");
            assertThat(fields.get(3)).contains("GET_CHANNEL", "403", "owner");
            assertThat(fields.get(5)).contains("LIST_LOGICAL_MODELS", "200", "alice");
            assertThat(fields.get(6)).contains("GET_CHANNEL", "404", "alice");
            assertThat(fields.toString()).doesNotContain(PASSWORD, HASH, auth.cookie().getValue(), auth.csrf(), submitted,
                    KEY, ACCESS, ORIGIN, "private-physical", admin.cookie().getValue(), admin.csrf());
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test void allowOnlyAuthorizedResources() {
        unauthorized(client.get().uri(AUTH + "me").header("Authorization", "Bearer " + UUID.randomUUID()).exchange());
        unauthorized(client.post().uri(AUTH + "logout").exchange());
        unauthorized(client.post().uri(BASE + "/fixture/global").exchange());
        var owner = signedIn("owner");
        var admin = signedIn("alice");
        for (String target : List.of("own", "other", "global")) { resource(admin, target).expectStatus().isOk(); }
        resource(owner, "own").expectStatus().isOk();
        denied(resource(owner, "global"));
        denied(resource(owner, "other"));
        denied(resource(admin, "unknown"));
        denied(client.post().uri(BASE + "/fixture/own").cookie(COOKIE, owner.cookie().getValue()).exchange());
    }

    @Test void rejectInvalidRequests() {
        denied(client.post().uri(AUTH + "login").bodyValue(Map.of("username", "alice", "password", PASSWORD)).exchange());
        denied(client.post().uri(AUTH + "login").header(CSRF, "login").header("Origin", "https://other.example").exchange());
        client.post().uri(AUTH + "login").header(CSRF, "login").bodyValue("{}").exchange().expectStatus().isBadRequest().expectBody().returnResult();
        for (String body : List.of("{", "{}", "{\"username\":0,\"password\":1}", "{\"username\":\"alice\",\"password\":\"\"}",
                "{\"username\":\"a\",\"username\":\"b\"}", "{\"username\":\"a\",\"password\":1,\"role\":\"ADMIN\"}")) {
            client.post().uri(AUTH + "login").header(CSRF, "login").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                    .exchange().expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("INVALID_REQUEST");
        }
        client.post().uri(AUTH + "login").header(CSRF, "login").contentType(MediaType.APPLICATION_JSON).bodyValue(" ".repeat(4097))
                .exchange().expectStatus().isEqualTo(413).expectBody().returnResult();
    }

    private record Auth(ResponseCookie cookie, String csrf) {}

    private Auth signedIn(String name) {
        var result = login(name, PASSWORD).expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().exists("traceparent").expectBody(JsonNode.class).returnResult();
        var json = result.getResponseBody();
        var cookie = result.getResponseCookies().getFirst(COOKIE);
        assertThat(json.get("requestId").asString()).isEqualTo(result.getResponseHeaders().getFirst("x-request-id"));
        assertThat(json.get("code").asString()).isEqualTo("OK");
        assertThat(json.toString()).doesNotContain(HASH, PASSWORD, cookie.getValue());
        assertThat(json.at("/data/identity/username").asString()).isEqualTo(name);
        return new Auth(cookie, json.at("/data/csrfToken").asString());
    }

    private WebTestClient.ResponseSpec login(String username, String password) {
        return client.post().uri(AUTH + "login").header(CSRF, "login").header("Origin", "https://console.example")
                .bodyValue(Map.of("username", username, "password", password)).exchange();
    }

    private WebTestClient.ResponseSpec resource(Auth auth, String target) {
        return client.post().uri(BASE + "/fixture/" + target + "?role=ADMIN").cookie(COOKIE, auth.cookie().getValue())
                .header(CSRF, auth.csrf()).header("X-Role", "ADMIN").header("X-Tenant-Id", OTHER.toString()).exchange();
    }

    private void unauthorized(WebTestClient.ResponseSpec result) {
        result.expectStatus().isUnauthorized().expectBody().jsonPath("$.code").isEqualTo("AUTHENTICATION_FAILED");
    }

    private void denied(WebTestClient.ResponseSpec result) {
        result.expectStatus().isForbidden().expectBody().jsonPath("$.code").isEqualTo("PERMISSION_DENIED");
    }
}
