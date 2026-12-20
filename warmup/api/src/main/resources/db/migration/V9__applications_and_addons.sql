-- Phase 3, item 1: applications, the managed Postgres add-on, and the "needs" edges from a
-- service's revisions to add-ons (ADR 0021).

-- An application groups the components of one product: web services (rows of services, through
-- services.application_id, which V1 already had for this) and add-ons. Its readiness is derived
-- from its components on read, never stored.
CREATE TABLE applications (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES tenants (id),
    name VARCHAR(100) NOT NULL,
    status VARCHAR(30) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_applications_status CHECK (status IN ('ACTIVE', 'DELETING', 'DELETED'))
);

-- The name of a deleted application can be used again.
CREATE UNIQUE INDEX uq_applications_tenant_name ON applications (tenant_id, name) WHERE status <> 'DELETED';

ALTER TABLE services
    ADD CONSTRAINT fk_services_application FOREIGN KEY (application_id) REFERENCES applications (id);
CREATE INDEX idx_services_application ON services (application_id) WHERE application_id IS NOT NULL;

-- A managed add-on (type postgres: one RDS instance each). The reconciler records references to
-- what it created, never a credential: the password lives only in Secrets Manager (rule 13).
--   endpoint                   host:port, once the database is available
--   connection_secret_ref      the Secrets Manager secret holding the connection string
--   client_security_group_ref  the security group a service must carry to reach the database
--   available_at               the first time the database was available; after that a missing
--                              instance is lost data, reported and never silently recreated
--   final_snapshot_name        chosen when deletion is requested, so retries reuse it
-- The lease columns work as on services (V2).
CREATE TABLE addons (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES tenants (id),
    application_id UUID NOT NULL REFERENCES applications (id),
    name VARCHAR(100) NOT NULL,
    type VARCHAR(30) NOT NULL,
    plan VARCHAR(30) NOT NULL,
    status VARCHAR(30) NOT NULL,
    endpoint VARCHAR(255) NULL,
    connection_secret_ref TEXT NULL,
    client_security_group_ref VARCHAR(255) NULL,
    available_at TIMESTAMPTZ NULL,
    final_snapshot_name VARCHAR(255) NULL,
    last_error TEXT NULL,
    locked_until TIMESTAMPTZ NULL,
    lease_token UUID NULL,
    reconcile_attempts INTEGER NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_addons_type CHECK (type IN ('postgres')),
    CONSTRAINT ck_addons_status CHECK (status IN ('CREATING', 'AVAILABLE', 'DEGRADED', 'DELETING', 'DELETED')),
    CONSTRAINT ck_addons_reconcile_attempts_non_negative CHECK (reconcile_attempts >= 0),
    CONSTRAINT ck_addons_deleting_has_snapshot CHECK (status NOT IN ('DELETING', 'DELETED') OR final_snapshot_name IS NOT NULL)
);

-- Names are per application, as services refer to them ("needs": [{"addon": "db"}]): two
-- applications can each have a "db". AWS names add part of the id, so they never collide.
CREATE UNIQUE INDEX uq_addons_application_name ON addons (application_id, name) WHERE status <> 'DELETED';
CREATE INDEX idx_addons_reconciliation ON addons (status, locked_until);

-- The "needs" edges. A revision is the complete configuration a service runs with, so the
-- databases it talks to are part of it, and a rollback goes back to them too. env_name is the
-- variable the connection string is injected as (DATABASE_URL by default).
CREATE TABLE revision_addons (
    revision_id UUID NOT NULL REFERENCES revisions (id),
    env_name VARCHAR(255) NOT NULL,
    addon_id UUID NOT NULL REFERENCES addons (id),
    CONSTRAINT pk_revision_addons PRIMARY KEY (revision_id, env_name)
);

CREATE INDEX idx_revision_addons_addon ON revision_addons (addon_id);

-- Immutable, like the revision they belong to.
CREATE TRIGGER revision_addons_are_immutable
    BEFORE UPDATE ON revision_addons
    FOR EACH ROW
    EXECUTE FUNCTION prevent_revision_update();

-- Audit events can now be about an application or an add-on. Adding nullable columns does not
-- touch existing rows, so the append-only trigger does not fire.
ALTER TABLE audit_events ADD COLUMN application_id UUID NULL REFERENCES applications (id);
ALTER TABLE audit_events ADD COLUMN addon_id UUID NULL REFERENCES addons (id);
CREATE INDEX ix_audit_events_application_time ON audit_events (application_id, occurred_at DESC)
    WHERE application_id IS NOT NULL;
