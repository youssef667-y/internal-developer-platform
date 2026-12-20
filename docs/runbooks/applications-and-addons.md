# Runbook: applications and PostgreSQL add-ons

Phase 3, item 1 ([ADR 0021](../adr/0021-applications-and-the-postgres-add-on.md),
[ADR 0022](../adr/0022-migrations-at-application-startup.md)). An **application** groups services
and the managed PostgreSQL databases (**add-ons**) they need. A service declares what it needs,
`"needs": [{"addon": "db", "env": "DATABASE_URL"}]`, and the platform does the rest: it creates
the database, waits for it, injects its connection string as a secret, opens the network path
between the two, and deletes everything in reverse order, with a final snapshot of every database.

**Status:** run locally with the fake providers, in the integration tests and through the UI, and
on AWS on 2026-12-20 ([results](../../README.md#phase-3-an-application-with-a-postgresql-database)).
Restoring a lost database (below) has not been tried yet.

## What a team sees

| Step | What happens |
| --- | --- |
| Create an application | `POST /applications {"name": "shop"}`. Free. |
| Add a database | `POST /applications/{id}/addons {"name": "db"}`: `CREATING` for several minutes. One plan, `small`: `db.t4g.micro`, 20 GB gp3, PostgreSQL 16, private, encrypted, deletion protection on, about **$15 a month**. At most 2 per team (`PLATFORM_ADDONS_MAX_PER_TENANT`). |
| Add a service that needs it | `POST /services` with `applicationId` and `needs`. Its first deployment waits, with no AWS call, until the database is `AVAILABLE`; the service shows `Progressing: WaitingForAddons`. |
| Run | The task gets `DATABASE_URL=postgresql://app:…@host:5432/app_db?sslmode=require` from Secrets Manager, and the database's *clients* security group. Nobody sees the password. The database inside PostgreSQL is `app_<name>`: RDS refuses some names, `db` among them. |
| Delete | Admin only, `?confirm=<name>`. Services first, then each database once no live service needs it, each with a final snapshot that is kept. |

The application is **Ready** only when every component is: each service runs its desired
revision, and each database is available.

## Try it locally (5 minutes, free)

```powershell
docker compose -f warmup\docker-compose.yml up -d
# Databases take 4 add-on passes to "create", passes run every 3 s; rollouts take 2 service passes
$env:PROVIDER_FAKE_DATABASE_CREATE_OBSERVATIONS = "4"; $env:RECONCILER_ADDON_CHECK_INTERVAL = "3s"
$env:PROVIDER_FAKE_ROLLOUT_OBSERVATIONS = "2"
cd warmup; .\gradlew.bat :api:bootRun
cd ui; npm run dev        # http://localhost:5173/#/applications
```

In the UI: **Applications → New application → Add database → Add service** (tick the database),
then watch the service wait and start. Try **Delete** on the database while the service needs it
(refused with `ADDON_IN_USE`), then **Delete application** and watch the final snapshot appear.

The same with the API (dev mode needs no token):

```bash
app=$(curl -s -X POST localhost:8080/applications -H 'Content-Type: application/json' \
  -d '{"name":"shop"}' | jq -r .id)
curl -s -X POST localhost:8080/applications/$app/addons -H 'Content-Type: application/json' \
  -d '{"name":"db"}'
curl -s -X POST localhost:8080/services -H 'Content-Type: application/json' -d '{
  "name":"shop-api","image":"nginx:1.27","cpu":256,"memory":512,"port":80,
  "healthCheckPath":"/","replicas":1,"applicationId":"'$app'","needs":[{"addon":"db"}]}'
curl -s localhost:8080/applications/$app | jq '.state, .conditions, .components'
curl -s -X DELETE "localhost:8080/applications/$app?confirm=shop"
```

## Schema migrations: at application startup

The platform does not run migrations ([ADR 0022](../adr/0022-migrations-at-application-startup.md)).
The service migrates its own schema when it starts, with the tool of its framework (Flyway,
Liquibase, Alembic, `rails db:migrate`), which takes a lock so two tasks starting together do not
race. A failed migration makes the new tasks fail their health check, and the previous revision
keeps serving, like any broken release.

**A rollback changes the code, not the data.** Rolling back brings back the previous image and
configuration, including which databases the service is wired to, against a schema the newer
version may already have migrated. So:

- Write migrations the previous version can live with (**expand, then contract**): add a column
  in one release, stop using the old one in the next, drop it in a third.
- A destructive migration (dropping or renaming a column or table) **cannot be undone by a
  rollback**. The only way back is restoring a snapshot, which also loses the writes made since.
- A rollback to a revision that needed a database since deleted is refused (`ADDON_DELETED`).

## Failures and what the platform does

| Situation | What happens |
| --- | --- |
| Creation fails (quota, capacity, a transient AWS error) | The add-on is `DEGRADED` with the error, retried with backoff (5 s, doubling, up to 5 min). Services needing it keep waiting. |
| The instance stops serving (`storage-full`, `incompatible-parameters`, …) | `DEGRADED` with the RDS status. The platform does not change the instance; an operator acts. |
| The instance disappears (deleted by hand) | `DEGRADED: The database instance no longer exists…`, audited once as `addon.lost`. **It is never recreated empty**: services would start against an empty database and look healthy. |
| A service needs a database being deleted | Its deploy fails with that reason; an admin can only delete a database no live service needs. |

### Bringing back a lost database (not yet tried on AWS)

The add-on reconciler only *looks for* an instance it once created; it never creates it again.
So restoring the latest snapshot or automated backup **under the same identifier** brings the
add-on back on its own:

1. Find the identifier: `paas-<addon name>-<first 12 hex digits of the add-on id>` (the add-on
   id is in `GET /addons/{id}`).
2. Restore it from the RDS console or `aws rds restore-db-instance-from-db-snapshot` (or
   `restore-db-instance-to-point-in-time`), with that identifier, the subnet group
   `<platform>-addons`, the security group `<identifier>-db`, and the tags `managed-by=paas` and
   `addon=<add-on id>`. Keep deletion protection on.
3. The credentials secret was never deleted, and the restored instance has the same password, so
   when it is available the add-on returns to `AVAILABLE` and the waiting services start.

## Deleting

- **One database:** `DELETE /addons/{id}?confirm=<name>`, admin only, refused while a live
  service needs it (deploy the service without it first: `{"needs": []}`).
- **The application:** `DELETE /applications/{id}?confirm=<name>`, admin only. Services are
  deleted first; each database is deleted once no live service needs it.

For each database the provider: turns deletion protection off, deletes the instance **with a final
snapshot** named `<identifier>-final-<UTC time of the request>` (and its automated backups), then
deletes its two security groups once nothing uses them, then schedules the credentials secret for
deletion with the 7-day recovery window. The platform never deletes snapshots: the application
page lists them under **Final snapshots**, and an operator deletes them by hand when the data is
no longer needed (snapshot storage is billed).

## On AWS

The infrastructure (`infra/`) creates the subnet group `<name>-addons` and gives the control plane
the permissions below; the control plane gets `PROVIDER_RDS_SUBNET_GROUP` and
`PROVIDER_RDS_BACKUP_RETENTION_DAYS` (1 on the free plan). Without the subnet group the platform
runs, and add-ons report that they are not configured.

The control plane can only:

- create RDS instances and security groups tagged `managed-by=paas`, in the platform VPC and the
  add-on subnet group;
- change, snapshot and delete only instances it tagged, and add rules only to groups it tagged;
- read the value of a secret only for the add-on credentials it generated (tenants' own secrets
  stay write-only).

The acceptance run, as done on 2026-12-20 with the [notes example](../../examples/notes/):

1. Push the notes image to the platform's tenant ECR repository (`terraform output ecr_repository_url`),
   tagged `notes-1.0.0`.
2. In the UI, as a developer: create an application, add a database `db`, add a service `notes`
   with that image, 0.5 vCPU, port 8080, health check `/`, needing `db`. The service waits; the
   RDS instance appears, private, encrypted, protected, tagged; about 4 minutes later the add-on
   is `AVAILABLE`, then the service runs and the application is `Ready`.
3. Write notes with `curl -H "Host: <service host>" http://<alb>/notes -d '{"text":"…"}'`, stop
   the service's task with `aws ecs stop-task`, and read `/notes` again once the replacement
   serves: the notes are there, written by the old task.
4. As an admin, delete the application: the service goes, then the database with its final
   snapshot, then both security groups; the secret is scheduled for deletion.
5. Destroy the environment. **Delete the final snapshots only after checking them, by hand.**

Cost of the run: each database is about $0.02 an hour while it exists, and its snapshot storage
is billed until it is deleted.
