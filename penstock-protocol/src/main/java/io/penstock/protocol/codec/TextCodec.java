package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.CodecJson.*;
import static io.penstock.common.error.GatewayErrorCode.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import io.penstock.common.chat.*;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.protocol.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

abstract class TextCodec implements ProtocolCodec {
    private final Protocol protocol;

    TextCodec(Protocol protocol) {
        this.protocol = protocol;
    }

    final boolean openAi() {
        return protocol == Protocol.OPENAI;
    }

    @Override
    public final Protocol protocol() {
        return protocol;
    }

    @Override
    public final CapabilityProfile capabilities() {
        return CapabilityProfile.textOnly(protocol);
    }

    @Override
    public final ChatRequest decodeRequest(byte[] payload, int defaultMaxTokens) {
        return safe(INVALID_REQUEST, () -> {
            JsonNode root = read(payload);
            Set<String> allowed = openAi()
                    ? Set.of("model", "messages", "stream", "max_tokens", "temperature", "top_p", "stop", "n", "stream_options")
                    : Set.of("model", "messages", "system", "stream", "max_tokens", "temperature", "top_p", "stop_sequences");
            fields(root, allowed);
            boolean stream = root.has("stream") && bool(root.path("stream"));
            boolean includeUsage = !openAi();
            if (root.has("n")) {
                long count = integer(root.path("n"));
                require(count >= 1);
                if (count != 1) { throw unsupported(); }
            }
            if (root.has("stream_options")) {
                JsonNode options = root.path("stream_options");
                fields(options, Set.of("include_usage"));
                require(stream);
                includeUsage = options.has("include_usage") && bool(options.path("include_usage"));
            }
            List<ChatMessage> messages = new ArrayList<>();
            if (root.has("system")) {
                JsonNode system = root.path("system");
                if (system.isArray()) {
                    require(system.size() <= 1024);
                    for (JsonNode block : system) {
                        messages.add(new ChatMessage(ChatMessage.Role.SYSTEM, textBlock(block)));
                    }
                } else {
                    messages.add(new ChatMessage(ChatMessage.Role.SYSTEM, text(system)));
                }
            }
            JsonNode wireMessages = array(root.path("messages"));
            require(!wireMessages.isEmpty() && wireMessages.size() + messages.size() <= 1024);
            for (JsonNode message : wireMessages) {
                fields(message, Set.of("role", "content"));
                ChatMessage.Role role = switch (text(message.path("role"))) {
                    case "system" -> {
                        if (!openAi()) { throw unsupported(); }
                        yield ChatMessage.Role.SYSTEM;
                    }
                    case "user" -> ChatMessage.Role.USER;
                    case "assistant" -> ChatMessage.Role.ASSISTANT;
                    default -> throw unsupported();
                };
                messages.add(new ChatMessage(role, content(message.path("content"))));
            }
            int maxTokens = defaultMaxTokens;
            if (root.has("max_tokens")) {
                long value = integer(root.path("max_tokens"));
                require(value <= 1_000_000);
                maxTokens = (int) value;
            }
            Double temperature = root.has("temperature") ? number(root.path("temperature")) : null;
            if (!openAi() && temperature != null) { require(temperature <= 1); }
            Double topP = root.has("top_p") ? number(root.path("top_p")) : null;
            List<String> stop = new ArrayList<>();
            String stopName = openAi() ? "stop" : "stop_sequences";
            if (root.has(stopName)) {
                JsonNode value = root.path(stopName);
                if (openAi() && value.isString()) {
                    stop.add(text(value));
                } else {
                    require(array(value).size() <= 4);
                    for (JsonNode item : value) { stop.add(text(item)); }
                }
            }
            return new ChatRequest(text(root.path("model")), messages, stream, includeUsage,
                    maxTokens, temperature, topP, stop);
        });
    }

