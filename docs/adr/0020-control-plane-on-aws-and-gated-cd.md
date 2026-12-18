# ADR 0020: Control plane on ECS with RDS, UI on CloudFront, gated CD

- Status: Accepted
- Date: 2026-12-18
- Phase: 2, item 4

## Context

Through Phase 1 the control plane ran on a laptop against a local PostgreSQL. Phase 2 needs it on
AWS, with users signing in to a hosted UI, and deployments that are automated but cannot reach
production without a human decision. Constraints: no long-lived AWS keys anywhere (spec rule 5),
least privilege (rule 6), never lose data (rule 13), keep the monthly bill small (rule 12), and no
NAT gateway (ADR 0006).

## Decision

1. **The control plane runs on ECS Fargate, in the cluster it manages.** One task behind the
   existing ALB, with the same `control-plane` IAM role a laptop control plane assumes, so there is
   one policy to review. Reconciler leases (ADR 0014) already make a second task safe; one is
   enough for the sandbox.

2. **PostgreSQL on RDS with an RDS-managed master secret.** RDS creates and rotates the password in
   Secrets Manager; the task receives it through ECS `secrets`, so it is never in Terraform state,
   in the task definition or in GitHub. TLS is enforced (`rds.force_ssl`). Deletion protection plus
   a mandatory final snapshot means a database can only go away in two deliberate steps.

3. **One CloudFront distribution serves the UI from a private S3 bucket and proxies `/api/*` to the
   ALB.** Same origin, so no CORS and no API URL baked into the build; HTTPS with CloudFront's
   certificate without owning a domain. CloudFront adds a secret header, and the control plane's
   listener rule matches only that header, so the API cannot be reached on the ALB directly
   (tenant services still are, by host name). The header value is generated once by Secrets
   Manager and kept by `terraform_data`, with no extra Terraform provider.

4. **The management port is separate.** Actuator runs on 9090: the ALB health check and
   Prometheus use it, and no listener forwards to it, so `/actuator/prometheus` needs no token
   and is still never public.

5. **Terraform owns the infrastructure and the task definition's settings; CD owns the image.** The
   ECS service ignores task definition changes from Terraform. CD registers a new revision from
   the latest one with only the image replaced, so Terraform's settings are carried out on the next
   deployment, and neither tool undoes the other.

6. **The gate is a GitHub environment, enforced by IAM.** The deploy role trusts only OIDC tokens
   whose subject is `repo:<owner>/<name>:environment:production`. Required reviewers on that
   environment are the approval step; a pull request, another branch or an edited workflow
   without the environment cannot obtain the role. The role can push one repository, update one
   service, pass two roles to ECS tasks, write one bucket and invalidate one distribution.
   Building and scanning the image (Trivy) happens before approval, without AWS access.

7. **Everything is behind one switch.** `control_plane_image_tag` unset means Phase 1 behaviour and
   no new cost. Set, it adds about $37 a month (infra/README.md).

## Consequences

- The ALB to task hop is plain HTTP inside the VPC, and CloudFront to ALB is HTTP as well, because
  the sandbox has no domain for an ALB certificate. Tokens cross the internet between CloudFront
  and the ALB unencrypted. With a domain: an ACM certificate on the ALB and
  `origin_protocol_policy = "https-only"`. Recorded in the threat model.
- Single-AZ RDS and one task: an AZ outage stops the control plane. Tenant services keep running,
  because ECS keeps them alive without the control plane (ADR 0002); only changes wait.
- A rollback of the control plane is either automatic (circuit breaker) or a re-run of CD for an
  older commit; images are immutable and tagged by commit.
- Prometheus, Alertmanager and Grafana still run from `monitoring/` (docker compose). Hosting them
  on AWS, with Grafana behind Cognito, is the next step; until then `grafana_url` can point at any
  Grafana the users can reach.
