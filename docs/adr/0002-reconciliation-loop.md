# ADR 0002: A reconciliation loop instead of imperative deploy calls

## Status

Accepted (Phase 1, Day 4).

## Context

The simple design is imperative: `POST /deploy` calls ECS, waits, and returns the result. It breaks down quickly:

- An ECS rollout takes minutes, and a request thread cannot wait that long. If the process dies halfway, nobody finishes or records the deploy.
- AWS calls fail transiently (throttling, network). Every caller would need retry logic.
- Resources change behind the platform's back. Someone deletes an ECS service by hand, or ECS's circuit breaker rolls a deployment back, and an imperative system never notices.
- With two control plane instances, two requests can act on the same service at once.

## Decision

Follow the Kubernetes controller pattern.

- The **API only records desired state**: a new immutable revision, a `PENDING` deployment, and `generation + 1`. It returns `202 Accepted` at once.
- A **reconciler** loop compares desired state with what AWS reports and makes idempotent calls to close the gap: ensure the task definition, ensure routing, ensure the ECS service, observe.
- **Pending pass** every 5s: services whose `observed_generation < generation`, or whose rollout or teardown is under way. **Full resync** every 60s: every live service, which is what corrects drift.
- Each service is claimed with a lease, so two instances never work on the same service at once (ADR 0014). Provider errors are retried with exponential backoff (5s to 5 min). Waiting for AWS is not an error: the service is simply looked at again 10s later.
- The service's latest deployment decides what the reconciler does: roll out, watch, keep the previous revision, resync or tear down (ADR 0015).
- Status is reported the Kubernetes way: `generation` / `observed_generation` and the conditions `Progressing`, `Available` and `Degraded`.

## Consequences

- Restarts are free. A killed control plane resumes where it left off, because all state is in Postgres and every step is idempotent. Verified on AWS: the control plane was killed mid-rollout, restarted, picked the rollout up and marked it `SUCCEEDED`.
- Drift is corrected without special code paths. An ECS service deleted by hand is recreated by the next resync.
- The API is asynchronous. Clients poll `GET /services/{id}` or the deployment history instead of getting a result back from the deploy call.
- Every provider method has to be idempotent and safe to repeat after a crash at any point. That is the main design constraint on `EcsComputeProvider`: deterministic names, ownership tags checked before touching anything, and "create if missing, update if different".
