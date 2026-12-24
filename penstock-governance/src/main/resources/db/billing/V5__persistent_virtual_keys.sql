-- Independent identity component. No HTTP entry point is enabled by this migration.
CREATE SCHEMA identity;
REVOKE ALL ON SCHEMA identity FROM PUBLIC;
ALTER DEFAULT PRIVILEGES IN SCHEMA identity REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
CREATE TABLE identity.tenant_access (
    tenant_id UUID PRIMARY KEY REFERENCES billing.account,
    enabled BOOLEAN NOT NULL DEFAULT TRUE
);
CREATE TABLE identity.virtual_key (
    key_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES billing.account,
    key_prefix VARCHAR(23) NOT NULL UNIQUE CHECK (key_prefix ~ '^sk-pen-[0-9a-f]{16}$'),
    key_hash BYTEA NOT NULL CHECK (octet_length(key_hash) = 32),
    allowed_models TEXT[] NOT NULL,
    allowed_protocols TEXT[] NOT NULL,
    expires_at TIMESTAMPTZ,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK (cardinality(allowed_models) BETWEEN 0 AND 128 AND array_position(allowed_models,NULL) IS NULL),
    CHECK (cardinality(allowed_protocols) BETWEEN 0 AND 2 AND array_position(allowed_protocols,NULL) IS NULL
        AND allowed_protocols <@ ARRAY['OPENAI','ANTHROPIC']::TEXT[])
);
CREATE INDEX virtual_key_tenant ON identity.virtual_key(tenant_id, key_id);
CREATE TABLE identity.audit (
    tenant_id UUID NOT NULL REFERENCES billing.account,
    operation_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    key_id UUID REFERENCES identity.virtual_key,
    expected_version BIGINT,
    action VARCHAR(24) NOT NULL CHECK (action IN ('ISSUE','DISABLE','SUSPEND','RESUME')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,operation_id)
);
CREATE TRIGGER audit_immutable BEFORE UPDATE OR DELETE ON identity.audit
    FOR EACH ROW EXECUTE FUNCTION billing.reject_history_mutation();
REVOKE ALL ON ALL TABLES IN SCHEMA identity FROM PUBLIC;

CREATE FUNCTION identity.issue_key(p_tenant UUID, p_key UUID, p_actor UUID, p_prefix TEXT, p_hash BYTEA,
    p_models TEXT[], p_protocols TEXT[], p_expires TIMESTAMPTZ)
RETURNS TABLE (key_id UUID, tenant_id UUID, key_prefix VARCHAR, expires_at TIMESTAMPTZ, version BIGINT)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, identity, billing, pg_temp AS $$
BEGIN
    IF p_key IS NULL OR p_actor IS NULL OR p_prefix IS NULL OR p_prefix !~ '^sk-pen-[0-9a-f]{16}$'
        OR p_hash IS NULL OR octet_length(p_hash) <> 32
        OR p_models IS NULL OR cardinality(p_models) NOT BETWEEN 0 AND 128
        OR array_ndims(p_models) > 1 OR array_position(p_models,NULL) IS NOT NULL
        OR EXISTS (SELECT 1 FROM unnest(p_models) m WHERE length(m) NOT BETWEEN 1 AND 128 OR m !~ '[^[:space:]]')
        OR p_protocols IS NULL OR cardinality(p_protocols) NOT BETWEEN 0 AND 2
        OR array_ndims(p_protocols) > 1 OR array_position(p_protocols,NULL) IS NOT NULL
        OR NOT p_protocols <@ ARRAY['OPENAI','ANTHROPIC']::TEXT[]
        OR (p_expires IS NOT NULL AND p_expires <= clock_timestamp()) THEN
        RAISE EXCEPTION USING MESSAGE = 'KEY_INVALID', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.lock_account(p_tenant);
    IF EXISTS (SELECT 1 FROM identity.virtual_key k WHERE k.key_id=p_key OR k.key_prefix=p_prefix) THEN
        RAISE EXCEPTION USING MESSAGE = 'KEY_CONFLICT', ERRCODE = 'P0001';
    END IF;
    INSERT INTO identity.tenant_access(tenant_id) VALUES (p_tenant) ON CONFLICT DO NOTHING;
    INSERT INTO identity.virtual_key(key_id,tenant_id,key_prefix,key_hash,allowed_models,allowed_protocols,expires_at)
        VALUES (p_key,p_tenant,p_prefix,p_hash,p_models,p_protocols,p_expires);
    INSERT INTO identity.audit(tenant_id,operation_id,actor_id,key_id,action) VALUES (p_tenant,p_key,p_actor,p_key,'ISSUE');
    RETURN QUERY SELECT k.key_id,k.tenant_id,k.key_prefix,k.expires_at,k.version FROM identity.virtual_key k WHERE k.key_id=p_key;
