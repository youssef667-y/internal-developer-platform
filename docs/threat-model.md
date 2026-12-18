# Threat model

Scope: the Mini-PaaS control plane (API and reconciler), its UI, the shared AWS infrastructure in
`infra/`, the CI/CD pipelines, and the monitoring stack, as of the end of Phase 2. Method: the
assets and trust boundaries first, then STRIDE threats per boundary, each with what stops it today,
how that is tested, and what is left. Spec section 12 lists the security requirements this answers.

This is a single-account sandbox with no real users or production traffic. The residual risks
below are stated as they are, not as they would be in production.

## Assets

| Asset | Where | Why it matters |
| --- | --- | --- |
| Tenant secret values | Secrets Manager (`paas/<tenant>/<service>/<NAME>`) | Credentials of tenant applications |
| Desired state | PostgreSQL (RDS on AWS) | Decides what runs; changing it is deploying |
| Audit log | PostgreSQL `audit_events` | Evidence of who did what |
| Control-plane IAM role | ECS task role | Can create, change and delete tenant compute, routing and secrets |
| Deploy role | GitHub OIDC | Can replace the control plane's image and the UI |
| User sessions | Cognito access tokens (60 min) and refresh tokens (12 h) in the browser | Act as the user |
| Tenant workloads and their data | ECS Fargate tasks behind the shared ALB | The tenants' actual product |
| Metrics and dashboards | Prometheus, Grafana | Reveal service names, traffic and failures per tenant |

## Trust boundaries

```
 Browser ──HTTPS──> CloudFront ──HTTP + origin secret──> ALB ──> control plane task ──> RDS (TLS)
                         │                                │              │
                         └── S3 (UI, private, OAC)        │              ├──> AWS APIs (control-plane role)
                                                          │              └──> Grafana HTTP API
 Internet ──HTTP──────────────────────────────────────────┴──> tenant tasks (host-based rules)

 GitHub Actions ──OIDC──> CI role (read-only)  |  deploy role (environment "production" only)
 Cognito: users, groups admin/developer/viewer and tenant-<name>
```

1. Internet to CloudFront and to the ALB.
2. Browser (untrusted client) to the API.
3. Tenant to tenant, inside the platform.
4. Control plane to AWS.
5. Tenant workload to AWS and to the platform.
6. Source code and pipelines to AWS.
7. Operators and monitoring.

## Threats and mitigations

### 1. Spoofing

| Threat | Mitigation | Evidence |
| --- | --- | --- |
| Calling the API without a valid identity | Every endpoint except health, API docs and `/actuator/prometheus` requires a Cognito access token; signature (JWKS), issuer, `token_use=access`, `client_id` and expiry are checked. Unknown endpoints are denied by default. | `AuthAndTenancyTests.requestsWithoutAValidAccessTokenAreRejected` (wrong key, expired, ID token, other client, other issuer) |
| Abusing dev mode (no authentication) in a deployment | Dev mode is the default only for local runs and refuses any request that is not from loopback or carries `X-Forwarded-*` headers; on AWS `AUTH_MODE=cognito` is set by Terraform. | `ControlPlaneApplicationTests.devModeActsAsTheDevelopmentTenantAdminForLocalRequestsOnly` |
| Self-registration to obtain an account | The user pool is invite-only (`allow_admin_create_user_only`). | `infra/modules/cognito` |
| Reaching the API directly on the ALB, around CloudFront | The control plane's listener rule matches only requests carrying CloudFront's secret origin header (48 random characters, generated once). | `infra/modules/control-plane`, ADR 0020 |
| Impersonating GitHub Actions to AWS | OIDC with `aud=sts.amazonaws.com` and a `sub` bound to this repository: `main` and pull requests for the read-only CI role, the `production` environment only for the deploy role. Forked pull requests get no OIDC token. | `infra/modules/github-oidc` |

### 2. Tampering

