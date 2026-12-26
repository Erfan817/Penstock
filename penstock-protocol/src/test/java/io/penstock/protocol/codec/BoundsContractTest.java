package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.ContractSupport.*;
import static io.penstock.common.error.GatewayErrorCode.*;
import static org.assertj.core.api.Assertions.*;

import java.util.List;
import java.util.stream.Stream;
import io.penstock.common.chat.*;
import io.penstock.common.protocol.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class BoundsContractTest {
    static Stream<ProtocolCodec> codecs() { return RequestContractTest.codecs(); }

    @ParameterizedTest
    @MethodSource("codecs")
    void checksBodyLimitsBeforeParsingOrSerializing(ProtocolCodec codec) {
        byte[] body = new byte[CodecJson.BODY_LIMIT + 1];
        error(PAYLOAD_TOO_LARGE, () -> codec.decodeRequest(body, 8));
        error(PAYLOAD_TOO_LARGE, () -> codec.decodeResponse(body));
        String huge = "x".repeat(CodecJson.BODY_LIMIT + 1);
        error(PAYLOAD_TOO_LARGE, () -> codec.encodeRequest(new ChatRequest("m",
                List.of(new ChatMessage(ChatMessage.Role.USER, huge)), false, false, 8, null, null, List.of()), "p"));
        error(PAYLOAD_TOO_LARGE, () -> codec.encodeResponse(new ChatResponse("id", huge, FinishReason.STOP, null), "m"));
        String escaped = "\u0001".repeat(CodecJson.BODY_LIMIT / 6 + 1);
        error(PAYLOAD_TOO_LARGE, () -> codec.encodeResponse(new ChatResponse("id", escaped, FinishReason.STOP, null), "m"));
        String aggregated = "x".repeat(CodecJson.BODY_LIMIT / 2);
        error(PAYLOAD_TOO_LARGE, () -> codec.encodeRequest(new ChatRequest("m", List.of(
                new ChatMessage(ChatMessage.Role.USER, aggregated), new ChatMessage(ChatMessage.Role.ASSISTANT, aggregated)),
                false, false, 8, null, null, List.of()), "p"));
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void rejectsDeepDocumentsDuplicateKeysAndLongNumbers(ProtocolCodec codec) {
        for (String payload : List.of(
                "{\"deep\":" + "[".repeat(70) + "0" + "]".repeat(70) + "}",
                "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"role\":\"assistant\",\"content\":\"private\"}]}",
                "{\"max_tokens\":" + "1".repeat(80) + "}",
                "{\"" + "n".repeat(257) + "\":0}")) {
            error(INVALID_REQUEST, () -> codec.decodeRequest(bytes(payload), 8));
            error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(payload)));
        }
        byte[] malformedUtf8 = {(byte) '{', (byte) '"', (byte) 'x', (byte) '"', (byte) ':', (byte) '"', (byte) 0xc3, (byte) 0x28, (byte) '"', (byte) '}'};
        error(INVALID_REQUEST, () -> codec.decodeRequest(malformedUtf8, 8));
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void enforcesSseCharacterAndUtf8ByteLimits(ProtocolCodec codec) {
        error(PAYLOAD_TOO_LARGE, () -> codec.newDecoder().accept(new SseEvent("", "x".repeat(CodecJson.EVENT_LIMIT + 1))));
        error(PAYLOAD_TOO_LARGE, () -> codec.newDecoder().accept(new SseEvent("", "中".repeat(CodecJson.EVENT_LIMIT / 3 + 1))));
        error(PAYLOAD_TOO_LARGE, () -> codec.newDecoder().accept(new SseEvent("e".repeat(257), "{}")));
        var encoder = codec.newEncoder("m", true);
        encoder.accept(new ChatEvent.Start("id"));
        error(PAYLOAD_TOO_LARGE, () -> encoder.accept(new ChatEvent.TextDelta("x".repeat(CodecJson.EVENT_LIMIT))));
        error(PROTOCOL_CONVERSION_ERROR, () -> encoder.accept(new ChatEvent.Done()));
        String deep = "{\"type\":\"ping\",\"v\":" + "[".repeat(70) + "0" + "]".repeat(70) + "}";
        error(PROTOCOL_CONVERSION_ERROR, () -> codec.newDecoder().accept(new SseEvent(codec instanceof AnthropicCodec ? "ping" : "", deep)));
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void roundTripsEscapesControlsAndUnicode(ProtocolCodec codec) {
        String value = "ASCII\b\t\n\f\r\u0000\u0001\u001f\"\\ é߿中🌊é";
        var response = new ChatResponse("id", value, FinishReason.STOP, null);
        assertThat(codec.decodeResponse(codec.encodeResponse(response, "m"))).isEqualTo(response);
        var events = transcode(List.of(new ChatEvent.Start("id"), new ChatEvent.TextDelta(value),
                new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done()), codec.newEncoder("m", true), codec.newDecoder());
        assertThat(events).contains(new ChatEvent.TextDelta(value));
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void invalidSurrogatesDoNotLeakOrSilentlyChangeOutput(ProtocolCodec codec) {
        for (String text : List.of("\uD800", "\uD800a", "\uDC00")) {
            error(PROTOCOL_CONVERSION_ERROR, () -> codec.encodeResponse(new ChatResponse("id", text, FinishReason.STOP, null), "m"));
        }
    }

    @Test
    void allowsExactJsonOutputBoundAndRejectsOneByteMore() {
        OpenAiCodec codec = new OpenAiCodec();
        ChatResponse empty = new ChatResponse("id", "", FinishReason.STOP, null);
        int overhead = codec.encodeResponse(empty, "m").length;
        String text = "x".repeat(CodecJson.BODY_LIMIT - overhead);
        byte[] exact = codec.encodeResponse(new ChatResponse("id", text, FinishReason.STOP, null), "m");
        assertThat(exact).hasSize(CodecJson.BODY_LIMIT);
        assertThat(codec.decodeResponse(exact).text()).hasSize(text.length());
        error(PAYLOAD_TOO_LARGE, () -> codec.encodeResponse(new ChatResponse("id", text + "x", FinishReason.STOP, null), "m"));
    }
}
