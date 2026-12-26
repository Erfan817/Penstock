package io.penstock.governance.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.Result;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import io.r2dbc.spi.Statement;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Adapter behavior only. Real financial semantics are verified separately against PostgreSQL. */
class PostgresBillingLedgerTest {
    private final UUID tenant = UUID.randomUUID(), request = UUID.randomUUID();
    private final Row row = mock(Row.class);
    private final RowMetadata rowMetadata = mock(RowMetadata.class);
    private final ConnectionFactory factory = mock(ConnectionFactory.class);
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private final Result result = mock(Result.class);

    private PostgresBillingLedger ledger() {
        var metadata = mock(ConnectionFactoryMetadata.class);
        when(metadata.getName()).thenReturn("PostgreSQL");
        when(factory.getMetadata()).thenReturn(metadata);
        when(factory.create()).thenAnswer(ignored -> Mono.just(connection));
        when(connection.close()).thenReturn(Mono.empty());
        when(connection.createStatement(anyString())).thenReturn(statement);
        when(statement.bind(anyString(), any())).thenReturn(statement);
        when(statement.bindNull(anyString(), any())).thenReturn(statement);
        when(statement.bind(any(Integer.class), any())).thenReturn(statement);
        when(statement.execute()).thenAnswer(ignored -> Flux.just(result));
        when(result.map(any(BiFunction.class))).thenAnswer(invocation -> {
            BiFunction<Row, RowMetadata, Object> mapping = invocation.getArgument(0);
            return Flux.defer(() -> Flux.just(mapping.apply(row, rowMetadata)));
        });
        when(row.get("tenant_id", UUID.class)).thenReturn(tenant);
        when(row.get("request_id", UUID.class)).thenReturn(request);
        when(row.get("balance_micros", Long.class)).thenReturn(100L);
        when(row.get("held_micros", Long.class)).thenReturn(30L);
        when(row.get("reserved_micros", Long.class)).thenReturn(30L);
        when(row.get("state", String.class)).thenReturn("DISPATCHED");
        when(row.get("expires_at", OffsetDateTime.class)).thenReturn(OffsetDateTime.parse("2026-12-24T00:10:00Z"));
        when(row.get("last_sequence", Integer.class)).thenReturn(1);
        when(row.get("input_tokens", Long.class)).thenReturn(5L);
        when(row.get("output_tokens", Long.class)).thenReturn(3L);
        return new PostgresBillingLedger(factory);
    }

    @Test
    void accountOperationsMapDurableSnapshots() {
        var ledger = ledger();
        for (var operation : List.of(ledger.openAccount(tenant), ledger.credit(tenant, request, 100), ledger.account(tenant))) {
            StepVerifier.create(operation).assertNext(account -> {
                assertThat(account.tenantId()).isEqualTo(tenant);
                assertThat(account.balanceMicros()).isEqualTo(100);
                assertThat(account.heldMicros()).isEqualTo(30);
                assertThat(account.availableMicros()).isEqualTo(70);
            }).verifyComplete();
        }
    }

    @Test
    void reservationAndTransitionsMapStateAndUnknownCostWithoutInventingZero() {
        var ledger = ledger();
        var command = new ReserveCommand(tenant, request, "a".repeat(64), 10, 20, 1, 2, 600);
        assertThat(command.toString()).doesNotContain(command.fingerprint());
        for (var operation : List.of(ledger.reserve(command), ledger.dispatch(tenant, request), ledger.settle(tenant, request),
                ledger.release(tenant, request), ledger.markUnknown(tenant, request), ledger.request(tenant, request),
                ledger.checkpoint(tenant, request, 1, 5, 3, false))) {
            StepVerifier.create(operation).assertNext(reservation -> {
                assertThat(reservation.tenantId()).isEqualTo(tenant);
                assertThat(reservation.requestId()).isEqualTo(request);
                assertThat(reservation.state()).isEqualTo(BillingReservation.State.DISPATCHED);
                assertThat(reservation.reservedMicros()).isEqualTo(30);
                assertThat(reservation.lastSequence()).isEqualTo(1);
                assertThat(reservation.inputTokens()).isEqualTo(5);
                assertThat(reservation.outputTokens()).isEqualTo(3);
                assertThat(reservation.costMicros()).isNull();
                assertThat(reservation.expiresAt()).isEqualTo(java.time.Instant.parse("2026-12-24T00:10:00Z"));
            }).verifyComplete();
        }
        StepVerifier.create(ledger.recoverExpired(256)).expectNextCount(1).verifyComplete();
    }