| Threat | Mitigation | Evidence |
| --- | --- | --- |
| A tenant changing another tenant's services | All reads and writes go through `ServiceLookup`, scoped to the caller's tenant; another tenant's service is "not found". | `AuthAndTenancyTests.tenantsCannotSeeOrChangeEachOthersServices` (13 endpoints) |
| A viewer deploying, or a developer deleting | Role checks in one place (`SecurityConfiguration`): viewer reads, developer deploys and configures, admin deletes. | `AuthAndTenancyTests.rolesLimitWhatAMemberMayDo` |
| Running an arbitrary or malicious image | Images must come from the platform's ECR repository or a trusted registry (Docker official images, the AWS public gallery by default); the reference is parsed with Docker's grammar first. Checked when an image enters the platform. | `ImagePolicyTest`, `AuditAndImagePolicyTests.onlyAllowedImagesEnterThePlatform` |
| A stale or partitioned reconciler overwriting newer work | Leases with fencing tokens; results of a reconciler that lost its lease are discarded. | `ReconcilerEngineTests` (lease and fencing tests), ADR 0014 |
| The control plane damaging resources it does not own | The provider refuses to touch AWS resources without `managed-by=paas` and the matching `tenant`/`service` tags. IAM enforces the same: writes are limited to `paas-*` ECS services in the cluster, `paas-*` target groups, and listener rules tagged `managed-by=paas`. The control plane cannot change its own service or its CloudFront-only rule. | `infra/modules/iam`, `EcsComputeProviderTest` |
| Changing the audit log after the fact | `audit_events` rejects `UPDATE`, `DELETE` and `TRUNCATE` with a trigger. | `AuditAndImagePolicyTests.theAuditLogCannotBeChangedOrErased` |
| Tampering with the UI or the image on the way to AWS | The UI bucket is private and readable only by the distribution (OAC); images are immutable, tagged by commit, and scanned with Trivy before a reviewer approves the deployment. | `infra/modules/frontend`, `.github/workflows/cd.yml` |

### 3. Repudiation

| Threat | Mitigation | Evidence |
| --- | --- | --- |
| "I did not deploy that" | Every change (create, deploy, rollback, environment, secret, delete) writes an audit entry with the user name, in the same transaction as the change. The reconciler records deployment outcomes, drift corrections and deletions as `reconciler`. Readable per service in the UI (Activity) and through `GET /audit`. | `AuditAndImagePolicyTests.everyChangeIsAuditedWithWhoMadeItButNeverWithValues`, `ReconcilerEngineTests.theAuditLogRecordsWhatUsersAskedForAndWhatTheReconcilerConcluded` |
| Pipeline actions without a trace | Deployments need an approval recorded by GitHub; AWS calls are in CloudTrail under the role session. | GitHub environment `production` |

### 4. Information disclosure

| Threat | Mitigation | Evidence |
| --- | --- | --- |
| Secret values leaking through the platform | Values go straight to Secrets Manager and are never stored in PostgreSQL, logged, returned or written to the audit log; revisions keep only the ARN and version. | `EnvAndSecretsTests`, ADR 0017 |
| A tenant reading another tenant's secrets | Tenant tasks have no IAM task role, so their code has no AWS credentials at all. ECS injects only the secrets named in the task definition, which only the control plane writes. | `infra/modules/iam` (execution role), ADR 0017 |
| A tenant reading another tenant's logs or dashboards | The logs endpoint goes through `ServiceLookup` and reads only the service's own stream prefix. Grafana: one folder per tenant, viewable only by team `tenant-<name>`; `POST /me/dashboards-access` puts a user in their own team only, removing them from others. | `ServiceLogsTests`, `GrafanaTenantIsolationTests` (real Grafana in Testcontainers) |
| Revealing other tenants' existence | Cross-tenant requests answer 404, never 403; names are unique per tenant only. | `AuthAndTenancyTests` |
| AWS identifiers in API answers | The API returns no ARNs or account IDs. | `AuditAndImagePolicyTests` checks `arn:aws` is absent |
| Metrics and health details exposing internals | On AWS, actuator runs on port 9090, which no listener forwards; health details are off. Only `health`, `info` and `prometheus` are exposed at all. | `MetricsEndpointTests` |
| Database exposure | RDS is private, encrypted at rest, TLS-only, and reachable only from the control plane's security group; the password is RDS-managed and never in Terraform state. | `infra/modules/rds` |
| Committed credentials | Gitleaks in CI and pre-commit; `terraform.tfvars` and `backend.hcl` are git-ignored; AWS access is OIDC only. | CI job "Secret scan" |

