package com.shravan.astra.graph;

import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.model.enrichment.ChunkMetadataView;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphCoherenceResult;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphNodeRecord;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.model.graph.WeightedGraphSeed;
import com.shravan.astra.repository.CodeGraphStore;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import com.shravan.astra.util.DocumentIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Coordinates extraction, generation-isolated staging, atomic publication, coherence checking,
 * retrieval expansion, and cleanup of the PostgreSQL code graph across both whole-repository
 * ({@code IndexingServiceImpl}) and streaming ({@code StreamingIndexingService}) pipelines.
 */
@Service
public class CodeGraphService {

    private static final Logger log = LoggerFactory.getLogger(CodeGraphService.class);
    private static final int DEFAULT_MAX_STREAMING_NODES = 100_000;
    private static final int DEFAULT_STARTUP_WARM_REPOSITORIES = 8;
    private static final long DEFAULT_STREAMING_MEMORY_BUDGET_BYTES = computeDefaultStreamingBudget();
    public static final int DEFAULT_STAGE2_BATCH_SIZE = 2_000;
    public static final int DEFAULT_STAGE2_IN_MEMORY_INVOCATION_LIMIT = 20_000;
    public static final long DEFAULT_STAGE2_HIERARCHY_MEMORY_BUDGET_BYTES = computeDefaultStreamingBudget();
    public static final long DEFAULT_STAGE2_OVERRIDE_MEMORY_BUDGET_BYTES = computeDefaultStreamingBudget();

    private final CodeGraphExtractor extractor;
    private final CodeGraphStore store;
    private final LuceneGenerationStore luceneGenerationStore;
    private final RetrievalConfig retrievalConfig;
    private volatile int maxStreamingNodes = DEFAULT_MAX_STREAMING_NODES;
    private volatile long streamingMemoryBudgetBytes = DEFAULT_STREAMING_MEMORY_BUDGET_BYTES;
    private volatile int stage2BatchSize = DEFAULT_STAGE2_BATCH_SIZE;
    private volatile int stage2InMemoryInvocationLimit = DEFAULT_STAGE2_IN_MEMORY_INVOCATION_LIMIT;
    private volatile long stage2HierarchyMemoryBudgetBytes = DEFAULT_STAGE2_HIERARCHY_MEMORY_BUDGET_BYTES;
    private volatile long stage2OverrideMemoryBudgetBytes = DEFAULT_STAGE2_OVERRIDE_MEMORY_BUDGET_BYTES;

    private static long computeDefaultStreamingBudget() {
        long maxMem = Runtime.getRuntime().maxMemory();
        if (maxMem <= 0 || maxMem == Long.MAX_VALUE) {
            return 64L * 1024 * 1024;
        }
        return Math.min(128L * 1024 * 1024, Math.max(8L * 1024 * 1024, maxMem / 6));
    }

    public void setMaxStreamingNodes(int maxStreamingNodes) {
        this.maxStreamingNodes = Math.max(1, maxStreamingNodes);
    }

    public void setStreamingMemoryBudgetBytes(long streamingMemoryBudgetBytes) {
        this.streamingMemoryBudgetBytes = Math.max(1024L, streamingMemoryBudgetBytes);
    }

    public void setStage2BatchSize(int stage2BatchSize) {
        this.stage2BatchSize = Math.max(1, stage2BatchSize);
    }

    public int getStage2BatchSize() {
        return stage2BatchSize;
    }

    public void setStage2InMemoryInvocationLimit(int limit) {
        this.stage2InMemoryInvocationLimit = Math.max(0, limit);
    }

    public int getStage2InMemoryInvocationLimit() {
        return stage2InMemoryInvocationLimit;
    }

    public void setStage2HierarchyMemoryBudgetBytes(long budgetBytes) {
        this.stage2HierarchyMemoryBudgetBytes = Math.max(256L, budgetBytes);
    }

    public long getStage2HierarchyMemoryBudgetBytes() {
        return stage2HierarchyMemoryBudgetBytes;
    }

    public void setStage2OverrideMemoryBudgetBytes(long budgetBytes) {
        this.stage2OverrideMemoryBudgetBytes = Math.max(256L, budgetBytes);
    }

    public long getStage2OverrideMemoryBudgetBytes() {
        return stage2OverrideMemoryBudgetBytes;
    }

    @Autowired
    public CodeGraphService(
            CodeGraphExtractor extractor,
            CodeGraphStore store,
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore,
            @Autowired(required = false) RetrievalConfig retrievalConfig) {
        this.extractor = extractor != null ? extractor : new CodeGraphExtractor();
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.luceneGenerationStore = luceneGenerationStore;
        this.retrievalConfig = retrievalConfig;
    }

    public CodeGraphService(
            CodeGraphExtractor extractor,
            CodeGraphStore store,
            LuceneGenerationStore luceneGenerationStore) {
        this(extractor, store, luceneGenerationStore, null);
    }

    public CodeGraphService(CodeGraphExtractor extractor, CodeGraphStore store) {
        this(extractor, store, null, null);
    }

    public CodeGraphStore getStore() {
        return store;
    }

    public CodeGraphExtractor getExtractor() {
        return extractor;
    }

    /**
     * Triggers non-blocking background warming for active repository code-graph snapshots after startup.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (retrievalConfig != null && !retrievalConfig.isGraphEnabled()) {
            return;
        }
        warmActiveRepositoriesOnStartupAsync();
    }

    public CompletableFuture<Void> warmActiveRepositoriesOnStartupAsync() {
        if (retrievalConfig != null && !retrievalConfig.isGraphEnabled()) {
            return CompletableFuture.completedFuture(null);
        }
        return store.warmActiveRepositoriesAsync(DEFAULT_STARTUP_WARM_REPOSITORIES);
    }

    public CompletableFuture<Void> warmActiveGenerationAsync(String repositoryId) {
        if ((retrievalConfig != null && !retrievalConfig.isGraphEnabled())
                || repositoryId == null
                || repositoryId.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        return store.warmActiveGenerationForRepositoryAsync(repositoryId);
    }

    // ── Whole-Repository Staging & Publication Handle ─────────

    public static final class WholeRepoSession {
        private final String repositoryId;
        private final String generationId;
        private final String jobId;
        private final String sparseGenerationId;
        private final String revision;
        private GraphStagingSession storeSession;
        private String incoherenceReason;
        private boolean edgesStaged;
        private volatile boolean published;

        private long initialGenerationSeq = -1L;

        private WholeRepoSession(String repositoryId,
                                 String generationId,
                                 String jobId,
                                 String sparseGenerationId,
                                 String revision) {
            this.repositoryId = repositoryId;
            this.generationId = generationId;
            this.jobId = jobId;
            this.sparseGenerationId = sparseGenerationId;
            this.revision = revision;
        }

        public String getRepositoryId() {
            return repositoryId;
        }

        public String getGenerationId() {
            return generationId;
        }

        public boolean isReadyToPublish() {
            return storeSession != null && edgesStaged && incoherenceReason == null;
        }

        public boolean isPublished() {
            return published;
        }

        public String getIncoherenceReason() {
            return incoherenceReason;
        }
    }

    /**
     * Extracts and stages the full code graph for a whole-repository indexing run BEFORE publication.
     * Any extraction or staging error discards partial staged rows so nothing incomplete can become
     * visible and preserves the failure reason for coherence recording if dense/sparse publish succeeds.
     */
    public WholeRepoSession stageWholeRepository(String repositoryId,
                                                 String generationId,
                                                 String jobId,
                                                 String sparseGenerationId,
                                                 String revision,
                                                 Path projectRoot,
                                                 List<Path> sourceFiles,
                                                 List<Document> documents) {
        String repo = requireRepo(repositoryId);
        String gen = (generationId != null && !generationId.isBlank()) ? generationId.trim() : UUID.randomUUID().toString();
        String job = (jobId != null && !jobId.isBlank()) ? jobId.trim() : "graph-" + gen;
        WholeRepoSession handle = new WholeRepoSession(repo, gen, job, sparseGenerationId, revision);
        try {
            GraphStagingSession session = store.beginStaging(repo, gen, job, sparseGenerationId, revision);
            handle.storeSession = session;
            handle.initialGenerationSeq = session.getGenerationSeq();

            List<GraphNodeRecord> nodes = extractor.toGraphNodes(repo, gen, documents);
            store.upsertStagedNodes(session, nodes);

            if (sourceFiles != null && !sourceFiles.isEmpty()) {
                List<CodeGraphExtractor.FileObservations> observations =
                        extractor.extractObservationsAll(projectRoot, sourceFiles, repo, gen);
                List<GraphEdgeRecord> edges = extractor.resolveEdges(repo, gen, nodes, observations);
                store.upsertStagedEdges(session, edges);
            }
            handle.edgesStaged = true;
            log.info("[CODE-GRAPH STAGING] Staged {} node(s) in generation '{}' for repository '{}'",
                    nodes.size(), gen, repo);
        } catch (Exception | StackOverflowError | LinkageError e) {
            String reason = "Code graph staging failed for generation '" + gen + "': " + e.getMessage();
            handle.incoherenceReason = reason;
            log.warn("[CODE-GRAPH STAGING INCOHERENT] {} (repo='{}'); discarding staged rows", reason, repo, e);
            if (handle.storeSession != null) {
                store.discardStagingGeneration(handle.storeSession, reason);
                handle.storeSession = null;
            }
        }
        return handle;
    }

