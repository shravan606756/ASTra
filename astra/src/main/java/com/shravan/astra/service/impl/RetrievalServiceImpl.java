package com.shravan.astra.service.impl;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.service.RetrievalService;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.reranking.CrossEncoderReranker;
import com.shravan.astra.service.reranking.RerankingStrategy;
import com.shravan.astra.service.retrieval.QueryIntentClassifier;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import com.shravan.astra.service.retrieval.RetrievalReranker;
import com.shravan.astra.service.retrieval.RetrievalStrategySelector;
import com.shravan.astra.service.retrieval.StructuralQueryPlanner;
import com.shravan.astra.service.retrieval.SymbolExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Intent-aware retrieval service that orchestrates the retrieval pipeline:
 *
 * <pre>
 *   User Query
 *       │
 *       ▼
 *   QueryIntentClassifier  →  QueryIntent
 *       │
 *       ▼
 *   RetrievalStrategySelector  (intent-specific candidate retrieval & route tagging)
 *       │
 *       ▼
 *   RerankingStrategy (heuristic scoring with normalized retrieval & completeness terms)
 *       │
 *       ▼
 *   Ranked Documents & Stage Diagnostics
 * </pre>
 *
 * <p>When {@code ChatMode.AUTO} is used, the service classifies the query intent
 * automatically. Explicit modes (EXPLAIN_CLASS, EXPLAIN_METHOD, etc.) map
 * directly to their corresponding intents, bypassing classification.
 */
@Service
public class RetrievalServiceImpl implements RetrievalService {

    private static final Logger log = LoggerFactory.getLogger(RetrievalServiceImpl.class);

    private final QueryIntentClassifier intentClassifier;
    private final RetrievalStrategySelector strategySelector;
    private final RetrievalReranker reranker;
    private final SymbolExtractor symbolExtractor;
    private final IntentRetrievalConfig config;
    private final RetrievalConfig retrievalConfig;
    private final Map<String, RerankingStrategy> rerankingStrategies;

    public RetrievalServiceImpl(QueryIntentClassifier intentClassifier,
                                RetrievalStrategySelector strategySelector,
                                RetrievalReranker reranker,
                                SymbolExtractor symbolExtractor,
                                IntentRetrievalConfig config) {
        this(intentClassifier, strategySelector, reranker, symbolExtractor, config, null, null);
    }

    public RetrievalServiceImpl(QueryIntentClassifier intentClassifier,
                                RetrievalStrategySelector strategySelector,
                                RetrievalReranker reranker,
                                SymbolExtractor symbolExtractor,
                                IntentRetrievalConfig config,
                                RetrievalConfig retrievalConfig) {
        this(intentClassifier, strategySelector, reranker, symbolExtractor, config, retrievalConfig, null);
    }

    @Autowired
    public RetrievalServiceImpl(QueryIntentClassifier intentClassifier,
                                RetrievalStrategySelector strategySelector,
                                RetrievalReranker reranker,
                                SymbolExtractor symbolExtractor,
                                IntentRetrievalConfig config,
                                @Autowired(required = false) RetrievalConfig retrievalConfig,
                                @Autowired(required = false) List<RerankingStrategy> strategies) {
        this.intentClassifier = intentClassifier;
        this.strategySelector = strategySelector;
        this.reranker = reranker;
        this.symbolExtractor = symbolExtractor;
        this.config = config;
        this.retrievalConfig = (retrievalConfig != null) ? retrievalConfig : new RetrievalConfig();
        this.rerankingStrategies = new LinkedHashMap<>();

        if (strategies != null) {
            for (RerankingStrategy s : strategies) {
                if (s != null && s.name() != null) {
                    this.rerankingStrategies.put(s.name().toLowerCase(Locale.ROOT), s);
                    this.rerankingStrategies.put(s.name().toLowerCase(Locale.ROOT).replace('_', '-'), s);
                }
            }
        }
        if (reranker != null) {
            String name = null;
            try {
                name = reranker.name();
            } catch (Exception ignored) {}
            if (name == null || name.isBlank()) {
                name = "heuristic";
            }
            this.rerankingStrategies.putIfAbsent(name.toLowerCase(Locale.ROOT), reranker);
            this.rerankingStrategies.putIfAbsent(name.toLowerCase(Locale.ROOT).replace('_', '-'), reranker);
        }
    }

