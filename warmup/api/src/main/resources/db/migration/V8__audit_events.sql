-- Spec section 12: an audit log of every action the platform takes.
--
-- Users' changes are written in the same transaction as the change itself, so neither exists
-- without the other; the reconciler writes what it concluded in AWS (a deployment's outcome, a
-- drift correction, a deletion). Details never hold secret or environment values, only names.
--
-- Rows are only ever added. The trigger below makes that a property of the database rather than
-- a convention of the code: an UPDATE or DELETE fails, whoever sends it.
CREATE TABLE audit_events (
    id UUID PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL REFERENCES tenants (id),
    actor VARCHAR(128) NOT NULL,
    action VARCHAR(64) NOT NULL,
    service_id UUID REFERENCES services (id),
    details JSONB NOT NULL DEFAULT '{}'::jsonb
);

CREATE INDEX ix_audit_events_tenant_time ON audit_events (tenant_id, occurred_at DESC);
CREATE INDEX ix_audit_events_service_time ON audit_events (service_id, occurred_at DESC)
    WHERE service_id IS NOT NULL;

CREATE FUNCTION audit_events_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'audit_events is append-only (% refused)', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER audit_events_append_only
    BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION audit_events_append_only();

CREATE TRIGGER audit_events_no_truncate
    BEFORE TRUNCATE ON audit_events
    FOR EACH STATEMENT EXECUTE FUNCTION audit_events_append_only();
