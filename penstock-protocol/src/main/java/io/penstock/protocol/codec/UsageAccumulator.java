package io.penstock.protocol.codec;

import static io.penstock.protocol.codec.CodecJson.*;

import io.penstock.common.chat.Usage;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** Partial provider counters stay local until both real counters have arrived. */
final class UsageAccumulator {
    private final boolean openAi;
    private @Nullable Long input;
    private @Nullable Long output;

    UsageAccumulator(boolean openAi) {
        this.openAi = openAi;
    }

    void read(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) { return; }
        object(node);
        input = update(node, openAi ? "prompt_tokens" : "input_tokens", input);
        output = update(node, openAi ? "completion_tokens" : "output_tokens", output);
        Usage current = known();
        if (openAi && node.has("total_tokens")) {
            long total = integer(node.path("total_tokens"));
            if (current != null) { require(current.totalTokens() == total); }
        }
    }

    private static @Nullable Long update(JsonNode node, String name, @Nullable Long previous) {
        if (!node.has(name)) { return previous; }
        long value = integer(node.path(name));
        if (previous != null) { require(value >= previous); }
        return value;
    }

    @Nullable Usage known() {
        return input == null || output == null ? null : new Usage(input, output);
    }
}
