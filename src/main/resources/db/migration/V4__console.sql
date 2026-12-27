ALTER TABLE batches ADD COLUMN name TEXT;
CREATE INDEX batches_newest_idx ON batches (created_at DESC, id DESC);

ALTER TABLE jobs DROP CONSTRAINT jobs_status_check;
ALTER TABLE jobs ADD CONSTRAINT jobs_status_check
    CHECK (status IN ('PENDING', 'RUNNING', 'DONE', 'DEAD', 'CANCELLED'));
ALTER TABLE jobs ADD COLUMN finished_at TIMESTAMPTZ;   -- when it became DONE or DEAD
ALTER TABLE jobs ADD COLUMN input_tokens BIGINT;
ALTER TABLE jobs ADD COLUMN output_tokens BIGINT;

-- For the chart of finished jobs per minute, without reading the table itself.
CREATE INDEX jobs_finished_idx ON jobs (finished_at, status) WHERE finished_at IS NOT NULL;
