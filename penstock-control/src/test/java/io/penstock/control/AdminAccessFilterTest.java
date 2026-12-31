package io.penstock.control;

import static io.penstock.control.AdminAccessFilter.*;
import static io.penstock.control.AdminSessionServiceTest.*;
import static org.assertj.core.api.Assertions.*;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class AdminAccessFilterTest {
    private static final String ORIGIN = "https://console.example";
    private static final String LOGIN = BASE + "/auth/login";
    private final AdminSessionService sessions = new AdminSessionService(ACCOUNTS, Clock.systemUTC());
    private final AdminAuthController controller = new AdminAuthController(sessions);
    private final AdminAccessFilter filter = new AdminAccessFilter(sessions, ORIGIN, List.of(new Resource() {
        public boolean matches(HttpMethod method, String path) { return path.equals(BASE + "/global"); }
        public void authorize(AdminIdentity identity) { identity.requireGlobal(); }
    }));
    private final WebFilterChain unexpected = exchange -> Mono.error(new AssertionError("Not authorized"));

    @AfterEach void close() { sessions.close(); }

    @Test void lifecycle() {
        var login = MockServerWebExchange.from(MockServerHttpRequest.post(LOGIN).header(CSRF, "login").header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON).body(AdminAccounts.JSON.writeValueAsString(Map.of("username", "a", "password", SECRET))));
        StepVerifier.create(filter.filter(login, exchange -> controller.login(exchange).doOnNext(result -> {
            assertThat(result.data().identity().username()).isEqualTo("a");
            assertThat(result.toString()).doesNotContain(result.data().csrfToken(), SECRET);
        }).then(exchange.getResponse().setComplete()))).verifyComplete();
        var cookie = login.getResponse().getCookies().getFirst(COOKIE);
        var me = MockServerWebExchange.from(MockServerHttpRequest.get(BASE + "/auth/me").cookie(cookie));
        filter.filter(me, exchange -> exchange.getResponse().setComplete()).block();
        var token = controller.me(me).data().csrfToken();
        var logout = MockServerWebExchange.from(MockServerHttpRequest.post(BASE + "/auth/logout").cookie(cookie).header(CSRF, token));
        filter.filter(logout, exchange -> {
            assertThat(controller.logout(exchange).data().loggedOut()).isTrue();
            return exchange.getResponse().setComplete();
        }).block();
        assertThat(logout.getResponse().getCookies().getFirst(COOKIE).getMaxAge().isZero()).isTrue();
        reject(MockServerHttpRequest.get(BASE + "/auth/me").cookie(cookie).build(), HttpStatus.UNAUTHORIZED);
    }

    @Test void denyUntilExplicitlyAllowed() {
        assertThatIllegalArgumentException().isThrownBy(() -> new AdminAccessFilter(sessions, "http://example.org", List.of()));
        var owner = sessions.login("b", SECRET, null).block();
        var cookie = new HttpCookie(COOKIE, owner.id());
        reject(MockServerHttpRequest.post(BASE + "/auth/logout").cookie(cookie).build(), HttpStatus.FORBIDDEN);
        reject(MockServerHttpRequest.post(LOGIN).header(CSRF, "login").header("Origin", "null").build(), HttpStatus.FORBIDDEN);
        reject(MockServerHttpRequest.get(BASE + "/global").cookie(cookie).build(), HttpStatus.FORBIDDEN);
        reject(MockServerHttpRequest.get(BASE + "/unknown").cookie(cookie).build(), HttpStatus.FORBIDDEN);
        var admin = sessions.login("a", SECRET, null).block();
        var allowed = MockServerWebExchange.from(MockServerHttpRequest.get(BASE + "/global").cookie(new HttpCookie(COOKIE, admin.id())));
        filter.filter(allowed, exchange -> exchange.getResponse().setComplete()).block();
        assertThat(allowed.getResponse().getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(allowed.getResponse().getHeaders().containsHeader("x-penstock-error-code")).isFalse();
    }

    @Test void malformedOrOversizedCredentialsNeverEcho() {
        for (String input : List.of("{}", "{", "null", "", " ".repeat(4097), "{\"password\":false,\"username\":null}")) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.post(LOGIN).header(CSRF, "login")
                    .contentType(MediaType.APPLICATION_JSON).body(input));
            filter.filter(exchange, request -> controller.login(request).then()).block();
            assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(input.length() > 4096 ? 413 : 400);
        }
    }

    private void reject(MockServerHttpRequest request, HttpStatus status) {
        var exchange = MockServerWebExchange.from(request);
        StepVerifier.create(filter.filter(exchange, unexpected)).verifyComplete();
        var response = exchange.getResponse();
        assertThat(response.getStatusCode()).isEqualTo(status);
        var json = AdminAccounts.JSON.readTree(response.getBodyAsString().block());
        assertThat(json.get("requestId").asString()).isEqualTo(response.getHeaders().getFirst("x-request-id"));
        assertThat(json.get("code").asString()).isEqualTo(response.getHeaders().getFirst("x-penstock-error-code"));
    }
}