    /**
     * Records a failed whole-repository graph initialization (for example during source discovery)
     * so staged rows are cleaned up and the incoherence reason is preserved for completion without
     * masquerading as an empty successful scan.
     */
    public WholeRepoSession failWholeRepositorySession(String repositoryId,
                                                       String generationId,
                                                       String jobId,
                                                       String sparseGenerationId,
                                                       String revision,
                                                       Throwable cause) {
        String repo = requireRepo(repositoryId);
        String gen = (generationId != null && !generationId.isBlank()) ? generationId.trim() : UUID.randomUUID().toString();
        String job = (jobId != null && !jobId.isBlank()) ? jobId.trim() : "graph-" + gen;
        WholeRepoSession handle = new WholeRepoSession(repo, gen, job, sparseGenerationId, revision);
        String detail = cause != null && cause.getMessage() != null ? cause.getMessage() : "source discovery failure";
        handle.incoherenceReason = "Code graph initialization failed for generation '" + gen + "': " + detail;
        log.warn("[CODE-GRAPH INIT INCOHERENT] {} (repo='{}')", handle.incoherenceReason, repo, cause);
        try {
            // Establish a monotonic generation fence before discarding staged rows so post-publication
            // incoherence recording is never skipped when an earlier completed generation already exists.
            GraphStagingSession fenced = store.beginStaging(repo, gen, job, sparseGenerationId, revision);
            handle.initialGenerationSeq = fenced.getGenerationSeq();
            store.discardStagingGeneration(fenced, handle.incoherenceReason);
        } catch (Exception fenceEx) {
            log.warn("Could not pre-fence failed whole-repository graph session '{}'@{} ({})",
                    repo, gen, fenceEx.getMessage());
        }
        return handle;
    }

    /**
     * Completes publication once sparse/dense stores are live, or records the exact incoherence reason
     * if graph staging or publication failed so retrieval safely falls back to the existing path.
     */
    public void completeWholeRepositoryPublication(WholeRepoSession handle) {
        if (handle == null) {
            return;
        }
        if (handle.isReadyToPublish()) {
            try {
                store.publishGeneration(handle.storeSession);
                handle.published = true;
                log.info("[CODE-GRAPH PUBLISH] Published coherent graph generation '{}' for repository '{}'",
                        handle.generationId, handle.repositoryId);
                return;
            } catch (Exception e) {
                String reason = "Code graph publication failed for generation '" + handle.generationId + "': " + e.getMessage();
                handle.incoherenceReason = reason;
                log.warn("[CODE-GRAPH PUBLISH INCOHERENT] {} (repo='{}'); falling back cleanly", reason, handle.repositoryId, e);
                store.discardStagingGeneration(handle.storeSession, reason);
                handle.storeSession = null;
            }
        }
        String reason = handle.incoherenceReason != null
                ? handle.incoherenceReason
                : "Code graph generation '" + handle.generationId + "' did not finish staging prior to publication";
        recordIncoherentBestEffort(
                handle.repositoryId, handle.generationId, handle.jobId,
                handle.sparseGenerationId, handle.revision, reason, handle.initialGenerationSeq);
    }

    /**
     * Discards a staged whole-repository session after a dense/sparse failure so no staged rows remain visible
     * and completed prior generations remain untouched.
     */
    public void discardWholeRepositoryStaging(WholeRepoSession handle, String reason) {
        if (handle == null || handle.storeSession == null) {
            return;
        }
        store.discardStagingGeneration(handle.storeSession, reason);
        handle.storeSession = null;
        handle.incoherenceReason = reason;
    }

    // ── Streaming Staging & Publication Handle ────────────────

    public static final class StreamingGraphSession {
        private final String repositoryId;
        private final String generationId;
        private final String jobId;
        private final String sparseGenerationId;
        private final String revision;
        private GraphStagingSession storeSession;
        private CodeGraphExtractor.ExtractionContext extractionContext;
        private final Map<String, GraphNodeRecord> nodesById = new ConcurrentHashMap<>();
        private final Map<String, CodeGraphExtractor.FileObservations> observationsByPath = new ConcurrentHashMap<>();
        private volatile String incoherenceReason;
        private volatile boolean edgesStaged;
        private volatile boolean published;
        private long initialGenerationSeq = -1L;
        private long estimatedRetainedBytes;

        private StreamingGraphSession(String repositoryId,
                                      String generationId,
                                      String jobId,
                                      String sparseGenerationId,
                                      String revision) {
            this.repositoryId = repositoryId;
            this.generationId = generationId;
            this.jobId = jobId;
            this.sparseGenerationId = sparseGenerationId;
            this.revision = revision;
        }

        public String getRepositoryId() {
            return repositoryId;
        }

        public String getGenerationId() {
            return generationId;
        }

        public String getIncoherenceReason() {
            return incoherenceReason;
        }

        public boolean isCoherentSoFar() {
            return storeSession != null && incoherenceReason == null;
        }

        public boolean isPublished() {
            return published;
        }
    }

    public StreamingGraphSession startStreamingSession(String repositoryId,
                                                       String generationId,
                                                       String jobId,
                                                       String sparseGenerationId,
                                                       String revision,
                                                       Path projectRoot,
                                                       List<Path> eligibleFiles) {
        String repo = requireRepo(repositoryId);
        String gen = (generationId != null && !generationId.isBlank()) ? generationId.trim() : UUID.randomUUID().toString();
        String job = (jobId != null && !jobId.isBlank()) ? jobId.trim() : "graph-streaming-" + gen;
        StreamingGraphSession session = new StreamingGraphSession(repo, gen, job, sparseGenerationId, revision);
        try {
            session.storeSession = store.beginStaging(repo, gen, job, sparseGenerationId, revision);
            session.initialGenerationSeq = session.storeSession.getGenerationSeq();
            session.extractionContext = extractor.createContext(projectRoot, eligibleFiles, repo, gen);
        } catch (Exception | StackOverflowError | LinkageError e) {
            String reason = "Failed to initialize streaming code graph session '" + gen + "': " + e.getMessage();
            session.incoherenceReason = reason;
            log.warn("[STREAMING CODE-GRAPH INIT INCOHERENT] {} (repo='{}')", reason, repo, e);
            if (session.storeSession != null) {
                store.discardStagingGeneration(session.storeSession, reason);
                session.storeSession = null;
            }
        }
        return session;
    }

