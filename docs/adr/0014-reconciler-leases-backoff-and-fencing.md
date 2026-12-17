# ADR 0014: Reconciler leases, backoff, and fencing tokens

## Status

Accepted in Phase 1, before the `EcsProvider` (Day 5).

## Context

The first reconciler ran each pass inside one database transaction. The `SELECT ... FOR UPDATE SKIP LOCKED` row lock did the mutual exclusion, and the `locked_until` lease was written and cleared inside that same transaction, so it was never visible to other reconcilers. Three problems followed:

- Provider calls would have run inside a long-lived database transaction. With a real AWS provider that means seconds per service, and one unexpected exception rolled back the results for every service in the pass.
- A failed reconcile released its lock at once and nothing delayed the retry, so a service that kept failing was claimed again in a tight loop and `reconcileAll()` never finished.
- A failed teardown set the service to `DEGRADED`. The next pass then redeployed the service instead of deleting it.

## Decision

Reconcile each service in three steps:

1. **Claim** (short transaction). Write `locked_until = now + 30s` and a random `lease_token` with `FOR UPDATE SKIP LOCKED`, then commit. Other reconcilers skip the service until the lease expires. The lease of a crashed reconciler simply expires and can be taken over.
2. **Work** (no transaction). Idempotent `ComputeProvider` calls.
3. **Record** (short transaction). Release the lease only `WHERE lease_token = :token`. If no row matches, another reconciler took over an expired lease, and this result is discarded (a fencing token). On failure, `locked_until` becomes the retry time, `5s * 2^(attempt - 1)` capped at 5 minutes, and `reconcile_attempts` is incremented. A success resets both.

Supporting rules:

- The lease columns are written only by native queries in `ServiceRepository` and are read-only on the JPA entity, so an entity update can never clobber a lease.
- `services.version` (optimistic locking) protects desired state. The API can now commit a deploy while the reconciler is working, and without it the reconciler's result write would overwrite that deploy. The record step retries on a version conflict, re-reading the service each time.
- The reconciler records the generation it read when it started (`markObserved(generation)`), not whatever the current generation is, so a deploy requested during a reconcile is not marked as observed.
- A failed teardown keeps the service `DELETING`.
- Each pass works on a fixed list of candidate ids, so every service is attempted at most once per pass.

## Consequences

- The lease (30s) must be longer than one reconcile. Provider calls must not wait for ECS to stabilise. They observe once, and the next pass observes again.
- With optimistic locking, an API write can now fail with `409 CONCURRENT_MODIFICATION` if it races with a reconciler result. Clients retry.
- `lease_token` and `reconcile_attempts` are added by Flyway V2.
- Covered by `ReconcilerEngineTests`: backoff, a pass that cannot stall, a failed teardown that is retried, a live lease that is respected, an expired lease that is taken over, a reconciler that lost its lease discarding its result, and a deploy during a reconcile that is not overwritten.
