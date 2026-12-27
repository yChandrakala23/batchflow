package dev.batchflow.job;

import java.util.UUID;

/**
 * A claimed job. {@code fence} identifies this claim: a later claim of the same job has a higher value.
 * {@code failures} is how many attempts had failed before this one.
 */
public record Job(long id, UUID batchId, String prompt, long fence, int failures) {}
