package io.penstock.common.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.CapabilityProfile;
import io.penstock.common.protocol.SseEvent;
import org.junit.jupiter.api.Test;

class ChatContractsTest {
    private static final ChatMessage MESSAGE = new ChatMessage(ChatMessage.Role.USER, "test-prompt-body");

    @Test
    void requestsDefensivelyCopyCollections() {
        var messages = new ArrayList<>(List.of(MESSAGE));
        var stop = new ArrayList<>(List.of("stop"));
        var request = request("model", messages, 32, 0.5, 0.8, stop);
        messages.clear();
        stop.clear();
        assertThat(request.messages()).containsExactly(MESSAGE);
        assertThat(request.stop()).containsExactly("stop");
        assertThatThrownBy(() -> request.messages().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.stop().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(request.model()).isEqualTo("model");
        assertThat(request.stream()).isTrue();
        assertThat(request.includeUsage()).isTrue();
        assertThat(request.maxTokens()).isEqualTo(32);
        assertThat(request.temperature()).isEqualTo(0.5);
        assertThat(request.topP()).isEqualTo(0.8);
    }

    @Test
    void modelAndMessageCountAreBounded() {
        for (var model : List.of("", " ", "x".repeat(129))) {
            assertThatThrownBy(() -> request(model, List.of(MESSAGE), 32, null, null, List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var messages : List.of(List.<ChatMessage>of(), Collections.nCopies(1025, MESSAGE))) {
            assertThatThrownBy(() -> request("model", messages, 32, null, null, List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(request("x".repeat(128), Collections.nCopies(1024, MESSAGE), 1, null, null, List.of()))
                .isNotNull();
    }

    @Test
    void outputAndSamplingValuesAreFiniteAndBounded() {
        for (var maxTokens : new int[]{-1, 0, 1_000_001}) {
            assertThatThrownBy(() -> request("model", List.of(MESSAGE), maxTokens, null, null, List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var value : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.1, 2.1}) {
            assertThatThrownBy(() -> request("model", List.of(MESSAGE), 32, value, null, List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var value : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -0.1, 1.1}) {
            assertThatThrownBy(() -> request("model", List.of(MESSAGE), 32, null, value, List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(request("model", List.of(MESSAGE), 1_000_000, 2.0, 1.0, List.of())).isNotNull();
        assertThat(request("model", List.of(MESSAGE), 1, 0.0, 0.0, List.of())).isNotNull();
    }

    @Test
    void stopSequencesAreBounded() {
        for (var stop : List.of(List.of(""), List.of("x".repeat(257)), Collections.nCopies(5, "x"))) {
            assertThatThrownBy(() -> request("model", List.of(MESSAGE), 32, null, null, stop))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(request("model", List.of(MESSAGE), 32, null, null,
                Collections.nCopies(4, "x".repeat(256)))).isNotNull();
    }

    @Test
    void textMessagesValidateTheirFields() {
        assertThatThrownBy(() -> new ChatMessage(ChatMessage.Role.USER, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatMessage(null, "text")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ChatMessage(ChatMessage.Role.USER, null)).isInstanceOf(NullPointerException.class);
        assertThat(MESSAGE.role()).isEqualTo(ChatMessage.Role.USER);
        assertThat(MESSAGE.text()).isEqualTo("test-prompt-body");
    }

    @Test
    void tokenUsageCannotBeNegativeOrOverflow() {
        assertThat(new Usage(10, 5).totalTokens()).isEqualTo(15);
        assertThat(new Usage(0, Long.MAX_VALUE).totalTokens()).isEqualTo(Long.MAX_VALUE);
        assertThatThrownBy(() -> new Usage(-1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Usage(0, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Usage(Long.MAX_VALUE, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void absentUsageRemainsUnknown() {
        var response = new ChatResponse("response", "", FinishReason.STOP, null);
        assertThat(response.usage()).isNull();
        assertThat(response.text()).isEmpty();
        assertThat(response.id()).isEqualTo("response");
        assertThat(response.finishReason()).isEqualTo(FinishReason.STOP);
        assertThat(new ChatResponse("response", "reply", FinishReason.LENGTH, new Usage(1, 2)).usage())
                .isEqualTo(new Usage(1, 2));
    }

    @Test
    void responseIdentifiersAreBounded() {
        for (var id : List.of("", " ", "x".repeat(257))) {
            assertThatThrownBy(() -> new ChatResponse(id, "", FinishReason.STOP, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ChatEvent.Start(id)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(new ChatResponse("x".repeat(256), "", FinishReason.STOP, null)).isNotNull();
        assertThat(new ChatEvent.Start("x".repeat(256))).isNotNull();
    }

    @Test
    void eventsSeparateVisibleTextFromMetadataAndCompletion() {
        assertThat(new ChatEvent.TextDelta("text").visible()).isTrue();
        assertThat(new ChatEvent.TextDelta("").visible()).isFalse();
        var start = new ChatEvent.Start("stream");
        var usage = new ChatEvent.UsageUpdate(new Usage(2, 3));
        var finish = new ChatEvent.Finish(FinishReason.LENGTH);
        for (var event : List.of(start, usage, finish, new ChatEvent.Done())) {
            assertThat(event.visible()).isFalse();
        }
        assertThat(start.id()).isEqualTo("stream");
        assertThat(usage.usage().totalTokens()).isEqualTo(5);
        assertThat(finish.reason()).isEqualTo(FinishReason.LENGTH);
    }

    @Test
    void requiredEventFieldsCannotBeNull() {
        assertThatThrownBy(() -> new ChatEvent.Start(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ChatEvent.TextDelta(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ChatEvent.UsageUpdate(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ChatEvent.Finish(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ChatResponse(null, "", FinishReason.STOP, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ChatResponse("id", null, FinishReason.STOP, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ChatResponse("id", "", null, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void capabilityProfilesExplicitlyRejectUnimplementedFeatures() {
        for (var protocol : Protocol.values()) {
            var profile = CapabilityProfile.textOnly(protocol);
            assertThat(profile.protocol()).isEqualTo(protocol);
            assertThat(profile.text()).isTrue();
            assertThat(profile.streaming()).isTrue();
            assertThat(profile.images()).isFalse();
            assertThat(profile.tools()).isFalse();
            assertThat(profile.structuredOutput()).isFalse();
            assertThat(profile.reasoning()).isFalse();
        }
        assertThatThrownBy(() -> CapabilityProfile.textOnly(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void sseEventsKeepFramingSeparateFromPayload() {
        var event = new SseEvent("message", "data");
        assertThat(event.event()).isEqualTo("message");
        assertThat(event.data()).isEqualTo("data");
        assertThatThrownBy(() -> new SseEvent(null, "")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new SseEvent("message", null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void diagnosticStringsDoNotContainContent() {
        assertThat(MESSAGE.toString()).doesNotContain("test-prompt-body");
        assertThat(request("model", List.of(MESSAGE), 32, null, null, List.of()).toString())
                .doesNotContain("test-prompt-body");
        assertThat(new ChatResponse("id", "test-reply-body", FinishReason.STOP, null).toString())
                .doesNotContain("test-reply-body");
        assertThat(new ChatEvent.TextDelta("test-reply-body").toString()).doesNotContain("test-reply-body");
        assertThat(new SseEvent("message", "test-reply-body").toString()).doesNotContain("test-reply-body");
    }

    @Test
    void metadataIsExplicitAndPreservedWithoutChangingTheOriginalRequest() {
        var metadata = new CallMetadata("01900000-0000-7000-8000-000000000001",
                "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01");
        var original = request("model", List.of(MESSAGE), 32, null, null, List.of());
        var attached = original.withMetadata(metadata);
        assertThat(original.metadata()).isNull();
        assertThat(attached.metadata()).isEqualTo(metadata);
        assertThat(attached.messages()).isEqualTo(original.messages());
        assertThat(metadata.requestId()).isEqualTo("01900000-0000-7000-8000-000000000001");
        assertThat(metadata.traceparent()).endsWith("-01");
        assertThatThrownBy(() -> original.withMetadata(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void metadataRejectsInvalidIdentifiersAndHeaderInjection() {
        String trace = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";
        String id = "01900000-0000-7000-8000-000000000001";
        for (var invalid : List.of("caller", "01900000-0000-4000-8000-000000000001",
                "01900000-0000-7000-0000-000000000001")) {
            assertThatThrownBy(() -> new CallMetadata(invalid, trace)).isInstanceOf(IllegalArgumentException.class);
        }
        for (var invalid : List.of("bad\r\nheader", "00-" + "0".repeat(32) + "-" + "2".repeat(16) + "-01",
                "00-" + "1".repeat(32) + "-" + "0".repeat(16) + "-01")) {
            assertThatThrownBy(() -> new CallMetadata(id, invalid)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void gatewayExceptionsExposeOnlyStablePublicMessages() {
        var error = new GatewayException(GatewayErrorCode.PROTOCOL_CONVERSION_ERROR);
        assertThat(error.code()).isEqualTo(GatewayErrorCode.PROTOCOL_CONVERSION_ERROR);
        assertThat(error).hasMessage("Protocol conversion failed").hasNoCause();
        assertThatThrownBy(() -> new GatewayException(null)).isInstanceOf(NullPointerException.class);
    }

    private static ChatRequest request(String model, List<ChatMessage> messages, int maxTokens,
            Double temperature, Double topP, List<String> stop) {
        return new ChatRequest(model, messages, true, true, maxTokens, temperature, topP, stop);
    }
}
