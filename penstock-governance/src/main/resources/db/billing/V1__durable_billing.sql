-- PostgreSQL 16+. Standalone billing component, not automatically enabled by bootstrap.
CREATE SCHEMA billing;

CREATE TABLE billing.account (
    tenant_id UUID PRIMARY KEY,
    balance_micros BIGINT NOT NULL DEFAULT 0 CHECK (balance_micros >= 0),
    held_micros BIGINT NOT NULL DEFAULT 0 CHECK (held_micros >= 0 AND held_micros <= balance_micros)
);
CREATE TABLE billing.request (
    tenant_id UUID NOT NULL REFERENCES billing.account,
    request_id UUID NOT NULL,
    fingerprint VARCHAR(64) NOT NULL CHECK (fingerprint ~ '^[0-9a-f]{64}$'),
    input_limit BIGINT NOT NULL CHECK (input_limit BETWEEN 0 AND 1000000),
    output_limit BIGINT NOT NULL CHECK (output_limit BETWEEN 0 AND 1000000),
    input_price BIGINT NOT NULL CHECK (input_price >= 0),
    output_price BIGINT NOT NULL CHECK (output_price >= 0),
    reserved_micros BIGINT NOT NULL CHECK (reserved_micros >= 0),
    state VARCHAR(16) NOT NULL CHECK (state IN ('RESERVED','DISPATCHED','EVIDENCED','SETTLED','RELEASED','UNKNOWN')),
    expires_at TIMESTAMPTZ NOT NULL,
    last_sequence INTEGER NOT NULL DEFAULT 0,
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    cost_micros BIGINT,
    PRIMARY KEY (tenant_id, request_id),
    CHECK (input_tokens BETWEEN 0 AND input_limit AND output_tokens BETWEEN 0 AND output_limit),
    CHECK ((state IN ('SETTLED','RELEASED')) = (cost_micros IS NOT NULL)),
    CHECK (cost_micros IS NULL OR cost_micros BETWEEN 0 AND reserved_micros)
);
CREATE INDEX request_recovery ON billing.request(expires_at, tenant_id, request_id)
    WHERE state IN ('RESERVED','DISPATCHED','EVIDENCED');
CREATE INDEX request_unknown ON billing.request(tenant_id) WHERE state = 'UNKNOWN';
CREATE TABLE billing.checkpoint (
    tenant_id UUID NOT NULL,
    request_id UUID NOT NULL,
    sequence INTEGER NOT NULL CHECK (sequence BETWEEN 1 AND 4096),
    input_tokens BIGINT NOT NULL CHECK (input_tokens >= 0),
    output_tokens BIGINT NOT NULL CHECK (output_tokens >= 0),
    final_usage BOOLEAN NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, request_id, sequence),
    FOREIGN KEY (tenant_id, request_id) REFERENCES billing.request
);
CREATE TABLE billing.credit (
    tenant_id UUID NOT NULL REFERENCES billing.account,
    operation_id UUID NOT NULL,
    amount_micros BIGINT NOT NULL CHECK (amount_micros > 0),
    PRIMARY KEY (tenant_id, operation_id)
);
CREATE TABLE billing.event (
    event_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id UUID NOT NULL REFERENCES billing.account,
    operation_id UUID NOT NULL,
    kind VARCHAR(16) NOT NULL CHECK (kind IN ('CREDIT','RESERVE','DISPATCH','CHECKPOINT','SETTLE','RELEASE','UNKNOWN')),
    sequence INTEGER NOT NULL DEFAULT 0,
    balance_delta BIGINT NOT NULL DEFAULT 0,
    held_delta BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, operation_id, kind, sequence)
);

-- Immutable financial history. Production roles must not own tables or disable triggers.
CREATE FUNCTION billing.reject_history_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION USING MESSAGE = 'BILLING_HISTORY_IMMUTABLE', ERRCODE = 'P0001';
END $$;
CREATE TRIGGER event_immutable BEFORE UPDATE OR DELETE ON billing.event
    FOR EACH ROW EXECUTE FUNCTION billing.reject_history_mutation();
CREATE TRIGGER checkpoint_immutable BEFORE UPDATE OR DELETE ON billing.checkpoint
    FOR EACH ROW EXECUTE FUNCTION billing.reject_history_mutation();
