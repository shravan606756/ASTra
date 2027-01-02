package com.shravan.astra.service.retrieval;

import com.shravan.astra.service.architecture.ArchitectureContextBuilder;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.shravan.astra.config.EmbeddingQueueConfig;
import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.config.VectorStoreConfig;
import com.shravan.astra.graph.CodeGraphService;
import com.shravan.astra.model.retrieval.QualifiedTarget;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.model.calls.CallSiteRecord;
import com.shravan.astra.model.calls.CallTarget;
import com.shravan.astra.model.enrichment.EnrichmentStatus;
import com.shravan.astra.model.enrichment.RepositoryEnrichmentState;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphCoherenceResult;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.model.graph.WeightedGraphSeed;
import com.shravan.astra.repository.RepositoryEnrichmentStateStore;
import com.shravan.astra.service.calls.CallTargetParser;
import com.shravan.astra.sparse.fusion.ReciprocalRankFusion;
import com.shravan.astra.sparse.store.CallSiteIndexStore;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Selects and executes the retrieval strategy for a given {@link QueryIntent}.
 *
 * <p>Each intent maps to a dedicated retrieval method that orchestrates:
 * <ul>
 *   <li>Metadata SQL lookups (exact symbol, type, package)</li>
 *   <li>Vector similarity search (cosine distance via PgVector)</li>
 *   <li>Context enrichment (parent class summaries)</li>
 * </ul>
 *
 * <p>This component is the second stage of the retrieval pipeline:
 * <pre>
 *   QueryIntentClassifier  →  <b>RetrievalStrategySelector</b>  →  RetrievalReranker  →  PromptBuilder
 * </pre>
 */
@Component
public class RetrievalStrategySelector {

    private static final Logger log = LoggerFactory.getLogger(RetrievalStrategySelector.class);

    private static final List<String> ARCHITECTURE_CORE_CLASSES = List.of(
            "IndexingServiceImpl", "RetrievalServiceImpl", "JavaProjectParser",
            "AstVisitor", "ChunkGenerator", "ClassSummaryBuilder",
            "MethodFragmenter", "PackageSummaryGenerator", "DocumentConverter",
            "PromptBuilder", "LLMClient", "ChatServiceImpl", "VectorStore",
            "SymbolExtractor"
    );

    private final VectorStore vectorStore;
    private final JdbcTemplate jdbcTemplate;
    private final SymbolExtractor symbolExtractor;
    private final IntentRetrievalConfig config;
    private final ArchitectureContextBuilder architectureContextBuilder;
    private final ObjectReader metadataReader;
    private final Executor retrievalExecutor;
    private final LuceneGenerationStore luceneStore;
    private final ReciprocalRankFusion rrf;
    private final RetrievalConfig retrievalConfig;
    private final VectorStoreConfig vectorStoreConfig;
    private final EmbeddingQueueConfig embeddingQueueConfig;
    private final CallSiteIndexStore callSiteIndexStore;
    private final CodeGraphService codeGraphService;
    private final RepositoryEnrichmentStateStore repositoryEnrichmentStateStore;
    private final String targetTableName;
    private final ThreadLocal<CodeGraphService.GraphRetrievalOutcome> lastGraphOutcome = new ThreadLocal<>();
    private final ThreadLocal<Integer> requestedTopKOverride = new ThreadLocal<>();
    private final Set<String> earlyWarmRequestedRepos = ConcurrentHashMap.newKeySet();

    @Autowired
    public RetrievalStrategySelector(VectorStore vectorStore,
                                      JdbcTemplate jdbcTemplate,
                                      SymbolExtractor symbolExtractor,
                                      IntentRetrievalConfig config,
                                      ArchitectureContextBuilder architectureContextBuilder,
                                      @Autowired(required = false) ObjectMapper objectMapper,
                                      @Autowired(required = false) @Qualifier("retrievalExecutor") Executor retrievalExecutor,
                                      @Autowired(required = false) LuceneGenerationStore luceneStore,
                                      @Autowired(required = false) ReciprocalRankFusion rrf,
                                      @Autowired(required = false) RetrievalConfig retrievalConfig,
                                      @Autowired(required = false) VectorStoreConfig vectorStoreConfig,
                                      @Autowired(required = false) EmbeddingQueueConfig embeddingQueueConfig,
                                      @Autowired(required = false) CallSiteIndexStore callSiteIndexStore,
                                      @Autowired(required = false) CodeGraphService codeGraphService,
                                      @Autowired(required = false) RepositoryEnrichmentStateStore repositoryEnrichmentStateStore) {
        this.vectorStore = vectorStore;
        this.jdbcTemplate = jdbcTemplate;
        this.symbolExtractor = symbolExtractor;
        this.config = config;
        this.architectureContextBuilder = architectureContextBuilder;
        ObjectMapper mapper = (objectMapper != null) ? objectMapper : new ObjectMapper();
        this.metadataReader = mapper.readerFor(Map.class);
        this.retrievalConfig = (retrievalConfig != null) ? retrievalConfig : new RetrievalConfig();
        int corePoolSize = this.retrievalConfig.getExecutorCorePoolSize();
        this.retrievalExecutor = (retrievalExecutor != null) ? retrievalExecutor : createDefaultExecutor(corePoolSize);
        this.luceneStore = luceneStore;
        this.rrf = (rrf != null) ? rrf : new ReciprocalRankFusion(this.retrievalConfig);
        this.vectorStoreConfig = vectorStoreConfig;
        this.embeddingQueueConfig = embeddingQueueConfig;
        this.callSiteIndexStore = callSiteIndexStore;
        this.codeGraphService = codeGraphService;
        this.repositoryEnrichmentStateStore = repositoryEnrichmentStateStore;

        if (vectorStoreConfig != null) {
            this.targetTableName = vectorStoreConfig.getQualifiedTableName();
        } else if (embeddingQueueConfig != null) {
            this.targetTableName = embeddingQueueConfig.getQualifiedTableName();
        } else {
            this.targetTableName = "public.vector_store";
        }
    }

    public RetrievalStrategySelector(VectorStore vectorStore,
                                      JdbcTemplate jdbcTemplate,
                                      SymbolExtractor symbolExtractor,
                                      IntentRetrievalConfig config,
                                      ArchitectureContextBuilder architectureContextBuilder,
                                      ObjectMapper objectMapper,
                                      Executor retrievalExecutor,
                                      LuceneGenerationStore luceneStore,
                                      ReciprocalRankFusion rrf,
                                      RetrievalConfig retrievalConfig,
                                      VectorStoreConfig vectorStoreConfig,
                                      EmbeddingQueueConfig embeddingQueueConfig,
                                      CallSiteIndexStore callSiteIndexStore,
                                      CodeGraphService codeGraphService) {
        this(vectorStore, jdbcTemplate, symbolExtractor, config, architectureContextBuilder,
                objectMapper, retrievalExecutor, luceneStore, rrf, retrievalConfig,
                vectorStoreConfig, embeddingQueueConfig, callSiteIndexStore, codeGraphService, null);
    }

    public RetrievalStrategySelector(VectorStore vectorStore,
                                      JdbcTemplate jdbcTemplate,
                                      SymbolExtractor symbolExtractor,
                                      IntentRetrievalConfig config,
                                      ArchitectureContextBuilder architectureContextBuilder,
                                      ObjectMapper objectMapper,
                                      Executor retrievalExecutor,
                                      LuceneGenerationStore luceneStore,
                                      ReciprocalRankFusion rrf,
                                      RetrievalConfig retrievalConfig,
                                      VectorStoreConfig vectorStoreConfig,
                                      EmbeddingQueueConfig embeddingQueueConfig,
                                      CallSiteIndexStore callSiteIndexStore) {
        this(vectorStore, jdbcTemplate, symbolExtractor, config, architectureContextBuilder,
                objectMapper, retrievalExecutor, luceneStore, rrf, retrievalConfig,
                vectorStoreConfig, embeddingQueueConfig, callSiteIndexStore, null);
    }

    public RetrievalStrategySelector(VectorStore vectorStore,
                                      JdbcTemplate jdbcTemplate,
                                      SymbolExtractor symbolExtractor,
                                      IntentRetrievalConfig config,
                                      ArchitectureContextBuilder architectureContextBuilder,
                                      ObjectMapper objectMapper,
                                      Executor retrievalExecutor,
                                      LuceneGenerationStore luceneStore,
                                      ReciprocalRankFusion rrf,
                                      RetrievalConfig retrievalConfig,
                                      VectorStoreConfig vectorStoreConfig,
                                      EmbeddingQueueConfig embeddingQueueConfig) {
        this(vectorStore, jdbcTemplate, symbolExtractor, config, architectureContextBuilder,
                objectMapper, retrievalExecutor, luceneStore, rrf, retrievalConfig,
                vectorStoreConfig, embeddingQueueConfig, null);
    }

    /**
     * Overload accepting sparse and retrieval configuration without custom schema configurations.
     */
    public RetrievalStrategySelector(VectorStore vectorStore,
                                      JdbcTemplate jdbcTemplate,
                                      SymbolExtractor symbolExtractor,
                                      IntentRetrievalConfig config,
                                      ArchitectureContextBuilder architectureContextBuilder,
                                      ObjectMapper objectMapper,
                                      Executor retrievalExecutor,
                                      LuceneGenerationStore luceneStore,
                                      ReciprocalRankFusion rrf,
                                      RetrievalConfig retrievalConfig) {
        this(vectorStore, jdbcTemplate, symbolExtractor, config, architectureContextBuilder,
                objectMapper, retrievalExecutor, luceneStore, rrf, retrievalConfig, null, null);
    }

    /**
     * Overload accepting custom executor and mapper without sparse components.
     */
    public RetrievalStrategySelector(VectorStore vectorStore,
                                      JdbcTemplate jdbcTemplate,
                                      SymbolExtractor symbolExtractor,
                                      IntentRetrievalConfig config,
                                      ArchitectureContextBuilder architectureContextBuilder,
                                      ObjectMapper objectMapper,
                                      Executor retrievalExecutor) {
        this(vectorStore, jdbcTemplate, symbolExtractor, config, architectureContextBuilder, objectMapper, retrievalExecutor, null, null, null, null, null);
    }

    /**
     * Overload accepting an optional {@link ObjectMapper} without a custom executor.
     */
    public RetrievalStrategySelector(VectorStore vectorStore,
                                      JdbcTemplate jdbcTemplate,
                                      SymbolExtractor symbolExtractor,
                                      IntentRetrievalConfig config,
                                      ArchitectureContextBuilder architectureContextBuilder,
                                      ObjectMapper objectMapper) {
        this(vectorStore, jdbcTemplate, symbolExtractor, config, architectureContextBuilder, objectMapper, null, null, null, null, null, null);
    }

    /**
     * Backward-compatible constructor for testing and callers without an injected {@link ObjectMapper}.
     */
    public RetrievalStrategySelector(VectorStore vectorStore,
                                      JdbcTemplate jdbcTemplate,
                                      SymbolExtractor symbolExtractor,
                                      IntentRetrievalConfig config,
                                      ArchitectureContextBuilder architectureContextBuilder) {
        this(vectorStore, jdbcTemplate, symbolExtractor, config, architectureContextBuilder, null, null, null, null, null, null, null);
    }

    /**
     * Returns the target schema-qualified table name queried by metadata lookups.
     *
     * @return fully qualified table name
     */
    public String getTargetTableName() {
        return targetTableName;
    }

