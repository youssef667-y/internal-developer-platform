# ADR 0021: Applications, the managed Postgres add-on, and database tenancy

- Status: Accepted
- Date: 2026-12-20
- Phase: 3, item 1 ("application and component model with the managed Postgres add-on")

## Context

Until now a tenant deploys single web services. Phase 3 groups them into **applications** made of components with dependencies (spec section 6): an API that needs a database must not start before the database exists, must receive its connection string without anyone handling a password, and must be the only thing that can reach it. Deleting the application must not lose data silently.

Three questions had to be answered first:

1. **Database tenancy** (spec section 6 and open decision in section 25): one RDS instance per database, or one shared instance with a database per tenant?
2. **How components and their dependencies are stored**, given that the Phase 1 schema already has `services.type` and a nullable `services.application_id` for this purpose.
3. **How credentials reach the container** without a password ever being stored in Postgres (rule 13).

## Decision

### 1. One RDS instance per add-on

Each Postgres add-on is its own RDS instance: PostgreSQL 16, `db.t4g.micro`, 20 GB gp3, single-AZ, encrypted, **not publicly accessible**, TLS required (the PostgreSQL 16 default `rds.force_ssl = 1`), deletion protection on. It costs **about $15 a month while it exists** (the same figures as the control plane's own database in `infra/README.md`), and a few cents a month for its final snapshot once deleted. A per-tenant quota (`platform.addons.max-per-tenant`, 2 by default) keeps a sandbox from growing a bill by accident.

The shared instance was rejected for now:

| | Instance per add-on (chosen) | Shared instance, database per add-on |
|---|---|---|
| Cost | ~$15/month each | one instance for everyone |
| Isolation | separate instance, network and credentials | shared CPU, memory, connections; one bad query slows every tenant |
| How the platform creates one | the RDS API, through a provider like every other AWS resource | SQL (`CREATE DATABASE`, `CREATE ROLE`) over the network, with the **master password of every tenant's data** in the control plane |
| Final snapshot on delete | native (`DeleteDBInstance` with a final snapshot) | none per database; a `pg_dump` job would have to be built |
| Creation time | 5 to 10 minutes | seconds |

The deciding points are the last three rows: the shared instance would make the control plane a SQL client holding the keys to all tenant data, which breaks the "all AWS access goes through providers" shape of the system, and the spec's acceptance criterion (deleting the app takes a final snapshot) has no native equivalent per database. The slow creation is what section 6 asks the reconciler to model anyway (`CREATING`). A shared instance remains the right choice for throwaway databases such as PR previews; that would be a second add-on type, not a change to this one.

### 2. Model: applications group services and add-ons; edges live in revisions

- **`applications`** (Flyway V9): `id`, `tenant_id`, `name` (unique per tenant among live applications), `status` (`ACTIVE`, `DELETING`, `DELETED`).
- **Web services stay in `services`.** `services.application_id` (already in V1) now references `applications`. A service outside an application keeps working exactly as before.
- **Add-ons get their own table, `addons`:** type (`postgres`), plan (`small`), status, the reconciler's lease columns, and the **references** the reconciler records once the database exists: endpoint, connection secret ARN, client security group id. Add-ons are not services: they have no image, revisions or replicas, so sharing the table would leave most columns meaningless.
- **A dependency edge ("needs") is part of a revision**, in `revision_addons (revision_id, addon_id, env_name)`. A revision is the complete, immutable configuration a service runs with, and which database it talks to is configuration: a rollback goes back to the revision's databases too. The edge's `env_name` is the variable the connection string is injected as (`DATABASE_URL` by default), so a service can need two databases.

Only service-to-add-on edges exist in this item. Service-to-service edges need internal DNS (Service Connect) and come with it; the static-site-to-API edge comes with static sites (item 3).

### 3. Dependency-aware reconciliation

- A separate add-on reconciler, with the same lease, fencing and backoff rules as the service reconciler (ADR 0014), drives each add-on through `CREATING -> AVAILABLE`, and `DELETING -> DELETED`. It looks again every 30 seconds while RDS works.
- **A service deployment whose revision needs an add-on that is not yet `AVAILABLE` waits**: no AWS call is made, the deployment stays `PENDING` with the message "waiting for add-on db (CREATING)", and the service is looked at again shortly. Nothing that depends on the database moves until it exists.
- **Failure is per component.** An add-on that fails to create is `DEGRADED` with the reason; its dependents keep waiting; other components are unaffected. A failed API deployment leaves the database alone.
- **Application status is derived, never stored twice**: `Ready` when every component is ready (services `RUNNING` at their desired generation, add-ons `AVAILABLE`), `Degraded` naming the failing components, `Progressing` otherwise.
- **Drift correction stops at data.** A missing security group or secret is recreated, but **a database instance that disappears after it was available is reported (`DEGRADED`, "instance not found") and never silently recreated empty**: an empty database that looks healthy hides data loss. Restoring from a snapshot is an operator decision.

### 4. Credentials and wiring

1. Before creating the instance, the provider generates a 32-character alphanumeric master password (`SecureRandom`) and stores it in Secrets Manager as `paas/{tenantId}/addons/{addonId}`, a JSON secret tagged `managed-by=paas`. **The password never goes in Postgres**, and it is written before `CreateDBInstance`, so a crash between the two steps cannot lose it.
2. When the instance is available, the provider adds the endpoint and a `url` key, `postgresql://app:<password>@<host>:5432/<db>?sslmode=require`, to the same secret. This is the one place where the control plane **reads** a secret value: only add-on credentials it generated itself (IAM limits `GetSecretValue` to `paas/*/addons/*` secrets tagged `managed-by=paas`), never a tenant's own secrets.
3. A dependent service's task definition gets `DATABASE_URL` from the secret's `url` key (`valueFrom = <arn>:url::`). Unlike tenant secrets (ADR 0017) it is **not pinned to a version**: the add-on owns its credentials, and a later password rotation must reach new tasks.
4. **Network.** Each add-on gets two security groups: the database's own, allowing 5432 **only from** a second, rule-less "clients" group, and that clients group, which the provider attaches to the ECS services whose revision needs the add-on. So only the services that declared the dependency can open a connection, not every task in the cluster. Both live in the platform VPC and the instance has no public address.

### 5. Deletion runs in reverse and always keeps a snapshot

- `DELETE /applications/{id}` and `DELETE /addons/{id}` require **admin** and an explicit confirmation (`?confirm=<name>`), and answer `202`.
- An add-on that a live service still needs cannot be deleted on its own (`409`). Deleting an application marks everything `DELETING`; the services are torn down first, and **an add-on's teardown waits until no live service needs it**: frontend, then API, then database.
- RDS deletion always takes a **final snapshot**, named when the deletion is requested (`<instance>-final-<UTC time>`) and returned by the API, so the tenant knows where the data went. The provider turns deletion protection off as the first step of an explicitly confirmed delete; a click in the console still has to do it by hand. Snapshots are never deleted by the platform.
- After the instance is gone, the security groups are deleted and the credentials secret is scheduled for deletion with the 7-day recovery window of ADR 0017.

## Consequences

- An add-on is **5 to 10 minutes** of `CREATING` before its dependents start, which the API, UI and conditions make visible instead of hiding.
- **Every add-on is about $15 a month**, and each deleted one leaves a snapshot that costs a little until an operator removes it. The quota and the cost table in `infra/README.md` say so.
- The control plane gains RDS, security group and (narrow) `GetSecretValue` permissions, each limited by the `managed-by=paas` tag; see `infra/modules/iam`.
- Resizing, engine upgrades, password rotation, read replicas and restoring from a snapshot are not part of this item. Each is a new desired-state field on the add-on and a provider step, not a redesign.
- The `DatabaseProvider` is a second provider interface next to `ComputeProvider`, not a change to it: the reconciler passes the add-on's references to the compute provider as part of the service's spec (secrets and security groups to attach).
