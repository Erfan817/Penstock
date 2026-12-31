package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.ContractSupport.*;
import static io.penstock.common.error.GatewayErrorCode.*;
import static org.assertj.core.api.Assertions.*;

import java.util.stream.Stream;
import io.penstock.common.chat.*;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.protocol.ProtocolCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

class ResponseContractTest {
    static Stream<ProtocolCodec> codecs() { return RequestContractTest.codecs(); }

    @Test
    void readsRealOpenAiResponse() {
        ChatResponse response = new OpenAiCodec().decodeResponse(bytes("""
                {"id":"chatcmpl-123","object":"chat.completion","created":1730000000,"model":"physical",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"你好🌊"},"logprobs":null,"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":3,"total_tokens":13}}
                """));
        assertThat(response).isEqualTo(new ChatResponse("chatcmpl-123", "你好🌊", FinishReason.STOP, new Usage(10, 3)));
    }

    @Test
    void readsRealAnthropicResponseWithMultipleTextBlocks() {
        ChatResponse response = new AnthropicCodec().decodeResponse(bytes("""
                {"id":"msg_123","type":"message","role":"assistant","model":"physical",
                 "content":[{"type":"text","text":"你好"},{"type":"text","text":"🌊"}],
                 "stop_reason":"stop_sequence","stop_sequence":"END","usage":{"input_tokens":10,"output_tokens":3}}
                """));
        assertThat(response).isEqualTo(new ChatResponse("msg_123", "你好🌊", FinishReason.STOP, new Usage(10, 3)));
    }

    static Stream<Arguments> responses() {
        return codecs().flatMap(codec -> Stream.of(FinishReason.values()).flatMap(reason ->
                Stream.of(null, new Usage(0, 0), new Usage(17, 6)).map(usage -> Arguments.of(codec, reason, usage))));
    }

