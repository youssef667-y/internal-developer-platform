# ADR 0018: Cognito access tokens, roles from groups, and tenant isolation in one place

- Status: Accepted
- Date: 2026-12-17
- Phase: 2, item 3 ("Cognito auth and multi-tenancy: JWT validation, roles, tenant isolation tests")

## Context

Phase 1 had no authentication: every request acted for one fixed development tenant. Section 12 of the spec asks for:

- Cognito sign-in, validated by Spring Security as JWTs;
- the roles `admin`, `developer` and `viewer`;
- tenants that are teams of one company, with isolation enforced **in one central place** and proven by tests that try cross-tenant access.

The open questions were where a user's tenant and role come from, and where the checks live.

## Decision

**Tokens.** The API accepts Cognito **access tokens** as bearer tokens, through Spring Security's OAuth2 resource server. A token is accepted only if all of these hold:

- its signature verifies against the user pool's JWKS (fetched on first use, then cached);
- it has not expired;
- `iss` is the user pool;
- `token_use` is `access`, so ID tokens are refused;
- `client_id` is the platform's app client.

**Roles and tenant come from `cognito:groups`.** Only user pool administrators can change groups, and access tokens carry them without extra infrastructure.

- **Role groups:** `viewer`, `developer`, `admin`. Each role includes the ones below it, and the highest group wins.
- **Tenant group:** `tenant-<name>`. A user must be in exactly one. With none, or with several, the user is signed in but has no authorities, so every protected endpoint answers 403. `GET /me` says why.
- **Tenant registration.** The first time a member of `tenant-<name>` calls the API, the control plane registers the tenant in a new `tenants` table (Flyway V7). Cognito stays the single place where membership is managed.

**What each role may do.** URL rules in `SecurityConfiguration`:

| Request | Role needed |
|---|---|
| `GET /services/**` | `viewer` |
| Register, deploy, roll back; change env vars and secrets | `developer` |
| `DELETE /services/{id}` | `admin` |
| Health, OpenAPI document, Swagger UI | none |
| Anything not listed | denied (403) |

A new endpoint is therefore closed until someone gives it a rule.

**Which services: one place.** Every API read and write loads services through `ServiceLookup`, which scopes them to the caller's tenant. A service of another tenant, or a revision of another service, is reported as **404, not 403**, so ids from elsewhere reveal nothing. Tests drive every endpoint with another tenant's token and check that nothing is visible and nothing changes.

**Dev mode** (`auth.mode=dev`, the default for local runs) keeps the Phase 1 experience: no token is needed, and the caller acts as an admin of the development tenant. Two limits stop a control plane started in dev mode by mistake from being open to the network:

- only requests from the loopback address are accepted;
- requests that carry `X-Forwarded-For` or `Forwarded` headers are refused.

Every other request is anonymous and gets 401. Startup logs a warning. The AWS deployment sets `AUTH_MODE=cognito`.

**Stateless, bearer tokens only.** There are no sessions or cookies, so CSRF protection is unnecessary and off. CORS allows only the configured UI origins.

**Cognito setup** (Terraform module `cognito`):

- users are invited by an operator; self sign-up is off;
- 12-character password policy, optional TOTP MFA;
- the UI uses a public app client with the authorization code flow and PKCE;
- access tokens last 60 minutes, refresh tokens 12 hours, and token revocation is on.

## Alternatives considered

- **A custom attribute such as `custom:tenant`.** Cognito puts custom attributes in ID tokens only. Getting them into access tokens needs a pre-token-generation Lambda, which is more infrastructure to own. Using ID tokens as API credentials is a common mistake.
- **Memberships in Postgres** (user to tenant and role). This would allow several tenants per user, but it adds a second place to manage access and needs admin endpoints. Cognito groups are enough for "teams of one company".
- **Per-membership groups such as `payments:developer`.** This allows a different role per tenant, but users then have to choose a tenant on every request. It is the natural next step if users ever need several teams.
- **Checking the tenant in each controller.** Easy to forget in one endpoint. Scoping at the point where services are loaded cannot be skipped.

## Consequences

- A user acts for exactly one team. Changing a user's groups takes effect when they next get a token, at most 60 minutes later.
- Access tokens cannot be revoked before they expire. Revocation applies to refresh tokens, which is why access tokens live only an hour.
- Tests sign tokens with a key generated for the test run and run them through the production validators, so issuer, client, token type, expiry and signature are all exercised without a user pool.
- Grafana tenant isolation (Phase 2, observability) is still to come and needs its own test.

## Amendment (2026-12-18): user names instead of email as the username attribute

The pool first used email as its username attribute. Cognito then sets each user's `username`, the
claim in the access token, to a generated UUID, so the audit log (spec section 12) would have named
actors like `3f2a…` and Grafana logins would have been UUIDs. The pool now has short user names,
with email as a sign-in alias: users still sign in with their email address, and tokens, the audit
log and Grafana say `alice`. The change replaces the user pool; it was made before any pool held
real users.
