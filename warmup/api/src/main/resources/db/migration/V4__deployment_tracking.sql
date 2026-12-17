-- Deployment tracking (Day 7).

-- Deployments are ordered by when they were requested; started_at stays NULL until the provider
-- accepts the change. Existing rows take their start time, or their revision's creation time.
ALTER TABLE deployments ADD COLUMN created_at TIMESTAMPTZ NULL;

UPDATE deployments d
SET created_at = COALESCE(d.started_at, r.created_at)
FROM revisions r
WHERE r.id = d.revision_id;

ALTER TABLE deployments ALTER COLUMN created_at SET NOT NULL;

DROP INDEX idx_deployments_service;
CREATE INDEX idx_deployments_service ON deployments (service_id, created_at DESC);

-- What the reconciler last saw, for the API's conditions: the error behind a DEGRADED status,
-- and how many tasks were running (NULL until first observed).
ALTER TABLE services ADD COLUMN last_error TEXT NULL;
ALTER TABLE services ADD COLUMN running_replicas INTEGER NULL;
ALTER TABLE services
    ADD CONSTRAINT ck_services_running_replicas_non_negative CHECK (running_replicas >= 0);
