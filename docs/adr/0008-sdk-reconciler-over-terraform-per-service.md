# ADR 0008: AWS SDK in a reconciler, not Terraform per tenant service

## Status

Accepted (Phase 1, Day 5).

## Context

Terraform already builds the platform's own infrastructure: VPC, cluster, ALB, ECR, IAM and budget. One option for tenant deploys was to generate a Terraform configuration per service and run `terraform apply` when a user deploys.

## Decision

Tenant resources (task definitions, ECS services, target groups, listener rules) are created and updated by the reconciler through the **AWS SDK v2**. Terraform is only used for the platform itself and never runs on a user action.

| | SDK + reconciler (chosen) | Terraform per service |
|---|---|---|
| Speed | Seconds per pass | init + plan + apply, tens of seconds before anything happens |
| State | Postgres is the single source of truth | One state file per service to store, lock and recover |
| Failure handling | Custom: backoff, "keep the previous revision", conditions | Whatever `apply` reports |
| Rollout tracking | Watches ECS deployments and the circuit breaker | Would need a separate watcher anyway |
| Drift | Corrected by the periodic resync | Detected by `plan`, corrected by another `apply` |

## Consequences

- Every SDK call has to be idempotent and safe after a crash. That is done with deterministic names (`paas-{tenant8}-{service}`, target group `paas-` plus 27 hex characters of the service id), ownership tags checked before any change (`managed-by=paas`, `tenant`, `service`), and "describe, then create or update".
- The two worlds must not overlap. Terraform does not know about tenant resources, so a cluster that still has tenant services cannot be destroyed. The teardown order is: delete services through the API, then `terraform destroy` (see `infra/README.md`).
- Possible later hybrid: slow add-ons such as RDS could still be provisioned by an embedded IaC engine (Terraform or Pulumi's Automation API) behind the same `ComputeProvider` interface, with the reconciler tracking the long-running state.
