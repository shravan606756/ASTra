package com.shravan.jcode_intelligence.controller;

import com.shravan.jcode_intelligence.dto.request.EnrichRequest;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Path;

/**
 * REST endpoint for on-demand Stage 2 structural enrichment (call sites and code graph)
 * on top of an already-published Stage 1 repository index.
 */
@RestController
@RequestMapping("/api/v1/repositories")
public class EnrichmentController {

    private final StructuralEnrichmentService structuralEnrichmentService;

    /**
     * Constructs the enrichment REST controller.
     *
     * @param structuralEnrichmentService orchestrator executing Stage 2 call-site and code-graph enrichment
     */
    public EnrichmentController(StructuralEnrichmentService structuralEnrichmentService) {
        this.structuralEnrichmentService = structuralEnrichmentService;
    }

    /**
     * Executes Stage 2 structural enrichment (call sites and code graph) against the repository's
     * active Stage 1 sparse generation without re-embedding vectors.
     *
     * @param repositoryId target repository identifier
     * @param request      optional request payload specifying an override {@code projectPath}
     * @return summary of the completed Stage 2 enrichment ({@code READY} or {@code DEGRADED})
     */
    @PostMapping("/{repositoryId}/enrich")
    public ResponseEntity<EnrichResponse> enrichRepository(
            @PathVariable("repositoryId") String repositoryId,
            @RequestBody(required = false) EnrichRequest request) {
        String safeRepoId = LuceneGenerationStore.validateRepositoryId(repositoryId);
        Path overridePath = (request != null && request.getProjectPath() != null && !request.getProjectPath().isBlank())
                ? Path.of(request.getProjectPath().trim())
                : null;
        EnrichResponse response = structuralEnrichmentService.enrich(safeRepoId, overridePath);
        return ResponseEntity.ok(response);
    }
}
