package com.shravan.jcode_intelligence.service.enrichment;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.Problem;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Unified Stage 2 structural enrichment orchestrator building {@link CallSiteIndexStore}
 * and {@link CodeGraphService} generations directly against an already-published Stage 1
 * {@code sparseGenerationId} without re-embedding vectors or modifying Stage 1 stores.
 */
@Service
public class StructuralEnrichmentService {

    private static final Logger log = LoggerFactory.getLogger(StructuralEnrichmentService.class);
    /**
     * Bounded single-writer queue capacity measured in queued files ({@link FileExtractionPayload} items,
     * excluding the sentinel {@code POISON} end marker), not bytes.
     */
    public static final int DEFAULT_WRITER_QUEUE_CAPACITY = 16;
    public static final int DEFAULT_LARGE_REPO_WORKER_CAP = 2;
    public static final double DEFAULT_MIN_READY_COVERAGE_RATIO = 0.95;
    public static final int LARGE_REPO_SOURCE_ROOTS_THRESHOLD = 64;
    public static final int LARGE_REPO_FILES_THRESHOLD = 5_000;
    private static final int MAX_DIAGNOSTIC_NOTES = 10;
    private static final int MAX_PARSE_PROBLEMS_LOGGED = 3;
    private static final int MAX_PARSE_PROBLEM_CHARS = 240;
    private static final String DEFAULT_OOM_MESSAGE = "Stage 2 failed: OutOfMemoryError";
    private static final String DEFAULT_FAILED_MESSAGE = "Stage 2 enrichment failed";

    static final FileExtractionPayload POISON = new FileExtractionPayload(null, null, true);

    record FileExtractionPayload(
            List<CallSiteRecord> callSites,
            CodeGraphExtractor.FileObservations graphObs,
            boolean poison) {
    }

    private record WorkerContextState(
            TypeSolverSupport.WorkerSolverHandle solverHandle,
            CallSiteExtractor.ExtractionContext callSiteCtx,
            CodeGraphExtractor.ExtractionContext graphCtx,
            JavaParser javaParser) implements AutoCloseable {
        @Override
        public void close() {
            if (solverHandle != null) {
                solverHandle.close();
            }
        }
    }

    private static final class WorkerExtractionBundle implements AutoCloseable {
        private final Supplier<WorkerContextState> contextFactory;
        private final int rotationFiles;
        private final AtomicBoolean rotationSuppressed;
        private final AtomicInteger peakParsedFilesOccupancy;
        private final AtomicInteger totalFacadeEvictions;
        private final AtomicInteger totalSolverRotations;
        private WorkerContextState activeContext;
        private int processedSinceRotation = 0;
        private boolean pendingRotation = false;

        private WorkerExtractionBundle(Supplier<WorkerContextState> contextFactory,
                                       int rotationFiles,
                                       AtomicBoolean rotationSuppressed,
                                       AtomicInteger peakParsedFilesOccupancy,
                                       AtomicInteger totalFacadeEvictions,
                                       AtomicInteger totalSolverRotations) {
            this.contextFactory = contextFactory;
            this.rotationFiles = rotationFiles;
            this.rotationSuppressed = rotationSuppressed;
            this.peakParsedFilesOccupancy = peakParsedFilesOccupancy;
            this.totalFacadeEvictions = totalFacadeEvictions;
            this.totalSolverRotations = totalSolverRotations;
            this.activeContext = contextFactory.get();
        }

        private WorkerContextState acquireActiveContext() {
            if (activeContext == null) {
                activeContext = contextFactory.get();
                if (pendingRotation) {
                    totalSolverRotations.incrementAndGet();
                    pendingRotation = false;
                }
                processedSinceRotation = 0;
            }
            return activeContext;
        }

        private void completeFileAndMaybeRotate() {
            processedSinceRotation++;
            if (rotationFiles > 0
                    && processedSinceRotation >= rotationFiles
                    && !rotationSuppressed.get()) {
                retireActiveContext();
                if (!rotationSuppressed.get()) {
                    pendingRotation = true;
                } else {
                    // Unsafe facade eviction already logged WARN and suppressed further rotation; keep any single
                    // subsequent context pinned for the remainder of the attempt rather than rotating repeatedly.
                    pendingRotation = false;
                }
            }
        }

        private void retireActiveContext() {
            WorkerContextState retiring = activeContext;
            activeContext = null;
            if (retiring == null) {
                return;
            }
            try {
                retiring.close();
            } finally {
                TypeSolverSupport.WorkerSolverHandle handle = retiring.solverHandle();
                if (handle != null) {
                    peakParsedFilesOccupancy.accumulateAndGet(handle.getPeakParsedFilesOccupancy(), Math::max);
                    totalFacadeEvictions.addAndGet(handle.getLastEvictionCount());
                }
            }
        }

        @Override
        public void close() {
            retireActiveContext();
        }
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

    private volatile Runnable writerQueueFullObserver;

    void setWriterQueueFullObserver(Runnable observer) {
        this.writerQueueFullObserver = observer;
    }

    private volatile int workerCount = TypeSolverSupport.DEFAULT_MAX_WORKERS;
    private volatile int largeRepoWorkerCap = DEFAULT_LARGE_REPO_WORKER_CAP;
    private volatile int writerQueueCapacity = DEFAULT_WRITER_QUEUE_CAPACITY;
    private volatile int solverParsedFilesCacheLimit = TypeSolverSupport.DEFAULT_SOLVER_PARSED_FILES_CACHE_LIMIT;
    private volatile int solverRotationFiles = TypeSolverSupport.DEFAULT_SOLVER_ROTATION_FILES;
    private volatile double minReadyCoverageRatio = DEFAULT_MIN_READY_COVERAGE_RATIO;
    private volatile TypeSolverSupport.SolverLifecycleMetrics lastAttemptSolverMetrics =
            new TypeSolverSupport.SolverLifecycleMetrics(0, 0, 0);
    private volatile long executorShutdownWaitMillis = TypeSolverSupport.DEFAULT_EXECUTOR_SHUTDOWN_WAIT_MS;
    private volatile long teardownLogCooldownMillis = TypeSolverSupport.DEFAULT_TEARDOWN_LOG_COOLDOWN_MS;
    private volatile TypeSolverSupport.ExecutorFactory extractionExecutorFactory;
    private volatile Function<String, ExecutorService> writerExecutorFactory;
    private volatile BiConsumer<String, Long> teardownTimeoutObserver;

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
     * Sets the adaptive worker cap applied when {@code sourceRoots > 64} or {@code eligibleFiles > 5000}
     * ({@code 0} disables the adaptive cap).
     *
     * @param largeRepoWorkerCap maximum extraction workers for large repos ({@code >= 0})
     */
    @Value("${astra.enrichment.large-repo-worker-cap:2}")
    public void setLargeRepoWorkerCap(int largeRepoWorkerCap) {
        if (largeRepoWorkerCap < 0) {
            throw new IllegalArgumentException(
                    "astra.enrichment.large-repo-worker-cap must be >= 0, got: " + largeRepoWorkerCap);
        }
        this.largeRepoWorkerCap = largeRepoWorkerCap;
    }

