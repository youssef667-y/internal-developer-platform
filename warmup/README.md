# Mini-PaaS Control Plane

This directory contains the Spring Boot control plane for Mini-PaaS.

## Local development

Requirements:

- Java 21
- Docker Desktop

Start PostgreSQL:

```powershell
docker compose up -d
```

Run tests:

```powershell
.\gradlew.bat test
```

Start the API:

```powershell
.\gradlew.bat :api:bootRun
```

The application uses these local database defaults:

```text
DB_URL=jdbc:postgresql://127.0.0.1:5433/mini_paas
DB_USERNAME=mini_paas
DB_PASSWORD=mini_paas_dev
```

Override them with environment variables when running outside local development.

## Authentication and tenants

`auth.mode` (`AUTH_MODE`) decides how requests are authenticated ([ADR 0018](../docs/adr/0018-cognito-auth-and-tenant-isolation.md)):

- **`dev`** (default for local runs): no token. A request **from this machine** acts as an admin of the `dev` tenant. Requests from anywhere else, or through a proxy, get `401`. The examples in this file use this mode.
- **`cognito`**: every request needs a Cognito **access token** (`Authorization: Bearer ...`) from the user pool created by `infra/modules/cognito`. Set `AUTH_COGNITO_ISSUER` and `AUTH_COGNITO_CLIENT_ID` from the Terraform outputs `cognito_issuer` and `cognito_ui_client_id`.

A user's Cognito groups decide what they may do:

| Group | Grants |
|---|---|
| `viewer` | read services, revisions, deployments, env vars and secret names |
| `developer` | also register, deploy, roll back, and change env vars and secrets |
| `admin` | also delete services |
| `tenant-<name>` | membership of the team `<name>`; exactly one per user |

Each team only ever sees its own services: another team's service is reported as `404 SERVICE_NOT_FOUND`. `GET /me` shows the caller's tenant and role as the platform sees them. Health, the OpenAPI document and Swagger UI need no token. In Swagger UI, use **Authorize** to paste an access token.

Get a token from a terminal (the dev environment enables `USER_PASSWORD_AUTH` for this; see `infra/README.md` for creating users):

```powershell
$tf = terraform -chdir=..\infra\environments\dev output -json | ConvertFrom-Json
$auth = aws cognito-idp initiate-auth `
  --client-id $tf.cognito_ui_client_id.value `
  --auth-flow USER_PASSWORD_AUTH `
  --auth-parameters "USERNAME=<email>,PASSWORD=<password>" | ConvertFrom-Json
$headers = @{ Authorization = "Bearer $($auth.AuthenticationResult.AccessToken)" }
Invoke-RestMethod http://localhost:8080/me -Headers $headers
```

## Metrics and dashboards

Prometheus metrics are at `/actuator/prometheus`. They cover the reconciler (pass and reconcile timers, queue depth, stalled deployments, services backing off), deployment outcomes and durations, AWS errors split by throttling, plus HTTP, JVM and database pool metrics. The endpoint needs no token. On AWS it is served only on the management port (`MANAGEMENT_SERVER_PORT`), which the load balancer never forwards to.

With `GRAFANA_URL` set, every deployment of a new generation creates or updates the service's Grafana dashboard in its tenant's folder, and deleting the service removes it. `monitoring/` has the local Prometheus, Alertmanager and Grafana stack, the alert rules and their tests: see `monitoring/README.md`.

## Running against AWS ECS

By default the control plane uses an in-memory fake provider and never calls AWS. To deploy to ECS Fargate, apply the Terraform foundation (`infra/README.md`) and export its outputs:

```powershell
$tf = terraform -chdir=..\infra\environments\dev output -json | ConvertFrom-Json
$env:AWS_PROFILE = "mini-paas-sandbox"
$env:PROVIDER_TYPE = "ecs"
$env:PROVIDER_ECS_REGION = "eu-north-1"
$env:PROVIDER_ECS_CLUSTER = $tf.ecs_cluster_name.value
$env:PROVIDER_ECS_SUBNETS = $tf.public_subnet_ids.value -join ","
$env:PROVIDER_ECS_SECURITY_GROUPS = $tf.task_security_group_id.value
$env:PROVIDER_ECS_EXECUTION_ROLE_ARN = $tf.execution_role_arn.value
$env:PROVIDER_ECS_LOG_GROUP = $tf.services_log_group_name.value
$env:PROVIDER_ECS_VPC_ID = $tf.vpc_id.value
$env:PROVIDER_ECS_LISTENER_ARN = $tf.alb_listener_arn.value
# Optional, default paas.local:
# $env:PROVIDER_ECS_BASE_DOMAIN = "paas.example.com"
.\gradlew.bat :api:bootRun
```

In Git Bash, set `MSYS2_ENV_CONV_EXCL=PROVIDER_` first: otherwise the shell rewrites `/mini-paas-dev/services` into a Windows path before Java sees it, and the control plane refuses to start with an invalid log group name.

A service is created as:

- the ECS service `paas-{first 8 characters of the tenant id}-{name}`, for example `paas-00000000-demo`, running a task definition of the same family;
- a target group `paas-{27 hex digits of the service id}` (IP targets, the service's health check path);
- a rule on the shared ALB listener forwarding the host `{name}-{tenant short}.{base domain}` to it, for example `demo-00000000.paas.local`.

The API reports that address as `url` once the service is running. `paas.local` is not a real domain, so send the host header to the ALB yourself:

```powershell
curl.exe -H "Host: demo-00000000.paas.local" "http://$($tf.alb_dns_name.value)/"
```

A host with no service behind it gets the listener's 404. Check the ECS side with:

```powershell
aws ecs describe-services --cluster $env:PROVIDER_ECS_CLUSTER --services paas-00000000-demo `
  --query "services[0].{status:status,running:runningCount,desired:desiredCount,rollout:deployments[0].rolloutState}"
```

