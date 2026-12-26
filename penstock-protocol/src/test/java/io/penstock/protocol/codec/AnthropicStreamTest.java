package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.ContractSupport.*;
import static io.penstock.common.error.GatewayErrorCode.*;
import static org.assertj.core.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import io.penstock.common.chat.*;
import io.penstock.common.protocol.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class AnthropicStreamTest {
    static final SseEvent START = start("{\"input_tokens\":9}");
    static final SseEvent BLOCK = block(0, "");
    static final SseEvent TEXT = delta(0, "你好🌊");
    static final SseEvent STOP_BLOCK = stopBlock(0);
    static final SseEvent FINISH = finish("end_turn", "{\"output_tokens\":2}");
    static final SseEvent DONE = anthropic("message_stop", "");
    static final SseEvent PING = anthropic("ping", "");

    static SseEvent start(String usage) {
        return anthropic("message_start", ",\"message\":{\"id\":\"msg1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"stop_reason\":null,\"usage\":" + usage + "}");
    }
    static SseEvent block(int index, String text) {
        return anthropic("content_block_start", ",\"index\":" + index + ",\"content_block\":{\"type\":\"text\",\"text\":" + CodecJson.obj().put("v", text).path("v") + "}");
    }
    static SseEvent delta(int index, String text) {
        return anthropic("content_block_delta", ",\"index\":" + index + ",\"delta\":{\"type\":\"text_delta\",\"text\":" + CodecJson.obj().put("v", text).path("v") + "}");
    }
    static SseEvent stopBlock(int index) { return anthropic("content_block_stop", ",\"index\":" + index); }
    static SseEvent finish(String reason, String usage) {
        return anthropic("message_delta", ",\"delta\":{\"stop_reason\":\"" + reason + "\",\"stop_sequence\":null},\"usage\":" + usage);
    }

    @Test
    void realSseAcrossTextBlocksMergesUsageWithoutMakingMetadataVisible() {
        var decoder = new AnthropicCodec().newDecoder();
        assertThat(decoder.accept(PING)).isEmpty();
        assertThat(decoder.accept(new SseEvent("", ""))).isEmpty();
        assertThat(decoder.accept(START)).containsExactly(new ChatEvent.Start("msg1"));
        assertThat(decoder.accept(BLOCK)).isEmpty();
        assertThat(decoder.accept(delta(0, ""))).isEmpty();
        assertThat(decoder.accept(TEXT)).containsExactly(new ChatEvent.TextDelta("你好🌊"));
        assertThat(decoder.accept(PING)).isEmpty();
        assertThat(decoder.accept(STOP_BLOCK)).isEmpty();
        assertThat(decoder.accept(block(1, "初始"))).containsExactly(new ChatEvent.TextDelta("初始"));
        assertThat(decoder.accept(delta(1, "\n\"\\"))).containsExactly(new ChatEvent.TextDelta("\n\"\\"));
        assertThat(decoder.accept(stopBlock(1))).isEmpty();
        var finished = decoder.accept(FINISH);
        assertThat(finished).containsExactly(new ChatEvent.UsageUpdate(new Usage(9, 2)), new ChatEvent.Finish(FinishReason.STOP));
        assertThat(finished).noneMatch(ChatEvent::visible);
        assertThat(decoder.accept(DONE)).containsExactly(new ChatEvent.Done());
        assertThat(decoder.accept(PING)).isEmpty();
        decoder.verifyComplete();
    }

    @ParameterizedTest
    @ValueSource(strings = {"end_turn", "stop_sequence", "max_tokens"})
    void emptyTextStreamSupportsFinishReasonsAndUnknownUsage(String reason) {
        var decoder = new AnthropicCodec().newDecoder();
        var events = new ArrayList<ChatEvent>();
        for (SseEvent event : List.of(start("null"), finish(reason, "null"), DONE)) { events.addAll(decoder.accept(event)); }
        assertThat(events).containsExactly(new ChatEvent.Start("msg1"),
                new ChatEvent.Finish(reason.equals("max_tokens") ? FinishReason.LENGTH : FinishReason.STOP), new ChatEvent.Done());
        assertThat(events).noneMatch(ChatEvent::visible);
        decoder.verifyComplete();
    }

    @Test
    void initialOutputZeroIsNotFinalUntilTerminalUsageConfirmsIt() {
        var decoder = new AnthropicCodec().newDecoder();
        assertThat(decoder.accept(start("{\"input_tokens\":9,\"output_tokens\":0}")))
                .containsExactly(new ChatEvent.Start("msg1"));
        assertThat(decoder.accept(BLOCK)).isEmpty();
        assertThat(decoder.accept(TEXT)).containsExactly(new ChatEvent.TextDelta("你好🌊"));
        assertThat(decoder.accept(STOP_BLOCK)).isEmpty();
        assertThat(decoder.accept(FINISH)).containsExactly(new ChatEvent.UsageUpdate(new Usage(9, 2)), new ChatEvent.Finish(FinishReason.STOP));
        assertThat(decoder.accept(DONE)).containsExactly(new ChatEvent.Done());
        decoder.verifyComplete();
    }

    @Test
    void missingTerminalUsageAfterInitialOutputZeroRemainsUnknown() {
        var decoder = new AnthropicCodec().newDecoder();
        assertThat(decoder.accept(start("{\"input_tokens\":9,\"output_tokens\":0}")))
                .containsExactly(new ChatEvent.Start("msg1"));
        assertThat(decoder.accept(BLOCK)).isEmpty();
        assertThat(decoder.accept(TEXT)).containsExactly(new ChatEvent.TextDelta("你好🌊"));
        assertThat(decoder.accept(STOP_BLOCK)).isEmpty();
        assertThat(decoder.accept(anthropic("message_delta",
                ",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null}")))
                .containsExactly(new ChatEvent.Finish(FinishReason.STOP));
        assertThat(decoder.accept(DONE)).containsExactly(new ChatEvent.Done());
        decoder.verifyComplete();

        var emptyUsage = new AnthropicCodec().newDecoder();
        emptyUsage.accept(START);
        assertThat(emptyUsage.accept(finish("end_turn", "{}"))).containsExactly(new ChatEvent.Finish(FinishReason.STOP));
        emptyUsage.accept(DONE);
        emptyUsage.verifyComplete();
    }

    @Test
    void terminalUsageWithOnlyInputAfterInitialOutputZeroRemainsUnknown() {
        var decoder = new AnthropicCodec().newDecoder();
        assertThat(decoder.accept(start("{\"input_tokens\":9,\"output_tokens\":0}")))
                .containsExactly(new ChatEvent.Start("msg1"));
        decoder.accept(BLOCK);
        decoder.accept(TEXT);
        decoder.accept(STOP_BLOCK);
        assertThat(decoder.accept(finish("end_turn", "{\"input_tokens\":9}")))
                .containsExactly(new ChatEvent.Finish(FinishReason.STOP));
        assertThat(decoder.accept(DONE)).containsExactly(new ChatEvent.Done());
        decoder.verifyComplete();
    }

    @Test
    void terminalUsageWithExplicitZeroOutputConfirmsFinalUsage() {
        var decoder = new AnthropicCodec().newDecoder();
        assertThat(decoder.accept(start("{\"input_tokens\":9,\"output_tokens\":0}")))
                .containsExactly(new ChatEvent.Start("msg1"));
        decoder.accept(BLOCK);
        decoder.accept(TEXT);
        decoder.accept(STOP_BLOCK);
        assertThat(decoder.accept(finish("end_turn", "{\"output_tokens\":0}")))
                .containsExactly(new ChatEvent.UsageUpdate(new Usage(9, 0)), new ChatEvent.Finish(FinishReason.STOP));
        assertThat(decoder.accept(DONE)).containsExactly(new ChatEvent.Done());
        decoder.verifyComplete();
    }

    static Stream<Arguments> truncated() {
        List<SseEvent> full = List.of(START, BLOCK, TEXT, STOP_BLOCK, FINISH, DONE);
        return IntStream.range(0, full.size()).mapToObj(i -> Arguments.of(full.subList(0, i)));
    }

    @ParameterizedTest
    @MethodSource("truncated")
    void allTruncatedPrefixesFailVerification(List<SseEvent> sequence) {
        var decoder = new AnthropicCodec().newDecoder();
        sequence.forEach(decoder::accept);
        error(PROTOCOL_CONVERSION_ERROR, decoder::verifyComplete);
    }

    static Stream<Arguments> invalidSequences() {
        return Stream.of(
                List.of(BLOCK), List.of(TEXT), List.of(STOP_BLOCK), List.of(FINISH), List.of(DONE),
                List.of(START, START), List.of(START, DONE), List.of(START, TEXT), List.of(START, STOP_BLOCK),
                List.of(START, BLOCK, BLOCK), List.of(START, BLOCK, FINISH),
                List.of(START, BLOCK, delta(1, "x")), List.of(START, BLOCK, stopBlock(1)),
                List.of(START, block(1, "x")),
                List.of(START, BLOCK, STOP_BLOCK, BLOCK), List.of(START, BLOCK, STOP_BLOCK, TEXT),
                List.of(START, BLOCK, STOP_BLOCK, STOP_BLOCK),
                List.of(START, FINISH, FINISH), List.of(START, FINISH, BLOCK),
                List.of(START, FINISH, TEXT), List.of(START, FINISH, STOP_BLOCK),
                List.of(START, FINISH, DONE, DONE), List.of(START, FINISH, DONE, START),
                List.of(start("{\"input_tokens\":5,\"output_tokens\":2}"), finish("end_turn", "{\"output_tokens\":1}"))
        ).map(Arguments::of);
    }

    @ParameterizedTest
    @MethodSource("invalidSequences")
    void rejectsInvalidSequencesAndKeepsSessionsIndependent(List<SseEvent> sequence) {
        var decoder = new AnthropicCodec().newDecoder();
        sequence.subList(0, sequence.size() - 1).forEach(decoder::accept);
        error(PROTOCOL_CONVERSION_ERROR, () -> decoder.accept(sequence.getLast()));
        error(PROTOCOL_CONVERSION_ERROR, decoder::verifyComplete);
        error(PROTOCOL_CONVERSION_ERROR, () -> decoder.accept(DONE));
        var fresh = new AnthropicCodec().newDecoder();
        List.of(START, FINISH, DONE).forEach(fresh::accept);
        fresh.verifyComplete();
    }

    @Test
    void rejectsMalformedSseTypeAndProviderErrorsSafely() {
        error(PROTOCOL_CONVERSION_ERROR, () -> new AnthropicCodec().newDecoder().accept(new SseEvent("ping", START.data())));
        error(PROTOCOL_CONVERSION_ERROR, () -> new AnthropicCodec().newDecoder().accept(new SseEvent("", START.data())));
        error(PROTOCOL_CONVERSION_ERROR, () -> new AnthropicCodec().newDecoder().accept(new SseEvent("message_start", "{")));
        error(UPSTREAM_ERROR, () -> new AnthropicCodec().newDecoder().accept(anthropic("error", ",\"error\":{\"message\":\"private body\"}")));
        error(UNSUPPORTED_CONVERSION, () -> new AnthropicCodec().newDecoder().accept(anthropic("unknown", "")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tool_use", "thinking", "redacted_thinking", "image"})
    void refusesUnsupportedBlocks(String type) {
        var decoder = new AnthropicCodec().newDecoder();
        decoder.accept(START);
        error(UNSUPPORTED_CONVERSION, () -> decoder.accept(anthropic("content_block_start",
                ",\"index\":0,\"content_block\":{\"type\":\"" + type + "\"}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"input_json_delta", "thinking_delta", "signature_delta"})
    void refusesUnsupportedDeltas(String type) {
        var decoder = new AnthropicCodec().newDecoder();
        decoder.accept(START);
        decoder.accept(BLOCK);
        error(UNSUPPORTED_CONVERSION, () -> decoder.accept(anthropic("content_block_delta",
                ",\"index\":0,\"delta\":{\"type\":\"" + type + "\"}")));
    }

    @Test
    void acceptsUsageOnlyUpdatesBeforeAndAfterFinish() {
        var decoder = new AnthropicCodec().newDecoder();
        decoder.accept(START);
        SseEvent update = anthropic("message_delta", ",\"delta\":{\"stop_reason\":null},\"usage\":{\"output_tokens\":1}");
        assertThat(decoder.accept(update)).containsExactly(new ChatEvent.UsageUpdate(new Usage(9, 1)));
        decoder.accept(FINISH);
        SseEvent late = anthropic("message_delta", ",\"delta\":{},\"usage\":{\"output_tokens\":3}");
        assertThat(decoder.accept(late)).containsExactly(new ChatEvent.UsageUpdate(new Usage(9, 3)));
        decoder.accept(DONE);
        decoder.verifyComplete();
        var invalid = new AnthropicCodec().newDecoder();
        invalid.accept(START);
        error(PROTOCOL_CONVERSION_ERROR, () -> invalid.accept(anthropic("message_delta", ",\"delta\":{}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"cache_read_input_tokens", "cache_creation_input_tokens"})
    void rejectsNonZeroCacheTokenCountsInStreams(String field) {
        var started = new AnthropicCodec().newDecoder();
        error(UNSUPPORTED_CONVERSION, () -> started.accept(start("{\"input_tokens\":0,\"output_tokens\":10,\"" + field + "\":1000}")));
        var delta = new AnthropicCodec().newDecoder();
        delta.accept(START);
        error(UNSUPPORTED_CONVERSION, () -> delta.accept(finish("end_turn", "{\"output_tokens\":10,\"" + field + "\":1000}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"cache_read_input_tokens", "cache_creation_input_tokens"})
    void acceptsZeroNullAndAbsentCacheTokenCountsInStreams(String field) {
        var decoder = new AnthropicCodec().newDecoder();
        assertThat(decoder.accept(start("{\"input_tokens\":0,\"" + field + "\":0}")))
                .containsExactly(new ChatEvent.Start("msg1"));
        assertThat(decoder.accept(finish("end_turn", "{\"output_tokens\":10,\"" + field + "\":null}")))
                .containsExactly(new ChatEvent.UsageUpdate(new Usage(0, 10)), new ChatEvent.Finish(FinishReason.STOP));
        decoder.accept(DONE);
        decoder.verifyComplete();
        var legacy = new AnthropicCodec().newDecoder();
        assertThat(legacy.accept(START)).containsExactly(new ChatEvent.Start("msg1"));
        assertThat(legacy.accept(FINISH)).containsExactly(new ChatEvent.UsageUpdate(new Usage(9, 2)), new ChatEvent.Finish(FinishReason.STOP));
        legacy.accept(DONE);
        legacy.verifyComplete();
    }

    @Test
    void rejectsMalformedMessageStartAndDeltaFields() {
        for (String field : new String[] {"\"type\":\"wrong\"", "\"role\":\"user\"",
                "\"content\":[{\"type\":\"text\",\"text\":\"x\"}]", "\"stop_reason\":\"end_turn\""}) {
            var root = json(START.data()).asObject();
            json("{" + field + "}").properties().forEach(entry -> root.path("message").asObject().set(entry.getKey(), entry.getValue()));
            error(PROTOCOL_CONVERSION_ERROR, () -> new AnthropicCodec().newDecoder().accept(new SseEvent("message_start", root.toString())));
        }
        var decoder = new AnthropicCodec().newDecoder();
        decoder.accept(START);
        decoder.accept(BLOCK);
        error(PROTOCOL_CONVERSION_ERROR, () -> decoder.accept(anthropic("content_block_delta",
                ",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":9}")));
    }
}
