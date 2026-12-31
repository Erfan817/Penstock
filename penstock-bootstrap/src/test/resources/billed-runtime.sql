-- psql -v runtime_role=... as migration owner, on a new dedicated role after V1-V7.
-- Do not also grant the broader standalone ledger/service template to this role.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA billing, identity TO :"runtime_role";
GRANT EXECUTE ON FUNCTION identity.lookup_key(TEXT),
    billing.prepare_invocation(UUID,UUID,UUID,UUID,BIGINT,TEXT,TEXT,TEXT,TEXT,TEXT,BIGINT,BIGINT,BIGINT,BIGINT,INTEGER),
    billing.dispatch_invocation(UUID,UUID,UUID), billing.abort_invocation(UUID,UUID,UUID),
    billing.record_usage(UUID,UUID,INTEGER,BIGINT,BIGINT,BOOLEAN), billing.settle(UUID,UUID)
    TO :"runtime_role";
COMMIT;
