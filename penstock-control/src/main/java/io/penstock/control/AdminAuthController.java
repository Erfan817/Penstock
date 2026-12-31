package io.penstock.control;

import static io.penstock.common.error.GatewayErrorCode.INVALID_REQUEST;
import static io.penstock.common.error.GatewayErrorCode.PAYLOAD_TOO_LARGE;
import static io.penstock.control.AdminAccessFilter.*;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import io.penstock.common.error.GatewayException;
import io.penstock.control.AdminSessionService.Session;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;

@RestController
@ConditionalOnProperty(prefix = "penstock.admin", name = "enabled", havingValue = "true")
@RequestMapping(value = BASE + "/auth", produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityScheme(name = "adminSession", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.COOKIE, paramName = COOKIE)
@ApiResponse(responseCode = "401", description = "Authentication required", content = @Content(schema = @Schema(implementation = Failure.class)))
@ApiResponse(responseCode = "403", description = "Permission denied", content = @Content(schema = @Schema(implementation = Failure.class)))
public final class AdminAuthController {
    private final AdminSessionService sessions;

    public AdminAuthController(AdminSessionService sessions) { this.sessions = sessions; }

    @Schema(requiredProperties = {"username", "password"}, additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
    record Login(@Schema(pattern = "^[A-Za-z0-9_.@-]{1,64}$") String username,
                 @Schema(minLength = 1, maxLength = 256, format = "password", accessMode = Schema.AccessMode.WRITE_ONLY) String password) {
        @Override public String toString() { return "Login[redacted]"; }
    }

    @Schema(requiredProperties = {"identity", "csrfToken", "expiresAt"})
    public record Current(AdminIdentity identity, String csrfToken, Instant expiresAt) {
        @Override public String toString() { return "Current[redacted]"; }
    }

    @Schema(requiredProperties = "loggedOut")
    public record LoggedOut(boolean loggedOut) {}

    @Schema(requiredProperties = {"code", "message", "data", "requestId"})
    public record Success<T>(String code, String message, T data, UUID requestId) {}

    @PostMapping("/login")
    @Operation(operationId = "adminLogin", parameters = @Parameter(in = ParameterIn.HEADER, name = CSRF,
            required = true, schema = @Schema(type = "string", allowableValues = "login")),
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json", schema = @Schema(implementation = Login.class))))
    @ApiResponse(responseCode = "200", description = "New session", useReturnTypeSchema = true,
            headers = @Header(name = "Set-Cookie", schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "400", description = "Invalid request", content = @Content(schema = @Schema(implementation = Failure.class)))
    @ApiResponse(responseCode = "413", description = "Body exceeds 4 KiB", content = @Content(schema = @Schema(implementation = Failure.class)))
    @ApiResponse(responseCode = "429", description = "Login throttled", headers = @Header(name = "Retry-After", schema = @Schema(type = "integer")),
            content = @Content(schema = @Schema(implementation = Failure.class)))
    @ApiResponse(responseCode = "503", description = "Capacity exhausted", content = @Content(schema = @Schema(implementation = Failure.class)))
    public Mono<Success<Current>> login(ServerWebExchange exchange) {
        var request = exchange.getRequest();
        var type = request.getHeaders().getContentType();
        if (type == null || !"application".equalsIgnoreCase(type.getType()) || !"json".equalsIgnoreCase(type.getSubtype())) {
            throw new GatewayException(INVALID_REQUEST);
        }
        // Bound before copying. Release each input exactly once, including the chunk crossing the limit.
        return request.getBody().map(buffer -> {
                    try {
                        if (buffer.readableByteCount() > 4096) { throw new GatewayException(PAYLOAD_TOO_LARGE); }
                        var chunk = new byte[buffer.readableByteCount()];
                        buffer.read(chunk);
                        return chunk;
                    } finally { DataBufferUtils.release(buffer); }
                }).collect(() -> java.nio.ByteBuffer.allocate(4096), (body, chunk) -> {
                    if (chunk.length > body.remaining()) { throw new GatewayException(PAYLOAD_TOO_LARGE); }
                    body.put(chunk);
                }).timeout(Duration.ofSeconds(30))
                .map(body -> parse(java.util.Arrays.copyOf(body.array(), body.position())))
                .onErrorMap(TimeoutException.class, e -> new GatewayException(INVALID_REQUEST))
                .flatMap(login -> sessions.login(login.username(), login.password(), cookie(exchange)))
                .map(session -> {
                    exchange.getAttributes().put(SESSION, session);
                    setCookie(exchange, session.id(), AdminSessionService.TTL);
                    return me(exchange);
                });
    }

    private static Login parse(byte[] body) {
        try {
            var fields = AdminAccounts.JSON.readTree(body);
            if (fields.size() == 2 && fields.path("username").isString() && fields.path("password").isString()) {
                var name = fields.get("username").asString();
                var password = fields.get("password").asString();
                if (AdminAccounts.NAME.matcher(name).matches() && !password.isBlank() && password.length() <= 256) {
                    return new Login(name, password);
                }
            }
        } catch (JacksonException ignored) { /* Never expose submitted content. */ }
        throw new GatewayException(INVALID_REQUEST);
    }

    @GetMapping("/me")
    @Operation(operationId = "adminMe", security = @SecurityRequirement(name = "adminSession"))
    @ApiResponse(responseCode = "200", description = "Current session", useReturnTypeSchema = true)
    public Success<Current> me(ServerWebExchange exchange) {
        Session session = exchange.getRequiredAttribute(SESSION);
        return success(exchange, new Current(session.identity(), session.csrf(), session.expiresAt()));
    }

    @PostMapping("/logout")
    @Operation(operationId = "adminLogout", security = @SecurityRequirement(name = "adminSession"),
            parameters = @Parameter(in = ParameterIn.HEADER, name = CSRF, required = true, schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "200", description = "Revoked session", useReturnTypeSchema = true,
            headers = @Header(name = "Set-Cookie", schema = @Schema(type = "string")))
    public Success<LoggedOut> logout(ServerWebExchange exchange) {
        sessions.logout(exchange.getRequiredAttribute(SESSION));
        setCookie(exchange, "", Duration.ZERO);
        return success(exchange, new LoggedOut(true));
    }

    private static void setCookie(ServerWebExchange exchange, String value, Duration age) {
        exchange.getResponse().addCookie(ResponseCookie.from(COOKIE, value).httpOnly(true).secure(true)
                .sameSite("Lax").path("/").maxAge(age).build());
    }

    private static <T> Success<T> success(ServerWebExchange exchange, T data) {
        return new Success<>("OK", "success", data, UUID.fromString(exchange.getResponse().getHeaders().getFirst("x-request-id")));
    }
}
