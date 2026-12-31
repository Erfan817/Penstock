package io.penstock.core.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import io.penstock.common.chat.*;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class ChatRoutesTest {
    private final FakeGateway gateway = new FakeGateway();
    private final List<ProtocolCodec> codecs = List.of(new FakeCodec(Protocol.OPENAI), new FakeCodec(Protocol.ANTHROPIC));
    private final GatewayHttpErrors errors = new GatewayHttpErrors(codecs);

    @Test
    void modelsExposeOnlyLogicalConfiguredNames() {
        client().get().uri("/v1/models").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("x-penstock-mode", "unbilled-development")
                .expectBody(String.class).value(body -> assertThat(body).contains("logical-model", "list", "penstock"));
    }

    @Test
    void nonStreamingResponsesUseRawEncodedProtocolJson() {
        client().post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                .exchange().expectStatus().isOk().expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectBody(String.class).isEqualTo("{\"reply\":\"ok\"}");
    }

    @Test
    void requestValidationAndVersionFailuresUseSafeErrors() {
        client().post().uri("/v1/chat/completions").bodyValue("{}").exchange()
                .expectStatus().isBadRequest().expectHeader().valueEquals("x-penstock-error-code", "INVALID_REQUEST");
        client().post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectStatus().isBadRequest().expectBody(String.class).value(body -> assertThat(body).contains("INVALID_REQUEST"));
        client().post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON)
                .header("anthropic-version", "2023-06-01").bodyValue("{}").exchange().expectStatus().isOk();
        client().post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).bodyValue("invalid")
                .exchange().expectStatus().isBadRequest();
    }

    @Test
    void internalFailuresNeverEchoDiagnosticContent() {
        client().post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).bodyValue("internal")
                .exchange().expectStatus().is5xxServerError().expectBody(String.class)
                .value(body -> assertThat(body).contains("INTERNAL_ERROR").doesNotContain("test-sensitive-diagnostic"));
    }

    @Test
    void oversizedBodyFailsBeforeCodecExecution() {
        client().post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new byte[10 * 1024 * 1024 + 1]).exchange().expectStatus().isEqualTo(413)
                .expectHeader().valueEquals("x-penstock-error-code", "PAYLOAD_TOO_LARGE");
    }

    @Test
    void incompleteRequestBodyTimesOutCancelsReadAndUsesStableGatewayError() {
        var cancelled = new AtomicBoolean();
        Flux<DataBuffer> body = Flux.concat(
                        Flux.just(DefaultDataBufferFactory.sharedInstance.wrap("{\"partial\":".getBytes(StandardCharsets.UTF_8))),
                        Flux.<DataBuffer>never())
                .doOnCancel(() -> cancelled.set(true));

        client(Duration.ofMillis(100)).post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                .body(BodyInserters.fromDataBuffers(body)).exchange()
                .expectStatus().isBadRequest()
                .expectHeader().valueEquals("x-penstock-error-code", "INVALID_REQUEST")
                .expectBody(String.class).value(value -> assertThat(value).contains("INVALID_REQUEST")
                        .doesNotContain("TimeoutException"));
        assertThat(cancelled).isTrue();
        assertThat(gateway.invocations).isZero();
    }

    @Test
    void completeRequestBodyWithinDeadlineIsAccepted() {
        Flux<DataBuffer> body = Flux.<DataBuffer>just(DefaultDataBufferFactory.sharedInstance.wrap("{".getBytes(StandardCharsets.UTF_8)),
                        DefaultDataBufferFactory.sharedInstance.wrap("}".getBytes(StandardCharsets.UTF_8)))
                .delayElements(Duration.ofMillis(20));
        client(Duration.ofSeconds(1)).post().uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON).body(BodyInserters.fromDataBuffers(body))
                .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("{\"reply\":\"ok\"}");
    }

    @Test
    void validStreamHasSseHeadersAndExplicitCompletion() {
        client().post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).bodyValue("stream")
                .exchange().expectStatus().isOk().expectHeader().contentType(MediaType.TEXT_EVENT_STREAM)
                .expectHeader().valueEquals("X-Accel-Buffering", "no")
                .expectHeader().valueEquals("Cache-Control", "no-cache")
                .expectBody(String.class).value(body -> assertThat(body).contains("TextDelta", "Done"));
    }

    @Test
    void errorBeforeFirstFrameStillReturnsJsonStatus() {
        gateway.mode = "before";
        client().post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).bodyValue("stream")
                .exchange().expectStatus().isEqualTo(503).expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals("x-penstock-error-code", "UPSTREAM_UNAVAILABLE")
                .expectBody(String.class).value(body -> assertThat(body).contains("UPSTREAM_UNAVAILABLE").doesNotContain("data:"));
    }

    @Test
    void anthropicErrorsAfterCommitUseAnErrorEventWithoutSuccessMarker() {
        gateway.mode = "after";
        client().post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON)
                .header("anthropic-version", "2023-06-01").bodyValue("stream")
                .exchange().expectStatus().isOk().expectBody(String.class)
                .value(body -> assertThat(body).contains("TextDelta", "event: error", "UPSTREAM_ERROR").doesNotContain("Done"));
    }

    @Test
    void identifiersAreGeneratedAndTraceInputIsValidated() {
        for (var trace : List.of("invalid", "00-" + "0".repeat(32) + "-" + "1".repeat(16) + "-01",
                "00-" + "1".repeat(32) + "-" + "0".repeat(16) + "-01")) {
            client().get().uri("/v1/models").header("x-request-id", "caller-id").header("traceparent", trace)
                    .exchange().expectStatus().isOk()
                    .expectHeader().value("x-request-id", value -> assertThat(UUID.fromString(value).version()).isEqualTo(7))
                    .expectHeader().value("traceparent", value -> assertThat(value).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01").isNotEqualTo(trace));
        }
        String valid = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-00";
        client().get().uri("/v1/models").header("traceparent", valid).exchange().expectStatus().isOk()
                .expectHeader().value("traceparent", value -> assertThat(value).startsWith("00-" + "1".repeat(32))
                        .endsWith("-00").isNotEqualTo(valid));
    }

    @Test
    void onlyValidatedContextIdentifiersPropagateToUpstream() {
        var metadata = new RequestMetadataFilter();
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/v1/models").build());
        var outbound = ClientRequest.create(org.springframework.http.HttpMethod.POST, java.net.URI.create("https://example.invalid")).build();
        var work = metadata.filter(exchange, ignored -> RequestMetadataFilter.propagate(outbound, request -> {
            assertThat(request.headers().getFirst("traceparent")).isEqualTo(exchange.getResponse().getHeaders().getFirst("traceparent"));
            assertThat(request.headers().getFirst("x-request-id")).isEqualTo(exchange.getResponse().getHeaders().getFirst("x-request-id"));
            return reactor.core.publisher.Mono.just(ClientResponse.create(HttpStatus.OK).build());
        }).then());
        StepVerifier.create(work).verifyComplete();
        StepVerifier.create(RequestMetadataFilter.propagate(outbound, request -> {
            assertThat(request.headers().getFirst("traceparent")).isNull();
            return reactor.core.publisher.Mono.just(ClientResponse.create(HttpStatus.OK).build());
        })).expectNextCount(1).verifyComplete();
    }

    @Test
    void invalidAssemblyAndCommittedErrorResponsesFailSafely() {
        assertThatThrownBy(() -> new ChatRoutes(gateway, codecs, errors, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatRoutes(gateway, codecs, errors, 1_000_001)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatRoutes(gateway, codecs, errors, 1024, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatRoutes(gateway, codecs, errors, 1024, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayHttpErrors(List.of())).isInstanceOf(IllegalArgumentException.class);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/v1/models").build());
        StepVerifier.create(exchange.getResponse().setComplete().then(errors.write(exchange, GatewayErrorCode.INTERNAL_ERROR)))
                .expectError(GatewayException.class).verify();
    }

    private WebTestClient billed(BilledChatCompletion completion) {
        return WebTestClient.bindToRouterFunction(new BilledChatRoutes(completion, codecs, 100,
                        reactor.core.scheduler.Schedulers.immediate()).routes())
                .webFilter(RequestMetadataFilter.billed()).build();
    }

    @Test void billedRequiresOneCanonicalV4IndependentOfCorrelationAndRejectsStreams() {
        var called = new AtomicBoolean();
        var client = billed((key, protocol, operation, request) -> {
            called.set(true);
            return JdkFlowAdapter.publisherToFlowPublisher(Flux.empty());
        });
        String id = "12345678-abcd-4123-8abc-123456789012";
        for (var ids : List.of(new String[0], new String[]{id, id}, new String[]{id + "," + id},
                new String[]{id.toUpperCase()}, new String[]{id.replace("-4", "-7")},
                new String[]{id.replace("-8", "-c")}, new String[]{"1-a-4000-8000-1"})) {
            client.post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer test-key").header("x-request-id", id).header("Idempotency-Key", ids)
                    .bodyValue("{}").exchange().expectStatus().isBadRequest()
                    .expectHeader().valueEquals("x-penstock-error-code", "INVALID_REQUEST");
        }
        client.post().uri("/v1/chat/completions").header("Authorization", "Bearer test-key")
                .header("Idempotency-Key", id).contentType(MediaType.APPLICATION_JSON).bodyValue("stream")
                .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("x-penstock-error-code", "UNSUPPORTED_CONVERSION");
        client.post().uri("/v1/messages").header("Idempotency-Key", id).header("x-api-key", "a", "b")
                .exchange().expectStatus().isUnauthorized();
        client.get().uri("/v1/models").exchange().expectStatus().isNotFound();
        assertThat(called).isFalse();
    }

    @Test void billedSubscribesOnceAndPreservesOnlyLocalRetryAdvice() {
        var subscribed = new java.util.concurrent.atomic.AtomicInteger();
        var id = UUID.randomUUID();
        var client = billed((key, protocol, operation, request) -> JdkFlowAdapter.publisherToFlowPublisher(Flux.defer(() -> {
            assertThat(operation).isEqualTo(id);
            assertThat(key).isEqualTo("test-key");
            assertThat(request.metadata().requestId()).isNotEqualTo(id.toString());
            subscribed.incrementAndGet();
            return Flux.error(protocol == Protocol.ANTHROPIC ? GatewayException.rateLimited(GatewayErrorCode.TPM_LIMIT_EXCEEDED, 19)
                    : new GatewayException(GatewayErrorCode.UPSTREAM_UNAVAILABLE));
        })));
        client.post().uri("/v1/messages").header("x-api-key", "test-key").header("Idempotency-Key", id.toString())
                .header("anthropic-version", "2023-06-01").contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                .exchange().expectStatus().isEqualTo(429).expectHeader().valueEquals("Retry-After", "19")
                .expectHeader().doesNotExist("x-penstock-mode");
        client.post().uri("/v1/chat/completions").header("Authorization", "Bearer test-key").header("Idempotency-Key", id.toString())
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isEqualTo(503)
                .expectHeader().doesNotExist("Retry-After");
        assertThat(subscribed).hasValue(2);
    }

    private WebTestClient client() {
        return client(Duration.ofSeconds(30));
    }

    private WebTestClient client(Duration requestBodyTimeout) {
        var strategies = HandlerStrategies.builder().codecs(config -> config.defaultCodecs().maxInMemorySize(10 * 1024 * 1024)).build();
        return WebTestClient.bindToRouterFunction(new ChatRoutes(gateway, codecs, errors, 1024, requestBodyTimeout).routes())
                .handlerStrategies(strategies).webFilter(new RequestMetadataFilter()).build();
    }

    private static final class FakeGateway implements ChatGateway {
        private String mode = "normal";
        private int invocations;
        @Override public List<String> models() { return List.of("logical-model"); }
        @Override public Flow.Publisher<ChatResponse> complete(ChatRequest request) {
            invocations++;
            return JdkFlowAdapter.publisherToFlowPublisher(Flux.just(new ChatResponse("response", "ok", FinishReason.STOP, null)));
        }
        @Override public Flow.Publisher<ChatEvent> stream(ChatRequest request) {
            invocations++;
            Flux<ChatEvent> events = Flux.just(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"));
            if (mode.equals("before")) { events = Flux.error(new GatewayException(GatewayErrorCode.UPSTREAM_UNAVAILABLE)); }
            else if (mode.equals("after")) { events = events.concatWith(Flux.error(new GatewayException(GatewayErrorCode.UPSTREAM_ERROR))); }
            else { events = events.concatWithValues(new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done()); }
            return JdkFlowAdapter.publisherToFlowPublisher(events);
        }
    }

    private record FakeCodec(Protocol protocol) implements ProtocolCodec {
        @Override public CapabilityProfile capabilities() { return CapabilityProfile.textOnly(protocol); }
        @Override public ChatRequest decodeRequest(byte[] payload, int maxTokens) {
            String wire = new String(payload, StandardCharsets.UTF_8);
            if (wire.equals("invalid")) { throw new GatewayException(GatewayErrorCode.INVALID_REQUEST); }
            if (wire.equals("internal")) { throw new IllegalStateException("test-sensitive-diagnostic"); }
            return new ChatRequest("logical-model", List.of(new ChatMessage(ChatMessage.Role.USER, "test")),
                    wire.equals("stream"), true, maxTokens, null, null, List.of());
        }
        @Override public byte[] encodeResponse(ChatResponse response, String model) { return "{\"reply\":\"ok\"}".getBytes(StandardCharsets.UTF_8); }
        @Override public byte[] encodeError(GatewayErrorCode code) {
            return ("{\"error\":{\"code\":\"" + code.name() + "\"}}").getBytes(StandardCharsets.UTF_8);
        }
        @Override public StreamEncoder newEncoder(String model, boolean usage) {
            return event -> List.of("data: " + event.getClass().getSimpleName() + "\n\n");
        }
        @Override public byte[] encodeRequest(ChatRequest request, String model) { throw new UnsupportedOperationException(); }
        @Override public ChatResponse decodeResponse(byte[] payload) { throw new UnsupportedOperationException(); }
        @Override public StreamDecoder newDecoder() { throw new UnsupportedOperationException(); }
    }
}