    /**
     * Sets the bounded blocking queue capacity between extraction workers and the single writer thread,
     * measured in files (not bytes).
     *
     * @param writerQueueCapacity queue capacity in files (bounds unbuffered heap retention)
     */
    @Value("${astra.enrichment.writer-queue-capacity:16}")
    public void setWriterQueueCapacity(int writerQueueCapacity) {
        this.writerQueueCapacity = Math.max(1, writerQueueCapacity);
    }

    /**
     * Sets the shared per-worker {@code JavaParserTypeSolver} parsed-files LRU capacity.
     *
     * @param solverParsedFilesCacheLimit cache limit per worker across all source roots ({@code >= 1})
     */
    @Value("${astra.enrichment.solver-parsed-files-cache-limit:192}")
    public void setSolverParsedFilesCacheLimit(int solverParsedFilesCacheLimit) {
        if (solverParsedFilesCacheLimit < 1) {
            throw new IllegalArgumentException(
                    "astra.enrichment.solver-parsed-files-cache-limit must be >= 1, got: " + solverParsedFilesCacheLimit);
        }
        this.solverParsedFilesCacheLimit = solverParsedFilesCacheLimit;
    }

    /**
     * Sets the per-worker processed-file threshold after which a worker's solver tree and caches are
     * retired and evicted ({@code 0} disables periodic rotation).
     *
     * @param solverRotationFiles processed files before rotation ({@code >= 0})
     */
    @Value("${astra.enrichment.solver-rotation-files:500}")
    public void setSolverRotationFiles(int solverRotationFiles) {
        if (solverRotationFiles < 0) {
            throw new IllegalArgumentException(
                    "astra.enrichment.solver-rotation-files must be >= 0, got: " + solverRotationFiles);
        }
        this.solverRotationFiles = solverRotationFiles;
    }

    /**
     * Sets the minimum fraction of eligible source files that must parse and enrich cleanly for Stage 2
     * to classify the resulting generation as {@code READY} rather than {@code DEGRADED} (default {@code 0.95}).
     * Structural/store failures and empty-graph runs remain {@code DEGRADED} regardless of coverage ratio.
     *
     * @param minReadyCoverageRatio coverage threshold in {@code [0.0, 1.0]}
     */
    @Value("${astra.enrichment.min-ready-coverage-ratio:0.95}")
    public void setMinReadyCoverageRatio(double minReadyCoverageRatio) {
        if (!Double.isFinite(minReadyCoverageRatio)
                || minReadyCoverageRatio < 0.0 || minReadyCoverageRatio > 1.0) {
            throw new IllegalArgumentException(
                    "astra.enrichment.min-ready-coverage-ratio must be in [0.0, 1.0], got: " + minReadyCoverageRatio);
        }
        this.minReadyCoverageRatio = minReadyCoverageRatio;
    }

    /**
     * Returns numeric solver cache/rotation metrics captured from active and retired contexts during
     * the most recent Stage 2 extraction attempt.
     */
    public TypeSolverSupport.SolverLifecycleMetrics getLastAttemptSolverMetrics() {
        return lastAttemptSolverMetrics;
    }

    /**
     * Configures the bounded per-executor teardown wait interval (default {@code 15_000 ms}) before
     * logging rate-limited {@code ERROR} alerts while waiting for worker/writer termination.
     */
    public void setExecutorShutdownWaitMillis(long executorShutdownWaitMillis) {
        this.executorShutdownWaitMillis = executorShutdownWaitMillis > 0
                ? executorShutdownWaitMillis
                : TypeSolverSupport.DEFAULT_EXECUTOR_SHUTDOWN_WAIT_MS;
    }

    /**
     * Configures minimum cooldown between repeated teardown deadline {@code ERROR} logs (test seam).
     */
    public void setTeardownLogCooldownMillis(long teardownLogCooldownMillis) {
        this.teardownLogCooldownMillis = teardownLogCooldownMillis > 0
                ? teardownLogCooldownMillis
                : TypeSolverSupport.DEFAULT_TEARDOWN_LOG_COOLDOWN_MS;
    }

    /**
     * Test seam injecting a custom extraction executor factory. Passing {@code null} restores defaults.
     */
    public void setExtractionExecutorFactory(TypeSolverSupport.ExecutorFactory extractionExecutorFactory) {
        this.extractionExecutorFactory = extractionExecutorFactory;
    }

    /**
     * Test seam injecting a custom single-writer executor factory. Passing {@code null} restores defaults.
     */
    public void setWriterExecutorFactory(Function<String, ExecutorService> writerExecutorFactory) {
        this.writerExecutorFactory = writerExecutorFactory;
    }

