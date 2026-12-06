package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.service.reranking.RerankingStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Reranks retrieved documents using intent-aware heuristic scoring with candidate score normalization.
 *
 * <p>Scoring factors (combined additively):
 * <ol>
 *   <li><b>Chunk-type weight</b> — from {@link IntentRetrievalConfig} weight table, scaled ×10</li>
 *   <li><b>Channel-separated retrieval term</b> — normalizes {@code RRF}, {@code DENSE}, {@code SPARSE}, and
 *       un-fused {@code GRAPH} score families independently so incomparable numeric scales never compress or
 *       distort one another. {@code RRF}, {@code DENSE}, and {@code SPARSE} normalize per-channel to {@code [0, 1]}
 *       weighted by {@code w_retrieval} (plus a bounded consensus provenance boost for multi-branch hits);
 *       un-fused {@code GRAPH} scores are bounded to {@code [0, 0.35 * w_retrieval]} strictly below default
 *       {@code neutralRetrievalScore}. Unscored candidates receive {@code neutralRetrievalScore} when any
 *       scored candidate is present; skipped if entirely unscored.</li>
 *   <li><b>Exact symbol match</b> — +100 for elementName/methodName, +80 for className, +90 for fragment,
 *       weighted by {@code w_symbol}.</li>
 *   <li><b>Metadata completeness tie-breaker</b> — bounded strictly below {@code w_retrieval}, weighted by {@code w_completeness}.</li>
 *   <li><b>FIELD demotion</b> — −30 for FIELD chunks in ARCHITECTURE/DESIGN/PACKAGE intents (and zero FIELD in ARCHITECTURE).</li>
 * </ol>
 *
 * <p>Maintains stable ties and deterministic truncation to {@code finalTopK}.
 */
@Component("heuristicRerankingStrategy")
public class RetrievalReranker implements RerankingStrategy {

    private static final Logger log = LoggerFactory.getLogger(RetrievalReranker.class);
    private static final double MAX_UNFUSED_GRAPH_NORM = 0.35;
    private static final double CONSENSUS_PRIMARY_BONUS_RATIO = 0.40;
    private static final double CONSENSUS_PARTIAL_BONUS_RATIO = 0.20;

    private final IntentRetrievalConfig config;

    public RetrievalReranker(IntentRetrievalConfig config) {
        this.config = config;
    }

    @Override
    public String name() {
        return "heuristic";
    }

    @Override
    public List<Document> rerank(List<Document> documents, String query, QueryIntent intent,
                                  String targetSymbol, int finalTopK) {
        return rerank(documents, intent, targetSymbol, finalTopK);
    }

    /**
     * Reranks the given documents based on the classified intent and target symbol.
     *
     * @param documents    the retrieved documents to rerank
     * @param intent       the classified query intent
     * @param targetSymbol the primary code symbol extracted from the query (nullable)
     * @param finalTopK    the maximum number of documents to return
     * @return reranked and trimmed list of documents
     */
    @Override
    public List<Document> rerank(List<Document> documents, QueryIntent intent,
                                  String targetSymbol, int finalTopK) {
        List<String> symbols = (targetSymbol != null && !targetSymbol.isBlank())
                ? List.of(targetSymbol)
                : List.of();
        return rerankWithSymbols(documents, intent, targetSymbol, symbols, finalTopK);
    }

    @Override
    public List<Document> rerank(List<Document> documents, String query, QueryIntent intent,
                                 String targetSymbol, List<String> targetSymbols, int finalTopK) {
        return rerankWithSymbols(documents, intent, targetSymbol, targetSymbols, finalTopK);
    }

    /**
     * Backward-compatible overload without explicit primary symbol.
     */
    public List<Document> rerankWithSymbols(List<Document> documents, QueryIntent intent,
                                            List<String> targetSymbols, int finalTopK) {
        String primary = (targetSymbols != null && !targetSymbols.isEmpty()) ? targetSymbols.get(0) : null;
        return rerankWithSymbols(documents, intent, primary, targetSymbols, finalTopK);
    }

