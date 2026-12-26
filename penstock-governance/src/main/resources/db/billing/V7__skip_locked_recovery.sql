-- V7: bounded recovery that skips accounts locked by another transaction.
-- V1 stays unchanged so its released checksum remains valid. CREATE OR REPLACE keeps the
-- existing function OID, owner and grants; restate the V3 SECURITY DEFINER/search_path
-- hardening because non-ACL function properties are replaced.
CREATE OR REPLACE FUNCTION billing.recover(p_limit INTEGER) RETURNS SETOF billing.request
    LANGUAGE plpgsql SECURITY DEFINER
    SET search_path = pg_catalog, billing, pg_temp
AS $$
DECLARE candidate RECORD; existing billing.request%ROWTYPE;
BEGIN
    IF p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 256 THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    -- Claim only candidate accounts in the global tenant order, and never wait for a
    -- concurrent holder: a tenant locked elsewhere is skipped for the rest of this batch.
    -- Requests are still locked after their account, and the whole call remains one
    -- statement/transaction, so every processed candidate commits or rolls back together.
    FOR candidate IN SELECT r.tenant_id, r.request_id
        FROM billing.request r JOIN billing.account a ON a.tenant_id = r.tenant_id
        WHERE r.state IN ('RESERVED','DISPATCHED','EVIDENCED') AND r.expires_at <= clock_timestamp()
        ORDER BY r.tenant_id, r.request_id LIMIT p_limit
        FOR UPDATE OF a SKIP LOCKED LOOP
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