    /**
     * Test seam observing rate-limited teardown wait deadline {@code ERROR} expiries.
     */
    public void setTeardownTimeoutObserver(BiConsumer<String, Long> teardownTimeoutObserver) {
        this.teardownTimeoutObserver = teardownTimeoutObserver;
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

        long acquireMs = 0L;
        long hydrateMs = 0L;
        long extractMs = 0L;
        long publishMs = 0L;
        Path tempCloneDir = null;
        String targetSparseGenId = null;
        boolean buildingMarked = false;
        String buildingAttemptToken = null;
        boolean recordFailureOnError = false;
        final AtomicBoolean failurePersisted = new AtomicBoolean(false);
        final TypeSolverSupport.AttemptControl stage2AttemptControl = new TypeSolverSupport.AttemptControl();
        final AtomicReference<TypeSolverSupport.SolverLifecycleMetrics> attemptMetricsRef = new AtomicReference<>();
        Throwable primaryFailure = null;
        CallSiteIndexStore.StagingSession callSiteSession = null;
        CodeGraphService.Stage2GraphSession graphSession = null;

        concurrencyManager.acquireOrThrow(safeRepoId);
        try {
            acquireMs = System.currentTimeMillis() - startTime;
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
            Path effectiveWorkspacePath = resolveEffectiveWorkspacePath(activeState, overrideProjectPath);
            verifyPreExtractionParity(
                    safeRepoId, targetSparseGenId, activeState, overrideProjectPath,
                    effectiveWorkspacePath, legacyVectorGeneration);
            ResolvedWorkspace workspace = resolveWorkspace(safeRepoId, activeState, overrideProjectPath);
            tempCloneDir = workspace.tempCloneDir();
            Path workspaceRoot = workspace.workspaceRoot();
            String effectiveRevision = workspace.revision();

            logStage2Start(safeRepoId, targetSparseGenId, legacyVectorGeneration, activeState, workspace);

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

            final double attemptMinReadyCoverageRatio = this.minReadyCoverageRatio;
            AtomicBoolean partialDegraded = new AtomicBoolean(false);
            AtomicInteger failedFileCount = new AtomicInteger(0);
            Map<String, WorkspaceFingerprint.FileEntry> observedFileDigests = new java.util.concurrent.ConcurrentHashMap<>();
            Map<String, WorkspaceFingerprint.FileEntry> solverFileDigests = new java.util.concurrent.ConcurrentHashMap<>();
            AtomicBoolean solverDigestConflict = new AtomicBoolean(false);
            long extractStart = System.currentTimeMillis();
            if (!eligibleFiles.isEmpty() && (callSiteSession != null || (graphSession != null && graphSession.isCoherentSoFar()))) {
                final String targetGenForCallback = targetSparseGenId;
                final String attemptTokenForCallback = buildingAttemptToken;
                final Runnable persistFailureBeforeWait = () -> {
                    if (attemptTokenForCallback != null
                            && targetGenForCallback != null
                            && failurePersisted.compareAndSet(false, true)) {
                        markFailedBestEffort(
                                safeRepoId,
                                targetGenForCallback,
                                attemptTokenForCallback,
                                failureMessageFor(stage2AttemptControl.getFirstFatal()));
                    }
                };
                runSingleParseWorkersWithBoundedWriter(
                        safeRepoId,
                        workspaceRoot,
                        targetSparseGenId,
                        effectiveRevision,
                        eligibleFiles,
                        callSiteSession,
                        graphSession,
                        partialDegraded,
                        failedFileCount,
                        diagnosticNotes,
                        observedFileDigests,
                        solverFileDigests,
                        solverDigestConflict,
                        stage2AttemptControl,
                        persistFailureBeforeWait,
                        attemptMetricsRef);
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
                if (targetSparseGenId != null && failurePersisted.compareAndSet(false, true)) {
                    markFailedBestEffort(safeRepoId, targetSparseGenId, buildingAttemptToken, reason);
                }
                buildingMarked = false;
                recordFailureOnError = false;
                throw new IllegalStateException(reason);
            }

            int totalEligibleFiles = eligibleFiles.size();
            int missedFiles = Math.min(totalEligibleFiles, failedFileCount.get());
            int coveredFiles = Math.max(0, totalEligibleFiles - missedFiles);
            double coverageRatio = totalEligibleFiles > 0
                    ? (double) coveredFiles / totalEligibleFiles
                    : 1.0;
            String coveragePct = String.format(java.util.Locale.ROOT, "%.1f%%", coverageRatio * 100.0);
            boolean partialFailure = missedFiles > 0 || partialDegraded.get();
            boolean coverageBelowThreshold = partialFailure && coverageRatio < attemptMinReadyCoverageRatio;
            boolean zeroUsableGraphOnFailure = partialFailure
                    && codeGraphService != null
                    && graphPublished
                    && graphNodeCount == 0
                    && graphEdgeCount == 0;

            if (missedFiles > 0) {
                appendDiagnosticNote(diagnosticNotes, String.format(
                        java.util.Locale.ROOT,
                        "Partial file coverage: %d/%d files enriched (%s, skipped/failed=%d, threshold=%.1f%%)",
                        coveredFiles, totalEligibleFiles, coveragePct, missedFiles,
                        attemptMinReadyCoverageRatio * 100.0));
            }

            EnrichmentStatus finalStatus = (callSiteRequiredAndFailed
                    || graphRequiredAndFailed
                    || zeroUsableGraphOnFailure
                    || coverageBelowThreshold)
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
            String message;
            if (finalStatus == EnrichmentStatus.READY) {
                message = missedFiles > 0
                        ? String.format(java.util.Locale.ROOT,
                                "Stage 2 structural enrichment completed (coverage=%s, skippedFiles=%d/%d).",
                                coveragePct, missedFiles, totalEligibleFiles)
                        : "Stage 2 structural enrichment completed.";
            } else {
                message = "Stage 2 structural enrichment completed with warnings: "
                        + (diagnosticSummary != null ? diagnosticSummary : "partial degradation");
            }

            if (finalStatus == EnrichmentStatus.READY) {
                log.info("[STAGE-2 READY] repo='{}' sparseGen='{}' callSites={} graphNodes={} graphEdges={} failedFiles={} coverage={} acquireMs={} hydrateMs={} extractMs={} publishMs={} totalMs={}",
                        safeRepoId, targetSparseGenId, callSiteCount, graphNodeCount, graphEdgeCount,
                        missedFiles, coveragePct,
                        acquireMs, hydrateMs, extractMs, publishMs, durationMs);
            } else {
                log.warn("[STAGE-2 DEGRADED] repo='{}' sparseGen='{}' callSites={} graphNodes={} graphEdges={} failedFiles={} coverage={} acquireMs={} hydrateMs={} extractMs={} publishMs={} totalMs={} reason='{}'",
                        safeRepoId, targetSparseGenId, callSiteCount, graphNodeCount, graphEdgeCount,
                        missedFiles, coveragePct,
                        acquireMs, hydrateMs, extractMs, publishMs, durationMs,
                        diagnosticSummary != null ? diagnosticSummary : "partial degradation");
            }
            logAttemptMetricsIfAvailable(safeRepoId, finalStatus.name(), attemptMetricsRef.get());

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
        } catch (Error err) {
            primaryFailure = err;
            if (buildingMarked && buildingAttemptToken != null
                    && targetSparseGenId != null
                    && failurePersisted.compareAndSet(false, true)) {
                markFailedBestEffort(safeRepoId, targetSparseGenId, buildingAttemptToken, failureMessageFor(err));
            }
            long totalMs = System.currentTimeMillis() - startTime;
            try {
                log.error("[STAGE-2 FAILED] repo='{}' error='{}' acquireMs={} hydrateMs={} extractMs={} publishMs={} totalMs={}",
                        safeRepoId, failureMessageFor(err), acquireMs, hydrateMs, extractMs, publishMs, totalMs);
                if (!(err instanceof OutOfMemoryError)) {
                    logAttemptMetricsIfAvailable(safeRepoId, EnrichmentStatus.FAILED.name(), attemptMetricsRef.get());
                }
            } catch (Throwable ignored) {
            }
            throw err;
        } catch (Throwable t) {
            primaryFailure = t;
            String failureMsg = failureMessageFor(t);
            if ((recordFailureOnError || buildingMarked)
                    && targetSparseGenId != null
                    && failurePersisted.compareAndSet(false, true)) {
                if (buildingMarked && buildingAttemptToken != null) {
                    markFailedBestEffort(safeRepoId, targetSparseGenId, buildingAttemptToken, failureMsg);
                } else if (!buildingMarked) {
                    enrichmentStateStore.recordPreflightFailureSafely(safeRepoId, targetSparseGenId, failureMsg);
                }
            }
            long totalMs = System.currentTimeMillis() - startTime;
            log.warn("[STAGE-2 FAILED] repo='{}' error='{}' acquireMs={} hydrateMs={} extractMs={} publishMs={} totalMs={}",
                    safeRepoId, failureMsg, acquireMs, hydrateMs, extractMs, publishMs, totalMs);
            logAttemptMetricsIfAvailable(safeRepoId, EnrichmentStatus.FAILED.name(), attemptMetricsRef.get());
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
            // Cleanup ordering invariant:
            // discard failed staging -> delete Stage 2-owned clone only -> release attempt ownership -> release repository lock -> restore interrupt
            try {
                if (callSiteSession != null || graphSession != null) {
                    discardStagingSafely(callSiteSession, graphSession, failureMessageFor(primaryFailure));
                }
            } catch (Throwable cleanupErr) {
                logCleanupFailureSafely(safeRepoId, "discard-staging", cleanupErr);
            }
            if (tempCloneDir != null && gitService != null) {
                try {
                    long cleanupStart = System.currentTimeMillis();
                    gitService.cleanupRepository(tempCloneDir, true);
                    long cleanupElapsedMs = System.currentTimeMillis() - cleanupStart;
                    log.info("[STAGE-2 CLEANUP] repo='{}' tempDir='{}' elapsedMs={}",
                            safeRepoId, tempCloneDir, cleanupElapsedMs);
                } catch (Throwable cleanupErr) {
                    logCleanupFailureSafely(safeRepoId, "temp-clone", cleanupErr);
                }
            }
            try {
                enrichmentStateStore.releaseBuildingAttemptOwnership(safeRepoId, buildingAttemptToken);
            } catch (Throwable cleanupErr) {
                logCleanupFailureSafely(safeRepoId, "attempt-ownership", cleanupErr);
            }
            try {
                concurrencyManager.release(safeRepoId);
            } catch (Throwable cleanupErr) {
                logCleanupFailureSafely(safeRepoId, "repository-lock", cleanupErr);
            }
            if (stage2AttemptControl.isCoordinatorInterrupted()) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void logStage2Start(String repoId,
                                String sparseGenerationId,
                                boolean legacyPgVector,
                                RepositoryEnrichmentState state,
                                ResolvedWorkspace workspace) {
        boolean gitClone = workspace.tempCloneDir() != null;
        String pinnedSha = gitClone ? trimToNull(state.commitSha()) : null;
        String source = gitClone
                ? (pinnedSha == null ? "GIT_BRANCH_CLONE" : "GIT_PINNED_COMMIT")
                : "LOCAL_WORKSPACE";
        String branch = gitClone ? trimToNull(state.gitBranch()) : null;
        log.info("[STAGE-2 START] repo='{}' reusingStage1Gen='{}' source={} branch='{}' commit='{}' "
                        + "path='{}' legacyPgVector={} reEmbedding=false workspacePurpose=AST_RESOLUTION",
                repoId, sparseGenerationId, source, branch != null ? branch : (gitClone ? "HEAD" : "-"),
                workspace.revision() != null ? workspace.revision() : "-", workspace.workspaceRoot(), legacyPgVector);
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
        if (activeState.sourceType() == EnrichmentSourceType.GIT
                && overrideProjectPath == null
                && trimToNull(activeState.commitSha()) == null
                && expectedFp == null) {
            throw new EnrichmentSourceException(
                    "Recorded GIT provenance for repository '" + safeRepoId
                            + "' has neither commitSha nor workspaceFingerprint; refusing unpinned clone. "
                            + "Re-index Stage 1 to restore provenance.");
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
            String expectedFp = trimToNull(state.workspaceFingerprint());
            if (expectedSha == null && expectedFp == null) {
                throw new EnrichmentSourceException(
                        "Recorded GIT provenance for repository '" + safeRepoId
                                + "' has neither commitSha nor workspaceFingerprint; refusing unpinned clone. "
                                + "Re-index Stage 1 to restore provenance.");
            }
            if (gitService == null) {
                throw new EnrichmentSourceException(
                        "GitService is unavailable to clone repository '" + safeRepoId + "' from " + gitUrl);
            }
            Path cloneDir;
            try {
                String branch = trimToNull(state.gitBranch());
                cloneDir = expectedSha == null
                        ? gitService.cloneRepository(gitUrl, branch)
                        : gitService.cloneRepositoryAtCommit(gitUrl, branch, expectedSha);
            } catch (IllegalArgumentException e) {
                throw new EnrichmentSourceException(
                        "Invalid recorded Git source for repository '" + safeRepoId + "': " + e.getMessage(), e);
            } catch (IOException e) {
                throw new EnrichmentSourceException(
                        "Failed to clone Git source '" + gitUrl + "' for repository '" + safeRepoId + "': " + e.getMessage(),
                        e);
            }
            boolean verified = false;
            try {
                GitService.GitOriginMetadata clonedMeta = gitService.resolveRepositoryOrigin(cloneDir);
                String clonedSha = clonedMeta != null ? trimToNull(clonedMeta.commitSha()) : null;
                if (expectedSha != null && !expectedSha.equalsIgnoreCase(clonedSha)) {
                    throw new EnrichmentSourceException(
                            "Git commit SHA mismatch for repository '" + safeRepoId + "': expected '"
                                    + expectedSha + "' but checkout HEAD is '" + clonedSha + "'");
                }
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
                ResolvedWorkspace workspace = new ResolvedWorkspace(cloneDir, cloneDir, clonedSha);
                verified = true;
                return workspace;
            } catch (IOException ex) {
                throw new EnrichmentSourceException(
                        "Failed to verify cloned Git workspace for repository '" + safeRepoId + "': " + ex.getMessage(),
                        ex);
            } finally {
                if (!verified) {
                    gitService.cleanupRepository(cloneDir, true);
                }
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
            AtomicInteger failedFileCount,
            List<String> diagnosticNotes,
            Map<String, WorkspaceFingerprint.FileEntry> observedDigests,
            Map<String, WorkspaceFingerprint.FileEntry> solverDigests,
            AtomicBoolean solverDigestConflict,
            TypeSolverSupport.AttemptControl attemptControl,
            Runnable onFailureBeforeWait,
            AtomicReference<TypeSolverSupport.SolverLifecycleMetrics> attemptMetricsOut) throws Exception {

        if (Thread.interrupted()) {
            attemptControl.markCoordinatorInterrupted();
            attemptControl.recordFailure(new IllegalStateException("Stage 2 enrichment interrupted"));
            if (onFailureBeforeWait != null) {
                onFailureBeforeWait.run();
            }
            rethrowFailure(attemptControl.getFirstFatal());
        }

        // Capture all Stage 2 tuning knobs once per attempt so runtime execution and logs agree.
        final int attemptConfiguredWorkerCount = this.workerCount;
        final int attemptLargeRepoWorkerCap = this.largeRepoWorkerCap;
        final int attemptWriterQueueCapacity = this.writerQueueCapacity;
        final int attemptParsedFilesCacheLimit = this.solverParsedFilesCacheLimit;
        final int attemptRotationFiles = this.solverRotationFiles;

        Set<Path> sourceRoots = TypeSolverSupport.inferSourceRoots(workspaceRoot, eligibleFiles);
        TypeSolverSupport.Stage2SourceIndex sources = TypeSolverSupport.indexStage2SourcesFromRoots(sourceRoots, eligibleFiles);
        final int requestedWorkers = resolveStage2RequestedWorkerCap(
                attemptConfiguredWorkerCount, attemptLargeRepoWorkerCap, sourceRoots.size(), eligibleFiles.size());
        final int actualWorkers = TypeSolverSupport.computeEffectiveWorkers(requestedWorkers, eligibleFiles.size());
        long maxHeapBytes = Runtime.getRuntime().maxMemory();
        long maxHeapMiB = (maxHeapBytes == Long.MAX_VALUE || maxHeapBytes <= 0L)
                ? -1L
                : (maxHeapBytes / (1024L * 1024L));
        log.info("[STAGE-2 CONFIG] repo='{}' sourceRoots={} eligibleFiles={} actualWorkers={} writerQueueCapacity={} maxHeapMiB={} parsedFilesCacheLimit={} solverRotationFiles={}",
                safeRepoId, sourceRoots.size(), eligibleFiles.size(), actualWorkers,
                attemptWriterQueueCapacity, maxHeapMiB, attemptParsedFilesCacheLimit, attemptRotationFiles);

        String callSiteGenId = callSiteSession != null ? callSiteSession.getGenerationId() : null;
        String graphGenId = graphSession != null ? graphSession.getGenerationId() : null;
        final AtomicBoolean unsafeFacadeWarningLogged = new AtomicBoolean(false);
        final AtomicBoolean rotationSuppressed = new AtomicBoolean(false);
        final AtomicInteger peakParsedFilesOccupancy = new AtomicInteger(0);
        final AtomicInteger totalFacadeEvictions = new AtomicInteger(0);
        final AtomicInteger totalSolverRotations = new AtomicInteger(0);
        final Consumer<WorkspaceFingerprint.FileEntry> attemptDigestRecorder = entry -> {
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

        WriterBlockingQueue queue = new WriterBlockingQueue(attemptWriterQueueCapacity, writerQueueFullObserver);
        Stage2Progress progress = new Stage2Progress(safeRepoId, eligibleFiles.size(), queue, totalSolverRotations);
        AtomicBoolean writerAborted = new AtomicBoolean(false);
        ExecutorService writerExecutor = null;
        boolean writerCompletedNormally = false;

        try {
            writerExecutor = createWriterExecutor(safeRepoId);
            Objects.requireNonNull(writerExecutor, "writerExecutorFactory returned null");
            final ExecutorService activeWriterExecutor = writerExecutor;
            attemptControl.onCancel(() -> {
                queue.wakeWaiters(POISON);
                TypeSolverSupport.shutDownExecutor(activeWriterExecutor, attemptControl);
            });

            Future<?> writerFuture = writerExecutor.submit(() -> {
                boolean seenPoison = false;
                try {
                    while (!attemptControl.isCancelled() && !Thread.currentThread().isInterrupted()) {
                        FileExtractionPayload item = queue.poll(Stage2Progress.INTERVAL_NANOS);
                        progress.reportIfDue();
                        if (item == null) {
                            continue;
                        }
                        if (item.poison()) {
                            seenPoison = true;
                            break;
                        }
                        if (attemptControl.isCancelled() || Thread.currentThread().isInterrupted()) {
                            break;
                        }
                        if (callSiteSession != null && item.callSites() != null && !item.callSites().isEmpty()) {
                            callSiteIndexStore.addRecords(callSiteSession, item.callSites());
                        }
                        if (attemptControl.isCancelled() || Thread.currentThread().isInterrupted()) {
                            break;
                        }
                        if (graphSession != null && graphSession.isCoherentSoFar() && item.graphObs() != null) {
                            codeGraphService.recordStage2FileObservations(graphSession, item.graphObs());
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Throwable t) {
                    if (!(attemptControl.isCancelled() && TypeSolverSupport.isCancellationOrInterrupt(t))) {
                        attemptControl.recordFailure(t);
                    }
                } finally {
                    writerAborted.set(true);
                    if (!seenPoison && !attemptControl.isCancelled() && attemptControl.getFirstFatal() == null) {
                        attemptControl.recordFailure(
                                new IllegalStateException("Stage 2 writer terminated unexpectedly before draining queue"));
                    }
                }
            });

            TypeSolverSupport.WorkerExecutionOptions workerOpts = new TypeSolverSupport.WorkerExecutionOptions(
                    attemptControl,
                    true,
                    executorShutdownWaitMillis,
                    teardownLogCooldownMillis,
                    extractionExecutorFactory,
                    () -> {
                        try {
                            queue.wakeWaiters(POISON);
                        } finally {
                            TypeSolverSupport.shutDownExecutor(activeWriterExecutor, attemptControl);
                            TypeSolverSupport.runTeardownCallback(onFailureBeforeWait, attemptControl);
                        }
                    },
                    teardownTimeoutObserver,
                    false);

            Supplier<WorkerContextState> contextStateFactory = () -> {
                TypeSolverSupport.WorkerSolverHandle solverHandle = TypeSolverSupport.createIndexedStage2SolverHandle(
                        sources,
                        workspaceRoot,
                        attemptDigestRecorder,
                        attemptParsedFilesCacheLimit,
                        unsafeFacadeWarningLogged,
                        rotationSuppressed);
                try {
                    solverHandle.trackParsedFiles(progress.parsedFiles);
                    TypeSolver solver = solverHandle.typeSolver();
                    JavaParser javaParser = createWorkerJavaParser(solver);
                    CallSiteExtractor.ExtractionContext csCtx = (callSiteSession != null)
                            ? callSiteExtractor.createContextWithParser(
                                    workspaceRoot, solver, javaParser, safeRepoId, callSiteGenId, effectiveRevision)
                            : null;
                    CodeGraphExtractor.ExtractionContext cgCtx = (graphSession != null)
                            ? codeGraphExtractor.createContextWithParser(
                                    workspaceRoot, solver, javaParser, safeRepoId, graphGenId)
                            : null;
                    return new WorkerContextState(solverHandle, csCtx, cgCtx, javaParser);
                } catch (Throwable t) {
                    try {
                        solverHandle.close();
                    } finally {
                        peakParsedFilesOccupancy.accumulateAndGet(solverHandle.getPeakParsedFilesOccupancy(), Math::max);
                        totalFacadeEvictions.addAndGet(solverHandle.getLastEvictionCount());
                    }
                    throw t;
                }
            };

            TypeSolverSupport.forEachFileWithPerWorkerContext(
                    "stage2-enrichment",
                    safeRepoId,
                    workspaceRoot,
                    eligibleFiles,
                    actualWorkers,
                    () -> new WorkerExtractionBundle(
                            contextStateFactory,
                            attemptRotationFiles,
                            rotationSuppressed,
                            peakParsedFilesOccupancy,
                            totalFacadeEvictions,
                            totalSolverRotations),
                    (bundle, file) -> {
                        if (attemptControl.isCancelled() || Thread.currentThread().isInterrupted()) {
                            return;
                        }
                        if (writerAborted.get()) {
                            if (attemptControl.getFirstFatal() == null) {
                                attemptControl.recordFailure(
                                        new IllegalStateException("Stage 2 writer terminated early"));
                            } else {
                                attemptControl.cancel();
                            }
                            return;
                        }
                        progress.activeWorkers.incrementAndGet();
                        try {
                            WorkerContextState ctxState = bundle.acquireActiveContext();
                            CompilationUnit cu;
                            try {
                                if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
                                    log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='IOException: unreadable file'",
                                            safeRepoId, Thread.currentThread().getName(), relativeTelemetryPath(workspaceRoot, file));
                                    partialDegraded.set(true);
                                    failedFileCount.incrementAndGet();
                                    appendDiagnosticNote(diagnosticNotes, "Unreadable file: " + file.getFileName());
                                    return;
                                }
                                ParseResult<CompilationUnit> parseResult = parseWorkerFile(
                                        ctxState.javaParser(), workspaceRoot, file, observedDigests);
                                if (!parseResult.isSuccessful() || parseResult.getResult().isEmpty()) {
                                    String relFile = relativeTelemetryPath(workspaceRoot, file);
                                    String diagnostics = formatParseFailureDiagnostics(parseResult);
                                    log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='ParseFailure({})'",
                                            safeRepoId, Thread.currentThread().getName(), relFile, diagnostics);
                                    partialDegraded.set(true);
                                    failedFileCount.incrementAndGet();
                                    appendDiagnosticNote(diagnosticNotes, "Unparseable file: " + relFile);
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
                                failedFileCount.incrementAndGet();
                                appendDiagnosticNote(diagnosticNotes, "Parse failed in " + file.getFileName() + ": " + e.getMessage());
                                return;
                            }

                            if (attemptControl.isCancelled() || Thread.currentThread().isInterrupted()) {
                                return;
                            }

                            boolean fileHadExtractionError = false;
                            List<CallSiteRecord> callSites = List.of();
                            if (ctxState.callSiteCtx() != null) {
                                try {
                                    callSites = callSiteExtractor.extractFromCompilationUnit(ctxState.callSiteCtx(), file, cu);
                                } catch (VirtualMachineError vme) {
                                    throw vme;
                                } catch (Exception | LinkageError e) {
                                    log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='{}: {}'",
                                            safeRepoId, Thread.currentThread().getName(),
                                            relativeTelemetryPath(workspaceRoot, file),
                                            e.getClass().getSimpleName(), e.getMessage());
                                    partialDegraded.set(true);
                                    fileHadExtractionError = true;
                                    appendDiagnosticNote(diagnosticNotes,
                                            "Call-site failed in " + file.getFileName() + ": " + e.getMessage());
                                }
                            }

                            if (attemptControl.isCancelled() || Thread.currentThread().isInterrupted()) {
                                return;
                            }

                            CodeGraphExtractor.FileObservations graphObs = null;
                            if (ctxState.graphCtx() != null) {
                                try {
                                    graphObs = codeGraphExtractor.extractFromCompilationUnit(ctxState.graphCtx(), file, cu);
                                } catch (VirtualMachineError vme) {
                                    throw vme;
                                } catch (Exception | LinkageError e) {
                                    log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='{}: {}'",
                                            safeRepoId, Thread.currentThread().getName(),
                                            relativeTelemetryPath(workspaceRoot, file),
                                            e.getClass().getSimpleName(), e.getMessage());
                                    partialDegraded.set(true);
                                    fileHadExtractionError = true;
                                    appendDiagnosticNote(diagnosticNotes,
                                            "Code-graph failed in " + file.getFileName() + ": " + e.getMessage());
                                }
                            }
                            if (fileHadExtractionError) {
                                failedFileCount.incrementAndGet();
                            }

                            if ((!callSites.isEmpty() || graphObs != null) && !attemptControl.isCancelled()) {
                                enqueuePayload(queue, new FileExtractionPayload(callSites, graphObs, false),
                                        writerAborted, attemptControl, false);
                            }
                        } catch (RuntimeException | Error failure) {
                            attemptControl.recordFailure(failure);
                            throw failure;
                        } finally {
                            progress.activeWorkers.decrementAndGet();
                            if (!attemptControl.isCancelled()) {
                                bundle.completeFileAndMaybeRotate();
                                progress.completed.incrementAndGet();
                                progress.reportIfDue();
                            }
                        }
                    },
                    workerOpts);

            if (Thread.interrupted()) {
                attemptControl.markCoordinatorInterrupted();
                attemptControl.recordFailure(new IllegalStateException("Stage 2 enrichment interrupted"));
            }
            if (attemptControl.getFirstFatal() == null && !attemptControl.isCancelled()) {
                enqueuePayload(queue, POISON, writerAborted, attemptControl, true);
            }
            if (attemptControl.getFirstFatal() == null && !attemptControl.isCancelled()) {
                try {
                    writerFuture.get();
                } catch (InterruptedException ie) {
                    attemptControl.markCoordinatorInterrupted();
                    Thread.interrupted();
                    attemptControl.recordFailure(new IllegalStateException("Interrupted waiting for Stage 2 writer", ie));
                } catch (Throwable t) {
                    Throwable unwrapped = TypeSolverSupport.unwrapTransportException(t);
                    if (!(unwrapped instanceof CancellationException) || attemptControl.getFirstFatal() == null) {
                        attemptControl.recordFailure(unwrapped);
                    } else {
                        attemptControl.cancel();
                    }
                }
            }

            if (!attemptControl.isCancelled()) {
                TypeSolverSupport.shutDownExecutor(writerExecutor, attemptControl);
                TypeSolverSupport.awaitExecutorTermination(writerExecutor, "stage2-writer", safeRepoId,
                        executorShutdownWaitMillis, teardownLogCooldownMillis, attemptControl, teardownTimeoutObserver,
                        onFailureBeforeWait);
            }

            Throwable fatal = attemptControl.getFirstFatal();
            if (fatal != null) {
                rethrowFailure(fatal);
            }
            if (attemptControl.isCancelled()) {
                throw new IllegalStateException("Stage 2 extraction cancelled");
            }
            writerCompletedNormally = true;
        } catch (Throwable t) {
            Throwable unwrapped = TypeSolverSupport.unwrapTransportException(t);
            if (!(unwrapped instanceof CancellationException) || attemptControl.getFirstFatal() == null) {
                attemptControl.recordFailure(unwrapped);
            } else {
                attemptControl.cancel();
            }
            rethrowFailure(attemptControl.getFirstFatal() != null ? attemptControl.getFirstFatal() : unwrapped);
        } finally {
            writerAborted.set(true);
            if (!writerCompletedNormally) {
                if (Thread.interrupted()) {
                    TypeSolverSupport.recordTeardownInterrupt(attemptControl);
                }
                attemptControl.cancel();
                if (writerExecutor != null) {
                    TypeSolverSupport.shutDownExecutor(writerExecutor, attemptControl);
                }
                TypeSolverSupport.awaitExecutorTermination(writerExecutor, "stage2-writer", safeRepoId,
                        executorShutdownWaitMillis, teardownLogCooldownMillis, attemptControl, teardownTimeoutObserver,
                        onFailureBeforeWait);
            }
            try {
                TypeSolverSupport.SolverLifecycleMetrics snapshot = new TypeSolverSupport.SolverLifecycleMetrics(
                        peakParsedFilesOccupancy.get(),
                        totalFacadeEvictions.get(),
                        totalSolverRotations.get(),
                        queue.getHighWaterMark());
                this.lastAttemptSolverMetrics = snapshot;
                if (attemptMetricsOut != null) {
                    attemptMetricsOut.set(snapshot);
                }
            } catch (Throwable ignored) {
                // Metrics must not displace a failure.
            }
        }
    }

    static int resolveStage2RequestedWorkerCap(int configuredWorkerCount,
                                              int largeRepoWorkerCap,
                                              int sourceRootCount,
                                              int eligibleFileCount) {
        int requested = Math.max(1, configuredWorkerCount);
        boolean largeRepo = sourceRootCount > LARGE_REPO_SOURCE_ROOTS_THRESHOLD
                || eligibleFileCount > LARGE_REPO_FILES_THRESHOLD;
        if (largeRepo && largeRepoWorkerCap > 0) {
            requested = Math.min(requested, largeRepoWorkerCap);
        }
        return requested;
    }

    static String formatParseFailureDiagnostics(ParseResult<?> parseResult) {
        if (parseResult == null || parseResult.getProblems() == null || parseResult.getProblems().isEmpty()) {
            return "problems=0: [no compilation unit produced]";
        }
        List<Problem> problems = parseResult.getProblems();
        int total = problems.size();
        int limit = Math.min(MAX_PARSE_PROBLEMS_LOGGED, total);
        StringBuilder sb = new StringBuilder();
        sb.append("problems=").append(total).append(": [");
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            Problem problem = problems.get(i);
            String raw = null;
            if (problem != null) {
                raw = problem.getVerboseMessage();
                if (raw == null || raw.isBlank()) {
                    raw = problem.getMessage();
                }
            }
            String folded = (raw != null ? raw : "").replaceAll("\\s+", " ").trim();
            if (folded.length() > MAX_PARSE_PROBLEM_CHARS) {
                folded = folded.substring(0, MAX_PARSE_PROBLEM_CHARS - 3) + "...";
            }
            sb.append(folded);
        }
        if (total > limit) {
            sb.append(" | (+").append(total - limit).append(" more)");
        }
        sb.append(']');
        return sb.toString();
    }

    private static void logAttemptMetricsIfAvailable(String safeRepoId,
                                                     String status,
                                                     TypeSolverSupport.SolverLifecycleMetrics metrics) {
        if (metrics == null) {
            return;
        }
        try {
            log.info("[STAGE-2 METRICS] repo='{}' status='{}' peakParsedFilesOccupancy={} totalEvictions={} totalRotations={} writerQueueHighWaterMark={}",
                    safeRepoId,
                    status,
                    metrics.peakParsedFilesCacheOccupancy(),
                    metrics.totalFacadeEvictions(),
                    metrics.totalSolverRotations(),
                    metrics.writerQueueHighWaterMark());
        } catch (Throwable ignored) {
        }
    }

    private ExecutorService createWriterExecutor(String safeRepoId) {
        Function<String, ExecutorService> factory = this.writerExecutorFactory;
        if (factory != null) {
            return factory.apply(safeRepoId);
        }
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "stage2-writer-" + safeRepoId);
            t.setDaemon(true);
            return t;
        });
    }

