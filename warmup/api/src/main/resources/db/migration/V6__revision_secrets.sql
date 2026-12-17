-- Phase 2: environment variables and secrets.
--
-- A revision references its secrets by environment variable name:
--   {"DB_PASSWORD": {"arn": "arn:aws:secretsmanager:...", "versionId": "...", "updatedAt": "..."}}
-- Only references are stored. Secret VALUES never go in this database: they are written to the
-- secret store (AWS Secrets Manager) and ECS injects them into the container at start.
-- Adding a column with a constant default does not rewrite rows, so the immutability trigger on
-- revisions does not fire.
ALTER TABLE revisions ADD COLUMN secrets JSONB NOT NULL DEFAULT '{}'::jsonb;

-- CONFIG: a new revision made by changing environment variables or secrets.
ALTER TABLE deployments DROP CONSTRAINT ck_deployments_kind;
ALTER TABLE deployments
    ADD CONSTRAINT ck_deployments_kind CHECK (kind IN ('CREATE', 'DEPLOY', 'ROLLBACK', 'CONFIG'));
