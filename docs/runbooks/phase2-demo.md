# Runbook: the Phase 2 demo

The Phase 2 definition of done, as a script to record or to re-check after a change: *a user logs
in, registers a service, deploys it, changes env vars, rolls back, and watches metrics in Grafana,
all through the UI, with tenant isolation proven by tests.*

Two ways to run it:

- **Locally** (about 10 minutes, free): fake provider, local Grafana. Shows the whole UI flow and
  per-service dashboards; tenant services are simulated.
- **On AWS** (about 1 hour, about $1): the control plane on ECS behind CloudFront, real Cognito,
  real tenant services. Destroy everything afterwards.

## A. Locally

Three terminals, from the repository root.

```powershell
# 1. PostgreSQL and the monitoring stack
docker compose -f warmup\docker-compose.yml up -d
docker compose -f monitoring\docker-compose.yml up -d          # Prometheus :9090, Grafana :3000

# 2. The control plane (dev mode: you are the admin of tenant "dev"), creating dashboards in Grafana
$env:GRAFANA_URL = "http://localhost:3000"; $env:GRAFANA_USERNAME = "admin"; $env:GRAFANA_PASSWORD = "admin"
# Rollouts take two reconciler passes (about 20 s), and images tagged :broken crash like a bad release
$env:PROVIDER_FAKE_ROLLOUT_OBSERVATIONS = "2"; $env:PROVIDER_FAKE_FAILING_IMAGE_TAG = "broken"
cd warmup; .\gradlew.bat :api:bootRun

# 3. The UI
cd ui; npm ci; $env:VITE_GRAFANA_URL = "http://localhost:3000"; npm run dev    # http://localhost:5173
```

In the UI:

1. **Register**: *New service*, name `shop-api`, image `nginx:1.28`, 2 replicas. The status goes
   `PENDING`, then `DEPLOYING`, then `RUNNING`. The **Deployments** tab shows the timeline.
2. **Deploy**: on *Overview*, deploy `nginx:1.29`. A second revision appears and becomes live.
   **Broken deploy**: deploy `nginx:broken`. The rollout fails after about 20 seconds, the service
   shows `Degraded=True`, and revision 2 stays live. *Quick actions → Roll back* returns to it.
3. **Refused image**: deploy `someone/miner:latest`. The UI shows `IMAGE_NOT_ALLOWED`, and no
   revision is created.
4. **Environment variables**: on *Environment*, add `FEATURE_FLAG=on` and save. This creates a
   `CONFIG` deployment of revision 3. Names starting with `AWS_` are refused.
5. **Secret**: on *Secrets*, set `API_KEY`. The value is never shown again: only its name and
   when it changed.
6. **Roll back**: on *Revisions*, roll back to revision 1. The timeline shows a `ROLLBACK`
   deployment; *Environment* shows revision 1's (empty) variables.
7. **Audit**: the *Activity* tab lists every step with who did it and what the reconciler
   concluded.
8. **Metrics**: *Metrics* opens the service's Grafana dashboard. Sign in to Grafana (admin/admin
   locally) the first time. Running against desired tasks and the live revision are filled in, and
   deployments show as markers. The **Platform** folder holds the control plane's own dashboard:
   reconciler, deployments, AWS errors, API latency, JVM.
