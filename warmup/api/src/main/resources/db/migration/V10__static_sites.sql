-- Phase 3, item 3: static sites (ADR 0024). A team uploads a build (a zip of index.html and its
-- assets); the platform stores it in S3 under a prefix of its own and serves it through a CloudFront
-- distribution of the site's own, with /api/* going to one of the application's web services.

-- A static site of an application.
--   api_service_id        the web service /api/* goes to, if any (its host travels in a header the
--                         ALB routes on)
--   desired_revision_id   the build that should be served
--   live_revision_id      the build CloudFront serves, once a switch has finished
--   generation            raised by every change of what should be served (a new build, a
--                         rollback); observed_generation is the last one completely rolled out,
--                         cache invalidation included
--   distribution_id, domain_name   what the reconciler created, recorded for display and lookup
-- The lease columns work as on services (V2).
CREATE TABLE sites (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES tenants (id),
    application_id UUID NOT NULL REFERENCES applications (id),
    name VARCHAR(100) NOT NULL,
    api_service_id UUID NULL REFERENCES services (id),
    status VARCHAR(30) NOT NULL,
    desired_revision_id UUID NULL,
    live_revision_id UUID NULL,
    generation BIGINT NOT NULL DEFAULT 1,
    observed_generation BIGINT NOT NULL DEFAULT 0,
    distribution_id VARCHAR(64) NULL,
    domain_name VARCHAR(255) NULL,
    last_error TEXT NULL,
    locked_until TIMESTAMPTZ NULL,
    lease_token UUID NULL,
    reconcile_attempts INTEGER NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_sites_status CHECK (status IN ('CREATING', 'DEPLOYING', 'LIVE', 'DEGRADED', 'DELETING', 'DELETED')),
    CONSTRAINT ck_sites_reconcile_attempts_non_negative CHECK (reconcile_attempts >= 0),
    CONSTRAINT ck_sites_generations CHECK (observed_generation <= generation)
);

-- Names are per application, like add-ons; a deleted site's name can be used again.
CREATE UNIQUE INDEX uq_sites_application_name ON sites (application_id, name) WHERE status <> 'DELETED';
CREATE INDEX idx_sites_reconciliation ON sites (status, locked_until);
CREATE INDEX idx_sites_api_service ON sites (api_service_id) WHERE api_service_id IS NOT NULL;

-- One uploaded build. Its files live in S3 under sites/{site_id}/{id}/ and are never changed, so
-- a rollback only points the distribution back at an older prefix.
CREATE TABLE site_revisions (
    id UUID PRIMARY KEY,
    site_id UUID NOT NULL REFERENCES sites (id),
    number INTEGER NOT NULL,
    file_count INTEGER NOT NULL,
    total_bytes BIGINT NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_site_revisions_number UNIQUE (site_id, number),
    CONSTRAINT ck_site_revisions_number_positive CHECK (number > 0),
    CONSTRAINT ck_site_revisions_files CHECK (file_count > 0 AND total_bytes >= 0)
);

-- Immutable, like service revisions.
CREATE TRIGGER site_revisions_are_immutable
    BEFORE UPDATE ON site_revisions
    FOR EACH ROW
    EXECUTE FUNCTION prevent_revision_update();

ALTER TABLE sites ADD CONSTRAINT fk_sites_desired_revision FOREIGN KEY (desired_revision_id) REFERENCES site_revisions (id);
ALTER TABLE sites ADD CONSTRAINT fk_sites_live_revision FOREIGN KEY (live_revision_id) REFERENCES site_revisions (id);

-- Audit events can now be about a site.
ALTER TABLE audit_events ADD COLUMN site_id UUID NULL REFERENCES sites (id);
