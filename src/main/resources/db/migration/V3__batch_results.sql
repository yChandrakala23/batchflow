-- Lets a batch's results be read page by page.
CREATE INDEX jobs_batch_page_idx ON jobs (batch_id, id);
