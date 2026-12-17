# Mini-PaaS shared AWS infrastructure

This Terraform configuration creates the shared Phase 1 platform foundation:

- VPC with two public subnets
- Internet Gateway and public routing
- ALB and HTTP listener with a default `404`
- ECS Fargate cluster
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

```powershell
cd C:\Users\Youssef\mini-paas\infra\environments\dev
Copy-Item terraform.tfvars.example terraform.tfvars
notepad terraform.tfvars
terraform init
terraform fmt -recursive C:\Users\Youssef\mini-paas\infra
terraform validate
terraform plan
terraform apply
```

Review the plan before applying. The budget email is supplied only through the untracked `terraform.tfvars`.

The checked-in example is configured for `eu-north-1` using availability zones
`eu-north-1a` and `eu-north-1b`.

When the sandbox is no longer needed:

```powershell
terraform destroy
```

## Cost and network tradeoff

No NAT Gateway is created to avoid its fixed hourly cost. Tasks will use public subnets and public IPs in the initial sandbox design. Their security group accepts application traffic only from the ALB security group. This is a deliberate cost-versus-isolation tradeoff and is not the recommended production topology.

## Observability boundary

This foundation does not provision CloudWatch dashboards or a logging stack. Prometheus, Grafana, Alertmanager, and YACE will be added as a separate observability milestone. YACE can later expose AWS-published ECS/ALB metrics to Prometheus; Grafana remains the user-facing dashboard system. Loki/FireLens is a later option for Grafana-native logs.
