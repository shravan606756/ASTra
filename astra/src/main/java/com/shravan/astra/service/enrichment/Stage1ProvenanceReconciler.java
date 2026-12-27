package com.shravan.astra.service.enrichment;

import com.shravan.astra.model.enrichment.EnrichmentStatus;
import com.shravan.astra.model.enrichment.RepositoryEnrichmentState;
import com.shravan.astra.model.enrichment.Stage1Provenance;
import com.shravan.astra.repository.RepositoryEnrichmentStateStore;
import com.shravan.astra.service.indexing.RepositoryConcurrencyManager;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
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
        return reconcileAll(stateStore, luceneStore, null);
    }

    /**
     * Reconciles all repositories that have an active {@code CURRENT} generation in {@code luceneStore},
     * skipping any repository whose exclusive lock in {@code concurrencyManager} is held by concurrent work.
     *
     * @return number of repositories whose DB state was updated (reconstructed or marked {@code PROVENANCE_MISSING})
     */
    public static int reconcileAll(RepositoryEnrichmentStateStore stateStore,
                                   LuceneGenerationStore luceneStore,
                                   RepositoryConcurrencyManager concurrencyManager) {
        if (stateStore == null || luceneStore == null || !luceneStore.isSparseEnabled()) {
            return 0;
        }
        List<String> repos = luceneStore.listRepositories();
        int updatedCount = 0;
        for (String repoId : repos) {
            boolean locked = false;
            try {
                if (!needsReconciliation(repoId, stateStore, luceneStore)) {
                    continue;
                }
                if (concurrencyManager != null) {
                    if (!concurrencyManager.tryAcquire(repoId)) {
                        log.debug("Skipping provenance reconciliation for repository '{}': lock held by active indexing/enrichment",
                                repoId);
                        continue;
                    }
                    locked = true;
                }
                ReconcileResult res = reconcileRepository(repoId, stateStore, luceneStore);
                if (res.outcome() == Outcome.RECONSTRUCTED_FROM_MANIFEST
                        || res.outcome() == Outcome.PROVENANCE_MISSING
                        || res.outcome() == Outcome.INVALID_MANIFEST) {
                    updatedCount++;
                }
            } catch (Exception e) {
                log.debug("Skipping provenance reconciliation for repository '{}': {}", repoId, e.getMessage());
            } finally {
                if (locked) {
                    concurrencyManager.release(repoId);
                }
            }
        }
        return updatedCount;
    }

    private static boolean needsReconciliation(String repositoryId,
                                               RepositoryEnrichmentStateStore stateStore,
                                               LuceneGenerationStore luceneStore) {
        Optional<String> liveOpt = luceneStore.getCurrentGeneration(repositoryId);
        if (liveOpt.isEmpty() || liveOpt.get().isBlank()) {
            return false;
        }
        String liveGen = liveOpt.get().trim();
        Optional<RepositoryEnrichmentState> stateOpt = stateStore.findByRepositoryId(repositoryId);
        LuceneGenerationStore.ProvenanceLookupResult lookup = luceneStore.inspectProvenance(repositoryId, liveGen);
        if (lookup.status() == LuceneGenerationStore.ProvenanceLookupStatus.INVALID) {
            return true;
        }
        if (lookup.status() == LuceneGenerationStore.ProvenanceLookupStatus.MISSING) {
            if (stateOpt.isEmpty()) {
                return false;
            }
            RepositoryEnrichmentState existing = stateOpt.get();
            return !liveGen.equals(existing.sparseGenerationId())
                    || existing.enrichmentStatus() == EnrichmentStatus.PROVENANCE_MISSING;
        }
        // VALID manifest: only reconcile when DB row is absent, points at another generation, or is PROVENANCE_MISSING
        return stateOpt.isEmpty()
                || !liveGen.equals(stateOpt.get().sparseGenerationId())
                || stateOpt.get().enrichmentStatus() == EnrichmentStatus.PROVENANCE_MISSING;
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
                Optional<String> currentLive = luceneStore.getCurrentGeneration(repositoryId);
                if (currentLive.isEmpty() || !liveGen.equals(currentLive.get().trim())) {
                    RepositoryEnrichmentState latest = stateStore.findByRepositoryId(repositoryId).orElse(null);
                    return new ReconcileResult(Outcome.ALIGNED,
                            currentLive.map(String::trim).orElse(liveGen), latest, manifest, null);
                }
                log.info("[STAGE-1 PROVENANCE RECOVERY] Reconstructing DB state for '{}' generation '{}' from durable {}",
                        repositoryId, liveGen, LuceneGenerationStore.PROVENANCE_MANIFEST_FILE);
                boolean applied = stateStore.reconstructStage1IfStateUnchanged(
                        repositoryId, manifest, stateOpt.orElse(null));
                Optional<RepositoryEnrichmentState> refreshed = stateStore.findByRepositoryId(repositoryId);
                if (!applied) {
                    RepositoryEnrichmentState latest = refreshed.orElse(null);
                    log.debug("[STAGE-1 PROVENANCE RECOVERY] Skipped stale state write for '{}' generation '{}'; concurrent state changed",
                            repositoryId, liveGen);
                    return new ReconcileResult(
                            Outcome.ALIGNED,
                            latest != null && latest.sparseGenerationId() != null ? latest.sparseGenerationId() : liveGen,
                            latest,
                            manifest,
                            null);
                }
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
            boolean applied = stateStore.markProvenanceMissingIfStateUnchanged(
                    repositoryId, liveGen, err, stateOpt.orElse(null));
            RepositoryEnrichmentState updated = stateStore.findByRepositoryId(repositoryId).orElse(null);
            if (!applied) {
                log.debug("[STAGE-1 PROVENANCE RECOVERY] Skipped stale INVALID_MANIFEST write for '{}' generation '{}'; concurrent state changed",
                        repositoryId, liveGen);
                return new ReconcileResult(
                        Outcome.ALIGNED,
                        updated != null && updated.sparseGenerationId() != null ? updated.sparseGenerationId() : liveGen,
                        updated, null, null);
            }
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
                boolean applied = stateStore.markProvenanceMissingIfStateUnchanged(
                        repositoryId, liveGen, reason, existing);
                RepositoryEnrichmentState updated = stateStore.findByRepositoryId(repositoryId).orElse(null);
                if (!applied) {
                    log.debug("[STAGE-1 PROVENANCE RECOVERY] Skipped stale PROVENANCE_MISSING write for '{}' generation '{}'; concurrent state changed",
                            repositoryId, liveGen);
                    return new ReconcileResult(
                            Outcome.ALIGNED,
                            updated != null && updated.sparseGenerationId() != null ? updated.sparseGenerationId() : liveGen,
                            updated, null, null);
                }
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
