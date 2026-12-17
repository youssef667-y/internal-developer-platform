# Samples

Images to deploy on Mini-PaaS for demos and end-to-end checks.

| Sample | What it shows |
|---|---|
| `hello` | A healthy web service: `GET /` returns the revision's `MESSAGE` and `APP_VERSION` environment variables as JSON, `GET /health` returns `ok`. Port 8080. |
| `broken` | A failed deployment: the container exits immediately, the ECS circuit breaker trips, the deployment ends `FAILED`, and the previous revision keeps serving. |

A third failure needs no image at all: a tag that does not exist, such as `public.ecr.aws/nginx/nginx:does-not-exist`, fails on the image pull instead.

## Build and push to the platform's ECR repository

The Terraform output `ecr_repository_url` is the repository (it contains the account id, so it is not written down here). From the repository root, in PowerShell:

```powershell
$repo = terraform -chdir=infra\environments\dev output -raw ecr_repository_url
aws ecr get-login-password --region eu-north-1 | docker login --username AWS --password-stdin $repo.Split('/')[0]

docker build -t "${repo}:hello-1" samples\hello
docker push "${repo}:hello-1"
docker build -t "${repo}:broken" samples\broken
docker push "${repo}:broken"
```

## Demo

With the control plane running against ECS (`warmup/README.md`):

```powershell
# 1. Deploy the healthy sample and reach it through the ALB.
$body = @{ name = "hello"; image = "${repo}:hello-1"; cpu = 256; memory = 512; port = 8080
           healthCheckPath = "/health"; replicas = 1; env = @{ MESSAGE = "first version" } } | ConvertTo-Json
$svc = Invoke-RestMethod -Method Post -Uri http://localhost:8080/services -ContentType application/json -Body $body
$alb = terraform -chdir=infra\environments\dev output -raw alb_dns_name
curl.exe -H "Host: hello-00000000.paas.local" "http://$alb/"

# 2. Deploy the broken sample: the deployment fails, the first version keeps answering.
# A deploy describes the whole new revision, replicas included.
$broken = @{ image = "${repo}:broken"; cpu = 256; memory = 512; port = 8080; healthCheckPath = "/health"; replicas = 1 } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri "http://localhost:8080/services/$($svc.id)/deploy" -ContentType application/json -Body $broken
Invoke-RestMethod "http://localhost:8080/services/$($svc.id)/deployments"

# 3. Delete the ECS service by hand: the next resync recreates it.
aws ecs delete-service --cluster mini-paas-dev --service paas-00000000-hello --force
```

The full demo script, with what to expect at each step and how long it takes, is in [`docs/runbooks/demo.md`](../docs/runbooks/demo.md).

Run the samples locally with `docker run --rm -p 8080:8080 -e MESSAGE=local <image>`.
