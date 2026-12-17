-- Why a deployment was made (Phase 2: revisions and rollback), for the deployment history and
-- the UI's timeline:
--   CREATE    the service was registered with its first revision
--   DEPLOY    a new revision, or an existing one, was deployed
--   ROLLBACK  an earlier revision was deployed again through the rollback endpoint
ALTER TABLE deployments ADD COLUMN kind VARCHAR(20) NOT NULL DEFAULT 'DEPLOY';
ALTER TABLE deployments
    ADD CONSTRAINT ck_deployments_kind CHECK (kind IN ('CREATE', 'DEPLOY', 'ROLLBACK'));

-- Each existing service's first deployment came from registering it.
UPDATE deployments
SET kind = 'CREATE'
WHERE id IN (
    SELECT DISTINCT ON (service_id) id
    FROM deployments
    ORDER BY service_id, created_at, id
);

-- New rows always state their kind.
ALTER TABLE deployments ALTER COLUMN kind DROP DEFAULT;
