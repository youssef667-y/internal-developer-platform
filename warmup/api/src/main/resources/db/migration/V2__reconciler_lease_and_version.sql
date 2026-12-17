-- Optimistic locking for every write made through JPA (API requests and reconciler results).
-- The reconciler no longer holds a row lock while it talks to the provider, so concurrent
-- writers must detect each other instead of silently overwriting desired state.
ALTER TABLE services ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

-- Reconciler lease and retry state. These columns are written only by the lease queries in
-- ServiceRepository, never through the JPA entity.
--   lease_token         fencing token of the reconciler currently holding the lease
--   reconcile_attempts  consecutive failed reconciles, drives exponential backoff
-- locked_until (from V1) is either the lease expiry or, after a failure, the retry time.
ALTER TABLE services ADD COLUMN lease_token UUID NULL;
ALTER TABLE services ADD COLUMN reconcile_attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE services
    ADD CONSTRAINT ck_services_reconcile_attempts_non_negative CHECK (reconcile_attempts >= 0);
