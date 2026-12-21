package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Best-effort startup crash recovery for two-stage indexing state and staging artifacts:
 * resets abandoned {@code BUILDING} enrichment states, purges orphaned graph {@code STAGING}
 * rows, and removes leftover call-site {@code stage-*} directories.
 */
@Component
public class EnrichmentStartupRecovery {

    private static final Logger log = LoggerFactory.getLogger(EnrichmentStartupRecovery.class);

    /**
     * Summary counts of orphaned artifacts cleaned up during startup recovery.
     *
     * @param recoveredBuildingStates {@code BUILDING} enrichment state rows transitioned to {@code FAILED}
     * @param cleanedGraphSessions    abandoned {@code STAGING} code-graph sessions purged
     * @param sweptCallSiteDirs       leftover temporary {@code stage-*} call-site directories deleted
     */
    public record RecoverySummary(
            int recoveredBuildingStates,
            int cleanedGraphSessions,
            int sweptCallSiteDirs,
            int reconciledProvenanceRepos) {
        public RecoverySummary(int recoveredBuildingStates, int cleanedGraphSessions, int sweptCallSiteDirs) {
            this(recoveredBuildingStates, cleanedGraphSessions, sweptCallSiteDirs, 0);
        }
    }

    private final RepositoryEnrichmentStateStore repositoryEnrichmentStateStore;
    private final CodeGraphStore codeGraphStore;
    private final CallSiteIndexStore callSiteIndexStore;
    private final LuceneGenerationStore luceneGenerationStore;
    private final RepositoryConcurrencyManager repositoryConcurrencyManager;

    public EnrichmentStartupRecovery(
            RepositoryEnrichmentStateStore repositoryEnrichmentStateStore,
            CodeGraphStore codeGraphStore,
            CallSiteIndexStore callSiteIndexStore) {
        this(repositoryEnrichmentStateStore, codeGraphStore, callSiteIndexStore, null, null);
    }

    public EnrichmentStartupRecovery(
            RepositoryEnrichmentStateStore repositoryEnrichmentStateStore,
            CodeGraphStore codeGraphStore,
            CallSiteIndexStore callSiteIndexStore,
            LuceneGenerationStore luceneGenerationStore) {
        this(repositoryEnrichmentStateStore, codeGraphStore, callSiteIndexStore, luceneGenerationStore, null);
    }

    @Autowired
    public EnrichmentStartupRecovery(
            @Autowired(required = false) RepositoryEnrichmentStateStore repositoryEnrichmentStateStore,
            @Autowired(required = false) CodeGraphStore codeGraphStore,
            @Autowired(required = false) CallSiteIndexStore callSiteIndexStore,
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore,
            @Autowired(required = false) RepositoryConcurrencyManager repositoryConcurrencyManager) {
        this.repositoryEnrichmentStateStore = repositoryEnrichmentStateStore;
        this.codeGraphStore = codeGraphStore;
        this.callSiteIndexStore = callSiteIndexStore;
        this.luceneGenerationStore = luceneGenerationStore;
        this.repositoryConcurrencyManager = repositoryConcurrencyManager;
    }

    /**
     * Runs best-effort crash recovery once the Spring application context is ready.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        recoverOnStartup();
    }

    /**
     * Reclaims abandoned Stage 2 state rows, graph staging sessions, and orphaned call-site
     * temporary directories left behind by prior JVM crashes or hard stops.
     *
     * @return counts of recovered state rows, cleaned graph sessions, and swept call-site directories
     */
    public RecoverySummary recoverOnStartup() {
        int recoveredStates = 0;
        if (repositoryEnrichmentStateStore != null) {
            try {
                recoveredStates = repositoryEnrichmentStateStore.recoverAbandonedBuildingStates();
            } catch (Exception e) {
                log.debug("Skipping enrichment state startup recovery (database not ready): {}", e.getMessage());
            }
        }

        int cleanedGraph = 0;
        if (codeGraphStore != null) {
            try {
                cleanedGraph = codeGraphStore.cleanupAbandonedSessions(Duration.ZERO);
            } catch (Exception e) {
                log.debug("Skipping code-graph staging startup cleanup (database not ready): {}", e.getMessage());
            }
        }

        int sweptCallSites = 0;
        if (callSiteIndexStore != null) {
            try {
                sweptCallSites = callSiteIndexStore.sweepOrphanedStagingDirs();
            } catch (Exception e) {
                log.debug("Skipping call-site staging startup sweep: {}", e.getMessage());
            }
        }

        int reconciledProvenance = 0;
        if (repositoryEnrichmentStateStore != null && luceneGenerationStore != null) {
            try {
                reconciledProvenance = Stage1ProvenanceReconciler.reconcileAll(
                        repositoryEnrichmentStateStore, luceneGenerationStore, repositoryConcurrencyManager);
            } catch (Exception e) {
                log.debug("Skipping Stage 1 provenance reconciliation during startup recovery (database not ready): {}",
                        e.getMessage());
            }
        }

        if (recoveredStates > 0 || cleanedGraph > 0 || sweptCallSites > 0 || reconciledProvenance > 0) {
            log.info(
                    "[ENRICHMENT STARTUP RECOVERY] Recovered {} abandoned BUILDING state(s), reconciled {} repo provenance state(s), cleaned {} orphaned graph STAGING row(s), swept {} call-site stage dir(s)",
                    recoveredStates, reconciledProvenance, cleanedGraph, sweptCallSites);
        }
        return new RecoverySummary(recoveredStates, cleanedGraph, sweptCallSites, reconciledProvenance);
    }
}
