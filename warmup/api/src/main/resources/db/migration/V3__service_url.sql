-- Public URL of the service, recorded by the reconciler once routing exists. The API reports it
-- without calling AWS.
ALTER TABLE services ADD COLUMN url TEXT NULL;