    private static final class Stage2Progress {
        private static final long INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(15);
        private static final int FILE_INTERVAL = 250;

        private final String repoId;
        private final int total;
        private final WriterBlockingQueue queue;
        private final AtomicInteger rotations;
        private final AtomicInteger completed = new AtomicInteger();
        private final AtomicInteger activeWorkers = new AtomicInteger();
        private final TypeSolverSupport.ParsedFilesMetrics parsedFiles = new TypeSolverSupport.ParsedFilesMetrics();
        private final long startedAt = System.nanoTime();
        private long lastReportAt = startedAt;
        private int lastReportedCount;

        private Stage2Progress(String repoId, int total, WriterBlockingQueue queue, AtomicInteger rotations) {
            this.repoId = repoId;
            this.total = total;
            this.queue = queue;
            this.rotations = rotations;
        }

        private synchronized void reportIfDue() {
            int count = completed.get();
            long now = System.nanoTime();
            if ((count == total && lastReportedCount == total)
                    || (count != total && count - lastReportedCount < FILE_INTERVAL
                        && now - lastReportAt < INTERVAL_NANOS)) {
                return;
            }
            lastReportedCount = count;
            lastReportAt = now;
            double elapsedSeconds = Math.max(1L, now - startedAt) / 1_000_000_000.0;
            log.info("[STAGE-2 PROGRESS] repo='{}' completed={}/{} ({}%) rateFilesPerSec={} activeWorkers={} "
                            + "cacheEntries={} cacheEvictions={} rotations={} writerQueueDepth={}",
                    repoId, count, total, count * 100L / total, Math.round(count / elapsedSeconds * 10) / 10.0,
                    activeWorkers.get(), parsedFiles.entries(), parsedFiles.evictions(), rotations.get(), queue.payloadDepth());
        }
    }

