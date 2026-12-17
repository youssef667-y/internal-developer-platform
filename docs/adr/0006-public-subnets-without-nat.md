# ADR 0006: Public subnets without NAT in the Phase 1 sandbox

## Status

Accepted for the Phase 1 sandbox.

## Decision

Run initial tenant ECS tasks in public subnets and avoid a NAT Gateway. The task security group accepts inbound application traffic only from the shared ALB security group. Tasks receive public IPs so they can reach required AWS services without a NAT Gateway.

## Rationale

A NAT Gateway adds a fixed hourly and data-processing cost that is disproportionate to the short-lived, low-cost sandbox. The project must remain affordable while the reconciler and provider are being developed.

## Consequences

This topology is less isolated than private subnets with controlled egress. It is not the production recommendation. The task security group, least-privilege IAM, image allowlist, and later threat model remain required safeguards. A production deployment should move workloads to private subnets with controlled egress and revisit the cost tradeoff.