    /**
     * Reranks the given documents with multi-symbol role matching and parent slot policies.
     *
     * @param documents     retrieved documents to rerank
     * @param intent        query intent
     * @param primarySymbol primary target symbol extracted from query (nullable)
     * @param targetSymbols list of primary and secondary symbols extracted from the query
     * @param finalTopK     maximum documents to return
     * @return reranked and trimmed list of documents
     */
    public List<Document> rerankWithSymbols(List<Document> documents, QueryIntent intent,
                                            String primarySymbol, List<String> targetSymbols, int finalTopK) {
        if (documents == null || documents.isEmpty() || finalTopK <= 0) {
            return List.of();
        }

        Map<String, Double> weights = config.getChunkTypeWeights(intent);

        // Extract retrieval scores per channel so incomparable score families (RRF, dense, sparse, graph)
        // never distort each other's normalization bounds.
        List<ScoreExtraction> extractions = new ArrayList<>(documents.size());
        EnumMap<ScoreChannel, ChannelBounds> boundsByChannel = new EnumMap<>(ScoreChannel.class);
        boolean hasAnyScoredCandidate = false;

        for (Document doc : documents) {
            ScoreExtraction extraction = extractRetrievalScoreWithChannel(doc);
            extractions.add(extraction);
            if (extraction.isScored()) {
                hasAnyScoredCandidate = true;
                boundsByChannel.computeIfAbsent(extraction.channel(), ch -> new ChannelBounds())
                        .include(extraction.value());
            }
        }

        List<ScoredDocument> scored = new ArrayList<>(documents.size());
        for (int i = 0; i < documents.size(); i++) {
            Document doc = documents.get(i);
            if (doc == null) {
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            String type = (meta != null) ? String.valueOf(meta.getOrDefault("type", "")) : "";
            if (intent == QueryIntent.ARCHITECTURE && "FIELD".equalsIgnoreCase(type)) {
                continue; // Zero FIELD chunks for ARCHITECTURE!
            }
            double score = calculateScore(
                    doc, extractions.get(i), intent, primarySymbol, targetSymbols,
                    weights, hasAnyScoredCandidate, boundsByChannel);
            scored.add(new ScoredDocument(doc, score, i));
        }

        // Stable ties: preserve encounter order when scores are equal
        scored.sort((a, b) -> {
            int cmp = Double.compare(b.score, a.score);
            if (cmp != 0) {
                return cmp;
            }
            return Integer.compare(a.originalIndex, b.originalIndex);
        });

        List<Document> result = applyDiversityAndSlotPolicy(scored, targetSymbols, finalTopK);

        if (log.isDebugEnabled()) {
            logRankingDetails(scored, intent, finalTopK);
        }

        return result;
    }

    private List<Document> applyDiversityAndSlotPolicy(List<ScoredDocument> scored,
                                                       List<String> targetSymbols,
                                                       int finalTopK) {
        String slotStrategy = (config != null) ? config.getParentSlotStrategy() : IntentRetrievalConfig.BASELINE_PARENT_SLOT_STRATEGY;
        boolean reservedParentSlot = "RESERVED_SLOT".equalsIgnoreCase(slotStrategy);
        int maxParentSlots = (config != null) ? config.getMaxParentSlots() : IntentRetrievalConfig.BASELINE_MAX_PARENT_SLOTS;
        boolean diversity = (config != null) && config.isDiversityEnabled();
        int maxSiblings = (config != null)
                ? Math.max(1, config.getMaxSiblingChunks())
                : IntentRetrievalConfig.BASELINE_MAX_SIBLING_CHUNKS;

        List<Document> result = new ArrayList<>(Math.min(scored.size(), finalTopK));
        if (!reservedParentSlot && !diversity) {
            int limit = Math.min(scored.size(), finalTopK);
            for (int i = 0; i < limit; i++) {
                result.add(scored.get(i).document);
            }
            return result;
        }

        int parentCount = 0;
        List<ScoredDocument> deferredParents = new ArrayList<>();
        List<ScoredDocument> deferredPrimarySiblings = new ArrayList<>();
        List<ScoredDocument> peripheralGraphCandidates = new ArrayList<>();
        Map<String, Integer> siblingCounts = new HashMap<>();

        for (ScoredDocument sd : scored) {
            if (reservedParentSlot && isParentContextDocument(sd.document)) {
                if (parentCount < maxParentSlots && result.size() < finalTopK) {
                    result.add(sd.document);
                    parentCount++;
                } else {
                    deferredParents.add(sd);
                }
                continue;
            }
            if (!diversity) {
                if (result.size() < finalTopK) {
                    result.add(sd.document);
                }
                continue;
            }
            if (isPeripheralGraphOnly(sd.document, targetSymbols)) {
                peripheralGraphCandidates.add(sd);
                continue;
            }
            String siblingKey = buildSiblingKey(sd.document);
            int count = siblingCounts.getOrDefault(siblingKey, 0);
            if (count < maxSiblings) {
                if (result.size() < finalTopK) {
                    result.add(sd.document);
                    siblingCounts.put(siblingKey, count + 1);
                }
            } else {
                deferredPrimarySiblings.add(sd);
            }
        }

        // Admit deferred primary/target-class siblings before peripheral graph-only neighbors so
        // sibling diversity never drops target-class chunks when finalTopK is large.
        for (ScoredDocument ds : deferredPrimarySiblings) {
            if (result.size() >= finalTopK) break;
            result.add(ds.document);
        }

        if (!peripheralGraphCandidates.isEmpty() && result.size() < finalTopK) {
            List<ScoredDocument> deferredGraphSiblings = new ArrayList<>();
            for (ScoredDocument gs : peripheralGraphCandidates) {
                if (result.size() >= finalTopK) break;
                String siblingKey = buildSiblingKey(gs.document);
                int count = siblingCounts.getOrDefault(siblingKey, 0);
                if (count < maxSiblings) {
                    result.add(gs.document);
                    siblingCounts.put(siblingKey, count + 1);
                } else {
                    deferredGraphSiblings.add(gs);
                }
            }
            for (ScoredDocument dgs : deferredGraphSiblings) {
                if (result.size() >= finalTopK) break;
                result.add(dgs.document);
            }
        }

        for (ScoredDocument dp : deferredParents) {
            if (result.size() >= finalTopK) break;
            result.add(dp.document);
        }
        return result;
    }

    private boolean hasCallSiteRoute(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Object routes = doc.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        if (routes instanceof Collection<?> c && c.contains(RetrievalConstants.ROUTE_CALL_SITE)) {
            return true;
        }
        return routes instanceof String s && s.contains(RetrievalConstants.ROUTE_CALL_SITE);
    }

    private boolean isParentContextDocument(Document doc) {
        if (doc == null || doc.getMetadata() == null) return false;
        Map<String, Object> meta = doc.getMetadata();
        if (Boolean.TRUE.equals(meta.get("is_parent_context"))) return true;
        Object routes = meta.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        if (routes instanceof Collection<?> c && c.contains(RetrievalConstants.ROUTE_PARENT)) return true;
        if (routes instanceof String s && s.contains(RetrievalConstants.ROUTE_PARENT)) return true;
        return false;
    }

    private String buildSiblingKey(Document doc) {
        if (doc == null) {
            return "";
        }
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) {
            return "__doc__::" + (doc.getId() != null ? doc.getId() : System.identityHashCode(doc));
        }
        String packageName = meta.get("packageName") != null ? String.valueOf(meta.get("packageName")) : "";
        String filePath = meta.get("filePath") != null ? String.valueOf(meta.get("filePath")) : "";
        String className = meta.get("className") != null ? String.valueOf(meta.get("className")) : "";
        String elementName = meta.get("elementName") != null ? String.valueOf(meta.get("elementName")) : "";
        String type = meta.get("type") != null ? String.valueOf(meta.get("type")) : "";
        if (className.isBlank() && elementName.isBlank()) {
            return "__doc__::" + (doc.getId() != null ? doc.getId() : System.identityHashCode(doc));
        }
        String scope = !packageName.isBlank() ? packageName : (!filePath.isBlank() ? filePath : "");
        return scope + "::" + className + "::" + type + "::" + elementName;
    }

