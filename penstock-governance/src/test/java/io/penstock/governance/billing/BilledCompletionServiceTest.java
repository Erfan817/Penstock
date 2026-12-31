package io.penstock.governance.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import io.penstock.common.chat.*;
import io.penstock.common.error.*;
import io.penstock.governance.identity.*;
import io.penstock.governance.ratelimit.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.FetchSpec;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class BilledCompletionServiceTest {
    private final UUID tenant=UUID.randomUUID(), key=UUID.randomUUID(), requestId=UUID.randomUUID();
    private final PostgresVirtualKeyService keys=mock(PostgresVirtualKeyService.class);
    private final KeyRatePolicies policies = new KeyRatePolicies(List.of(new KeyRatePolicies.Policy(tenant, key, 5, 120)));
    private final RedisRateLimiter limiter = mock(RedisRateLimiter.class);
    private final PostgresBillingLedger ledger=mock(PostgresBillingLedger.class);
    private final DatabaseClient database=mock(DatabaseClient.class);
    private final DatabaseClient.GenericExecuteSpec query=mock(DatabaseClient.GenericExecuteSpec.class,RETURNS_SELF);
    private final FetchSpec<Map<String,Object>> rows=mock(FetchSpec.class);
    private final AtomicInteger calls=new AtomicInteger();
    private final ChatRequest request=new ChatRequest("model",List.of(new ChatMessage(ChatMessage.Role.USER,"test prompt")),false,true,20,null,null,List.of());
    private final ChatResponse response=new ChatResponse("response","reply",FinishReason.STOP,new Usage(5,3));

    @BeforeEach void configure() {
        when(keys.authenticate(any(),any(),any())).thenReturn(Mono.just(new VirtualKeyIdentity(tenant,key,List.of("model"),List.of(Protocol.OPENAI),1)));
        when(limiter.checkRpm(tenant, key, 5)).thenReturn(Mono.just(new RateLimitDecision(true, 0)));
        when(limiter.reserveTpm(tenant, key, 120, 30)).thenReturn(Mono.just(new RateLimitDecision(true, 0)));
        when(database.sql(anyString())).thenReturn(query);
        when(query.fetch()).thenReturn(rows);
        when(rows.one()).thenReturn(Mono.just(Map.of("ok",true)));
        when(ledger.checkpoint(any(),any(),anyInt(),anyLong(),anyLong(),anyBoolean()))
                .thenReturn(Mono.just(snapshot(BillingReservation.State.EVIDENCED)));
        when(ledger.settle(any(),any())).thenReturn(Mono.just(snapshot(BillingReservation.State.SETTLED)));
    }

    private BillingReservation snapshot(BillingReservation.State state) {
        return new BillingReservation(tenant,requestId,state,30,Instant.now().plusSeconds(600),1,5,3,
                state==BillingReservation.State.SETTLED ? 8L : null);
    }
    private CompletionBillingRoute route(ChatCompletionAttempt attempt) {
        return new CompletionBillingRoute("model","channel","price-v1",10,20,1_000_000L,1_000_000L,attempt);
    }
    private BilledCompletionService service(Mono<ChatResponse> result) {
        return new BilledCompletionService(database,keys,ledger,policies,limiter,List.of(route(value -> {
            calls.incrementAndGet(); return JdkFlowAdapter.publisherToFlowPublisher(result);
        })),Duration.ofSeconds(2));
    }
    private static void code(Throwable error,GatewayErrorCode code) {
        assertThat(error).isInstanceOf(GatewayException.class).hasNoCause();
        assertThat(((GatewayException)error).code()).isEqualTo(code);
    }

    @Test void policySnapshotIsBoundedImmutableAndScopedByBothIds() {
        var entry = new KeyRatePolicies.Policy(tenant, key, 0, RedisRateLimiter.MAX_LIMIT);
        var entries = new java.util.ArrayList<>(List.of(entry));
        var snapshot = new KeyRatePolicies(entries);
        entries.clear();
        assertThat(snapshot.require(tenant, key)).isEqualTo(entry);
        assertThat(entry.toString()).doesNotContain(tenant.toString(), key.toString());
        assertThatThrownBy(() -> snapshot.require(UUID.randomUUID(), key)).isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> snapshot.require(tenant, UUID.randomUUID())).isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new KeyRatePolicies(List.of(entry, entry))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new KeyRatePolicies(java.util.Collections.nCopies(KeyRatePolicies.MAX_ENTRIES + 1, entry)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Too many");
        for (long invalid : new long[]{-1, RedisRateLimiter.MAX_LIMIT + 1}) {
            assertThatThrownBy(() -> new KeyRatePolicies.Policy(tenant, key, invalid, 1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new KeyRatePolicies.Policy(tenant, key, 1, invalid)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void policyReadFailureAndMissingPolicyFailBeforeRedis() {
        var broken = mock(KeyRatePolicies.class);
        when(broken.require(tenant, key)).thenThrow(new IllegalStateException("test-private-diagnostic"));
        for (var snapshot : List.of(broken, new KeyRatePolicies(List.of()))) {
            try (var service = new BilledCompletionService(database, keys, ledger, snapshot, limiter,
                    List.of(route(mock(ChatCompletionAttempt.class))), Duration.ofSeconds(2))) {
                StepVerifier.create(service.complete("test-key", Protocol.OPENAI, requestId, request))
                        .expectErrorSatisfies(error -> code(error, GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
            }
        }
        verifyNoInteractions(limiter, database, ledger);
    }

    @Test void rpmRejectionPrecedesRouteLookupAndTpmRejectionPrecedesAllBilling() {
        when(limiter.checkRpm(tenant, key, 5)).thenReturn(Mono.just(new RateLimitDecision(false, 7)),
                Mono.just(new RateLimitDecision(true, 0)));
        when(limiter.reserveTpm(tenant, key, 120, 30)).thenReturn(Mono.just(new RateLimitDecision(false, 5)));
        try (var service = service(Mono.just(response))) {
            var missing = new ChatRequest("missing", request.messages(), false, true, 20, null, null, List.of());
            StepVerifier.create(service.complete("test-key", Protocol.OPENAI, requestId, missing))
                    .expectErrorSatisfies(error -> {
                        code(error, GatewayErrorCode.RPM_LIMIT_EXCEEDED);
                        assertThat(((GatewayException) error).retryAfterSeconds()).isEqualTo(7);
                    }).verify();
            StepVerifier.create(service.complete("test-key", Protocol.OPENAI, requestId, request))
                    .expectErrorSatisfies(error -> {
                        code(error, GatewayErrorCode.TPM_LIMIT_EXCEEDED);
                        assertThat(((GatewayException) error).retryAfterSeconds()).isEqualTo(5);
                    }).verify();
            verify(limiter).reserveTpm(tenant, key, 120, 30);
            verifyNoInteractions(database, ledger);
            assertThat(calls).hasValue(0);
        }
    }

    @Test void onlyExplicitPrepareConflictMeansDuplicate() {
        var conflict = new io.r2dbc.spi.R2dbcNonTransientResourceException("BILLING_CONFLICT", "P0001");
        var other = new io.r2dbc.spi.R2dbcNonTransientResourceException("BILLING_CONFLICT", "23505");
        var ok = Mono.just(Map.<String,Object>of("ok", true));
        when(rows.one()).thenReturn(Mono.error(conflict), ok, ok, Mono.error(conflict), ok,
                Mono.error(other), ok, Mono.error(new java.util.concurrent.TimeoutException()), ok,
                Mono.just(Map.of("ok", false)), ok, ok, Mono.just(Map.of("ok", false)), ok);
        try (var service = service(Mono.just(response))) {
            var operation = service.complete("test-key", Protocol.OPENAI, requestId, request);
            StepVerifier.create(operation).expectErrorSatisfies(error -> code(error, GatewayErrorCode.BILLING_REQUEST_CONFLICT)).verify();
            for (int i = 0; i < 5; i++) {
                StepVerifier.create(operation).expectErrorSatisfies(error -> code(error, GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
            }
            assertThat(calls).hasValue(0);
        }
    }

    @Test void emptyOrFailedTokenAdmissionNeverStartsBillingOrRetries() {
        when(limiter.reserveTpm(tenant, key, 120, 30)).thenReturn(Mono.empty(),
                Mono.error(new GatewayException(GatewayErrorCode.DEPENDENCY_UNAVAILABLE)));
        try (var service = service(Mono.just(response))) {
            var operation = service.complete("test-key", Protocol.OPENAI, requestId, request);
            for (int i = 0; i < 2; i++) {
                StepVerifier.create(operation).expectErrorSatisfies(error -> code(error, GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
            }
            verify(limiter, times(2)).reserveTpm(tenant, key, 120, 30);
            verifyNoInteractions(database, ledger);
            assertThat(calls).hasValue(0);
        }
    }

    @Test void absentPricesCannotBecomeZero() {
        var attempt = mock(ChatCompletionAttempt.class);
        assertThatThrownBy(() -> new CompletionBillingRoute("model", "channel", "v1", 10, 20, null, 0L, attempt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompletionBillingRoute("model", "channel", "v1", 10, 20, 0L, null, attempt))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(attempt, limiter, database);
    }

    @Test void emitsResponseOnlyAfterEvidenceAndSettlement() {
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request)).expectNext(response).verifyComplete();
            var order = inOrder(keys, limiter, database);
            order.verify(keys).authenticate("test-key", Protocol.OPENAI, "model");
            order.verify(limiter).checkRpm(tenant, key, 5);
            order.verify(limiter).reserveTpm(tenant, key, 120, 30);
            order.verify(database).sql(contains("prepare_invocation"));
            verifyNoMoreInteractions(keys, limiter);
            verify(ledger).checkpoint(tenant,requestId,1,5,3,true);
            verify(ledger).settle(tenant,requestId);
            assertThat(calls).hasValue(1);
        }
    }
    @Test void rejectsStreamingAndInvalidRoutesBeforeProvider() {
        try(var service=service(Mono.just(response))) {
            var streaming=new ChatRequest("model",request.messages(),true,true,20,null,null,List.of());
            StepVerifier.create(service.complete(null,Protocol.OPENAI,requestId,streaming))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.UNSUPPORTED_CONVERSION)).verify();
            var missing=new ChatRequest("missing",request.messages(),false,true,20,null,null,List.of());
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,missing))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.MODEL_NOT_FOUND)).verify();
            var oversized=new ChatRequest("model",request.messages(),false,true,21,null,null,List.of());
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,oversized))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.INVALID_REQUEST)).verify();
            assertThat(calls).hasValue(0);
        }
    }
    @Test void rejectsAmbientTransactionBeforeDurableDispatch() {
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request).contextWrite(context ->
                            context.put(org.springframework.transaction.reactive.TransactionContext.class,
                                    mock(org.springframework.transaction.reactive.TransactionContext.class))))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
            verifyNoInteractions(keys, limiter, database);
            assertThat(calls).hasValue(0);
        }
    }

    @Test void validationFailureNeverPersistsDispatchOrInvokesProvider() {
        var attempt = new ChatCompletionAttempt() {
            @Override public java.util.concurrent.Flow.Publisher<ChatResponse> complete(ChatRequest ignored) {
                calls.incrementAndGet();
                return JdkFlowAdapter.publisherToFlowPublisher(Mono.just(response));
            }
            @Override public void validate(ChatRequest ignored) {
                throw new GatewayException(GatewayErrorCode.UNSUPPORTED_CONVERSION);
            }
        };
        try(var service = new BilledCompletionService(database,keys,ledger,policies,limiter,List.of(route(attempt)),Duration.ofSeconds(2))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.UNSUPPORTED_CONVERSION)).verify();
            assertThat(calls).hasValue(0);
            verify(limiter).checkRpm(tenant, key, 5);
            verifyNoMoreInteractions(limiter);
            verifyNoInteractions(database);
        }
    }

    @Test void authenticationAndPreparationFailureNeverInvokeProvider() {
        when(keys.authenticate(any(),any(),any())).thenReturn(Mono.error(new GatewayException(GatewayErrorCode.KEY_DISABLED)));
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.KEY_DISABLED)).verify();
            verifyNoInteractions(limiter, database);
            assertThat(calls).hasValue(0);
        }
        configure();
        when(rows.one()).thenReturn(Mono.error(new io.r2dbc.spi.R2dbcException("BILLING_QUOTA","P0001",0) {}));
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.QUOTA_EXHAUSTED)).verify();
            assertThat(calls).hasValue(0);
        }
    }
    @Test void missingOrOutOfRangeUsageDoesNotProduceSuccess() {
        for(var reply:List.of(new ChatResponse("id","text",FinishReason.STOP,null),
                new ChatResponse("id","text",FinishReason.STOP,new Usage(11,0)),
                new ChatResponse("id","text",FinishReason.STOP,new Usage(1,21)))) {
            try(var service=service(Mono.just(reply))) {
                StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                        .expectErrorSatisfies(error -> code(error,GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
            }
        }
        verify(ledger,never()).settle(any(),any());
    }
    @Test void incompleteDatabaseResultsAndEmptyProvidersFailClosed() {
        when(rows.one()).thenReturn(Mono.empty());
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
        }
        configure();
        try(var service=service(Mono.empty())) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
        }
    }
    @Test void evidenceOrSettlementFailureNeverReturnsReply() {
        when(ledger.checkpoint(any(),any(),anyInt(),anyLong(),anyLong(),anyBoolean()))
                .thenReturn(Mono.just(snapshot(BillingReservation.State.UNKNOWN)));
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
        }
        configure();
        when(ledger.settle(any(),any())).thenReturn(Mono.empty());
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
        }
        configure();
        when(ledger.settle(any(),any())).thenReturn(Mono.error(new BillingException(BillingException.Code.QUOTA)));
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.QUOTA_EXHAUSTED)).verify();
        }
    }
    @Test void providerTimeoutCancelsAndPreservesStableError() {
        var cancelled=new java.util.concurrent.atomic.AtomicBoolean();
        try(var service=service(Mono.<ChatResponse>never().doOnCancel(() -> cancelled.set(true)))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.UPSTREAM_TIMEOUT)).verify(Duration.ofSeconds(10));
            assertThat(cancelled).isTrue();
            assertThat(calls).hasValue(1);
        }
    }
    @Test void databaseErrorsMapToSafePublicCodes() {
        for(var errorCode:List.of(GatewayErrorCode.AUTHENTICATION_FAILED,GatewayErrorCode.KEY_DISABLED,
                GatewayErrorCode.KEY_EXPIRED,GatewayErrorCode.PERMISSION_DENIED)) {
            when(rows.one()).thenReturn(Mono.error(new io.r2dbc.spi.R2dbcException("GATEWAY_"+errorCode.name(),"P0001",0) {}));
            try(var service=service(Mono.just(response))) {
                StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                        .expectErrorSatisfies(error -> code(error,errorCode)).verify();
            }
        }
        when(rows.one()).thenReturn(Mono.error(new IllegalStateException("test-private-diagnostic")));
        try(var service=service(Mono.just(response))) {
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,request))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.DEPENDENCY_UNAVAILABLE)).verify();
        }
    }
    @Test void fingerprintLimitsAndSamplingFieldsAreBounded() {
        try(var service=service(Mono.just(response))) {
            var large=new ChatRequest("model",List.of(new ChatMessage(ChatMessage.Role.USER,"x".repeat(10*1024*1024+1))),
                    false,false,20,0.5,0.8,List.of("stop"));
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,large))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.PAYLOAD_TOO_LARGE)).verify();
            var utf8=new ChatRequest("model",List.of(new ChatMessage(ChatMessage.Role.USER,"世".repeat(4*1024*1024))),
                    false,false,20,0.5,0.8,List.of("stop"));
            StepVerifier.create(service.complete("test-key",Protocol.OPENAI,requestId,utf8))
                    .expectErrorSatisfies(error -> code(error,GatewayErrorCode.PAYLOAD_TOO_LARGE)).verify();
        }
    }
    @Test void routeAndServiceConfigurationIsValidated() {
        ChatCompletionAttempt attempt=value -> JdkFlowAdapter.publisherToFlowPublisher(Mono.just(response));
        for(var timeout:List.of(Duration.ZERO,Duration.ofSeconds(-1),Duration.ofSeconds(301))) {
            assertThatThrownBy(() -> new BilledCompletionService(database,keys,ledger,policies,limiter,List.of(route(attempt)),timeout))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new BilledCompletionService(database,keys,ledger,policies,limiter,List.of(),Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BilledCompletionService(database,keys,ledger,policies,limiter,List.of(route(attempt),route(attempt)),Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        for(var values:List.of(new long[]{-1,1,0,0},new long[]{1000001,1,0,0},new long[]{0,0,0,0},
                new long[]{0,1000001,0,0},new long[]{0,1,-1,0},new long[]{0,1,0,-1})) {
            assertThatThrownBy(() -> new CompletionBillingRoute("model","channel","v1",values[0],(int)values[1],values[2],values[3],attempt))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new CompletionBillingRoute(" ","channel","v1",1,1,0L,0L,attempt)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompletionBillingRoute("model","bad channel","v1",1,1,0L,0L,attempt)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompletionBillingRoute("model","channel","bad price",1,1,0L,0L,attempt)).isInstanceOf(IllegalArgumentException.class);
        assertThat(route(attempt).toString()).doesNotContain("model","channel");
    }
}
