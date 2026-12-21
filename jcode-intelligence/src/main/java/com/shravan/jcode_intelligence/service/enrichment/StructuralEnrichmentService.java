package com.shravan.jcode_intelligence.service.enrichment;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.resolution.TypeSolver;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.enrichment.Stage1ProvenanceReconciler;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import com.shravan.jcode_intelligence.exception.EnrichmentGenerationFenceException;
import com.shravan.jcode_intelligence.exception.EnrichmentNotIndexedException;
import com.shravan.jcode_intelligence.exception.EnrichmentParityException;
import com.shravan.jcode_intelligence.exception.EnrichmentSourceException;
import com.shravan.jcode_intelligence.exception.IndexingConflictException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentAttemptStatus;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.TypeSolverSupport;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Unified Stage 2 structural enrichment orchestrator building {@link CallSiteIndexStore}
 * and {@link CodeGraphService} generations directly against an already-published Stage 1
 * {@code sparseGenerationId} without re-embedding vectors or modifying Stage 1 stores.
 */
@Service
public class StructuralEnrichmentService {

    private static final Logger log = LoggerFactory.getLogger(StructuralEnrichmentService.class);
    public static final int DEFAULT_WRITER_QUEUE_CAPACITY = 96;
    private static final int MAX_DIAGNOSTIC_NOTES = 10;

    private static final FileExtractionPayload POISON = new FileExtractionPayload(null, null, true);

    private record FileExtractionPayload(
            List<CallSiteRecord> callSites,
            CodeGraphExtractor.FileObservations graphObs,
            boolean poison) {
    }

    private record WorkerExtractionBundle(
            CallSiteExtractor.ExtractionContext callSiteCtx,
            CodeGraphExtractor.ExtractionContext graphCtx,
            JavaParser javaParser) {
    }

    private record ResolvedWorkspace(
            Path workspaceRoot,
            Path tempCloneDir,
            String revision) {
    }

    private final RepositoryConcurrencyManager concurrencyManager;
    private final RepositoryEnrichmentStateStore enrichmentStateStore;
    private final LuceneGenerationStore luceneGenerationStore;
    private final Stage1ChunkHydrator stage1ChunkHydrator;
    private final CallSiteExtractor callSiteExtractor;
    private final CallSiteIndexStore callSiteIndexStore;
    private final CodeGraphExtractor codeGraphExtractor;
    private final CodeGraphService codeGraphService;
    private final GitService gitService;
    private final JavaSourceDiscovery javaSourceDiscovery;
    private final JdbcTemplate jdbcTemplate;
    private final String vectorTableName;

    private volatile int workerCount = TypeSolverSupport.DEFAULT_MAX_WORKERS;
    private volatile int writerQueueCapacity = DEFAULT_WRITER_QUEUE_CAPACITY;

    public StructuralEnrichmentService(
            RepositoryConcurrencyManager concurrencyManager,
            RepositoryEnrichmentStateStore enrichmentStateStore,
            LuceneGenerationStore luceneGenerationStore,
            Stage1ChunkHydrator stage1ChunkHydrator,
            CallSiteExtractor callSiteExtractor,
            CallSiteIndexStore callSiteIndexStore,
            CodeGraphExtractor codeGraphExtractor,
            CodeGraphService codeGraphService,
            GitService gitService,
            JavaSourceDiscovery javaSourceDiscovery) {
        this(concurrencyManager, enrichmentStateStore, luceneGenerationStore, stage1ChunkHydrator,
                callSiteExtractor, callSiteIndexStore, codeGraphExtractor, codeGraphService,
                gitService, javaSourceDiscovery, null, null);
    }

    @Autowired
    public StructuralEnrichmentService(
            RepositoryConcurrencyManager concurrencyManager,
            RepositoryEnrichmentStateStore enrichmentStateStore,
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore,
            @Autowired(required = false) Stage1ChunkHydrator stage1ChunkHydrator,
            @Autowired(required = false) CallSiteExtractor callSiteExtractor,
            @Autowired(required = false) CallSiteIndexStore callSiteIndexStore,
            @Autowired(required = false) CodeGraphExtractor codeGraphExtractor,
            @Autowired(required = false) CodeGraphService codeGraphService,
            @Autowired(required = false) GitService gitService,
            @Autowired(required = false) JavaSourceDiscovery javaSourceDiscovery,
            @Autowired(required = false) JdbcTemplate jdbcTemplate,
            @Autowired(required = false) EmbeddingQueueConfig embeddingQueueConfig) {
        this.concurrencyManager = concurrencyManager != null ? concurrencyManager : new RepositoryConcurrencyManager();
        this.enrichmentStateStore = Objects.requireNonNull(enrichmentStateStore,
                "RepositoryEnrichmentStateStore must not be null");
        this.luceneGenerationStore = luceneGenerationStore;
        this.stage1ChunkHydrator = stage1ChunkHydrator;
        this.callSiteExtractor = callSiteExtractor != null ? callSiteExtractor : new CallSiteExtractor();
        this.callSiteIndexStore = callSiteIndexStore;
        this.codeGraphExtractor = codeGraphExtractor != null ? codeGraphExtractor : new CodeGraphExtractor();
        this.codeGraphService = codeGraphService;
        this.gitService = gitService;
        this.javaSourceDiscovery = javaSourceDiscovery != null ? javaSourceDiscovery : new JavaSourceDiscovery();
        this.jdbcTemplate = jdbcTemplate;
        EmbeddingQueueConfig effectiveCfg = embeddingQueueConfig != null ? embeddingQueueConfig : new EmbeddingQueueConfig();
        this.vectorTableName = effectiveCfg.getQualifiedTableName();
    }

    /**
     * Sets the bounded worker thread count for Stage 2 single-parse extraction.
     *
     * @param workerCount desired worker count (minimum {@code 1})
     */
    @Value("${astra.enrichment.worker-count:4}")
    public void setWorkerCount(int workerCount) {
        this.workerCount = Math.max(1, workerCount);
    }

    /**
     * Sets the bounded blocking queue capacity between extraction workers and the single writer thread.
     *
     * @param writerQueueCapacity queue capacity (bounds unbuffered heap retention)
     */
    @Value("${astra.enrichment.writer-queue-capacity:96}")
    public void setWriterQueueCapacity(int writerQueueCapacity) {
        this.writerQueueCapacity = Math.max(1, writerQueueCapacity);
    }

    /**
     * Runs Stage 2 structural enrichment using the repository's persisted Stage 1 source origin.
     *
     * @param repositoryId target repository identifier
     * @return summary of published Stage 2 generations and counts
     */
    public EnrichResponse enrich(String repositoryId) {
        return enrich(repositoryId, null);
    }

    /**
     * Runs Stage 2 structural enrichment using an explicit workspace directory (for example, an
     * active temporary Git clone prior to cleanup or a moved local directory).
     *
     * @param repositoryId        target repository identifier
     * @param overrideProjectPath workspace directory containing the exact indexed source tree
     * @return summary of published Stage 2 generations and counts
     */
    public EnrichResponse enrichWithWorkspace(String repositoryId, Path overrideProjectPath) {
        return enrich(repositoryId, overrideProjectPath, null);
    }

    /**
     * Runs Stage 2 structural enrichment using an explicit workspace directory, fencing execution
     * against a specific expected Stage 1 {@code sparseGenerationId}.
     *
     * @param repositoryId               target repository identifier
     * @param overrideProjectPath        workspace directory containing the exact indexed source tree
     * @param expectedSparseGenerationId Stage 1 sparse generation expected to still be live
     * @return summary of published Stage 2 generations and counts
     */
    public EnrichResponse enrichWithWorkspace(String repositoryId,
                                              Path overrideProjectPath,
                                              String expectedSparseGenerationId) {
        return enrich(repositoryId, overrideProjectPath, expectedSparseGenerationId);
    }

    /**
     * Executes bounded, generation-fenced Stage 2 enrichment (call-site index and code graph)
     * against the live Stage 1 sparse generation.
     *
     * @param repositoryId        target repository identifier
     * @param overrideProjectPath optional workspace path override; {@code null} uses stored Stage 1 provenance
     * @return summary of published Stage 2 generations ({@code READY} or {@code DEGRADED})
     */
    public EnrichResponse enrich(String repositoryId, Path overrideProjectPath) {
        return enrich(repositoryId, overrideProjectPath, null);
    }

