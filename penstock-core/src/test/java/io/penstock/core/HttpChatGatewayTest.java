package io.penstock.core;

import static io.penstock.core.GatewayConfigurationTest.channel;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import io.penstock.common.chat.*;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.PrematureCloseException;
import reactor.test.StepVerifier;

class HttpChatGatewayTest {
    @org.junit.jupiter.api.BeforeAll
    static void boundVerificationTime() {
        StepVerifier.setDefaultTimeout(Duration.ofSeconds(10));
    }
    private static final GatewayOptions OPTIONS = new GatewayOptions(
            Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(30), 2, 2, 2);
    private final List<ClientRequest> requests = new ArrayList<>();

    @Test
    void nonStreamingFallbackUsesOnlyConfiguredProviderCredentials() {
        try (var gateway = gateway(request -> Mono.just(request.url().getHost().equals("primary.invalid")
                ? response(HttpStatus.INTERNAL_SERVER_ERROR, "ignored") : response(HttpStatus.OK, "reply")))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .assertNext(response -> assertThat(response.text()).isEqualTo("reply")).verifyComplete();
            assertThat(requests).hasSize(2);
            assertThat(requests.getFirst().headers().getFirst("Authorization")).isEqualTo("Bearer test-upstream");
            assertThat(requests.getFirst().headers().getFirst("x-api-key")).isNull();
            assertThat(requests.getLast().headers().getFirst("x-api-key")).isEqualTo("test-upstream");
            assertThat(requests.getLast().headers().getFirst("anthropic-version")).isEqualTo("2023-06-01");
            assertThat(requests.getLast().headers().getFirst("Authorization")).isNull();
            assertThat(gateway.models()).containsExactly("logical");
        }
    }

    @Test
    void nonRetryableResponsesDoNotVisitBackupOrExposeResponseBody() {
        for (var status : List.of(HttpStatus.BAD_REQUEST, HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN,
                HttpStatus.NOT_FOUND, HttpStatus.UNPROCESSABLE_ENTITY, HttpStatus.FOUND)) {
            requests.clear();
            try (var gateway = gateway(request -> Mono.just(response(status, "test-private-upstream-body")))) {
                StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                        .expectErrorSatisfies(error -> {
                            assertCode(error, GatewayErrorCode.UPSTREAM_REJECTED);
                            assertThat(error.getMessage()).doesNotContain("test-private-upstream-body");
                        }).verify();
                assertThat(requests).hasSize(1);
            }
        }
    }

