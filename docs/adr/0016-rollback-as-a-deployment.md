# ADR 0016: Rollback is a deployment of an earlier revision

- Status: Accepted
- Date: 2026-12-17
- Phase: 2, item 1 ("deploy any earlier revision with one call")

## Context

Phase 1 already stored every change as an immutable revision (the database rejects updates to the `revisions` table) and already let `POST /services/{id}/deploy` take an existing `revisionId`. What was missing for a one-call rollback:

- a way to see the revisions and which one is running;
- an endpoint that picks the right target without the caller looking up ids;
- a record of why a deployment happened, for the history and the UI's timeline.

Two designs were possible:

1. **Rollback as its own operation**: a separate state in the reconciler that switches the ECS service back to its previous task definition, or uses ECS's own rollback.
2. **Rollback as an ordinary deployment** of an earlier revision.

## Decision

Option 2. `POST /services/{id}/rollback` points the service's desired state at an earlier revision and records a `PENDING` deployment with `kind = ROLLBACK`. The reconciler does not know rollbacks exist: it rolls the revision out like any other, with the same circuit breaker, watching and failure handling.

- **Target.** The request may name a revision. Without one, the target is the revision of the most recent `SUCCEEDED` deployment whose revision differs from the desired one. After a failed deploy this is the revision the circuit breaker left serving. After a successful deploy it is the revision before it. Rolling back twice undoes the first rollback, which matches Heroku's `releases:rollback`.
- **No new revision.** The old revision is reused as is. Its task definition was registered before, and the ECS provider finds and reuses it instead of registering a copy.
- **Replicas are kept.** The replica count belongs to the service, not to the revision, so a rollback does not scale the service.
- **A rollout under way is superseded**, exactly as a newer deploy supersedes it.
- **Refusals** (`409 ROLLBACK_NOT_POSSIBLE`): no earlier revision ever succeeded, or the named revision is already the desired one. A desired revision whose deployment *failed* may be deployed again, for example after its image tag was fixed in place.
- **Isolation.** A revision of another service is reported as `404 REVISION_NOT_FOUND`, never as "belongs to another service", so ids from other services or tenants reveal nothing.
- **Kind.** `deployments.kind` is `CREATE`, `DEPLOY` or `ROLLBACK` (Flyway V5). Each existing service's first deployment was backfilled as `CREATE`.

## Consequences

- Rollback gets every property of a normal deploy for free: the lease and fencing, idempotent steps, circuit breaker, drift correction and conditions. The reconciler did not change, and there is no second code path to test against AWS.
- A rollback to a revision that is already serving (the usual case after a failed deploy) finishes at the first reconcile: the ECS service already runs that task definition, so there is nothing to roll out. It clears the `Degraded` condition.
- What a rollback cannot undo: anything outside the revision. Environment variables are part of the revision, and secrets are pinned to a version inside it ([ADR 0017](0017-secrets-in-secrets-manager.md)), so both roll back with it. Database migrations (Phase 3) do not, which ADR 0013 will have to address.
- Revisions accumulate forever. At scale, old revisions that no deployment references could be pruned; that is not needed now.
