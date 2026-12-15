package com.shravan.jcode_intelligence.graph;

import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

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

    private final CodeGraphExtractor extractor;
    private final CodeGraphStore store;
    private final LuceneGenerationStore luceneGenerationStore;
    private final RetrievalConfig retrievalConfig;
    private volatile int maxStreamingNodes = DEFAULT_MAX_STREAMING_NODES;
    private volatile long streamingMemoryBudgetBytes = DEFAULT_STREAMING_MEMORY_BUDGET_BYTES;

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

    public GraphTraversalOptions defaultTraversalOptions() {
        return defaultTraversalOptions(EdgeTraversalProfile.BALANCED);
    }

    public GraphTraversalOptions defaultTraversalOptions(EdgeTraversalProfile profile) {
        EdgeTraversalProfile effectiveProfile = (profile != null) ? profile : EdgeTraversalProfile.BALANCED;
        if (retrievalConfig == null) {
            return GraphTraversalOptions.defaults().withProfile(effectiveProfile);
        }
        return new GraphTraversalOptions(
                retrievalConfig.getGraphMaxHops(),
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
                base.maxHops(),
                base.hopDecay(),
                base.minScoreThreshold(),
                base.maxTier(),
                base.maxFanoutPerNode(),
                Math.max(base.maxVisitedNodes(), maxCandidates),
                maxCandidates,
                base.profile()
        );
        return expandConnectedNodes(repositoryId, seedNodeIds, seedSymbols, effective);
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
            GraphTraversalOptions effective = options != null ? options : defaultTraversalOptions();
            List<GraphTraversalHit> hits = store.traverseGeneration(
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

    private static String requireRepo(String repositoryId) {
        return (repositoryId == null || repositoryId.isBlank()) ? "default" : repositoryId.trim();
    }
}
