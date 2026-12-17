package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Deterministic reconciler aligning {@link RepositoryEnrichmentStateStore} against
 * generation-scoped durable {@code provenance.json} manifests in {@link LuceneGenerationStore}
 * without ever copying origin metadata across generations.
 */
public final class Stage1ProvenanceReconciler {

    private static final Logger log = LoggerFactory.getLogger(Stage1ProvenanceReconciler.class);

    public enum Outcome {
        ALIGNED,
        RECONSTRUCTED_FROM_MANIFEST,
        PROVENANCE_MISSING,
        INVALID_MANIFEST,
        UNMANAGED_NO_MANIFEST,
        NO_ACTIVE_GENERATION
    }

    public record ReconcileResult(
            Outcome outcome,
            String activeSparseGenerationId,
            RepositoryEnrichmentState state,
            Stage1Provenance manifest,
            String errorMessage
    ) {
    }

    private Stage1ProvenanceReconciler() {
    }

    /**
     * Reconciles all repositories that have an active {@code CURRENT} generation in {@code luceneStore}.
     *
     * @return number of repositories whose DB state was updated (reconstructed or marked {@code PROVENANCE_MISSING})
     */
    public static int reconcileAll(RepositoryEnrichmentStateStore stateStore, LuceneGenerationStore luceneStore) {
        if (stateStore == null || luceneStore == null || !luceneStore.isSparseEnabled()) {
            return 0;
        }
        List<String> repos = luceneStore.listRepositories();
        int updatedCount = 0;
        for (String repoId : repos) {
            try {
                ReconcileResult res = reconcileRepository(repoId, stateStore, luceneStore);
                if (res.outcome() == Outcome.RECONSTRUCTED_FROM_MANIFEST
                        || res.outcome() == Outcome.PROVENANCE_MISSING
                        || res.outcome() == Outcome.INVALID_MANIFEST) {
                    updatedCount++;
                }
            } catch (Exception e) {
                log.debug("Skipping provenance reconciliation for repository '{}': {}", repoId, e.getMessage());
            }
        }
        return updatedCount;
    }

