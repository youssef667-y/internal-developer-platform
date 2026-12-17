-- Phase 2: authentication and multi-tenancy. Tenants are teams (spec section 9).
--
-- A tenant's name is the suffix of its Cognito group: members of the group "tenant-payments" act
-- for the tenant named "payments". The control plane registers a tenant the first time one of its
-- members signs in, so Cognito, where operators manage groups, stays the source of membership.
CREATE TABLE tenants (
    id UUID PRIMARY KEY,
    name VARCHAR(50) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_tenants_name UNIQUE (name)
);

-- The fixed development tenant of Phase 1 (local runs with authentication off).
INSERT INTO tenants (id, name, created_at)
VALUES ('00000000-0000-0000-0000-000000000001', 'dev', now());

-- Services written by older test runs against a local database may carry other tenant ids; keep
-- them, under a recognisable name, rather than fail the migration.
INSERT INTO tenants (id, name, created_at)
SELECT DISTINCT s.tenant_id, 'legacy-' || s.tenant_id::text, now()
FROM services s
WHERE NOT EXISTS (SELECT 1 FROM tenants t WHERE t.id = s.tenant_id);

ALTER TABLE services
    ADD CONSTRAINT fk_services_tenant FOREIGN KEY (tenant_id) REFERENCES tenants (id);
