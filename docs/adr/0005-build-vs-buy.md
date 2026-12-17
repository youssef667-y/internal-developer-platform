# ADR 0005: Build vs buy

## Status

Accepted (Phase 1).

## Context

What this platform does already exists. Heroku and Render are hosted platforms. AWS Copilot and App Runner deploy containers to AWS. Backstage with Terraform templates is the usual internal developer platform. A company with this need today should normally buy or adopt one of these.

## Decision

Build it anyway, as a learning and portfolio project, and be explicit about why.

- **The goal is the engineering, not the product.** The interesting parts are the reconciler (leases, fencing, idempotent steps, rollout tracking), the failure handling (broken deploys, drift, crashes mid-deploy, two controller instances) and the cloud foundation (IAM, networking, Terraform, CI with OIDC). Using an existing platform would hide exactly those parts.
- **Control.** Owning the controller allows behaviour the off-the-shelf tools do not expose in one place: Kubernetes-style conditions, "never push a failed revision again", and a pluggable provider interface.
- **Scope is kept honest.** This is an internal platform for one company's teams in one sandbox account (ADR 0009). It has no real users, no production traffic, and no claims beyond what was demonstrated.

## Consequences

- Features that bought platforms already have (custom domains with TLS, autoscaling, log search, preview environments) are out of scope until a phase adds them.
- The README and demo have to show depth (failure scenarios, tests, ADRs) to justify building rather than buying. A thin "deploy a container" demo would not.