    /**
     * Records AST observations for a single file during streaming. Retrying the same file
     * overwrites that file's observation idempotently without modifying any completed generation.
     */
    public void recordStreamingFileAst(StreamingGraphSession session, Path file) {
        if (session == null || !session.isCoherentSoFar() || file == null) {
            return;
        }
        try {
            CodeGraphExtractor.FileObservations obs = extractor.extractFromFile(session.extractionContext, file);
            String key = (obs.filePath() != null && !obs.filePath().isBlank())
                    ? obs.filePath()
                    : DocumentIdGenerator.normalizeFilePath(file.toString());
            long obsCost = estimateObservationBytes(obs);
            synchronized (session) {
                if (!session.isCoherentSoFar()) {
                    return;
                }
                CodeGraphExtractor.FileObservations prev = session.observationsByPath.put(key, obs);
                long delta = obsCost - (prev != null ? estimateObservationBytes(prev) : 0L);
                session.estimatedRetainedBytes = Math.max(0L, session.estimatedRetainedBytes + delta);
                if (session.estimatedRetainedBytes > streamingMemoryBudgetBytes) {
                    String reason = "Streaming graph memory budget exceeded (" + session.estimatedRetainedBytes
                            + " > " + streamingMemoryBudgetBytes + " bytes); degrading code graph cleanly";
                    failStreamingToIncoherent(session, reason, null);
                }
            }
        } catch (Exception | StackOverflowError | LinkageError e) {
            String reason = "AST graph extraction failed for file '" + file + "': " + e.getMessage();
            failStreamingToIncoherent(session, reason, e);
        }
    }

    /**
     * Stages converted slice documents (elements + package summaries) as deterministic graph nodes.
     */
    public void stageStreamingDocumentsSlice(StreamingGraphSession session, List<Document> documents) {
        if (session == null || !session.isCoherentSoFar() || documents == null || documents.isEmpty()) {
            return;
        }
        try {
            List<GraphNodeRecord> nodes = extractor.toGraphNodes(session.repositoryId, session.generationId, documents);
            synchronized (session) {
                if (!session.isCoherentSoFar()) {
                    return;
                }
                for (GraphNodeRecord n : nodes) {
                    if (n == null || n.nodeId() == null) {
                        continue;
                    }
                    GraphNodeRecord prev = session.nodesById.put(n.nodeId(), n);
                    long nodeCost = estimateNodeBytes(n);
                    long delta = nodeCost - (prev != null ? estimateNodeBytes(prev) : 0L);
                    session.estimatedRetainedBytes = Math.max(0L, session.estimatedRetainedBytes + delta);
                }
                if (session.nodesById.size() > maxStreamingNodes
                        || session.estimatedRetainedBytes > streamingMemoryBudgetBytes) {
                    String reason = "Streaming graph slice budget exceeded (nodes=" + session.nodesById.size()
                            + "/" + maxStreamingNodes + ", bytes=" + session.estimatedRetainedBytes
                            + "/" + streamingMemoryBudgetBytes + "); degrading code graph cleanly";
                    failStreamingToIncoherent(session, reason, null);
                    return;
                }
            }
            store.upsertStagedNodes(session.storeSession, nodes);
        } catch (Exception | StackOverflowError | LinkageError e) {
            String reason = "Failed to stage graph node slice for generation '" + session.generationId + "': " + e.getMessage();
            failStreamingToIncoherent(session, reason, e);
        }
    }

    /**
     * Resolves and stages all cross-file edges before sparse/call-site publication, releasing in-memory
     * node and observation caches immediately after staging.
     */
    public void stageStreamingEdgesBeforePublication(StreamingGraphSession session) {
        if (session == null || !session.isCoherentSoFar()) {
            return;
        }
        try {
            List<GraphEdgeRecord> edges = extractor.resolveEdges(
                    session.repositoryId,
                    session.generationId,
                    session.nodesById.values(),
                    session.observationsByPath.values());
            store.upsertStagedEdges(session.storeSession, edges);
            session.edgesStaged = true;
            log.info("[STREAMING CODE-GRAPH STAGED] Staged {} node(s) and {} edge(s) in generation '{}' for repository '{}'",
                    session.nodesById.size(), edges.size(), session.generationId, session.repositoryId);
        } catch (Exception | StackOverflowError | LinkageError e) {
            String reason = "Failed to resolve/stage graph edges before publication for generation '"
                    + session.generationId + "': " + e.getMessage();
            failStreamingToIncoherent(session, reason, e);
        } finally {
            clearStreamingBuffers(session);
        }
    }

    /**
     * Publishes the staged streaming graph once dense persistence and sparse publication have succeeded,
     * or records why it cannot supply a coherent graph (best-effort on marker write failures).
     */
    public void completeStreamingPublication(StreamingGraphSession session) {
        if (session == null) {
            return;
        }
        clearStreamingBuffers(session);
        if (session.isCoherentSoFar() && session.edgesStaged) {
            try {
                store.publishGeneration(session.storeSession);
                session.published = true;
                log.info("[STREAMING CODE-GRAPH PUBLISH] Published coherent graph generation '{}' for repository '{}'",
                        session.generationId, session.repositoryId);
                return;
            } catch (Exception e) {
                String reason = "Streaming graph publication failed for generation '" + session.generationId + "': " + e.getMessage();
                failStreamingToIncoherent(session, reason, e);
            }
        }
        String reason = session.incoherenceReason != null
                ? session.incoherenceReason
                : "Streaming graph generation '" + session.generationId + "' could not be staged coherently before publication";
        recordIncoherentBestEffort(
                session.repositoryId, session.generationId, session.jobId,
                session.sparseGenerationId, session.revision, reason, session.initialGenerationSeq);
    }

    public void discardStreamingSession(StreamingGraphSession session, String reason) {
        if (session == null) {
            return;
        }
        session.incoherenceReason = reason;
        clearStreamingBuffers(session);
        if (session.storeSession != null) {
            store.discardStagingGeneration(session.storeSession, reason);
            session.storeSession = null;
        }
    }

    private void failStreamingToIncoherent(StreamingGraphSession session, String reason, Throwable cause) {
        session.incoherenceReason = reason;
        log.warn("[STREAMING CODE-GRAPH INCOHERENT] {} (repo='{}')", reason, session.repositoryId, cause);
        clearStreamingBuffers(session);
        if (session.storeSession != null) {
            store.discardStagingGeneration(session.storeSession, reason);
            session.storeSession = null;
        }
    }

    private static void clearStreamingBuffers(StreamingGraphSession session) {
        if (session == null) {
            return;
        }
        synchronized (session) {
            session.nodesById.clear();
            session.observationsByPath.clear();
            session.estimatedRetainedBytes = 0L;
        }
    }

    private void recordIncoherentBestEffort(String repositoryId,
                                            String generationId,
                                            String jobId,
                                            String sparseGenerationId,
                                            String revision,
                                            String reason,
                                            long originalGenerationSeq) {
        try {
            store.recordIncoherentGeneration(
                    repositoryId, generationId, jobId, sparseGenerationId, revision, reason, originalGenerationSeq);
        } catch (Exception e) {
            log.warn("[CODE-GRAPH COHERENCE MARKER WARNING] Best-effort incoherence recording failed for repo='{}', gen='{}': {}",
                    repositoryId, generationId, e.getMessage(), e);
        }
    }

    private static long estimateObservationBytes(CodeGraphExtractor.FileObservations obs) {
        if (obs == null) {
            return 0L;
        }
        long bytes = 128L + estimateStringBytes(obs.filePath());
        for (CodeGraphExtractor.TypeHierarchyObservation th : obs.typeHierarchies()) {
            bytes += 96L
                    + estimateStringBytes(th.typeFqn())
                    + estimateStringBytes(th.directSuperClassFqn())
                    + estimateStringBytes(th.filePath())
                    + estimateStringListBytes(th.directInterfaceFqns())
                    + estimateStringListBytes(th.allAncestorFqns());
        }
        for (CodeGraphExtractor.CallableModifiersObservation mod : obs.callableModifiers()) {
            bytes += 48L + estimateStringBytes(mod.logicalChunkId());
        }
        for (CodeGraphExtractor.InvocationObservation inv : obs.invocations()) {
            bytes += 128L
                    + estimateStringBytes(inv.sourceLogicalChunkId())
                    + estimateStringBytes(inv.sourceTypeFqn())
                    + estimateStringBytes(inv.filePath())
                    + estimateStringBytes(inv.calleeOwnerFqn())
                    + estimateStringBytes(inv.calleeIdentityKey())
                    + estimateStringBytes(inv.receiverTypeFqn())
                    + estimateStringBytes(inv.snippet());
        }
        for (CodeGraphExtractor.OverrideRelationObservation rel : obs.overrideRelations()) {
            bytes += 64L
                    + estimateStringBytes(rel.subMethodLogicalId())
                    + estimateStringBytes(rel.subTypeFqn())
                    + estimateStringBytes(rel.ancOwnerFqn())
                    + estimateStringBytes(rel.ancIdentityKey())
                    + estimateStringBytes(rel.filePath());
        }
        return bytes;
    }

