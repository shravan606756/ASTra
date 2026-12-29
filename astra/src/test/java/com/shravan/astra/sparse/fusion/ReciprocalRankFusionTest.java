package com.shravan.astra.sparse.fusion;

import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.service.evaluation.ablation.AblationArm;
import com.shravan.astra.service.evaluation.ablation.AblationRunOptions;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReciprocalRankFusionTest {

    @Test
    @DisplayName("One-based ranks compute scores according to reciprocal formula")
    void testOneBasedRanksAndScoringFormula() {
        RetrievalConfig config = new RetrievalConfig();
        config.setRrfK(60);
        config.setDefaultDenseWeight(1.0);
        config.setDefaultSparseWeight(1.0);

        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        Document doc1 = new Document("d1", "content 1", Map.of("type", "CLASS"));
        Document doc2 = new Document("d2", "content 2", Map.of("type", "METHOD"));

        List<Document> fused = rrf.fuse(List.of(doc1, doc2), Collections.emptyList(), 1.0, 1.0, 10);

        assertEquals(2, fused.size());
        assertEquals("d1", fused.get(0).getId());
        assertEquals("d2", fused.get(1).getId());

        // 1-based rank: rank 1 => 1.0 / (60 + 1) = 1 / 61
        // rank 2 => 1.0 / (60 + 2) = 1 / 62
        double expectedScore1 = 1.0 / 61.0;
        double expectedScore2 = 1.0 / 62.0;

        assertEquals(expectedScore1, (Double) fused.get(0).getMetadata().get("rrf_score"), 1e-6);
        assertEquals(expectedScore2, (Double) fused.get(1).getMetadata().get("rrf_score"), 1e-6);
    }

    @Test
    @DisplayName("Configured k parameter changes score computation appropriately")
    void testConfiguredK() {
        RetrievalConfig config = new RetrievalConfig();
        config.setRrfK(10);
        config.setDefaultDenseWeight(1.0);
        config.setDefaultSparseWeight(1.0);

        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        Document doc = new Document("d1", "content", Map.of());
        List<Document> fused = rrf.fuse(List.of(doc), Collections.emptyList(), 10);

        // With k=10 and defaultDenseWeight=1.0, rank 1 score = 1.0 / (10 + 1) = 1/11
        double expected = 1.0 / 11.0;
        assertEquals(expected, (Double) fused.get(0).getMetadata().get("rrf_score"), 1e-6);
    }

    @Test
    @DisplayName("Per-intent weights correctly scale dense and sparse components")
    void testPerIntentWeights() {
        RetrievalConfig config = new RetrievalConfig();
        config.setRrfK(60);
        config.setDenseWeight(QueryIntent.SEARCH, 0.3);
        config.setSparseWeight(QueryIntent.SEARCH, 0.7);

        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        // Document in dense only (rank 1)
        Document denseOnly = new Document("dense-only", "dense", Map.of());
        // Document in sparse only (rank 1)
        Document sparseOnly = new Document("sparse-only", "sparse", Map.of());

        List<Document> fused = rrf.fuse(List.of(denseOnly), List.of(sparseOnly), QueryIntent.SEARCH, 10);

        assertEquals(2, fused.size());
        // sparse weight 0.7 / 61 > dense weight 0.3 / 61 -> sparse-only should be first!
        assertEquals("sparse-only", fused.get(0).getId());
        assertEquals("dense-only", fused.get(1).getId());

        double expectedSparseScore = 0.7 / 61.0;
        double expectedDenseScore = 0.3 / 61.0;

        assertEquals(expectedSparseScore, (Double) fused.get(0).getMetadata().get("rrf_score"), 1e-6);
        assertEquals(expectedDenseScore, (Double) fused.get(1).getMetadata().get("rrf_score"), 1e-6);
    }

    @Test
    @DisplayName("Canonical dense document data is preserved when document appears in both lists")
    void testCanonicalDenseDataPreserved() {
        RetrievalConfig config = new RetrievalConfig();
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        Map<String, Object> denseMeta = new HashMap<>();
        denseMeta.put("origin", "dense-engine");
        denseMeta.put("className", "UserService");
        Document denseDoc = new Document("doc-1", "Canonical dense content", denseMeta);

        Map<String, Object> sparseMeta = new HashMap<>();
        sparseMeta.put("origin", "sparse-engine");
        sparseMeta.put("className", "SparseUserService");
        Document sparseDoc = new Document("doc-1", "Sparse text content", sparseMeta);

        List<Document> fused = rrf.fuse(List.of(denseDoc), List.of(sparseDoc), 10);

        assertEquals(1, fused.size());
        Document resultDoc = fused.get(0);
        assertEquals("doc-1", resultDoc.getId());
        assertEquals("Canonical dense content", resultDoc.getText(),
                "Dense content must be preserved as canonical");
        assertEquals("dense-engine", resultDoc.getMetadata().get("origin"),
                "Dense metadata must be preserved as canonical");
        assertEquals("UserService", resultDoc.getMetadata().get("className"));

        assertNotNull(resultDoc.getMetadata().get("rrf_score"));
        assertEquals(1, resultDoc.getMetadata().get("dense_rank"));
        assertEquals(1, resultDoc.getMetadata().get("sparse_rank"));
    }

    @Test
    @DisplayName("Deterministic tie-breaking sorts identical scores by ID ascending")
    void testDeterministicTieBreaking() {
        RetrievalConfig config = new RetrievalConfig();
        config.setRrfK(60);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        // doc-B and doc-A both appear only in dense list at rank 1, but we pass them as separate identical-scoring items
        // or dense has doc-B at rank 1, sparse has doc-A at rank 1 (equal weights 0.5)
        Document docB = new Document("doc-B", "content B", Map.of());
        Document docA = new Document("doc-A", "content A", Map.of());

        // Dense has docB at rank 1 (score = 0.5 / 61)
        // Sparse has docA at rank 1 (score = 0.5 / 61)
        List<Document> fused = rrf.fuse(List.of(docB), List.of(docA), 0.5, 0.5, 10);

        assertEquals(2, fused.size());
        assertEquals((Double) fused.get(0).getMetadata().get("rrf_score"),
                (Double) fused.get(1).getMetadata().get("rrf_score"), 1e-9, "Scores must be identical");

        // doc-A should come before doc-B alphabetically
        assertEquals("doc-A", fused.get(0).getId(), "Tie must break by ID ascending");
        assertEquals("doc-B", fused.get(1).getId());
    }

    @Test
    @DisplayName("Raw Top-K limits truncate result list to specified limit")
    void testRawTopKLimits() {
        RetrievalConfig config = new RetrievalConfig();
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        List<Document> denseDocs = List.of(
                new Document("d1", "c1", Map.of()),
                new Document("d2", "c2", Map.of()),
                new Document("d3", "c3", Map.of()),
                new Document("d4", "c4", Map.of()),
                new Document("d5", "c5", Map.of())
        );

        List<Document> fused = rrf.fuse(denseDocs, Collections.emptyList(), 2);
        assertEquals(2, fused.size());
        assertEquals("d1", fused.get(0).getId());
        assertEquals("d2", fused.get(1).getId());
    }

    @Test
    @DisplayName("Equal-weight list-depth condition guarantees intersection documents outrank single-list documents")
    void testEqualWeightListDepthCondition() {
        // Mathematical theorem: With equal weights w and k = 60:
        // Any document present in both lists at rank r <= 61 outscores ANY single-list document at rank 1!
        RetrievalConfig config = new RetrievalConfig();
        config.setRrfK(60);
        config.setDefaultDenseWeight(1.0);
        config.setDefaultSparseWeight(1.0);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        // Doc Both is at rank 60 in dense and rank 60 in sparse
        // Score = 1.0 / (60 + 60) + 1.0 / (60 + 60) = 2.0 / 120 = 1 / 60 ≈ 0.016666...
        // Doc Single-Top is at rank 1 in dense only
        // Score = 1.0 / (60 + 1) = 1 / 61 ≈ 0.016393...

        List<Document> denseList = new java.util.ArrayList<>();
        for (int i = 1; i < 60; i++) {
            denseList.add(new Document("other-dense-" + i, "c", Map.of()));
        }
        Document docBoth = new Document("doc-both", "in both lists", Map.of());
        denseList.add(docBoth); // rank 60 in dense

        List<Document> sparseList = new java.util.ArrayList<>();
        for (int i = 1; i < 60; i++) {
            sparseList.add(new Document("other-sparse-" + i, "c", Map.of()));
        }
        sparseList.add(docBoth); // rank 60 in sparse

        Document singleTop = denseList.get(0); // rank 1 in dense only

        List<Document> fused = rrf.fuse(denseList, sparseList, 1.0, 1.0, 150);

        double bothScore = (Double) fused.stream()
                .filter(d -> d.getId().equals("doc-both")).findFirst().get().getMetadata().get("rrf_score");
        double singleTopScore = (Double) fused.stream()
                .filter(d -> d.getId().equals(singleTop.getId())).findFirst().get().getMetadata().get("rrf_score");

        assertTrue(bothScore > singleTopScore,
                String.format("Intersection document at (60, 60) [score=%.6f] must strictly beat exclusive top-1 document [score=%.6f]",
                        bothScore, singleTopScore));
    }

    @Test
    @DisplayName("Empty candidate lists produce empty result")
    void testEmptyLists() {
        RetrievalConfig config = new RetrievalConfig();
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        List<Document> fused1 = rrf.fuse(null, null, 10);
        assertTrue(fused1.isEmpty());

        List<Document> fused2 = rrf.fuse(Collections.emptyList(), Collections.emptyList(), 10);
        assertTrue(fused2.isEmpty());
    }

    @Test
    @DisplayName("Route provenance union and score preservation across dense and sparse candidates")
    void testRouteProvenanceAndScorePreservation() {
        RetrievalConfig config = new RetrievalConfig();
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        Map<String, Object> denseMeta = new HashMap<>();
        denseMeta.put("className", "UserService");
        denseMeta.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.92);
        Document denseDoc = new Document("doc-1", "content", denseMeta).mutate().score(0.92).build();

        Map<String, Object> sparseMeta = new HashMap<>();
        sparseMeta.put("className", "UserService");
        sparseMeta.put("sparse_score", 5.25);
        Document sparseDoc = new Document("doc-1", "content", sparseMeta).mutate().score(5.25).build();

        List<Document> fused = rrf.fuse(List.of(denseDoc), List.of(sparseDoc), 10);

        assertEquals(1, fused.size());
        Document resultDoc = fused.get(0);

        // Check scores
        assertNotNull(resultDoc.getScore(), "Document score should be set to fused RRF score");
        assertEquals((Double) resultDoc.getMetadata().get("rrf_score"), resultDoc.getScore(), 1e-9);
        assertEquals(0.92, (Double) resultDoc.getMetadata().get(RetrievalConstants.METADATA_DENSE_SCORE), 1e-6);
        assertEquals(5.25, (Double) resultDoc.getMetadata().get("sparse_score"), 1e-6);

        // Check route provenance
        @SuppressWarnings("unchecked")
        java.util.Set<String> routes = (java.util.Set<String>) resultDoc.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        assertNotNull(routes, "retrievalRoutes must be present in fused document");
        assertTrue(routes.contains(RetrievalConstants.ROUTE_VECTOR), "Routes must contain 'vector'");
        assertTrue(routes.contains("sparse"), "Routes must contain 'sparse'");
        assertEquals(RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                resultDoc.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
        assertEquals(1, resultDoc.getMetadata().get(RetrievalConstants.METADATA_RRF_RANK));
    }

    @Test
    @DisplayName("Provenance and rank preservation across dense-only, sparse-only, and intersection candidates")
    void testProvenanceAndRankPreservationAcrossAllCandidateTypes() {
        RetrievalConfig config = new RetrievalConfig();
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        Document bothDense = new Document("both", "both content", Map.of("denseScore", 0.85));
        Document bothSparse = new Document("both", "both content", Map.of("sparse_score", 4.5));

        Document denseOnly = new Document("dense-only", "dense only content", Map.of("denseScore", 0.75));
        Document sparseOnly = new Document("sparse-only", "sparse only content", Map.of("sparse_score", 3.0));

        List<Document> denseList = List.of(bothDense, denseOnly);
        List<Document> sparseList = List.of(bothSparse, sparseOnly);

        List<Document> fused = rrf.fuse(denseList, sparseList, 10);
        assertEquals(3, fused.size());

        Document first = fused.get(0);
        assertEquals("both", first.getId());
        assertEquals(RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                first.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
        assertEquals(1, first.getMetadata().get(RetrievalConstants.METADATA_DENSE_RANK));
        assertEquals(1, first.getMetadata().get(RetrievalConstants.METADATA_SPARSE_RANK));
        assertEquals(1, first.getMetadata().get(RetrievalConstants.METADATA_RRF_RANK));

        // Find dense-only and sparse-only candidates
        Document dOnly = fused.stream().filter(d -> d.getId().equals("dense-only")).findFirst().orElseThrow();
        assertEquals(RetrievalConstants.PROVENANCE_DENSE_ONLY,
                dOnly.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
        assertEquals(2, dOnly.getMetadata().get(RetrievalConstants.METADATA_DENSE_RANK));
        assertNull(dOnly.getMetadata().get(RetrievalConstants.METADATA_SPARSE_RANK));
        assertTrue((int) dOnly.getMetadata().get(RetrievalConstants.METADATA_RRF_RANK) >= 2);

        Document sOnly = fused.stream().filter(d -> d.getId().equals("sparse-only")).findFirst().orElseThrow();
        assertEquals(RetrievalConstants.PROVENANCE_SPARSE_ONLY,
                sOnly.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
        assertNull(sOnly.getMetadata().get(RetrievalConstants.METADATA_DENSE_RANK));
        assertEquals(2, sOnly.getMetadata().get(RetrievalConstants.METADATA_SPARSE_RANK));
        assertTrue((int) sOnly.getMetadata().get(RetrievalConstants.METADATA_RRF_RANK) >= 2);
    }

    @Test
    @DisplayName("Safe bounded candidate searches enforce maxCandidateDepth ceiling")
    void testBoundedCandidateSearchesHonorMaxCandidateDepth() {
        RetrievalConfig config = new RetrievalConfig();
        config.setMaxCandidateDepth(5); // Bound strictly to 5 candidates
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        List<Document> denseDocs = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            denseDocs.add(new Document("doc-" + i, "content " + i, Map.of()));
        }

        // Even if caller requests limit=15 or limit=0 (unbounded), maxCandidateDepth=5 enforces safety
        List<Document> fused1 = rrf.fuse(denseDocs, Collections.emptyList(), 15);
        assertEquals(5, fused1.size(), "Should be capped by maxCandidateDepth=5");

        List<Document> fused2 = rrf.fuse(denseDocs, Collections.emptyList(), 0);
        assertEquals(5, fused2.size(), "Unbounded request should be capped by maxCandidateDepth=5");
    }

    @Test
    @DisplayName("Baseline configuration values retained for comparison")
    void testBaselineConfigurationRetention() {
        assertEquals(60, RetrievalConfig.BASELINE_RRF_K);
        assertEquals(0.5, RetrievalConfig.BASELINE_DENSE_WEIGHT, 0.001);
        assertEquals(0.5, RetrievalConfig.BASELINE_SPARSE_WEIGHT, 0.001);
        assertEquals(100, RetrievalConfig.BASELINE_MAX_CANDIDATE_DEPTH);
        assertEquals(1.0f, RetrievalConfig.BASELINE_PACKAGE_NAME_BOOST, 0.001f);
    }

    @Test
    @DisplayName("Production-mode three-list fusion reserves bounded pool slots for graph-only discoveries")
    void testThreeListFusionReservesGraphOnlySlotsWithoutExceedingCap() {
        RetrievalConfig config = new RetrievalConfig();
        config.setRrfK(60);
        config.setStructuredReservedGraphShare(0.25);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        List<Document> dense = new java.util.ArrayList<>();
        List<Document> sparse = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            dense.add(new Document("d-" + i, "dense " + i, Map.of("type", "METHOD")));
            sparse.add(new Document("s-" + i, "sparse " + i, Map.of("type", "METHOD")));
        }
        List<Document> graph = List.of(
                new Document("g-1", "graph 1", Map.of("type", "METHOD")),
                new Document("g-2", "graph 2", Map.of("type", "METHOD")),
                new Document("g-3", "graph 3", Map.of("type", "METHOD")));

        // limit=8, reservedShare=0.25 -> 2 graph-only slots reserved within cap 8.
        List<Document> fused = rrf.fuse(dense, sparse, graph, 0.4, 0.4, 0.2, 8);
        assertEquals(8, fused.size(), "Reservation must never expand total pool cap");
        List<String> ids = fused.stream().map(Document::getId).toList();
        assertTrue(ids.contains("g-1"), "Top graph-only discovery must survive fusion: " + ids);
        assertTrue(ids.contains("g-2"), "Second graph-only discovery must survive fusion: " + ids);
        assertFalse(ids.contains("g-3"), "Reservation must stay bounded to 2 slots: " + ids);

        // When legacyRankOnly is active, fusion stays strictly rank-only and evicts low-weight graph-only docs.
        var rankOnlyOptions = new AblationRunOptions(
                1, 1, 0, false, true, RetrievalConfig.HeuristicRankingMode.LEGACY, true);
        try (var scope = new EvaluationScope(rankOnlyOptions, 8, 10000, 0)) {
            scope.select(AblationArm.A9, 0.25);
            List<Document> rankOnlyFused = rrf.fuse(dense, sparse, graph, 0.4, 0.4, 0.2, 8);
            assertEquals(8, rankOnlyFused.size());
            List<String> rankOnlyIds = rankOnlyFused.stream().map(Document::getId).toList();
            assertFalse(rankOnlyIds.contains("g-1"), "legacyRankOnly must not reserve graph-only slots: " + rankOnlyIds);
            assertFalse(rankOnlyIds.contains("g-2"), "legacyRankOnly must not reserve graph-only slots: " + rankOnlyIds);
        }

        // Setting structuredReservedGraphShare=0.0 disables reservation even outside rank-only mode.
        config.setStructuredReservedGraphShare(0.0);
        List<Document> disabledFused = rrf.fuse(dense, sparse, graph, 0.4, 0.4, 0.2, 8);
        assertEquals(8, disabledFused.size());
        assertFalse(disabledFused.stream().anyMatch(d -> d.getId().startsWith("g-")));
    }

    @Test
    @DisplayName("Graph-only reservation prefers evicting single-branch tail hits over consensus hits")
    void testThreeListFusionPrefersEvictingSingleBranchOverConsensus() {
        RetrievalConfig config = new RetrievalConfig();
        config.setRrfK(60);
        config.setStructuredReservedGraphShare(0.25);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(config);

        Document consensusLow = new Document("c-low", "consensus", Map.of("type", "METHOD"));
        Document denseOnly = new Document("d-only", "dense", Map.of("type", "METHOD"));
        Document sparseOnly = new Document("s-only", "sparse", Map.of("type", "METHOD"));
        // Place consensusLow at dense rank 10 + sparse rank 10; place d-only / s-only at rank 1..2.
        List<Document> dense = List.of(
                new Document("d-1", "d1", Map.of()),
                new Document("d-2", "d2", Map.of()),
                denseOnly,
                consensusLow);
        List<Document> sparse = List.of(
                new Document("s-1", "s1", Map.of()),
                new Document("s-2", "s2", Map.of()),
                sparseOnly,
                consensusLow);
        List<Document> graph = List.of(new Document("g-1", "g1", Map.of()));

        // limit=4 -> targetGraphOnly=1. Lowest single-branch must be evicted before c-low.
        List<Document> fused = rrf.fuse(dense, sparse, graph, 0.4, 0.4, 0.1, 4);
        assertEquals(4, fused.size());
        List<String> ids = fused.stream().map(Document::getId).toList();
        assertTrue(ids.contains("g-1"), "Graph-only doc should be reserved: " + ids);
        assertTrue(ids.contains("c-low"), "Consensus hit must not be evicted before single-branch hits: " + ids);
    }

    @Test
    void reservationProtectsConsensusAndLeadingSingleBranch() {
        var fusion = new ReciprocalRankFusion(new RetrievalConfig());
        var a = new Document("a", "first", Map.of());
        var b = new Document("b", "second", Map.of());
        var graph = List.of(new Document("g", "discovery", Map.of()));
        var both = List.of(a, b);
        assertEquals(List.of("a", "b"), fusion.fuse(both, both, graph, 0.4, 0.4, 0.1, 2)
                .stream().map(Document::getId).toList());
        assertEquals(List.of("a", "g"), fusion.fuse(both, List.of(), graph, 0.8, 0.1, 0.01, 2)
                .stream().map(Document::getId).toList());
    }
}