    @Test
    void resolutionMapsAuditedRecoveryParametersWithoutLeakingEvidence() {
        var ledger = ledger();
        var command = new ResolutionCommand(tenant, request, UUID.randomUUID(), UUID.randomUUID(),
                ResolutionCommand.Action.SETTLE, ResolutionCommand.Reason.PROVIDER_CONFIRMED, "c".repeat(64), 5, 3);
        StepVerifier.create(ledger.resolve(command)).expectNextCount(1).verifyComplete();
        assertThat(command.toString()).doesNotContain(command.evidenceDigest(), command.actorId().toString());
        for (var values : List.of(new long[]{-1, 0}, new long[]{1_000_001, 0}, new long[]{0, -1}, new long[]{0, 1_000_001})) {
            assertThatThrownBy(() -> new ResolutionCommand(tenant, request, UUID.randomUUID(), UUID.randomUUID(),
                    ResolutionCommand.Action.SETTLE, ResolutionCommand.Reason.PROVIDER_CONFIRMED, "c".repeat(64), values[0], values[1]))
                    .isInstanceOf(BillingException.class);
        }
        assertThatThrownBy(() -> new ResolutionCommand(tenant, request, UUID.randomUUID(), UUID.randomUUID(),
                ResolutionCommand.Action.SETTLE, ResolutionCommand.Reason.PROVIDER_CONFIRMED, "bad", 0, 0))
                .isInstanceOf(BillingException.class);
        assertThatThrownBy(() -> new ResolutionCommand(tenant, request, UUID.randomUUID(), UUID.randomUUID(),
                ResolutionCommand.Action.SETTLE, ResolutionCommand.Reason.CUSTOMER_WAIVER, "c".repeat(64), 0, 0))
                .isInstanceOf(BillingException.class);
        assertThatThrownBy(() -> new ResolutionCommand(tenant, request, UUID.randomUUID(), UUID.randomUUID(),
                ResolutionCommand.Action.WAIVE, ResolutionCommand.Reason.PROVIDER_CONFIRMED, "c".repeat(64), 0, 0))
                .isInstanceOf(BillingException.class);
        assertThat(new ResolutionCommand(tenant, request, UUID.randomUUID(), UUID.randomUUID(),
                ResolutionCommand.Action.WAIVE, ResolutionCommand.Reason.CUSTOMER_WAIVER, "c".repeat(64), 0, 0)).isNotNull();
    }

    @Test
    void reconciliationUsesExactNumericComparisonsAndBoundedPagination() {
        var ledger = ledger();
        when(row.get("event_balance", java.math.BigDecimal.class)).thenReturn(new java.math.BigDecimal("100.0"));
        when(row.get("event_held", java.math.BigDecimal.class)).thenReturn(new java.math.BigDecimal("30.00"));
        when(row.get("request_held", java.math.BigDecimal.class)).thenReturn(new java.math.BigDecimal("30"));
        when(row.get("unknown_requests", Long.class)).thenReturn(0L);
        when(row.get("expired_requests", Long.class)).thenReturn(0L);
        StepVerifier.create(ledger.reconcilePage(null, 256)).assertNext(value -> {
            assertThat(value.tenantId()).isEqualTo(tenant);
            assertThat(value.consistent()).isTrue();
            assertThat(value.requiresAttention()).isFalse();
        }).verifyComplete();
        StepVerifier.create(ledger.reconcilePage(tenant, 1)).expectNextCount(1).verifyComplete();
        StepVerifier.create(ledger.reconcileAccount(tenant)).expectNextCount(1).verifyComplete();
        for (var numbers : List.of(new long[]{99, 30, 30, 0, 0}, new long[]{100, 29, 30, 0, 0},
                new long[]{100, 30, 29, 0, 0}, new long[]{100, 30, 30, 1, 0}, new long[]{100, 30, 30, 0, 1})) {
            var snapshot = new BillingReconciliation(tenant, 100, 30, java.math.BigDecimal.valueOf(numbers[0]),
                    java.math.BigDecimal.valueOf(numbers[1]), java.math.BigDecimal.valueOf(numbers[2]), numbers[3], numbers[4]);
            assertThat(snapshot.requiresAttention()).isTrue();
        }
    }