    private static long estimateNodeBytes(GraphNodeRecord node) {
        if (node == null) {
            return 0L;
        }
        return 192L
                + estimateStringBytes(node.nodeId())
                + estimateStringBytes(node.chunkId())
                + estimateStringBytes(node.logicalId())
                + estimateStringBytes(node.parentChunkId())
                + estimateStringBytes(node.packageName())
                + estimateStringBytes(node.className())
                + estimateStringBytes(node.elementName())
                + estimateStringBytes(node.signature())
                + estimateStringBytes(node.identityKey())
                + estimateStringBytes(node.filePath())
                + estimateStringBytes(node.superClass())
                + estimateStringListBytes(node.interfaces())
                + estimateStringListBytes(node.modifiers());
    }

    private static long estimateStringBytes(String value) {
        if (value == null || value.isEmpty()) {
            return 0L;
        }
        return 32L + (value.length() * 2L);
    }

    private static long estimateStringListBytes(Collection<String> values) {
        if (values == null || values.isEmpty()) {
            return 0L;
        }
        long sum = 24L;
        for (String v : values) {
            sum += 16L + estimateStringBytes(v);
        }
        return sum;
    }

    // ── Retrieval & Cleanup ───────────────────────────────────

    public record GraphRetrievalOutcome(
            GraphCoherenceResult coherence,
            List<String> neighborNodeIds,
            List<GraphTraversalHit> hits
    ) {
        public GraphRetrievalOutcome(GraphCoherenceResult coherence, List<String> neighborNodeIds) {
            this(coherence, neighborNodeIds, List.of());
        }

        public GraphRetrievalOutcome {
            neighborNodeIds = neighborNodeIds != null ? List.copyOf(neighborNodeIds) : List.of();
            hits = hits != null ? List.copyOf(hits) : List.of();
        }

        public boolean isUsable() {
            return coherence != null && coherence.usable();
        }
    }

    public static final int MAX_QUERY_TRAVERSAL_HOPS = 2;

    public GraphTraversalOptions defaultTraversalOptions() {
        return defaultTraversalOptions(EdgeTraversalProfile.BALANCED);
    }

    public GraphTraversalOptions defaultTraversalOptions(EdgeTraversalProfile profile) {
        EdgeTraversalProfile effectiveProfile = (profile != null) ? profile : EdgeTraversalProfile.BALANCED;
        if (retrievalConfig == null) {
            return GraphTraversalOptions.defaults().withProfile(effectiveProfile);
        }
        return new GraphTraversalOptions(
                Math.min(MAX_QUERY_TRAVERSAL_HOPS, Math.max(1, retrievalConfig.getGraphMaxHops())),
                retrievalConfig.getGraphHopDecay(),
                retrievalConfig.getGraphMinScoreThreshold(),
                retrievalConfig.getGraphMaxTier(),
                retrievalConfig.getGraphMaxFanoutPerNode(),
                retrievalConfig.getGraphMaxVisitedNodes(),
                retrievalConfig.getGraphMaxCandidates(),
                effectiveProfile
        );
    }

    /**
     * Checks whether the repository generation can supply a coherent code graph (matching live sparse
     * generation when sparse is active) and, if so, expands bounded multi-hop connected neighbor nodes.
     * On incoherence, mismatch, absence, or DB error, records why without failing retrieval.
     */
    public GraphRetrievalOutcome expandConnectedNodes(String repositoryId,
                                                      Collection<String> seedNodeIds,
                                                      Collection<String> seedSymbols,
                                                      int limit) {
        return expandConnectedNodes(repositoryId, seedNodeIds, seedSymbols, limit, EdgeTraversalProfile.BALANCED);
    }

    public GraphRetrievalOutcome expandConnectedNodes(String repositoryId,
                                                      Collection<String> seedNodeIds,
                                                      Collection<String> seedSymbols,
                                                      int limit,
                                                      EdgeTraversalProfile profile) {
        GraphTraversalOptions base = defaultTraversalOptions(profile);
        int maxCandidates = limit > 0 ? limit : base.maxCandidates();
        GraphTraversalOptions effective = new GraphTraversalOptions(
                Math.min(MAX_QUERY_TRAVERSAL_HOPS, base.maxHops()),
                base.hopDecay(),
                base.minScoreThreshold(),
                base.maxTier(),
                base.maxFanoutPerNode(),
                Math.max(base.maxVisitedNodes(), maxCandidates),
                maxCandidates,
                base.profile(),
                base.relationPolicy(),
                base.weightedSeeds(),
                base.explicitAnchorIds()
        );
        return expandConnectedNodes(repositoryId, seedNodeIds, seedSymbols, effective);
    }

    /**
     * Expands connected nodes using a canonical weighted seed frontier and plan-conditioned
     * traversal options.
     */
    public GraphRetrievalOutcome expandConnectedNodesWithFrontier(String repositoryId,
                                                                 com.shravan.astra.model.retrieval.StructuralQueryPlan plan,
                                                                 Collection<WeightedGraphSeed> seeds,
                                                                 GraphTraversalOptions options) {
        GraphTraversalOptions base = options != null ? options : defaultTraversalOptions();
        EdgeTraversalProfile.TraversalRelationPolicy policy = plan != null
                ? EdgeTraversalProfile.resolveRelationPolicy(plan)
                : base.relationPolicy();
        Set<String> explicitNodeIds = new LinkedHashSet<>();
        Set<String> seedSymbols = new LinkedHashSet<>();
        Set<String> anchorIds = new LinkedHashSet<>(base.explicitAnchorIds());
        List<WeightedGraphSeed> validSeeds = new ArrayList<>();
        if (seeds != null) {
            for (WeightedGraphSeed seed : seeds) {
                if (seed == null || seed.weight() <= 0.0) {
                    continue;
                }
                validSeeds.add(seed);
                if (seed.nodeId() != null) {
                    explicitNodeIds.add(seed.nodeId());
                    if (seed.explicitQueryAnchor()) {
                        anchorIds.add(seed.nodeId());
                    }
                } else if (seed.symbol() != null) {
                    seedSymbols.add(seed.symbol());
                }
            }
        }
        GraphTraversalOptions effective = new GraphTraversalOptions(
                Math.min(MAX_QUERY_TRAVERSAL_HOPS, base.maxHops()),
                base.hopDecay(),
                base.minScoreThreshold(),
                base.maxTier(),
                base.maxFanoutPerNode(),
                base.maxVisitedNodes(),
                base.maxCandidates(),
                base.profile(),
                policy,
                validSeeds,
                anchorIds
        );
        return expandConnectedNodes(repositoryId, explicitNodeIds, seedSymbols, effective);
    }