    private boolean isPeripheralGraphOnly(Document doc, List<String> targetSymbols) {
        if (doc == null) {
            return false;
        }
        if (targetSymbols != null && !targetSymbols.isEmpty()) {
            for (String symbol : targetSymbols) {
                if (computeSymbolBonus(doc, symbol) > 0.0) {
                    return false;
                }
            }
        }
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) {
            return false;
        }
        Set<String> routes = extractRouteSet(meta);
        if (routes.contains(RetrievalConstants.ROUTE_VECTOR)
                || routes.contains(RetrievalConstants.ROUTE_SPARSE)
                || routes.contains(RetrievalConstants.ROUTE_METADATA)
                || routes.contains(RetrievalConstants.ROUTE_CALL_SITE)) {
            return false;
        }
        Object provObj = firstNonNull(meta, RetrievalConstants.METADATA_FUSION_PROVENANCE, "fusion_provenance");
        if (provObj != null) {
            return RetrievalConstants.PROVENANCE_GRAPH_ONLY.equals(String.valueOf(provObj));
        }
        ScoreChannel channel = extractRetrievalScoreWithChannel(doc).channel();
        return channel == ScoreChannel.GRAPH || routes.contains(RetrievalConstants.ROUTE_GRAPH);
    }

    /**
     * Calculates the composite reranking score for a document.
     */
    private double calculateScore(Document doc, ScoreExtraction extraction, QueryIntent intent,
                                   String primarySymbol, List<String> targetSymbols, Map<String, Double> weights,
                                   boolean hasAnyScoredCandidate, EnumMap<ScoreChannel, ChannelBounds> boundsByChannel) {
        Map<String, Object> meta = doc.getMetadata();
        String type = (meta != null) ? String.valueOf(meta.getOrDefault("type", "")) : "";

        double score = 0.0;

        // Factor 1: Chunk-type weight (scaled ×10)
        Double typeWeight = weights.getOrDefault(type, 0.5);
        score += typeWeight * 10.0;

        // Factor 2: Channel-separated retrieval score + bounded consensus provenance calibration
        if (hasAnyScoredCandidate) {
            double retrievalFactor;
            if (!extraction.isScored()) {
                retrievalFactor = config.getNeutralRetrievalScore();
            } else if (extraction.channel() == ScoreChannel.GRAPH) {
                ChannelBounds bounds = boundsByChannel.get(ScoreChannel.GRAPH);
                double boundedRaw = clamp01(extraction.value());
                if (bounds != null && bounds.hasSpan()) {
                    double localMinMax = (extraction.value() - bounds.min) / (bounds.max - bounds.min);
                    retrievalFactor = MAX_UNFUSED_GRAPH_NORM * (0.5 * localMinMax + 0.5 * boundedRaw);
                } else {
                    retrievalFactor = MAX_UNFUSED_GRAPH_NORM * boundedRaw;
                }
            } else {
                ChannelBounds bounds = boundsByChannel.get(extraction.channel());
                double channelNorm = (bounds != null && bounds.hasSpan())
                        ? (extraction.value() - bounds.min) / (bounds.max - bounds.min)
                        : 1.0;
                retrievalFactor = channelNorm + resolveConsensusProvenanceRatio(meta);
            }
            score += config.getWRetrieval() * retrievalFactor;
        }

        // Factor 2b: Direct indexed call-site provenance bonus for RELATIONSHIP queries
        if (intent == QueryIntent.RELATIONSHIP && hasCallSiteRoute(doc)) {
            score += 25.0;
        }

        // Factor 3: Exact symbol match (distinguishing primary target vs secondary supporting symbols)
        if (targetSymbols != null && !targetSymbols.isEmpty()) {
            String effectivePrimary = (primarySymbol != null && !primarySymbol.isBlank())
                    ? primarySymbol
                    : targetSymbols.get(0);

            double primaryBonus = computeSymbolBonus(doc, effectivePrimary);
            boolean matchesPrimary = primaryBonus > 0.0;

            double secondaryBonusTotal = 0.0;
            int matchedSecondaryCount = 0;
            for (String targetSymbol : targetSymbols) {
                if (targetSymbol == null || targetSymbol.isBlank() || targetSymbol.equalsIgnoreCase(effectivePrimary)) {
                    continue;
                }
                double secBonus = computeSymbolBonus(doc, targetSymbol);
                if (secBonus > 0.0) {
                    secondaryBonusTotal += secBonus;
                    matchedSecondaryCount++;
                }
            }

            // Secondary matches provide supportive bonus (25% weight)
            double secondaryContribution = secondaryBonusTotal * 0.25;

            // Multi-symbol bonus for documents matching both primary target and secondary symbols
            double multiSymbolBonus = (matchesPrimary && matchedSecondaryCount > 0)
                    ? (config != null ? config.getSymbolBonusElement() * 0.25 : 25.0)
                    : 0.0;

            double totalSymbolBonus;
            if (matchesPrimary) {
                // Primary match takes precedence over secondary-only matches
                totalSymbolBonus = primaryBonus + secondaryContribution + multiSymbolBonus;
            } else {
                // Secondary-only match without primary symbol match
                totalSymbolBonus = secondaryContribution;
            }

            score += config.getWSymbol() * totalSymbolBonus;
        }

        // Factor 4: Metadata completeness tie-breaker (kept strictly below w_retrieval)
        double rawCompleteness = 0.0;
        if (meta != null) {
            if (meta.get("javadoc") != null && !String.valueOf(meta.get("javadoc")).isBlank()) {
                rawCompleteness += 5.0;
            }
            if (meta.get("signature") != null && !String.valueOf(meta.get("signature")).isBlank()) {
                rawCompleteness += 5.0;
            }
            if (meta.get("relationships") instanceof Map<?, ?> relMap && !relMap.isEmpty()) {
                rawCompleteness += 3.0;
            }
        }
        double normalizedCompleteness = rawCompleteness / 13.0;
        double maxAllowedCompleteness = Math.max(0.0, config.getWRetrieval() - 0.001);
        double effectiveWCompleteness = Math.min(config.getWCompleteness(), maxAllowedCompleteness);
        score += effectiveWCompleteness * normalizedCompleteness;

        // Factor 5: FIELD demotion for architectural intents
        if ("FIELD".equals(type) &&
                (intent == QueryIntent.ARCHITECTURE || intent == QueryIntent.DESIGN || intent == QueryIntent.PACKAGE)) {
            score -= 30.0;
        }

        // Factor 6: Production preference / test demotion
        if (meta != null) {
            String filePath = String.valueOf(meta.getOrDefault("filePath", "")).toLowerCase(Locale.ROOT).replace('\\', '/');
            if (filePath.contains("src/test/") || filePath.contains("/test/") || filePath.contains("test_sourcecode") || filePath.contains("-testing/")) {
                score -= (config != null ? config.getTestDemotion() : IntentRetrievalConfig.BASELINE_TEST_DEMOTION);
            }
        }

        return score;
    }

    /**
     * Computes the raw symbol match bonus of a candidate document against an individual symbol.
     */
    private double computeSymbolBonus(Document doc, String symbol) {
        if (symbol == null || symbol.isBlank() || doc == null) {
            return 0.0;
        }
        Map<String, Object> meta = doc.getMetadata();
        String elementName = (meta != null) ? String.valueOf(meta.getOrDefault("elementName", "")) : "";
        String methodName = (meta != null) ? String.valueOf(meta.getOrDefault("methodName", "")) : "";
        String className = (meta != null) ? String.valueOf(meta.getOrDefault("className", "")) : "";

        double elemBonus = (config != null) ? config.getSymbolBonusElement() : IntentRetrievalConfig.BASELINE_SYMBOL_BONUS_ELEMENT;
        double fragBonus = (config != null) ? config.getSymbolBonusFragment() : IntentRetrievalConfig.BASELINE_SYMBOL_BONUS_FRAGMENT;
        double classBonus = (config != null) ? config.getSymbolBonusClass() : IntentRetrievalConfig.BASELINE_SYMBOL_BONUS_CLASS;

        double bonus = 0.0;
        boolean elementMatched = false;
        if (symbol.equalsIgnoreCase(elementName) || symbol.equalsIgnoreCase(methodName)) {
            bonus += elemBonus;
            elementMatched = true;
        }
        if (symbol.equalsIgnoreCase(className)) {
            bonus += classBonus;
        }
        if (!elementMatched && elementName.startsWith(symbol + "#")) {
            bonus += fragBonus;
        }
        return bonus;
    }

    /**
     * Extracts retrieval score together with its score channel, keeping RRF, dense, sparse,
     * and un-fused graph channels isolated so incomparable numeric scales never mix.
     */
    private ScoreExtraction extractRetrievalScoreWithChannel(Document doc) {
        if (doc == null) {
            return ScoreExtraction.NONE;
        }
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Double rrfScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_RRF_SCORE, "rrf_score");
            if (rrfScore != null) {
                return new ScoreExtraction(ScoreChannel.RRF, rrfScore);
            }
            Double denseScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_DENSE_SCORE, "dense_score");
            if (denseScore != null) {
                return new ScoreExtraction(ScoreChannel.DENSE, denseScore);
            }
            Double sparseScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_SPARSE_SCORE, "sparse_score");
            if (sparseScore != null) {
                return new ScoreExtraction(ScoreChannel.SPARSE, sparseScore);
            }
            Double graphScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_GRAPH_SCORE, "graphScore");
            if (graphScore != null) {
                return new ScoreExtraction(ScoreChannel.GRAPH, graphScore);
            }
        }
        Double docScore = finiteDouble(doc.getScore());
        Double metaScore = (meta != null) ? finiteDouble(meta.get("score")) : null;
        Double fallbackScore = (docScore != null) ? docScore : metaScore;
        if (fallbackScore != null) {
            Set<String> routes = extractRouteSet(meta);
            boolean hasVector = routes.contains(RetrievalConstants.ROUTE_VECTOR);
            boolean hasSparse = routes.contains(RetrievalConstants.ROUTE_SPARSE);
            boolean hasGraph = routes.contains(RetrievalConstants.ROUTE_GRAPH);
            if (hasGraph && !hasVector && !hasSparse) {
                return new ScoreExtraction(ScoreChannel.GRAPH, fallbackScore);
            }
            if (hasSparse && !hasVector && !hasGraph) {
                return new ScoreExtraction(ScoreChannel.SPARSE, fallbackScore);
            }
            return new ScoreExtraction(ScoreChannel.DENSE, fallbackScore);
        }
        if (meta != null) {
            Double dist = finiteDouble(meta.get("distance"));
            if (dist != null) {
                return new ScoreExtraction(ScoreChannel.DENSE, 1.0 - dist);
            }
        }
        return ScoreExtraction.NONE;
    }

    private static double resolveConsensusProvenanceRatio(Map<String, Object> meta) {
        if (meta == null) {
            return 0.0;
        }
        Object provObj = firstNonNull(meta, RetrievalConstants.METADATA_FUSION_PROVENANCE, "fusion_provenance");
        if (provObj != null) {
            String prov = String.valueOf(provObj);
            if (RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE.equals(prov)
                    || RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH.equals(prov)) {
                return CONSENSUS_PRIMARY_BONUS_RATIO;
            }
            if (RetrievalConstants.PROVENANCE_DENSE_AND_GRAPH.equals(prov)
                    || RetrievalConstants.PROVENANCE_SPARSE_AND_GRAPH.equals(prov)) {
                return CONSENSUS_PARTIAL_BONUS_RATIO;
            }
            return 0.0;
        }
        Object denseRank = firstNonNull(meta, RetrievalConstants.METADATA_DENSE_RANK, "dense_rank");
        Object sparseRank = firstNonNull(meta, RetrievalConstants.METADATA_SPARSE_RANK, "sparse_rank");
        Object graphRank = firstNonNull(meta, RetrievalConstants.METADATA_GRAPH_RANK, "graph_rank");
        if (denseRank instanceof Number && sparseRank instanceof Number) {
            return CONSENSUS_PRIMARY_BONUS_RATIO;
        }
        if ((denseRank instanceof Number || sparseRank instanceof Number) && graphRank instanceof Number) {
            return CONSENSUS_PARTIAL_BONUS_RATIO;
        }
        return 0.0;
    }

    private static Set<String> extractRouteSet(Map<String, Object> meta) {
        if (meta == null) {
            return Set.of();
        }
        Object routes = meta.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        if (routes instanceof Collection<?> coll) {
            Set<String> set = new LinkedHashSet<>();
            for (Object r : coll) {
                if (r != null) {
                    set.add(String.valueOf(r));
                }
            }
            return set;
        }
        if (routes instanceof String s && !s.isBlank()) {
            return Set.of(s);
        }
        return Set.of();
    }

    private static Object firstNonNull(Map<String, Object> meta, String primaryKey, String secondaryKey) {
        if (meta == null) {
            return null;
        }
        Object primary = meta.get(primaryKey);
        return (primary != null) ? primary : meta.get(secondaryKey);
    }

    private static Double firstFiniteDouble(Map<String, Object> meta, String primaryKey, String secondaryKey) {
        if (meta == null) {
            return null;
        }
        Double primary = finiteDouble(meta.get(primaryKey));
        return (primary != null) ? primary : finiteDouble(meta.get(secondaryKey));
    }

    private static Double finiteDouble(Object obj) {
        if (obj instanceof Number num) {
            double val = num.doubleValue();
            return Double.isFinite(val) ? val : null;
        }
        return null;
    }

    private static double clamp01(double value) {
        if (!Double.isFinite(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    private enum ScoreChannel {
        RRF, DENSE, SPARSE, GRAPH, NONE
    }

    private record ScoreExtraction(ScoreChannel channel, Double value) {
        static final ScoreExtraction NONE = new ScoreExtraction(ScoreChannel.NONE, null);

        boolean isScored() {
            return channel != ScoreChannel.NONE && value != null && Double.isFinite(value);
        }
    }

    private static final class ChannelBounds {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        int count = 0;

        void include(double val) {
            if (val < min) min = val;
            if (val > max) max = val;
            count++;
        }

        boolean hasSpan() {
            return count > 1 && max > min;
        }
    }

    private void logRankingDetails(List<ScoredDocument> scored, QueryIntent intent, int finalTopK) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("Reranking for intent=%s, returning top %d of %d candidates:%n",
                intent, finalTopK, scored.size()));
        int limit = Math.min(scored.size(), finalTopK);
        for (int i = 0; i < limit; i++) {
            ScoredDocument sd = scored.get(i);
            Map<String, Object> meta = sd.document.getMetadata();
            sb.append(String.format("  [%d] score=%.1f type=%s element=%s class=%s%n",
                    i + 1, sd.score,
                    meta != null ? meta.getOrDefault("type", "?") : "?",
                    meta != null ? meta.getOrDefault("elementName", "?") : "?",
                    meta != null ? meta.getOrDefault("className", "?") : "?"));
        }
        log.debug(sb.toString());
    }

    /**
     * Internal record pairing a document with its computed reranking score and encounter order index.
     */
    private record ScoredDocument(Document document, double score, int originalIndex) {}
}
