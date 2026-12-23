package com.shravan.jcode_intelligence.service.impl;

import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingBudgetConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.IndexingStatistics;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsCalculator;
import com.shravan.jcode_intelligence.service.BatchEmbeddingHelper;
import com.shravan.jcode_intelligence.service.EmbeddingQueue;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.IndexingService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.classification.IndexingPipeline;
import com.shravan.jcode_intelligence.service.classification.IndexingPipelineSelector;
import com.shravan.jcode_intelligence.service.classification.PipelineSelection;
import com.shravan.jcode_intelligence.service.classification.RepositoryClassificationResult;
import com.shravan.jcode_intelligence.service.classification.RepositoryClassifier;
import com.shravan.jcode_intelligence.service.streaming.StreamingIndexingService;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Service implementation for parsing, chunking, embedding, and indexing Java
 * projects
 * into PGVector store.
 *
 * <p>
 * Supports memory-aware classification, routing to either the whole-repository
 * single-pass
 * (NORMAL) pipeline or the chunk-streaming (LARGE) pipeline (Issue #31).
 *
 * <p>
 * <strong>Write Fencing &amp; Persistence Semantics for LARGE
 * Streaming:</strong>
 * <ul>
 * <li>The streaming pipeline does not delete existing vector records; matching
 * deterministic
 * chunk IDs are updated via {@code ON CONFLICT (id) DO UPDATE}.</li>
 * <li>Stale rows remain if classes or methods are removed from the
 * repository.</li>
 * <li>In-flight JDBC writes may finish after failure because the queue does not
 * implement write fencing.</li>
 * </ul>
 */
@Service
public class IndexingServiceImpl implements IndexingService {

    private static final Logger log = LoggerFactory.getLogger(IndexingServiceImpl.class);

    private final JavaProjectParser parser;
    private final DocumentConverter converter;
    private final VectorStore vectorStore;
    private final GitService gitService;
    private final JdbcTemplate jdbcTemplate;
    private final PackageSummaryGenerator packageSummaryGenerator;
    private final IndexingStatisticsCalculator statisticsCalculator;
    private final EmbeddingBudgetValidator budgetValidator;
    private final ChunkingConfig chunkingConfig;
    private final com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService;
    private final RepositoryConcurrencyManager concurrencyManager;
    private final EmbeddingQueue embeddingQueue;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final RepositoryClassifier classifier;
    private final IndexingPipelineSelector selector;
    private final StreamingIndexingService streamingIndexingService;
    private final LuceneGenerationStore luceneGenerationStore;
    private final RepositoryEnrichmentStateStore repositoryEnrichmentStateStore;
    private final StructuralEnrichmentService structuralEnrichmentService;
    private final JavaSourceDiscovery javaSourceDiscovery = new JavaSourceDiscovery();
    private final ThreadLocal<SourceOrigin> pendingGitOrigin = new ThreadLocal<>();

    private record SourceOrigin(
            EnrichmentSourceType sourceType,
            String sourceLocation,
            String gitBranch,
            String commitSha) {
    }

    /**
     * Primary constructor with all dependencies including classification, queue
     * persistence,
     * optional streaming service, optional sparse Lucene generation store, optional
     * call-site index store, optional code-graph service, and optional enrichment state store.
     */
    @Autowired
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService,
            RepositoryConcurrencyManager concurrencyManager,
            @Autowired(required = false) EmbeddingQueue embeddingQueue,
            @Autowired(required = false) ObjectProvider<EmbeddingModel> embeddingModelProvider,
            @Autowired(required = false) RepositoryClassifier classifier,
            @Autowired(required = false) IndexingPipelineSelector selector,
            @Nullable StreamingIndexingService streamingIndexingService,
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore,
            @Autowired(required = false) CallSiteExtractor callSiteExtractor,
            @Autowired(required = false) CallSiteIndexStore callSiteIndexStore,
            @Autowired(required = false) CodeGraphService codeGraphService,
            @Autowired(required = false) RepositoryEnrichmentStateStore repositoryEnrichmentStateStore,
            @Autowired(required = false) StructuralEnrichmentService structuralEnrichmentService) {
        this.parser = parser;
        this.converter = converter;
        this.vectorStore = vectorStore;
        this.gitService = gitService;
        this.jdbcTemplate = jdbcTemplate;
        this.packageSummaryGenerator = packageSummaryGenerator;
        this.statisticsCalculator = statisticsCalculator;
        this.budgetValidator = budgetValidator;
        this.chunkingConfig = chunkingConfig;
        this.repositoryManagementService = repositoryManagementService;
        this.concurrencyManager = concurrencyManager != null ? concurrencyManager : new RepositoryConcurrencyManager();
        this.embeddingQueue = embeddingQueue;
        this.embeddingModelProvider = embeddingModelProvider;
        this.classifier = classifier;
        this.selector = selector;
        this.streamingIndexingService = streamingIndexingService;
        this.luceneGenerationStore = luceneGenerationStore;
        this.repositoryEnrichmentStateStore = repositoryEnrichmentStateStore;
        this.structuralEnrichmentService = structuralEnrichmentService;
    }

    /**
     * 21-argument constructor delegating with null structural enrichment service.
     */
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService,
            RepositoryConcurrencyManager concurrencyManager,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryClassifier classifier,
            IndexingPipelineSelector selector,
            StreamingIndexingService streamingIndexingService,
            LuceneGenerationStore luceneGenerationStore,
            CallSiteExtractor callSiteExtractor,
            CallSiteIndexStore callSiteIndexStore,
            CodeGraphService codeGraphService,
            RepositoryEnrichmentStateStore repositoryEnrichmentStateStore) {
        this(parser, converter, vectorStore, gitService, jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator,
                chunkingConfig, repositoryManagementService, concurrencyManager,
                embeddingQueue, embeddingModelProvider, classifier, selector,
                streamingIndexingService, luceneGenerationStore, callSiteExtractor, callSiteIndexStore,
                codeGraphService, repositoryEnrichmentStateStore, null);
    }

    /**
     * 20-argument constructor delegating with null enrichment state store.
     */
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService,
            RepositoryConcurrencyManager concurrencyManager,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryClassifier classifier,
            IndexingPipelineSelector selector,
            StreamingIndexingService streamingIndexingService,
            LuceneGenerationStore luceneGenerationStore,
            CallSiteExtractor callSiteExtractor,
            CallSiteIndexStore callSiteIndexStore,
            CodeGraphService codeGraphService) {
        this(parser, converter, vectorStore, gitService, jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator,
                chunkingConfig, repositoryManagementService, concurrencyManager,
                embeddingQueue, embeddingModelProvider, classifier, selector,
                streamingIndexingService, luceneGenerationStore, callSiteExtractor, callSiteIndexStore,
                codeGraphService, null);
    }

    /**
     * 19-argument constructor delegating with null code-graph service.
     */
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService,
            RepositoryConcurrencyManager concurrencyManager,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryClassifier classifier,
            IndexingPipelineSelector selector,
            StreamingIndexingService streamingIndexingService,
            LuceneGenerationStore luceneGenerationStore,
            CallSiteExtractor callSiteExtractor,
            CallSiteIndexStore callSiteIndexStore) {
        this(parser, converter, vectorStore, gitService, jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator,
                chunkingConfig, repositoryManagementService, concurrencyManager,
                embeddingQueue, embeddingModelProvider, classifier, selector,
                streamingIndexingService, luceneGenerationStore, callSiteExtractor, callSiteIndexStore, null);
    }

    /**
     * 17-argument constructor delegating with null call-site dependencies.
     */
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService,
            RepositoryConcurrencyManager concurrencyManager,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryClassifier classifier,
            IndexingPipelineSelector selector,
            StreamingIndexingService streamingIndexingService,
            LuceneGenerationStore luceneGenerationStore) {
        this(parser, converter, vectorStore, gitService, jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator,
                chunkingConfig, repositoryManagementService, concurrencyManager,
                embeddingQueue, embeddingModelProvider, classifier, selector,
                streamingIndexingService, luceneGenerationStore, null, null);
    }

    /**
     * 16-argument constructor delegating with null sparse store.
     */
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService,
            RepositoryConcurrencyManager concurrencyManager,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryClassifier classifier,
            IndexingPipelineSelector selector,
            StreamingIndexingService streamingIndexingService) {
        this(parser, converter, vectorStore, gitService, jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator,
                chunkingConfig, repositoryManagementService, concurrencyManager,
                embeddingQueue, embeddingModelProvider, classifier, selector,
                streamingIndexingService, null);
    }

    /**
     * 15-argument constructor delegating with null streaming service.
     */
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService,
            RepositoryConcurrencyManager concurrencyManager,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider,
            RepositoryClassifier classifier,
            IndexingPipelineSelector selector) {
        this(parser, converter, vectorStore, gitService, jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator,
                chunkingConfig, repositoryManagementService, concurrencyManager,
                embeddingQueue, embeddingModelProvider, classifier, selector, null);
    }

    /**
     * 13-argument constructor delegating with null classification and streaming
     * dependencies.
     */
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService,
            RepositoryConcurrencyManager concurrencyManager,
            EmbeddingQueue embeddingQueue,
            ObjectProvider<EmbeddingModel> embeddingModelProvider) {
        this(parser, converter, vectorStore, gitService, jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator,
                chunkingConfig, repositoryManagementService, concurrencyManager,
                embeddingQueue, embeddingModelProvider, null, null, null);
    }

    /**
     * Legacy constructor preserved for backwards compatibility with existing test
     * configurations.
     */
    public IndexingServiceImpl(
            JavaProjectParser parser,
            DocumentConverter converter,
            VectorStore vectorStore,
            GitService gitService,
            JdbcTemplate jdbcTemplate,
            PackageSummaryGenerator packageSummaryGenerator,
            IndexingStatisticsCalculator statisticsCalculator,
            EmbeddingBudgetValidator budgetValidator,
            ChunkingConfig chunkingConfig,
            com.shravan.jcode_intelligence.service.RepositoryManagementService repositoryManagementService) {
        this(parser, converter, vectorStore, gitService, jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator,
                chunkingConfig, repositoryManagementService, new RepositoryConcurrencyManager(),
                null, null, null, null, null);
    }

    @Override
    public int indexProject(String projectPath) throws IOException {
        String defaultRepoId = Path.of(projectPath).getFileName() != null
                ? Path.of(projectPath).getFileName().toString()
                : "default";
        return indexProject(projectPath, defaultRepoId);
    }

    /**
     * {@inheritDoc}
     *
     * <p>
     * Acquires the exclusive repository indexing lock, classifies repository memory
     * requirements,
     * routes to STREAMING or EXISTING pipeline, and guarantees release of the lock
     * upon completion.
     */
    @Override
    public int indexProject(String projectPath, String repositoryId) throws IOException {
        return indexProjectStage1WithOutcome(projectPath, repositoryId, false).indexedChunksCount();
    }

    @Override
    public IndexExecutionResult indexProject(String projectPath, String repositoryId, boolean includeGraph)
            throws IOException {
        if (!includeGraph) {
            return new IndexExecutionResult(indexProject(projectPath, repositoryId), null, null);
        }
        String safeRepoId = LuceneGenerationStore.validateRepositoryId(repositoryId);
        Stage1ExecutionOutcome stage1 = indexProjectStage1WithOutcome(projectPath, safeRepoId, true);
        return runInlineStage2Safely(
                safeRepoId, Path.of(projectPath), stage1.indexedChunksCount(), stage1.sparseGenerationId());
    }

    private record Stage1ExecutionOutcome(int indexedChunksCount, String sparseGenerationId) {
    }

    private IndexExecutionResult runInlineStage2Safely(String safeRepoId,
                                                       Path workspaceRoot,
                                                       int chunksCount,
                                                       String expectedSparseGenId) {
        if (structuralEnrichmentService == null) {
            return new IndexExecutionResult(
                    chunksCount,
                    EnrichmentStatus.FAILED.name(),
                    "StructuralEnrichmentService is not configured; Stage 1 index remains active.");
        }
        if (expectedSparseGenId == null || expectedSparseGenId.isBlank()) {
            log.warn("[INLINE STAGE 2 FAILED] Stage 1 succeeded ({} chunks) for repository '{}', but Stage 1 did not provide a published sparse generation ID for fenced enrichment.",
                    chunksCount, safeRepoId);
            return new IndexExecutionResult(
                    chunksCount,
                    EnrichmentStatus.FAILED.name(),
                    "Stage 1 did not return a published sparse generation ID for fenced Stage 2 enrichment; Stage 1 index remains active.");
        }
        try {
            EnrichResponse resp = structuralEnrichmentService.enrichWithWorkspace(
                    safeRepoId, workspaceRoot, expectedSparseGenId);
            return new IndexExecutionResult(chunksCount, resp.getStatus(), resp.getMessage());
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            log.warn("[INLINE STAGE 2 FAILED] Stage 1 succeeded ({} chunks) for repository '{}', but Stage 2 enrichment failed: {}",
                    chunksCount, safeRepoId, err, t);
            return new IndexExecutionResult(chunksCount, EnrichmentStatus.FAILED.name(), err);
        }
    }

    private Stage1ExecutionOutcome indexProjectStage1WithOutcome(String projectPath,
                                                               String repositoryId,
                                                               boolean requirePublishedGenerationId)
            throws IOException {
        long startTime = System.currentTimeMillis();
        String safeRepoId = LuceneGenerationStore.validateRepositoryId(repositoryId);

        SourceOrigin origin = consumeOrResolveOrigin(projectPath);

        if (concurrencyManager != null) {
            concurrencyManager.acquireOrThrow(safeRepoId);
        }

        try {
            Path rootPath = Path.of(projectPath);

            RepositoryClassificationResult classificationResult = null;
            PipelineSelection selection = null;
            if (classifier != null && selector != null) {
                try {
                    classificationResult = classifier.classify(rootPath);
                    selection = selector.select(classificationResult, safeRepoId);
                } catch (IOException | RuntimeException e) {
                    log.warn(
                            "Classification failed for repository '{}'; selecting existing pipeline because classification failed",
                            safeRepoId, e);
                    selection = selector.selectFailure("classification failed");
                    log.info("[STEP 1] Parsing repository source files at path: {} (classification failed fallback)",
                            rootPath);
                    return executeExistingPipeline(rootPath, safeRepoId, null, origin, startTime);
                }
                logClassificationInfo(safeRepoId, classificationResult, selection);
            }

            // Route to STREAMING if selected and components are available
            if (selection != null && selection.selectedPipeline() == IndexingPipeline.STREAMING) {
                EmbeddingModel embeddingModel = (embeddingModelProvider != null)
                        ? embeddingModelProvider.getIfAvailable()
                        : null;
                if (streamingIndexingService != null && embeddingQueue != null && embeddingModel != null) {
                    log.info(
                            "[LARGE REPO - STREAMING] Dispatching repository '{}' to STREAMING pipeline with {} eligible file(s)",
                            safeRepoId, classificationResult.eligibleFileCount());
                    streamingIndexingService.setPendingOrigin(
                            origin.sourceType(), origin.sourceLocation(), origin.gitBranch(), origin.commitSha());
                    try {
                        if (requirePublishedGenerationId) {
                            StreamingIndexingService.StreamingIndexResult streamingResult =
                                    streamingIndexingService.indexWithOutcome(
                                            safeRepoId, rootPath, classificationResult.eligibleFiles());
                            if (streamingResult == null) {
                                return new Stage1ExecutionOutcome(0, null);
                            }
                            return new Stage1ExecutionOutcome(
                                    streamingResult.indexedChunksCount(),
                                    streamingResult.sparseGenerationId());
                        }
                        int count = streamingIndexingService.index(
                                safeRepoId, rootPath, classificationResult.eligibleFiles());
                        return new Stage1ExecutionOutcome(count, null);
                    } finally {
                        streamingIndexingService.clearPendingOrigin();
                    }
                } else {
                    log.warn(
                            "STREAMING pipeline selected for repository '{}', but streaming components are unavailable (service={}, queue={}, model={}); falling back to existing pipeline with discovered files",
                            safeRepoId, streamingIndexingService != null, embeddingQueue != null,
                            embeddingModel != null);
                    return executeExistingPipeline(rootPath, safeRepoId, classificationResult.eligibleFiles(),
                            origin, startTime);
                }
            }

            List<Path> filesToParse = (classificationResult != null) ? classificationResult.eligibleFiles() : null;
            log.info(
                    "[NORMAL REPO - ONE PASS] Dispatching repository '{}' to whole-repository single-pass pipeline ({} eligible file(s))",
                    safeRepoId, (filesToParse != null ? filesToParse.size() : "all"));
            return executeExistingPipeline(rootPath, safeRepoId, filesToParse, origin, startTime);
        } finally {
            if (concurrencyManager != null) {
                concurrencyManager.release(safeRepoId);
            }
        }
    }

    private String resolveLiveSparseGenerationSafely(String safeRepoId) {
        if (luceneGenerationStore == null) {
            return null;
        }
        try {
            return luceneGenerationStore.getCurrentGeneration(safeRepoId).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Executes the whole-repository single-pass pipeline (NORMAL repositories or
     * LARGE fallback).
     *
     * <p>
     * Batches dispatched to {@link EmbeddingQueue} are strictly capped by
     * {@code embeddingQueue.getCapacity()}
     * to avoid queue overfill. On failure, worker threads are stopped via
     * {@link #shutdownAndAwaitTermination}
     * <em>before</em> {@code embeddingQueue.cleanupJob} is called to ensure no
     * in-flight retry producers
     * submit records to a cleaned-up job.
     */
    private Stage1ExecutionOutcome executeExistingPipeline(Path rootPath,
                                                            String safeRepoId,
                                                            List<Path> eligibleFiles,
                                                            SourceOrigin origin,
                                                            long startTime)
            throws IOException {
        String revision = (origin != null) ? origin.commitSha() : null;
        // [STEP 1] Parse repository source files into element chunks while hashing the exact parsed bytes
        List<CodeChunk> elementChunks;
        WorkspaceFingerprint.Result fingerprintResult;
        try (JavaProjectParser.DigestCaptureScope digestCapture = JavaProjectParser.captureFileDigests()) {
            if (eligibleFiles != null) {
                log.info("[STEP 1] Parsing {} eligible source file(s) for repository '{}' using EXISTING pipeline",
                        eligibleFiles.size(), safeRepoId);
                elementChunks = parser.parse(rootPath, eligibleFiles);
            } else {
                log.info("[STEP 1] Parsing repository source files at path: {}", rootPath);
                elementChunks = parser.parse(rootPath);
            }
            fingerprintResult = digestCapture.wasInvoked()
                    ? WorkspaceFingerprint.computeFromEntries(digestCapture.entries())
                    : computeStage1FingerprintBestEffort(rootPath, eligibleFiles);
        }
        log.info("[STEP 1 COMPLETE] Generated {} element chunk(s)", elementChunks.size());

        // [STEP 2] Generate package summaries across the entire repository
        log.info("[STEP 2] Generating repository-wide package summaries...");
        List<CodeChunk> packageChunks = packageSummaryGenerator.generatePackageSummaries(elementChunks);
        log.info("[STEP 2 COMPLETE] Generated {} package summary chunk(s)", packageChunks.size());

        // Combine element chunks and repo-wide package summary chunks
        List<CodeChunk> allChunks = new ArrayList<>(elementChunks);
        allChunks.addAll(packageChunks);

        for (CodeChunk chunk : allChunks) {
            chunk.setRepositoryId(safeRepoId);
        }

        // [STEP 3] Convert to Spring AI Document objects
        log.info("[STEP 3] Converting {} CodeChunks to Spring AI Documents...", allChunks.size());
        List<Document> documents = converter.convert(allChunks);
        ChunkBudgetEstimator estimator = (budgetValidator != null) ? budgetValidator.getBudgetEstimator() : null;
        if (estimator != null && shouldRefragmentOnOverflow(estimator)) {
            int beforeCount = documents.size();
            documents = DocumentConverter.refragmentOversizedDocuments(documents, estimator);
            if (documents.size() != beforeCount) {
                log.info("[STEP 3 PRE-STAGING REFRAGMENT] Refragmented oversized documents: {} -> {} document(s)",
                        beforeCount, documents.size());
            }
        }
        log.info("[STEP 3 COMPLETE] Converted {} Document(s)", documents.size());

        // [STEP 4] Pre-embedding budget validation and observability audit
        log.info("[STEP 4] Validating document sizes against embedding budget...");
        budgetValidator.validateAndAudit(documents, allChunks);
        log.info("[STEP 4 COMPLETE] All {} document(s) passed pre-embedding budget validation", documents.size());

        // Stage validated converted documents and provenance.json into sparse index BEFORE dense deletion
        String workspaceFingerprint = fingerprintResult != null ? fingerprintResult.fingerprint() : null;
        int indexedFileCount = (fingerprintResult != null && (fingerprintResult.fileCount() > 0 || elementChunks.isEmpty()))
                ? fingerprintResult.fileCount()
                : countIndexedFiles(eligibleFiles, elementChunks);
        LuceneGenerationStore.StagingSession sparseSession = null;
        String stagedSparseGenName = null;
        Stage1Provenance stage1Provenance = null;
        if (luceneGenerationStore != null) {
            try {
                log.info("[SPARSE STAGING] Staging {} validated document(s) for repository '{}'...", documents.size(),
                        safeRepoId);
                sparseSession = (revision != null)
                        ? luceneGenerationStore.stageGeneration(safeRepoId, revision)
                        : luceneGenerationStore.stageGeneration(safeRepoId);
                stagedSparseGenName = sparseSession.getGenerationName();
                stage1Provenance = buildAndValidateStage1Provenance(
                        stagedSparseGenName, origin, workspaceFingerprint, indexedFileCount);
                sparseSession.writeDocuments(documents);
                luceneGenerationStore.stageProvenance(sparseSession, stage1Provenance);
                log.info("[SPARSE STAGING COMPLETE] Successfully staged {} document(s) in generation '{}'",
                        documents.size(), sparseSession.getGenerationName());
            } catch (Exception e) {
                log.error("[SPARSE STAGING ERROR] Failed to stage sparse generation for repository '{}': {}",
                        safeRepoId, e.getMessage(), e);
                if (sparseSession != null) {
                    luceneGenerationStore.discardGeneration(sparseSession);
                    sparseSession = null;
                }
                throw new RuntimeException("Failed to stage sparse index generation for repository " + safeRepoId, e);
            }
        }

        final LuceneGenerationStore.StagingSession stagedSparseSession = sparseSession;
        String runJobId = "job-" + safeRepoId + "-" + System.currentTimeMillis();
        boolean sparsePublished = false;
        boolean stateRecorded = false;
        boolean denseRollbackHandled = false;
        try {
            // [STEP 5] Delete existing vectors for this repository
            log.info("[STEP 5] Cleaning up existing vector records for repository: {}", safeRepoId);
            deleteExistingRepositoryVectors(safeRepoId);

            final String activeGenerationId = (sparseSession != null) ? sparseSession.getGenerationName() : null;

            // [STEP 6] Embedding generation & vector storage (Queue-based staging or
            // parallel batch fallback)
            int totalDocs = documents.size();
            int configuredBatchSize = Math.max(1, chunkingConfig.getBatchSize());
            int queueCapacity = (embeddingQueue != null) ? embeddingQueue.getCapacity() : Integer.MAX_VALUE;
            int batchSize = Math.max(1, Math.min(configuredBatchSize, queueCapacity));
            int totalBatches = (int) Math.ceil((double) totalDocs / batchSize);

            int configuredMaxWorkers = Math.max(1, chunkingConfig.getMaxParallelWorkers());
            int workerCount = Math.max(1, Math.min(totalBatches, configuredMaxWorkers));

            long embeddingStartTime = System.currentTimeMillis();
            AtomicInteger completedDocs = new AtomicInteger(0);

            EmbeddingModel embeddingModel = (embeddingModelProvider != null) ? embeddingModelProvider.getIfAvailable()
                    : null;

            if (embeddingQueue != null && embeddingModel != null) {
                String jobId = runJobId;
                embeddingQueue.registerJob(jobId, safeRepoId, workerCount, batchSize, totalDocs);
                log.info(
                        "[STEP 6] Starting adaptive parallel batch embedding & queue staging for {} document(s) in {} batch(es) (batch size: {}, workers: {}, jobId: {})...",
                        totalDocs, totalBatches, batchSize, workerCount, jobId);

                Semaphore semaphore = new Semaphore(workerCount);
                AtomicReference<Throwable> firstFailureRef = new AtomicReference<>();
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
                BatchEmbeddingHelper embeddingHelper = new BatchEmbeddingHelper(embeddingQueue, embeddingModel);
                try {
                    List<CompletableFuture<Void>> futures = new ArrayList<>(totalBatches);
                    for (int i = 0; i < totalDocs; i += batchSize) {
                        if (firstFailureRef.get() != null) {
                            break;
                        }

                        int startIdx = i;
                        int endIdx = Math.min(i + batchSize, totalDocs);
                        List<Document> batch = documents.subList(startIdx, endIdx);
                        int batchNum = (startIdx / batchSize) + 1;

                        try {
                            semaphore.acquire();
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(
                                    "Interrupted while awaiting embedding worker permit for batch " + batchNum, ie);
                        }

                        if (firstFailureRef.get() != null) {
                            semaphore.release();
                            break;
                        }

                        try {
                            futures.add(CompletableFuture.runAsync(() -> {
                                try {
                                    log.info(
                                            "[BATCH {}/{}] Requesting embeddings & staging to queue for documents {}-{} of {}...",
                                            batchNum, totalBatches, startIdx + 1, endIdx, totalDocs);

                                    long batchStart = System.currentTimeMillis();

                                    String genId = activeGenerationId;
                                    List<Document> stagedBatch = batch;
                                    if (genId != null) {
                                        stagedBatch = new ArrayList<>(batch.size());
                                        for (Document d : batch) {
                                            Map<String, Object> meta = new LinkedHashMap<>(
                                                    d.getMetadata() != null ? d.getMetadata() : Map.of());
                                            meta.put(RetrievalConstants.METADATA_GENERATION_ID, genId);
                                            stagedBatch.add(d.mutate().metadata(meta).build());
                                        }
                                    }
                                    embeddingHelper.embedAndStage(safeRepoId, jobId, stagedBatch);

                                    long batchDuration = System.currentTimeMillis() - batchStart;
                                    int doneDocs = completedDocs.addAndGet(batch.size());
                                    double pct = ((double) doneDocs / totalDocs) * 100.0;
                                    log.info(
                                            "[BATCH {}/{} COMPLETE] Embedded & staged {} vector(s) to queue in {} ms | Progress: {}/{} ({})",
                                            batchNum, totalBatches, batch.size(), batchDuration, doneDocs, totalDocs,
                                            String.format("%.1f%%", pct));
                                } catch (Throwable t) {
                                    firstFailureRef.compareAndSet(null, t);
                                    throw t;
                                } finally {
                                    semaphore.release();
                                }
                            }, executor));
                        } catch (Throwable submitEx) {
                            semaphore.release();
                            firstFailureRef.compareAndSet(null, submitEx);
                            throw submitEx;
                        }
                    }

                    awaitAllOrCancelOnFailure(futures);

                    embeddingQueue.completeJob(jobId);
                    embeddingQueue.awaitJobCompletion(jobId, Duration.ofMinutes(15));
                } catch (Throwable t) {
                    embeddingQueue.failJob(jobId, t);
                    shutdownAndAwaitTermination(executor);
                    embeddingQueue.cleanupJob(jobId);
                    throw new RuntimeException("Embedding generation and queue staging failed during STEP 6", t);
                } finally {
                    shutdownAndAwaitTermination(executor);
                }
            } else {
                log.info(
                        "[STEP 6] Starting adaptive parallel batch vector store insertion for {} document(s) in {} batch(es) (batch size: {}, workers: {})...",
                        totalDocs, totalBatches, batchSize, workerCount);

                ExecutorService executor = Executors.newFixedThreadPool(workerCount);
                try {
                    List<CompletableFuture<Void>> futures = new ArrayList<>(totalBatches);

                    for (int i = 0; i < totalDocs; i += batchSize) {
                        int startIdx = i;
                        int endIdx = Math.min(i + batchSize, totalDocs);
                        List<Document> batch = documents.subList(startIdx, endIdx);
                        int batchNum = (startIdx / batchSize) + 1;

                        futures.add(CompletableFuture.runAsync(() -> {
                            log.info(
                                    "[BATCH {}/{}] Requesting embeddings & vector storage for documents {}-{} of {}...",
                                    batchNum, totalBatches, startIdx + 1, endIdx, totalDocs);

                            long batchStart = System.currentTimeMillis();
                            String genId = activeGenerationId;
                            List<Document> writeBatch = batch;
                            if (genId != null) {
                                writeBatch = new ArrayList<>(batch.size());
                                for (Document d : batch) {
                                    Map<String, Object> meta = new LinkedHashMap<>(
                                            d.getMetadata() != null ? d.getMetadata() : Map.of());
                                    meta.put(RetrievalConstants.METADATA_GENERATION_ID, genId);
                                    writeBatch.add(d.mutate().metadata(meta).build());
                                }
                            }
                            vectorStore.add(writeBatch);
                            long batchDuration = System.currentTimeMillis() - batchStart;

                            int doneDocs = completedDocs.addAndGet(batch.size());
                            double pct = ((double) doneDocs / totalDocs) * 100.0;
                            log.info(
                                    "[BATCH {}/{} COMPLETE] Embedded & stored {} vector(s) in {} ms | Progress: {}/{} ({})",
                                    batchNum, totalBatches, batch.size(), batchDuration, doneDocs, totalDocs,
                                    String.format("%.1f%%", pct));
                        }, executor));
                    }

                    awaitAllOrCancelOnFailure(futures);
                } finally {
                    shutdownAndAwaitTermination(executor);
                }
            }

            long embeddingDuration = System.currentTimeMillis() - embeddingStartTime;
            log.info(
                    "[STEP 6 COMPLETE] Successfully embedded & indexed {} document(s) across {} batch(es) in {} ms using {} worker(s)",
                    totalDocs, totalBatches, embeddingDuration, workerCount);

            // Publish sparse generation after queue persistence or all fallback writes and
            // before statistics
            if (sparseSession != null && luceneGenerationStore != null) {
                try {
                    luceneGenerationStore.publishGeneration(sparseSession);
                    sparsePublished = true;
                    sparseSession = null;
                    log.info("[SPARSE PUBLISH COMPLETE] Published sparse generation '{}' for repository '{}'",
                            stagedSparseGenName, safeRepoId);
                    if (stage1Provenance != null) {
                        recordStage1PublishedSafely(safeRepoId, stage1Provenance);
                        stateRecorded = true;
                    }

                    int sparseCount = luceneGenerationStore.getDocumentCount(safeRepoId);
                    if (sparseCount != documents.size()) {
                        log.warn(
                                "[SPARSE COUNT MISMATCH] Published sparse index document count ({}) does not match input document count ({}) for repository '{}'",
                                sparseCount, documents.size(), safeRepoId);
                    }
                } catch (Exception e) {
                    SparseLiveState sparseState = assessSparseLiveState(
                            safeRepoId, stagedSparseGenName, sparsePublished, stagedSparseSession);
                    if (sparseState == SparseLiveState.LIVE) {
                        sparsePublished = true;
                        sparseSession = null;
                        if (!stateRecorded && stage1Provenance != null) {
                            recordStage1PublishedSafely(safeRepoId, stage1Provenance);
                            stateRecorded = true;
                        }
                        log.warn(
                                "[SPARSE POST-PUBLISH WARNING] Failure after sparse generation '{}' became live for repository '{}'; retaining live stores: {}",
                                stagedSparseGenName, safeRepoId, e.getMessage(), e);
                        throw new RuntimeException(
                                "Post-publish check failed after sparse generation became live for repository "
                                        + safeRepoId,
                                e);
                    }
                    if (sparseState == SparseLiveState.UNKNOWN) {
                        sparseSession = null;
                        denseRollbackHandled = true;
                        log.error(
                                "[INDEX INCONSISTENCY] Unable to determine whether sparse generation '{}' became live for repository '{}'; preserving staged sparse and dense rows: {}",
                                stagedSparseGenName, safeRepoId, e.getMessage(), e);
                        if (repositoryManagementService != null) {
                            try {
                                repositoryManagementService.markRepositoryInconsistent(safeRepoId,
                                        "Sparse publication status is unknown: " + e.getMessage());
                            } catch (Exception markEx) {
                                log.error("Failed to mark repository '{}' inconsistent: {}", safeRepoId,
                                        markEx.getMessage());
                            }
                        }
                        throw new RuntimeException(
                                "Sparse publication status unknown for repository " + safeRepoId, e);
                    }
                    log.error(
                            "[INDEX INCONSISTENCY] Failed to publish sparse generation for repository '{}' after dense data was indexed; rolling back coordinated stores: {}",
                            safeRepoId, e.getMessage(), e);
                    if (sparseSession != null) {
                        luceneGenerationStore.discardGeneration(sparseSession);
                        sparseSession = null;
                    }
                    // Remove newly written dense rows only because the new sparse generation was confirmed not live
                    try {
                        deleteExistingRepositoryVectors(safeRepoId);
                        denseRollbackHandled = true;
                    } catch (Exception delEx) {
                        log.error(
                                "Failed to clean up dense vectors after sparse publication failure for repository '{}': {}",
                                safeRepoId, delEx.getMessage());
                    }
                    if (repositoryManagementService != null) {
                        try {
                            repositoryManagementService.markRepositoryInconsistent(safeRepoId,
                                    "Sparse publish failed after dense storage: " + e.getMessage());
                        } catch (Exception markEx) {
                            log.error("Failed to mark repository '{}' inconsistent: {}", safeRepoId,
                                    markEx.getMessage());
                        }
                    }
                    throw new RuntimeException("Failed to publish sparse generation for repository " + safeRepoId, e);
                }
            }
            if (sparsePublished && !stateRecorded && stage1Provenance != null) {
                recordStage1PublishedSafely(safeRepoId, stage1Provenance);
                stateRecorded = true;
            }
        } catch (Throwable t) {
            SparseLiveState sparseState = assessSparseLiveState(
                    safeRepoId, stagedSparseGenName, sparsePublished, stagedSparseSession);
            boolean newGenerationLive = (sparseState == SparseLiveState.LIVE);
            if (sparseState == SparseLiveState.UNKNOWN) {
                log.error(
                        "[INDEX INCONSISTENCY] Indexing run failed for repository '{}' with unknown sparse publication status; skipping destructive rollback: {}",
                        safeRepoId, t.getMessage());
                if (!denseRollbackHandled && repositoryManagementService != null) {
                    try {
                        repositoryManagementService.markRepositoryInconsistent(safeRepoId,
                                "Sparse publication status unknown after indexing failure: " + t.getMessage());
                    } catch (Exception statusEx) {
                        log.error("Failed to persist inconsistent repository status for '{}': {}", safeRepoId,
                                statusEx.getMessage());
                    }
                }
            } else if (!newGenerationLive) {
                log.error(
                        "[INDEX INCONSISTENCY] Indexing run failed for repository '{}' before new generation became live: {}",
                        safeRepoId, t.getMessage());
                if (sparseSession != null && luceneGenerationStore != null) {
                    try {
                        luceneGenerationStore.discardGeneration(sparseSession);
                    } catch (Exception discardEx) {
                        log.debug("Error discarding sparse session on failure for {}: {}", safeRepoId,
                                discardEx.getMessage());
                    }
                    sparseSession = null;
                }
                // Remove newly written dense rows only when their generation is not live
                if (!denseRollbackHandled) {
                    try {
                        deleteExistingRepositoryVectors(safeRepoId);
                    } catch (Exception cleanupEx) {
                        log.error("Failed to clean up dense vectors on indexing failure for '{}': {}", safeRepoId,
                                cleanupEx.getMessage());
                    }
                }
                if (!denseRollbackHandled && repositoryManagementService != null) {
                    try {
                        repositoryManagementService.markRepositoryInconsistent(safeRepoId,
                                "Indexing failed after sparse staging: " + t.getMessage());
                    } catch (Exception statusEx) {
                        log.error("Failed to persist inconsistent repository status for '{}': {}", safeRepoId,
                                statusEx.getMessage());
                    }
                }
            } else {
                log.warn("Post-publish step failed for repository '{}' while generation is already live; retaining live vectors: {}",
                        safeRepoId, t.getMessage());
            }
            throw t;
        }

        long duration = System.currentTimeMillis() - startTime;

        // [STEP 7] Compute and log structured indexing statistics
        IndexingStatistics stats = statisticsCalculator.calculate(allChunks, duration);
        log.info("\n{}", stats);

        if (repositoryManagementService != null) {
            repositoryManagementService.saveRepositoryStats(safeRepoId, stats);
        }

        return new Stage1ExecutionOutcome(
                documents.size(),
                sparsePublished ? stagedSparseGenName : null);
    }

    private enum SparseLiveState {
        LIVE,
        NOT_LIVE,
        UNKNOWN
    }

    private SparseLiveState assessSparseLiveState(String safeRepoId,
                                                  String stagedSparseGenName,
                                                  boolean sparsePublished,
                                                  LuceneGenerationStore.StagingSession stagedSparseSession) {
        if (sparsePublished || (stagedSparseSession != null && stagedSparseSession.isCurrentPointerCommitted())) {
            return SparseLiveState.LIVE;
        }
        if (luceneGenerationStore == null || stagedSparseGenName == null || stagedSparseGenName.isBlank()) {
            return SparseLiveState.NOT_LIVE;
        }
        try {
            java.util.Optional<String> current = luceneGenerationStore.getCurrentGeneration(safeRepoId);
            if (current.isPresent()) {
                return stagedSparseGenName.equals(current.get())
                        ? SparseLiveState.LIVE
                        : SparseLiveState.NOT_LIVE;
            }
            if (luceneGenerationStore.hasCurrentPointerFile(safeRepoId)) {
                return SparseLiveState.UNKNOWN;
            }
            return SparseLiveState.NOT_LIVE;
        } catch (Exception checkEx) {
            log.warn("Failed to verify live sparse generation for repository '{}': {}",
                    safeRepoId, checkEx.getMessage());
            return SparseLiveState.UNKNOWN;
        }
    }

    private void deleteExistingRepositoryVectors(String repositoryId) {
        log.info("Deleting existing vectors for repositoryId: {} via SQL", repositoryId);
        String sql = "DELETE FROM vector_store WHERE metadata->>'repositoryId' = ?";
        try {
            int rowsDeleted = jdbcTemplate.update(sql, repositoryId);
            log.info("Deleted {} existing vector record(s) for repositoryId: {}", rowsDeleted, repositoryId);
        } catch (Exception e) {
            log.error("Failed to delete existing vectors for repositoryId {}: {}", repositoryId, e.getMessage(), e);
            throw new RuntimeException("Failed to delete existing vectors for repository " + repositoryId, e);
        }
    }

    @Override
    public int indexGitRepository(String gitUrl) throws IOException {
        String repoId = extractRepoName(gitUrl);
        return indexGitRepository(gitUrl, repoId, null);
    }

    @Override
    public int indexGitRepository(String gitUrl, String repositoryId) throws IOException {
        return indexGitRepository(gitUrl, repositoryId, null);
    }

    @Override
    public int indexGitRepository(String gitUrl, String repositoryId, String branch) throws IOException {
        return indexGitRepositoryInternal(gitUrl, repositoryId, branch, false).indexedChunksCount();
    }

    @Override
    public IndexExecutionResult indexGitRepository(String gitUrl, String repositoryId, String branch,
                                                   boolean includeGraph) throws IOException {
        return indexGitRepositoryInternal(gitUrl, repositoryId, branch, includeGraph);
    }

    private IndexExecutionResult indexGitRepositoryInternal(String gitUrl, String repositoryId, String branch,
                                                            boolean includeGraph) throws IOException {
        Stage1Provenance.rejectEmbeddedCredentials(gitUrl);
        Path tempDir = null;
        try {
            log.info("Cloning Git repository: {}, branch: {}", gitUrl,
                    (branch != null && !branch.isBlank() ? branch.trim() : "DEFAULT"));
            tempDir = gitService.cloneRepository(gitUrl, branch);
            GitService.GitOriginMetadata gitMeta = gitService.resolveRepositoryOrigin(tempDir);
            if (gitMeta == null || trimToNull(gitMeta.commitSha()) == null) {
                GitService.GitOriginMetadata inspected = GitServiceImpl.inspectGitOrigin(tempDir);
                if (inspected != null && trimToNull(inspected.commitSha()) != null) {
                    gitMeta = new GitService.GitOriginMetadata(
                            firstNonBlank(gitMeta != null ? gitMeta.gitBranch() : null, inspected.gitBranch()),
                            inspected.commitSha());
                }
            }
            String resolvedBranch = firstNonBlank(
                    gitMeta != null ? gitMeta.gitBranch() : null,
                    branch);
            String resolvedSha = (gitMeta != null) ? gitMeta.commitSha() : null;
            pendingGitOrigin.set(new SourceOrigin(
                    EnrichmentSourceType.GIT,
                    trimToNull(gitUrl),
                    trimToNull(resolvedBranch),
                    trimToNull(resolvedSha)));
            if (includeGraph) {
                return indexProject(tempDir.toString(), repositoryId, true);
            }
            int count = indexProject(tempDir.toString(), repositoryId);
            return new IndexExecutionResult(count, null, null);
        } finally {
            pendingGitOrigin.remove();
            if (tempDir != null) {
                log.info("Cleaning up temporary git directory: {}", tempDir);
                gitService.cleanupRepository(tempDir);
            }
        }
    }

    private String extractRepoName(String gitUrl) {
        if (gitUrl == null) {
            return "git-repo";
        }
        String name = gitUrl.substring(gitUrl.lastIndexOf('/') + 1);
        if (name.endsWith(".git")) {
            name = name.substring(0, name.length() - 4);
        }
        return name.isEmpty() ? "git-repo" : name;
    }

    private void awaitAllOrCancelOnFailure(List<CompletableFuture<Void>> futures) {
        CompletableFuture<Void> allFutures = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        CompletableFuture<Void> firstFailure = new CompletableFuture<>();
        for (CompletableFuture<Void> f : futures) {
            f.whenComplete((res, ex) -> {
                if (ex != null) {
                    firstFailure.completeExceptionally(ex);
                }
            });
        }
        allFutures.whenComplete((res, ex) -> {
            if (ex == null) {
                firstFailure.complete(null);
            }
        });

        try {
            firstFailure.join();
        } catch (CompletionException ce) {
            for (CompletableFuture<Void> f : futures) {
                f.cancel(true);
            }
            Throwable cause = ce.getCause() != null ? ce.getCause() : ce;
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause);
        }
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
                    log.warn("Executor workers did not terminate within bounded 10s timeout");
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

    private void logClassificationInfo(String repositoryId, RepositoryClassificationResult result,
            PipelineSelection selection) {
        long maxHeap = result.maxHeapBytes();
        long budget = result.budgetBytes();
        long need = result.estimatedNeedBytes();

        String maxHeapMb = (maxHeap == Long.MAX_VALUE) ? "unlimited"
                : String.format(Locale.ROOT, "%.1f MB", maxHeap / (1024.0 * 1024.0));
        String budgetMb = (budget == Long.MAX_VALUE) ? "unlimited"
                : String.format(Locale.ROOT, "%.1f MB", budget / (1024.0 * 1024.0));
        String needMb = (need == Long.MAX_VALUE) ? "overflow"
                : String.format(Locale.ROOT, "%.1f MB", need / (1024.0 * 1024.0));

        log.info(
                "Repository classification | repo='{}' | LOC={} | eligibleFiles={} | maxHeap={} bytes ({}) | budget={} bytes ({}) | estimatedNeed={} bytes ({}) | classification={} | pipeline={} | overrideUsed={}",
                repositoryId,
                result.totalLoc(),
                result.eligibleFileCount(),
                maxHeap, maxHeapMb,
                budget, budgetMb,
                need, needMb,
                result.classification(),
                selection.selectedPipeline(),
                result.overrideUsed());
    }

    private SourceOrigin consumeOrResolveOrigin(String projectPath) {
        SourceOrigin origin = pendingGitOrigin.get();
        pendingGitOrigin.remove();
        if (origin != null) {
            return origin;
        }
        Path normalizedRoot = Path.of(projectPath).toAbsolutePath().normalize();
        GitService.GitOriginMetadata localGit = (gitService != null)
                ? gitService.resolveRepositoryOrigin(normalizedRoot)
                : GitServiceImpl.inspectGitOrigin(normalizedRoot);
        return new SourceOrigin(
                EnrichmentSourceType.LOCAL,
                normalizedRoot.toString(),
                localGit != null ? trimToNull(localGit.gitBranch()) : null,
                localGit != null ? trimToNull(localGit.commitSha()) : null);
    }

    private WorkspaceFingerprint.Result computeStage1FingerprintBestEffort(Path rootPath, List<Path> eligibleFiles) {
        if (rootPath == null || !Files.isDirectory(rootPath)) {
            return null;
        }
        try {
            List<Path> filesToHash = (eligibleFiles != null) ? eligibleFiles : javaSourceDiscovery.discover(rootPath);
            if (filesToHash != null) {
                for (Path p : filesToHash) {
                    if (p == null || !Files.isRegularFile(p)) {
                        return null;
                    }
                }
            }
            return WorkspaceFingerprint.compute(rootPath, filesToHash);
        } catch (Exception e) {
            log.debug("Skipping workspace fingerprint for '{}': {}", rootPath, e.getMessage());
            return null;
        }
    }

    private Stage1Provenance buildAndValidateStage1Provenance(String sparseGenId,
                                                              SourceOrigin origin,
                                                              String workspaceFingerprint,
                                                              int indexedFileCount) {
        EnrichmentSourceType srcType = (origin != null && origin.sourceType() != null)
                ? origin.sourceType()
                : EnrichmentSourceType.LOCAL;
        Stage1Provenance provenance = new Stage1Provenance(
                sparseGenId,
                srcType,
                origin != null ? origin.sourceLocation() : null,
                origin != null ? origin.gitBranch() : null,
                origin != null ? origin.commitSha() : null,
                workspaceFingerprint,
                Math.max(0, indexedFileCount),
                Instant.now());
        provenance.validateForPublication(sparseGenId);
        return provenance;
    }

    private static int countIndexedFiles(List<Path> eligibleFiles, List<CodeChunk> elementChunks) {
        if (eligibleFiles != null) {
            return eligibleFiles.size();
        }
        if (elementChunks == null || elementChunks.isEmpty()) {
            return 0;
        }
        Set<String> paths = new HashSet<>();
        for (CodeChunk chunk : elementChunks) {
            if (chunk != null && chunk.getFilePath() != null && !chunk.getFilePath().isBlank()) {
                paths.add(chunk.getFilePath().trim());
            }
        }
        return paths.size();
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

    private static String firstNonBlank(String first, String second) {
        String a = trimToNull(first);
        return a != null ? a : trimToNull(second);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean shouldRefragmentOnOverflow(ChunkBudgetEstimator estimator) {
        if (estimator instanceof CharBasedBudgetEstimator cbe && cbe.getEmbeddingBudgetConfig() != null) {
            return cbe.getEmbeddingBudgetConfig().getContextOverflowPolicy()
                    == EmbeddingBudgetConfig.ContextOverflowPolicy.REFRAGMENT;
        }
        return true;
    }
}