    /**
     * Bounded multi-hop weighted expansion using explicit traversal options (cached generation snapshot).
     */
    public GraphRetrievalOutcome expandConnectedNodes(String repositoryId,
                                                      Collection<String> seedNodeIds,
                                                      Collection<String> seedSymbols,
                                                      GraphTraversalOptions options) {
        if (retrievalConfig != null && !retrievalConfig.isGraphEnabled()) {
            return new GraphRetrievalOutcome(
                    GraphCoherenceResult.unavailable("Code graph retrieval is disabled"),
                    List.of(),
                    List.of()
            );
        }
        SparseInspectionResult sparseBefore = inspectLiveSparseGeneration(repositoryId);
        if (sparseBefore.degradedResult() != null) {
            return new GraphRetrievalOutcome(sparseBefore.degradedResult(), List.of(), List.of());
        }
        String expectedSparseGen = sparseBefore.expectedSparseGen();

        GraphCoherenceResult coherence = store.assessCoherence(repositoryId, expectedSparseGen);
        if (!coherence.usable()) {
            return new GraphRetrievalOutcome(coherence, List.of(), List.of());
        }

        try {
            GraphTraversalOptions rawEffective = options != null ? options : defaultTraversalOptions();
            boolean planDriven = !rawEffective.weightedSeeds().isEmpty()
                    || rawEffective.relationPolicy() != EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT;
            GraphTraversalOptions effective = (planDriven && rawEffective.maxHops() > MAX_QUERY_TRAVERSAL_HOPS)
                    ? new GraphTraversalOptions(
                            MAX_QUERY_TRAVERSAL_HOPS,
                            rawEffective.hopDecay(),
                            rawEffective.minScoreThreshold(),
                            rawEffective.maxTier(),
                            rawEffective.maxFanoutPerNode(),
                            rawEffective.maxVisitedNodes(),
                            rawEffective.maxCandidates(),
                            rawEffective.profile(),
                            rawEffective.relationPolicy(),
                            rawEffective.weightedSeeds(),
                            rawEffective.explicitAnchorIds())
                    : rawEffective;

            List<GraphTraversalHit> rawHits = store.traverseGeneration(
                    repositoryId, coherence.activeGenerationId(), seedNodeIds, seedSymbols, effective, true);

            // Re-verify live sparse and graph identities before returning hits (prevents returning stale hits across swaps)
            SparseInspectionResult sparseAfter = inspectLiveSparseGeneration(repositoryId);
            if (sparseAfter.degradedResult() != null) {
                return new GraphRetrievalOutcome(sparseAfter.degradedResult(), List.of(), List.of());
            }
            if (!Objects.equals(expectedSparseGen, sparseAfter.expectedSparseGen())) {
                GraphCoherenceResult swapped = GraphCoherenceResult.mismatch(
                        coherence.activeGenerationId(),
                        sparseAfter.expectedSparseGen(),
                        "Live sparse generation changed during graph traversal (was='"
                                + expectedSparseGen + "', now='" + sparseAfter.expectedSparseGen() + "')");
                return new GraphRetrievalOutcome(swapped, List.of(), List.of());
            }
            GraphCoherenceResult rechecked = store.assessCoherence(repositoryId, sparseAfter.expectedSparseGen());
            if (!rechecked.usable() || !Objects.equals(rechecked.activeGenerationId(), coherence.activeGenerationId())) {
                GraphCoherenceResult degraded = !rechecked.usable()
                        ? rechecked
                        : GraphCoherenceResult.mismatch(
                                rechecked.activeGenerationId(),
                                coherence.activeGenerationId(),
                                "Active graph generation changed during traversal (was='"
                                        + coherence.activeGenerationId() + "', now='" + rechecked.activeGenerationId() + "')");
                return new GraphRetrievalOutcome(degraded, List.of(), List.of());
            }

            String activeGen = rechecked.activeGenerationId();
            List<GraphTraversalHit> hits = (rawHits == null || rawHits.isEmpty())
                    ? List.of()
                    : rawHits.stream().map(h -> h.withGenerationId(activeGen)).toList();
            List<String> neighborIds = hits.stream().map(GraphTraversalHit::nodeId).toList();
            return new GraphRetrievalOutcome(rechecked, neighborIds, hits);
        } catch (CodeGraphStore.GenerationUnavailableException unavailableEx) {
            GraphCoherenceResult unavailable = GraphCoherenceResult.unavailable(unavailableEx.getMessage());
            log.info("[CODE-GRAPH UNAVAILABLE] {}; serving existing retrieval path", unavailable.reason());
            return new GraphRetrievalOutcome(unavailable, List.of(), List.of());
        } catch (Exception e) {
            GraphCoherenceResult failed = GraphCoherenceResult.failed(
                    "Code graph neighbor query failed for '" + repositoryId + "': " + e.getMessage());
            log.warn("[CODE-GRAPH FALLBACK] {}; serving existing retrieval path", failed.reason());
            return new GraphRetrievalOutcome(failed, List.of(), List.of());
        }
    }

    private record SparseInspectionResult(String expectedSparseGen, GraphCoherenceResult degradedResult) {}

    private SparseInspectionResult inspectLiveSparseGeneration(String repositoryId) {
        if (luceneGenerationStore == null
                || (retrievalConfig != null && !retrievalConfig.isSparseEnabled())
                || repositoryId == null
                || !LuceneGenerationStore.isValidRepositoryId(repositoryId.trim())) {
            return new SparseInspectionResult(null, null);
        }
        String repo = repositoryId.trim();
        try {
            boolean hasPointer = luceneGenerationStore.hasCurrentPointerFile(repo);
            boolean ready = luceneGenerationStore.isGenerationReady(repo);
            if (!ready) {
                if (hasPointer) {
                    return new SparseInspectionResult(null, GraphCoherenceResult.incoherent(
                            null, null,
                            "Sparse CURRENT pointer exists for '" + repo + "' but sparse index is unreadable or unvalidated"));
                }
                return new SparseInspectionResult(null, null);
            }
            Optional<String> currentGen = luceneGenerationStore.getCurrentGeneration(repo);
            if (currentGen.isEmpty() || currentGen.get().isBlank()) {
                return new SparseInspectionResult(null, GraphCoherenceResult.incoherent(
                        null, null,
                        "Sparse index reported ready for '" + repo + "' but CURRENT generation could not be read"));
            }
            return new SparseInspectionResult(currentGen.get().trim(), null);
        } catch (Exception e) {
            return new SparseInspectionResult(null, GraphCoherenceResult.incoherent(
                    null, null,
                    "Failed to inspect live sparse generation for '" + repo + "': " + e.getMessage()));
        }
    }

    public int deleteRepositoryGraph(String repositoryId) {
        return store.deleteRepositoryGraph(repositoryId);
    }

    // ── Monolithic-Scale Stage 2 Session (SlimNodeCatalog + Batched Persistence + Spill) ──

    public static final class Stage2GraphSession {
        private final String repositoryId;
        private final String generationId;
        private final String jobId;
        private final String sparseGenerationId;
        private final String revision;
        private GraphStagingSession storeSession;
        private long initialGenerationSeq = -1L;

        private final CodeGraphExtractor.SlimNodeCatalog catalog = new CodeGraphExtractor.SlimNodeCatalog();
        private final List<CodeGraphExtractor.TypeHierarchyObservation> hierarchies = new ArrayList<>();
        private final Map<String, Byte> callableFlags = new HashMap<>();
        private final Map<String, List<CodeGraphExtractor.OverrideRelationObservation>> genericOverridesBySubLogicalId = new HashMap<>();
        private final Map<String, List<CodeGraphExtractor.OverrideRelationObservation>> genericOverridesByAncKey = new HashMap<>();
        private final List<GraphNodeRecord> pendingNodeBatch;
        private final List<CodeGraphExtractor.InvocationObservation> inMemoryInvocations = new ArrayList<>();

        private Path invocationSpillPath;
        private DataOutputStream invocationSpillOut;
        private long invocationCount = 0L;
        private long hierarchyRetainedBytes = 0L;
        private long overrideRetainedBytes = 0L;
        private int persistedNodeCount = 0;
        private int persistedEdgeCount = 0;
        private int nodeFlushBatchCount = 0;
        private int edgeFlushBatchCount = 0;
        private volatile String incoherenceReason;
        private volatile boolean edgesStaged;
        private volatile boolean published;

