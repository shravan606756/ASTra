package com.shravan.jcode_intelligence.service.evaluation.ablation;

import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore.GenerationIdentity;
import org.springframework.stereotype.Component;
import java.util.Objects;

/**
 * Immutable snapshot of live sparse, call-site, and code-graph generation identifiers and commit
 * provenance captured to ensure reproducible ablation runs.
 */
public record GenerationPin(String repositoryId, String commitSha, String sparseGenerationId,
                            String callSitesGenerationId, String graphGenerationId, String enrichmentStatus) {
    public void assertSame(GenerationPin observed) {
        if (!equals(observed)) throw new IllegalStateException("Generation changed during ablation: "
                + this + " -> " + observed);
    }

    @Component
    public record Reader(RepositoryEnrichmentStateStore states, LuceneGenerationStore sparse,
                         CallSiteIndexStore calls, CodeGraphStore graph) {
        /**
         * Captures and cross-validates the active sparse, call-site, and code-graph generations for
         * {@code repo}, throwing if stores disagree or enrichment is unavailable.
         */
        public GenerationPin capture(String repo) {
            var state = states.findByRepositoryId(repo).orElseThrow(() -> new IllegalStateException("Missing enrichment state"));
            var active = sparse.readActiveProvenance(repo)
                    .map(p -> new GenerationIdentity(p.sparseGenerationId(), p.commitSha()))
                    .or(() -> sparse.readActiveLegacyIdentity(repo))
                    .orElseThrow(() -> new IllegalStateException(
                            "Missing sparse provenance.json and active generation.properties for " + repo));
            var call = calls.inspectRepository(repo);
            var graphRecord = graph.getActiveGeneration(repo).orElseThrow(() -> new IllegalStateException("Missing graph"));
            String id = active.generationId();
            String revision = active.revision();
            if (!call.isReady() || !graphRecord.coherent() || id == null || id.isBlank()
                    || revision == null || revision.isBlank()
                    || !id.equals(state.sparseGenerationId()) || !id.equals(call.sparseGenerationId())
                    || !id.equals(graphRecord.sparseGenerationId())
                    || !Objects.equals(call.generationId(), state.callSitesGenerationId())
                    || !Objects.equals(graphRecord.generationId(), state.graphGenerationId())
                    || !revision.equals(state.commitSha())
                    || !revision.equals(call.revision())
                    || !revision.equals(graphRecord.revision())) {
                throw new IllegalStateException("Incoherent sparse, call-site or graph publication for " + repo);
            }
            String status = states.getEffectiveStatus(repo, id).name();
            if (!status.equals("READY") && !status.equals("DEGRADED"))
                throw new IllegalStateException("Unavailable enrichment: " + status);
            return new GenerationPin(repo, state.commitSha(), id, call.generationId(), graphRecord.generationId(), status);
        }
    }
}