    /**
     * Reconciles a single repository using deterministic Stage 1 provenance rules:
     * <ol>
     *   <li>If {@code provenance.json} exists and is valid for the active generation {@code G_active},
     *       and DB is missing or points to a different generation (or was {@code PROVENANCE_MISSING}),
     *       reconstruct DB state strictly from {@code G_active}'s manifest.</li>
     *   <li>If no valid manifest exists for {@code G_active} and DB holds an older tracked generation {@code G_old},
     *       fail closed by marking {@code G_active} as {@code PROVENANCE_MISSING} with all origin fields null.</li>
     *   <li>If no manifest and no DB row exist, leave untouched so legacy {@code vector_store} adoption remains intact.</li>
     * </ol>
     */
    public static ReconcileResult reconcileRepository(String repositoryId,
                                                      RepositoryEnrichmentStateStore stateStore,
                                                      LuceneGenerationStore luceneStore) {
        if (stateStore == null) {
            return new ReconcileResult(Outcome.NO_ACTIVE_GENERATION, null, null, null, null);
        }
        Optional<RepositoryEnrichmentState> stateOpt = stateStore.findByRepositoryId(repositoryId);
        if (luceneStore == null) {
            return new ReconcileResult(
                    Outcome.NO_ACTIVE_GENERATION, null, stateOpt.orElse(null), null, null);
        }
        Optional<String> liveOpt = luceneStore.getCurrentGeneration(repositoryId);
        if (liveOpt.isEmpty() || liveOpt.get().isBlank()) {
            return new ReconcileResult(
                    Outcome.NO_ACTIVE_GENERATION, null, stateOpt.orElse(null), null, null);
        }
        String liveGen = liveOpt.get().trim();
        LuceneGenerationStore.ProvenanceLookupResult lookup = luceneStore.inspectProvenance(repositoryId, liveGen);

        if (lookup.status() == LuceneGenerationStore.ProvenanceLookupStatus.VALID) {
            Stage1Provenance manifest = lookup.provenance();
            boolean needsReconstruct = stateOpt.isEmpty()
                    || !liveGen.equals(stateOpt.get().sparseGenerationId())
                    || stateOpt.get().enrichmentStatus() == EnrichmentStatus.PROVENANCE_MISSING;
            if (needsReconstruct) {
                log.info("[STAGE-1 PROVENANCE RECOVERY] Reconstructing DB state for '{}' generation '{}' from durable {}",
                        repositoryId, liveGen, LuceneGenerationStore.PROVENANCE_MANIFEST_FILE);
                stateStore.recordStage1Published(repositoryId, manifest);
                Optional<RepositoryEnrichmentState> refreshed = stateStore.findByRepositoryId(repositoryId);
                RepositoryEnrichmentState effectiveState = refreshed.orElseGet(() ->
                        new RepositoryEnrichmentState(
                                repositoryId,
                                manifest.sparseGenerationId(),
                                manifest.sourceType(),
                                manifest.location(),
                                manifest.branch(),
                                manifest.commitSha(),
                                manifest.workspaceFingerprint(),
                                EnrichmentStatus.ABSENT,
                                null,
                                null,
                                null,
                                null,
                                Instant.now()));
                return new ReconcileResult(
                        Outcome.RECONSTRUCTED_FROM_MANIFEST, liveGen, effectiveState, manifest, null);
            }
            return new ReconcileResult(Outcome.ALIGNED, liveGen, stateOpt.get(), manifest, null);
        }

        if (lookup.status() == LuceneGenerationStore.ProvenanceLookupStatus.INVALID) {
            String err = lookup.errorMessage() != null
                    ? lookup.errorMessage()
                    : ("Invalid Stage 1 provenance manifest for active sparse generation '" + liveGen
                    + "'; re-index Stage 1 to restore provenance.");
            stateStore.markProvenanceMissing(repositoryId, liveGen, err);
            RepositoryEnrichmentState updated = stateStore.findByRepositoryId(repositoryId).orElse(null);
            return new ReconcileResult(Outcome.INVALID_MANIFEST, liveGen, updated, null, err);
        }

        // lookup.status() == MISSING
        if (stateOpt.isPresent()) {
            RepositoryEnrichmentState existing = stateOpt.get();
            if (!liveGen.equals(existing.sparseGenerationId())) {
                String reason = "Missing durable Stage 1 provenance manifest for active sparse generation '"
                        + liveGen + "' (cannot inherit origin from prior generation '"
                        + existing.sparseGenerationId() + "'). Re-index Stage 1 to restore source provenance.";
                log.warn("[STAGE-1 PROVENANCE MISSING] repo='{}' activeSparseGen='{}' priorDbSparseGen='{}': failing closed without copying prior origin",
                        repositoryId, liveGen, existing.sparseGenerationId());
                stateStore.markProvenanceMissing(repositoryId, liveGen, reason);
                RepositoryEnrichmentState updated = stateStore.findByRepositoryId(repositoryId).orElse(null);
                return new ReconcileResult(Outcome.PROVENANCE_MISSING, liveGen, updated, null, reason);
            }
            if (existing.enrichmentStatus() == EnrichmentStatus.PROVENANCE_MISSING) {
                String reason = (existing.lastError() != null && !existing.lastError().isBlank())
                        ? existing.lastError()
                        : ("Stage 1 provenance is missing for active sparse generation '" + liveGen
                        + "'. Re-index Stage 1 to restore source provenance.");
                return new ReconcileResult(Outcome.PROVENANCE_MISSING, liveGen, existing, null, reason);
            }
            return new ReconcileResult(Outcome.ALIGNED, liveGen, existing, null, null);
        }

        return new ReconcileResult(Outcome.UNMANAGED_NO_MANIFEST, liveGen, null, null, null);
    }
}
