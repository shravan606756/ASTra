package com.shravan.astra.service.retrieval;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.model.retrieval.QualifiedTarget;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.model.calls.CallSiteEvidence;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.reranking.RerankingStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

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
    private static final double CONSENSUS_PARTIAL_BASE_RATIO = 0.04;
    private static final double CONSENSUS_PARTIAL_BONUS_RATIO = 0.08;
    private static final Pattern FIELD_INTENT_QUERY_PATTERN = Pattern.compile(
            "\\b(fields?|attributes?|properties|property|constants?)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TEST_INTENT_QUERY_PATTERN = Pattern.compile(
            "\\b(tests?|testing|junit|spec)\\b|src/test",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern NON_ALNUM_TOKEN_SPLIT = Pattern.compile("[^a-zA-Z0-9_]+");
    private static final Set<String> QUERY_MEMBER_STOPWORDS = Set.of(
            "the", "and", "for", "with", "from", "into", "what", "which", "where", "when", "why", "who",
            "how", "does", "are", "its", "their", "this", "that", "can", "you", "explain", "trace",
            "describe", "show", "class", "classes", "method", "methods", "interface", "interfaces",
            "file", "files", "java", "source", "start", "finish", "flow", "workflow", "logic",
            "work", "works", "working", "between", "other", "another", "during", "multiple",
            "individual", "instance", "instances", "using", "used", "determine", "implementation"
    );

    private final IntentRetrievalConfig config;
    private final RetrievalConfig retrievalConfig;

    public RetrievalReranker(IntentRetrievalConfig config) {
        this(config, null);
    }

    @Autowired
    public RetrievalReranker(IntentRetrievalConfig config,
                             @Autowired(required = false) RetrievalConfig retrievalConfig) {
        this.config = config;
        this.retrievalConfig = retrievalConfig;
    }

    private boolean isStructuredRankingMode(StructuralQueryPlan plan, List<Document> documents) {
        RetrievalConfig.EffectiveRetrievalPolicy policy = RetrievalConfig.resolveEffectivePolicy(
                retrievalConfig, plan, null, documents != null ? documents.size() : 0, 0);
        if (!policy.structuredAdjustmentsApplicable()) {
            return false;
        }
        return hasUsableStructuralEvidence(documents, policy.callSitesPermitted());
    }

    private static boolean hasUsableStructuralEvidence(List<Document> documents, boolean callSitesPermitted) {
        if (documents == null || documents.isEmpty()) {
            return false;
        }
        for (Document doc : documents) {
            if (doc == null || doc.getMetadata() == null) {
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            if (Boolean.TRUE.equals(meta.get(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE))
                    || meta.containsKey(RetrievalConstants.METADATA_GRAPH_PATHS)
                    || meta.containsKey(RetrievalConstants.METADATA_EDGE_TIER)
                    || meta.containsKey("edgeTier")) {
                return true;
            }
            Set<String> routes = extractRouteSet(meta);
            if (routes.contains(RetrievalConstants.ROUTE_GRAPH)) {
                return true;
            }
            if (callSitesPermitted
                    && (routes.contains(RetrievalConstants.ROUTE_CALL_SITE)
                        || meta.containsKey(RetrievalConstants.METADATA_CALL_SITE_EVIDENCE)
                        || Boolean.TRUE.equals(meta.get(RetrievalConstants.METADATA_CALL_SITE_DIRECT_ANSWER)))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String name() {
        return "heuristic";
    }

    @Override
    public List<Document> rerank(List<Document> documents, String query, QueryIntent intent,
                                  String targetSymbol, int finalTopK) {
        List<String> symbols = (targetSymbol != null && !targetSymbol.isBlank())
                ? List.of(targetSymbol)
                : List.of();
        return rerankWithSymbols(documents, query, intent, targetSymbol, symbols, finalTopK);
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
        return rerankWithSymbols(documents, null, intent, targetSymbol, symbols, finalTopK);
    }

    @Override
    public List<Document> rerank(List<Document> documents, String query, QueryIntent intent,
                                 String targetSymbol, List<String> targetSymbols, int finalTopK) {
        return rerankWithSymbols(documents, query, intent, targetSymbol, targetSymbols, finalTopK);
    }

    /**
     * Backward-compatible overload without explicit primary symbol.
     */
    public List<Document> rerankWithSymbols(List<Document> documents, QueryIntent intent,
                                            List<String> targetSymbols, int finalTopK) {
        String primary = (targetSymbols != null && !targetSymbols.isEmpty()) ? targetSymbols.get(0) : null;
        return rerankWithSymbols(documents, null, intent, primary, targetSymbols, finalTopK);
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
        return rerankWithSymbols(documents, null, intent, primarySymbol, targetSymbols, finalTopK);
    }

    public List<Document> rerank(List<Document> documents, StructuralQueryPlan plan, int finalTopK) {
        List<String> symbols = extractSymbolsFromPlan(plan);
        String primary = symbols.isEmpty() ? null : symbols.get(0);
        return rerankWithPlan(documents, plan, primary, symbols, finalTopK);
    }

    public List<Document> rerank(List<Document> documents, StructuralQueryPlan plan,
                                 String targetSymbol, List<String> targetSymbols, int finalTopK) {
        return rerankWithPlan(documents, plan, targetSymbol, targetSymbols, finalTopK);
    }

    /**
     * Query-aware overload preserving query lexical tokens for member exemption and field suppression.
     */
    public List<Document> rerankWithSymbols(List<Document> documents, String query, QueryIntent intent,
                                            String primarySymbol, List<String> targetSymbols, int finalTopK) {
        StructuralQueryPlan plan = (query != null && !query.isBlank())
                ? StructuralQueryPlanner.plan(query, intent)
                : new StructuralQueryPlan("", intent, List.of(), List.of());
        return rerankWithPlan(documents, plan, primarySymbol, targetSymbols, finalTopK);
    }

    public List<Document> rerankWithPlan(List<Document> documents, StructuralQueryPlan plan,
                                         String primarySymbol, List<String> targetSymbols, int finalTopK) {
        if (documents == null || documents.isEmpty() || finalTopK <= 0) {
            return List.of();
        }
        StructuralQueryPlan effectivePlan = (plan != null)
                ? plan
                : new StructuralQueryPlan("", QueryIntent.UNKNOWN, List.of(), List.of());
        if (isStructuredRankingMode(effectivePlan, documents)) {
            return rerankStructuredWithPlan(documents, effectivePlan, primarySymbol, targetSymbols, finalTopK);
        }
        return rankHeuristic(documents, effectivePlan, primarySymbol, targetSymbols, finalTopK, false).ordered();
    }

    private record HeuristicReference(List<Document> ordered, Map<String, Double> scores) {}

    private HeuristicReference rankHeuristic(List<Document> documents, StructuralQueryPlan effectivePlan,
                                             String primarySymbol, List<String> targetSymbols,
                                             int finalTopK, boolean deterministicTies) {
        QueryIntent intent = effectivePlan.intent();
        String query = effectivePlan.query();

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

        List<String> mergedSymbols = mergeTargetSymbols(effectivePlan, primarySymbol, targetSymbols);
        Set<String> queryMemberTokens = extractQueryMemberTokens(query);
        boolean fieldLevelQuery = isFieldLevelQuery(query) || hasExplicitFieldTarget(effectivePlan);
        boolean hasMatchedTypeDeclaration = (intent == QueryIntent.CLASS)
                && hasMatchedTypeDeclaration(documents, effectivePlan, primarySymbol, mergedSymbols);
        boolean suppressFieldCollisions = !fieldLevelQuery
                && (hasMatchedTypeDeclaration
                    || (supportsFieldCollisionSuppression(intent)
                        && hasMatchedDeclarationCandidate(documents, effectivePlan, primarySymbol, mergedSymbols)));

        List<ScoredDocument> scored = new ArrayList<>(documents.size());
        for (int i = 0; i < documents.size(); i++) {
            Document doc = documents.get(i);
            if (doc == null) {
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            String type = (meta != null) ? String.valueOf(meta.getOrDefault("type", "")) : "";
            if (intent == QueryIntent.ARCHITECTURE && "FIELD".equalsIgnoreCase(type) && !fieldLevelQuery) {
                continue; // Zero FIELD chunks for ARCHITECTURE unless explicitly requested!
            }
            double score = calculateScore(
                    doc, extractions.get(i), effectivePlan, intent, primarySymbol, mergedSymbols,
                    weights, hasAnyScoredCandidate, boundsByChannel, suppressFieldCollisions, fieldLevelQuery);
            scored.add(new ScoredDocument(doc, score, i));
        }

        // Stable ties: preserve encounter order when scores are equal
        scored.sort((a, b) -> {
            int cmp = Double.compare(b.score, a.score);
            if (cmp != 0) {
                return cmp;
            }
            return deterministicTies ? a.document.getId().compareTo(b.document.getId())
                    : Integer.compare(a.originalIndex, b.originalIndex);
        });

        List<Document> result = applyDiversityAndSlotPolicy(
                scored, effectivePlan, intent, mergedSymbols, queryMemberTokens, finalTopK,
                suppressFieldCollisions, fieldLevelQuery);

        if (log.isDebugEnabled()) {
            logRankingDetails(scored, intent, finalTopK);
        }

        Map<String, Double> scores = new HashMap<>();
        for (ScoredDocument candidate : scored) {
            scores.put(candidate.document.getId(), candidate.score);
        }
        return new HeuristicReference(result, scores);
    }

    /**
     * Freeze the complete graph-independent reference before admission. A suffix maximum
     * preserves the reference's diversity/slot order when policy selects a lower raw score
     * ahead of a higher one. Blend the normalized quality with reference percentile to
     * preserve meaningful separation in tied or zero-span runs. All bounds are baseline-only.
     */
    List<Document> freezeHeuristicReference(List<Document> documents, StructuralQueryPlan plan,
                                            String primarySymbol, List<String> targetSymbols) {
        if (documents.isEmpty()) {
            return List.of();
        }
        HeuristicReference reference = rankHeuristic(documents, plan, primarySymbol, targetSymbols,
                documents.size(), true);
        ChannelBounds bounds = new ChannelBounds();
        reference.scores().values().forEach(bounds::include);
        List<Document> ordered = new ArrayList<>(reference.ordered());
        List<String> symbols = mergeTargetSymbols(plan, primarySymbol, targetSymbols);
        ordered.sort(Comparator.comparing(d -> isTestDocumentPath(d) && !isExplicitlyRequestedTest(d, plan, symbols)));
        double suffixQuality = 0.0;
        for (int i = ordered.size() - 1; i >= 0; i--) {
            Document doc = ordered.get(i);
            double raw = reference.scores().get(doc.getId());
            double normalized = bounds.hasSpan() ? clamp01((raw - bounds.min) / (bounds.max - bounds.min)) : 1.0;
            suffixQuality = Math.max(suffixQuality, normalized);
            double percentile = ordered.size() == 1 ? 1.0 : 1.0 - (double) i / (ordered.size() - 1);
            Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
            meta.put(RetrievalConstants.METADATA_FROZEN_HEURISTIC_SCORE, raw);
            meta.put(RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER, 0.5 * (suffixQuality + percentile));
            meta.put(RetrievalConstants.METADATA_FROZEN_REF_RANK, i + 1);
            ordered.set(i, doc.mutate().metadata(meta).build());
        }
        return ordered;
    }

    /**
     * Scales verified graph-exclusive discovery base relevance into {@code [0, 0.66]} conditioned
     * on relation compatibility, path confidence, answer role, and anchor ownership quality.
     * Keeping confidence weight modest avoids double-counting confidence against marginal
     * redundancy while allowing strong verified 2-hop discoveries to compete inside top-5/top-10
     * against large frozen references ({@code N = 25..100}) without displacing the rank-1 anchor.
     */
    static final double STRUCTURED_DISCOVERY_BASE_SCALE = 0.66;

    static double calibratedDiscoveryBase(StructuralEvidenceAssessment evidence, double anchorQuality) {
        if (evidence == null || !evidence.verified()) {
            return 0.0;
        }
        double conf = EvaluationScope.mechanisms().confidenceDependentRerankingEnabled()
                ? evidence.confidence() : 1.0;
        double quality = 0.45 * clamp01(evidence.relation())
                + 0.10 * clamp01(conf)
                + 0.10 * clamp01(evidence.role())
                + 0.35 * clamp01(anchorQuality);
        return STRUCTURED_DISCOVERY_BASE_SCALE * clamp01(quality);
    }

    private static double resolveAnchorQuality(StructuralQueryPlan plan) {
        if (plan == null || plan.clauses().isEmpty()) {
            return 0.60;
        }
        double best = 0.60;
        for (var clause : plan.clauses()) {
            if (clause.confidence() < 0.8
                    || clause.relation() == StructuralQueryPlan.Relation.LOCALIZATION
                    || clause.relation() == StructuralQueryPlan.Relation.UNCERTAIN) {
                continue;
            }
            for (var anchor : clause.anchors()) {
                if (anchor.owner() != null && anchor.member() != null) {
                    return 1.0;
                }
                if (anchor.owner() != null) {
                    best = Math.max(best, 0.85);
                }
            }
        }
        return best;
    }

    private List<Document> rerankStructuredWithPlan(List<Document> documents, StructuralQueryPlan plan,
                                                    String primarySymbol, List<String> targetSymbols, int finalTopK) {
        List<Document> baseline = documents.stream().filter(Objects::nonNull)
                .filter(d -> !isStructuralDiscovery(d)).toList();
        Map<String, Document> reference = new HashMap<>();
        if (baseline.stream().allMatch(d -> finiteDouble(d.getMetadata().get(RetrievalConstants.METADATA_FROZEN_HEURISTIC_SCORE)) != null
                && finiteDouble(d.getMetadata().get(RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER)) != null
                && firstInteger(d.getMetadata(), RetrievalConstants.METADATA_FROZEN_REF_RANK, "frozen_ref_rank") != null)) {
            baseline.forEach(d -> reference.put(d.getId(), d));
        } else {
            // Direct callers without admission metadata still use the complete heuristic reference.
            List<Document> clean = baseline.stream().map(RetrievalReranker::withoutStructuralEvidence).toList();
            freezeHeuristicReference(clean, plan, primarySymbol, targetSymbols)
                    .forEach(d -> reference.put(d.getId(), d));
        }
        List<String> symbols = mergeTargetSymbols(plan, primarySymbol, targetSymbols);
        int ceiling = retrievalConfig != null ? retrievalConfig.getStructuredVerifiedTierCeiling()
                : RetrievalConfig.BASELINE_STRUCTURED_VERIFIED_TIER_CEILING;
        var policy = RetrievalConfig.resolveEffectivePolicy(retrievalConfig, plan, null, documents.size(), 0);
        double anchorQuality = resolveAnchorQuality(plan);
        List<StructuredCandidate> candidates = new ArrayList<>();
        for (Document doc : documents) {
            if (doc == null) continue;
            Document ref = reference.get(doc.getId());
            boolean discovery = isStructuralDiscovery(doc);
            if (ref == null && !discovery) continue; // excluded by the baseline field policy
            StructuralEvidenceAssessment evidence = assessStructuralEvidence(doc, plan, symbols, ceiling,
                    policy.graphTraversalPermitted(), policy.callSitesPermitted());
            if (discovery && !evidence.verified()) {
                // A bound supporting call-site may fill unused output capacity at score zero.
                // No scalar graph evidence or unresolved call-site can acquire a promotion score.
                if (!policy.callSitesPermitted() || !permitsStructuralPromotion(doc, plan, symbols)
                        || !RetrievalConstants.ORIGIN_SUPPORTING_CALL_SITE_DISCOVERY.equals(doc.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN))
                        || !StructuralEvidenceAssessment.hasBoundSupportingCallSite(doc, plan)) continue;
            }
            double hybrid = ref == null
                    ? (evidence.verified() ? calibratedDiscoveryBase(evidence, anchorQuality) : 0.0)
                    : finiteDouble(ref.getMetadata().get(RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER));
            int rank = ref == null ? Integer.MAX_VALUE : firstInteger(ref.getMetadata(), RetrievalConstants.METADATA_FROZEN_REF_RANK, "frozen_ref_rank");
            candidates.add(new StructuredCandidate(doc, hybrid, rank, discovery, evidence));
        }

        if (candidates.stream().anyMatch(c -> c.evidence().verified())) {
            candidates.replaceAll(candidate -> {
                if (candidate.discovery() || candidate.evidence().verified()
                        || !permitsStructuralPromotion(candidate.document(), plan, symbols)) return candidate;
                return new StructuredCandidate(candidate.document(), candidate.hybrid(), candidate.referenceRank(),
                        false, StructuralEvidenceAssessment.workflowDeclaration(candidate.document(), plan));
            });
        }

        // Greedy marginal redundancy over already selected evidence. Selection is independent of
        // finalTopK, so every output is a prefix of the same fixed-input ranking.
        List<Document> selected = new ArrayList<>();
        Set<String> entities = new HashSet<>();
        Set<String> paths = new HashSet<>();
        Set<String> edges = new HashSet<>();
        Map<String, Integer> ownerCounts = new HashMap<>();
        Set<String> coverage = new HashSet<>();
        while (!candidates.isEmpty() && selected.size() < finalTopK) {
            StructuredCandidate best = null;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (StructuredCandidate candidate : candidates) {
                double redundancy = redundancy(candidate, entities, paths, edges, coverage, ownerCounts);
                double score = structuredScore(candidate.hybrid(), candidate.evidence(), redundancy);
                if (best == null || score > bestScore || (Double.compare(score, bestScore) == 0
                        && StructuredCandidate.TIE_ORDER.compare(candidate, best) < 0)) {
                    best = candidate;
                    bestScore = score;
                }
            }
            candidates.remove(best);
            selected.add(best.document());
            entities.add(GraphEvidenceMerger.keyForDocument(null, null, best.document()).toString());
            paths.addAll(best.evidence().pathKeys());
            best.evidence().pathKeys().forEach(path -> edges.addAll(Arrays.asList(path.split("\\|"))));
            coverage.addAll(best.evidence().coverage());
            ownerCounts.merge(extractOwnerBucketKey(best.document()), 1, Integer::sum);
        }
        return selected;
    }

    static StructuralEvidenceAssessment assessStructuralEvidence(Document doc, StructuralQueryPlan plan,
                                                                 List<String> symbols, int tierCeiling,
                                                                 boolean graphPermitted, boolean callSitesPermitted) {
        return assessStructuralEvidence(doc, plan, symbols, tierCeiling, graphPermitted, callSitesPermitted, null);
    }

    /**
     * Evaluates structured evidence eligibility for {@code doc}. When {@code counters} is non-null
     * and {@code plan} lacks a supported high-confidence clause, records {@code rejectedUncertainPlan}
     * once before returning {@link StructuralEvidenceAssessment#EMPTY} without altering admission.
     */
    static StructuralEvidenceAssessment assessStructuralEvidence(Document doc, StructuralQueryPlan plan,
                                                                 List<String> symbols, int tierCeiling,
                                                                 boolean graphPermitted, boolean callSitesPermitted,
                                                                 EvaluationScope.GraphTraceCounters counters) {
        if (doc == null || plan == null) {
            return StructuralEvidenceAssessment.EMPTY;
        }
        if (!plan.supportsSelectiveExpansion()) {
            if (counters != null) {
                counters.addRejectedUncertainPlan(1);
            }
            return StructuralEvidenceAssessment.EMPTY;
        }
        return permitsStructuralPromotion(doc, plan, symbols)
                ? StructuralEvidenceAssessment.assess(doc, plan, tierCeiling, graphPermitted, callSitesPermitted, counters)
                : StructuralEvidenceAssessment.EMPTY;
    }

    private static boolean permitsStructuralPromotion(Document doc, StructuralQueryPlan plan, List<String> symbols) {
        return plan.supportsSelectiveExpansion()
                && (!isTestDocumentPath(doc) || isExplicitlyRequestedTest(doc, plan, symbols))
                && (!isDemotedFieldChunk(doc, plan.intent(), false)
                    || isFieldLevelQuery(plan.query()) || hasExplicitFieldTarget(plan));
    }

    double structuredScore(double hybrid, StructuralEvidenceAssessment evidence, double redundancy) {
        return hybrid + config.getWStructuralRelation() * evidence.relation()
                + (EvaluationScope.mechanisms().confidenceDependentRerankingEnabled()
                    ? config.getWStructuralPath() * evidence.confidence() : 0.0)
                + config.getWStructuralSeedSupport() * evidence.seedSupport()
                + config.getWStructuralRole() * evidence.role()
                - config.getWStructuralRedundancy() * redundancy;
    }

    /**
     * Symmetric marginal redundancy penalty applied identically to baseline and discovery candidates
     * during greedy selection. Empty evidence coverage never triggers repeated-coverage penalties
     * between unrelated unverified baseline documents.
     */
    private double redundancy(StructuredCandidate candidate, Set<String> entities, Set<String> paths,
                              Set<String> edges, Set<String> coverage, Map<String, Integer> ownerCounts) {
        if (entities.contains(GraphEvidenceMerger.keyForDocument(null, null, candidate.document()).toString())) return 1.0;
        Set<String> evidencePaths = candidate.evidence().pathKeys();
        if (!evidencePaths.isEmpty() && paths.containsAll(evidencePaths)) return 1.0;
        Set<String> candidateCoverage = candidate.evidence().coverage();
        boolean repeatedCoverage = !candidateCoverage.isEmpty() && coverage.containsAll(candidateCoverage);
        if (repeatedCoverage && !evidencePaths.isEmpty()
                && evidencePaths.stream().allMatch(path -> edges.containsAll(Arrays.asList(path.split("\\|"))))) {
            return 0.5; // same evidence transitions in a different retained path
        }
        String owner = extractOwnerBucketKey(candidate.document());
        if (!owner.isBlank() && ownerCounts.getOrDefault(owner, 0) >= config.getMaxClassHelperChunks()
                && repeatedCoverage) {
            return 0.25;
        }
        return 0.0;
    }

    private static Document withoutStructuralEvidence(Document doc) {
        Map<String, Object> meta = new LinkedHashMap<>(GraphEvidenceMerger.stripGraphEvidence(doc).getMetadata());
        meta.remove(RetrievalConstants.METADATA_CALL_SITE_EVIDENCE);
        meta.remove(RetrievalConstants.METADATA_CALL_SITE_DIRECT_ANSWER);
        meta.remove(RetrievalConstants.METADATA_CALL_SITE_UNRESOLVED_ONLY);
        meta.remove("graph_rank");
        Integer denseRank = firstInteger(meta, RetrievalConstants.METADATA_DENSE_RANK, "dense_rank");
        Integer sparseRank = firstInteger(meta, RetrievalConstants.METADATA_SPARSE_RANK, "sparse_rank");
        Object rawProv = firstNonNull(meta, RetrievalConstants.METADATA_FUSION_PROVENANCE, "fusion_provenance");
        String existingProv = rawProv != null ? String.valueOf(rawProv) : null;
        meta.remove("fusion_provenance");
        if (denseRank != null && sparseRank != null
                || RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH.equals(existingProv)
                || RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE.equals(existingProv)) {
            meta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE);
        } else if (denseRank != null
                || RetrievalConstants.PROVENANCE_DENSE_AND_GRAPH.equals(existingProv)
                || RetrievalConstants.PROVENANCE_DENSE_ONLY.equals(existingProv)) {
            meta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_ONLY);
        } else if (sparseRank != null
                || RetrievalConstants.PROVENANCE_SPARSE_AND_GRAPH.equals(existingProv)
                || RetrievalConstants.PROVENANCE_SPARSE_ONLY.equals(existingProv)) {
            meta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_SPARSE_ONLY);
        } else {
            meta.remove(RetrievalConstants.METADATA_FUSION_PROVENANCE);
        }
        Set<String> routes = new LinkedHashSet<>(extractRouteSet(meta));
        routes.removeIf(r -> r.startsWith(RetrievalConstants.ROUTE_CALL_SITE));
        meta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);
        Double textRrf = firstFiniteDouble(meta, RetrievalConstants.METADATA_TEXT_RRF_SCORE, "text_rrf_score");
        if (textRrf != null) {
            meta.put(RetrievalConstants.METADATA_RRF_SCORE, textRrf);
        }
        return doc.mutate().metadata(meta).build();
    }

    private static boolean isStructuralDiscovery(Document doc) {
        Map<String, Object> meta = doc.getMetadata();
        String origin = String.valueOf(meta.get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN));
        if (Set.of(RetrievalConstants.ORIGIN_UNIQUE_GRAPH_DISCOVERY, RetrievalConstants.ORIGIN_DIRECT_CALL_SITE_DISCOVERY,
                RetrievalConstants.ORIGIN_SUPPORTING_CALL_SITE_DISCOVERY, RetrievalConstants.ORIGIN_UNRESOLVED_CALL_SITE).contains(origin)) {
            return true;
        }
        if (meta.containsKey(RetrievalConstants.METADATA_FROZEN_REF_RANK)
                || Set.of(RetrievalConstants.ORIGIN_BASELINE_TEXT, RetrievalConstants.ORIGIN_BASELINE_SQL_METADATA,
                        RetrievalConstants.ORIGIN_QUALIFIED_DECLARATION, RetrievalConstants.ORIGIN_PARENT_CONTEXT).contains(origin)) {
            return false;
        }
        Set<String> routes = extractRouteSet(meta);
        return !routes.contains(RetrievalConstants.ROUTE_VECTOR) && !routes.contains(RetrievalConstants.ROUTE_SPARSE)
                && !routes.contains(RetrievalConstants.ROUTE_METADATA)
                && (routes.contains(RetrievalConstants.ROUTE_GRAPH) || routes.contains(RetrievalConstants.ROUTE_CALL_SITE)
                || RetrievalConstants.PROVENANCE_GRAPH_ONLY.equals(meta.get(RetrievalConstants.METADATA_FUSION_PROVENANCE)));
    }

    private static String extractOwnerBucketKey(Document doc) {
        Map<String, Object> meta = doc.getMetadata();
        String owner = String.valueOf(meta.getOrDefault("className", ""));
        return owner.isBlank() ? "" : meta.getOrDefault("packageName", "") + "." + owner;
    }

    private record StructuredCandidate(Document document, double hybrid, int referenceRank, boolean discovery,
                                       StructuralEvidenceAssessment evidence) {
        static final Comparator<StructuredCandidate> TIE_ORDER = Comparator
                .comparingInt(StructuredCandidate::referenceRank)
                .thenComparing(c -> c.document().getId());
    }

    private List<Document> applyDiversityAndSlotPolicy(List<ScoredDocument> scored,
                                                       StructuralQueryPlan plan,
                                                       QueryIntent intent,
                                                       List<String> targetSymbols,
                                                       Set<String> queryMemberTokens,
                                                       int finalTopK,
                                                       boolean suppressFieldCollisions,
                                                       boolean fieldLevelQuery) {
        String slotStrategy = (config != null) ? config.getParentSlotStrategy() : IntentRetrievalConfig.BASELINE_PARENT_SLOT_STRATEGY;
        boolean reservedParentSlot = "RESERVED_SLOT".equalsIgnoreCase(slotStrategy);
        int maxParentSlots = (config != null) ? config.getMaxParentSlots() : IntentRetrievalConfig.BASELINE_MAX_PARENT_SLOTS;
        boolean diversity = (config != null) && config.isDiversityEnabled();
        int maxSiblings = (config != null)
                ? Math.max(1, config.getMaxSiblingChunks())
                : IntentRetrievalConfig.BASELINE_MAX_SIBLING_CHUNKS;
        int maxClassHelperChunks = (config != null)
                ? Math.max(1, config.getMaxClassHelperChunks())
                : IntentRetrievalConfig.BASELINE_MAX_CLASS_HELPER_CHUNKS;
        int maxGraphEvidenceSlots = (config != null)
                ? Math.max(0, config.getMaxGraphEvidenceSlots())
                : IntentRetrievalConfig.BASELINE_MAX_GRAPH_EVIDENCE_SLOTS;
        int cfgAnchorFloor = (config != null)
                ? Math.max(1, config.getPrimaryAnchorFloor())
                : IntentRetrievalConfig.BASELINE_PRIMARY_ANCHOR_FLOOR;
        boolean multiHopGraphIntent = supportsGraphEvidenceBudget(intent);

        List<Document> result = new ArrayList<>(Math.min(scored.size(), finalTopK));
        if (!reservedParentSlot && !diversity) {
            int limit = Math.min(scored.size(), finalTopK);
            for (int i = 0; i < limit; i++) {
                result.add(scored.get(i).document);
            }
            return result;
        }

        boolean singleEntitySelective = !multiHopGraphIntent
                && (intent == QueryIntent.CLASS || intent == QueryIntent.METHOD);
        int effectiveGraphBudget = multiHopGraphIntent
                ? maxGraphEvidenceSlots
                : (singleEntitySelective && finalTopK > 6 ? 2 : 0);

        boolean applyClassHelperCap = multiHopGraphIntent && maxGraphEvidenceSlots > 0;

        int parentCount = 0;
        List<ScoredDocument> deferredParents = new ArrayList<>();
        List<ScoredDocument> primaryPool = new ArrayList<>();
        List<ScoredDocument> deferredPrimarySiblings = new ArrayList<>();
        List<ScoredDocument> deferredDemotedFields = new ArrayList<>();
        List<ScoredDocument> strongGraphCandidates = new ArrayList<>();
        List<ScoredDocument> peripheralGraphCandidates = new ArrayList<>();
        Map<String, Integer> siblingCounts = new HashMap<>();
        Map<String, Integer> classHelperCounts = new HashMap<>();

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
            if (isPeripheralGraphOnly(sd.document, plan, targetSymbols)) {
                if ((multiHopGraphIntent && isStrongGraphDiscovery(sd.document, finalTopK))
                        || (singleEntitySelective && isSelectiveOneHopGraphDiscovery(sd.document))) {
                    strongGraphCandidates.add(sd);
                } else {
                    peripheralGraphCandidates.add(sd);
                }
                continue;
            }
            if (!fieldLevelQuery && isDemotedFieldChunk(sd.document, intent, suppressFieldCollisions)) {
                deferredDemotedFields.add(sd);
                continue;
            }
            String siblingKey = buildSiblingKey(sd.document);
            int sibCount = siblingCounts.getOrDefault(siblingKey, 0);
            boolean siblingOk = sibCount < maxSiblings;

            String classKey = applyClassHelperCap ? buildClassKey(sd.document) : null;
            boolean declarationExempt = applyClassHelperCap && isTypeDeclaration(sd.document);
            boolean directMemberMatch = applyClassHelperCap
                    && (matchesExtractedMemberSymbol(sd.document, plan, targetSymbols)
                        || matchesQueryMemberToken(sd.document, plan, queryMemberTokens));
            boolean exemptFromClassCap = !applyClassHelperCap
                    || classKey == null
                    || declarationExempt
                    || directMemberMatch;
            int classCount = (classKey != null) ? classHelperCounts.getOrDefault(classKey, 0) : 0;
            boolean classOk = exemptFromClassCap || classCount < maxClassHelperChunks;

            if (siblingOk && classOk) {
                primaryPool.add(sd);
                siblingCounts.put(siblingKey, sibCount + 1);
                if (!exemptFromClassCap) {
                    classHelperCounts.put(classKey, classCount + 1);
                }
            } else {
                deferredPrimarySiblings.add(sd);
            }
        }

        if (!diversity) {
            return result;
        }

        // Partition strong graph discoveries into distinct collaborator-class first vs same-class extras
        List<ScoredDocument> distinctStrongGraph = new ArrayList<>();
        List<ScoredDocument> extraStrongGraph = new ArrayList<>();
        if (effectiveGraphBudget > 0 && !strongGraphCandidates.isEmpty()) {
            Set<String> seenGraphClasses = new HashSet<>();
            for (ScoredDocument gs : strongGraphCandidates) {
                String classKey = buildClassKey(gs.document);
                if (classKey == null || seenGraphClasses.add(classKey)) {
                    distinctStrongGraph.add(gs);
                } else {
                    extraStrongGraph.add(gs);
                }
            }
        } else {
            extraStrongGraph.addAll(strongGraphCandidates);
        }

        int admittedGraphEvidence = 0;
        List<ScoredDocument> remainingDistinctGraph = new ArrayList<>();
        List<ScoredDocument> remainingPrimary = new ArrayList<>();
        List<ScoredDocument> remainingDeferredSiblings = new ArrayList<>();

        if (singleEntitySelective) {
            // Single-entity CLASS/METHOD: admit target-symbol primary anchors first (capped so 1-hop
            // collaborators can still enter top ranks when finalTopK > 6), keeping 100% target precision
            // when finalTopK <= 6 and never letting deferred sibling overloads beat distinct primaryPool items.
            int singleEntityAnchorCap = (effectiveGraphBudget > 0 && !distinctStrongGraph.isEmpty())
                    ? Math.min(finalTopK, (finalTopK >= 20 ? Math.max(cfgAnchorFloor, 12) : Math.max(cfgAnchorFloor, 6)))
                    : finalTopK;
            List<ScoredDocument> nonTargetPrimary = new ArrayList<>();
            int targetAnchorsAdmitted = 0;
            for (ScoredDocument pd : primaryPool) {
                if (result.size() < finalTopK
                        && matchesAnyTargetSymbol(pd.document, plan, targetSymbols)
                        && targetAnchorsAdmitted < singleEntityAnchorCap) {
                    result.add(pd.document);
                    targetAnchorsAdmitted++;
                } else {
                    nonTargetPrimary.add(pd);
                }
            }
            if (targetAnchorsAdmitted == 0 && !nonTargetPrimary.isEmpty()) {
                int minFallback = Math.min(nonTargetPrimary.size(), Math.min(2, finalTopK - result.size()));
                for (int i = 0; i < minFallback; i++) {
                    result.add(nonTargetPrimary.get(i).document);
                }
                nonTargetPrimary = nonTargetPrimary.subList(minFallback, nonTargetPrimary.size());
            }

            // Protect top nonTargetPrimary consensus hits and top-5 primary floor before selective graph slots
            List<ScoredDocument> tailNonTargetPrimary = new ArrayList<>();
            int topNonTargetConsensusCap = Math.max(cfgAnchorFloor, 5);
            int nonTargetConsensusAdmitted = 0;
            for (ScoredDocument np : nonTargetPrimary) {
                boolean inTopFloor = result.size() < Math.min(finalTopK, Math.max(cfgAnchorFloor, 5));
                boolean isConsensus = hasDualBranchConsensus(np.document);
                if (result.size() < finalTopK
                        && (inTopFloor || (isConsensus && nonTargetConsensusAdmitted < topNonTargetConsensusCap))) {
                    result.add(np.document);
                    if (isConsensus) {
                        nonTargetConsensusAdmitted++;
                    }
                } else {
                    tailNonTargetPrimary.add(np);
                }
            }

            if (effectiveGraphBudget > 0 && !distinctStrongGraph.isEmpty()) {
                for (ScoredDocument gs : distinctStrongGraph) {
                    String siblingKey = buildSiblingKey(gs.document);
                    int sibCount = siblingCounts.getOrDefault(siblingKey, 0);
                    if (result.size() < finalTopK
                            && admittedGraphEvidence < effectiveGraphBudget
                            && sibCount < maxSiblings) {
                        result.add(gs.document);
                        siblingCounts.put(siblingKey, sibCount + 1);
                        admittedGraphEvidence++;
                    } else {
                        remainingDistinctGraph.add(gs);
                    }
                }
            } else {
                remainingDistinctGraph.addAll(distinctStrongGraph);
            }
            for (ScoredDocument np : tailNonTargetPrimary) {
                if (result.size() < finalTopK) {
                    result.add(np.document);
                } else {
                    remainingPrimary.add(np);
                }
            }
            for (ScoredDocument ds : deferredPrimarySiblings) {
                if (result.size() < finalTopK && matchesAnyTargetSymbol(ds.document, plan, targetSymbols)) {
                    result.add(ds.document);
                } else {
                    remainingDeferredSiblings.add(ds);
                }
            }
        } else {
            remainingDeferredSiblings.addAll(deferredPrimarySiblings);
            if (effectiveGraphBudget > 0 && !distinctStrongGraph.isEmpty() && result.size() < finalTopK) {
                // Multi-hop (WORKFLOW / RELATIONSHIP / DESIGN / ARCHITECTURE):
                // Protect dual-branch DENSE_AND_SPARSE consensus & target-symbol anchors (up to top-10,
                // or full finalTopK when finalTopK <= 12), then interleave strong collaborator-class graph hits
                // competitively ahead of single-branch overflow.
                int remainingSlots = finalTopK - result.size();
                int anchorFloor = Math.min(primaryPool.size(),
                        Math.min(Math.max(cfgAnchorFloor, 5), Math.max(0, remainingSlots)));
                int maxConsensusBeforeGraph = (finalTopK <= 12) ? finalTopK : Math.min(finalTopK, 10);
                int pIdx = 0;
                while (pIdx < primaryPool.size() && result.size() < finalTopK) {
                    Document nextPrimary = primaryPool.get(pIdx).document;
                    boolean protectedConsensus = pIdx < maxConsensusBeforeGraph
                            && (hasDualBranchConsensus(nextPrimary) || matchesAnyTargetSymbol(nextPrimary, plan, targetSymbols));
                    if (pIdx < anchorFloor || protectedConsensus) {
                        result.add(nextPrimary);
                        pIdx++;
                    } else {
                        break;
                    }
                }
                int gIdx = 0;
                while (result.size() < finalTopK
                        && (pIdx < primaryPool.size()
                            || (gIdx < distinctStrongGraph.size() && admittedGraphEvidence < effectiveGraphBudget))) {
                    if (gIdx < distinctStrongGraph.size() && admittedGraphEvidence < effectiveGraphBudget) {
                        ScoredDocument gs = distinctStrongGraph.get(gIdx++);
                        String siblingKey = buildSiblingKey(gs.document);
                        int sibCount = siblingCounts.getOrDefault(siblingKey, 0);
                        if (sibCount < maxSiblings) {
                            result.add(gs.document);
                            siblingCounts.put(siblingKey, sibCount + 1);
                            admittedGraphEvidence++;
                        } else {
                            remainingDistinctGraph.add(gs);
                        }
                    }
                    if (result.size() < finalTopK && pIdx < primaryPool.size()) {
                        result.add(primaryPool.get(pIdx++).document);
                    }
                }
                while (pIdx < primaryPool.size()) {
                    remainingPrimary.add(primaryPool.get(pIdx++));
                }
                while (gIdx < distinctStrongGraph.size()) {
                    remainingDistinctGraph.add(distinctStrongGraph.get(gIdx++));
                }
            } else {
                for (ScoredDocument pd : primaryPool) {
                    if (result.size() < finalTopK) {
                        result.add(pd.document);
                    } else {
                        remainingPrimary.add(pd);
                    }
                }
                remainingDistinctGraph.addAll(distinctStrongGraph);
            }
        }

        // Drain any remaining primary candidates
        for (ScoredDocument rp : remainingPrimary) {
            if (result.size() >= finalTopK) break;
            result.add(rp.document);
        }

        // Drain remaining strong graph candidates within budget (same-class extras if fewer distinct classes)
        List<ScoredDocument> unbudgetedStrongGraph = new ArrayList<>(remainingDistinctGraph);
        for (ScoredDocument gs : extraStrongGraph) {
            String siblingKey = buildSiblingKey(gs.document);
            int sibCount = siblingCounts.getOrDefault(siblingKey, 0);
            if (result.size() < finalTopK
                    && admittedGraphEvidence < effectiveGraphBudget
                    && sibCount < maxSiblings) {
                result.add(gs.document);
                siblingCounts.put(siblingKey, sibCount + 1);
                admittedGraphEvidence++;
            } else {
                unbudgetedStrongGraph.add(gs);
            }
        }

        // Preserve deferred primary/target siblings ahead of peripheral 2-hop graph noise and demoted fields
        for (ScoredDocument ds : remainingDeferredSiblings) {
            if (result.size() >= finalTopK) break;
            result.add(ds.document);
        }

        drainWithSiblingDiversity(unbudgetedStrongGraph, result, siblingCounts, maxSiblings, finalTopK);
        drainWithSiblingDiversity(peripheralGraphCandidates, result, siblingCounts, maxSiblings, finalTopK);

        for (ScoredDocument df : deferredDemotedFields) {
            if (result.size() >= finalTopK) break;
            result.add(df.document);
        }

        for (ScoredDocument dp : deferredParents) {
            if (result.size() >= finalTopK) break;
            result.add(dp.document);
        }
        return result;
    }

    private static void drainWithSiblingDiversity(List<ScoredDocument> pool,
                                                  List<Document> result,
                                                  Map<String, Integer> siblingCounts,
                                                  int maxSiblings,
                                                  int finalTopK) {
        if (pool == null || pool.isEmpty() || result.size() >= finalTopK) {
            return;
        }
        List<ScoredDocument> deferred = new ArrayList<>();
        for (ScoredDocument sd : pool) {
            if (result.size() >= finalTopK) break;
            String siblingKey = buildSiblingKeyStatic(sd.document);
            int count = siblingCounts.getOrDefault(siblingKey, 0);
            if (count < maxSiblings) {
                result.add(sd.document);
                siblingCounts.put(siblingKey, count + 1);
            } else {
                deferred.add(sd);
            }
        }
        for (ScoredDocument ds : deferred) {
            if (result.size() >= finalTopK) break;
            result.add(ds.document);
        }
    }

    private static boolean supportsGraphEvidenceBudget(QueryIntent intent) {
        return intent == QueryIntent.WORKFLOW
                || intent == QueryIntent.RELATIONSHIP
                || intent == QueryIntent.DESIGN
                || intent == QueryIntent.ARCHITECTURE;
    }

    private int countDistinctStrongGraphDiscoveries(List<ScoredDocument> scored,
                                                   List<String> targetSymbols,
                                                   int finalTopK,
                                                   int limit,
                                                   boolean oneHopOnly) {
        if (scored == null || scored.isEmpty() || limit <= 0) {
            return 0;
        }
        Set<String> seenKeys = new HashSet<>();
        for (ScoredDocument sd : scored) {
            if (!isPeripheralGraphOnly(sd.document, null, targetSymbols)) {
                continue;
            }
            boolean qualifies = oneHopOnly
                    ? isSelectiveOneHopGraphDiscovery(sd.document)
                    : isStrongGraphDiscovery(sd.document, finalTopK);
            if (!qualifies) {
                continue;
            }
            String classKey = buildClassKey(sd.document);
            String dedupKey = (classKey != null) ? classKey : buildSiblingKey(sd.document);
            seenKeys.add(dedupKey);
            if (seenKeys.size() >= limit) {
                return limit;
            }
        }
        return seenKeys.size();
    }

    private boolean isSelectiveOneHopGraphDiscovery(Document doc) {
        if (EvaluationScope.rankOnly()) return false;
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Map<String, Object> meta = doc.getMetadata();
        Integer edgeTier = firstInteger(meta, RetrievalConstants.METADATA_EDGE_TIER, "edgeTier");
        if (edgeTier != null && edgeTier != 1) {
            return false;
        }
        if (edgeTier == null && hasStructuredGraphEvidence(meta)) {
            return false;
        }
        Integer hop = firstInteger(meta, RetrievalConstants.METADATA_GRAPH_HOP, "graph_hop");
        Double graphScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_GRAPH_SCORE, "graphScore");
        return hop != null && hop == 1 && graphScore != null && graphScore >= 0.50;
    }

    private boolean matchesAnyTargetSymbol(Document doc, StructuralQueryPlan plan, List<String> targetSymbols) {
        if (doc == null) {
            return false;
        }
        if (targetSymbols != null) {
            for (String symbol : targetSymbols) {
                if (computeSymbolBonus(doc, symbol, plan, false) > 0.0) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isStrongGraphDiscovery(Document doc, int finalTopK) {
        if (EvaluationScope.rankOnly()) return false;
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Map<String, Object> meta = doc.getMetadata();
        Set<String> routes = extractRouteSet(meta);
        Object provObj = firstNonNull(meta, RetrievalConstants.METADATA_FUSION_PROVENANCE, "fusion_provenance");
        Double graphScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_GRAPH_SCORE, "graphScore");
        boolean graphProvenance = routes.contains(RetrievalConstants.ROUTE_GRAPH)
                || (provObj != null && RetrievalConstants.PROVENANCE_GRAPH_ONLY.equals(String.valueOf(provObj)))
                || graphScore != null;
        if (!graphProvenance) {
            return false;
        }

        double minStrongScore = (config != null)
                ? config.getStrongGraphMinScore()
                : IntentRetrievalConfig.BASELINE_STRONG_GRAPH_MIN_SCORE;
        if (graphScore == null || graphScore < minStrongScore) {
            return false;
        }

        Integer edgeTier = firstInteger(meta, RetrievalConstants.METADATA_EDGE_TIER, "edgeTier");
        if (edgeTier != null) {
            return edgeTier == 1;
        }
        if (hasStructuredGraphEvidence(meta)) {
            return false;
        }
        Integer graphRank = firstInteger(meta, RetrievalConstants.METADATA_GRAPH_RANK, "graphRank");
        return graphRank != null && graphRank > 0 && graphRank <= 5;
    }

    private static boolean hasStructuredGraphEvidence(Map<String, Object> meta) {
        if (meta == null) {
            return false;
        }
        return Boolean.TRUE.equals(meta.get(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE))
                || meta.containsKey(RetrievalConstants.METADATA_GRAPH_PATHS)
                || meta.containsKey(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE);
    }

    private static boolean isTypeDeclaration(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Object rawType = doc.getMetadata().get("type");
        if (rawType == null) {
            return false;
        }
        String t = String.valueOf(rawType).trim().toUpperCase(Locale.ROOT);
        return "CLASS".equals(t) || "INTERFACE".equals(t) || "RECORD".equals(t) || "ENUM".equals(t);
    }

    private static boolean matchesQueryMemberToken(Document doc, StructuralQueryPlan plan, Set<String> queryMemberTokens) {
        if (doc == null || doc.getMetadata() == null || queryMemberTokens == null || queryMemberTokens.isEmpty()) {
            return false;
        }
        Map<String, Object> meta = doc.getMetadata();
        Object rawType = meta.get("type");
        if (rawType != null && "FIELD".equalsIgnoreCase(String.valueOf(rawType).trim())) {
            return false;
        }
        String elementName = meta.get("elementName") != null ? String.valueOf(meta.get("elementName")).trim() : "";
        String methodName = meta.get("methodName") != null ? String.valueOf(meta.get("methodName")).trim() : "";
        String elemLower = elementName.toLowerCase(Locale.ROOT);
        int hashIdx = elemLower.indexOf('#');
        String elemBaseLower = (hashIdx >= 0) ? elemLower.substring(0, hashIdx) : elemLower;
        String methodLower = methodName.toLowerCase(Locale.ROOT);
        String matchedToken = null;
        if (!elemLower.isEmpty() && queryMemberTokens.contains(elemLower)) {
            matchedToken = elemLower;
        } else if (!elemBaseLower.isEmpty() && queryMemberTokens.contains(elemBaseLower)) {
            matchedToken = elemBaseLower;
        } else if (!methodLower.isEmpty() && queryMemberTokens.contains(methodLower)) {
            matchedToken = methodLower;
        }
        if (matchedToken == null) {
            return false;
        }
        return !hasConflictingQualifiedTarget(meta, matchedToken, plan);
    }

    private static Set<String> extractQueryMemberTokens(String query) {
        if (query == null || query.isBlank()) {
            return Set.of();
        }
        String[] rawTokens = NON_ALNUM_TOKEN_SPLIT.split(query.trim());
        Set<String> tokens = new HashSet<>();
        for (String raw : rawTokens) {
            if (raw == null || raw.length() < 3) {
                continue;
            }
            String lower = raw.toLowerCase(Locale.ROOT);
            if (!QUERY_MEMBER_STOPWORDS.contains(lower)) {
                tokens.add(lower);
            }
        }
        return tokens.isEmpty() ? Set.of() : Collections.unmodifiableSet(tokens);
    }

    private static boolean isFieldLevelQuery(String query) {
        return query != null && !query.isBlank() && FIELD_INTENT_QUERY_PATTERN.matcher(query).find();
    }

    private static boolean supportsFieldCollisionSuppression(QueryIntent intent) {
        return intent == QueryIntent.CLASS
                || intent == QueryIntent.METHOD
                || intent == QueryIntent.WORKFLOW
                || intent == QueryIntent.RELATIONSHIP;
    }

    private static String buildClassKey(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return null;
        }
        Map<String, Object> meta = doc.getMetadata();
        String className = meta.get("className") != null ? String.valueOf(meta.get("className")).trim() : "";
        if (className.isBlank()) {
            return null;
        }
        String packageName = meta.get("packageName") != null ? String.valueOf(meta.get("packageName")).trim() : "";
        String filePath = meta.get("filePath") != null ? String.valueOf(meta.get("filePath")).trim() : "";
        String scope = !packageName.isBlank() ? packageName : (!filePath.isBlank() ? filePath : "");
        return scope + "::" + className;
    }

    private static boolean hasDualBranchConsensus(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Map<String, Object> meta = doc.getMetadata();
        Object provObj = firstNonNull(meta, RetrievalConstants.METADATA_FUSION_PROVENANCE, "fusion_provenance");
        if (provObj != null) {
            String prov = String.valueOf(provObj);
            if (RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE.equals(prov)
                    || RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH.equals(prov)) {
                return true;
            }
        }
        Object denseRank = firstNonNull(meta, RetrievalConstants.METADATA_DENSE_RANK, "dense_rank");
        Object sparseRank = firstNonNull(meta, RetrievalConstants.METADATA_SPARSE_RANK, "sparse_rank");
        return denseRank instanceof Number && sparseRank instanceof Number;
    }

    private static boolean isDemotedFieldChunk(Document doc, QueryIntent intent, boolean suppressFieldCollisions) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Object rawType = doc.getMetadata().get("type");
        if (rawType == null || !"FIELD".equalsIgnoreCase(String.valueOf(rawType).trim())) {
            return false;
        }
        return intent == QueryIntent.ARCHITECTURE
                || intent == QueryIntent.DESIGN
                || intent == QueryIntent.PACKAGE
                || (suppressFieldCollisions && supportsFieldCollisionSuppression(intent));
    }

    private static boolean matchesExtractedMemberSymbol(Document doc, StructuralQueryPlan plan, List<String> targetSymbols) {
        if (doc == null || doc.getMetadata() == null || targetSymbols == null || targetSymbols.isEmpty()) {
            return false;
        }
        Map<String, Object> meta = doc.getMetadata();
        String elementName = meta.get("elementName") != null ? String.valueOf(meta.get("elementName")) : "";
        String methodName = meta.get("methodName") != null ? String.valueOf(meta.get("methodName")) : "";
        for (String symbol : targetSymbols) {
            if (symbol == null || symbol.isBlank()) {
                continue;
            }
            if ((symbol.equalsIgnoreCase(elementName)
                    || symbol.equalsIgnoreCase(methodName)
                    || elementName.startsWith(symbol + "#"))
                    && !hasConflictingQualifiedTarget(meta, symbol, plan)) {
                return true;
            }
        }
        return false;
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
        return buildSiblingKeyStatic(doc);
    }

    private static String buildSiblingKeyStatic(Document doc) {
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

    private boolean isPeripheralGraphOnly(Document doc, StructuralQueryPlan plan, List<String> targetSymbols) {
        if (doc == null) {
            return false;
        }
        if (targetSymbols != null && !targetSymbols.isEmpty()) {
            for (String symbol : targetSymbols) {
                if (computeSymbolBonus(doc, symbol, plan, false) > 0.0) {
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
    private double calculateScore(Document doc, ScoreExtraction extraction, StructuralQueryPlan plan,
                                   QueryIntent intent, String primarySymbol, List<String> targetSymbols,
                                   Map<String, Double> weights, boolean hasAnyScoredCandidate,
                                   EnumMap<ScoreChannel, ChannelBounds> boundsByChannel,
                                   boolean suppressFieldCollisions, boolean fieldLevelQuery) {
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

        // Factor 2b: Categorized indexed call-site provenance bonus for RELATIONSHIP queries
        if (intent == QueryIntent.RELATIONSHIP && hasCallSiteRoute(doc)) {
            score += computeCallSiteProvenanceBonus(meta);
        }

        // Factor 3: Exact symbol match (distinguishing primary target vs secondary supporting symbols,
        //           with qualified Owner.member owner-conflict exclusion, overload priority, and
        //           inverse-frequency attenuation for generic unqualified member matches)
        boolean suppressFieldElementMatch = !fieldLevelQuery && suppressFieldCollisions && "FIELD".equalsIgnoreCase(type);
        if (targetSymbols != null && !targetSymbols.isEmpty()) {
            String effectivePrimary = (primarySymbol != null && !primarySymbol.isBlank())
                    ? primarySymbol
                    : targetSymbols.get(0);

            double primaryBonus = computeSymbolBonus(doc, effectivePrimary, plan, suppressFieldElementMatch);
            boolean matchesPrimary = primaryBonus > 0.0;

            double secondaryBonusTotal = 0.0;
            int matchedSecondaryCount = 0;
            for (String targetSymbol : targetSymbols) {
                if (targetSymbol == null || targetSymbol.isBlank() || targetSymbol.equalsIgnoreCase(effectivePrimary)) {
                    continue;
                }
                double secBonus = computeSymbolBonus(doc, targetSymbol, plan, suppressFieldElementMatch);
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

        // Factor 5: FIELD demotion for architectural intents and declarations with symbol collisions (preserving explicit fields)
        if ("FIELD".equalsIgnoreCase(type) && !fieldLevelQuery &&
                (intent == QueryIntent.ARCHITECTURE
                        || intent == QueryIntent.DESIGN
                        || intent == QueryIntent.PACKAGE
                        || (suppressFieldCollisions && supportsFieldCollisionSuppression(intent)))) {
            score -= 30.0;
        }

        // Factor 6: Production preference / configured test demotion (preserving explicitly requested tests)
        if (isTestDocumentPath(doc) && !isExplicitlyRequestedTest(doc, plan, targetSymbols)) {
            double cfgDemotion = (config != null) ? config.getTestDemotion() : IntentRetrievalConfig.BASELINE_TEST_DEMOTION;
            score -= cfgDemotion;
        }

        return score;
    }

    private boolean hasMatchedTypeDeclaration(List<Document> documents,
                                              StructuralQueryPlan plan,
                                              String primarySymbol,
                                              List<String> targetSymbols) {
        if (documents == null || documents.isEmpty()) {
            return false;
        }
        List<String> checkSymbols = new ArrayList<>();
        if (primarySymbol != null && !primarySymbol.isBlank()) {
            checkSymbols.add(primarySymbol);
        }
        if (targetSymbols != null) {
            checkSymbols.addAll(targetSymbols);
        }
        for (Document doc : documents) {
            if (doc == null || doc.getMetadata() == null) {
                continue;
            }
            String type = String.valueOf(doc.getMetadata().getOrDefault("type", ""));
            if (!"CLASS".equalsIgnoreCase(type)
                    && !"INTERFACE".equalsIgnoreCase(type)
                    && !"RECORD".equalsIgnoreCase(type)
                    && !"ENUM".equalsIgnoreCase(type)) {
                continue;
            }
            if (checkSymbols.isEmpty()) {
                return true;
            }
            for (String sym : checkSymbols) {
                if (computeSymbolBonus(doc, sym, plan, false) > 0.0) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasMatchedDeclarationCandidate(List<Document> documents,
                                                   StructuralQueryPlan plan,
                                                   String primarySymbol,
                                                   List<String> targetSymbols) {
        if (documents == null || documents.isEmpty()) {
            return false;
        }
        List<String> checkSymbols = new ArrayList<>();
        if (primarySymbol != null && !primarySymbol.isBlank()) {
            checkSymbols.add(primarySymbol);
        }
        if (targetSymbols != null) {
            checkSymbols.addAll(targetSymbols);
        }
        if (checkSymbols.isEmpty()) {
            return false;
        }
        for (Document doc : documents) {
            if (doc == null || doc.getMetadata() == null) {
                continue;
            }
            String type = String.valueOf(doc.getMetadata().getOrDefault("type", ""));
            if (!isTypeDeclaration(doc)
                    && !"METHOD".equalsIgnoreCase(type)
                    && !"CONSTRUCTOR".equalsIgnoreCase(type)) {
                continue;
            }
            for (String sym : checkSymbols) {
                if (computeSymbolBonus(doc, sym, plan, false) > 0.0) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Computes the raw symbol match bonus of a candidate document against an individual symbol.
     */
    private double computeSymbolBonus(Document doc, String symbol) {
        return computeSymbolBonus(doc, symbol, null, false);
    }

    private double computeSymbolBonus(Document doc, String symbol,
                                      StructuralQueryPlan plan,
                                      boolean suppressFieldElementMatch) {
        if (symbol == null || symbol.isBlank() || doc == null) {
            return 0.0;
        }
        Map<String, Object> meta = doc.getMetadata();
        String elementName = (meta != null && meta.get("elementName") != null) ? String.valueOf(meta.get("elementName")) : "";
        String methodName = (meta != null && meta.get("methodName") != null) ? String.valueOf(meta.get("methodName")) : "";
        String className = (meta != null && meta.get("className") != null) ? String.valueOf(meta.get("className")) : "";

        double elemBonus = (config != null) ? config.getSymbolBonusElement() : IntentRetrievalConfig.BASELINE_SYMBOL_BONUS_ELEMENT;
        double fragBonus = (config != null) ? config.getSymbolBonusFragment() : IntentRetrievalConfig.BASELINE_SYMBOL_BONUS_FRAGMENT;
        double classBonus = (config != null) ? config.getSymbolBonusClass() : IntentRetrievalConfig.BASELINE_SYMBOL_BONUS_CLASS;

        double bonus = 0.0;
        boolean elementMatched = false;
        boolean nameMatchesElement = !suppressFieldElementMatch
                && (symbol.equalsIgnoreCase(elementName) || symbol.equalsIgnoreCase(methodName));
        boolean nameMatchesFragment = !suppressFieldElementMatch
                && !nameMatchesElement && elementName.startsWith(symbol + "#");

        if (nameMatchesElement || nameMatchesFragment) {
            List<QualifiedTarget> qualifiedTargetsForMember = new ArrayList<>();
            List<QualifiedTarget> unqualifiedTargetsForMember = new ArrayList<>();
            if (plan != null) {
                for (QualifiedTarget qt : plan.targets()) {
                    if (qt.member() != null && symbol.equalsIgnoreCase(qt.member())) {
                        if (qt.owner() != null) {
                            qualifiedTargetsForMember.add(qt);
                        } else {
                            unqualifiedTargetsForMember.add(qt);
                        }
                    }
                }
            }

            if (!qualifiedTargetsForMember.isEmpty()) {
                // Qualified target(s) bind this member name to explicit owner(s):
                // conflicting owners MUST NOT receive exact-match bonus!
                double bestQualifiedBonus = 0.0;
                for (QualifiedTarget qt : qualifiedTargetsForMember) {
                    if (!qt.matchesOwner(meta)) {
                        continue;
                    }
                    double base = nameMatchesElement ? elemBonus : fragBonus;
                    if (qt.erasedSignature() != null) {
                        base = qt.matchesSignature(meta) ? (base + 20.0) : (base * 0.40);
                    }
                    if (base > bestQualifiedBonus) {
                        bestQualifiedBonus = base;
                    }
                }
                if (bestQualifiedBonus > 0.0) {
                    bonus += bestQualifiedBonus;
                    elementMatched = true;
                } else if (!unqualifiedTargetsForMember.isEmpty()) {
                    double base = computeUnqualifiedMemberBonus(symbol, plan, meta,
                            nameMatchesElement ? elemBonus : fragBonus, unqualifiedTargetsForMember);
                    bonus += base;
                    elementMatched = base > 0.0;
                }
            } else {
                double base = computeUnqualifiedMemberBonus(symbol, plan, meta,
                        nameMatchesElement ? elemBonus : fragBonus, unqualifiedTargetsForMember);
                bonus += base;
                elementMatched = base > 0.0;
            }
        }

        if (!suppressFieldElementMatch && matchesOwnerClassSymbol(doc, symbol, plan)) {
            bonus += classBonus;
        }
        return bonus;
    }

    private static double computeUnqualifiedMemberBonus(String symbol,
                                                        StructuralQueryPlan plan,
                                                        Map<String, Object> meta,
                                                        double baseBonus,
                                                        List<QualifiedTarget> unqualifiedTargets) {
        double scaled = baseBonus;
        if (plan != null) {
            Integer declCount = plan.declarationCounts().get(symbol);
            if (declCount != null && declCount > 1) {
                scaled = baseBonus / Math.pow(declCount, 0.75);
            }
        }
        if (unqualifiedTargets != null && !unqualifiedTargets.isEmpty()) {
            boolean anyHasSignature = unqualifiedTargets.stream().anyMatch(t -> t.erasedSignature() != null);
            if (anyHasSignature) {
                boolean sigMatched = unqualifiedTargets.stream().anyMatch(t -> t.erasedSignature() != null && t.matchesSignature(meta));
                scaled = sigMatched ? (scaled + 20.0) : (scaled * 0.40);
            }
        }
        return scaled;
    }

    private static boolean matchesOwnerClassSymbol(Document doc, String symbol, StructuralQueryPlan plan) {
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) {
            return false;
        }
        String className = meta.get("className") != null ? String.valueOf(meta.get("className")) : "";
        if (!symbol.equalsIgnoreCase(className)) {
            return false;
        }
        if (plan != null) {
            for (QualifiedTarget qt : plan.targets()) {
                if (qt.owner() != null && qt.owner().contains(".")) {
                    String simple = qt.owner().substring(qt.owner().lastIndexOf('.') + 1);
                    if (symbol.equalsIgnoreCase(simple) && qt.conflictsWithOwner(meta)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean hasConflictingQualifiedTarget(Map<String, Object> meta, String symbol, StructuralQueryPlan plan) {
        if (plan == null || symbol == null || symbol.isBlank()) {
            return false;
        }
        boolean hasQualified = false;
        boolean matchesAnyQualifiedOwner = false;
        boolean hasUnqualified = false;
        for (QualifiedTarget qt : plan.targets()) {
            if (qt.member() != null && symbol.equalsIgnoreCase(qt.member())) {
                if (qt.owner() != null) {
                    hasQualified = true;
                    if (qt.matchesOwner(meta)) {
                        matchesAnyQualifiedOwner = true;
                    }
                } else {
                    hasUnqualified = true;
                }
            }
        }
        return hasQualified && !matchesAnyQualifiedOwner && !hasUnqualified;
    }

    private static List<String> extractSymbolsFromPlan(StructuralQueryPlan plan) {
        if (plan == null || plan.targets().isEmpty()) {
            return List.of();
        }
        Set<String> symbols = new LinkedHashSet<>();
        for (QualifiedTarget target : plan.targets()) {
            if (target.member() != null) {
                symbols.add(target.member());
            } else if (target.owner() != null) {
                symbols.add(target.owner());
            }
        }
        for (QualifiedTarget target : plan.targets()) {
            if (target.owner() != null) {
                symbols.add(target.owner());
            }
        }
        return List.copyOf(symbols);
    }

    private static List<String> mergeTargetSymbols(StructuralQueryPlan plan,
                                                     String primarySymbol,
                                                     List<String> targetSymbols) {
        Set<String> merged = new LinkedHashSet<>();
        if (targetSymbols != null) {
            for (String s : targetSymbols) {
                if (s != null && !s.isBlank()) {
                    merged.add(s);
                }
            }
        }
        if (primarySymbol != null && !primarySymbol.isBlank()) {
            merged.add(primarySymbol);
        }
        if (plan != null) {
            for (QualifiedTarget target : plan.targets()) {
                if (target.member() != null) {
                    merged.add(target.member());
                }
                if (target.owner() != null) {
                    merged.add(target.owner());
                }
            }
        }
        return List.copyOf(merged);
    }

    private static boolean hasExplicitFieldTarget(StructuralQueryPlan plan) {
        if (plan == null) {
            return false;
        }
        return plan.targets().stream().anyMatch(t -> t.kind() == QualifiedTarget.EntityKind.FIELD);
    }

    private static boolean isTestDocumentPath(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Object rawPath = doc.getMetadata().get("filePath");
        if (rawPath == null) {
            return false;
        }
        String filePath = String.valueOf(rawPath).toLowerCase(Locale.ROOT).replace('\\', '/');
        return filePath.contains("src/test/")
                || filePath.contains("/test/")
                || filePath.contains("test_sourcecode")
                || filePath.contains("-testing/");
    }

    private static boolean isExplicitlyRequestedTest(Document doc, StructuralQueryPlan plan, List<String> targetSymbols) {
        String query = (plan != null) ? plan.query() : null;
        if (query != null && !query.isBlank() && TEST_INTENT_QUERY_PATTERN.matcher(query).find()) {
            return true;
        }
        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) {
            return false;
        }
        String className = meta.get("className") != null ? String.valueOf(meta.get("className")) : "";
        String elementName = meta.get("elementName") != null ? String.valueOf(meta.get("elementName")) : "";
        if (!className.isBlank() && className.toLowerCase(Locale.ROOT).contains("test")) {
            if (targetSymbols != null && targetSymbols.stream().anyMatch(s -> className.equalsIgnoreCase(s))) {
                return true;
            }
            if (plan != null && plan.targets().stream().anyMatch(t -> t.owner() != null && t.matchesOwner(meta))) {
                return true;
            }
        }
        if (!elementName.isBlank() && elementName.toLowerCase(Locale.ROOT).startsWith("test")) {
            if (targetSymbols != null && targetSymbols.stream().anyMatch(s -> elementName.equalsIgnoreCase(s))) {
                return true;
            }
            return plan != null && plan.targets().stream().anyMatch(t -> t.member() != null && t.matchesMember(meta));
        }
        return false;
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
                // Preserve rank fusion for graph-only hits too. No raw graph strength or second graph nudge.
                if (EvaluationScope.rankOnly()) return new ScoreExtraction(ScoreChannel.RRF, rrfScore);
                Double textRrfScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_TEXT_RRF_SCORE, "text_rrf_score");
                Integer denseRank = firstInteger(meta, RetrievalConstants.METADATA_DENSE_RANK, "dense_rank");
                Integer sparseRank = firstInteger(meta, RetrievalConstants.METADATA_SPARSE_RANK, "sparse_rank");
                Integer graphRank = firstInteger(meta, RetrievalConstants.METADATA_GRAPH_RANK, "graph_rank");
                Object provObj = firstNonNull(meta, RetrievalConstants.METADATA_FUSION_PROVENANCE, "fusion_provenance");
                boolean graphOnly = RetrievalConstants.PROVENANCE_GRAPH_ONLY.equals(String.valueOf(provObj))
                        || (denseRank == null && sparseRank == null && graphRank != null);
                if (graphOnly) {
                    Double graphScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_GRAPH_SCORE, "graphScore");
                    if (graphScore != null) {
                        return new ScoreExtraction(ScoreChannel.GRAPH, graphScore);
                    }
                }
                if (textRrfScore != null && textRrfScore > 0.0
                        && graphRank != null && graphRank > 0
                        && (denseRank != null || sparseRank != null)) {
                    double boundedGraphNudge = Math.min(0.00065, 0.04 / (60.0 + graphRank));
                    return new ScoreExtraction(ScoreChannel.RRF, textRrfScore + boundedGraphNudge);
                }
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
                if (EvaluationScope.rankOnly()) return ScoreExtraction.NONE;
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
        Integer denseRank = firstInteger(meta, RetrievalConstants.METADATA_DENSE_RANK, "dense_rank");
        Integer sparseRank = firstInteger(meta, RetrievalConstants.METADATA_SPARSE_RANK, "sparse_rank");
        Integer graphRank = firstInteger(meta, RetrievalConstants.METADATA_GRAPH_RANK, "graph_rank");
        Object provObj = firstNonNull(meta, RetrievalConstants.METADATA_FUSION_PROVENANCE, "fusion_provenance");
        if (provObj != null) {
            String prov = String.valueOf(provObj);
            if (RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE.equals(prov)) {
                return CONSENSUS_PRIMARY_BONUS_RATIO;
            }
            if (RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH.equals(prov)) {
                boolean hasAnchoredTextRrf = firstFiniteDouble(meta, RetrievalConstants.METADATA_TEXT_RRF_SCORE, "text_rrf_score") != null;
                boolean deepTailTextOnly = !hasAnchoredTextRrf
                        && denseRank != null && denseRank > 10
                        && sparseRank != null && sparseRank > 10;
                return deepTailTextOnly ? 0.0 : CONSENSUS_PRIMARY_BONUS_RATIO;
            }
            if (RetrievalConstants.PROVENANCE_DENSE_AND_GRAPH.equals(prov)
                    || RetrievalConstants.PROVENANCE_SPARSE_AND_GRAPH.equals(prov)) {
                return computePartialGraphConsensusBonus(meta, denseRank, sparseRank);
            }
            return 0.0;
        }
        if (denseRank != null && sparseRank != null) {
            if (graphRank != null && denseRank > 10 && sparseRank > 10) {
                return 0.0;
            }
            return CONSENSUS_PRIMARY_BONUS_RATIO;
        }
        if ((denseRank != null || sparseRank != null) && graphRank != null) {
            return computePartialGraphConsensusBonus(meta, denseRank, sparseRank);
        }
        return 0.0;
    }

    private static double computePartialGraphConsensusBonus(Map<String, Object> meta,
                                                            Integer denseRank,
                                                            Integer sparseRank) {
        if (EvaluationScope.rankOnly()) return 0.0;
        if (!EvaluationScope.mechanisms().confidenceDependentRerankingEnabled()) return CONSENSUS_PARTIAL_BASE_RATIO;
        if (hasOnlyWeakTextBranchRanks(denseRank, sparseRank)) {
            return 0.0;
        }
        Double graphScore = firstFiniteDouble(meta, RetrievalConstants.METADATA_GRAPH_SCORE, "graphScore");
        Integer edgeTier = firstInteger(meta, RetrievalConstants.METADATA_EDGE_TIER, "edgeTier");
        Integer hop = firstInteger(meta, RetrievalConstants.METADATA_GRAPH_HOP, "graph_hop");
        boolean highTierOne = (edgeTier != null)
                ? (edgeTier == 1)
                : (!hasStructuredGraphEvidence(meta) && hop != null && hop == 1 && graphScore != null && graphScore >= 0.60);
        if (highTierOne && graphScore != null && graphScore > 0.0) {
            return CONSENSUS_PARTIAL_BASE_RATIO
                    + (CONSENSUS_PARTIAL_BONUS_RATIO - CONSENSUS_PARTIAL_BASE_RATIO) * clamp01(graphScore);
        }
        return CONSENSUS_PARTIAL_BASE_RATIO;
    }

    private static double computeCallSiteProvenanceBonus(Map<String, Object> meta) {
        if (!EvaluationScope.mechanisms().edgeConfidenceAndCallSiteCategoryEnabled()) return 25.0;
        if (meta == null) {
            return 25.0;
        }
        var evidence = GraphEvidenceMerger.extractCallSiteEvidence(meta);
        if (evidence.isEmpty()) {
            // Backward compatibility for flat ROUTE_CALL_SITE fixtures
            return 25.0;
        }
        if (Boolean.TRUE.equals(meta.get(RetrievalConstants.METADATA_CALL_SITE_DIRECT_ANSWER))
                || evidence.stream().anyMatch(e -> e.answerClassification()
                        == com.shravan.astra.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER)) {
            return 25.0;
        }
        int bestRank = Integer.MAX_VALUE;
        for (var ev : evidence) {
            int rank = EvaluationScope.mechanisms().edgeConfidenceAndCallSiteCategoryEnabled() ? ev.category().rankOrder() : 1;
            if (rank < bestRank) {
                bestRank = rank;
            }
        }
        return switch (bestRank) {
            case 2, 3 -> 12.0; // Unverified INTERFACE_DISPATCH or METHOD_REFERENCE
            case 4 -> 10.0;    // SPRING_USAGE framework wiring
            default -> 3.0;    // UNRESOLVED_CANDIDATE supporting hint only
        };
    }

    private static boolean hasOnlyWeakTextBranchRanks(Integer denseRank, Integer sparseRank) {
        if (denseRank == null && sparseRank == null) {
            return false;
        }
        boolean denseStrong = denseRank != null && denseRank <= 8;
        boolean sparseStrong = sparseRank != null && sparseRank <= 8;
        return !denseStrong && !sparseStrong;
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

    private static Integer firstInteger(Map<String, Object> meta, String primaryKey, String secondaryKey) {
        if (meta == null) {
            return null;
        }
        Integer primary = parseInteger(meta.get(primaryKey));
        return (primary != null) ? primary : parseInteger(meta.get(secondaryKey));
    }

    private static Integer parseInteger(Object obj) {
        if (obj instanceof Number num) {
            double val = num.doubleValue();
            return Double.isFinite(val) ? (int) Math.round(val) : null;
        }
        if (obj instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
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
