package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.ContractSupport.*;
import static io.penstock.common.error.GatewayErrorCode.*;
import static org.assertj.core.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import io.penstock.common.chat.*;
import io.penstock.common.protocol.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class StreamEncoderTest {
    static Stream<ProtocolCodec> codecs() { return RequestContractTest.codecs(); }

    static Stream<Arguments> conversions() {
        return codecs().flatMap(source -> codecs().flatMap(target -> Stream.of(true, false).flatMap(includeUsage ->
                Stream.of(FinishReason.values()).flatMap(reason -> Stream.of(null, new Usage(5, 3))
                        .map(usage -> Arguments.of(source, target, includeUsage, reason, usage))))));
    }

    @ParameterizedTest
    @MethodSource("conversions")
    void crossesEachProtocolAndChecksActualSse(ProtocolCodec source, ProtocolCodec target, boolean includeUsage, FinishReason reason, Usage usage) {
        var input = new ArrayList<ChatEvent>();
        input.add(new ChatEvent.Start("id1"));
        input.add(new ChatEvent.TextDelta(""));
        input.add(new ChatEvent.TextDelta("中\n🌊"));
        if (usage != null) { input.add(new ChatEvent.UsageUpdate(new Usage(5, 1))); }
        input.add(new ChatEvent.TextDelta("\"\\é"));
        input.add(new ChatEvent.Finish(reason));
        if (usage != null) { input.add(new ChatEvent.UsageUpdate(usage)); }
        input.add(new ChatEvent.Done());
        List<ChatEvent> upstream = transcode(input, source.newEncoder("physical", true), source.newDecoder());
        List<ChatEvent> result = transcode(upstream, target.newEncoder("logical", includeUsage), target.newDecoder());
        assertThat(result.getFirst()).isEqualTo(new ChatEvent.Start("id1"));
        assertThat(result.stream().filter(ChatEvent.TextDelta.class::isInstance).map(ChatEvent.TextDelta.class::cast).map(ChatEvent.TextDelta::text))
                .containsExactly("中\n🌊", "\"\\é");
        assertThat(result.stream().filter(ChatEvent.Finish.class::isInstance)).containsExactly(new ChatEvent.Finish(reason));
        assertThat(result.getLast()).isEqualTo(new ChatEvent.Done());
        var usages = result.stream().filter(ChatEvent.UsageUpdate.class::isInstance).map(ChatEvent.UsageUpdate.class::cast).toList();
        if (usage != null && includeUsage) {
            assertThat(usages).containsExactly(new ChatEvent.UsageUpdate(usage));
        } else { assertThat(usages).isEmpty(); }
    }

    @Test
    void anthopicEmitsCompleteOrderAndNeverBuffersTextForUsage() {
        StreamEncoder encoder = new AnthropicCodec().newEncoder("logical", true);
        List<String> start = encoder.accept(new ChatEvent.Start("msg"));
        assertThat(start).hasSize(1);
        SseEvent startEvent = parseFrame(start.getFirst());
        assertThat(startEvent.event()).isEqualTo("message_start");
        assertThat(json(startEvent.data()).at("/message/model").stringValue()).isEqualTo("logical");
        assertThat(json(startEvent.data()).at("/message/usage").isMissingNode()).isTrue();
        assertThat(encoder.accept(new ChatEvent.TextDelta(""))).isEmpty();
        var first = encoder.accept(new ChatEvent.TextDelta("visible now"));
        assertThat(first.stream().map(ContractSupport::parseFrame).map(SseEvent::event)).containsExactly("content_block_start", "content_block_delta");
        assertThat(json(parseFrame(first.getLast()).data()).at("/delta/text").stringValue()).isEqualTo("visible now");
        assertThat(encoder.accept(new ChatEvent.TextDelta(" again"))).hasSize(1);
        assertThat(encoder.accept(new ChatEvent.Finish(FinishReason.STOP)).stream().map(ContractSupport::parseFrame).map(SseEvent::event))
                .containsExactly("content_block_stop");
        assertThat(encoder.accept(new ChatEvent.UsageUpdate(new Usage(7, 2)))).isEmpty();
        List<String> last = encoder.accept(new ChatEvent.Done());
        assertThat(last.stream().map(ContractSupport::parseFrame).map(SseEvent::event)).containsExactly("message_delta", "message_stop");
        assertThat(json(parseFrame(last.getFirst()).data()).path("usage")).isEqualTo(json("{\"input_tokens\":7,\"output_tokens\":2}"));
    }

    @Test
    void openAiEmitsRoleThenContentFinishUsageAndDone() {
        var encoder = new OpenAiCodec().newEncoder("logical", true);
        SseEvent start = parseFrame(encoder.accept(new ChatEvent.Start("c")).getFirst());
        assertThat(start.event()).isEmpty();
        var root = json(start.data());
        assertThat(root.path("object").stringValue()).isEqualTo("chat.completion.chunk");
        assertThat(root.path("created").longValue()).isPositive();
        assertThat(root.at("/choices/0/delta/role").stringValue()).isEqualTo("assistant");
        assertThat(root.at("/choices/0/finish_reason").isNull()).isTrue();
        assertThat(encoder.accept(new ChatEvent.UsageUpdate(new Usage(2, 0)))).isEmpty();
        var delta = encoder.accept(new ChatEvent.TextDelta("text"));
        assertThat(json(parseFrame(delta.getFirst()).data()).at("/choices/0/delta/content").stringValue()).isEqualTo("text");
        var finish = encoder.accept(new ChatEvent.Finish(FinishReason.LENGTH));
        assertThat(json(parseFrame(finish.getFirst()).data()).at("/choices/0/finish_reason").stringValue()).isEqualTo("length");
        encoder.accept(new ChatEvent.UsageUpdate(new Usage(2, 3)));
        var end = encoder.accept(new ChatEvent.Done());
        assertThat(end).hasSize(2);
        assertThat(json(parseFrame(end.getFirst()).data()).path("choices").isEmpty()).isTrue();
        assertThat(json(parseFrame(end.getFirst()).data()).at("/usage/total_tokens").longValue()).isEqualTo(5);
        assertThat(end.getLast()).isEqualTo("data: [DONE]\n\n");
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void emptyStreamFinishesWithNoFabricatedUsage(ProtocolCodec codec) {
        var encoder = codec.newEncoder("m", true);
        var frames = new ArrayList<String>();
        frames.addAll(encoder.accept(new ChatEvent.Start("id")));
        frames.addAll(encoder.accept(new ChatEvent.Finish(FinishReason.STOP)));
        frames.addAll(encoder.accept(new ChatEvent.Done()));
        assertThat(frames).noneMatch(frame -> frame.contains("tokens"));
        assertThat(frames).noneMatch(frame -> frame.contains("content_block"));
        var decoder = codec.newDecoder();
        frames.forEach(frame -> decoder.accept(parseFrame(frame)));
        decoder.verifyComplete();
    }

    static Stream<Arguments> invalidSequences() {
        ChatEvent start = new ChatEvent.Start("id");
        ChatEvent text = new ChatEvent.TextDelta("x");
        ChatEvent finish = new ChatEvent.Finish(FinishReason.STOP);
        ChatEvent done = new ChatEvent.Done();
        ChatEvent usage = new ChatEvent.UsageUpdate(new Usage(3, 2));
        return Stream.of(
                List.of(text), List.of(finish), List.of(done), List.of(usage),
                List.of(start, start), List.of(start, done),
                List.of(start, finish, finish), List.of(start, finish, text),
                List.of(start, finish, new ChatEvent.TextDelta("")),
                List.of(start, finish, done, done), List.of(start, finish, done, text),
                List.of(start, finish, done, usage), List.of(start, finish, done, start),
                List.of(start, usage, new ChatEvent.UsageUpdate(new Usage(2, 2))),
                List.of(start, usage, new ChatEvent.UsageUpdate(new Usage(3, 1)))
        ).flatMap(events -> codecs().map(codec -> Arguments.of(codec, events)));
    }

    @ParameterizedTest
    @MethodSource("invalidSequences")
    void rejectsInvalidEncoderSequences(ProtocolCodec codec, List<ChatEvent> events) {
        var encoder = codec.newEncoder("m", true);
        events.subList(0, events.size() - 1).forEach(encoder::accept);
        error(PROTOCOL_CONVERSION_ERROR, () -> encoder.accept(events.getLast()));
        error(PROTOCOL_CONVERSION_ERROR, () -> encoder.accept(new ChatEvent.Done()));
    }

    @ParameterizedTest
    @MethodSource("codecs")
    void encoderAndDecoderSessionsCanBeInterleavedWithoutSharingMetadata(ProtocolCodec codec) {
        var encoderA = codec.newEncoder("model-A", true);
        var encoderB = codec.newEncoder("model-B", true);
        var decoderA = codec.newDecoder();
        var decoderB = codec.newDecoder();
        var framesA = new ArrayList<>(encoderA.accept(new ChatEvent.Start("A")));
        var framesB = new ArrayList<>(encoderB.accept(new ChatEvent.Start("B")));
        encoderA.accept(new ChatEvent.UsageUpdate(new Usage(100, 20)));
        encoderB.accept(new ChatEvent.UsageUpdate(new Usage(1, 2)));
        encoderB.accept(new ChatEvent.UsageUpdate(new Usage(1, 2)));
        framesA.addAll(encoderA.accept(new ChatEvent.TextDelta("A-text")));
        framesB.addAll(encoderB.accept(new ChatEvent.TextDelta("B-text")));
        framesB.addAll(encoderB.accept(new ChatEvent.Finish(FinishReason.LENGTH)));
        framesA.addAll(encoderA.accept(new ChatEvent.Finish(FinishReason.STOP)));
        framesB.addAll(encoderB.accept(new ChatEvent.Done()));
        framesA.addAll(encoderA.accept(new ChatEvent.Done()));
        var eventsA = framesA.stream().map(ContractSupport::parseFrame).flatMap(frame -> decoderA.accept(frame).stream()).toList();
        var eventsB = framesB.stream().map(ContractSupport::parseFrame).flatMap(frame -> decoderB.accept(frame).stream()).toList();
        decoderA.verifyComplete();
        decoderB.verifyComplete();
        assertThat(eventsA).contains(new ChatEvent.Start("A"), new ChatEvent.TextDelta("A-text"), new ChatEvent.UsageUpdate(new Usage(100, 20)));
        assertThat(eventsB).contains(new ChatEvent.Start("B"), new ChatEvent.TextDelta("B-text"), new ChatEvent.UsageUpdate(new Usage(1, 2)));
        assertThat(framesA.getFirst()).contains("model-A").doesNotContain("model-B");
        assertThat(framesB.getFirst()).contains("model-B").doesNotContain("model-A");
    }
}
