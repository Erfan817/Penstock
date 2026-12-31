package io.penstock.core.http;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;

/** Server-generated identifiers and validated, bounded W3C trace correlation. */
public final class RequestMetadataFilter implements WebFilter {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TRACE = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");
    private static final String TRACE_KEY = "penstock.traceparent";
    private static final String REQUEST_KEY = "penstock.requestId";

    private final boolean development;

    public RequestMetadataFilter() { this(true); }

    private RequestMetadataFilter(boolean development) { this.development = development; }

    public static RequestMetadataFilter billed() { return new RequestMetadataFilter(false); }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var id = new UUID(((System.currentTimeMillis() & 0xffffffffffffL) << 16)
                | 0x7000L | RANDOM.nextInt(4096), (RANDOM.nextLong() & 0x3fffffffffffffffL) | Long.MIN_VALUE).toString();
        String incoming = exchange.getRequest().getHeaders().getFirst("traceparent");
        var match = TRACE.matcher(incoming == null ? "" : incoming);
        boolean valid = match.matches() && !match.group(1).equals("0".repeat(32))
                && !match.group(2).equals("0".repeat(16));
        var trace = "00-" + (valid ? match.group(1) : randomHex(16)) + "-" + randomHex(8)
                + "-" + (valid ? match.group(3) : "01");
        exchange.getResponse().getHeaders().set("x-request-id", id);
        exchange.getResponse().getHeaders().set("traceparent", trace);
        if (development) { exchange.getResponse().getHeaders().set("x-penstock-mode", "unbilled-development"); }
        exchange.getAttributes().put(REQUEST_KEY, id);
        return chain.filter(exchange).contextWrite(context -> context.put(REQUEST_KEY, id).put(TRACE_KEY, trace));
    }

    public static reactor.util.context.Context withMetadata(reactor.util.context.Context context,
            io.penstock.common.chat.@org.jspecify.annotations.Nullable CallMetadata metadata) {
        return metadata == null ? context : context.put(REQUEST_KEY, metadata.requestId()).put(TRACE_KEY, metadata.traceparent());
    }

    public static Mono<ClientResponse> propagate(ClientRequest request, ExchangeFunction next) {
        return Mono.deferContextual(context -> {
            var builder = ClientRequest.from(request);
            context.<String>getOrEmpty(TRACE_KEY).ifPresent(value -> builder.header("traceparent", value));
            context.<String>getOrEmpty(REQUEST_KEY).ifPresent(value -> builder.header("x-request-id", value));
            return next.exchange(builder.build());
        });
    }

    private static String randomHex(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        if (java.util.Arrays.equals(bytes, new byte[size])) { bytes[size - 1] = 1; }
        return HexFormat.of().formatHex(bytes);
    }
}
