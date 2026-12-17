# Mini-PaaS: Internal Developer Platform on AWS (Final Specification)

> **How to use this file (for the AI assistant in the IDE):** This is the single source of truth for the project. Read it fully before writing any code. Work one phase and one day at a time, respect the scope of the current phase, and follow the rules in section 18. If anything is ambiguous, or you want to deviate from this spec, ask first and propose an ADR. This file supersedes any earlier version of the spec.

---

## Table of contents
1. Project summary and goals
2. Scope and positioning
3. Constraints and principles
4. Where the platform deploys (workload types)
5. Core concepts (domain model)
6. Application model and component wiring
7. Tech stack
8. Architecture
9. Database schema
10. API
11. The reconciler and the ComputeProvider
12. Security and multi-tenancy
13. Observability (Prometheus and Grafana)
14. Infrastructure as code and CI/CD
15. Testing strategy and failure scenarios
16. Repository layout and ADRs
17. AWS services: why each one exists
18. Rules for the AI assistant
19. Phases (1, 2, 3)
20. Cost guardrails
21. Risks and mitigations
22. Where the finished project stands out (and where it does not)
23. README checklist
24. Day 1 starter prompt
25. Open decisions

---

## 1. Project summary and goals

A small **internal developer platform** ("Heroku on AWS"). A developer registers a service (a container image), clicks deploy, and the platform runs it on **AWS ECS Fargate** behind an **ALB** with a URL, environment variables, secrets, logs, metrics, and rollback. Developers never touch AWS directly. Over time the platform grows from "one web service" to "an application made of components" (web services, managed databases, static sites, workers), with the platform wiring the components together.

The core is a **Spring Boot control plane** built around a **reconciliation loop** (the Kubernetes controller pattern): the API records *desired state*, and a reconciler continuously drives *actual AWS state* toward it, idempotently and safely.

**Goal of the project:** a portfolio project that demonstrates backend depth (state machines, idempotency, concurrency, multi-tenancy, dependency ordering) and cloud/DevOps depth (ECS, IAM, networking, Terraform, CI/CD with OIDC, observability). It must be finishable, demoable, and well documented. Depth and evidence matter more than the number of tools.

**Build vs buy:** Heroku, Render, AWS Copilot, and Backstage plus Terraform setups exist. This project is built for learning and control. Record this in an ADR. The engineering around the AWS calls (reconciler, idempotency, locking, failure handling, wiring) is the point, not the idea itself.

**Target role profile:** backend and cloud engineering (platform engineering sits between the two). The README must keep the backend depth visible (controller design, failure handling, API, data modeling), not only infrastructure.

---

## 2. Scope and positioning

- **Internal platform for a single company**, not a public PaaS for strangers. Tenants are **teams**. Running untrusted public code (abuse, crypto-mining, billing, hard isolation guarantees) is explicitly out of scope. Tenant isolation is still enforced and tested, because teams in one company should not see each other's services.
- **Users never enter AWS credentials.** Users log in to the platform (Cognito, or company SSO later). The **control plane holds the AWS access** through an IAM role attached to it, scoped by tags and least privilege. Users only provide an image, configuration, and secrets for their app. For private images, the user either pushes to an ECR repository the platform creates for them, or registers registry credentials that the platform stores in Secrets Manager.
- **Optional Phase 3 extension, "bring your own AWS account":** deploy into a customer's account through a cross-account IAM role with an external ID using STS `AssumeRole`. Never access keys.
- **Phase 1 supports one workload type only:** container images as web services on ECS Fargate. This is a deliberate scoping choice to keep Phase 1 finishable, **not** the intended end state. The `ComputeProvider` abstraction exists so that more workload types can be added later (section 4).
- **Single AWS account** in the sandbox. Multi-account is out of scope except for the optional bring-your-own-account extension.

---

## 3. Constraints and principles

- Developer works about 3 hours a day. Plan in small, shippable increments. Phase 1 realistically takes 12-14 calendar days.
- Keep AWS cost near zero: develop locally, deploy to a sandbox AWS account only to test, `terraform destroy` between sessions, set an AWS Budget alarm on day 1.
- Every phase ends with something demoable. **Phase 2 is the stop point** where the project is CV-ready. Phase 3 items are independent milestones; stop after any of them.
- Do not add tools that are not listed in section 7 without asking. Deliberately **not used**: Ansible and Jenkins (nothing in this design needs them; GitHub Actions covers CI/CD and there are no servers to configure), Kubernetes/Helm/ArgoCD/EKS (a different operating model; mention as "what I would do differently at scale"), App Runner (overlaps with what is being built), EC2 (would mean managing servers).
- Backend is Java/Spring Boot. Frontend is a small React app. Monitoring is Prometheus and Grafana, not CloudWatch dashboards.
- Target effort split: roughly 30% backend, 30% DevOps, 40% AWS.
- A finished, documented Phase 2 beats an unfinished Phase 3. Cut tools and extras before cutting backend depth or documentation.

---

## 4. Where the platform deploys (workload types)

Only compute targets run user code. RDS and ElastiCache are **add-ons** that the platform provisions and attaches to a service, not deploy targets in the same sense.

