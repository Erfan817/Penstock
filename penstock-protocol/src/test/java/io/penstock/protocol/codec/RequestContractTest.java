package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.ContractSupport.*;
import static io.penstock.common.error.GatewayErrorCode.*;
import static org.assertj.core.api.Assertions.*;

import java.util.List;
import java.util.stream.Stream;
import io.penstock.common.chat.*;
import io.penstock.common.protocol.ProtocolCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

class RequestContractTest {
    static Stream<ProtocolCodec> codecs() { return Stream.of(new OpenAiCodec(), new AnthropicCodec()); }

    @Test
    void decodesRealOpenAiTextAndSamplingOptions() {
        ChatRequest request = new OpenAiCodec().decodeRequest(bytes("""
                {"model":"logical","messages":[
                  {"role":"system","content":"系统规则"},
                  {"role":"user","content":[{"type":"text","text":"你好🌊"},{"type":"text","text":"后续"}]},
                  {"role":"assistant","content":"前文"}],
                 "stream":true,"n":1,"stream_options":{"include_usage":true},
                 "max_tokens":123,"temperature":0.4,"top_p":0.9,"stop":["结束","END"]}
                """), 32);
        assertThat(request).isEqualTo(new ChatRequest("logical", List.of(
                new ChatMessage(ChatMessage.Role.SYSTEM, "系统规则"),
                new ChatMessage(ChatMessage.Role.USER, "你好🌊后续"),
                new ChatMessage(ChatMessage.Role.ASSISTANT, "前文")), true, true, 123, 0.4, 0.9, List.of("结束", "END")));
    }