A Fargate rollout takes one to three minutes: the service is `DEPLOYING` meanwhile, then `RUNNING`. A broken image takes longer to fail, because ECS keeps starting tasks until its deployment circuit breaker trips: measured at about 5.5 minutes for a container that exits at once (`samples/broken`) and about 17 minutes for an image that cannot be pulled. The previous revision keeps serving throughout.

Delete services through the API before running `terraform destroy`.

Health check:

```text
http://localhost:8080/actuator/health
```

Flyway applies migrations from `api/src/main/resources/db/migration`. Hibernate validates the schema but does not create or modify it.

## Service API

The API is documented by an OpenAPI document at `http://localhost:8080/v3/api-docs`. **Swagger UI** at `http://localhost:8080/swagger-ui.html` lists every endpoint and lets you try them from the browser.

Start the application, then create a service. The name becomes part of a host name, so it must start with a letter, use only `a-z`, `0-9` and `-`, and be at most 54 characters. `cpu` and `memory` must be a combination Fargate supports, for example 256 with 512, 1024 or 2048:

```powershell
$body = @{
  name = "demo"
  image = "nginx:1.27"
  cpu = 256
  memory = 512
  port = 8080
  healthCheckPath = "/"
  replicas = 1
  env = @{ MODE = "development" }
} | ConvertTo-Json

$service = Invoke-RestMethod `
  -Method Post `
  -Uri http://localhost:8080/services `
  -ContentType "application/json" `
  -Body $body

$service
```

List services:

```powershell
Invoke-RestMethod http://localhost:8080/services
```

Read one service:

```powershell
Invoke-RestMethod "http://localhost:8080/services/$($service.id)"
```

Request a new deployment. This only records desired state and creates a `PENDING` deployment; the reconciler acts on it. A deploy changes the desired revision: fields you leave out keep their current value, so a new image needs only `image`. Giving only `replicas` scales the current revision without making a new one. Deploying to a service that is being deleted returns `409 SERVICE_DELETING`:

```powershell
Invoke-RestMethod `
  -Method Post `
  -Uri "http://localhost:8080/services/$($service.id)/deploy" `
  -ContentType "application/json" `
  -Body (@{ image = "nginx:1.28" } | ConvertTo-Json)

# Scale without a new revision
Invoke-RestMethod `
  -Method Post `
  -Uri "http://localhost:8080/services/$($service.id)/deploy" `
  -ContentType "application/json" `
  -Body (@{ replicas = 2 } | ConvertTo-Json)
```

Read deployment history, newest first. Each deployment has a `kind` (`CREATE`, `DEPLOY` or `ROLLBACK`) and the `revisionNumber` it rolled out:

```powershell
Invoke-RestMethod "http://localhost:8080/services/$($service.id)/deployments"
```

### Environment variables and secrets

Both reach the container as environment variables and both live in revisions, so every change makes a new revision of the same image and deploys it (deployment `kind` `CONFIG`). A rollback restores them too. Names use letters, digits and `_`; `AWS_*` and `ECS_*` are reserved; one name cannot be both a variable and a secret.

Replace all plain variables (variables left out are removed):

```powershell
Invoke-RestMethod `
  -Method Put `
  -Uri "http://localhost:8080/services/$($service.id)/env" `
  -ContentType "application/json" `
  -Body (@{ env = @{ MODE = "production"; FEATURE_X = "on" } } | ConvertTo-Json)

Invoke-RestMethod "http://localhost:8080/services/$($service.id)/env"
```

