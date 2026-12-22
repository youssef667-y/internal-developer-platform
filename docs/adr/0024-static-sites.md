# ADR 0024: Static sites: one CloudFront distribution per site, builds in one shared bucket

- Status: Accepted
- Date: 2026-12-22
- Phase: 3, item 3 ("Static sites: upload build output to S3, serve through CloudFront (two-origin pattern for /api/*), invalidate the cache on deploy")

## Context

Teams need to deploy frontends: the output of `npm run build`, a folder of HTML, JavaScript, CSS and assets. Spec section 6 puts them on S3 behind CloudFront, with `/api/*` going to the team's API on the same origin so the browser needs no CORS. The acceptance test: *a static frontend deployed and updated through the platform.*

The decisions to make:

1. One CloudFront distribution per site, or one shared distribution for every site?
2. Where builds are stored, and how a deploy and a rollback switch between them.
3. How a build gets to S3.
4. How `/api/*` reaches one particular service when every service sits behind the same ALB.

## Decision

### 1. One distribution per site

| | Distribution per site (chosen) | One shared distribution |
|---|---|---|
| Address | its own `https://<id>.cloudfront.net` | a path (`/sites/<name>/`) or a subdomain of a custom domain |
| SPA routing, `/api/*` | per site, plain behaviours | every app must be built for a base path; `/api/*` cannot be per site without per-path behaviours (25 per distribution) |
| Cache invalidation | the site's own, `/*` | per prefix; one team's deploy shares the distribution's invalidation limits with everyone |
| Creation time | about 5 minutes, deletion about as long (disable, then delete) | instant |
| Limits | 200 distributions per account (soft) | 25 cache behaviours, one config to edit for every change |
| Isolation | a broken site configuration affects one site | one bad update affects every site |

Without a custom domain (spec section 25), a site can only have an address of its own by having a distribution of its own, and frontends built with the usual tools expect to be served at `/`. The slow creation and deletion are what the reconciler handles anyway (`CREATING`, `DELETING`). A quota (`PLATFORM_SITES_MAX_PER_TENANT`, 3 by default) keeps distributions countable.

With a custom domain and a wildcard certificate, a shared distribution routing by `Host` through a CloudFront Function would become reasonable; that would be a later change to the provider, not to the API.

### 2. Builds are immutable, under their own prefix; a deploy switches the origin path

- One private bucket for every site (`infra/modules/sites`): `sites/<siteId>/<revisionId>/...`. Each upload is a new **revision** (`site_revisions`, numbered per site, immutable: a database trigger refuses updates).
- A site's distribution has its bucket origin's **origin path** set to the desired revision's prefix. Deploying a new build or rolling back changes that path in **one `UpdateDistribution`**, then invalidates `/*` once CloudFront reports `Deployed`. The invalidation's caller reference is `<siteId>-generation-<n>`, so a reconciler retry asks for the same invalidation instead of a new one.
- Rollback is therefore only a change of desired state: nothing is uploaded or copied, and the earlier build is exactly what was served before.
- `index.html` and other files are `Cache-Control: no-cache`; files under `assets/` are cached for a year, so they must have content-hashed names, as Vite and similar tools give them there. A hand-written site keeps its files elsewhere. The invalidation covers CloudFront's copies; browsers revalidate `index.html` anyway.
- Origin access control, signed with SigV4: the bucket is never public. Its policy lets any CloudFront distribution **of this account** read `sites/*`, since site distributions are created at runtime and their ARNs are not known to Terraform.

The site and its state follow the reconciler pattern of the other components: `generation` / `observed_generation`, a fenced lease, back-off on failures, `CREATING` → `LIVE`, `DEPLOYING` → `LIVE`, `DEGRADED` while the last change failed (the live build keeps being served), `DELETING` → `DELETED`. The distribution is found again by the marker `paas-site:<siteId>` in its comment, and is touched only if it carries the tags `managed-by=paas` and `site=<siteId>`.

### 3. Builds are uploaded through the API, as a zip

