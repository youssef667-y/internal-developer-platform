# ADR 0001: PostgreSQL for control-plane state

## Status

Accepted (Phase 1, Day 1).

## Context

The control plane stores desired state (services, immutable revisions, deployments) and coordinates reconcilers, which may run as several instances. The reconciler needs to:

- claim a service so that only one instance works on it at a time;
- write its result only if it still owns the service (a fencing token);
- never overwrite a deploy that the API committed while it was working;
- query by status, by "out of date" (`observed_generation < generation`) and by "due again" (`locked_until <= now`).

The alternative considered was DynamoDB with conditional writes.

## Decision

Use PostgreSQL 16, with schema migrations in Flyway and access through Spring Data JPA, plus a few native queries for the lease.

- Claiming is one statement: `UPDATE ... WHERE id = (SELECT ... FOR UPDATE SKIP LOCKED)`, which sets `locked_until` and a random `lease_token`.
- Releasing and renewing match on the token, so a reconciler that lost its lease changes nothing (ADR 0014).
- Desired state is protected by optimistic locking (`@Version`), so a reconciler result never overwrites a newer deploy.
- Revisions are immutable rows. A deploy is "insert a revision, point the service at it, bump `generation`" in one transaction.

## Consequences

- All of the above takes a few lines of SQL with transactional guarantees. DynamoDB can do each piece (conditional updates for leases, version attributes), but the queries above would need GSIs or scans, and the multi-row deploy would need `TransactWriteItems`.
- Postgres is a server to run. Locally it is docker compose. In Phase 2 the control plane moves to RDS, about $12/month for the smallest instance, where DynamoDB on demand would cost close to nothing. That is accepted for the clearer consistency model.
- Integration tests run against a real Postgres through Testcontainers, so `SKIP LOCKED`, the lease queries and the migrations are tested as they run in production. H2 would not exercise them.
