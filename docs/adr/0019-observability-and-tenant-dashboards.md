# ADR 0019: Platform metrics from the control plane, AWS metrics through YACE, one Grafana folder per tenant

- Status: Accepted
- Date: 2026-12-17
- Phase: 2, item 5 ("Observability: platform dashboards first, then Prometheus, Alertmanager, Grafana, YACE; per-service dashboards created via the Grafana API; tenant folder isolation and its test")

## Context

Section 13 of the spec asks for two kinds of dashboards:

- the **operator's**: is the platform healthy?
- **each tenant's**: is my app healthy?

Both live in Prometheus and Grafana, with alerting through Alertmanager. Tenants must instrument nothing, and must not see each other's dashboards. Grafana's open-source edition has no team sync: it cannot turn Cognito groups into Grafana teams by itself.

## Decision

**Operator metrics come from the control plane.** Micrometer meters are published at `/actuator/prometheus`:

| Area | Meters |
|---|---|
| Reconciler loops | `reconciler.pass` (timer, by loop) |
| Reconciles | `reconciler.reconcile` (timer, by mode and result) |
| Deployments | `deployments.finished` (by kind and result), `deployments.duration` (from request to outcome) |
| AWS errors | `provider.failures` (by operation, with `throttled` told apart) |
| Other errors | `reconciler.errors` |

Spring Boot adds HTTP, JVM and HikariCP metrics on its own.

Database-backed gauges are refreshed every 15 seconds, not on every scrape:

- queue depth;
- stalled deployments;
- services backing off;
- services by status.

Every instance reports the same database-backed values, so dashboards take `max`.

**Alerts are rules in Git, with unit tests.** `promtool test rules` feeds synthetic series to each alert and checks which ones fire. The alerts:

| Alert | Fires when |
|---|---|
| `ControlPlaneDown` | Prometheus cannot scrape the control plane |
| `ReconcilerStalled` | No reconciler pass on any instance for 5 minutes |
| `DeploymentsStalled` | A rollout has been under way for more than 15 minutes |
| `DeploymentFailureRateHigh` | More than half of 30 minutes' deployments failed, with at least 3 |
| `AwsErrorRateHigh` | AWS calls keep failing |
| `AwsThrottling` | AWS is throttling the control plane |
| `ControlPlaneErrorRateHigh` | More than 5% of API requests answer 5xx |

**Tenant metrics come from AWS through YACE**, so tenants instrument nothing:

- request rate, 4xx/5xx and response time from the ALB, per target group;
- CPU and memory from ECS.

YACE exports only resources tagged `managed-by=paas`. Their `tenant` and `service` tags become labels.

The control plane adds two gauges per service:

- `platform_service_replicas_running` and `_desired`, so the graphs show running against desired tasks without paying for Container Insights;
- `platform_service_revision_live`, whose changes draw deployment markers on the graphs.

**One dashboard per service, created by the control plane.** When a deployment of a new generation succeeds, the reconciler upserts the service's dashboard from a versioned template. The dashboard has the fixed uid `s-<service id>`, and every query is filtered by that service's id. Teardown deletes the dashboard.

Grafana calls are best-effort. A Grafana outage increments `dashboards_failures_total` and logs a warning, but never fails or delays a deployment. The next deployment recreates a missing dashboard.

**Isolation: a folder per tenant, viewable only by the tenant's team.**

- The folder has uid `t-<tenant id>`. Its permissions are replaced by a single grant: View for the team `tenant-<name>`, the same name as the Cognito group.
- The organization's Viewer and Editor roles see nothing inside it. Grafana users sign up as Viewers, so a new user sees no tenant dashboard at all.
- Dashboards are provisioned read-only, so tenants cannot edit their queries to read other services' metrics.

Since Grafana OSS cannot sync teams from Cognito, the control plane does it on request: `POST /me/dashboards-access` puts the caller's Grafana user (Grafana's login is the Cognito username) into their tenant's team and removes them from any other tenant's team. The tenant comes from the access token, so a user cannot ask for someone else's team. Cognito remains the only place where membership is managed.

`GrafanaTenantIsolationTests` runs the real Grafana in a container and checks that:

- users from tenant A cannot read tenant B's dashboards or folder, or find them by search;
- a user in no team sees nothing;
- moving a user between teams takes away the old folder.

## Alternatives considered

- **One Grafana organization per tenant.** Stronger isolation, since data sources and users are separated too. But every tenant needs its own data source and an org-mapping configuration, and Grafana must be reconfigured for every new tenant. Folders give the same visible result for "teams of one company".
- **Grafana Enterprise team sync.** It would replace `/me/dashboards-access`, but it is a paid edition.
- **Proxying dashboards through the React UI with tenant checks.** A nicer experience, but an image renderer or iframe auth to build and secure. It is a Phase 3 option.
- **Amazon Managed Prometheus and Managed Grafana.** Managed Grafana needs IAM Identity Center and charges per user. The spec recommends self-hosting.
- **Querying the database on every scrape.** Simpler, but a misconfigured or busy Prometheus would put load on the database the reconciler needs.

## Consequences

- Prometheus queries can see every tenant's metrics. Isolation relies on the dashboards being read-only, filtered and in restricted folders, not on the data source. Users with Explore access could query anything, which is why tenants are Viewers: Viewers cannot use Explore by default.
- A user must sign in to Grafana once before `/me/dashboards-access` can find them. The endpoint says so (`409 GRAFANA_USER_NOT_FOUND`).
- Removing a user from a Cognito group does not remove them from the Grafana team until they call the endpoint again, or are deleted from Grafana. Phase 3: a periodic sync from Cognito group membership.
- ALB and ECS metrics reach Prometheus with CloudWatch's delay, typically 1–3 minutes. YACE's `GetMetricData` calls cost about $0.01 per 1,000 metrics requested; with a 60-second scrape and a handful of services, this is cents a month.
