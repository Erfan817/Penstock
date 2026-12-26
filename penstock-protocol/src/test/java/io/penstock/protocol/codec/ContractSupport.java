package io.penstock.protocol.codec;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import io.penstock.common.chat.ChatEvent;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.SseEvent;
import io.penstock.common.protocol.StreamDecoder;
import io.penstock.common.protocol.StreamEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class ContractSupport {
    private static final JsonMapper JSON = new JsonMapper();

    static byte[] bytes(String json) { return json.getBytes(UTF_8); }
    static JsonNode json(byte[] bytes) { return JSON.readTree(bytes); }
    static JsonNode json(String json) { return JSON.readTree(json); }
    static byte[] bytes(JsonNode json) { return JSON.writeValueAsBytes(json); }

    static void error(GatewayErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(GatewayException.class, failure -> {
            assertThat(failure.code()).isEqualTo(code);
            assertThat(failure).hasMessage(code.defaultMessage()).hasNoCause();
            assertThat(failure.getSuppressed()).isEmpty();
        });
    }

    static SseEvent open(String json) { return new SseEvent("", json); }
    static SseEvent anthropic(String type, String fields) {
        return new SseEvent(type, "{\"type\":\"" + type + "\"" + fields + "}");
    }

    static SseEvent parseFrame(String frame) {
        assertThat(frame).endsWith("\n\n");
        String event = "";
        String data = null;
        for (String line : frame.split("\n")) {
            if (line.startsWith("event: ")) { event = line.substring(7); }
            else if (line.startsWith("data: ")) {
                assertThat(data).isNull();
                data = line.substring(6);
            } else { fail("Unexpected SSE line"); }
        }
        assertThat(data).isNotNull();
        return new SseEvent(event, data);
    }

    static List<ChatEvent> transcode(List<ChatEvent> source, StreamEncoder encoder, StreamDecoder decoder) {
        List<ChatEvent> result = new ArrayList<>();
        for (ChatEvent event : source) {
            for (String frame : encoder.accept(event)) { result.addAll(decoder.accept(parseFrame(frame))); }
        }
        decoder.verifyComplete();
        return result;
    }
}
