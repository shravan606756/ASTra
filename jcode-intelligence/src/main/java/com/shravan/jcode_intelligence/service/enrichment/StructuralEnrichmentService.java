package com.shravan.jcode_intelligence.service.enrichment;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.resolution.TypeSolver;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.exception.EnrichmentGenerationFenceException;
import com.shravan.jcode_intelligence.exception.EnrichmentNotIndexedException;
import com.shravan.jcode_intelligence.exception.EnrichmentSourceException;
import com.shravan.jcode_intelligence.exception.IndexingConflictException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.TypeSolverSupport;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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

    private volatile int workerCount = TypeSolverSupport.DEFAULT_MAX_WORKERS;
    private volatile int writerQueueCapacity = DEFAULT_WRITER_QUEUE_CAPACITY;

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
            @Autowired(required = false) JavaSourceDiscovery javaSourceDiscovery) {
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
        return enrich(repositoryId, overrideProjectPath);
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
        String safeRepoId = LuceneGenerationStore.validateRepositoryId(repositoryId);
        long startTime = System.currentTimeMillis();

        concurrencyManager.acquireOrThrow(safeRepoId);
        Path tempCloneDir = null;
        String targetSparseGenId = null;
        boolean buildingMarked = false;
        CallSiteIndexStore.StagingSession callSiteSession = null;
        CodeGraphService.Stage2GraphSession graphSession = null;

        try {
            Optional<RepositoryEnrichmentState> stateOpt = enrichmentStateStore.findByRepositoryId(safeRepoId);
            targetSparseGenId = resolveLiveSparseGeneration(safeRepoId, stateOpt);

            if (stateOpt.isEmpty()) {
                if (overrideProjectPath == null) {
                    throw new EnrichmentNotIndexedException(
                            "Repository '" + safeRepoId + "' has no Stage 1 provenance recorded; provide projectPath or re-index");
                }
                Path normalizedOverride = overrideProjectPath.toAbsolutePath().normalize();
                if (!Files.isDirectory(normalizedOverride)) {
                    throw new EnrichmentSourceException(
                            "Provided projectPath does not exist or is not a directory: " + normalizedOverride);
                }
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
                stateOpt = enrichmentStateStore.findByRepositoryId(safeRepoId);
            } else {
                RepositoryEnrichmentState existingState = stateOpt.get();
                if (existingState.enrichmentStatus() == EnrichmentStatus.BUILDING
                        && targetSparseGenId.equals(existingState.sparseGenerationId())) {
                    throw new IndexingConflictException(
                            "Enrichment is already running for repository '" + safeRepoId + "'");
                }
            }

            buildingMarked = enrichmentStateStore.tryMarkBuilding(safeRepoId, targetSparseGenId);
            if (!buildingMarked) {
                throw new IndexingConflictException(
                        "Cannot start Stage 2 enrichment for repository '" + safeRepoId
                                + "' against sparse generation '" + targetSparseGenId
                                + "' (state is BUILDING or sparse generation changed)");
            }

            ResolvedWorkspace workspace = resolveWorkspace(safeRepoId, stateOpt.orElse(null), overrideProjectPath);
            tempCloneDir = workspace.tempCloneDir();
            Path workspaceRoot = workspace.workspaceRoot();
            String effectiveRevision = workspace.revision();

            List<Path> eligibleFiles = javaSourceDiscovery.discover(workspaceRoot);
            log.info("[STAGE 2 ENRICH START] repo='{}' sparseGen='{}' workspace='{}' files={}",
                    safeRepoId, targetSparseGenId, workspaceRoot, eligibleFiles.size());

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
                final CodeGraphService.Stage2GraphSession activeGraphSession = graphSession;
                stage1ChunkHydrator.streamStage1Chunks(
                        safeRepoId,
                        targetSparseGenId,
                        view -> codeGraphService.ingestStage2ChunkView(activeGraphSession, view));
            }

            AtomicBoolean partialDegraded = new AtomicBoolean(false);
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
                        diagnosticNotes);
            }

            if (graphSession != null && graphSession.isCoherentSoFar()) {
                codeGraphService.flushAndStageStage2Edges(graphSession);
                if (!graphSession.isCoherentSoFar()) {
                    appendDiagnosticNote(diagnosticNotes, graphSession.getIncoherenceReason());
                }
            }

            verifySparseGenerationUnchanged(safeRepoId, targetSparseGenId);

            boolean callSitePublished = false;
            int callSiteCount = 0;
            if (callSiteSession != null) {
                callSiteIndexStore.publishGeneration(callSiteSession);
                callSitePublished = true;
                callSiteCount = callSiteSession.getRecordCount();
                callSiteSession = null;
            }

            boolean graphPublished = false;
            int graphNodeCount = 0;
            int graphEdgeCount = 0;
            if (graphSession != null) {
                codeGraphService.completeStage2Publication(graphSession);
                graphPublished = graphSession.isPublished();
                graphNodeCount = graphSession.getPersistedNodeCount();
                graphEdgeCount = graphSession.getPersistedEdgeCount();
                if (!graphPublished) {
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
            if (!completed) {
                log.warn("[STAGE 2 FENCE] State completion skipped for '{}' because sparse_generation_id advanced past '{}'",
                        safeRepoId, targetSparseGenId);
            }

            long durationMs = System.currentTimeMillis() - startTime;
            String message = finalStatus == EnrichmentStatus.READY
                    ? "Stage 2 structural enrichment completed."
                    : "Stage 2 structural enrichment completed with warnings: "
                            + (diagnosticSummary != null ? diagnosticSummary : "partial degradation");

            log.info("[STAGE 2 ENRICH {}] repo='{}' sparseGen='{}' callSites={} graphNodes={} graphEdges={} durationMs={}",
                    finalStatus, safeRepoId, targetSparseGenId, callSiteCount, graphNodeCount, graphEdgeCount, durationMs);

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
            discardStagingSafely(callSiteSession, graphSession, "Stage 2 aborted by JVM error: " + vme.getMessage());
            throw vme;
        } catch (Throwable t) {
            String failureMsg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            discardStagingSafely(callSiteSession, graphSession, "Stage 2 failed: " + failureMsg);
            if (buildingMarked && targetSparseGenId != null) {
                enrichmentStateStore.markFailedSafely(safeRepoId, targetSparseGenId, failureMsg);
            }
            if (t instanceof LuceneGenerationStore.SparseGenerationMismatchException mismatchEx) {
                throw new EnrichmentGenerationFenceException(mismatchEx.getMessage());
            }
            if (t instanceof EnrichmentNotIndexedException
                    || t instanceof EnrichmentSourceException
                    || t instanceof EnrichmentGenerationFenceException
                    || t instanceof IndexingConflictException
                    || t instanceof IllegalArgumentException) {
                throw (RuntimeException) t;
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Stage 2 enrichment failed for repository '" + safeRepoId + "': " + failureMsg, t);
        } finally {
            if (tempCloneDir != null && gitService != null) {
                gitService.cleanupRepository(tempCloneDir);
            }
            concurrencyManager.release(safeRepoId);
        }
    }

    private String resolveLiveSparseGeneration(String safeRepoId, Optional<RepositoryEnrichmentState> stateOpt) {
        if (luceneGenerationStore != null) {
            Optional<String> live = luceneGenerationStore.getCurrentGeneration(safeRepoId);
            if (live.isEmpty() || live.get().isBlank()) {
                throw new EnrichmentNotIndexedException(
                        "Repository '" + safeRepoId + "' has no active Stage 1 sparse generation.");
            }
            return live.get().trim();
        }
        String fallback = stateOpt
                .map(RepositoryEnrichmentState::sparseGenerationId)
                .map(StructuralEnrichmentService::trimToNull)
                .orElse(null);
        if (fallback == null) {
            throw new EnrichmentNotIndexedException(
                    "Repository '" + safeRepoId + "' is not indexed in Stage 1.");
        }
        return fallback;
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
                String expectedSha = trimToNull(state.commitSha());
                if (expectedSha != null && !expectedSha.equals(clonedSha)) {
                    throw new EnrichmentSourceException(
                            "Git commit SHA mismatch for repository '" + safeRepoId + "': expected '"
                                    + expectedSha + "' but remote HEAD is '" + clonedSha + "'");
                }
                return new ResolvedWorkspace(cloneDir, cloneDir, expectedSha != null ? expectedSha : clonedSha);
            } catch (RuntimeException ex) {
                gitService.cleanupRepository(cloneDir);
                throw ex;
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
            List<String> diagnosticNotes) throws Exception {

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
                    eligibleFiles,
                    workerCount,
                    () -> {
                        TypeSolver solver = TypeSolverSupport.createTypeSolver(sourceRoots);
                        JavaParser javaParser = TypeSolverSupport.createJavaParser(solver);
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
                                log.warn("Skipping unreadable file during Stage 2 enrichment: {}", file);
                                partialDegraded.set(true);
                                appendDiagnosticNote(diagnosticNotes, "Unreadable file: " + file.getFileName());
                                return;
                            }
                            ParseResult<CompilationUnit> parseResult = bundle.javaParser().parse(file);
                            if (!parseResult.isSuccessful() || parseResult.getResult().isEmpty()) {
                                log.warn("Skipping unparseable file during Stage 2 enrichment ({}): {}",
                                        file, parseResult.getProblems());
                                partialDegraded.set(true);
                                appendDiagnosticNote(diagnosticNotes, "Unparseable file: " + file.getFileName());
                                return;
                            }
                            cu = parseResult.getResult().get();
                            JavaProjectParser.attachRelativePath(cu, file, workspaceRoot);
                        } catch (VirtualMachineError vme) {
                            throw vme;
                        } catch (Exception | LinkageError e) {
                            log.warn("Isolated parse failure during Stage 2 enrichment for {}: {}", file, e.toString());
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
                                log.warn("Isolated call-site failure in {}: {}", file, e.toString());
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
                                log.warn("Isolated code-graph failure in {}: {}", file, e.toString());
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

    private void verifySparseGenerationUnchanged(String safeRepoId, String targetSparseGenId) {
        if (luceneGenerationStore == null) {
            return;
        }
        Optional<String> live = luceneGenerationStore.getCurrentGeneration(safeRepoId);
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

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
