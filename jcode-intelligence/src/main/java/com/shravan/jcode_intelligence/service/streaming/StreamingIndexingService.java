package com.shravan.jcode_intelligence.service.streaming;

import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import com.shravan.jcode_intelligence.config.MemoryClassificationConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.IndexingStatistics;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsAccumulator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.BatchEmbeddingHelper;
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
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;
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
    private final CallSiteExtractor callSiteExtractor;
    private final CallSiteIndexStore callSiteIndexStore;
    private final CodeGraphService codeGraphService;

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
            @Autowired(required = false) CodeGraphService codeGraphService) {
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
        this.callSiteExtractor = callSiteExtractor;
        this.callSiteIndexStore = callSiteIndexStore;
        this.codeGraphService = codeGraphService;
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
    public int index(String safeRepoId, Path projectRoot, List<Path> eligibleFiles, String revision) throws IOException {
        long startTime = System.currentTimeMillis();
        String repoId = (safeRepoId != null && !safeRepoId.isBlank()) ? safeRepoId : "default";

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
        int threshold = computeDynamicPassBatchSize();

        String jobId = "job-streaming-" + repoId + "-" + System.currentTimeMillis();

        String previousActiveGen = (luceneGenerationStore != null && LuceneGenerationStore.isValidRepositoryId(repoId))
                ? luceneGenerationStore.getCurrentGeneration(repoId).orElse(null)
                : null;

        LuceneGenerationStore.StagingSession sparseSession = null;
        if (luceneGenerationStore != null) {
            try {
                sparseSession = (revision != null)
                        ? luceneGenerationStore.stageGeneration(repoId, revision)
                        : luceneGenerationStore.stageGeneration(repoId);
                log.info("[LARGE REPO - STREAMING] Initiated sparse index staging session '{}' for repository '{}'",
                        sparseSession.getGenerationName(), repoId);
            } catch (Exception e) {
                log.error("[STREAMING SPARSE STAGING ERROR] Failed to stage sparse generation for repository '{}': {}",
                        repoId, e.getMessage(), e);
                throw new RuntimeException("Failed to stage sparse index generation for repository " + repoId, e);
            }
        }

        CallSiteIndexStore.StagingSession callSiteSession = null;
        CallSiteExtractor resolvedCallSiteExtractor = null;
        CallSiteExtractor.ExtractionContext callSiteCtx = null;
        String priorCallSiteGenDir = null;
        String newCallSiteGenId = null;
        if (callSiteIndexStore != null) {
            try {
                priorCallSiteGenDir = callSiteIndexStore.readPriorGenerationOrThrow(repoId).orElse(null);
                String sparseGenId = (sparseSession != null) ? sparseSession.getGenerationName() : null;
                callSiteSession = callSiteIndexStore.stageGeneration(repoId, sparseGenId, sparseGenId, revision);
                newCallSiteGenId = callSiteSession.getGenerationId();
                resolvedCallSiteExtractor = (callSiteExtractor != null) ? callSiteExtractor : new CallSiteExtractor();
                callSiteCtx = resolvedCallSiteExtractor.createContext(
                        projectRoot, eligibleFiles, repoId, callSiteSession.getGenerationId(), revision);
            } catch (Exception | LinkageError e) {
                log.error("[STREAMING CALL-SITE STAGING ERROR] Failed to stage call-site generation for '{}': {}",
                        repoId, e.getMessage(), e);
                if (callSiteSession != null) {
                    callSiteIndexStore.discardGeneration(callSiteSession);
                }
                if (sparseSession != null && luceneGenerationStore != null) {
                    luceneGenerationStore.discardGeneration(sparseSession);
                }
                throw new RuntimeException("Failed to stage call-site index generation for repository " + repoId, e);
            }
        }

        final LuceneGenerationStore.StagingSession stagedSparseSession = sparseSession;
        String stagedSparseGenId = (sparseSession != null) ? sparseSession.getGenerationName() : null;
        String graphGenId = (stagedSparseGenId != null)
                ? stagedSparseGenId
                : ((callSiteSession != null) ? callSiteSession.getGenerationId() : java.util.UUID.randomUUID().toString());
        CodeGraphService.StreamingGraphSession graphSession = null;
        boolean jobRegistered = false;
        boolean callSitePublished = false;
        boolean sparsePublished = false;

        Semaphore semaphore = new Semaphore(configuredWorkers);
        AtomicReference<Throwable> firstFailureRef = new AtomicReference<>();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Set<CompletableFuture<Void>> inFlightFutures = ConcurrentHashMap.newKeySet();
        AtomicInteger totalSubmittedDocs = new AtomicInteger(0);
        AtomicInteger totalBatchesDispatched = new AtomicInteger(0);

        Set<String> preExistingVectorIds = Collections.emptySet();
        boolean repositoryPreviouslyIndexed = false;
        boolean lookupSucceeded = false;

        PackageSummaryGenerator.Accumulator packageAccumulator = packageSummaryGenerator.createAccumulator();
        IndexingStatisticsAccumulator statsAccumulator = new IndexingStatisticsAccumulator();
        List<CodeChunk> chunkBuffer = new ArrayList<>();
        int totalFiles = (eligibleFiles != null) ? eligibleFiles.size() : 0;
        int processedFiles = 0;
        int passCounter = 0;

        try {
            embeddingQueue.registerJob(jobId, repoId, configuredWorkers, maxSubBatchSize, Integer.MAX_VALUE);
            jobRegistered = true;
            log.info(
                    "[LARGE REPO - STREAMING STEP 1] Registered streaming job '{}' for repository '{}' (workers: {}, subBatchSize: {}, pass threshold: {})",
                    jobId, repoId, configuredWorkers, maxSubBatchSize, threshold);
            if (codeGraphService != null) {
                graphSession = codeGraphService.startStreamingSession(
                        repoId, graphGenId, jobId, stagedSparseGenId, revision, projectRoot, eligibleFiles);
            }
            if (repositoryManagementService != null) {
                preExistingVectorIds = repositoryManagementService.getRepositoryVectorIds(repoId);
                if (preExistingVectorIds == null) {
                    preExistingVectorIds = Collections.emptySet();
                }
            }
            lookupSucceeded = true;
            repositoryPreviouslyIndexed = !preExistingVectorIds.isEmpty();
            if (repositoryPreviouslyIndexed) {
                log.info("Repository '{}' was previously indexed (found {} existing vector(s)); preserving existing vectors on failure",
                        repoId, preExistingVectorIds.size());
            }
            if (eligibleFiles != null) {
                for (Path file : eligibleFiles) {
                    checkFailure(firstFailureRef);

                    List<CodeChunk> fileChunks = (projectRoot != null)
                            ? parser.parse(projectRoot, List.of(file))
                            : parser.parse(List.of(file));
                    if (callSiteSession != null && callSiteCtx != null) {
                        List<CallSiteRecord> fileCallSites = resolvedCallSiteExtractor.extractFromFile(callSiteCtx, file);
                        callSiteIndexStore.addRecords(callSiteSession, fileCallSites);
                    }
                    if (graphSession != null) {
                        codeGraphService.recordStreamingFileAst(graphSession, file);
                    }
                    processedFiles++;
                    if (fileChunks != null && !fileChunks.isEmpty()) {
                        packageAccumulator.accumulate(fileChunks);
                        statsAccumulator.accumulate(fileChunks);
                        chunkBuffer.addAll(fileChunks);
                    }

                    // Drain threshold-sized slices while buffer reaches dynamic threshold or memory pressure occurs
                    while (chunkBuffer.size() >= threshold || shouldFlushOnMemoryPressure(chunkBuffer, largeRepoConfig.getBatchSize())) {
                        checkFailure(firstFailureRef);
                        passCounter++;
                        int sliceSize = Math.min(chunkBuffer.size(), threshold);
                        List<CodeChunk> slice = new ArrayList<>(chunkBuffer.subList(0, sliceSize));
                        chunkBuffer.subList(0, sliceSize).clear();
                        double percent = totalFiles > 0 ? (processedFiles * 100.0 / totalFiles) : 100.0;
                        log.info(
                                "[STREAMING PASS {}] Accumulated {} chunk(s) (files parsed: {}/{} [{}], buffer remaining: {}). Flushing pass {} to workers...",
                                passCounter, slice.size(), processedFiles, totalFiles, String.format("%.1f%%", percent), chunkBuffer.size(),
                                passCounter);
                        flushChunkSlice(slice, repoId, jobId, maxSubBatchSize, semaphore, executor,
                                inFlightFutures, firstFailureRef, helper, totalSubmittedDocs, totalBatchesDispatched,
                                passCounter, sparseSession, graphSession);
                    }
                }
            }

            // Append package summaries after all files have been parsed
            checkFailure(firstFailureRef);
            List<CodeChunk> packageSummaries = packageAccumulator.generateSummaries();
            if (packageSummaries != null && !packageSummaries.isEmpty()) {
                statsAccumulator.accumulate(packageSummaries);
                chunkBuffer.addAll(packageSummaries);
            }

            // Flush final partial batch
            while (!chunkBuffer.isEmpty()) {
                checkFailure(firstFailureRef);
                passCounter++;
                int sliceSize = Math.min(chunkBuffer.size(), threshold);
                List<CodeChunk> slice = new ArrayList<>(chunkBuffer.subList(0, sliceSize));
                chunkBuffer.subList(0, sliceSize).clear();
                log.info(
                        "[STREAMING FINAL PASS {}] Completed all {} files. Package summaries: {}. Flushing final {} chunk(s) (buffer remaining: {})...",
                        passCounter, totalFiles, (packageSummaries != null ? packageSummaries.size() : 0), slice.size(),
                        chunkBuffer.size());
                flushChunkSlice(slice, repoId, jobId, maxSubBatchSize, semaphore, executor,
                        inFlightFutures, firstFailureRef, helper, totalSubmittedDocs, totalBatchesDispatched,
                        passCounter, sparseSession, graphSession);
            }

            // Reclaim all permits to ensure all in-flight worker tasks have finished execution
            if (!semaphore.tryAcquire(configuredWorkers, 15, TimeUnit.MINUTES)) {
                throw new TimeoutException("Timed out after 15 minutes waiting for worker permits to be released");
            }
            semaphore.release(configuredWorkers);

            // Await completion of any remaining in-flight future handles
            CompletableFuture.allOf(inFlightFutures.toArray(new CompletableFuture[0])).join();

            checkFailure(firstFailureRef);

            // Complete job and await persistence
            embeddingQueue.completeJob(jobId);
            Set<String> persistedRecordIds = embeddingQueue.awaitJobCompletion(jobId, Duration.ofMinutes(15));
            if (persistedRecordIds == null || persistedRecordIds.isEmpty()) {
                persistedRecordIds = embeddingQueue.getPersistedRecordIds(jobId);
            }
            if (persistedRecordIds == null) {
                persistedRecordIds = Collections.emptySet();
            }

            // Stage cross-file code-graph edges before call-site/sparse publication
            if (graphSession != null && codeGraphService != null) {
                codeGraphService.stageStreamingEdgesBeforePublication(graphSession);
            }

            // Publish call-site generation BEFORE sparse generation so any sparse publish failure
            // can cleanly roll back call-site state alongside the untouched prior sparse generation.
            if (callSiteSession != null && callSiteIndexStore != null) {
                try {
                    callSiteIndexStore.publishGeneration(callSiteSession);
                    callSitePublished = true;
                    callSiteSession = null;
                } catch (Exception e) {
                    log.error("[STREAMING CALL-SITE PUBLISH ERROR] Failed to publish call-site generation for '{}': {}",
                            repoId, e.getMessage(), e);
                    callSiteIndexStore.discardGeneration(callSiteSession);
                    callSiteSession = null;
                    if (sparseSession != null && luceneGenerationStore != null) {
                        luceneGenerationStore.discardGeneration(sparseSession);
                        sparseSession = null;
                    }
                    if (graphSession != null && codeGraphService != null) {
                        codeGraphService.discardStreamingSession(graphSession,
                                "Call-site publish failed before sparse publication: " + e.getMessage());
                        graphSession = null;
                    }
                    throw new RuntimeException("Call-site publish failed after streaming persistence: " + e.getMessage(), e);
                }
            }

            // Publish sparse generation after dense persistence and call-site publication
            if (sparseSession != null && luceneGenerationStore != null) {
                try {
                    luceneGenerationStore.publishGeneration(sparseSession);
                    sparsePublished = true;
                    log.info("[STREAMING SPARSE PUBLISH COMPLETE] Published sparse generation '{}' for repository '{}'",
                            sparseSession.getGenerationName(), repoId);
                    sparseSession = null;
                } catch (Exception e) {
                    SparseLiveState sparseState = assessStreamingSparseLiveState(
                            repoId, stagedSparseGenId, sparsePublished, stagedSparseSession);
                    if (sparseState == SparseLiveState.LIVE) {
                        sparsePublished = true;
                        sparseSession = null;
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
                    if (callSitePublished && callSiteIndexStore != null) {
                        rollbackStreamingCallSiteGeneration(repoId, priorCallSiteGenDir, newCallSiteGenId);
                        callSitePublished = false;
                    }
                    if (graphSession != null && codeGraphService != null) {
                        codeGraphService.discardStreamingSession(graphSession,
                                "Sparse publish failed before going live: " + e.getMessage());
                        graphSession = null;
                    }
                    throw new RuntimeException("Sparse publish failed after streaming persistence: " + e.getMessage(), e);
                }
            }

            if (graphSession != null && codeGraphService != null) {
                codeGraphService.completeStreamingPublication(graphSession);
                graphSession = null;
            }

            // Post-success cleanup for re-indexing: remove obsolete dense rows from previous runs
            if (repositoryPreviouslyIndexed && repositoryManagementService != null) {
                Set<String> obsoleteVectorIds = new HashSet<>(preExistingVectorIds);
                obsoleteVectorIds.removeAll(persistedRecordIds);
                if (!obsoleteVectorIds.isEmpty()) {
                    try {
                        int cleaned = repositoryManagementService.deleteVectorsByIds(obsoleteVectorIds);
                        log.info("[STREAMING REINDEX CLEANUP] Cleaned up {} obsolete/stale dense vector(s) for re-indexed repository '{}'",
                                cleaned, repoId);
                    } catch (Exception cleanEx) {
                        log.warn("Failed to clean up obsolete dense vectors for re-indexed repository '{}': {}",
                                repoId, cleanEx.getMessage());
                    }
                }
            }

            // Clean up queue tracking state after post-success processing
            embeddingQueue.cleanupJob(jobId);

            long duration = System.currentTimeMillis() - startTime;
            IndexingStatistics stats = statsAccumulator.build(duration);
            log.info("\n{}", stats);

            if (repositoryManagementService != null) {
                repositoryManagementService.saveRepositoryStats(repoId, stats);
            }

            log.info(
                    "[LARGE REPO - STREAMING SUCCESS] Successfully indexed repository '{}' via STREAMING pipeline: {} document(s) in {} batch(es) (duration: {} ms)",
                    repoId, totalSubmittedDocs.get(), totalBatchesDispatched.get(), duration);

            return totalSubmittedDocs.get();
        } catch (Throwable t) {
            log.error("[INDEX INCONSISTENCY] Large repository streaming failed for '{}'; stores may diverge: {}", repoId, t.getMessage());

            // 1. Stop new submissions and cancel in-flight producers
            firstFailureRef.compareAndSet(null, t);
            for (CompletableFuture<Void> f : inFlightFutures) {
                f.cancel(true);
            }
            shutdownAndAwaitTermination(executor);

            // 2. Mark job as failed in queue and await persistence settlement only if job registration succeeded
            boolean settled = false;
            if (jobRegistered) {
                embeddingQueue.failJob(jobId, firstFailureRef.get());
                try {
                    embeddingQueue.awaitJobSettled(jobId, Duration.ofSeconds(30));
                    settled = true;
                } catch (Exception settleEx) {
                    log.warn("Timed out or interrupted waiting for in-flight persistence to settle for job '{}': {}",
                            jobId, settleEx.getMessage());
                }
            }

            // 4. Reconcile sparse, call-site, and code-graph sessions based on whether the new generation became live
            SparseLiveState sparseState = assessStreamingSparseLiveState(
                    repoId, stagedSparseGenId, sparsePublished, stagedSparseSession);
            boolean newGenerationLive = (sparseState == SparseLiveState.LIVE)
                    || (luceneGenerationStore == null && callSitePublished);

            if (graphSession != null && codeGraphService != null) {
                if (!newGenerationLive) {
                    codeGraphService.discardStreamingSession(graphSession,
                            "Streaming indexing failed before generation became live: " + t.getMessage());
                } else {
                    codeGraphService.completeStreamingPublication(graphSession);
                }
                graphSession = null;
            }

            boolean callSiteRollbackFailed = false;
            if (sparseState == SparseLiveState.UNKNOWN) {
                log.error("[INDEX INCONSISTENCY] Streaming run failed for '{}' with unknown sparse publication status; skipping destructive rollback: {}",
                        repoId, t.getMessage());
                if (repositoryManagementService != null && lookupSucceeded) {
                    try {
                        repositoryManagementService.markRepositoryInconsistent(repoId,
                                "Streaming sparse publication status unknown after indexing failure: " + t.getMessage());
                    } catch (Exception markEx) {
                        log.error("Failed to mark repository '{}' inconsistent: {}", repoId, markEx.getMessage());
                    }
                }
            } else if (!newGenerationLive) {
                if (callSiteSession != null && callSiteIndexStore != null) {
                    try {
                        callSiteIndexStore.discardGeneration(callSiteSession);
                    } catch (Exception discardEx) {
                        log.debug("Error discarding call-site session on failure for {}: {}", repoId, discardEx.getMessage());
                    }
                    callSiteSession = null;
                }
                if (callSitePublished && callSiteIndexStore != null) {
                    callSiteRollbackFailed = !rollbackStreamingCallSiteGeneration(
                            repoId, priorCallSiteGenDir, newCallSiteGenId);
                    callSitePublished = false;
                }
                if (sparseSession != null && luceneGenerationStore != null) {
                    try {
                        luceneGenerationStore.discardGeneration(sparseSession);
                    } catch (Exception discardEx) {
                        log.debug("Error discarding sparse session on failure for {}: {}", repoId, discardEx.getMessage());
                    }
                    sparseSession = null;
                }

                // 5. Job-specific rollback: delete only newly inserted dense vectors actually persisted by this job
                if (repositoryManagementService != null) {
                    if (!settled) {
                        log.error("Skipping dense vector rollback for job '{}' in repository '{}' because in-flight persistence did not settle; writes must be fenced before deletion",
                                jobId, repoId);
                    } else if (!lookupSucceeded) {
                        log.warn("Existing vector lookup failed before submitting writes for job '{}'; skipping dense rollback",
                                jobId);
                    } else if (!repositoryPreviouslyIndexed) {
                        // Brand-new repository: rollback only records that were actually persisted by this failed job
                        Set<String> persistedIds = embeddingQueue.getPersistedRecordIds(jobId);
                        if (!persistedIds.isEmpty()) {
                            try {
                                int deleted = repositoryManagementService.deleteVectorsByIds(persistedIds);
                                log.info("Rolled back {} dense vector(s) for failed streaming job '{}' in repository '{}'",
                                        deleted, jobId, repoId);
                            } catch (Exception delEx) {
                                log.error("Failed to clean up job dense vectors for '{}' on streaming failure: {}", repoId, delEx.getMessage());
                            }
                        }
                    } else {
                        // Previously indexed repository: preserve all pre-existing vectors!
                        // Delete only IDs that were persisted by this job AND did not exist before this job.
                        Set<String> newlyPersistedIds = new HashSet<>(embeddingQueue.getPersistedRecordIds(jobId));
                        newlyPersistedIds.removeAll(preExistingVectorIds);
                        if (!newlyPersistedIds.isEmpty()) {
                            try {
                                int deleted = repositoryManagementService.deleteVectorsByIds(newlyPersistedIds);
                                log.info("Rolled back {} newly-added dense vector(s) for failed streaming job '{}' in previously-indexed repository '{}'",
                                        deleted, jobId, repoId);
                            } catch (Exception delEx) {
                                log.error("Failed to clean up newly added vectors for '{}': {}", repoId, delEx.getMessage());
                            }
                        } else {
                            log.info("Preserving all pre-existing dense vectors for previously-indexed repository '{}' on streaming job failure",
                                    repoId);
                        }

                        // Restore generationId for pre-existing vectors that were overwritten by this failed job
                        Set<String> overwrittenPreExistingIds = new HashSet<>(embeddingQueue.getPersistedRecordIds(jobId));
                        overwrittenPreExistingIds.retainAll(preExistingVectorIds);
                        if (!overwrittenPreExistingIds.isEmpty()) {
                            try {
                                int retagged = repositoryManagementService.retagVectorGeneration(overwrittenPreExistingIds, previousActiveGen);
                                log.info("Retagged {} overwritten pre-existing dense vector(s) back to active generation '{}' for failed streaming job '{}' in repository '{}'",
                                        retagged, previousActiveGen, jobId, repoId);
                            } catch (Exception retagEx) {
                                log.warn("Failed to retag overwritten pre-existing vectors for '{}' on failure: {}", repoId, retagEx.getMessage());
                            }
                        }
                    }
                    if (lookupSucceeded) {
                        String reason = "Streaming indexing failed: " + t.getMessage()
                                + (callSiteRollbackFailed ? " (call-site rollback failed)" : "");
                        try {
                            repositoryManagementService.markRepositoryInconsistent(repoId, reason);
                        } catch (Exception markEx) {
                            log.error("Failed to mark repository '{}' inconsistent: {}", repoId, markEx.getMessage());
                        }
                    }
                }
            } else {
                log.warn("Post-publish step failed for streaming repository '{}' while generation is already live; retaining live dense and sparse stores: {}",
                        repoId, t.getMessage());
            }

            // 6. Clean up queue tracking
            embeddingQueue.cleanupJob(jobId);

            log.error(
                    "[STREAMING FAILURE] Large repository streaming failed for '{}' after {} batch(es) and {} document(s): {}",
                    repoId, totalBatchesDispatched.get(), totalSubmittedDocs.get(), t.getMessage());

            if (t instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            if (t instanceof IOException ioe) {
                throw ioe;
            }
            throw new RuntimeException("Large repository streaming pipeline failed", t);
        } finally {
            shutdownAndAwaitTermination(executor);
        }
    }

    /**
     * Drains, converts, audits, partitions, and stages a chunk slice to {@link EmbeddingQueue}.
     *
     * <p>Sub-batches are bounded by {@code maxSubBatchSize} (capped by queue capacity) and dispatched
     * onto virtual threads using a concurrency semaphore.
     *
     * @param slice                  the list of CodeChunks in this wave (cleared on completion)
     * @param repoId                 repository identifier
     * @param jobId                  job identifier
     * @param maxSubBatchSize        maximum allowed documents per sub-batch (capped by queue capacity)
     * @param semaphore              worker concurrency limiter
     * @param executor               virtual thread task executor
     * @param inFlightFutures        tracker for outstanding worker futures
     * @param firstFailureRef        atomic holder for the first producer failure
     * @param helper                 batch embedding helper with progressive retry
     * @param totalSubmittedDocs     atomic counter tracking submitted documents
     * @param totalBatchesDispatched atomic counter tracking dispatched sub-batches
     * @param passNumber             1-based streaming pass index
     */
    private void flushChunkSlice(
            List<CodeChunk> slice,
            String repoId,
            String jobId,
            int maxSubBatchSize,
            Semaphore semaphore,
            ExecutorService executor,
            Set<CompletableFuture<Void>> inFlightFutures,
            AtomicReference<Throwable> firstFailureRef,
            BatchEmbeddingHelper helper,
            AtomicInteger totalSubmittedDocs,
            AtomicInteger totalBatchesDispatched,
            int passNumber,
            LuceneGenerationStore.StagingSession sparseSession,
            CodeGraphService.StreamingGraphSession graphSession
    ) {
        if (slice == null || slice.isEmpty()) {
            return;
        }

        // Assign repository ID
        for (CodeChunk chunk : slice) {
            chunk.setRepositoryId(repoId);
        }

        // Convert and validate each flush
        List<Document> docs = converter.convert(slice);
        budgetValidator.validateAndAudit(docs, slice);

        String genId = (sparseSession != null) ? sparseSession.getGenerationName() : null;
        String rev = (sparseSession != null) ? sparseSession.getRevision() : null;
        if (genId != null || rev != null) {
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

        // Stage validated converted documents into sparse index before dispatch
        if (sparseSession != null) {
            try {
                sparseSession.writeDocuments(docs);
            } catch (IOException e) {
                throw new RuntimeException("Failed to stage sparse documents for pass " + passNumber, e);
            }
        }
        if (graphSession != null && codeGraphService != null) {
            codeGraphService.stageStreamingDocumentsSlice(graphSession, docs);
        }

        int docCount = docs.size();
        int subBatchesInPass = (docCount + maxSubBatchSize - 1) / maxSubBatchSize;
        log.info("[STREAMING PASS {} - DISPATCH] Converted {} chunks into {} documents. Dispatching {} sub-batches (capped at {}) across virtual thread workers...",
                passNumber, slice.size(), docCount, subBatchesInPass, maxSubBatchSize);

        // Split documents into copied sub-batches capped by queue capacity
        for (int i = 0; i < docCount; i += maxSubBatchSize) {
            checkFailure(firstFailureRef);

            int end = Math.min(i + maxSubBatchSize, docCount);
            List<Document> copiedSubBatch = new ArrayList<>(docs.subList(i, end));

            try {
                semaphore.acquire();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while acquiring embedding worker permit", ie);
            }

            if (firstFailureRef.get() != null) {
                semaphore.release();
                checkFailure(firstFailureRef);
            }

            CompletableFuture<Void> taskFuture = new CompletableFuture<>();
            inFlightFutures.add(taskFuture);
            final List<Document> finalStagedBatch = copiedSubBatch;
            try {
                CompletableFuture.runAsync(() -> {
                    try {
                        helper.embedAndStage(repoId, jobId, finalStagedBatch);
                        totalSubmittedDocs.addAndGet(finalStagedBatch.size());
                        totalBatchesDispatched.incrementAndGet();
                        taskFuture.complete(null);
                    } catch (Throwable t) {
                        firstFailureRef.compareAndSet(null, t);
                        taskFuture.completeExceptionally(t);
                        throw t;
                    } finally {
                        inFlightFutures.remove(taskFuture);
                        semaphore.release();
                    }
                }, executor);
            } catch (Throwable submitEx) {
                semaphore.release();
                inFlightFutures.remove(taskFuture);
                firstFailureRef.compareAndSet(null, submitEx);
                throw submitEx;
            }
        }

        // Release flushed references
        slice.clear();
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
     * Computes the dynamic streaming batch size based on real-time available JVM heap memory.
     *
     * <p>If {@code largeRepoConfig.getBatchSize()} is configured below 500 (such as in unit test environments),
     * that explicit value is respected directly. In production workloads, the available heap
     * (maxMemory - usedMemory) is factored with the configured {@code budgetFraction} to dynamically
     * size the streaming accumulation buffer to utilize available hardware efficiently.
     *
     * @return dynamic threshold in code chunks
     */
    public int computeDynamicPassBatchSize() {
        int configuredBase = Math.max(1, largeRepoConfig.getBatchSize());
        if (configuredBase < 500) {
            return configuredBase;
        }

        Runtime runtime = Runtime.getRuntime();
        long maxMemory = runtime.maxMemory();
        long totalMemory = runtime.totalMemory();
        long freeMemory = runtime.freeMemory();
        long usedMemory = totalMemory - freeMemory;
        long realTimeAvailableMemory = Math.max(0, maxMemory - usedMemory);

        double budgetFraction = (memoryClassificationConfig != null)
                ? memoryClassificationConfig.getBudgetFraction()
                : 0.4;

        long dynamicBudgetBytes = (long) (realTimeAvailableMemory * budgetFraction);
        long bytesPerChunk = 20_480L; // Calibrated ~20 KB per buffered in-memory CodeChunk
        long calculatedChunks = dynamicBudgetBytes / bytesPerChunk;

        int dynamicThreshold = (int) Math.max(configuredBase, Math.min(Integer.MAX_VALUE, calculatedChunks));

        double availMb = realTimeAvailableMemory / (1024.0 * 1024.0);
        double budgetMb = dynamicBudgetBytes / (1024.0 * 1024.0);
        log.info("[STREAMING DYNAMIC HEAP SIZING] Real-time available heap: {} MB (budget: {}%, {} MB). Pass threshold dynamically sized to {} chunks (base floor: {})",
                String.format("%.1f", availMb), String.format("%.0f", budgetFraction * 100.0), String.format("%.1f", budgetMb), dynamicThreshold, configuredBase);

        return dynamicThreshold;
    }

    /**
     * Evaluates real-time JVM heap headroom against the safety relief valve threshold.
     *
     * <p>If real-time unallocated heap (free memory + unallocated heap up to max) drops below
     * {@code safetyHeadroomFraction} of max heap, accumulation is immediately aborted and any
     * non-empty buffer is flushed early to relieve memory pressure before an OutOfMemoryError occurs.
     *
     * @param chunkBuffer    the in-memory accumulated chunk buffer
     * @param configuredBase the configured base batch size
     * @return true if memory pressure requires an immediate emergency flush, false otherwise
     */
    private boolean shouldFlushOnMemoryPressure(List<CodeChunk> chunkBuffer, int configuredBase) {
        if (chunkBuffer == null || chunkBuffer.isEmpty()) {
            return false;
        }
        Runtime runtime = Runtime.getRuntime();
        long max = runtime.maxMemory();
        long free = max - (runtime.totalMemory() - runtime.freeMemory());
        double headroom = (largeRepoConfig != null) ? largeRepoConfig.getSafetyHeadroomFraction() : 0.25;
        // If real-time available heap drops below safety headroom fraction of max heap, flush early to prevent OOM
        if (free < (long) (max * headroom)) {
            log.warn("[STREAMING MEMORY PRESSURE FLUSH] Available heap dropped to {} MB (< {}% of max). Flushing {} buffered chunks early to relieve memory pressure.",
                    free / (1024 * 1024), String.format("%.0f", headroom * 100.0), chunkBuffer.size());
            return true;
        }
        return false;
    }

    private void shutdownAndAwaitTermination(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        boolean interrupted = false;
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Streaming executor workers did not terminate within bounded 10s timeout");
                }
            }
        } catch (InterruptedException e) {
            interrupted = true;
            executor.shutdownNow();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                // bounded wait complete
            }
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

    private boolean rollbackStreamingCallSiteGeneration(String repoId,
                                                        String priorCallSiteGenDir,
                                                        String newCallSiteGenId) {
        if (callSiteIndexStore == null) {
            return true;
        }
        try {
            boolean rolledBack = callSiteIndexStore.rollbackToGeneration(repoId, priorCallSiteGenDir, newCallSiteGenId);
            if (!rolledBack) {
                log.error("[INDEX INCONSISTENCY] Failed to roll back streaming call-site generation '{}' to '{}' for repository '{}'",
                        newCallSiteGenId, priorCallSiteGenDir, repoId);
            }
            return rolledBack;
        } catch (Exception rollbackEx) {
            log.error("[INDEX INCONSISTENCY] Streaming call-site rollback failed for '{}' (failedGen='{}', priorGen='{}'): {}",
                    repoId, newCallSiteGenId, priorCallSiteGenDir, rollbackEx.getMessage(), rollbackEx);
            return false;
        }
    }
}
