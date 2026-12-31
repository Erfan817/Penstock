package io.penstock.control;

import static io.penstock.common.error.GatewayErrorCode.INVALID_REQUEST;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayException;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.springframework.util.MultiValueMap;

/** A bounded startup projection. No gateway, configuration object or credential is retained. */
public final class AdminCatalog {
    public record ModelSpec(String name, int maxOutputTokens, List<ChannelSpec> channels) {
        public ModelSpec { channels = List.copyOf(channels); }
    }
    public record ChannelSpec(String channelId, Protocol protocol) {}

    @Schema(requiredProperties = {"id", "name", "maxOutputTokens", "channelCount"})
    public record LogicalModel(String id, String name, int maxOutputTokens, int channelCount) {}

    @Schema(requiredProperties = {"id", "logicalModelId", "logicalModelName", "channelId", "protocol"})
    public record Channel(String id, String logicalModelId, String logicalModelName, String channelId, Protocol protocol) {}

    @Schema(requiredProperties = {"items", "total", "page", "size"})
    public record Page<T>(List<T> items, int total, int page, int size) {
        public Page { items = List.copyOf(items); }
    }

    private final List<LogicalModel> models;
    private final List<Channel> channels;

    public AdminCatalog(List<ModelSpec> snapshot) {
        if (snapshot.size() > 128) { throw new IllegalArgumentException("Too many models"); }
        var modelRows = new ArrayList<LogicalModel>();
        var channelRows = new ArrayList<Channel>();
        var ids = new HashSet<String>();
        for (var model : snapshot) {
            // '.' is absent from the unpadded Base64url alphabet, even for names containing '/'.
            String id = Base64.getUrlEncoder().withoutPadding().encodeToString(model.name().getBytes(StandardCharsets.UTF_8));
            if (!ids.add(id) || model.channels().size() > 16) { throw new IllegalArgumentException("Invalid model snapshot"); }
            modelRows.add(new LogicalModel(id, model.name(), model.maxOutputTokens(), model.channels().size()));
            for (var channel : model.channels()) {
                String key = id + "." + channel.channelId();
                if (!ids.add(key)) { throw new IllegalArgumentException("Duplicate channel"); }
                channelRows.add(new Channel(key, id, model.name(), channel.channelId(), channel.protocol()));
            }
        }
        modelRows.sort(Comparator.comparing(LogicalModel::name));
        channelRows.sort(Comparator.comparing(Channel::logicalModelName).thenComparing(Channel::channelId));
        models = List.copyOf(modelRows);
        channels = List.copyOf(channelRows);
    }

    static final class NotFound extends RuntimeException {}

    LogicalModel model(String id) {
        return models.stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow(NotFound::new);
    }

    Channel channel(String id) {
        return channels.stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow(NotFound::new);
    }

    Page<LogicalModel> models(MultiValueMap<String, String> query) {
        validate(query, Set.of("page", "size", "name"));
        String name = query.getFirst("name");
        if (name != null && name.length() > 128) { throw new GatewayException(INVALID_REQUEST); }
        return page(query, models, model -> name == null || model.name().contains(name));
    }

    Page<Channel> channels(MultiValueMap<String, String> query) {
        validate(query, Set.of("page", "size", "logicalModelId", "protocol"));
        String model = query.getFirst("logicalModelId");
        if (model != null && !model.matches("[A-Za-z0-9_-]{1,512}")) { throw new GatewayException(INVALID_REQUEST); }
        String protocol = query.getFirst("protocol");
        if (protocol != null && !Set.of("OPENAI", "ANTHROPIC").contains(protocol)) { throw new GatewayException(INVALID_REQUEST); }
        return page(query, channels, channel -> (model == null || channel.logicalModelId().equals(model))
                && (protocol == null || channel.protocol().name().equals(protocol)));
    }

    static void validate(MultiValueMap<String, String> query, Set<String> allowed) {
        query.forEach((key, values) -> {
            if (!allowed.contains(key) || values.size() != 1 || values.getFirst() == null || values.getFirst().isBlank()) {
                throw new GatewayException(INVALID_REQUEST);
            }
        });
    }

    private static <T> Page<T> page(MultiValueMap<String, String> query, List<T> source, Predicate<T> match) {
        int page = positive(query.getFirst("page"), 1);
        int size = positive(query.getFirst("size"), 20);
        if (size > 100) { throw new GatewayException(INVALID_REQUEST); }
        var filtered = source.stream().filter(match).toList();
        int start = (int) Math.min((page - 1L) * size, filtered.size());
        return new Page<>(filtered.subList(start, Math.min(start + size, filtered.size())), filtered.size(), page, size);
    }

    private static int positive(@Nullable String text, int fallback) {
        if (text == null) { return fallback; }
        if (!text.matches("[1-9][0-9]{0,9}")) { throw new GatewayException(INVALID_REQUEST); }
        try { return Integer.parseInt(text); }
        catch (NumberFormatException ignored) { throw new GatewayException(INVALID_REQUEST); }
    }
}
