package io.penstock.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutException;
import io.penstock.common.chat.ChatCompletionAttempt;
import io.penstock.common.chat.ChatEvent;
import io.penstock.common.chat.ChatGateway;
import io.penstock.common.chat.ChatRequest;
import io.penstock.common.chat.ChatResponse;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.common.protocol.ProtocolCodec;
import io.penstock.common.protocol.SseEvent;
import org.jspecify.annotations.Nullable;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SynchronousSink;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.PrematureCloseException;
import reactor.netty.resources.ConnectionProvider;

/** Text transport with bounded resources, immutable routes and pre-content fallback only. */
public final class HttpChatGateway implements ChatGateway, AutoCloseable {
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<>() {};
    private final Map<String, GatewayModel> routes;
    private final Map<Protocol, ProtocolCodec> codecs;
    private final GatewayOptions options;
    private final WebClient jsonClient;
    private final WebClient streamClient;
    private final @Nullable ConnectionProvider connections;

    public HttpChatGateway(List<GatewayModel> models, List<ProtocolCodec> codecs, GatewayOptions options) {
        this.routes = routes(models);
        this.codecs = codecs(codecs, models);
        this.options = options;
        connections = ConnectionProvider.builder("penstock-upstream")
                .maxConnections(options.maxConnections()).pendingAcquireMaxCount(options.pendingAcquireLimit())
                .pendingAcquireTimeout(Duration.ofSeconds(3)).build();
        var http = HttpClient.create(connections).disableRetry(true).followRedirect(false)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 3000).responseTimeout(options.idleTimeout());
        jsonClient = client(http, 10 * 1024 * 1024);
        streamClient = client(http, 1024 * 1024);
    }

    HttpChatGateway(List<GatewayModel> models, List<ProtocolCodec> codecs, GatewayOptions options,
            WebClient jsonClient, WebClient streamClient) {
        this.routes = routes(models);
        this.codecs = codecs(codecs, models);
        this.options = options;
        this.jsonClient = jsonClient;
        this.streamClient = streamClient;
        connections = null;
    }

    @Override
    public List<String> models() {
        return List.copyOf(routes.keySet());
    }

    @Override
    public Flow.Publisher<ChatResponse> complete(ChatRequest request) {
        return JdkFlowAdapter.publisherToFlowPublisher(Mono.defer(() -> {
            var model = resolve(request);
            return completeAttempt(request, model, 0, new ArrayList<>()).timeout(options.maxDuration())
                    .onErrorMap(this::mapFailure);
        }).contextWrite(context -> io.penstock.core.http.RequestMetadataFilter.withMetadata(context, request.metadata())));
    }

    /** A fixed-channel attempt without application or Reactor Netty retries. */
    public ChatCompletionAttempt singleAttempt(String modelName, String channelId) {
        return singleAttempt(modelName, channelId, reactor.core.scheduler.Schedulers.immediate());
    }

    /** The caller owns the bounded scheduler for the billed wire codecs. */
    public ChatCompletionAttempt singleAttempt(String modelName, String channelId, reactor.core.scheduler.Scheduler codecsScheduler) {
        var model = routes.get(modelName);
        if (model == null) { throw new IllegalArgumentException("Unknown fixed model"); }
        var channel = model.channels().stream().filter(value -> value.id().equals(channelId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown fixed channel"));
        var codec = codecs.get(channel.protocol());
        return new ChatCompletionAttempt() {
            /** Deterministic, no-network preflight: the complete guards plus target codec encoding. */
            @Override
            public void validate(ChatRequest request) {
                checkFixedRequest(request, modelName);
                codec.encodeRequest(request, channel.physicalModel());
            }

            @Override
            public Flow.Publisher<ChatResponse> complete(ChatRequest request) {
                return JdkFlowAdapter.publisherToFlowPublisher(Mono.defer(() -> {
                    checkFixedRequest(request, modelName);
                    return Mono.fromCallable(() -> codec.encodeRequest(request, channel.physicalModel()))
                            .subscribeOn(codecsScheduler)
                            .flatMap(payload -> completeOnce(channel, payload, codecsScheduler))
                            .timeout(options.maxDuration()).onErrorMap(HttpChatGateway.this::mapFailure);
                }).contextWrite(context -> io.penstock.core.http.RequestMetadataFilter.withMetadata(context, request.metadata())));
            }
        };
    }

    private void checkFixedRequest(ChatRequest request, String modelName) {
        if (request.stream() || !request.model().equals(modelName)) {
            throw new GatewayException(GatewayErrorCode.INVALID_REQUEST);
        }
        resolve(request);
    }

    @Override
    public Flow.Publisher<ChatEvent> stream(ChatRequest request) {
        return JdkFlowAdapter.publisherToFlowPublisher(Flux.defer(() -> {
            var model = resolve(request);
            var deadline = Mono.delay(options.maxDuration())
                    .flatMap(ignored -> Mono.error(new GatewayException(GatewayErrorCode.UPSTREAM_TIMEOUT)));
            return streamAttempt(request, model, 0, new ArrayList<>()).takeUntilOther(deadline);
        }).contextWrite(context -> io.penstock.core.http.RequestMetadataFilter.withMetadata(context, request.metadata())));
    }

    private Mono<ChatResponse> completeAttempt(ChatRequest request, GatewayModel model, int index,
            List<GatewayErrorCode> failures) {
        if (index >= Math.min(model.channels().size(), options.maxAttempts())) {
            return Mono.error(exhausted(failures));
        }
        var channel = model.channels().get(index);
        var codec = codecs.get(channel.protocol());
        return Mono.defer(() -> {
            byte[] payload;
            try {
                payload = codec.encodeRequest(request, channel.physicalModel());
            } catch (GatewayException error) {
                if (error.code() == GatewayErrorCode.UNSUPPORTED_CONVERSION) {
                    failures.add(error.code());
                    return completeAttempt(request, model, index + 1, failures);
                }
                return Mono.error(error);
            }
            return completeOnce(channel, payload, reactor.core.scheduler.Schedulers.immediate()).onErrorResume(GatewayException.class, error -> {
                if (!retryable(error)) {
                    return Mono.error(error);
                }
                failures.add(error.code());
                return completeAttempt(request, model, index + 1, failures);
            });
        });
    }

    private Mono<ChatResponse> completeOnce(UpstreamChannel channel, byte[] payload, reactor.core.scheduler.Scheduler scheduler) {
        var codec = codecs.get(channel.protocol());
        return Mono.defer(() -> {
            var statusFailure = new AtomicReference<GatewayException>();
            return outbound(jsonClient, channel, payload, false)
                    .exchangeToMono(response -> {
                        if (!response.statusCode().is2xxSuccessful()) {
                            var error = statusError(response);
                            statusFailure.set(error);
                            return response.releaseBody().then(Mono.error(error));
                        }
                        return response.bodyToMono(byte[].class)
                                .switchIfEmpty(Mono.error(new GatewayException(GatewayErrorCode.PROTOCOL_CONVERSION_ERROR)))
                                .onErrorMap(this::mapBodyReadFailure)
                                .publishOn(scheduler).map(codec::decodeResponse);
                    }).timeout(options.firstTokenTimeout())
                    .onErrorMap(error -> statusFailure.get() != null ? statusFailure.get() : mapFailure(error));
        });
    }

    private Flux<ChatEvent> streamAttempt(ChatRequest request, GatewayModel model, int index,
            List<GatewayErrorCode> failures) {
        if (index >= Math.min(model.channels().size(), options.maxAttempts())) {
            return Flux.error(exhausted(failures));
        }
        var channel = model.channels().get(index);
        var codec = codecs.get(channel.protocol());
        return Flux.defer(() -> {
            byte[] payload;
            try {
                payload = codec.encodeRequest(request, channel.physicalModel());
            } catch (GatewayException error) {
                if (error.code() == GatewayErrorCode.UNSUPPORTED_CONVERSION) {
                    failures.add(error.code());
                    return streamAttempt(request, model, index + 1, failures);
                }
                return Flux.error(error);
            }
            var decoder = codec.newDecoder();
            var committed = new AtomicBoolean();
            var statusFailure = new AtomicReference<GatewayException>();
            var prefix = new ArrayList<ChatEvent>();
            var upstream = outbound(streamClient, channel, payload, true)
                    .exchangeToFlux(response -> {
                        if (!response.statusCode().is2xxSuccessful()) {
                            var error = statusError(response);
                            statusFailure.set(error);
                            return response.releaseBody().thenMany(Flux.error(error));
                        }
                        if (response.headers().contentType().filter(MediaType.TEXT_EVENT_STREAM::isCompatibleWith).isEmpty()) {
                            var error = new GatewayException(GatewayErrorCode.PROTOCOL_CONVERSION_ERROR);
                            statusFailure.set(error);
                            return response.releaseBody().thenMany(Flux.error(error));
                        }
                        return response.bodyToFlux(SSE_TYPE).onErrorMap(this::mapBodyReadFailure);
                    })
                    .timeout(options.idleTimeout())
                    .materialize()
                    .concatMapIterable(signal -> {
                        if (signal.isOnError()) { throw reactor.core.Exceptions.propagate(signal.getThrowable()); }
                        if (!signal.hasValue() || signal.get().data() == null) { return List.<ChatEvent>of(); }
                        var event = signal.get();
                        return decoder.accept(new SseEvent(event.event() == null ? "message" : event.event(), event.data()));
                    }, 1)
                    .takeUntil(event -> event instanceof ChatEvent.Done)
                    .concatWith(Flux.defer(() -> {
                        decoder.verifyComplete();
                        return Flux.empty();
                    }));
            return upstream.handle((ChatEvent event, SynchronousSink<List<ChatEvent>> sink) -> {
                        if (committed.get()) {
                            sink.next(List.of(event));
                        } else if (event.visible() || event instanceof ChatEvent.Done) {
                            prefix.add(event);
                            committed.set(true);
                            sink.next(List.copyOf(prefix));
                            prefix.clear();
                        } else if (!(event instanceof ChatEvent.TextDelta)) {
                            if (prefix.size() == 32) {
                                sink.error(new GatewayException(GatewayErrorCode.PROTOCOL_CONVERSION_ERROR));
                            } else {
                                prefix.add(event);
                            }
                        }
                    })
                    .timeout(Mono.delay(options.firstTokenTimeout()), ignored -> Mono.never())
                    .materialize()
                    .concatMapIterable(signal -> {
                        if (signal.isOnError()) { throw reactor.core.Exceptions.propagate(signal.getThrowable()); }
                        return signal.hasValue() ? signal.get() : List.<ChatEvent>of();
                    }, 1).onErrorMap(error -> statusFailure.get() != null ? statusFailure.get() : mapFailure(error))
                    .onErrorResume(GatewayException.class, error -> {
                        if (committed.get() || !retryable(error)) {
                            return Flux.error(error);
                        }
                        failures.add(error.code());
                        return streamAttempt(request, model, index + 1, failures);
                    });
        });
    }

    private WebClient.RequestHeadersSpec<?> outbound(WebClient client, UpstreamChannel channel, byte[] payload,
            boolean streaming) {
        return client.post().uri(channel.endpoint()).contentType(MediaType.APPLICATION_JSON)
                .accept(streaming ? MediaType.TEXT_EVENT_STREAM : MediaType.APPLICATION_JSON)
                .headers(headers -> {
                    if (channel.protocol() == Protocol.OPENAI) {
                        headers.setBearerAuth(channel.apiKey());
                    } else {
                        headers.set("x-api-key", channel.apiKey());
                        headers.set("anthropic-version", "2023-06-01");
                    }
                }).bodyValue(payload);
    }

    private GatewayModel resolve(ChatRequest request) {
        var model = routes.get(request.model());
        if (model == null) {
            throw new GatewayException(GatewayErrorCode.MODEL_NOT_FOUND);
        }
        if (request.maxTokens() > model.maxOutputTokens()) {
            throw new GatewayException(GatewayErrorCode.INVALID_REQUEST);
        }
        return model;
    }

    private static boolean retryable(GatewayException error) {
        return error.code() == GatewayErrorCode.UPSTREAM_TIMEOUT || error.code() == GatewayErrorCode.UPSTREAM_ERROR
                || error.code() == GatewayErrorCode.UPSTREAM_UNAVAILABLE;
    }

    private static GatewayException exhausted(List<GatewayErrorCode> failures) {
        if (!failures.isEmpty() && failures.stream()
                .allMatch(code -> code == GatewayErrorCode.UNSUPPORTED_CONVERSION)) {
            return new GatewayException(GatewayErrorCode.UNSUPPORTED_CONVERSION);
        }
        return new GatewayException(!failures.isEmpty() && failures.stream().allMatch(
                code -> code == GatewayErrorCode.UPSTREAM_TIMEOUT)
                ? GatewayErrorCode.UPSTREAM_TIMEOUT : GatewayErrorCode.UPSTREAM_UNAVAILABLE);
    }

    private static GatewayException statusError(ClientResponse response) {
        int status = response.statusCode().value();
        return new GatewayException(status == 408 ? GatewayErrorCode.UPSTREAM_TIMEOUT
                : status == 429 ? GatewayErrorCode.UPSTREAM_UNAVAILABLE
                : status >= 500 ? GatewayErrorCode.UPSTREAM_ERROR : GatewayErrorCode.UPSTREAM_REJECTED);
    }

    private GatewayException mapFailure(Throwable error) {
        if (error instanceof GatewayException gateway) {
            return gateway;
        }
        if (error instanceof DataBufferLimitException) {
            return new GatewayException(GatewayErrorCode.PAYLOAD_TOO_LARGE);
        }
        boolean transport = false;
        Throwable cause = error;
        for (int i = 0; i < 8 && cause != null; i++, cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof ReadTimeoutException) {
                return new GatewayException(GatewayErrorCode.UPSTREAM_TIMEOUT);
            }
            if (cause instanceof PrematureCloseException || cause instanceof WebClientRequestException) {
                transport = true;
            }
        }
        return new GatewayException(transport ? GatewayErrorCode.UPSTREAM_UNAVAILABLE
                : GatewayErrorCode.PROTOCOL_CONVERSION_ERROR);
    }

    /**
     * Body reads only: an IOException-family failure is an interrupted response, not a codec error.
     * The hierarchy-name check covers IOException subclasses without a java.io class dependency.
     */
    private GatewayException mapBodyReadFailure(Throwable error) {
        if (error instanceof GatewayException gateway) {
            return gateway;
        }
        Throwable cause = error;
        for (int i = 0; i < 8 && cause != null; i++, cause = cause.getCause()) {
            for (Class<?> type = cause.getClass(); type != null; type = type.getSuperclass()) {
                if (type.getName().equals("java.io.IOException")) {
                    return new GatewayException(GatewayErrorCode.UPSTREAM_UNAVAILABLE);
                }
            }
        }
        return mapFailure(error);
    }

    private static WebClient client(HttpClient http, int maxBytes) {
        return WebClient.builder().clientConnector(new ReactorClientHttpConnector(http))
                .filter(io.penstock.core.http.RequestMetadataFilter::propagate)
                .exchangeStrategies(ExchangeStrategies.builder()
                        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(maxBytes)).build()).build();
    }

    private static Map<String, GatewayModel> routes(List<GatewayModel> models) {
        if (models.isEmpty() || models.size() > 128) {
            throw new IllegalArgumentException("One to 128 models are required");
        }
        var routes = new LinkedHashMap<String, GatewayModel>();
        for (var model : models) {
            if (routes.putIfAbsent(model.name(), model) != null) {
                throw new IllegalArgumentException("Duplicate model");
            }
        }
        return java.util.Collections.unmodifiableMap(routes);
    }

    private static Map<Protocol, ProtocolCodec> codecs(List<ProtocolCodec> codecs, List<GatewayModel> models) {
        var result = new LinkedHashMap<Protocol, ProtocolCodec>();
        for (var codec : codecs) {
            if (result.putIfAbsent(codec.protocol(), codec) != null) {
                throw new IllegalArgumentException("Duplicate protocol codec");
            }
        }
        if (models.stream().flatMap(model -> model.channels().stream()).anyMatch(channel -> !result.containsKey(channel.protocol()))) {
            throw new IllegalArgumentException("Missing channel codec");
        }
        return Map.copyOf(result);
    }

    @Override
    public void close() {
        if (connections != null) {
            connections.dispose();
        }
    }
}
