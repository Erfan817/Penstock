package io.penstock.governance.billing;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import io.penstock.common.chat.ChatRequest;
import io.penstock.common.chat.ChatResponse;
import io.penstock.common.chat.Protocol;
import io.penstock.common.error.GatewayErrorCode;
import io.penstock.common.error.GatewayException;
import io.penstock.governance.identity.PostgresVirtualKeyService;
import io.penstock.governance.identity.VirtualKeyIdentity;
import io.penstock.governance.ratelimit.KeyRatePolicies;
import io.penstock.governance.ratelimit.RateLimitDecision;
import io.penstock.governance.ratelimit.RedisRateLimiter;
import io.r2dbc.spi.ConnectionFactory;
import org.jspecify.annotations.Nullable;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/** Internal non-streaming coordination. No HTTP or streaming billing is enabled by this class. */
public final class BilledCompletionService implements AutoCloseable {
    private static final Duration DATABASE_TIMEOUT = Duration.ofSeconds(5);
    private final PostgresVirtualKeyService keys;
    private final PostgresBillingLedger ledger;
    private final DatabaseClient database;
    private final Map<String, CompletionBillingRoute> routes;
    private final Duration invocationTimeout;
    private final int leaseSeconds;
    private final KeyRatePolicies policies;
    private final RedisRateLimiter limiter;
    private final Scheduler fingerprints;

    /** The caller retains ownership of the Redis connection. */
    public BilledCompletionService(ConnectionFactory connections, PostgresVirtualKeyService keys,
            PostgresBillingLedger ledger, KeyRatePolicies policies, RedisRateLimiter limiter,
            List<CompletionBillingRoute> routes, Duration invocationTimeout) {
        this(DatabaseClient.create(Objects.requireNonNull(connections)), keys, ledger, policies, limiter, routes, invocationTimeout);
    }

    BilledCompletionService(DatabaseClient database, PostgresVirtualKeyService keys, PostgresBillingLedger ledger,
            KeyRatePolicies policies, RedisRateLimiter limiter, List<CompletionBillingRoute> routes, Duration invocationTimeout) {
        this.policies = Objects.requireNonNull(policies);
        this.limiter = Objects.requireNonNull(limiter);
        this.keys = Objects.requireNonNull(keys);
        this.ledger = Objects.requireNonNull(ledger);
        if (invocationTimeout.isNegative() || invocationTimeout.isZero()
                || invocationTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Invalid completion invocation timeout");
        }
        this.invocationTimeout = invocationTimeout;
        leaseSeconds = (int) invocationTimeout.toSeconds() + 60;
        if (routes.isEmpty() || routes.size() > 128) { throw new IllegalArgumentException("Invalid billing route count"); }
        var map = new LinkedHashMap<String, CompletionBillingRoute>();
        for (var route : routes) {
            if (map.putIfAbsent(route.model(), route) != null) { throw new IllegalArgumentException("Duplicate billing route"); }
        }
        this.routes = Map.copyOf(map);
        this.database = Objects.requireNonNull(database);
        fingerprints = Schedulers.newBoundedElastic(2, 32, "penstock-billing-fingerprint");
    }

    /** The server supplies a stable request UUID. Replays fail closed and never call the provider again.
     * An ambient R2DBC transaction is rejected so dispatch durability cannot depend on a caller's transaction.
     */
    public Mono<ChatResponse> complete(@Nullable String plaintextKey, Protocol protocol, UUID requestId, ChatRequest request) {
        return rejectAmbientTransaction().then(Mono.defer(() -> {
            if (request.stream()) { return Mono.error(new GatewayException(GatewayErrorCode.UNSUPPORTED_CONVERSION)); }
            return keys.authenticate(plaintextKey, protocol, request.model()).flatMap(identity -> {
                var policy = policies.require(identity.tenantId(), identity.keyId());
                return admit(limiter.checkRpm(identity.tenantId(), identity.keyId(), policy.rpm()),
                        GatewayErrorCode.RPM_LIMIT_EXCEEDED)
                        .then(Mono.defer(() -> validateAndReserve(identity, policy, protocol, requestId, request)));
            });
        })).onErrorMap(BilledCompletionService::safe);
    }

