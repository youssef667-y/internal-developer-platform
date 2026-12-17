# Mini-PaaS shared AWS infrastructure

This Terraform configuration creates the shared Phase 1 platform foundation:

- VPC with two public subnets
- Internet Gateway and public routing
- ALB and HTTP listener with a default `404`
- ECS Fargate cluster and a shared CloudWatch Logs group for tenant containers (7-day retention)
- ECR repository for tenant images
- ECS execution and control-plane IAM roles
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
aws cognito-idp admin-create-user --user-pool-id $pool --username alice@example.com `
  --user-attributes Name=email,Value=alice@example.com Name=email_verified,Value=true
aws cognito-idp admin-add-user-to-group --user-pool-id $pool --username alice@example.com --group-name developer
aws cognito-idp admin-add-user-to-group --user-pool-id $pool --username alice@example.com --group-name tenant-dev
# For a demo, skip the emailed temporary password:
aws cognito-idp admin-set-user-password --user-pool-id $pool --username alice@example.com `
  --password "<a password of 12+ characters>" --permanent
```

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

## Cost and network tradeoff

No NAT Gateway is created to avoid its fixed hourly cost. Tasks will use public subnets and public IPs in the initial sandbox design. Their security group accepts application traffic only from the ALB security group. This is a deliberate cost-versus-isolation tradeoff and is not the recommended production topology.

## Observability boundary

This foundation does not provision CloudWatch dashboards or a logging stack. Prometheus, Grafana, Alertmanager, and YACE will be added as a separate observability milestone. YACE can later expose AWS-published ECS/ALB metrics to Prometheus; Grafana remains the user-facing dashboard system. Loki/FireLens is a later option for Grafana-native logs.
