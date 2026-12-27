ALTER TABLE jobs ADD COLUMN last_error TEXT;

-- Finding expired leases must not scan finished jobs.
CREATE INDEX jobs_lease_idx ON jobs (lease_until) WHERE status = 'RUNNING';

ALTER TABLE batches ADD COLUMN idempotency_key TEXT UNIQUE;
ALTER TABLE batches ADD COLUMN request_hash TEXT;
