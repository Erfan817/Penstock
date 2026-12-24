package io.penstock.governance.billing;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Nonblocking adapter. Each mutating function is a single durable database transaction. */
public final class PostgresBillingLedger {
    private final DatabaseClient database;
    private final Duration timeout;

    public PostgresBillingLedger(ConnectionFactory connections) {
        this(connections, Duration.ofSeconds(5));
    }

    public PostgresBillingLedger(ConnectionFactory connections, Duration timeout) {
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("Invalid billing timeout");
        }
        database = DatabaseClient.create(Objects.requireNonNull(connections));
        this.timeout = timeout;
    }

    public Mono<BillingAccount> openAccount(UUID tenant) {
        return one(() -> database.sql("SELECT * FROM billing.open_account(:tenant)").bind("tenant", tenant),
                PostgresBillingLedger::account);
    }

    public Mono<BillingAccount> credit(UUID tenant, UUID operation, long amountMicros) {
        return one(() -> database.sql("SELECT * FROM billing.add_credit(:tenant,:operation,:amount)")
                .bind("tenant", tenant).bind("operation", operation).bind("amount", amountMicros), PostgresBillingLedger::account);
    }

    public Mono<BillingAccount> account(UUID tenant) {
        return one(() -> database.sql("SELECT * FROM billing.account WHERE tenant_id=:tenant").bind("tenant", tenant),
                PostgresBillingLedger::account);
    }

    public Mono<BillingReservation> reserve(ReserveCommand command) {
        return one(() -> database.sql("SELECT * FROM billing.reserve(:tenant,:request,:fingerprint,:input,:output,:ip,:op,:lease)")
                .bind("tenant", command.tenantId()).bind("request", command.requestId()).bind("fingerprint", command.fingerprint())
                .bind("input", command.inputLimit()).bind("output", command.outputLimit()).bind("ip", command.inputPrice())
                .bind("op", command.outputPrice()).bind("lease", command.leaseSeconds()), PostgresBillingLedger::reservation);
    }

    /** A failed or uncertain dispatch must be queried, never blindly retried as a new upstream call. */
    public Mono<BillingReservation> dispatch(UUID tenant, UUID request) { return transition("dispatch", tenant, request); }
    public Mono<BillingReservation> settle(UUID tenant, UUID request) { return transition("settle", tenant, request); }
    public Mono<BillingReservation> release(UUID tenant, UUID request) { return transition("release", tenant, request); }
    public Mono<BillingReservation> markUnknown(UUID tenant, UUID request) { return transition("mark_unknown", tenant, request); }

    public Mono<BillingReservation> checkpoint(UUID tenant, UUID request, int sequence, long input, long output, boolean complete) {
        return one(() -> database.sql("SELECT * FROM billing.record_usage(:tenant,:request,:sequence,:input,:output,:complete)")
                .bind("tenant", tenant).bind("request", request).bind("sequence", sequence).bind("input", input)
                .bind("output", output).bind("complete", complete), PostgresBillingLedger::reservation);
    }

    /** Caller must authorize the actor and preserve the external evidence referenced by the digest. */
    public Mono<BillingReservation> resolve(ResolutionCommand command) {
        return one(() -> database.sql("SELECT * FROM billing.resolve_unknown(:tenant,:request,:operation,:actor,:action,:reason,:evidence,:input,:output)")
                .bind("tenant", command.tenantId()).bind("request", command.requestId()).bind("operation", command.operationId())
                .bind("actor", command.actorId()).bind("action", command.action().name()).bind("reason", command.reason().name())
                .bind("evidence", command.evidenceDigest()).bind("input", command.inputTokens()).bind("output", command.outputTokens()),
                PostgresBillingLedger::reservation);
    }

    public Mono<BillingReservation> request(UUID tenant, UUID request) {
        return one(() -> database.sql("SELECT * FROM billing.request WHERE tenant_id=:tenant AND request_id=:request")
                .bind("tenant", tenant).bind("request", request), PostgresBillingLedger::reservation);
    }

    public Flux<BillingReservation> recoverExpired(int batchSize) {
        return Flux.defer(() -> database.sql("SELECT * FROM billing.recover(:batch)").bind("batch", batchSize)
                .map(PostgresBillingLedger::reservation).all()).timeout(timeout).onErrorMap(PostgresBillingLedger::safe);
    }

    /** Keyset pagination. A complete page includes consistent accounts so callers can advance the cursor. */
    public Flux<BillingReconciliation> reconcilePage(@org.jspecify.annotations.Nullable UUID afterTenant, int batchSize) {
        return reconciliations(afterTenant, batchSize, null);
    }

    public Mono<BillingReconciliation> reconcileAccount(UUID tenant) {
        return reconciliations(null, 1, Objects.requireNonNull(tenant)).singleOrEmpty();
    }

    private Flux<BillingReconciliation> reconciliations(@org.jspecify.annotations.Nullable UUID afterTenant, int batchSize,
            @org.jspecify.annotations.Nullable UUID tenant) {
        return Flux.defer(() -> {
            var query = database.sql("SELECT * FROM billing.reconcile_accounts(:after,:batch,:tenant)").bind("batch", batchSize);
            query = afterTenant == null ? query.bindNull("after", UUID.class) : query.bind("after", afterTenant);
            query = tenant == null ? query.bindNull("tenant", UUID.class) : query.bind("tenant", tenant);
            return query.map((row, metadata) -> new BillingReconciliation(value(row, "tenant_id", UUID.class),
                    value(row, "balance_micros", Long.class), value(row, "held_micros", Long.class),
                    value(row, "event_balance", java.math.BigDecimal.class), value(row, "event_held", java.math.BigDecimal.class),
                    value(row, "request_held", java.math.BigDecimal.class), value(row, "unknown_requests", Long.class),
                    value(row, "expired_requests", Long.class))).all();
        }).timeout(timeout).onErrorMap(PostgresBillingLedger::safe);
    }

    private Mono<BillingReservation> transition(String function, UUID tenant, UUID request) {
        return one(() -> database.sql("SELECT * FROM billing." + function + "(:tenant,:request)")
                .bind("tenant", tenant).bind("request", request), PostgresBillingLedger::reservation);
    }

    private <T> Mono<T> one(java.util.function.Supplier<DatabaseClient.GenericExecuteSpec> statement,
            java.util.function.BiFunction<Row, RowMetadata, T> mapping) {
        return Mono.defer(() -> statement.get().map(mapping).one()).timeout(timeout)
                .onErrorMap(PostgresBillingLedger::safe);
    }

    private static BillingAccount account(Row row, RowMetadata ignored) {
        return new BillingAccount(value(row, "tenant_id", UUID.class), value(row, "balance_micros", Long.class),
                value(row, "held_micros", Long.class));
    }

    private static BillingReservation reservation(Row row, RowMetadata ignored) {
        return new BillingReservation(value(row, "tenant_id", UUID.class), value(row, "request_id", UUID.class),
                BillingReservation.State.valueOf(value(row, "state", String.class)), value(row, "reserved_micros", Long.class),
                value(row, "expires_at", OffsetDateTime.class).toInstant(), value(row, "last_sequence", Integer.class),
                value(row, "input_tokens", Long.class), value(row, "output_tokens", Long.class), row.get("cost_micros", Long.class));
    }

    private static <T> T value(Row row, String name, Class<T> type) { return Objects.requireNonNull(row.get(name, type)); }

    private static BillingException safe(Throwable failure) {
        if (failure instanceof BillingException billing) { return billing; }
        Throwable cause = failure;
        for (int depth = 0; depth < 12 && cause != null; depth++, cause = cause.getCause()) {
            if (cause instanceof io.r2dbc.spi.R2dbcException driver && "P0001".equals(driver.getSqlState())) {
                String message = driver.getMessage();
                for (var code : BillingException.Code.values()) {
                    if (message != null && message.equals("BILLING_" + code.name())) { return new BillingException(code); }
                }
            }
        }
        return new BillingException(BillingException.Code.UNAVAILABLE);
    }
}