CREATE TRIGGER credit_immutable BEFORE UPDATE OR DELETE ON billing.credit
    FOR EACH ROW EXECUTE FUNCTION billing.reject_history_mutation();

-- Every mutation checks server durability settings and serializes operations on one tenant.
CREATE FUNCTION billing.lock_account(p_tenant UUID) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('fsync') <> 'on' OR current_setting('full_page_writes') <> 'on'
        OR pg_is_in_recovery() THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_UNAVAILABLE', ERRCODE = 'P0001';
    END IF;
    PERFORM set_config('synchronous_commit', 'on', true);
    PERFORM 1 FROM billing.account WHERE tenant_id = p_tenant FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_ACCOUNT_MISSING', ERRCODE = 'P0001';
    END IF;
END $$;

CREATE FUNCTION billing.open_account(p_tenant UUID) RETURNS SETOF billing.account LANGUAGE plpgsql AS $$
BEGIN
    IF p_tenant IS NULL THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    IF current_setting('fsync') <> 'on' OR current_setting('full_page_writes') <> 'on'
        OR pg_is_in_recovery() THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_UNAVAILABLE', ERRCODE = 'P0001';
    END IF;
    PERFORM set_config('synchronous_commit', 'on', true);
    INSERT INTO billing.account(tenant_id) VALUES (p_tenant) ON CONFLICT DO NOTHING;
    RETURN QUERY SELECT * FROM billing.account WHERE tenant_id = p_tenant;
END $$;

CREATE FUNCTION billing.add_credit(p_tenant UUID, p_operation UUID, p_amount BIGINT)
RETURNS SETOF billing.account LANGUAGE plpgsql AS $$
DECLARE old_amount BIGINT;
BEGIN
    IF p_operation IS NULL OR p_amount IS NULL OR p_amount <= 0 THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.lock_account(p_tenant);
    SELECT amount_micros INTO old_amount FROM billing.credit WHERE tenant_id = p_tenant AND operation_id = p_operation;
    IF FOUND THEN
        IF old_amount <> p_amount THEN
            RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
        END IF;
    ELSE
        IF EXISTS (SELECT 1 FROM billing.account WHERE tenant_id = p_tenant
            AND balance_micros::numeric + p_amount > 9223372036854775807) THEN
            RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
        END IF;
        INSERT INTO billing.credit VALUES (p_tenant, p_operation, p_amount);
        UPDATE billing.account SET balance_micros = balance_micros + p_amount WHERE tenant_id = p_tenant;
        INSERT INTO billing.event(tenant_id, operation_id, kind, balance_delta) VALUES (p_tenant, p_operation, 'CREDIT', p_amount);
    END IF;
    RETURN QUERY SELECT * FROM billing.account WHERE tenant_id = p_tenant;
END $$;

CREATE FUNCTION billing.reserve(p_tenant UUID, p_request UUID, p_fingerprint TEXT,
    p_input BIGINT, p_output BIGINT, p_input_price BIGINT, p_output_price BIGINT, p_lease_seconds INTEGER)
RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE existing billing.request%ROWTYPE; amount NUMERIC;
BEGIN
    IF p_request IS NULL OR p_fingerprint IS NULL OR p_fingerprint !~ '^[0-9a-f]{64}$'
        OR p_input IS NULL OR p_input NOT BETWEEN 0 AND 1000000
        OR p_output IS NULL OR p_output NOT BETWEEN 0 AND 1000000
        OR p_input_price IS NULL OR p_input_price < 0 OR p_output_price IS NULL OR p_output_price < 0
        OR p_lease_seconds IS NULL OR p_lease_seconds NOT BETWEEN 1 AND 3600 THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO existing FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request FOR UPDATE;
    IF FOUND THEN
        IF existing.fingerprint <> p_fingerprint OR existing.input_limit <> p_input OR existing.output_limit <> p_output
            OR existing.input_price <> p_input_price OR existing.output_price <> p_output_price THEN
            RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
        END IF;
        RETURN NEXT existing;
        RETURN;
    END IF;
    IF EXISTS (SELECT 1 FROM billing.request WHERE tenant_id = p_tenant AND (state = 'UNKNOWN'
        OR (state IN ('RESERVED','DISPATCHED','EVIDENCED') AND expires_at <= clock_timestamp()))) THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_UNCERTAIN', ERRCODE = 'P0001';
    END IF;
    amount := ceil(p_input::numeric * p_input_price / 1000000) + ceil(p_output::numeric * p_output_price / 1000000);
    IF amount > 9223372036854775807 THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    IF EXISTS (SELECT 1 FROM billing.account WHERE tenant_id = p_tenant AND balance_micros - held_micros < amount) THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_QUOTA', ERRCODE = 'P0001';
    END IF;
    INSERT INTO billing.request(tenant_id, request_id, fingerprint, input_limit, output_limit,
        input_price, output_price, reserved_micros, state, expires_at)
        VALUES (p_tenant, p_request, p_fingerprint, p_input, p_output, p_input_price, p_output_price,
            amount::bigint, 'RESERVED', clock_timestamp() + make_interval(secs => p_lease_seconds));
    UPDATE billing.account SET held_micros = held_micros + amount::bigint WHERE tenant_id = p_tenant;
    INSERT INTO billing.event(tenant_id, operation_id, kind, held_delta) VALUES (p_tenant, p_request, 'RESERVE', amount::bigint);
    RETURN QUERY SELECT * FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request;
END $$;

CREATE FUNCTION billing.dispatch(p_tenant UUID, p_request UUID) RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE existing billing.request%ROWTYPE;
BEGIN
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO existing FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'BILLING_REQUEST_MISSING', ERRCODE = 'P0001'; END IF;
    IF existing.state <> 'RESERVED' OR existing.expires_at <= clock_timestamp() THEN
        -- DISPATCH is intentionally NOT retryable as authorization for another upstream call.
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    UPDATE billing.request SET state = 'DISPATCHED' WHERE tenant_id = p_tenant AND request_id = p_request;
    INSERT INTO billing.event(tenant_id, operation_id, kind) VALUES (p_tenant, p_request, 'DISPATCH');
    RETURN QUERY SELECT * FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request;
END $$;

CREATE FUNCTION billing.record_usage(p_tenant UUID, p_request UUID, p_sequence INTEGER,
    p_input BIGINT, p_output BIGINT, p_final BOOLEAN) RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE existing billing.request%ROWTYPE; previous billing.checkpoint%ROWTYPE;
BEGIN
    IF p_sequence IS NULL OR p_sequence NOT BETWEEN 1 AND 4096 OR p_input IS NULL OR p_input < 0
        OR p_output IS NULL OR p_output < 0 OR p_final IS NULL THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO existing FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'BILLING_REQUEST_MISSING', ERRCODE = 'P0001'; END IF;
    SELECT * INTO previous FROM billing.checkpoint
        WHERE tenant_id = p_tenant AND request_id = p_request AND sequence = p_sequence;
    IF FOUND THEN
        IF previous.input_tokens <> p_input OR previous.output_tokens <> p_output OR previous.final_usage <> p_final THEN
            RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
        END IF;
        RETURN NEXT existing;
        RETURN;
    END IF;
    IF existing.state <> 'DISPATCHED' OR existing.expires_at <= clock_timestamp()
        OR p_sequence <> existing.last_sequence + 1 OR p_input < existing.input_tokens OR p_output < existing.output_tokens
        OR p_input > existing.input_limit OR p_output > existing.output_limit THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    INSERT INTO billing.checkpoint(tenant_id, request_id, sequence, input_tokens, output_tokens, final_usage)
        VALUES (p_tenant, p_request, p_sequence, p_input, p_output, p_final);
    UPDATE billing.request SET last_sequence = p_sequence, input_tokens = p_input, output_tokens = p_output,
        state = CASE WHEN p_final THEN 'EVIDENCED' ELSE 'DISPATCHED' END
        WHERE tenant_id = p_tenant AND request_id = p_request;
    INSERT INTO billing.event(tenant_id, operation_id, kind, sequence) VALUES (p_tenant, p_request, 'CHECKPOINT', p_sequence);
    RETURN QUERY SELECT * FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request;
END $$;