9. **Alert**: stop the control plane. After 2 minutes Prometheus (http://localhost:9090/alerts)
   fires `ControlPlaneDown`, and Alertmanager (http://localhost:9093) holds it.

Tenant isolation is proven by tests rather than clicked through:

```powershell
cd warmup
.\gradlew.bat :api:test --tests '*AuthAndTenancyTests' --tests '*GrafanaTenantIsolationTests' --tests '*AuditAndImagePolicyTests'
```

## B. On AWS

```powershell
$env:AWS_PROFILE = "mini-paas-sandbox"; $env:AWS_DEFAULT_REGION = "eu-north-1"
cd infra\environments\dev
terraform apply                                         # foundation, about 3 minutes
```

Push the image and turn the control plane on (RDS takes about 10 minutes, CloudFront about 5):

```powershell
$repo = terraform output -raw control_plane_ecr_repository_url
$tag  = git rev-parse --short HEAD
aws ecr get-login-password | docker login --username AWS --password-stdin $repo.Split('/')[0]
docker build -t "${repo}:${tag}" ..\..\..\warmup; docker push "${repo}:${tag}"
terraform apply -var "control_plane_image_tag=$tag" -var 'tenants=["dev","other"]'

# A later image: Terraform registers the new task definition but leaves the running service to CD
# (ignore_changes); roll it out as cd.yml does:
#   aws ecs update-service --cluster mini-paas-dev --service mini-paas-dev-control-plane --task-definition mini-paas-dev-control-plane

cd ..\..\..\ui; npm run build
aws s3 sync dist "s3://$(terraform -chdir=..\infra\environments\dev output -raw ui_bucket_name)" --exclude config.json
terraform -chdir=..\infra\environments\dev output ui_url
```

**Without CloudFront.** A new AWS account cannot create CloudFront distributions until AWS Support
verifies it (see [infra/README.md](../../infra/README.md#control-plane-on-aws-phase-2)). Until then,
add `-var cloudfront_enabled=false` to every `apply` and `destroy` (and
`-var database_backup_retention_days=1` on the free plan), skip the S3 sync, and run the UI locally
against the ALB. The Vite proxy adds the origin header the ALB requires:

```powershell
$tf = "..\infra\environments\dev"
cd ..\..\..\ui
@"
VITE_COGNITO_DOMAIN=$(terraform -chdir=$tf output -raw cognito_hosted_ui_url)
VITE_COGNITO_CLIENT_ID=$(terraform -chdir=$tf output -raw cognito_ui_client_id)
"@ | Set-Content -Encoding utf8 .env.local
$env:API_URL    = "http://$(terraform -chdir=$tf output -raw alb_dns_name)"
$env:API_HEADER = terraform -chdir=$tf output -raw api_origin_header
npm run dev                                             # http://localhost:5173/
```

Create two users in different tenants, as in [infra/README.md](../../infra/README.md#users-and-teams-cognito):
`alice` (groups `developer`, `tenant-dev`) and `bob` (groups `admin`, `tenant-other`). Add
`--message-action SUPPRESS` to `admin-create-user` so no invitation email is sent.

Then:

1. Open the UI URL (or http://localhost:5173/ without CloudFront) and sign in as alice through the
   Cognito hosted UI.
2. Repeat steps 1 to 7 of part A. The service now runs on Fargate. Its URL is on the *Overview*
   tab; without a domain, reach it with `curl -H "Host: <host>" http://<alb>/`.
3. Sign in as bob in a private window. Bob sees no services. A request for alice's service id
   (`/api/services/<id>`) answers 404.
4. Check that the API cannot be reached on the ALB around CloudFront:
   `curl http://<alb>/services` gets the listener's default 404, because the request lacks the
   origin header.
5. **Logs**: the *Logs* tab shows nginx's access log lines from CloudWatch Logs. The filter is a
   CloudWatch Logs filter pattern: quote anything with spaces or symbols, as in `"GET /health"`.
6. **Stop the control plane mid-deploy**: deploy a new image, and as soon as the deployment is
   `IN_PROGRESS` stop the control plane's task:
   `aws ecs stop-task --cluster mini-paas-dev --task <task> --reason demo`. The API is unavailable
   until ECS has started a replacement (about 1.5 minutes); then the new instance picks the
   rollout up and finishes it, without registering the revision's task definition twice.

Tear down, keeping the database snapshot (see [infra/README.md](../../infra/README.md#teardown)):

```powershell
# delete the services in the UI first, as an admin of the team (a developer gets 403), and wait for DELETED
terraform apply   -var "control_plane_image_tag=$tag" -var "database_deletion_protection=false"
# empty both ECR repositories, then:
terraform destroy -var "control_plane_image_tag=$tag" -var "database_deletion_protection=false"
```
