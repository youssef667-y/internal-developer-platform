# ADR 0022: Schema migrations run at application startup, for now

- Status: Accepted
- Date: 2026-12-20
- Phase: 3, item 1 (spec section 6, "Migrations", and open decision in section 25)

## Context

With the Postgres add-on (ADR 0021), tenant applications own database schemas. A new revision often needs a schema change. Two places can run it:

1. **A pre-deploy task:** the platform runs the new image once as a one-off ECS task (`RunTask`, with a command such as `migrate`) and starts the rollout only if it exits with 0.
2. **At application startup:** the application migrates its own schema when it boots (Flyway, Liquibase, Alembic, `rails db:migrate`), using a lock in the database so that two tasks starting at once do not race.

## Decision

**Migrations run at application startup in this phase.** The platform does not run anything before a rollout.

- It needs no new platform machinery: most frameworks already do it, with a database lock (Flyway and Liquibase both take one), and the control plane's own Flyway setup is an example.
- A migration that fails makes the new tasks fail their health check. The ECS circuit breaker stops the rollout and the previous revision keeps serving (ADR 0015), which is the same failure path as any broken release, already visible in the UI and in the deployment's error.

A pre-deploy task is the better design once applications have long migrations (the load balancer health check grace period, 30 seconds, bounds how long startup may take before failed health checks count) or need to run something before any new task serves traffic. It would be a new step in the service reconciler between "ensure task definition" and "ensure service", with its own observed state; nothing in this decision prevents adding it.

## Rollback implications

**A rollback changes the code, not the data.** Rolling back to revision #3 starts revision #3's image against a schema that revision #4 may already have migrated, and no migration tool runs backwards on its own. So:

- Migrations must be **backward compatible with the previous revision** (expand, then contract): add a column in one release, start using it in the next, and drop the old one only when no revision that reads it can be rolled back to.
- A destructive migration (drop or rename a column or table) **cannot be undone by a rollback**. The only way back is restoring a snapshot, which also loses the writes made since.
- The platform cannot tell a safe migration from a destructive one, so the runbook for applications with add-ons says this, and the rollback button's help text does not promise more than "the previous image and configuration".

## Consequences

- Nothing new to build or to secure for this item; the contract with tenants is written down instead.
- Startup migrations are bounded by the health check grace period. Applications whose migrations take longer have to run them another way until the pre-deploy task exists.
