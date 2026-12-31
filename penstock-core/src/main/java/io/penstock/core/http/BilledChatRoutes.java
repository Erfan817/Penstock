package io.penstock.core.http;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import io.penstock.common.chat.BilledChatCompletion;
import io.penstock.common.chat.CallMetadata;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.ProtocolCodec;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

/** Header credentials are passed only to the billed SPI, never into the IR or outbound context. */
public final class BilledChatRoutes {
    private static final Pattern OPERATION = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private final BilledChatCompletion completion;
    private final Map<Protocol, ProtocolCodec> codecs;
    private final GatewayHttpErrors errors;
    private final int defaultMaxTokens;
    private final Scheduler scheduler;

    public BilledChatRoutes(BilledChatCompletion completion, List<ProtocolCodec> codecs, int defaultMaxTokens, Scheduler scheduler) {
        if (defaultMaxTokens < 1 || defaultMaxTokens > 1_000_000) {
            throw new IllegalArgumentException("Invalid default output token limit");
        }
        this.completion = completion;
        this.codecs = codecs.stream().collect(Collectors.toUnmodifiableMap(ProtocolCodec::protocol, Function.identity()));
        this.errors = new GatewayHttpErrors(codecs);
        this.defaultMaxTokens = defaultMaxTokens;
        this.scheduler = scheduler;
    }

    public RouterFunction<ServerResponse> routes() {
        return RouterFunctions.route().POST("/v1/chat/completions", this::chat).POST("/v1/messages", this::chat).build();
    }

    private Mono<ServerResponse> chat(ServerRequest incoming) {
        return Mono.defer(() -> {
            var protocol = GatewayHttpErrors.protocol(incoming.path());
            var codec = codecs.get(protocol);
            var headers = incoming.headers().asHttpHeaders();
            var id = single(headers, "Idempotency-Key", GatewayErrorCode.INVALID_REQUEST);
            if (!OPERATION.matcher(id).matches()) { throw new GatewayException(GatewayErrorCode.INVALID_REQUEST); }
            var key = credential(headers, protocol);
            if (incoming.headers().contentType().filter(MediaType.APPLICATION_JSON::isCompatibleWith).isEmpty()
                    || (protocol == Protocol.ANTHROPIC && !"2023-06-01".equals(single(headers, "anthropic-version", GatewayErrorCode.INVALID_REQUEST)))) {
                throw new GatewayException(GatewayErrorCode.INVALID_REQUEST);
            }
            var metadata = incoming.exchange().getResponse().getHeaders();
            var trace = new CallMetadata(metadata.getFirst("x-request-id"), metadata.getFirst("traceparent"));
            return DataBufferUtils.join(incoming.exchange().getRequest().getBody(), MAX_BYTES)
                    .timeout(Duration.ofSeconds(30))
                    .onErrorMap(TimeoutException.class, ignored -> new GatewayException(GatewayErrorCode.INVALID_REQUEST))
                    .switchIfEmpty(Mono.error(new GatewayException(GatewayErrorCode.INVALID_REQUEST)))
                    .map(buffer -> {
                        try {
                            byte[] bytes = new byte[buffer.readableByteCount()];
                            buffer.read(bytes);
                            return bytes;
                        } finally { DataBufferUtils.release(buffer); }
                    })
                    .publishOn(scheduler)
                    .map(bytes -> codec.decodeRequest(bytes, defaultMaxTokens).withMetadata(trace))
                    .flatMap(request -> {
                        if (request.stream()) { throw new GatewayException(GatewayErrorCode.UNSUPPORTED_CONVERSION); }
                        return JdkFlowAdapter.flowPublisherToFlux(completion.complete(key, protocol, UUID.fromString(id), request))
                                .single().publishOn(scheduler).flatMap(response -> ServerResponse.ok()
                                        .contentType(MediaType.APPLICATION_JSON).bodyValue(codec.encodeResponse(response, request.model())));
                    });
        }).onErrorMap(RejectedExecutionException.class, ignored -> new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE))
                .onErrorResume(error -> {
                    var code = GatewayHttpErrors.code(error);
                    var builder = ServerResponse.status(code.httpStatus());
                    if (error instanceof GatewayException gateway && gateway.retryAfterSeconds() > 0) {
                        builder.header(HttpHeaders.RETRY_AFTER, Integer.toString(gateway.retryAfterSeconds()));
                    }
                    return builder.build((exchange, context) -> errors.write(exchange, code));
                });
    }

    private static String credential(HttpHeaders headers, Protocol protocol) {
        if (protocol == Protocol.ANTHROPIC) { return single(headers, "x-api-key", GatewayErrorCode.AUTHENTICATION_FAILED); }
        var bearer = single(headers, HttpHeaders.AUTHORIZATION, GatewayErrorCode.AUTHENTICATION_FAILED);
        if (!bearer.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new GatewayException(GatewayErrorCode.AUTHENTICATION_FAILED);
        }
        return bearer.substring(7);
    }

    private static String single(HttpHeaders headers, String name, GatewayErrorCode failure) {
        var values = headers.get(name);
        if (values == null || values.size() != 1 || values.getFirst().isBlank() || values.getFirst().contains(",")) {
            throw new GatewayException(failure);
        }
        return values.getFirst();
    }
}
