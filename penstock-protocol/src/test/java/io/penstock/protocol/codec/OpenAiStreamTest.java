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

class OpenAiStreamTest {
    static final SseEvent START = open("{\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":null}]}");
    static final SseEvent FINISH = delta("{}", "\"stop\"");
    static final SseEvent DONE = open("[DONE]");

    static SseEvent delta(String delta, String finish) {
        return open("{\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + finish + "}]}");
    }

    static SseEvent usage(String usage) {
        return open("{\"id\":\"c1\",\"choices\":[],\"usage\":" + usage + "}");
    }

    @Test
    void realSseRoleTextFinishUsageAndDoneRemainDistinct() {
        StreamDecoder decoder = new OpenAiCodec().newDecoder();
        assertThat(decoder.accept(new SseEvent("", ""))).isEmpty();
        assertThat(decoder.accept(START)).containsExactly(new ChatEvent.Start("c1"));
        assertThat(decoder.accept(delta("{\"content\":\"\"}", "null"))).isEmpty();
        assertThat(decoder.accept(delta("{\"content\":null}", "null"))).isEmpty();
        var visible = decoder.accept(delta("{\"content\":\"你好🌊\\n\"}", "null"));
        assertThat(visible).containsExactly(new ChatEvent.TextDelta("你好🌊\n"));
        assertThat(visible.getFirst().visible()).isTrue();
        assertThat(decoder.accept(FINISH)).containsExactly(new ChatEvent.Finish(FinishReason.STOP));
        assertThat(decoder.accept(usage("{\"prompt_tokens\":9}"))).isEmpty();
        assertThat(decoder.accept(usage("{\"completion_tokens\":2,\"total_tokens\":11}")))
                .containsExactly(new ChatEvent.UsageUpdate(new Usage(9, 2)));
        assertThat(decoder.accept(DONE)).containsExactly(new ChatEvent.Done());
        decoder.verifyComplete();
        decoder.verifyComplete();
        assertThat(decoder.accept(new SseEvent("", ""))).isEmpty();
    }

    @Test
    void supportsInlineStartTextFinishAndUsageInOneChunk() {
        var decoder = new OpenAiCodec().newDecoder();
        List<ChatEvent> events = decoder.accept(open("""
                {"id":"c1","choices":[{"index":0,"delta":{"role":"assistant","content":"Hi"},"finish_reason":"length"}],
                 "usage":{"prompt_tokens":1,"completion_tokens":2}}
                """));
        assertThat(events).containsExactly(new ChatEvent.Start("c1"), new ChatEvent.TextDelta("Hi"),
                new ChatEvent.Finish(FinishReason.LENGTH), new ChatEvent.UsageUpdate(new Usage(1, 2)));
        assertThat(events.stream().filter(ChatEvent::visible)).hasSize(1);
        decoder.accept(DONE);
        decoder.verifyComplete();
    }

    @Test
    void missingUsageStaysUnknownAndEmptyResponsesAreLegal() {
        var decoder = new OpenAiCodec().newDecoder();
        var events = new ArrayList<ChatEvent>();
        for (SseEvent event : List.of(START, FINISH, DONE)) { events.addAll(decoder.accept(event)); }
        assertThat(events).containsExactly(new ChatEvent.Start("c1"), new ChatEvent.Finish(FinishReason.STOP), new ChatEvent.Done());
        assertThat(events).noneMatch(ChatEvent::visible);
        decoder.verifyComplete();
    }

    static Stream<Arguments> truncated() {
        List<SseEvent> complete = List.of(START, delta("{\"content\":\"x\"}", "null"), FINISH, usage("{\"prompt_tokens\":1,\"completion_tokens\":1}"), DONE);
        return IntStream.range(0, complete.size()).mapToObj(i -> Arguments.of(complete.subList(0, i)));
    }

    @ParameterizedTest
    @MethodSource("truncated")
    void transportClosureCannotReplaceDone(List<SseEvent> events) {
        var decoder = new OpenAiCodec().newDecoder();
        events.forEach(decoder::accept);
        error(PROTOCOL_CONVERSION_ERROR, decoder::verifyComplete);
    }

    static Stream<Arguments> invalidSequences() {
        return Stream.of(
                List.of(DONE), List.of(START, DONE), List.of(START, START),
                List.of(START, FINISH, FINISH),
                List.of(START, FINISH, delta("{\"content\":\"x\"}", "null")),
                List.of(START, FINISH, DONE, DONE), List.of(START, FINISH, DONE, START),
                List.of(START, usage("{\"prompt_tokens\":1,\"completion_tokens\":1}")),
                List.of(START, FINISH, usage("null")),
                List.of(START, FINISH, usage("{\"prompt_tokens\":5,\"completion_tokens\":2}"), usage("{\"prompt_tokens\":4}")),
                List.of(START, FINISH, usage("{\"prompt_tokens\":5,\"completion_tokens\":2}"), usage("{\"completion_tokens\":1}")),
                List.of(START, open("{\"id\":\"different\",\"choices\":[]}"))
        ).map(Arguments::of);
    }

    @ParameterizedTest
    @MethodSource("invalidSequences")
    void rejectsInvalidSequencesAndPoisonsSession(List<SseEvent> sequence) {
        var decoder = new OpenAiCodec().newDecoder();
        sequence.subList(0, sequence.size() - 1).forEach(decoder::accept);
        error(PROTOCOL_CONVERSION_ERROR, () -> decoder.accept(sequence.getLast()));
        error(PROTOCOL_CONVERSION_ERROR, decoder::verifyComplete);
        error(PROTOCOL_CONVERSION_ERROR, () -> decoder.accept(DONE));
        var fresh = new OpenAiCodec().newDecoder();
        List.of(START, FINISH, DONE).forEach(fresh::accept);
        fresh.verifyComplete();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{", "[]", "null", "{} {}",
            "{\"id\":\"c1\",\"id\":\"c1\",\"choices\":[]}",
            "{\"id\":1,\"choices\":[]}",
            "{\"id\":\"c1\",\"choices\":{}}",
            "{\"id\":\"c1\",\"choices\":[{\"index\":1,\"delta\":{}}]}",
            "{\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"user\"}}]}",
            "{\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":3}}]}",
            "{\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\",\"content\":\"y\"}}]}",
            "{\"id\":\"c1\",\"choices\":[{},{}]}"})
    void rejectsMalformedChunks(String chunk) {
        error(PROTOCOL_CONVERSION_ERROR, () -> new OpenAiCodec().newDecoder().accept(open(chunk)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tool_calls", "function_call", "reasoning_content", "reasoning", "refusal", "audio"})
    void refusesUnsupportedDeltaFields(String field) {
        error(UNSUPPORTED_CONVERSION, () -> new OpenAiCodec().newDecoder().accept(delta("{\"" + field + "\":[]}", "null")));
    }

    @Test
    void rejectsProviderErrorsAndUnknownSseEventsWithoutDetails() {
        error(UPSTREAM_ERROR, () -> new OpenAiCodec().newDecoder().accept(open("{\"error\":{\"message\":\"private upstream data\"}}")));
        error(PROTOCOL_CONVERSION_ERROR, () -> new OpenAiCodec().newDecoder().accept(new SseEvent("unknown", START.data())));
        var decoder = new OpenAiCodec().newDecoder();
        assertThat(decoder.accept(new SseEvent("message", START.data()))).containsExactly(new ChatEvent.Start("c1"));
        decoder.accept(FINISH);
        decoder.accept(DONE);
        decoder.verifyComplete();
    }

    @Test
    void acceptsNullOptionalDeltaAndRejectsMalformedMetadata() {
        var decoder = new OpenAiCodec().newDecoder();
        assertThat(decoder.accept(delta("{\"role\":\"assistant\",\"refusal\":null,\"annotations\":[]}", "null")))
                .containsExactly(new ChatEvent.Start("c1"));
        decoder.accept(FINISH);
        decoder.accept(DONE);
        decoder.verifyComplete();
        for (String fields : List.of("\"object\":\"wrong\"", "\"created\":-1", "\"model\":false")) {
            var root = json(START.data()).asObject();
            json("{" + fields + "}").properties().forEach(entry -> root.set(entry.getKey(), entry.getValue()));
            error(PROTOCOL_CONVERSION_ERROR, () -> new OpenAiCodec().newDecoder().accept(open(root.toString())));
        }
    }

    @Test
    void cumulativeUsageUpdatesDoNotAddRepeatedTotals() {
        var decoder = new OpenAiCodec().newDecoder();
        decoder.accept(START);
        decoder.accept(FINISH);
        assertThat(decoder.accept(usage("{\"prompt_tokens\":5,\"completion_tokens\":2}")))
                .containsExactly(new ChatEvent.UsageUpdate(new Usage(5, 2)));
        assertThat(decoder.accept(usage("{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}")))
                .containsExactly(new ChatEvent.UsageUpdate(new Usage(5, 3)));
        assertThat(decoder.accept(usage("{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}")))
                .containsExactly(new ChatEvent.UsageUpdate(new Usage(5, 3)));
        decoder.accept(DONE);
        decoder.verifyComplete();
    }
}