    private static Executor createDefaultExecutor(int corePoolSize) {
        int core = (corePoolSize > 0) ? corePoolSize : 4;
        return new ThreadPoolExecutor(
                core, Math.max(core * 2, 8), 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(100),
                r -> {
                    Thread t = new Thread(r, "retrieval-worker");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
    }

    private static Executor createDefaultExecutor() {
        return createDefaultExecutor(4);
    }

    /**
     * Executes the retrieval strategy for the given intent using the default configured strategy.
     *
     * @param query        the user query
     * @param intent       the classified query intent
     * @param repositoryId the target repository (nullable)
     * @return raw retrieved documents (not yet reranked)
     */
    public List<Document> retrieve(String query, QueryIntent intent, String repositoryId) {
        return retrieve(query, intent, repositoryId, null);
    }

    /**
     * Executes the retrieval strategy for the given intent and explicit strategy.
     *
     * @param query        the user query
     * @param intent       the classified query intent
     * @param repositoryId the target repository (nullable)
     * @param strategy     retrieval strategy (DENSE, SPARSE, HYBRID; nullable to use default)
     * @return raw retrieved documents (not yet reranked)
     */
    public record RetrievalOutcome(
            List<Document> documents,
            CodeGraphService.GraphRetrievalOutcome graphOutcome
    ) {}

    public void setRequestedTopKOverride(int topK) {
        if (topK > 0) {
            requestedTopKOverride.set(topK);
        } else {
            requestedTopKOverride.remove();
        }
    }

    public void clearRequestedTopKOverride() {
        requestedTopKOverride.remove();
    }

    public List<Document> retrieve(String query, QueryIntent intent, String repositoryId, RetrievalStrategy strategy) {
        Integer override = requestedTopKOverride.get();
        if (override != null) {
            requestedTopKOverride.remove();
        }
        int requestedTopK = (override != null) ? override : 0;
        RetrievalOutcome outcome = retrieveWithOutcome(query, intent, repositoryId, strategy, requestedTopK);
        if (outcome.graphOutcome() != null) {
            lastGraphOutcome.set(outcome.graphOutcome());
        } else {
            lastGraphOutcome.remove();
        }
        return outcome.documents();
    }

    public List<Document> retrieve(String query, QueryIntent intent, String repositoryId, RetrievalStrategy strategy, int topK) {
        RetrievalOutcome outcome = retrieveWithOutcome(query, intent, repositoryId, strategy, topK);
        if (outcome.graphOutcome() != null) {
            lastGraphOutcome.set(outcome.graphOutcome());
        } else {
            lastGraphOutcome.remove();
        }
        return outcome.documents();
    }

    /**
     * Executes retrieval for a single query and returns both retrieved documents and that query's
     * isolated {@link CodeGraphService.GraphRetrievalOutcome} without sharing state across concurrent queries.
     */
    public RetrievalOutcome retrieveWithOutcome(
            String query, QueryIntent intent, String repositoryId, RetrievalStrategy strategy) {
        return retrieveWithOutcome(query, intent, repositoryId, strategy, 0);
    }

    /**
     * Executes retrieval for a single query honoring a caller-specified {@code requestedTopK} when positive
     * (without shrinking below the intent's configured {@code rawTopK}, bounded by {@code maxCandidateDepth}).
     */
    public RetrievalOutcome retrieveWithOutcome(
            String query, QueryIntent intent, String repositoryId, RetrievalStrategy strategy, int requestedTopK) {
        return retrieveWithOutcome(preparePlan(query, intent, repositoryId), repositoryId, strategy, requestedTopK);
    }

    public RetrievalOutcome retrieveWithOutcome(StructuralQueryPlan plan, String repositoryId,
                                                RetrievalStrategy strategy, int requestedTopK) {
        String query = plan.query();
        QueryIntent intent = plan.intent();
        int rawTopK = resolveEffectiveRawTopK(intent, requestedTopK);
        RetrievalStrategy effectiveStrategy = resolveStrategy(strategy);
        GraphRequest graphRequest = graphRequest(plan, effectiveStrategy, rawTopK, requestedTopK);
        if (retrievalConfig != null && retrievalConfig.isGraphEnabled()) {
            triggerBestEffortGraphWarm(repositoryId);
        }
        AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome = new AtomicReference<>();

        // CLASS/METHOD caller questions keep their ordinary intent-specific retrieval,
        // while using the same caller source and bounded seed path as RELATIONSHIP.
        if (intent != QueryIntent.RELATIONSHIP && plan.clauses().stream()
                .anyMatch(c -> c.relation() == StructuralQueryPlan.Relation.CALLERS)
                && shouldLookupCallSitesForPlan(plan, graphRequest.policy())) {
            graphRequest.callSiteDocsCarrier().set(lookupCallSiteCallerChunks(
                    plan, List.of(), rawTopK, repositoryId, graphRequest.policy()));
        }

        List<Document> docs = switch (intent) {
            case METHOD -> retrieveForMethod(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
            case CLASS -> retrieveForClass(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
            case PACKAGE -> retrieveForPackage(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
            case ARCHITECTURE -> retrieveForArchitecture(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
            case WORKFLOW -> retrieveForWorkflow(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
            case RELATIONSHIP -> retrieveForRelationship(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
            case SEARCH -> retrieveForSearch(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
            case DESIGN -> retrieveForDesign(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
            case UNKNOWN -> retrieveForUnknown(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome, graphRequest);
        };
        if (effectiveStrategy == RetrievalStrategy.HYBRID
                && retrievalConfig != null
                && retrievalConfig.isGraphEnabled()
                && queryGraphOutcome.get() == null) {
            if (graphRequest.activation().activation() == RetrievalConfig.GraphActivation.OFF) {
                queryGraphOutcome.set(new CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.skippedByIntent(
                                "Graph expansion skipped for intent " + intent.name()
                                        + " (graphWeight=" + retrievalConfig.getGraphWeight(intent) + ")"),
                        List.of(),
                        List.of()));
            } else if (isUnenrichedForActiveSparseGeneration(repositoryId)) {
                queryGraphOutcome.set(new CodeGraphService.GraphRetrievalOutcome(
                        GraphCoherenceResult.skippedUnenriched(
                                "Structural enrichment has not been built for repository '" + repositoryId + "'"),
                        List.of(),
                        List.of()));
            }
        }
        if (intent != QueryIntent.RELATIONSHIP && !graphRequest.policy().usesStructuredCandidatePool()
                && !graphRequest.callSiteDocsCarrier().get().isEmpty()) {
            docs = deduplicate(combineSeedDocs(graphRequest.callSiteDocsCarrier().get(), docs));
        }
        List<Document> qualified = lookupQualifiedTargetsCached(graphRequest, repositoryId);
        if (!qualified.isEmpty()) {
            docs = deduplicate(combineSeedDocs(qualified, docs));
        }
        CodeGraphService.GraphRetrievalOutcome finalOutcome = queryGraphOutcome.get();
        boolean graphUsable = finalOutcome == null || finalOutcome.isUsable();
        if (!graphUsable) {
            List<Document> sanitized = new ArrayList<>(docs.size());
            for (Document doc : docs) {
                sanitized.add(GraphEvidenceMerger.stripGraphEvidence(doc));
            }
            docs = sanitized;
        }
        if (graphRequest.policy().usesStructuredCandidatePool()) {
            List<Document> graphDocs = graphUsable ? graphRequest.graphDocsCarrier().get() : List.of();
            List<Document> callSiteDocs = graphRequest.policy().callSitesPermitted()
                    ? graphRequest.callSiteDocsCarrier().get()
                    : List.of();
            if ((graphDocs != null && !graphDocs.isEmpty()) || (callSiteDocs != null && !callSiteDocs.isEmpty())) {
                docs = admitStructuredEvidenceOnce(
                        docs, graphDocs, callSiteDocs, qualified, plan, graphRequest.policy(), repositoryId);
            }
        }
        return new RetrievalOutcome(docs, finalOutcome);
    }

    /**
     * Diagnostic record capturing isolated branch candidate metrics (dense, sparse, RRF,
     * SQL metadata lookups, and parent context enrichment) to allow fine-grained observation
     * of retrieval quality, lost dense votes, overlap, and score distributions.
     */
    public record BranchCandidateMetrics(
            QueryIntent intent,
            RetrievalStrategy strategy,
            String query,
            String repositoryId,
            double similarityThreshold,
            int requestedRawTopK,
            int effectiveCandidateDepth,
            int denseCandidateCount,
            int sparseCandidateCount,
            int rrfFusedCount,
            int intersectionCount,
            int denseOnlyCount,
            int sparseOnlyCount,
            int sqlCandidateCount,
            int parentEnrichmentCount,
            int deduplicatedFinalCount,
            List<Document> denseCandidates,
            List<Document> sparseCandidates,
            List<Document> rrfCandidates,
            List<Document> sqlCandidates,
            List<Document> parentDocuments,
            List<Document> finalDocuments,
            long denseLatencyMs,
            long sparseLatencyMs,
            long rrfLatencyMs,
            long totalLatencyMs
    ) {}

    /**
     * Returns the full effective retrieval and fusion profile for the given intent.
     */
    public IntentRetrievalConfig.IntentRetrievalProfile getIntentProfile(QueryIntent intent) {
        return (config != null)
                ? config.getProfile(intent)
                : new IntentRetrievalConfig().getProfile(intent);
    }

    /**
     * Returns the effective upstream candidate search depth for this intent.
     */
    public int getEffectiveCandidateDepth(QueryIntent intent) {
        return (config != null) ? config.getEffectiveCandidateDepth(intent) : 10;
    }

    /**
     * Returns the effective candidate depth given a requested raw top-K.
     */
    public int getEffectiveCandidateDepth(QueryIntent intent, int requestedTopK) {
        return (config != null) ? config.getEffectiveCandidateDepth(intent, requestedTopK) : requestedTopK;
    }

    /**
     * Returns the effective similarity threshold configured for dense vector lookups.
     */
    public double getEffectiveSimilarityThreshold() {
        return (config != null) ? config.getSimilarityThreshold() : IntentRetrievalConfig.BASELINE_SIMILARITY_THRESHOLD;
    }

    /**
     * Executes retrieval while capturing isolated metrics for each pipeline branch
     * (dense, sparse, RRF fusion, SQL metadata lookups, and parent enrichment).
     */
    public BranchCandidateMetrics retrieveWithBranchMetrics(String query, QueryIntent intent, String repositoryId,
                                                             RetrievalStrategy strategy) {
        return retrieveWithBranchMetrics(query, intent, repositoryId, strategy, -1.0, -1);
    }

    /**
     * Executes retrieval with explicit threshold and candidate depth overrides to support
     * controlled sweep experiments and ablation studies.
     */
    public BranchCandidateMetrics retrieveWithBranchMetrics(String query, QueryIntent intent, String repositoryId,
                                                             RetrievalStrategy strategy, double overrideThreshold,
                                                             int overrideRawTopK) {
        return retrieveWithBranchMetrics(
                preparePlan(query, intent, repositoryId), repositoryId, strategy, overrideThreshold, overrideRawTopK);
    }

    public BranchCandidateMetrics retrieveWithBranchMetrics(StructuralQueryPlan plan, String repositoryId,
                                                             RetrievalStrategy strategy, double overrideThreshold,
                                                             int overrideRawTopK) {
        String query = plan.query();
        QueryIntent intent = plan.intent();
        long totalStart = System.currentTimeMillis();
        RetrievalStrategy effectiveStrategy = resolveStrategy(strategy);
        int rawTopK = (overrideRawTopK > 0)
                ? overrideRawTopK
                : (config != null ? config.getRawTopK(intent) : 10);
        int candidateDepth = (config != null)
                ? config.getEffectiveCandidateDepth(intent, rawTopK)
                : rawTopK;
        double threshold = (overrideThreshold >= 0.0)
                ? overrideThreshold
                : (config != null ? config.getSimilarityThreshold() : IntentRetrievalConfig.BASELINE_SIMILARITY_THRESHOLD);

        // 1. Dense branch
        long denseStart = System.currentTimeMillis();
        List<Document> denseCandidates = (effectiveStrategy != RetrievalStrategy.SPARSE)
                ? filterStaleRevisions(performVectorSearch(query, candidateDepth, repositoryId, threshold), repositoryId)
                : List.of();
        long denseLatency = System.currentTimeMillis() - denseStart;

        // 2. Sparse branch
        long sparseStart = System.currentTimeMillis();
        boolean sparseReady = isSparseGenerationReady(repositoryId);
        List<Document> sparseCandidates = (effectiveStrategy != RetrievalStrategy.DENSE && sparseReady)
                ? filterStaleRevisions(performSparseSearch(query, candidateDepth, repositoryId), repositoryId)
                : List.of();
        long sparseLatency = System.currentTimeMillis() - sparseStart;

        // 3. Fusion branch
        long rrfStart = System.currentTimeMillis();
        GraphRequest graphRequest = graphRequest(plan, effectiveStrategy, candidateDepth, rawTopK);
        RetrievalConfig.EffectiveRetrievalPolicy policy = graphRequest.policy();
        GraphDispatchPolicy graphPolicy = resolveGraphDispatchPolicy(graphRequest, intent, candidateDepth);
        List<Document> qualifiedSeedDocs = lookupQualifiedTargets(plan, repositoryId);
        List<Document> callSiteDocs = ((intent == QueryIntent.RELATIONSHIP || plan.clauses().stream()
                .anyMatch(c -> c.relation() == StructuralQueryPlan.Relation.CALLERS))
                && shouldLookupCallSitesForPlan(plan, policy))
                ? lookupCallSiteCallerChunks(plan, symbolExtractor != null ? symbolExtractor.extractAll(query) : List.of(), candidateDepth, repositoryId, policy)
                : List.of();
        List<Document> graphSeedDocs = combineSeedDocs(callSiteDocs, qualifiedSeedDocs);
        WeightedSeedFrontier frontier = graphPolicy.allowGraph()
                ? buildWeightedSeedFrontier(plan, graphSeedDocs, denseCandidates, sparseCandidates,
                        graphPolicy.selectiveClassOrMethod())
                : WeightedSeedFrontier.empty();
        AtomicReference<CodeGraphService.GraphRetrievalOutcome> branchGraphOutcome = new AtomicReference<>();
        List<Document> graphCandidates = graphPolicy.allowGraph()
                ? fetchGraphCandidates(plan, intent, frontier, repositoryId, graphPolicy.graphBudget(),
                        graphPolicy.selectiveClassOrMethod(), branchGraphOutcome)
                : List.of();
        boolean graphUsable = branchGraphOutcome.get() == null || branchGraphOutcome.get().isUsable();
        boolean graphContributes = graphPolicy.allowGraph() && graphUsable && !graphCandidates.isEmpty();
        double denseWeight = retrievalConfig.getDenseWeight(intent);
        double sparseWeight = retrievalConfig.getSparseWeight(intent);
        List<Document> rrfCandidates;
        if (effectiveStrategy == RetrievalStrategy.DENSE) {
            rrfCandidates = denseCandidates;
        } else if (effectiveStrategy == RetrievalStrategy.SPARSE) {
            rrfCandidates = sparseCandidates;
        } else if (policy.usesStructuredCandidatePool()) {
            boolean denseBranchFailed = denseCandidates.isEmpty();
            boolean sparseBranchFailed = !sparseReady || sparseCandidates.isEmpty();
            rrfCandidates = computeTextReferenceList(
                    denseCandidates, sparseCandidates, intent, candidateDepth, denseBranchFailed, sparseBranchFailed);
        } else {
            if ((!sparseReady || sparseCandidates.isEmpty()) && !graphContributes) {
                rrfCandidates = denseCandidates;
            } else if (denseCandidates.isEmpty() && !graphContributes) {
                rrfCandidates = sparseCandidates;
            } else if (!sparseReady || sparseCandidates.isEmpty()) {
                rrfCandidates = rrf.fuse(denseCandidates, List.of(), graphCandidates,
                        denseWeight, sparseWeight, graphPolicy.effectiveGraphWeight(), candidateDepth);
            } else if (denseCandidates.isEmpty()) {
                rrfCandidates = rrf.fuse(List.of(), sparseCandidates, graphCandidates,
                        denseWeight, sparseWeight, graphPolicy.effectiveGraphWeight(), candidateDepth);
            } else if (graphContributes) {
                rrfCandidates = rrf.fuse(denseCandidates, sparseCandidates, graphCandidates,
                        denseWeight, sparseWeight, graphPolicy.effectiveGraphWeight(), candidateDepth);
            } else {
                rrfCandidates = rrf.fuse(denseCandidates, sparseCandidates, intent, candidateDepth);
            }
        }
        long rrfLatency = System.currentTimeMillis() - rrfStart;

        Set<String> denseIds = new HashSet<>();
        for (Document d : denseCandidates) {
            denseIds.add(getDeduplicationKey(d));
        }

        Set<String> sparseIds = new HashSet<>();
        for (Document d : sparseCandidates) {
            sparseIds.add(getDeduplicationKey(d));
        }

        int intersectionCount = 0;
        int denseOnlyCount = 0;
        int sparseOnlyCount = 0;

        for (String id : denseIds) {
            if (sparseIds.contains(id)) {
                intersectionCount++;
            } else {
                denseOnlyCount++;
            }
        }
        for (String id : sparseIds) {
            if (!denseIds.contains(id)) {
                sparseOnlyCount++;
            }
        }

        // 4. Intent-specific SQL lookups
        List<Document> intentSqlDocs = extractIntentSqlDocs(query, intent, repositoryId);
        List<Document> sqlCandidates = combineSeedDocs(qualifiedSeedDocs, intentSqlDocs);

        // 5. Combine, Deduplicate, and Enrich using unified baseline + single structured admission
        List<Document> finalWithParents;
        if (policy.usesStructuredCandidatePool()) {
            List<Document> baseRaw = new ArrayList<>(sqlCandidates.size() + callSiteDocs.size() + rrfCandidates.size());
            baseRaw.addAll(intentSqlDocs);
            baseRaw.addAll(rrfCandidates);
            List<Document> baseDedup = deduplicate(baseRaw);
            List<Document> baseWithParents = enrichWithParentContext(baseDedup, repositoryId);
            List<Document> referenceDocs = !qualifiedSeedDocs.isEmpty()
                    ? deduplicate(combineSeedDocs(qualifiedSeedDocs, baseWithParents))
                    : baseWithParents;
            List<Document> usableGraphDocs = graphContributes ? graphCandidates : List.of();
            if (!usableGraphDocs.isEmpty() || !callSiteDocs.isEmpty()) {
                finalWithParents = admitStructuredEvidenceOnce(
                        referenceDocs, usableGraphDocs, callSiteDocs, qualifiedSeedDocs, plan, policy, repositoryId);
            } else {
                finalWithParents = referenceDocs;
            }
        } else {
            List<Document> rawPool = new ArrayList<>(callSiteDocs.size() + sqlCandidates.size() + rrfCandidates.size());
            if (!callSiteDocs.isEmpty()) {
                rawPool.addAll(callSiteDocs);
            }
            rawPool.addAll(sqlCandidates);
            rawPool.addAll(rrfCandidates);
            List<Document> deduplicated = deduplicate(rawPool);
            if (!graphUsable) {
                List<Document> sanitized = new ArrayList<>(deduplicated.size());
                for (Document d : deduplicated) {
                    sanitized.add(GraphEvidenceMerger.stripGraphEvidence(d));
                }
                deduplicated = sanitized;
            }
            finalWithParents = enrichWithParentContext(deduplicated, repositoryId);
        }

        List<Document> parentDocs = finalWithParents.stream()
                .filter(RetrievalStrategySelector::isParentContextDocument)
                .toList();
        int parentCount = parentDocs.size();

        long totalLatency = System.currentTimeMillis() - totalStart;

        return new BranchCandidateMetrics(
                intent,
                effectiveStrategy,
                query,
                repositoryId,
                threshold,
                rawTopK,
                candidateDepth,
                denseCandidates.size(),
                sparseCandidates.size(),
                rrfCandidates.size(),
                intersectionCount,
                denseOnlyCount,
                sparseOnlyCount,
                sqlCandidates.size(),
                parentCount,
                finalWithParents.size(),
                denseCandidates,
                sparseCandidates,
                rrfCandidates,
                sqlCandidates,
                parentDocs,
                finalWithParents,
                denseLatency,
                sparseLatency,
                rrfLatency,
                totalLatency
        );
    }

    private List<Document> extractIntentSqlDocs(String query, QueryIntent intent, String repositoryId) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Optional<String> symbol = symbolExtractor.extract(query);
        return switch (intent) {
            case METHOD -> symbol.map(s -> lookupMethodBySymbol(s, repositoryId)).orElse(List.of());
            case CLASS -> symbol.map(s -> {
                List<Document> list = new ArrayList<>(lookupClassBySymbol(s, repositoryId));
                if (!list.isEmpty()) {
                    String pkg = String.valueOf(list.get(0).getMetadata().getOrDefault("packageName", ""));
                    if (!pkg.isBlank()) {
                        list.addAll(lookupByPackageName(pkg, repositoryId));
                    }
                }
                return list;
            }).orElse(List.of());
            case PACKAGE -> {
                List<Document> structural = new ArrayList<>();
                structural.addAll(lookupByType("PACKAGE", repositoryId));
                structural.addAll(lookupTopLevelClasses(repositoryId));
                structural.addAll(lookupByType("INTERFACE", repositoryId));
                structural.addAll(lookupByType("RECORD", repositoryId));
                yield structural;
            }
            case WORKFLOW -> {
                List<Document> list = new ArrayList<>();
                for (String s : symbolExtractor.extractAll(query).stream().limit(3).toList()) {
                    list.addAll(lookupByMetadata(s, repositoryId));
                    list.addAll(lookupClassMembers(s, repositoryId));
                }
                yield list;
            }
            case RELATIONSHIP -> {
                List<Document> list = new ArrayList<>();
                for (String s : symbolExtractor.extractAll(query).stream().limit(3).toList()) {
                    list.addAll(lookupByMetadata(s, repositoryId));
                }
                yield list;
            }
            case SEARCH -> symbol.map(s -> {
                List<Document> list = new ArrayList<>(lookupByMetadata(s, repositoryId));
                list.addAll(lookupBySignature(s, repositoryId));
                return list;
            }).orElse(List.of());
            case DESIGN -> {
                List<Document> list = new ArrayList<>();
                list.addAll(lookupByType("PACKAGE", repositoryId));
                list.addAll(lookupByType("INTERFACE", repositoryId));
                symbol.ifPresent(s -> list.addAll(lookupByMetadata(s, repositoryId)));
                yield list;
            }
            case ARCHITECTURE -> architectureContextBuilder != null
                    ? architectureContextBuilder.buildContext(repositoryId).toFlatDocumentList()
                    : List.of();
            case UNKNOWN -> symbol.map(s -> lookupByMetadata(s, repositoryId)).orElse(List.of());
        };
    }

    /**
     * Resolves the effective retrieval strategy, falling back to configuration or HYBRID.
     */
    private RetrievalStrategy resolveStrategy(RetrievalStrategy strategy) {
        if (strategy != null) {
            return strategy;
        }
        if (retrievalConfig != null && retrievalConfig.getStrategy() != null) {
            return retrievalConfig.getStrategy();
        }
        return RetrievalStrategy.HYBRID;
    }

    /**
     * Asynchronously retrieves candidates according to the given strategy (DENSE, SPARSE, or HYBRID).
     * In HYBRID mode, dense and sparse branches run independently and combine via {@link CompletableFuture#thenCombine}.
     * Branch failures are handled independently, returning an empty list on failure without throwing or calling join()
     * within executor tasks.
     *
     * @param query        natural language query
     * @param rawTopK      number of raw candidates to fetch
     * @param repositoryId target repository ID (optional, nullable)
     * @param strategy     retrieval strategy
     * @param intent       query intent for fusion weights
     * @return future completed with retrieved candidate documents
     */
    private int resolveEffectiveRawTopK(QueryIntent intent, int requestedTopK) {
        int configuredRawTopK = (config != null) ? config.getRawTopK(intent) : 10;
        int target = (requestedTopK > 0) ? Math.max(configuredRawTopK, requestedTopK) : configuredRawTopK;
        int maxDepth = (retrievalConfig != null && retrievalConfig.getMaxCandidateDepth() > 0)
                ? retrievalConfig.getMaxCandidateDepth()
                : Integer.MAX_VALUE;
        return Math.min(target, maxDepth);
    }

    private int resolveFusionLimit(int rawTopK, int graphDocCount, boolean graphContributes) {
        if (rawTopK <= 0) {
            return rawTopK;
        }
        int maxDepth = (retrievalConfig != null && retrievalConfig.getMaxCandidateDepth() > 0)
                ? retrievalConfig.getMaxCandidateDepth()
                : Integer.MAX_VALUE;
        int target = graphContributes ? (rawTopK + Math.max(0, graphDocCount)) : rawTopK;
        return Math.min(target, maxDepth);
    }

    private static final int WORKFLOW_BRANCH_SEED_LIMIT = 12;
    private static final int NON_WORKFLOW_BRANCH_SEED_LIMIT = 8;
    private static final int MAX_FRONTIER_SEEDS_DEFAULT = 12;
    private static final int MAX_FRONTIER_SEEDS_SELECTIVE = 8;
    private static final int MAX_SUPPLEMENTARY_ORIGIN_SEEDS = 4;
    private static final int MAX_FRONTIER_SEEDS_PER_TARGET = 4;
    private static final int MAX_FRONTIER_SEEDS_PER_OWNER = 4;
    private static final int WORKFLOW_GRAPH_CANDIDATE_CAP = 12;
    private static final int RELATIONSHIP_GRAPH_CANDIDATE_CAP = 12;
    private static final int WORKFLOW_GRAPH_MAX_TIER = 1;
    private static final int SELECTIVE_CLASS_METHOD_MAX_HOPS = 1;
    private static final int SELECTIVE_CLASS_METHOD_MAX_TIER = 1;
    private static final int SELECTIVE_CLASS_METHOD_MAX_CANDIDATES = 6;

    public StructuralQueryPlan preparePlan(String query, QueryIntent intent, String repositoryId) {
        if (!EvaluationScope.mechanisms().queryPlanningEnabled()) {
            return new StructuralQueryPlan(query, intent, List.of(), List.of());
        }
        StructuralQueryPlan plan = StructuralQueryPlanner.plan(query, intent);
        if (repositoryId == null || repositoryId.isBlank() || jdbcTemplate == null) {
            return plan;
        }
        Map<String, List<Document>> ownerDeclarationCache = new HashMap<>();
        Set<QualifiedTarget> replacedUnqualifiedTargets = new LinkedHashSet<>();
        List<StructuralQueryPlan.RelationshipClause> updatedClauses = new ArrayList<>(plan.clauses().size());
        Set<QualifiedTarget> clauseDerivedTargets = new LinkedHashSet<>();

        for (StructuralQueryPlan.RelationshipClause clause : plan.clauses()) {
            Set<QualifiedTarget> clauseAnchors = new LinkedHashSet<>(clause.anchors());
            String clauseText = (plan.clauses().size() > 1
                    && clause.reason() != null && !clause.reason().isBlank()
                    && !"PURE_LOCALIZATION".equals(clause.reason())
                    && !"DEFAULT_LOCALIZATION".equals(clause.reason())
                    && !"UNCERTAIN".equals(clause.reason()))
                    ? clause.reason()
                    : plan.query();
            resolveClauseAnchorsWithOwnerDeclarations(
                    clauseAnchors, clauseText, repositoryId, ownerDeclarationCache, replacedUnqualifiedTargets);
            clauseDerivedTargets.addAll(clauseAnchors);
            updatedClauses.add(new StructuralQueryPlan.RelationshipClause(
                    List.copyOf(clauseAnchors), clause.relation(), clause.direction(),
                    clause.answerKinds(), clause.confidence(), clause.reason()));
        }

        Set<QualifiedTarget> targets = new LinkedHashSet<>();
        if (plan.clauses().isEmpty()) {
            targets.addAll(plan.targets());
            resolveClauseAnchorsWithOwnerDeclarations(
                    targets, plan.query(), repositoryId, ownerDeclarationCache, replacedUnqualifiedTargets);
        } else {
            for (QualifiedTarget original : plan.targets()) {
                if (!replacedUnqualifiedTargets.contains(original)) {
                    targets.add(original);
                }
            }
            targets.addAll(clauseDerivedTargets);
        }

        Set<String> unqualifiedMembers = new LinkedHashSet<>();
        for (QualifiedTarget target : targets) {
            if (target.member() != null && target.owner() == null) {
                unqualifiedMembers.add(target.member());
            }
        }
        Map<String, Integer> counts = new HashMap<>();
        if (!unqualifiedMembers.isEmpty()) {
            String generation = resolveLiveSparseGeneration(repositoryId);
            String sql = "SELECT count(*) FROM (SELECT DISTINCT metadata->>'className', metadata->>'packageName', "
                    + "COALESCE(metadata->>'identityKey', metadata->>'signature', metadata->>'elementName'), "
                    + "metadata->>'filePath' FROM " + targetTableName
                    + " WHERE metadata->>'repositoryId' = ? AND metadata->>'elementName' = ?"
                    + " AND metadata->>'type' IN ('METHOD','CONSTRUCTOR','FIELD')"
                    + (generation == null ? "" : " AND (metadata->>'generationId' = ? OR metadata->>'generationId' IS NULL)")
                    + " LIMIT 100) declarations";
            for (String member : unqualifiedMembers) {
                try {
                    Integer count = generation == null
                            ? jdbcTemplate.queryForObject(sql, Integer.class, repositoryId, member)
                            : jdbcTemplate.queryForObject(sql, Integer.class, repositoryId, member, generation);
                    if (count != null) {
                        counts.put(member, count);
                    }
                } catch (Exception e) {
                    log.debug("Declaration frequency unavailable for {}", member);
                }
            }
        }
        List<QualifiedTarget> resolved = List.copyOf(targets);
        if (updatedClauses.isEmpty() && !resolved.isEmpty()) {
            updatedClauses = plan.clauses();
        }
        return new StructuralQueryPlan(plan.query(), intent, resolved, List.copyOf(updatedClauses), counts);
    }

    private void resolveClauseAnchorsWithOwnerDeclarations(
            Set<QualifiedTarget> clauseTargets,
            String clauseText,
            String repositoryId,
            Map<String, List<Document>> ownerDeclarationCache,
            Set<QualifiedTarget> replacedUnqualifiedTargets) {
        Set<String> namedOwners = new LinkedHashSet<>();
        Set<String> ownerPackageSegments = new HashSet<>();
        for (QualifiedTarget target : clauseTargets) {
            if (target.owner() != null) {
                namedOwners.add(target.owner());
                int lastDot = target.owner().lastIndexOf('.');
                if (lastDot > 0) {
                    for (String seg : target.owner().substring(0, lastDot).split("\\.")) {
                        if (!seg.isBlank()) {
                            ownerPackageSegments.add(seg);
                        }
                    }
                }
            }
        }
        if (namedOwners.isEmpty()) {
            return;
        }
        Set<String> candidateLowerOps = new LinkedHashSet<>();
        if (clauseText != null && !clauseText.isBlank()) {
            java.util.regex.Matcher pkgPrefixMatcher = PACKAGE_PREFIX_BEFORE_TYPE_PATTERN.matcher(clauseText);
            while (pkgPrefixMatcher.find()) {
                for (String seg : pkgPrefixMatcher.group(1).split("\\.")) {
                    if (!seg.isBlank()) {
                        ownerPackageSegments.add(seg);
                    }
                }
            }
            java.util.regex.Matcher standaloneLowerMatcher = STANDALONE_LOWERCASE_TOKEN_PATTERN.matcher(clauseText);
            while (standaloneLowerMatcher.find()) {
                String tok = standaloneLowerMatcher.group(1);
                if (!isCommonPlanProseToken(tok) && !ownerPackageSegments.contains(tok)) {
                    candidateLowerOps.add(tok);
                }
            }
        }
        for (QualifiedTarget target : clauseTargets) {
            if (target.owner() == null && target.member() != null) {
                candidateLowerOps.add(target.member());
            }
        }
        if (candidateLowerOps.isEmpty()) {
            return;
        }
        Set<QualifiedTarget> clauseUnboundToRemove = new LinkedHashSet<>();
        for (String owner : namedOwners) {
            Set<String> unboundForOwner = new LinkedHashSet<>();
            for (String tok : candidateLowerOps) {
                boolean alreadyOwnerBoundToken = clauseTargets.stream()
                        .anyMatch(t -> t.owner() != null && tok.equals(t.member()) && t.erasedSignature() == null);
                boolean hasUnboundInClause = clauseTargets.stream()
                        .anyMatch(t -> t.owner() == null && tok.equals(t.member()));
                if (!alreadyOwnerBoundToken || hasUnboundInClause) {
                    unboundForOwner.add(tok);
                }
            }
            if (unboundForOwner.isEmpty()) {
                continue;
            }
            QualifiedTarget ownerProbe = new QualifiedTarget(owner, null, QualifiedTarget.EntityKind.TYPE, null);
            List<Document> declarations = ownerDeclarationCache.computeIfAbsent(
                    owner, key -> lookupOwnerDeclarationsForPlan(key, repositoryId));
            for (Document declaration : declarations) {
                Map<String, Object> meta = declaration.getMetadata();
                if (meta == null || !ownerProbe.matchesOwner(meta)) {
                    continue;
                }
                String declType = String.valueOf(meta.getOrDefault("type", "")).trim().toUpperCase(Locale.ROOT);
                if (!"METHOD".equals(declType) && !"CONSTRUCTOR".equals(declType) && !"FIELD".equals(declType)) {
                    continue;
                }
                String member = String.valueOf(meta.getOrDefault("elementName", "")).trim();
                if (!member.isEmpty() && unboundForOwner.contains(member)) {
                    QualifiedTarget.EntityKind declKind = switch (declType) {
                        case "FIELD" -> QualifiedTarget.EntityKind.FIELD;
                        case "CONSTRUCTOR" -> QualifiedTarget.EntityKind.CONSTRUCTOR;
                        default -> QualifiedTarget.EntityKind.METHOD;
                    };
                    List<QualifiedTarget> unbound = clauseTargets.stream()
                            .filter(t -> t.owner() == null && member.equals(t.member()))
                            .toList();
                    if (unbound.isEmpty()) {
                        boolean alreadyBound = clauseTargets.stream()
                                .anyMatch(t -> owner.equals(t.owner()) && member.equals(t.member()));
                        if (!alreadyBound) {
                            clauseTargets.add(new QualifiedTarget(owner, member, declKind, null));
                        }
                    } else {
                        for (QualifiedTarget t : unbound) {
                            QualifiedTarget bound = new QualifiedTarget(owner, member, declKind, t.erasedSignature());
                            if (bound.matchesSignature(meta)) {
                                clauseTargets.add(bound);
                                clauseUnboundToRemove.add(t);
                            }
                        }
                    }
                }
            }
        }
        if (!clauseUnboundToRemove.isEmpty()) {
            clauseTargets.removeAll(clauseUnboundToRemove);
            replacedUnqualifiedTargets.addAll(clauseUnboundToRemove);
        }
    }

    private static final java.util.regex.Pattern PACKAGE_PREFIX_BEFORE_TYPE_PATTERN = java.util.regex.Pattern
            .compile("(?:^|[^A-Za-z0-9_$.])((?:[a-z_$][\\w$]*\\.)+)[A-Z][\\w$]*");
    private static final java.util.regex.Pattern STANDALONE_LOWERCASE_TOKEN_PATTERN = java.util.regex.Pattern
            .compile("(?<![.:])\\b([a-z_$][A-Za-z0-9_$]+)\\b");

    private static final Set<String> PLAN_PROSE_STOPWORDS = Set.of(
            "a", "an", "the", "and", "or", "but", "for", "with", "from", "into", "onto", "in", "on", "at",
            "of", "to", "by", "as", "is", "are", "was", "were", "be", "been", "being", "am",
            "do", "does", "did", "done", "doing", "have", "has", "had",
            "can", "could", "will", "would", "should", "shall", "may", "might", "must",
            "what", "which", "where", "when", "why", "who", "whom", "whose", "how",
            "it", "its", "their", "they", "them", "this", "that", "these", "those", "you", "your", "we", "our",
            "if", "so", "than", "then", "only", "also", "about", "after", "before", "between", "during",
            "other", "another", "all", "any", "each", "no", "not", "end",
            "use", "uses", "used", "using", "call", "calls", "called", "calling",
            "invoke", "invokes", "invoked", "throw", "throws", "thrown",
            "explain", "trace", "describe", "show", "determine", "represent", "represents",
            "work", "works", "working", "located", "defined", "implemented", "implements", "implement",
            "extend", "extends", "extended", "inherit", "inherits", "override", "overrides",
            "class", "classes", "method", "methods", "interface", "interfaces", "type", "types",
            "file", "files", "java", "source", "code", "start", "finish", "flow", "workflow", "pipeline", "logic",
            "responsibility", "responsibilities", "implementation", "implementations",
            "hierarchy", "subclass", "subclasses", "subtype", "subtypes",
            "caller", "callers", "callee", "callees", "reference", "references",
            "multiple", "individual", "instance", "instances", "dependency", "injection"
    );

    private static boolean isCommonPlanProseToken(String token) {
        return PLAN_PROSE_STOPWORDS.contains(token.toLowerCase(Locale.ROOT));
    }

    private List<Document> lookupOwnerDeclarationsForPlan(String owner, String repositoryId) {
        String simpleOwner = owner.contains(".") ? owner.substring(owner.lastIndexOf('.') + 1) : owner;
        try {
            String sql = "SELECT id, content, metadata FROM " + targetTableName
                    + " WHERE (metadata->>'className' = ? OR metadata->>'className' = ?)"
                    + " AND metadata->>'type' IN ('METHOD', 'CONSTRUCTOR', 'FIELD')"
                    + " AND metadata->>'repositoryId' = ? LIMIT 200";
            return executeQuery(sql, new Object[]{simpleOwner, owner, repositoryId});
        } catch (Exception e) {
            log.debug("Owner declaration lookup failed for {}: {}", owner, e.getMessage());
            return List.of();
        }
    }

    private List<Document> lookupQualifiedTargets(StructuralQueryPlan plan, String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank() || jdbcTemplate == null) {
            return List.of();
        }
        List<Document> result = new ArrayList<>();
        for (QualifiedTarget target : plan.targets()) {
            if (target.owner() == null || target.member() == null) {
                continue;
            }
            String simpleOwner = target.owner().contains(".")
                    ? target.owner().substring(target.owner().lastIndexOf('.') + 1)
                    : target.owner();
            boolean hasSuppliedSig = target.erasedSignature() != null;
            String sql = "SELECT id, content, metadata FROM " + targetTableName
                    + " WHERE metadata->>'repositoryId' = ?"
                    + " AND (metadata->>'className' = ? OR metadata->>'className' = ?)"
                    + " AND (metadata->>'elementName' = ? OR metadata->>'methodName' = ? OR metadata->>'elementName' LIKE ?)"
                    + (hasSuppliedSig ? " ORDER BY CASE WHEN metadata->>'identityKey' = ? THEN 0 ELSE 1 END" : "")
                    + " LIMIT 60";
            String fragPattern = target.member() + "#%";
            Object[] params;
            if (hasSuppliedSig) {
                String identity = target.member() + "(" + String.join(",", target.erasedSignature()) + ")";
                params = new Object[]{repositoryId, simpleOwner, target.owner(),
                        target.member(), target.member(), fragPattern, identity};
            } else {
                params = new Object[]{repositoryId, simpleOwner, target.owner(),
                        target.member(), target.member(), fragPattern};
            }
            try {
                List<Document> matches = executeQuery(sql, params);
                List<Document> ordered = matches.stream()
                        .filter(d -> target.matchesOwner(d.getMetadata()) && target.matchesMember(d.getMetadata()))
                        .sorted(Comparator.comparing((Document d) -> !target.matchesSignature(d.getMetadata()))
                                .thenComparing(RetrievalStrategySelector::isTestDocumentPath))
                        .limit(20)
                        .toList();
                result.addAll(ordered);
            } catch (Exception e) {
                log.warn("Qualified lookup failed for {}", target.symbol(), e);
            }
        }
        return result;
    }

    private record GraphRequest(
            StructuralQueryPlan plan,
            RetrievalConfig.GraphActivationDecision activation,
            RetrievalConfig.EffectiveRetrievalPolicy policy,
            AtomicReference<List<Document>> graphDocsCarrier,
            AtomicReference<List<Document>> callSiteDocsCarrier,
            AtomicReference<List<Document>> qualifiedTargetsCache
    ) {}

    private GraphRequest graphRequest(StructuralQueryPlan plan, RetrievalStrategy strategy,
                                      int candidateInputCapacity, int requestedOutputDepth) {
        RetrievalConfig.EffectiveRetrievalPolicy policy = RetrievalConfig.resolveEffectivePolicy(
                retrievalConfig, plan, strategy, candidateInputCapacity, requestedOutputDepth);
        RetrievalConfig.GraphActivationDecision activation = retrievalConfig != null
                ? retrievalConfig.resolveGraphActivation(plan, strategy)
                : new RetrievalConfig.GraphActivationDecision(RetrievalConfig.GraphActivation.OFF, 0.0);
        if (EvaluationScope.trace() != null) EvaluationScope.trace().policy = policy;
        return new GraphRequest(plan, activation, policy,
                new AtomicReference<>(List.of()), new AtomicReference<>(List.of()), new AtomicReference<>(null));
    }

    private GraphRequest graphRequest(StructuralQueryPlan plan, RetrievalStrategy strategy) {
        int raw = plan != null && config != null ? resolveEffectiveRawTopK(plan.intent(), 0) : 10;
        return graphRequest(plan, strategy, raw, raw);
    }

    private List<Document> lookupQualifiedTargetsCached(GraphRequest request, String repositoryId) {
        if (request == null || request.plan() == null) {
            return List.of();
        }
        List<Document> cached = request.qualifiedTargetsCache().get();
        if (cached != null) {
            return cached;
        }
        List<Document> lookedUp = lookupQualifiedTargets(request.plan(), repositoryId);
        request.qualifiedTargetsCache().compareAndSet(null, lookedUp);
        return lookedUp;
    }

    private record GraphDispatchPolicy(
            boolean selectiveClassOrMethod,
            double effectiveGraphWeight,
            boolean allowGraph,
            int graphBudget
    ) {}

    private GraphDispatchPolicy resolveGraphDispatchPolicy(GraphRequest request, QueryIntent intent, int rawTopK) {
        boolean selective = request.activation().activation() == RetrievalConfig.GraphActivation.SELECTIVE;
        double weight = request.activation().weight();
        return new GraphDispatchPolicy(selective, weight, weight > 0,
                resolveGraphCandidateBudget(request.plan(), intent, rawTopK, selective));
    }

    private static int resolveGraphCandidateBudget(StructuralQueryPlan plan, QueryIntent intent,
                                                   int rawTopK, boolean selectiveClassOrMethod) {
        if (selectiveClassOrMethod) {
            return SELECTIVE_CLASS_METHOD_MAX_CANDIDATES;
        }
        if (plan != null && plan.hasConfidentBoundStructuralClause()) {
            if (plan.isWorkflowOnly()) {
                return Math.min(Math.max(rawTopK, 10), WORKFLOW_GRAPH_CANDIDATE_CAP);
            }
            return Math.min(Math.max(rawTopK, 12), RELATIONSHIP_GRAPH_CANDIDATE_CAP);
        }
        if (intent == QueryIntent.RELATIONSHIP) {
            return Math.min(Math.max(rawTopK, 12), RELATIONSHIP_GRAPH_CANDIDATE_CAP);
        }
        if (intent == QueryIntent.WORKFLOW) {
            return Math.min(Math.max(rawTopK, 10), WORKFLOW_GRAPH_CANDIDATE_CAP);
        }
        if (intent == QueryIntent.METHOD || intent == QueryIntent.CLASS) {
            return Math.max(rawTopK, 10);
        }
        return rawTopK;
    }

    public CompletableFuture<List<Document>> fetchCandidatesAsync(
            String query, int rawTopK, String repositoryId, RetrievalStrategy strategy, QueryIntent intent) {
        return fetchCandidatesAsync(query, rawTopK, repositoryId, strategy, intent, true, null, null, null, graphRequest(StructuralQueryPlanner.plan(query, intent), resolveStrategy(strategy)));
    }

    private CompletableFuture<List<Document>> fetchCandidatesAsync(
            String query, int rawTopK, String repositoryId, RetrievalStrategy strategy, QueryIntent intent,
            boolean includeGraphExpansion, CompletableFuture<List<Document>> extraSeedFuture, String[] degradedCarrier,
            AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        RetrievalStrategy effectiveStrategy = resolveStrategy(strategy);

        return switch (effectiveStrategy) {
            case DENSE -> CompletableFuture.supplyAsync(EvaluationScope.propagate(
                    () -> filterStaleRevisions(performVectorSearch(query, rawTopK, repositoryId), repositoryId)),
                    retrievalExecutor
            ).exceptionally(ex -> {
                log.warn("Vector candidate search failed: {}", ex.getMessage());
                return List.of();
            });

            case SPARSE -> CompletableFuture.supplyAsync(EvaluationScope.propagate(
                    () -> filterStaleRevisions(performSparseSearch(query, rawTopK, repositoryId), repositoryId)),
                    retrievalExecutor
            ).exceptionally(ex -> {
                log.warn("Sparse candidate search failed: {}", ex.getMessage());
                return List.of();
            });

            case HYBRID -> {
                final Boolean callerGraphOverride = (retrievalConfig != null)
                        ? retrievalConfig.getStoredGraphEnabledOverride()
                        : null;
                final Boolean callerCallSitesOverride = (retrievalConfig != null)
                        ? retrievalConfig.getStoredCallSitesEnabledOverride()
                        : null;
                final RetrievalConfig.HeuristicRankingMode callerRankingModeOverride = (retrievalConfig != null)
                        ? retrievalConfig.getHeuristicRankingModeOverride()
                        : null;
                boolean sparseReady = isSparseGenerationReady(repositoryId);
                CompletableFuture<BranchResult> denseFuture = CompletableFuture.supplyAsync(EvaluationScope.propagate(
                        () -> new BranchResult(performVectorSearch(query, rawTopK, repositoryId), false)),
                        retrievalExecutor
                ).exceptionally(ex -> {
                    log.warn("Dense branch failed in hybrid search: {}", ex.getMessage());
                    return new BranchResult(List.of(), true);
                });

                CompletableFuture<BranchResult> sparseFuture = sparseReady
                        ? CompletableFuture.supplyAsync(EvaluationScope.propagate(
                                () -> new BranchResult(performSparseSearch(query, rawTopK, repositoryId), false)),
                                retrievalExecutor
                        ).exceptionally(ex -> {
                            log.warn("Sparse branch failed in hybrid search: {}", ex.getMessage());
                            return new BranchResult(List.of(), true);
                        })
                        : CompletableFuture.completedFuture(new BranchResult(List.of(), true));

                var evaluation = EvaluationScope.snapshot();
                yield denseFuture.thenCombine(sparseFuture, (denseRes, sparseRes) -> {
                    Boolean previousWorkerOverride = (retrievalConfig != null)
                            ? retrievalConfig.getStoredGraphEnabledOverride()
                            : null;
                    Boolean previousWorkerCallSitesOverride = (retrievalConfig != null)
                            ? retrievalConfig.getStoredCallSitesEnabledOverride()
                            : null;
                    RetrievalConfig.HeuristicRankingMode previousWorkerRankingMode = (retrievalConfig != null)
                            ? retrievalConfig.getHeuristicRankingModeOverride()
                            : null;
                    var worker = evaluation == null ? null : evaluation.fork();
                    if (retrievalConfig != null) {
                        retrievalConfig.setGraphEnabledOverride(callerGraphOverride);
                        retrievalConfig.setCallSitesEnabledOverride(callerCallSitesOverride);
                        retrievalConfig.setHeuristicRankingModeOverride(callerRankingModeOverride);
                    }
                    try {
                    List<Document> filteredDense = filterStaleRevisions(denseRes.documents(), repositoryId);
                    List<Document> filteredSparse = filterStaleRevisions(sparseRes.documents(), repositoryId);

                    boolean denseStale = !denseRes.documents().isEmpty() && filteredDense.isEmpty();
                    boolean denseFailed = denseRes.failed() || denseStale;

                    boolean sparseStale = !sparseRes.documents().isEmpty() && filteredSparse.isEmpty();
                    boolean sparseFailed = !sparseReady || sparseRes.failed() || sparseStale;

                    GraphDispatchPolicy graphPolicy = resolveGraphDispatchPolicy(graphRequest, intent, rawTopK);
                    List<Document> extraSeeds = graphPolicy.allowGraph()
                            ? combineSeedDocs(graphRequest.callSiteDocsCarrier().get(), resolveExtraSeeds(extraSeedFuture))
                            : List.of();
                    boolean selectiveClassOrMethod = graphPolicy.selectiveClassOrMethod();
                    double effectiveGraphWeight = graphPolicy.effectiveGraphWeight();
                    boolean allowGraph = graphPolicy.allowGraph();
                    int graphBudget = graphPolicy.graphBudget();
                    double denseWeight = retrievalConfig.getDenseWeight(intent);
                    double sparseWeight = retrievalConfig.getSparseWeight(intent);
                    boolean structuredPoolMode = graphRequest.policy().usesStructuredCandidatePool();

                    if (sparseFailed && !denseFailed) {
                        log.warn("Sparse index unready or failed for repository '{}'; reporting degraded dense-only retrieval", repositoryId);
                        String reason = "Sparse index generation is unavailable or unready for repository " + repositoryId;
                        if (degradedCarrier != null && degradedCarrier.length >= 2) {
                            degradedCarrier[0] = RetrievalConstants.STATUS_DEGRADED_SPARSE_UNAVAILABLE;
                            degradedCarrier[1] = reason;
                        }
                        WeightedSeedFrontier frontier = allowGraph
                                ? buildWeightedSeedFrontier(graphRequest.plan(), extraSeeds, filteredDense, List.of(), selectiveClassOrMethod)
                                : WeightedSeedFrontier.empty();
                        List<Document> graphDocs = allowGraph
                                ? fetchGraphCandidates(graphRequest.plan(), intent, frontier, repositoryId, graphBudget, selectiveClassOrMethod, queryGraphOutcome)
                                : List.of();
                        boolean graphContributes = allowGraph && !graphDocs.isEmpty();
                        List<Document> base;
                        if (structuredPoolMode) {
                            if (graphContributes) {
                                graphRequest.graphDocsCarrier().set(graphDocs);
                            }
                            base = computeTextReferenceList(filteredDense, List.of(), intent, rawTopK, false, true);
                        } else {
                            int fusionLimit = resolveFusionLimit(rawTopK, graphDocs.size(), graphContributes);
                            base = graphContributes
                                    ? rrf.fuse(filteredDense, List.of(), graphDocs, denseWeight, sparseWeight, effectiveGraphWeight, fusionLimit)
                                    : filteredDense;
                        }
                        List<Document> degraded = new ArrayList<>(base.size());
                        for (Document d : base) {
                            Map<String, Object> meta = new LinkedHashMap<>(d.getMetadata() != null ? d.getMetadata() : Map.of());
                            meta.put(RetrievalConstants.METADATA_RETRIEVAL_STATUS, RetrievalConstants.STATUS_DEGRADED_SPARSE_UNAVAILABLE);
                            meta.put(RetrievalConstants.METADATA_DEGRADED_REASON, reason);
                            degraded.add(d.mutate().metadata(meta).build());
                        }
                        return degraded;
                    } else if (denseFailed && !sparseFailed) {
                        log.warn("Dense search failed for repository '{}'; reporting degraded sparse-only retrieval", repositoryId);
                        String reason = "Dense vector branch failed for repository " + repositoryId;
                        if (degradedCarrier != null && degradedCarrier.length >= 2) {
                            degradedCarrier[0] = RetrievalConstants.STATUS_DEGRADED_DENSE_FAILED;
                            degradedCarrier[1] = reason;
                        }
                        WeightedSeedFrontier frontier = allowGraph
                                ? buildWeightedSeedFrontier(graphRequest.plan(), extraSeeds, List.of(), filteredSparse, selectiveClassOrMethod)
                                : WeightedSeedFrontier.empty();
                        List<Document> graphDocs = allowGraph
                                ? fetchGraphCandidates(graphRequest.plan(), intent, frontier, repositoryId, graphBudget, selectiveClassOrMethod, queryGraphOutcome)
                                : List.of();
                        boolean graphContributes = allowGraph && !graphDocs.isEmpty();
                        List<Document> base;
                        if (structuredPoolMode) {
                            if (graphContributes) {
                                graphRequest.graphDocsCarrier().set(graphDocs);
                            }
                            base = computeTextReferenceList(List.of(), filteredSparse, intent, rawTopK, true, false);
                        } else {
                            int fusionLimit = resolveFusionLimit(rawTopK, graphDocs.size(), graphContributes);
                            base = graphContributes
                                    ? rrf.fuse(List.of(), filteredSparse, graphDocs, denseWeight, sparseWeight, effectiveGraphWeight, fusionLimit)
                                    : filteredSparse;
                        }
                        List<Document> degraded = new ArrayList<>(base.size());
                        for (Document d : base) {
                            Map<String, Object> meta = new LinkedHashMap<>(d.getMetadata() != null ? d.getMetadata() : Map.of());
                            meta.put(RetrievalConstants.METADATA_RETRIEVAL_STATUS, RetrievalConstants.STATUS_DEGRADED_DENSE_FAILED);
                            meta.put(RetrievalConstants.METADATA_DEGRADED_REASON, reason);
                            degraded.add(d.mutate().metadata(meta).build());
                        }
                        return degraded;
                    } else if (denseFailed && sparseFailed) {
                        log.warn("Both dense and sparse branches failed in hybrid search for repository '{}'", repositoryId);
                        return List.of();
                    } else {
                        WeightedSeedFrontier frontier = allowGraph
                                ? buildWeightedSeedFrontier(graphRequest.plan(), extraSeeds, filteredDense, filteredSparse, selectiveClassOrMethod)
                                : WeightedSeedFrontier.empty();
                        List<Document> graphDocs = allowGraph
                                ? fetchGraphCandidates(graphRequest.plan(), intent, frontier, repositoryId, graphBudget, selectiveClassOrMethod, queryGraphOutcome)
                                : List.of();
                        boolean graphContributes = allowGraph && !graphDocs.isEmpty();
                        List<Document> fused;
                        if (structuredPoolMode) {
                            if (graphContributes) {
                                graphRequest.graphDocsCarrier().set(graphDocs);
                            }
                            fused = computeTextReferenceList(filteredDense, filteredSparse, intent, rawTopK, false, false);
                        } else {
                            int fusionLimit = resolveFusionLimit(rawTopK, graphDocs.size(), graphContributes);
                            fused = graphContributes
                                    ? rrf.fuse(filteredDense, filteredSparse, graphDocs, denseWeight, sparseWeight, effectiveGraphWeight, fusionLimit)
                                    : rrf.fuse(filteredDense, filteredSparse, intent, fusionLimit);
                        }
                        List<Document> tagged = new ArrayList<>(fused.size());
                        for (Document d : fused) {
                            Map<String, Object> meta = new LinkedHashMap<>(d.getMetadata() != null ? d.getMetadata() : Map.of());
                            meta.putIfAbsent(RetrievalConstants.METADATA_RETRIEVAL_STATUS, RetrievalConstants.STATUS_COHERENT);
                            tagged.add(d.mutate().metadata(meta).build());
                        }
                        return tagged;
                    }
                    } finally {
                        if (retrievalConfig != null) {
                            retrievalConfig.setGraphEnabledOverride(previousWorkerOverride);
                            retrievalConfig.setCallSitesEnabledOverride(previousWorkerCallSitesOverride);
                            retrievalConfig.setHeuristicRankingModeOverride(previousWorkerRankingMode);
                        }
                        if (worker != null) worker.close();
                    }
                });
            }
        };
    }

    private static List<Document> resolveExtraSeeds(CompletableFuture<List<Document>> extraSeedFuture) {
        if (extraSeedFuture == null) {
            return List.of();
        }
        try {
            List<Document> seeds = extraSeedFuture.join();
            return seeds != null ? seeds : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private record BranchResult(List<Document> documents, boolean failed) {}

    private boolean isSparseGenerationReady(String repositoryId) {
        if (luceneStore == null || !retrievalConfig.isSparseEnabled()) {
            return false;
        }
        if (repositoryId != null && !repositoryId.isBlank()) {
            return luceneStore.isGenerationReady(repositoryId);
        }
        return true;
    }

    private List<Document> filterStaleRevisions(List<Document> docs, String repositoryId) {
        return filterStaleRevisions(docs, repositoryId, null);
    }

    /**
     * Removes documents belonging to superseded sparse generations. When {@code staleRemovedIds}
     * is non-null, records each removed document's ID (and canonical UUID when valid) so callers
     * can classify stale-generation drops separately from missing documents.
     */
    private List<Document> filterStaleRevisions(List<Document> docs, String repositoryId, Set<String> staleRemovedIds) {
        if (docs == null || docs.isEmpty() || luceneStore == null || repositoryId == null || repositoryId.isBlank()) {
            return docs != null ? docs : List.of();
        }
        Optional<String> activeGenOpt = luceneStore.getCurrentGeneration(repositoryId);
        if (activeGenOpt.isEmpty()) {
            return docs;
        }
        String activeGen = activeGenOpt.get();
        List<Document> filtered = new ArrayList<>(docs.size());
        for (Document d : docs) {
            if (d == null) continue;
            Object genObj = d.getMetadata() != null ? d.getMetadata().get(RetrievalConstants.METADATA_GENERATION_ID) : null;
            if (genObj instanceof String genStr && !genStr.isBlank()) {
                if (luceneStore.isStaleGeneration(repositoryId, genStr)) {
                    log.debug("Filtering stale candidate {} from prior generation {} (active generation: {})",
                            d.getId(), genStr, activeGen);
                    if (staleRemovedIds != null && d.getId() != null) {
                        staleRemovedIds.add(d.getId());
                        String canonical = parseUuidString(d.getId());
                        if (canonical != null) {
                            staleRemovedIds.add(canonical);
                        }
                    }
                    continue;
                }
            }
            filtered.add(d);
        }
        return filtered;
    }

    /**
     * Synchronously retrieves candidates according to the given strategy.
     *
     * @param query        natural language query
     * @param rawTopK      number of raw candidates to fetch
     * @param repositoryId target repository ID (optional, nullable)
     * @param strategy     retrieval strategy
     * @param intent       query intent for fusion weights
     * @return retrieved candidate documents
     */
    public List<Document> fetchCandidates(
            String query, int rawTopK, String repositoryId, RetrievalStrategy strategy, QueryIntent intent) {
        return fetchCandidates(query, rawTopK, repositoryId, strategy, intent, null, graphRequest(StructuralQueryPlanner.plan(query, intent), resolveStrategy(strategy)));
    }

    private List<Document> fetchCandidates(
            String query, int rawTopK, String repositoryId, RetrievalStrategy strategy, QueryIntent intent,
            AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        try {
            return fetchCandidatesAsync(query, rawTopK, repositoryId, strategy, intent, true, null, null, queryGraphOutcome, graphRequest).join();
        } catch (Exception e) {
            log.warn("Candidate retrieval failed for query '{}': {}", query, e.getMessage());
            return List.of();
        }
    }

    /**
     * Performs sparse BM25 search via LuceneGenerationStore if available and enabled.
     *
     * @param query        query string
     * @param limit        maximum documents to retrieve
     * @param repositoryId repository identifier (nullable for unscoped search)
     * @return sparse matching documents
     */
    List<Document> performSparseSearch(String query, int limit, String repositoryId) {
        return EvaluationScope.timed("sparse", () -> executePerformSparseSearch(query, limit, repositoryId));
    }

    private List<Document> executePerformSparseSearch(String query, int limit, String repositoryId) {
        if (luceneStore == null || !retrievalConfig.isSparseEnabled()) {
            return List.of();
        }
        try {
            if (repositoryId != null && !repositoryId.isBlank()) {
                return luceneStore.search(repositoryId, query, limit);
            } else {
                return luceneStore.searchUnscoped(query, limit);
            }
        } catch (Exception e) {
            log.warn("Sparse search failed for query '{}': {}", query, e.getMessage());
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Sparse search failed: " + e.getMessage(), e);
        }
    }

    // ── Intent-Specific Retrieval Strategies ──────────────────

    /**
     * METHOD: Prioritize METHOD + METHOD_FRAGMENT chunks.
     * 1. Exact method symbol lookup (concurrent with candidate search)
     * 2. Strategy-aware candidate search (concurrent with symbol lookup)
     * 3. Enrich with parent class summaries
     */
    private List<Document> retrieveForMethod(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                             AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        Optional<String> symbol = symbolExtractor.extract(query);

        CompletableFuture<List<Document>> metadataFuture = CompletableFuture.supplyAsync(EvaluationScope.propagate(
                () -> {
                    List<Document> qualified = lookupQualifiedTargetsCached(graphRequest, repositoryId);
                    if (!qualified.isEmpty()) return qualified;
                    return symbol.map(s -> {
                    List<Document> exact = lookupMethodBySymbol(s, repositoryId);
                    log.info("METHOD strategy: exact lookup for '{}' returned {} doc(s)", s, exact.size());
                    return exact;
                }).orElseGet(List::of);
                }),
                retrievalExecutor
        );

        String[] degradedCarrier = new String[2];
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.METHOD, true, metadataFuture, degradedCarrier, queryGraphOutcome, graphRequest);

        List<Document> results = new ArrayList<>();
        try {
            results.addAll(metadataFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent metadata lookup failed in METHOD strategy: {}", e.getMessage());
        }
        try {
            results.addAll(candidateFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent candidate search failed in METHOD strategy: {}", e.getMessage());
        }

        List<Document> deduplicated = deduplicate(results);
        List<Document> withDegradedStatus = propagateDegradedMetadataIfPresent(deduplicated, deduplicated, degradedCarrier);
        return enrichWithParentContext(withDegradedStatus, repositoryId);
    }

    /**
     * CLASS: Prioritize CLASS + INTERFACE chunks.
     * 1. Exact class name lookup + parent package summary (concurrent with candidate search)
     * 2. Strategy-aware candidate search (concurrent with class lookup chain)
     * 3. Enrich with parent context
     */
    private List<Document> retrieveForClass(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                            AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        Optional<String> symbol = symbolExtractor.extract(query);

        CompletableFuture<List<Document>> metadataFuture = CompletableFuture.supplyAsync(EvaluationScope.propagate(
                () -> {
                    List<Document> classDocs = new ArrayList<>();
                    if (symbol.isPresent()) {
                        String className = symbol.get();
                        List<Document> exact = lookupClassBySymbol(className, repositoryId);
                        classDocs.addAll(exact);

                        // Fetch parent package summary sequentially within the metadata chain
                        if (!exact.isEmpty()) {
                            String pkg = String.valueOf(exact.get(0).getMetadata().getOrDefault("packageName", ""));
                            if (!pkg.isBlank()) {
                                classDocs.addAll(lookupByPackageName(pkg, repositoryId));
                            }
                        }
                    }
                    return classDocs;
                }),
                retrievalExecutor
        );

        String[] degradedCarrier = new String[2];
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.CLASS, true, metadataFuture, degradedCarrier, queryGraphOutcome, graphRequest);

        List<Document> results = new ArrayList<>();
        try {
            results.addAll(metadataFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent metadata lookup failed in CLASS strategy: {}", e.getMessage());
        }
        try {
            results.addAll(candidateFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent candidate search failed in CLASS strategy: {}", e.getMessage());
        }

        List<Document> deduplicated = deduplicate(results);
        List<Document> withDegradedStatus = propagateDegradedMetadataIfPresent(deduplicated, deduplicated, degradedCarrier);
        return enrichWithParentContext(withDegradedStatus, repositoryId);
    }

    /**
     * PACKAGE: Retrieve ALL PACKAGE chunks for the repository + top CLASS summaries.
     * Combines structural package and class elements with strategy-selected candidates
     * according to the effective strategy (DENSE, SPARSE, or HYBRID).
     */
    private List<Document> retrieveForPackage(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                              AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        CompletableFuture<List<Document>> structuralFuture = CompletableFuture.supplyAsync(EvaluationScope.propagate(
                () -> {
                    List<Document> structural = new ArrayList<>();
                    // 1. ALL package summaries for the repository
                    structural.addAll(lookupByType("PACKAGE", repositoryId));

                    // 2. Top-level class summaries
                    structural.addAll(lookupTopLevelClasses(repositoryId));

                    // 3. Interfaces and records
                    structural.addAll(lookupByType("INTERFACE", repositoryId));
                    structural.addAll(lookupByType("RECORD", repositoryId));
                    return structural;
                }),
                retrievalExecutor
        );

        CompletableFuture<List<Document>> candidateFuture = (query != null && !query.isBlank())
                ? fetchCandidatesAsync(query, rawTopK, repositoryId, strategy, QueryIntent.PACKAGE, true, null, null, queryGraphOutcome, graphRequest)
                : CompletableFuture.completedFuture(List.of());

        List<Document> results = new ArrayList<>();
        try {
            results.addAll(structuralFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent structural lookup failed in PACKAGE strategy: {}", e.getMessage());
        }
        try {
            for (Document cdoc : candidateFuture.join()) {
                String type = String.valueOf(cdoc.getMetadata().getOrDefault("type", ""));
                if (!"FIELD".equalsIgnoreCase(type)) { // Exclude FIELD chunks from package overview
                    results.add(cdoc);
                }
            }
        } catch (Exception e) {
            log.warn("Concurrent candidate search failed in PACKAGE strategy: {}", e.getMessage());
        }

        return deduplicate(results);
    }

    /**
     * ARCHITECTURE: Repository-centric structural retrieval pipeline.
     * Uses ArchitectureContextBuilder to extract all packages, component roles,
     * architectural interfaces, orchestration methods, and dependency graph.
     */
    private List<Document> retrieveForArchitecture(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                                   AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        com.shravan.astra.model.architecture.ArchitectureContext context =
                architectureContextBuilder.buildContext(repositoryId);

        List<Document> structuralDocs = context.toFlatDocumentList();
        if (!EvaluationScope.mechanisms().focusedArchitectureRetrievalEnabled()) return deduplicate(structuralDocs);

        // Supplementary candidate search for specific terms in user query (e.g. "security", "jwt", "kafka")
        if (query != null && !query.isBlank()) {
            int candidateDepth = (config != null)
                    ? config.getEffectiveCandidateDepth(QueryIntent.ARCHITECTURE, rawTopK)
                    : Math.min(rawTopK, 5);
            List<Document> candidateDocs = fetchCandidates(query, candidateDepth, repositoryId, strategy, QueryIntent.ARCHITECTURE, queryGraphOutcome, graphRequest);
            for (Document cdoc : candidateDocs) {
                String type = String.valueOf(cdoc.getMetadata().getOrDefault("type", ""));
                if (!"FIELD".equalsIgnoreCase(type)) { // Zero fields!
                    structuralDocs.add(cdoc);
                }
            }
        }

        return deduplicate(structuralDocs);
    }

    /**
     * WORKFLOW: Broader context — METHODS + CLASSES + declared member methods.
     * Connects multiple components for end-to-end flow explanation.
     * Executes metadata lookups and candidate search concurrently across all detected symbols.
     */
    private List<Document> retrieveForWorkflow(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                               AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        List<String> symbols = symbolExtractor.extractAll(query);

        List<String> boundedSymbols = symbols.stream().limit(3).toList();

        CompletableFuture<List<Document>> exactMetadataFuture = CompletableFuture.supplyAsync(EvaluationScope.propagate(
                () -> {
                    List<Document> exactDocs = new ArrayList<>();
                    for (String s : boundedSymbols) {
                        exactDocs.addAll(lookupByMetadata(s, repositoryId));
                    }
                    return exactDocs;
                }),
                retrievalExecutor
        );

        CompletableFuture<List<Document>> classMembersFuture = CompletableFuture.supplyAsync(EvaluationScope.propagate(
                () -> {
                    List<Document> memberDocs = new ArrayList<>();
                    for (String s : boundedSymbols) {
                        memberDocs.addAll(lookupClassMembers(s, repositoryId));
                    }
                    return memberDocs;
                }),
                retrievalExecutor
        );

        String[] degradedCarrier = new String[2];
        // Seed WORKFLOW graph traversal only from exact symbol declarations + top dense/sparse hits,
        // avoiding broad class-member fan-out that draws in unrelated AST hubs.
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.WORKFLOW, true, exactMetadataFuture, degradedCarrier, queryGraphOutcome, graphRequest);

        List<Document> results = new ArrayList<>();
        try {
            results.addAll(exactMetadataFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent metadata lookup failed in WORKFLOW strategy: {}", e.getMessage());
        }
        try {
            results.addAll(classMembersFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent class-member lookup failed in WORKFLOW strategy: {}", e.getMessage());
        }
        try {
            results.addAll(candidateFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent candidate search failed in WORKFLOW strategy: {}", e.getMessage());
        }

        List<Document> deduplicated = deduplicate(results);
        List<Document> withDegradedStatus = propagateDegradedMetadataIfPresent(deduplicated, deduplicated, degradedCarrier);
        return enrichWithParentContext(withDegradedStatus, repositoryId);
    }

    /**
     * RELATIONSHIP: CLASS + METHOD + INTERFACE with wider Top-K.
     * Focus on metadata relationships across multiple interacting symbols.
     * Executes metadata lookups and candidate search concurrently.
     */
    private List<Document> retrieveForRelationship(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                                   AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        List<String> symbols = symbolExtractor.extractAll(query);

        final boolean allowCallSiteLookup = shouldLookupCallSitesForPlan(graphRequest.plan(), graphRequest.policy());
        final Boolean callerCallSitesOverride = (retrievalConfig != null)
                ? retrievalConfig.getStoredCallSitesEnabledOverride()
                : null;
        final Boolean callerGraphOverride = (retrievalConfig != null)
                ? retrievalConfig.getStoredGraphEnabledOverride()
                : null;
        final RetrievalConfig.HeuristicRankingMode callerRankingMode = (retrievalConfig != null)
                ? retrievalConfig.getHeuristicRankingModeOverride()
                : null;
        CompletableFuture<List<Document>> callSiteFuture = allowCallSiteLookup
                ? CompletableFuture.supplyAsync(EvaluationScope.propagate(
                        () -> {
                            Boolean prevCallSitesOverride = (retrievalConfig != null)
                                    ? retrievalConfig.getStoredCallSitesEnabledOverride()
                                    : null;
                            Boolean prevGraphOverride = (retrievalConfig != null)
                                    ? retrievalConfig.getStoredGraphEnabledOverride()
                                    : null;
                            RetrievalConfig.HeuristicRankingMode prevRankingMode = (retrievalConfig != null)
                                    ? retrievalConfig.getHeuristicRankingModeOverride()
                                    : null;
                            if (retrievalConfig != null) {
                                retrievalConfig.setCallSitesEnabledOverride(callerCallSitesOverride);
                                retrievalConfig.setGraphEnabledOverride(callerGraphOverride);
                                retrievalConfig.setHeuristicRankingModeOverride(callerRankingMode);
                            }
                            try {
                                return lookupCallSiteCallerChunks(graphRequest.plan(), symbols, rawTopK, repositoryId, graphRequest.policy());
                            } finally {
                                if (retrievalConfig != null) {
                                    retrievalConfig.setCallSitesEnabledOverride(prevCallSitesOverride);
                                    retrievalConfig.setGraphEnabledOverride(prevGraphOverride);
                                    retrievalConfig.setHeuristicRankingModeOverride(prevRankingMode);
                                }
                            }
                        }),
                        retrievalExecutor
                )
                : CompletableFuture.completedFuture(List.of());

        CompletableFuture<List<Document>> metadataFuture = CompletableFuture.supplyAsync(EvaluationScope.propagate(
                () -> {
                    List<Document> metaDocs = new ArrayList<>();
                    for (String s : symbols.stream().limit(3).toList()) {
                        List<Document> exact = lookupByMetadata(s, repositoryId);
                        metaDocs.addAll(exact);
                        log.info("RELATIONSHIP strategy: symbol '{}' returned {} doc(s)", s, exact.size());
                    }
                    return metaDocs;
                }),
                retrievalExecutor
        );

        CompletableFuture<List<Document>> extraSeedsFuture = callSiteFuture
                .handle((cs, ex) -> cs != null ? cs : List.<Document>of())
                .thenCombine(
                        metadataFuture.handle((ms, ex) -> ms != null ? ms : List.<Document>of()),
                        RetrievalStrategySelector::combineSeedDocs
                );
        String[] degradedCarrier = new String[2];
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.RELATIONSHIP, true, extraSeedsFuture, degradedCarrier, queryGraphOutcome, graphRequest);

        List<Document> callSiteDocs = List.of();
        try {
            callSiteDocs = callSiteFuture.join();
        } catch (Exception e) {
            log.warn("Concurrent call-site lookup failed in RELATIONSHIP strategy: {}", e.getMessage());
        }
        List<Document> metaDocs = List.of();
        try {
            metaDocs = metadataFuture.join();
        } catch (Exception e) {
            log.warn("Concurrent metadata lookup failed in RELATIONSHIP strategy: {}", e.getMessage());
        }
        List<Document> candidates = List.of();
        try {
            candidates = candidateFuture.join();
        } catch (Exception e) {
            log.warn("Concurrent candidate search failed in RELATIONSHIP strategy: {}", e.getMessage());
        }

        List<Document> results = new ArrayList<>(callSiteDocs.size() + metaDocs.size() + candidates.size());
        if (graphRequest.policy().usesStructuredCandidatePool()) {
            if (callSiteDocs != null && !callSiteDocs.isEmpty()) {
                graphRequest.callSiteDocsCarrier().set(callSiteDocs);
            }
        } else if (callSiteDocs != null && !callSiteDocs.isEmpty()) {
            results.addAll(callSiteDocs);
        }
        results.addAll(metaDocs);
        results.addAll(candidates);

        List<Document> deduplicated = deduplicate(results);
        List<Document> withDegradedStatus = propagateDegradedMetadataIfPresent(deduplicated, deduplicated, degradedCarrier);
        return enrichWithParentContext(withDegradedStatus, repositoryId);
    }

    private boolean shouldLookupCallSitesForRelationship() {
        if (retrievalConfig == null || !retrievalConfig.isCallSitesEnabled()) {
            return false;
        }
        if (!retrievalConfig.isGraphEnabled()) {
            // In no-graph parent mode (graphEnabled == false), suppress call-site lookups across
            // DENSE, SPARSE, and HYBRID unless an ablation arm (e.g. A6) explicitly pinned
            // callSitesEnabledOverride == TRUE without enabling the graph.
            return Boolean.TRUE.equals(retrievalConfig.getCallSitesEnabledOverride());
        }
        return true;
    }

    private boolean shouldLookupCallSitesForPlan(StructuralQueryPlan plan, RetrievalConfig.EffectiveRetrievalPolicy policy) {
        if (policy != null && !policy.callSitesPermitted()) {
            return false;
        }
        if (!shouldLookupCallSitesForRelationship()) {
            return false;
        }
        if (plan == null || plan.clauses().isEmpty()) {
            return true;
        }
        boolean hasCallers = false;
        boolean hasCallees = false;
        boolean hasImplementationsOrInheritance = false;
        boolean hasWorkflow = false;
        for (StructuralQueryPlan.RelationshipClause clause : plan.clauses()) {
            switch (clause.relation()) {
                case CALLERS -> hasCallers = true;
                case CALLEES -> hasCallees = true;
                case IMPLEMENTATIONS, INHERITANCE -> hasImplementationsOrInheritance = true;
                case WORKFLOW -> hasWorkflow = true;
                default -> {}
            }
        }
        if (hasCallers) {
            return true;
        }
        if (hasCallees) {
            return false;
        }
        if (hasImplementationsOrInheritance) {
            return false;
        }
        if (hasWorkflow) {
            return false;
        }
        return plan.intent() == QueryIntent.RELATIONSHIP && plan.isUncertain();
    }

    private List<Document> lookupCallSiteCallerChunks(String query,
                                                      List<String> symbols,
                                                      int rawTopK,
                                                      String repositoryId) {
        StructuralQueryPlan plan = StructuralQueryPlanner.plan(query, QueryIntent.RELATIONSHIP);
        RetrievalConfig.EffectiveRetrievalPolicy policy = RetrievalConfig.resolveEffectivePolicy(
                retrievalConfig, plan, null, rawTopK, rawTopK);
        return lookupCallSiteCallerChunks(plan, symbols, rawTopK, repositoryId, policy);
    }

    private List<Document> lookupCallSiteCallerChunks(StructuralQueryPlan plan,
                                                      List<String> symbols,
                                                      int rawTopK,
                                                      String repositoryId,
                                                      RetrievalConfig.EffectiveRetrievalPolicy policy) {
        return EvaluationScope.timed("callSite", () -> executeLookupCallSiteCallerChunks(plan, symbols, rawTopK, repositoryId, policy));
    }

    private List<Document> executeLookupCallSiteCallerChunks(StructuralQueryPlan plan,
                                                      List<String> symbols,
                                                      int rawTopK,
                                                      String repositoryId,
                                                      RetrievalConfig.EffectiveRetrievalPolicy policy) {
        if (!shouldLookupCallSitesForPlan(plan, policy)
                || callSiteIndexStore == null
                || repositoryId == null
                || repositoryId.isBlank()) {
            return List.of();
        }
        CallSiteIndexStore.IndexInspection inspection = callSiteIndexStore.inspectRepository(repositoryId);
        if (!inspection.isReady()) {
            return List.of();
        }

        boolean hasExplicitCallersClause = plan != null && plan.clauses().stream()
                .anyMatch(c -> c.relation() == StructuralQueryPlan.Relation.CALLERS);
        String query = plan != null ? plan.query() : null;
        List<QualifiedTarget> callerTargets = hasExplicitCallersClause
                ? plan.clauses().stream().filter(c -> c.relation() == StructuralQueryPlan.Relation.CALLERS)
                        .flatMap(c -> c.anchors().stream()).distinct().toList()
                : plan != null ? plan.targets() : List.of();
        List<CallTarget> qualifiedTargets = new ArrayList<>();
        Set<String> seenDisplays = new LinkedHashSet<>();
        if (plan != null) {
            for (QualifiedTarget qt : callerTargets) {
                if (qt.owner() != null && qt.member() != null) {
                    CallTarget ct = buildCallTargetFromQualifiedTarget(qt, query);
                    if (ct != null && seenDisplays.add(ct.displayTarget())) {
                        qualifiedTargets.add(ct);
                    }
                }
            }
        }

        List<CallTarget> fallbackTargets = new ArrayList<>();
        if (plan != null) {
            for (QualifiedTarget qt : callerTargets) {
                if (qt.owner() == null && qt.member() != null) {
                    CallTarget ct = new CallTarget(
                            qt.symbol(), CallTarget.TargetKind.METHOD, null, qt.member(),
                            qt.erasedSignature(), qt.symbol());
                    if (seenDisplays.add(ct.displayTarget())) {
                        fallbackTargets.add(ct);
                    }
                } else if (hasExplicitCallersClause && qt.owner() != null && qt.member() == null) {
                    CallTarget ct = new CallTarget(
                            qt.owner(), CallTarget.TargetKind.TYPE, qt.owner(), null, null, qt.owner());
                    if (seenDisplays.add(ct.displayTarget())) {
                        fallbackTargets.add(ct);
                    }
                }
            }
        }
        if (callerTargets.isEmpty() && symbols != null) {
            for (String s : symbols) {
                try {
                    CallTarget parsed = CallTargetParser.parse(s);
                    if (parsed.kind() == CallTarget.TargetKind.TYPE && !hasExplicitCallersClause) {
                        continue;
                    }
                    if (seenDisplays.add(parsed.displayTarget())) {
                        if (parsed.kind() == CallTarget.TargetKind.QUALIFIED_METHOD
                                || (parsed.kind() == CallTarget.TargetKind.METHOD_REFERENCE && parsed.isOwnerQualified())) {
                            qualifiedTargets.add(parsed);
                        } else {
                            fallbackTargets.add(parsed);
                        }
                    }
                } catch (IllegalArgumentException ignored) {
                    // Skip non-target natural language tokens
                }
            }
        }
        if (callerTargets.isEmpty() && query != null) {
            for (String token : query.split("\\s+")) {
                String cleaned = token.replaceAll("[?.,!;:\"'`]+$", "");
                if (!cleaned.isBlank() && (cleaned.contains(".") || cleaned.contains("::") || cleaned.contains("("))) {
                    try {
                        CallTarget parsed = CallTargetParser.parse(cleaned);
                        if (parsed.kind() == CallTarget.TargetKind.TYPE && !hasExplicitCallersClause) {
                            continue;
                        }
                        if (seenDisplays.add(parsed.displayTarget())) {
                            if (parsed.kind() == CallTarget.TargetKind.QUALIFIED_METHOD
                                    || (parsed.kind() == CallTarget.TargetKind.METHOD_REFERENCE && parsed.isOwnerQualified())) {
                                qualifiedTargets.add(parsed);
                            } else {
                                fallbackTargets.add(parsed);
                            }
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Skip prose punctuation
                    }
                }
            }
        }

        if (qualifiedTargets.isEmpty() && fallbackTargets.isEmpty()) {
            return List.of();
        }
        int totalBound = qualifiedTargets.isEmpty()
                ? Math.min(Math.max(8, rawTopK / 4), 16)
                : Math.min(Math.max(rawTopK, 25), 32);
        Set<String> admittedChunkIds = new LinkedHashSet<>();
        Map<String, List<com.shravan.astra.model.calls.CallSiteEvidence>> evidenceByChunkId = new LinkedHashMap<>();

        // 1. Reserve quota for qualified targets first, distributing capacity fairly round-robin across targets
        List<CallSiteIndexStore.SearchResult> allResults = new ArrayList<>();
        if (!qualifiedTargets.isEmpty()) {
            List<CallSiteIndexStore.SearchResult> qualifiedResults = new ArrayList<>(qualifiedTargets.size());
            for (CallTarget qt : qualifiedTargets) {
                CallSiteIndexStore.SearchResult sr = callSiteIndexStore.search(repositoryId, qt, totalBound);
                if (sr.inspection().isReady() && !sr.isEmpty()) {
                    qualifiedResults.add(sr);
                }
            }
            if (!qualifiedResults.isEmpty()) {
                admitFairAcrossTargets(qualifiedResults, totalBound, admittedChunkIds, evidenceByChunkId);
                allResults.addAll(qualifiedResults);
            }
        }

        // 2. Bounded ambiguous fallback only with remaining capacity
        int remainingAfterQualified = totalBound - admittedChunkIds.size();
        if (remainingAfterQualified > 0 && !fallbackTargets.isEmpty()) {
            int fallbackQuota = !admittedChunkIds.isEmpty()
                    ? Math.min(remainingAfterQualified, Math.max(4, totalBound / 3))
                    : remainingAfterQualified;
            int fallbackStartSize = admittedChunkIds.size();
            List<CallSiteIndexStore.SearchResult> fallbackResults = new ArrayList<>();
            for (CallTarget ft : fallbackTargets) {
                if (admittedChunkIds.size() - fallbackStartSize >= fallbackQuota) {
                    break;
                }
                CallSiteIndexStore.SearchResult sr = callSiteIndexStore.search(
                        repositoryId, ft, Math.max(1, fallbackQuota));
                if (sr.inspection().isReady() && !sr.isEmpty()) {
                    fallbackResults.add(sr);
                }
            }
            if (!fallbackResults.isEmpty()) {
                admitFairAcrossTargets(
                        fallbackResults, fallbackStartSize + fallbackQuota, admittedChunkIds, evidenceByChunkId);
                allResults.addAll(fallbackResults);
            }
        }

        // Step 2: Once unique callers are bounded/admitted, collect ALL relevant evidence occurrences
        // across all searched targets for those admitted callers (including multi-target overlap beyond cap).
        if (!admittedChunkIds.isEmpty() && !allResults.isEmpty()) {
            aggregateRemainingOccurrencesForAdmittedCallers(allResults, admittedChunkIds, evidenceByChunkId);
        }

        if (admittedChunkIds.isEmpty()) {
            return List.of();
        }

        String generationAfterSearch = resolveLiveSparseGeneration(repositoryId);
        if (generationAfterSearch != null && !generationAfterSearch.equals(inspection.sparseGenerationId())) {
            return List.of();
        }
        List<String> limitedChunkIds = admittedChunkIds.stream().limit(totalBound).toList();
        List<Document> docs = new ArrayList<>();
        if (luceneStore != null) {
            docs.addAll(luceneStore.lookupByChunkIds(repositoryId, limitedChunkIds));
        }
        if (jdbcTemplate != null && docs.size() < limitedChunkIds.size()) {
            String sql = "SELECT id, content, metadata FROM " + targetTableName
                    + " WHERE (metadata->>'chunkId' = ANY (?) OR metadata->>'parentCallableId' = ANY (?))"
                    + " AND metadata->>'repositoryId' = ?";
            String[] idArray = limitedChunkIds.toArray(new String[0]);
            try {
                docs.addAll(executeQuery(sql, new Object[]{idArray, idArray, repositoryId}, RetrievalConstants.ROUTE_CALL_SITE));
            } catch (Exception e) {
                log.warn("Call-site chunkId fallback lookup failed for repo '{}': {}", repositoryId, e.getMessage());
            }
        }

        List<Document> hydrated = new ArrayList<>(docs.size());
        for (Document doc : docs) {
            if (doc == null) {
                continue;
            }
            Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata() != null ? doc.getMetadata() : Map.of());
            List<com.shravan.astra.model.calls.CallSiteEvidence> matchedEvidence =
                    collectMatchingCallSiteEvidence(doc, meta, evidenceByChunkId);
            if (!matchedEvidence.isEmpty()) {
                GraphEvidenceMerger.applyCallSiteEvidence(meta, matchedEvidence);
            } else {
                Set<String> routes = new LinkedHashSet<>(extractRoutes(meta));
                routes.add(RetrievalConstants.ROUTE_CALL_SITE);
                meta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);
            }
            hydrated.add(doc.mutate().metadata(meta).build());
        }
        String generationAfterHydration = resolveLiveSparseGeneration(repositoryId);
        if (generationAfterHydration != null && !generationAfterHydration.equals(inspection.sparseGenerationId())) return List.of();
        return deduplicate(hydrated);
    }

    private static CallTarget buildCallTargetFromQualifiedTarget(QualifiedTarget qt, String query) {
        if (qt == null || qt.owner() == null || qt.member() == null) {
            return null;
        }
        boolean isMethodRef = "<init>".equals(qt.member())
                || qt.kind() == QualifiedTarget.EntityKind.CONSTRUCTOR && query != null && query.contains("::");
        if (isMethodRef) {
            String display = qt.owner() + "::" + ("<init>".equals(qt.member()) ? "new" : qt.member());
            return new CallTarget(qt.symbol(), CallTarget.TargetKind.METHOD_REFERENCE,
                    qt.owner(), qt.member(), null, display);
        }
        String sigDisplay = qt.erasedSignature() != null
                ? (qt.erasedSignature().isEmpty() ? "(void)" : "(" + String.join(", ", qt.erasedSignature()) + ")")
                : "";
        String display = qt.owner() + "." + qt.member() + sigDisplay;
        return new CallTarget(qt.symbol(), CallTarget.TargetKind.QUALIFIED_METHOD,
                qt.owner(), qt.member(), qt.erasedSignature(), display);
    }

    private static void admitFairAcrossTargets(
            List<CallSiteIndexStore.SearchResult> searchResults,
            int totalCap,
            Set<String> admittedChunkIds,
            Map<String, List<com.shravan.astra.model.calls.CallSiteEvidence>> evidenceByChunkId) {
        List<List<com.shravan.astra.model.calls.CallSiteEvidence>> perTargetOrdered = buildPerTargetOrderedEvidence(searchResults);

        int[] cursors = new int[perTargetOrdered.size()];
        // Admit non-unresolved categories first in round-robin passes so one target cannot crowd out others
        // or let unresolved candidates fill slots ahead of verified matches from any target.
        for (boolean allowUnresolved : new boolean[]{false, true}) {
            boolean progressed;
            do {
                progressed = false;
                for (int t = 0; t < perTargetOrdered.size() && admittedChunkIds.size() < totalCap; t++) {
                    List<com.shravan.astra.model.calls.CallSiteEvidence> list = perTargetOrdered.get(t);
                    while (cursors[t] < list.size()) {
                        var ev = list.get(cursors[t]);
                        if (!allowUnresolved
                                && ev.category() == com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory.UNRESOLVED_CANDIDATE) {
                            break;
                        }
                        cursors[t]++;
                        String cid = ev.callerChunkId();
                        if (cid != null && !cid.isBlank()) {
                            boolean wasPresent = admittedChunkIds.contains(cid);
                            if (wasPresent || admittedChunkIds.size() < totalCap) {
                                admittedChunkIds.add(cid);
                                addUniqueOccurrence(evidenceByChunkId, cid, ev);
                                if (!wasPresent) {
                                    progressed = true;
                                    break;
                                }
                            }
                        }
                    }
                }
            } while (progressed && admittedChunkIds.size() < totalCap);
        }
    }

    private static List<List<com.shravan.astra.model.calls.CallSiteEvidence>> buildPerTargetOrderedEvidence(
            List<CallSiteIndexStore.SearchResult> searchResults) {
        List<List<com.shravan.astra.model.calls.CallSiteEvidence>> perTargetOrdered = new ArrayList<>(searchResults.size());
        for (CallSiteIndexStore.SearchResult sr : searchResults) {
            List<com.shravan.astra.model.calls.CallSiteEvidence> items = new ArrayList<>();
            appendCategoryEvidence(items, com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL, sr.target(), sr.confirmedCalls(), sr.inspection());
            appendCategoryEvidence(items, com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory.INTERFACE_DISPATCH, sr.target(), sr.interfaceDispatchCandidates(), sr.inspection());
            appendCategoryEvidence(items, com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory.METHOD_REFERENCE, sr.target(), sr.methodReferences(), sr.inspection());
            appendCategoryEvidence(items, com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory.SPRING_USAGE, sr.target(), sr.relatedSpringUsages(), sr.inspection());
            appendCategoryEvidence(items, com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory.UNRESOLVED_CANDIDATE, sr.target(), sr.unresolvedCandidates(), sr.inspection());
            items.sort(Comparator
                    .comparingInt((com.shravan.astra.model.calls.CallSiteEvidence e) -> EvaluationScope.mechanisms().edgeConfidenceAndCallSiteCategoryEnabled() ? e.category().rankOrder() : 0)
                    .thenComparing(e -> e.answerClassification() == com.shravan.astra.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER ? 0 : 1)
                    .thenComparingInt(com.shravan.astra.model.calls.CallSiteEvidence::callLine));
            perTargetOrdered.add(items);
        }
        return perTargetOrdered;
    }

    private static void aggregateRemainingOccurrencesForAdmittedCallers(
            List<CallSiteIndexStore.SearchResult> searchResults,
            Set<String> admittedChunkIds,
            Map<String, List<com.shravan.astra.model.calls.CallSiteEvidence>> evidenceByChunkId) {
        for (List<com.shravan.astra.model.calls.CallSiteEvidence> items : buildPerTargetOrderedEvidence(searchResults)) {
            for (var ev : items) {
                String cid = ev.callerChunkId();
                if (cid != null && admittedChunkIds.contains(cid)) {
                    addUniqueOccurrence(evidenceByChunkId, cid, ev);
                }
            }
        }
    }

    private static void addUniqueOccurrence(
            Map<String, List<com.shravan.astra.model.calls.CallSiteEvidence>> evidenceByChunkId,
            String chunkId,
            com.shravan.astra.model.calls.CallSiteEvidence ev) {
        List<com.shravan.astra.model.calls.CallSiteEvidence> list =
                evidenceByChunkId.computeIfAbsent(chunkId, k -> new ArrayList<>());
        String key = ev.occurrenceKey();
        for (var existing : list) {
            if (key.equals(existing.occurrenceKey())) {
                return;
            }
        }
        list.add(ev);
    }

    private static void appendCategoryEvidence(
            List<com.shravan.astra.model.calls.CallSiteEvidence> dest,
            com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory category,
            CallTarget target,
            List<CallSiteRecord> records, CallSiteIndexStore.IndexInspection inspection) {
        if (records == null || records.isEmpty()) {
            return;
        }
        for (CallSiteRecord rec : records) {
            if (rec != null && rec.callerChunkId() != null && !rec.callerChunkId().isBlank()
                    && (inspection == null || (Objects.equals(inspection.repositoryId(), rec.repositoryId())
                            && Objects.equals(inspection.generationId(), rec.generationId())))) {
                dest.add(com.shravan.astra.model.calls.CallSiteEvidence.fromRecord(category, target, rec,
                        inspection != null ? inspection.sparseGenerationId() : null));
            }
        }
    }

    private static List<com.shravan.astra.model.calls.CallSiteEvidence> collectMatchingCallSiteEvidence(
            Document doc,
            Map<String, Object> meta,
            Map<String, List<com.shravan.astra.model.calls.CallSiteEvidence>> evidenceByChunkId) {
        Set<String> candidateKeys = new LinkedHashSet<>();
        if (meta != null) {
            Object chunkId = meta.get("chunkId");
            if (chunkId != null && !String.valueOf(chunkId).isBlank()) {
                candidateKeys.add(String.valueOf(chunkId).trim());
            }
            Object parentCallableId = meta.get("parentCallableId");
            if (parentCallableId != null && !String.valueOf(parentCallableId).isBlank()) {
                candidateKeys.add(String.valueOf(parentCallableId).trim());
            }
        }
        if (doc.getId() != null && !doc.getId().isBlank()) {
            candidateKeys.add(doc.getId().trim());
        }
        List<com.shravan.astra.model.calls.CallSiteEvidence> out = new ArrayList<>();
        for (String key : candidateKeys) {
            List<com.shravan.astra.model.calls.CallSiteEvidence> list = evidenceByChunkId.get(key);
            if (list != null) {
                out.addAll(list);
            }
        }
        return out;
    }

    /**
     * SEARCH: Metadata-first strategy.
     * 1. Exact match on className, methodName, elementName, signature
     * 2. Signature partial match (ILIKE)
     * 3. Fetch candidates for active graph requests or when both lookups miss
     */
    private List<Document> retrieveForSearch(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                             AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        List<Document> results = new ArrayList<>();

        Optional<String> symbol = symbolExtractor.extract(query);
        if (symbol.isPresent()) {
            String sym = symbol.get();

            // 1. Exact metadata match
            List<Document> exact = lookupByMetadata(sym, repositoryId);
            results.addAll(exact);

            // 2. Signature partial match
            List<Document> sigMatches = lookupBySignature(sym, repositoryId);
            results.addAll(sigMatches);

            log.info("SEARCH strategy: symbol '{}' — exact={}, signature={}", sym, exact.size(), sigMatches.size());
        }

        // Active graph requests also need candidate expansion on exact hits.
        if (results.isEmpty() || graphRequest.activation().activation() != RetrievalConfig.GraphActivation.OFF) {
            List<Document> candidateDocs = fetchCandidates(query, rawTopK, repositoryId, strategy, QueryIntent.SEARCH, queryGraphOutcome, graphRequest);
            results.addAll(candidateDocs);
        }

        return enrichWithParentContext(deduplicate(results), repositoryId);
    }

    /**
     * DESIGN: CLASS + PACKAGE + INTERFACE. Avoids FIELD chunks.
     */
    private List<Document> retrieveForDesign(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                             AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        List<Document> results = new ArrayList<>();

        // 1. Package summaries
        results.addAll(lookupByType("PACKAGE", repositoryId));

        // 2. Interfaces (design patterns, abstractions)
        results.addAll(lookupByType("INTERFACE", repositoryId));

        // 3. Symbol lookup
        Optional<String> symbol = symbolExtractor.extract(query);
        if (symbol.isPresent()) {
            results.addAll(lookupByMetadata(symbol.get(), repositoryId));
        }

        // 4. Candidate search
        List<Document> candidateDocs = fetchCandidates(query, rawTopK, repositoryId, strategy, QueryIntent.DESIGN, queryGraphOutcome, graphRequest);
        results.addAll(candidateDocs);

        return deduplicate(results);
    }

    /**
     * UNKNOWN: Generic hybrid retrieval (metadata + candidate search).
     * Executes metadata lookup and candidate search concurrently.
     */
    private List<Document> retrieveForUnknown(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                              AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome, GraphRequest graphRequest) {
        Optional<String> symbol = symbolExtractor.extract(query);

        CompletableFuture<List<Document>> metadataFuture = CompletableFuture.supplyAsync(EvaluationScope.propagate(
                () -> {
                    List<Document> metaDocs = new ArrayList<>();
                    symbol.ifPresent(s -> {
                        List<Document> metadataResults = lookupByMetadata(s, repositoryId);
                        metaDocs.addAll(metadataResults);
                        log.info("UNKNOWN strategy: symbol '{}' metadata lookup returned {} doc(s)", s, metadataResults.size());
                    });
                    return metaDocs;
                }),
                retrievalExecutor
        );

        String[] degradedCarrier = new String[2];
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.UNKNOWN, true, metadataFuture, degradedCarrier, queryGraphOutcome, graphRequest);

        List<Document> supplementary = new ArrayList<>();
        try {
            supplementary.addAll(metadataFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent metadata lookup failed in UNKNOWN strategy: {}", e.getMessage());
        }
        List<Document> candidates = List.of();
        try {
            candidates = candidateFuture.join();
        } catch (Exception e) {
            log.warn("Concurrent candidate search failed in UNKNOWN strategy: {}", e.getMessage());
        }

        List<Document> results = new ArrayList<>(supplementary.size() + candidates.size());
        results.addAll(supplementary);
        results.addAll(candidates);

        List<Document> deduplicated = deduplicate(results);
        List<Document> withDegradedStatus = propagateDegradedMetadataIfPresent(deduplicated, deduplicated, degradedCarrier);
        return enrichWithParentContext(withDegradedStatus, repositoryId);
    }

    // ── Vector Search ─────────────────────────────────────────

    /**
     * Performs vector similarity search using cosine distance via the configured {@link VectorStore}.
     *
     * @param query        natural language query
     * @param limit        maximum number of documents to return
     * @param repositoryId target repository ID (optional, nullable)
     * @return list of similar documents
     */
    List<Document> performVectorSearch(String query, int limit, String repositoryId) {
        double threshold = (config != null)
                ? config.getSimilarityThreshold()
                : IntentRetrievalConfig.BASELINE_SIMILARITY_THRESHOLD;
        return performVectorSearch(query, limit, repositoryId, threshold);
    }

    /**
     * Performs vector similarity search with an explicit similarity threshold.
     * When {@code similarityThreshold <= 0.0}, no similarity filter is applied (unthresholded control).
     *
     * @param query               natural language query
     * @param limit               maximum number of documents to return
     * @param repositoryId        target repository ID (optional, nullable)
     * @param similarityThreshold cosine similarity cutoff threshold (<= 0.0 for unthresholded control)
     * @return list of similar documents
     */
    List<Document> performVectorSearch(String query, int limit, String repositoryId, double similarityThreshold) {
        return EvaluationScope.timed("dense", () -> executePerformVectorSearch(query, limit, repositoryId, similarityThreshold));
    }

    private List<Document> executePerformVectorSearch(String query, int limit, String repositoryId, double similarityThreshold) {
        try {
            SearchRequest.Builder builder = SearchRequest.builder()
                    .query(query)
                    .topK(limit);

            if (similarityThreshold > 0.0) {
                builder.similarityThreshold(similarityThreshold);
            }

            if (repositoryId != null && !repositoryId.isBlank()) {
                builder.filterExpression("repositoryId == '" + repositoryId + "'");
            } else {
                // Staged vectors have no repositoryId; require a live repository key before topK.
                builder.filterExpression("repositoryId != ''");
            }

            List<Document> raw = vectorStore.similaritySearch(builder.build());
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }

            List<Document> tagged = new ArrayList<>(raw.size());
            for (Document doc : raw) {
                if (doc == null) {
                    continue;
                }
                Map<String, Object> meta = new LinkedHashMap<>();
                if (doc.getMetadata() != null) {
                    meta.putAll(doc.getMetadata());
                }
                Double score = extractDenseScore(doc);
                if (score != null) {
                    meta.put(RetrievalConstants.METADATA_DENSE_SCORE, score);
                }
                Set<String> routes = new LinkedHashSet<>(extractRoutes(meta));
                routes.add(RetrievalConstants.ROUTE_VECTOR);
                meta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);

                tagged.add(doc.mutate()
                        .metadata(meta)
                        .score(score != null ? score : doc.getScore())
                        .build());
            }
            return tagged;
        } catch (Exception e) {
            log.warn("Vector similarity search failed for query '{}': {}", query, e.getMessage());
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Vector similarity search failed: " + e.getMessage(), e);
        }
    }

    // ── SQL Metadata Lookups ──────────────────────────────────

    /**
     * Looks up class or interface declaration documents matching the specified class name.
     * Restricts to type declarations (CLASS, INTERFACE, RECORD, ENUM) to prevent matching
     * all member chunks that share the enclosing class name.
     *
     * @param className    class or interface name
     * @param repositoryId target repository ID (optional, nullable)
     * @return matching class/interface documents
     */
    List<Document> lookupClassBySymbol(String className, String repositoryId) {
        try {
            boolean nestedOrQualified = className != null && (className.indexOf('.') >= 0 || className.indexOf('$') >= 0);
            String querySymbol = className;
            QualifiedTarget nestedFilter = null;
            if (nestedOrQualified) {
                String canonical = QualifiedTarget.canonicalizeOwnerSeparators(className);
                int dot = canonical.lastIndexOf('.');
                if (dot >= 0 && dot + 1 < canonical.length()) {
                    querySymbol = canonical.substring(dot + 1);
                }
                nestedFilter = QualifiedTarget.parseTargetKey(className);
            }
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' IN ('CLASS', 'INTERFACE', 'RECORD', 'ENUM') " +
                      "AND (metadata->>'className' = ? OR metadata->>'elementName' = ?) " +
                      "AND metadata->>'repositoryId' = ?";
                params = new Object[]{querySymbol, querySymbol, repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' IN ('CLASS', 'INTERFACE', 'RECORD', 'ENUM') " +
                      "AND (metadata->>'className' = ? OR metadata->>'elementName' = ?)";
                params = new Object[]{querySymbol, querySymbol};
            }

            List<Document> docs = executeQuery(sql, params);
            if (nestedFilter == null || docs.isEmpty()) {
                return docs;
            }
            QualifiedTarget target = nestedFilter;
            return docs.stream()
                    .filter(doc -> doc != null && target.matchesOwner(doc.getMetadata()))
                    .toList();
        } catch (Exception e) {
            log.error("Class lookup failed for symbol '{}': {}", className, e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * Looks up documents matching the specified symbol as a class, element, or method name.
     *
     * @param symbol       symbol name to look up
     * @param repositoryId target repository ID (optional, nullable)
     * @return matching documents
     */
    private List<Document> lookupByMetadata(String symbol, String repositoryId) {
        try {
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE ((metadata->>'className' = ? AND metadata->>'type' IN ('CLASS', 'INTERFACE', 'RECORD', 'ENUM')) " +
                      "OR metadata->>'elementName' = ? OR metadata->>'methodName' = ? OR metadata->>'elementName' LIKE ?) " +
                      "AND metadata->>'repositoryId' = ?";
                params = new Object[]{symbol, symbol, symbol, symbol + "#%", repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE (metadata->>'className' = ? AND metadata->>'type' IN ('CLASS', 'INTERFACE', 'RECORD', 'ENUM')) " +
                      "OR metadata->>'elementName' = ? OR metadata->>'methodName' = ? OR metadata->>'elementName' LIKE ?";
                params = new Object[]{symbol, symbol, symbol, symbol + "#%"};
            }

            return executeQuery(sql, params);
        } catch (Exception e) {
            log.error("Metadata lookup failed for symbol '{}': {}", symbol, e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * Looks up documents matching a method or constructor symbol name or fragment pattern.
     *
     * @param methodName   method name to look up
     * @param repositoryId target repository ID (optional, nullable)
     * @return matching method documents
     */
    private List<Document> lookupMethodBySymbol(String methodName, String repositoryId) {
        try {
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE (metadata->>'elementName' = ? OR metadata->>'methodName' = ? OR metadata->>'elementName' LIKE ?) " +
                      "AND metadata->>'repositoryId' = ?";
                params = new Object[]{methodName, methodName, methodName + "#%", repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'elementName' = ? OR metadata->>'methodName' = ? OR metadata->>'elementName' LIKE ?";
                params = new Object[]{methodName, methodName, methodName + "#%"};
            }

            return executeQuery(sql, params);
        } catch (Exception e) {
            log.error("Method lookup failed for symbol '{}': {}", methodName, e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * Looks up method or constructor members declared in the specified class.
     * Restricts to 20 candidate chunks to prevent result set explosion.
     *
     * @param className    class name
     * @param repositoryId target repository ID (optional, nullable)
     * @return member documents up to limit
     */
    List<Document> lookupClassMembers(String className, String repositoryId) {
        try {
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'className' = ? AND metadata->>'type' IN ('METHOD', 'CONSTRUCTOR') " +
                      "AND metadata->>'repositoryId' = ? LIMIT 60";
                params = new Object[]{className, repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'className' = ? AND metadata->>'type' IN ('METHOD', 'CONSTRUCTOR') LIMIT 60";
                params = new Object[]{className};
            }

            return prioritizeProductionDocs(executeQuery(sql, params), 20);
        } catch (Exception e) {
            log.warn("Member lookup failed for class '{}': {}", className, e.getMessage());
            return List.of();
        }
    }

    /**
     * Looks up documents matching a specific chunk type (e.g. CLASS, PACKAGE).
     *
     * @param type         chunk type to filter
     * @param repositoryId target repository ID (optional, nullable)
     * @return matching documents
     */
    private List<Document> lookupByType(String type, String repositoryId) {
        try {
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' = ? AND metadata->>'repositoryId' = ?";
                params = new Object[]{type, repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " WHERE metadata->>'type' = ?";
                params = new Object[]{type};
            }

            return executeQuery(sql, params);
        } catch (Exception e) {
            log.error("Type lookup failed for type '{}': {}", type, e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * Looks up top-level class documents (nesting depth 0 or null).
     *
     * @param repositoryId target repository ID (optional, nullable)
     * @return top-level class documents
     */
    private List<Document> lookupTopLevelClasses(String repositoryId) {
        try {
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' = 'CLASS' AND (metadata->>'nestingDepth' = '0' OR metadata->>'nestingDepth' IS NULL) " +
                      "AND metadata->>'repositoryId' = ?";
                params = new Object[]{repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' = 'CLASS' AND (metadata->>'nestingDepth' = '0' OR metadata->>'nestingDepth' IS NULL)";
                params = new Object[]{};
            }

            return executeQuery(sql, params);
        } catch (Exception e) {
            log.error("Top level class lookup failed: {}", e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * Looks up package summary documents matching the given package name.
     *
     * @param packageName  package name to match
     * @param repositoryId target repository ID (optional, nullable)
     * @return matching package documents
     */
    private List<Document> lookupByPackageName(String packageName, String repositoryId) {
        try {
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' = 'PACKAGE' AND metadata->>'packageName' = ? AND metadata->>'repositoryId' = ?";
                params = new Object[]{packageName, repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' = 'PACKAGE' AND metadata->>'packageName' = ?";
                params = new Object[]{packageName};
            }

            return executeQuery(sql, params);
        } catch (Exception e) {
            log.error("Package lookup failed for package '{}': {}", packageName, e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * Looks up documents with method or constructor signatures containing the given symbol.
     *
     * @param symbol       symbol substring to match in signatures
     * @param repositoryId target repository ID (optional, nullable)
     * @return matching documents
     */
    private List<Document> lookupBySignature(String symbol, String repositoryId) {
        try {
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'signature' ILIKE ? AND metadata->>'repositoryId' = ?";
                params = new Object[]{"%" + symbol + "%", repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'signature' ILIKE ?";
                params = new Object[]{"%" + symbol + "%"};
            }

            return executeQuery(sql, params);
        } catch (Exception e) {
            log.error("Signature lookup failed for symbol '{}': {}", symbol, e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * Look up parent chunks by a collection of chunk IDs in a single batch query.
     * Binds chunk IDs as a single array parameter using PostgreSQL's {@code = ANY (?)}
     * comparison to ensure prepared statement caching and avoid dynamic SQL construction.
     *
     * @param chunkIds     collection of unique parent chunk IDs
     * @param repositoryId target repository ID (optional, nullable)
     * @return retrieved parent documents
     */
    private List<Document> lookupByChunkIds(Collection<String> chunkIds, String repositoryId) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return List.of();
        }
        try {
            String sql;
            Object[] params;
            String[] idArray = chunkIds.toArray(new String[0]);

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " WHERE (metadata->>'chunkId' = ANY (?) OR metadata->>'parent_chunk_id' = ANY (?)) AND metadata->>'repositoryId' = ?";
                params = new Object[]{idArray, idArray, repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " WHERE (metadata->>'chunkId' = ANY (?) OR metadata->>'parent_chunk_id' = ANY (?))";
                params = new Object[]{idArray, idArray};
            }

            return executeQuery(sql, params, RetrievalConstants.ROUTE_PARENT);
        } catch (Exception e) {
            log.warn("ChunkIds batch lookup failed for {} chunk(s): {}", chunkIds.size(), e.getMessage());
            return List.of();
        }
    }

    /**
     * Look up a single chunk by chunk ID, delegating to the batched {@link #lookupByChunkIds(Collection, String)}.
     *
     * @param chunkId      chunk identifier
     * @param repositoryId target repository ID (optional, nullable)
     * @return retrieved documents
     */
    private List<Document> lookupByChunkId(String chunkId, String repositoryId) {
        if (chunkId == null || chunkId.isBlank()) {
            return List.of();
        }
        return lookupByChunkIds(List.of(chunkId), repositoryId);
    }

    /**
     * Executes a SQL query against {@code vector_store} and maps rows to {@link Document} instances,
     * defaulting to tagging with {@link RetrievalConstants#ROUTE_METADATA}.
     *
     * @param sql    SQL query string
     * @param params query parameters
     * @return list of documents
     */
    private List<Document> executeQuery(String sql, Object[] params) {
        return executeQuery(sql, params, RetrievalConstants.ROUTE_METADATA);
    }

    /**
     * Executes a SQL query against {@code vector_store} and maps rows to {@link Document} instances,
     * tagging with the specified retrieval route.
     *
     * @param sql    SQL query string
     * @param params query parameters
     * @param route  retrieval route tag to associate with mapped documents
     * @return list of documents
     */
    @SuppressWarnings("unchecked")
    private List<Document> executeQuery(String sql, Object[] params, String route) {
        return filterStaleRevisions(executeQueryUnfiltered(sql, params, route), extractRepoIdFromParams(params));
    }

    private List<Document> executeQuery(String sql, Object[] params, String route, Set<String> staleRemovedIds) {
        return filterStaleRevisions(executeQueryUnfiltered(sql, params, route), extractRepoIdFromParams(params), staleRemovedIds);
    }

    private List<Document> executeQueryUnfiltered(String sql, Object[] params, String route) {
        return jdbcTemplate.query(sql, params, (rs, rowNum) -> {
            String id = rs.getString("id");
            String content = rs.getString("content");
            String metadataJson = rs.getString("metadata");
            Map<String, Object> metadata = parseMetadataJson(metadataJson);
            if (route != null && !route.isBlank()) {
                Set<String> routes = new LinkedHashSet<>(extractRoutes(metadata));
                routes.add(route);
                metadata.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);
            }
            return (id != null && !id.isBlank())
                    ? new Document(id, content, metadata)
                    : new Document(content, metadata);
        });
    }

    private String extractRepoIdFromParams(Object[] params) {
        if (params == null || params.length == 0) {
            return null;
        }
        for (Object p : params) {
            if (p instanceof String s && LuceneGenerationStore.isValidRepositoryId(s)) {
                if (luceneStore != null && (luceneStore.isGenerationReady(s) || luceneStore.getCurrentGeneration(s).isPresent())) {
                    return s;
                }
            }
        }
        return null;
    }

    /**
     * Deserializes a metadata JSON string using the shared, thread-safe {@link ObjectReader}.
     * Returns an empty map on null, blank, or malformed inputs without throwing exceptions.
     *
     * @param json raw metadata JSON string
     * @return deserialized metadata map
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMetadataJson(String json) {
        if (json == null || json.isBlank()) {
            return new HashMap<>();
        }
        try {
            Map<String, Object> result = metadataReader.readValue(json);
            return (result != null) ? result : new HashMap<>();
        } catch (Exception e) {
            log.warn("Failed to parse metadata JSON: {}", e.getMessage());
            return new HashMap<>();
        }
    }

    // ── Code-Graph Enrichment & Coherence Fallback ────────────

    public void clearLastGraphOutcome() {
        lastGraphOutcome.remove();
    }

    public CodeGraphService.GraphRetrievalOutcome consumeLastGraphOutcome() {
        CodeGraphService.GraphRetrievalOutcome outcome = lastGraphOutcome.get();
        lastGraphOutcome.remove();
        return outcome;
    }

    public CodeGraphService.GraphRetrievalOutcome getLastGraphOutcome(String repositoryId) {
        return lastGraphOutcome.get();
    }

    private void triggerBestEffortGraphWarm(String repositoryId) {
        if (codeGraphService == null
                || retrievalConfig == null
                || !retrievalConfig.isGraphEnabled()
                || repositoryId == null
                || repositoryId.isBlank()) {
            return;
        }
        String cleanRepo = repositoryId.trim();
        if (isUnenrichedForActiveSparseGeneration(cleanRepo)) {
            return;
        }
        if (earlyWarmRequestedRepos.add(cleanRepo)) {
            codeGraphService.warmActiveGenerationAsync(cleanRepo);
        }
    }

    private void recordGraphOutcome(AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome,
                                    CodeGraphService.GraphRetrievalOutcome outcome) {
        if (queryGraphOutcome != null) {
            queryGraphOutcome.set(outcome);
        } else {
            lastGraphOutcome.set(outcome);
        }
    }

    private static List<Document> combineSeedDocs(List<Document> first, List<Document> second) {
        int size = (first != null ? first.size() : 0) + (second != null ? second.size() : 0);
        if (size == 0) {
            return List.of();
        }
        List<Document> combined = new ArrayList<>(size);
        if (first != null) combined.addAll(first);
        if (second != null) combined.addAll(second);
        return combined;
    }

    private static List<Document> combineSeedDocs(List<Document> extraSeeds,
                                                  List<Document> denseDocs,
                                                  List<Document> sparseDocs) {
        int size = (extraSeeds != null ? extraSeeds.size() : 0)
                + (denseDocs != null ? denseDocs.size() : 0)
                + (sparseDocs != null ? sparseDocs.size() : 0);
        if (size == 0) {
            return List.of();
        }
        List<Document> combined = new ArrayList<>(size);
        if (extraSeeds != null) combined.addAll(extraSeeds);
        if (denseDocs != null) combined.addAll(denseDocs);
        if (sparseDocs != null) combined.addAll(sparseDocs);
        return combined;
    }

    record WeightedSeedFrontier(
            List<WeightedGraphSeed> seeds,
            List<Document> frontierDocs,
            Set<String> explicitAnchorIds
    ) {
        static WeightedSeedFrontier empty() {
            return new WeightedSeedFrontier(List.of(), List.of(), Set.of());
        }
    }

    static WeightedSeedFrontier buildWeightedSeedFrontier(StructuralQueryPlan plan,
                                                          List<Document> extraSeeds,
                                                          List<Document> denseDocs,
                                                          List<Document> sparseDocs,
                                                          boolean selectiveClassOrMethod) {
        Set<String> dualChannelIds = collectDualChannelSeedIds(denseDocs, sparseDocs);
        Map<String, SeedCandidate> deduplicated = new LinkedHashMap<>();

        collectFrontierCandidates(deduplicated, extraSeeds, plan, dualChannelIds, true, denseDocs, sparseDocs);
        collectFrontierCandidates(deduplicated, denseDocs, plan, dualChannelIds, false, denseDocs, sparseDocs);
        collectFrontierCandidates(deduplicated, sparseDocs, plan, dualChannelIds, false, denseDocs, sparseDocs);

        int maxTotal = selectiveClassOrMethod ? MAX_FRONTIER_SEEDS_SELECTIVE : MAX_FRONTIER_SEEDS_DEFAULT;
        if (plan != null) {
            for (QualifiedTarget target : plan.targets()) {
                if (deduplicated.values().stream().anyMatch(c -> target.symbol().equals(c.seed().targetKey()))) continue;
                double weight = WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK.baseWeight();
                if (target.owner() == null && target.member() != null) {
                    int count = plan.declarationCounts().getOrDefault(target.member(), 1);
                    if (count > 3) weight = Math.max(0.40, weight / (1.0 + 0.15 * Math.log(count)));
                }
                var seed = new WeightedGraphSeed(
                        "sym:" + target.symbol(), null, target.symbol(), target.symbol(), target.owner(),
                        WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK,
                        weight, target.owner() != null || plan.targets().size() == 1);
                deduplicated.put(seed.seedKey(), new SeedCandidate(seed, null, false, false));
            }
        }
        List<SeedCandidate> selected = allocateBoundedFrontier(deduplicated, plan, maxTotal);

        List<WeightedGraphSeed> weightedSeeds = new ArrayList<>(selected.size());
        List<Document> frontierDocs = new ArrayList<>(selected.size());
        Set<String> anchorIds = new LinkedHashSet<>();

        for (SeedCandidate sc : selected) {
            var seed = sc.seed();
            weightedSeeds.add(EvaluationScope.mechanisms().weightedSeedsEnabled() ? seed :
                    new WeightedGraphSeed(seed.seedKey(), seed.nodeId(), seed.symbol(),
                            seed.targetKey(), seed.ownerKey(), seed.origin(), 1.0, seed.explicitQueryAnchor()));
            if (sc.doc() != null) {
                frontierDocs.add(sc.doc());
            }
            if (sc.seed().explicitQueryAnchor() && sc.seed().nodeId() != null) {
                anchorIds.add(sc.seed().nodeId());
            }
        }

        return new WeightedSeedFrontier(List.copyOf(weightedSeeds), List.copyOf(frontierDocs), Set.copyOf(anchorIds));
    }

    private record SeedCandidate(
            WeightedGraphSeed seed,
            Document doc,
            boolean supplementaryCallSite,
            boolean supplementaryMetadata
    ) {}

    private static void collectFrontierCandidates(Map<String, SeedCandidate> dest,
                                                  List<Document> source,
                                                  StructuralQueryPlan plan,
                                                  Set<String> dualChannelIds,
                                                  boolean supplementary,
                                                  List<Document> denseDocs,
                                                  List<Document> sparseDocs) {
        if (source == null || source.isEmpty()) {
            return;
        }
        int rank = 0;
        for (Document doc : source) {
            rank++;
            if (doc == null || isFieldChunk(doc) || isTestDocumentPath(doc)) {
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            Set<String> routes = extractRoutes(meta);

            // Never seed from unresolved call sites when not independently backed by text/metadata/qualified routes
            boolean unresolvedCallSiteOnly = meta != null
                    && Boolean.TRUE.equals(meta.get(RetrievalConstants.METADATA_CALL_SITE_UNRESOLVED_ONLY));
            boolean hasNonCallSiteSupport = routes.contains(RetrievalConstants.ROUTE_VECTOR)
                    || routes.contains(RetrievalConstants.ROUTE_SPARSE)
                    || routes.contains(RetrievalConstants.ROUTE_METADATA);
            if (unresolvedCallSiteOnly && !hasNonCallSiteSupport) {
                continue;
            }

            String id = (doc.getId() != null && !doc.getId().isBlank()) ? doc.getId().trim() : null;
            if (id == null) {
                continue;
            }

            QualifiedTarget matchedTarget = findBestMatchingPlanTarget(meta, plan);
            boolean exactQualifiedMatch = matchedTarget != null
                    && matchedTarget.owner() != null
                    && matchedTarget.matchesOwner(meta)
                    && (matchedTarget.member() == null
                            ? isTypeDeclarationMeta(meta)
                            : matchedTarget.matchesMember(meta));
            boolean dualConsensus = dualChannelIds.contains(id);
            boolean verifiedCallSite = !unresolvedCallSiteOnly
                    && GraphEvidenceMerger.extractCallSiteEvidence(meta).stream().anyMatch(ev -> ev.resolved() && ev.verified()
                            && ev.answerClassification() == com.shravan.astra.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER);
            boolean metadataSupplement = routes.contains(RetrievalConstants.ROUTE_METADATA);

            WeightedGraphSeed.SeedOrigin origin;
            double weight;
            if (exactQualifiedMatch) {
                origin = WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION;
                weight = origin.baseWeight();
            } else if (dualConsensus) {
                origin = WeightedGraphSeed.SeedOrigin.DENSE_SPARSE_CONSENSUS;
                weight = Math.max(0.86, origin.baseWeight() - Math.min(0.05, (rank - 1) * 0.005));
            } else if (verifiedCallSite && (!supplementary || !hasNonCallSiteSupport)) {
                origin = WeightedGraphSeed.SeedOrigin.VERIFIED_CALL_SITE;
                boolean directAns = meta != null && Boolean.TRUE.equals(meta.get(RetrievalConstants.METADATA_CALL_SITE_DIRECT_ANSWER));
                weight = directAns ? origin.baseWeight() : 0.76;
            } else if (metadataSupplement && supplementary) {
                origin = WeightedGraphSeed.SeedOrigin.SUPPLEMENTARY_METADATA;
                weight = origin.baseWeight();
            } else {
                origin = WeightedGraphSeed.SeedOrigin.SINGLE_BRANCH_TEXT_MATCH;
                weight = Math.max(0.54, origin.baseWeight() - Math.min(0.16, (rank - 1) * 0.015));
            }

            // Attenuate ambiguous unqualified generic matches when frequency counts show broad overloading
            if (!exactQualifiedMatch && matchedTarget != null && matchedTarget.owner() == null
                    && matchedTarget.member() != null && plan != null) {
                Integer declCount = plan.declarationCounts().get(matchedTarget.member());
                if (declCount != null && declCount > 3) {
                    weight = Math.max(0.42, weight / (1.0 + 0.15 * Math.log(declCount)));
                }
            }

            String className = meta != null && meta.get("className") != null
                    ? String.valueOf(meta.get("className")).trim() : null;
            String ownerKey = (matchedTarget != null && matchedTarget.owner() != null)
                    ? matchedTarget.owner()
                    : (className != null && !className.isBlank() ? className : null);
            String targetKey = matchedTarget != null ? matchedTarget.symbol() : null;
            boolean explicitAnchor = matchedTarget != null && (matchedTarget.owner() != null
                    || (isTypeDeclarationMeta(meta) && plan != null && plan.targets().stream()
                            .anyMatch(t -> t.owner() != null && t.matchesOwner(meta))));

            var seed = new WeightedGraphSeed(
                    id, id, className, targetKey, ownerKey, origin, weight, explicitAnchor);
            SeedCandidate cand = new SeedCandidate(
                    seed,
                    doc,
                    verifiedCallSite && !hasNonCallSiteSupport,
                    metadataSupplement && supplementary && !exactQualifiedMatch);
            dest.merge(id, cand, RetrievalStrategySelector::pickBetterSeedCandidate);
        }
    }

    private static SeedCandidate pickBetterSeedCandidate(SeedCandidate a, SeedCandidate b) {
        int rankCmp = Integer.compare(a.seed().origin().rankOrder(), b.seed().origin().rankOrder());
        if (rankCmp != 0) {
            SeedCandidate winner = rankCmp < 0 ? a : b;
            return mergeAnchorFlag(winner, a.seed().explicitQueryAnchor() || b.seed().explicitQueryAnchor());
        }
        int weightCmp = Double.compare(b.seed().weight(), a.seed().weight());
        if (weightCmp != 0) {
            SeedCandidate winner = weightCmp < 0 ? a : b;
            return mergeAnchorFlag(winner, a.seed().explicitQueryAnchor() || b.seed().explicitQueryAnchor());
        }
        return a;
    }

    private static SeedCandidate mergeAnchorFlag(SeedCandidate cand, boolean anchor) {
        if (cand.seed().explicitQueryAnchor() == anchor) {
            return cand;
        }
        var oldSeed = cand.seed();
        var updatedSeed = new WeightedGraphSeed(
                oldSeed.seedKey(), oldSeed.nodeId(), oldSeed.symbol(), oldSeed.targetKey(),
                oldSeed.ownerKey(), oldSeed.origin(), oldSeed.weight(), anchor);
        return new SeedCandidate(updatedSeed, cand.doc(), cand.supplementaryCallSite(), cand.supplementaryMetadata());
    }

    private static List<SeedCandidate> allocateBoundedFrontier(Map<String, SeedCandidate> deduplicated,
                                                               StructuralQueryPlan plan,
                                                               int maxTotal) {
        if (deduplicated.isEmpty() || maxTotal <= 0) {
            return List.of();
        }
        Comparator<SeedCandidate> order = Comparator
                .comparingDouble((SeedCandidate c) -> c.seed().weight()).reversed()
                .thenComparingInt(c -> c.seed().origin().rankOrder())
                .thenComparing(c -> c.seed().seedKey());
        List<SeedCandidate> sorted = new ArrayList<>(deduplicated.values());
        sorted.sort(order);

        List<SeedCandidate> selected = new ArrayList<>(Math.min(maxTotal, sorted.size()));
        Set<String> pickedIds = new HashSet<>();
        Map<String, Integer> perTarget = new HashMap<>();
        Map<String, Integer> perOwner = new HashMap<>();
        int callSiteCount = 0;
        int metadataCount = 0;

        // Pass 1: Ensure every resolved plan target gets at least one strongest seed slot first
        if (plan != null && !plan.targets().isEmpty()) {
            for (QualifiedTarget target : plan.targets()) {
                if (selected.size() >= maxTotal) {
                    break;
                }
                for (SeedCandidate cand : sorted) {
                    if (pickedIds.contains(cand.seed().seedKey())) {
                        continue;
                    }
                    if (!target.symbol().equals(cand.seed().targetKey())) {
                        continue;
                    }
                    if (cand.supplementaryCallSite() && callSiteCount >= MAX_SUPPLEMENTARY_ORIGIN_SEEDS) {
                        continue;
                    }
                    if (cand.supplementaryMetadata() && metadataCount >= MAX_SUPPLEMENTARY_ORIGIN_SEEDS) {
                        continue;
                    }
                    String tKey = cand.seed().targetKey();
                    if (tKey != null && perTarget.getOrDefault(tKey, 0) >= MAX_FRONTIER_SEEDS_PER_TARGET) {
                        continue;
                    }
                    String oKey = cand.seed().ownerKey();
                    if (oKey != null && perOwner.getOrDefault(oKey, 0) >= MAX_FRONTIER_SEEDS_PER_OWNER) {
                        continue;
                    }
                    selected.add(cand);
                    pickedIds.add(cand.seed().seedKey());
                    if (cand.supplementaryCallSite()) callSiteCount++;
                    if (cand.supplementaryMetadata()) metadataCount++;
                    if (tKey != null) perTarget.merge(tKey, 1, Integer::sum);
                    if (oKey != null) perOwner.merge(oKey, 1, Integer::sum);
                    break;
                }
            }
        }

        // Pass 2: Fill remaining capacity strictly by weight with deterministic tie-breaking and per-origin/target/owner caps
        for (SeedCandidate cand : sorted) {
            if (selected.size() >= maxTotal) {
                break;
            }
            if (pickedIds.contains(cand.seed().seedKey())) {
                continue;
            }
            if (cand.supplementaryCallSite() && callSiteCount >= MAX_SUPPLEMENTARY_ORIGIN_SEEDS) {
                continue;
            }
            if (cand.supplementaryMetadata() && metadataCount >= MAX_SUPPLEMENTARY_ORIGIN_SEEDS) {
                continue;
            }
            String tKey = cand.seed().targetKey();
            if (tKey != null && perTarget.getOrDefault(tKey, 0) >= MAX_FRONTIER_SEEDS_PER_TARGET) {
                continue;
            }
            String oKey = cand.seed().ownerKey();
            if (oKey != null && perOwner.getOrDefault(oKey, 0) >= MAX_FRONTIER_SEEDS_PER_OWNER) {
                continue;
            }
            selected.add(cand);
            pickedIds.add(cand.seed().seedKey());
            if (cand.supplementaryCallSite()) callSiteCount++;
            if (cand.supplementaryMetadata()) metadataCount++;
            if (tKey != null) perTarget.merge(tKey, 1, Integer::sum);
            if (oKey != null) perOwner.merge(oKey, 1, Integer::sum);
        }
        return selected;
    }

    private static QualifiedTarget findBestMatchingPlanTarget(Map<String, Object> meta, StructuralQueryPlan plan) {
        if (meta == null || plan == null || plan.targets().isEmpty()) {
            return null;
        }
        for (QualifiedTarget qt : plan.targets()) {
            if (qt.owner() != null && qt.member() != null
                    && qt.matchesOwner(meta) && qt.matchesMember(meta) && qt.matchesSignature(meta)) {
                return qt;
            }
        }
        for (QualifiedTarget qt : plan.targets()) {
            if (qt.owner() != null && qt.member() == null && qt.matchesOwner(meta) && isTypeDeclarationMeta(meta)) {
                return qt;
            }
            if (qt.owner() == null && qt.member() != null && qt.matchesMember(meta) && qt.matchesSignature(meta)) {
                return qt;
            }
        }
        return null;
    }

    private static boolean isTypeDeclarationMeta(Map<String, Object> meta) {
        if (meta == null || meta.get("type") == null) {
            return false;
        }
        String t = String.valueOf(meta.get("type")).trim().toUpperCase(Locale.ROOT);
        return "CLASS".equals(t) || "INTERFACE".equals(t) || "ENUM".equals(t)
                || "RECORD".equals(t) || "ANNOTATION".equals(t);
    }

    private static List<Document> combineGraphSeeds(QueryIntent intent,
                                                    List<Document> extraSeeds,
                                                    List<Document> denseDocs,
                                                    List<Document> sparseDocs) {
        int branchLimit = (intent == QueryIntent.WORKFLOW)
                ? WORKFLOW_BRANCH_SEED_LIMIT
                : NON_WORKFLOW_BRANCH_SEED_LIMIT;
        Set<String> dualChannelIds = collectDualChannelSeedIds(denseDocs, sparseDocs);
        List<Document> highSignal = new ArrayList<>();
        appendFilteredSeeds(highSignal, extraSeeds, Integer.MAX_VALUE, Set.of());
        appendFilteredSeeds(highSignal, denseDocs, branchLimit, dualChannelIds);
        appendFilteredSeeds(highSignal, sparseDocs, branchLimit, dualChannelIds);
        return highSignal;
    }

    private static Set<String> collectDualChannelSeedIds(List<Document> denseDocs, List<Document> sparseDocs) {
        if (denseDocs == null || denseDocs.isEmpty() || sparseDocs == null || sparseDocs.isEmpty()) {
            return Set.of();
        }
        Set<String> denseIds = new HashSet<>();
        for (Document doc : denseDocs) {
            if (doc != null && doc.getId() != null && !doc.getId().isBlank()) {
                denseIds.add(doc.getId().trim());
            }
        }
        if (denseIds.isEmpty()) {
            return Set.of();
        }
        Set<String> dualIds = new HashSet<>();
        for (Document doc : sparseDocs) {
            if (doc != null && doc.getId() != null && !doc.getId().isBlank()) {
                String id = doc.getId().trim();
                if (denseIds.contains(id)) {
                    dualIds.add(id);
                }
            }
        }
        return dualIds.isEmpty() ? Set.of() : dualIds;
    }

    private static void appendFilteredSeeds(List<Document> dest,
                                            List<Document> source,
                                            int limit,
                                            Set<String> priorityIds) {
        if (source == null || source.isEmpty() || limit <= 0) {
            return;
        }
        List<Document> eligible = new ArrayList<>();
        for (Document doc : source) {
            if (doc == null || isFieldChunk(doc) || isTestDocumentPath(doc)) {
                continue;
            }
            eligible.add(doc);
        }
        if (eligible.isEmpty()) {
            return;
        }
        int added = 0;
        if (priorityIds != null && !priorityIds.isEmpty()) {
            for (Document doc : eligible) {
                String id = doc.getId() != null ? doc.getId().trim() : null;
                if (id != null && priorityIds.contains(id)) {
                    dest.add(doc);
                    added++;
                    if (added >= limit) {
                        return;
                    }
                }
            }
            for (Document doc : eligible) {
                String id = doc.getId() != null ? doc.getId().trim() : null;
                if (id == null || !priorityIds.contains(id)) {
                    dest.add(doc);
                    added++;
                    if (added >= limit) {
                        return;
                    }
                }
            }
            return;
        }
        for (Document doc : eligible) {
            dest.add(doc);
            added++;
            if (added >= limit) {
                break;
            }
        }
    }

    private static boolean isTestDocumentPath(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Object rawPath = doc.getMetadata().get("filePath");
        if (rawPath == null) {
            return false;
        }
        String norm = String.valueOf(rawPath).toLowerCase(Locale.ROOT).replace('\\', '/');
        return norm.contains("src/test/")
                || norm.contains("/test/")
                || norm.contains("test_sourcecode")
                || norm.contains("-testing/");
    }

    private static boolean isFieldChunk(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Object type = doc.getMetadata().get("type");
        return type != null && "FIELD".equalsIgnoreCase(String.valueOf(type).trim());
    }

    static boolean shouldActivateSelectiveClassOrMethodGraph(String query,
                                                             QueryIntent intent,
                                                             List<Document> seedDocs,
                                                             List<String> querySymbols) {
        if (intent != QueryIntent.CLASS && intent != QueryIntent.METHOD) {
            return false;
        }
        StructuralQueryPlan plan = StructuralQueryPlanner.plan(query, intent);
        if (plan.supportsSelectiveExpansion()) {
            return true;
        }
        if (plan.isUncertain() || StructuralQueryPlanner.isPureDefinitionOrLocation(query)) {
            return false;
        }
        return seedsInterfaceOrAbstractType(seedDocs, querySymbols)
                && hasExplicitQueryTypeMention(query, seedDocs, querySymbols);
    }

    GraphTraversalOptions buildGraphTraversalOptions(StructuralQueryPlan plan,
                                                     QueryIntent intent,
                                                     int maxCandidatesOverride,
                                                     EdgeTraversalProfile profile,
                                                     EdgeTraversalProfile.TraversalRelationPolicy relationPolicy,
                                                     WeightedSeedFrontier frontier,
                                                     boolean selectiveClassOrMethod) {
        int configuredMaxCandidates = retrievalConfig.getGraphMaxCandidates();
        int configuredMaxVisited = retrievalConfig.getGraphMaxVisitedNodes();
        int maxCand = maxCandidatesOverride > 0
                ? Math.min(maxCandidatesOverride, configuredMaxCandidates)
                : configuredMaxCandidates;
        boolean promotedWorkflowOnly = plan != null && plan.hasConfidentBoundStructuralClause() && plan.isWorkflowOnly();
        boolean promotedRelationship = plan != null && plan.hasConfidentBoundStructuralClause() && !promotedWorkflowOnly;
        if (selectiveClassOrMethod) {
            maxCand = Math.min(maxCand, SELECTIVE_CLASS_METHOD_MAX_CANDIDATES);
        } else if (promotedWorkflowOnly) {
            maxCand = Math.min(maxCand, WORKFLOW_GRAPH_CANDIDATE_CAP);
        } else if (promotedRelationship) {
            maxCand = Math.min(maxCand, RELATIONSHIP_GRAPH_CANDIDATE_CAP);
        } else if (intent == QueryIntent.WORKFLOW) {
            maxCand = Math.min(maxCand, WORKFLOW_GRAPH_CANDIDATE_CAP);
        } else if (intent == QueryIntent.RELATIONSHIP) {
            maxCand = Math.min(maxCand, RELATIONSHIP_GRAPH_CANDIDATE_CAP);
        }
        maxCand = Math.min(maxCand, configuredMaxVisited);
        int rawMaxHops = selectiveClassOrMethod
                ? SELECTIVE_CLASS_METHOD_MAX_HOPS
                : Math.min(CodeGraphService.MAX_QUERY_TRAVERSAL_HOPS, retrievalConfig.getGraphMaxHops());
        int maxHops = Math.max(1, rawMaxHops);
        int maxTier = selectiveClassOrMethod
                ? Math.min(retrievalConfig.getGraphMaxTier(), SELECTIVE_CLASS_METHOD_MAX_TIER)
                : (promotedRelationship
                        ? retrievalConfig.getGraphMaxTier()
                        : ((promotedWorkflowOnly || intent == QueryIntent.WORKFLOW)
                                ? Math.min(retrievalConfig.getGraphMaxTier(), WORKFLOW_GRAPH_MAX_TIER)
                                : retrievalConfig.getGraphMaxTier()));
        var trace = EvaluationScope.trace();
        if (EvaluationScope.current() != null) {
            if (EvaluationScope.current().options.fixedTraversal()) {
                maxHops = retrievalConfig.getGraphMaxHops();
                maxTier = retrievalConfig.getGraphMaxTier();
            }
            if (trace != null) {
                trace.traversalCandidateLimit = maxCand;
                trace.traversalVisitLimit = configuredMaxVisited;
                trace.hops = maxHops;
                trace.tier = maxTier;
            }
        }
        return new GraphTraversalOptions(
                maxHops,
                retrievalConfig.getGraphHopDecay(),
                retrievalConfig.getGraphMinScoreThreshold(),
                maxTier,
                retrievalConfig.getGraphMaxFanoutPerNode(),
                configuredMaxVisited,
                maxCand,
                profile,
                relationPolicy,
                frontier != null ? frontier.seeds() : List.of(),
                frontier != null ? frontier.explicitAnchorIds() : Set.of(),
                extractQueryRelevanceTokens(plan != null ? plan.query() : null)
        );
    }

    private static List<String> extractQueryRelevanceTokens(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Set<String> tokens = new LinkedHashSet<>();
        for (String raw : query.split("[^A-Za-z0-9_]+")) {
            if (raw.length() < 3) {
                continue;
            }
            for (String sub : raw.split("(?<=[a-z0-9])(?=[A-Z])|_+")) {
                if (sub.length() >= 3) {
                    tokens.add(sub.toLowerCase(Locale.ROOT));
                }
            }
            tokens.add(raw.toLowerCase(Locale.ROOT));
            if (tokens.size() >= 32) {
                break;
            }
        }
        return List.copyOf(tokens);
    }

    private List<Document> fetchGraphCandidates(StructuralQueryPlan plan,
                                                QueryIntent intent,
                                                WeightedSeedFrontier frontier,
                                                String repositoryId,
                                                int maxGraphDocs,
                                                boolean selectiveClassOrMethod,
                                                AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        if (codeGraphService == null
                || repositoryId == null
                || repositoryId.isBlank()) {
            return List.of();
        }
        if (isUnenrichedForActiveSparseGeneration(repositoryId)) {
            CodeGraphService.GraphRetrievalOutcome unenriched = new CodeGraphService.GraphRetrievalOutcome(
                    GraphCoherenceResult.skippedUnenriched(
                            "Code graph skipped: structural enrichment has not been built for repository '"
                                    + repositoryId + "' (status=ABSENT)"),
                    List.of(),
                    List.of());
            recordGraphOutcome(queryGraphOutcome, unenriched);
            log.debug("[CODE-GRAPH SKIP] Repository '{}' is unenriched (ABSENT); serving 2-list HYBRID RRF", repositoryId);
            return List.of();
        }
        List<Document> seedDocs = frontier != null ? frontier.frontierDocs() : List.of();
        List<String> seedNodeIds = extractSeedIds(seedDocs);
        List<String> querySymbols = (symbolExtractor != null && plan.query() != null)
                ? symbolExtractor.extractAll(plan.query())
                : List.of();
        EdgeTraversalProfile profile = EdgeTraversalProfile.resolve(
                plan, seedsInterfaceOrAbstractType(seedDocs, querySymbols));
        EdgeTraversalProfile.TraversalRelationPolicy relationPolicy =
                EdgeTraversalProfile.resolveRelationPolicy(plan);

        GraphTraversalOptions options = buildGraphTraversalOptions(plan, intent, maxGraphDocs, profile, relationPolicy,
                frontier, selectiveClassOrMethod);
        CodeGraphService.GraphRetrievalOutcome outcome = expandPlanRelations(
                plan, repositoryId, seedNodeIds, querySymbols, options);
        if (outcome == null) {
            return List.of();
        }
        recordGraphOutcome(queryGraphOutcome, outcome);

        if (!outcome.isUsable()) {
            String status = outcome.coherence() != null ? outcome.coherence().status() : "UNAVAILABLE";
            String reason = outcome.coherence() != null ? outcome.coherence().reason() : "Unknown reason";
            if ("UNAVAILABLE".equals(status) && hasLiveSparseGeneration(repositoryId)
                    && hasAbsentOrMissingEnrichmentState(repositoryId)) {
                CodeGraphService.GraphRetrievalOutcome unenriched = new CodeGraphService.GraphRetrievalOutcome(
                        GraphCoherenceResult.skippedUnenriched(
                                "Code graph skipped: structural enrichment has not been built for repository '"
                                        + repositoryId + "'"),
                        List.of(),
                        List.of());
                recordGraphOutcome(queryGraphOutcome, unenriched);
                log.debug("[CODE-GRAPH SKIP] Repository '{}' has live Stage 1 index without Stage 2 graph; serving 2-list HYBRID RRF",
                        repositoryId);
                return List.of();
            }
            if ("INCOHERENT".equals(status) || "GENERATION_MISMATCH".equals(status) || "FAILED".equals(status)) {
                log.warn("[CODE-GRAPH FALLBACK] Repository '{}' cannot supply coherent graph ({}): {}; serving existing retrieval path",
                        repositoryId, status, reason);
            } else {
                log.debug("[CODE-GRAPH SKIP] Repository '{}' has no active graph ({}): {}; serving existing retrieval path",
                        repositoryId, status, reason);
            }
            return List.of();
        }
        List<GraphTraversalHit> hits = outcome.hits();
        if (hits.isEmpty() && !outcome.neighborNodeIds().isEmpty()) {
            // Backward compatibility with mocked CodeGraphService returning 2-arg GraphRetrievalOutcome
            List<GraphTraversalHit> synth = new ArrayList<>(outcome.neighborNodeIds().size());
            int idx = 0;
            for (String nid : outcome.neighborNodeIds()) {
                synth.add(new GraphTraversalHit(nid, Math.max(0.1, 1.0 - idx * 0.05), 1, null, List.of()));
                idx++;
            }
            hits = synth;
        }
        String genId = outcome.coherence() != null ? outcome.coherence().activeGenerationId() : null;
        String expGenId = outcome.coherence() != null ? outcome.coherence().expectedGenerationId() : null;
        var trace = EvaluationScope.trace();
        if (trace != null) {
            trace.hits.addAll(hits);
            trace.sampleHeap();
        }
        List<Document> hydrated = hydrateGraphHits(repositoryId, genId, expGenId, hits, Set.of(), queryGraphOutcome);

        if (queryGraphOutcome != null && queryGraphOutcome.get() != null && !queryGraphOutcome.get().isUsable()) {
            return List.of();
        }
        if (trace != null) trace.hydrated.addAll(hydrated);
        return hydrated;
    }

    /**
     * Split the existing candidate and visited-node budgets across distinct requested
     * traversal policies. Each expansion retains its own direction throughout the path.
     */
    private CodeGraphService.GraphRetrievalOutcome expandPlanRelations(StructuralQueryPlan plan, String repositoryId,
            List<String> seedNodeIds, List<String> querySymbols, GraphTraversalOptions options) {
        return EvaluationScope.timed("graphTraversal", () -> executeExpandPlanRelations(plan, repositoryId, seedNodeIds, querySymbols, options));
    }

    /**
     * Expands distinct high-confidence relation policies within the existing total candidate and
     * visited-node budgets. Unused candidate capacity (and visited capacity when a clause yields
     * no hits) is reallocated to remaining clauses, and results are merged deterministically in
     * round-robin clause-balanced order capped at {@code options.maxCandidates()}.
     */
    CodeGraphService.GraphRetrievalOutcome executeExpandPlanRelations(StructuralQueryPlan plan, String repositoryId,
            List<String> seedNodeIds, List<String> querySymbols, GraphTraversalOptions options) {
        List<EdgeTraversalProfile.TraversalRelationPolicy> policies = plan.clauses().stream()
                .filter(c -> c.confidence() >= 0.8)
                .map(c -> EdgeTraversalProfile.resolveRelationPolicy(plan, c))
                .filter(p -> p != EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT)
                .distinct().limit(Math.min(options.maxCandidates(), options.maxVisitedNodes())).toList();
        if (policies.size() <= 1) {
            GraphTraversalOptions single = policies.isEmpty() ? options : options.withRelationPolicy(policies.getFirst());
            return codeGraphService.expandConnectedNodes(repositoryId, seedNodeIds, querySymbols, single);
        }
        GraphCoherenceResult coherence = null;
        int count = policies.size();
        int remainingCandidates = options.maxCandidates();
        int remainingVisited = options.maxVisitedNodes();
        List<List<GraphTraversalHit>> hitsByClause = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int remainingPolicies = count - i;
            if (remainingCandidates <= 0 || remainingVisited <= 0) {
                break;
            }
            var policy = policies.get(i);
            int candidates = remainingCandidates / remainingPolicies + (remainingCandidates % remainingPolicies > 0 ? 1 : 0);
            int visited = remainingVisited / remainingPolicies + (remainingVisited % remainingPolicies > 0 ? 1 : 0);
            List<QualifiedTarget> anchors = plan.clauses().stream()
                    .filter(c -> EdgeTraversalProfile.resolveRelationPolicy(plan, c) == policy)
                    .flatMap(c -> c.anchors().stream()).distinct().toList();
            Set<String> anchorKeys = anchors.stream().map(QualifiedTarget::symbol).collect(java.util.stream.Collectors.toSet());
            var boundSeeds = options.weightedSeeds().stream()
                    .filter(seed -> seed.targetKey() != null && anchorKeys.contains(seed.targetKey())).toList();
            if (boundSeeds.isEmpty() && !anchors.isEmpty()) {
                boundSeeds = anchors.stream().limit(Math.max(1, Math.min(MAX_FRONTIER_SEEDS_DEFAULT, options.weightedSeeds().size())))
                        .map(anchor -> new WeightedGraphSeed(
                                "sym:" + anchor.symbol(), null, anchor.symbol(), anchor.symbol(), anchor.owner(),
                                WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK,
                                EvaluationScope.mechanisms().weightedSeedsEnabled()
                                        ? WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK.baseWeight() : 1.0,
                                anchor.owner() != null)).toList();
            }
            List<String> boundIds = boundSeeds.stream().map(WeightedGraphSeed::nodeId)
                    .filter(Objects::nonNull).distinct().toList();
            Set<String> boundAnchorIds = new HashSet<>(options.explicitAnchorIds());
            boundAnchorIds.retainAll(boundIds);
            Set<String> boundSymbols = new LinkedHashSet<>();
            for (QualifiedTarget anchor : anchors) {
                if (anchor.member() != null) boundSymbols.add(anchor.member());
                if (anchor.owner() != null) boundSymbols.add(anchor.owner());
            }
            boolean unboundRelation = anchors.isEmpty();
            GraphTraversalOptions bounded = new GraphTraversalOptions(options.maxHops(), options.hopDecay(),
                    options.minScoreThreshold(), options.maxTier(), options.maxFanoutPerNode(), visited, candidates,
                    options.profile(), policy, unboundRelation ? options.weightedSeeds() : boundSeeds,
                    unboundRelation ? options.explicitAnchorIds() : boundAnchorIds, options.queryTokens());
            var result = codeGraphService.expandConnectedNodes(repositoryId,
                    unboundRelation ? seedNodeIds : boundIds,
                    unboundRelation ? querySymbols : List.copyOf(boundSymbols), bounded);
            if (result == null || !result.isUsable()) return result;
            if (coherence != null && !Objects.equals(coherence.activeGenerationId(), result.coherence().activeGenerationId())) {
                return new CodeGraphService.GraphRetrievalOutcome(GraphCoherenceResult.mismatch(
                        coherence.activeGenerationId(), result.coherence().activeGenerationId(),
                        "Graph generation changed during relation expansion"), List.of(), List.of());
            }
            coherence = result.coherence();
            List<GraphTraversalHit> clauseHits = result.hits();
            hitsByClause.add(clauseHits);
            int usedCandidates = Math.max(clauseHits.size(), result.neighborNodeIds().size());
            remainingCandidates = Math.max(0, remainingCandidates - usedCandidates);
            if (usedCandidates > 0) {
                remainingVisited = Math.max(0, remainingVisited - visited);
            }
        }
        // Round-robin clause-balanced merge so an earlier clause cannot monopolize downstream slots.
        Map<String, GraphTraversalHit> combinedHits = new LinkedHashMap<>();
        int maxLen = hitsByClause.stream().mapToInt(List::size).max().orElse(0);
        for (int round = 0; round < maxLen; round++) {
            for (List<GraphTraversalHit> clauseHits : hitsByClause) {
                if (round >= clauseHits.size()) {
                    continue;
                }
                GraphTraversalHit hit = clauseHits.get(round);
                if (!combinedHits.containsKey(hit.nodeId()) && combinedHits.size() >= options.maxCandidates()) {
                    continue;
                }
                combinedHits.merge(hit.nodeId(), hit, (left, right) -> {
                    GraphTraversalHit best = left.score() >= right.score() ? left : right;
                    List<GraphPath> paths = GraphEvidenceMerger.mergePaths(left.paths(), right.paths());
                    return new GraphTraversalHit(best.nodeId(), best.score(), best.hops(), best.node(), best.triplets(),
                            paths, Math.max(left.pathConfidence(), right.pathConfidence()), best.edgeTier(),
                            best.generationId());
                });
            }
        }
        return new CodeGraphService.GraphRetrievalOutcome(coherence, List.copyOf(combinedHits.keySet()),
                List.copyOf(combinedHits.values()));
    }

    private boolean isUnenrichedForActiveSparseGeneration(String repositoryId) {
        if (repositoryEnrichmentStateStore == null || repositoryId == null || repositoryId.isBlank()) {
            return false;
        }
        String cleanRepo = repositoryId.trim();
        try {
            Optional<RepositoryEnrichmentState> stateOpt = repositoryEnrichmentStateStore.findByRepositoryId(cleanRepo);
            if (stateOpt.isEmpty()) {
                return false;
            }
            String liveSparseGen = resolveLiveSparseGeneration(cleanRepo);
            EnrichmentStatus eff = repositoryEnrichmentStateStore.getEffectiveStatus(cleanRepo, liveSparseGen);
            return eff == EnrichmentStatus.ABSENT || eff == EnrichmentStatus.PROVENANCE_MISSING;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasLiveSparseGeneration(String repositoryId) {
        String live = resolveLiveSparseGeneration(repositoryId);
        return live != null && !live.isBlank();
    }

    private boolean hasAbsentOrMissingEnrichmentState(String repositoryId) {
        if (repositoryEnrichmentStateStore == null || repositoryId == null || repositoryId.isBlank()) {
            return false;
        }
        try {
            String live = resolveLiveSparseGeneration(repositoryId.trim());
            EnrichmentStatus eff = repositoryEnrichmentStateStore.getEffectiveStatus(repositoryId.trim(), live);
            return eff == EnrichmentStatus.ABSENT || eff == EnrichmentStatus.PROVENANCE_MISSING;
        } catch (Exception e) {
            return false;
        }
    }

    private String resolveLiveSparseGeneration(String repositoryId) {
        if (luceneStore == null || !LuceneGenerationStore.isValidRepositoryId(repositoryId)) {
            return null;
        }
        try {
            return luceneStore.getCurrentGeneration(repositoryId.trim()).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private List<Document> hydrateGraphHits(String repositoryId,
                                            String generationId,
                                            String expectedGenerationId,
                                            List<GraphTraversalHit> hits,
                                            Set<String> excludeIds,
                                            AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        return EvaluationScope.timed("graphHydration", () -> executeHydrateGraphHits(repositoryId, generationId, expectedGenerationId, hits, excludeIds, queryGraphOutcome));
    }

    List<Document> executeHydrateGraphHits(String repositoryId,
                                           String generationId,
                                           String expectedGenerationId,
                                           List<GraphTraversalHit> hits,
                                           Set<String> excludeIds,
                                           AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        if (hits == null || hits.isEmpty() || jdbcTemplate == null) {
            return List.of();
        }
        Map<String, GraphTraversalHit> hitById = new LinkedHashMap<>();
        for (GraphTraversalHit hit : hits) {
            if (hit != null && hit.nodeId() != null && !hit.nodeId().isBlank()
                    && (excludeIds == null || !excludeIds.contains(hit.nodeId()))) {
                hitById.putIfAbsent(hit.nodeId(), hit);
            }
        }
        if (hitById.isEmpty()) {
            return List.of();
        }
        EvaluationScope.Trace hydrationTrace = EvaluationScope.trace();
        EvaluationScope.GraphTraceCounters counters = hydrationTrace != null ? hydrationTrace.graphCounters : null;
        String liveBefore = resolveLiveSparseGeneration(repositoryId);
        List<Document> fetched;
        int queriedHitCount = 0;
        Set<String> missingUuidIds = counters != null ? new HashSet<>() : null;
        Set<String> genMismatchIds = counters != null ? new HashSet<>() : null;
        try {
            String repo = repositoryId.trim();
            List<String> validUuidIds = new ArrayList<>(hitById.size());
            for (String rawId : hitById.keySet()) {
                String canonicalUuid = parseUuidString(rawId);
                if (canonicalUuid != null) {
                    validUuidIds.add(canonicalUuid);
                } else if (missingUuidIds != null) {
                    missingUuidIds.add(rawId);
                }
            }

            if (!validUuidIds.isEmpty()) {
                queriedHitCount = validUuidIds.size();
                if (counters != null && !missingUuidIds.isEmpty()) {
                    counters.addMissingUuid(missingUuidIds.size());
                }
                String[] uuidArray = validUuidIds.toArray(new String[0]);
                if (generationId != null && !generationId.isBlank()) {
                    String sql = "SELECT id::text AS id, content, metadata FROM " + targetTableName
                            + " WHERE id = ANY (?::uuid[]) AND metadata->>'repositoryId' = ?"
                            + " AND EXISTS (SELECT 1 FROM code_graph_nodes n WHERE n.repository_id = ?"
                            + " AND n.generation_id = ? AND n.node_id = " + targetTableName + ".id::text)";
                    fetched = executeQuery(sql, new Object[]{uuidArray, repo, repo, generationId.trim()}, RetrievalConstants.ROUTE_GRAPH, genMismatchIds);
                } else {
                    String sql = "SELECT id::text AS id, content, metadata FROM " + targetTableName
                            + " WHERE id = ANY (?::uuid[]) AND metadata->>'repositoryId' = ?";
                    fetched = executeQuery(sql, new Object[]{uuidArray, repo}, RetrievalConstants.ROUTE_GRAPH, genMismatchIds);
                }
            } else if (isMockJdbcWithoutDataSource()) {
                queriedHitCount = hitById.size();
                // Non-UUID synthetic IDs are only supported for unit-test/mock JdbcTemplates without a relational DataSource.
                String[] idArray = hitById.keySet().toArray(new String[0]);
                if (generationId != null && !generationId.isBlank()) {
                    String sql = "SELECT id::text AS id, content, metadata FROM " + targetTableName
                            + " WHERE id::text = ANY (?) AND metadata->>'repositoryId' = ?"
                            + " AND EXISTS (SELECT 1 FROM code_graph_nodes n WHERE n.repository_id = ?"
                            + " AND n.generation_id = ? AND n.node_id = " + targetTableName + ".id::text)";
                    fetched = executeQuery(sql, new Object[]{idArray, repo, repo, generationId.trim()}, RetrievalConstants.ROUTE_GRAPH, genMismatchIds);
                } else {
                    String sql = "SELECT id::text AS id, content, metadata FROM " + targetTableName
                            + " WHERE id::text = ANY (?) AND metadata->>'repositoryId' = ?";
                    fetched = executeQuery(sql, new Object[]{idArray, repo}, RetrievalConstants.ROUTE_GRAPH, genMismatchIds);
                }
            } else {
                if (counters != null) {
                    counters.addMissingUuid(hitById.size());
                }
                log.debug("Skipping {} non-UUID graph neighbor ID(s) on PostgreSQL lookup for repository '{}'",
                        hitById.size(), repositoryId);
                return List.of();
            }
        } catch (Exception e) {
            log.warn("Graph neighbor vector_store lookup failed for '{}': {}; serving existing retrieval path",
                    repositoryId, e.getMessage());
            CodeGraphService.GraphRetrievalOutcome failed = new CodeGraphService.GraphRetrievalOutcome(
                    com.shravan.astra.model.graph.GraphCoherenceResult.failed(
                            "Graph neighbor document lookup failed: " + e.getMessage()),
                    List.of(),
                    List.of());
            recordGraphOutcome(queryGraphOutcome, failed);
            return List.of();
        }
        if ((fetched == null || fetched.isEmpty()) && (genMismatchIds == null || genMismatchIds.isEmpty())) {
            if (counters != null) {
                counters.addMissingDocument(queriedHitCount);
            }
            return List.of();
        }
        String requiredGen = (expectedGenerationId != null && !expectedGenerationId.isBlank())
                ? expectedGenerationId.trim()
                : (generationId != null && !generationId.isBlank() ? generationId.trim() : null);
        Map<String, Document> docById = new HashMap<>();
        if (fetched != null) {
            for (Document doc : fetched) {
                if (doc == null || doc.getId() == null) {
                    continue;
                }
                Object docGenObj = doc.getMetadata() != null
                        ? doc.getMetadata().get(RetrievalConstants.METADATA_GENERATION_ID) : null;
                if (requiredGen != null && docGenObj != null && !docGenObj.toString().isBlank()
                        && !requiredGen.equals(docGenObj.toString().trim())) {
                    if (counters != null) {
                        genMismatchIds.add(doc.getId());
                        String canonical = parseUuidString(doc.getId());
                        if (canonical != null) genMismatchIds.add(canonical);
                    }
                    continue;
                }
                docById.putIfAbsent(doc.getId(), doc);
            }
        }
        List<Document> ordered = new ArrayList<>(hitById.size());
        for (GraphTraversalHit hit : hitById.values()) {
            Document doc = docById.get(hit.nodeId());
            String canonicalUuid = null;
            if (doc == null) {
                canonicalUuid = parseUuidString(hit.nodeId());
                if (canonicalUuid != null) {
                    doc = docById.get(canonicalUuid);
                }
            }
            if (doc == null) {
                if (counters != null && !missingUuidIds.contains(hit.nodeId())) {
                    if (genMismatchIds.contains(hit.nodeId())
                            || (canonicalUuid != null && genMismatchIds.contains(canonicalUuid))) {
                        counters.addGenerationMismatch(1);
                    } else {
                        counters.addMissingDocument(1);
                    }
                }
                continue;
            }
            Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata() != null ? doc.getMetadata() : Map.of());
            if (hit.node() != null && !repositoryId.equals(hit.node().repositoryId())) {
                if (counters != null) counters.addGenerationMismatch(1);
                continue;
            }
            if (generationId != null && hit.generationId() != null && !generationId.equals(hit.generationId())) {
                if (counters != null) counters.addGenerationMismatch(1);
                continue;
            }
            GraphEvidenceMerger.applyTraversalHit(meta, hit);
            ordered.add(doc.mutate().metadata(meta).score(null).build());
        }
        if (queryGraphOutcome != null && queryGraphOutcome.get() != null && queryGraphOutcome.get().isUsable()) {
            String liveAfter = resolveLiveSparseGeneration(repositoryId);
            if (liveBefore != null && liveAfter != null && !liveBefore.equals(liveAfter)) {
                if (counters != null) {
                    counters.addGenerationMismatch(ordered.size());
                }
                GraphCoherenceResult mismatch = GraphCoherenceResult.mismatch(
                        generationId, liveAfter,
                        "Sparse generation changed during graph hydration (was='" + liveBefore
                                + "', now='" + liveAfter + "')");
                recordGraphOutcome(queryGraphOutcome, new CodeGraphService.GraphRetrievalOutcome(mismatch, List.of(), List.of()));
                return List.of();
            }
        }
        List<Document> prodOnly = new ArrayList<>(ordered.size());
        for (Document d : ordered) {
            if (!isTestDocumentPath(d)) {
                prodOnly.add(d);
            }
        }
        if (!prodOnly.isEmpty() && counters != null) {
            counters.addTestProdFiltered(ordered.size() - prodOnly.size());
        }
        return prodOnly.isEmpty() ? ordered : prodOnly;
    }

    private static List<Document> prioritizeProductionDocs(List<Document> docs, int limit) {
        if (docs == null || docs.isEmpty()) {
            return List.of();
        }
        List<Document> prod = new ArrayList<>(docs.size());
        List<Document> test = new ArrayList<>();
        for (Document doc : docs) {
            if (doc == null) {
                continue;
            }
            if (isTestDocumentPath(doc)) {
                test.add(doc);
            } else {
                prod.add(doc);
            }
        }
        List<Document> merged = new ArrayList<>(docs.size());
        merged.addAll(prod);
        merged.addAll(test);
        return (limit > 0 && merged.size() > limit) ? List.copyOf(merged.subList(0, limit)) : List.copyOf(merged);
    }

    private boolean isGraphOnlyCandidate(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Map<String, Object> meta = doc.getMetadata();
        Set<String> routes = extractRoutes(meta);
        if (routes.contains(RetrievalConstants.ROUTE_VECTOR)
                || routes.contains(RetrievalConstants.ROUTE_SPARSE)
                || routes.contains(RetrievalConstants.ROUTE_METADATA)
                || routes.contains(RetrievalConstants.ROUTE_CALL_SITE)) {
            return false;
        }
        Object prov = meta.get(RetrievalConstants.METADATA_FUSION_PROVENANCE);
        return RetrievalConstants.PROVENANCE_GRAPH_ONLY.equals(String.valueOf(prov))
                || routes.contains(RetrievalConstants.ROUTE_GRAPH);
    }

    private static String parseUuidString(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(rawId.trim()).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private boolean isMockJdbcWithoutDataSource() {
        try {
            return jdbcTemplate == null || jdbcTemplate.getDataSource() == null;
        } catch (Exception e) {
            return true;
        }
    }

    private static boolean seedsInterfaceOrAbstractType(List<Document> seedDocs, List<String> querySymbols) {
        if (seedDocs == null || seedDocs.isEmpty() || querySymbols == null || querySymbols.isEmpty()) {
            return false;
        }
        Set<String> symSet = new HashSet<>();
        for (String s : querySymbols) {
            if (s != null && !s.isBlank()) {
                symSet.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (symSet.isEmpty()) {
            return false;
        }
        int inspected = 0;
        for (Document doc : seedDocs) {
            if (doc == null || doc.getMetadata() == null) {
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            String className = meta.get("className") != null ? String.valueOf(meta.get("className")).trim().toLowerCase(Locale.ROOT) : "";
            String elementName = meta.get("elementName") != null ? String.valueOf(meta.get("elementName")).trim().toLowerCase(Locale.ROOT) : "";
            boolean matchesQuerySym = symSet.contains(className) || symSet.contains(elementName);
            if (inspected >= 3 && !matchesQuerySym) {
                continue;
            }
            inspected++;
            String type = meta.get("type") != null ? String.valueOf(meta.get("type")).trim() : "";
            boolean isAbstract = hasAbstractModifier(meta.get("modifiers"));
            if (("INTERFACE".equalsIgnoreCase(type) || isAbstract) && matchesQuerySym) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasExplicitQueryTypeMention(String query,
                                                       List<Document> seedDocs,
                                                       List<String> querySymbols) {
        if (query == null || query.isBlank() || seedDocs == null || seedDocs.isEmpty()
                || querySymbols == null || querySymbols.isEmpty()) {
            return false;
        }
        Set<String> symSet = new HashSet<>();
        for (String s : querySymbols) {
            if (s != null && !s.isBlank()) {
                symSet.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (symSet.isEmpty()) {
            return false;
        }
        int inspected = 0;
        for (Document doc : seedDocs) {
            if (doc == null || doc.getMetadata() == null) {
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            String className = meta.get("className") != null ? String.valueOf(meta.get("className")).trim() : "";
            String elementName = meta.get("elementName") != null ? String.valueOf(meta.get("elementName")).trim() : "";
            String classLower = className.toLowerCase(Locale.ROOT);
            String elemLower = elementName.toLowerCase(Locale.ROOT);
            boolean matchesQuerySym = symSet.contains(classLower) || symSet.contains(elemLower);
            if (inspected >= 3 && !matchesQuerySym) {
                continue;
            }
            inspected++;
            String type = meta.get("type") != null ? String.valueOf(meta.get("type")).trim() : "";
            boolean isAbstract = hasAbstractModifier(meta.get("modifiers"));
            if (("INTERFACE".equalsIgnoreCase(type) || isAbstract) && matchesQuerySym) {
                if ((symSet.contains(classLower) && containsWordIgnoreCase(query, className))
                        || (symSet.contains(elemLower) && containsWordIgnoreCase(query, elementName))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsWordIgnoreCase(String text, String token) {
        if (text == null || text.isBlank() || token == null || token.isBlank()) {
            return false;
        }
        return Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(token) + "(?![A-Za-z0-9_])")
                .matcher(text)
                .find();
    }

    private static boolean hasAbstractModifier(Object modifiersObj) {
        if (modifiersObj instanceof Collection<?> coll) {
            for (Object item : coll) {
                if (item != null && "abstract".equalsIgnoreCase(String.valueOf(item).trim())) {
                    return true;
                }
            }
        } else if (modifiersObj instanceof String s) {
            return s.toLowerCase(Locale.ROOT).contains("abstract");
        }
        return false;
    }

    public static List<String> extractSeedIds(List<Document> docs) {
        if (docs == null || docs.isEmpty()) {
            return List.of();
        }
        Set<String> primaryIds = new LinkedHashSet<>();
        Set<String> fallbackFieldIds = new LinkedHashSet<>();
        for (Document doc : docs) {
            if (doc == null || doc.getId() == null || doc.getId().isBlank()) {
                continue;
            }
            String id = doc.getId().trim();
            Object typeObj = doc.getMetadata() != null ? doc.getMetadata().get("type") : null;
            if (typeObj != null && "FIELD".equalsIgnoreCase(String.valueOf(typeObj).trim())) {
                fallbackFieldIds.add(id);
            } else {
                primaryIds.add(id);
            }
        }
        return primaryIds.isEmpty() ? List.copyOf(fallbackFieldIds) : List.copyOf(primaryIds);
    }

    private List<Document> propagateDegradedMetadataIfPresent(List<Document> seeds,
                                                              List<Document> targetDocs,
                                                              String[] degradedCarrier) {
        if (targetDocs == null || targetDocs.isEmpty()) {
            return targetDocs;
        }
        String degradedStatus = (degradedCarrier != null && degradedCarrier.length >= 1) ? degradedCarrier[0] : null;
        String degradedReason = (degradedCarrier != null && degradedCarrier.length >= 2) ? degradedCarrier[1] : null;
        if (degradedStatus == null && seeds != null) {
            for (Document seed : seeds) {
                if (seed == null || seed.getMetadata() == null) {
                    continue;
                }
                Object st = seed.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS);
                if (st != null && st.toString().toUpperCase(Locale.ROOT).startsWith("DEGRADED")) {
                    degradedStatus = st.toString();
                    Object rsn = seed.getMetadata().get(RetrievalConstants.METADATA_DEGRADED_REASON);
                    degradedReason = rsn != null ? rsn.toString() : null;
                    break;
                }
            }
        }
        if (degradedStatus == null) {
            return targetDocs;
        }
        List<Document> tagged = new ArrayList<>(targetDocs.size());
        for (Document doc : targetDocs) {
            Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata() != null ? doc.getMetadata() : Map.of());
            meta.put(RetrievalConstants.METADATA_RETRIEVAL_STATUS, degradedStatus);
            if (degradedReason != null) {
                meta.put(RetrievalConstants.METADATA_DEGRADED_REASON, degradedReason);
            }
            tagged.add(doc.mutate().metadata(meta).build());
        }
        return tagged;
    }

    // ── Context Enrichment ────────────────────────────────────

    /**
     * Enriches retrieved member documents (methods, constructors, fields) with enclosing class summaries.
     * Performs a single batch query for all distinct unenriched parent chunk IDs to eliminate N+1 round-trips,
     * excluding parent chunk IDs already present in the input documents and short-circuiting to zero database
     * queries if no eligible parent chunks exist.
     *
     * @param documents    retrieved candidate documents
     * @param repositoryId target repository ID (optional, nullable)
     * @return documents prepended with newly discovered parent summaries
     */
    private List<Document> enrichWithParentContext(List<Document> documents, String repositoryId) {
        return EvaluationScope.timed("parent", () -> executeEnrichWithParentContext(documents, repositoryId));
    }

    private List<Document> executeEnrichWithParentContext(List<Document> documents, String repositoryId) {
        if (documents == null || documents.isEmpty()) {
            return documents;
        }

        if (config != null && (!config.isParentEnrichmentEnabled() || "DISABLED".equalsIgnoreCase(config.getParentSlotStrategy()))) {
            return documents;
        }

        Set<String> existingKeys = new HashSet<>();
        Set<String> existingChunkIds = new HashSet<>();
        for (Document doc : documents) {
            existingKeys.add(String.valueOf(doc.getMetadata() != null
                    ? doc.getMetadata().getOrDefault("chunkId", doc.getId()) : doc.getId()));
            if (doc.getMetadata() != null) {
                Object cId = doc.getMetadata().get("chunkId");
                if (cId != null && !String.valueOf(cId).isBlank()) {
                    existingChunkIds.add(String.valueOf(cId).trim());
                }
            }
        }

        Set<String> candidateParentIds = new LinkedHashSet<>();
        for (Document doc : documents) {
            if (doc == null || isGraphOnlyCandidate(doc) || isTestDocumentPath(doc)) {
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            if (meta == null) {
                continue;
            }
            String type = String.valueOf(meta.getOrDefault("type", ""));
            String parentChunkId = meta.get("parentChunkId") != null
                    ? String.valueOf(meta.get("parentChunkId")).trim() : null;

            if (parentChunkId != null && !parentChunkId.isEmpty()
                    && !existingChunkIds.contains(parentChunkId)
                    && isMemberType(type)) {
                candidateParentIds.add(parentChunkId);
            }
        }

        if (candidateParentIds.isEmpty()) {
            return documents;
        }

        List<Document> fetchedParents = lookupByChunkIds(candidateParentIds, repositoryId);
        if (fetchedParents.isEmpty()) {
            return documents;
        }

        Map<String, List<Document>> parentsByChunkId = new HashMap<>();
        for (Document parent : fetchedParents) {
            cacheParentByChunkId(parentsByChunkId, parent);
        }

        List<Document> parentDocuments = collectStandaloneParents(candidateParentIds, parentsByChunkId, existingKeys, Integer.MAX_VALUE);
        if (!parentDocuments.isEmpty()) {
            int maxParentSlots = (config != null) ? config.getMaxParentSlots() : IntentRetrievalConfig.BASELINE_MAX_PARENT_SLOTS;
            String slotStrategy = (config != null) ? config.getParentSlotStrategy() : IntentRetrievalConfig.BASELINE_PARENT_SLOT_STRATEGY;

            List<Document> admittedParents = parentDocuments;
            if ("RESERVED_SLOT".equalsIgnoreCase(slotStrategy) && maxParentSlots > 0 && parentDocuments.size() > maxParentSlots) {
                admittedParents = parentDocuments.subList(0, maxParentSlots);
            }

            log.info("Enriched retrieval with {} parent class summary document(s) (admitted {}, strategy={})",
                    parentDocuments.size(), admittedParents.size(), slotStrategy);
            List<Document> enriched = new ArrayList<>(admittedParents);
            enriched.addAll(documents);
            return enriched;
        }

        return documents;
    }

    private static boolean isParentContextDocument(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Map<String, Object> meta = doc.getMetadata();
        if (Boolean.TRUE.equals(meta.get("is_parent_context"))) {
            return true;
        }
        Object origin = meta.get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN);
        if (RetrievalConstants.ORIGIN_PARENT_CONTEXT.equals(String.valueOf(origin))) {
            return true;
        }
        return extractRoutes(meta).contains(RetrievalConstants.ROUTE_PARENT);
    }

    private static List<Document> collectStandaloneParents(Set<String> candidateParentIds,
                                                           Map<String, List<Document>> parentsByChunkId,
                                                           Set<String> existingKeys,
                                                           int maxCount) {
        List<Document> parentDocuments = new ArrayList<>();
        for (String parentId : candidateParentIds) {
            List<Document> parents = parentsByChunkId.get(parentId);
            if (parents == null) {
                continue;
            }
            for (Document parent : parents) {
                if (parentDocuments.size() >= maxCount) {
                    return parentDocuments;
                }
                String parentKey = String.valueOf(parent.getMetadata() != null
                        ? parent.getMetadata().getOrDefault("chunkId", parent.getId()) : parent.getId());
                if (existingKeys.add(parentKey)) {
                    Map<String, Object> taggedMeta = new LinkedHashMap<>(parent.getMetadata() != null ? parent.getMetadata() : Map.of());
                    taggedMeta.put("is_parent_context", true);
                    Set<String> routes = new LinkedHashSet<>(extractRoutes(taggedMeta));
                    routes.add(RetrievalConstants.ROUTE_PARENT);
                    taggedMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);
                    parentDocuments.add(parent.mutate().metadata(taggedMeta).build());
                }
            }
        }
        return parentDocuments;
    }

    private List<Document> computeTextReferenceList(List<Document> denseDocs,
                                                    List<Document> sparseDocs,
                                                    QueryIntent intent,
                                                    int limit,
                                                    boolean denseFailed,
                                                    boolean sparseFailed) {
        int effectiveLimit = Math.max(1, limit);
        if (denseFailed && !sparseFailed) {
            return sparseDocs.size() > effectiveLimit
                    ? new ArrayList<>(sparseDocs.subList(0, effectiveLimit))
                    : new ArrayList<>(sparseDocs);
        }
        if (sparseFailed && !denseFailed) {
            return denseDocs.size() > effectiveLimit
                    ? new ArrayList<>(denseDocs.subList(0, effectiveLimit))
                    : new ArrayList<>(denseDocs);
        }
        if (denseFailed && sparseFailed) {
            return List.of();
        }
        return rrf.fuse(denseDocs, sparseDocs, intent, effectiveLimit);
    }

    /**
     * Performs ONE deterministic admission pass combining the complete graph-independent baseline
     * (qualified targets, SQL/metadata, exact class/method, class members, 2-list text RRF, and
     * baseline parents) with usable graph discoveries and categorized call-site discoveries under
     * strict candidate-pool budgets.
     */
    List<Document> admitStructuredEvidenceOnce(List<Document> referenceDocs,
                                                     List<Document> graphDocs,
                                                     List<Document> callSiteDocs,
                                                     List<Document> qualifiedDocs,
                                                     StructuralQueryPlan plan,
                                                     RetrievalConfig.EffectiveRetrievalPolicy policy,
                                                     String repositoryId) {
        EvaluationScope.fusionInput(referenceDocs);
        EvaluationScope.fusionInput(graphDocs);
        EvaluationScope.fusionInput(callSiteDocs);
        return EvaluationScope.timed("admission", () -> executeAdmitStructuredEvidenceOnce(referenceDocs, graphDocs, callSiteDocs, qualifiedDocs, plan, policy, repositoryId));
    }

    private List<Document> executeAdmitStructuredEvidenceOnce(List<Document> referenceDocs,
                                                     List<Document> graphDocs,
                                                     List<Document> callSiteDocs,
                                                     List<Document> qualifiedDocs,
                                                     StructuralQueryPlan plan,
                                                     RetrievalConfig.EffectiveRetrievalPolicy policy,
                                                     String repositoryId) {
        int poolCap = Math.max(1, policy.candidateInputCapacity());
        List<Document> dedupRef = deduplicate(referenceDocs != null ? referenceDocs : List.of());
        SymbolExtractor.ExtractedSymbols referenceSymbols = new SymbolExtractor().extractDetailed(plan.query());
        dedupRef = new RetrievalReranker(config != null ? config : new IntentRetrievalConfig(), retrievalConfig)
                .freezeHeuristicReference(dedupRef, plan, referenceSymbols.primarySymbol().orElse(null), referenceSymbols.allSymbols());

        Set<String> qualifiedKeys = new HashSet<>();
        if (qualifiedDocs != null) {
            for (Document qd : qualifiedDocs) {
                if (qd != null && plan.targets().stream().anyMatch(target -> target.owner() != null
                        && target.member() != null && target.matchesOwner(qd.getMetadata())
                        && target.matchesMember(qd.getMetadata()) && target.matchesSignature(qd.getMetadata()))) {
                    qualifiedKeys.add(getDeduplicationKey(qd));
                    qualifiedKeys.add(GraphEvidenceMerger.canonicalEntityId(qd));
                }
            }
        }

        // Compute normalized text bounds strictly over baseline text/RRF documents
        double[] rawTextScores = new double[dedupRef.size()];
        boolean[] hasTextScore = new boolean[dedupRef.size()];
        double minText = Double.POSITIVE_INFINITY;
        double maxText = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < dedupRef.size(); i++) {
            Document d = dedupRef.get(i);
            Set<String> routes = d != null ? extractRoutes(d.getMetadata()) : Set.of();
            boolean isTextHit = routes.contains(RetrievalConstants.ROUTE_VECTOR)
                    || routes.contains(RetrievalConstants.ROUTE_SPARSE)
                    || (d != null && d.getMetadata() != null
                        && (d.getMetadata().containsKey(RetrievalConstants.METADATA_RRF_SCORE)
                            || d.getMetadata().containsKey("rrf_score")
                            || d.getMetadata().containsKey(RetrievalConstants.METADATA_DENSE_SCORE)
                            || d.getMetadata().containsKey("sparse_score")));
            if (isTextHit) {
                Double raw = extractFusedScore(d);
                if (raw == null) raw = extractDenseScore(d);
                if (raw == null) raw = extractSparseScore(d);
                if (raw == null && d.getScore() != null && Double.isFinite(d.getScore())) {
                    raw = d.getScore();
                }
                if (raw != null) {
                    rawTextScores[i] = raw;
                    hasTextScore[i] = true;
                    if (raw < minText) minText = raw;
                    if (raw > maxText) maxText = raw;
                }
            }
        }
        double textSpan = maxText - minText;

        List<Document> nonParentBaseline = new ArrayList<>(dedupRef.size());
        List<Document> baselineParents = new ArrayList<>();
        Map<String, List<Document>> parentCacheByChunkId = new HashMap<>();

        for (int i = 0; i < dedupRef.size(); i++) {
            Document d = dedupRef.get(i);
            if (d == null) {
                continue;
            }
            Map<String, Object> meta = new LinkedHashMap<>(d.getMetadata() != null ? d.getMetadata() : Map.of());
            String origin;
            if (isParentContextDocument(d)) {
                origin = RetrievalConstants.ORIGIN_PARENT_CONTEXT;
            } else if (qualifiedKeys.contains(getDeduplicationKey(d))
                    || qualifiedKeys.contains(GraphEvidenceMerger.canonicalEntityId(d))) {
                origin = RetrievalConstants.ORIGIN_QUALIFIED_DECLARATION;
            } else if (hasTextScore[i]) {
                origin = RetrievalConstants.ORIGIN_BASELINE_TEXT;
            } else {
                origin = RetrievalConstants.ORIGIN_BASELINE_SQL_METADATA;
            }
            meta.put(RetrievalConstants.METADATA_CANDIDATE_ORIGIN, origin);

            if (hasTextScore[i]) {
                double norm = (textSpan <= 1e-9) ? 1.0 : (rawTextScores[i] - minText) / textSpan;
                meta.put(RetrievalConstants.METADATA_FROZEN_TEXT_SCORE, rawTextScores[i]);
                meta.put(RetrievalConstants.METADATA_FROZEN_TEXT_NORM, norm);
                meta.putIfAbsent(RetrievalConstants.METADATA_TEXT_RRF_SCORE, rawTextScores[i]);
            }
            Document tagged = d.mutate().metadata(meta).build();
            if (RetrievalConstants.ORIGIN_PARENT_CONTEXT.equals(origin)) {
                baselineParents.add(tagged);
                cacheParentByChunkId(parentCacheByChunkId, tagged);
            } else {
                nonParentBaseline.add(tagged);
                String type = String.valueOf(meta.getOrDefault("type", ""));
                if ("CLASS".equalsIgnoreCase(type) || "INTERFACE".equalsIgnoreCase(type)
                        || "ENUM".equalsIgnoreCase(type) || "RECORD".equalsIgnoreCase(type)) {
                    cacheParentByChunkId(parentCacheByChunkId, tagged);
                }
            }
        }

        // Index baseline items for 0-slot overlap merging
        Map<String, Integer> baseIdxByKey = new HashMap<>(nonParentBaseline.size() * 2);
        Map<String, Integer> baseIdxByEntity = new HashMap<>(nonParentBaseline.size() * 2);
        for (int i = 0; i < nonParentBaseline.size(); i++) {
            Document doc = nonParentBaseline.get(i);
            baseIdxByKey.putIfAbsent(getDeduplicationKey(doc), i);
            baseIdxByEntity.putIfAbsent(GraphEvidenceMerger.canonicalEntityId(doc), i);
        }
        Map<String, Integer> parentIdxByKey = new HashMap<>(baselineParents.size() * 2);
        Map<String, Integer> parentIdxByEntity = new HashMap<>(baselineParents.size() * 2);
        for (int i = 0; i < baselineParents.size(); i++) {
            Document doc = baselineParents.get(i);
            parentIdxByKey.putIfAbsent(getDeduplicationKey(doc), i);
            parentIdxByEntity.putIfAbsent(GraphEvidenceMerger.canonicalEntityId(doc), i);
        }

        // Partition graph hits into overlaps (0 slots) vs unique verified graph discoveries
        int verifiedTierCeiling = retrievalConfig != null
                ? retrievalConfig.getStructuredVerifiedTierCeiling()
                : RetrievalConfig.BASELINE_STRUCTURED_VERIFIED_TIER_CEILING;
        Map<String, Document> callsByEntity = new HashMap<>();
        if (callSiteDocs != null && policy.callSitesPermitted()) {
            for (Document callDoc : deduplicate(callSiteDocs)) {
                callsByEntity.put(GraphEvidenceMerger.canonicalEntityId(callDoc), callDoc);
            }
        }
        EvaluationScope.Trace admissionTrace = EvaluationScope.trace();
        EvaluationScope.GraphTraceCounters admissionCounters =
                admissionTrace != null ? admissionTrace.graphCounters : null;
        List<Document> rawVerifiedGraphOnly = new ArrayList<>();
        if (graphDocs != null && !graphDocs.isEmpty()) {
            List<Document> dedupGraph = deduplicate(graphDocs);
            for (int i = 0; i < dedupGraph.size(); i++) {
                Document gDoc = dedupGraph.get(i);
                if (gDoc == null || (gDoc.getMetadata().get("repositoryId") != null
                        && !repositoryId.equals(gDoc.getMetadata().get("repositoryId")))) {
                    continue;
                }
                Map<String, Object> gMeta = new LinkedHashMap<>(gDoc.getMetadata() != null ? gDoc.getMetadata() : Map.of());
                gMeta.putIfAbsent(RetrievalConstants.METADATA_GRAPH_RANK, i + 1);
                gMeta.putIfAbsent("graph_rank", i + 1);
                Document taggedG = gDoc.mutate().metadata(gMeta).build();

                String key = getDeduplicationKey(taggedG);
                String ent = GraphEvidenceMerger.canonicalEntityId(taggedG);
                Integer bIdx = baseIdxByKey.getOrDefault(key, baseIdxByEntity.get(ent));
                if (bIdx != null) {
                    nonParentBaseline.set(bIdx, mergeDuplicatePreservingFrozenRef(nonParentBaseline.get(bIdx), taggedG));
                    continue;
                }
                Integer pIdx = parentIdxByKey.getOrDefault(key, parentIdxByEntity.get(ent));
                if (pIdx != null) {
                    baselineParents.set(pIdx, mergeDuplicatePreservingFrozenRef(baselineParents.get(pIdx), taggedG));
                    continue;
                }
                Document matchingCall = callsByEntity.get(ent);
                if (matchingCall != null) taggedG = mergeDuplicate(taggedG, matchingCall);
                if (RetrievalReranker.assessStructuralEvidence(taggedG, plan, referenceSymbols.allSymbols(), verifiedTierCeiling,
                        policy.graphTraversalPermitted(), policy.callSitesPermitted(), admissionCounters).verified()) {
                    Map<String, Object> discoveryMeta = new LinkedHashMap<>(taggedG.getMetadata());
                    discoveryMeta.put(RetrievalConstants.METADATA_CANDIDATE_ORIGIN, RetrievalConstants.ORIGIN_UNIQUE_GRAPH_DISCOVERY);
                    rawVerifiedGraphOnly.add(taggedG.mutate().metadata(discoveryMeta).build());
                }
            }
        }
        List<Document> eligibleGraphOnly = deduplicate(rawVerifiedGraphOnly);

        Map<String, Integer> graphIdxByKey = new HashMap<>(eligibleGraphOnly.size() * 2);
        Map<String, Integer> graphIdxByEntity = new HashMap<>(eligibleGraphOnly.size() * 2);
        for (int i = 0; i < eligibleGraphOnly.size(); i++) {
            Document doc = eligibleGraphOnly.get(i);
            graphIdxByKey.putIfAbsent(getDeduplicationKey(doc), i);
            graphIdxByEntity.putIfAbsent(GraphEvidenceMerger.canonicalEntityId(doc), i);
        }

        // Partition call-site hits into overlaps vs direct/supporting discoveries
        List<Document> directCallSiteOnly = new ArrayList<>();
        List<Document> supportingCallSiteOnly = new ArrayList<>();
        if (callSiteDocs != null && !callSiteDocs.isEmpty() && policy.callSitesPermitted()) {
            for (Document csDoc : deduplicate(callSiteDocs)) {
                if (csDoc == null || (csDoc.getMetadata().get("repositoryId") != null
                        && !repositoryId.equals(csDoc.getMetadata().get("repositoryId")))) {
                    continue;
                }
                String key = getDeduplicationKey(csDoc);
                String ent = GraphEvidenceMerger.canonicalEntityId(csDoc);
                Integer bIdx = baseIdxByKey.getOrDefault(key, baseIdxByEntity.get(ent));
                if (bIdx != null) {
                    nonParentBaseline.set(bIdx, mergeDuplicatePreservingFrozenRef(nonParentBaseline.get(bIdx), csDoc));
                    continue;
                }
                Integer gIdx = graphIdxByKey.getOrDefault(key, graphIdxByEntity.get(ent));
                if (gIdx != null) {
                    eligibleGraphOnly.set(gIdx, mergeDuplicatePreservingFrozenRef(eligibleGraphOnly.get(gIdx), csDoc));
                    continue;
                }
                Integer pIdx = parentIdxByKey.getOrDefault(key, parentIdxByEntity.get(ent));
                if (pIdx != null) {
                    baselineParents.set(pIdx, mergeDuplicatePreservingFrozenRef(baselineParents.get(pIdx), csDoc));
                    continue;
                }
                Map<String, Object> cMeta = new LinkedHashMap<>(csDoc.getMetadata() != null ? csDoc.getMetadata() : Map.of());
                boolean unresolvedOnly = Boolean.TRUE.equals(cMeta.get(RetrievalConstants.METADATA_CALL_SITE_UNRESOLVED_ONLY));
                if (unresolvedOnly) {
                    continue; // Do not let unresolved-only candidates consume discovery slots
                }
                boolean directAnswer = RetrievalReranker.assessStructuralEvidence(csDoc, plan, referenceSymbols.allSymbols(), verifiedTierCeiling,
                        policy.graphTraversalPermitted(), policy.callSitesPermitted(), admissionCounters).verified();
                if (directAnswer) {
                    cMeta.put(RetrievalConstants.METADATA_CANDIDATE_ORIGIN, RetrievalConstants.ORIGIN_DIRECT_CALL_SITE_DISCOVERY);
                    directCallSiteOnly.add(csDoc.mutate().metadata(cMeta).build());
                } else if (StructuralEvidenceAssessment.hasBoundSupportingCallSite(csDoc, plan)) {
                    cMeta.put(RetrievalConstants.METADATA_CANDIDATE_ORIGIN, RetrievalConstants.ORIGIN_SUPPORTING_CALL_SITE_DISCOVERY);
                    supportingCallSiteOnly.add(csDoc.mutate().metadata(cMeta).build());
                }
            }
        }
        directCallSiteOnly = deduplicate(directCallSiteOnly);
        supportingCallSiteOnly = deduplicate(supportingCallSiteOnly);

        // Compute explicit slot budgets inside poolCap
        double protectedShare = retrievalConfig != null
                ? retrievalConfig.getStructuredProtectedBaselineShare()
                : RetrievalConfig.BASELINE_STRUCTURED_PROTECTED_BASELINE_SHARE;
        double reservedShare = retrievalConfig != null
                ? retrievalConfig.getStructuredReservedGraphShare()
                : RetrievalConfig.BASELINE_STRUCTURED_RESERVED_GRAPH_SHARE;
        int maxGraphOnlySlots = retrievalConfig != null
                ? retrievalConfig.getStructuredMaxGraphOnlySlots()
                : RetrievalConfig.BASELINE_STRUCTURED_MAX_GRAPH_ONLY_SLOTS;

        int protectedBaselineCount = Math.min(nonParentBaseline.size(),
                Math.max(0, (int) Math.ceil(poolCap * protectedShare)));
        boolean zeroDiscoveryCap = reservedShare <= 0.0 || maxGraphOnlySlots <= 0;
        int hardMaxGraphOnly = zeroDiscoveryCap ? 0 : Math.min(maxGraphOnlySlots, poolCap);
        int shareDiscoveryBudget = zeroDiscoveryCap
                ? 0
                : Math.min(maxGraphOnlySlots, Math.max(1, (int) Math.round(poolCap * reservedShare)));
        int maxDisplaceableByDiscovery = Math.max(0, poolCap - protectedBaselineCount);

        int discoveryCap = Math.min(Math.min(shareDiscoveryBudget, hardMaxGraphOnly), maxDisplaceableByDiscovery);
        int callSiteFirstReserve = (policy.callSitesPermitted() && discoveryCap > 0)
                ? Math.min(directCallSiteOnly.size(),
                        eligibleGraphOnly.isEmpty() ? discoveryCap : Math.max(1, (discoveryCap + 1) / 2))
                : 0;
        int reservedGraphCount = Math.min(eligibleGraphOnly.size(), Math.max(0, discoveryCap - callSiteFirstReserve));
        int remainingReserved = Math.max(0, discoveryCap - reservedGraphCount - callSiteFirstReserve);
        int extraCallSiteReserve = (policy.callSitesPermitted() && !zeroDiscoveryCap)
                ? Math.min(remainingReserved, Math.max(0, directCallSiteOnly.size() - callSiteFirstReserve))
                : 0;
        int reservedCallSiteCount = callSiteFirstReserve + extraCallSiteReserve;
        int totalReservedDiscoveries = reservedGraphCount + reservedCallSiteCount;

        // Baseline core takes up to remaining capacity after only the ACTUALLY USED reserved discoveries
        int baselineCoreTake = Math.min(nonParentBaseline.size(),
                Math.max(protectedBaselineCount, poolCap - totalReservedDiscoveries));
        int remainingFreeSlots = Math.max(0, poolCap - baselineCoreTake - totalReservedDiscoveries);

        // Optional backfill strictly bounded by hardMaxCallSite / hardMaxGraphOnly (zero when disabled!)
        // Protect verified direct call-site answers ahead of extra graph backfill when free slots remain.
        int hardMaxCallSite = Math.max(maxGraphOnlySlots, shareDiscoveryBudget);
        int extraCallSiteBackfill = policy.callSitesPermitted()
                ? Math.min(Math.max(0, directCallSiteOnly.size() - reservedCallSiteCount),
                        Math.min(Math.max(0, hardMaxCallSite - reservedCallSiteCount), remainingFreeSlots))
                : 0;
        int totalDirectCallSiteAdmitted = reservedCallSiteCount + extraCallSiteBackfill;
        remainingFreeSlots -= extraCallSiteBackfill;

        int extraGraphBackfill = Math.min(
                Math.max(0, eligibleGraphOnly.size() - reservedGraphCount),
                Math.min(Math.max(0, hardMaxGraphOnly - reservedGraphCount), remainingFreeSlots));
        int totalGraphAdmitted = reservedGraphCount + extraGraphBackfill;
        remainingFreeSlots -= extraGraphBackfill;

        boolean parentEnrichmentActive = config == null
                || (config.isParentEnrichmentEnabled() && !"DISABLED".equalsIgnoreCase(config.getParentSlotStrategy()));
        int maxParentSlots = (config != null) ? config.getMaxParentSlots() : IntentRetrievalConfig.BASELINE_MAX_PARENT_SLOTS;
        String slotStrategy = (config != null) ? config.getParentSlotStrategy() : IntentRetrievalConfig.BASELINE_PARENT_SLOT_STRATEGY;
        int declaredParentBudget = !parentEnrichmentActive ? 0
                : ("RESERVED_SLOT".equalsIgnoreCase(slotStrategy) && maxParentSlots > 0 ? maxParentSlots : Integer.MAX_VALUE);
        int parentAdmittedCount = Math.min(baselineParents.size(), Math.min(remainingFreeSlots, declaredParentBudget));
        remainingFreeSlots -= parentAdmittedCount;

        int supportingTake = policy.callSitesPermitted()
                ? Math.min(supportingCallSiteOnly.size(),
                        Math.min(Math.max(0, hardMaxCallSite - totalDirectCallSiteAdmitted), remainingFreeSlots))
                : 0;
        if (admissionCounters != null) {
            int droppedGraph = Math.max(0, eligibleGraphOnly.size() - totalGraphAdmitted);
            int droppedDirectCalls = policy.callSitesPermitted()
                    ? Math.max(0, directCallSiteOnly.size() - totalDirectCallSiteAdmitted)
                    : 0;
            admissionCounters.addRejectedAdmissionCap(droppedGraph + droppedDirectCalls);
        }

        List<Document> baselineCoreSlice = new ArrayList<>(nonParentBaseline.subList(0, baselineCoreTake));
        List<Document> graphAdmittedSlice = new ArrayList<>(eligibleGraphOnly.subList(0, totalGraphAdmitted));
        List<Document> callSiteDirectSlice = new ArrayList<>(directCallSiteOnly.subList(0, totalDirectCallSiteAdmitted));
        List<Document> parentSlice = new ArrayList<>(baselineParents.subList(0, parentAdmittedCount));
        List<Document> callSiteSupportingSlice = new ArrayList<>(supportingCallSiteOnly.subList(0, supportingTake));

        if (parentEnrichmentActive && (!graphAdmittedSlice.isEmpty() || !callSiteDirectSlice.isEmpty())) {
            List<Document> alreadyPresent = new ArrayList<>(baselineCoreSlice.size() + parentSlice.size());
            alreadyPresent.addAll(baselineCoreSlice);
            alreadyPresent.addAll(parentSlice);
            graphAdmittedSlice = attachInlineOwnerContextWithCache(graphAdmittedSlice, alreadyPresent, parentCacheByChunkId, repositoryId);
            callSiteDirectSlice = attachInlineOwnerContextWithCache(callSiteDirectSlice, alreadyPresent, parentCacheByChunkId, repositoryId);
        }

        List<Document> assembled = new ArrayList<>(poolCap);
        assembled.addAll(baselineCoreSlice);
        assembled.addAll(graphAdmittedSlice);
        assembled.addAll(callSiteDirectSlice);
        assembled.addAll(parentSlice);
        assembled.addAll(callSiteSupportingSlice);

        List<Document> finalPool = deduplicate(assembled);
        return finalPool.size() > poolCap ? new ArrayList<>(finalPool.subList(0, poolCap)) : finalPool;
    }

    private List<Document> attachInlineOwnerContextWithCache(List<Document> targetDocs,
                                                             List<Document> existingDocs,
                                                             Map<String, List<Document>> parentCacheByChunkId,
                                                             String repositoryId) {
        if (targetDocs.isEmpty()) {
            return targetDocs;
        }
        Set<String> presentChunkIds = new HashSet<>();
        for (Document doc : existingDocs) {
            collectChunkId(doc, presentChunkIds);
        }
        for (Document doc : targetDocs) {
            collectChunkId(doc, presentChunkIds);
        }
        Set<String> uncachedMissingParentIds = new LinkedHashSet<>();
        for (Document doc : targetDocs) {
            Map<String, Object> meta = doc.getMetadata();
            if (meta == null || isTestDocumentPath(doc)) {
                continue;
            }
            String type = String.valueOf(meta.getOrDefault("type", ""));
            Object pIdObj = meta.get("parentChunkId");
            if (pIdObj != null && isMemberType(type)) {
                String pId = String.valueOf(pIdObj).trim();
                if (!pId.isEmpty() && !presentChunkIds.contains(pId) && !parentCacheByChunkId.containsKey(pId)) {
                    uncachedMissingParentIds.add(pId);
                }
            }
        }
        if (!uncachedMissingParentIds.isEmpty() && jdbcTemplate != null) {
            List<Document> fetchedParents = lookupByChunkIds(uncachedMissingParentIds, repositoryId);
            for (Document parent : fetchedParents) {
                cacheParentByChunkId(parentCacheByChunkId, parent);
            }
        }
        return attachInlineOwnerContext(targetDocs, parentCacheByChunkId);
    }

    private static void cacheParentByChunkId(Map<String, List<Document>> cache, Document parent) {
        Set<String> keys = new LinkedHashSet<>();
        Map<String, Object> metadata = parent.getMetadata();
        for (String key : List.of("chunkId", "parent_chunk_id")) {
            Object value = metadata.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                keys.add(String.valueOf(value).trim());
            }
        }
        for (String key : keys) {
            cache.computeIfAbsent(key, ignored -> new ArrayList<>()).add(parent);
        }
    }

    private static void collectChunkId(Document doc, Set<String> out) {
        if (doc != null && doc.getMetadata() != null) {
            Object cId = doc.getMetadata().get("chunkId");
            if (cId != null && !String.valueOf(cId).isBlank()) {
                out.add(String.valueOf(cId).trim());
            }
        }
    }

    private List<Document> attachInlineOwnerContext(List<Document> docs,
                                                    Map<String, List<Document>> parentsByChunkId) {
        List<Document> out = new ArrayList<>(docs.size());
        for (Document doc : docs) {
            if (doc == null || doc.getMetadata() == null || !isMemberType(String.valueOf(doc.getMetadata().getOrDefault("type", "")))) {
                out.add(doc);
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            if (meta.containsKey(RetrievalConstants.METADATA_OWNER_CONTEXT)) {
                out.add(doc);
                continue;
            }
            Object pIdObj = meta.get("parentChunkId");
            List<Document> parents = pIdObj != null ? parentsByChunkId.get(String.valueOf(pIdObj).trim()) : null;
            if (parents == null || parents.isEmpty()) {
                out.add(doc);
                continue;
            }
            Document owner = parents.get(0);
            Map<String, Object> ownerMeta = owner.getMetadata() != null ? owner.getMetadata() : Map.of();
            String pkg = String.valueOf(ownerMeta.getOrDefault("packageName", ""));
            String cls = String.valueOf(ownerMeta.getOrDefault("className", ""));
            String sig = String.valueOf(ownerMeta.getOrDefault("signature", ""));
            String fqn = !pkg.isBlank() && !cls.isBlank() ? pkg + "." + cls : cls;
            StringBuilder ctx = new StringBuilder();
            if (!fqn.isBlank()) {
                ctx.append(fqn);
            }
            if (!sig.isBlank()) {
                if (!ctx.isEmpty()) ctx.append(" | ");
                ctx.append(sig);
            }
            if (ctx.isEmpty()) {
                out.add(doc);
                continue;
            }
            Map<String, Object> updatedMeta = new LinkedHashMap<>(meta);
            updatedMeta.put(RetrievalConstants.METADATA_OWNER_CONTEXT, ctx.toString());
            out.add(doc.mutate().metadata(updatedMeta).build());
        }
        return out;
    }

    private Document mergeDuplicatePreservingFrozenRef(Document target, Document incoming) {
        Object heuristicScore = target.getMetadata().get(RetrievalConstants.METADATA_FROZEN_HEURISTIC_SCORE);
        Object frozenScore = target.getMetadata() != null ? target.getMetadata().get(RetrievalConstants.METADATA_FROZEN_TEXT_SCORE) : null;
        Object frozenNorm = target.getMetadata() != null ? target.getMetadata().get(RetrievalConstants.METADATA_FROZEN_TEXT_NORM) : null;
        Object frozenRank = target.getMetadata() != null ? target.getMetadata().get(RetrievalConstants.METADATA_FROZEN_REF_RANK) : null;
        Object frozenOrder = target.getMetadata() != null ? target.getMetadata().get(RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER) : null;
        Object origin = target.getMetadata() != null ? target.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN) : null;
        Document merged = mergeDuplicate(target, incoming);
        if (frozenScore == null && frozenNorm == null && frozenRank == null && frozenOrder == null && origin == null) {
            return merged;
        }
        Map<String, Object> meta = new LinkedHashMap<>(merged.getMetadata() != null ? merged.getMetadata() : Map.of());
        if (heuristicScore != null) meta.put(RetrievalConstants.METADATA_FROZEN_HEURISTIC_SCORE, heuristicScore);
        if (frozenScore != null) meta.put(RetrievalConstants.METADATA_FROZEN_TEXT_SCORE, frozenScore);
        if (frozenNorm != null) meta.put(RetrievalConstants.METADATA_FROZEN_TEXT_NORM, frozenNorm);
        if (frozenRank != null) meta.put(RetrievalConstants.METADATA_FROZEN_REF_RANK, frozenRank);
        if (frozenOrder != null) meta.put(RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER, frozenOrder);
        if (origin != null) meta.put(RetrievalConstants.METADATA_CANDIDATE_ORIGIN, origin);
        return merged.mutate().metadata(meta).build();
    }

    // ── Helpers ───────────────────────────────────────────────

    /**
     * Determines whether the given chunk type represents a class member element
     * that is eligible for parent class context enrichment.
     *
     * @param type chunk type string
     * @return {@code true} if member type; {@code false} otherwise
     */
    private boolean isMemberType(String type) {
        return "METHOD".equals(type) || "CONSTRUCTOR".equals(type)
                || "FIELD".equals(type) || "METHOD_FRAGMENT".equals(type);
    }

    /**
     * Deduplicates a list of documents in first-wins encounter order using {@link #getDeduplicationKey(Document)}.
     * When duplicate candidates are encountered, merges the maximum dense score and route union into a mutated
     * survivor copy without mutating shared or original metadata maps. Handles null metadata maps gracefully.
     *
     * @param documents list of candidate documents
     * @return deduplicated list of documents in first-wins encounter order
     */
    private List<Document> deduplicate(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }

        Map<String, Integer> seenKeyToIndex = new HashMap<>();
        List<Document> deduplicated = new ArrayList<>();

        for (Document doc : documents) {
            if (doc == null) {
                continue;
            }
            var identity = GraphEvidenceMerger.keyForDocument(null, null, doc);
            String uniqueKey = identity.generationId().isBlank() ? getDeduplicationKey(doc)
                    : GraphEvidenceMerger.fusionIdentity(doc);
            Integer existingIndex = seenKeyToIndex.get(uniqueKey);

            if (existingIndex == null) {
                Document survivorCopy = createSurvivorCopy(doc);
                seenKeyToIndex.put(uniqueKey, deduplicated.size());
                deduplicated.add(survivorCopy);
            } else {
                Document survivor = deduplicated.get(existingIndex);
                if (!identity.generationId().isBlank() && !GraphEvidenceMerger.sameLogicalEntity(survivor, doc)) {
                    deduplicated.add(createSurvivorCopy(doc));
                } else {
                    Document updatedSurvivor = mergeDuplicate(survivor, doc);
                    deduplicated.set(existingIndex, updatedSurvivor);
                }
            }
        }

        return deduplicated;
    }

    /**
     * Creates a mutated survivor copy with defensive metadata and normalized denseScore and routes.
     */
    private Document createSurvivorCopy(Document doc) {
        Map<String, Object> origMeta = doc.getMetadata();
        Map<String, Object> safeMeta = new LinkedHashMap<>();
        if (origMeta != null) {
            safeMeta.putAll(origMeta);
        }

        Double denseScore = extractDenseScore(doc);
        if (denseScore != null) {
            safeMeta.put(RetrievalConstants.METADATA_DENSE_SCORE, denseScore);
        }
        Double sparseScore = extractSparseScore(doc);
        if (sparseScore != null) {
            safeMeta.put("sparse_score", sparseScore);
        }
        Double fusedScore = extractFusedScore(doc);
        if (fusedScore != null) {
            safeMeta.put(RetrievalConstants.METADATA_RRF_SCORE, fusedScore);
            safeMeta.put("rrf_score", fusedScore);
        }

        Set<String> routes = extractRoutes(safeMeta);
        safeMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);

        Double effectiveScore = (fusedScore != null) ? fusedScore :
                ((denseScore != null) ? denseScore :
                ((sparseScore != null) ? sparseScore : doc.getScore()));

        if (effectiveScore != null) {
            safeMeta.put("score", effectiveScore);
        }

        return doc.mutate()
                .metadata(safeMeta)
                .score(effectiveScore)
                .build();
    }

    private static final Pattern CANONICAL_PATH_PATTERN =
            Pattern.compile("(?i)(?:src/(?:main|test)/java/|proper_source/[^/]+/)(.*)");

    /**
     * Extracts canonical relative package path from a file path.
     */
    private String extractCanonicalPath(String filePath) {
        if (filePath == null || filePath.isBlank()) return "";
        String norm = filePath.replace('\\', '/').trim();
        int srcMainIdx = norm.indexOf("/src/main/java/");
        if (srcMainIdx >= 0) {
            return norm.substring(srcMainIdx + "/src/main/java/".length());
        }
        int srcTestIdx = norm.indexOf("/src/test/java/");
        if (srcTestIdx >= 0) {
            return norm.substring(srcTestIdx + "/src/test/java/".length());
        }
        for (String pkgPrefix : List.of("/com/", "/org/", "/net/", "/io/")) {
            int pkgIdx = norm.lastIndexOf(pkgPrefix);
            if (pkgIdx >= 0) {
                return norm.substring(pkgIdx + 1);
            }
        }
        Matcher m = CANONICAL_PATH_PATTERN.matcher(norm);
        if (m.find()) {
            return m.group(1);
        }
        return norm;
    }

    /**
     * Determines whether a document originates from canonical production source (/src/main/)
     * rather than test fixtures or sample repositories.
     */
    private boolean isProductionDocument(Document doc) {
        if (doc == null || doc.getMetadata() == null) return false;
        String filePath = String.valueOf(doc.getMetadata().getOrDefault("filePath", ""))
                .toLowerCase(Locale.ROOT).replace('\\', '/');
        return filePath.contains("/src/main/") && !filePath.contains("/src/test/") && !filePath.contains("test_sourcecode");
    }

    /**
     * Merges a duplicate candidate into an existing survivor copy by unioning routes and taking
     * the maximum dense score into a newly mutated survivor document without altering shared maps.
     * Prefers production document over test fixture document when merging duplicates.
     */
    private Document mergeDuplicate(Document survivor, Document duplicate) {
        if (!GraphEvidenceMerger.compatibleScope(survivor, duplicate)) return survivor;
        boolean sameEntity = GraphEvidenceMerger.sameLogicalEntity(survivor, duplicate);
        var survivorIdentity = GraphEvidenceMerger.keyForDocument(null, null, survivor);
        var duplicateIdentity = GraphEvidenceMerger.keyForDocument(null, null, duplicate);
        if (!sameEntity && (!survivorIdentity.generationId().isBlank() || !duplicateIdentity.generationId().isBlank())) return survivor;
        Document base = survivor;
        if (!isProductionDocument(survivor) && isProductionDocument(duplicate)) {
            base = duplicate;
        }

        Double survivorDense = extractDenseScore(survivor);
        Double duplicateDense = extractDenseScore(duplicate);
        Double maxDense = null;
        if (survivorDense != null && duplicateDense != null) {
            maxDense = Math.max(survivorDense, duplicateDense);
        } else if (survivorDense != null) {
            maxDense = survivorDense;
        } else if (duplicateDense != null) {
            maxDense = duplicateDense;
        }

        Double survivorSparse = extractSparseScore(survivor);
        Double duplicateSparse = extractSparseScore(duplicate);
        Double maxSparse = null;
        if (survivorSparse != null && duplicateSparse != null) {
            maxSparse = Math.max(survivorSparse, duplicateSparse);
        } else if (survivorSparse != null) {
            maxSparse = survivorSparse;
        } else if (duplicateSparse != null) {
            maxSparse = duplicateSparse;
        }

        Double survivorFused = extractFusedScore(survivor);
        Double duplicateFused = extractFusedScore(duplicate);
        Double maxFused = null;
        if (survivorFused != null && duplicateFused != null) {
            maxFused = Math.max(survivorFused, duplicateFused);
        } else if (survivorFused != null) {
            maxFused = survivorFused;
        } else if (duplicateFused != null) {
            maxFused = duplicateFused;
        }

        Set<String> survivorRoutes = extractRoutes(survivor.getMetadata());
        Set<String> duplicateRoutes = extractRoutes(duplicate.getMetadata());
        Set<String> unionRoutes = new LinkedHashSet<>(survivorRoutes);
        unionRoutes.addAll(duplicateRoutes);

        Map<String, Object> mergedMeta = new LinkedHashMap<>();
        if (base.getMetadata() != null) {
            mergedMeta.putAll(base.getMetadata());
        }
        if (maxDense != null) {
            mergedMeta.put(RetrievalConstants.METADATA_DENSE_SCORE, maxDense);
        }
        if (maxSparse != null) {
            mergedMeta.put("sparse_score", maxSparse);
        }
        if (maxFused != null) {
            mergedMeta.put(RetrievalConstants.METADATA_RRF_SCORE, maxFused);
            mergedMeta.put("rrf_score", maxFused);
        }
        mergedMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, unionRoutes);

        // Preserve RRF rank/provenance metadata when an exact SQL metadata match appears before its fused duplicate
        Document fusionDonor = null;
        if (duplicateFused != null && (survivorFused == null || duplicateFused > survivorFused)) {
            fusionDonor = duplicate;
        } else if (survivorFused != null) {
            fusionDonor = survivor;
        }
        if (fusionDonor != null && fusionDonor.getMetadata() != null) {
            Map<String, Object> donorMeta = fusionDonor.getMetadata();
            for (String key : List.of(
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, "fusion_provenance",
                    RetrievalConstants.METADATA_TEXT_RRF_SCORE, "text_rrf_score",
                    RetrievalConstants.METADATA_RRF_RANK, "rrf_rank",
                    RetrievalConstants.METADATA_DENSE_RANK, "dense_rank",
                    RetrievalConstants.METADATA_SPARSE_RANK, "sparse_rank",
                    RetrievalConstants.METADATA_GRAPH_RANK, "graph_rank",
                    RetrievalConstants.METADATA_GRAPH_SCORE, "graph_score",
                    RetrievalConstants.METADATA_GRAPH_HOP,
                    RetrievalConstants.METADATA_GRAPH_STATUS)) {
                if (donorMeta.containsKey(key)) {
                    mergedMeta.put(key, donorMeta.get(key));
                }
            }
        }
        for (String statusKey : List.of(RetrievalConstants.METADATA_RETRIEVAL_STATUS, RetrievalConstants.METADATA_DEGRADED_REASON)) {
            if (!mergedMeta.containsKey(statusKey) && duplicate.getMetadata() != null && duplicate.getMetadata().containsKey(statusKey)) {
                mergedMeta.put(statusKey, duplicate.getMetadata().get(statusKey));
            }
        }

        if (sameEntity) {
            GraphEvidenceMerger.mergeEvidence(mergedMeta, survivor.getMetadata());
            GraphEvidenceMerger.mergeEvidence(mergedMeta, duplicate.getMetadata());
        }

        Double effectiveScore = (maxFused != null) ? maxFused :
                ((maxDense != null) ? maxDense :
                ((maxSparse != null) ? maxSparse : base.getScore()));

        if (effectiveScore != null) {
            mergedMeta.put("score", effectiveScore);
        }

        return base.mutate()
                .metadata(mergedMeta)
                .score(effectiveScore)
                .build();
    }

    /**
     * Extracts dense score from a document's metadata or score property.
     * Prevents treating RRF fused scores or sparse-only BM25 scores as dense scores.
     */
    private Double extractDenseScore(Document doc) {
        if (doc == null) return null;
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Object ds = meta.get(RetrievalConstants.METADATA_DENSE_SCORE);
            if (ds instanceof Number num) {
                return num.doubleValue();
            }
        }
        // If document is fused with RRF, doc.getScore() and score are RRF scores, not dense scores
        if (meta != null && (meta.containsKey(RetrievalConstants.METADATA_RRF_SCORE) || meta.containsKey("rrf_score"))) {
            return null;
        }
        // If document only came from sparse route with sparse_score and not vector route, not dense
        if (meta != null && meta.containsKey("sparse_score") && !extractRoutes(meta).contains(RetrievalConstants.ROUTE_VECTOR)) {
            return null;
        }
        // Never treat graph-only traversal score as a dense cosine score
        if (meta != null && (meta.containsKey(RetrievalConstants.METADATA_GRAPH_SCORE) || meta.containsKey("graph_score"))
                && !extractRoutes(meta).contains(RetrievalConstants.ROUTE_VECTOR)) {
            return null;
        }
        if (doc.getScore() != null) {
            return doc.getScore();
        }
        if (meta != null) {
            Object s = meta.get("score");
            if (s instanceof Number num) {
                return num.doubleValue();
            }
            Object dist = meta.get("distance");
            if (dist instanceof Number num) {
                return 1.0 - num.doubleValue();
            }
        }
        return null;
    }

    private Double extractFusedScore(Document doc) {
        if (doc == null) return null;
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Object rrf = meta.get(RetrievalConstants.METADATA_RRF_SCORE);
            if (rrf instanceof Number num) return num.doubleValue();
            Object rrf2 = meta.get("rrf_score");
            if (rrf2 instanceof Number num) return num.doubleValue();
        }
        return null;
    }

    private Double extractSparseScore(Document doc) {
        if (doc == null) return null;
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Object ss = meta.get("sparse_score");
            if (ss instanceof Number num) return num.doubleValue();
        }
        return null;
    }

    /**
     * Extracts retrieval routes from metadata safely without throwing on non-collections or nulls.
     */
    @SuppressWarnings("unchecked")
    private static Set<String> extractRoutes(Map<String, Object> metadata) {
        if (metadata == null) {
            return new LinkedHashSet<>();
        }
        Object routesObj = metadata.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        if (routesObj instanceof Collection<?> coll) {
            Set<String> set = new LinkedHashSet<>();
            for (Object item : coll) {
                if (item != null) {
                    set.add(item.toString());
                }
            }
            return set;
        } else if (routesObj instanceof String str && !str.isBlank()) {
            return new LinkedHashSet<>(List.of(str));
        }
        return new LinkedHashSet<>();
    }

    /**
     * Computes a deterministic deduplication key for a document based on repository ID,
     * file path, line boundaries, chunk type, and signature/identity. Safely handles null metadata maps.
     * Keeps distinct package summaries and distinct equal-span fragments separate.
     *
     * @param doc document to generate key for
     * @return deduplication key formatted safely per type
     */
    private String getDeduplicationKey(Document doc) {
        if (doc == null) {
            return "";
        }
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) {
            return doc.getId() != null ? doc.getId() : String.valueOf(doc.hashCode());
        }
        String repoId = String.valueOf(meta.getOrDefault("repositoryId", "default"));
        String type = String.valueOf(meta.getOrDefault("type", ""));

        if (meta.containsKey("parent_chunk_id") && meta.get("chunkId") != null) {
            return repoId + ":" + meta.get("chunkId");
        }

        // Package summaries have no filePath/line range, key by package identity
        if ("PACKAGE".equalsIgnoreCase(type)) {
            String pkg = meta.containsKey("packageName") && meta.get("packageName") != null
                    ? String.valueOf(meta.get("packageName"))
                    : String.valueOf(meta.getOrDefault("elementName", ""));
            return repoId + ":PACKAGE:" + pkg;
        }

        String filePath = String.valueOf(meta.getOrDefault("filePath", ""));
        String canonicalPath = extractCanonicalPath(filePath);

        // Method fragments: key by chunkId / logicalId or fragment coordinates to keep equal-span fragments distinct
        if ("METHOD_FRAGMENT".equalsIgnoreCase(type)) {
            Object chunkId = meta.get("chunkId");
            if (chunkId != null && !String.valueOf(chunkId).isBlank()) {
                return repoId + ":" + canonicalPath + ":METHOD_FRAGMENT:" + String.valueOf(chunkId).trim();
            }
            Object logicalId = meta.get("logicalId");
            if (logicalId != null && !String.valueOf(logicalId).isBlank()) {
                return repoId + ":" + canonicalPath + ":METHOD_FRAGMENT:" + String.valueOf(logicalId).trim();
            }
            String fragIdx = String.valueOf(meta.getOrDefault("fragmentIndex", "0"));
            String elem = String.valueOf(meta.getOrDefault("elementName", ""));
            return repoId + ":" + canonicalPath + ":METHOD_FRAGMENT:" + elem + "#frag" + fragIdx;
        }

        // Methods, constructors, and fields: include signature or element name to keep overloads distinct
        String startLine = String.valueOf(meta.getOrDefault("startLine", "0"));
        String endLine = String.valueOf(meta.getOrDefault("endLine", "0"));
        String sig = String.valueOf(meta.getOrDefault("signature", ""));
        String elem = String.valueOf(meta.getOrDefault("elementName", ""));
        String memberKey = !sig.isBlank() ? sig : elem;

        return String.format("%s:%s:%s:%s:%s:%s", repoId, canonicalPath, startLine, endLine, type, memberKey);
    }

    private static List<String> extractGraphTriplets(Map<String, Object> metadata) {
        if (metadata == null) {
            return List.of();
        }
        Object raw = metadata.get(RetrievalConstants.METADATA_GRAPH_TRIPLETS);
        if (!(raw instanceof Collection<?> coll) || coll.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(coll.size());
        for (Object item : coll) {
            if (item != null && !item.toString().isBlank()) {
                out.add(item.toString().trim());
            }
        }
        return out;
    }
}
