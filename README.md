# Mini-PaaS

A small **internal developer platform**: "Heroku on AWS" for the teams of one company. A team registers a container image; the platform runs it on **ECS Fargate** behind a shared **Application Load Balancer**, reports its status, URL and conditions, and keeps it running through broken deploys, crashes of the platform itself and changes made by hand in AWS. Users never hold AWS credentials; the control plane does all AWS work under its own IAM role.

The core is a **Spring Boot control plane built around a reconciliation loop** (the Kubernetes controller pattern). The API only records *desired state*. A reconciler continuously drives *actual AWS state* towards it, with leases, fencing tokens, idempotent steps, rollout tracking and drift correction.

> **Status: Phase 2 complete (the CV stop point of the spec), and two Phase 3 items done.** Teams sign in with Cognito, see only their own services, and deploy, configure, roll back, read logs and open per-service Grafana dashboards from a React UI, served by nginx on ECS behind CloudFront. The control plane itself runs on ECS with RDS ([demonstrated](#phase-2-the-control-plane-on-aws)). Applications can now have a managed PostgreSQL database: an app kept its data across a task restart and was deleted with a final snapshot, on AWS ([demonstrated](#phase-3-an-application-with-a-postgresql-database)). Frontends deploy as static sites to S3 and CloudFront, with `/api/*` going to a service of their choice, and roll back without uploading anything ([demonstrated](#phase-3-the-platforms-ui-on-ecs-and-a-static-site)). Written and checked but not yet run: the GitHub Actions workflows (CI, and CD behind an approval), because the repository is not on GitHub yet. It is a sandbox: one AWS account, no real users, no production traffic. Everything listed as demonstrated was run, and nothing more is claimed.

![Demo: register a service, deploy, a broken deploy while the previous revision keeps serving, one-click rollback, a refused image, environment variables and a secret, the audit log, Grafana](docs/images/phase2-demo.gif)

*This recording is a local run: the fake provider stands in for ECS, with `PROVIDER_FAKE_FAILING_IMAGE_TAG=broken`, and dev mode signs you in ([runbook](docs/runbooks/phase2-demo.md#a-locally)). The same flow on AWS, with Cognito sign-in, is described under [Phase 2: the control plane on AWS](#phase-2-the-control-plane-on-aws).*

## Contents

- [Architecture](#architecture)
- [What a team can do](#what-a-team-can-do)
- [The reconciler, step by step](#the-reconciler-step-by-step)
- [Failure scenarios demonstrated on AWS](#failure-scenarios-demonstrated-on-aws)
- [Observability](#observability)
- [Running it](#running-it)
- [Testing and CI](#testing-and-ci)
- [Cost](#cost)
- [Security notes](#security-notes)
- [Decisions (ADRs)](#decisions-adrs)
- [Limitations and what I would do differently at scale](#limitations-and-what-i-would-do-differently-at-scale)

## Architecture

```mermaid
flowchart LR
    user["Team member<br/>(browser)"] -->|HTTPS| cf["CloudFront"]
    user -.->|sign in, PKCE| cognito["Cognito<br/>roles + tenant groups"]
    cf -->|"/ and /api/*<br/>+ origin secrets"| alb
    visitor["Site visitor"] -->|HTTPS| sitecf["CloudFront<br/>one per static site"]
    sitecf -->|"/"| s3[("S3<br/>site builds")]
    sitecf -->|"/api/*<br/>+ service header"| alb

    subgraph aws["AWS account (eu-north-1)"]
        alb["Shared ALB"]
        subgraph ecs["ECS Fargate cluster"]
            cp["Control plane<br/>api · reconciler · providers"]
            ui["Platform UI<br/>nginx"]
            svc1["paas-…-shop-api<br/>tasks"]
            svc2["paas-…-web<br/>tasks"]
        end
        rds[("RDS PostgreSQL<br/>desired state,<br/>revisions, deployments,<br/>audit log")]
        sm["Secrets Manager<br/>tenant secrets"]
        cwl["CloudWatch Logs"]
        alb -->|"rule: origin header"| cp
        alb -->|"rule: UI origin header"| ui
        alb -->|"host-header rules"| svc1
        alb --> svc2
        cp <--> rds
        cp -->|"AWS SDK v2<br/>(control-plane role)"| ecs
        cp --> sm
        cp -->|FilterLogEvents| cwl
        sm -.->|injected at start| svc1
        svc1 -.-> cwl
    end

    clients["Clients"] -->|HTTP| alb
    cp -->|"dashboards,<br/>tenant folders"| grafana["Grafana"]
    prom["Prometheus<br/>+ Alertmanager + YACE"] -->|scrape :9090| cp
    prom --> grafana
    gha["GitHub Actions"] -.->|"OIDC: read-only plan;<br/>deploy role after approval"| aws
```

- **Gradle modules** (in [`warmup/`](warmup/)):
  - `api`: REST, security, DTOs, validation, conditions, audit log.
  - `domain`: entities, repositories, the deployment state machine.
  - `reconciler`: the controller loop, metrics, dashboard sync.
  - `provider`: the interfaces `ComputeProvider`, `SecretStore`, `LogSource` and `DashboardProvider`, with AWS, Grafana and in-memory implementations.
  - The API never calls AWS itself.
- **Data plane:** one ECS Fargate cluster and one ALB shared by all tenant services.
  - Each service gets a task definition family, an ECS service, a target group and a host-header listener rule.
  - The reconciler creates them through the AWS SDK, never Terraform ([ADR 0008](docs/adr/0008-sdk-reconciler-over-terraform-per-service.md)).
  - Everything it creates is tagged `managed-by=paas`, `tenant` and `service`. Ownership is checked in code before anything is changed, and IAM enforces the same rule.
- **Control plane on AWS** ([ADR 0020](docs/adr/0020-control-plane-on-aws-and-gated-cd.md)):
  - a Fargate service in the same cluster, with RDS PostgreSQL;
  - the platform's UI as an nginx container on ECS ([ADR 0023](docs/adr/0023-platform-ui-on-ecs.md)), behind CloudFront, which also proxies `/api/*`;
  - CD through GitHub Actions, with an approval gate enforced by IAM.
- **Platform infrastructure** is Terraform in [`infra/`](infra/):
  - VPC with public subnets and no NAT ([ADR 0006](docs/adr/0006-public-subnets-without-nat.md)), ALB, cluster, ECR;
  - IAM roles, Cognito, RDS, CloudFront;
  - a budget alarm, and GitHub OIDC roles.

The domain follows the spec:

- A **service** points at an immutable **revision**: image, CPU, memory, port, health check, environment variables, and references to secrets.
- Each change creates a revision and a **deployment** (`PENDING → IN_PROGRESS → SUCCEEDED | FAILED`) and bumps the service's `generation`. The reconciler sets `observed_generation` once AWS has caught up.
- A **rollback** is an ordinary deployment of an older revision ([ADR 0016](docs/adr/0016-rollback-as-a-deployment.md)).

## What a team can do

All of it through the UI ([`ui/`](ui/)) or the REST API (OpenAPI at `/swagger-ui.html`):

| | How it works |
| --- | --- |
| **Sign in** | Cognito hosted UI, authorization code with PKCE. Roles `viewer` < `developer` < `admin` and the tenant come from Cognito groups (`tenant-<team>`). Every query is scoped to the caller's tenant in one place; another team's service is simply "not found". ([ADR 0018](docs/adr/0018-cognito-auth-and-tenant-isolation.md)) |
| **Register and deploy** | Image, size, port, health check, replicas. Images must come from the platform's ECR repository or a trusted registry. Status, conditions and a deployment timeline update live. |
| **Environment variables and secrets** | Variables live in the revision. Secret values go straight to Secrets Manager, pinned by version, and are never stored in PostgreSQL or shown again ([ADR 0017](docs/adr/0017-secrets-in-secrets-manager.md)). Each change is a deployment. |
| **Roll back** | One click to the previous good revision, or to any listed revision; rolling back twice undoes the first rollback. It brings back the previous image and configuration, not the previous data ([ADR 0022](docs/adr/0022-migrations-at-application-startup.md)). |
| **Applications and databases** *(Phase 3)* | Group services into an application and add a managed PostgreSQL database. A service declares what it needs; it waits until the database is available, then receives `DATABASE_URL` as a secret and a network path to it. The application is Ready only when every part is. Deleting goes in reverse order and keeps a final snapshot of every database; a lost database is reported, never recreated empty ([ADR 0021](docs/adr/0021-applications-and-the-postgres-add-on.md), [runbook](docs/runbooks/applications-and-addons.md)). |
| **Static sites** *(Phase 3)* | Upload a frontend's build as a zip; it is checked (paths, size, `index.html`), stored as an immutable build and served over HTTPS by the site's own CloudFront distribution. `/api/*` on the site goes to one of the application's services, so there is no CORS. A new build or a rollback switches the served build in one change and clears the cache ([ADR 0024](docs/adr/0024-static-sites.md), [example](examples/notes-web/)). |
| **Logs** | Container output from CloudWatch Logs, filtered by time and pattern. |
| **Metrics** | Opens the service's own Grafana dashboard, in a folder only the team can see ([ADR 0019](docs/adr/0019-observability-and-tenant-dashboards.md)). |
| **Activity** | An append-only audit log: who changed what, and what the reconciler concluded. |

## The reconciler, step by step

```mermaid
sequenceDiagram
    autonumber
    participant S as Scheduler (5s / 60s)
    participant R as ReconcilerEngine
    participant DB as PostgreSQL
    participant P as ComputeProvider (ECS)

    S->>R: services that are out of date or due again
    R->>DB: claim: UPDATE ... FOR UPDATE SKIP LOCKED<br/>locked_until = now + 60s, lease_token = random
    R->>DB: prepare: read service + latest deployment → mode
    loop each step that changes AWS
        R->>DB: renew lease WHERE lease_token = mine (else stop)
        R->>P: ensureTaskDefinition / ensureRouting / ensureService
    end
    R->>P: observe (read-only): rollout state, running tasks
    R->>DB: record: release WHERE lease_token = mine<br/>then update deployment, status, conditions
```

1. **Claim** (short transaction). One `UPDATE` with `FOR UPDATE SKIP LOCKED` takes a 60-second lease and a random token. Other instances skip the service. A crashed instance's lease simply expires.
2. **Prepare** (short transaction). The service's **latest deployment decides the mode**:

   | Latest deployment | Mode | What happens |
   |---|---|---|
   | `PENDING` | DEPLOY | register the task definition, ensure routing, push the new revision to ECS; the deployment becomes `IN_PROGRESS` |
   | `IN_PROGRESS` | WATCH | observe only, **never push again**; `SUCCEEDED` when ECS completes the rollout, `FAILED` when the circuit breaker trips or ECS rolls back |
   | `SUCCEEDED` | RESYNC | re-ensure everything; repairs drift such as a deleted ECS service |
   | `FAILED`, with an earlier success | KEEP_PREVIOUS | keep the last good revision running; the broken one is never pushed again |
   | `FAILED`, never succeeded | OBSERVE_ONLY | nothing to fall back to; report what ECS does |
   | service `DELETING` | TEARDOWN | ECS service → wait for the drain → listener rule → target group → task definitions, one step per pass |

3. **Converge** (no transaction open). Idempotent provider calls: deterministic names, "describe, then create or update", ownership tags checked first. **Before every call that changes AWS the lease is renewed with its token.** If another instance took it over (for example because a call stalled on the network), the pass stops before changing anything. Every AWS SDK call is bounded at 15 seconds, retries included.
4. **Record** (short transaction). Release the lease `WHERE lease_token = mine`. If the token no longer matches, the result is discarded (fencing). Otherwise update the deployment, the service status, the URL and the running task count. Optimistic locking (`@Version`) means a deploy committed by the API meanwhile is never overwritten.
5. **Timing.** A rollout or teardown that is still under way is looked at again after 10 seconds; waiting is not failing. Provider errors back off exponentially, from 5 seconds up to 5 minutes. A full resync every 60 seconds catches drift.

The API reports Kubernetes-style **conditions** (`Progressing`, `Available`, `Degraded`, each with a reason and a message) computed from what the reconciler recorded, without calling AWS. Details: [ADR 0002](docs/adr/0002-reconciliation-loop.md), [ADR 0014](docs/adr/0014-reconciler-leases-backoff-and-fencing.md), [ADR 0015](docs/adr/0015-deployment-tracking.md).

## Failure scenarios demonstrated on AWS

### Phase 1: the reconciler against real ECS

All in the sandbox account (eu-north-1), with the samples in [`samples/`](samples/) and `nginx` images, while `curl` probed the ALB every 15 seconds. The script to reproduce them is [docs/runbooks/demo.md](docs/runbooks/demo.md).

| Scenario | What happened |
|---|---|
| **Deploy, reach it through the ALB** | `RUNNING` about 70–90 s after `POST /services`; `curl -H "Host: hello-00000000.paas.local" http://<alb>/` returns the app, an unknown host gets the ALB's 404. |
| **Broken image: crashes at start** (`samples/broken`) | Deployment `IN_PROGRESS` → ECS circuit breaker tripped after about 5.5 min and rolled back → deployment `FAILED`: *"Rollout was rolled back: … deployment failed: tasks failed to start."* Conditions `Progressing=False/DeploymentFailed`, `Available=True`, `Degraded=True`. **The previous revision kept serving: ALB 200 on every probe** (one probe was lost to the laptop's network). Resyncs never pushed the broken revision again. |
| **Broken image: cannot be pulled** (`nginx:does-not-exist`) | Same path; the breaker needed about 17 minutes. The old revision served 200 throughout. |
| **Recovery deploy** after a failure | New revision `RUNNING` in about 3 minutes, with no downtime. |
| **Kill the controller mid-deploy** | Control plane stopped while the deployment was `IN_PROGRESS`; on restart it went back to watching and marked the deployment `SUCCEEDED` within 21 seconds, without registering anything twice. |
| **Two controller instances** | Two control planes on the same database; the service was created through one, then redeployed and deleted through the other. 52 leases across both instances, **0 overlapping**, exactly one task definition per revision. This run also exposed a race (one instance stalled past its lease on network timeouts while the other tore the service down); it was fixed with lease renewal before every AWS change, see the [ADR 0014 amendment](docs/adr/0014-reconciler-leases-backoff-and-fencing.md#amendment-day-10-renew-the-lease-before-every-step-that-changes-aws). |
| **Delete the ECS service by hand** (drift) | `aws ecs delete-service --force`: the platform reported `Progressing=True/Restoring` while ECS drained the old service for about 3.5 min (ECS refuses to recreate a draining service), then recreated it. Serving again about 4.5 min after the deletion. (A laptop network timeout showed briefly as `Degraded=True/ReconcileError` at the start and cleared on retry.) |
| **Delete through the API** | Staged teardown; `DELETED` after about 3 minutes. Verified afterwards: no target group, no listener rule, no active task definition, no ECS service left. |

The circuit breaker durations are ECS's own (its failure threshold is set by AWS), not the platform's.

### Phase 2: the control plane on AWS

On 2026-12-18 in the same account: the control plane on Fargate with RDS, and two Cognito users: `alice` (`developer`, team `dev`) and `bob` (`admin`, team `other`). The account cannot create CloudFront distributions until AWS Support verifies it, so this ran with `cloudfront_enabled = false`: the UI ran locally and reached the API on the ALB with the origin header ([runbook](docs/runbooks/phase2-demo.md#b-on-aws)). The browser steps were driven by Playwright through the real Cognito hosted UI; the API steps by a script with Cognito tokens.

| Scenario | What happened |
|---|---|
| **First deployment of the control plane** | It failed, and the failure was contained. Tomcat could not create its work directory: under a read-only root filesystem, Fargate mounts the `/tmp` volume owned by root with mode 0755, and the process runs as a non-root user. The ECS circuit breaker stopped the rollout after about 4 minutes. Fixed by declaring `/tmp` a `VOLUME` in the image, so Fargate keeps the image's mode (1777). |
| **Control plane start** | Flyway applied V1–V8 to RDS PostgreSQL 16 over TLS in 1.4 s. Spring Boot was ready in 68 s on 0.5 vCPU, and the ALB target was healthy about 2 minutes after the rollout began. |
| **Front door** | Without the origin header, or with a wrong one, the ALB answers 404. With it but without a token, the API answers 401. |
| **Sign in, roles, teams** | The hosted UI sign-in lands in the UI as alice, team `dev`, role `developer`. `/me` reports each user's name, team and role from their Cognito groups. A developer deleting a service gets 403. |
| **The whole flow in the UI** | Create a service from `public.ecr.aws/nginx/nginx:1.27`: running in under a minute. Then deploy `nginx:1.28` (revision 2), set `FEATURE_FLAG` (revision 3), and roll back to revision 1. Each rollout took about 3 minutes on Fargate. *Activity* showed every step with its author, and *Logs* showed nginx's output from CloudWatch Logs. |
| **The same through the API** | `RUNNING` 80 s after `POST /services`, and HTTP 200 through the ALB with the service's `Host` header. The deploy, environment-and-secret and rollback steps each converged in 150–160 s. After the rollback, revision 1 was both desired and live. |
| **Changes faster than rollouts** | A deploy, a configuration change and a rollback were requested within seconds of each other. The two unfinished deployments were marked failed ("Superseded by … before it finished") and never pushed; the rollback converged at once. |
| **Image allowlist** | `evil.example.com/miner:1` was refused with `IMAGE_NOT_ALLOWED`. |
| **Tenant isolation** | bob asked for alice's service, its environment, logs and audit log, and tried to deploy it: 404 each time, 5 of 5. bob's service list was empty. |
| **Audit** | Every change was recorded with the user's name (`alice`), and every outcome as `reconciler`. The secret's value appeared nowhere. |
| **Stop the control plane mid-deploy** | `aws ecs stop-task` on the control plane's only task, 3 s after a tenant deployment went `IN_PROGRESS`. ECS started a replacement and the API answered again after 94 s. The new instance took over the rollout and marked it `SUCCEEDED` 166 s after the stop. Exactly one new task definition was registered for the revision. |

On 2026-12-20, once AWS Support had verified the account, the same environment ran **with CloudFront**:

| Scenario | What happened |
|---|---|
| **The front door** | The distribution was created in 3.5 minutes. The UI is served over HTTPS from the private S3 bucket, and `/api/*` reaches the control plane (401 without a token). Straight to the ALB, the API still answers only the listener's 404. |
| **Sign-in through CloudFront** | It failed at first: Cognito refused the redirect with "Client is not enabled for OAuth2.0 flows". Cognito matches redirect URLs exactly, and Terraform registered the CloudFront URL without the trailing slash the UI sends. Fixed in Terraform; then alice and an admin of team `dev` signed in through the hosted UI (bob's checks used tokens from the CLI). |

Not demonstrated yet: the GitHub Actions workflows (the repository is not on GitHub) and Grafana on AWS (monitoring runs locally).

### Phase 3: an application with a PostgreSQL database

Also on 2026-12-20, through the CloudFront UI: an application `shop` with a database `db`, and the [notes example](examples/notes/) needing it, an app that keeps notes in PostgreSQL and migrates its schema with Flyway at startup. The spec's acceptance test for this item: *an app persists data across task restarts; deleting the app takes a final snapshot* ([runbook](docs/runbooks/applications-and-addons.md#on-aws)).

| Scenario | What happened |
|---|---|
| **Creating the database** | It failed at first, and the failure was contained: RDS refused the database name `db` as reserved. The add-on showed `DEGRADED` with that error and retried with backoff, while the service waited (`WaitingForAddons`) without touching AWS. Fixed by naming the database `app_<name>`; after the new control plane rolled out, the next retry created the instance, available about 4 minutes later. |
| **The instance** | `db.t4g.micro`, PostgreSQL 16, 20 GB gp3, not publicly accessible, encrypted, deletion protection on, in the add-on subnet group, tagged `managed-by=paas` with its tenant, application and add-on. Its security group admits port 5432 only from the add-on's *clients* group, which the notes service carried next to the platform's task group. The task definition referenced the secret's `url` key, unpinned. |
| **Wiring** | The service started about a minute after the database became available, and the application turned `Ready` (`AllComponentsReady`). |
| **Data across a task restart** | Three notes were written through the ALB by task `ip-10-42-3-250`. That task was stopped with `aws ecs stop-task`; the replacement `ip-10-42-24-90` was serving 40 s later and returned the three notes, each still marked as written by the stopped task. |
| **Isolation and roles** | To bob (team `other`), the application, the database and the service were all 404, and deleting the database 404. alice (a `developer`) got 403 deleting the application. |
| **Deleting the application** | Requested by an admin in the UI with the name as confirmation. The ECS service was drained and gone first (about 3 minutes); then deletion protection was turned off and the instance deleted with the final snapshot `paas-db-528eeae2cfa0-final-20261220185926`; then both security groups were deleted and the credentials secret scheduled for deletion (7-day window). The application was `DELETED` about 8 minutes after the request, and its page lists the snapshot as kept. |

### Phase 3: the platform's UI on ECS, and a static site

On 2026-12-22 the platform's own UI moved from S3 to an nginx container on ECS behind the same CloudFront front door ([ADR 0023](docs/adr/0023-platform-ui-on-ecs.md)), and tenants' frontends went to S3 and CloudFront ([ADR 0024](docs/adr/0024-static-sites.md)). Through the UI, signed in as an admin of team `dev`: the application `shop` with a database `db`, the notes service needing it, and the [notes site](examples/notes-web/) `web` calling notes on `/api/*`. The spec's acceptance test for this item: *a static frontend deployed and updated through the platform*.

| Scenario | What happened |
|---|---|
| **The UI on ECS** | `/`, `/config.json` and deep links answered by nginx through CloudFront, `/api/me` 401 without a token. Sign-in through the Cognito hosted UI, then everything below. |
| **Creating the site** | The zip was uploaded through the API to the sites bucket under the site's and the build's IDs (17:21:59 UTC). The control plane created the site's distribution, tagged `managed-by=paas` with its tenant, application and site, reading the bucket through origin access control; it was deployed about 5 minutes later. The bucket answers a direct request with 403. |
| **Serving** | `index.html` and `app.js` from S3 with `Cache-Control: no-cache`; a path like `/some/client/route` gets `index.html` (the SPA function). |
| **`/api/*`, which failed twice at first** | The service had no address yet when the site was created, so the site was created without `/api/*`, and the resync added it once notes was running. CloudFront refused that update twice: first "OriginReadTimeout is required for updates", then, after a fix, "The parameter SmoothStreaming flag is missing". The provider had rebuilt origins and behaviours from scratch, dropping what CloudFront fills in on creation and then requires. The site showed `DEGRADED` with the error and kept serving build 1 while it retried with backoff. Fixed and rolled out ([ADR 0024](docs/adr/0024-static-sites.md#consequences)); the next retry added the API origin and behaviour, and `/api/notes` on the site returned the notes service's JSON once CloudFront had deployed the change. |
| **A note through the site** | Added on the site's page: browser, CloudFront `/api/*`, the ALB's header rule, the notes task, PostgreSQL. The site showed it, written by the notes task. |
| **Deploying build 2** | Uploaded on the site's page (17:48:23 UTC). The site served "Notes, version 2" within seconds, with the same note (the data is in PostgreSQL, not in the site). The platform marked build 2 live once the distribution was deployed and the invalidation of `/*` complete, about a minute later. |
| **Rolling back to build 1** | "Serve again" on build 1: nothing was uploaded; the origin path went back to build 1's prefix, the site showed build 1 within seconds, and a third invalidation completed. Both builds stay stored until the site is deleted. |

![A static site on AWS: created with /api/* to the notes service, a note added through it, build 2 deployed, then build 1 served again](docs/images/static-site-aws.gif)

![A service on AWS after a rollback](docs/images/ui-overview-aws.png)

![Its activity](docs/images/ui-activity-aws.png)

## Observability

Prometheus scrapes the control plane's Micrometer metrics, and YACE turns AWS's CloudWatch metrics for the ALB and ECS into Prometheus series labelled by the `tenant` and `service` tags. Grafana is the only dashboard users see ([ADR 0019](docs/adr/0019-observability-and-tenant-dashboards.md), [`monitoring/`](monitoring/)).

- **Platform dashboard** (operators): reconciler queue depth, stalled deployments, services backing off, pass and reconcile durations, deployment outcomes and time to converge, AWS failures with throttling told apart, API traffic and latency, JVM and database pool.
- **Per-service dashboards**, created through the Grafana HTTP API when a service is first deployed and deleted with it: requests, 5xx, latency and unhealthy targets from the ALB; CPU and memory from ECS; running against desired tasks; deployments as annotations.
- **Tenant isolation in Grafana:** one folder per tenant, viewable only by the team `tenant-<name>`. Tested against a real Grafana in Testcontainers: tenant A cannot open, search or edit tenant B's dashboards or folder.
- **Alerts** on the platform's own health, with promtool unit tests in CI: control plane down, error rate, reconciler stalled, deployments stalled, deployment failure rate, AWS errors, AWS throttling.

![Platform dashboard](docs/images/grafana-platform.png)

## Running it

**Locally, no AWS needed.** The fake provider simulates ECS, and dev mode signs every local request in as the admin of tenant `dev`:

```powershell
cd warmup
docker compose up -d                    # PostgreSQL 16 on port 5433
.\gradlew.bat test                      # needs Docker: integration tests use Testcontainers
.\gradlew.bat :api:bootRun              # http://localhost:8080, provider.type=fake
cd ..\ui; npm ci; npm run dev           # http://localhost:5173
docker compose -f ..\monitoring\docker-compose.yml up -d   # optional: Prometheus, Alertmanager, Grafana
```

The whole Phase 2 flow, locally and on AWS, is scripted in [docs/runbooks/phase2-demo.md](docs/runbooks/phase2-demo.md). API examples are in [`warmup/README.md`](warmup/README.md#service-api).

**On AWS:**

1. Create the platform infrastructure with Terraform: [`infra/README.md`](infra/README.md).
2. Push a control plane image and set `control_plane_image_tag`. This adds RDS, the control plane service and CloudFront: [infra/README.md](infra/README.md#control-plane-on-aws-phase-2). A new AWS account cannot create CloudFront distributions until AWS Support verifies it; until then `cloudfront_enabled = false` runs the control plane behind the ALB alone, and the UI runs locally.
3. Invite users into Cognito groups and open the CloudFront URL.
4. From then on, the [CD workflow](.github/workflows/cd.yml) deploys each commit on `main` after an approval.

A control plane on a laptop against AWS still works, as in Phase 1: [`warmup/README.md`](warmup/README.md#running-against-aws-ecs).

**Tear down:**

1. Delete every service (as an admin of its team) and wait for `DELETED`.
2. Turn off the database's deletion protection, then run `terraform destroy`. A final snapshot is always kept.

The reconciler's resources are unknown to Terraform, so a cluster that still has services cannot be destroyed. Details: [infra/README.md](infra/README.md#teardown).

> The spec calls the control plane folder `control-plane/`. In this repository it is [`warmup/`](warmup/).

## Testing and CI

169 JUnit tests. The integration tests run against a real PostgreSQL through **Testcontainers**, and against a real Grafana for tenant isolation.

- **Reconciler** (`ReconcilerEngineTests`, 26): the real engine against `FakeComputeProvider`.
  - Rollouts, a broken image, a rollback noticed while watching, a failed first deploy.
  - Backoff, and a pass that cannot stall.
  - Lease takeover and fencing, including a stale instance that must not recreate a service torn down meanwhile.
  - Drift (including during a rollout), staged teardown.
  - Two engines on 12 services in parallel with zero overlapping provider calls.
  - Metrics, dashboards, and the reconciler's audit trail.
- **Tenancy and security:**
  - `AuthAndTenancyTests`: token validation, roles, and 14 cross-tenant attempts that must all answer 404.
  - `AuditAndImagePolicyTests` and `ImagePolicyTest`: the audit log, its append-only trigger, the image allowlist.
  - `GrafanaTenantIsolationTests`: folder permissions in a real Grafana 13.
- **Features:** `RevisionsAndRollbackTests`, `EnvAndSecretsTests`, `ServiceLogsTests`, `MetricsEndpointTests`, `ControlPlaneApplicationTests` (validation, error shapes, deployment history, conditions).
- **Providers:** `EcsComputeProviderTest`, `AlbRouterTest`, `SecretsManagerSecretStoreTest` and `CloudWatchLogSourceTest`, against stubbed SDK clients (idempotency, ownership checks, rollout states, teardown order, rule priority races).
- **End to end:** the [failure scenarios](#failure-scenarios-demonstrated-on-aws) above, against the sandbox.

[CI](.github/workflows/ci.yml) runs on every push and pull request:

- the Gradle build and all tests;
- a type check and build of the UI;
- `promtool` (config and alert rule unit tests) and `amtool` checks;
- `terraform fmt` and `validate`, tflint, and Checkov (every skip justified next to its resource);
- Gitleaks over the whole history;
- building and checking the sample images;
- a read-only `terraform plan` through GitHub OIDC once configured.

[CD](.github/workflows/cd.yml):

1. Builds the image, scans it with Trivy, and builds the UI, all without AWS access.
2. Waits for approval on the `production` environment.
3. Rolls out the new image and the UI.

## Cost

| Running | Monthly, always on (eu-north-1) |
| --- | --- |
| Phase 1 foundation: ALB, a couple of 0.25 vCPU tenant tasks, public IPv4 addresses | about $25 |
| Phase 2 control plane: RDS `db.t4g.micro`, a 0.5 vCPU / 1 GB Fargate task, the 0.25 vCPU / 0.5 GB UI task, their IPv4 addresses, the database secret, CloudFront at demo traffic | about $50 more ([breakdown](infra/README.md#monthly-cost-of-the-always-on-additions-eu-north-1-on-demand)) |
| Each PostgreSQL add-on (Phase 3): RDS `db.t4g.micro`, 20 GB gp3, its secret; only while a team has one, at most 2 per team | about $15 each, plus snapshot storage for deleted ones |
| Each static site (Phase 3): a CloudFront distribution, its builds in S3, one invalidation per deploy; at most 3 per team | cents at demo traffic (CloudFront free tier) |
| Cognito (free tier), Secrets Manager per tenant secret ($0.40) | small |

The sandbox is destroyed after each session, so real spending stays at a few dollars. A budget alarm is created with the infrastructure. Main levers: no NAT gateway, Single-AZ RDS, one control plane task, and the control plane switch off by default (`control_plane_image_tag` unset). The monitoring stack runs locally in Docker.

## Security notes

The full analysis, STRIDE by trust boundary, with the test that proves each mitigation and the remaining risks, is in the **[threat model](docs/threat-model.md)**. In short:

- **No user AWS credentials.**
  - The control plane acts under its own role, whose writes IAM limits to `paas-*` resources and rules tagged `managed-by=paas` ([ADR 0009](docs/adr/0009-internal-platform-no-user-credentials.md)).
  - Tenant tasks have no AWS credentials at all.
  - CI uses a read-only OIDC role. CD uses a deploy role that only the approved `production` environment can assume.
- **Authentication and tenant isolation.**
  - Cognito access tokens are fully validated.
  - Roles are checked in one place.
  - Every query is scoped to the caller's tenant; cross-tenant access answers 404.
  - Grafana folders are per tenant.
- **Secrets.** Values live only in Secrets Manager. They are never stored in PostgreSQL, logged, returned or audited.
- **Audit.** An append-only log of every change and of what the reconciler concluded; the database refuses updates and deletes.
- **Supply chain.**
  - An image allowlist for tenants.
  - Trivy on the control plane image, Dependabot, and Gitleaks in CI and pre-commit.
  - No account IDs, ARNs or emails in the repository.
- **Network.**
  - Tasks accept traffic only from the ALB, and the database only from the control plane.
  - The API is reachable only through CloudFront.
  - Public subnets without NAT are a documented cost trade-off ([ADR 0006](docs/adr/0006-public-subnets-without-nat.md)).
- **Known gaps** (see the threat model):
  - No TLS on the ALB without a domain, so the CloudFront-to-ALB leg is plain HTTP.
  - A shared execution role for tenant tasks.
  - The audit trigger does not stop the database owner.
  - No per-tenant quotas yet.

## Decisions (ADRs)

| ADR | Decision |
|---|---|
| [0001](docs/adr/0001-postgres-for-control-plane-state.md) | PostgreSQL for control-plane state |
| [0002](docs/adr/0002-reconciliation-loop.md) | Reconciliation loop instead of imperative deploy calls |
| [0003](docs/adr/0003-compute-provider-interface.md) | A `ComputeProvider` interface, and what changed in it |
| [0004](docs/adr/0004-ecs-fargate-over-eks.md) | ECS Fargate rather than EKS |
| [0005](docs/adr/0005-build-vs-buy.md) | Build vs buy |
| [0006](docs/adr/0006-public-subnets-without-nat.md) | Public subnets without NAT |
| [0008](docs/adr/0008-sdk-reconciler-over-terraform-per-service.md) | AWS SDK in a reconciler, not Terraform per service |
| [0009](docs/adr/0009-internal-platform-no-user-credentials.md) | Internal platform; users never hold AWS credentials |
| [0010](docs/adr/0010-workload-types.md) | Where each kind of component runs |
| [0014](docs/adr/0014-reconciler-leases-backoff-and-fencing.md) | Leases, backoff, fencing tokens, and lease renewal |
| [0015](docs/adr/0015-deployment-tracking.md) | Deployment tracking, circuit breaker, rollback |
| [0016](docs/adr/0016-rollback-as-a-deployment.md) | Rollback is an ordinary deployment of an older revision |
| [0017](docs/adr/0017-secrets-in-secrets-manager.md) | Secrets in Secrets Manager, pinned by version, never in PostgreSQL |
| [0018](docs/adr/0018-cognito-auth-and-tenant-isolation.md) | Cognito, roles from groups, tenant isolation in one place |
| [0019](docs/adr/0019-observability-and-tenant-dashboards.md) | Prometheus and Grafana, per-service dashboards, tenant folders |
| [0020](docs/adr/0020-control-plane-on-aws-and-gated-cd.md) | Control plane on ECS with RDS, UI on CloudFront, gated CD |
| [0021](docs/adr/0021-applications-and-the-postgres-add-on.md) | Applications, the Postgres add-on, one RDS instance per add-on |
| [0022](docs/adr/0022-migrations-at-application-startup.md) | Schema migrations at application startup, and what a rollback cannot undo |
| [0023](docs/adr/0023-platform-ui-on-ecs.md) | The platform's own UI runs on ECS, behind the same CloudFront distribution |
| [0024](docs/adr/0024-static-sites.md) | Static sites: one CloudFront distribution per site, builds in one shared bucket |

Numbers 0007 and 0011–0013 are unused: the spec reserved them for monitoring, now covered by 0019, and for Phase 3 topics, which got the next free numbers when they were decided (database tenancy in 0021, migrations in 0022).

## Limitations and what I would do differently at scale

Honest limitations:

- **No domain, so no TLS on the ALB.** Tenant services are reached with a `Host` header, and the CloudFront-to-ALB leg is plain HTTP. This is the first thing to fix before real use.
- **Monitoring runs locally** (docker compose), not on AWS. On AWS the Metrics button is hidden until a Grafana URL is configured.
- **Grafana team membership is synced on demand** (OSS Grafana has no team sync).
- **Drift recovery has downtime.** ECS will not recreate a service while the deleted one drains, so a service deleted by hand is down for 4–5 minutes.
- **Failure detection is as slow as the ECS circuit breaker:** 5–17 minutes. The old revision serves throughout.
- **Leases rely on clocks agreeing**, and a process paused between its lease renewal and its next AWS call could still act late (see the ADR 0014 amendment).
- **Quotas are basic:** at most 2 databases per team; no rate limits or compute quotas yet.
- **Add-on databases sit in the public subnets** (there is no NAT gateway, ADR 0006). They are not publicly accessible and their security group admits only the services that need them, but private subnets would be the production setup.
- **Restoring a lost database is manual** (the runbook has the steps, not yet tried on AWS).
- **One AWS account, Single-AZ database, one control plane task.**

At scale I would:

- move to **EKS** once there are many teams or a need for Kubernetes-native tooling;
- use **separate AWS accounts** for the platform and per environment, with private subnets plus NAT or VPC endpoints, TLS and custom domains, and WAF;
- give each tenant its own execution role and permission boundaries, and enforce quotas;
- run the monitoring stack on AWS with Grafana behind Cognito, add Loki for logs, and ship the audit log to immutable storage;
- add a provider-side fence, such as a tag carrying the lease token, so that even a paused stale instance cannot act.