CREATE FUNCTION billing.settle(p_tenant UUID, p_request UUID) RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE existing billing.request%ROWTYPE; amount BIGINT;
BEGIN
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO existing FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'BILLING_REQUEST_MISSING', ERRCODE = 'P0001'; END IF;
    IF existing.state = 'SETTLED' THEN RETURN NEXT existing; RETURN; END IF;
    IF existing.state <> 'EVIDENCED' THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    amount := (ceil(existing.input_tokens::numeric * existing.input_price / 1000000)
        + ceil(existing.output_tokens::numeric * existing.output_price / 1000000))::bigint;
    UPDATE billing.account SET held_micros = held_micros - existing.reserved_micros,
        balance_micros = balance_micros - amount WHERE tenant_id = p_tenant;
    UPDATE billing.request SET state = 'SETTLED', cost_micros = amount WHERE tenant_id = p_tenant AND request_id = p_request;
    INSERT INTO billing.event(tenant_id, operation_id, kind, balance_delta, held_delta)
        VALUES (p_tenant, p_request, 'SETTLE', -amount, -existing.reserved_micros);
    RETURN QUERY SELECT * FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request;
END $$;

CREATE FUNCTION billing.release(p_tenant UUID, p_request UUID) RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE existing billing.request%ROWTYPE;
BEGIN
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO existing FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'BILLING_REQUEST_MISSING', ERRCODE = 'P0001'; END IF;
    IF existing.state = 'RELEASED' THEN RETURN NEXT existing; RETURN; END IF;
    IF existing.state <> 'RESERVED' THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    UPDATE billing.account SET held_micros = held_micros - existing.reserved_micros WHERE tenant_id = p_tenant;
    UPDATE billing.request SET state = 'RELEASED', cost_micros = 0 WHERE tenant_id = p_tenant AND request_id = p_request;
    INSERT INTO billing.event(tenant_id, operation_id, kind, held_delta) VALUES (p_tenant, p_request, 'RELEASE', -existing.reserved_micros);
    RETURN QUERY SELECT * FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request;
END $$;

CREATE FUNCTION billing.mark_unknown(p_tenant UUID, p_request UUID) RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE existing billing.request%ROWTYPE;
BEGIN
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO existing FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'BILLING_REQUEST_MISSING', ERRCODE = 'P0001'; END IF;
    IF existing.state IN ('UNKNOWN','SETTLED','RELEASED') THEN RETURN NEXT existing; RETURN; END IF;
    IF existing.state = 'EVIDENCED' THEN
        RETURN QUERY SELECT * FROM billing.settle(p_tenant, p_request);
        RETURN;
    END IF;
    UPDATE billing.request SET state = 'UNKNOWN' WHERE tenant_id = p_tenant AND request_id = p_request;
    INSERT INTO billing.event(tenant_id, operation_id, kind) VALUES (p_tenant, p_request, 'UNKNOWN');
    RETURN QUERY SELECT * FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request;
END $$;

CREATE FUNCTION billing.recover(p_limit INTEGER) RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE candidate RECORD; existing billing.request%ROWTYPE;
BEGIN
    IF p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 256 THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    -- Global stable tenant lock order also applies to concurrent recovery batches.
    FOR candidate IN SELECT tenant_id, request_id FROM billing.request
        WHERE state IN ('RESERVED','DISPATCHED','EVIDENCED') AND expires_at <= clock_timestamp()
        ORDER BY tenant_id, request_id LIMIT p_limit LOOP
        PERFORM billing.lock_account(candidate.tenant_id);
        SELECT * INTO existing FROM billing.request WHERE tenant_id = candidate.tenant_id AND request_id = candidate.request_id FOR UPDATE;
        IF existing.state IN ('RESERVED','DISPATCHED','EVIDENCED') AND existing.expires_at <= clock_timestamp() THEN
            IF existing.state = 'EVIDENCED' THEN
                RETURN QUERY SELECT * FROM billing.settle(candidate.tenant_id, candidate.request_id);
            ELSIF existing.state = 'RESERVED' THEN
                RETURN QUERY SELECT * FROM billing.release(candidate.tenant_id, candidate.request_id);
            ELSE
                RETURN QUERY SELECT * FROM billing.mark_unknown(candidate.tenant_id, candidate.request_id);
            END IF;
        END IF;
    END LOOP;
END $$;