### 5. Denial of service

| Threat | Mitigation | Evidence |
| --- | --- | --- |
| A broken deployment taking a service down | ECS circuit breaker with rollback; the previous revision keeps serving and the deployment is marked `FAILED`. | `ReconcilerEngineTests.brokenImageFailsTheDeploymentAndThePreviousRevisionKeepsServing` |
| One failing service stalling the reconciler | Per-service backoff; a failing service does not block a pass. | `ReconcilerEngineTests.persistentFailureDoesNotStallAPass` |
| AWS throttling | Throttling is counted apart and alerted on; backoff spreads retries. | `platform-alerts.yml` (AwsThrottling), promtool tests |
| A tenant exhausting the account (cost or limits) | Replicas are capped at 100 per service and task sizes are validated; an AWS Budget alert exists. Per-tenant quotas are Phase 3. | Residual risk |
| A bad control-plane release | CD waits for the service to be stable and fails if ECS rolled back; Alertmanager pages on the control plane being down or the reconciler stalling. | `.github/workflows/cd.yml`, `platform-alerts.yml` |

### 6. Elevation of privilege

| Threat | Mitigation | Evidence |
| --- | --- | --- |
| Tenant code escaping into AWS | No task role for tenant tasks; the execution role is used by ECS only, to pull images and read the task's own secrets. | `infra/modules/iam` |
| A pull request deploying itself | The deploy role trusts only the `production` environment, which needs an approval; the CI role is read-only. Pull requests run CI without any write access. | `infra/modules/github-oidc`, ADR 0020 |
| The control plane granting itself more | The control-plane role may pass only the tenant execution role, and only to ECS tasks; it has no IAM write permissions. | `infra/modules/iam` (`PassOnlyEcsTaskRoles`) |
| A developer becoming admin | Roles come only from Cognito groups, which only operators manage; the highest role wins, and a user in two tenants may do nothing. | `AuthAndTenancyTests.usersWithoutExactlyOneTenantAndARoleMayDoNothing` |

## Residual risks and next steps

1. **No TLS between CloudFront and the ALB, nor on the ALB for tenant services.** The sandbox has no
   domain, so the ALB has no certificate. Access tokens therefore cross the internet unencrypted on
   the CloudFront-to-ALB leg. Fix: a domain with an ACM certificate on the ALB, an HTTPS listener,
   and `origin_protocol_policy = "https-only"`. This comes first before any real use.
   With `cloudfront_enabled = false` (for accounts that cannot create CloudFront distributions yet)
   it is worse: the whole path from the user's machine to the ALB is plain HTTP, origin header
   included, so anyone on the path can read tokens and the header. That mode is for short demos with
   test users only.
2. **Shared execution role.** It can read every `paas/*` secret tagged `managed-by=paas`. Tenants
   cannot use it directly, but a bug in the control plane that wrote another tenant's secret ARN into
   a task definition would expose that secret. Fix: one execution role per tenant, with secrets
   scoped by the `tenant` tag.
3. **The audit trigger is enforced against the application, not against the database owner.** The
   control plane connects as the master user, which could drop the trigger. Fix: a separate
   database role for the application without DDL rights, and audit entries shipped to CloudWatch
   Logs or S3 with Object Lock.
4. **Shared network.** Tenant tasks share subnets and a security group that admits only the ALB, so
   they cannot reach each other directly, but they all have public IPs (no NAT, ADR 0006) and
   unrestricted egress.
5. **No per-tenant quotas or rate limits** (spec Phase 3). A tenant can start up to 100 replicas
   per service.
6. **Image allowlist without vulnerability scanning of tenant images.** ECR scans on push in the
   platform repository; images from trusted public registries are not scanned by the platform.
7. **Grafana team membership is synchronised on demand** (`POST /me/dashboards-access`) because
   Grafana OSS has no team sync. A user removed from a tenant group keeps Grafana access until
   their next sync or removal. Fix: periodic reconciliation of teams, or Grafana Enterprise team
   sync.
8. **Single AWS account, no WAF, no GuardDuty**, Single-AZ RDS. Acceptable for a sandbox; a real
   deployment would use separate accounts for the platform and tenants, as listed in the README's
   "at scale" section.