| Target | What it runs | Phase |
|---|---|---|
| **ECS Fargate** | Web services; later workers and scheduled jobs | 1 (web services), 3 (workers, jobs) |
| **S3 + CloudFront** | Static frontends | 3 |
| **RDS PostgreSQL** | Managed database add-on | 3 |
| **ElastiCache (Redis)** | Managed cache add-on, same pattern as RDS | 3, optional |
| **Lambda** | Functions or container-based functions, as a second compute provider | 3, optional |

### Where each part of an application goes
A real application is made of several components, and each goes where it fits best. One rule: **one container runs one process, and state does not belong in containers.**
- **Backend API:** ECS Fargate service.
- **Database:** a **managed add-on** (RDS or Aurora). Never a database in a container for persistent data, because Fargate storage is ephemeral and data is lost on task restart. (EFS/EBS could make it survive, but then you own backups, upgrades, failover, tuning, which is what RDS does.) The platform provisions the database, injects the connection string as a secret, and deletes it when the service is removed.
- **Users deploying their own `postgres:16` image:** platform rule is either (recommended) **not allowed for persistent data**, pointing to the managed add-on, or **allowed only for throwaway environments** such as PR previews and demos, with a clear "data is not persistent" warning.
- **Static frontend:** S3 + CloudFront. Cheaper, faster, and scales better than serving files from a container. (An nginx container on ECS works but wastes money.)
- **Small app serving its own frontend:** a single container where the backend serves static files is fine (one process, one service).
- **Sidecars:** extra containers inside the same ECS task (log shippers, proxies) are normal. A database is not a sidecar.

---

## 5. Core concepts (domain model)

- **Tenant:** a team that owns services.
- **Service:** an app a tenant wants to run (name, port, health check path, replicas, current desired revision). In Phase 1 a service is always a web service on ECS.
- **Revision:** an **immutable** snapshot of a service's configuration (image, CPU, memory, port, health check path, env vars). Every change creates a new revision. Rollback means pointing the service at an older revision.
- **Deployment:** the act of moving a service to a revision. Statuses: `PENDING -> IN_PROGRESS -> SUCCEEDED | FAILED | ROLLED_BACK`.
- **Service status:** `PENDING`, `DEPLOYING`, `RUNNING`, `DEGRADED`, `DELETING`, `DELETED`.
- **Desired state vs observed state:** the API only changes desired state and bumps `generation`. The reconciler sets `observed_generation` when it has caught up.
- **Conditions:** `Progressing`, `Available`, `Degraded`, exposed through the API.
- **Application (Phase 3):** a group of components (web service, static site, database, worker) with dependencies between them.
- **Component (Phase 3):** one deployable unit inside an application, with a `type` that selects its provider.

---

## 6. Application model and component wiring (Phase 3)

Stop thinking in single services and model an **application made of components with dependencies**. The reconciler handles ordering and wiring. **Design the Phase 1 schema so a service can later become a component without a painful rewrite** (see section 9: `type` column and nullable `application_id`).

### Manifest example (UI first, a manifest file in the user's repo later)
```yaml
application: shop
components:
  - name: db
    type: postgres          # managed add-on -> RDS
  - name: api
    type: web-service       # -> ECS Fargate
    image: ecr/.../shop-api:1.4
    port: 8080
    needs: [db]             # dependency + wiring
  - name: web
    type: static-site       # -> S3 + CloudFront
    needs: [api]
```

### What the platform does, in order
1. **Provision the database first.** RDS takes minutes, so `db` sits in a `CREATING` state while the reconciler keeps checking. Nothing that depends on it moves until it is `AVAILABLE`. Model long-running states explicitly.
2. **Create credentials.** Generate a password and store the connection string in **Secrets Manager**. Secret values never go in Postgres.
3. **Wire the network.** The database gets its own security group allowing port 5432 **only from the API service's security group**. The RDS instance is **not publicly accessible**. Both live in the same VPC, so the API reaches it over private networking.
4. **Wire the secret into the API.** The ECS task definition references the secret (ECS `secrets`), so the container starts with `DATABASE_URL` set. The task execution role is granted read access to that one secret only.
5. **Deploy the API** on ECS behind the ALB and wait until healthy.
6. **Deploy the frontend.** The static site must know where the API is. Preferred approach: **one CloudFront distribution with two origins**: `/` goes to S3 and `/api/*` goes to the ALB. The frontend calls `/api/...` on its own domain, so there is no CORS and no URL baked into the build. Simpler alternative: inject the API URL at build time or via a `config.json`.
7. **Mark the application `Ready`** only when every component reports ready.

### Deletion and failure
- **Deletion runs in reverse:** frontend, then API, then database. Databases take a **final snapshot by default** and deletion requires explicit confirmation. Never delete data silently.
- **Failure is per component.** If the API fails to deploy, the database stays up, the old API revision keeps serving, and the application shows a `Degraded` condition naming the failing component.