END $$;

-- Lookup is for a trusted authentication service only. Never grant direct table access.
CREATE FUNCTION identity.lookup_key(p_prefix TEXT)
RETURNS TABLE (key_id UUID,tenant_id UUID,key_hash BYTEA,allowed_models TEXT[],allowed_protocols TEXT[],
    key_enabled BOOLEAN,tenant_enabled BOOLEAN,expired BOOLEAN,version BIGINT)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, identity, billing, pg_temp AS $$
    SELECT k.key_id,k.tenant_id,k.key_hash,k.allowed_models,k.allowed_protocols,k.enabled,t.enabled,
        coalesce(k.expires_at <= statement_timestamp(),false),k.version
    FROM identity.virtual_key k JOIN identity.tenant_access t ON t.tenant_id=k.tenant_id
    WHERE k.key_prefix=p_prefix;
$$;

CREATE FUNCTION identity.disable_key(p_tenant UUID,p_key UUID,p_operation UUID,p_actor UUID,p_expected BIGINT)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, identity, billing, pg_temp AS $$
DECLARE previous identity.audit%ROWTYPE;
BEGIN
    IF p_key IS NULL OR p_operation IS NULL OR p_actor IS NULL OR p_expected IS NULL OR p_expected < 1 THEN
        RAISE EXCEPTION USING MESSAGE = 'KEY_INVALID', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.lock_account(p_tenant);
    SELECT * INTO previous FROM identity.audit WHERE tenant_id=p_tenant AND operation_id=p_operation;
    IF FOUND THEN
        IF previous.action <> 'DISABLE' OR previous.key_id IS DISTINCT FROM p_key OR previous.actor_id <> p_actor
            OR previous.expected_version IS DISTINCT FROM p_expected THEN
            RAISE EXCEPTION USING MESSAGE = 'KEY_CONFLICT', ERRCODE = 'P0001';
        END IF;
        RETURN TRUE;
    END IF;
    UPDATE identity.virtual_key SET enabled=FALSE,version=version+1
        WHERE tenant_id=p_tenant AND key_id=p_key AND version=p_expected;
    IF NOT FOUND THEN RAISE EXCEPTION USING MESSAGE = 'KEY_CONFLICT', ERRCODE = 'P0001'; END IF;
    INSERT INTO identity.audit(tenant_id,operation_id,actor_id,key_id,expected_version,action)
        VALUES (p_tenant,p_operation,p_actor,p_key,p_expected,'DISABLE');
    RETURN TRUE;
END $$;

CREATE FUNCTION identity.set_tenant_access(p_tenant UUID,p_operation UUID,p_actor UUID,p_enabled BOOLEAN)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, identity, billing, pg_temp AS $$
DECLARE previous identity.audit%ROWTYPE; next_action TEXT;
BEGIN
    IF p_operation IS NULL OR p_actor IS NULL OR p_enabled IS NULL THEN
        RAISE EXCEPTION USING MESSAGE = 'KEY_INVALID', ERRCODE = 'P0001';
    END IF;
    PERFORM billing.lock_account(p_tenant);
    next_action := CASE WHEN p_enabled THEN 'RESUME' ELSE 'SUSPEND' END;
    SELECT * INTO previous FROM identity.audit WHERE tenant_id=p_tenant AND operation_id=p_operation;
    IF FOUND THEN
        IF previous.action <> next_action OR previous.actor_id <> p_actor OR previous.key_id IS NOT NULL THEN
            RAISE EXCEPTION USING MESSAGE = 'KEY_CONFLICT', ERRCODE = 'P0001';
        END IF;
        RETURN TRUE;
    END IF;
    INSERT INTO identity.tenant_access VALUES (p_tenant,p_enabled)
        ON CONFLICT (tenant_id) DO UPDATE SET enabled=p_enabled;
    INSERT INTO identity.audit(tenant_id,operation_id,actor_id,action) VALUES (p_tenant,p_operation,p_actor,next_action);
    RETURN TRUE;
END $$;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA identity FROM PUBLIC;
