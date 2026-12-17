# ADR 0009: An internal single-company platform; users never hold AWS credentials

## Status

Accepted (Phase 1).

## Context

A "PaaS" can mean a public service for strangers, or an internal platform for the teams of one company. The two have very different threat models. A public PaaS runs untrusted code, needs abuse prevention, billing and hard isolation. An internal platform trusts its users' intentions but still has to stop teams from touching each other's services.

## Decision

- **Internal platform for one company.** Tenants are teams. Running untrusted public code is out of scope.
- **Users never provide or receive AWS credentials.** They give the platform an image, configuration and, in Phase 2, secrets. The control plane does all AWS work under its own IAM role:
  - Phase 1: the developer's local AWS profile, which can assume the `control-plane` role defined in Terraform. Its policy is written for the platform's actions only (ECS service and task definition management, ELB target groups and rules, `iam:PassRole` only for the shared execution role and only to ECS tasks).
  - Phase 2: the control plane runs on ECS with that role as its task role.
- **CI follows the same rule.** GitHub Actions gets a read-only role through OIDC, trusted only for this repository's `main` branch and pull requests. No access keys are stored anywhere (`infra/modules/github-oidc`).
- Phase 1 uses one fixed development tenant. Authentication (Cognito) and per-tenant authorization in one central place come in Phase 2.

## Consequences

- The blast radius of a compromised user account is what the platform API allows, not what AWS allows.
- The control-plane role is a high-value target and has to stay least-privilege. Today some actions use `Resource: "*"`, because tenant resource names are generated at runtime and several ECS and ELB actions do not support resource-level scoping. These are recorded as Checkov skips with reasons. Tightening them with `paas-*` ARNs and tag conditions is a Phase 2 item.
- "Bring your own AWS account" stays an optional Phase 3 extension, through `AssumeRole` with an external ID, never keys.
