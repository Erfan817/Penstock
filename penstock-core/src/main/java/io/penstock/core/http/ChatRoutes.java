package io.penstock.core.http;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import io.penstock.common.chat.ChatGateway;
import io.penstock.common.chat.ChatRequest;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.ProtocolCodec;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Development ingress. Bootstrap must install explicit header-only authentication. */
public final class ChatRoutes {
    /** Total deadline for receiving the complete request body, from subscription until completion. */
    private static final Duration REQUEST_BODY_TIMEOUT = Duration.ofSeconds(30);
    private final ChatGateway gateway;
    private final Map<Protocol, ProtocolCodec> codecs;
    private final GatewayHttpErrors errors;
    private final int defaultMaxTokens;
    private final Duration requestBodyTimeout;
    private final long publishedAt = Instant.now().getEpochSecond();

    public ChatRoutes(ChatGateway gateway, List<ProtocolCodec> codecs, GatewayHttpErrors errors, int defaultMaxTokens) {
        this(gateway, codecs, errors, defaultMaxTokens, REQUEST_BODY_TIMEOUT);
    }

    public ChatRoutes(ChatGateway gateway, List<ProtocolCodec> codecs, GatewayHttpErrors errors, int defaultMaxTokens,
            Duration requestBodyTimeout) {
        if (defaultMaxTokens < 1 || defaultMaxTokens > 1_000_000) {
            throw new IllegalArgumentException("Invalid default output token limit");
        }
        if (requestBodyTimeout.isZero() || requestBodyTimeout.isNegative()) {
            throw new IllegalArgumentException("Invalid request body timeout");
        }
        this.gateway = gateway;
        this.codecs = codecs.stream().collect(Collectors.toUnmodifiableMap(ProtocolCodec::protocol, Function.identity()));
        this.errors = errors;
        this.defaultMaxTokens = defaultMaxTokens;
        this.requestBodyTimeout = requestBodyTimeout;
    }

    public RouterFunction<ServerResponse> routes() {
        return RouterFunctions.route().GET("/v1/models", this::models)
                .POST("/v1/chat/completions", this::chat).POST("/v1/messages", this::chat).build();
    }

    private Mono<ServerResponse> models(ServerRequest request) {
        var models = gateway.models().stream().map(name -> Map.of("id", name, "object", "model",
                "created", publishedAt, "owned_by", "penstock")).toList();
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("object", "list", "data", models));
    }

    private Mono<ServerResponse> chat(ServerRequest incoming) {
        var protocol = GatewayHttpErrors.protocol(incoming.path());
        var codec = codecs.get(protocol);
        return Mono.defer(() -> {
            if (incoming.headers().contentType().filter(MediaType.APPLICATION_JSON::isCompatibleWith).isEmpty()
                    || (protocol == Protocol.ANTHROPIC && !"2023-06-01".equals(incoming.headers().firstHeader("anthropic-version")))) {
                throw new GatewayException(GatewayErrorCode.INVALID_REQUEST);
            }
            return incoming.bodyToMono(byte[].class).timeout(requestBodyTimeout)
                    .onErrorMap(TimeoutException.class, error -> new GatewayException(GatewayErrorCode.INVALID_REQUEST))
                    .defaultIfEmpty(new byte[0])
                    .map(body -> codec.decodeRequest(body, defaultMaxTokens).withMetadata(
                            new io.penstock.common.chat.CallMetadata(
                                    incoming.exchange().getResponse().getHeaders().getFirst("x-request-id"),
                                    incoming.exchange().getResponse().getHeaders().getFirst("traceparent"))))
                    .flatMap(request -> request.stream() ? streaming(request, codec)
                            : JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request)).single()
                                    .flatMap(response -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                                            .bodyValue(codec.encodeResponse(response, request.model()))));
        }).onErrorResume(error -> ServerResponse.status(GatewayHttpErrors.code(error).httpStatus())
                .build((exchange, context) -> errors.write(exchange, GatewayHttpErrors.code(error))));
    }

    private Mono<ServerResponse> streaming(ChatRequest request, ProtocolCodec codec) {
        return ServerResponse.ok().build((exchange, context) -> {
            var response = exchange.getResponse();
            response.getHeaders().setContentType(MediaType.TEXT_EVENT_STREAM);
            response.getHeaders().setCacheControl("no-cache");
            response.getHeaders().set("X-Accel-Buffering", "no");
            var encoder = codec.newEncoder(request.model(), request.includeUsage());
            Flux<String> frames = JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request))
                    .materialize()
                    .concatMapIterable(signal -> {
                        if (signal.isOnError()) { throw reactor.core.Exceptions.propagate(signal.getThrowable()); }
                        return signal.hasValue() ? encoder.accept(signal.get()) : List.<String>of();
                    }, 1)
                    .onErrorResume(error -> {
                        if (response.isCommitted() && codec.protocol() == Protocol.ANTHROPIC) {
                            return Flux.just("event: error\ndata: " + new String(
                                    codec.encodeError(GatewayHttpErrors.code(error)), StandardCharsets.UTF_8) + "\n\n");
                        }
                        return Flux.error(error);
                    });
            return response.writeAndFlushWith(frames.map(frame -> Mono.<DataBuffer>fromSupplier(
                            () -> response.bufferFactory().wrap(frame.getBytes(StandardCharsets.UTF_8)))
                            .doOnDiscard(DataBuffer.class, DataBufferUtils::release)))
                    .onErrorResume(error -> response.isCommitted() ? Mono.error(error)
                            : errors.write(exchange, GatewayHttpErrors.code(error)));
        });
    }
}
