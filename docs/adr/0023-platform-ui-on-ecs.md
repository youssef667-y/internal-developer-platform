# ADR 0023: The platform's own UI runs on ECS, behind the same CloudFront distribution

- Status: Accepted
- Date: 2026-12-22
- Phase: 3 (decided by the project owner while bringing the platform up on AWS)

## Context

Spec section 6 says static frontends go to S3 and CloudFront, and notes that "an nginx container on ECS works but wastes money". Phase 2 followed that for the platform's own UI: CD copied the Vite build to a private bucket, and a `config.json` object written by Terraform told it where the API and Cognito were.

The project owner decided otherwise for **the platform's own UI**: it should run as a container on ECS, next to the control plane. Static sites that teams deploy **on** the platform stay on S3 and CloudFront ([ADR 0024](0024-static-sites.md)). This ADR records how, and what it costs.

Two constraints shaped the result:

- **Cognito redirects only to HTTPS** (except `localhost`), and the ALB has no certificate: there is no custom domain to issue one for (spec section 25 keeps domains out of scope).
- The UI and the API must stay on one origin, so the browser needs no CORS and the build needs no API URL.

## Decision

### CloudFront stays in front, with both origins on the ALB

The front door is still the one CloudFront distribution from Phase 2, giving HTTPS on its `*.cloudfront.net` name:

| Path | Origin | Origin header |
|---|---|---|
| `/api/*` | ALB → control plane (prefix stripped by a CloudFront Function) | `X-Mini-Paas-Origin: <secret>` |
| everything else | ALB → UI service | `X-Mini-Paas-Origin: <secret>-ui` |

The ALB has a listener rule per value (priorities 49000 and 49001, below every tenant rule), and forwards on the header alone, so neither service can be reached around CloudFront.

### The container

- `nginxinc/nginx-unprivileged:1.28-alpine`, listening on 8080 as uid 101, with a **read-only root filesystem**. `/tmp` and `/etc/nginx/conf.d` are volumes; the image declares them `VOLUME` so Fargate creates them with the image's ownership.
- **One image for every environment.** `config.json` is served by nginx from a template that the image's entrypoint renders from environment variables at startup (`COGNITO_DOMAIN`, `COGNITO_CLIENT_ID`, `GRAFANA_URL`; `NGINX_ENVSUBST_FILTER` limits substitution to those three). Terraform sets them on the task definition.
- Caching: `index.html` and `config.json` are `no-cache`; `assets/*` (content-hashed by Vite) are cached for a year. CloudFront's default behaviour uses the managed `CachingOptimized` policy, which honours those headers.
- `/healthz` answers 200 for the target group.
- Fargate, 0.25 vCPU and 0.5 GB, one task, the deployment circuit breaker on. Terraform ignores later task definition changes, which belong to CD, as for the control plane.

### Delivery

CD builds, scans (Trivy) and rolls out both images in one job: push, register a task definition with the new image, update the service, wait for it to be stable. The UI bucket, its bucket policy and its deploy permissions are gone; the deploy role may now push to the UI's ECR repository and update the UI service.

Images can also be built inside AWS (`scripts/build-in-aws.sh`, a CodeBuild project, `infra/modules/image-builder`) when pushing from the workstation is too slow.

## Consequences

- **Cost:** about **$9 a month** for the UI task, half the size of the control plane's ($17 a month in `infra/README.md`), against cents for S3. CloudFront is unchanged (within the free tier at this traffic).
- One more service to keep healthy. The circuit breaker rolls back a broken image; a failed UI does not affect the API.
- `config.json` follows the environment at task start instead of being written by Terraform as an S3 object: changing Cognito settings takes a new deployment of the UI service rather than a `terraform apply` alone.
- Tenants' static sites are not affected: they use S3 and CloudFront ([ADR 0024](0024-static-sites.md)), as the spec asks.