`POST /applications/{id}/sites` (multipart: `name`, optional `api`, `archive`) and `POST /sites/{id}/revisions` (`archive`). The API reads the zip before anything is stored and refuses:

- paths that could escape the site (`..`, absolute paths, backslashes, drive letters, empty segments), duplicates;
- more than 2,000 files or more than 100 MB once unpacked (checked while reading, so a small archive cannot unpack into gigabytes); uploads above 25 MB (413);
- builds without `index.html` at the root or inside a single top-level folder (`dist/`), which is then removed.

The upload to S3 happens **outside any database transaction**, through `SiteProvider.uploadRevision`, under the new revision's prefix that nothing serves yet; only then are the revision and the desired state recorded. If recording fails, the upload is removed. This is the one request-time AWS write in the API, and it goes through a provider interface like everything else (rule 2).

Pre-signed S3 uploads were rejected for now: they would let the browser write to the bucket directly, but the platform would then have to validate the files after the fact, and the archive checks above are the point.

### 4. `/api/*` reaches the service through a header rule on the ALB

A site may name one web service of its application. Its distribution has a second origin, the platform's ALB over HTTP, for `/api/*`: no caching (`CachingDisabled`), every viewer header except `Host` forwarded, and a CloudFront Function that removes the `/api` prefix (`/api/notes` reaches the service as `/notes`). The origin adds the header `X-Paas-Service-Host: <service host>`.

Every web service now gets **two listener rules** to its target group: the existing host rule (`<name>-<tenant>.<base domain>`) and one matching that header with the same value. Header rules are needed because CloudFront cannot send a custom `Host` to a custom origin. This opens no new path: the host rule already accepts the same requests from anyone who can reach the ALB.

Deleting a service that a live site uses is refused (`409 SERVICE_IN_USE`); deleting the whole application deletes its sites and services together. Until the service is routed (or once it is deleted), the site is served without `/api/*`, and the reconciler adds or removes the behaviour as the service comes and goes.

### Permissions

The control plane may write and delete only under `sites/` in the sites bucket, and read, change, invalidate or delete only distributions tagged `managed-by=paas`. CloudFront cannot condition `CreateDistribution` on tags, so the tag is enforced on `TagResource`, which creating a distribution with tags also needs; the provider never creates one without them. `TagResource` is refused on a distribution tagged otherwise, and an explicit Deny covers every CloudFront action on the platform's own front door: without it, the control plane could have relabelled the front door `managed-by=paas` and then changed it. The IAM policy simulator showed that gap before the feature was used.

## Consequences

- **Cost:** CloudFront's free tier (1 TB out and 10 million requests a month) covers sites at this scale; requests and transfer beyond it are billed per GB. Invalidations: the first 1,000 paths a month are free, and each deploy uses one (`/*`). S3 storage is a few cents a month for typical builds; every build of a site is kept until the site is deleted. A distribution costs nothing while idle.
- Creating a site takes about 5 minutes; deploying a new build or rolling back takes one to three (the configuration change propagates, then the invalidation).
- A distribution is changed by read, modify, write (`GetDistributionConfig`, then `UpdateDistribution` with its ETag). CloudFront fills in settings on creation that it then requires on every update (origin timeouts and connection attempts, `SmoothStreaming`, trusted signers), so the provider starts from the current origins and behaviours and overrides only what the platform decides, and gives a behaviour it adds explicit values for those settings. Both rules were learnt on AWS, when adding `/api/*` to a live site failed twice; the provider's tests now use a CloudFront model that refuses updates missing them.
- Deleting a site takes several minutes: CloudFront must finish disabling the distribution before it can be deleted, and only then are the builds removed.
- Sites have `*.cloudfront.net` addresses. Custom domains (ACM certificates, DNS) are future work, together with a reconsideration of the shared distribution.
- A site and the service it calls are deleted in parallel when the whole application goes; the site may answer 502 on `/api/*` for the minutes before its distribution is disabled. This is accepted for the simplicity of deleting in one step.
