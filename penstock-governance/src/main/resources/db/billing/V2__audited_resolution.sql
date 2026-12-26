-- Internal recovery component only. Authorization belongs to the future control-plane boundary.
CREATE TABLE billing.resolution (
    tenant_id UUID NOT NULL,
    request_id UUID NOT NULL,
    operation_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    action VARCHAR(16) NOT NULL CHECK (action IN ('SETTLE','WAIVE')),
    reason VARCHAR(32) NOT NULL CHECK (reason IN ('PROVIDER_CONFIRMED','CUSTOMER_WAIVER')),
    evidence_digest VARCHAR(64) NOT NULL CHECK (evidence_digest ~ '^[0-9a-f]{64}$'),
    input_tokens BIGINT NOT NULL CHECK (input_tokens >= 0),
    output_tokens BIGINT NOT NULL CHECK (output_tokens >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, request_id),
    UNIQUE (tenant_id, operation_id),
    FOREIGN KEY (tenant_id, request_id) REFERENCES billing.request,
    CHECK ((action = 'SETTLE' AND reason = 'PROVIDER_CONFIRMED')
        OR (action = 'WAIVE' AND reason = 'CUSTOMER_WAIVER'))
);
CREATE TRIGGER resolution_immutable BEFORE UPDATE OR DELETE ON billing.resolution
    FOR EACH ROW EXECUTE FUNCTION billing.reject_history_mutation();
ALTER TABLE billing.event DROP CONSTRAINT event_kind_check;
ALTER TABLE billing.event ADD CONSTRAINT event_kind_check
    CHECK (kind IN ('CREDIT','RESERVE','DISPATCH','CHECKPOINT','SETTLE','RELEASE','UNKNOWN','RESOLVE'));

-- A previously acquired hold does not exempt a new dispatch from tenant-level uncertainty.
CREATE OR REPLACE FUNCTION billing.dispatch(p_tenant UUID, p_request UUID)
RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE existing billing.request%ROWTYPE;
BEGIN
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO existing FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'BILLING_REQUEST_MISSING', ERRCODE = 'P0001'; END IF;
    IF existing.state <> 'RESERVED' OR existing.expires_at <= clock_timestamp() THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    IF EXISTS (SELECT 1 FROM billing.request WHERE tenant_id = p_tenant AND
        (state = 'UNKNOWN' OR (state IN ('RESERVED','DISPATCHED','EVIDENCED') AND expires_at <= clock_timestamp()))) THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_UNCERTAIN', ERRCODE = 'P0001';
    END IF;
    UPDATE billing.request SET state = 'DISPATCHED' WHERE tenant_id = p_tenant AND request_id = p_request;
    INSERT INTO billing.event(tenant_id, operation_id, kind) VALUES (p_tenant, p_request, 'DISPATCH');
    RETURN QUERY SELECT * FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request;
END $$;

CREATE FUNCTION billing.resolve_unknown(p_tenant UUID, p_request UUID, p_operation UUID, p_actor UUID,
    p_action TEXT, p_reason TEXT, p_evidence TEXT, p_input BIGINT, p_output BIGINT)
RETURNS SETOF billing.request LANGUAGE plpgsql AS $$
DECLARE existing billing.request%ROWTYPE; previous billing.resolution%ROWTYPE;
BEGIN
    IF p_operation IS NULL OR p_actor IS NULL OR p_action IS NULL OR p_reason IS NULL
        OR NOT ((p_action = 'SETTLE' AND p_reason = 'PROVIDER_CONFIRMED')
            OR (p_action = 'WAIVE' AND p_reason = 'CUSTOMER_WAIVER'))
        OR p_evidence IS NULL OR p_evidence !~ '^[0-9a-f]{64}$'
        OR p_input IS NULL OR p_input NOT BETWEEN 0 AND 1000000
        OR p_output IS NULL OR p_output NOT BETWEEN 0 AND 1000000 THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO existing FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'BILLING_REQUEST_MISSING', ERRCODE = 'P0001'; END IF;
    SELECT * INTO previous FROM billing.resolution WHERE tenant_id = p_tenant AND operation_id = p_operation;
    IF FOUND THEN
        IF previous.request_id <> p_request OR previous.actor_id <> p_actor OR previous.action <> p_action
            OR previous.reason <> p_reason OR previous.evidence_digest <> p_evidence
            OR previous.input_tokens <> p_input OR previous.output_tokens <> p_output THEN
            RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
        END IF;
        RETURN NEXT existing;
        RETURN;
    END IF;
    IF existing.state <> 'UNKNOWN' OR p_input < existing.input_tokens OR p_output < existing.output_tokens
        OR p_input > existing.input_limit OR p_output > existing.output_limit THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    -- A waiver retains the last durable usage rather than inventing a final provider count.
    IF p_action = 'WAIVE' AND (p_input <> existing.input_tokens OR p_output <> existing.output_tokens) THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    INSERT INTO billing.resolution(tenant_id, request_id, operation_id, actor_id, action, reason,
        evidence_digest, input_tokens, output_tokens)
        VALUES (p_tenant, p_request, p_operation, p_actor, p_action, p_reason, p_evidence, p_input, p_output);
    INSERT INTO billing.event(tenant_id, operation_id, kind) VALUES (p_tenant, p_operation, 'RESOLVE');
    IF p_action = 'SETTLE' THEN
        UPDATE billing.request SET state = 'EVIDENCED', input_tokens = p_input, output_tokens = p_output
            WHERE tenant_id = p_tenant AND request_id = p_request;
        RETURN QUERY SELECT * FROM billing.settle(p_tenant, p_request);
    ELSE
        UPDATE billing.account SET held_micros = held_micros - existing.reserved_micros WHERE tenant_id = p_tenant;
        UPDATE billing.request SET state = 'RELEASED', cost_micros = 0 WHERE tenant_id = p_tenant AND request_id = p_request;
        INSERT INTO billing.event(tenant_id, operation_id, kind, held_delta)
            VALUES (p_tenant, p_request, 'RELEASE', -existing.reserved_micros);
        RETURN QUERY SELECT * FROM billing.request WHERE tenant_id = p_tenant AND request_id = p_request;
    END IF;
END $$;