    @Override
    public final byte[] encodeRequest(ChatRequest request, String physicalModel) {
        return safe(INVALID_REQUEST, () -> {
            ObjectNode root = obj().put("model", model(physicalModel)).put("stream", request.stream())
                    .put("max_tokens", request.maxTokens());
            if (request.temperature() != null) {
                if (!openAi() && request.temperature() > 1) { throw unsupported(); }
                root.put("temperature", request.temperature());
            }
            if (request.topP() != null) { root.put("top_p", request.topP()); }
            if (!request.stop().isEmpty()) {
                ArrayNode stops = root.putArray(openAi() ? "stop" : "stop_sequences");
                request.stop().forEach(stops::add);
            }
            ArrayNode messages = root.putArray("messages");
            boolean conversation = false;
            for (ChatMessage message : request.messages()) {
                if (!openAi() && message.role() == ChatMessage.Role.SYSTEM) {
                    if (conversation) { throw unsupported(); }
                    root.withArrayProperty("system").addObject().put("type", "text").put("text", message.text());
                } else {
                    conversation = true;
                    ObjectNode encoded = messages.addObject().put("role", message.role().name().toLowerCase(Locale.ROOT));
                    if (openAi()) {
                        encoded.put("content", message.text());
                    } else {
                        encoded.putArray("content").addObject().put("type", "text").put("text", message.text());
                    }
                }
            }
            if (!openAi() && messages.isEmpty()) { throw unsupported(); }
            if (openAi() && request.stream()) {
                root.putObject("stream_options").put("include_usage", true);
            }
            return write(root);
        });
    }

    @Override
    public final ChatResponse decodeResponse(byte[] payload) {
        return safe(PROTOCOL_CONVERSION_ERROR, () -> {
            JsonNode root = read(payload);
            if (root.has("error")) { throw new io.penstock.common.error.GatewayException(UPSTREAM_ERROR); }
            validateEnvelope(root, openAi(), false);
            String identifier = id(root.path("id"));
            String result;
            FinishReason reason;
            if (openAi()) {
                JsonNode choice = singleChoice(root);
                JsonNode message = object(choice.path("message"));
                assistantFields(message);
                require(text(message.path("role")).equals("assistant"));
                result = content(message.path("content"));
                reason = finish(choice.path("finish_reason"), true);
            } else {
                require(text(root.path("type")).equals("message"));
                require(text(root.path("role")).equals("assistant"));
                result = content(root.path("content"));
                reason = finish(root.path("stop_reason"), false);
                validateStopSequence(root);
            }
            UsageAccumulator usage = new UsageAccumulator(openAi());
            usage.read(root.path("usage"));
            return new ChatResponse(identifier, result, reason, usage.known());
        });
    }

    @Override
    public final byte[] encodeResponse(ChatResponse response, String logicalModel) {
        return safe(PROTOCOL_CONVERSION_ERROR, () -> {
            ObjectNode root = envelope(response.id(), model(logicalModel), openAi(), false);
            if (openAi()) {
                ObjectNode choice = root.putArray("choices").addObject().put("index", 0)
                        .put("finish_reason", finish(response.finishReason(), true));
                choice.putObject("message").put("role", "assistant").put("content", response.text());
            } else {
                root.putArray("content").addObject().put("type", "text").put("text", response.text());
                root.put("stop_reason", finish(response.finishReason(), false)).putNull("stop_sequence");
            }
            if (response.usage() != null) { root.set("usage", usage(response.usage(), openAi())); }
            return write(root);
        });
    }

    @Override
    public final byte[] encodeError(GatewayErrorCode code) {
        ObjectNode root = obj();
        if (!openAi()) { root.put("type", "error"); }
        ObjectNode error = root.putObject("error").put("type", errorType(code, openAi()))
                .put("message", code.defaultMessage()).put("code", code.name());
        if (openAi()) { error.putNull("param"); }
        return write(root);
    }