### Details that matter
- **Migrations:** run as a **one-off ECS task before the new revision goes live** (pre-deploy hook), or at app startup if the app handles it. Document the choice, because it affects rollback safety: a rollback cannot undo a destructive migration.
- **Service-to-service calls** between internal services: ECS Service Connect or Cloud Map for internal DNS, so services find each other by name without going through the public ALB.
- **Database tenancy tradeoff (decide and document in an ADR):** one RDS instance per service (isolated, about $12+/month each) vs one shared instance with a database per service (cheaper, weaker isolation; acceptable in the sandbox).
- **CloudFront tradeoff (decide and document):** one distribution per static site (clean, but slow to create and subject to quotas) vs one shared distribution with host or path routing (faster).
- **Same reconciler, with a dependency graph on top.** Each component type is handled by a provider (ECS, RDS, S3/CloudFront); the `needs` relationships decide ordering.

---

## 7. Tech stack

### Backend (control plane)
- Java 21, Spring Boot 3 (Web, Data JPA, Validation, Security)
- Spring Security OAuth2 Resource Server (validates Cognito JWTs; Phase 2)
- AWS SDK for Java v2 (ECS, ELBv2, ECR, Secrets Manager, CloudWatch Logs; later RDS, S3, CloudFront)
- PostgreSQL + Flyway migrations
- springdoc-openapi (API docs)
- Resilience4j (retry, backoff, rate limiting around AWS calls)
- Gradle (multi-module)

### Frontend
- React + Vite + TypeScript, TanStack Query (data fetching, status polling), Tailwind CSS (optional)

### AWS services
ECS Fargate, ALB, ECR, RDS PostgreSQL, Cognito, Secrets Manager, CloudWatch Logs, IAM, S3 + CloudFront, Route 53 + ACM, AWS Budgets (details in section 17).

### Infrastructure as code
- Terraform (modules, S3 remote state with locking, dev/prod environments)
- Docker + docker compose (local development)

### CI/CD and security tooling
- GitHub Actions with **OIDC to AWS** (no long-lived keys)
- tflint, Checkov (or tfsec), Gitleaks, Trivy, pre-commit, Dependabot, Infracost

