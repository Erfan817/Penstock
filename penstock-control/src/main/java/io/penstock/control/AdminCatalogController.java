package io.penstock.control;

import static io.penstock.control.AdminAccessFilter.BASE;
import static io.penstock.control.AdminAuthController.success;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import io.penstock.control.AdminAccessFilter.Failure;
import io.penstock.control.AdminAuthController.Success;
import io.penstock.control.AdminCatalog.Channel;
import io.penstock.control.AdminCatalog.LogicalModel;
import io.penstock.control.AdminCatalog.Page;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

@RestController
@ConditionalOnProperty(prefix = "penstock.admin", name = "enabled", havingValue = "true")
@RequestMapping(value = BASE, produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityRequirement(name = "adminSession")
@ApiResponse(responseCode = "400", description = "Invalid query", content = @Content(schema = @Schema(implementation = Failure.class)))
@ApiResponse(responseCode = "401", description = "Authentication required", content = @Content(schema = @Schema(implementation = Failure.class)))
@ApiResponse(responseCode = "403", description = "ADMIN required", content = @Content(schema = @Schema(implementation = Failure.class)))
public final class AdminCatalogController implements AdminAccessFilter.Resource {
    private static final String MODELS = "/logical-models";
    private static final String CHANNELS = "/channels";
    private static final Pattern READ = Pattern.compile(BASE + "(?:" + MODELS + "|" + CHANNELS + ")(?:/[A-Za-z0-9_.~-]+)?");
    private final AdminCatalog catalog;

    public AdminCatalogController(AdminCatalog catalog) { this.catalog = catalog; }

    @Override public boolean matches(HttpMethod method, String path) {
        return method == HttpMethod.GET && READ.matcher(path).matches();
    }

    @Override public String operation(String path) {
        return switch (path) {
            case BASE + MODELS -> "LIST_LOGICAL_MODELS";
            case BASE + CHANNELS -> "LIST_CHANNELS";
            default -> path.startsWith(BASE + MODELS + "/") ? "GET_LOGICAL_MODEL" : "GET_CHANNEL";
        };
    }

    @Override public void authorize(AdminIdentity identity) { identity.requireGlobal(); }

    @GetMapping(MODELS)
    @Operation(operationId = "adminLogicalModels", summary = "List startup models by name (ADMIN only)", parameters = {
            @Parameter(in = ParameterIn.QUERY, name = "page", schema = @Schema(type = "integer", minimum = "1", maximum = "2147483647", defaultValue = "1")),
            @Parameter(in = ParameterIn.QUERY, name = "size", schema = @Schema(type = "integer", minimum = "1", maximum = "100", defaultValue = "20")),
            @Parameter(in = ParameterIn.QUERY, name = "name", description = "Case-sensitive substring", schema = @Schema(type = "string", minLength = 1, maxLength = 128))})
    @ApiResponse(responseCode = "200", description = "Filtered startup models", useReturnTypeSchema = true)
    public Success<Page<LogicalModel>> models(ServerWebExchange exchange) {
        return success(exchange, catalog.models(exchange.getRequest().getQueryParams()));
    }

    @GetMapping(MODELS + "/{id}")
    @Operation(operationId = "adminLogicalModel", summary = "Get one startup model by catalog ID (ADMIN only)")
    @ApiResponse(responseCode = "200", description = "Startup model", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "Unknown model", content = @Content(schema = @Schema(implementation = MissingResource.class)))
    public Success<LogicalModel> model(@PathVariable("id") String id, ServerWebExchange exchange) {
        AdminCatalog.validate(exchange.getRequest().getQueryParams(), Set.of());
        return success(exchange, catalog.model(id));
    }

    @GetMapping(CHANNELS)
    @Operation(operationId = "adminChannels", summary = "List startup channels by model name then channel ID (ADMIN only)", parameters = {
            @Parameter(in = ParameterIn.QUERY, name = "page", schema = @Schema(type = "integer", minimum = "1", maximum = "2147483647", defaultValue = "1")),
            @Parameter(in = ParameterIn.QUERY, name = "size", schema = @Schema(type = "integer", minimum = "1", maximum = "100", defaultValue = "20")),
            @Parameter(in = ParameterIn.QUERY, name = "logicalModelId", schema = @Schema(type = "string", pattern = "^[A-Za-z0-9_-]{1,512}$")),
            @Parameter(in = ParameterIn.QUERY, name = "protocol", schema = @Schema(type = "string", allowableValues = {"OPENAI", "ANTHROPIC"}))})
    @ApiResponse(responseCode = "200", description = "Filtered startup channels", useReturnTypeSchema = true)
    public Success<Page<Channel>> channels(ServerWebExchange exchange) {
        return success(exchange, catalog.channels(exchange.getRequest().getQueryParams()));
    }

    @GetMapping(CHANNELS + "/{id}")
    @Operation(operationId = "adminChannel", summary = "Get one startup channel by composite catalog ID (ADMIN only)")
    @ApiResponse(responseCode = "200", description = "Startup channel", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "Unknown channel", content = @Content(schema = @Schema(implementation = MissingResource.class)))
    public Success<Channel> channel(@PathVariable("id") String id, ServerWebExchange exchange) {
        AdminCatalog.validate(exchange.getRequest().getQueryParams(), Set.of());
        return success(exchange, catalog.channel(id));
    }

    // RESOURCE_NOT_FOUND belongs to the admin API, not the data-plane error enum.
    @Schema(requiredProperties = {"code", "message", "details", "requestId"})
    record MissingResource(@Schema(allowableValues = "RESOURCE_NOT_FOUND") String code, String message,
                           Map<String, String> details, UUID requestId) {}

    @ExceptionHandler(AdminCatalog.NotFound.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    MissingResource missing(ServerWebExchange exchange) {
        var headers = exchange.getResponse().getHeaders();
        headers.set("x-penstock-error-code", "RESOURCE_NOT_FOUND");
        return new MissingResource("RESOURCE_NOT_FOUND", "Resource not found", Map.of(), UUID.fromString(headers.getFirst("x-request-id")));
    }
}
