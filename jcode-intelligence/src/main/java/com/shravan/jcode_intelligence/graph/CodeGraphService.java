package com.shravan.jcode_intelligence.graph;

import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates extraction, generation-isolated staging, atomic publication, coherence checking,
 * retrieval expansion, and cleanup of the PostgreSQL code graph across both whole-repository
 * ({@code IndexingServiceImpl}) and streaming ({@code StreamingIndexingService}) pipelines.
 */
@Service
public class CodeGraphService {

    private static final Logger log = LoggerFactory.getLogger(CodeGraphService.class);

    private final CodeGraphExtractor extractor;
    private final CodeGraphStore store;
    private final LuceneGenerationStore luceneGenerationStore;
    private final RetrievalConfig retrievalConfig;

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

            List<GraphNodeRecord> nodes = extractor.toGraphNodes(repo, gen, documents);
            store.upsertStagedNodes(session, nodes);

            if (sourceFiles != null && !sourceFiles.isEmpty()) {
                CodeGraphExtractor.ExtractionContext ctx =
                        extractor.createContext(projectRoot, sourceFiles, repo, gen);
                List<CodeGraphExtractor.FileObservations> observations = new ArrayList<>(sourceFiles.size());
                for (Path file : sourceFiles) {
                    observations.add(extractor.extractFromFile(ctx, file));
                }
                List<GraphEdgeRecord> edges = extractor.resolveEdges(repo, gen, nodes, observations);
                store.upsertStagedEdges(session, edges);
            }
            handle.edgesStaged = true;
            log.info("[CODE-GRAPH STAGING] Staged {} node(s) in generation '{}' for repository '{}'",
                    nodes.size(), gen, repo);
        } catch (Exception | StackOverflowError e) {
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
        store.recordIncoherentGeneration(
                handle.repositoryId, handle.generationId, handle.jobId,
                handle.sparseGenerationId, handle.revision, reason);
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
            session.extractionContext = extractor.createContext(projectRoot, eligibleFiles, repo, gen);
        } catch (Exception | StackOverflowError e) {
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
            session.observationsByPath.put(key, obs);
        } catch (Exception | StackOverflowError e) {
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
            for (GraphNodeRecord n : nodes) {
                session.nodesById.put(n.nodeId(), n);
            }
            store.upsertStagedNodes(session.storeSession, nodes);
        } catch (Exception | StackOverflowError e) {
            String reason = "Failed to stage graph node slice for generation '" + session.generationId + "': " + e.getMessage();
            failStreamingToIncoherent(session, reason, e);
        }
    }

    /**
     * Resolves and stages all cross-file edges before sparse/call-site publication.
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
        } catch (Exception | StackOverflowError e) {
            String reason = "Failed to resolve/stage graph edges before publication for generation '"
                    + session.generationId + "': " + e.getMessage();
            failStreamingToIncoherent(session, reason, e);
        }
    }

    /**
     * Publishes the staged streaming graph once dense persistence and sparse publication have succeeded,
     * or records why it cannot supply a coherent graph.
     */
    public void completeStreamingPublication(StreamingGraphSession session) {
        if (session == null) {
            return;
        }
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
        store.recordIncoherentGeneration(
                session.repositoryId, session.generationId, session.jobId,
                session.sparseGenerationId, session.revision, reason);
    }

    public void discardStreamingSession(StreamingGraphSession session, String reason) {
        if (session == null) {
            return;
        }
        session.incoherenceReason = reason;
        if (session.storeSession != null) {
            store.discardStagingGeneration(session.storeSession, reason);
            session.storeSession = null;
        }
    }

    private void failStreamingToIncoherent(StreamingGraphSession session, String reason, Throwable cause) {
        session.incoherenceReason = reason;
        log.warn("[STREAMING CODE-GRAPH INCOHERENT] {} (repo='{}')", reason, session.repositoryId, cause);
        if (session.storeSession != null) {
            store.discardStagingGeneration(session.storeSession, reason);
            session.storeSession = null;
        }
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
        if (retrievalConfig == null) {
            return GraphTraversalOptions.defaults();
        }
        return new GraphTraversalOptions(
                retrievalConfig.getGraphMaxHops(),
                retrievalConfig.getGraphHopDecay(),
                retrievalConfig.getGraphMinScoreThreshold(),
                retrievalConfig.getGraphMaxTier(),
                retrievalConfig.getGraphMaxFanoutPerNode(),
                retrievalConfig.getGraphMaxVisitedNodes(),
                retrievalConfig.getGraphMaxCandidates()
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
        GraphTraversalOptions base = defaultTraversalOptions();
        int maxCandidates = limit > 0 ? limit : base.maxCandidates();
        GraphTraversalOptions effective = new GraphTraversalOptions(
                base.maxHops(),
                base.hopDecay(),
                base.minScoreThreshold(),
                base.maxTier(),
                base.maxFanoutPerNode(),
                Math.max(base.maxVisitedNodes(), maxCandidates),
                maxCandidates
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
        String expectedSparseGen = null;
        if (luceneGenerationStore != null
                && repositoryId != null
                && LuceneGenerationStore.isValidRepositoryId(repositoryId.trim())) {
            try {
                if (luceneGenerationStore.isGenerationReady(repositoryId.trim())) {
                    expectedSparseGen = luceneGenerationStore.getCurrentGeneration(repositoryId.trim()).orElse(null);
                }
            } catch (Exception e) {
                log.debug("Could not inspect live sparse generation for '{}': {}", repositoryId, e.getMessage());
            }
        }

        GraphCoherenceResult coherence = store.assessCoherence(repositoryId, expectedSparseGen);
        if (!coherence.usable()) {
            return new GraphRetrievalOutcome(coherence, List.of(), List.of());
        }

        try {
            GraphTraversalOptions effective = options != null ? options : defaultTraversalOptions();
            List<GraphTraversalHit> hits = store.traverseGeneration(
                    repositoryId, coherence.activeGenerationId(), seedNodeIds, seedSymbols, effective, true);
            List<String> neighborIds = hits.stream().map(GraphTraversalHit::nodeId).toList();
            return new GraphRetrievalOutcome(coherence, neighborIds, hits);
        } catch (Exception e) {
            GraphCoherenceResult failed = GraphCoherenceResult.failed(
                    "Code graph neighbor query failed for '" + repositoryId + "': " + e.getMessage());
            log.warn("[CODE-GRAPH FALLBACK] {}; serving existing retrieval path", failed.reason());
            return new GraphRetrievalOutcome(failed, List.of(), List.of());
        }
    }

    public int deleteRepositoryGraph(String repositoryId) {
        return store.deleteRepositoryGraph(repositoryId);
    }

    private static String requireRepo(String repositoryId) {
        return (repositoryId == null || repositoryId.isBlank()) ? "default" : repositoryId.trim();
    }
}
