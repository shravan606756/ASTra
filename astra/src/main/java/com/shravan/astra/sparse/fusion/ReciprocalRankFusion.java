package com.shravan.astra.sparse.fusion;

import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Weighted Reciprocal Rank Fusion (RRF) for combining dense vector and sparse BM25 candidate lists.
 *
 * <p>Reciprocal Rank Fusion calculates a fused score for each document across candidate result lists:
 * <pre>
 *   RRF(d) = ∑ [ w_m * (1.0 / (k + rank_m(d))) ]
 * </pre>
 * where:
 * <ul>
 *   <li>{@code rank_m(d)} is the 1-based rank (1, 2, ...) of document {@code d} in list {@code m}.</li>
 *   <li>{@code k} is a smoothing constant (default: 60) configured via {@link RetrievalConfig#getRrfK()}.</li>
 *   <li>{@code w_m} is the list weight (dense or sparse), configured globally or per {@link QueryIntent}.</li>
 * </ul>
 *
 * <h3>Canonical Dense Data</h3>
 * <p>When a document appears in both dense and sparse candidate lists, the dense {@link Document} instance
 * is preserved as the canonical representation (preserving its content, chunk metadata, and embeddings),
 * while its score is updated to the fused RRF score. Documents appearing in only one list retain their
 * original representation with their score updated.
 *
 * <h3>Deterministic Tie-Breaking</h3>
 * <p>When two documents achieve identical fused scores, ties are deterministically resolved by sorting
 * ascending on the document's unique identifier.
 *
 * <h3>Equal-Weight List-Depth Condition</h3>
 * <p>When list weights are equal ({@code w_dense = w_sparse = w}), the fused score for a document
 * present in both lists at ranks {@code (r_1, r_2)} is:
 * <pre>
 *   S(r_1, r_2) = w * (1 / (k + r_1) + 1 / (k + r_2))
 * </pre>
 * A document appearing in only one candidate list at rank {@code r} achieves:
 * <pre>
 *   S(r, ∞) = w / (k + r)
 * </pre>
 * The maximum score for an exclusive single-list document occurs at rank 1:
 * <pre>
 *   S_single_max = w / (k + 1)
 * </pre>
 * An intersection document appearing at equal ranks {@code r_1 = r_2 = r} strictly outperforms
 * any single-list document whenever:
 * <pre>
 *   2 / (k + r) > 1 / (k + 1)  <=>  2(k + 1) > k + r  <=>  r < k + 2
 * </pre>
 * With default {@code k = 60}, any document appearing within the top 61 positions of both lists
 * ({@code r <= 61}) is mathematically guaranteed to outrank even the top-ranked (#1) exclusive document.
 *
 * <p>Furthermore, when candidate list depth {@code L} is bounded such that {@code L <= k}:
 * <pre>
 *   S_intersection_min = 2w / (k + L) >= 2w / (2k) = w / k > w / (k + 1)
 * </pre>
 * Thus, whenever list depth {@code L <= k}, <em>all</em> documents present in both candidate lists
 * will rank strictly above <em>any</em> document appearing in only one candidate list.
 */
@Component
public class ReciprocalRankFusion {

    private static final Logger log = LoggerFactory.getLogger(ReciprocalRankFusion.class);

    private final RetrievalConfig config;

    public ReciprocalRankFusion() {
        this(new RetrievalConfig());
    }

    @Autowired(required = false)
    public ReciprocalRankFusion(RetrievalConfig config) {
        this.config = (config != null) ? config : new RetrievalConfig();
    }

    /**
     * Fuses dense and sparse candidate lists using intent-specific weights and configured k.
     *
     * @param denseDocs  ranked candidate documents from vector search (1-based rank by index)
     * @param sparseDocs ranked candidate documents from Lucene BM25 search (1-based rank by index)
     * @param intent     the classified query intent (used to lookup per-intent weights)
     * @param limit      maximum number of fused documents to return
     * @return fused, ranked, deduplicated, and truncated documents
     */
    public List<Document> fuse(List<Document> denseDocs, List<Document> sparseDocs,
                               QueryIntent intent, int limit) {
        double denseWeight = config.getDenseWeight(intent);
        double sparseWeight = config.getSparseWeight(intent);
        return fuse(denseDocs, sparseDocs, denseWeight, sparseWeight, limit);
    }

    /**
     * Fuses dense, sparse, and graph candidate lists using intent-specific weights and configured k.
     * When graph retrieval is disabled or {@code graphDocs} is null/empty, behaves identically to
     * two-list {@link #fuse(List, List, QueryIntent, int)}.
     */
    public List<Document> fuse(List<Document> denseDocs, List<Document> sparseDocs, List<Document> graphDocs,
                               QueryIntent intent, int limit) {
        if (!config.isGraphEnabled() || graphDocs == null || graphDocs.isEmpty()) {
            return fuse(denseDocs, sparseDocs, intent, limit);
        }
        double denseWeight = config.getDenseWeight(intent);
        double sparseWeight = config.getSparseWeight(intent);
        double graphWeight = config.getGraphWeight(intent);
        return fuse(denseDocs, sparseDocs, graphDocs, denseWeight, sparseWeight, graphWeight, limit);
    }

    /**
     * Fuses dense, sparse, and graph candidate lists using default weights and configured k.
     * Named distinctly from four-argument {@link #fuse(List, List, QueryIntent, int)} so null intent calls
     * remain unambiguous.
     */
    public List<Document> fuseWithGraph(List<Document> denseDocs, List<Document> sparseDocs,
                                        List<Document> graphDocs, int limit) {
        if (!config.isGraphEnabled() || graphDocs == null || graphDocs.isEmpty()) {
            return fuse(denseDocs, sparseDocs, limit);
        }
        return fuse(denseDocs, sparseDocs, graphDocs,
                config.getDefaultDenseWeight(),
                config.getDefaultSparseWeight(),
                config.getDefaultGraphWeight(),
                limit);
    }

    /**
     * Core three-list RRF algorithm combining dense, sparse, and code-graph ranked lists.
     * Graph reservations may only replace single-text-branch results below the leading slot.
     * When graph retrieval is disabled, {@code graphWeight <= 0}, or {@code graphDocs} is null/empty,
     * delegates strictly to two-list {@link #fuse(List, List, double, double, int)}.
     */
    public List<Document> fuse(List<Document> denseDocs, List<Document> sparseDocs, List<Document> graphDocs,
                               double denseWeight, double sparseWeight, double graphWeight, int limit) {
        if (EvaluationScope.trace() != null) {
            EvaluationScope.fusionInput(denseDocs);
            EvaluationScope.fusionInput(sparseDocs);
            EvaluationScope.fusionInput(graphDocs);
        }
        return EvaluationScope.timed("rrf", () -> executeFuse(denseDocs, sparseDocs, graphDocs, denseWeight, sparseWeight, graphWeight, limit));
    }

    private List<Document> executeFuse(List<Document> denseDocs, List<Document> sparseDocs, List<Document> graphDocs,
                               double denseWeight, double sparseWeight, double graphWeight, int limit) {
        if (!config.isGraphEnabled() || graphWeight <= 0.0 || graphDocs == null || graphDocs.isEmpty()) {
            return fuse(denseDocs, sparseDocs, denseWeight, sparseWeight, limit);
        }
        if ((denseDocs == null || denseDocs.isEmpty())
                && (sparseDocs == null || sparseDocs.isEmpty())
                && graphDocs.isEmpty()) {
            return Collections.emptyList();
        }

        int k = config.getRrfK();
        Map<String, FusionCandidate> candidateMap = new LinkedHashMap<>();

        if (denseDocs != null && denseWeight > 0.0) {
            for (int i = 0; i < denseDocs.size(); i++) {
                Document doc = denseDocs.get(i);
                int rank = i + 1;
                String id = getDocumentKey(doc);
                FusionCandidate cand = findCandidate(candidateMap, id, doc);
                if (cand.denseRank == 0) {
                    double contribution = denseWeight * (1.0 / (k + rank));
                    cand.score += contribution;
                    cand.textScore += contribution;
                    cand.denseDocument = doc;
                    cand.denseRank = rank;
                } else {
                    cand.denseDocument = mergeAliasEvidence(cand.denseDocument, doc);
                }
            }
        }

        if (sparseDocs != null && sparseWeight > 0.0) {
            for (int i = 0; i < sparseDocs.size(); i++) {
                Document doc = sparseDocs.get(i);
                int rank = i + 1;
                String id = getDocumentKey(doc);
                FusionCandidate cand = findCandidate(candidateMap, id, doc);
                if (cand.sparseRank == 0) {
                    double contribution = sparseWeight * (1.0 / (k + rank));
                    cand.score += contribution;
                    cand.textScore += contribution;
                    cand.sparseDocument = doc;
                    cand.sparseRank = rank;
                } else {
                    cand.sparseDocument = mergeAliasEvidence(cand.sparseDocument, doc);
                }
            }
        }

        for (int i = 0; i < graphDocs.size(); i++) {
            Document doc = graphDocs.get(i);
            int rank = i + 1;
            String id = getDocumentKey(doc);
            FusionCandidate cand = findCandidate(candidateMap, id, doc);
            if (cand.graphRank == 0) {
                cand.score += graphWeight * (1.0 / (k + rank));
                cand.graphDocument = doc;
                cand.graphRank = rank;
            } else {
                cand.graphDocument = mergeAliasEvidence(cand.graphDocument, doc);
            }
        }

        List<FusionCandidate> sorted = new ArrayList<>(candidateMap.values());
        sorted.sort((a, b) -> {
            int cmp = Double.compare(b.score, a.score);
            if (cmp != 0) {
                return cmp;
            }
            return a.id.compareTo(b.id);
        });

        int maxAllowed = (config != null && config.getMaxCandidateDepth() > 0)
                ? config.getMaxCandidateDepth()
                : Integer.MAX_VALUE;
        int targetLimit = (limit > 0) ? Math.min(limit, maxAllowed) : Math.min(sorted.size(), maxAllowed);
        int max = Math.min(sorted.size(), targetLimit);
        List<FusionCandidate> selected = new ArrayList<>(sorted.subList(0, max));

        // When legacyRankOnly is inactive, reserve a bounded share of the existing pool cap
        // for top graph-only discoveries so disjoint dense/sparse lists cannot silently evict them
        // before reranking. Never expands the total pool cap.
        if (graphWeight > 0.0 && !graphDocs.isEmpty() && max > 1 && sorted.size() > max
                && !EvaluationScope.rankOnly()) {
            double reservedShare = config != null
                    ? config.getStructuredReservedGraphShare()
                    : RetrievalConfig.BASELINE_STRUCTURED_RESERVED_GRAPH_SHARE;
            if (reservedShare > 0.0) {
                int targetGraphOnly = Math.min(max / 2, Math.max(1, (int) Math.round(max * reservedShare)));
                int existingGraphOnly = 0;
                for (FusionCandidate cand : selected) {
                    if (isGraphOnlyCandidate(cand)) {
                        existingGraphOnly++;
                    }
                }
                int needed = targetGraphOnly - existingGraphOnly;
                if (needed > 0) {
                    List<FusionCandidate> evictedGraphOnly = new ArrayList<>();
                    for (int i = max; i < sorted.size() && evictedGraphOnly.size() < needed; i++) {
                        FusionCandidate cand = sorted.get(i);
                        if (isGraphOnlyCandidate(cand)) {
                            evictedGraphOnly.add(cand);
                        }
                    }
                    int replaced = 0;
                    for (FusionCandidate graphCand : evictedGraphOnly) {
                        int victimIdx = findLowestEvictableIndex(selected);
                        if (victimIdx < 0) {
                            break;
                        }
                        selected.set(victimIdx, graphCand);
                        replaced++;
                    }
                    if (replaced > 0) {
                        selected.sort((a, b) -> {
                            int cmp = Double.compare(b.score, a.score);
                            if (cmp != 0) {
                                return cmp;
                            }
                            return a.id.compareTo(b.id);
                        });
                    }
                }
            }
        }

        List<Document> result = new ArrayList<>(selected.size());

        for (int i = 0; i < selected.size(); i++) {
            FusionCandidate cand = selected.get(i);
            Document canonical = cand.denseDocument != null
                    ? cand.denseDocument
                    : (cand.sparseDocument != null ? cand.sparseDocument : cand.graphDocument);

            Map<String, Object> metadata = new LinkedHashMap<>(
                    canonical.getMetadata() != null ? canonical.getMetadata() : Map.of());
            metadata.put(RetrievalConstants.METADATA_RRF_SCORE, cand.score);
            metadata.put("rrf_score", cand.score);
            if (cand.textScore > 0.0) {
                metadata.put(RetrievalConstants.METADATA_TEXT_RRF_SCORE, cand.textScore);
                metadata.put("text_rrf_score", cand.textScore);
            }
            metadata.put("score", cand.score);
            metadata.put(RetrievalConstants.METADATA_RRF_RANK, i + 1);
            metadata.put("rrf_rank", i + 1);

            if (cand.denseRank > 0) {
                metadata.put(RetrievalConstants.METADATA_DENSE_RANK, cand.denseRank);
                metadata.put("dense_rank", cand.denseRank);
            }
            if (cand.sparseRank > 0) {
                metadata.put(RetrievalConstants.METADATA_SPARSE_RANK, cand.sparseRank);
                metadata.put("sparse_rank", cand.sparseRank);
            }
            if (cand.graphRank > 0) {
                metadata.put(RetrievalConstants.METADATA_GRAPH_RANK, cand.graphRank);
                metadata.put("graph_rank", cand.graphRank);
            }

            String provenance = resolveProvenance(cand.denseRank > 0, cand.sparseRank > 0, cand.graphRank > 0);
            metadata.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, provenance);
            metadata.put("fusion_provenance", provenance);

            if (cand.denseDocument != null) {
                Double ds = extractCandidateDenseScore(cand.denseDocument);
                if (ds != null) {
                    metadata.put(RetrievalConstants.METADATA_DENSE_SCORE, ds);
                }
            }
            if (cand.sparseDocument != null) {
                Double ss = extractCandidateSparseScore(cand.sparseDocument);
                if (ss != null) {
                    metadata.put(RetrievalConstants.METADATA_SPARSE_SCORE, ss);
                    metadata.put("sparse_score", ss);
                }
            }
            if (cand.denseDocument != null && cand.denseDocument != canonical) {
                com.shravan.astra.service.retrieval.GraphEvidenceMerger.mergeEvidence(
                        metadata, cand.denseDocument.getMetadata());
            }
            if (cand.sparseDocument != null && cand.sparseDocument != canonical) {
                com.shravan.astra.service.retrieval.GraphEvidenceMerger.mergeEvidence(
                        metadata, cand.sparseDocument.getMetadata());
            }
            if (cand.graphDocument != null) {
                com.shravan.astra.service.retrieval.GraphEvidenceMerger.mergeEvidence(
                        metadata, cand.graphDocument.getMetadata());
                Double gs = extractCandidateGraphScore(cand.graphDocument);
                if (gs != null) {
                    metadata.putIfAbsent(RetrievalConstants.METADATA_GRAPH_SCORE, gs);
                    metadata.putIfAbsent("graph_score", gs);
                }
            }

            Set<String> routes = collectExistingRoutes(metadata.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES));
            if (cand.denseRank > 0) {
                routes.add(RetrievalConstants.ROUTE_VECTOR);
            }
            if (cand.sparseRank > 0) {
                routes.add(RetrievalConstants.ROUTE_SPARSE);
            }
            if (cand.graphRank > 0) {
                routes.add(RetrievalConstants.ROUTE_GRAPH);
            }
            metadata.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);

            result.add(canonical.mutate().metadata(metadata).score(cand.score).build());
        }

        log.debug("RRF fused {} dense, {} sparse, {} graph candidates into {} results (limit: {})",
                denseDocs != null ? denseDocs.size() : 0,
                sparseDocs != null ? sparseDocs.size() : 0,
                graphDocs.size(),
                result.size(), limit);

        return result;
    }

    /**
     * Fuses dense and sparse candidate lists using default weights and configured k.
     *
     * @param denseDocs  ranked candidate documents from vector search
     * @param sparseDocs ranked candidate documents from Lucene BM25 search
     * @param limit      maximum number of fused documents to return
     * @return fused documents
     */
    public List<Document> fuse(List<Document> denseDocs, List<Document> sparseDocs, int limit) {
        return fuse(denseDocs, sparseDocs, config.getDefaultDenseWeight(), config.getDefaultSparseWeight(), limit);
    }

    /**
     * Core fusion algorithm combining two ranked lists with explicit weights and configured k.
     *
     * @param denseDocs    ranked candidate documents from dense retrieval
     * @param sparseDocs   ranked candidate documents from sparse retrieval
     * @param denseWeight  weight multiplier for dense rankings
     * @param sparseWeight weight multiplier for sparse rankings
     * @param limit        maximum number of documents to return (if <= 0, returns all)
     * @return fused, ranked documents with canonical dense representations and deterministic tie-breaking
     */
    public List<Document> fuse(List<Document> denseDocs, List<Document> sparseDocs,
                               double denseWeight, double sparseWeight, int limit) {
        if (EvaluationScope.trace() != null) {
            EvaluationScope.fusionInput(denseDocs);
            EvaluationScope.fusionInput(sparseDocs);
        }
        return EvaluationScope.timed("rrf", () -> executeFuse(denseDocs, sparseDocs, denseWeight, sparseWeight, limit));
    }

    private List<Document> executeFuse(List<Document> denseDocs, List<Document> sparseDocs,
                               double denseWeight, double sparseWeight, int limit) {
        if ((denseDocs == null || denseDocs.isEmpty()) && (sparseDocs == null || sparseDocs.isEmpty())) {
            return Collections.emptyList();
        }

        int k = config.getRrfK();
        Map<String, FusionCandidate> candidateMap = new LinkedHashMap<>();

        // Process dense documents (1-based ranks)
        if (denseDocs != null) {
            for (int i = 0; i < denseDocs.size(); i++) {
                Document doc = denseDocs.get(i);
                int rank = i + 1; // 1-based rank
                String id = getDocumentKey(doc);
                double contribution = denseWeight * (1.0 / (k + rank));

                FusionCandidate cand = findCandidate(candidateMap, id, doc);
                if (cand.denseRank == 0 || cand.denseDocument.getId().equals(doc.getId())) {
                    cand.score += contribution;
                    cand.denseRank = rank;
                }
                cand.denseDocument = cand.denseDocument == null ? doc : mergeAliasEvidence(cand.denseDocument, doc);
            }
        }

        // Process sparse documents (1-based ranks)
        if (sparseDocs != null) {
            for (int i = 0; i < sparseDocs.size(); i++) {
                Document doc = sparseDocs.get(i);
                int rank = i + 1; // 1-based rank
                String id = getDocumentKey(doc);
                double contribution = sparseWeight * (1.0 / (k + rank));

                FusionCandidate cand = findCandidate(candidateMap, id, doc);
                if (cand.sparseRank == 0 || cand.sparseDocument.getId().equals(doc.getId())) {
                    cand.score += contribution;
                    cand.sparseRank = rank;
                }
                cand.sparseDocument = cand.sparseDocument == null ? doc : mergeAliasEvidence(cand.sparseDocument, doc);
            }
        }

        // Sort candidates: descending by fused score, then ascending by ID for deterministic tie-breaking
        List<FusionCandidate> sorted = new ArrayList<>(candidateMap.values());
        sorted.sort((a, b) -> {
            int cmp = Double.compare(b.score, a.score);
            if (cmp != 0) {
                return cmp;
            }
            return a.id.compareTo(b.id);
        });

        int maxAllowed = (config != null && config.getMaxCandidateDepth() > 0)
                ? config.getMaxCandidateDepth()
                : Integer.MAX_VALUE;
        int targetLimit = (limit > 0) ? Math.min(limit, maxAllowed) : Math.min(sorted.size(), maxAllowed);
        int max = Math.min(sorted.size(), targetLimit);
        List<Document> result = new ArrayList<>(max);

        for (int i = 0; i < max; i++) {
            FusionCandidate cand = sorted.get(i);
            // Canonical dense data preferred; sparse used if document was only in sparse list
            Document canonical = (cand.denseDocument != null) ? cand.denseDocument : cand.sparseDocument;

            Map<String, Object> metadata = new LinkedHashMap<>(canonical.getMetadata() != null ? canonical.getMetadata() : Map.of());
            metadata.put(RetrievalConstants.METADATA_RRF_SCORE, cand.score);
            metadata.put("rrf_score", cand.score);
            if (cand.textScore > 0.0) {
                metadata.put(RetrievalConstants.METADATA_TEXT_RRF_SCORE, cand.textScore);
                metadata.put("text_rrf_score", cand.textScore);
            }
            metadata.put("score", cand.score);
            metadata.put(RetrievalConstants.METADATA_RRF_RANK, i + 1);
            metadata.put("rrf_rank", i + 1);

            if (cand.denseRank > 0) {
                metadata.put(RetrievalConstants.METADATA_DENSE_RANK, cand.denseRank);
                metadata.put("dense_rank", cand.denseRank);
            }
            if (cand.sparseRank > 0) {
                metadata.put(RetrievalConstants.METADATA_SPARSE_RANK, cand.sparseRank);
                metadata.put("sparse_rank", cand.sparseRank);
            }

            String provenance;
            if (cand.denseRank > 0 && cand.sparseRank > 0) {
                provenance = RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE;
            } else if (cand.denseRank > 0) {
                provenance = RetrievalConstants.PROVENANCE_DENSE_ONLY;
            } else {
                provenance = RetrievalConstants.PROVENANCE_SPARSE_ONLY;
            }
            metadata.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, provenance);
            metadata.put("fusion_provenance", provenance);

            if (cand.denseDocument != null) {
                Double ds = extractCandidateDenseScore(cand.denseDocument);
                if (ds != null) {
                    metadata.put(RetrievalConstants.METADATA_DENSE_SCORE, ds);
                }
            }
            if (cand.sparseDocument != null) {
                Double ss = extractCandidateSparseScore(cand.sparseDocument);
                if (ss != null) {
                    metadata.put(RetrievalConstants.METADATA_SPARSE_SCORE, ss);
                    metadata.put("sparse_score", ss);
                }
            }

            if (cand.sparseDocument != null && cand.sparseDocument != canonical
                    && com.shravan.astra.service.retrieval.GraphEvidenceMerger.sameLogicalEntity(canonical, cand.sparseDocument)) {
                com.shravan.astra.service.retrieval.GraphEvidenceMerger.mergeEvidence(metadata, cand.sparseDocument.getMetadata());
            }
            Set<String> routes = new LinkedHashSet<>();
            Object existingRoutes = metadata.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
            if (existingRoutes instanceof Collection<?> coll) {
                for (Object r : coll) {
                    if (r != null) routes.add(r.toString());
                }
            } else if (existingRoutes instanceof String s && !s.isBlank()) {
                routes.add(s);
            }
            if (cand.denseRank > 0) {
                routes.add(RetrievalConstants.ROUTE_VECTOR);
            }
            if (cand.sparseRank > 0) {
                routes.add(RetrievalConstants.ROUTE_SPARSE);
            }
            metadata.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);

            Document doc = canonical.mutate()
                    .metadata(metadata)
                    .score(cand.score)
                    .build();
            result.add(doc);
        }

        log.debug("RRF fused {} dense and {} sparse candidates into {} results (limit: {})",
                denseDocs != null ? denseDocs.size() : 0,
                sparseDocs != null ? sparseDocs.size() : 0,
                result.size(), limit);

        return result;
    }

    private static String resolveProvenance(boolean hasDense, boolean hasSparse, boolean hasGraph) {
        if (hasDense && hasSparse && hasGraph) {
            return RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH;
        }
        if (hasDense && hasSparse) {
            return RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE;
        }
        if (hasDense && hasGraph) {
            return RetrievalConstants.PROVENANCE_DENSE_AND_GRAPH;
        }
        if (hasSparse && hasGraph) {
            return RetrievalConstants.PROVENANCE_SPARSE_AND_GRAPH;
        }
        if (hasDense) {
            return RetrievalConstants.PROVENANCE_DENSE_ONLY;
        }
        if (hasSparse) {
            return RetrievalConstants.PROVENANCE_SPARSE_ONLY;
        }
        return RetrievalConstants.PROVENANCE_GRAPH_ONLY;
    }

    private static Set<String> collectExistingRoutes(Object existingRoutes) {
        Set<String> routes = new LinkedHashSet<>();
        if (existingRoutes instanceof Collection<?> coll) {
            for (Object r : coll) {
                if (r != null) routes.add(r.toString());
            }
        } else if (existingRoutes instanceof String s && !s.isBlank()) {
            routes.add(s);
        }
        return routes;
    }

    private Double extractCandidateGraphScore(Document doc) {
        if (doc == null) return null;
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Object gs = meta.get(RetrievalConstants.METADATA_GRAPH_SCORE);
            if (gs instanceof Number num) return num.doubleValue();
            Object gs2 = meta.get("graph_score");
            if (gs2 instanceof Number num) return num.doubleValue();
        }
        if (doc.getScore() != null) return doc.getScore();
        if (meta != null) {
            Object s = meta.get("score");
            if (s instanceof Number num) return num.doubleValue();
        }
        return null;
    }

    private Double extractCandidateDenseScore(Document doc) {
        if (doc == null) return null;
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Object ds = meta.get(RetrievalConstants.METADATA_DENSE_SCORE);
            if (ds instanceof Number num) return num.doubleValue();
        }
        if (doc.getScore() != null) return doc.getScore();
        if (meta != null) {
            Object s = meta.get("score");
            if (s instanceof Number num) return num.doubleValue();
        }
        return null;
    }

    private Double extractCandidateSparseScore(Document doc) {
        if (doc == null) return null;
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Object ss = meta.get("sparse_score");
            if (ss instanceof Number num) return num.doubleValue();
        }
        if (doc.getScore() != null) return doc.getScore();
        if (meta != null) {
            Object s = meta.get("score");
            if (s instanceof Number num) return num.doubleValue();
        }
        return null;
    }

    /**
     * Extracts a stable document key for fusion grouping.
     * Uses explicit document ID if present, falls back to chunkId or content-based key.
     */
    private static FusionCandidate findCandidate(Map<String, FusionCandidate> candidates, String key, Document doc) {
        String candidateKey = key;
        int suffix = 0;
        while (candidates.containsKey(candidateKey)) {
            FusionCandidate existing = candidates.get(candidateKey);
            boolean compatible = java.util.stream.Stream.of(existing.denseDocument, existing.sparseDocument, existing.graphDocument)
                    .filter(Objects::nonNull)
                    .allMatch(member -> com.shravan.astra.service.retrieval.GraphEvidenceMerger.sameLogicalEntity(member, doc));
            if (compatible) return existing;
            candidateKey = key + "|" + (++suffix);
        }
        FusionCandidate created = new FusionCandidate(candidateKey);
        candidates.put(candidateKey, created);
        return created;
    }

    private static Document mergeAliasEvidence(Document first, Document second) {
        Map<String, Object> meta = new LinkedHashMap<>(first.getMetadata());
        com.shravan.astra.service.retrieval.GraphEvidenceMerger.mergeEvidence(meta, second.getMetadata());
        for (String field : List.of("repositoryId", "generationId", "chunkId", "filePath", "startLine",
                "endLine", "type", "identityKey", "signature", "className", "elementName", "fragmentIndex")) {
            if (Objects.toString(meta.get(field), "").isBlank() && second.getMetadata().containsKey(field)) {
                meta.put(field, second.getMetadata().get(field));
            }
        }
        return first.mutate().metadata(meta).build();
    }

    private String getDocumentKey(Document doc) {
        if (doc.getId() != null && !doc.getId().isBlank()) {
            return com.shravan.astra.service.retrieval.GraphEvidenceMerger.fusionIdentity(doc);
        }
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            Object chunkId = meta.get("chunkId");
            if (chunkId != null && !String.valueOf(chunkId).isBlank()) {
                return String.valueOf(chunkId).trim();
            }
            String repoId = String.valueOf(meta.getOrDefault("repositoryId", "default"));
            String filePath = String.valueOf(meta.getOrDefault("filePath", ""));
            String startLine = String.valueOf(meta.getOrDefault("startLine", "0"));
            String endLine = String.valueOf(meta.getOrDefault("endLine", "0"));
            String type = String.valueOf(meta.getOrDefault("type", ""));
            return String.format("%s:%s:%s:%s:%s", repoId, filePath, startLine, endLine, type);
        }
        return String.valueOf(doc.hashCode());
    }

    private static boolean isGraphOnlyCandidate(FusionCandidate cand) {
        return cand.denseRank == 0 && cand.sparseRank == 0 && cand.graphRank > 0;
    }

    /**
     * Protects the leading result and consensus hits. Returns -1 when no single-branch tail remains.
     */
    private static int findLowestEvictableIndex(List<FusionCandidate> selected) {
        int victim = -1;
        for (int i = 1; i < selected.size(); i++) {
            FusionCandidate candidate = selected.get(i);
            if ((candidate.denseRank > 0) == (candidate.sparseRank > 0)) {
                continue;
            }
            if (victim < 0 || isWorseForEviction(candidate, selected.get(victim))) {
                victim = i;
            }
        }
        return victim;
    }

    private static boolean isWorseForEviction(FusionCandidate candidate, FusionCandidate currentWorst) {
        int cmp = Double.compare(candidate.score, currentWorst.score);
        if (cmp != 0) {
            return cmp < 0;
        }
        return candidate.id.compareTo(currentWorst.id) > 0;
    }

    /**
     * Internal tracking holder for rank fusion candidate scoring.
     */
    private static class FusionCandidate {
        final String id;
        double score = 0.0;
        double textScore = 0.0;
        Document denseDocument = null;
        Document sparseDocument = null;
        Document graphDocument = null;
        int denseRank = 0;
        int sparseRank = 0;
        int graphRank = 0;

        FusionCandidate(String id) {
            this.id = id;
        }
    }
}
