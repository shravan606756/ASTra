package com.shravan.jcode_intelligence.dto.response;

/**
 * Response payload reporting Stage 2 structural enrichment (call sites and code graph) results.
 */
public class EnrichResponse {

    private String repositoryId;
    private String status;
    private String sparseGenerationId;
    private String callSitesGenerationId;
    private String graphGenerationId;
    private int callSiteCount;
    private int graphNodeCount;
    private int graphEdgeCount;
    private long durationMs;
    private String message;

    public EnrichResponse() {
    }

    public EnrichResponse(
            String repositoryId,
            String status,
            String sparseGenerationId,
            String callSitesGenerationId,
            String graphGenerationId,
            int callSiteCount,
            int graphNodeCount,
            int graphEdgeCount,
            long durationMs,
            String message) {
        this.repositoryId = repositoryId;
        this.status = status;
        this.sparseGenerationId = sparseGenerationId;
        this.callSitesGenerationId = callSitesGenerationId;
        this.graphGenerationId = graphGenerationId;
        this.callSiteCount = callSiteCount;
        this.graphNodeCount = graphNodeCount;
        this.graphEdgeCount = graphEdgeCount;
        this.durationMs = durationMs;
        this.message = message;
    }

    public String getRepositoryId() {
        return repositoryId;
    }

    public void setRepositoryId(String repositoryId) {
        this.repositoryId = repositoryId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getSparseGenerationId() {
        return sparseGenerationId;
    }

    public void setSparseGenerationId(String sparseGenerationId) {
        this.sparseGenerationId = sparseGenerationId;
    }

    public String getCallSitesGenerationId() {
        return callSitesGenerationId;
    }

    public void setCallSitesGenerationId(String callSitesGenerationId) {
        this.callSitesGenerationId = callSitesGenerationId;
    }

    public String getGraphGenerationId() {
        return graphGenerationId;
    }

    public void setGraphGenerationId(String graphGenerationId) {
        this.graphGenerationId = graphGenerationId;
    }

    public int getCallSiteCount() {
        return callSiteCount;
    }

    public void setCallSiteCount(int callSiteCount) {
        this.callSiteCount = callSiteCount;
    }

    public int getGraphNodeCount() {
        return graphNodeCount;
    }

    public void setGraphNodeCount(int graphNodeCount) {
        this.graphNodeCount = graphNodeCount;
    }

    public int getGraphEdgeCount() {
        return graphEdgeCount;
    }

    public void setGraphEdgeCount(int graphEdgeCount) {
        this.graphEdgeCount = graphEdgeCount;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(long durationMs) {
        this.durationMs = durationMs;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}
