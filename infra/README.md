# Mini-PaaS shared AWS infrastructure

This Terraform configuration creates the shared platform foundation (Phase 1) and, optionally, runs the control plane itself on AWS ([Phase 2](#control-plane-on-aws-phase-2)):

- VPC with two public subnets
- Internet Gateway and public routing
- ALB and HTTP listener with a default `404`
- ECS Fargate cluster and a shared CloudWatch Logs group for tenant containers (7-day retention)
- ECR repository for tenant images
- ECS execution and control-plane IAM roles
- Cognito user pool, groups and the UI's app client
- AWS Budget notification

It deliberately does not create tenant ECS services, task definitions, target groups, or listener rules. Those resources belong to the reconciler and will be created through the AWS SDK.

## Authentication

Terraform uses the AWS CLI credential chain. No access keys are stored in this repository. Configure a named local profile and select it before running Terraform:

```powershell
aws configure --profile mini-paas-sandbox
$env:AWS_PROFILE = "mini-paas-sandbox"
aws sts get-caller-identity
```

## Deploy the dev foundation

From the repository root:

```powershell
cd infra\environments\dev
Copy-Item terraform.tfvars.example terraform.tfvars
notepad terraform.tfvars
terraform init
terraform fmt -recursive ..\..
terraform validate
terraform plan
terraform apply
```

Review the plan before applying. The budget email is supplied only through the untracked `terraform.tfvars`.

The checked-in example is configured for `eu-north-1` using availability zones
`eu-north-1a` and `eu-north-1b`.

When the sandbox is no longer needed, first delete every platform service through the API and let the reconciler remove its ECS service. Terraform cannot delete a cluster that still has services, and it does not know about the ones the reconciler created. Then:

```powershell
terraform destroy
```

Deleting a service through the API removes its ECS service, listener rule and target group and deregisters its task definitions; the service is `DELETED` only once all of that is gone.

## Users and teams (Cognito)

The `cognito` module creates the user pool the platform signs in with, an app client for the UI (authorization code with PKCE), the role groups `admin`, `developer` and `viewer`, and a `tenant-<name>` group per entry in `tenants` (default `["dev"]`). Self sign-up is off: an operator invites each user and puts them in **one role group and one tenant group**:

```powershell
$pool = terraform output -raw cognito_user_pool_id
aws cognito-idp admin-create-user --user-pool-id $pool --username alice `
  --user-attributes Name=email,Value=alice@example.com Name=email_verified,Value=true
aws cognito-idp admin-add-user-to-group --user-pool-id $pool --username alice --group-name developer
aws cognito-idp admin-add-user-to-group --user-pool-id $pool --username alice --group-name tenant-dev
# For a demo, skip the emailed temporary password (and add --message-action SUPPRESS above):
aws cognito-idp admin-set-user-password --user-pool-id $pool --username alice `
  --password "<a password of 12+ characters>" --permanent
```

Users sign in with their user name or their email address. The user name is what the audit log and Grafana show.

The user pool costs nothing at this scale (the free tier covers tens of thousands of monthly active users). `allow_cli_password_auth` (on in dev) lets scripts fetch a token with `aws cognito-idp initiate-auth --auth-flow USER_PASSWORD_AUTH`; turn it off where only the UI signs in.

## Remote state (S3 with native locking)

The dev state starts local. To move it to S3, once per account:

```powershell
cd infra\bootstrap
terraform init
terraform apply          # creates mini-paas-tfstate-<account-id>-<region>
terraform output state_bucket_name

cd ..\environments\dev
Copy-Item backend.tf.example backend.tf
Copy-Item backend.hcl.example backend.hcl   # fill in the bucket name; backend.hcl is git-ignored
terraform init -backend-config=backend.hcl -migrate-state
```

The bucket is versioned, encrypted, private, reachable over TLS only, and protected by `prevent_destroy`. Locking uses S3 lock files (`use_lockfile`, Terraform 1.10+), so no DynamoDB table is needed. The bootstrap's own local state only describes the bucket; if it is lost, `terraform import aws_s3_bucket.state <bucket>` recovers it.

## CI role for GitHub Actions (OIDC)

Set `github_repository = "owner/name"` (and `state_bucket_name` once state is remote) in `terraform.tfvars` and apply. This creates the GitHub OIDC provider and a role that:

- can only be assumed by GitHub Actions runs of that repository's `main` branch and pull requests;
- has `ReadOnlyAccess` plus read and lock access to the state bucket, enough for `terraform plan` and nothing more.

Then, in the GitHub repository settings, add the variables `AWS_CI_ROLE_ARN` (output `github_ci_role_arn`) and `TF_STATE_BUCKET`, and the secret `BUDGET_NOTIFICATION_EMAIL`. The `Terraform plan (OIDC)` job of `.github/workflows/ci.yml` starts running and writes the plan into the job summary. No AWS keys are stored in GitHub.

## Checks

CI runs these on every push and pull request; locally:

```powershell
terraform fmt -check -recursive infra
docker run --rm -v "${PWD}:/data" -w /data/infra ghcr.io/terraform-linters/tflint:latest --recursive
docker run --rm -v "${PWD}:/data" bridgecrew/checkov:latest -d /data/infra --framework terraform --compact --quiet
docker run --rm -v "${PWD}:/repo" ghcr.io/gitleaks/gitleaks:v8.30.1 git /repo --redact
```

Checkov findings that are deliberate Phase 1 trade-offs (HTTP only, public subnets, no WAF or flow logs, AWS-managed encryption keys, short log retention) are skipped next to the resource with a `#checkov:skip=<id>:<reason>` comment, so every exception is visible in review.

## Running the control plane with the control-plane role (optional)

By default a laptop-run control plane uses your own sandbox credentials. To run it with exactly the control-plane role's permissions, which proves the IAM policy is sufficient, trust your sandbox user in `terraform.tfvars`:

```hcl
control_plane_trusted_principal_arns = ["arn:aws:iam::<account-id>:user/<your-user>"]
```

After `terraform apply`, add a profile that assumes the role (`terraform output control_plane_role_arn`) to `~/.aws/config`:

```ini
[profile mini-paas-control-plane]
role_arn       = <control_plane_role_arn>
source_profile = mini-paas-sandbox
region         = eu-north-1
```

and start the control plane with `$env:AWS_PROFILE = "mini-paas-control-plane"`.

## Control plane on AWS (Phase 2)

Off by default: until `control_plane_image_tag` is set, the control plane runs on a laptop and only its (empty) ECR repository exists. Setting it adds:

| Module | What |
| --- | --- |
| `rds` | PostgreSQL 16 (`db.t4g.micro`, 20 GB gp3, encrypted, TLS only, private). RDS creates and rotates the master password in Secrets Manager; it never appears in Terraform or the task definition. Deletion protection on, final snapshot always taken. |
| `control-plane` | ECS Fargate service (0.5 vCPU, 1 GB) running the control-plane image with the `control-plane` IAM role from the `iam` module, a read-only root filesystem and a non-root user. API on 8080 behind the ALB; actuator (health, Prometheus) on 9090, which no listener forwards. ECS circuit breaker with automatic rollback. |
| `frontend` | The CloudFront distribution in front of the platform, for HTTPS: `/api/*` goes to the control plane with the `/api` prefix stripped, everything else to the UI service. Both origins are the ALB, each with its own secret origin header value; the two listener rules match only those, so neither service is reachable on the ALB directly. |
| `ui` | The platform's UI ([ADR 0023](../docs/adr/0023-platform-ui-on-ecs.md)): ECS Fargate service (0.25 vCPU, 0.5 GB) running unprivileged nginx with a read-only root filesystem. `config.json` (Cognito, Grafana URL) is rendered from the task's environment at startup. |
| `sites` | What tenants' static sites share ([ADR 0024](../docs/adr/0024-static-sites.md)): a private bucket for their builds, read through an origin access control, and two CloudFront Functions (SPA routing, `/api` prefix). The distributions themselves are created by the control plane. |
| `image-builder` | Optional (`image_builder_enabled`): a CodeBuild project that builds and pushes images inside AWS. See [Building images in AWS](#building-images-in-aws). |
| `github-oidc` | A second role, `<name>-github-deploy`, that only jobs in the GitHub environment `production` can assume, allowed to push the two images, register task definitions and update those two services. |

CloudFront's URL is added to the Cognito app client's callback and sign-out URLs automatically.

Two account restrictions can get in the way, and each has a setting:

- **New AWS accounts cannot create CloudFront distributions** until AWS Support verifies them ("Your account must be verified before you can add new CloudFront resources"); the sandbox account was verified in December 2026, after a support case. Until then, set `cloudfront_enabled = false`. The control plane still runs, but its API answers only requests that carry the origin header (`terraform output -raw api_origin_header`), and the UI runs elsewhere, for example with `npm run dev` ([runbook](../docs/runbooks/phase2-demo.md#b-on-aws)). Without CloudFront and without a domain, tokens and the header travel over plain HTTP all the way to the ALB: use this mode only for short demos with test users.
- **Accounts on the AWS free plan** allow at most one day of automated RDS backups: set `database_backup_retention_days = 1`.

### First deployment

```powershell
cd infra\environments\dev
terraform apply                                   # creates the control-plane ECR repository (free while empty)
$repo = terraform output -raw control_plane_ecr_repository_url
$tag  = git rev-parse HEAD
aws ecr get-login-password | docker login --username AWS --password-stdin $repo.Split('/')[0]
docker build -t "${repo}:${tag}" ..\..\..\warmup
docker push "${repo}:${tag}"
terraform apply -var "control_plane_image_tag=$tag"   # or set it in terraform.tfvars; RDS takes about 10 minutes
```

A later `control_plane_image_tag` only registers a new task definition: the service's task definition is left to CD (`ignore_changes`), so that Terraform and CD never fight over it. Without CD, roll it out the way `cd.yml` does: `aws ecs update-service --cluster <cluster> --service <name>-control-plane --task-definition <name>-control-plane`.

The UI is an image too ([ADR 0023](../docs/adr/0023-platform-ui-on-ecs.md)): build and push it to `ui_ecr_repository_url` the same way (`docker build ..\..\..\ui`), then pass its tag as `-var ui_image_tag=...` (it defaults to the control plane's tag). Then add users as described in [Users and teams](#users-and-teams-cognito); the platform is at `terraform output ui_url`.

Flyway creates the schema when the control plane first starts. Its logs are in the log group `terraform output control_plane_log_group_name`.

### Continuous deployment

`.github/workflows/cd.yml` runs after CI succeeds on `main`, or by hand. Its first job builds the control plane and UI images and scans both with Trivy (fixable HIGH and CRITICAL findings fail it), without any AWS access. The second job runs in the GitHub environment `production`: give that environment required reviewers and nothing is deployed until someone approves. For each service it then pushes the image tagged with the commit, registers a new revision of the task definition with only the image changed, and waits for the service to be stable (failing if the circuit breaker rolled back): the control plane first, then the UI.

Repository variables it needs, all from `terraform output`: `AWS_DEPLOY_ROLE_ARN` (`github_deploy_role_arn`), `ECS_CLUSTER` (`ecs_cluster_name`), `CONTROL_PLANE_ECR_REPOSITORY`, `CONTROL_PLANE_SERVICE`, `CONTROL_PLANE_TASK_FAMILY`, `UI_ECR_REPOSITORY`, `UI_SERVICE`, `UI_TASK_FAMILY` and `UI_URL`. Also set `CONTROL_PLANE_IMAGE_TAG` to the tag in `terraform.tfvars`, so the CI plan matches.

Terraform owns the task definition's settings and CD owns its image: the service ignores task definition changes made by Terraform, and the next CD run carries them out, because it starts from the latest revision. To roll a change out by hand instead, point the service at the family's latest revision:

```powershell
aws ecs update-service --cluster (terraform output -raw ecs_cluster_name) `
  --service (terraform output -raw control_plane_service_name) `
  --task-definition (terraform output -raw control_plane_task_family)
```

With `cloudfront_enabled = false` there is no UI service: leave `UI_SERVICE` unset and CD skips the UI.

### Building images in AWS

Pushing images from a workstation needs a fast, stable uplink: the control plane image is about 300 MB. With `-var image_builder_enabled=true`, Terraform adds a CodeBuild project that builds inside AWS instead: the script zips the build context (without `build/`, `node_modules/`, `.git/` and `.env*` files), uploads it to a bucket that forgets it after a day, and the project builds it with Docker and pushes it to one of the platform's repositories. Keep the variable on every later `apply`, or Terraform removes the project.

```bash
cd infra/environments/dev
bash ../../../scripts/build-in-aws.sh ../../../warmup "$(terraform output -raw control_plane_ecr_repository_url)" "$(git rev-parse --short HEAD)"
bash ../../../scripts/build-in-aws.sh ../../../ui "$(terraform output -raw ui_ecr_repository_url)" "$(git rev-parse --short HEAD)"
bash ../../../scripts/build-in-aws.sh ../../../examples/notes "$(terraform output -raw ecr_repository_url)" notes-1.0.0
```

The project may push only to the platform's three repositories. A build takes about 3 minutes and costs about $0.01 a minute (`BUILD_GENERAL1_MEDIUM`).

### Teardown

The database is protected twice (spec rule 13): deletion protection must be turned off first, and deleting always takes a final snapshot.

```powershell
terraform apply -var "control_plane_image_tag=$tag" -var "database_deletion_protection=false"
terraform destroy -var "control_plane_image_tag=$tag" -var "database_deletion_protection=false"
```

Delete every application first and wait until they are `DELETED` (see [Add-on databases](#add-on-databases-phase-3) and [Static sites](#static-sites-phase-3)): Terraform does not know about the databases and distributions the control plane created. Then empty the ECR repositories, untagged manifests included (builds push attestations without tags), or `destroy` stops at them:

```powershell
foreach ($repo in "mini-paas-dev-control-plane", "mini-paas-dev-ui", "mini-paas-dev-tenant-services") {
  aws ecr list-images --repository-name $repo --query 'imageIds[*]' --output json | Out-File -Encoding ascii ids.json
  aws ecr batch-delete-image --repository-name $repo --image-ids file://ids.json   # fails harmlessly when empty
}
```

Each teardown keeps a final snapshot named `<name>-final-<creation time of the instance>`, which costs a few cents a month. Delete old ones only once you are sure (`aws rds delete-db-snapshot`).

### Monthly cost of the always-on additions (eu-north-1, on-demand)

| Item | About |
| --- | --- |
| RDS `db.t4g.micro` single-AZ + 20 GB gp3 | $15 |
| Fargate task, 0.5 vCPU / 1 GB, always on | $17 |
| UI task, 0.25 vCPU / 0.5 GB, always on ([ADR 0023](../docs/adr/0023-platform-ui-on-ecs.md)) | $9 |
| Public IPv4 addresses of the two tasks | $7 |
| Secrets Manager (database secret) | $0.40 |
| CloudFront, S3, ECR, CloudWatch Logs at demo traffic | under $1 (CloudFront free tier) |
| CodeBuild image builder, when used | about $0.01 per build minute |
| **Total, on top of the Phase 1 foundation** | **about $50** |

Multi-AZ RDS, a second task or a NAT gateway each roughly double their line. Stopping the service (`desired_count = 0`) leaves about $20, mostly the database.

### Add-on databases (Phase 3)

Terraform creates only the free part: the DB subnet group `<name>-addons` and the control plane's permissions. The databases themselves are created by the control plane when a team asks for one ([ADR 0021](../docs/adr/0021-applications-and-the-postgres-add-on.md)), and cost while they exist:

| Item | About |
| --- | --- |
| Each add-on: RDS `db.t4g.micro` single-AZ + 20 GB gp3, 1 day of backups | $15 a month |
| Its credentials secret | $0.40 a month |
| Its final snapshot, after deletion | storage per GB-month, until deleted by hand |

A team can have at most 2 (`PLATFORM_ADDONS_MAX_PER_TENANT`). The control plane may create instances and security groups only with the tag `managed-by=paas`, change or delete only what it tagged, and read the value only of the add-on credentials it generated. `terraform destroy` does not know about add-on databases: delete the applications first and wait until they are `DELETED` (or, by hand, turn deletion protection off, delete the instances, then their two security groups), then destroy. Otherwise the subnet group and the VPC cannot be deleted while those still use them.

### Static sites (Phase 3)

Terraform creates the shared part ([ADR 0024](../docs/adr/0024-static-sites.md)): the builds bucket, its origin access control and two CloudFront Functions. Each site's CloudFront distribution is created by the control plane when a team adds the site, and deleted with it.

| Item | About |
| --- | --- |
| A site's distribution | nothing while idle; requests and transfer within the CloudFront free tier at demo traffic |
| Each deploy or rollback | one invalidation (`/*`); the first 1,000 paths a month are free |
| Builds | S3 storage, cents a month; every build of a site is kept until the site is deleted |

A team can have at most 3 (`PLATFORM_SITES_MAX_PER_TENANT`). The control plane may write only under `sites/` in the bucket, create distributions only tagged `managed-by=paas`, and touch only those: the platform's own distribution is tagged `managed-by=terraform`. `terraform destroy` does not know about site distributions: delete the sites (or their applications) first and wait until they are `DELETED`. The builds bucket is emptied by `destroy` itself.

## Cost and network tradeoff

No NAT Gateway is created to avoid its fixed hourly cost. Tasks will use public subnets and public IPs in the initial sandbox design. Their security group accepts application traffic only from the ALB security group. This is a deliberate cost-versus-isolation tradeoff and is not the recommended production topology.

## Observability boundary

This foundation does not provision CloudWatch dashboards or a logging stack. Prometheus, Grafana, Alertmanager, and YACE will be added as a separate observability milestone. YACE can later expose AWS-published ECS/ALB metrics to Prometheus; Grafana remains the user-facing dashboard system. Loki/FireLens is a later option for Grafana-native logs.
