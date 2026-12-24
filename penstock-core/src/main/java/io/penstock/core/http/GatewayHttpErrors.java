package io.penstock.core.http;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.ProtocolCodec;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** Shared safe error responses for routing and stateless authentication. */
public final class GatewayHttpErrors {
    private final Map<Protocol, ProtocolCodec> codecs;

    public GatewayHttpErrors(List<ProtocolCodec> codecs) {
        this.codecs = codecs.stream().collect(Collectors.toUnmodifiableMap(ProtocolCodec::protocol, Function.identity()));
        if (!this.codecs.keySet().containsAll(List.of(Protocol.OPENAI, Protocol.ANTHROPIC))) {
            throw new IllegalArgumentException("Both ingress codecs are required");
        }
    }

    public Mono<Void> write(ServerWebExchange exchange, GatewayErrorCode code) {
        return Mono.defer(() -> {
            var response = exchange.getResponse();
            if (response.isCommitted()) {
                return Mono.error(new GatewayException(code));
            }
            var codec = codecs.get(protocol(exchange.getRequest().getPath().value()));
            byte[] body = codec.encodeError(code);
            response.setStatusCode(HttpStatusCode.valueOf(code.httpStatus()));
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getHeaders().setContentLength(body.length);
            response.getHeaders().set("x-penstock-error-code", code.name());
            response.getHeaders().remove("X-Accel-Buffering");
            return response.writeWith(Mono.fromSupplier(() -> response.bufferFactory().wrap(body))
                    .doOnDiscard(DataBuffer.class, DataBufferUtils::release));
        });
    }

    public static Protocol protocol(String path) {
        return path.equals("/v1/messages") ? Protocol.ANTHROPIC : Protocol.OPENAI;
    }

    public static GatewayErrorCode code(Throwable error) {
        if (error instanceof GatewayException gateway) { return gateway.code(); }
        if (error instanceof DataBufferLimitException) { return GatewayErrorCode.PAYLOAD_TOO_LARGE; }
        return GatewayErrorCode.INTERNAL_ERROR;
    }
}
