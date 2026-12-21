package com.shravan.jcode_intelligence.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.EdgeTraversalProfile;
import com.shravan.jcode_intelligence.graph.GraphCoherenceResult;
import com.shravan.jcode_intelligence.graph.GraphTraversalHit;
import com.shravan.jcode_intelligence.graph.GraphTraversalOptions;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import com.shravan.jcode_intelligence.model.calls.CallTarget;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.service.calls.CallTargetParser;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.config.VectorStoreConfig;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.shravan.jcode_intelligence.sparse.fusion.ReciprocalRankFusion;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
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
        triggerBestEffortGraphWarm(repositoryId);
        int rawTopK = resolveEffectiveRawTopK(intent, requestedTopK);
        RetrievalStrategy effectiveStrategy = resolveStrategy(strategy);
        AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome = new AtomicReference<>();

        List<Document> docs = switch (intent) {
            case METHOD -> retrieveForMethod(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
            case CLASS -> retrieveForClass(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
            case PACKAGE -> retrieveForPackage(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
            case ARCHITECTURE -> retrieveForArchitecture(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
            case WORKFLOW -> retrieveForWorkflow(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
            case RELATIONSHIP -> retrieveForRelationship(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
            case SEARCH -> retrieveForSearch(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
            case DESIGN -> retrieveForDesign(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
            case UNKNOWN -> retrieveForUnknown(query, rawTopK, repositoryId, effectiveStrategy, queryGraphOutcome);
        };
        if (effectiveStrategy == RetrievalStrategy.HYBRID
                && retrievalConfig != null
                && retrievalConfig.isGraphEnabled()
                && queryGraphOutcome.get() == null) {
            if (isUnenrichedForActiveSparseGeneration(repositoryId) && retrievalConfig.getGraphWeight(intent) > 0.0) {
                queryGraphOutcome.set(new CodeGraphService.GraphRetrievalOutcome(
                        GraphCoherenceResult.skippedUnenriched(
                                "Structural enrichment has not been built for repository '" + repositoryId + "'"),
                        List.of(),
                        List.of()));
            } else if (retrievalConfig.getGraphWeight(intent) <= 0.0) {
                queryGraphOutcome.set(new CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.jcode_intelligence.graph.GraphCoherenceResult.skippedByIntent(
                                "Graph expansion skipped for intent " + intent.name()
                                        + " (graphWeight=" + retrievalConfig.getGraphWeight(intent) + ")"),
                        List.of(),
                        List.of()));
            }
        }
        return new RetrievalOutcome(docs, queryGraphOutcome.get());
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
        boolean graphFeatureActive = (effectiveStrategy == RetrievalStrategy.HYBRID) && retrievalConfig.isGraphEnabled();
        List<String> querySymbols = (graphFeatureActive && symbolExtractor != null && query != null)
                ? symbolExtractor.extractAll(query)
                : List.of();
        List<Document> graphSeedDocs = graphFeatureActive
                ? combineGraphSeeds(intent, List.of(), denseCandidates, sparseCandidates)
                : List.of();
        GraphDispatchPolicy graphPolicy = resolveGraphDispatchPolicy(
                query, intent, graphFeatureActive, graphSeedDocs, querySymbols, candidateDepth);
        List<Document> graphCandidates = graphPolicy.allowGraph()
                ? fetchGraphCandidates(query, intent, graphSeedDocs, repositoryId, graphPolicy.graphBudget(),
                        graphPolicy.selectiveClassOrMethod(), null)
                : List.of();
        boolean graphContributes = graphPolicy.allowGraph() && !graphCandidates.isEmpty();
        double denseWeight = retrievalConfig.getDenseWeight(intent);
        double sparseWeight = retrievalConfig.getSparseWeight(intent);
        List<Document> rrfCandidates;
        if (effectiveStrategy == RetrievalStrategy.DENSE) {
            rrfCandidates = denseCandidates;
        } else if (effectiveStrategy == RetrievalStrategy.SPARSE) {
            rrfCandidates = sparseCandidates;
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
        List<Document> sqlCandidates = extractIntentSqlDocs(query, intent, repositoryId);

        // 5. Combine and Deduplicate
        List<Document> rawPool = new ArrayList<>(sqlCandidates.size() + rrfCandidates.size());
        rawPool.addAll(sqlCandidates);
        rawPool.addAll(rrfCandidates);
        List<Document> deduplicated = deduplicate(rawPool);

        // 6. Parent Enrichment
        List<Document> finalWithParents = enrichWithParentContext(deduplicated, repositoryId);
        int parentCount = Math.max(0, finalWithParents.size() - deduplicated.size());
        List<Document> parentDocs = (parentCount > 0)
                ? finalWithParents.subList(0, parentCount)
                : List.of();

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
    private static final int WORKFLOW_GRAPH_CANDIDATE_CAP = 12;
    private static final int RELATIONSHIP_GRAPH_CANDIDATE_CAP = 12;
    private static final int WORKFLOW_GRAPH_MAX_TIER = 1;
    private static final int SELECTIVE_CLASS_METHOD_MAX_HOPS = 1;
    private static final int SELECTIVE_CLASS_METHOD_MAX_TIER = 1;
    private static final int SELECTIVE_CLASS_METHOD_MAX_CANDIDATES = 6;

    private static final Pattern PURE_DEFINITION_OR_LOCATION_PATTERN = Pattern.compile(
            "^\\s*(?:where\\s+is\\s+\\S+(?:\\s+\\S+)?\\s+(?:located|implemented|defined)\\??"
                    + "|what\\s+is\\s+\\S+(?:\\s+class|\\s+interface)?\\??"
                    + "|explain\\s+\\S+\\s+class\\s+responsibilit\\w*\\??"
                    + "|which\\s+class\\s+represents\\b.*)\\s*$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern RELATIONAL_OR_BEHAVIORAL_CUE_PATTERN = Pattern.compile(
            "\\b(when\\s+is\\s+it\\s+thrown|thrown?|comput\\w*|resolv\\w*|resolution|delegat\\w*"
                    + "|implements?|implementing|implemented|extends?|extending|extended"
                    + "|calls?|uses?|used|contain\\w*|caller\\w*|invok\\w*)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern HIERARCHY_OR_CALLER_CUE_PATTERN = Pattern.compile(
            "\\b(hierarch\\w*|subclass\\w*|subtype\\w*|superclass\\w*|supertype\\w*|interface\\w*|abstract"
                    + "|overrid\\w*|implementations?|callee\\w*|dispatch\\w*)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private record GraphDispatchPolicy(
            boolean selectiveClassOrMethod,
            double effectiveGraphWeight,
            boolean allowGraph,
            int graphBudget
    ) {}

    private GraphDispatchPolicy resolveGraphDispatchPolicy(String query,
                                                         QueryIntent intent,
                                                         boolean graphFeatureActive,
                                                         List<Document> seedDocs,
                                                         List<String> querySymbols,
                                                         int rawTopK) {
        double configuredIntentGraphWeight = (retrievalConfig != null) ? retrievalConfig.getGraphWeight(intent) : 0.0;
        boolean selectiveClassOrMethod = graphFeatureActive
                && configuredIntentGraphWeight <= 0.0
                && shouldActivateSelectiveClassOrMethodGraph(query, intent, seedDocs, querySymbols);
        double effectiveGraphWeight = (configuredIntentGraphWeight > 0.0)
                ? configuredIntentGraphWeight
                : (selectiveClassOrMethod ? RetrievalConfig.SELECTIVE_CLASS_METHOD_GRAPH_WEIGHT : 0.0);
        boolean allowGraph = graphFeatureActive && effectiveGraphWeight > 0.0;
        int graphBudget = resolveGraphCandidateBudget(intent, rawTopK, selectiveClassOrMethod);
        return new GraphDispatchPolicy(selectiveClassOrMethod, effectiveGraphWeight, allowGraph, graphBudget);
    }

    private static int resolveGraphCandidateBudget(QueryIntent intent, int rawTopK, boolean selectiveClassOrMethod) {
        if (selectiveClassOrMethod) {
            return SELECTIVE_CLASS_METHOD_MAX_CANDIDATES;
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
        return fetchCandidatesAsync(query, rawTopK, repositoryId, strategy, intent, true, null, null, null);
    }

    private CompletableFuture<List<Document>> fetchCandidatesAsync(
            String query, int rawTopK, String repositoryId, RetrievalStrategy strategy, QueryIntent intent,
            boolean includeGraphExpansion, CompletableFuture<List<Document>> extraSeedFuture, String[] degradedCarrier,
            AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        RetrievalStrategy effectiveStrategy = resolveStrategy(strategy);

        return switch (effectiveStrategy) {
            case DENSE -> CompletableFuture.supplyAsync(
                    () -> filterStaleRevisions(performVectorSearch(query, rawTopK, repositoryId), repositoryId),
                    retrievalExecutor
            ).exceptionally(ex -> {
                log.warn("Vector candidate search failed: {}", ex.getMessage());
                return List.of();
            });

            case SPARSE -> CompletableFuture.supplyAsync(
                    () -> filterStaleRevisions(performSparseSearch(query, rawTopK, repositoryId), repositoryId),
                    retrievalExecutor
            ).exceptionally(ex -> {
                log.warn("Sparse candidate search failed: {}", ex.getMessage());
                return List.of();
            });

            case HYBRID -> {
                final Boolean callerGraphOverride = (retrievalConfig != null)
                        ? retrievalConfig.getGraphEnabledOverride()
                        : null;
                boolean sparseReady = isSparseGenerationReady(repositoryId);
                CompletableFuture<BranchResult> denseFuture = CompletableFuture.supplyAsync(
                        () -> new BranchResult(performVectorSearch(query, rawTopK, repositoryId), false),
                        retrievalExecutor
                ).exceptionally(ex -> {
                    log.warn("Dense branch failed in hybrid search: {}", ex.getMessage());
                    return new BranchResult(List.of(), true);
                });

                CompletableFuture<BranchResult> sparseFuture = sparseReady
                        ? CompletableFuture.supplyAsync(
                                () -> new BranchResult(performSparseSearch(query, rawTopK, repositoryId), false),
                                retrievalExecutor
                        ).exceptionally(ex -> {
                            log.warn("Sparse branch failed in hybrid search: {}", ex.getMessage());
                            return new BranchResult(List.of(), true);
                        })
                        : CompletableFuture.completedFuture(new BranchResult(List.of(), true));

                yield denseFuture.thenCombine(sparseFuture, (denseRes, sparseRes) -> {
                    Boolean previousWorkerOverride = (retrievalConfig != null)
                            ? retrievalConfig.getGraphEnabledOverride()
                            : null;
                    if (retrievalConfig != null) {
                        retrievalConfig.setGraphEnabledOverride(callerGraphOverride);
                    }
                    try {
                    List<Document> filteredDense = filterStaleRevisions(denseRes.documents(), repositoryId);
                    List<Document> filteredSparse = filterStaleRevisions(sparseRes.documents(), repositoryId);

                    boolean denseStale = !denseRes.documents().isEmpty() && filteredDense.isEmpty();
                    boolean denseFailed = denseRes.failed() || denseStale;

                    boolean sparseStale = !sparseRes.documents().isEmpty() && filteredSparse.isEmpty();
                    boolean sparseFailed = !sparseReady || sparseRes.failed() || sparseStale;

                    List<String> querySymbols = (symbolExtractor != null && query != null)
                            ? symbolExtractor.extractAll(query)
                            : List.of();
                    boolean graphFeatureActive = includeGraphExpansion && retrievalConfig.isGraphEnabled();
                    List<Document> extraSeeds = graphFeatureActive ? resolveExtraSeeds(extraSeedFuture) : List.of();

                    List<Document> activeDenseForGate = denseFailed ? List.of() : filteredDense;
                    List<Document> activeSparseForGate = sparseFailed ? List.of() : filteredSparse;
                    List<Document> gateSeedDocs = combineGraphSeeds(intent, extraSeeds, activeDenseForGate, activeSparseForGate);
                    GraphDispatchPolicy graphPolicy = resolveGraphDispatchPolicy(
                            query, intent, graphFeatureActive, gateSeedDocs, querySymbols, rawTopK);
                    boolean selectiveClassOrMethod = graphPolicy.selectiveClassOrMethod();
                    double effectiveGraphWeight = graphPolicy.effectiveGraphWeight();
                    boolean allowGraph = graphPolicy.allowGraph();
                    int graphBudget = graphPolicy.graphBudget();
                    double denseWeight = retrievalConfig.getDenseWeight(intent);
                    double sparseWeight = retrievalConfig.getSparseWeight(intent);

                    if (sparseFailed && !denseFailed) {
                        log.warn("Sparse index unready or failed for repository '{}'; reporting degraded dense-only retrieval", repositoryId);
                        String reason = "Sparse index generation is unavailable or unready for repository " + repositoryId;
                        if (degradedCarrier != null && degradedCarrier.length >= 2) {
                            degradedCarrier[0] = RetrievalConstants.STATUS_DEGRADED_SPARSE_UNAVAILABLE;
                            degradedCarrier[1] = reason;
                        }
                        List<Document> seedDocs = combineGraphSeeds(intent, extraSeeds, filteredDense, List.of());
                        List<Document> graphDocs = allowGraph
                                ? fetchGraphCandidates(query, intent, seedDocs, repositoryId, graphBudget, selectiveClassOrMethod, queryGraphOutcome)
                                : List.of();
                        boolean graphContributes = allowGraph && !graphDocs.isEmpty();
                        int fusionLimit = resolveFusionLimit(rawTopK, graphDocs.size(), graphContributes);
                        List<Document> base = graphContributes
                                ? rrf.fuse(filteredDense, List.of(), graphDocs, denseWeight, sparseWeight, effectiveGraphWeight, fusionLimit)
                                : filteredDense;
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
                        List<Document> seedDocs = combineGraphSeeds(intent, extraSeeds, List.of(), filteredSparse);
                        List<Document> graphDocs = allowGraph
                                ? fetchGraphCandidates(query, intent, seedDocs, repositoryId, graphBudget, selectiveClassOrMethod, queryGraphOutcome)
                                : List.of();
                        boolean graphContributes = allowGraph && !graphDocs.isEmpty();
                        int fusionLimit = resolveFusionLimit(rawTopK, graphDocs.size(), graphContributes);
                        List<Document> base = graphContributes
                                ? rrf.fuse(List.of(), filteredSparse, graphDocs, denseWeight, sparseWeight, effectiveGraphWeight, fusionLimit)
                                : filteredSparse;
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
                        List<Document> seedDocs = combineGraphSeeds(intent, extraSeeds, filteredDense, filteredSparse);
                        List<Document> graphDocs = allowGraph
                                ? fetchGraphCandidates(query, intent, seedDocs, repositoryId, graphBudget, selectiveClassOrMethod, queryGraphOutcome)
                                : List.of();
                        boolean graphContributes = allowGraph && !graphDocs.isEmpty();
                        int fusionLimit = resolveFusionLimit(rawTopK, graphDocs.size(), graphContributes);
                        List<Document> fused = graphContributes
                                ? rrf.fuse(filteredDense, filteredSparse, graphDocs, denseWeight, sparseWeight, effectiveGraphWeight, fusionLimit)
                                : rrf.fuse(filteredDense, filteredSparse, intent, fusionLimit);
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
                        }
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
        return fetchCandidates(query, rawTopK, repositoryId, strategy, intent, null);
    }

    private List<Document> fetchCandidates(
            String query, int rawTopK, String repositoryId, RetrievalStrategy strategy, QueryIntent intent,
            AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        try {
            return fetchCandidatesAsync(query, rawTopK, repositoryId, strategy, intent, true, null, null, queryGraphOutcome).join();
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
                                             AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        Optional<String> symbol = symbolExtractor.extract(query);

        CompletableFuture<List<Document>> metadataFuture = CompletableFuture.supplyAsync(
                () -> symbol.map(s -> {
                    List<Document> exact = lookupMethodBySymbol(s, repositoryId);
                    log.info("METHOD strategy: exact lookup for '{}' returned {} doc(s)", s, exact.size());
                    return exact;
                }).orElseGet(List::of),
                retrievalExecutor
        );

        String[] degradedCarrier = new String[2];
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.METHOD, true, metadataFuture, degradedCarrier, queryGraphOutcome);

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
                                            AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        Optional<String> symbol = symbolExtractor.extract(query);

        CompletableFuture<List<Document>> metadataFuture = CompletableFuture.supplyAsync(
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
                },
                retrievalExecutor
        );

        String[] degradedCarrier = new String[2];
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.CLASS, true, metadataFuture, degradedCarrier, queryGraphOutcome);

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
                                              AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        CompletableFuture<List<Document>> structuralFuture = CompletableFuture.supplyAsync(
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
                },
                retrievalExecutor
        );

        CompletableFuture<List<Document>> candidateFuture = (query != null && !query.isBlank())
                ? fetchCandidatesAsync(query, rawTopK, repositoryId, strategy, QueryIntent.PACKAGE, true, null, null, queryGraphOutcome)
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
                                                   AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        com.shravan.jcode_intelligence.model.ArchitectureContext context =
                architectureContextBuilder.buildContext(repositoryId);

        List<Document> structuralDocs = context.toFlatDocumentList();

        // Supplementary candidate search for specific terms in user query (e.g. "security", "jwt", "kafka")
        if (query != null && !query.isBlank()) {
            int candidateDepth = (config != null)
                    ? config.getEffectiveCandidateDepth(QueryIntent.ARCHITECTURE, rawTopK)
                    : Math.min(rawTopK, 5);
            List<Document> candidateDocs = fetchCandidates(query, candidateDepth, repositoryId, strategy, QueryIntent.ARCHITECTURE, queryGraphOutcome);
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
                                               AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        List<String> symbols = symbolExtractor.extractAll(query);

        List<String> boundedSymbols = symbols.stream().limit(3).toList();

        CompletableFuture<List<Document>> exactMetadataFuture = CompletableFuture.supplyAsync(
                () -> {
                    List<Document> exactDocs = new ArrayList<>();
                    for (String s : boundedSymbols) {
                        exactDocs.addAll(lookupByMetadata(s, repositoryId));
                    }
                    return exactDocs;
                },
                retrievalExecutor
        );

        CompletableFuture<List<Document>> classMembersFuture = CompletableFuture.supplyAsync(
                () -> {
                    List<Document> memberDocs = new ArrayList<>();
                    for (String s : boundedSymbols) {
                        memberDocs.addAll(lookupClassMembers(s, repositoryId));
                    }
                    return memberDocs;
                },
                retrievalExecutor
        );

        String[] degradedCarrier = new String[2];
        // Seed WORKFLOW graph traversal only from exact symbol declarations + top dense/sparse hits,
        // avoiding broad class-member fan-out that draws in unrelated AST hubs.
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.WORKFLOW, true, exactMetadataFuture, degradedCarrier, queryGraphOutcome);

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
                                                   AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        List<String> symbols = symbolExtractor.extractAll(query);

        final boolean allowCallSiteLookup = shouldLookupCallSitesForRelationship()
                && !(retrievalConfig != null && retrievalConfig.isGraphEnabled()
                        && isUnenrichedForActiveSparseGeneration(repositoryId));
        final Boolean callerCallSitesOverride = (retrievalConfig != null)
                ? retrievalConfig.getCallSitesEnabledOverride()
                : null;
        final Boolean callerGraphOverride = (retrievalConfig != null)
                ? retrievalConfig.getGraphEnabledOverride()
                : null;
        CompletableFuture<List<Document>> callSiteFuture = allowCallSiteLookup
                ? CompletableFuture.supplyAsync(
                        () -> {
                            Boolean prevCallSitesOverride = (retrievalConfig != null)
                                    ? retrievalConfig.getCallSitesEnabledOverride()
                                    : null;
                            Boolean prevGraphOverride = (retrievalConfig != null)
                                    ? retrievalConfig.getGraphEnabledOverride()
                                    : null;
                            if (retrievalConfig != null) {
                                retrievalConfig.setCallSitesEnabledOverride(callerCallSitesOverride);
                                retrievalConfig.setGraphEnabledOverride(callerGraphOverride);
                            }
                            try {
                                return lookupCallSiteCallerChunks(query, symbols, rawTopK, repositoryId);
                            } finally {
                                if (retrievalConfig != null) {
                                    retrievalConfig.setCallSitesEnabledOverride(prevCallSitesOverride);
                                    retrievalConfig.setGraphEnabledOverride(prevGraphOverride);
                                }
                            }
                        },
                        retrievalExecutor
                )
                : CompletableFuture.completedFuture(List.of());

        CompletableFuture<List<Document>> metadataFuture = CompletableFuture.supplyAsync(
                () -> {
                    List<Document> metaDocs = new ArrayList<>();
                    for (String s : symbols.stream().limit(3).toList()) {
                        List<Document> exact = lookupByMetadata(s, repositoryId);
                        metaDocs.addAll(exact);
                        log.info("RELATIONSHIP strategy: symbol '{}' returned {} doc(s)", s, exact.size());
                    }
                    return metaDocs;
                },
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
                query, rawTopK, repositoryId, strategy, QueryIntent.RELATIONSHIP, true, extraSeedsFuture, degradedCarrier, queryGraphOutcome);

        List<Document> results = new ArrayList<>();
        try {
            results.addAll(callSiteFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent call-site lookup failed in RELATIONSHIP strategy: {}", e.getMessage());
        }
        try {
            results.addAll(metadataFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent metadata lookup failed in RELATIONSHIP strategy: {}", e.getMessage());
        }
        try {
            results.addAll(candidateFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent candidate search failed in RELATIONSHIP strategy: {}", e.getMessage());
        }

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

    private List<Document> lookupCallSiteCallerChunks(String query,
                                                      List<String> symbols,
                                                      int rawTopK,
                                                      String repositoryId) {
        if (!shouldLookupCallSitesForRelationship()
                || callSiteIndexStore == null
                || repositoryId == null
                || repositoryId.isBlank()) {
            return List.of();
        }
        CallSiteIndexStore.IndexInspection inspection = callSiteIndexStore.inspectRepository(repositoryId);
        if (!inspection.isReady()) {
            return List.of();
        }

        Set<String> candidateTargets = new LinkedHashSet<>();
        if (symbols != null && !symbols.isEmpty()) {
            candidateTargets.add(symbols.get(0));
            for (String s : symbols) {
                candidateTargets.add(s);
            }
        }
        // Check if query contains a qualified form or method reference like Type.method or Type::method
        if (query != null) {
            for (String token : query.split("\\s+")) {
                String cleaned = token.replaceAll("[?.,!;:\"'`]+$", "");
                if (!cleaned.isBlank() && (cleaned.contains(".") || cleaned.contains("::") || cleaned.contains("("))) {
                    candidateTargets.add(cleaned);
                }
            }
        }

        Set<String> callerChunkIds = new LinkedHashSet<>();
        int bound = Math.max(rawTopK, 25);
        for (String candidate : candidateTargets) {
            try {
                CallTarget parsed = CallTargetParser.parse(candidate);
                CallSiteIndexStore.SearchResult sr = callSiteIndexStore.search(repositoryId, parsed, bound);
                if (sr.inspection().isReady() && !sr.isEmpty()) {
                    collectCallerChunkIds(sr.confirmedCalls(), callerChunkIds);
                    collectCallerChunkIds(sr.interfaceDispatchCandidates(), callerChunkIds);
                    collectCallerChunkIds(sr.methodReferences(), callerChunkIds);
                    collectCallerChunkIds(sr.relatedSpringUsages(), callerChunkIds);
                    collectCallerChunkIds(sr.unresolvedCandidates(), callerChunkIds);
                }
            } catch (IllegalArgumentException ignored) {
                // Skip non-target natural language tokens
            }
        }
        if (callerChunkIds.isEmpty()) {
            return List.of();
        }

        List<String> limitedChunkIds = callerChunkIds.stream().limit(bound).toList();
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
        for (Document doc : docs) {
            Object routesObj = doc.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
            List<String> routes = new ArrayList<>();
            if (routesObj instanceof Collection<?> c) {
                for (Object item : c) {
                    routes.add(String.valueOf(item));
                }
            }
            if (!routes.contains(RetrievalConstants.ROUTE_CALL_SITE)) {
                routes.add(RetrievalConstants.ROUTE_CALL_SITE);
            }
            doc.getMetadata().put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);
        }
        return docs;
    }

    private void collectCallerChunkIds(List<CallSiteRecord> records, Set<String> target) {
        for (CallSiteRecord r : records) {
            if (r.callerChunkId() != null && !r.callerChunkId().isBlank()) {
                target.add(r.callerChunkId());
            }
        }
    }

    /**
     * SEARCH: Metadata-first strategy.
     * 1. Exact match on className, methodName, elementName, signature
     * 2. Signature partial match (ILIKE)
     * 3. Strategy-aware candidate search as fallback
     */
    private List<Document> retrieveForSearch(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                             AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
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

        // 3. Candidate fallback
        if (results.isEmpty()) {
            List<Document> candidateDocs = fetchCandidates(query, rawTopK, repositoryId, strategy, QueryIntent.SEARCH, queryGraphOutcome);
            results.addAll(candidateDocs);
        }

        return enrichWithParentContext(deduplicate(results), repositoryId);
    }

    /**
     * DESIGN: CLASS + PACKAGE + INTERFACE. Avoids FIELD chunks.
     */
    private List<Document> retrieveForDesign(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                             AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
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
        List<Document> candidateDocs = fetchCandidates(query, rawTopK, repositoryId, strategy, QueryIntent.DESIGN, queryGraphOutcome);
        results.addAll(candidateDocs);

        return deduplicate(results);
    }

    /**
     * UNKNOWN: Generic hybrid retrieval (metadata + candidate search).
     * Executes metadata lookup and candidate search concurrently.
     */
    private List<Document> retrieveForUnknown(String query, int rawTopK, String repositoryId, RetrievalStrategy strategy,
                                              AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        Optional<String> symbol = symbolExtractor.extract(query);

        CompletableFuture<List<Document>> metadataFuture = CompletableFuture.supplyAsync(
                () -> {
                    List<Document> metaDocs = new ArrayList<>();
                    symbol.ifPresent(s -> {
                        List<Document> metadataResults = lookupByMetadata(s, repositoryId);
                        metaDocs.addAll(metadataResults);
                        log.info("UNKNOWN strategy: symbol '{}' metadata lookup returned {} doc(s)", s, metadataResults.size());
                    });
                    return metaDocs;
                },
                retrievalExecutor
        );

        String[] degradedCarrier = new String[2];
        CompletableFuture<List<Document>> candidateFuture = fetchCandidatesAsync(
                query, rawTopK, repositoryId, strategy, QueryIntent.UNKNOWN, true, metadataFuture, degradedCarrier, queryGraphOutcome);

        List<Document> results = new ArrayList<>();
        try {
            results.addAll(metadataFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent metadata lookup failed in UNKNOWN strategy: {}", e.getMessage());
        }
        try {
            results.addAll(candidateFuture.join());
        } catch (Exception e) {
            log.warn("Concurrent candidate search failed in UNKNOWN strategy: {}", e.getMessage());
        }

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
            String sql;
            Object[] params;

            if (repositoryId != null && !repositoryId.isBlank()) {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' IN ('CLASS', 'INTERFACE', 'RECORD', 'ENUM') " +
                      "AND (metadata->>'className' = ? OR metadata->>'elementName' = ?) " +
                      "AND metadata->>'repositoryId' = ?";
                params = new Object[]{className, className, repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " " +
                      "WHERE metadata->>'type' IN ('CLASS', 'INTERFACE', 'RECORD', 'ENUM') " +
                      "AND (metadata->>'className' = ? OR metadata->>'elementName' = ?)";
                params = new Object[]{className, className};
            }

            return executeQuery(sql, params);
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
                sql = "SELECT id, content, metadata FROM " + targetTableName + " WHERE metadata->>'chunkId' = ANY (?) AND metadata->>'repositoryId' = ?";
                params = new Object[]{idArray, repositoryId};
            } else {
                sql = "SELECT id, content, metadata FROM " + targetTableName + " WHERE metadata->>'chunkId' = ANY (?)";
                params = new Object[]{idArray};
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
        List<Document> docs = jdbcTemplate.query(sql, params, (rs, rowNum) -> {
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
        return filterStaleRevisions(docs, extractRepoIdFromParams(params));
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
        String normalized = (query != null) ? query.trim() : "";
        if (!normalized.isEmpty() && PURE_DEFINITION_OR_LOCATION_PATTERN.matcher(normalized).matches()) {
            return false;
        }
        if (!normalized.isEmpty() && RELATIONAL_OR_BEHAVIORAL_CUE_PATTERN.matcher(normalized).find()) {
            return true;
        }
        if (!seedsInterfaceOrAbstractType(seedDocs, querySymbols)) {
            return false;
        }
        if (!normalized.isEmpty() && HIERARCHY_OR_CALLER_CUE_PATTERN.matcher(normalized).find()) {
            return true;
        }
        return hasExplicitQueryTypeMention(normalized, seedDocs, querySymbols);
    }

    private GraphTraversalOptions buildGraphTraversalOptions(QueryIntent intent,
                                                             int maxCandidatesOverride,
                                                             EdgeTraversalProfile profile,
                                                             boolean selectiveClassOrMethod) {
        int configuredMaxCandidates = retrievalConfig.getGraphMaxCandidates();
        int configuredMaxVisited = retrievalConfig.getGraphMaxVisitedNodes();
        int maxCand = maxCandidatesOverride > 0
                ? Math.min(maxCandidatesOverride, configuredMaxCandidates)
                : configuredMaxCandidates;
        if (selectiveClassOrMethod) {
            maxCand = Math.min(maxCand, SELECTIVE_CLASS_METHOD_MAX_CANDIDATES);
        } else if (intent == QueryIntent.WORKFLOW) {
            maxCand = Math.min(maxCand, WORKFLOW_GRAPH_CANDIDATE_CAP);
        } else if (intent == QueryIntent.RELATIONSHIP) {
            maxCand = Math.min(maxCand, RELATIONSHIP_GRAPH_CANDIDATE_CAP);
        }
        maxCand = Math.min(maxCand, configuredMaxVisited);
        int maxHops = selectiveClassOrMethod
                ? SELECTIVE_CLASS_METHOD_MAX_HOPS
                : retrievalConfig.getGraphMaxHops();
        int maxTier = selectiveClassOrMethod
                ? Math.min(retrievalConfig.getGraphMaxTier(), SELECTIVE_CLASS_METHOD_MAX_TIER)
                : (intent == QueryIntent.WORKFLOW
                        ? Math.min(retrievalConfig.getGraphMaxTier(), WORKFLOW_GRAPH_MAX_TIER)
                        : retrievalConfig.getGraphMaxTier());
        return new GraphTraversalOptions(
                maxHops,
                retrievalConfig.getGraphHopDecay(),
                retrievalConfig.getGraphMinScoreThreshold(),
                maxTier,
                retrievalConfig.getGraphMaxFanoutPerNode(),
                configuredMaxVisited,
                maxCand,
                profile
        );
    }

    private List<Document> fetchGraphCandidates(String query,
                                                QueryIntent intent,
                                                List<Document> seedDocs,
                                                String repositoryId,
                                                int maxGraphDocs,
                                                AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        return fetchGraphCandidates(query, intent, seedDocs, repositoryId, maxGraphDocs, false, queryGraphOutcome);
    }

    private List<Document> fetchGraphCandidates(String query,
                                                QueryIntent intent,
                                                List<Document> seedDocs,
                                                String repositoryId,
                                                int maxGraphDocs,
                                                boolean selectiveClassOrMethod,
                                                AtomicReference<CodeGraphService.GraphRetrievalOutcome> queryGraphOutcome) {
        if (!retrievalConfig.isGraphEnabled()
                || codeGraphService == null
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
        List<String> seedNodeIds = extractSeedIds(seedDocs);
        List<String> querySymbols = (symbolExtractor != null && query != null)
                ? symbolExtractor.extractAll(query)
                : List.of();
        EdgeTraversalProfile profile = EdgeTraversalProfile.resolve(
                query, intent, seedsInterfaceOrAbstractType(seedDocs, querySymbols));

        CodeGraphService.GraphRetrievalOutcome outcome = codeGraphService.expandConnectedNodes(
                repositoryId, seedNodeIds, querySymbols,
                buildGraphTraversalOptions(intent, maxGraphDocs, profile, selectiveClassOrMethod));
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
        return hydrateGraphHits(repositoryId, genId, expGenId, hits, Set.of(), queryGraphOutcome);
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
        List<Document> fetched;
        try {
            String repo = repositoryId.trim();
            List<String> validUuidIds = new ArrayList<>(hitById.size());
            for (String rawId : hitById.keySet()) {
                String canonicalUuid = parseUuidString(rawId);
                if (canonicalUuid != null) {
                    validUuidIds.add(canonicalUuid);
                }
            }

            if (!validUuidIds.isEmpty()) {
                String[] uuidArray = validUuidIds.toArray(new String[0]);
                if (generationId != null && !generationId.isBlank()) {
                    String sql = "SELECT id::text AS id, content, metadata FROM " + targetTableName
                            + " WHERE id = ANY (?::uuid[]) AND metadata->>'repositoryId' = ?"
                            + " AND EXISTS (SELECT 1 FROM code_graph_nodes n WHERE n.repository_id = ?"
                            + " AND n.generation_id = ? AND n.node_id = " + targetTableName + ".id::text)";
                    fetched = executeQuery(sql, new Object[]{uuidArray, repo, repo, generationId.trim()}, RetrievalConstants.ROUTE_GRAPH);
                } else {
                    String sql = "SELECT id::text AS id, content, metadata FROM " + targetTableName
                            + " WHERE id = ANY (?::uuid[]) AND metadata->>'repositoryId' = ?";
                    fetched = executeQuery(sql, new Object[]{uuidArray, repo}, RetrievalConstants.ROUTE_GRAPH);
                }
            } else if (isMockJdbcWithoutDataSource()) {
                // Non-UUID synthetic IDs are only supported for unit-test/mock JdbcTemplates without a relational DataSource.
                String[] idArray = hitById.keySet().toArray(new String[0]);
                if (generationId != null && !generationId.isBlank()) {
                    String sql = "SELECT id::text AS id, content, metadata FROM " + targetTableName
                            + " WHERE id::text = ANY (?) AND metadata->>'repositoryId' = ?"
                            + " AND EXISTS (SELECT 1 FROM code_graph_nodes n WHERE n.repository_id = ?"
                            + " AND n.generation_id = ? AND n.node_id = " + targetTableName + ".id::text)";
                    fetched = executeQuery(sql, new Object[]{idArray, repo, repo, generationId.trim()}, RetrievalConstants.ROUTE_GRAPH);
                } else {
                    String sql = "SELECT id::text AS id, content, metadata FROM " + targetTableName
                            + " WHERE id::text = ANY (?) AND metadata->>'repositoryId' = ?";
                    fetched = executeQuery(sql, new Object[]{idArray, repo}, RetrievalConstants.ROUTE_GRAPH);
                }
            } else {
                log.debug("Skipping {} non-UUID graph neighbor ID(s) on PostgreSQL lookup for repository '{}'",
                        hitById.size(), repositoryId);
                return List.of();
            }
        } catch (Exception e) {
            log.warn("Graph neighbor vector_store lookup failed for '{}': {}; serving existing retrieval path",
                    repositoryId, e.getMessage());
            CodeGraphService.GraphRetrievalOutcome failed = new CodeGraphService.GraphRetrievalOutcome(
                    com.shravan.jcode_intelligence.graph.GraphCoherenceResult.failed(
                            "Graph neighbor document lookup failed: " + e.getMessage()),
                    List.of(),
                    List.of());
            recordGraphOutcome(queryGraphOutcome, failed);
            return List.of();
        }
        if (fetched == null || fetched.isEmpty()) {
            return List.of();
        }
        String requiredGen = (expectedGenerationId != null && !expectedGenerationId.isBlank())
                ? expectedGenerationId.trim()
                : (generationId != null && !generationId.isBlank() ? generationId.trim() : null);
        Map<String, Document> docById = new HashMap<>();
        for (Document doc : fetched) {
            if (doc == null || doc.getId() == null) {
                continue;
            }
            Object docGenObj = doc.getMetadata() != null
                    ? doc.getMetadata().get(RetrievalConstants.METADATA_GENERATION_ID) : null;
            if (requiredGen != null && docGenObj != null && !docGenObj.toString().isBlank()
                    && !requiredGen.equals(docGenObj.toString().trim())) {
                continue;
            }
            docById.putIfAbsent(doc.getId(), doc);
        }
        List<Document> ordered = new ArrayList<>(hitById.size());
        for (GraphTraversalHit hit : hitById.values()) {
            Document doc = docById.get(hit.nodeId());
            if (doc == null) {
                String canonicalUuid = parseUuidString(hit.nodeId());
                if (canonicalUuid != null) {
                    doc = docById.get(canonicalUuid);
                }
            }
            if (doc == null) {
                continue;
            }
            Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata() != null ? doc.getMetadata() : Map.of());
            meta.put(RetrievalConstants.METADATA_GRAPH_STATUS, "coherent");
            meta.put(RetrievalConstants.METADATA_GRAPH_SCORE, hit.score());
            meta.put("graph_score", hit.score());
            meta.put(RetrievalConstants.METADATA_GRAPH_HOP, hit.hops());
            if (!hit.triplets().isEmpty()) {
                meta.put(RetrievalConstants.METADATA_GRAPH_TRIPLETS, hit.triplets());
            }
            ordered.add(doc.mutate().metadata(meta).score(null).build());
        }
        List<Document> prodOnly = new ArrayList<>(ordered.size());
        for (Document d : ordered) {
            if (!isTestDocumentPath(d)) {
                prodOnly.add(d);
            }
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
        if (documents == null || documents.isEmpty()) {
            return documents;
        }

        if (config != null && (!config.isParentEnrichmentEnabled() || "DISABLED".equalsIgnoreCase(config.getParentSlotStrategy()))) {
            return documents;
        }

        Set<String> existingKeys = new HashSet<>();
        Set<String> existingChunkIds = new HashSet<>();
        for (Document doc : documents) {
            existingKeys.add(getDeduplicationKey(doc));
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
            Object cId = parent.getMetadata() != null ? parent.getMetadata().get("chunkId") : null;
            if (cId != null) {
                parentsByChunkId.computeIfAbsent(String.valueOf(cId), k -> new ArrayList<>()).add(parent);
            }
        }

        List<Document> parentDocuments = new ArrayList<>();
        for (String parentId : candidateParentIds) {
            List<Document> parents = parentsByChunkId.get(parentId);
            if (parents != null) {
                for (Document parent : parents) {
                    String parentKey = getDeduplicationKey(parent);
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
        }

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
            String uniqueKey = getDeduplicationKey(doc);
            Integer existingIndex = seenKeyToIndex.get(uniqueKey);

            if (existingIndex == null) {
                Document survivorCopy = createSurvivorCopy(doc);
                seenKeyToIndex.put(uniqueKey, deduplicated.size());
                deduplicated.add(survivorCopy);
            } else {
                Document survivor = deduplicated.get(existingIndex);
                Document updatedSurvivor = mergeDuplicate(survivor, doc);
                deduplicated.set(existingIndex, updatedSurvivor);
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

        boolean sameDocId = survivor.getId() != null && survivor.getId().equals(duplicate.getId());
        if (sameDocId) {
            Set<String> unionTriplets = new LinkedHashSet<>(extractGraphTriplets(survivor.getMetadata()));
            unionTriplets.addAll(extractGraphTriplets(duplicate.getMetadata()));
            if (!unionTriplets.isEmpty()) {
                mergedMeta.put(RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.copyOf(unionTriplets));
            }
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
    private Set<String> extractRoutes(Map<String, Object> metadata) {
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