    private static Mono<Void> admit(Mono<RateLimitDecision> decision, GatewayErrorCode rejected) {
        return decision.switchIfEmpty(Mono.error(new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE)))
                .flatMap(result -> result.allowed() ? Mono.empty()
                        : Mono.error(GatewayException.rateLimited(rejected, result.retryAfterSeconds())));
    }

    private Mono<ChatResponse> validateAndReserve(VirtualKeyIdentity identity, KeyRatePolicies.Policy policy,
            Protocol protocol, UUID requestId, ChatRequest request) {
        var route = routes.get(request.model());
        if (route == null) { return Mono.error(new GatewayException(GatewayErrorCode.MODEL_NOT_FOUND)); }
        if (request.maxTokens() > route.maxOutputTokens()) {
            return Mono.error(new GatewayException(GatewayErrorCode.INVALID_REQUEST));
        }
        return Mono.fromCallable(() -> {
            var digest = fingerprint(request, protocol);
            route.attempt().validate(request);
            return digest;
        }).subscribeOn(fingerprints).flatMap(digest -> {
            long tokens = route.inputTokenLimit() + request.maxTokens();
            return admit(limiter.reserveTpm(identity.tenantId(), identity.keyId(), policy.tpm(), tokens),
                    GatewayErrorCode.TPM_LIMIT_EXCEEDED)
                    .then(Mono.defer(() -> invoke(identity, protocol, requestId, request, route, digest)));
        });
    }

    // Only admitted requests enter the owner-scoped transaction/cleanup sequence. No window refunds.
    private Mono<ChatResponse> invoke(VirtualKeyIdentity identity, Protocol protocol, UUID requestId,
            ChatRequest request, CompletionBillingRoute route, String digest) {
        var tenant = identity.tenantId();
        return Mono.usingWhen(Mono.just(UUID.randomUUID()),
                owner -> prepare(tenant, requestId, owner, identity.keyId(), identity.version(), protocol, request, route, digest)
                        .then(dispatch(tenant, requestId, owner))
                        .then(Mono.defer(() -> JdkFlowAdapter.flowPublisherToFlux(route.attempt().complete(request))
                                .single().timeout(invocationTimeout)
                                .onErrorMap(java.util.concurrent.TimeoutException.class,
                                        timeout -> new GatewayException(GatewayErrorCode.UPSTREAM_TIMEOUT))))
                        .flatMap(response -> persistAndSettle(tenant, requestId, request, route, response)),
                owner -> Mono.empty(),
                (owner, failure) -> abort(tenant, requestId, owner).onErrorResume(cleanup -> Mono.empty()),
                owner -> abort(tenant, requestId, owner).onErrorResume(cleanup -> Mono.empty()));
    }

    private static Mono<Void> rejectAmbientTransaction() {
        return Mono.deferContextual(context -> {
            if (context.hasKey(org.springframework.transaction.reactive.TransactionContext.class)
                    || context.hasKey(org.springframework.transaction.reactive.TransactionContextManager.class)) {
                return Mono.error(new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE));
            }
            return Mono.empty();
        });
    }

    private Mono<Void> prepare(UUID tenant, UUID requestId, UUID owner, UUID keyId, long version, Protocol protocol,
            ChatRequest request, CompletionBillingRoute route, String fingerprint) {
        return Mono.defer(() -> database.sql("SELECT billing.prepare_invocation(:tenant,:request,:owner,:key,:version,:model,:protocol,:channel,:pricing,:fingerprint,:input,:output,:ip,:op,:lease) AS ok")
                .bind("tenant", tenant).bind("request", requestId).bind("owner", owner).bind("key", keyId).bind("version", version)
                .bind("model", request.model()).bind("protocol", protocol.name()).bind("channel", route.channelId())
                .bind("pricing", route.pricingVersion()).bind("fingerprint", fingerprint).bind("input", route.inputTokenLimit())
                .bind("output", (long) request.maxTokens()).bind("ip", route.inputPrice()).bind("op", route.outputPrice())
                .bind("lease", leaseSeconds).fetch().one().filter(row -> Boolean.TRUE.equals(row.get("ok")))
                .switchIfEmpty(Mono.error(new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE)))
                .then()).timeout(DATABASE_TIMEOUT).onErrorMap(error -> safe(error, true));
    }

    private Mono<Void> dispatch(UUID tenant, UUID request, UUID owner) {
        return ownedTransition("dispatch_invocation", tenant, request, owner);
    }

    private Mono<Void> abort(UUID tenant, UUID request, UUID owner) {
        return ownedTransition("abort_invocation", tenant, request, owner);
    }

    private Mono<Void> ownedTransition(String function, UUID tenant, UUID request, UUID owner) {
        return Mono.defer(() -> database.sql("SELECT billing." + function + "(:tenant,:request,:owner) AS ok")
                .bind("tenant", tenant).bind("request", request).bind("owner", owner).fetch().one()
                .filter(row -> Boolean.TRUE.equals(row.get("ok")))
                .switchIfEmpty(Mono.error(new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE))).then())
                .timeout(DATABASE_TIMEOUT);
    }

    private Mono<ChatResponse> persistAndSettle(UUID tenant, UUID requestId, ChatRequest request,
            CompletionBillingRoute route, ChatResponse response) {
        var usage = response.usage();
        if (usage == null || usage.inputTokens() > route.inputTokenLimit() || usage.outputTokens() > request.maxTokens()) {
            return Mono.error(new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE));
        }
        return ledger.checkpoint(tenant, requestId, 1, usage.inputTokens(), usage.outputTokens(), true)
                .filter(snapshot -> snapshot.state() == BillingReservation.State.EVIDENCED)
                .switchIfEmpty(Mono.error(new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE)))
                .then(ledger.settle(tenant, requestId))
                .filter(snapshot -> snapshot.state() == BillingReservation.State.SETTLED)
                .switchIfEmpty(Mono.error(new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE)))
                .thenReturn(response);
    }

    private static String fingerprint(ChatRequest request, Protocol protocol) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        int total = 0;
        var fields = new java.util.ArrayList<String>();
        fields.add("completion-fingerprint-v1"); fields.add(protocol.name()); fields.add(request.model());
        fields.add(Integer.toString(request.maxTokens())); fields.add(Boolean.toString(request.includeUsage()));
        fields.add(Objects.toString(request.temperature(), "null")); fields.add(Objects.toString(request.topP(), "null"));
        fields.add(Integer.toString(request.messages().size()));
        for (var message : request.messages()) { fields.add(message.role().name()); fields.add(message.text()); }
        fields.add(Integer.toString(request.stop().size())); fields.addAll(request.stop());
        for (var field : fields) {
            if (field.length() > 10 * 1024 * 1024) { throw new GatewayException(GatewayErrorCode.PAYLOAD_TOO_LARGE); }
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            total = Math.addExact(total, bytes.length);
            if (total > 10 * 1024 * 1024) { throw new GatewayException(GatewayErrorCode.PAYLOAD_TOO_LARGE); }
            digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static GatewayException safe(Throwable error) {
        return safe(error, false);
    }

    private static GatewayException safe(Throwable error, boolean preparing) {
        if (error instanceof GatewayException gateway) { return gateway; }
        if (error instanceof BillingException billing && billing.code() == BillingException.Code.QUOTA) {
            return new GatewayException(GatewayErrorCode.QUOTA_EXHAUSTED);
        }
        Throwable cause = error;
        for (int i = 0; i < 12 && cause != null; i++, cause = cause.getCause()) {
            if (cause instanceof io.r2dbc.spi.R2dbcException driver && "P0001".equals(driver.getSqlState())) {
                // The same signal from dispatch/cleanup does not establish an occupied request ID.
                if (preparing && "BILLING_CONFLICT".equals(driver.getMessage())) {
                    return new GatewayException(GatewayErrorCode.BILLING_REQUEST_CONFLICT);
                }
                for (var code : List.of(GatewayErrorCode.AUTHENTICATION_FAILED, GatewayErrorCode.KEY_DISABLED,
                        GatewayErrorCode.KEY_EXPIRED, GatewayErrorCode.PERMISSION_DENIED)) {
                    if (("GATEWAY_" + code.name()).equals(driver.getMessage())) { return new GatewayException(code); }
                }
                if ("BILLING_QUOTA".equals(driver.getMessage())) { return new GatewayException(GatewayErrorCode.QUOTA_EXHAUSTED); }
            }
        }
        return new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Override public void close() { fingerprints.dispose(); }
}