        private Stage2GraphSession(String repositoryId,
                                   String generationId,
                                   String jobId,
                                   String sparseGenerationId,
                                   String revision,
                                   int batchCapacity) {
            this.repositoryId = repositoryId;
            this.generationId = generationId;
            this.jobId = jobId;
            this.sparseGenerationId = sparseGenerationId;
            this.revision = revision;
            this.pendingNodeBatch = new ArrayList<>(Math.max(1, batchCapacity));
        }

        public String getRepositoryId() {
            return repositoryId;
        }

        public String getGenerationId() {
            return generationId;
        }

        public boolean isCoherentSoFar() {
            return storeSession != null && incoherenceReason == null;
        }

        public boolean isPublished() {
            return published;
        }

        public String getIncoherenceReason() {
            return incoherenceReason;
        }

        public int getPersistedNodeCount() {
            return persistedNodeCount;
        }

        public int getPersistedEdgeCount() {
            return persistedEdgeCount;
        }

        public int getNodeFlushBatchCount() {
            return nodeFlushBatchCount;
        }

        public int getEdgeFlushBatchCount() {
            return edgeFlushBatchCount;
        }

        public int getStructuralCatalogSize() {
            return catalog.size();
        }
    }

    /**
     * Opens a streaming Stage 2 code-graph staging session bound to {@code sparseGenerationId}
     * without retaining full node objects in memory.
     */
    public Stage2GraphSession startStage2Session(String repositoryId,
                                                 String generationId,
                                                 String jobId,
                                                 String sparseGenerationId,
                                                 String revision) {
        String repo = requireRepo(repositoryId);
        String gen = (generationId != null && !generationId.isBlank()) ? generationId.trim() : UUID.randomUUID().toString();
        String job = (jobId != null && !jobId.isBlank()) ? jobId.trim() : "stage2-graph-" + gen;
        Stage2GraphSession session = new Stage2GraphSession(repo, gen, job, sparseGenerationId, revision, stage2BatchSize);
        try {
            session.storeSession = store.beginStaging(repo, gen, job, sparseGenerationId, revision);
            session.initialGenerationSeq = session.storeSession.getGenerationSeq();
        } catch (Exception | StackOverflowError | LinkageError e) {
            String reason = "Failed to initialize Stage 2 graph session '" + gen + "': " + e.getMessage();
            session.incoherenceReason = reason;
            log.warn("[STAGE2 CODE-GRAPH INIT INCOHERENT] {} (repo='{}')", reason, repo, e);
            cleanupStage2Resources(session);
        }
        return session;
    }

    /**
     * Hydrates and stages a single {@link ChunkMetadataView} into {@code code_graph_nodes} in bounded
     * batches without retaining heavy full {@link GraphNodeRecord}s or hitting the 100k abort ceiling.
     */
    public void ingestStage2ChunkView(Stage2GraphSession session, ChunkMetadataView view) {
        if (session == null || !session.isCoherentSoFar() || view == null) {
            return;
        }
        GraphNodeRecord node = extractor.toGraphNode(session.repositoryId, session.generationId, view);
        if (node != null) {
            ingestStage2NodeInternal(session, node);
        }
    }

    /**
     * Stages a batch of pre-built {@link GraphNodeRecord}s through the bounded Stage 2 node buffer.
     */
    public void ingestStage2NodesBatch(Stage2GraphSession session, Collection<GraphNodeRecord> nodes) {
        if (session == null || !session.isCoherentSoFar() || nodes == null || nodes.isEmpty()) {
            return;
        }
        for (GraphNodeRecord node : nodes) {
            if (!session.isCoherentSoFar()) {
                return;
            }
            if (node != null) {
                ingestStage2NodeInternal(session, node);
            }
        }
    }

    private void ingestStage2NodeInternal(Stage2GraphSession session, GraphNodeRecord node) {
        try {
            List<GraphNodeRecord> batchToFlush = null;
            synchronized (session) {
                if (!session.isCoherentSoFar()) {
                    return;
                }
                session.catalog.addNode(node);
                session.pendingNodeBatch.add(node);
                if (session.pendingNodeBatch.size() >= stage2BatchSize) {
                    batchToFlush = new ArrayList<>(session.pendingNodeBatch);
                    session.pendingNodeBatch.clear();
                }
            }
            if (batchToFlush != null) {
                store.upsertStagedNodes(session.storeSession, batchToFlush);
                synchronized (session) {
                    session.persistedNodeCount += batchToFlush.size();
                    session.nodeFlushBatchCount++;
                }
            }
        } catch (Exception | StackOverflowError | LinkageError e) {
            failStage2ToIncoherent(session,
                    "Failed to stage Stage 2 node batch for generation '" + session.generationId + "': " + e.getMessage(),
                    e);
        }
    }

    /**
     * Records pre-parsed per-file AST observations from Stage 2 single-parse workers into
     * interned hierarchy/modifier structures and a bounded/spillable invocation stream.
     */
    public void recordStage2FileObservations(Stage2GraphSession session, CodeGraphExtractor.FileObservations obs) {
        if (session == null || !session.isCoherentSoFar() || obs == null) {
            return;
        }
        try {
            synchronized (session) {
                if (!session.isCoherentSoFar()) {
                    return;
                }
                String obsPath = session.catalog.intern(DocumentIdGenerator.normalizeFilePath(obs.filePath()));
                for (CodeGraphExtractor.TypeHierarchyObservation th : obs.typeHierarchies()) {
                    CodeGraphExtractor.TypeHierarchyObservation directOnly = internHierarchy(session.catalog, th);
                    long entryBytes = estimateDirectHierarchyBytes(directOnly);
                    if (session.hierarchyRetainedBytes + entryBytes > stage2HierarchyMemoryBudgetBytes) {
                        failStage2ToIncoherent(session,
                                "Stage 2 hierarchy retention budget exceeded ("
                                        + (session.hierarchyRetainedBytes + entryBytes)
                                        + " > " + stage2HierarchyMemoryBudgetBytes + " bytes) for generation '"
                                        + session.generationId + "'",
                                null);
                        return;
                    }
                    session.hierarchyRetainedBytes += entryBytes;
                    session.hierarchies.add(directOnly);
                }
                for (CodeGraphExtractor.CallableModifiersObservation mod : obs.callableModifiers()) {
                    CodeGraphExtractor.recordCallableFlags(session.callableFlags, mod, obsPath);
                }
                for (CodeGraphExtractor.OverrideRelationObservation rel : obs.overrideRelations()) {
                    CodeGraphExtractor.OverrideRelationObservation scoped =
                            internOverrideRelation(session.catalog, rel, obsPath);
                    String ancKey = session.catalog.intern(scoped.ancOwnerFqn() + "::" + scoped.ancIdentityKey());
                    long overrideBytes = estimateOverrideRelationBytes(scoped, ancKey);
                    if (session.overrideRetainedBytes + overrideBytes > stage2OverrideMemoryBudgetBytes) {
                        failStage2ToIncoherent(session,
                                "Stage 2 override retention budget exceeded ("
                                        + (session.overrideRetainedBytes + overrideBytes)
                                        + " > " + stage2OverrideMemoryBudgetBytes + " bytes) for generation '"
                                        + session.generationId + "'",
                                null);
                        return;
                    }
                    session.overrideRetainedBytes += overrideBytes;
                    session.genericOverridesBySubLogicalId
                            .computeIfAbsent(scoped.subMethodLogicalId(), k -> new ArrayList<>(1))
                            .add(scoped);
                    session.genericOverridesByAncKey
                            .computeIfAbsent(ancKey, k -> new ArrayList<>(1))
                            .add(scoped);
                }
                appendStage2InvocationsLocked(session, obs.invocations());
            }
        } catch (Exception | LinkageError e) {
            failStage2ToIncoherent(session,
                    "Failed to record Stage 2 graph observations for generation '" + session.generationId + "': " + e.getMessage(),
                    e);
        }
    }

