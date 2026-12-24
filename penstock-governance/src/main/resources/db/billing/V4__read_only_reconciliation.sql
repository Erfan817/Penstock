-- One statement snapshot, no automatic repair and no financial mutations.
CREATE FUNCTION billing.reconcile_accounts(p_after UUID, p_limit INTEGER, p_tenant UUID DEFAULT NULL)
RETURNS TABLE (tenant_id UUID, balance_micros BIGINT, held_micros BIGINT,
    event_balance NUMERIC, event_held NUMERIC, request_held NUMERIC,
    unknown_requests BIGINT, expired_requests BIGINT)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, billing, pg_temp AS $$
BEGIN
    IF p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 256 THEN
        RAISE EXCEPTION USING MESSAGE = 'BILLING_INVALID', ERRCODE = 'P0001';
    END IF;
    RETURN QUERY
    WITH page AS (
        SELECT a.tenant_id, a.balance_micros, a.held_micros FROM billing.account a
        WHERE (p_after IS NULL OR a.tenant_id > p_after) AND (p_tenant IS NULL OR a.tenant_id = p_tenant)
        ORDER BY a.tenant_id LIMIT p_limit
    )
    SELECT a.tenant_id, a.balance_micros, a.held_micros,
        e.balance, e.held, r.held, r.unknown_count, r.expired_count
    FROM page a
    CROSS JOIN LATERAL (
        SELECT coalesce(sum(ev.balance_delta), 0) AS balance, coalesce(sum(ev.held_delta), 0) AS held
        FROM billing.event ev WHERE ev.tenant_id = a.tenant_id
    ) e
    CROSS JOIN LATERAL (
        SELECT coalesce(sum(br.reserved_micros) FILTER (WHERE br.state NOT IN ('SETTLED','RELEASED')), 0) AS held,
            count(*) FILTER (WHERE br.state = 'UNKNOWN') AS unknown_count,
            count(*) FILTER (WHERE br.state IN ('RESERVED','DISPATCHED','EVIDENCED') AND br.expires_at <= statement_timestamp()) AS expired_count
        FROM billing.request br WHERE br.tenant_id = a.tenant_id
    ) r
    ORDER BY a.tenant_id;
END $$;
REVOKE ALL ON FUNCTION billing.reconcile_accounts(UUID, INTEGER, UUID) FROM PUBLIC;
