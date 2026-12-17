CREATE TABLE services (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    application_id UUID NULL,
    name VARCHAR(100) NOT NULL,
    type VARCHAR(50) NOT NULL DEFAULT 'web-service',
    status VARCHAR(30) NOT NULL DEFAULT 'PENDING',
    desired_revision_id UUID NULL,
    replicas INTEGER NOT NULL DEFAULT 1,
    generation BIGINT NOT NULL DEFAULT 1,
    observed_generation BIGINT NOT NULL DEFAULT 0,
    locked_until TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_services_tenant_name UNIQUE (tenant_id, name),
    CONSTRAINT ck_services_replicas_positive CHECK (replicas > 0),
    CONSTRAINT ck_services_generation_non_negative CHECK (generation >= 0),
    CONSTRAINT ck_services_observed_generation_non_negative CHECK (observed_generation >= 0)
);

CREATE TABLE revisions (
    id UUID PRIMARY KEY,
    service_id UUID NOT NULL REFERENCES services(id),
    number INTEGER NOT NULL,
    image TEXT NOT NULL,
    cpu INTEGER NOT NULL,
    memory INTEGER NOT NULL,
    port INTEGER NOT NULL,
    health_check_path VARCHAR(255) NOT NULL DEFAULT '/',
    env JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_revisions_service_number UNIQUE (service_id, number),
    CONSTRAINT ck_revisions_cpu_positive CHECK (cpu > 0),
    CONSTRAINT ck_revisions_memory_positive CHECK (memory > 0),
    CONSTRAINT ck_revisions_port_valid CHECK (port BETWEEN 1 AND 65535)
);

ALTER TABLE services
    ADD CONSTRAINT fk_services_desired_revision
    FOREIGN KEY (desired_revision_id) REFERENCES revisions(id);

CREATE TABLE deployments (
    id UUID PRIMARY KEY,
    service_id UUID NOT NULL REFERENCES services(id),
    revision_id UUID NOT NULL REFERENCES revisions(id),
    status VARCHAR(30) NOT NULL,
    started_at TIMESTAMPTZ NULL,
    finished_at TIMESTAMPTZ NULL,
    error TEXT NULL
);

CREATE INDEX idx_services_reconciliation
    ON services (observed_generation, generation, locked_until);

CREATE INDEX idx_services_tenant
    ON services (tenant_id);

CREATE INDEX idx_revisions_service
    ON revisions (service_id, number DESC);

CREATE INDEX idx_deployments_service
    ON deployments (service_id, started_at DESC);

CREATE OR REPLACE FUNCTION prevent_revision_update()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'revisions are immutable';
END;
$$;

CREATE TRIGGER revisions_are_immutable
    BEFORE UPDATE ON revisions
    FOR EACH ROW
    EXECUTE FUNCTION prevent_revision_update();