    /**
     * Bounded FIFO file-count blocking queue capturing payload high-water mark atomically alongside
     * enqueue mutation (excluding the {@code POISON} end sentinel).
     */
    static final class WriterBlockingQueue {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition notFull = lock.newCondition();
        private final Condition notEmpty = lock.newCondition();
        private final ArrayDeque<FileExtractionPayload> items;
        private final int capacity;
        private final Runnable fullObserver;
        private int payloadDepth = 0;
        private int highWaterMark = 0;

        WriterBlockingQueue(int capacity) {
            this(capacity, null);
        }

        WriterBlockingQueue(int capacity, Runnable fullObserver) {
            this.fullObserver = fullObserver;
            this.capacity = Math.max(1, capacity);
            this.items = new ArrayDeque<>(this.capacity);
        }

        boolean offer(FileExtractionPayload payload, long timeout, TimeUnit unit) throws InterruptedException {
            long nanos = unit.toNanos(Math.max(0L, timeout));
            lock.lockInterruptibly();
            try {
                while (items.size() == capacity) {
                    if (nanos <= 0L) {
                        return false;
                    }
                    if (fullObserver != null) {
                        fullObserver.run();
                    }
                    nanos = notFull.awaitNanos(nanos);
                }
                items.addLast(payload);
                if (!payload.poison()) {
                    payloadDepth++;
                    if (payloadDepth > highWaterMark) {
                        highWaterMark = payloadDepth;
                    }
                }
                notEmpty.signal();
                return true;
            } finally {
                lock.unlock();
            }
        }

