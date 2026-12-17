# Monitoring as code

Prometheus, Alertmanager, Grafana and YACE configuration for Mini-PaaS. Everything here is versioned and checked in CI (`promtool check config`, `promtool test rules`, `amtool check-config`).

| Path | What |
|---|---|
| `prometheus/prometheus.yml` | Scrape config for local development. On AWS, `infra/modules/monitoring` renders its own copy. |
| `prometheus/rules/platform-alerts.yml` | Alerts for the operator: control plane down, reconciler stalled, deployments stalled, deployment failure rate, AWS errors and throttling, API 5xx. |
| `prometheus/tests/platform-alerts.test.yml` | Unit tests for those alerts (`promtool test rules`). |
| `alertmanager/alertmanager.yml` | Routing. Locally alerts only show in the Alertmanager UI; on AWS they go to an SNS topic. |
| `yace/config.yml` | Exports ALB and ECS metrics from CloudWatch, for resources tagged `managed-by=paas`. The `tenant` and `service` tags become the labels `tag_tenant` and `tag_service`. |
| `grafana/provisioning/` | Prometheus data source, and the file provider for platform dashboards. |
| `grafana/dashboards/platform/control-plane.json` | The operator's dashboard: reconciler, deployments, AWS errors, API, JVM, database pool. |
| `grafana/generate_dashboards.py` | Generates both dashboards, so panels stay consistent: `python monitoring/grafana/generate_dashboards.py .` from the repository root. |
| `../warmup/api/src/main/resources/grafana/service-dashboard.json` | Template of the per-service dashboard, which the control plane creates in the tenant's folder. |

## Two audiences

- **Platform operator:** "is the platform healthy?" Metrics come from the control plane's Micrometer meters at `/actuator/prometheus`:
  - `reconciler_pass_seconds`, `reconciler_reconcile_seconds`;
  - `reconciler_queue_depth`, `reconciler_deployments_stalled`, `reconciler_services_backing_off`;
  - `deployments_finished_total`, `deployments_duration_seconds`;
  - `provider_failures_total{operation, throttled}`, `reconciler_errors_total`;
  - `platform_services{status}`;
  - plus HTTP, JVM and HikariCP metrics.
- **Tenants:** "is my app healthy?" Each service gets a dashboard showing:
  - request rate, 4xx/5xx and response time from the ALB (through YACE);
  - CPU and memory from ECS (through YACE);
  - running against desired tasks, from the control plane's `platform_service_replicas_*` gauges;
  - deployment markers, an annotation drawn whenever `platform_service_revision_live` changes.

  Tenants instrument nothing.

## Run it locally

Start the control plane on the host (`warmup/`, port 8080), then:

```powershell
cd monitoring
docker compose up -d                   # Prometheus :9090, Alertmanager :9093, Grafana :3000
docker compose --profile aws up -d     # also YACE, using your AWS profile (read-only CloudWatch access)
```

Grafana runs at http://localhost:3000 (user `admin`, password from `GRAFANA_ADMIN_PASSWORD`, default `admin` locally). The **Platform** folder holds the control plane dashboard.

To make the control plane create per-service dashboards, start it with:

```text
GRAFANA_URL=http://localhost:3000
GRAFANA_TOKEN=<service account token with the Admin role>
# or, locally: GRAFANA_USERNAME=admin and GRAFANA_PASSWORD=admin
```

Each deployment of a new generation then creates or updates the dashboard `s-<service id>` in the tenant's folder. Users get access with `POST /me/dashboards-access` (the UI's **Metrics** button), which puts their Grafana user into the team `tenant-<name>`. See [ADR 0019](../docs/adr/0019-observability-and-tenant-dashboards.md).

The `yace` target shows as down unless the `aws` profile is running.

## Checks

CI runs these on every push (`.github/workflows/ci.yml`, job "Monitoring config"):

```powershell
docker run --rm -v ${PWD}/prometheus:/etc/prometheus --entrypoint promtool prom/prometheus:v3.17.0 check config /etc/prometheus/prometheus.yml
docker run --rm -v ${PWD}/prometheus:/p -w /p/tests --entrypoint promtool prom/prometheus:v3.17.0 test rules platform-alerts.test.yml
docker run --rm -v ${PWD}/alertmanager:/a --entrypoint amtool prom/alertmanager:v0.35.1 check-config /a/alertmanager.yml
```

`prometheus/tests/platform-alerts.test.yml` feeds synthetic series to the rules and checks which alerts fire, and when. For example, a reconciler that stops passing fires `ReconcilerStalled`, and a few failures among many successes fire nothing.