    @Test
    void allFailedCandidatesReturnUnavailable() {
        try (var gateway = gateway(request -> Mono.just(response(HttpStatus.TOO_MANY_REQUESTS, "ignored")))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_UNAVAILABLE)).verify();
            assertThat(requests).hasSize(2);
        }
    }

    @Test
    void allTimeoutsKeepTimeoutErrorCode() {
        StepVerifier.withVirtualTime(() -> JdkFlowAdapter.flowPublisherToFlux(
                        gateway(request -> Mono.never()).complete(request(false))))
                .thenAwait(Duration.ofSeconds(5))
                .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_TIMEOUT)).verify();
        assertThat(requests).hasSize(2);
    }

    @Test
    void totalDeadlineIncludesAllAttempts() {
        var options = new GatewayOptions(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(3), 2, 1, 1);
        StepVerifier.withVirtualTime(() -> JdkFlowAdapter.flowPublisherToFlux(
                        gateway(request -> Mono.never(), options).complete(request(false))))
                .thenAwait(Duration.ofSeconds(3))
                .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_TIMEOUT)).verify();
        assertThat(requests).hasSize(2);
    }

    @Test
    void retryBudgetCapsCandidates() {
        var options = new GatewayOptions(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(30), 1, 1, 1);
        try (var gateway = gateway(request -> Mono.just(response(HttpStatus.SERVICE_UNAVAILABLE, "ignored")), options)) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_UNAVAILABLE)).verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void routeAndOutputLimitsFailBeforeNetworkAccess() {
        try (var gateway = gateway(request -> Mono.error(new AssertionError("Unexpected network call")))) {
            var missing = new ChatRequest("missing", request(false).messages(), false, false, 32, null, null, List.of());
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(missing)))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.MODEL_NOT_FOUND)).verify();
            var tooLarge = new ChatRequest("logical", request(false).messages(), false, false, 2048, null, null, List.of());
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(tooLarge)))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.INVALID_REQUEST)).verify();
            assertThat(requests).isEmpty();
        }
    }

    @Test
    void responseLimitsAndEmptyBodiesAreNotRetried() {
        try (var gateway = gateway(request -> Mono.error(new DataBufferLimitException("test limit")))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PAYLOAD_TOO_LARGE)).verify();
            assertThat(requests).hasSize(1);
        }
        requests.clear();
        try (var gateway = gateway(request -> Mono.just(ClientResponse.create(HttpStatus.OK).build()))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR)).verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void metadataFromFailedAttemptIsDiscardedBeforeFallback() {
        try (var gateway = gateway(request -> Mono.just(request.url().getHost().equals("primary.invalid")
                ? sse(Flux.concat(Flux.just(frame("start")), Flux.error(connectionFailure())))
                : successfulStream()))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"),
                            new ChatEvent.UsageUpdate(new Usage(2, 3)),
                            new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done()).verifyComplete();
            assertThat(requests).hasSize(2);
        }
    }

    @Test
    void errorsAfterVisibleContentNeverRetry() {
        try (var gateway = gateway(request -> Mono.just(sse(Flux.concat(
                Flux.just(frame("start"), frame("text:hello")), Flux.error(connectionFailure())))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_UNAVAILABLE)).verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void slowDemandDrainsVisiblePrefixBeforeTerminalError() {
        Flux<String> frames = Flux.just(frame("start"), frame("text:hello"))
                .concatWith(Flux.error(connectionFailure()));
        try (var gateway = gateway(request -> Mono.just(sse(frames)))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))), 1)
                    .expectNext(new ChatEvent.Start("stream"))
                    .thenRequest(1).expectNext(new ChatEvent.TextDelta("hello"))
                    .thenRequest(1).expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_UNAVAILABLE))
                    .verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void metadataAndHeartbeatsCannotKeepFirstTokenTimerAlive() {
        StepVerifier.withVirtualTime(() -> {
            var gateway = gateway(request -> Mono.just(request.url().getHost().equals("primary.invalid")
                    ? sse(Flux.concat(Flux.just(frame("start")), Flux.interval(Duration.ofMillis(200))
                            .map(ignored -> frame("usage")))) : successfulStream()));
            return JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true)));
        }).thenAwait(Duration.ofSeconds(3))
                .expectNextCount(5).verifyComplete();
        assertThat(requests).hasSize(2);
    }

    @Test
    void idleTimeoutAfterContentCancelsWithoutFallback() {
        StepVerifier.withVirtualTime(() -> JdkFlowAdapter.flowPublisherToFlux(
                        gateway(request -> Mono.just(sse(Flux.concat(
                                Flux.just(frame("start"), frame("text:hello")), Flux.never()))))
                                .stream(request(true))))
                .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"))
                .thenAwait(Duration.ofSeconds(5))
                .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_TIMEOUT)).verify();
        assertThat(requests).hasSize(1);
    }

    @Test
    void totalStreamingDeadlineDoesNotResetOnChunks() {
        var options = new GatewayOptions(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(3), 2, 1, 1);
        StepVerifier.withVirtualTime(() -> JdkFlowAdapter.flowPublisherToFlux(
                        gateway(request -> Mono.just(sse(Flux.concat(
                                Flux.just(frame("start"), frame("text:hello")),
                                Flux.interval(Duration.ofMillis(200)).map(ignored -> frame("usage"))))), options)
                                .stream(request(true))))
                .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"))
                .thenAwait(Duration.ofSeconds(4))
                .thenConsumeWhile(event -> event instanceof ChatEvent.UsageUpdate)
                .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_TIMEOUT)).verify();
        assertThat(requests).hasSize(1);
    }

    @Test
    void downstreamCancellationCancelsUpstream() {
        var cancelled = new AtomicBoolean();
        try (var gateway = gateway(request -> Mono.just(sse(Flux.concat(
                Flux.just(frame("start"), frame("text:hello")), Flux.<String>never())
                .doOnCancel(() -> cancelled.set(true)))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNextCount(2).thenCancel().verify();
            assertThat(cancelled).isTrue();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void nonContentPrefixHasAHardLimit() {
        try (var gateway = gateway(request -> Mono.just(sse(Flux.fromIterable(
                Collections.nCopies(33, frame("usage"))))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR)).verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void validEmptyStreamCompletesAndMalformedStreamFails() {
        try (var gateway = gateway(request -> Mono.just(sse(Flux.just(frame("start"), frame("finish"), frame("done")))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNext(new ChatEvent.Start("stream"), new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done())
                    .verifyComplete();
        }
        try (var gateway = gateway(request -> Mono.just(sse(Flux.just(frame("error")))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR)).verify();
        }
    }

    @Test
    void streamRequiresSseContentTypeAndExplicitCompletion() {
        try (var gateway = gateway(request -> Mono.just(response(HttpStatus.OK, "not SSE")))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR)).verify();
        }
        try (var gateway = gateway(request -> Mono.just(sse(Flux.just(frame("start"), frame("text:hello")))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNextCount(2)
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR)).verify();
        }
    }

    @Test
    void streamingStatusFailuresCanFallbackAndRejectsDoNot() {
        try (var gateway = gateway(request -> Mono.just(request.url().getHost().equals("primary.invalid")
                ? response(HttpStatus.REQUEST_TIMEOUT, "ignored") : successfulStream()))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNextCount(5).verifyComplete();
            assertThat(requests).hasSize(2);
        }
        requests.clear();
        try (var gateway = gateway(request -> Mono.just(response(HttpStatus.FORBIDDEN, "ignored")))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_REJECTED)).verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void fixedAttemptDoesNotRetryStatusesOrVisitFallbackChannels() {
        for (var status : List.of(HttpStatus.TOO_MANY_REQUESTS, HttpStatus.INTERNAL_SERVER_ERROR)) {
            requests.clear();
            try (var gateway = gateway(request -> Mono.just(response(status, "ignored")))) {
                StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.singleAttempt("logical", "primary")
                        .complete(request(false)))).expectError(GatewayException.class).verify();
                assertThat(requests).hasSize(1);
                assertThat(requests.getFirst().url().getHost()).isEqualTo("primary.invalid");
            }
        }
        requests.clear();
        try (var gateway = gateway(request -> Mono.just(response(HttpStatus.OK, "reply")))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.singleAttempt("logical", "backup")
                    .complete(request(false)))).assertNext(value -> assertThat(value.text()).isEqualTo("reply"))
                    .verifyComplete();
            assertThat(requests).hasSize(1);
            assertThat(requests.getFirst().url().getHost()).isEqualTo("backup.invalid");
        }
    }

    @Test
    void fixedAttemptRejectsStreamingWrongModelsAndUnknownChannelsBeforeNetwork() {
        try (var gateway = gateway(request -> Mono.error(new AssertionError("Unexpected request")))) {
            assertThatThrownBy(() -> gateway.singleAttempt("missing", "primary")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> gateway.singleAttempt("logical", "missing")).isInstanceOf(IllegalArgumentException.class);
            var attempt = gateway.singleAttempt("logical", "primary");
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(attempt.complete(request(true))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.INVALID_REQUEST)).verify();
            var wrongModel = new ChatRequest("other", request(false).messages(), false, false, 32, null, null, List.of());
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(attempt.complete(wrongModel)))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.INVALID_REQUEST)).verify();
            assertThat(requests).isEmpty();
        }
    }

    @Test
    void fixedAttemptTimeoutDoesNotStartAnotherInvocation() {
        StepVerifier.withVirtualTime(() -> JdkFlowAdapter.flowPublisherToFlux(gateway(request -> Mono.never())
                        .singleAttempt("logical", "primary").complete(request(false))))
                .thenAwait(Duration.ofSeconds(3))
                .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_TIMEOUT)).verify();
        assertThat(requests).hasSize(1);
    }

    @Test
    void realConnectionResetNeverCausesAnAutomaticSecondPost() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var server = reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0)
                .handle((incoming, outgoing) -> incoming.receive().aggregate().then(Mono.defer(() -> {
                    calls.incrementAndGet();
                    outgoing.withConnection(connection -> connection.dispose());
                    return Mono.empty();
                }))).bindNow();
        var model = new GatewayModel("logical", 1024, List.of(channel("primary", Protocol.OPENAI,
                "http://127.0.0.1:" + server.port())));
        try (var gateway = new HttpChatGateway(List.of(model), List.of(new TestCodec(Protocol.OPENAI)), OPTIONS)) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.singleAttempt("logical", "primary")
                    .complete(request(false)))).expectError(GatewayException.class).verify(Duration.ofSeconds(10));
            assertThat(calls).hasValue(1);
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void invalidAssemblyIsRejectedAndOwnedResourcesCanBeClosed() {
        var model = model();
        var codecs = List.<ProtocolCodec>of(new TestCodec(Protocol.OPENAI), new TestCodec(Protocol.ANTHROPIC));
        assertThatThrownBy(() -> new HttpChatGateway(List.of(), codecs, OPTIONS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HttpChatGateway(Collections.nCopies(129, model), codecs, OPTIONS))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HttpChatGateway(List.of(model, model), codecs, OPTIONS))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HttpChatGateway(List.of(model), List.of(codecs.getFirst(), codecs.getFirst()), OPTIONS))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HttpChatGateway(List.of(model), List.of(), OPTIONS)).isInstanceOf(IllegalArgumentException.class);
        try (var gateway = new HttpChatGateway(List.of(model), codecs, OPTIONS)) {
            assertThat(gateway.models()).containsExactly("logical");
        }
    }

    @Test
    void nonStreamingBodyReadInterruptionIsRetryable() {
        try (var gateway = gateway(request -> Mono.just(request.url().getHost().equals("primary.invalid")
                ? responseBodies(HttpStatus.OK, Flux.concat(Flux.just("{\"partial\":true}"),
                        Flux.<String>error(PrematureCloseException.TEST_EXCEPTION)))
                : response(HttpStatus.OK, "reply")))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .assertNext(response -> assertThat(response.text()).isEqualTo("reply")).verifyComplete();
            assertThat(requests).hasSize(2);
        }
        requests.clear();
        try (var gateway = gateway(request -> Mono.just(responseBodies(HttpStatus.OK,
                Flux.concat(Flux.just("{\"partial\":true}"), Flux.<String>error(new TestIoException("test reset"))))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.singleAttempt("logical", "primary")
                            .complete(request(false))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_UNAVAILABLE)).verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void codecDecodeFailureRemainsNonRetryable() {
        try (var gateway = gateway(request -> Mono.just(response(HttpStatus.OK, "not-json")), OPTIONS,
                List.of(new TestCodec(Protocol.OPENAI, true), new TestCodec(Protocol.ANTHROPIC)))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR))
                    .verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void unsupportedTemperatureSkipsAnthropicAndCompletesOnCompatibleOpenAiFallback() {
        var model = model(Protocol.ANTHROPIC, Protocol.OPENAI);
        var codecs = List.<ProtocolCodec>of(new TestCodec(Protocol.ANTHROPIC), new TestCodec(Protocol.OPENAI));
        try (var gateway = gateway(model, request -> Mono.just(request.url().getHost().equals("backup.invalid")
                ? response(HttpStatus.OK, "reply") : response(HttpStatus.INTERNAL_SERVER_ERROR, "unexpected")),
                OPTIONS, codecs)) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false, 1.5))))
                    .assertNext(response -> assertThat(response.text()).isEqualTo("reply")).verifyComplete();
            assertThat(requests).hasSize(1);
            assertThat(requests.getFirst().url().getHost()).isEqualTo("backup.invalid");
        }
    }

    @Test
    void unsupportedTemperatureSkipsAnthropicAndStreamsFromCompatibleOpenAiFallback() {
        var model = model(Protocol.ANTHROPIC, Protocol.OPENAI);
        var codecs = List.<ProtocolCodec>of(new TestCodec(Protocol.ANTHROPIC), new TestCodec(Protocol.OPENAI));
        try (var gateway = gateway(model, request -> Mono.just(request.url().getHost().equals("backup.invalid")
                ? successfulStream() : response(HttpStatus.INTERNAL_SERVER_ERROR, "unexpected")),
                OPTIONS, codecs)) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true, 1.5))))
                    .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"),
                            new ChatEvent.UsageUpdate(new Usage(2, 3)),
                            new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done()).verifyComplete();
            assertThat(requests).hasSize(1);
            assertThat(requests.getFirst().url().getHost()).isEqualTo("backup.invalid");
        }
    }

    @Test
    void allUnsupportedChannelsKeepUnsupportedConversionForCompleteAndStream() {
        var model = new GatewayModel("logical", 1024, List.of(
                channel("primary", Protocol.ANTHROPIC, "https://primary.invalid"),
                channel("backup", Protocol.ANTHROPIC, "https://backup.invalid")));
        var codecs = List.<ProtocolCodec>of(new TestCodec(Protocol.ANTHROPIC));
        try (var gateway = gateway(model, request -> Mono.error(new AssertionError("Unexpected network call")),
                OPTIONS, codecs)) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false, 1.5))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UNSUPPORTED_CONVERSION))
                    .verify();
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true, 1.5))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UNSUPPORTED_CONVERSION))
                    .verify();
            assertThat(requests).isEmpty();
        }
    }

    @Test
    void fixedAttemptDoesNotFallbackWhenItsChannelCannotExpressTheRequest() {
        var model = model(Protocol.ANTHROPIC, Protocol.OPENAI);
        var codecs = List.<ProtocolCodec>of(new TestCodec(Protocol.ANTHROPIC), new TestCodec(Protocol.OPENAI));
        try (var gateway = gateway(model, request -> Mono.just(successfulStream()), OPTIONS, codecs)) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.singleAttempt("logical", "primary")
                            .complete(request(false, 1.5))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UNSUPPORTED_CONVERSION))
                    .verify();
            assertThat(requests).isEmpty();
        }
    }

    @Test
    void otherProtocolConversionFailuresAreNotTreatedAsChannelIncompatibility() {
        var model = model(Protocol.ANTHROPIC, Protocol.OPENAI);
        var codecs = List.<ProtocolCodec>of(
                new TestCodec(Protocol.ANTHROPIC, false, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR),
                new TestCodec(Protocol.OPENAI));
        try (var gateway = gateway(model, request -> Mono.just(request.url().getHost().equals("backup.invalid")
                ? successfulStream() : response(HttpStatus.OK, "reply")), OPTIONS, codecs)) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR))
                    .verify();
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.PROTOCOL_CONVERSION_ERROR))
                    .verify();
            assertThat(requests).isEmpty();
        }
    }

    @Test
    void decodeResponseUnsupportedConversionDoesNotFallback() {
        var codecs = List.<ProtocolCodec>of(
                new TestCodec(Protocol.OPENAI, false, null, GatewayErrorCode.UNSUPPORTED_CONVERSION),
                new TestCodec(Protocol.ANTHROPIC));
        try (var gateway = gateway(request -> Mono.just(response(HttpStatus.OK, "response")), OPTIONS, codecs)) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UNSUPPORTED_CONVERSION))
                    .verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void streamDecoderUnsupportedConversionDoesNotFallback() {
        try (var gateway = gateway(request -> Mono.just(sse(Flux.just(frame("start"), frame("unsupported")))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UNSUPPORTED_CONVERSION))
                    .verify();
            assertThat(requests).hasSize(1);
        }
        requests.clear();
        try (var gateway = gateway(request -> Mono.just(sse(Flux.just(
                frame("start"), frame("text:hello"), frame("unsupported")))))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"))
                    .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UNSUPPORTED_CONVERSION))
                    .verify();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void nonStreamingStatusRejectionIsNotReclassifiedByStalledReleaseBody() {
        for (var status : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)) {
            requests.clear();
            try (var gateway = gateway(request -> Mono.just(responseBodies(status, Flux.<String>never())))) {
                StepVerifier.withVirtualTime(() -> JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                        .thenAwait(Duration.ofSeconds(3))
                        .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_REJECTED))
                        .verify();
                assertThat(requests).hasSize(1);
            }
        }
    }

    @Test
    void nonStreamingStatusRejectionIsNotReclassifiedByFailedReleaseBody() {
        for (var status : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)) {
            requests.clear();
            try (var gateway = gateway(request -> Mono.just(responseBodies(status,
                    Flux.<String>error(new IOException("test release failure")))))) {
                StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.complete(request(false))))
                        .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_REJECTED))
                        .verify();
                assertThat(requests).hasSize(1);
            }
        }
    }

    @Test
    void streamingStatusRejectionIsNotReclassifiedByStalledReleaseBody() {
        for (var status : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)) {
            requests.clear();
            try (var gateway = gateway(request -> Mono.just(responseBodies(status, Flux.<String>never())))) {
                StepVerifier.withVirtualTime(() ->
                                JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                        .thenAwait(Duration.ofSeconds(5))
                        .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_REJECTED))
                        .verify();
                assertThat(requests).hasSize(1);
            }
        }
    }

    @Test
    void streamingStatusRejectionIsNotReclassifiedByFailedReleaseBody() {
        for (var status : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)) {
            requests.clear();
            try (var gateway = gateway(request -> Mono.just(responseBodies(status,
                    Flux.<String>error(new IOException("test release failure")))))) {
                StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                        .expectErrorSatisfies(error -> assertCode(error, GatewayErrorCode.UPSTREAM_REJECTED))
                        .verify();
                assertThat(requests).hasSize(1);
            }
        }
    }

    @Test
    void streamingBodyReadInterruptionBeforeContentCanFallback() {
        try (var gateway = gateway(request -> Mono.just(request.url().getHost().equals("primary.invalid")
                ? sse(Flux.concat(Flux.just(frame("start")), Flux.<String>error(PrematureCloseException.TEST_EXCEPTION)))
                : successfulStream()))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"),
                            new ChatEvent.UsageUpdate(new Usage(2, 3)),
                            new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done()).verifyComplete();
            assertThat(requests).hasSize(2);
        }
    }

    @Test
    void doneCancelsRemainingResponseBody() {
        var cancelled = new AtomicBoolean();
        var frames = Flux.concat(Flux.just(frame("start"), frame("text:hello"), frame("usage"), frame("finish"),
                        frame("done")), Flux.<String>never())
                .doOnCancel(() -> cancelled.set(true));
        try (var gateway = gateway(request -> Mono.just(sse(frames)))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"),
                            new ChatEvent.UsageUpdate(new Usage(2, 3)),
                            new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done()).verifyComplete();
            assertThat(cancelled).isTrue();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void eventsAfterDoneAreNotReadOrTurnedIntoAnError() {
        var frames = Flux.concat(Flux.just(frame("start"), frame("text:hello"), frame("finish"), frame("done")),
                Flux.just(frame("error")));
        try (var gateway = gateway(request -> Mono.just(sse(frames)))) {
            StepVerifier.create(JdkFlowAdapter.flowPublisherToFlux(gateway.stream(request(true))))
                    .expectNext(new ChatEvent.Start("stream"), new ChatEvent.TextDelta("hello"),
                            new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done()).verifyComplete();
            assertThat(requests).hasSize(1);
        }
    }

    private HttpChatGateway gateway(Function<ClientRequest, Mono<ClientResponse>> handler) {
        return gateway(handler, OPTIONS);
    }

    private HttpChatGateway gateway(Function<ClientRequest, Mono<ClientResponse>> handler, GatewayOptions options) {
        return gateway(handler, options,
                List.of(new TestCodec(Protocol.OPENAI), new TestCodec(Protocol.ANTHROPIC)));
    }

    private HttpChatGateway gateway(Function<ClientRequest, Mono<ClientResponse>> handler, GatewayOptions options,
            List<ProtocolCodec> codecs) {
        return gateway(model(), handler, options, codecs);
    }

    private HttpChatGateway gateway(GatewayModel model, Function<ClientRequest, Mono<ClientResponse>> handler,
            GatewayOptions options, List<ProtocolCodec> codecs) {
        var client = WebClient.builder().exchangeFunction(request -> Mono.defer(() -> {
            requests.add(request);
            return handler.apply(request);
        })).build();
        return new HttpChatGateway(List.of(model), codecs, options, client, client);
    }

    private static GatewayModel model() {
        return model(Protocol.OPENAI, Protocol.ANTHROPIC);
    }

    private static GatewayModel model(Protocol primary, Protocol backup) {
        return new GatewayModel("logical", 1024, List.of(
                channel("primary", primary, "https://primary.invalid"),
                channel("backup", backup, "https://backup.invalid")));
    }

    private static ChatRequest request(boolean stream) {
        return new ChatRequest("logical", List.of(new ChatMessage(ChatMessage.Role.USER, "test prompt")),
                stream, true, 32, null, null, List.of());
    }

    private static ChatRequest request(boolean stream, Double temperature) {
        return new ChatRequest("logical", List.of(new ChatMessage(ChatMessage.Role.USER, "test prompt")),
                stream, true, 32, temperature, null, List.of());
    }

    private static ClientResponse response(HttpStatus status, String body) {
        return ClientResponse.create(status).header("Content-Type", "application/json").body(body).build();
    }

    private static ClientResponse responseBodies(HttpStatus status, Flux<String> bodies) {
        return ClientResponse.create(status).header("Content-Type", "application/json")
                .body(bodies.map(body -> new DefaultDataBufferFactory()
                        .wrap(body.getBytes(StandardCharsets.UTF_8)))).build();
    }

    private static String frame(String data) {
        return "data: " + data + "\n\n";
    }

    private static ClientResponse successfulStream() {
        return sse(Flux.just(frame("start"), frame("text:hello"), frame("usage"), frame("finish"), frame("done")));
    }

    private static ClientResponse sse(Flux<String> frames) {
        return ClientResponse.create(HttpStatus.OK).header("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE)
                .body(frames.map(frame -> new DefaultDataBufferFactory().wrap(frame.getBytes(StandardCharsets.UTF_8)))).build();
    }

    private static WebClientRequestException connectionFailure() {
        return new WebClientRequestException(new IllegalStateException("test disconnect"), HttpMethod.POST,
                URI.create("https://primary.invalid"), new HttpHeaders());
    }

    private static void assertCode(Throwable error, GatewayErrorCode code) {
        assertThat(error).isInstanceOf(GatewayException.class);
        assertThat(((GatewayException) error).code()).isEqualTo(code);
    }

    private record TestCodec(Protocol protocol, boolean failDecode, GatewayErrorCode encodeFailure,
            GatewayErrorCode decodeFailure) implements ProtocolCodec {
        TestCodec(Protocol protocol) { this(protocol, false, null, null); }
        TestCodec(Protocol protocol, boolean failDecode) { this(protocol, failDecode, null, null); }
        TestCodec(Protocol protocol, boolean failDecode, GatewayErrorCode encodeFailure) {
            this(protocol, failDecode, encodeFailure, null);
        }
        @Override public CapabilityProfile capabilities() { return CapabilityProfile.textOnly(protocol); }
        @Override public ChatRequest decodeRequest(byte[] payload, int defaultMaxTokens) { throw new UnsupportedOperationException(); }
        @Override public byte[] encodeRequest(ChatRequest request, String physicalModel) {
            if (encodeFailure != null) { throw new GatewayException(encodeFailure); }
            if (protocol == Protocol.ANTHROPIC && request.temperature() != null && request.temperature() > 1) {
                throw new GatewayException(GatewayErrorCode.UNSUPPORTED_CONVERSION);
            }
            return physicalModel.getBytes(StandardCharsets.UTF_8);
        }
        @Override public ChatResponse decodeResponse(byte[] payload) {
            if (decodeFailure != null) { throw new GatewayException(decodeFailure); }
            if (failDecode) { throw new GatewayException(GatewayErrorCode.PROTOCOL_CONVERSION_ERROR); }
            return new ChatResponse("response", new String(payload, StandardCharsets.UTF_8), FinishReason.STOP, null);
        }
        @Override public byte[] encodeResponse(ChatResponse response, String logicalModel) { throw new UnsupportedOperationException(); }
        @Override public byte[] encodeError(GatewayErrorCode code) { throw new UnsupportedOperationException(); }
        @Override public StreamEncoder newEncoder(String model, boolean usage) { throw new UnsupportedOperationException(); }
        @Override public StreamDecoder newDecoder() {
            return new StreamDecoder() {
                private boolean done;
                @Override public List<ChatEvent> accept(SseEvent event) {
                    if (event.data().startsWith("text:")) {
                        return List.of(new ChatEvent.TextDelta(event.data().substring(5)));
                    }
                    return switch (event.data()) {
                        case "start" -> List.of(new ChatEvent.Start("stream"));
                        case "usage" -> List.of(new ChatEvent.UsageUpdate(new Usage(2, 3)));
                        case "finish" -> List.of(new ChatEvent.Finish(FinishReason.STOP));
                        case "done" -> { done = true; yield List.of(new ChatEvent.Done()); }
                        case "error" -> throw new GatewayException(GatewayErrorCode.PROTOCOL_CONVERSION_ERROR);
                        case "unsupported" -> throw new GatewayException(GatewayErrorCode.UNSUPPORTED_CONVERSION);
                        default -> List.of();
                    };
                }
                @Override public void verifyComplete() {
                    if (!done) { throw new GatewayException(GatewayErrorCode.PROTOCOL_CONVERSION_ERROR); }
                }
            };
        }
    }

    private static final class TestIoException extends IOException {
        private TestIoException(String message) { super(message); }
    }
}