        FileExtractionPayload take() throws InterruptedException {
            return poll(Long.MAX_VALUE);
        }

        FileExtractionPayload poll(long nanos) throws InterruptedException {
            lock.lockInterruptibly();
            try {
                while (items.isEmpty()) {
                    if (nanos <= 0) {
                        return null;
                    }
                    nanos = notEmpty.awaitNanos(nanos);
                }
                FileExtractionPayload item = items.removeFirst();
                if (!item.poison()) {
                    payloadDepth--;
                }
                notFull.signal();
                return item;
            } finally {
                lock.unlock();
            }
        }

        private int payloadDepth() {
            lock.lock();
            try {
                return payloadDepth;
            } finally {
                lock.unlock();
            }
        }

        void wakeWaiters(FileExtractionPayload poison) {
            lock.lock();
            try {
                items.clear();
                payloadDepth = 0;
                items.addLast(poison);
                notEmpty.signalAll();
                notFull.signalAll();
            } finally {
                lock.unlock();
            }
        }

        int getHighWaterMark() {
            lock.lock();
            try {
                return highWaterMark;
            } finally {
                lock.unlock();
            }
        }
    }

    private static void enqueuePayload(WriterBlockingQueue queue,
                                       FileExtractionPayload payload,
                                       AtomicBoolean writerAborted,
                                       TypeSolverSupport.AttemptControl attemptControl,
                                       boolean coordinatorThread) {
        try {
            while (!attemptControl.isCancelled()) {
                if (writerAborted.get()) {
                    if (attemptControl.getFirstFatal() == null && !attemptControl.isCancelled()) {
                        attemptControl.recordFailure(
                                new IllegalStateException("Stage 2 single-writer stopped before consuming payload"));
                    } else {
                        attemptControl.cancel();
                    }
                    return;
                }
                if (queue.offer(payload, 50, TimeUnit.MILLISECONDS)) {
                    return;
                }
            }
        } catch (InterruptedException ie) {
            if (coordinatorThread) {
                attemptControl.markCoordinatorInterrupted();
                Thread.interrupted();
            } else {
                Thread.currentThread().interrupt();
            }
            if (!attemptControl.isCancelled()) {
                attemptControl.recordFailure(
                        new IllegalStateException("Interrupted while enqueueing Stage 2 extraction payload", ie));
            }
        }
    }

