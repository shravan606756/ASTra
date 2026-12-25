package com.shravan.jcode_intelligence.service.streaming;

import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingBudgetConfig;
import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import com.shravan.jcode_intelligence.config.MemoryClassificationConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.IndexingStatistics;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsAccumulator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.service.ArchitectureContextBuilder;
import com.shravan.jcode_intelligence.service.BatchEmbeddingHelper;
import com.shravan.jcode_intelligence.service.EmbeddingBatchContext;
import com.shravan.jcode_intelligence.service.EmbeddingQueue;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;
import java.util.stream.Stream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Spring service implementing the LARGE repository streaming indexing pipeline
 * (Issue #31).
 *
 * <p>
 * Processes repositories classified as LARGE by reading pre-discovered eligible
 * files
 * in lexical order, parsing files individually, and buffering chunks until a
 * configured
 * threshold is reached. Threshold-sized chunk slices are drained, validated,
 * converted,
 * partitioned into sub-batches bounded by queue capacity, and submitted to the
 * shared
 * {@link EmbeddingQueue} via virtual-thread embedding workers.
 *
 * <p>
 * <strong>Write Fencing &amp; Persistence Semantics:</strong>
 * <ul>
 * <li><strong>No Vector Deletions:</strong> Unlike the whole-repository
 * pipeline, the streaming
 * pipeline does NOT perform a pre-indexing vector wipe (e.g.
 * {@code DELETE FROM vector_store}).
 * Existing records with matching deterministic chunk IDs are updated via
 * {@code ON CONFLICT (id) DO UPDATE}.</li>
 * <li><strong>Stale Rows:</strong> If a class, method, or file is deleted or
 * renamed in the repository,
 * its previous vector embeddings remain in PostgreSQL unless pruned
 * out-of-band.</li>
 * <li><strong>Stale-Row Asymmetry with Sparse Index:</strong> While dense vector storage
 * in PostgreSQL retains stale rows from deleted or renamed files across streaming runs
 * (due to non-destructive upserts), the sparse Lucene index stages an isolated generation
 * and atomically updates {@code CURRENT}, immediately pruning deleted entities. This introduces
 * an expected asymmetry: sparse BM25 represents the exact snapshot of the latest run, whereas
 * dense PostgreSQL vectors accumulate across runs until an out-of-band sweep or full re-index.</li>
 * <li><strong>No Write Fencing on Failure:</strong> If a pipeline failure
 * occurs after batches have
 * been staged to the {@link EmbeddingQueue}, in-flight persistence writer
 * transactions may
 * commit writes to PostgreSQL even after the job has been marked failed and the
 * indexing call
 * has returned an error, because the queue and database layer currently lack
 * fencing tokens.</li>
 * </ul>
 *
 * <p>
 * <strong>Architecture Guidelines for Future Agents &amp; Contributors:</strong>
 * <ul>
 * <li><strong>Non-Destructive Upserting:</strong> Issue #31 strictly mandates that streaming pipelines
 * NEVER delete existing vector records. All writes are upserted via PostgreSQL {@code ON CONFLICT (id) DO UPDATE}
 * using deterministic IDs. Do NOT introduce pre-indexing deletions or post-run sweeps in this pipeline without
 * an explicit architectural review.</li>
 * <li><strong>Dynamic Wave Pass Sizing:</strong> Chunk accumulation thresholds are calculated dynamically
 * via {@link #computeDynamicPassBatchSize(int)}. On machines with large unallocated heaps, waves scale up
 * to process tens of thousands of chunks per pass; on constrained environments (or tests with low bases),
 * the configured {@code batchSize} floor is strictly preserved.</li>
 * <li><strong>Real-Time Memory Relief Valve:</strong> {@link #shouldFlushOnMemoryPressure} evaluates
 * unallocated heap after each parsed file. If free heap dips below {@code safetyHeadroomFraction} (default: 25%),
 * any non-empty chunk buffer is flushed early to relieve heap pressure before an OOM can occur.</li>
 * <li><strong>Bounded Worker Dispatching:</strong> Sub-batches passed to virtual thread workers are strictly capped
 * by {@code Math.min(chunkingConfig.getBatchSize(), embeddingQueue.getCapacity())} to avoid queue overflow.</li>
 * <li><strong>Permit Reclaim &amp; Persistence Deadlines:</strong> Worker permits must be reclaimed with a 15-minute
 * timeout (preventing indefinite hangs), followed by {@code embeddingQueue.awaitJobCompletion(15 min)}.</li>
 * <li><strong>Clean Producer Shutdown:</strong> On failure, the virtual-thread worker executor must be terminated
 * via {@link #shutdownAndAwaitTermination} <em>before</em> {@code embeddingQueue.cleanupJob} is called,
 * preventing in-flight or backoff retry threads from reviving state on a cleaned-up job.</li>
 * </ul>
 */
@Service
public class StreamingIndexingService {

    private static final Logger log = LoggerFactory.getLogger(StreamingIndexingService.class);
    private static final int WORKER_PROGRESS_LOG_INTERVAL = 10;

    private volatile Duration settlementTimeout = Duration.ofSeconds(30);
    private volatile MemoryPressureController pressureControllerOverride;

    void setSettlementTimeoutForTesting(Duration settlementTimeout) {
        if (settlementTimeout != null && !settlementTimeout.isNegative()) {
            this.settlementTimeout = settlementTimeout;
        }
    }

    void setPressureControllerForTesting(MemoryPressureController pressureController) {
        this.pressureControllerOverride = pressureController;
    }

    private final JavaProjectParser parser;
    private final DocumentConverter converter;
    private final EmbeddingBudgetValidator budgetValidator;
    private final PackageSummaryGenerator packageSummaryGenerator;
    private final LargeRepoIndexingConfig largeRepoConfig;
    private final ChunkingConfig chunkingConfig;
    private final EmbeddingQueue embeddingQueue;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final RepositoryManagementService repositoryManagementService;
    private final BatchEmbeddingHelper batchEmbeddingHelper;
    private final MemoryClassificationConfig memoryClassificationConfig;
    private final LuceneGenerationStore luceneGenerationStore;
    private final RepositoryEnrichmentStateStore repositoryEnrichmentStateStore;
    private final ArchitectureContextBuilder architectureContextBuilder;
    private final ThreadLocal<PendingOrigin> pendingOrigin = new ThreadLocal<>();

    private record PendingOrigin(
            EnrichmentSourceType sourceType,
            String sourceLocation,
            String gitBranch,
            String commitSha) {
    }

    @Autowired
    public StreamingIndexingService(
            JavaProjectParser parser,
            DocumentConverter converter,
            EmbeddingBudgetValidator budgetValidator,
            PackageSummaryGenerator packageSummaryGenerator,
            LargeRepoIndexingConfig largeRepoConfig,
            ChunkingConfig chunkingConfig,
            @Autowired(required = false) EmbeddingQueue embeddingQueue,
            @Autowired(required = false) ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryManagementService repositoryManagementService,
            @Autowired(required = false) BatchEmbeddingHelper batchEmbeddingHelper,
            @Autowired(required = false) MemoryClassificationConfig memoryClassificationConfig,
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore,
            @Autowired(required = false) CallSiteExtractor callSiteExtractor,
            @Autowired(required = false) CallSiteIndexStore callSiteIndexStore,
            @Autowired(required = false) CodeGraphService codeGraphService,
            @Autowired(required = false) RepositoryEnrichmentStateStore repositoryEnrichmentStateStore,
            @Autowired(required = false) ArchitectureContextBuilder architectureContextBuilder) {
        this.parser = Objects.requireNonNull(parser, "parser must not be null");
        this.converter = Objects.requireNonNull(converter, "converter must not be null");
        this.budgetValidator = Objects.requireNonNull(budgetValidator, "budgetValidator must not be null");
        this.packageSummaryGenerator = Objects.requireNonNull(packageSummaryGenerator,
                "packageSummaryGenerator must not be null");
        this.largeRepoConfig = largeRepoConfig != null ? largeRepoConfig : new LargeRepoIndexingConfig();
        this.chunkingConfig = chunkingConfig != null ? chunkingConfig : new ChunkingConfig();
        this.embeddingQueue = embeddingQueue;
        this.embeddingModelProvider = embeddingModelProvider;
        this.repositoryManagementService = repositoryManagementService;
        this.batchEmbeddingHelper = batchEmbeddingHelper;
        this.memoryClassificationConfig = memoryClassificationConfig;
        this.luceneGenerationStore = luceneGenerationStore;
        this.repositoryEnrichmentStateStore = repositoryEnrichmentStateStore;
        this.architectureContextBuilder = architectureContextBuilder;
    }

    public StreamingIndexingService(
            JavaProjectParser parser,
            DocumentConverter converter,
            EmbeddingBudgetValidator budgetValidator,
            PackageSummaryGenerator packageSummaryGenerator,
            LargeRepoIndexingConfig largeRepoConfig,
            ChunkingConfig chunkingConfig,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryManagementService repositoryManagementService,
            BatchEmbeddingHelper batchEmbeddingHelper,
            MemoryClassificationConfig memoryClassificationConfig,
            LuceneGenerationStore luceneGenerationStore,
            CallSiteExtractor callSiteExtractor,
            CallSiteIndexStore callSiteIndexStore,
            CodeGraphService codeGraphService,
            RepositoryEnrichmentStateStore repositoryEnrichmentStateStore) {
        this(parser, converter, budgetValidator, packageSummaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, embeddingModelProvider,
                repositoryManagementService, batchEmbeddingHelper, memoryClassificationConfig,
                luceneGenerationStore, callSiteExtractor, callSiteIndexStore, codeGraphService,
                repositoryEnrichmentStateStore, null);
    }

    public StreamingIndexingService(
            JavaProjectParser parser,
            DocumentConverter converter,
            EmbeddingBudgetValidator budgetValidator,
            PackageSummaryGenerator packageSummaryGenerator,
            LargeRepoIndexingConfig largeRepoConfig,
            ChunkingConfig chunkingConfig,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryManagementService repositoryManagementService,
            BatchEmbeddingHelper batchEmbeddingHelper,
            MemoryClassificationConfig memoryClassificationConfig,
            LuceneGenerationStore luceneGenerationStore,
            CallSiteExtractor callSiteExtractor,
            CallSiteIndexStore callSiteIndexStore,
            CodeGraphService codeGraphService) {
        this(parser, converter, budgetValidator, packageSummaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, embeddingModelProvider,
                repositoryManagementService, batchEmbeddingHelper, memoryClassificationConfig,
                luceneGenerationStore, callSiteExtractor, callSiteIndexStore, codeGraphService, null);
    }

    public StreamingIndexingService(
            JavaProjectParser parser,
            DocumentConverter converter,
            EmbeddingBudgetValidator budgetValidator,
            PackageSummaryGenerator packageSummaryGenerator,
            LargeRepoIndexingConfig largeRepoConfig,
            ChunkingConfig chunkingConfig,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryManagementService repositoryManagementService,
            BatchEmbeddingHelper batchEmbeddingHelper,
            MemoryClassificationConfig memoryClassificationConfig,
            LuceneGenerationStore luceneGenerationStore,
            CallSiteExtractor callSiteExtractor,
            CallSiteIndexStore callSiteIndexStore) {
        this(parser, converter, budgetValidator, packageSummaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, embeddingModelProvider,
                repositoryManagementService, batchEmbeddingHelper, memoryClassificationConfig,
                luceneGenerationStore, callSiteExtractor, callSiteIndexStore, null);
    }

    public StreamingIndexingService(
            JavaProjectParser parser,
            DocumentConverter converter,
            EmbeddingBudgetValidator budgetValidator,
            PackageSummaryGenerator packageSummaryGenerator,
            LargeRepoIndexingConfig largeRepoConfig,
            ChunkingConfig chunkingConfig,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryManagementService repositoryManagementService,
            BatchEmbeddingHelper batchEmbeddingHelper,
            MemoryClassificationConfig memoryClassificationConfig,
            LuceneGenerationStore luceneGenerationStore) {
        this(parser, converter, budgetValidator, packageSummaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, embeddingModelProvider,
                repositoryManagementService, batchEmbeddingHelper, memoryClassificationConfig,
                luceneGenerationStore, null, null);
    }

    public StreamingIndexingService(
            JavaProjectParser parser,
            DocumentConverter converter,
            EmbeddingBudgetValidator budgetValidator,
            PackageSummaryGenerator packageSummaryGenerator,
            LargeRepoIndexingConfig largeRepoConfig,
            ChunkingConfig chunkingConfig,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryManagementService repositoryManagementService,
            BatchEmbeddingHelper batchEmbeddingHelper,
            MemoryClassificationConfig memoryClassificationConfig) {
        this(parser, converter, budgetValidator, packageSummaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, embeddingModelProvider,
                repositoryManagementService, batchEmbeddingHelper, memoryClassificationConfig, null);
    }

    public StreamingIndexingService(
            JavaProjectParser parser,
            DocumentConverter converter,
            EmbeddingBudgetValidator budgetValidator,
            PackageSummaryGenerator packageSummaryGenerator,
            LargeRepoIndexingConfig largeRepoConfig,
            ChunkingConfig chunkingConfig,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryManagementService repositoryManagementService,
            BatchEmbeddingHelper batchEmbeddingHelper) {
        this(parser, converter, budgetValidator, packageSummaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, embeddingModelProvider,
                repositoryManagementService, batchEmbeddingHelper, null, null);
    }

    /**
     * Indexes a large repository by streaming AST parsing across eligible files.
     *
     * @param safeRepoId    repository identifier
     * @param eligibleFiles ordered list of eligible Java source files
     * @return total count of submitted documents
     * @throws IOException if source parsing or streaming fails
     */
    public int index(String safeRepoId, List<Path> eligibleFiles) throws IOException {
        return index(safeRepoId, (Path) null, eligibleFiles, (String) null);
    }

    /**
     * Indexes a large repository by streaming AST parsing across eligible files with revision tracking.
     *
     * @param safeRepoId    repository identifier
     * @param eligibleFiles ordered list of eligible Java source files
     * @param revision      source repository revision or commit hash (optional, nullable)
     * @return total count of submitted documents
     * @throws IOException if source parsing or streaming fails
     */
    public int index(String safeRepoId, List<Path> eligibleFiles, String revision) throws IOException {
        return index(safeRepoId, (Path) null, eligibleFiles, revision);
    }

    /**
     * Indexes a large repository by streaming AST parsing across eligible files relativized against projectRoot.
     *
     * @param safeRepoId    repository identifier
     * @param projectRoot   known repository checkout root (optional, nullable)
     * @param eligibleFiles ordered list of eligible Java source files
     * @return total count of submitted documents
     * @throws IOException if source parsing or streaming fails
     */
    public int index(String safeRepoId, Path projectRoot, List<Path> eligibleFiles) throws IOException {
        return index(safeRepoId, projectRoot, eligibleFiles, (String) null);
    }

    /**
     * Indexes a large repository by streaming AST parsing across eligible files with revision tracking and checkout root relativization.
     *
     * @param safeRepoId    repository identifier
     * @param projectRoot   known repository checkout root (optional, nullable)
     * @param eligibleFiles ordered list of eligible Java source files
     * @param revision      source repository revision or commit hash (optional, nullable)
     * @return total count of submitted documents
     * @throws IOException if source parsing or streaming fails
     */
    public void setPendingOrigin(EnrichmentSourceType sourceType,
                                 String sourceLocation,
                                 String gitBranch,
                                 String commitSha) {
        pendingOrigin.set(new PendingOrigin(sourceType, sourceLocation, gitBranch, commitSha));
    }

    public void clearPendingOrigin() {
        pendingOrigin.remove();
    }

    public record StreamingIndexResult(int indexedChunksCount, String sparseGenerationId) {
    }

    public int indexStage1Only(String safeRepoId, Path projectRoot, List<Path> eligibleFiles) throws IOException {
        return index(safeRepoId, projectRoot, eligibleFiles, (String) null);
    }

    public StreamingIndexResult indexWithOutcome(String safeRepoId, Path projectRoot, List<Path> eligibleFiles)
            throws IOException {
        PendingOrigin origin = pendingOrigin.get();
        pendingOrigin.remove();
        String effectiveRevision = (origin != null ? origin.commitSha() : null);
        return indexWithOutcome(
                safeRepoId,
                projectRoot,
                eligibleFiles,
                effectiveRevision,
                origin != null ? origin.sourceType() : null,
                origin != null ? origin.sourceLocation() : null,
                origin != null ? origin.gitBranch() : null);
    }

    public int index(String safeRepoId, Path projectRoot, List<Path> eligibleFiles, String revision) throws IOException {
        PendingOrigin origin = pendingOrigin.get();
        pendingOrigin.remove();
        String effectiveRevision = (revision != null && !revision.isBlank())
                ? revision
                : (origin != null ? origin.commitSha() : null);
        return index(
                safeRepoId,
                projectRoot,
                eligibleFiles,
                effectiveRevision,
                origin != null ? origin.sourceType() : null,
                origin != null ? origin.sourceLocation() : null,
                origin != null ? origin.gitBranch() : null);
    }

    public int index(String safeRepoId,
                     Path projectRoot,
                     List<Path> eligibleFiles,
                     String revision,
                     EnrichmentSourceType sourceType,
                     String sourceLocation,
                     String gitBranch) throws IOException {
        return indexWithOutcome(
                safeRepoId, projectRoot, eligibleFiles, revision, sourceType, sourceLocation, gitBranch)
                .indexedChunksCount();
    }

    public StreamingIndexResult indexWithOutcome(String safeRepoId,
                                                 Path projectRoot,
                                                 List<Path> eligibleFiles,
                                                 String revision,
                                                 EnrichmentSourceType sourceType,
                                                 String sourceLocation,
                                                 String gitBranch) throws IOException {
        long startTime = System.currentTimeMillis();
        String repoId = (safeRepoId != null && !safeRepoId.isBlank()) ? safeRepoId : "default";

        EnrichmentSourceType resolvedSourceType = sourceType != null ? sourceType : EnrichmentSourceType.LOCAL;
        String resolvedSourceLocation = (sourceLocation != null && !sourceLocation.isBlank())
                ? sourceLocation.trim()
                : (projectRoot != null ? projectRoot.toAbsolutePath().normalize().toString() : null);
        GitService.GitOriginMetadata inspectedOrigin = (projectRoot != null
                && (revision == null || revision.isBlank() || gitBranch == null || gitBranch.isBlank()))
                ? GitServiceImpl.inspectGitOrigin(projectRoot)
                : GitService.GitOriginMetadata.empty();
        String resolvedRevision = (revision != null && !revision.isBlank())
                ? revision.trim()
                : (inspectedOrigin != null ? inspectedOrigin.commitSha() : null);
        String resolvedBranch = (gitBranch != null && !gitBranch.isBlank())
                ? gitBranch.trim()
                : (inspectedOrigin != null ? inspectedOrigin.gitBranch() : null);

        EmbeddingModel embeddingModel = (embeddingModelProvider != null) ? embeddingModelProvider.getIfAvailable()
                : null;
        if (embeddingQueue == null || embeddingModel == null) {
            throw new IllegalStateException(
                    "EmbeddingQueue and EmbeddingModel must be available for STREAMING pipeline");
        }

        BatchEmbeddingHelper helper = (this.batchEmbeddingHelper != null)
                ? this.batchEmbeddingHelper
                : new BatchEmbeddingHelper(embeddingQueue, embeddingModel);

        int configuredWorkers = Math.max(1, chunkingConfig.getMaxParallelWorkers());
        int queueCapacity = embeddingQueue.getCapacity();
        int maxSubBatchSize = Math.max(1, Math.min(chunkingConfig.getBatchSize(), queueCapacity));
        MemoryPressureController pressureController = (this.pressureControllerOverride != null)
                ? this.pressureControllerOverride
                : new MemoryPressureController(largeRepoConfig);
        int[] thresholdRef = new int[]{
                computeDynamicPassBatchSize(pressureController.sampleHeap(), pressureController.isInPressure())
        };

        String jobId = "job-streaming-" + repoId + "-" + System.currentTimeMillis();

        String previousActiveGen = (luceneGenerationStore != null && LuceneGenerationStore.isValidRepositoryId(repoId))
                ? luceneGenerationStore.getCurrentGeneration(repoId).orElse(null)
                : null;

        if (resolvedSourceType == EnrichmentSourceType.GIT) {
            Stage1Provenance.rejectEmbeddedCredentials(resolvedSourceLocation);
            if (resolvedRevision == null || resolvedRevision.isBlank()) {
                throw new IllegalStateException(
                        "Non-legacy GIT Stage 1 streaming indexing requires a non-blank commitSha for repository '" + repoId + "'");
            }
        }

        LuceneGenerationStore.StagingSession sparseSession = null;
        if (luceneGenerationStore != null) {
            try {
                sparseSession = (resolvedRevision != null)
                        ? luceneGenerationStore.stageGeneration(repoId, resolvedRevision)
                        : luceneGenerationStore.stageGeneration(repoId);
                log.info("[LARGE REPO - STREAMING] Initiated sparse index staging session '{}' for repository '{}'",
                        sparseSession.getGenerationName(), repoId);
            } catch (Exception e) {
                log.error("[STREAMING SPARSE STAGING ERROR] Failed to stage sparse generation for repository '{}': {}",
                        repoId, e.getMessage(), e);
                throw new RuntimeException("Failed to stage sparse index generation for repository " + repoId, e);
            }
        }

        final LuceneGenerationStore.StagingSession stagedSparseSession = sparseSession;
        String stagedSparseGenId = (sparseSession != null) ? sparseSession.getGenerationName() : null;
        boolean jobRegistered = false;
        boolean sparsePublished = false;
        boolean stateRecorded = false;
        Stage1Provenance stage1Provenance = null;

        Semaphore semaphore = new Semaphore(configuredWorkers);
        AtomicReference<Throwable> firstFailureRef = new AtomicReference<>();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Set<Future<?>> inFlightFutures = ConcurrentHashMap.newKeySet();
        AtomicInteger totalSubmittedDocs = new AtomicInteger(0);
        AtomicInteger totalBatchesDispatched = new AtomicInteger(0);

        Set<String> preExistingVectorIds = Collections.emptySet();
        boolean repositoryPreviouslyIndexed = false;
        boolean useStagedVectorWrites = false;
        Throwable indexingFailure = null;
        boolean interrupted = false;
        boolean lookupSucceeded = false;
        boolean producersTerminated = false;
        boolean persistenceSettled = false;
        boolean denseCompletionConfirmed = false;
        boolean rollbackCompleted = false;
        Set<String> completedPersistedIds = Collections.emptySet();
        Set<String> newTargetVectorIds = ConcurrentHashMap.newKeySet();

        PackageSummaryGenerator.Accumulator packageAccumulator = packageSummaryGenerator.createAccumulator();
        IndexingStatisticsAccumulator statsAccumulator = new IndexingStatisticsAccumulator();
        EmbeddingBudgetValidator.AuditAccumulator auditAccumulator = budgetValidator.createAuditAccumulator();
        List<CodeChunk> chunkBuffer = new ArrayList<>();
        int totalFiles = (eligibleFiles != null) ? eligibleFiles.size() : 0;
        int processedFiles = 0;
        int[] passCounterRef = new int[]{0};

        try {
            embeddingQueue.registerJob(jobId, repoId, configuredWorkers, maxSubBatchSize, Integer.MAX_VALUE);
            jobRegistered = true;
            log.info(
                    "[LARGE REPO - STREAMING STEP 1] Registered streaming job '{}' for repository '{}' (files={}, workers={}, subBatchSize={}, initialPassThreshold={})",
                    jobId, repoId, totalFiles, configuredWorkers, maxSubBatchSize, thresholdRef[0]);
            if (repositoryManagementService != null) {
                preExistingVectorIds = repositoryManagementService.getRepositoryVectorIds(repoId);
                if (preExistingVectorIds == null) {
                    preExistingVectorIds = Collections.emptySet();
                }
            }
            lookupSucceeded = true;
            repositoryPreviouslyIndexed = !preExistingVectorIds.isEmpty();
            useStagedVectorWrites = repositoryPreviouslyIndexed
                    && stagedSparseGenId != null
                    && repositoryManagementService != null
                    && repositoryManagementService.supportsStagedVectorPromotion();
            if (repositoryPreviouslyIndexed && !useStagedVectorWrites) {
                throw new IllegalStateException(
                        "Streaming re-indexing of existing repository '" + repoId
                                + "' requires staged vector writes and promotion support (found "
                                + preExistingVectorIds.size() + " live vector(s)) to preserve prior embeddings on failure");
            }
            if (repositoryPreviouslyIndexed) {
                log.info("Repository '{}' was previously indexed (found {} existing vector(s)); staging G2 writes separately to preserve existing vectors on failure",
                        repoId, preExistingVectorIds.size());
            }
            WorkspaceFingerprint.Result parsedFpResult = null;
            try (JavaProjectParser.DigestCaptureScope digestCapture = JavaProjectParser.captureFileDigests()) {
                if (eligibleFiles != null) {
                    for (Path file : eligibleFiles) {
                        checkFailure(firstFailureRef);

                        List<CodeChunk> fileChunks = (projectRoot != null)
                                ? parser.parse(projectRoot, List.of(file))
                                : parser.parse(List.of(file));
                        processedFiles++;
                        if (fileChunks != null && !fileChunks.isEmpty()) {
                            packageAccumulator.accumulate(fileChunks);
                            statsAccumulator.accumulate(fileChunks);
                            chunkBuffer.addAll(fileChunks);
                        }

                        // Drain threshold-sized slices while buffer reaches dynamic threshold or memory pressure occurs
                        while (true) {
                            String flushTriggerReason = null;
                            if (chunkBuffer.size() >= thresholdRef[0]) {
                                flushTriggerReason = "THRESHOLD";
                            } else {
                                MemoryPressureController.PressureDecision decision = pressureController.evaluateFlush(
                                        chunkBuffer.size(),
                                        embeddingQueue.size(),
                                        configuredWorkers - semaphore.availablePermits());
                                if (decision.shouldFlush()) {
                                    flushTriggerReason = "PRESSURE_" + decision.trigger().name();
                                }
                            }
                            if (flushTriggerReason == null) {
                                break;
                            }
                            checkFailure(firstFailureRef);
                            int currentPass = ++passCounterRef[0];
                            int sliceSize = Math.min(chunkBuffer.size(), thresholdRef[0]);
                            List<CodeChunk> slice = new ArrayList<>(chunkBuffer.subList(0, sliceSize));
                            chunkBuffer.subList(0, sliceSize).clear();
                            double percent = totalFiles > 0 ? (processedFiles * 100.0 / totalFiles) : 100.0;
                            log.info(
                                    "[STREAMING PASS {}] trigger={} accumulated={} (files={}/{} [{}%], bufferRemaining={}, queueSize={}, activeWorkers={}). Flushing to workers...",
                                    currentPass, flushTriggerReason, slice.size(), processedFiles, totalFiles,
                                    String.format("%.1f", percent), chunkBuffer.size(), embeddingQueue.size(),
                                    Math.max(0, configuredWorkers - semaphore.availablePermits()));
                            flushChunkSlice(slice, repoId, jobId, configuredWorkers, maxSubBatchSize, semaphore, executor,
                                    inFlightFutures, firstFailureRef, helper, totalSubmittedDocs, totalBatchesDispatched,
                                    currentPass, sparseSession, useStagedVectorWrites, newTargetVectorIds, auditAccumulator);
                            thresholdRef[0] = computeDynamicPassBatchSize(
                                    pressureController.sampleHeap(), pressureController.isInPressure(), thresholdRef[0]);
                        }
                    }
                }
                if (digestCapture.wasInvoked() && projectRoot != null) {
                    parsedFpResult = WorkspaceFingerprint.computeFromEntries(digestCapture.entries());
                } else if (projectRoot != null && eligibleFiles != null) {
                    parsedFpResult = computeStreamingFingerprintBestEffort(projectRoot, eligibleFiles);
                }
            }

            // Emit package summaries incrementally in bounded batches after all files have been parsed
            checkFailure(firstFailureRef);
            int summarySliceLimit = Math.max(1, Math.min(thresholdRef[0], maxSubBatchSize));
            if (packageAccumulator.getPackageDataMap().size() > 0) {
                log.info(
                        "[STREAMING STAGE - PACKAGE SUMMARIES] repo='{}' packages={} sliceLimit={}",
                        repoId, packageAccumulator.getPackageDataMap().size(), summarySliceLimit);
            }
            final LuceneGenerationStore.StagingSession finalSparseSession = sparseSession;
            final boolean finalUseStagedVectorWrites = useStagedVectorWrites;
            AtomicInteger totalPackageSummaries = new AtomicInteger(0);
            java.util.function.Consumer<List<CodeChunk>> packageBatchConsumer = pkgBatch -> {
                if (pkgBatch == null || pkgBatch.isEmpty()) {
                    return;
                }
                checkFailure(firstFailureRef);
                totalPackageSummaries.addAndGet(pkgBatch.size());
                statsAccumulator.accumulate(pkgBatch);
                chunkBuffer.addAll(pkgBatch);
                while (chunkBuffer.size() >= thresholdRef[0]) {
                    checkFailure(firstFailureRef);
                    int currentPass = ++passCounterRef[0];
                    int sliceSize = Math.min(chunkBuffer.size(), thresholdRef[0]);
                    List<CodeChunk> slice = new ArrayList<>(chunkBuffer.subList(0, sliceSize));
                    chunkBuffer.subList(0, sliceSize).clear();
                    log.info(
                            "[STREAMING PASS {}] trigger=PACKAGE_SUMMARY flushing={} (bufferRemaining={}, queueSize={}, activeWorkers={})",
                            currentPass, slice.size(), chunkBuffer.size(), embeddingQueue.size(),
                            Math.max(0, configuredWorkers - semaphore.availablePermits()));
                    flushChunkSlice(slice, repoId, jobId, configuredWorkers, maxSubBatchSize, semaphore, executor,
                            inFlightFutures, firstFailureRef, helper, totalSubmittedDocs, totalBatchesDispatched,
                            currentPass, finalSparseSession, finalUseStagedVectorWrites, newTargetVectorIds, auditAccumulator);
                }
            };
            int emittedCount = packageAccumulator.emitSummariesInBatches(summarySliceLimit, packageBatchConsumer);
            if (emittedCount == 0) {
                List<CodeChunk> fallbackSummaries = packageAccumulator.generateSummaries();
                if (fallbackSummaries != null && !fallbackSummaries.isEmpty()) {
                    for (int off = 0; off < fallbackSummaries.size(); off += summarySliceLimit) {
                        packageBatchConsumer.accept(fallbackSummaries.subList(
                                off, Math.min(off + summarySliceLimit, fallbackSummaries.size())));
                    }
                }
            }

            // Flush final partial batch cleanly at EOF regardless of buffer size or pressure state
            while (!chunkBuffer.isEmpty()) {
                checkFailure(firstFailureRef);
                int currentPass = ++passCounterRef[0];
                int sliceSize = Math.min(chunkBuffer.size(), thresholdRef[0]);
                List<CodeChunk> slice = new ArrayList<>(chunkBuffer.subList(0, sliceSize));
                chunkBuffer.subList(0, sliceSize).clear();
                log.info(
                        "[STREAMING FINAL PASS {}] trigger=FINAL_EOF files={} packageSummaries={} flushing={} (bufferRemaining={}, queueSize={}, activeWorkers={})",
                        currentPass, totalFiles, totalPackageSummaries.get(), slice.size(), chunkBuffer.size(),
                        embeddingQueue.size(), Math.max(0, configuredWorkers - semaphore.availablePermits()));
                flushChunkSlice(slice, repoId, jobId, configuredWorkers, maxSubBatchSize, semaphore, executor,
                        inFlightFutures, firstFailureRef, helper, totalSubmittedDocs, totalBatchesDispatched,
                        currentPass, sparseSession, useStagedVectorWrites, newTargetVectorIds, auditAccumulator);
            }

            // Reclaim all permits to ensure all in-flight worker tasks have finished execution
            log.info(
                    "[STREAMING STAGE - AWAIT WORKERS] repo='{}' job='{}' submittedDocs={} dispatchedBatches={} activeWorkers={}",
                    repoId, jobId, totalSubmittedDocs.get(), totalBatchesDispatched.get(),
                    Math.max(0, configuredWorkers - semaphore.availablePermits()));
            if (!semaphore.tryAcquire(configuredWorkers, 15, TimeUnit.MINUTES)) {
                throw new TimeoutException("Timed out after 15 minutes waiting for worker permits to be released");
            }
            semaphore.release(configuredWorkers);

            // Await completion of any remaining in-flight worker Future handles
            for (Future<?> handle : new ArrayList<>(inFlightFutures)) {
                try {
                    handle.get();
                } catch (ExecutionException ee) {
                    Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
                    firstFailureRef.compareAndSet(null, cause);
                } catch (CancellationException ce) {
                    firstFailureRef.compareAndSet(null, ce);
                }
            }

            checkFailure(firstFailureRef);

            // Complete job and await persistence
            log.info(
                    "[STREAMING STAGE - AWAIT PERSISTENCE] repo='{}' job='{}' totalEmbeddedDocs={} totalBatches={} queueSize={} persistedSoFar={}",
                    repoId, jobId, totalSubmittedDocs.get(), totalBatchesDispatched.get(),
                    embeddingQueue.size(), embeddingQueue.getJobPersistedCount(jobId));
            embeddingQueue.completeJob(jobId);
            Set<String> persistedRecordIds = embeddingQueue.awaitJobCompletion(jobId, Duration.ofMinutes(15));
            if (persistedRecordIds == null || persistedRecordIds.isEmpty()) {
                persistedRecordIds = embeddingQueue.getPersistedRecordIds(jobId);
            }
            if (persistedRecordIds == null) {
                persistedRecordIds = Collections.emptySet();
            }
            denseCompletionConfirmed = true;
            completedPersistedIds = Set.copyOf(persistedRecordIds);

            // Record pending promotion before publishing CURRENT, including empty generations.
            if (useStagedVectorWrites) {
                repositoryManagementService.markStagedVectorPromotionPending(repoId, stagedSparseGenId);
            }

            // Publish sparse generation after dense persistence
            if (sparseSession != null && luceneGenerationStore != null) {
                if (stagedSparseGenId != null) {
                    String workspaceFingerprint = parsedFpResult != null ? parsedFpResult.fingerprint() : null;
                    int indexedFileCount = parsedFpResult != null ? parsedFpResult.fileCount() : processedFiles;
                    stage1Provenance = new Stage1Provenance(
                            stagedSparseGenId,
                            resolvedSourceType,
                            resolvedSourceLocation,
                            resolvedBranch,
                            resolvedRevision,
                            workspaceFingerprint,
                            indexedFileCount,
                            Instant.now());
                    stage1Provenance.validateForPublication(stagedSparseGenId);
                    sparseSession.setProvenance(stage1Provenance);
                }
                try {
                    luceneGenerationStore.publishGeneration(sparseSession);
                    sparsePublished = true;
                    log.info("[STREAMING SPARSE PUBLISH COMPLETE] Published sparse generation '{}' for repository '{}'",
                            sparseSession.getGenerationName(), repoId);
                    sparseSession = null;
                    if (stage1Provenance != null) {
                        recordStage1PublishedSafely(repoId, stage1Provenance);
                        stateRecorded = true;
                    }
                } catch (Exception e) {
                    SparseLiveState sparseState = assessStreamingSparseLiveState(
                            repoId, stagedSparseGenId, sparsePublished, stagedSparseSession);
                    if (sparseState == SparseLiveState.LIVE) {
                        sparsePublished = true;
                        sparseSession = null;
                        if (!stateRecorded && stage1Provenance != null) {
                            recordStage1PublishedSafely(repoId, stage1Provenance);
                            stateRecorded = true;
                        }
                        log.warn("[STREAMING SPARSE POST-PUBLISH WARNING] Failure after sparse generation '{}' became live for '{}'; retaining live stores: {}",
                                stagedSparseGenId, repoId, e.getMessage(), e);
                        throw new RuntimeException(
                                "Post-publish check failed after sparse generation became live for repository " + repoId, e);
                    }
                    if (sparseState == SparseLiveState.UNKNOWN) {
                        sparseSession = null;
                        log.error("[INDEX INCONSISTENCY] Unable to determine whether sparse generation '{}' became live for '{}'; preserving staged stores without rolling back call sites",
                                stagedSparseGenId, repoId, e);
                        throw new RuntimeException("Sparse publication status unknown for repository " + repoId, e);
                    }
                    log.error("[INDEX INCONSISTENCY] Failed to publish sparse generation for repository '{}' after streaming persistence; rolling back coordinated stores: {}",
                            repoId, e.getMessage(), e);
                    if (sparseSession != null) {
                        luceneGenerationStore.discardGeneration(sparseSession);
                        sparseSession = null;
                    }
                    throw new RuntimeException("Sparse publish failed after streaming persistence: " + e.getMessage(), e);
                }
            }

            if (sparsePublished && !stateRecorded && stage1Provenance != null) {
                recordStage1PublishedSafely(repoId, stage1Provenance);
                stateRecorded = true;
            }

            if (useStagedVectorWrites) {
                int promoted = repositoryManagementService.promoteStagedVectors(repoId, stagedSparseGenId);
                if (promoted > 0 && architectureContextBuilder != null) {
                    architectureContextBuilder.invalidateChunkTypeStatsCache(repoId);
                }
                log.info("[STREAMING VECTOR PROMOTE] Promoted {} staged dense vector(s) for repository '{}' generation '{}'",
                        promoted, repoId, stagedSparseGenId);
            }

            // Post-success cleanup for re-indexing: remove obsolete dense rows from previous runs
            if (repositoryPreviouslyIndexed && repositoryManagementService != null) {
                Set<String> obsoleteVectorIds = new HashSet<>(preExistingVectorIds);
                obsoleteVectorIds.removeAll(useStagedVectorWrites ? newTargetVectorIds : persistedRecordIds);
                if (!obsoleteVectorIds.isEmpty()) {
                    try {
                        int cleaned = repositoryManagementService.deleteVectorsByIds(obsoleteVectorIds);
                        if (cleaned > 0 && architectureContextBuilder != null) {
                            architectureContextBuilder.invalidateChunkTypeStatsCache(repoId);
                        }
                        log.info("[STREAMING REINDEX CLEANUP] Cleaned up {} obsolete/stale dense vector(s) for re-indexed repository '{}'",
                                cleaned, repoId);
                    } catch (Exception cleanEx) {
                        log.warn("Failed to clean up obsolete dense vectors for re-indexed repository '{}': {}",
                                repoId, cleanEx.getMessage());
                    }
                }
            }

            if (auditAccumulator != null) {
                budgetValidator.logAuditSummary(repoId, auditAccumulator);
            }

            long duration = System.currentTimeMillis() - startTime;
            IndexingStatistics stats = statsAccumulator.build(duration);
            log.info("\n{}", stats);

            if (repositoryManagementService != null) {
                repositoryManagementService.saveRepositoryStats(repoId, stats);
            }

            log.info(
                    "[LARGE REPO - STREAMING SUCCESS] Successfully indexed repository '{}' via STREAMING pipeline: {} document(s) in {} batch(es) (duration: {} ms)",
                    repoId, totalSubmittedDocs.get(), totalBatchesDispatched.get(), duration);

            return new StreamingIndexResult(
                    totalSubmittedDocs.get(),
                    sparsePublished ? stagedSparseGenId : null);
        } catch (Throwable t) {
            indexingFailure = t;
            interrupted = Thread.interrupted() || t instanceof InterruptedException;
            log.error("[INDEX INCONSISTENCY] Large repository streaming failed for '{}'; stores may diverge: {}", repoId, t.getMessage());

            try {
                // Step 1: FAILURE_DETECTED -> ADMISSION_CLOSED
                firstFailureRef.compareAndSet(null, t);
                if (jobRegistered) {
                    embeddingQueue.failJob(jobId, firstFailureRef.get());
                }

                // Step 2: PRODUCERS_TERMINATED (cancel real worker Future handles and await termination)
                for (Future<?> f : new ArrayList<>(inFlightFutures)) {
                    f.cancel(true);
                }
                producersTerminated = shutdownAndAwaitTermination(executor);
                interrupted |= Thread.interrupted();

                // Step 3: PERSISTENCE_SETTLED (preserve awaitJobCompletion proof or await writer settlement)
                if (!jobRegistered || denseCompletionConfirmed) {
                    persistenceSettled = true;
                } else {
                    try {
                        embeddingQueue.awaitJobSettled(jobId, settlementTimeout);
                        persistenceSettled = true;
                    } catch (InterruptedException settleInterrupt) {
                        interrupted = true;
                        persistenceSettled = false;
                        log.error("Interrupted waiting for in-flight persistence settlement for job '{}' in repository '{}': {}",
                                jobId, repoId, settleInterrupt.getMessage());
                    } catch (Exception settleEx) {
                        persistenceSettled = false;
                        log.error("Timed out or failed waiting for in-flight persistence to settle for job '{}' in repository '{}': {}",
                                jobId, repoId, settleEx.getMessage());
                    }
                }

                // Step 4: ROLLBACK_COMPLETE (strictly guarded on producersTerminated && persistenceSettled && safe sparse state)
                SparseLiveState sparseState = assessStreamingSparseLiveState(
                        repoId, stagedSparseGenId, sparsePublished, stagedSparseSession);
                boolean newGenerationLive = (sparseState == SparseLiveState.LIVE);

                if (sparseState == SparseLiveState.UNKNOWN) {
                    rollbackCompleted = false;
                    log.error("[INDEX INCONSISTENCY] Streaming run failed for '{}' with unknown sparse publication status; skipping destructive rollback: {}",
                            repoId, t.getMessage());
                    if (repositoryManagementService != null && lookupSucceeded) {
                        surfaceInconsistentStatus(repoId,
                                "Streaming sparse publication status unknown after indexing failure: " + t.getMessage(),
                                t);
                    }
                } else if (!newGenerationLive) {
                    if (sparseSession != null && luceneGenerationStore != null) {
                        try {
                            luceneGenerationStore.discardGeneration(sparseSession);
                        } catch (Exception discardEx) {
                            log.debug("Error discarding sparse session on failure for {}: {}", repoId, discardEx.getMessage());
                        }
                        sparseSession = null;
                    }

                    if (!producersTerminated || !persistenceSettled) {
                        rollbackCompleted = false;
                        log.error("[UNRESOLVED STREAMING FAILURE] Skipping dense vector rollback for job '{}' in repository '{}' (producersTerminated={}, persistenceSettled={}); writes are unfenced and job remains UNRESOLVED_FENCED",
                                jobId, repoId, producersTerminated, persistenceSettled);
                        if (repositoryManagementService != null && lookupSucceeded) {
                            surfaceInconsistentStatus(repoId,
                                    "Streaming persistence did not settle after failure: " + t.getMessage(),
                                    t);
                        }
                    } else if (!lookupSucceeded || (repositoryPreviouslyIndexed && !useStagedVectorWrites)) {
                        // Failed before dispatching dense writes (lookup error or non-staged reindex guard) -> live vectors untouched
                        rollbackCompleted = true;
                    } else if (repositoryManagementService != null) {
                        EmbeddingQueue.JobSettlementSummary summary = jobRegistered
                                ? embeddingQueue.getJobSummary(jobId)
                                : null;
                        Set<String> persistedIds = (denseCompletionConfirmed && !completedPersistedIds.isEmpty())
                                ? completedPersistedIds
                                : (jobRegistered ? embeddingQueue.getPersistedRecordIds(jobId) : Collections.emptySet());
                        int distinctPersistedIds = persistedIds != null ? persistedIds.size() : 0;
                        int summarySubmitted = summary != null
                                ? Math.max(totalSubmittedDocs.get(), summary.submittedCount())
                                : totalSubmittedDocs.get();
                        int summaryCancelled = summary != null ? summary.cancelledCount() : 0;
                        int summaryPersisted = summary != null && summary.persistedCount() > 0
                                ? summary.persistedCount()
                                : distinctPersistedIds;
                        int deletedRows = 0;

                        if (!repositoryPreviouslyIndexed) {
                            // Brand-new repository: rollback only rows actually persisted by this failed job
                            if (persistedIds != null && !persistedIds.isEmpty()) {
                                try {
                                    deletedRows = repositoryManagementService.deleteVectorsByIds(persistedIds);
                                    rollbackCompleted = true;
                                } catch (Exception delEx) {
                                    rollbackCompleted = false;
                                    if (delEx != t) {
                                        t.addSuppressed(delEx);
                                    }
                                    log.error("Failed to clean up job dense vectors for '{}' on streaming failure: {}", repoId, delEx.getMessage());
                                }
                            } else {
                                rollbackCompleted = true;
                            }
                        } else {
                            // Existing repository with staged G2 writes: discard only staged G2 rows, leaving G1 untouched
                            try {
                                deletedRows = repositoryManagementService.discardStagedVectors(repoId, stagedSparseGenId);
                                rollbackCompleted = true;
                            } catch (Exception discardEx) {
                                rollbackCompleted = false;
                                if (discardEx != t) {
                                    t.addSuppressed(discardEx);
                                }
                                log.error("Failed to discard staged dense vectors for '{}': {}", repoId, discardEx.getMessage());
                            }
                        }

                        log.info("[STREAMING ROLLBACK] repo='{}' job='{}' submittedDocs={} cancelledRecords={} persistedRecords={} distinctPersistedIds={} deletedRows={} rollbackCompleted={}",
                                repoId, jobId, summarySubmitted, summaryCancelled, summaryPersisted,
                                distinctPersistedIds, deletedRows, rollbackCompleted);

                        if (lookupSucceeded && jobRegistered) {
                            surfaceInconsistentStatus(repoId, "Streaming indexing failed: " + t.getMessage(), t);
                        }
                    } else {
                        rollbackCompleted = true;
                    }
                } else {
                    rollbackCompleted = true;
                    log.warn("Post-publish step failed for streaming repository '{}'; retaining the published sparse generation and any pending dense promotion: {}",
                            repoId, t.getMessage());
                }

            } catch (Exception rollbackEx) {
                rollbackCompleted = false;
                if (rollbackEx != t) {
                    t.addSuppressed(rollbackEx);
                }
                log.error("Streaming rollback failed for '{}': {}", repoId, rollbackEx.getMessage());
            }

            log.error(
                    "[STREAMING FAILURE] Large repository streaming failed for '{}' after {} batch(es) and {} document(s): {}",
                    repoId, totalBatchesDispatched.get(), totalSubmittedDocs.get(), t.getMessage());

            if (t instanceof RuntimeException re) {
                throw re;
            }
            if (t instanceof IOException ioe) {
                throw ioe;
            }
            throw new RuntimeException("Large repository streaming pipeline failed", t);
        } finally {
            try {
                boolean terminatedInFinally = shutdownAndAwaitTermination(executor);
                if (indexingFailure != null) {
                    producersTerminated = producersTerminated || terminatedInFinally;
                }
            } finally {
                interrupted |= Thread.interrupted();
                try {
                    if (!jobRegistered || indexingFailure == null) {
                        embeddingQueue.cleanupJob(jobId);
                    } else if (producersTerminated && persistenceSettled && rollbackCompleted) {
                        embeddingQueue.cleanupJob(jobId);
                    } else {
                        embeddingQueue.markJobUnresolvedFenced(jobId);
                    }
                } catch (RuntimeException cleanupEx) {
                    if (indexingFailure == null) {
                        throw cleanupEx;
                    }
                    if (cleanupEx != indexingFailure) {
                        indexingFailure.addSuppressed(cleanupEx);
                    }
                    log.error("Failed to finalize streaming job '{}' cleanup state: {}", jobId, cleanupEx.getMessage());
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }

    private void surfaceInconsistentStatus(String repoId, String reason, Throwable primaryFailure) {
        if (repositoryManagementService == null) {
            return;
        }
        try {
            repositoryManagementService.markRepositoryInconsistent(repoId, reason);
        } catch (Exception markEx) {
            if (primaryFailure != null && markEx != primaryFailure) {
                primaryFailure.addSuppressed(markEx);
            }
            log.error("Failed to mark repository '{}' inconsistent: {}", repoId, markEx.getMessage(), markEx);
        }
    }

    /**
     * Converts, refragments, audits, stages, and dispatches a chunk slice in bounded sub-slices
     * aligned with {@code maxSubBatchSize}, acquiring a worker semaphore permit before preparing each
     * sub-slice so a blocked embedding provider caps in-memory prepared {@link Document} objects.
     */
    private void flushChunkSlice(
            List<CodeChunk> slice,
            String repoId,
            String jobId,
            int configuredWorkers,
            int maxSubBatchSize,
            Semaphore semaphore,
            ExecutorService executor,
            Set<Future<?>> inFlightFutures,
            AtomicReference<Throwable> firstFailureRef,
            BatchEmbeddingHelper helper,
            AtomicInteger totalSubmittedDocs,
            AtomicInteger totalBatchesDispatched,
            int passNumber,
            LuceneGenerationStore.StagingSession sparseSession,
            boolean useStagedVectorWrites,
            Set<String> targetVectorIds,
            EmbeddingBudgetValidator.AuditAccumulator auditAccumulator
    ) {
        if (slice == null || slice.isEmpty()) {
            return;
        }

        int dispatchSliceCap = Math.max(1, maxSubBatchSize);
        ChunkBudgetEstimator budgetEstimator = budgetValidator.getBudgetEstimator();
        boolean refragmentOverflow = shouldRefragmentOnOverflow(budgetEstimator);
        String genId = (sparseSession != null) ? sparseSession.getGenerationName() : null;
        String rev = (sparseSession != null) ? sparseSession.getRevision() : null;
        int subBatchCounter = 0;

        Iterator<CodeChunk> chunks = slice.iterator();
        Iterator<Document> converted = Collections.emptyIterator();
        Iterator<Document> pending = Collections.emptyIterator();

        while (pending.hasNext() || converted.hasNext() || chunks.hasNext()) {
            checkFailure(firstFailureRef);
            // Acquire worker permit BEFORE preparing documents so slow providers apply backpressure
            try {
                semaphore.acquire();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while acquiring embedding worker permit", ie);
            }

            boolean initialPermitHeld = true;
            try {
                if (firstFailureRef.get() != null) {
                    checkFailure(firstFailureRef);
                }

                List<Document> docs = new ArrayList<>(dispatchSliceCap);
                while (docs.size() < dispatchSliceCap) {
                    if (pending.hasNext()) {
                        docs.add(pending.next());
                    } else if (converted.hasNext()) {
                        Document doc = converted.next();
                        pending = (refragmentOverflow && budgetEstimator != null
                                ? DocumentConverter.refragmentDocument(doc, budgetEstimator)
                                : Stream.of(doc)).iterator();
                    } else if (chunks.hasNext()) {
                        CodeChunk chunk = chunks.next();
                        chunk.setRepositoryId(repoId);
                        List<Document> next = converter.convert(List.of(chunk));
                        converted = next != null ? next.iterator() : Collections.emptyIterator();
                    } else {
                        break;
                    }
                }
                if (docs.isEmpty()) {
                    continue;
                }
                if (auditAccumulator != null) {
                    budgetValidator.validate(docs, auditAccumulator);
                } else {
                    budgetValidator.validateAndAudit(docs, slice);
                }

                if (!docs.isEmpty() && (genId != null || rev != null)) {
                    List<Document> taggedDocs = new ArrayList<>(docs.size());
                    for (Document d : docs) {
                        Map<String, Object> meta = new LinkedHashMap<>(d.getMetadata() != null ? d.getMetadata() : Map.of());
                        if (genId != null && !genId.isBlank()) {
                            meta.put(RetrievalConstants.METADATA_GENERATION_ID, genId);
                        }
                        if (rev != null && !rev.isBlank()) {
                            meta.put(RetrievalConstants.METADATA_REVISION, rev);
                        }
                        taggedDocs.add(d.mutate().metadata(meta).build());
                    }
                    docs = taggedDocs;
                }

                // Stage validated converted documents into sparse index before dense dispatch
                if (sparseSession != null && !docs.isEmpty()) {
                    try {
                        sparseSession.writeDocuments(docs);
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to stage sparse documents for pass " + passNumber, e);
                    }
                }

                List<Document> denseDocs = docs;
                if (useStagedVectorWrites && genId != null && !genId.isBlank() && !docs.isEmpty()) {
                    List<Document> stagedDenseDocs = new ArrayList<>(docs.size());
                    for (Document d : docs) {
                        String chunkId = d.getMetadata() != null ? (String) d.getMetadata().get("chunkId") : null;
                        String targetId = (d.getId() != null && !d.getId().isBlank())
                                ? d.getId()
                                : com.shravan.jcode_intelligence.model.EmbeddedRecord.generateDeterministicId(
                                        repoId, chunkId, d.getText());
                        targetVectorIds.add(targetId);
                        String stagedId = java.util.UUID.nameUUIDFromBytes(
                                ("stage:" + genId + ":" + targetId).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                                .toString();
                        Map<String, Object> stagedMeta = new LinkedHashMap<>(d.getMetadata() != null ? d.getMetadata() : Map.of());
                        stagedMeta.remove("repositoryId");
                        stagedMeta.put("_stagedRepoId", repoId);
                        stagedMeta.put("_stagedGenerationId", genId);
                        stagedMeta.put("_stagedTargetId", targetId);
                        stagedDenseDocs.add(Document.builder()
                                .id(stagedId)
                                .text(d.getText())
                                .metadata(stagedMeta)
                                .build());
                    }
                    denseDocs = stagedDenseDocs;
                }

                final int capturedPass = passNumber;
                final int capturedSubBatch = ++subBatchCounter;
                final List<Document> finalStagedBatch = denseDocs;
                final AtomicReference<Future<?>> handleRef = new AtomicReference<>();
                final boolean[] taskFinished = new boolean[]{false};
                try {
                    Future<?> handle = executor.submit(() -> {
                        try {
                            helper.embedAndStage(repoId, jobId, finalStagedBatch,
                                    new EmbeddingBatchContext(capturedPass, capturedSubBatch));
                            int cumulativeEmbedded = totalSubmittedDocs.addAndGet(finalStagedBatch.size());
                            int batchesDispatched = totalBatchesDispatched.incrementAndGet();
                            boolean logAtInfo = batchesDispatched <= configuredWorkers
                                    || (batchesDispatched % WORKER_PROGRESS_LOG_INTERVAL == 0);
                            if (logAtInfo || log.isDebugEnabled()) {
                                String threadName = Thread.currentThread().getName();
                                String workerLabel = (threadName != null && !threadName.isBlank())
                                        ? threadName
                                        : "virtual-" + Thread.currentThread().threadId();
                                int activeWorkers = Math.max(1, configuredWorkers - semaphore.availablePermits());
                                int qSize = embeddingQueue.size();
                                int cumulativePersisted = embeddingQueue.getJobPersistedCount(jobId);
                                if (logAtInfo) {
                                    log.info(
                                            "[STREAMING WORKER PROGRESS] repo='{}' pass={} subBatch={} worker='{}' batchDocs={} activeWorkers={} queueSize={} cumulativeEmbedded={} cumulativePersisted={}",
                                            repoId, capturedPass, capturedSubBatch, workerLabel, finalStagedBatch.size(),
                                            activeWorkers, qSize, cumulativeEmbedded, cumulativePersisted);
                                } else {
                                    log.debug(
                                            "[STREAMING WORKER PROGRESS] repo='{}' pass={} subBatch={} worker='{}' batchDocs={} activeWorkers={} queueSize={} cumulativeEmbedded={} cumulativePersisted={}",
                                            repoId, capturedPass, capturedSubBatch, workerLabel, finalStagedBatch.size(),
                                            activeWorkers, qSize, cumulativeEmbedded, cumulativePersisted);
                                }
                            }
                        } catch (Throwable t) {
                            firstFailureRef.compareAndSet(null, t);
                            log.error("[STREAMING WORKER FAILURE] repo='{}' job='{}' pass={} subBatch={} error={}",
                                    repoId, jobId, capturedPass, capturedSubBatch, t.getMessage());
                            if (t instanceof RuntimeException re) {
                                throw re;
                            }
                            if (t instanceof Error err) {
                                throw err;
                            }
                            throw new RuntimeException(t);
                        } finally {
                            synchronized (handleRef) {
                                taskFinished[0] = true;
                                Future<?> tracked = handleRef.get();
                                if (tracked != null) {
                                    inFlightFutures.remove(tracked);
                                }
                            }
                            semaphore.release();
                        }
                    });
                    initialPermitHeld = false;
                    synchronized (handleRef) {
                        handleRef.set(handle);
                        if (!taskFinished[0]) {
                            inFlightFutures.add(handle);
                        }
                    }
                } catch (Throwable submitEx) {
                    firstFailureRef.compareAndSet(null, submitEx);
                    throw submitEx;
                }
            } finally {
                if (initialPermitHeld) {
                    semaphore.release();
                }
            }
        }

        // Release flushed references
        slice.clear();
    }

    private static boolean shouldRefragmentOnOverflow(ChunkBudgetEstimator estimator) {
        if (estimator instanceof CharBasedBudgetEstimator cbe && cbe.getEmbeddingBudgetConfig() != null) {
            return cbe.getEmbeddingBudgetConfig().getContextOverflowPolicy()
                    == EmbeddingBudgetConfig.ContextOverflowPolicy.REFRAGMENT;
        }
        return true;
    }

    private void checkFailure(AtomicReference<Throwable> firstFailureRef) {
        Throwable t = firstFailureRef.get();
        if (t != null) {
            if (t instanceof RuntimeException re) {
                throw re;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new RuntimeException("Streaming pipeline aborted due to earlier task failure", t);
        }
    }

    /**
     * Computes the dynamic streaming batch size based on real-time available JVM heap memory,
     * bounded above by {@code largeRepoConfig.getMaxPassChunks()}.
     */
    public int computeDynamicPassBatchSize() {
        return computeDynamicPassBatchSize(MemoryPressureController.HeapSnapshot.captureFromRuntime(), false);
    }

    /**
     * Computes the bounded dynamic streaming pass size for the provided heap snapshot and pressure state.
     */
    public int computeDynamicPassBatchSize(MemoryPressureController.HeapSnapshot snapshot, boolean inPressure) {
        return computeDynamicPassBatchSize(snapshot, inPressure, -1);
    }

    private int computeDynamicPassBatchSize(
            MemoryPressureController.HeapSnapshot snapshot,
            boolean inPressure,
            int previousThreshold) {
        int configuredBase = Math.max(1, largeRepoConfig.getBatchSize());
        int maxCap = Math.max(1, largeRepoConfig.getMaxPassChunks());
        if (configuredBase < 500) {
            return Math.min(configuredBase, maxCap);
        }

        MemoryPressureController.HeapSnapshot effectiveSnapshot = snapshot != null
                ? snapshot
                : MemoryPressureController.HeapSnapshot.captureFromRuntime();
        long realTimeAvailableMemory = effectiveSnapshot.availableBytes();

        double budgetFraction = (memoryClassificationConfig != null)
                ? memoryClassificationConfig.getBudgetFraction()
                : 0.4;

        long dynamicBudgetBytes = (long) (realTimeAvailableMemory * budgetFraction);
        long bytesPerChunk = 20_480L; // Calibrated ~20 KB per buffered in-memory CodeChunk
        long calculatedChunks = dynamicBudgetBytes / bytesPerChunk;

        int clampedBase = Math.min(configuredBase, maxCap);
        int dynamicThreshold = (int) Math.max(clampedBase, Math.min((long) maxCap, calculatedChunks));
        if (inPressure) {
            int pressureFloor = Math.max(1, Math.min(largeRepoConfig.getMinPressureFlushChunks(), clampedBase));
            dynamicThreshold = Math.max(pressureFloor, Math.min(dynamicThreshold, clampedBase / 2));
        }

        if (previousThreshold < 0 || dynamicThreshold != previousThreshold) {
            double availMb = realTimeAvailableMemory / (1024.0 * 1024.0);
            double budgetMb = dynamicBudgetBytes / (1024.0 * 1024.0);
            log.info("[STREAMING DYNAMIC HEAP SIZING] Real-time available heap: {} MB (budget: {}%, {} MB, inPressure={}). Pass threshold dynamically sized to {} chunks (base floor: {}, max cap: {})",
                    String.format("%.1f", availMb), String.format("%.0f", budgetFraction * 100.0), String.format("%.1f", budgetMb),
                    inPressure, dynamicThreshold, clampedBase, maxCap);
        } else if (log.isDebugEnabled()) {
            log.debug("[STREAMING DYNAMIC HEAP SIZING] Pass threshold unchanged at {} chunks (inPressure={})",
                    dynamicThreshold, inPressure);
        }

        return dynamicThreshold;
    }

    private boolean shutdownAndAwaitTermination(ExecutorService executor) {
        if (executor == null) {
            return true;
        }
        executor.shutdown();
        boolean interrupted = false;
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Streaming executor workers did not terminate within bounded 10s timeout");
                    return false;
                }
            }
            return executor.isTerminated();
        } catch (InterruptedException e) {
            interrupted = true;
            executor.shutdownNow();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                // bounded wait complete
            }
            return executor.isTerminated();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private enum SparseLiveState {
        LIVE,
        NOT_LIVE,
        UNKNOWN
    }

    private SparseLiveState assessStreamingSparseLiveState(String repoId,
                                                           String stagedSparseGenId,
                                                           boolean sparsePublished,
                                                           LuceneGenerationStore.StagingSession stagedSparseSession) {
        if (sparsePublished || (stagedSparseSession != null && stagedSparseSession.isCurrentPointerCommitted())) {
            return SparseLiveState.LIVE;
        }
        if (luceneGenerationStore == null || stagedSparseGenId == null || stagedSparseGenId.isBlank()) {
            return SparseLiveState.NOT_LIVE;
        }
        try {
            java.util.Optional<String> current = luceneGenerationStore.getCurrentGeneration(repoId);
            if (current.isPresent()) {
                return stagedSparseGenId.equals(current.get()) ? SparseLiveState.LIVE : SparseLiveState.NOT_LIVE;
            }
            if (luceneGenerationStore.hasCurrentPointerFile(repoId)) {
                return SparseLiveState.UNKNOWN;
            }
            return SparseLiveState.NOT_LIVE;
        } catch (Exception checkEx) {
            log.warn("Failed to verify live sparse generation for repository '{}': {}", repoId, checkEx.getMessage());
            return SparseLiveState.UNKNOWN;
        }
    }

    private WorkspaceFingerprint.Result computeStreamingFingerprintBestEffort(Path projectRoot,
                                                                              List<Path> processedFiles) {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) {
            return null;
        }
        try {
            return (processedFiles != null)
                    ? WorkspaceFingerprint.compute(projectRoot, processedFiles)
                    : WorkspaceFingerprint.compute(projectRoot);
        } catch (Exception e) {
            log.debug("Skipping streaming workspace fingerprint for '{}': {}", projectRoot, e.getMessage());
            return null;
        }
    }

    private void recordStage1PublishedSafely(String repoId, Stage1Provenance provenance) {
        if (repositoryEnrichmentStateStore == null || provenance == null) {
            return;
        }
        if (provenance.workspaceFingerprint() != null) {
            repositoryEnrichmentStateStore.recordStage1PublishedSafely(
                    repoId,
                    provenance.sparseGenerationId(),
                    provenance.sourceType(),
                    provenance.location(),
                    provenance.branch(),
                    provenance.commitSha(),
                    provenance.workspaceFingerprint());
        } else {
            repositoryEnrichmentStateStore.recordStage1PublishedSafely(
                    repoId,
                    provenance.sparseGenerationId(),
                    provenance.sourceType(),
                    provenance.location(),
                    provenance.branch(),
                    provenance.commitSha());
        }
    }
}
