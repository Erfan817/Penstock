package io.penstock.protocol.codec;

import static io.penstock.common.error.GatewayErrorCode.*;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.function.Supplier;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class CodecJson {
    static final int BODY_LIMIT = 10 * 1024 * 1024;
    static final int EVENT_LIMIT = 1024 * 1024;
    private static final JsonMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64)
                    .maxStringLength(BODY_LIMIT).maxNameLength(256).maxNumberLength(32).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private CodecJson() {}

    static <T> T safe(GatewayErrorCode code, Supplier<T> work) {
        try {
            return work.get();
        } catch (GatewayException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            // Jackson and IR validation diagnostics can contain user-controlled text.
            throw new GatewayException(code);
        }
    }

    static GatewayException unsupported() {
        return new GatewayException(UNSUPPORTED_CONVERSION);
    }

    static GatewayException protocol() {
        return new GatewayException(PROTOCOL_CONVERSION_ERROR);
    }

    static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }

    static JsonNode read(byte[] payload) {
        bounded(payload.length, BODY_LIMIT);
        JsonNode node = MAPPER.readTree(payload);
        object(node);
        return node;
    }

    static JsonNode readEvent(String payload) {
        bounded(payload.length(), EVENT_LIMIT);
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        bounded(bytes.length, EVENT_LIMIT);
        return read(bytes);
    }

    static void bounded(long size, int limit) {
        if (size > limit) {
            throw new GatewayException(PAYLOAD_TOO_LARGE);
        }
    }

    static ObjectNode obj() {
        return MAPPER.createObjectNode();
    }

    static byte[] write(JsonNode node) {
        serializedSize(node);
        byte[] bytes = MAPPER.writeValueAsBytes(node);
        bounded(bytes.length, BODY_LIMIT);
        return bytes;
    }

    private static long serializedSize(JsonNode node) {
        long size;
        if (node.isString()) {
            return stringSize(node.stringValue());
        } else if (node.isObject()) {
            size = 2;
            for (var entry : node.properties()) {
                size += stringSize(entry.getKey()) + 2 + serializedSize(entry.getValue());
                bounded(size - 1, BODY_LIMIT);
            }
        } else if (node.isArray()) {
            size = 2;
            for (JsonNode child : node) {
                size += serializedSize(child) + 1;
                bounded(size - 1, BODY_LIMIT);
            }
        } else {
            return node.toString().length();
        }
        return node.isEmpty() ? size : size - 1;
    }

    private static long stringSize(String value) {
        bounded(value.length(), BODY_LIMIT);
        long size = 2;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') { size += 2; }
            else if (c < 0x20) {
                size += switch (c) { case '\b', '\t', '\n', '\f', '\r' -> 2; default -> 6; };
            } else if (c < 0x80) { size++; }
            else if (c < 0x800) { size += 2; }
            else if (Character.isHighSurrogate(c)) {
                require(i + 1 < value.length());
                require(Character.isLowSurrogate(value.charAt(++i)));
                size += 4;
            } else {
                require(!Character.isLowSurrogate(c));
                size += 3;
            }
            bounded(size, BODY_LIMIT);
        }
        return size;
    }

    static String frame(String event, JsonNode node) {
        byte[] bytes = write(node);
        bounded(bytes.length, EVENT_LIMIT);
        return (event.isEmpty() ? "" : "event: " + event + "\n")
                + "data: " + new String(bytes, StandardCharsets.UTF_8) + "\n\n";
    }

    static JsonNode object(JsonNode node) {
        require(node.isObject());
        return node;
    }

    static JsonNode array(JsonNode node) {
        require(node.isArray());
        return node;
    }

    static String text(JsonNode node) {
        require(node.isString());
        return node.stringValue();
    }

    static String id(JsonNode node) {
        String value = text(node);
        require(!value.isBlank() && value.length() <= 256);
        return value;
    }

    static String model(String value) {
        require(!value.isBlank() && value.length() <= 128);
        return value;
    }

    static long integer(JsonNode node) {
        require(node.isIntegralNumber() && node.canConvertToLong());
        long result = node.longValue();
        require(result >= 0);
        return result;
    }

    static boolean bool(JsonNode node) {
        require(node.isBoolean());
        return node.booleanValue();
    }

    static double number(JsonNode node) {
        require(node.isNumber());
        double value = node.doubleValue();
        require(Double.isFinite(value));
        return value;
    }

    static void fields(JsonNode node, Set<String> allowed) {
        object(node);
        for (String name : node.propertyNames()) {
            if (!allowed.contains(name)) {
                throw unsupported();
            }
        }
    }

    static void reject(JsonNode node, String... names) {
        for (String name : names) {
            if (node.hasNonNull(name)) {
                throw unsupported();
            }
        }
    }
}