    @Override
    public final StreamEncoder newEncoder(String logicalModel, boolean includeUsage) {
        return safe(INVALID_REQUEST, () -> new TextStreamEncoder(model(logicalModel), includeUsage, openAi()));
    }

    static void validateEnvelope(JsonNode root, boolean openAi, boolean stream) {
        if (root.has("model")) { model(text(root.path("model"))); }
        if (openAi) {
            if (root.has("object")) {
                require(text(root.path("object")).equals(stream ? "chat.completion.chunk" : "chat.completion"));
            }
            if (root.has("created")) { integer(root.path("created")); }
        }
    }

    static void assistantFields(JsonNode node) {
        fields(node, Set.of("role", "content", "refusal", "annotations", "tool_calls",
                "function_call", "reasoning", "reasoning_content", "audio"));
        reject(node, "refusal", "tool_calls", "function_call", "reasoning", "reasoning_content", "audio");
        if (node.hasNonNull("annotations") && !array(node.path("annotations")).isEmpty()) {
            throw unsupported();
        }
    }

    static String content(JsonNode node) {
        if (node.isString()) { return text(node); }
        if (!node.isArray()) {
            if (node.isObject()) { throw unsupported(); }
            throw new IllegalArgumentException();
        }
        StringBuilder result = new StringBuilder();
        for (JsonNode block : node) { result.append(textBlock(block)); }
        return result.toString();
    }

    static String textBlock(JsonNode block) {
        object(block);
        String type = text(block.path("type"));
        if (!type.equals("text")) { throw unsupported(); }
        fields(block, Set.of("type", "text"));
        return text(block.path("text"));
    }

    static JsonNode singleChoice(JsonNode root) {
        JsonNode choices = array(root.path("choices"));
        require(choices.size() == 1);
        JsonNode choice = object(choices.path(0));
        require(integer(choice.path("index")) == 0);
        reject(choice, "logprobs");
        return choice;
    }

    static FinishReason finish(JsonNode node, boolean openAi) {
        return switch (text(node)) {
            case "stop" -> { require(openAi); yield FinishReason.STOP; }
            case "length" -> { require(openAi); yield FinishReason.LENGTH; }
            case "end_turn", "stop_sequence" -> { require(!openAi); yield FinishReason.STOP; }
            case "max_tokens" -> { require(!openAi); yield FinishReason.LENGTH; }
            default -> throw unsupported();
        };
    }

    static String finish(FinishReason reason, boolean openAi) {
        return switch (reason) {
            case STOP -> openAi ? "stop" : "end_turn";
            case LENGTH -> openAi ? "length" : "max_tokens";
        };
    }

    static void validateStopSequence(JsonNode node) {
        if (node.hasNonNull("stop_sequence")) { text(node.path("stop_sequence")); }
    }

    static ObjectNode envelope(String id, String model, boolean openAi, boolean stream) {
        ObjectNode root = obj().put("id", id).put("model", model);
        if (openAi) {
            root.put("object", stream ? "chat.completion.chunk" : "chat.completion")
                    .put("created", java.time.Instant.now().getEpochSecond());
        } else {
            root.put("type", "message").put("role", "assistant");
        }
        return root;
    }

    static ObjectNode usage(Usage usage, boolean openAi) {
        ObjectNode node = obj().put(openAi ? "prompt_tokens" : "input_tokens", usage.inputTokens())
                .put(openAi ? "completion_tokens" : "output_tokens", usage.outputTokens());
        if (openAi) { node.put("total_tokens", usage.totalTokens()); }
        return node;
    }

    private static String errorType(GatewayErrorCode code, boolean openAi) {
        return switch (code.httpStatus()) {
            case 400, 409, 413 -> "invalid_request_error";
            case 401 -> "authentication_error";
            case 402, 403 -> "permission_error";
            case 404 -> "not_found_error";
            case 429 -> "rate_limit_error";
            default -> openAi ? "server_error" : code == UPSTREAM_UNAVAILABLE ? "overloaded_error" : "api_error";
        };
    }
}
