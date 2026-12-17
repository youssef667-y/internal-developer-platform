# Runbook: the Phase 1 demo

This script walks through the failure scenarios of the Phase 1 definition of done, against the sandbox account. Use it to record the demo video, or to re-check the platform after a change. Timings are the ones measured in eu-north-1; ECS decides most of them.

Budget about 45 minutes and well under $1. Everything is destroyed at the end.

## 0. Set up

From the repository root, in PowerShell, with the `mini-paas-sandbox` profile:

```powershell
$env:AWS_PROFILE = "mini-paas-sandbox"
$env:AWS_DEFAULT_REGION = "eu-north-1"
terraform -chdir=infra\environments\dev apply          # about 3–4 minutes; review the plan first

$repo = terraform -chdir=infra\environments\dev output -raw ecr_repository_url
$alb  = terraform -chdir=infra\environments\dev output -raw alb_dns_name
$api  = "http://localhost:8080"

aws ecr get-login-password --region eu-north-1 | docker login --username AWS --password-stdin $repo.Split('/')[0]
docker build -t "${repo}:hello-1" samples\hello;  docker push "${repo}:hello-1"
docker build -t "${repo}:broken-1" samples\broken; docker push "${repo}:broken-1"
```

Start the control plane against ECS in a second terminal, as in [`warmup/README.md`](../../warmup/README.md#running-against-aws-ecs). For the two-instance scenario, start it from the jar instead of `bootRun`; see step 5.

Keep this status loop running in a third terminal. It prints the API's view and what the ALB answers for the service's host name:

```powershell
function Watch-PaasService($id, $hostName) {
  while ($true) {
    $s = Invoke-RestMethod "$api/services/$id"
    $d = (Invoke-RestMethod "$api/services/$id/deployments?size=1").content[0]
    $code = curl.exe -s -o NUL -w "%{http_code}" --max-time 5 -H "Host: $hostName" "http://$alb/"
    $c = ($s.conditions | ForEach-Object { "$($_.type)=$($_.status)/$($_.reason)" }) -join " "
    "{0:HH:mm:ss} {1,-9} deploy={2,-11} alb={3} {4}" -f (Get-Date), $s.status, $d.status, $code, $c
    Start-Sleep 10
  }
}
```

A helper for the deploy calls:

```powershell
function New-Revision($image, $message, $version) {
  @{ image = $image; cpu = 256; memory = 512; port = 8080; healthCheckPath = "/health"; replicas = 1
     env = @{ MESSAGE = $message; APP_VERSION = "$version" } } | ConvertTo-Json
}
```

## 1. Deploy and reach the service

```powershell
$body = @{ name = "web"; image = "${repo}:hello-1"; cpu = 256; memory = 512; port = 8080
           healthCheckPath = "/health"; replicas = 1; env = @{ MESSAGE = "first version"; APP_VERSION = "1" } } | ConvertTo-Json
$svc = Invoke-RestMethod -Method Post -Uri "$api/services" -ContentType application/json -Body $body
Watch-PaasService $svc.id "web-00000000.paas.local"     # Ctrl+C once RUNNING
curl.exe -H "Host: web-00000000.paas.local" "http://$alb/"
curl.exe -H "Host: nobody-00000000.paas.local" "http://$alb/"
```

Expect `PENDING → DEPLOYING → RUNNING` in about 70–90 seconds. The service answers `{"message":"first version","version":"1",...}`, and an unknown host gets the ALB's `404`.

## 2. Deploy a broken image

```powershell
Invoke-RestMethod -Method Post -Uri "$api/services/$($svc.id)/deploy" -ContentType application/json `
  -Body (New-Revision "${repo}:broken-1" "broken" 2)
Watch-PaasService $svc.id "web-00000000.paas.local"
```

Expect:

- the deployment goes `PENDING → IN_PROGRESS`, with `Progressing=True/DeploymentInProgress`, while ECS keeps starting tasks that exit;
- `alb=200` throughout: version 1 keeps serving;
- after about 5–6 minutes the circuit breaker trips and ECS rolls back. The deployment becomes `FAILED` with *"Rollout was rolled back: … tasks failed to start."*, the service becomes `DEGRADED`, and the conditions read `Progressing=False/DeploymentFailed Available=True/TasksRunning Degraded=True/DeploymentFailed`.

Show the history with `Invoke-RestMethod "$api/services/$($svc.id)/deployments"`. Leave it a few resync cycles (60 seconds each): the broken revision is never pushed again.

For the slower variant, an image that cannot be pulled, deploy `public.ecr.aws/nginx/nginx:does-not-exist`. The breaker then needs about 17 minutes.

## 3. Recover with a good deploy

```powershell
Invoke-RestMethod -Method Post -Uri "$api/services/$($svc.id)/deploy" -ContentType application/json `
  -Body (New-Revision "${repo}:hello-1" "second version" 3)
```

Expect `RUNNING` in about 3 minutes with `alb=200` throughout; `curl` then shows `"version":"3"`.

## 4. Kill the controller mid-deploy

Deploy again, and as soon as the deployment is `IN_PROGRESS`, stop the control plane with Ctrl+C:

```powershell
Invoke-RestMethod -Method Post -Uri "$api/services/$($svc.id)/deploy" -ContentType application/json `
  -Body (New-Revision "${repo}:hello-1" "third version" 4)
```

The status loop now fails, because the API is down. ECS carries on alone. Start the control plane again. Expect the deployment to be picked up where it was (`WATCH` mode) and marked `SUCCEEDED` within a few seconds of the restart. ECS shows exactly one new task definition revision, so nothing was registered twice:

```powershell
aws ecs list-task-definitions --family-prefix paas-00000000-web --query taskDefinitionArns
```

## 5. Two controller instances

Build the jar once and start two instances on the same database in two terminals. Both need the ECS environment variables from step 0, and the second needs another port. Leave 8081 alone if another program uses it.

```powershell
cd warmup; .\gradlew.bat :api:bootJar; cd ..
$env:LOGGING_LEVEL_COM_EXAMPLE_MINIPAAS_RECONCILER = "DEBUG"   # logs every lease taken and released
java -jar warmup\api\build\libs\api-0.0.1-SNAPSHOT.jar *> replica-a.log                       # terminal A
$env:SERVER_PORT = "18080"; java -jar warmup\api\build\libs\api-0.0.1-SNAPSHOT.jar *> replica-b.log   # terminal B
```

Create a service through one instance, deploy and delete through the other. Afterwards, merge the `Claimed service …` and `Released service …` lines of both logs by timestamp. Every claim is followed by its own release before the next claim. In the recorded run there were 52 leases, split 49/3 between the instances, and none overlapped.

## 6. Delete the ECS service by hand (drift)

```powershell
aws ecs delete-service --cluster mini-paas-dev --service paas-00000000-web --force
Watch-PaasService $svc.id "web-00000000.paas.local"
```

Expect:

- the next resync (at most 60 seconds) notices it, and the API reports `DEPLOYING` with `Progressing=True/Restoring`;
- ECS drains the deleted service for about 3.5 minutes and refuses to create a new one with the same name meanwhile, so `alb=503` while there are no targets;
- the reconciler waits without counting failures, recreates the service once the old one is `INACTIVE`, and the ALB answers `200` again about 4.5 minutes after the deletion.

## 7. Delete through the API

```powershell
Invoke-RestMethod -Method Delete -Uri "$api/services/$($svc.id)"
Watch-PaasService $svc.id "web-00000000.paas.local"
```

Expect `DELETING` (`Progressing=True/Deleting`, `Available=False/Deleting`), then `DELETED` after about 3 minutes, and the ALB's `404` for the host. Verify that nothing is left:

```powershell
aws elbv2 describe-target-groups --query "TargetGroups[?starts_with(TargetGroupName,'paas-')].TargetGroupName"
aws ecs list-task-definitions --family-prefix paas- --status ACTIVE --query taskDefinitionArns
aws ecs list-services --cluster mini-paas-dev --query serviceArns
```

All three should be empty.

## 8. Tear down

1. Make sure every service is `DELETED` (`Invoke-RestMethod "$api/services"`), then stop the control plane(s).
2. Empty the ECR repository. Docker pushes an index plus untagged manifests, so delete by digest:

   ```powershell
   $name = $repo.Split('/')[1]
   $ids = aws ecr list-images --repository-name $name --query "imageIds[].imageDigest" --output text
   foreach ($d in $ids.Split()) { aws ecr batch-delete-image --repository-name $name --image-ids imageDigest=$d | Out-Null }
   ```

3. Run `terraform -chdir=infra\environments\dev destroy`.

## If something goes wrong

| Symptom | Likely cause |
|---|---|
| `Degraded=True/ReconcileError`, "Connect timed out" | The laptop's network to the AWS endpoint. It clears on the next retry (backoff from 5 seconds). |
| The control plane refuses to start: invalid log group name | Started from Git Bash without `MSYS2_ENV_CONV_EXCL=PROVIDER_` (see `warmup/README.md`). |
| `400 INVALID_REQUEST` on deploy | A deploy describes the whole revision: `image`, `cpu`, `memory`, `port`, `healthCheckPath` and `replicas` are all required. |
| `terraform destroy` fails on the cluster | Services still exist; delete them through the API first. |
| `terraform destroy` fails on the ECR repository | Images left; see step 8. |
