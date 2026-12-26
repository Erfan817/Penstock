package io.penstock.core;

import static io.penstock.core.GatewayConfigurationTest.channel;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.penstock.common.chat.*;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

class HttpChatGatewayValidateTest {
    private static final GatewayOptions OPTIONS = new GatewayOptions(
            Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(30), 2, 2, 2);
    private final AtomicInteger requests = new AtomicInteger();

    @Test
    void validateRejectsStreamModelAndMaxTokenBeforeEncodingOrNetwork() {
        var openai = new RecordingCodec(Protocol.OPENAI, false);
        var anthropic = new RecordingCodec(Protocol.ANTHROPIC, false);
        try (var gateway = gateway(openai, anthropic)) {
            var attempt = gateway.singleAttempt("logical", "primary");
            assertCode(() -> attempt.validate(request(true)), GatewayErrorCode.INVALID_REQUEST);
            assertCode(() -> attempt.validate(new ChatRequest("other", messages(), false, false, 32,
                    null, null, List.of())), GatewayErrorCode.INVALID_REQUEST);
            assertCode(() -> attempt.validate(new ChatRequest("logical", messages(), false, false, 1025,
                    null, null, List.of())), GatewayErrorCode.INVALID_REQUEST);
            assertThat(openai.encodes).hasValue(0);
            assertThat(requests).hasValue(0);

            attempt.validate(request(false));
            assertThat(openai.encodes).hasValue(1);
            assertThat(openai.lastPhysicalModel).isEqualTo("physical-model");
            assertThat(anthropic.encodes).hasValue(0);
            assertThat(requests).hasValue(0);

            gateway.singleAttempt("logical", "backup").validate(request(false));
            assertThat(anthropic.encodes).hasValue(1);
            assertThat(openai.encodes).hasValue(1);
            assertThat(requests).hasValue(0);
        }
    }

    @Test
    void completeStillMakesOneRequestAfterAValidValidate() {
        var codec = new RecordingCodec(Protocol.OPENAI, false);
        try (var gateway = gateway(codec, new RecordingCodec(Protocol.ANTHROPIC, false))) {
            var attempt = gateway.singleAttempt("logical", "primary");
            attempt.validate(request(false));
            assertThat(requests).hasValue(0);
            assertThat(codec.encodes).hasValue(1);

            reactor.test.StepVerifier.create(reactor.adapter.JdkFlowAdapter
                            .flowPublisherToFlux(attempt.complete(request(false))))
                    .expectErrorMatches(error -> error instanceof GatewayException).verify();
            assertThat(requests).hasValue(1);
            assertThat(codec.encodes).hasValue(2);
        }
    }

    @Test
    void validateFailsFirstOnUnsupportedEncodingWithZeroRequests() {
        var codec = new RecordingCodec(Protocol.OPENAI, true);
        try (var gateway = gateway(codec, new RecordingCodec(Protocol.ANTHROPIC, false))) {
            var attempt = gateway.singleAttempt("logical", "primary");
            assertThatThrownBy(() -> attempt.validate(request(false)))
                    .isInstanceOfSatisfying(GatewayException.class,
                            error -> assertThat(error.code()).isEqualTo(GatewayErrorCode.UNSUPPORTED_CONVERSION));
            assertThat(codec.encodes).hasValue(1);
            assertThat(requests).hasValue(0);
        }
    }

    private HttpChatGateway gateway(ProtocolCodec... codecs) {
        var client = WebClient.builder().exchangeFunction(request -> {
            requests.incrementAndGet();
            return Mono.<ClientResponse>error(new AssertionError("Unexpected request"));
        }).build();
        return new HttpChatGateway(List.of(model()), List.of(codecs), OPTIONS, client, client);
    }

    private static GatewayModel model() {
        return new GatewayModel("logical", 1024, List.of(
                channel("primary", Protocol.OPENAI, "https://primary.invalid"),
                channel("backup", Protocol.ANTHROPIC, "https://backup.invalid")));
    }

    private static ChatRequest request(boolean stream) {
        return new ChatRequest("logical", messages(), stream, true, 32, null, null, List.of());
    }

    private static List<ChatMessage> messages() {
        return List.of(new ChatMessage(ChatMessage.Role.USER, "test prompt"));
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, GatewayErrorCode code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(GatewayException.class,
                error -> assertThat(error.code()).isEqualTo(code));
    }

    private static final class RecordingCodec implements ProtocolCodec {
        private final Protocol protocol;
        private final boolean rejectEncoding;
        private final AtomicInteger encodes = new AtomicInteger();
        private String lastPhysicalModel;

        private RecordingCodec(Protocol protocol, boolean rejectEncoding) {
            this.protocol = protocol;
            this.rejectEncoding = rejectEncoding;
        }

        @Override public Protocol protocol() { return protocol; }
        @Override public CapabilityProfile capabilities() { return CapabilityProfile.textOnly(protocol); }
        @Override public ChatRequest decodeRequest(byte[] payload, int defaultMaxTokens) { throw new UnsupportedOperationException(); }
        @Override public byte[] encodeRequest(ChatRequest request, String physicalModel) {
            encodes.incrementAndGet();
            lastPhysicalModel = physicalModel;
            if (rejectEncoding) { throw new GatewayException(GatewayErrorCode.UNSUPPORTED_CONVERSION); }
            return physicalModel.getBytes(StandardCharsets.UTF_8);
        }
        @Override public ChatResponse decodeResponse(byte[] payload) { throw new UnsupportedOperationException(); }
        @Override public byte[] encodeResponse(ChatResponse response, String logicalModel) { throw new UnsupportedOperationException(); }
        @Override public byte[] encodeError(GatewayErrorCode code) { throw new UnsupportedOperationException(); }
        @Override public StreamEncoder newEncoder(String logicalModel, boolean includeUsage) { throw new UnsupportedOperationException(); }
        @Override public StreamDecoder newDecoder() { throw new UnsupportedOperationException(); }
    }
}