Set a secret. The value goes straight to **AWS Secrets Manager** (`paas/{tenantId}/{serviceId}/{NAME}`; with the fake provider, an in-memory store) and never into PostgreSQL. The new revision stores only a reference pinned to the secret's version, and ECS injects the value when the task starts ([ADR 0017](../docs/adr/0017-secrets-in-secrets-manager.md)):

```powershell
Invoke-RestMethod `
  -Method Put `
  -Uri "http://localhost:8080/services/$($service.id)/secrets/DB_PASSWORD" `
  -ContentType "application/json" `
  -Body (@{ value = "change-me" } | ConvertTo-Json)

# Names and update times only; values are never returned
Invoke-RestMethod "http://localhost:8080/services/$($service.id)/secrets"

# Remove it from the service (kept in Secrets Manager for rollbacks until the service is deleted)
Invoke-RestMethod -Method Delete -Uri "http://localhost:8080/services/$($service.id)/secrets/DB_PASSWORD"
```

If Secrets Manager cannot be reached, the API answers `502 PROVIDER_UNAVAILABLE` and changes nothing. Deleting the service schedules its secrets for deletion with a 7-day recovery window, after its ECS service is gone.

### Logs

Read a service's container output, oldest first. By default this is the last 15 minutes, up to 200 lines. `start` and `end` take ISO-8601 instants, `limit` goes up to 1000, `filter` takes a CloudWatch Logs filter pattern such as `ERROR`, and `nextToken` continues a long result:

```powershell
(Invoke-RestMethod "http://localhost:8080/services/$($service.id)/logs?filter=ERROR").lines |
  Format-Table timestamp, taskId, message
```

With the ECS provider, lines come from CloudWatch Logs: the task definitions' `awslogs` driver writes them to streams named `<family>/app/<task id>`, and the API reads only the streams of the requested service. The control-plane role may call `logs:FilterLogEvents` on that one log group. With the fake provider there are no containers, so the endpoint returns a single explanatory line.

### Audit log

Every change is recorded with who made it, in the same transaction as the change: `service.create`, `service.deploy`, `service.rollback`, `env.replace`, `secret.put`, `secret.delete` and `service.delete`. The reconciler adds what it concluded, as actor `reconciler`: `deployment.succeeded`, `deployment.failed`, `service.drift_corrected` and `service.deleted`. Entries hold names, never secret or variable values. The table refuses `UPDATE`, `DELETE` and `TRUNCATE` (Flyway V8).

```powershell
(Invoke-RestMethod "http://localhost:8080/services/$($service.id)/audit").content |
  Format-Table occurredAt, actor, action
Invoke-RestMethod http://localhost:8080/audit       # the whole tenant, newest first
```

The UI shows it on each service's **Activity** tab.

### Allowed images

Images must come from an allowed registry or repository (spec section 12). By default these are Docker official images (`nginx:1.28` is `docker.io/library/nginx:1.28`) and the AWS public gallery (`public.ecr.aws/`). On AWS, Terraform adds the platform's tenant-services ECR repository. Anything else is answered with `400 IMAGE_NOT_ALLOWED` before a revision is created:

```text
PLATFORM_IMAGES_ALLOWED=docker.io/library/,public.ecr.aws/,<account>.dkr.ecr.<region>.amazonaws.com/<repository>
```

An entry ending in `/` allows everything below it; any other entry is exactly one repository. `*` allows any well-formed image, for local experiments.

### Revisions and rollback

Every deploy that changes the image or configuration creates a new **immutable** revision; the database rejects updates to a revision. List them newest first. `desired` marks the revision the service should run; `live` marks the revision of its last successful deployment:

```powershell
(Invoke-RestMethod "http://localhost:8080/services/$($service.id)/revisions").content |
  Select-Object number, image, desired, live
```

Roll back with one call. Without a body, the target is the revision of the most recent successful deployment other than the desired one: after a failed deploy, the revision that is still serving; after a successful deploy, the one before it. Rolling back twice in a row undoes the first rollback, as on Heroku:

```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:8080/services/$($service.id)/rollback"
```

Or name the revision:

```powershell
Invoke-RestMethod `
  -Method Post `
  -Uri "http://localhost:8080/services/$($service.id)/rollback" `
  -ContentType "application/json" `
  -Body (@{ revisionId = "<revision id>" } | ConvertTo-Json)
```

A rollback is an ordinary deployment of an earlier revision: it creates no revision, keeps the replica count, supersedes a rollout that is still under way, and is carried out by the reconciler like any other deployment ([ADR 0016](../docs/adr/0016-rollback-as-a-deployment.md)). It answers `409 ROLLBACK_NOT_POSSIBLE` when no earlier revision ever deployed successfully, or when the named revision is already the desired one (unless its deployment failed, in which case deploying it again is allowed). A revision of another service is reported as `404 REVISION_NOT_FOUND`.