    /**
     * Flushes any pending node batch, streams all cross-file edges through bounded batch writes,
     * and releases all in-memory catalogs and temporary spill files.
     */
    public void flushAndStageStage2Edges(Stage2GraphSession session) {
        if (session == null || !session.isCoherentSoFar()) {
            return;
        }
        try {
            List<GraphNodeRecord> tailNodes = null;
            synchronized (session) {
                if (!session.pendingNodeBatch.isEmpty()) {
                    tailNodes = new ArrayList<>(session.pendingNodeBatch);
                    session.pendingNodeBatch.clear();
                }
                closeSpillWriterOrThrowLocked(session);
            }
            if (tailNodes != null) {
                store.upsertStagedNodes(session.storeSession, tailNodes);
                synchronized (session) {
                    session.persistedNodeCount += tailNodes.size();
                    session.nodeFlushBatchCount++;
                }
            }
            if (session.invocationSpillPath != null && !Files.exists(session.invocationSpillPath)) {
                throw new IllegalStateException(
                        "Stage 2 invocation spill file missing before edge resolution: " + session.invocationSpillPath);
            }

            int batchLimit = Math.max(1, stage2BatchSize);
            Map<String, GraphEdgeRecord> edgeBuffer = new LinkedHashMap<>(batchLimit);
            Consumer<GraphEdgeRecord> bufferedEdgeSink = edge -> {
                if (edge == null || edge.edgeId() == null || edge.edgeId().isBlank()) {
                    return;
                }
                edgeBuffer.putIfAbsent(edge.edgeId(), edge);
                if (edgeBuffer.size() >= batchLimit) {
                    store.upsertStagedEdges(session.storeSession, edgeBuffer.values());
                    session.edgeFlushBatchCount++;
                    edgeBuffer.clear();
                }
            };

            Consumer<Consumer<CodeGraphExtractor.InvocationObservation>> invocationStreamer = invConsumer -> {
                long decoded = 0L;
                for (CodeGraphExtractor.InvocationObservation inv : session.inMemoryInvocations) {
                    invConsumer.accept(inv);
                    decoded++;
                }
                if (session.invocationSpillPath != null) {
                    if (!Files.exists(session.invocationSpillPath)) {
                        throw new IllegalStateException(
                                "Stage 2 invocation spill file missing: " + session.invocationSpillPath);
                    }
                    decoded += readSpilledInvocations(session.invocationSpillPath, invConsumer);
                }
                if (decoded != session.invocationCount) {
                    throw new IllegalStateException(
                            "Stage 2 invocation spill truncated/corrupted for '" + session.repositoryId + "'@"
                                    + session.generationId + ": expected=" + session.invocationCount
                                    + ", decoded=" + decoded);
                }
            };

            extractor.resolveEdgesStreaming(
                    session.repositoryId,
                    session.generationId,
                    session.catalog,
                    session.hierarchies,
                    session.callableFlags,
                    session.genericOverridesBySubLogicalId,
                    session.genericOverridesByAncKey,
                    invocationStreamer,
                    bufferedEdgeSink);

            if (!edgeBuffer.isEmpty()) {
                store.upsertStagedEdges(session.storeSession, edgeBuffer.values());
                session.edgeFlushBatchCount++;
                edgeBuffer.clear();
            }
            boolean spilled = session.invocationSpillPath != null;
            session.persistedEdgeCount = store.countStagedEdges(session.storeSession);
            session.edgesStaged = true;
            log.info("[STAGE-2 CODE-GRAPH STAGE] repo='{}' generation='{}' nodes={} nodeBatches={} edges={} edgeBatches={} spilled={}",
                    session.repositoryId, session.generationId,
                    session.persistedNodeCount, session.nodeFlushBatchCount,
                    session.persistedEdgeCount, session.edgeFlushBatchCount, spilled);
        } catch (Exception | StackOverflowError | LinkageError e) {
            failStage2ToIncoherent(session,
                    "Failed to resolve/stage Stage 2 edges for generation '" + session.generationId + "': " + e.getMessage(),
                    e);
        } finally {
            cleanupStage2Resources(session);
        }
    }

    /**
     * Atomically publishes a coherent Stage 2 graph generation, or persists an incoherent marker
     * when staging failed or aborted mid-run.
     */
    public void completeStage2Publication(Stage2GraphSession session) {
        if (session == null) {
            return;
        }
        cleanupStage2Resources(session);
        if (session.isCoherentSoFar() && session.edgesStaged) {
            long publishStart = System.currentTimeMillis();
            try {
                store.publishGeneration(session.storeSession);
                session.published = true;
                long publishMs = System.currentTimeMillis() - publishStart;
                log.info("[STAGE-2 CODE-GRAPH PUBLISH] repo='{}' generation='{}' nodes={} edges={} publishMs={}",
                        session.repositoryId, session.generationId,
                        session.persistedNodeCount, session.persistedEdgeCount, publishMs);
                return;
            } catch (Exception e) {
                failStage2ToIncoherent(session,
                        "Stage 2 graph publication failed for generation '" + session.generationId + "': " + e.getMessage(),
                        e);
            }
        }
        String reason = session.incoherenceReason != null
                ? session.incoherenceReason
                : "Stage 2 graph generation '" + session.generationId + "' did not finish coherent edge staging";
        recordIncoherentBestEffort(
                session.repositoryId, session.generationId, session.jobId,
                session.sparseGenerationId, session.revision, reason, session.initialGenerationSeq);
    }

    /**
     * Discards an unpublished Stage 2 graph session and removes temporary node-spill files.
     */
    public void discardStage2Session(Stage2GraphSession session, String reason) {
        if (session == null) {
            return;
        }
        session.incoherenceReason = reason;
        cleanupStage2Resources(session);
        if (session.storeSession != null) {
            store.discardStagingGeneration(session.storeSession, reason);
            session.storeSession = null;
        }
    }

    private void failStage2ToIncoherent(Stage2GraphSession session, String reason, Throwable cause) {
        session.incoherenceReason = reason;
        log.warn("[STAGE2 CODE-GRAPH INCOHERENT] {} (repo='{}')", reason, session.repositoryId, cause);
        cleanupStage2Resources(session);
        if (session.storeSession != null) {
            store.discardStagingGeneration(session.storeSession, reason);
            session.storeSession = null;
        }
    }

