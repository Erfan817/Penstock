-- Run with psql as the migration owner after all billing migrations.
-- Roles must already exist, be different and have no ownership, superuser,
-- BYPASSRLS, CREATEROLE or membership granting them owner privileges.
-- Bind identifiers using psql -v runtime_role=... -v operator_role=...
-- Neither role is an end-user identity. Tenant/actor authorization belongs to the service.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA billing TO :"runtime_role", :"operator_role";
GRANT SELECT ON billing.account, billing.request TO :"runtime_role";
GRANT SELECT ON ALL TABLES IN SCHEMA billing TO :"operator_role";

GRANT EXECUTE ON FUNCTION billing.reserve(UUID, UUID, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, INTEGER),
    billing.dispatch(UUID, UUID), billing.record_usage(UUID, UUID, INTEGER, BIGINT, BIGINT, BOOLEAN),
    billing.settle(UUID, UUID), billing.release(UUID, UUID), billing.mark_unknown(UUID, UUID)
    TO :"runtime_role";
GRANT EXECUTE ON FUNCTION billing.open_account(UUID), billing.add_credit(UUID, UUID, BIGINT),
    billing.recover(INTEGER), billing.resolve_unknown(UUID, UUID, UUID, UUID, TEXT, TEXT, TEXT, BIGINT, BIGINT),
    billing.reconcile_accounts(UUID, INTEGER, UUID)
    TO :"operator_role";
GRANT USAGE ON SCHEMA identity TO :"runtime_role", :"operator_role";
GRANT EXECUTE ON FUNCTION identity.lookup_key(TEXT) TO :"runtime_role";
GRANT EXECUTE ON FUNCTION identity.issue_key(UUID, UUID, UUID, TEXT, BYTEA, TEXT[], TEXT[], TIMESTAMPTZ),
    identity.disable_key(UUID, UUID, UUID, UUID, BIGINT), identity.set_tenant_access(UUID, UUID, UUID, BOOLEAN)
    TO :"operator_role";
GRANT EXECUTE ON FUNCTION billing.prepare_invocation(UUID, UUID, UUID, UUID, BIGINT, TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, INTEGER),
    billing.dispatch_invocation(UUID, UUID, UUID), billing.abort_invocation(UUID, UUID, UUID) TO :"runtime_role";
COMMIT;
