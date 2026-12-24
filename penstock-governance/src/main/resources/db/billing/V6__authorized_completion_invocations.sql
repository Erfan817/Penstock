-- Internal non-streaming coordinator. HTTP billing remains disabled.
CREATE TABLE billing.invocation (
    tenant_id UUID NOT NULL,
    request_id UUID NOT NULL,
    owner_id UUID NOT NULL,
    key_id UUID NOT NULL REFERENCES identity.virtual_key,
    key_version BIGINT NOT NULL,
    logical_model VARCHAR(128) NOT NULL,
    protocol VARCHAR(16) NOT NULL CHECK (protocol IN ('OPENAI','ANTHROPIC')),
    channel_id VARCHAR(64) NOT NULL,
    pricing_version VARCHAR(64) NOT NULL,
    PRIMARY KEY (tenant_id,request_id),
    FOREIGN KEY (tenant_id,request_id) REFERENCES billing.request
);
CREATE TRIGGER invocation_immutable BEFORE UPDATE OR DELETE ON billing.invocation
    FOR EACH ROW EXECUTE FUNCTION billing.reject_history_mutation();
REVOKE ALL ON billing.invocation FROM PUBLIC;

-- All callers hold the tenant account lock, also used by identity mutations.
CREATE FUNCTION identity.authorize_invocation(p_tenant UUID,p_key UUID,p_version BIGINT,p_model TEXT,p_protocol TEXT)
RETURNS void LANGUAGE plpgsql SET search_path = pg_catalog, identity, billing, pg_temp AS $$
DECLARE credential identity.virtual_key%ROWTYPE; tenant_active BOOLEAN;
BEGIN
    SELECT * INTO credential FROM identity.virtual_key WHERE tenant_id=p_tenant AND key_id=p_key;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'GATEWAY_AUTHENTICATION_FAILED', ERRCODE = 'P0001'; END IF;
    IF NOT credential.enabled THEN RAISE EXCEPTION USING MESSAGE = 'GATEWAY_KEY_DISABLED', ERRCODE = 'P0001'; END IF;
    IF credential.expires_at IS NOT NULL AND credential.expires_at <= clock_timestamp() THEN
        RAISE EXCEPTION USING MESSAGE = 'GATEWAY_KEY_EXPIRED', ERRCODE = 'P0001';
    END IF;
    SELECT enabled INTO tenant_active FROM identity.tenant_access WHERE tenant_id=p_tenant;
    IF tenant_active IS DISTINCT FROM TRUE OR credential.version <> p_version
        OR NOT p_model = ANY(credential.allowed_models) OR NOT p_protocol = ANY(credential.allowed_protocols) THEN
        RAISE EXCEPTION USING MESSAGE = 'GATEWAY_PERMISSION_DENIED', ERRCODE = 'P0001';
    END IF;
END $$;
REVOKE ALL ON FUNCTION identity.authorize_invocation(UUID,UUID,BIGINT,TEXT,TEXT) FROM PUBLIC;

CREATE FUNCTION billing.prepare_invocation(p_tenant UUID,p_request UUID,p_owner UUID,p_key UUID,p_version BIGINT,
    p_model TEXT,p_protocol TEXT,p_channel TEXT,p_pricing TEXT,p_fingerprint TEXT,
    p_input BIGINT,p_output BIGINT,p_input_price BIGINT,p_output_price BIGINT,p_lease INTEGER)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, identity, billing, pg_temp AS $$
BEGIN
    IF p_owner IS NULL OR p_key IS NULL OR p_version IS NULL OR p_version < 1
        OR p_model IS NULL OR length(p_model) NOT BETWEEN 1 AND 128
        OR p_protocol IS NULL OR p_protocol NOT IN ('OPENAI','ANTHROPIC')
        OR p_channel IS NULL OR p_channel !~ '^[A-Za-z0-9_-]{1,64}$'
        OR p_pricing IS NULL OR p_pricing !~ '^[A-Za-z0-9_-]{1,64}$' THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.lock_account(p_tenant);
    PERFORM identity.authorize_invocation(p_tenant,p_key,p_version,p_model,p_protocol);
    -- Replays intentionally never invoke a provider again or expose stored response content.
    IF EXISTS (SELECT 1 FROM billing.request WHERE tenant_id=p_tenant AND request_id=p_request) THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.reserve(p_tenant,p_request,p_fingerprint,p_input,p_output,p_input_price,p_output_price,p_lease);
    INSERT INTO billing.invocation(tenant_id,request_id,owner_id,key_id,key_version,logical_model,protocol,channel_id,pricing_version)
        VALUES (p_tenant,p_request,p_owner,p_key,p_version,p_model,p_protocol,p_channel,p_pricing);
    RETURN TRUE;
END $$;

CREATE FUNCTION billing.dispatch_invocation(p_tenant UUID,p_request UUID,p_owner UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, identity, billing, pg_temp AS $$
DECLARE invocation billing.invocation%ROWTYPE;
BEGIN
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO invocation FROM billing.invocation WHERE tenant_id=p_tenant AND request_id=p_request;
    IF NOT FOUND OR invocation.owner_id IS DISTINCT FROM p_owner THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_CONFLICT', ERRCODE = 'P0001';
    END IF;
    PERFORM identity.authorize_invocation(p_tenant,invocation.key_id,invocation.key_version,invocation.logical_model,invocation.protocol);
    PERFORM billing.dispatch(p_tenant,p_request);
    RETURN TRUE;
END $$;

-- Cancellation and failures clean up only the invocation owned by this subscription.
-- Cancellation of a statement may leave its commit outcome unknown; expired recovery remains necessary.
CREATE FUNCTION billing.abort_invocation(p_tenant UUID,p_request UUID,p_owner UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, identity, billing, pg_temp AS $$
DECLARE invocation billing.invocation%ROWTYPE; request billing.request%ROWTYPE;
BEGIN
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO invocation FROM billing.invocation WHERE tenant_id=p_tenant AND request_id=p_request;
    IF NOT FOUND OR invocation.owner_id IS DISTINCT FROM p_owner THEN RETURN FALSE; END IF;
    SELECT * INTO request FROM billing.request WHERE tenant_id=p_tenant AND request_id=p_request FOR UPDATE;
    IF request.state = 'RESERVED' THEN
        PERFORM billing.release(p_tenant,p_request);
    ELSE
        -- EVIDENCED settles, DISPATCHED becomes UNKNOWN, terminal states remain unchanged.
        PERFORM billing.mark_unknown(p_tenant,p_request);
    END IF;
    RETURN TRUE;
END $$;
REVOKE ALL ON FUNCTION billing.prepare_invocation(UUID,UUID,UUID,UUID,BIGINT,TEXT,TEXT,TEXT,TEXT,TEXT,BIGINT,BIGINT,BIGINT,BIGINT,INTEGER) FROM PUBLIC;
REVOKE ALL ON FUNCTION billing.dispatch_invocation(UUID,UUID,UUID),billing.abort_invocation(UUID,UUID,UUID) FROM PUBLIC;