Mark a service for deletion. The reconciler tears it down and marks it `DELETED`; the row remains in PostgreSQL:

```powershell
Invoke-RestMethod `
  -Method Delete `
  -Uri "http://localhost:8080/services/$($service.id)"
```

### Applications and add-ons

Phase 3: group services into an application and give them a managed PostgreSQL database. The full walkthrough, failure handling and deletion are in the [runbook](../docs/runbooks/applications-and-addons.md).

```powershell
$app = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/applications" `
  -ContentType "application/json" -Body (@{ name = "shop" } | ConvertTo-Json)
Invoke-RestMethod -Method Post -Uri "http://localhost:8080/applications/$($app.id)/addons" `
  -ContentType "application/json" -Body (@{ name = "db" } | ConvertTo-Json)
$api = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/services" -ContentType "application/json" -Body (@{
  name = "shop-api"; image = "nginx:1.27"; cpu = 256; memory = 512; port = 80; healthCheckPath = "/"; replicas = 1
  applicationId = $app.id; needs = @(@{ addon = "db"; env = "DATABASE_URL" })
} | ConvertTo-Json)
(Invoke-RestMethod "http://localhost:8080/applications/$($app.id)").conditions
```

The service waits for the database (`Progressing: WaitingForAddons`), then runs with `DATABASE_URL` from Secrets Manager. `needs` is part of the revision: a deploy can change it (`"needs": []` removes the database), and a rollback goes back to the old wiring, but is refused with `409 ADDON_DELETED` if that database is gone. Deleting needs the admin role and the name: `DELETE /addons/{id}?confirm=db` (refused with `409 ADDON_IN_USE` while a live service needs it) or `DELETE /applications/{id}?confirm=shop` (services first, then databases, each with a final snapshot).

## Module boundaries

- `api`: REST controllers, DTOs, validation, and application services
- `domain`: JPA entities and repository ports
- `reconciler`: desired-state reconciliation
- `provider`: the `ComputeProvider` abstraction, the in-memory `FakeComputeProvider`, and `EcsComputeProvider` (task definitions, ECS services, and ALB target groups and listener rules); the `DatabaseProvider` for add-ons, with `FakeDatabaseProvider` and `RdsDatabaseProvider` (RDS instances, their security groups and credentials)

The API does not call AWS directly. It records desired state in PostgreSQL for the reconciler.

## Reconciler

Each service is reconciled in three steps, so no database transaction is open while the provider works:

1. **Claim:** a short transaction takes a 60-second lease (`locked_until` plus a random `lease_token`) and commits it.
2. **Work:** idempotent provider calls, outside any transaction. Before each call that changes AWS the lease is renewed with its token; if another instance took it over meanwhile, the pass stops there. AWS SDK calls are bounded at 15 seconds, so one step cannot outlive the lease.
3. **Record:** a short transaction releases the lease only if the token still matches, then writes the outcome.

Two loops drive it (`ReconcilerScheduler`): every `RECONCILER_PENDING_INTERVAL` (5s) the services whose desired state changed or whose rollout is under way, and every `RECONCILER_RESYNC_INTERVAL` (60s) all services, which also corrects drift. `RECONCILER_SCHEDULING_ENABLED=false` turns both off. Several control plane instances can run at once: each service is leased before it is touched.

The service's latest deployment decides what a reconcile does:

| Latest deployment | Reconciler |
|---|---|
| `PENDING` | registers the task definition, ensures routing, pushes it to the ECS service; the deployment becomes `IN_PROGRESS` |
| `IN_PROGRESS` | only watches the rollout, never pushes again; `SUCCEEDED` when ECS completes it, `FAILED` when the circuit breaker trips or ECS rolls it back |
| `SUCCEEDED` | resync: recreates or repairs what drifted, for example an ECS service deleted by hand |
| `FAILED` | keeps the last successful revision running; the broken one is never pushed again. Deploy a fixed revision to move on |

A rollout or teardown that is still under way is looked at again after 10 seconds; that is not a failure. Provider errors (throttling, invalid requests) leave the deployment under way with its `error` set and are retried with exponential backoff (5s doubling to 5 minutes). Deleting a service tears it down in steps (ECS service, wait for the drain, listener rule, target group, task definitions) and only then marks it `DELETED`.

`GET /services/{id}` reports conditions derived from what the reconciler recorded, without calling AWS:

| Condition | True when |
|---|---|
| `Progressing` | a deployment, drift repair or teardown is under way |
| `Available` | tasks were running at the last observation; stays true after a failed deployment while the previous revision serves, false once a delete is requested |
| `Degraded` | the latest deployment failed, or the reconciler keeps hitting errors; `message` says why |

See `docs/adr/0014-reconciler-leases-backoff-and-fencing.md` and `docs/adr/0015-deployment-tracking.md`.