    @ParameterizedTest
    @MethodSource("responses")
    void roundTripsAllProtocolsReasonsAndOptionalUsage(ProtocolCodec codec, FinishReason reason, Usage usage) {
        ChatResponse response = new ChatResponse("completion-id", "中\n🌊é\"\\", reason, usage);
        byte[] encoded = codec.encodeResponse(response, "logical");
        assertThat(json(encoded).path("model").stringValue()).isEqualTo("logical");
        assertThat(codec.decodeResponse(encoded)).isEqualTo(response);
        for (ProtocolCodec target : codecs().toList()) {
            assertThat(target.decodeResponse(target.encodeResponse(codec.decodeResponse(encoded), "logical"))).isEqualTo(response);
        }
        if (usage == null) { assertThat(json(encoded).has("usage")).isFalse(); }
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void acceptsEmptyTextAndUnknownUsage(ProtocolCodec codec) {
        ChatResponse response = new ChatResponse("id", "", FinishReason.STOP, null);
        assertThat(codec.decodeResponse(codec.encodeResponse(response, "m"))).isEqualTo(response);
        var body = json(codec.encodeResponse(response, "m")).asObject();
        body.putNull("usage");
        assertThat(codec.decodeResponse(bytes(body)).usage()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"input_tokens\":5}", "{\"output_tokens\":7}"})
    void partialUsageIsUnknown(String usage) {
        var codec = new AnthropicCodec();
        var body = json(codec.encodeResponse(new ChatResponse("id", "text", FinishReason.STOP, null), "m")).asObject();
        body.set("usage", json(usage));
        assertThat(codec.decodeResponse(bytes(body)).usage()).isNull();
    }

    @Test
    void rejectsAnthropicResponseWhenCacheTokensMakeUsageIncomplete() {
        var codec = new AnthropicCodec();
        var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
        root.set("usage", json("{\"input_tokens\":0,\"cache_read_input_tokens\":1000,\"cache_creation_input_tokens\":0,\"output_tokens\":10}"));
        error(UNSUPPORTED_CONVERSION, () -> codec.decodeResponse(bytes(root)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"cache_read_input_tokens", "cache_creation_input_tokens"})
    void rejectsNonZeroAnthropicCacheTokenCounts(String field) {
        var codec = new AnthropicCodec();
        for (String count : new String[] {"1", "1000"}) {
            var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
            root.set("usage", json("{\"input_tokens\":0,\"output_tokens\":10,\"" + field + "\":" + count + "}"));
            error(UNSUPPORTED_CONVERSION, () -> codec.decodeResponse(bytes(root)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cache_read_input_tokens", "cache_creation_input_tokens"})
    void acceptsZeroNullAndAbsentAnthropicCacheTokenCounts(String field) {
        var codec = new AnthropicCodec();
        for (String suffix : new String[] {"", ",\"" + field + "\":null", ",\"" + field + "\":0"}) {
            var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
            root.set("usage", json("{\"input_tokens\":10,\"output_tokens\":3" + suffix + "}"));
            assertThat(codec.decodeResponse(bytes(root)).usage()).isEqualTo(new Usage(10, 3));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cache_read_input_tokens", "cache_creation_input_tokens"})
    void rejectsInvalidAnthropicCacheTokenCounts(String field) {
        var codec = new AnthropicCodec();
        for (String count : new String[] {"-1", "1.5", "\"0\"", "false", "9223372036854775808"}) {
            var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
            root.set("usage", json("{\"input_tokens\":10,\"output_tokens\":3,\"" + field + "\":" + count + "}"));
            error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(root)));
        }
    }

    @ParameterizedTest
    @EnumSource(GatewayErrorCode.class)
    void errorsOnlyContainStablePublicMessages(GatewayErrorCode code) {
        for (ProtocolCodec codec : codecs().toList()) {
            JsonNode root = json(codec.encodeError(code));
            assertThat(root.at("/error/message").stringValue()).isEqualTo(code.defaultMessage());
            assertThat(root.at("/error/code").stringValue()).isEqualTo(code.name());
            assertThat(root.at("/error/type").stringValue()).isNotBlank();
            if (code == BILLING_REQUEST_CONFLICT) {
                assertThat(root.at("/error/type").stringValue()).isEqualTo("invalid_request_error");
            }
            if (codec instanceof AnthropicCodec) { assertThat(root.path("type").stringValue()).isEqualTo("error"); }
            else { assertThat(root.at("/error/param").isNull()).isTrue(); }
        }
    }

    static Stream<Arguments> malformedResponses() {
        return Stream.of("{", "[]", "null", "{} {}", "{}", "{\"id\":\"x\",\"id\":\"y\"}")
                .flatMap(body -> codecs().map(codec -> Arguments.of(codec, body)));
    }

    @ParameterizedTest
    @MethodSource("malformedResponses")
    void malformedResponsesAreSafeProtocolErrors(ProtocolCodec codec, String body) {
        error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(body)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"bad\"", "-1", "1.5", "null", "9223372036854775808"})
    void rejectsInvalidUsageCounts(String count) {
        for (ProtocolCodec codec : codecs().toList()) {
            var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
            String input = codec instanceof OpenAiCodec ? "prompt_tokens" : "input_tokens";
            root.set("usage", json("{\"" + input + "\":" + count + "}"));
            error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(root)));
        }
    }

    @Test
    void rejectsOverflowAndInconsistentTotals() {
        var codec = new OpenAiCodec();
        for (String usage : new String[] {
                "{\"prompt_tokens\":9223372036854775807,\"completion_tokens\":1}",
                "{\"prompt_tokens\":2,\"completion_tokens\":3,\"total_tokens\":4}"}) {
            var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
            root.set("usage", json(usage));
            error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(root)));
        }
    }

    @Test
    void rejectsMalformedAndUnsupportedOpenAiResponses() {
        var codec = new OpenAiCodec();
        String template = "{\"id\":\"x\",\"choices\":[%s]}";
        for (String choice : new String[] {
                "{\"index\":0,\"message\":{\"role\":\"user\",\"content\":\"x\"},\"finish_reason\":\"stop\"}",
                "{\"index\":1,\"message\":{\"role\":\"assistant\",\"content\":\"x\"},\"finish_reason\":\"stop\"}",
                "{\"index\":0,\"message\":[],\"finish_reason\":\"stop\"}",
                "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null},\"finish_reason\":\"stop\"}",
                "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"x\"},\"finish_reason\":null}"}) {
            error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(template.formatted(choice))));
        }
        error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes("{\"id\":\"x\",\"choices\":[]}")));
        for (String reason : new String[] {"tool_calls", "content_filter", "refusal", "unknown"}) {
            error(UNSUPPORTED_CONVERSION, () -> codec.decodeResponse(bytes(template.formatted(
                    "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"x\"},\"finish_reason\":\"" + reason + "\"}"))));
        }
        error(UNSUPPORTED_CONVERSION, () -> codec.decodeResponse(bytes(template.formatted(
                "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"x\",\"refusal\":\"no\"},\"finish_reason\":\"stop\"}"))));
    }

    @Test
    void rejectsUnsupportedBlocksAndMalformedAnthropicResponses() {
        var codec = new AnthropicCodec();
        for (String type : new String[] {"thinking", "tool_use", "image", "redacted_thinking"}) {
            error(UNSUPPORTED_CONVERSION, () -> codec.decodeResponse(bytes(
                    "{\"id\":\"id\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"" + type + "\"}],\"stop_reason\":\"end_turn\"}")));
        }
        for (String field : new String[] {"\"id\":\"\"", "\"id\":\"" + "a".repeat(257) + "\"",
                "\"type\":\"wrong\"", "\"role\":\"user\"", "\"stop_sequence\":1", "\"usage\":[]"}) {
            var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
            var replacement = json("{" + field + "}");
            replacement.properties().forEach(entry -> root.set(entry.getKey(), entry.getValue()));
            error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(root)));
        }
    }

    @Test
    void acceptsEmptyOptionalOpenAiFieldsButRejectsRealUnsupportedContent() {
        var codec = new OpenAiCodec();
        var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
        var message = root.at("/choices/0/message").asObject();
        for (String name : new String[] {"refusal", "tool_calls", "function_call", "reasoning", "reasoning_content", "audio"}) {
            message.putNull(name);
        }
        message.putArray("annotations");
        assertThat(codec.decodeResponse(bytes(root)).text()).isEqualTo("x");
        message.putArray("annotations").addObject().put("type", "url_citation");
        error(UNSUPPORTED_CONVERSION, () -> codec.decodeResponse(bytes(root)));
        message.put("annotations", 1);
        error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(root)));
        for (ProtocolCodec target : codecs().toList()) {
            error(UPSTREAM_ERROR, () -> target.decodeResponse(bytes("{\"error\":{\"message\":\"private details\"}}")));
        }
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void validatesKnownResponseMetadata(ProtocolCodec codec) {
        for (String field : codec instanceof OpenAiCodec
                ? new String[] {"\"model\":5", "\"created\":-1", "\"object\":\"unknown\""}
                : new String[] {"\"model\":5"}) {
            var root = json(codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), "m")).asObject();
            json("{" + field + "}").properties().forEach(entry -> root.set(entry.getKey(), entry.getValue()));
            error(PROTOCOL_CONVERSION_ERROR, () -> codec.decodeResponse(bytes(root)));
        }
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void declaresTextOnlyAndValidatesOutputModel(ProtocolCodec codec) {
        assertThat(codec.capabilities().protocol()).isEqualTo(codec.protocol());
        assertThat(codec.capabilities().text()).isTrue();
        assertThat(codec.capabilities().streaming()).isTrue();
        assertThat(codec.capabilities().images()).isFalse();
        assertThat(codec.capabilities().tools()).isFalse();
        assertThat(codec.capabilities().structuredOutput()).isFalse();
        assertThat(codec.capabilities().reasoning()).isFalse();
        error(PROTOCOL_CONVERSION_ERROR, () -> codec.encodeResponse(new ChatResponse("id", "x", FinishReason.STOP, null), " "));
        error(INVALID_REQUEST, () -> codec.newEncoder("", true));
    }
}