    @Test
    void databaseBusinessErrorsAreMappedWithoutDriverDetailsOrCause() {
        var ledger = ledger();
        for (var code : BillingException.Code.values()) {
            R2dbcException failure = new R2dbcException("BILLING_" + code.name(), "P0001", 0) {};
            when(statement.execute()).thenAnswer(ignored -> Flux.error(failure));
            StepVerifier.create(ledger.dispatch(tenant, request)).expectErrorSatisfies(error -> {
                assertThat(error).isInstanceOf(BillingException.class).hasNoCause();
                assertThat(((BillingException) error).code()).isEqualTo(code);
            }).verify();
        }
    }

    @Test
    void unrecognizedAndWrappedDatabaseErrorsFailClosed() {
        var ledger = ledger();
        for (var error : List.of(
                new R2dbcException("test-diagnostic", "08006", 0) {},
                new R2dbcException("BILLING_NOT_A_PUBLIC_CODE", "P0001", 0) {},
                new R2dbcException(null, "P0001", 0) {},
                new IllegalStateException("test-diagnostic"))) {
            when(statement.execute()).thenAnswer(ignored -> Flux.error(error));
            StepVerifier.create(ledger.openAccount(tenant)).expectErrorSatisfies(failure -> {
                assertThat(failure).isInstanceOf(BillingException.class).hasNoCause();
                assertThat(failure.getMessage()).doesNotContain("test-diagnostic");
                assertThat(((BillingException) failure).code()).isEqualTo(BillingException.Code.UNAVAILABLE);
            }).verify();
        }
        when(statement.execute()).thenAnswer(ignored -> Flux.error(new IllegalStateException(
                new R2dbcException("BILLING_CONFLICT", "P0001", 0) {})));
        StepVerifier.create(ledger.recoverExpired(10)).expectErrorSatisfies(failure ->
                assertThat(((BillingException) failure).code()).isEqualTo(BillingException.Code.CONFLICT)).verify();
        when(statement.execute()).thenAnswer(ignored -> Flux.error(new BillingException(BillingException.Code.INVALID)));
        StepVerifier.create(ledger.openAccount(tenant)).expectErrorSatisfies(failure ->
                assertThat(((BillingException) failure).code()).isEqualTo(BillingException.Code.INVALID)).verify();
    }

    @Test
    void timeoutAndCancellationDoNotWaitForUnboundedDatabaseCalls() {
        var ledger = ledger();
        var cancelled = new AtomicBoolean();
        when(statement.execute()).thenAnswer(ignored -> Flux.<Result>never().doOnCancel(() -> cancelled.set(true)));
        StepVerifier.withVirtualTime(() -> ledger.credit(tenant, request, 10)).thenAwait(Duration.ofSeconds(6))
                .expectErrorSatisfies(failure -> assertThat(((BillingException) failure).code())
                        .isEqualTo(BillingException.Code.UNAVAILABLE)).verify();
        assertThat(cancelled).isTrue();
        cancelled.set(false);
        StepVerifier.create(ledger.credit(tenant, request, 10)).thenCancel().verify();
    }

    @Test
    void emptyQueriesStayEmptyRatherThanPretendingTheySettled() {
        var ledger = ledger();
        when(statement.execute()).thenAnswer(ignored -> Flux.empty());
        StepVerifier.create(ledger.request(tenant, request)).verifyComplete();
        StepVerifier.create(ledger.account(tenant)).verifyComplete();
    }

    @Test
    void reserveBoundsAndTimeoutConfigurationAreValidated() {
        var ledger = ledger();
        for (var duration : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(31))) {
            assertThatThrownBy(() -> new PostgresBillingLedger(factory, duration)).isInstanceOf(IllegalArgumentException.class);
        }
        for (var bounds : List.of(new long[]{-1, 0, 0, 0, 1}, new long[]{1_000_001, 0, 0, 0, 1},
                new long[]{0, -1, 0, 0, 1}, new long[]{0, 1_000_001, 0, 0, 1}, new long[]{0, 0, -1, 0, 1},
                new long[]{0, 0, 0, -1, 1}, new long[]{0, 0, 0, 0, 0}, new long[]{0, 0, 0, 0, 3601})) {
            assertThatThrownBy(() -> new ReserveCommand(tenant, request, "a".repeat(64), bounds[0], bounds[1], bounds[2],
                    bounds[3], (int) bounds[4])).isInstanceOf(BillingException.class);
        }
        assertThatThrownBy(() -> new ReserveCommand(tenant, request, "not-a-digest", 1, 1, 1, 1, 600))
                .isInstanceOf(BillingException.class);
        assertThat(new ReserveCommand(tenant, request, "f".repeat(64), 1_000_000, 1_000_000, 0, 0, 3600)).isNotNull();
    }
}
