# ADR 0017: Tenant secrets in Secrets Manager, pinned by version in each revision

- Status: Accepted
- Date: 2026-12-17
- Phase: 2, item 2 ("env vars and secrets: Secrets Manager integration; no secret values in Postgres")

## Context

Tenants need two kinds of configuration: plain environment variables and secrets (database passwords, API tokens). The spec sets three constraints that pull against each other:

- Secret **values never go in Postgres**, "not even for a moment" (rule 13 and section 12).
- **The API never calls AWS**; it records desired state and the reconciler acts on it (rule 2, section 10).
- Rollback means pointing the service at an older, **immutable** revision (section 5).

A secret value arrives in an API request. If the API may not store it and may not call AWS, the value has nowhere to go.

## Decision

1. **Store.** Secrets go to **AWS Secrets Manager**, one secret per service and variable, named `paas/{tenantId}/{serviceId}/{NAME}` and tagged `managed-by=paas`, `tenant`, `service`. They are encrypted with the account's default `aws/secretsmanager` key. The store sits behind a `SecretStore` interface in the provider module, with an in-memory fake for tests and local runs.

2. **The one exception to "the API never calls AWS".** `PUT /services/{id}/secrets/{name}` writes the value to the secret store synchronously, through `SecretStore`, never through the AWS SDK directly. The call happens **between two short database transactions**, never inside one: the first checks that the service exists and can take the secret, the second records the result. If the store fails, the API answers `502 PROVIDER_UNAVAILABLE` and nothing in the database changes. Everything else in the API still only records desired state.

3. **Revisions hold references, pinned to a version.** `revisions.secrets` (Flyway V6) maps each variable name to `{arn, versionId, updatedAt}`. Setting a secret writes a new Secrets Manager version and creates a new revision of the same image that points at it, then deploys it (`kind = CONFIG`). The ECS task definition references the exact version (`valueFrom = <arn>:::<versionId>`), so a revision stays truly immutable. **A rollback brings back the secret values the old revision ran with.**

4. **Environment variables live in the revision too.** `PUT /services/{id}/env` replaces them and deploys (`kind = CONFIG`). A deploy that leaves `env` out keeps the current variables and secrets. Names follow environment-variable rules; `AWS_*` and `ECS_*` are reserved, and one name cannot be both a variable and a secret.

5. **Lifecycle.** Removing a secret from a service only removes it from the next revision; the secret stays in Secrets Manager so that rollbacks still find it. Deleting the service schedules all its secrets for deletion with a **7-day recovery window**. The reconciler does this after the ECS service is gone, as the last teardown step, and retries it with backoff like any other step.

6. **Nothing leaks back out.** The API returns secret names and update times only, never values and never ARNs, because ARNs contain the AWS account id. AWS error messages that reach tenants (deployment errors, conditions) have 12-digit account ids masked. `PutSecretRequest.toString()` redacts the value.

7. **IAM.**
   - The control-plane role may `CreateSecret`/`TagResource` only with `managed-by=paas` in the request tags.
   - It may `PutSecretValue`/`DeleteSecret` only on secrets under `paas/*` that carry that tag.
   - It may `DescribeSecret` under `paas/*`. This one is untagged, because it runs before the secret exists; it returns metadata, not values.
   - It may `ListSecrets`, which supports no resource scoping.
   - The control plane never calls `GetSecretValue`.
   - The shared ECS execution role may `GetSecretValue` on tagged `paas/*` secrets. A task receives only the secrets named in its own task definition, and only the control plane writes task definitions.

## Alternatives considered

- **Encrypt values and keep them in Postgres.** Forbidden by the spec, and it would make the control-plane database a high-value target.
- **Hand the value to the reconciler.** The value would have to wait somewhere durable until the reconciler picks it up, which is exactly the storage the spec forbids. An in-memory queue loses secrets on restart.
- **Reference secrets by name only (`AWSCURRENT`).** Simpler, but a rollback would run old code with new secrets, and a revision would not describe what actually ran.
- **SSM Parameter Store `SecureString`.** The spec allows it, and standard parameters are free; Secrets Manager costs $0.40 per secret per month. Secrets Manager was chosen because the spec names it first and gives versioning, tag-based IAM and recovery windows out of the box. The `SecretStore` interface keeps the switch cheap.
- **One execution role per tenant.** This would scope `GetSecretValue` to `paas/{tenant}/*`, which is stronger isolation. It costs an IAM role per tenant, created at runtime, plus a `PassRole` grant for each. This is the next step if tenants ever stop trusting the control plane's task definitions.

## Consequences

- Secret writes depend on AWS being reachable; every other API call still works offline.
- A failure after the value was written leaves an unused secret version behind. It is harmless: it is never referenced, and it is deleted with the service.
- Secrets Manager keeps about 100 versions per secret and may remove older unlabelled ones. After that many rotations, a rollback to a very old revision could fail to start its tasks. The deployment then fails and the previous revision keeps serving, as for any broken deploy.
- Cost: $0.40 per secret per month, prorated, plus $0.05 per 10,000 API calls. Secrets scheduled for deletion are not billed.