### Testing
- JUnit 5, Mockito, Testcontainers (Postgres)
- In-memory fake `ComputeProvider` for reconciler tests
- k6 or Gatling for load tests (Phase 3)
- Real sandbox AWS account for end-to-end tests (LocalStack's ECS support is too limited to rely on)

### Observability
- Micrometer + Spring Boot Actuator (`/actuator/prometheus`)
- Prometheus, Alertmanager, Grafana (self-hosted)
- YACE (yet-another-cloudwatch-exporter) for ALB and ECS metrics
- Grafana HTTP API, used by the control plane to create dashboards per service
- Optional later: Loki (via FireLens/Fluent Bit) to keep logs in Grafana

---

## 8. Architecture

### Control plane modules (Gradle multi-module)
- `api`: REST controllers, DTOs, validation, OpenAPI, error handling
- `domain`: entities, repositories, services, deployment state machine
- `reconciler`: the controller loop
- `provider`: the `ComputeProvider` interface, `EcsProvider` (real), `FakeComputeProvider` (tests); later `RdsProvider`, `StaticSiteProvider`, `LambdaProvider`

### Data plane (AWS)
- One ECS Fargate cluster for tenant services.
- One ALB. Phase 1 routing uses **host-header rules** (test with `curl -H "Host: myapp.paas.local" http://<alb-dns>`); a real domain comes later.
- Tasks run in **public subnets with public IPs** to avoid NAT gateway cost (about $30/month). The task security group only allows traffic from the ALB security group. Document this tradeoff and its security implications in an ADR.
- Per-service task roles; a shared execution role pulls images and writes logs.

### Phase 1 deployment topology
The control plane runs **on the developer's laptop** (Spring Boot + Postgres via docker compose) against a real sandbox AWS account. Only tenant services run on AWS. No RDS and no Cognito in Phase 1 (fixed dev tenant). The control plane itself is deployed to AWS (ECS + RDS) in Phase 2.

### Deploy mechanism: AWS SDK, not Terraform per service
Tenant deploys are performed by the reconciler through the **AWS SDK**. The platform does **not** generate or run Terraform when a user clicks deploy. Terraform is used only to build the platform's own infrastructure (VPC, cluster, ALB, control-plane database, monitoring, frontend hosting, Cognito).

| | AWS SDK + reconciler (chosen) | Terraform per service |
|---|---|---|
| Speed | Seconds | Slower (init, plan, apply, state locking) |
| State | Postgres is the source of truth | One Terraform state per service to store, lock, recover |
| Control | Full: custom retries, canaries, status conditions | Limited to what Terraform exposes |
| Drift | Built by the reconciler | Built in through `plan` |
| Long provisioning (RDS) | Handled as explicit async states | Terraform waits |
| Showpiece value | Strong backend story | Strong IaC story, weaker backend story |

Possible later hybrid: keep the SDK for compute and use Terraform (or Pulumi's Automation API, which is more embeddable than shelling out to the CLI) only for slow add-ons such as databases. Record this in an ADR.

### Database choice for the control plane
PostgreSQL, because the reconciler benefits from transactions, row locking, and optimistic versioning. DynamoDB with conditional writes is the alternative. Document in ADR-001.

### AWS naming and tagging (important for drift detection and IAM conditions)
- Resource names: `paas-{tenantShort}-{serviceName}`. Watch the 32-character limit on target group names; use a short hash if needed.
- Tags on everything the platform creates: `managed-by=paas`, `tenant=<id>`, `service=<id>`.
- IAM policies for the control plane should use tag conditions where possible.

---

## 9. Database schema

### Phase 1 (Flyway V1)
```sql
tenants(
  id uuid pk, name text unique not null, created_at timestamptz not null
)

services(
  id uuid pk,
  tenant_id uuid not null references tenants(id),
  application_id uuid,                   -- nullable now; used in Phase 3
  type text not null default 'WEB_SERVICE', -- future: STATIC_SITE, WORKER, POSTGRES ...
  name text not null,                    -- unique per tenant
  desired_revision_id uuid,
  desired_replicas int not null default 1,
  generation bigint not null default 1,
  observed_generation bigint not null default 0,
  status text not null,                  -- PENDING|DEPLOYING|RUNNING|DEGRADED|DELETING|DELETED
  locked_until timestamptz,
  version bigint not null default 0,     -- optimistic locking
  created_at timestamptz not null,
  updated_at timestamptz not null,
  deleted_at timestamptz,
  unique (tenant_id, name)
)

revisions(                               -- immutable
  id uuid pk,
  service_id uuid not null references services(id),
  number int not null,                   -- per-service, increments
  image text not null,
  cpu int not null,
  memory int not null,
  port int not null,
  health_check_path text not null default '/',
  env jsonb not null default '{}',
  created_at timestamptz not null,
  unique (service_id, number)
)

deployments(
  id uuid pk,
  service_id uuid not null references services(id),
  revision_id uuid not null references revisions(id),
  status text not null,                  -- PENDING|IN_PROGRESS|SUCCEEDED|FAILED|ROLLED_BACK
  started_at timestamptz,
  finished_at timestamptz,
  error text
)
```

### Later additions
- `audit_log` (Phase 2/3)
- secrets metadata (Phase 2; **secret values never go in Postgres**, only references)
- tenant quotas (Phase 3)
- `applications` and component dependency edges (`needs`) (Phase 3)
- add-on records (database instance reference, secret reference, state) (Phase 3)

---

## 10. API

Phase 1 uses a fixed dev tenant instead of auth. Every write only updates desired state and bumps `generation`, then returns quickly. **The API never calls AWS directly.**

### Phase 1
- `POST /services`: create a service with its first revision
- `GET /services` and `GET /services/{id}`: status, current revision, URL, conditions
- `POST /services/{id}/deploy`: deploy a new revision (new image or env) or an existing one
- `GET /services/{id}/deployments`: deployment history
- `DELETE /services/{id}`: mark for deletion; the reconciler tears everything down

Requirements: OpenAPI docs, input validation, pagination on list endpoints, consistent error responses.

### Phase 2 additions
- rollback endpoint, env var and secret endpoints, logs endpoint (backed by CloudWatch Logs)
- Cognito auth with roles `admin`, `developer`, `viewer`

### Phase 3 additions
- applications and components endpoints, add-on requests, Git connection and webhook endpoint (HMAC-verified), quotas

---

## 11. The reconciler and the ComputeProvider

The reconciler follows the Kubernetes controller pattern. It runs on an interval (every few seconds) plus a periodic full resync.

1. **Claim work:** select services where `observed_generation < generation` (or due for resync) using `SELECT ... FOR UPDATE SKIP LOCKED`, and set `locked_until`, so two controller replicas never act on the same service.
2. **Ensure the task definition** for the desired revision. Use a deterministic family/name so registration is idempotent.
3. **Ensure networking:** target group and ALB listener rule for the service.
4. **Ensure the ECS service** exists and points at the right task definition and replica count. Create if missing, update if different.
5. **Observe:** describe the ECS service. If running count matches desired and the deployment is complete, mark the deployment `SUCCEEDED` and set `observed_generation = generation`.
6. **On failure:** if the ECS deployment circuit breaker trips, mark the deployment `FAILED`, record the error, and keep the previous revision serving.
7. **Release the lock.** On errors apply exponential backoff, including explicit handling of AWS throttling.
8. **Deletion:** services in `DELETING` are torn down in reverse order (ECS service, listener rule, target group), then marked `DELETED`.
9. **Drift correction:** if something was deleted or changed in AWS by hand, the next reconcile restores the desired state.

Rules: every step is **idempotent**; every AWS call goes through the `ComputeProvider`; status conditions are exposed through the API.

### Phase 3: dependency-aware reconciliation
Add a dependency graph on top: components are reconciled in `needs` order, slow components (RDS) report `CREATING` until available, dependents wait, health and conditions are reported per component, and application readiness is the aggregate.

### ComputeProvider interface (sketch)
```java
public interface ComputeProvider {
    TaskDefinitionRef ensureTaskDefinition(ServiceSpec spec, Revision revision);
    RoutingRef ensureRouting(ServiceSpec spec);
    void ensureService(ServiceSpec spec, TaskDefinitionRef td, RoutingRef routing, int replicas);
    ObservedState observe(ServiceSpec spec);
    void deleteService(ServiceSpec spec);
}
```
`EcsProvider` implements it with the AWS SDK. `FakeComputeProvider` is an in-memory implementation used to unit test the reconciler without AWS, including injected failures. In Phase 3, additional providers (RDS add-on, static site, Lambda) sit behind the same abstraction; if the interface needs changes to accommodate them, write an ADR about what was learned.

---

## 12. Security and multi-tenancy

- **Authentication:** Cognito (Phase 2); Spring Security validates JWTs; roles `admin`, `developer`, `viewer`.
- **No user AWS credentials, ever.** The control plane uses its own IAM role.
- **Tenant isolation:** every row carries `tenant_id`; authorization is enforced in **one central place**, with tests that attempt cross-tenant access (API and Grafana).
- **Quotas** per tenant (max services, max CPU/memory) enforced in the API (Phase 3).
- **Secrets:** stored in Secrets Manager under `/paas/{tenant}/{service}/...` and injected through ECS `secrets`. Values never pass through or persist in the database. (SSM Parameter Store is a cheaper acceptable alternative.)
- **IAM:** per-service task roles with permission boundaries; separate execution role; least-privilege control-plane role with tag conditions; reasoning documented in comments or ADRs.
- **Images:** allowlist (tenant's own ECR repo plus trusted registries) and scanning with Trivy or ECR scanning.
- **Network:** tasks accept traffic only from the ALB security group; databases are private and accept connections only from the owning service's security group.
- **Data safety:** final snapshot on database deletion, explicit confirmation, never silent data destruction.
- **Audit log** of every action the platform takes.
- **CI:** GitHub Actions authenticates through OIDC with a trust policy restricted to this repository.
- **Webhooks (Phase 3):** HMAC signature verification; consider fork-PR safety for preview environments (never give untrusted code access to the deploy role).
- **Threat model** document in `/docs`.

---

## 13. Observability (Prometheus and Grafana)

Grafana and Prometheus replace CloudWatch for **dashboards and alerting**. CloudWatch remains a data source behind the scenes (AWS publishes ALB and ECS metrics there regardless; YACE pulls them into Prometheus), and ECS task logs go to CloudWatch Logs by default. Users only ever see Grafana (and logs through the platform API/UI).

### Two sets of dashboards, for two audiences

**1. Platform dashboards (for the platform operator):** "is the platform healthy?"
- Reconciler: loop duration, queue depth, stalled or locked services
- Deployments: success vs failure rate, time to converge
- AWS API errors and throttling
- Control-plane health: JVM, DB connections, request latency
- Alerts (Alertmanager): "reconciler stalled", "deployment failure rate high", "AWS error rate high"
- **Data source:** Micrometer metrics at `/actuator/prometheus`. Built once and versioned in Git. Build these first in Phase 2, since they help debug the reconciler.

**2. Per-service dashboards (for the tenants who deploy apps):** "is my app healthy?"
- Request rate, latency, 5xx rate
- Running vs desired task count, restarts
- CPU and memory
- Deployment markers, so a spike lines up with a release
- **Data source:** ALB and ECS metrics exported by **YACE**, so tenants instrument nothing. If a tenant app exposes `/metrics`, Prometheus can optionally scrape it directly.
- The control plane **creates one dashboard per service** from a template through Grafana's HTTP API when the service is created, and deletes it when the service is removed.

### Tenant isolation in Grafana
- Recommended: **one folder per tenant** with view access only for that tenant's team; tenants get the Viewer role so they cannot edit queries freely.
- Alternatives: separate Grafana organizations per tenant (stronger, more to manage), or embedding/proxying dashboards in the React UI with tenant checks (nicer, more work).
- Dashboards must be filtered by `service` or `tenant` labels, because a Prometheus query can see all metrics.
- Add a test proving a user from tenant A cannot read tenant B's dashboards.

### Logs
ECS ships tenant logs to CloudWatch Logs, and the API fetches them for the UI. Optional Phase 3 upgrade: FireLens with Fluent Bit shipping to Loki so logs also live in Grafana.

### As code
Dashboards, Prometheus rules, and Alertmanager config are versioned in Git and validated in CI with `promtool check config` and `promtool check rules`. Self-hosted Prometheus/Grafana (on ECS or a single EC2 instance) is the recommended option over Amazon Managed Prometheus/Grafana (the latter requires IAM Identity Center setup and per-user charges).

---

## 14. Infrastructure as code and CI/CD

### Terraform modules
`network`, `ecs-cluster`, `alb`, `ecr`, `iam`, `rds` (Phase 2), `cognito` (Phase 2), `control-plane` (Phase 2), `monitoring` (Phase 2), `frontend` (Phase 2). Environments: `dev` and `prod`. Remote state in S3 with locking. Run `terraform destroy` between work sessions to control cost.

Phase 1 specifics: VPC with public subnets only (tasks get public IPs, no NAT), ECS cluster plus shared execution role, ALB with default listener and security groups, ECR repository, IAM role for the laptop-run control plane (least privilege, documented), S3 remote state with locking, and an AWS Budget alarm.

### GitHub Actions pipeline
- Build and unit tests; Testcontainers integration tests
- `terraform fmt`, `validate`, tflint, Checkov
- Gitleaks (secrets), Trivy (images and IaC)
- `terraform plan` posted on pull requests, with an Infracost comment
- OIDC authentication to AWS
- Gated deploys to prod (manual approval)
- pre-commit hooks locally; Dependabot for dependency updates
- `promtool` checks for monitoring config (Phase 2)

---

## 15. Testing strategy and failure scenarios

- **Unit tests:** domain logic, state machine, and the reconciler against `FakeComputeProvider`, including failure injection.
- **Integration tests:** Testcontainers with Postgres (claim and lock behavior, optimistic locking, migrations).
- **End-to-end tests:** against a real sandbox AWS account.
- **Load tests (Phase 3):** k6 or Gatling, with results published.

### Failure scenarios to demonstrate (these go in the README and demo video)
- Deploy a deliberately broken image: deployment is marked `FAILED`, the previous version keeps serving.
- Kill the controller mid-deploy: it resumes and converges.
- Run two controller replicas: the lock prevents double actions.
- Delete the ECS service by hand: the reconciler recreates it (drift correction).
- Tenant isolation: attempts to access another tenant's services or dashboards are denied (Phase 2).
- Phase 3: API deploy fails while the database stays up and the old API keeps serving; controller killed mid-provision resumes without double-provisioning a database; deleting an application takes a final database snapshot.

---

## 16. Repository layout and ADRs

```
/control-plane     Gradle multi-module Spring Boot (api, domain, reconciler, provider)
/ui                React app
/infra             Terraform modules and environments
/monitoring        Prometheus rules, Alertmanager config, Grafana dashboard templates
/samples           Example apps to deploy (include a deliberately broken one)
/docs              ADRs, runbooks, architecture diagram, threat model
/.github/workflows CI/CD pipelines
```

### ADRs to write (in `/docs/adr`)
1. Postgres vs DynamoDB for control-plane state
2. Reconciliation loop vs imperative deploy calls
3. Why a `ComputeProvider` interface
4. ECS Fargate vs EKS
5. Build vs buy (why build this despite Heroku, Render, Copilot)
6. Public subnets without NAT (cost tradeoff) and its security implications
7. Self-hosted Prometheus/Grafana vs managed services
8. AWS SDK in a reconciler vs Terraform per service for tenant deploys
9. Internal single-company platform vs public multi-tenant PaaS, and why users never hold AWS credentials
10. Workload types: where each component of an application runs (ECS, managed database, S3 + CloudFront)
11. (Phase 3) Database tenancy: instance per service vs shared instance
12. (Phase 3) CloudFront: distribution per site vs shared distribution
13. (Phase 3) Migrations: pre-deploy task vs app startup, and rollback implications

---

## 17. AWS services: why each one exists

ECS Fargate only runs containers. A platform needs everything around it.

**Needed to run tenant apps (Phase 1)**
- **ECS Fargate:** runs the containers
- **ALB:** gives each service a URL and routes traffic (one load balancer, one listener rule and target group per service)
- **ECR:** stores images
- **IAM:** task roles, execution roles, permission boundaries, and the permissions the control plane uses
- **CloudWatch Logs:** where ECS sends container logs, read by the API

**Needed to run the platform itself (Phase 2)**
- **RDS PostgreSQL:** control-plane database
- **Cognito:** authentication
- **S3 + CloudFront:** hosts the React UI (and later tenant static sites)
- **Secrets Manager:** tenant secrets (SSM Parameter Store is a cheaper alternative)

**Nice to have / later**
- **Route 53 + ACM:** custom domains and HTTPS (Phase 2 or later; path/host routing works first)
- **AWS Budgets:** cost alarm on day 1
- **ElastiCache, Lambda, EventBridge Scheduler, CodeBuild:** Phase 3 add-ons and providers

---

## 18. Rules for the AI assistant

1. Follow the phases in order. Do not implement later-phase features early.
2. The API layer **never** calls AWS. All AWS access goes through `ComputeProvider` (and later providers).
3. Every reconciler step must be idempotent and safe to retry.
4. Write tests with the code. New reconciler logic needs a test against the fake provider.
5. Never commit secrets, account IDs, or keys. Use environment variables and OIDC. Users never provide AWS credentials.
6. Apply least-privilege IAM; explain any broad permission in a comment or ADR.
7. Tag every AWS resource the platform creates (`managed-by=paas`, `tenant`, `service`).
8. Keep commits small with clear messages (conventional commits). Prefer small PRs.
9. Write or update an ADR when making a significant design decision.
10. Do not add libraries or tools outside section 7 without asking first.
11. When something in this spec is ambiguous or seems wrong, ask and propose options instead of guessing.
12. Keep cost in mind: do not create always-on AWS resources without noting their monthly cost.
13. Never store secret values in Postgres. Never delete data (databases) without a final snapshot and explicit confirmation.
14. Keep the Phase 1 schema compatible with the Phase 3 application and component model (`type` column, nullable `application_id`).

---

## 19. Phases

### Phase 1: Core platform (about 10 days at ~3h/day; realistically 12-14 calendar days)

**Goal:** register a service, deploy it to ECS, see status and URL, survive failures and drift. Control plane runs locally against a sandbox AWS account. No auth, fixed dev tenant.

| Day | Work |
|---|---|
| 1 | Repo and local setup: Gradle multi-module project, docker compose with Postgres, Flyway V1, health endpoint |
| 2 | Domain and API: services and revisions, validation, tests |
| 3 | Terraform bootstrap: remote state, network, ECS cluster, ALB, ECR, budget alarm |
| 4 | `ComputeProvider` interface and fake provider; reconciler skeleton with claim and lock logic |
| 5 | `EcsProvider` part 1: task definitions and ECS service creation |
| 6 | `EcsProvider` part 2: target groups, listener rules, URL reporting |
| 7 | Deployment tracking: state machine, circuit breaker handling, failure path |
| 8 | Deletion and drift: teardown, plus the "delete ECS service by hand" recovery test |
| 9 | CI pipeline with OIDC; sample app and a deliberately broken image for demos |
| 10 | Docs: README with architecture diagram, first ADRs, demo recording |

Note: days 5-7 usually take longer than planned because of AWS edge cases.

**Definition of done (Phase 1):**
- Register a service and deploy it; reach it through the ALB
- Deploy a broken image: deployment is `FAILED`, the old version keeps serving
- Delete the ECS service manually: the reconciler restores it
- Run two controller instances: only one acts on each service
- CI is green (build, tests, fmt/validate, tflint, Checkov, Gitleaks)

### Phase 2: Real platform (about 10-12 more days) - STOP POINT, CV-ready

1. Revisions and rollback: deploy any earlier revision with one call
2. Env vars and secrets: Secrets Manager integration; no secret values in Postgres
3. Cognito auth and multi-tenancy: JWT validation, roles, tenant isolation tests
4. Deploy the control plane itself to AWS (ECS + RDS) with Terraform and a gated CD pipeline
5. Observability: platform dashboards first, then Prometheus, Alertmanager, Grafana, YACE; per-service dashboards created via the Grafana API; tenant folder isolation and its test
6. React UI: service list, deploy and rollback buttons, status timeline, env var editor, logs viewer
7. Logs endpoint backed by CloudWatch Logs
8. README and demo video; update ADRs and add the threat model

**Definition of done (Phase 2):** a user logs in, registers a service, deploys it, changes env vars, rolls back, and watches metrics in Grafana, all through the UI, with tenant isolation proven by tests.

### Phase 3: Platform breadth and stretch goals (optional, 2-4+ weeks)

**Workload types and breadth** (independent milestones; do them in this order and stop after any):
1. **Application and component model with the managed Postgres add-on:** the dependency-aware reconciliation and wiring from section 6. Acceptance: deploy an app that persists data across task restarts; deleting the app takes a final snapshot. (This pair gives the biggest jump from "ECS deployer" to "platform.")
2. **Git-based deploys:** connect a GitHub repo, receive a webhook (HMAC-verified), build an image (CodeBuild or GitHub Actions with a Dockerfile or Cloud Native Buildpacks), push to ECR, deploy through the normal reconciler path. Acceptance: a `git push` results in a new revision and a running deployment with no manual image handling.
3. **Static sites:** upload build output to S3, serve through CloudFront (two-origin pattern for `/api/*`), invalidate the cache on deploy. Acceptance: a static frontend deployed and updated through the platform.
4. **Workers and scheduled jobs:** ECS services without a load balancer, scheduled tasks through EventBridge Scheduler, optional autoscaling policies.
5. **Second compute provider:** `LambdaProvider` (or EC2/EKS) behind the same interface to prove the abstraction; ADR on what had to change.
6. **Bring your own AWS account (optional):** cross-account role plus external ID via STS `AssumeRole`.

**Other stretch goals:**
- **Canary deploys:** weighted ALB traffic via two target groups; the controller shifts 10% -> 50% -> 100%, checking Prometheus error rates before each step
- **PR preview environments:** a GitHub webhook (HMAC-verified) creates a temporary service per pull request and destroys it on close; handle race conditions with a monotonic version and conditional updates; throwaway databases here may be containers with a "data is not persistent" warning
- **Quotas** per tenant and an **audit log** UI
- **Chaos and load tests** with published results
- Real domain with Route 53 and ACM, host-based routing per service; Service Connect for internal service-to-service calls
- Loki for logs; ElastiCache add-on
- Blog post about what was learned

---

## 20. Cost guardrails

- Rough always-on cost if everything ran continuously: ALB about $16-20/month, small RDS about $12/month, Fargate about $15-20/month for a 0.5 vCPU / 1 GB task running 24/7, NAT gateway about $30/month (avoided by using public subnets). Spring Boot and Java are free; the cost is AWS running the containers.
- Phase 1 should cost a few dollars total: laptop control plane, no RDS, no NAT gateway, `terraform destroy` after each session.
- Set an AWS Budget alarm (for example $10) before creating anything else.
- Check current AWS free tier terms for new accounts, since they have changed recently.
- Use a separate sandbox AWS account for all experiments.

---

## 21. Risks and mitigations

| Risk | Mitigation |
|---|---|
| Scope creep | Strict phases; Phase 2 is the stop point; Phase 3 milestones are independent |
| AWS edge cases slow Phase 1 | Fake provider first; budget extra time for days 5-7 |
| Only building the happy path | Failure scenarios (section 15) are part of the definition of done |
| Cost surprises | Budget alarm on day 1; destroy between sessions; no NAT gateway |
| Weak backend story ("scripts calling ECS") | Keep reconciler design, idempotency, locking, dependency ordering, and tests prominent in the README and ADRs |
| Overlap objection (Heroku, Render, Copilot) | Build-vs-buy ADR; emphasize learning goals and engineering depth |
| Tool sprawl | Stick to section 7; cut tools before cutting depth or documentation |
| Never finishing | Hard checkpoint: working, documented Phase 2 before any Phase 3 work |

---

## 22. Where the finished project stands out (and where it does not)

### Where it stands out
1. **The reconciliation loop design.** Generation counters, row-level leases, idempotent steps, backoff. Shows understanding of how Kubernetes, ECS, and Terraform work internally. Makes the project more than "a script that calls ECS."
2. **A reconciler that handles dependencies (Phase 3).** Dependency graph, waiting on slow resources like RDS, wiring security groups and secrets between components, per-component health. Similar in spirit to Crossplane or Humanitec's orchestrator.
3. **A real abstraction, proven.** ECS, RDS, S3/CloudFront, and a Lambda provider behind one interface; the ADR on what changed is interview material.
4. **Failure handling you can prove.** The demos turn claims into evidence, including never silently destroying data.
5. **Security posture.** OIDC with no stored keys, least-privilege IAM with tag conditions, secrets never in the database, private database networking, tenant isolation tests (API and Grafana), audit log.
6. **Testable architecture.** The `ComputeProvider` fake lets the reconciler be tested without AWS.
7. **Operability.** Platform dashboards, per-service dashboards created automatically, alerts on the platform's own health, runbooks, cost analysis.
8. **A complete developer experience (Phase 3).** Push to Git, the platform builds, provisions the database, wires the connection string, deploys, and gives a URL, with metrics in Grafana. Easy to demo in two minutes.
9. **The documentation trail.** ADRs, threat model, cost analysis, runbooks.

### Where it does not stand out
- "Deploys containers to ECS" is not novel; AWS Copilot, Render, and Heroku do it. The edge is the engineering and the evidence.
- Phase 1 alone is modest; breadth arrives in Phase 2 and Phase 3.
- The tool list is expected for cloud roles, not a differentiator.
- No real users, no production traffic, one AWS account. Say so in the README; claiming more than was proven hurts credibility.
- Compared to engineers with years of experience it is a strong student project, not an exceptional one in absolute terms.

### The condition
It only stands out if it is **finished and demonstrated**: short demo video of the failure scenarios, README that explains the reconciler clearly, a few well-written ADRs, clean commit history, green CI badge.

### How it lands with different readers
- **Recruiter (quick screen):** keywords and the demo; the video and README matter most.
- **Senior engineer reading the repo:** will probe the reconciler, IAM, failure tests, and ADRs.
- **Interviewer:** will ask "what happens when X fails halfway?" Having built and tested those cases is the payoff.

### Best subset if time is short
The dependency-aware application model plus the managed Postgres add-on, then Git-based deploys, then the second provider. A finished Phase 2 with excellent failure demos and documentation beats an unfinished Phase 3 with a thin README.

---

## 23. README checklist (for the final repository)

- Problem statement and what the platform does (internal developer platform, tenants are teams, users never hold AWS credentials)
- Architecture diagram and the reconciler explained step by step
- Where each kind of component deploys and how components are wired
- Key decisions and tradeoffs (link to ADRs), including SDK vs Terraform
- Demo GIF or video (deploy, broken deploy with the old version still serving, drift recovery, and in Phase 3 the app-with-database flow)
- How to run locally, how to deploy, how to tear down
- Cost estimate and security notes (threat model)
- Testing approach and the failure scenarios demonstrated
- Observability: platform dashboards and per-service dashboards, with screenshots
- "What I would do differently at scale" (EKS, multi-account, Loki, real users, hard isolation) and honest limitations

---

## 24. Day 1 starter prompt (for the IDE assistant)

> Read `docs/SPEC.md` (this file). Implement **Day 1 of Phase 1** only: the Gradle multi-module layout (`api`, `domain`, `reconciler`, `provider`), a docker compose file with Postgres, the Flyway V1 migration from section 9 (including the `type` and nullable `application_id` columns on `services`), and a health endpoint. Follow the rules in section 18. Do not implement anything from later days. When done, list what you created and what Day 2 should build next.

Suggested approach for each later day: "Implement Day N of Phase 1 from section 19, following section 18. Add tests. Stop when the day's scope is done."

---

## 25. Open decisions (resolve and record as ADRs when reached)

- Gradle vs Maven (Gradle recommended)
- Self-hosted Prometheus/Grafana on ECS vs a single EC2 instance (self-hosted recommended over managed services)
- Postgres vs DynamoDB for control-plane state (Postgres recommended)
- Secrets Manager vs SSM Parameter Store for tenant secrets
- Grafana tenant isolation approach (folder per tenant recommended)
- Migrations strategy (pre-deploy task vs app startup)
- Database tenancy (instance per service vs shared instance)
- CloudFront (distribution per site vs shared)
- Whether to allow user-supplied database images (recommended: no, except throwaway environments)
- Whether to add the optional bring-your-own-account extension
