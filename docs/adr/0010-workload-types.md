# ADR 0010: Where each kind of component runs

## Status

Accepted (Phase 1). Phase 1 implements only the first row.

## Context

A real application is more than one container: an API, a database, a static frontend, perhaps a worker. Putting everything in containers is simple but wrong for stateful parts and wasteful for static files.

## Decision

Each kind of component goes where it fits, behind a provider of its own:

| Component | Runs on | Phase |
|---|---|---|
| Web service / API | ECS Fargate behind the shared ALB | 1 (implemented) |
| Worker, scheduled job | ECS Fargate, without routing | 3 |
| Database | RDS PostgreSQL, as a managed add-on attached to a service; the connection string is injected as a secret | 3 |
| Static frontend | S3 + CloudFront | 3 |
| Cache | ElastiCache, same pattern as the database | 3, optional |

Rules:

- **One container, one process. No state in containers.** Fargate storage is lost on restart, so a database image such as `postgres:16` is not accepted for persistent data; only throwaway environments may use one, with a clear warning.
- **Static files are not served from a container** when S3 + CloudFront can serve them more cheaply and faster. A small app that serves its own frontend from its backend is fine.
- Sidecars (log shippers, proxies) are allowed inside a task; a database is not a sidecar.

## Consequences

- Phase 1 is deliberately limited to web services on ECS so that it can be finished. The `ComputeProvider` interface (ADR 0003), with its "not done yet, call again" teardown and expectation-based observe, is shaped for the slower providers that come next.
- Wiring components together (dependency order, injecting a database's address into a service) is a Phase 3 reconciler feature, built on the same lease and condition machinery.
