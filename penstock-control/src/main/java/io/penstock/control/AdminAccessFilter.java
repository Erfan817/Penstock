package io.penstock.control;

import static io.penstock.common.error.GatewayErrorCode.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.control.AdminSessionService.Session;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** Complete allowlist for the admin chain. No security context or client role is trusted. */
public final class AdminAccessFilter implements WebFilter {
    public static final String BASE = "/admin/api/v1";
    static final String COOKIE = "__Host-penstock-admin";
    static final String CSRF = "X-CSRF-Token";
    static final String SESSION = Session.class.getName();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AdminSessionService sessions;
    private final String origin;
    private final List<Resource> resources;

    /** Register only explicit operations. The policy must authorize the actual target or throw. */
    public interface Resource {
        boolean matches(HttpMethod method, String path);
        /** A fixed audit label only, never raw request data. */
        default String operation(String path) { return "RESOURCE"; }
        void authorize(AdminIdentity identity);
    }

    public AdminAccessFilter(AdminSessionService sessions, String origin, List<Resource> resources) {
        URI uri;
        try { uri = URI.create(origin); }
        catch (IllegalArgumentException ignored) { throw new IllegalArgumentException("Invalid admin origin"); }
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || origin.endsWith(":")
                || !origin.equals("https://" + uri.getRawAuthority())) {
            throw new IllegalArgumentException("An HTTPS admin origin is required");
        }
        this.origin = origin;
        this.sessions = sessions;
        this.resources = List.copyOf(resources);
    }

    @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var response = exchange.getResponse();
        var headers = response.getHeaders();
        headers.setCacheControl("no-store");
        headers.remove("x-penstock-mode");
        var requestId = new UUID(((System.currentTimeMillis() & 0xffffffffffffL) << 16) | 0x7000 | RANDOM.nextInt(4096),
                (RANDOM.nextLong() & 0x3fffffffffffffffL) | Long.MIN_VALUE);
        headers.set("x-request-id", requestId.toString());
        if (!headers.containsHeader("traceparent")) {
            headers.set("traceparent", "00-" + requestId.toString().replace("-", "") + "-"
                    + HexFormat.of().toHexDigits(RANDOM.nextLong()) + "-01");
        }
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        var resource = resources.stream().filter(r -> r.matches(exchange.getRequest().getMethod(), path))
                .findFirst().orElse(null);
        String operation = switch (path) {
            case BASE + "/auth/login" -> "LOGIN";
            case BASE + "/auth/logout" -> "LOGOUT";
            case BASE + "/auth/me" -> "ME";
            default -> resource == null ? "RESOURCE" : resource.operation(path);
        };
        response.beforeCommit(() -> Mono.fromRunnable(() -> audit(exchange, operation, requestId)));
        return Mono.defer(() -> {
            check(exchange, path, resource);
            return chain.filter(exchange);
        }).onErrorResume(error -> {
            if (response.isCommitted()) { return Mono.error(error); }
            var code = switch (error) {
                case GatewayException e -> e.code();
                case org.springframework.http.InvalidMediaTypeException e -> INVALID_REQUEST;
                case org.springframework.web.server.NotAcceptableStatusException e -> INVALID_REQUEST;
                default -> INTERNAL_ERROR;
            };
            return reject(exchange, code, requestId);
        });
    }

    private void check(ServerWebExchange exchange, String path, @Nullable Resource resource) {
        var request = exchange.getRequest();
        var method = request.getMethod();
        var headers = request.getHeaders();
        boolean login = method == HttpMethod.POST && path.equals(BASE + "/auth/login");
        Session session = login ? null : sessions.require(cookie(exchange));
        if (session != null) { exchange.getAttributes().put(SESSION, session); }
        if (method != HttpMethod.GET) {
            if (headers.containsHeader("Origin") && !List.of(origin).equals(headers.get("Origin"))) {
                throw new GatewayException(PERMISSION_DENIED);
            }
            var tokens = headers.get(CSRF);
            String expected = session == null ? "login" : session.csrf();
            if (tokens == null || tokens.size() != 1 || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    tokens.getFirst().getBytes(StandardCharsets.UTF_8))) { throw new GatewayException(PERMISSION_DENIED); }
        }
        if (login || (method == HttpMethod.GET && path.equals(BASE + "/auth/me"))
                || (method == HttpMethod.POST && path.equals(BASE + "/auth/logout"))) { return; }
        if (session == null || resource == null) { throw new GatewayException(PERMISSION_DENIED); }
        resource.authorize(session.identity());
    }

    static @Nullable String cookie(ServerWebExchange exchange) {
        var cookies = exchange.getRequest().getCookies().get(COOKIE);
        return cookies == null || cookies.size() != 1 ? null : cookies.getFirst().getValue();
    }

    private static void audit(ServerWebExchange exchange, String operation, UUID requestId) {
        Session session = exchange.getAttribute(SESSION);
        var peer = exchange.getRequest().getRemoteAddress();
        var status = exchange.getResponse().getStatusCode();
        LoggerFactory.getLogger("admin.audit").atInfo().addKeyValue("operation", operation)
                .addKeyValue("actor", session == null ? null : session.identity().username())
                .addKeyValue("tenantId", session == null ? null : session.identity().tenantId())
                .addKeyValue("peer", peer == null ? null : peer.getHostString())
                .addKeyValue("requestId", requestId).addKeyValue("status", status == null ? 200 : status.value())
                .log("Admin access");
    }

    @Schema(requiredProperties = {"code", "message", "details", "requestId"})
    public record Failure(GatewayErrorCode code, String message, Map<String, String> details, UUID requestId) {}

    private static Mono<Void> reject(ServerWebExchange exchange, GatewayErrorCode code, UUID requestId) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatusCode.valueOf(code.httpStatus()));
        var headers = response.getHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-penstock-error-code", code.name());
        if (code == RPM_LIMIT_EXCEEDED) { headers.set("Retry-After", "900"); }
        String message = switch (code) {
            case AUTHENTICATION_FAILED -> "Authentication required";
            case PERMISSION_DENIED -> "Permission denied";
            default -> code.defaultMessage();
        };
        byte[] body = AdminAccounts.JSON.writeValueAsBytes(new Failure(code, message, Map.of(), requestId));
        headers.setContentLength(body.length);
        return response.writeWith(Mono.fromSupplier(() -> response.bufferFactory().wrap(body))
                .doOnDiscard(DataBuffer.class, DataBufferUtils::release));
    }
}
