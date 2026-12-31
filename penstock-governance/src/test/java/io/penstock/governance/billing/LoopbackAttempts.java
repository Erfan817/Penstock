package io.penstock.governance.billing;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;
import io.penstock.common.chat.ChatCompletionAttempt;
import io.penstock.common.chat.ChatResponse;
import io.penstock.common.chat.FinishReason;
import io.penstock.common.chat.Usage;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Mono;

/** Test-only fixed transports, not a protocol codec or a billed HTTP ingress. */
final class LoopbackAttempts implements AutoCloseable {
    final AtomicInteger a = new AtomicInteger();
    final AtomicInteger b = new AtomicInteger();
    private final HttpServer server;
    private final HttpClient client;

    LoopbackAttempts() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (!exchange.getRequestMethod().equals("POST")) {
                    exchange.sendResponseHeaders(405, -1);
                } else if (exchange.getRequestURI().getPath().equals("/a")) {
                    a.incrementAndGet();
                    exchange.sendResponseHeaders(429, -1);
                } else {
                    b.incrementAndGet();
                    exchange.sendResponseHeaders(200, -1);
                }
            }
        });
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        server.start();
    }

    ChatCompletionAttempt channel(String name) {
        var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + name);
        var post = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build();
        return ignored -> JdkFlowAdapter.publisherToFlowPublisher(Mono.fromFuture(() ->
                client.sendAsync(post, HttpResponse.BodyHandlers.discarding())).map(response -> {
            if (response.statusCode() != 200) { throw new GatewayException(GatewayErrorCode.UPSTREAM_UNAVAILABLE); }
            return new ChatResponse("response", "test reply", FinishReason.STOP, new Usage(400, 100));
        }));
    }

    @Override public void close() {
        server.stop(0);
        client.close();
    }
}
