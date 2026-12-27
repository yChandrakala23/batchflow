CREATE TABLE batches (
    id         UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE jobs (
    id          BIGSERIAL PRIMARY KEY,
    batch_id    UUID        NOT NULL REFERENCES batches (id),
    prompt      TEXT        NOT NULL,
    status      TEXT        NOT NULL DEFAULT 'PENDING'
                CHECK (status IN ('PENDING', 'RUNNING', 'DONE', 'DEAD')),
    run_at      TIMESTAMPTZ NOT NULL DEFAULT now(),  -- not claimable before this time
    lease_until TIMESTAMPTZ,                         -- set while a worker owns the job
    fence       BIGINT      NOT NULL DEFAULT 0,      -- goes up on every claim
    failures    INT         NOT NULL DEFAULT 0,
    result      TEXT
);

-- Partial: finished jobs are not in the index, so claims stay fast as the table grows.
CREATE INDEX jobs_claimable_idx ON jobs (run_at, id) WHERE status = 'PENDING';
CREATE INDEX jobs_batch_idx ON jobs (batch_id, status);