    @Test
    void decodesAnthropicSystemBlocksInOrder() {
        ChatRequest request = new AnthropicCodec().decodeRequest(bytes("""
                {"model":"logical","system":[{"type":"text","text":"第一条"},{"type":"text","text":"第二条"}],
                 "messages":[{"role":"user","content":"你好"},{"role":"assistant","content":[{"type":"text","text":"回答"}]}],
                 "stream":true,"max_tokens":42,"stop_sequences":["停"],"temperature":1,"top_p":0}
                """), 50);
        assertThat(request.messages()).extracting(ChatMessage::text).containsExactly("第一条", "第二条", "你好", "回答");
        assertThat(request.includeUsage()).isTrue();
        assertThat(request.stop()).containsExactly("停");
        assertThat(request.maxTokens()).isEqualTo(42);
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void requestCrossProtocolRoundTrip(ProtocolCodec source) {
        ChatRequest request = new ChatRequest("logical", List.of(
                new ChatMessage(ChatMessage.Role.SYSTEM, "规则一"), new ChatMessage(ChatMessage.Role.SYSTEM, "规则二"),
                new ChatMessage(ChatMessage.Role.USER, "问题🌊\n\"\\"), new ChatMessage(ChatMessage.Role.ASSISTANT, "上文")),
                true, true, 120, 0.8, 0.95, List.of("终止"));
        ChatRequest decoded = source.decodeRequest(source.encodeRequest(request, "physical"), 64);
        assertThat(decoded).isEqualTo(new ChatRequest("physical", request.messages(), true, true, 120, 0.8, 0.95, request.stop()));
        for (ProtocolCodec target : codecs().toList()) {
            ChatRequest again = target.decodeRequest(target.encodeRequest(decoded, "next"), 1);
            assertThat(again.messages()).isEqualTo(request.messages());
            assertThat(again.maxTokens()).isEqualTo(120);
        }
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void defaultAndMinimalRequest(ProtocolCodec codec) {
        ChatRequest request = codec.decodeRequest(bytes("{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}"), 64);
        assertThat(request.stream()).isFalse();
        assertThat(request.maxTokens()).isEqualTo(64);
        assertThat(request.temperature()).isNull();
        assertThat(request.topP()).isNull();
        assertThat(request.stop()).isEmpty();
        JsonNode upstream = json(codec.encodeRequest(request, "p"));
        assertThat(upstream.path("model").stringValue()).isEqualTo("p");
        assertThat(upstream.has("stream_options")).isFalse();
        assertThat(upstream.has("temperature")).isFalse();
        assertThat(upstream.has("top_p")).isFalse();
        assertThat(upstream.has("stop")).isFalse();
    }

    @Test
    void acceptsSystemStringAndStopString() {
        ChatRequest anthropic = new AnthropicCodec().decodeRequest(bytes("{\"model\":\"m\",\"system\":\"rules\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}"), 16);
        assertThat(anthropic.messages().getFirst()).isEqualTo(new ChatMessage(ChatMessage.Role.SYSTEM, "rules"));
        ChatRequest open = new OpenAiCodec().decodeRequest(bytes("{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"stop\":\"end\"}"), 16);
        assertThat(open.stop()).containsExactly("end");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"include_usage\":false}"})
    void alwaysRequestsUpstreamUsageIndependentlyOfClientPreference(String options) {
        ChatRequest request = new OpenAiCodec().decodeRequest(bytes("{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"stream\":true,\"stream_options\":" + options + "}"), 8);
        assertThat(request.includeUsage()).isFalse();
        assertThat(json(new OpenAiCodec().encodeRequest(request, "p")).at("/stream_options/include_usage").booleanValue()).isTrue();
    }

    @Test
    void openAiPreservesMiddleSystemAndAnthropicRejectsIt() {
        ChatRequest request = new ChatRequest("m", List.of(
                new ChatMessage(ChatMessage.Role.USER, "q"), new ChatMessage(ChatMessage.Role.SYSTEM, "late rules")),
                false, false, 8, null, null, List.of());
        OpenAiCodec codec = new OpenAiCodec();
        assertThat(codec.decodeRequest(codec.encodeRequest(request, "m"), 8)).isEqualTo(request);
        error(UNSUPPORTED_CONVERSION, () -> new AnthropicCodec().encodeRequest(request, "p"));
        ChatRequest systemOnly = new ChatRequest("m", List.of(new ChatMessage(ChatMessage.Role.SYSTEM, "r")), false, false, 8, null, null, List.of());
        error(UNSUPPORTED_CONVERSION, () -> new AnthropicCodec().encodeRequest(systemOnly, "p"));
        ChatRequest hot = new ChatRequest("m", request.messages(), false, false, 8, 1.5, null, List.of());
        error(UNSUPPORTED_CONVERSION, () -> new AnthropicCodec().encodeRequest(hot, "p"));
    }

    static Stream<Arguments> malformedRequests() {
        return Stream.of(
                "{", "[]", "null", "{} {}", "",
                "{\"model\":\"m\",\"model\":\"n\"}",
                "{\"model\":4,\"messages\":[]}",
                "{\"model\":\"m\",\"messages\":{}}",
                "{\"model\":\"m\",\"messages\":[false]}",
                "{\"model\":\"m\",\"messages\":[{\"role\":3,\"content\":\"x\"}]}",
                "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":false}]}",
                "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":[{}]}]}",
                "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":[3]}]}",
                "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"\"}]}"
        ).flatMap(payload -> codecs().map(codec -> Arguments.of(codec, payload)));
    }

    @ParameterizedTest
    @MethodSource("malformedRequests")
    void rejectsMalformedRequests(ProtocolCodec codec, String payload) {
        error(INVALID_REQUEST, () -> codec.decodeRequest(bytes(payload), 8));
    }

    static Stream<Arguments> invalidFields() {
        return Stream.of(
                "\"stream\":1", "\"max_tokens\":0", "\"max_tokens\":-1", "\"max_tokens\":1000001",
                "\"max_tokens\":9223372036854775808", "\"max_tokens\":1.5", "\"max_tokens\":\"8\"",
                "\"temperature\":-0.1", "\"temperature\":2.1", "\"temperature\":\"0.5\"", "\"temperature\":null",
                "\"temperature\":1e9999", "\"temperature\":NaN", "\"top_p\":-0.1", "\"top_p\":1.1", "\"top_p\":false",
                "\"model\":\"\"", "\"model\":\" \"", "\"model\":null", "\"messages\":[]"
        ).flatMap(field -> codecs().map(codec -> Arguments.of(codec, field)));
    }

    @ParameterizedTest
    @MethodSource("invalidFields")
    void rejectsInvalidFieldValues(ProtocolCodec codec, String field) {
        // Replace the tested property without introducing an accidental duplicate key.
        var root = json("{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}").asObject();
        if (field.startsWith("\"model\"")) { root.remove("model"); }
        if (field.startsWith("\"messages\"")) { root.remove("messages"); }
        String base = root.toString();
        error(INVALID_REQUEST, () -> codec.decodeRequest(bytes(base.substring(0, base.length() - 1) + "," + field + "}"), 8));
    }

    static Stream<Arguments> unsupportedFields() {
        return Stream.of("tools", "tool_choice", "functions", "function_call", "response_format", "reasoning",
                "reasoning_effort", "thinking", "logprobs", "modalities", "audio", "prediction", "unknown_capability")
                .flatMap(name -> codecs().map(codec -> Arguments.of(codec, name)));
    }

    @ParameterizedTest
    @MethodSource("unsupportedFields")
    void refusesUnsupportedCapabilitiesBeforeUpstream(ProtocolCodec codec, String name) {
        error(UNSUPPORTED_CONVERSION, () -> codec.decodeRequest(bytes(
                "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"" + name + "\":{}}"), 8));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"role\":\"tool\",\"content\":\"x\"}",
            "{\"role\":\"user\",\"content\":{\"text\":\"x\"}}",
            "{\"role\":\"assistant\",\"content\":\"x\",\"tool_calls\":[]}",
            "{\"role\":\"assistant\",\"content\":\"x\",\"reasoning_content\":\"hidden\"}",
            "{\"role\":\"user\",\"content\":[{\"type\":\"image_url\",\"image_url\":{}}]}",
            "{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"x\",\"cache_control\":{}}]}"})
    void refusesRichMessages(String message) {
        codecs().forEach(codec -> error(UNSUPPORTED_CONVERSION, () -> codec.decodeRequest(
                bytes("{\"model\":\"m\",\"messages\":[" + message + "]}"), 8)));
    }

    @Test
    void protocolSpecificValidation() {
        OpenAiCodec open = new OpenAiCodec();
        String base = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],";
        error(UNSUPPORTED_CONVERSION, () -> open.decodeRequest(bytes(base + "\"n\":2}"), 8));
        error(INVALID_REQUEST, () -> open.decodeRequest(bytes(base + "\"n\":\"1\"}"), 8));
        error(INVALID_REQUEST, () -> open.decodeRequest(bytes(base + "\"stream\":true,\"stream_options\":[]}"), 8));
        error(INVALID_REQUEST, () -> open.decodeRequest(bytes(base + "\"stream_options\":{}}"), 8));
        error(INVALID_REQUEST, () -> open.decodeRequest(bytes(base + "\"stream\":true,\"stream_options\":{\"include_usage\":1}}"), 8));
        error(UNSUPPORTED_CONVERSION, () -> open.decodeRequest(bytes(base + "\"stream\":true,\"stream_options\":{\"obfuscation\":true}}"), 8));
        error(INVALID_REQUEST, () -> new AnthropicCodec().decodeRequest(bytes(base + "\"temperature\":1.1}"), 8));
        error(UNSUPPORTED_CONVERSION, () -> new AnthropicCodec().decodeRequest(bytes("{\"model\":\"m\",\"messages\":[{\"role\":\"system\",\"content\":\"x\"}]}"), 8));
        for (String stop : List.of("null", "true", "[\"\"]", "[1]", "[\"a\",\"b\",\"c\",\"d\",\"e\"]", "[\"" + "s".repeat(257) + "\"]")) {
            error(INVALID_REQUEST, () -> open.decodeRequest(bytes(base + "\"stop\":" + stop + "}"), 8));
        }
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void validatesModelAndCollectionBounds(ProtocolCodec codec) {
        String request = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}";
        error(INVALID_REQUEST, () -> codec.decodeRequest(bytes(request), 0));
        error(INVALID_REQUEST, () -> codec.decodeRequest(bytes(request.replace("\"m\"", "\"" + "m".repeat(129) + "\"")), 8));
        var root = json(request).asObject();
        var messages = root.putArray("messages");
        for (int i = 0; i < 1025; i++) { messages.addObject().put("role", "user").put("content", "x"); }
        error(INVALID_REQUEST, () -> codec.decodeRequest(bytes(root), 8));
        ChatRequest ir = codec.decodeRequest(bytes(request), 8);
        error(INVALID_REQUEST, () -> codec.encodeRequest(ir, ""));
        error(INVALID_REQUEST, () -> codec.encodeRequest(ir, "m".repeat(129)));
        if (codec instanceof AnthropicCodec) {
            messages.removeAll();
            for (int i = 0; i < 1024; i++) { messages.addObject().put("role", "user").put("content", "x"); }
            root.put("system", "rules");
            error(INVALID_REQUEST, () -> codec.decodeRequest(bytes(root), 8));
        }
    }
}
