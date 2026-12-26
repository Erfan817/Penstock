package io.penstock.core;

import java.net.URI;
import java.util.Objects;
import java.util.Set;
import io.penstock.common.chat.Protocol;

/** Trusted, startup-only channel configuration. Credentials never enter diagnostics. */
public record UpstreamChannel(String id, Protocol protocol, URI baseUrl, String physicalModel, String apiKey) {
    public UpstreamChannel {
        Objects.requireNonNull(id);
        Objects.requireNonNull(protocol);
        Objects.requireNonNull(baseUrl);
        Objects.requireNonNull(physicalModel);
        Objects.requireNonNull(apiKey);
        if (!id.matches("[A-Za-z0-9_-]{1,64}") || physicalModel.isBlank() || physicalModel.length() > 128
                || apiKey.isBlank() || apiKey.length() > 4096 || apiKey.contains("\r") || apiKey.contains("\n")) {
            throw new IllegalArgumentException("Invalid channel configuration");
        }
        var host = baseUrl.getHost();
        var loopback = host != null && Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host);
        if (host == null || baseUrl.getUserInfo() != null || baseUrl.getQuery() != null
                || baseUrl.getFragment() != null || !(baseUrl.getPath().isEmpty() || baseUrl.getPath().equals("/"))
                || !("https".equals(baseUrl.getScheme()) || ("http".equals(baseUrl.getScheme()) && loopback))) {
            throw new IllegalArgumentException("Channel requires an HTTPS origin or local HTTP origin");
        }
    }

    public URI endpoint() {
        return baseUrl.resolve(protocol == Protocol.OPENAI ? "/v1/chat/completions" : "/v1/messages");
    }

    @Override
    public String toString() {
        return "UpstreamChannel[protocol=" + protocol + "]";
    }
}
