# ADR 0003: A `ComputeProvider` interface between the reconciler and AWS

## Status

Accepted (Phase 1, Day 4). Interface revised on Days 7 and 8; see below.

## Context

The reconciler holds the interesting logic: which mode a service is in, what to do on failure, when a deployment is done. Testing that logic against real AWS would be slow, costly and flaky. Failure paths such as a circuit breaker trip, a throttled call or a half-finished teardown would be hard to trigger on demand. Phase 3 also adds other workload types (static sites, a database add-on, possibly Lambda).

## Decision

All AWS access goes through one interface in the `provider` module:

```java
TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision);
RoutingRef ensureRouting(ServiceSpec spec);
void ensureService(ServiceSpec spec, TaskDefinitionRef td, RoutingRef routing, int replicas);
ObservedState observe(ServiceSpec spec, TaskDefinitionRef expected);   // read-only
boolean deleteService(ServiceSpec spec);                                // true when nothing is left
```

- `EcsComputeProvider` implements it with the AWS SDK v2 (ECS and ELBv2).
- `FakeComputeProvider` implements it in memory. Tests can inject failures, slow or staged rollouts, circuit-breaker rollbacks, deletions by hand and multi-step teardowns, and the reconciler cannot tell the difference.
- `provider.type=fake|ecs` selects the implementation at startup.

## What changed from the first sketch, and why

- `observe(spec)` became `observe(spec, expected)`, returning a rollout state (`ABSENT`, `IN_PROGRESS`, `COMPLETED`, `FAILED`, `OTHER_REVISION`). A bare "running count" cannot tell "rolling out revision 3" from "ECS rolled back to revision 2 and is healthy". Only the provider knows how to compare what runs with what should run.
- `deleteService` returns a boolean instead of blocking. ECS needs minutes to drain a service before its target group can be deleted. A blocking call would hold a lease for minutes; a boolean lets the reconciler come back later.
- `ensureService` has to tolerate a service that ECS is still draining after a deletion by hand. It returns and lets the next pass try again. This came from an AWS end-to-end run, not from the design.

These are the learnings the spec asks to record. A long-running operation needs a "not done yet, call me again" shape, and state must be reported relative to an expectation. Both carry over to the RDS add-on in Phase 3, where creating a database takes 5–10 minutes.

## Consequences

- The reconciler is covered by fast tests against the fake (`ReconcilerEngineTests`, with Testcontainers Postgres) for every failure path, and `EcsComputeProvider` by unit tests against a stubbed SDK client. Real AWS is used only for end-to-end checks.
- The fake has to stay faithful to ECS behaviour. When AWS surprised us (draining services, rollbacks reported as a different task definition), the fake was updated first and a test was written against it.