    private void appendStage2InvocationsLocked(Stage2GraphSession session,
                                               List<CodeGraphExtractor.InvocationObservation> incoming) throws IOException {
        if (incoming == null || incoming.isEmpty()) {
            return;
        }
        int limit = stage2InMemoryInvocationLimit;
        if (session.invocationSpillOut == null && session.inMemoryInvocations.size() + incoming.size() <= limit) {
            session.inMemoryInvocations.addAll(incoming);
            session.invocationCount += incoming.size();
            return;
        }
        if (session.invocationSpillOut == null) {
            session.invocationSpillPath = Files.createTempFile("astra-stage2-inv-", ".bin");
            session.invocationSpillOut = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(session.invocationSpillPath), 65_536));
            for (CodeGraphExtractor.InvocationObservation existing : session.inMemoryInvocations) {
                writeInvocationRecord(session.invocationSpillOut, existing);
            }
            session.inMemoryInvocations.clear();
        }
        for (CodeGraphExtractor.InvocationObservation inv : incoming) {
            writeInvocationRecord(session.invocationSpillOut, inv);
            session.invocationCount++;
        }
    }

    private static CodeGraphExtractor.TypeHierarchyObservation internHierarchy(
            CodeGraphExtractor.SlimNodeCatalog catalog,
            CodeGraphExtractor.TypeHierarchyObservation th) {
        String internedTypeFqn = catalog.intern(th.typeFqn());
        String internedSuperFqn = catalog.intern(th.directSuperClassFqn());
        List<String> directIfaces = new ArrayList<>(th.directInterfaceFqns().size());
        for (String s : th.directInterfaceFqns()) {
            directIfaces.add(catalog.intern(s));
        }

        boolean catalogEmpty = catalog.typeNodesByFqn.isEmpty();
        boolean missingDirectSuper = internedSuperFqn != null
                && !internedSuperFqn.isBlank()
                && !catalog.typeNodesByFqn.containsKey(internedSuperFqn);
        boolean missingDirectIface = false;
        if (!missingDirectSuper) {
            for (String iface : directIfaces) {
                if (iface != null && !iface.isBlank() && !catalog.typeNodesByFqn.containsKey(iface)) {
                    missingDirectIface = true;
                    break;
                }
            }
        }

        List<String> bridgeAncestors = List.of();
        if ((catalogEmpty || missingDirectSuper || missingDirectIface)
                && th.allAncestorFqns() != null
                && !th.allAncestorFqns().isEmpty()) {
            List<String> retained = null;
            for (String anc : th.allAncestorFqns()) {
                if (anc == null || anc.isBlank()
                        || anc.equals(internedTypeFqn)
                        || anc.equals(internedSuperFqn)
                        || directIfaces.contains(anc)) {
                    continue;
                }
                if (catalogEmpty || catalog.typeNodesByFqn.containsKey(anc)) {
                    if (retained == null) {
                        retained = new ArrayList<>(2);
                    }
                    retained.add(catalog.intern(anc));
                }
            }
            if (retained != null) {
                bridgeAncestors = List.copyOf(retained);
            }
        }

        return new CodeGraphExtractor.TypeHierarchyObservation(
                internedTypeFqn,
                th.isInterface(),
                internedSuperFqn,
                directIfaces,
                bridgeAncestors,
                catalog.intern(th.filePath()),
                th.startLine());
    }

    private static CodeGraphExtractor.OverrideRelationObservation internOverrideRelation(
            CodeGraphExtractor.SlimNodeCatalog catalog,
            CodeGraphExtractor.OverrideRelationObservation rel,
            String obsPath) {
        CodeGraphExtractor.OverrideRelationObservation normalized =
                CodeGraphExtractor.normalizeOverrideRelation(rel, obsPath);
        return new CodeGraphExtractor.OverrideRelationObservation(
                catalog.intern(normalized.subMethodLogicalId()),
                catalog.intern(normalized.subTypeFqn()),
                catalog.intern(normalized.ancOwnerFqn()),
                catalog.intern(normalized.ancIdentityKey()),
                catalog.intern(normalized.filePath()));
    }

    private static long estimateOverrideRelationBytes(CodeGraphExtractor.OverrideRelationObservation rel,
                                                      String ancKey) {
        if (rel == null) {
            return 0L;
        }
        return 192L
                + estimateStringBytes(rel.subMethodLogicalId())
                + estimateStringBytes(rel.subTypeFqn())
                + estimateStringBytes(rel.ancOwnerFqn())
                + estimateStringBytes(rel.ancIdentityKey())
                + estimateStringBytes(rel.filePath())
                + estimateStringBytes(ancKey);
    }

    private static long estimateDirectHierarchyBytes(CodeGraphExtractor.TypeHierarchyObservation th) {
        if (th == null) {
            return 0L;
        }
        return 96L
                + estimateStringBytes(th.typeFqn())
                + estimateStringBytes(th.directSuperClassFqn())
                + estimateStringBytes(th.filePath())
                + estimateStringListBytes(th.directInterfaceFqns())
                + estimateStringListBytes(th.allAncestorFqns());
    }

    private static void cleanupStage2Resources(Stage2GraphSession session) {
        if (session == null) {
            return;
        }
        synchronized (session) {
            closeSpillWriterQuietlyLocked(session);
            if (session.invocationSpillPath != null) {
                try {
                    Files.deleteIfExists(session.invocationSpillPath);
                } catch (IOException ignored) {
                }
                session.invocationSpillPath = null;
            }
            session.pendingNodeBatch.clear();
            session.inMemoryInvocations.clear();
            session.hierarchies.clear();
            session.hierarchyRetainedBytes = 0L;
            session.overrideRetainedBytes = 0L;
            session.callableFlags.clear();
            session.genericOverridesBySubLogicalId.clear();
            session.genericOverridesByAncKey.clear();
            session.catalog.releaseMaps();
        }
    }

    private static void closeSpillWriterOrThrowLocked(Stage2GraphSession session) {
        if (session.invocationSpillOut != null) {
            try {
                session.invocationSpillOut.close();
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Failed to flush/close Stage 2 invocation spill file " + session.invocationSpillPath, e);
            } finally {
                session.invocationSpillOut = null;
            }
        }
    }

    private static void closeSpillWriterQuietlyLocked(Stage2GraphSession session) {
        if (session.invocationSpillOut != null) {
            try {
                session.invocationSpillOut.close();
            } catch (IOException ignored) {
            } finally {
                session.invocationSpillOut = null;
            }
        }
    }

    private static void writeInvocationRecord(DataOutputStream out,
                                              CodeGraphExtractor.InvocationObservation inv) throws IOException {
        writeNullableString(out, inv.sourceLogicalChunkId());
        writeNullableString(out, inv.sourceTypeFqn());
        writeNullableString(out, inv.filePath());
        out.writeInt(inv.callLine());
        out.writeInt(inv.callColumn());
        out.writeInt(inv.baseKind().ordinal());
        writeNullableString(out, inv.resolutionMode());
        writeNullableString(out, inv.calleeOwnerFqn());
        writeNullableString(out, inv.calleeIdentityKey());
        writeNullableString(out, inv.calleeMemberKind());
        writeNullableString(out, inv.receiverTypeFqn());
        out.writeBoolean(inv.staticCall());
        out.writeBoolean(inv.superCall());
        out.writeBoolean(inv.interfaceOwner());
        out.writeBoolean(inv.privateTarget());
        out.writeBoolean(inv.finalTarget());
        writeNullableString(out, inv.snippet());
    }

    private static long readSpilledInvocations(Path spillPath,
                                               Consumer<CodeGraphExtractor.InvocationObservation> consumer) {
        long count = 0L;
        GraphEdgeKind[] kinds = GraphEdgeKind.values();
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(spillPath), 65_536))) {
            while (true) {
                String sourceLogicalChunkId;
                try {
                    sourceLogicalChunkId = readNullableString(in);
                } catch (EOFException eof) {
                    break;
                }
                String sourceTypeFqn = readNullableString(in);
                String filePath = readNullableString(in);
                int callLine = in.readInt();
                int callColumn = in.readInt();
                GraphEdgeKind baseKind = kinds[in.readInt()];
                String resolutionMode = readNullableString(in);
                String calleeOwnerFqn = readNullableString(in);
                String calleeIdentityKey = readNullableString(in);
                String calleeMemberKind = readNullableString(in);
                String receiverTypeFqn = readNullableString(in);
                boolean staticCall = in.readBoolean();
                boolean superCall = in.readBoolean();
                boolean interfaceOwner = in.readBoolean();
                boolean privateTarget = in.readBoolean();
                boolean finalTarget = in.readBoolean();
                String snippet = readNullableString(in);

                consumer.accept(new CodeGraphExtractor.InvocationObservation(
                        sourceLogicalChunkId,
                        sourceTypeFqn,
                        filePath,
                        callLine,
                        callColumn,
                        baseKind,
                        resolutionMode,
                        calleeOwnerFqn,
                        calleeIdentityKey,
                        calleeMemberKind,
                        receiverTypeFqn,
                        staticCall,
                        superCall,
                        interfaceOwner,
                        privateTarget,
                        finalTarget,
                        snippet));
                count++;
            }
            return count;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read Stage 2 invocation spill file " + spillPath, e);
        }
    }

    private static void writeNullableString(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeInt(-1);
            return;
        }
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf8.length);
        if (utf8.length > 0) {
            out.write(utf8);
        }
    }

    private static String readNullableString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) {
            return null;
        }
        if (len == 0) {
            return "";
        }
        byte[] utf8 = in.readNBytes(len);
        if (utf8.length != len) {
            throw new EOFException("Unexpected EOF reading Stage 2 spill string");
        }
        return new String(utf8, StandardCharsets.UTF_8);
    }

    private static String requireRepo(String repositoryId) {
        return (repositoryId == null || repositoryId.isBlank()) ? "default" : repositoryId.trim();
    }
}
