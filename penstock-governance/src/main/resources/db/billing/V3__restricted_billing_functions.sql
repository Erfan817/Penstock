-- Trusted service roles receive only explicit entry points after migration.
-- The migration owner remains the only table/function owner.
REVOKE ALL ON SCHEMA billing FROM PUBLIC;
REVOKE ALL ON ALL TABLES IN SCHEMA billing FROM PUBLIC;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA billing FROM PUBLIC;
ALTER DEFAULT PRIVILEGES IN SCHEMA billing REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

-- SECURITY DEFINER is limited to reviewed transaction entry points.
-- Do not inherit caller-controlled search_path or resolve temporary objects first.
ALTER FUNCTION billing.open_account(UUID) SECURITY DEFINER;
ALTER FUNCTION billing.open_account(UUID) SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.add_credit(UUID, UUID, BIGINT) SECURITY DEFINER;
ALTER FUNCTION billing.add_credit(UUID, UUID, BIGINT) SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.reserve(UUID, UUID, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, INTEGER) SECURITY DEFINER;
ALTER FUNCTION billing.reserve(UUID, UUID, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, INTEGER)
    SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.dispatch(UUID, UUID) SECURITY DEFINER;
ALTER FUNCTION billing.dispatch(UUID, UUID) SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.record_usage(UUID, UUID, INTEGER, BIGINT, BIGINT, BOOLEAN) SECURITY DEFINER;
ALTER FUNCTION billing.record_usage(UUID, UUID, INTEGER, BIGINT, BIGINT, BOOLEAN)
    SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.settle(UUID, UUID) SECURITY DEFINER;
ALTER FUNCTION billing.settle(UUID, UUID) SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.release(UUID, UUID) SECURITY DEFINER;
ALTER FUNCTION billing.release(UUID, UUID) SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.mark_unknown(UUID, UUID) SECURITY DEFINER;
ALTER FUNCTION billing.mark_unknown(UUID, UUID) SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.recover(INTEGER) SECURITY DEFINER;
ALTER FUNCTION billing.recover(INTEGER) SET search_path = pg_catalog, billing, pg_temp;
ALTER FUNCTION billing.resolve_unknown(UUID, UUID, UUID, UUID, TEXT, TEXT, TEXT, BIGINT, BIGINT) SECURITY DEFINER;
ALTER FUNCTION billing.resolve_unknown(UUID, UUID, UUID, UUID, TEXT, TEXT, TEXT, BIGINT, BIGINT)
    SET search_path = pg_catalog, billing, pg_temp;