    // ── Primary Entry Points ──────────────────────────────────

    @Override
    public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                        ChatMode mode, RetrievalStrategy strategy,
                                                        String rerankingStrategyName) {
        return retrieveInternal(query, topK, 0, repositoryId, mode, strategy, rerankingStrategyName);
    }

    @Override
    public RetrievalDiagnostics retrieveWithDiagnostics(String query, int candidateInputCap, int outputTopK,
                                                        String repositoryId, ChatMode mode, RetrievalStrategy strategy,
                                                        String rerankingStrategyName) {
        if (candidateInputCap <= 0 || outputTopK <= 0) {
            throw new IllegalArgumentException("Benchmark candidate input cap and output depth must be positive");
        }
        return retrieveInternal(query, outputTopK, candidateInputCap, repositoryId, mode, strategy, rerankingStrategyName);
    }

    private RetrievalDiagnostics retrieveInternal(String query, int topK, int candidateInputCap,
                                                  String repositoryId, ChatMode mode, RetrievalStrategy strategy,
                                                  String rerankingStrategyName) {
        long startTime = System.currentTimeMillis();

        // Step 1: Resolve intent
        ChatMode effectiveMode = (mode == null) ? ChatMode.AUTO : mode;
        QueryIntent intent = resolveIntent(query, effectiveMode);

        // Step 1.5: Resolve effective retrieval strategy
        RetrievalStrategy effectiveStrategy = (strategy != null) ? strategy
                : (retrievalConfig != null ? retrievalConfig.getStrategy() : RetrievalStrategy.DENSE);

        // Step 1.6: Resolve reranking strategy (rejecting unknown names)
        RerankingStrategy selectedReranker = (config != null || (rerankingStrategies != null && !rerankingStrategies.isEmpty()))
                ? resolveReranker(rerankingStrategyName)
                : reranker;

        // Step 1.7: Build immutable StructuralQueryPlan once at request entry
        StructuralQueryPlan plan = !EvaluationScope.mechanisms().queryPlanningEnabled()
                ? new StructuralQueryPlan(query, intent, List.of(), List.of())
                : (strategySelector != null)
                ? strategySelector.preparePlan(query, intent, repositoryId)
                : null;
        if (plan == null) {
            plan = StructuralQueryPlanner.plan(query, intent);
        }

        var trace = EvaluationScope.trace();
        if (trace != null) trace.plan = com.shravan.astra.model.benchmark.ExpectedQueryPlan.from(plan);
        boolean productionDepth = trace != null && EvaluationScope.current().options.productionDepth();
        int finalTopK = resolveFinalTopK(intent, plan, productionDepth ? 0 : topK);
        // Step 2: Execute intent-specific retrieval strategy
        long candidateStartTime = System.currentTimeMillis();
        List<Document> rawDocuments;
        com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome graphOutcome = null;
        if (strategySelector != null) {
            int selectorTopK = productionDepth ? finalTopK : (candidateInputCap > 0 ? candidateInputCap : topK);
            // Preserve intent-specific raw pools unless structural routing raised the default.
            if (selectorTopK <= 0 && config != null && finalTopK > config.getFinalTopK(intent)) {
                selectorTopK = finalTopK;
            }
            if (trace != null) trace.requestedDepth = selectorTopK;
            strategySelector.clearLastGraphOutcome();
            strategySelector.setRequestedTopKOverride(selectorTopK);
            try {
                RetrievalStrategySelector.RetrievalOutcome outcome =
                        strategySelector.retrieveWithOutcome(plan, repositoryId, effectiveStrategy, selectorTopK);
                if (outcome != null) {
                    rawDocuments = outcome.documents();
                    graphOutcome = outcome.graphOutcome();
                } else {
                    rawDocuments = strategySelector.retrieve(query, intent, repositoryId, effectiveStrategy);
                    graphOutcome = strategySelector.consumeLastGraphOutcome();
                }
            } finally {
                strategySelector.clearRequestedTopKOverride();
                strategySelector.clearLastGraphOutcome();
            }
            if (rawDocuments == null) {
                rawDocuments = List.of();
            }
            log.info("Strategy '{}' with engine strategy '{}' retrieved {} raw document(s) for query: '{}'",
                    intent, effectiveStrategy, rawDocuments.size(), query);
        } else {
            rawDocuments = retrieve(query, topK, repositoryId, mode, strategy);
        }
        if (trace != null) trace.rawPoolSize = rawDocuments.size();
        if (candidateInputCap > 0 && rawDocuments.size() > candidateInputCap) {
            rawDocuments = new ArrayList<>(rawDocuments.subList(0, candidateInputCap));
        }
        long candidateDuration = System.currentTimeMillis() - candidateStartTime;

        // Compute candidate counts per retrieval route
        Map<String, Integer> routeCounts = computeRouteCounts(rawDocuments);

        // Step 3: Rerank with intent-aware weights using selected reranking strategy
        SymbolExtractor.ExtractedSymbols detailedSymbols = (symbolExtractor != null)
                ? symbolExtractor.extractDetailed(query)
                : new SymbolExtractor.ExtractedSymbols(Optional.empty(), List.of(), List.of(), List.of());
        String targetSymbol = detailedSymbols.primarySymbol().orElse(null);
        List<String> targetSymbols = detailedSymbols.allSymbols();
        long rerankStartTime = System.currentTimeMillis();
        List<Document> ranked;
        String actualRerankerName = (selectedReranker != null) ? selectedReranker.name() : "heuristic";
        String fallbackReason = null;
        int modelInputTokenLimit = 0;
        int rerankedPrefix = rawDocuments.size();

        if (selectedReranker != null) {
            if (selectedReranker instanceof CrossEncoderReranker ce) {
                CrossEncoderReranker.RerankOutcome outcome = ce.rerankWithReport(
                        rawDocuments, query, intent, targetSymbol, targetSymbols, finalTopK);
                if (outcome != null && outcome.documents() != null) {
                    ranked = outcome.documents();
                    CrossEncoderReranker.CrossEncoderReport rep = outcome.report();
                    if (rep != null) {
                        actualRerankerName = rep.actualReranker();
                        fallbackReason = rep.fallbackReason();
                        modelInputTokenLimit = rep.modelInputTokenLimit();
                        rerankedPrefix = rep.rerankedPrefix();
                    } else {
                        actualRerankerName = ce.isInitialized() ? "cross-encoder" : "heuristic";
                        modelInputTokenLimit = ce.getSequenceLength();
                        rerankedPrefix = Math.min(rawDocuments.size(), ce.getMaxCandidates());
                    }
                } else {
                    ranked = ce.rerank(rawDocuments, query, intent, targetSymbol, targetSymbols, finalTopK);
                    actualRerankerName = ce.isInitialized() ? "cross-encoder" : "heuristic";
                    modelInputTokenLimit = ce.getSequenceLength();
                    rerankedPrefix = Math.min(rawDocuments.size(), ce.getMaxCandidates());
                }
            } else if (selectedReranker instanceof RetrievalReranker rr) {
                RetrievalStrategy prevStratOverride = (retrievalConfig != null)
                        ? retrievalConfig.getEffectiveStrategyOverride()
                        : null;
                if (retrievalConfig != null) {
                    retrievalConfig.setEffectiveStrategyOverride(effectiveStrategy);
                }
                try {
                    ranked = rr.rerank(rawDocuments, plan, targetSymbol, targetSymbols, finalTopK);
                } finally {
                    if (retrievalConfig != null) {
                        retrievalConfig.setEffectiveStrategyOverride(prevStratOverride);
                    }
                }
                actualRerankerName = selectedReranker.name();
                rerankedPrefix = rawDocuments.size();
            } else {
                ranked = selectedReranker.rerank(rawDocuments, query, intent, targetSymbol, targetSymbols, finalTopK);
                actualRerankerName = selectedReranker.name();
                rerankedPrefix = rawDocuments.size();
            }
        } else {
            ranked = rawDocuments;
        }
        if (candidateInputCap > 0 && ranked != null && ranked.size() > finalTopK) {
            ranked = new ArrayList<>(ranked.subList(0, finalTopK));
        }
        if (trace != null) {
            trace.pairs = "cross-encoder".equalsIgnoreCase(actualRerankerName) ? rerankedPrefix : 0;
            trace.sampleHeap();
        }
        long rerankDuration = System.currentTimeMillis() - rerankStartTime;

        long duration = System.currentTimeMillis() - startTime;

        String strategyResultName = (selectedReranker != null) ? selectedReranker.name() : "heuristic";
        if (strategyResultName == null || strategyResultName.isBlank()) {
            strategyResultName = (rerankingStrategyName != null && !rerankingStrategyName.isBlank())
                    ? rerankingStrategyName : "heuristic";
        }

        String graphStatus = (graphOutcome != null && graphOutcome.coherence() != null)
                ? graphOutcome.coherence().status() : null;
        String graphFallbackReason = (graphOutcome != null && graphOutcome.coherence() != null
                && !graphOutcome.isUsable()
                && !"SKIPPED_BY_INTENT".equalsIgnoreCase(graphStatus)
                && !"NOT_APPLICABLE_FOR_INTENT".equalsIgnoreCase(graphStatus))
                ? graphOutcome.coherence().reason() : null;

        // Step 4: Log retrieval analytics (Phase 10)
        logRetrievalAnalytics(query, intent, rawDocuments, ranked, duration, repositoryId, routeCounts, strategyResultName);

        return new RetrievalDiagnostics(
                ranked,
                rawDocuments,
                routeCounts,
                intent,
                effectiveStrategy,
                strategyResultName,
                duration,
                candidateDuration,
                rerankDuration,
                actualRerankerName,
                fallbackReason,
                modelInputTokenLimit,
                rerankedPrefix,
                graphStatus,
                graphFallbackReason
        );
    }

    @Override
    public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) {
        return retrieveWithDiagnostics(query, topK, repositoryId, mode, strategy, null).documents();
    }

    @Override
    public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) {
        return retrieve(query, topK, repositoryId, mode, null);
    }

    @Override
    public List<Document> retrieve(String query, int topK, String repositoryId) {
        return retrieve(query, topK, repositoryId, ChatMode.AUTO);
    }

    @Override
    public List<Document> retrieve(String query, int topK) {
        return retrieve(query, topK, null);
    }

    @Override
    public List<Document> retrieve(String query) {
        return retrieve(query, 0, null);
    }

    /**
     * Resolves the reranking strategy instance by name, falling back to configured default.
     * Throws {@link IllegalArgumentException} if an unrecognized strategy name is supplied.
     */
    private RerankingStrategy resolveReranker(String strategyName) {
        String name = (strategyName != null && !strategyName.isBlank())
                ? strategyName.trim()
                : (config != null ? config.getRerankingStrategy() : "heuristic");

        if (name == null || name.isBlank()) {
            name = "heuristic";
        }

        if (rerankingStrategies == null || rerankingStrategies.isEmpty()) {
            return reranker;
        }

        RerankingStrategy strategy = rerankingStrategies.get(name.toLowerCase(Locale.ROOT));
        if (strategy == null) {
            strategy = rerankingStrategies.get(name.toLowerCase(Locale.ROOT).replace('_', '-'));
        }
        if (strategy == null) {
            throw new IllegalArgumentException("Unknown reranking strategy: " + name);
        }
        return strategy;
    }

    /**
     * Computes candidate counts partitioned by retrieval route from document metadata.
     */
    private Map<String, Integer> computeRouteCounts(List<Document> documents) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (documents == null || documents.isEmpty()) {
            return counts;
        }

        for (Document doc : documents) {
            if (doc == null || doc.getMetadata() == null) {
                counts.merge("unknown", 1, Integer::sum);
                continue;
            }
            Object routesObj = doc.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
            if (routesObj instanceof Collection<?> coll && !coll.isEmpty()) {
                for (Object item : coll) {
                    if (item != null) {
                        counts.merge(item.toString(), 1, Integer::sum);
                    }
                }
            } else if (routesObj instanceof String str && !str.isBlank()) {
                counts.merge(str, 1, Integer::sum);
            } else {
                counts.merge("unknown", 1, Integer::sum);
            }
        }
        return counts;
    }

    /**
     * Returns the classified {@link QueryIntent} for a given query and mode.
     * Exposed for use by {@code ChatServiceImpl} to populate debug fields.
     */
    public QueryIntent classifyIntent(String query, ChatMode mode) {
        ChatMode effectiveMode = (mode == null) ? ChatMode.AUTO : mode;
        return resolveIntent(query, effectiveMode);
    }

    // ── Intent Resolution ─────────────────────────────────────

    /**
     * Maps explicit ChatMode to QueryIntent, or classifies automatically for AUTO.
     */
    private QueryIntent resolveIntent(String query, ChatMode mode) {
        return switch (mode) {
            case AUTO -> (intentClassifier != null) ? intentClassifier.classify(query) : QueryIntent.UNKNOWN;
            case EXPLAIN_CLASS -> QueryIntent.CLASS;
            case EXPLAIN_METHOD -> QueryIntent.METHOD;
            case ARCHITECTURE -> QueryIntent.ARCHITECTURE;
            case PROJECT_SUMMARY -> QueryIntent.ARCHITECTURE;
            case QUESTION_ANSWER -> QueryIntent.UNKNOWN;
            case WORKFLOW -> QueryIntent.WORKFLOW;
            case RELATIONSHIP, CALLS -> QueryIntent.RELATIONSHIP;
            case SEARCH -> QueryIntent.SEARCH;
            case DESIGN -> QueryIntent.DESIGN;
        };
    }

    /**
     * Resolves the final Top-K: explicit user/benchmark {@code userTopK > 0} always takes
     * precedence. Under production default depth ({@code userTopK <= 0}), promotes broad
     * {@code CLASS}/{@code METHOD} intents carrying a confident bound structural clause to the
     * corresponding {@code WORKFLOW} or {@code RELATIONSHIP} output depth floor.
     */
    int resolveFinalTopK(QueryIntent intent, StructuralQueryPlan plan, int userTopK) {
        if (userTopK > 0) {
            return userTopK;
        }
        int base = config != null ? config.getFinalTopK(intent) : 5;
        if (plan != null && plan.hasConfidentBoundStructuralClause() && config != null) {
            int structuralFloor = config.getFinalTopK(
                    plan.isWorkflowOnly() ? QueryIntent.WORKFLOW : QueryIntent.RELATIONSHIP);
            return Math.max(base, structuralFloor);
        }
        return base;
    }

    // ── Retrieval Analytics (Phase 10) ────────────────────────

    private void logRetrievalAnalytics(String query, QueryIntent intent,
                                        List<Document> rawDocs, List<Document> rankedDocs,
                                        long latencyMs, String repositoryId,
                                        Map<String, Integer> routeCounts, String rerankingStrategy) {
        Map<String, Integer> chunkTypeCounts = new LinkedHashMap<>();
        for (Document doc : rankedDocs) {
            if (doc != null && doc.getMetadata() != null) {
                String type = String.valueOf(doc.getMetadata().getOrDefault("type", "UNKNOWN"));
                chunkTypeCounts.merge(type, 1, Integer::sum);
            }
        }

        log.info("RETRIEVAL_ANALYTICS | query='{}' | intent={} | repository={} " +
                 "| rawCandidates={} | routes={} | rerankingStrategy={} | returned={} " +
                 "| chunkTypes={} | latencyMs={}",
                query, intent, repositoryId,
                rawDocs.size(), routeCounts, rerankingStrategy, rankedDocs.size(),
                chunkTypeCounts, latencyMs);
    }

    /**
     * Returns the chunk type breakdown for the given documents.
     * Used by ChatServiceImpl to populate debug fields.
     */
    public Map<String, Integer> computeChunkTypeCounts(List<Document> documents) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (documents == null) return counts;
        for (Document doc : documents) {
            if (doc != null && doc.getMetadata() != null) {
                String type = String.valueOf(doc.getMetadata().getOrDefault("type", "UNKNOWN"));
                counts.merge(type, 1, Integer::sum);
            }
        }
        return counts;
    }
}
