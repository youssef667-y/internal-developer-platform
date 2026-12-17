# ADR 0015: Deployment tracking and the failure path

## Status

Accepted in Phase 1 (Day 7).

## Context

Until Day 7 the reconciler pushed the desired revision and observed ECS once, in the same pass. A Fargate rollout takes one to three minutes, so every new deployment was first recorded as `FAILED` ("Provider did not report a healthy deployment") and retried with backoff until it happened to be complete when observed. Two problems followed:

- Waiting for AWS counted as failing: the service flapped to `DEGRADED`, and the backoff grew to minutes, delaying the moment the platform noticed the rollout had finished.
- A broken image could never fail for good. With rollback enabled, the ECS deployment circuit breaker returns the service to the previous task definition. The next pass saw the service running the "wrong" task definition and pushed the broken one again, which failed again, in a loop. The spec requires the opposite: mark the deployment `FAILED` and keep the previous revision serving.

## Decision

**The latest deployment of a service selects what a reconcile does.**

| Latest deployment | Mode | Provider calls |
|---|---|---|
| `PENDING` | deploy | ensure task definition, routing, service; observe |
| `IN_PROGRESS` | watch | ensure task definition (lookup) and routing; observe; re-create only if the service is gone |
| `SUCCEEDED` | resync | ensure everything (drift correction); observe |
| `FAILED`, last success exists | keep previous | ensure the last successful revision; observe |
| `FAILED`, never succeeded | observe only | observe |

A revision is pushed once. After that the deployment is only watched, so a rollback by ECS is recognised instead of being undone.

**The provider reports a rollout relative to the task definition the reconciler expects:** `ABSENT`, `IN_PROGRESS`, `COMPLETED`, `FAILED` (a deployment of that task definition has `rolloutState = FAILED`, with the circuit breaker's reason), or `OTHER_REVISION` (the service runs something else). While watching, `OTHER_REVISION` means ECS rolled the deployment back after its failed deployment already drained; the newest "deployment failed" service event gives the reason.

**Waiting is not failing.** When AWS is still working (a rollout, or a teardown waiting for the ECS service to drain), the lease is released with `locked_until = now + 10s` and the attempt counter is reset. Only exceptions from the provider use exponential backoff, and they no longer end the deployment: the error is recorded on it and on the service (`last_error`), and the deployment stays under way.

**A failed deployment is final for its generation:** the deployment becomes `FAILED`, `observed_generation` catches up with `generation` so the pending loop stops, and the service is `DEGRADED`. A newer deploy is the way forward (Phase 2 adds a rollback endpoint).

**Supporting changes:**

- `deployments.created_at` orders deployments. A new deploy supersedes any deployment still under way (recorded as `FAILED`, "Superseded by deployment ..."), and creating a service records its first deployment, so every rollout is tracked.
- `ensureTaskDefinition` searches the family's recent ECS revisions for one tagged with the platform revision before registering, so keeping the previous revision does not register it again and redeploy it.
- Conditions are derived when the API reads a service, from `status`, `last_error`, `running_replicas` and the latest deployment. The API still never calls AWS.
- Two loops: pending (5s) for changed and deploying services, full resync (60s). Both live in `ReconcilerScheduler`, which tests switch off.

## Consequences

- A broken image is reported as `FAILED` with the circuit breaker's reason, and the previous version keeps serving through the ALB the whole time. It takes as long as ECS needs to fail three tasks: about ten minutes when the image cannot be pulled.
- If the very first deployment of a service fails there is nothing to roll back to. The platform leaves the ECS service as the circuit breaker left it and reports `Available=False`.
- A deployment pushed just before a control plane crash is still tracked correctly: it is `PENDING` until the provider has accepted it, and pushing it again is a no-op.
- When the provider keeps refusing a revision (for example an invalid image name rejected at registration), the deployment stays `PENDING` with its error and is retried with backoff until a newer deploy supersedes it. A retry limit is left for later.
- Listing services costs two extra queries per service for the conditions. Fine at Phase 1 page sizes; a join or stored conditions can replace it later.
