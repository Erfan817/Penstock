package io.penstock.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import io.penstock.common.chat.Protocol;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "penstock.gateway.development-enabled=true", "management.server.port=0"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DevelopmentGatewayTest {
    private static final String ACCESS = "test-access-".repeat(3);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final ConcurrentLinkedQueue<JsonNode> BODIES = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<String> TRACES = new ConcurrentLinkedQueue<>();
    private static final DisposableServer UPSTREAM = HttpServer.create().host("127.0.0.1").port(0)
            .handle((request, response) -> request.receive().aggregate().asByteArray().flatMap(bytes -> {
                CALLS.incrementAndGet();
                JsonNode body = JSON.readTree(bytes);
                BODIES.add(body);
                String trace = request.requestHeaders().get("traceparent");
                if (trace != null) { TRACES.add(trace); }
                boolean anthropic = request.uri().equals("/v1/messages");
                boolean authenticated = anthropic
                        ? "test-upstream".equals(request.requestHeaders().get("x-api-key"))
                            && request.requestHeaders().get("Authorization") == null
                            && "2023-06-01".equals(request.requestHeaders().get("anthropic-version"))
                        : "Bearer test-upstream".equals(request.requestHeaders().get("Authorization"))
                            && request.requestHeaders().get("x-api-key") == null;
                if (!authenticated) { return response.status(401).sendString(reactor.core.publisher.Mono.just("denied")).then(); }
                if (body.path("model").asString().equals("reject")) {
                    return response.status(429).sendString(reactor.core.publisher.Mono.just("test-private-provider-error")).then();
                }
                boolean streaming = body.path("stream").asBoolean();
                if (!streaming) {
                    return response.header("Content-Type", "application/json")
                            .sendString(reactor.core.publisher.Mono.just(anthropic ? anthropicResponse() : openAiResponse())).then();
                }
                String stream = anthropic ? anthropicStream() : openAiStream();
                byte[] wire = stream.getBytes(StandardCharsets.UTF_8);
                var fragments = new ArrayList<byte[]>();
                for (byte value : wire) { fragments.add(new byte[]{value}); }
                return response.header("Content-Type", "text/event-stream").sendByteArray(Flux.fromIterable(fragments)).then();
            })).bindNow();

    @LocalServerPort int port;
    WebTestClient client;

    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry properties) {
        properties.add("penstock.gateway.access-key", () -> ACCESS);
        for (int index = 0; index < 3; index++) {
            int i = index;
            String prefix = "penstock.gateway.models[" + i + "]";
            properties.add(prefix + ".name", () -> List.of("openai-local", "anthropic-local", "fallback-local").get(i));
            properties.add(prefix + ".max-output-tokens", () -> 1024);
            int candidates = i == 2 ? 2 : 1;
            for (int candidate = 0; candidate < candidates; candidate++) {
                int c = candidate;
                String channel = prefix + ".channels[" + c + "]";
                properties.add(channel + ".id", () -> "channel-" + i + "-" + c);
                properties.add(channel + ".protocol", () -> i == 1 ? "ANTHROPIC" : "OPENAI");
                properties.add(channel + ".base-url", () -> "http://127.0.0.1:" + UPSTREAM.port());
                properties.add(channel + ".physical-model", () -> i == 2 && c == 0 ? "reject" : "physical-" + i);
                properties.add(channel + ".api-key", () -> "test-upstream");
            }
        }
    }

    @BeforeEach
    void client() {
        CALLS.set(0);
        BODIES.clear();
        TRACES.clear();
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port)
                .responseTimeout(java.time.Duration.ofSeconds(10)).build();
    }

    @AfterAll static void stopUpstream() { UPSTREAM.disposeNow(); }

    @Test
    void missingKeysUseIngressSpecificJsonErrors() {
        client.get().uri("/v1/models").exchange().expectStatus().isUnauthorized()
                .expectHeader().valueEquals("x-penstock-error-code", "AUTHENTICATION_FAILED")
                .expectHeader().exists("x-request-id").expectBody().jsonPath("$.error.code").isEqualTo("AUTHENTICATION_FAILED");
        client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
                .expectStatus().isUnauthorized().expectBody().jsonPath("$.type").isEqualTo("error");
        assertThat(CALLS).hasValue(0);
    }

    @Test
    void keysInCookiesQueriesOrWrongAuthenticationSchemesDoNotAuthorize() {
        for (var value : List.of("Basic ignored", "Bearer wrong", "Bearer ")) {
            client.get().uri("/v1/models").header("Authorization", value).exchange().expectStatus().isUnauthorized().expectBody().returnResult();
        }
        client.get().uri("/v1/models?api_key=ignored").cookie("SESSION", ACCESS).exchange().expectStatus().isUnauthorized().expectBody().returnResult();
        client.get().uri("/v1/models").header("Authorization", "Bearer " + ACCESS, "Bearer " + ACCESS)
                .exchange().expectStatus().isUnauthorized().expectBody().returnResult();
        client.post().uri("/v1/messages").header("x-api-key", "wrong")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isUnauthorized().expectBody().returnResult();
    }

    @Test
    void authorizedModelsAreRealConfiguredAliasesOnly() {
        client.get().uri("/v1/models").headers(headers -> headers.setBearerAuth(ACCESS)).exchange()
                .expectStatus().isOk().expectHeader().doesNotExist("Set-Cookie")
                .expectHeader().valueEquals("x-penstock-mode", "unbilled-development")
                .expectBody().jsonPath("$.data.length()").isEqualTo(3)
                .jsonPath("$.data[0].id").isEqualTo("openai-local");
    }

    @Test
    void bothIngressProtocolsWorkWithBothUpstreamProtocols() {
        for (var ingress : Protocol.values()) {
            for (var model : List.of("openai-local", "anthropic-local")) {
                var result = post(ingress, model, false).exchange().expectStatus().isOk().expectBody();
                if (ingress == Protocol.OPENAI) { result.jsonPath("$.choices[0].message.content").isEqualTo("hello 世界"); }
                else { result.jsonPath("$.content[0].text").isEqualTo("hello 世界"); }
                result.jsonPath("$.model").isEqualTo(model);
            }
        }
        assertThat(CALLS).hasValue(4);
        assertThat(BODIES).allSatisfy(body -> assertThat(body.path("model").asString()).startsWith("physical-"));
        assertThat(TRACES).hasSize(4).allSatisfy(trace -> assertThat(trace).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01"));
    }

    @Test
    void fragmentedUnicodeSseConvertsInAllFourCombinations() {
        for (var ingress : Protocol.values()) {
            for (var model : List.of("openai-local", "anthropic-local")) {
                var response = post(ingress, model, true).exchange().expectStatus().isOk()
                        .expectHeader().contentType(MediaType.TEXT_EVENT_STREAM).expectBody(String.class);
                response.value(body -> {
                    assertThat(body).contains("hello 世界");
                    if (ingress == Protocol.OPENAI) { assertThat(body).contains("[DONE]", "prompt_tokens"); }
                    else { assertThat(body).contains("message_start", "message_delta", "message_stop", "input_tokens"); }
                });
            }
        }
        assertThat(CALLS).hasValue(4);
        assertThat(BODIES.stream().filter(body -> body.path("model").asString().equals("physical-0")))
                .allSatisfy(body -> assertThat(body.path("stream_options").path("include_usage").asBoolean()).isTrue());
    }

    @Test
    void retryableStatusFallsBackWithoutLeakingProviderBody() {
        post(Protocol.OPENAI, "fallback-local", false).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.choices[0].message.content").isEqualTo("hello 世界");
        assertThat(CALLS).hasValue(2);
    }

    @Test
    void invalidRequestsAndUnknownModelsNeverCallUpstream() {
        client.post().uri("/v1/chat/completions").headers(headers -> headers.setBearerAuth(ACCESS))
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"model\":\"openai-local\",\"messages\":[],\"tools\":[{}]}")
                .exchange().expectStatus().isBadRequest().expectBody()
                .jsonPath("$.error.code").isEqualTo("UNSUPPORTED_CONVERSION");
        post(Protocol.OPENAI, "missing", false).exchange().expectStatus().isNotFound().expectBody().returnResult();
        client.post().uri("/v1/messages").header("x-api-key", ACCESS)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isBadRequest().expectBody().returnResult();
        assertThat(CALLS).hasValue(0);
    }

    @Test
    void developmentKeyDoesNotExposeAdminOrManagementEndpoints() {
        for (var path : List.of("/admin/api/v1/channels", "/actuator/env", "/actuator/prometheus", "/v1/chat/completions/")) {
            client.get().uri(path).headers(headers -> headers.setBearerAuth(ACCESS)).exchange()
                    .expectStatus().is4xxClientError().expectBody().returnResult();
        }
    }

    private WebTestClient.RequestHeadersSpec<?> post(Protocol protocol, String model, boolean stream) {
        boolean openAi = protocol == Protocol.OPENAI;
        String body = openAi
                ? "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"system\",\"content\":\"system\"},{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":32,\"stream\":" + stream
                        + (stream ? ",\"stream_options\":{\"include_usage\":true}}" : "}")
                : "{\"model\":\"" + model + "\",\"system\":\"system\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":32,\"stream\":" + stream + "}";
        return client.post().uri(openAi ? "/v1/chat/completions" : "/v1/messages").contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> {
                    if (openAi) { headers.setBearerAuth(ACCESS); }
                    else { headers.set("x-api-key", ACCESS); headers.set("anthropic-version", "2023-06-01"); }
                }).bodyValue(body);
    }

    private static String openAiResponse() {
        return """
                {"id":"chat-local","object":"chat.completion","model":"physical","choices":[{"index":0,"message":{"role":"assistant","content":"hello 世界"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}
                """;
    }

    private static String anthropicResponse() {
        return """
                {"id":"msg-local","type":"message","role":"assistant","model":"physical","content":[{"type":"text","text":"hello 世界"}],"stop_reason":"end_turn","stop_sequence":null,"usage":{"input_tokens":5,"output_tokens":2}}
                """;
    }

    private static String openAiStream() {
        return """
                data: {"id":"chat-local","choices":[{"index":0,"delta":{"role":"assistant"},"finish_reason":null}]}

                data: {"id":"chat-local","choices":[{"index":0,"delta":{"content":"hello 世界"},"finish_reason":null}]}

                data: {"id":"chat-local","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                data: {"id":"chat-local","choices":[],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}

                data: [DONE]

                """;
    }

    private static String anthropicStream() {
        return """
                event: message_start
                data: {"type":"message_start","message":{"id":"msg-local","type":"message","role":"assistant","content":[],"usage":{"input_tokens":5,"output_tokens":0}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello 世界"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":2}}

                event: message_stop
                data: {"type":"message_stop"}

                """;
    }
}