    /**
     * Executes bounded, generation-fenced Stage 2 enrichment (call-site index and code graph)
     * against the live Stage 1 sparse generation, failing fast before mutating state if the live
     * generation has already advanced past {@code expectedSparseGenerationId}.
     *
     * @param repositoryId               target repository identifier
     * @param overrideProjectPath        optional workspace path override; {@code null} uses stored Stage 1 provenance
     * @param expectedSparseGenerationId optional expected live sparse generation ID from inline Stage 1 handoff
     * @return summary of published Stage 2 generations ({@code READY} or {@code DEGRADED})
     */
    public EnrichResponse enrich(String repositoryId,
                                 Path overrideProjectPath,
                                 String expectedSparseGenerationId) {
        String safeRepoId = LuceneGenerationStore.validateRepositoryId(repositoryId);
        long startTime = System.currentTimeMillis();

        concurrencyManager.acquireOrThrow(safeRepoId);
        long acquireMs = System.currentTimeMillis() - startTime;
        long hydrateMs = 0L;
        long extractMs = 0L;
        long publishMs = 0L;
        Path tempCloneDir = null;
        String targetSparseGenId = null;
        boolean buildingMarked = false;
        String buildingAttemptToken = null;
        boolean recordFailureOnError = false;
        CallSiteIndexStore.StagingSession callSiteSession = null;
        CodeGraphService.Stage2GraphSession graphSession = null;

        try {
            Optional<RepositoryEnrichmentState> stateOpt = enrichmentStateStore.findByRepositoryId(safeRepoId);
            String liveLuceneGen = resolveLuceneGenerationIfPresent(safeRepoId);
            final boolean hadLiveLuceneGen = (liveLuceneGen != null);
            final String expectedSparseGen = trimToNull(expectedSparseGenerationId);
            boolean adoptedLegacyPgVector = false;
            boolean legacyVectorGeneration = false;
            Stage1Provenance reconciledManifest = null;

            if (hadLiveLuceneGen) {
                targetSparseGenId = liveLuceneGen;
                if (expectedSparseGen != null && !expectedSparseGen.equals(targetSparseGenId)) {
                    throw new EnrichmentGenerationFenceException(
                            "Stage 1 sparse generation for repository '" + safeRepoId + "' advanced from '"
                                    + expectedSparseGen + "' to '" + targetSparseGenId
                                    + "' before Stage 2 enrichment could start; leaving newer generation untouched");
                }

                Stage1ProvenanceReconciler.ReconcileResult reconciled =
                        Stage1ProvenanceReconciler.reconcileRepository(
                                safeRepoId, enrichmentStateStore, luceneGenerationStore);
                reconciledManifest = reconciled.manifest();
                switch (reconciled.outcome()) {
                    case RECONSTRUCTED_FROM_MANIFEST, ALIGNED ->
                            stateOpt = Optional.ofNullable(reconciled.state());
                    case INVALID_MANIFEST, PROVENANCE_MISSING ->
                            throw new EnrichmentSourceException(reconciled.errorMessage());
                    case UNMANAGED_NO_MANIFEST -> {
                        int legacyCount = countLegacyVectorStoreChunks(safeRepoId);
                        if (legacyCount > 0) {
                            stateOpt = adoptLegacyPgVectorRepository(
                                    safeRepoId, targetSparseGenId, overrideProjectPath, expectedSparseGen);
                            adoptedLegacyPgVector = true;
                            legacyVectorGeneration = true;
                        } else {
                            throw new EnrichmentSourceException(
                                    "Stage 1 source provenance manifest is missing for repository '" + safeRepoId
                                            + "' sparse generation '" + targetSparseGenId
                                            + "'. Re-index Stage 1 to restore source provenance.");
                        }
                    }
                    case NO_ACTIVE_GENERATION -> throw new EnrichmentNotIndexedException(
                            "Repository '" + safeRepoId + "' has no active Stage 1 sparse generation.");
                }
            } else if (stateOpt.isEmpty()) {
                int legacyCount = countLegacyVectorStoreChunks(safeRepoId);
                if (legacyCount <= 0) {
                    throw new EnrichmentNotIndexedException(
                            "Repository '" + safeRepoId + "' has no active Stage 1 sparse generation.");
                }
                String detectedGenId = findLegacyVectorGenerationId(safeRepoId);
                targetSparseGenId = (detectedGenId != null)
                        ? detectedGenId
                        : (Stage1ChunkHydrator.LEGACY_PGVECTOR_GEN_PREFIX + safeRepoId);
                if (expectedSparseGen != null && !expectedSparseGen.equals(targetSparseGenId)) {
                    throw new EnrichmentGenerationFenceException(
                            "Stage 1 sparse generation for repository '" + safeRepoId + "' is '" + targetSparseGenId
                                    + "' rather than expected '" + expectedSparseGen
                                    + "'; aborting legacy adoption.");
                }
                if (overrideProjectPath == null
                        || !Files.isDirectory(overrideProjectPath.toAbsolutePath().normalize())) {
                    throw new EnrichmentSourceException(
                            "Repository '" + safeRepoId + "' was indexed before source-origin tracking was added. "
                                    + "Re-run with: enrich " + safeRepoId + " --path <local_project_path>");
                }
                stateOpt = adoptLegacyPgVectorRepository(
                        safeRepoId, targetSparseGenId, overrideProjectPath, expectedSparseGen);
                adoptedLegacyPgVector = true;
                legacyVectorGeneration = true;
            } else {
                String storedGen = trimToNull(stateOpt.get().sparseGenerationId());
                if (luceneGenerationStore == null) {
                    if (storedGen == null) {
                        throw new EnrichmentNotIndexedException(
                                "Repository '" + safeRepoId + "' is not indexed in Stage 1.");
                    }
                    targetSparseGenId = storedGen;
                } else if (storedGen != null && countLegacyVectorStoreChunksForGeneration(safeRepoId, storedGen) > 0) {
                    targetSparseGenId = storedGen;
                    adoptedLegacyPgVector = true;
                    legacyVectorGeneration = true;
                } else {
                    throw new EnrichmentNotIndexedException(
                            "Repository '" + safeRepoId + "' has no active Stage 1 sparse generation.");
                }
                if (expectedSparseGen != null && !expectedSparseGen.equals(targetSparseGenId)) {
                    throw new EnrichmentGenerationFenceException(
                            "Stage 1 sparse generation for repository '" + safeRepoId + "' advanced from '"
                                    + expectedSparseGen + "' to '" + targetSparseGenId
                                    + "' before Stage 2 enrichment could start; leaving newer generation untouched");
                }
                if (stateOpt.get().enrichmentStatus() == EnrichmentStatus.PROVENANCE_MISSING) {
                    throw new EnrichmentSourceException(
                            "Stage 1 source provenance is missing for repository '" + safeRepoId
                                    + "'. Re-index Stage 1 to restore source provenance.");
                }
            }

            RepositoryEnrichmentState activeState = stateOpt.orElse(null);
            if (!legacyVectorGeneration
                    && reconciledManifest == null
                    && activeState != null
                    && trimToNull(activeState.workspaceFingerprint()) == null
                    && ((targetSparseGenId != null
                            && targetSparseGenId.startsWith(Stage1ChunkHydrator.LEGACY_PGVECTOR_GEN_PREFIX))
                            || countLegacyVectorStoreChunksForGeneration(safeRepoId, targetSparseGenId) > 0)) {
                legacyVectorGeneration = true;
            }

            if (activeState != null
                    && (activeState.enrichmentStatus() == EnrichmentStatus.BUILDING
                            || (targetSparseGenId.equals(activeState.sparseGenerationId())
                                    && activeState.attemptStatus() == EnrichmentAttemptStatus.BUILDING))) {
                boolean reclaimed = enrichmentStateStore.reclaimAbandonedBuildingAttemptIfUnowned(
                        safeRepoId, activeState);
                if (!reclaimed) {
                    throw new IndexingConflictException(
                            "Enrichment is already running for repository '" + safeRepoId + "'");
                }
                stateOpt = enrichmentStateStore.findByRepositoryId(safeRepoId);
                activeState = stateOpt.orElse(null);
            }

            recordFailureOnError = true;
            if (overrideProjectPath != null) {
                Path normalizedOverride = overrideProjectPath.toAbsolutePath().normalize();
                if (!Files.isDirectory(normalizedOverride)) {
                    throw new EnrichmentSourceException(
                            "Source directory does not exist for repository '" + safeRepoId + "': " + normalizedOverride);
                }
            }
            if (overrideProjectPath == null
                    && !legacyVectorGeneration
                    && activeState != null
                    && activeState.sourceType() == EnrichmentSourceType.GIT
                    && trimToNull(activeState.commitSha()) == null) {
                throw new EnrichmentSourceException(
                        "Repository '" + safeRepoId + "' has GIT provenance without a verified commitSha; "
                                + "refusing unverified clone. Re-index Stage 1 to restore provenance.");
            }
            Path effectiveWorkspacePath = resolveEffectiveWorkspacePath(activeState, overrideProjectPath);
            verifyPreExtractionParity(
                    safeRepoId, targetSparseGenId, activeState, overrideProjectPath,
                    effectiveWorkspacePath, legacyVectorGeneration);
            ResolvedWorkspace workspace = resolveWorkspace(safeRepoId, activeState, overrideProjectPath);
            tempCloneDir = workspace.tempCloneDir();
            Path workspaceRoot = workspace.workspaceRoot();
            String effectiveRevision = workspace.revision();

            logStage2Start(safeRepoId, targetSparseGenId, legacyVectorGeneration, overrideProjectPath, activeState);

            recordFailureOnError = false;
            buildingMarked = enrichmentStateStore.tryMarkBuilding(safeRepoId, targetSparseGenId);
            if (!buildingMarked) {
                throw new IndexingConflictException(
                        "Cannot start Stage 2 enrichment for repository '" + safeRepoId
                                + "' against sparse generation '" + targetSparseGenId
                                + "' (state is BUILDING or sparse generation changed)");
            }
            buildingAttemptToken = enrichmentStateStore.consumeLastAcquiredAttemptToken();
            recordFailureOnError = true;

            List<Path> eligibleFiles = javaSourceDiscovery.discover(workspaceRoot);

            String callSitesGenId = null;
            if (callSiteIndexStore != null) {
                callSiteSession = callSiteIndexStore.stageGeneration(
                        safeRepoId, null, targetSparseGenId, effectiveRevision);
                callSitesGenId = callSiteSession.getGenerationId();
            }

            String graphGenId = null;
            List<String> diagnosticNotes = Collections.synchronizedList(new ArrayList<>());
            if (codeGraphService != null) {
                graphGenId = UUID.randomUUID().toString();
                String jobId = "enrich-" + safeRepoId + "-" + System.currentTimeMillis();
                graphSession = codeGraphService.startStage2Session(
                        safeRepoId, graphGenId, jobId, targetSparseGenId, effectiveRevision);
                if (!graphSession.isCoherentSoFar()) {
                    appendDiagnosticNote(diagnosticNotes, graphSession.getIncoherenceReason());
                }
            }

            if (graphSession != null && graphSession.isCoherentSoFar()) {
                if (stage1ChunkHydrator == null) {
                    throw new IllegalStateException("Stage1ChunkHydrator is required for Stage 2 graph hydration");
                }
                long hydrateStart = System.currentTimeMillis();
                final CodeGraphService.Stage2GraphSession activeGraphSession = graphSession;
                Stage1ChunkHydrator.HydrationResult hydration = stage1ChunkHydrator.streamStage1Chunks(
                        safeRepoId,
                        targetSparseGenId,
                        view -> codeGraphService.ingestStage2ChunkView(activeGraphSession, view));
                hydrateMs = System.currentTimeMillis() - hydrateStart;
                if (adoptedLegacyPgVector && hydration.count() <= 0) {
                    throw new EnrichmentNotIndexedException(
                            "No Stage 1 chunks matched generation '" + targetSparseGenId
                                    + "' in vector_store for legacy repository '" + safeRepoId + "'.");
                }
            }

            AtomicBoolean partialDegraded = new AtomicBoolean(false);
            Map<String, WorkspaceFingerprint.FileEntry> observedFileDigests = new java.util.concurrent.ConcurrentHashMap<>();
            Map<String, WorkspaceFingerprint.FileEntry> solverFileDigests = new java.util.concurrent.ConcurrentHashMap<>();
            AtomicBoolean solverDigestConflict = new AtomicBoolean(false);
            long extractStart = System.currentTimeMillis();
            if (!eligibleFiles.isEmpty() && (callSiteSession != null || (graphSession != null && graphSession.isCoherentSoFar()))) {
                runSingleParseWorkersWithBoundedWriter(
                        safeRepoId,
                        workspaceRoot,
                        targetSparseGenId,
                        effectiveRevision,
                        eligibleFiles,
                        callSiteSession,
                        graphSession,
                        partialDegraded,
                        diagnosticNotes,
                        observedFileDigests,
                        solverFileDigests,
                        solverDigestConflict);
            }

            verifyParsedTreeParityBeforePublish(
                    safeRepoId,
                    workspaceRoot,
                    eligibleFiles,
                    activeState,
                    overrideProjectPath,
                    observedFileDigests,
                    solverFileDigests,
                    solverDigestConflict.get());

            if (graphSession != null && graphSession.isCoherentSoFar()) {
                codeGraphService.flushAndStageStage2Edges(graphSession);
                if (!graphSession.isCoherentSoFar()) {
                    appendDiagnosticNote(diagnosticNotes, graphSession.getIncoherenceReason());
                }
            }
            extractMs = System.currentTimeMillis() - extractStart;

            verifySparseGenerationUnchanged(safeRepoId, targetSparseGenId, hadLiveLuceneGen);

            long publishStart = System.currentTimeMillis();
            boolean callSitePublished = false;
            int callSiteCount = 0;
            if (callSiteSession != null) {
                callSiteIndexStore.publishGeneration(callSiteSession);
                callSiteCount = callSiteSession.getRecordCount();
                callSiteSession = null;
                if (adoptedLegacyPgVector) {
                    CallSiteIndexStore.IndexInspection csInspect =
                            callSiteIndexStore.inspectRepository(safeRepoId, Boolean.TRUE);
                    if (csInspect != null && !csInspect.isReady()) {
                        callSitePublished = false;
                        appendDiagnosticNote(diagnosticNotes, csInspect.message());
                    } else {
                        callSitePublished = true;
                    }
                } else {
                    callSitePublished = true;
                }
            }

            boolean graphPublished = false;
            int graphNodeCount = 0;
            int graphEdgeCount = 0;
            if (graphSession != null) {
                codeGraphService.completeStage2Publication(graphSession);
                graphPublished = graphSession.isPublished();
                if (graphPublished) {
                    graphNodeCount = graphSession.getPersistedNodeCount();
                    graphEdgeCount = graphSession.getPersistedEdgeCount();
                } else {
                    appendDiagnosticNote(diagnosticNotes, graphSession.getIncoherenceReason());
                }
                graphSession = null;
            }

            boolean callSiteRequiredAndFailed = (callSiteIndexStore != null && !callSitePublished);
            boolean graphRequiredAndFailed = (codeGraphService != null && !graphPublished);
            boolean anyStoreSucceeded = (callSiteIndexStore != null && callSitePublished)
                    || (codeGraphService != null && graphPublished);
            if ((callSiteIndexStore != null || codeGraphService != null) && !anyStoreSucceeded) {
                String reason = diagnosticNotes.isEmpty()
                        ? "Stage 2 failed to publish call-site or code-graph artifacts"
                        : String.join("; ", diagnosticNotes);
                enrichmentStateStore.markFailedSafely(safeRepoId, targetSparseGenId, reason);
                buildingMarked = false;
                recordFailureOnError = false;
                throw new IllegalStateException(reason);
            }

            EnrichmentStatus finalStatus = (callSiteRequiredAndFailed || graphRequiredAndFailed || partialDegraded.get())
                    ? EnrichmentStatus.DEGRADED
                    : EnrichmentStatus.READY;
            String diagnosticSummary = diagnosticNotes.isEmpty() ? null : String.join("; ", diagnosticNotes);

            boolean completed = enrichmentStateStore.markCompleted(
                    safeRepoId,
                    targetSparseGenId,
                    finalStatus,
                    callSitePublished ? callSitesGenId : null,
                    graphPublished ? graphGenId : null,
                    diagnosticSummary);
            buildingMarked = false;
            recordFailureOnError = false;
            if (!completed) {
                throw new EnrichmentGenerationFenceException(
                        "Stage 1 sparse generation for repository '" + safeRepoId + "' advanced past '"
                                + targetSparseGenId + "' before Stage 2 completion could commit");
            }
            publishMs = System.currentTimeMillis() - publishStart;

            long durationMs = System.currentTimeMillis() - startTime;
            String message = finalStatus == EnrichmentStatus.READY
                    ? "Stage 2 structural enrichment completed."
                    : "Stage 2 structural enrichment completed with warnings: "
                            + (diagnosticSummary != null ? diagnosticSummary : "partial degradation");

            if (finalStatus == EnrichmentStatus.READY) {
                log.info("[STAGE-2 READY] repo='{}' sparseGen='{}' callSites={} graphNodes={} graphEdges={} acquireMs={} hydrateMs={} extractMs={} publishMs={} totalMs={}",
                        safeRepoId, targetSparseGenId, callSiteCount, graphNodeCount, graphEdgeCount,
                        acquireMs, hydrateMs, extractMs, publishMs, durationMs);
            } else {
                log.warn("[STAGE-2 DEGRADED] repo='{}' sparseGen='{}' callSites={} graphNodes={} graphEdges={} acquireMs={} hydrateMs={} extractMs={} publishMs={} totalMs={} reason='{}'",
                        safeRepoId, targetSparseGenId, callSiteCount, graphNodeCount, graphEdgeCount,
                        acquireMs, hydrateMs, extractMs, publishMs, durationMs,
                        diagnosticSummary != null ? diagnosticSummary : "partial degradation");
            }

            return new EnrichResponse(
                    safeRepoId,
                    finalStatus.name(),
                    targetSparseGenId,
                    callSitePublished ? callSitesGenId : null,
                    graphPublished ? graphGenId : null,
                    callSiteCount,
                    graphNodeCount,
                    graphEdgeCount,
                    durationMs,
                    message);
        } catch (VirtualMachineError vme) {
            String failureMsg = vme.getMessage() != null ? vme.getMessage() : vme.getClass().getSimpleName();
            discardStagingSafely(callSiteSession, graphSession, "Stage 2 aborted by JVM error: " + failureMsg);
            if (vme instanceof StackOverflowError && buildingMarked && targetSparseGenId != null) {
                enrichmentStateStore.markFailedSafely(safeRepoId, targetSparseGenId, "Stage 2 failed: " + failureMsg);
            }
            long totalMs = System.currentTimeMillis() - startTime;
            log.error("[STAGE-2 FAILED] repo='{}' error='{}' acquireMs={} hydrateMs={} extractMs={} publishMs={} totalMs={}",
                    safeRepoId, failureMsg, acquireMs, hydrateMs, extractMs, publishMs, totalMs);
            throw vme;
        } catch (Throwable t) {
            String failureMsg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            discardStagingSafely(callSiteSession, graphSession, "Stage 2 failed: " + failureMsg);
            if (recordFailureOnError && targetSparseGenId != null) {
                enrichmentStateStore.markFailedSafely(safeRepoId, targetSparseGenId, failureMsg);
            }
            long totalMs = System.currentTimeMillis() - startTime;
            log.warn("[STAGE-2 FAILED] repo='{}' error='{}' acquireMs={} hydrateMs={} extractMs={} publishMs={} totalMs={}",
                    safeRepoId, failureMsg, acquireMs, hydrateMs, extractMs, publishMs, totalMs);
            if (t instanceof LuceneGenerationStore.SparseGenerationMismatchException mismatchEx) {
                throw new EnrichmentGenerationFenceException(mismatchEx.getMessage());
            }
            if (t instanceof EnrichmentNotIndexedException
                    || t instanceof EnrichmentSourceException
                    || t instanceof EnrichmentGenerationFenceException
                    || t instanceof EnrichmentParityException
                    || t instanceof IndexingConflictException
                    || t instanceof IllegalArgumentException) {
                throw (RuntimeException) t;
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Stage 2 enrichment failed for repository '" + safeRepoId + "': " + failureMsg, t);
        } finally {
            enrichmentStateStore.releaseBuildingAttemptOwnership(safeRepoId, buildingAttemptToken);
            if (tempCloneDir != null && gitService != null) {
                long cleanupStart = System.currentTimeMillis();
                gitService.cleanupRepository(tempCloneDir, true);
                long cleanupElapsedMs = System.currentTimeMillis() - cleanupStart;
                log.info("[STAGE-2 CLEANUP] repo='{}' tempDir='{}' elapsedMs={}",
                        safeRepoId, tempCloneDir, cleanupElapsedMs);
            }
            concurrencyManager.release(safeRepoId);
        }
    }

    private void logStage2Start(String safeRepoId,
                                String targetSparseGenId,
                                boolean adoptedLegacyPgVector,
                                Path overrideProjectPath,
                                RepositoryEnrichmentState state) {
        if (adoptedLegacyPgVector) {
            String pathStr = (overrideProjectPath != null)
                    ? overrideProjectPath.toAbsolutePath().normalize().toString()
                    : (state != null ? trimToNull(state.sourceLocation()) : null);
            log.info("[STAGE-2 START] repo='{}' sparseGen='{}' source=LEGACY_PGVECTOR_ADOPTION path='{}'",
                    safeRepoId, targetSparseGenId, pathStr != null ? pathStr : "-");
            return;
        }
        if (overrideProjectPath != null) {
            log.info("[STAGE-2 START] repo='{}' sparseGen='{}' source=LOCAL_OVERRIDE path='{}'",
                    safeRepoId, targetSparseGenId, overrideProjectPath.toAbsolutePath().normalize());
            return;
        }
        if (state != null && state.sourceType() == EnrichmentSourceType.GIT) {
            log.info("[STAGE-2 START] repo='{}' sparseGen='{}' source=GIT_RECLONE branch='{}' commit='{}'",
                    safeRepoId, targetSparseGenId,
                    trimToNull(state.gitBranch()) != null ? trimToNull(state.gitBranch()) : "HEAD",
                    trimToNull(state.commitSha()) != null ? trimToNull(state.commitSha()) : "-");
            return;
        }
        String localPath = state != null ? trimToNull(state.sourceLocation()) : null;
        log.info("[STAGE-2 START] repo='{}' sparseGen='{}' source=LOCAL path='{}'",
                safeRepoId, targetSparseGenId, localPath != null ? localPath : "-");
    }

    private String resolveLuceneGenerationIfPresent(String safeRepoId) {
        if (luceneGenerationStore == null) {
            return null;
        }
        Optional<String> live = luceneGenerationStore.getCurrentGeneration(safeRepoId);
        return (live.isPresent() && !live.get().isBlank()) ? live.get().trim() : null;
    }

    private int countLegacyVectorStoreChunksForGeneration(String safeRepoId, String generationId) {
        if (jdbcTemplate == null || generationId == null || generationId.isBlank()) {
            return 0;
        }
        String gen = generationId.trim();
        boolean legacyNullGenAllowed = gen.startsWith(Stage1ChunkHydrator.LEGACY_PGVECTOR_GEN_PREFIX);
        String sql = legacyNullGenAllowed
                ? "SELECT COUNT(*) FROM " + vectorTableName
                        + " WHERE metadata->>'repositoryId' = ? AND (metadata->>'generationId' = ? OR metadata->>'generationId' IS NULL)"
                : "SELECT COUNT(*) FROM " + vectorTableName
                        + " WHERE metadata->>'repositoryId' = ? AND metadata->>'generationId' = ?";
        try {
            Integer count = jdbcTemplate.queryForObject(sql, Integer.class, safeRepoId, gen);
            return count != null ? count : 0;
        } catch (DataAccessException e) {
            log.debug("Unable to query '{}' for legacy repository '{}' generation '{}': {}",
                    vectorTableName, safeRepoId, gen, e.getMessage());
            return 0;
        }
    }

    private int countLegacyVectorStoreChunks(String safeRepoId) {
        if (jdbcTemplate == null) {
            return 0;
        }
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + vectorTableName + " WHERE metadata->>'repositoryId' = ?",
                    Integer.class,
                    safeRepoId);
            return count != null ? count : 0;
        } catch (DataAccessException e) {
            log.debug("Unable to query '{}' for legacy repository '{}' presence: {}",
                    vectorTableName, safeRepoId, e.getMessage());
            return 0;
        }
    }

    private String findLegacyVectorGenerationId(String safeRepoId) {
        if (jdbcTemplate == null) {
            return null;
        }
        try {
            List<String> gens = jdbcTemplate.query(
                    "SELECT metadata->>'generationId' FROM " + vectorTableName
                            + " WHERE metadata->>'repositoryId' = ? AND metadata->>'generationId' IS NOT NULL LIMIT 1",
                    (rs, rowNum) -> trimToNull(rs.getString(1)),
                    safeRepoId);
            for (String gen : gens) {
                if (gen != null) {
                    return gen;
                }
            }
            return null;
        } catch (DataAccessException e) {
            log.debug("Unable to query '{}' for legacy repository '{}' generationId: {}",
                    vectorTableName, safeRepoId, e.getMessage());
            return null;
        }
    }

    private Optional<RepositoryEnrichmentState> adoptLegacyPgVectorRepository(String safeRepoId,
                                                                                String targetSparseGenId,
                                                                                Path overrideProjectPath,
                                                                                String expectedSparseGenerationId)
            throws IOException {
        String expectedSparseGen = trimToNull(expectedSparseGenerationId);
        if (expectedSparseGen != null && !expectedSparseGen.equals(targetSparseGenId)) {
            throw new EnrichmentGenerationFenceException(
                    "Stage 1 sparse generation for repository '" + safeRepoId + "' is '" + targetSparseGenId
                            + "' rather than expected '" + expectedSparseGen
                            + "'; refusing legacy provenance adoption.");
        }
        if (overrideProjectPath == null
                || !Files.isDirectory(overrideProjectPath.toAbsolutePath().normalize())) {
            throw new EnrichmentSourceException(
                    "Repository '" + safeRepoId + "' was indexed before source-origin tracking was added. "
                            + "Re-run with: enrich " + safeRepoId + " --path <local_project_path>");
        }
        Path normalizedOverride = overrideProjectPath.toAbsolutePath().normalize();
        verifyLegacyWorkspacePathParity(safeRepoId, targetSparseGenId, normalizedOverride);
        GitService.GitOriginMetadata localGit = (gitService != null)
                ? gitService.resolveRepositoryOrigin(normalizedOverride)
                : null;
        enrichmentStateStore.recordStage1Published(
                safeRepoId,
                targetSparseGenId,
                EnrichmentSourceType.LOCAL,
                normalizedOverride.toString(),
                localGit != null ? localGit.gitBranch() : null,
                localGit != null ? localGit.commitSha() : null);
        return enrichmentStateStore.findByRepositoryId(safeRepoId);
    }

    TypeSolver createWorkerTypeSolver(Set<Path> sourceRoots,
                                      Path workspaceRoot,
                                      Consumer<WorkspaceFingerprint.FileEntry> solverDigestConsumer) {
        return TypeSolverSupport.createTypeSolver(sourceRoots, workspaceRoot, solverDigestConsumer);
    }

    JavaParser createWorkerJavaParser(TypeSolver solver) {
        return TypeSolverSupport.createJavaParser(solver);
    }

    ParseResult<CompilationUnit> parseWorkerFile(
            JavaParser javaParser,
            Path workspaceRoot,
            Path file,
            Map<String, WorkspaceFingerprint.FileEntry> observedDigests) throws IOException {
        return TypeSolverSupport.parseAndDigestFile(javaParser, workspaceRoot, file, observedDigests);
    }

    private Path resolveEffectiveWorkspacePath(RepositoryEnrichmentState activeState, Path overrideProjectPath) {
        if (overrideProjectPath != null) {
            return overrideProjectPath.toAbsolutePath().normalize();
        }
        if (activeState != null && activeState.sourceType() == EnrichmentSourceType.LOCAL) {
            String loc = trimToNull(activeState.sourceLocation());
            if (loc != null) {
                return Path.of(loc).toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private void verifyPreExtractionParity(String safeRepoId,
                                           String targetSparseGenId,
                                           RepositoryEnrichmentState activeState,
                                           Path overrideProjectPath,
                                           Path effectiveWorkspacePath,
                                           boolean legacyVectorGeneration) throws IOException {
        if (activeState == null) {
            return;
        }
        String expectedFp = trimToNull(activeState.workspaceFingerprint());
        if (overrideProjectPath != null && activeState.sourceType() == EnrichmentSourceType.GIT && !legacyVectorGeneration) {
            verifyGitOverrideParity(safeRepoId, activeState, effectiveWorkspacePath, expectedFp);
            return;
        }
        if (legacyVectorGeneration) {
            if (expectedFp != null && effectiveWorkspacePath != null && Files.isDirectory(effectiveWorkspacePath)) {
                WorkspaceFingerprint.Result actualFp =
                        WorkspaceFingerprint.compute(effectiveWorkspacePath, javaSourceDiscovery.discover(effectiveWorkspacePath));
                if (!expectedFp.equals(actualFp.fingerprint())) {
                    throw new EnrichmentParityException(
                            EnrichmentParityException.ErrorCode.SOURCE_DRIFT_DETECTED,
                            "Local workspace modified since Stage 1 indexing for repository '" + safeRepoId
                                    + "' (expected " + expectedFp + ", actual " + actualFp.fingerprint()
                                    + "). Re-run 'index' before 'enrich'.");
                }
            } else if (expectedFp == null) {
                if (effectiveWorkspacePath == null || !Files.isDirectory(effectiveWorkspacePath)) {
                    throw new EnrichmentSourceException(
                            "Recorded local projectPath no longer exists for legacy repository '" + safeRepoId
                                    + "': " + effectiveWorkspacePath);
                }
                verifyLegacyWorkspacePathParity(safeRepoId, targetSparseGenId, effectiveWorkspacePath);
            }
            return;
        }
        if (activeState.sourceType() == EnrichmentSourceType.LOCAL) {
            if (expectedFp == null) {
                throw new EnrichmentParityException(
                        EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH,
                        "Managed Stage 1 generation '" + targetSparseGenId + "' for LOCAL repository '"
                                + safeRepoId + "' is missing a verified workspace fingerprint. Re-index Stage 1 to enable Stage 2 enrichment.");
            }
            if (effectiveWorkspacePath != null && Files.isDirectory(effectiveWorkspacePath)) {
                WorkspaceFingerprint.Result actualFp =
                        WorkspaceFingerprint.compute(effectiveWorkspacePath, javaSourceDiscovery.discover(effectiveWorkspacePath));
                if (!expectedFp.equals(actualFp.fingerprint())) {
                    String prefix = (overrideProjectPath != null)
                            ? "Local workspace modified since Stage 1 indexing for repository '"
                            : "Workspace modified since Stage 1 indexing for repository '";
                    throw new EnrichmentParityException(
                            EnrichmentParityException.ErrorCode.SOURCE_DRIFT_DETECTED,
                            prefix + safeRepoId
                                    + "' (expected " + expectedFp + ", actual " + actualFp.fingerprint()
                                    + "). Re-run 'index' before 'enrich'.");
                }
            }
        }
    }

    private void verifyGitOverrideParity(String safeRepoId,
                                         RepositoryEnrichmentState activeState,
                                         Path normalizedOverride,
                                         String expectedFp) throws IOException {
        String expectedSha = trimToNull(activeState.commitSha());
        if (expectedSha == null) {
            throw new EnrichmentParityException(
                    EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH,
                    "Recorded GIT provenance for repository '" + safeRepoId
                            + "' has no verified commitSha; refusing --path override. Re-index Stage 1.");
        }
        boolean hasDotGit = Files.exists(normalizedOverride.resolve(".git"));
        if (hasDotGit) {
            GitService.GitWorktreeStatus worktreeStatus = (gitService != null)
                    ? gitService.resolveWorktreeStatus(normalizedOverride)
                    : GitServiceImpl.inspectGitWorktreeStatus(normalizedOverride);
            String actualSha = worktreeStatus != null ? trimToNull(worktreeStatus.commitSha()) : null;
            if (!expectedSha.equals(actualSha)) {
                throw new EnrichmentParityException(
                        EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH,
                        "Override directory '" + normalizedOverride + "' is at Git commit '" + actualSha
                                + "' which does not match Stage 1 commit '" + expectedSha
                                + "' for repository '" + safeRepoId
                                + "'. Re-index Stage 1 to analyze different source.");
            }
            if (worktreeStatus.dirty()) {
                throw new EnrichmentParityException(
                        EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH,
                        "Override directory '" + normalizedOverride + "' has uncommitted changes relative to Stage 1 commit '"
                                + expectedSha + "' for repository '" + safeRepoId
                                + "'. Re-index Stage 1 to analyze different source.");
            }
        }

        WorkspaceFingerprint.Result actualFp =
                WorkspaceFingerprint.compute(normalizedOverride, javaSourceDiscovery.discover(normalizedOverride));
        if (expectedFp == null) {
            if (!hasDotGit) {
                throw new EnrichmentParityException(
                        EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH,
                        "Override directory '" + normalizedOverride
                                + "' does not match Stage 1's indexed commit/tree for GIT repository '" + safeRepoId
                                + "' (missing Stage 1 workspaceFingerprint and .git metadata). Re-index Stage 1.");
            }
        } else if (!expectedFp.equals(actualFp.fingerprint())) {
            throw new EnrichmentParityException(
                    EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH,
                    "Override directory '" + normalizedOverride
                            + "' does not match Stage 1's indexed commit/tree for repository '" + safeRepoId
                            + "' (expected " + expectedFp + ", actual " + actualFp.fingerprint()
                            + "). Re-index Stage 1 to analyze different source.");
        }
    }

    private void verifyLegacyWorkspacePathParity(String safeRepoId,
                                                 String targetSparseGenId,
                                                 Path normalizedOverride) throws IOException {
        if (stage1ChunkHydrator == null || targetSparseGenId == null) {
            return;
        }
        List<Path> discovered = javaSourceDiscovery.discover(normalizedOverride);
        Set<String> discoveredRelPaths = new HashSet<>(discovered.size());
        for (Path p : discovered) {
            try {
                discoveredRelPaths.add(WorkspaceFingerprint.normalizeRelativePath(normalizedOverride, p));
            } catch (Exception ignored) {
            }
        }

        Set<String> stagedJavaPaths = new HashSet<>();
        stage1ChunkHydrator.streamStage1Chunks(safeRepoId, targetSparseGenId, view -> {
            if (view.metadata() == null) {
                return;
            }
            Object rawPath = view.metadata().get("filePath");
            if (rawPath != null) {
                String p = rawPath.toString().replace('\\', '/').trim();
                while (p.startsWith("/")) {
                    p = p.substring(1);
                }
                if (p.endsWith(".java")) {
                    stagedJavaPaths.add(p);
                }
            }
        });

        if (stagedJavaPaths.isEmpty()) {
            return;
        }

        int matched = 0;
        for (String stagedPath : stagedJavaPaths) {
            if (matchesWorkspacePath(normalizedOverride, discoveredRelPaths, stagedPath)) {
                matched++;
            }
        }
        if (matched == 0 || matched * 2 < stagedJavaPaths.size()) {
            throw new EnrichmentParityException(
                    EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH,
                    "Provided --path '" + normalizedOverride + "' does not match the indexed Stage 1 files for repository '"
                            + safeRepoId + "' (" + matched + "/" + stagedJavaPaths.size()
                            + " files matched). Provide the original project directory or re-index Stage 1.");
        }
    }

    private static boolean matchesWorkspacePath(Path root, Set<String> discoveredRelPaths, String stagedPath) {
        if (discoveredRelPaths.contains(stagedPath)) {
            return true;
        }
        try {
            Path direct = root.resolve(stagedPath).normalize();
            if (direct.startsWith(root) && Files.isRegularFile(direct)) {
                return true;
            }
        } catch (Exception ignored) {
        }
        String suffix = "/" + stagedPath;
        for (String rel : discoveredRelPaths) {
            if (rel.endsWith(suffix) || stagedPath.endsWith("/" + rel)) {
                return true;
            }
        }
        return false;
    }

    private void verifyParsedTreeParityBeforePublish(String safeRepoId,
                                                     Path workspaceRoot,
                                                     List<Path> eligibleFiles,
                                                     RepositoryEnrichmentState activeState,
                                                     Path overrideProjectPath,
                                                     Map<String, WorkspaceFingerprint.FileEntry> observedDigests,
                                                     Map<String, WorkspaceFingerprint.FileEntry> solverDigests,
                                                     boolean solverDigestConflict)
            throws IOException {
        EnrichmentParityException.ErrorCode errorCode = (activeState != null
                && (activeState.sourceType() == EnrichmentSourceType.GIT
                        || (overrideProjectPath != null && activeState.sourceType() != EnrichmentSourceType.LOCAL)))
                ? EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH
                : EnrichmentParityException.ErrorCode.SOURCE_DRIFT_DETECTED;

        if (solverDigestConflict) {
            throw new EnrichmentParityException(
                    errorCode,
                    "Source file resolved during Stage 2 symbol resolution changed mid-enrichment for repository '"
                            + safeRepoId + "'. Re-run 'index' before 'enrich'.");
        }
        if (solverDigests != null && !solverDigests.isEmpty() && observedDigests != null) {
            Set<String> eligibleRelPaths = new HashSet<>(eligibleFiles != null ? eligibleFiles.size() : 0);
            if (eligibleFiles != null && workspaceRoot != null) {
                for (Path ef : eligibleFiles) {
                    if (ef != null) {
                        try {
                            eligibleRelPaths.add(WorkspaceFingerprint.normalizeRelativePath(workspaceRoot, ef));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            for (Map.Entry<String, WorkspaceFingerprint.FileEntry> entry : solverDigests.entrySet()) {
                String rel = entry.getKey();
                if (!eligibleRelPaths.contains(rel)) {
                    continue;
                }
                WorkspaceFingerprint.FileEntry parsedEntry = observedDigests.get(rel);
                if (parsedEntry == null || !parsedEntry.equals(entry.getValue())) {
                    throw new EnrichmentParityException(
                            errorCode,
                            "Resolved target source '" + rel + "' changed between symbol resolution and worker parse for repository '"
                                    + safeRepoId + "'. Re-run 'index' before 'enrich'.");
                }
            }
        }

        String expectedFp = (activeState != null) ? trimToNull(activeState.workspaceFingerprint()) : null;
        if (expectedFp == null) {
            return;
        }

        List<Path> currentFiles = javaSourceDiscovery.discover(workspaceRoot);
        if (currentFiles.size() != (eligibleFiles != null ? eligibleFiles.size() : 0)
                || observedDigests.size() != currentFiles.size()) {
            throw new EnrichmentParityException(
                    errorCode,
                    "Workspace changed mid-enrichment for repository '" + safeRepoId
                            + "' (expected " + currentFiles.size() + " files, parsed " + observedDigests.size()
                            + "). Re-run 'index' before 'enrich'.");
        }
        String parsedFp = WorkspaceFingerprint.computeFromEntries(observedDigests.values()).fingerprint();
        if (!expectedFp.equals(parsedFp)) {
            throw new EnrichmentParityException(
                    errorCode,
                    "Workspace modified during Stage 2 extraction for repository '" + safeRepoId
                            + "' (expected " + expectedFp + ", parsed " + parsedFp
                            + "). Re-run 'index' before 'enrich'.");
        }
    }

    private ResolvedWorkspace resolveWorkspace(String safeRepoId,
                                               RepositoryEnrichmentState state,
                                               Path overrideProjectPath) {
        if (overrideProjectPath != null) {
            Path normalized = overrideProjectPath.toAbsolutePath().normalize();
            if (!Files.isDirectory(normalized)) {
                throw new EnrichmentSourceException(
                        "Source directory does not exist for repository '" + safeRepoId + "': " + normalized);
            }
            String rev = state != null ? trimToNull(state.commitSha()) : null;
            if (rev == null && gitService != null) {
                GitService.GitOriginMetadata origin = gitService.resolveRepositoryOrigin(normalized);
                rev = origin != null ? trimToNull(origin.commitSha()) : null;
            }
            return new ResolvedWorkspace(normalized, null, rev);
        }

        if (state == null || state.sourceType() == null) {
            throw new EnrichmentSourceException(
                    "Repository '" + safeRepoId + "' has no recorded source origin; provide projectPath override.");
        }

        if (state.sourceType() == EnrichmentSourceType.LOCAL) {
            String location = trimToNull(state.sourceLocation());
            if (location == null) {
                throw new EnrichmentSourceException(
                        "Recorded LOCAL source_location is empty for repository '" + safeRepoId + "'.");
            }
            Path localPath = Path.of(location).toAbsolutePath().normalize();
            if (!Files.isDirectory(localPath)) {
                throw new EnrichmentSourceException(
                        "Recorded local projectPath no longer exists for repository '" + safeRepoId + "': " + localPath);
            }
            return new ResolvedWorkspace(localPath, null, trimToNull(state.commitSha()));
        }

        if (state.sourceType() == EnrichmentSourceType.GIT) {
            String gitUrl = trimToNull(state.sourceLocation());
            if (gitUrl == null) {
                throw new EnrichmentSourceException(
                        "Recorded GIT source_location is empty for repository '" + safeRepoId + "'.");
            }
            String expectedSha = trimToNull(state.commitSha());
            if (expectedSha == null) {
                throw new EnrichmentSourceException(
                        "Recorded GIT provenance for repository '" + safeRepoId
                                + "' has no verified commit_sha; refusing unverified clone.");
            }
            if (gitService == null) {
                throw new EnrichmentSourceException(
                        "GitService is unavailable to clone repository '" + safeRepoId + "' from " + gitUrl);
            }
            Path cloneDir;
            try {
                cloneDir = gitService.cloneRepository(gitUrl, trimToNull(state.gitBranch()));
            } catch (IOException e) {
                throw new EnrichmentSourceException(
                        "Failed to clone Git source '" + gitUrl + "' for repository '" + safeRepoId + "': " + e.getMessage(),
                        e);
            }
            try {
                GitService.GitOriginMetadata clonedMeta = gitService.resolveRepositoryOrigin(cloneDir);
                String clonedSha = clonedMeta != null ? trimToNull(clonedMeta.commitSha()) : null;
                if (!expectedSha.equals(clonedSha)) {
                    throw new EnrichmentSourceException(
                            "Git commit SHA mismatch for repository '" + safeRepoId + "': expected '"
                                    + expectedSha + "' but remote HEAD is '" + clonedSha + "'");
                }
                String expectedFp = trimToNull(state.workspaceFingerprint());
                if (expectedFp != null) {
                    WorkspaceFingerprint.Result cloneFp =
                            WorkspaceFingerprint.compute(cloneDir, javaSourceDiscovery.discover(cloneDir));
                    if (!expectedFp.equals(cloneFp.fingerprint())) {
                        throw new EnrichmentParityException(
                                EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH,
                                "Cloned Git tree at commit '" + expectedSha + "' does not match Stage 1 fingerprint for repository '"
                                        + safeRepoId + "' (expected " + expectedFp + ", actual " + cloneFp.fingerprint() + ").");
                    }
                }
                return new ResolvedWorkspace(cloneDir, cloneDir, expectedSha);
            } catch (RuntimeException | IOException ex) {
                gitService.cleanupRepository(cloneDir);
                if (ex instanceof RuntimeException re) {
                    throw re;
                }
                throw new EnrichmentSourceException(
                        "Failed to verify cloned Git workspace for repository '" + safeRepoId + "': " + ex.getMessage(),
                        ex);
            }
        }

        throw new EnrichmentSourceException(
                "Unsupported source type '" + state.sourceType() + "' for repository '" + safeRepoId + "'.");
    }

    private void runSingleParseWorkersWithBoundedWriter(
            String safeRepoId,
            Path workspaceRoot,
            String targetSparseGenId,
            String effectiveRevision,
            List<Path> eligibleFiles,
            CallSiteIndexStore.StagingSession callSiteSession,
            CodeGraphService.Stage2GraphSession graphSession,
            AtomicBoolean partialDegraded,
            List<String> diagnosticNotes,
            Map<String, WorkspaceFingerprint.FileEntry> observedDigests,
            Map<String, WorkspaceFingerprint.FileEntry> solverDigests,
            AtomicBoolean solverDigestConflict) throws Exception {

        Set<Path> sourceRoots = TypeSolverSupport.inferSourceRoots(workspaceRoot, eligibleFiles);
        String callSiteGenId = callSiteSession != null ? callSiteSession.getGenerationId() : null;
        String graphGenId = graphSession != null ? graphSession.getGenerationId() : null;

        BlockingQueue<FileExtractionPayload> queue = new ArrayBlockingQueue<>(writerQueueCapacity);
        AtomicBoolean writerAborted = new AtomicBoolean(false);
        AtomicReference<Throwable> writerFailure = new AtomicReference<>();

        ExecutorService writerExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "stage2-writer-" + safeRepoId);
            t.setDaemon(true);
            return t;
        });

        Future<?> writerFuture = writerExecutor.submit(() -> {
            try {
                while (true) {
                    FileExtractionPayload item = queue.take();
                    if (item.poison()) {
                        break;
                    }
                    if (callSiteSession != null && item.callSites() != null && !item.callSites().isEmpty()) {
                        callSiteIndexStore.addRecords(callSiteSession, item.callSites());
                    }
                    if (graphSession != null && graphSession.isCoherentSoFar() && item.graphObs() != null) {
                        codeGraphService.recordStage2FileObservations(graphSession, item.graphObs());
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                writerFailure.compareAndSet(null, t);
            } finally {
                writerAborted.set(true);
            }
        });

        boolean poisonSent = false;
        try {
            TypeSolverSupport.forEachFileWithPerWorkerContext(
                    "stage2-enrichment",
                    safeRepoId,
                    workspaceRoot,
                    eligibleFiles,
                    workerCount,
                    () -> {
                        Consumer<WorkspaceFingerprint.FileEntry> solverDigestRecorder = entry -> {
                            if (entry == null) {
                                return;
                            }
                            WorkspaceFingerprint.FileEntry prev = solverDigests.putIfAbsent(entry.relativePath(), entry);
                            if (prev != null && !prev.equals(entry)) {
                                solverDigestConflict.set(true);
                            }
                            WorkspaceFingerprint.FileEntry parsed = observedDigests.get(entry.relativePath());
                            if (parsed != null && !parsed.equals(entry)) {
                                solverDigestConflict.set(true);
                            }
                        };
                        TypeSolver solver = createWorkerTypeSolver(sourceRoots, workspaceRoot, solverDigestRecorder);
                        JavaParser javaParser = createWorkerJavaParser(solver);
                        CallSiteExtractor.ExtractionContext csCtx = (callSiteSession != null)
                                ? callSiteExtractor.createContextWithParser(
                                        workspaceRoot, solver, javaParser, safeRepoId, callSiteGenId, effectiveRevision)
                                : null;
                        CodeGraphExtractor.ExtractionContext cgCtx = (graphSession != null)
                                ? codeGraphExtractor.createContextWithParser(
                                        workspaceRoot, solver, javaParser, safeRepoId, graphGenId)
                                : null;
                        return new WorkerExtractionBundle(csCtx, cgCtx, javaParser);
                    },
                    (bundle, file) -> {
                        if (writerAborted.get()) {
                            Throwable wf = writerFailure.get();
                            throw new IllegalStateException("Stage 2 writer terminated early", wf);
                        }
                        CompilationUnit cu;
                        try {
                            if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
                                log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='IOException: unreadable file'",
                                        safeRepoId, Thread.currentThread().getName(), relativeTelemetryPath(workspaceRoot, file));
                                partialDegraded.set(true);
                                appendDiagnosticNote(diagnosticNotes, "Unreadable file: " + file.getFileName());
                                return;
                            }
                            ParseResult<CompilationUnit> parseResult = parseWorkerFile(
                                    bundle.javaParser(), workspaceRoot, file, observedDigests);
                            if (!parseResult.isSuccessful() || parseResult.getResult().isEmpty()) {
                                log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='ParseProblemException: unparseable file'",
                                        safeRepoId, Thread.currentThread().getName(), relativeTelemetryPath(workspaceRoot, file));
                                partialDegraded.set(true);
                                appendDiagnosticNote(diagnosticNotes, "Unparseable file: " + file.getFileName());
                                return;
                            }
                            cu = parseResult.getResult().get();
                            JavaProjectParser.attachRelativePath(cu, file, workspaceRoot);
                        } catch (VirtualMachineError vme) {
                            throw vme;
                        } catch (Exception | LinkageError e) {
                            log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='{}: {}'",
                                    safeRepoId, Thread.currentThread().getName(),
                                    relativeTelemetryPath(workspaceRoot, file),
                                    e.getClass().getSimpleName(), e.getMessage());
                            partialDegraded.set(true);
                            appendDiagnosticNote(diagnosticNotes, "Parse failed in " + file.getFileName() + ": " + e.getMessage());
                            return;
                        }

                        List<CallSiteRecord> callSites = List.of();
                        if (bundle.callSiteCtx() != null) {
                            try {
                                callSites = callSiteExtractor.extractFromCompilationUnit(bundle.callSiteCtx(), file, cu);
                            } catch (VirtualMachineError vme) {
                                throw vme;
                            } catch (Exception | LinkageError e) {
                                log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='{}: {}'",
                                        safeRepoId, Thread.currentThread().getName(),
                                        relativeTelemetryPath(workspaceRoot, file),
                                        e.getClass().getSimpleName(), e.getMessage());
                                partialDegraded.set(true);
                                appendDiagnosticNote(diagnosticNotes,
                                        "Call-site failed in " + file.getFileName() + ": " + e.getMessage());
                            }
                        }

                        CodeGraphExtractor.FileObservations graphObs = null;
                        if (bundle.graphCtx() != null) {
                            try {
                                graphObs = codeGraphExtractor.extractFromCompilationUnit(bundle.graphCtx(), file, cu);
                            } catch (VirtualMachineError vme) {
                                throw vme;
                            } catch (Exception | LinkageError e) {
                                log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='{}: {}'",
                                        safeRepoId, Thread.currentThread().getName(),
                                        relativeTelemetryPath(workspaceRoot, file),
                                        e.getClass().getSimpleName(), e.getMessage());
                                partialDegraded.set(true);
                                appendDiagnosticNote(diagnosticNotes,
                                        "Code-graph failed in " + file.getFileName() + ": " + e.getMessage());
                            }
                        }

                        if (!callSites.isEmpty() || graphObs != null) {
                            enqueueWithWriterCheck(queue, new FileExtractionPayload(callSites, graphObs, false),
                                    writerAborted, writerFailure);
                        }
                    });

            enqueueWithWriterCheck(queue, POISON, writerAborted, writerFailure);
            poisonSent = true;
            writerFuture.get();
            if (writerFailure.get() != null) {
                Throwable wf = writerFailure.get();
                if (wf instanceof Exception ex) {
                    throw ex;
                }
                throw new RuntimeException("Stage 2 writer failed", wf);
            }
        } finally {
            writerAborted.set(true);
            if (!poisonSent) {
                queue.clear();
                queue.offer(POISON);
            }
            writerExecutor.shutdown();
            if (!writerExecutor.awaitTermination(15, TimeUnit.SECONDS)) {
                writerFuture.cancel(true);
                writerExecutor.shutdownNow();
            }
        }
    }

    private static void enqueueWithWriterCheck(BlockingQueue<FileExtractionPayload> queue,
                                               FileExtractionPayload payload,
                                               AtomicBoolean writerAborted,
                                               AtomicReference<Throwable> writerFailure) {
        try {
            while (!writerAborted.get()) {
                if (queue.offer(payload, 200, TimeUnit.MILLISECONDS)) {
                    return;
                }
            }
            Throwable wf = writerFailure.get();
            throw new IllegalStateException("Stage 2 single-writer stopped before consuming payload", wf);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while enqueueing Stage 2 extraction payload", ie);
        }
    }

    private void verifySparseGenerationUnchanged(String safeRepoId,
                                               String targetSparseGenId,
                                               boolean hadLiveLuceneGen) {
        if (luceneGenerationStore == null) {
            return;
        }
        Optional<String> live = luceneGenerationStore.getCurrentGeneration(safeRepoId);
        if (!hadLiveLuceneGen) {
            if (live.isPresent() && !live.get().isBlank()) {
                throw new EnrichmentGenerationFenceException(
                        "Concurrent Stage 1 re-index published sparse generation '" + live.get().trim()
                                + "' for legacy repository '" + safeRepoId + "'; aborting Stage 2 publication.");
            }
            Optional<RepositoryEnrichmentState> current = enrichmentStateStore.findByRepositoryId(safeRepoId);
            if (current.isPresent() && !targetSparseGenId.equals(current.get().sparseGenerationId())) {
                throw new EnrichmentGenerationFenceException(
                        "Concurrent Stage 1 re-index moved generation for '" + safeRepoId + "' from '"
                                + targetSparseGenId + "' to '" + current.get().sparseGenerationId()
                                + "'; aborting Stage 2 publication.");
            }
            return;
        }
        if (live.isEmpty() || !targetSparseGenId.equals(live.get().trim())) {
            throw new EnrichmentGenerationFenceException(
                    "Concurrent Stage 1 re-index moved sparse generation for '" + safeRepoId + "' from '"
                            + targetSparseGenId + "' to '" + live.orElse("NONE") + "'; aborting Stage 2 publication.");
        }
    }

    private void discardStagingSafely(CallSiteIndexStore.StagingSession callSiteSession,
                                      CodeGraphService.Stage2GraphSession graphSession,
                                      String reason) {
        if (callSiteSession != null && callSiteIndexStore != null) {
            try {
                callSiteIndexStore.discardGeneration(callSiteSession);
            } catch (Exception e) {
                log.debug("Ignoring error discarding call-site session: {}", e.getMessage());
            }
        }
        if (graphSession != null && codeGraphService != null) {
            try {
                codeGraphService.discardStage2Session(graphSession, reason);
            } catch (Exception e) {
                log.debug("Ignoring error discarding Stage 2 graph session: {}", e.getMessage());
            }
        }
    }

    private static void appendDiagnosticNote(List<String> notes, String note) {
        String trimmed = trimToNull(note);
        if (trimmed == null) {
            return;
        }
        synchronized (notes) {
            if (notes.size() < MAX_DIAGNOSTIC_NOTES) {
                notes.add(trimmed);
            }
        }
    }

    private static String relativeTelemetryPath(Path workspaceRoot, Path file) {
        if (file == null) {
            return "<unknown>";
        }
        try {
            if (workspaceRoot != null) {
                Path normRoot = workspaceRoot.toAbsolutePath().normalize();
                Path normFile = file.toAbsolutePath().normalize();
                if (normFile.startsWith(normRoot)) {
                    return normRoot.relativize(normFile).toString().replace('\\', '/');
                }
            }
        } catch (Exception ignored) {
            // Fall back to filename below
        }
        return file.getFileName() != null ? file.getFileName().toString() : file.toString();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