    private static void rethrowFailure(Throwable failure) throws Exception {
        if (failure instanceof Error err) {
            throw err;
        }
        if (failure instanceof RuntimeException re) {
            throw re;
        }
        if (failure instanceof Exception ex) {
            throw ex;
        }
        throw new RuntimeException(failureMessageFor(failure), failure);
    }

    private void markFailedBestEffort(String safeRepoId, String targetSparseGenId, String attemptToken, String failureMsg) {
        if (targetSparseGenId == null) {
            return;
        }
        try {
            enrichmentStateStore.markFailedSafely(safeRepoId, targetSparseGenId, attemptToken, failureMsg);
        } catch (Throwable ignored) {
        }
    }

    private static String failureMessageFor(Throwable t) {
        if (t == null) {
            return DEFAULT_FAILED_MESSAGE;
        }
        if (t instanceof OutOfMemoryError) {
            String msg = t.getMessage();
            return (msg == null || msg.isEmpty()) ? DEFAULT_OOM_MESSAGE : msg;
        }
        String msg = t.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : t.getClass().getSimpleName();
    }

    private static void logCleanupFailureSafely(String safeRepoId, String step, Throwable cleanupErr) {
        if (cleanupErr instanceof OutOfMemoryError) {
            return;
        }
        try {
            log.warn("[STAGE-2 CLEANUP] Ignoring secondary failure in '{}' for '{}': {}",
                    step, safeRepoId, cleanupErr.getMessage());
        } catch (Throwable ignored) {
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
            } catch (Throwable t) {
                logCleanupFailureSafely(callSiteSession.getRepositoryId(), "discard-callsites", t);
            }
        }
        if (graphSession != null && codeGraphService != null) {
            try {
                codeGraphService.discardStage2Session(graphSession, reason);
            } catch (Throwable t) {
                logCleanupFailureSafely(graphSession.getRepositoryId(), "discard-graph", t);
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
