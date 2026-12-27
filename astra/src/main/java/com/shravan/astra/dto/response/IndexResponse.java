package com.shravan.astra.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response payload returned by repository indexing endpoints carrying Stage 1 chunk counts
 * and optional inline Stage 2 structural enrichment outcomes.
 */
public class IndexResponse {

    private String status;
    private String message;
    private int indexedChunksCount;
    @Schema(types = {"string", "null"})
    private String repositoryId;
    @Schema(types = {"string", "null"}, description = "Outcome of the graph step, separate from indexing.", example = "SKIPPED")
    private String enrichmentStatus;
    @Schema(types = {"string", "null"})
    private String enrichmentMessage;

    /** Default constructor for JSON serialization. */
    public IndexResponse() {
    }

    /** Constructs a Stage 1 indexing response without Stage 2 enrichment status. */
    public IndexResponse(String status, String message, int indexedChunksCount, String repositoryId) {
        this(status, message, indexedChunksCount, repositoryId, null, null);
    }

    /** Constructs an indexing response including optional inline Stage 2 enrichment results. */
    public IndexResponse(
            String status,
            String message,
            int indexedChunksCount,
            String repositoryId,
            String enrichmentStatus,
            String enrichmentMessage) {
        this.status = status;
        this.message = message;
        this.indexedChunksCount = indexedChunksCount;
        this.repositoryId = repositoryId;
        this.enrichmentStatus = enrichmentStatus;
        this.enrichmentMessage = enrichmentMessage;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public int getIndexedChunksCount() {
        return indexedChunksCount;
    }

    public void setIndexedChunksCount(int indexedChunksCount) {
        this.indexedChunksCount = indexedChunksCount;
    }

    public String getRepositoryId() {
        return repositoryId;
    }

    public void setRepositoryId(String repositoryId) {
        this.repositoryId = repositoryId;
    }

    public String getEnrichmentStatus() {
        return enrichmentStatus;
    }

    public void setEnrichmentStatus(String enrichmentStatus) {
        this.enrichmentStatus = enrichmentStatus;
    }

    public String getEnrichmentMessage() {
        return enrichmentMessage;
    }

    public void setEnrichmentMessage(String enrichmentMessage) {
        this.enrichmentMessage = enrichmentMessage;
    }
}

