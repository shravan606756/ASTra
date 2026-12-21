package com.shravan.jcode_intelligence.dto.request;

/**
 * Request body for triggering Stage 2 structural enrichment on an already-indexed repository.
 */
public class EnrichRequest {

    /**
     * Optional local directory path override (used when the repository's original path moved or was overridden).
     */
    private String projectPath;

    public EnrichRequest() {
    }

    public EnrichRequest(String projectPath) {
        this.projectPath = projectPath;
    }

    public String getProjectPath() {
        return projectPath;
    }

    public void setProjectPath(String projectPath) {
        this.projectPath = projectPath;
    }
}
