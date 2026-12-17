# Mini-PaaS

A small **internal developer platform**: "Heroku on AWS" for the teams of one company. A team registers a container image; the platform runs it on **ECS Fargate** behind a shared **Application Load Balancer**, reports its status, URL and conditions, and keeps it running through broken deploys, crashes of the platform itself and changes made by hand in AWS. Users never hold AWS credentials; the control plane does all AWS work under its own IAM role.

The core is a **Spring Boot control plane built around a reconciliation loop** (the Kubernetes controller pattern). The API only records *desired state*. A reconciler continuously drives *actual AWS state* towards it, with leases, fencing tokens, idempotent steps, rollout tracking and drift correction.

> **Status: Phase 1 complete.** The control plane runs on a laptop against a sandbox AWS account. It has no authentication (one fixed development tenant), no real users and no production traffic. Everything below was demonstrated in the sandbox, and nothing more is claimed.

## Contents

- [Architecture](#architecture)
- [The reconciler, step by step](#the-reconciler-step-by-step)
- [Failure scenarios demonstrated on AWS](#failure-scenarios-demonstrated-on-aws)
- [Running it](#running-it)
- [Testing and CI](#testing-and-ci)
- [Cost](#cost)
- [Security notes](#security-notes)
- [Decisions (ADRs)](#decisions-adrs)
- [Limitations and what I would do differently at scale](#limitations-and-what-i-would-do-differently-at-scale)

## Architecture

```mermaid
flowchart LR
    db[("PostgreSQL<br/>services, revisions,<br/>deployments")]

    subgraph cp["Control plane (Spring Boot, laptop in Phase 1)"]
        api["api<br/>REST, validation,<br/>conditions"]
        rec["reconciler<br/>pending pass every 5s<br/>full resync every 60s"]
        prov["provider<br/>ComputeProvider"]
        api -->|"desired state<br/>(revision, deployment,<br/>generation + 1)"| db
        rec <-->|"lease, read desired,<br/>record observed"| db
        rec --> prov
    end

    dev["Developer<br/>(curl / UI later)"] -->|"POST /services<br/>POST /services/{id}/deploy"| api

    subgraph aws["AWS sandbox account (eu-north-1)"]
        alb["Shared ALB<br/>host-header rules<br/>{service}-{tenant}.paas.local"]
        subgraph ecs["ECS Fargate cluster"]
            svc1["paas-…-hello<br/>tasks"]
            svc2["paas-…-web<br/>tasks"]
        end
        ecr["ECR"]
        logs["CloudWatch Logs"]
        alb --> svc1
        alb --> svc2
        ecr -.->|image pull| ecs
        ecs -.-> logs
    end

    prov -->|"AWS SDK v2<br/>(ECS, ELBv2)"| aws
    users["Clients"] -->|HTTP| alb

    tf["Terraform<br/>VPC, ALB, cluster, ECR,<br/>IAM, budget, OIDC role"] -.->|platform infra only| aws
    gha["GitHub Actions<br/>build, tests, fmt, tflint,<br/>Checkov, Gitleaks"] -.->|"OIDC, read-only<br/>terraform plan"| aws
```

- **Gradle modules** (in [`warmup/`](warmup/)): `api` (REST, DTOs, validation, conditions), `domain` (entities, repositories, the deployment state machine), `reconciler` (the controller loop), `provider` (`ComputeProvider`, `EcsComputeProvider`, `FakeComputeProvider`).
- **Data plane:** one ECS Fargate cluster and one ALB shared by all tenant services. Each service gets a task definition family, an ECS service, a target group and a host-header listener rule, all created by the reconciler through the AWS SDK, never by Terraform ([ADR 0008](docs/adr/0008-sdk-reconciler-over-terraform-per-service.md)). Everything it creates is tagged `managed-by=paas`, `tenant`, `service`, and ownership is checked before anything is changed.
- **Platform infrastructure** is Terraform in [`infra/`](infra/): VPC with public subnets and no NAT ([ADR 0006](docs/adr/0006-public-subnets-without-nat.md)), ALB, cluster, ECR, IAM roles, a budget alarm, and an optional GitHub OIDC role.

The domain follows the spec: a **service** points at an immutable **revision** (image, CPU, memory, port, health check, env). Each deploy creates a revision and a **deployment** (`PENDING → IN_PROGRESS → SUCCEEDED | FAILED`) and bumps the service's `generation`. The reconciler sets `observed_generation` once AWS has caught up.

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

## Running it

**Locally, no AWS needed.** The fake provider simulates ECS:

```powershell
cd warmup
docker compose up -d          # PostgreSQL 16 on port 5433
.\gradlew.bat test            # needs Docker: integration tests use Testcontainers
.\gradlew.bat :api:bootRun    # http://localhost:8080, provider.type=fake by default
```

Then create a service, deploy a new revision and watch it converge. API examples are in [`warmup/README.md`](warmup/README.md#service-api).

**Against AWS:**

1. Create the platform infrastructure with Terraform: [`infra/README.md`](infra/README.md). Set the budget alarm email in the untracked `terraform.tfvars`.
2. Push the samples to the ECR repository: [`samples/README.md`](samples/README.md).
3. Run the control plane with `PROVIDER_TYPE=ecs` and the Terraform outputs: [`warmup/README.md`](warmup/README.md#running-against-aws-ecs).

**Tear down** in this order: delete every service through the API and wait for `DELETED`; stop the control plane; empty the ECR repository; `terraform destroy`. Terraform does not know about the resources the reconciler created, so a cluster that still has services cannot be destroyed.

> The spec calls the control plane folder `control-plane/`. In this repository it is [`warmup/`](warmup/).

## Testing and CI

- **Reconciler tests** (`ReconcilerEngineTests`, 20) run the real engine against `FakeComputeProvider` and a real PostgreSQL through **Testcontainers**. They cover rollouts, a broken image, a rollback while watching, a failed first deploy, backoff, a pass that cannot stall, lease takeover and fencing, a stale instance that must not recreate a service torn down meanwhile, a deploy during a reconcile, drift (including during a rollout), staged teardown, and two engines on 12 services in parallel with zero overlapping provider calls.
- **Provider tests** (`EcsComputeProviderTest`, `AlbRouterTest`) run against stubbed SDK clients: idempotency, ownership checks, rollout-state mapping, a draining service, the teardown order, and listener rule priority races.
- **API tests** (`ControlPlaneApplicationTests`): validation, error shapes, deployment history, conditions.
- **End to end:** the scenarios above, against the sandbox.

There are 99 tests in total. [CI](.github/workflows/ci.yml) runs on every push and pull request:

- Gradle build and all tests;
- `terraform fmt` and `validate`;
- tflint;
- Checkov, with every skip justified next to its resource;
- Gitleaks over the whole history;
- building and checking both sample images.

A `terraform plan` job assumes a read-only role through **GitHub OIDC** once the repository variables are set. No AWS keys are stored in GitHub.

## Cost

Phase 1 is designed to cost a few dollars in total: the control plane runs on a laptop, there is no NAT gateway and no RDS, and everything is destroyed after each session. While the sandbox is up:

- The ALB is the fixed cost, about $0.6 a day.
- Each 0.25 vCPU / 0.5 GB Fargate task costs about $0.3 a day.
- Public IPv4 addresses cost $0.005 an hour each.

A $10/month AWS Budget alarm is created with the infrastructure. If everything ran around the clock (ALB, a couple of tasks and later a small RDS for the control plane), the total would be roughly $40–60 a month. That is why the default is to destroy.

## Security notes

- **No user AWS credentials.** The control plane acts under its own role, and CI under a read-only OIDC role limited to this repository's `main` branch and pull requests ([ADR 0009](docs/adr/0009-internal-platform-no-user-credentials.md)).
- **Network.** Tasks only accept traffic from the ALB security group; the ALB only egresses into the VPC; the default security group denies everything. Tasks sit in public subnets with public IPs to avoid NAT cost, a documented trade-off ([ADR 0006](docs/adr/0006-public-subnets-without-nat.md)).
- **Ownership checks.** The provider refuses to modify AWS resources that are not tagged as its own, so a name collision cannot hijack someone else's resource.
- **Secrets hygiene.** Gitleaks runs in CI and pre-commit. No account IDs, ARNs or emails are committed: Terraform variables and the backend configuration are git-ignored, and the examples use placeholders.
- **Known gaps** (Phase 2): HTTP only (no domain or certificate yet), no authentication or per-tenant authorization, tenant secrets not supported yet, and some control-plane IAM actions on `Resource: "*"`. Each of these is listed as a Checkov skip with its reason. A threat model document is a Phase 2 deliverable.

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

ADR 0007 (monitoring) and 0011–0013 (database tenancy, CloudFront, migrations) belong to later phases.

## Limitations and what I would do differently at scale

Honest limitations of Phase 1:

- **Laptop control plane, one fixed tenant, no auth.** Phase 2 moves the control plane to ECS and adds Cognito.
- **HTTP only, `*.paas.local` host names.** Reaching a service needs a `Host` header; HTTPS comes with a real domain.
- **Drift recovery has downtime.** ECS will not recreate a service while the deleted one drains (about 3.5 min), so a service deleted by hand is down for roughly 4–5 minutes.
- **Failure detection is as slow as the circuit breaker**: 5–17 minutes depending on the failure. The old revision serves throughout, but the deployment stays `IN_PROGRESS` until then. A platform-side deadline is a possible improvement.
- **Leases rely on the instances' clocks agreeing**, and a process paused for longer than a lease between its renewal and its next AWS call could still act late (see the ADR 0014 amendment).
- A `PENDING` deployment that keeps failing (for example, an invalid image reference) is retried with backoff indefinitely, until the next deploy supersedes it. Listing services computes conditions with one query per service.
- No metrics, dashboards or alerts yet (Phase 2: Prometheus and Grafana).

At scale I would:

- move to **EKS** once there are many teams or a need for Kubernetes-native tooling;
- use **separate AWS accounts** per environment, with private subnets plus NAT or VPC endpoints, TLS and custom domains, and WAF;
- centralise logs (Loki) and add per-service dashboards;
- harden tenant isolation (per-service task roles with permission boundaries, quotas);
- add a provider-side fence, such as a tag carrying the lease token, so that even a paused stale instance cannot act.
