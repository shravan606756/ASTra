package com.shravan.jcode_intelligence.service;

/**
 * Constants for retrieval metadata keys, candidate routes, and scoring attributes.
 */
public final class RetrievalConstants {

    private RetrievalConstants() {}

    /**
     * Metadata key for dense vector similarity scores.
     */
    public static final String METADATA_DENSE_SCORE = "denseScore";

    /**
     * Metadata key for Reciprocal Rank Fusion (RRF) fused scores.
     */
    public static final String METADATA_RRF_SCORE = "rrfScore";

    /**
     * Metadata key for the text-branch (dense + sparse) contribution within an RRF fused score.
     */
    public static final String METADATA_TEXT_RRF_SCORE = "textRrfScore";

    /**
     * Metadata key for the collection or set of retrieval routes that produced a candidate.
     */
    public static final String METADATA_RETRIEVAL_ROUTES = "retrievalRoutes";

    /**
     * Route identifier for vector similarity search candidates.
     */
    public static final String ROUTE_VECTOR = "vector";

    /**
     * Route identifier for exact SQL metadata lookup candidates.
     */
    public static final String ROUTE_SQL_METADATA = "metadata";
    public static final String ROUTE_METADATA = "metadata";

    /**
     * Route identifier for parent class summary context enrichment candidates.
     */
    public static final String ROUTE_PARENT = "parent";

    /**
     * Route identifier for sparse BM25 candidate search.
     */
    public static final String ROUTE_SPARSE = "sparse";

    /**
     * Route identifier for indexed call-site caller lookup candidates.
     */
    public static final String ROUTE_CALL_SITE = "call_site";

    /**
     * Route identifier for PostgreSQL code-graph traversal candidates.
     */
    public static final String ROUTE_GRAPH = "graph";

    /**
     * Metadata key recording code-graph coherence status.
     */
    public static final String METADATA_GRAPH_STATUS = "graphStatus";

    /**
     * Metadata key recording why a generation could not supply a coherent code graph.
     */
    public static final String METADATA_GRAPH_FALLBACK_REASON = "graphFallbackReason";

    /**
     * Metadata key for dense rank (1-based) prior to fusion.
     */
    public static final String METADATA_DENSE_RANK = "dense_rank";

    /**
     * Metadata key for sparse rank (1-based) prior to fusion.
     */
    public static final String METADATA_SPARSE_RANK = "sparse_rank";

    /**
     * Metadata key for fused RRF rank (1-based).
     */
    public static final String METADATA_RRF_RANK = "rrf_rank";

    /**
     * Metadata key for sparse BM25 score.
     */
    public static final String METADATA_SPARSE_SCORE = "sparse_score";

    /**
     * Metadata key for fusion candidate provenance ("DENSE_AND_SPARSE", "DENSE_ONLY", "SPARSE_ONLY").
     */
    public static final String METADATA_FUSION_PROVENANCE = "fusion_provenance";

    public static final String PROVENANCE_DENSE_AND_SPARSE = "DENSE_AND_SPARSE";
    public static final String PROVENANCE_DENSE_ONLY = "DENSE_ONLY";
    public static final String PROVENANCE_SPARSE_ONLY = "SPARSE_ONLY";
    public static final String PROVENANCE_DENSE_SPARSE_AND_GRAPH = "DENSE_SPARSE_AND_GRAPH";
    public static final String PROVENANCE_DENSE_AND_GRAPH = "DENSE_AND_GRAPH";
    public static final String PROVENANCE_SPARSE_AND_GRAPH = "SPARSE_AND_GRAPH";
    public static final String PROVENANCE_GRAPH_ONLY = "GRAPH_ONLY";

    /**
     * Metadata key for graph branch rank (1-based) prior to fusion.
     */
    public static final String METADATA_GRAPH_RANK = "graph_rank";

    /**
     * Metadata key for graph traversal path score.
     */
    public static final String METADATA_GRAPH_SCORE = "graph_score";

    /**
     * Metadata key for hop distance from the nearest retrieval seed in the code graph.
     */
    public static final String METADATA_GRAPH_HOP = "graphHop";

    /**
     * Metadata key carrying human-readable complete graph triplet lines for prompt context.
     */
    public static final String METADATA_GRAPH_TRIPLETS = "graphTriplets";

    /**
     * Metadata key for retrieval snapshot coherence and degradation status.
     */
    public static final String METADATA_RETRIEVAL_STATUS = "retrievalStatus";

    /**
     * Metadata key for degraded retrieval explanation.
     */
    public static final String METADATA_DEGRADED_REASON = "degradedReason";

    /**
     * Metadata key for generation identity.
     */
    public static final String METADATA_GENERATION_ID = "generationId";

    /**
     * Metadata key for repository revision or commit hash.
     */
    public static final String METADATA_REVISION = "revision";

    /**
     * Retrieval status indicating both dense and sparse branches completed coherently.
     */
    public static final String STATUS_COHERENT = "coherent";

    /**
     * Retrieval status indicating sparse index is unready, disabled, or unavailable.
     */
    public static final String STATUS_DEGRADED_SPARSE_UNAVAILABLE = "degraded:sparse_unavailable";

    /**
     * Retrieval status indicating dense vector branch failed or timed out.
     */
    public static final String STATUS_DEGRADED_DENSE_FAILED = "degraded:dense_failed";

    /**
     * Retrieval status indicating branch or revision mismatch between stores.
     */
    public static final String STATUS_DEGRADED_BRANCH_MISMATCH = "degraded:branch_mismatch";
}
