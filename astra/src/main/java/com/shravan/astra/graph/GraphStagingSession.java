package com.shravan.astra.graph;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fenced staging session handle for a single indexing job's code-graph generation.
 */
public final class GraphStagingSession {

    private final String repositoryId;
    private final String generationId;
    private final String jobId;
    private final String sparseGenerationId;
    private final String revision;
    private final long generationSeq;
    private final AtomicBoolean published = new AtomicBoolean(false);
    private final AtomicBoolean discarded = new AtomicBoolean(false);

    public GraphStagingSession(String repositoryId,
                               String generationId,
                               String jobId,
                               String sparseGenerationId,
                               String revision,
                               long generationSeq) {
        this.repositoryId = Objects.requireNonNull(repositoryId, "repositoryId must not be null");
        this.generationId = Objects.requireNonNull(generationId, "generationId must not be null");
        this.jobId = Objects.requireNonNull(jobId, "jobId must not be null");
        this.sparseGenerationId = sparseGenerationId;
        this.revision = revision;
        this.generationSeq = generationSeq;
    }

    public String getRepositoryId() {
        return repositoryId;
    }

    public String getGenerationId() {
        return generationId;
    }

    public String getJobId() {
        return jobId;
    }

    public String getSparseGenerationId() {
        return sparseGenerationId;
    }

    public String getRevision() {
        return revision;
    }

    public long getGenerationSeq() {
        return generationSeq;
    }

    public boolean isPublished() {
        return published.get();
    }

    public boolean isDiscarded() {
        return discarded.get();
    }

    public boolean isClosed() {
        return published.get() || discarded.get();
    }

    /** Records successful publication by the graph store. */
    public void markPublished() {
        published.set(true);
    }

    /** Records completion of staging cleanup by the graph store. */
    public void markDiscarded() {
        discarded.set(true);
    }
}
