package com.shravan.astra.service.retrieval;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.graph.CodeGraphService;
import com.shravan.astra.model.calls.CallSiteEvidence;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphCoherenceResult;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphPathStep;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.service.evaluation.ablation.AblationArm;
import com.shravan.astra.service.evaluation.ablation.AblationRunOptions;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.impl.RetrievalServiceImpl;
import com.shravan.astra.dto.request.ChatMode;
import org.springframework.ai.document.Document;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for plan-driven structural policy routing, multi-clause budget reallocation,
 * deterministic round-robin merging, and {@link EvaluationScope} arm override precedence.
 */
class StructuralPolicyRoutingTest {

    private static RetrievalStrategySelector selector(RetrievalConfig rc, CodeGraphService graphService) {
        return new RetrievalStrategySelector(
                null, null, new SymbolExtractor(), new IntentRetrievalConfig(), null,
                null, null, null, null, rc, null, null, null, graphService, null);
    }

    @Test
    void classAndMethodStructuralQueriesPromoteToFullRelationshipPolicy() {
        RetrievalConfig rc = new RetrievalConfig();
        RetrievalStrategySelector sel = selector(rc, mock(CodeGraphService.class));
        String query = "Which components invoke PaymentProcessor.authorize and AccountingService.record?";

        for (QueryIntent broadIntent : List.of(QueryIntent.CLASS, QueryIntent.METHOD)) {
            StructuralQueryPlan plan = StructuralQueryPlanner.plan(query, broadIntent);
            assertTrue(plan.hasConfidentBoundStructuralClause());

            var decision = rc.resolveGraphActivation(plan, RetrievalStrategy.HYBRID);
            assertEquals(RetrievalConfig.GraphActivation.ON, decision.activation());
            assertEquals(RetrievalConfig.BASELINE_GRAPH_WEIGHT_RELATIONSHIP, decision.weight(), 1e-9);

            GraphTraversalOptions options = sel.buildGraphTraversalOptions(
                    plan, broadIntent, 12,
                    EdgeTraversalProfile.CALLERS,
                    EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                    null, false);
            assertEquals(2, options.maxHops());
            assertEquals(2, options.maxTier());
            assertEquals(12, options.maxCandidates());
        }
    }

    @Test
    void ambiguousAndUnboundStructuralWordingRemainsSelective() {
        RetrievalConfig rc = new RetrievalConfig();
        RetrievalStrategySelector sel = selector(rc, mock(CodeGraphService.class));
        StructuralQueryPlan unbound = StructuralQueryPlanner.plan("Which classes call something?", QueryIntent.CLASS);

        var decision = rc.resolveGraphActivation(unbound, RetrievalStrategy.HYBRID);
        assertEquals(RetrievalConfig.GraphActivation.SELECTIVE, decision.activation());
        assertEquals(RetrievalConfig.SELECTIVE_CLASS_METHOD_GRAPH_WEIGHT, decision.weight(), 1e-9);

        GraphTraversalOptions options = sel.buildGraphTraversalOptions(
                unbound, QueryIntent.CLASS, 12,
                EdgeTraversalProfile.CALLERS,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                null, true);
        assertEquals(1, options.maxHops());
        assertEquals(1, options.maxTier());
        assertEquals(6, options.maxCandidates());
    }

    @Test
    void unqualifiedMethodAnchorStaysSelectiveWhileOwnedAnchorPromotesAndLocalizationStaysOff() {
        RetrievalConfig rc = new RetrievalConfig();
        RetrievalStrategySelector sel = selector(rc, mock(CodeGraphService.class));

        // 1. Bare unqualified method anchor ("parse", owner == null) -> SELECTIVE (1 hop, Tier 1, 6 candidates)
        StructuralQueryPlan bareMethod = StructuralQueryPlanner.plan("Who calls parse?", QueryIntent.METHOD);
        assertFalse(bareMethod.hasConfidentBoundStructuralClause(),
                "Unqualified bare-method anchor without owner must not promote to full ON");
        assertTrue(bareMethod.hasAmbiguousOrUnboundStructuralClause());
        var bareDecision = rc.resolveGraphActivation(bareMethod, RetrievalStrategy.HYBRID);
        assertEquals(RetrievalConfig.GraphActivation.SELECTIVE, bareDecision.activation());
        assertEquals(RetrievalConfig.SELECTIVE_CLASS_METHOD_GRAPH_WEIGHT, bareDecision.weight(), 1e-9);
        GraphTraversalOptions bareOptions = sel.buildGraphTraversalOptions(
                bareMethod, QueryIntent.METHOD, 12,
                EdgeTraversalProfile.CALLERS,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                null, true);
        assertEquals(1, bareOptions.maxHops());
        assertEquals(1, bareOptions.maxTier());
        assertEquals(6, bareOptions.maxCandidates());

        // 2. Owned callable anchor ("A.one", owner == "A") -> ON (2 hops, Tier 2, 12 candidates)
        StructuralQueryPlan ownedAnchor = StructuralQueryPlanner.plan("Who calls A.one?", QueryIntent.METHOD);
        assertTrue(ownedAnchor.hasConfidentBoundStructuralClause());
        var ownedDecision = rc.resolveGraphActivation(ownedAnchor, RetrievalStrategy.HYBRID);
        assertEquals(RetrievalConfig.GraphActivation.ON, ownedDecision.activation());
        assertEquals(RetrievalConfig.BASELINE_GRAPH_WEIGHT_RELATIONSHIP, ownedDecision.weight(), 1e-9);
        GraphTraversalOptions ownedOptions = sel.buildGraphTraversalOptions(
                ownedAnchor, QueryIntent.METHOD, 12,
                EdgeTraversalProfile.CALLERS,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                null, false);
        assertEquals(2, ownedOptions.maxHops());
        assertEquals(2, ownedOptions.maxTier());
        assertEquals(12, ownedOptions.maxCandidates());

        // 3. Explicit localization ("Where is parse defined?") -> OFF (PURE_LOCALIZATION)
        StructuralQueryPlan localization = StructuralQueryPlanner.plan("Where is parse defined?", QueryIntent.METHOD);
        assertTrue(localization.isExplicitLocalization());
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                rc.resolveGraphActivation(localization, RetrievalStrategy.HYBRID).activation());
    }

    @Test
    void multiClauseTraversalReallocatesUnusedBudgetAndMergesRoundRobin() {
        RetrievalConfig rc = new RetrievalConfig();
        CodeGraphService graphService = mock(CodeGraphService.class);
        List<GraphTraversalOptions> seenOptions = new ArrayList<>();
        GraphCoherenceResult coherent = GraphCoherenceResult.coherent("g1", "s1");

        when(graphService.expandConnectedNodes(anyString(), anyList(), anyList(), any(GraphTraversalOptions.class)))
                .thenAnswer(inv -> {
                    GraphTraversalOptions opts = inv.getArgument(3);
                    seenOptions.add(opts);
                    if (seenOptions.size() == 1) {
                        // Clause 1 receives initial share of 6, uses only 1 hit.
                        GraphTraversalHit h1 = new GraphTraversalHit("c1-a", 0.9, 1, null, List.of());
                        return new CodeGraphService.GraphRetrievalOutcome(coherent, List.of("c1-a"), List.of(h1));
                    }
                    // Clause 2 receives reallocated budget of 11 within total cap of 12.
                    List<GraphTraversalHit> hits = new ArrayList<>();
                    List<String> ids = new ArrayList<>();
                    for (int i = 0; i < 4; i++) {
                        String id = "c2-" + i;
                        ids.add(id);
                        hits.add(new GraphTraversalHit(id, 0.8 - i * 0.05, 1, null, List.of()));
                    }
                    return new CodeGraphService.GraphRetrievalOutcome(coherent, ids, hits);
                });

        RetrievalStrategySelector sel = selector(rc, graphService);
        StructuralQueryPlan multiClause = StructuralQueryPlanner.plan(
                "Who calls OrderService.submit and which classes implement PaymentGateway?",
                QueryIntent.RELATIONSHIP);
        GraphTraversalOptions baseOpts = new GraphTraversalOptions(
                2, 0.85, 0.25, 2, 10, 60, 12,
                EdgeTraversalProfile.BALANCED,
                EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT,
                List.of(), Set.of());

        var outcome = sel.executeExpandPlanRelations(multiClause, "repo", List.of(), List.of(), baseOpts);
        assertEquals(2, seenOptions.size());
        assertEquals(6, seenOptions.get(0).maxCandidates());
        assertEquals(11, seenOptions.get(1).maxCandidates(), "Unused candidate budget from clause 1 must flow to clause 2");
        assertEquals(5, outcome.hits().size());
        // Round-robin merge: c1-a (clause 1 round 0), c2-0 (clause 2 round 0), then remaining clause 2 hits
        assertEquals(List.of("c1-a", "c2-0", "c2-1", "c2-2", "c2-3"),
                outcome.hits().stream().map(GraphTraversalHit::nodeId).toList());
    }

    @Test
    void evaluationScopeArmOverridesStillTakePrecedenceOverPromotedPlan() {
        RetrievalConfig rc = new RetrievalConfig();
        RetrievalStrategySelector sel = selector(rc, mock(CodeGraphService.class));
        StructuralQueryPlan callersPlan = StructuralQueryPlanner.plan(
                "Who calls PaymentProcessor.authorize?", QueryIntent.CLASS);
        var opts = new AblationRunOptions(1, 1, 50, true, false, RetrievalConfig.HeuristicRankingMode.STRUCTURED);

        try (var scope = new EvaluationScope(opts, 10, 10000, 0)) {
            // A6: graph disabled
            scope.select(AblationArm.A6, 0.25);
            assertFalse(rc.isGraphEnabled());
            assertEquals(RetrievalConfig.GraphActivation.OFF,
                    rc.resolveGraphActivation(callersPlan, RetrievalStrategy.HYBRID).activation());

            // A7: 1-hop limit
            scope.select(AblationArm.A7, 0.25);
            assertEquals(1, sel.buildGraphTraversalOptions(
                    callersPlan, QueryIntent.CLASS, 12,
                    EdgeTraversalProfile.CALLERS,
                    EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                    null, false).maxHops());

            // A8: Tier-1 limit
            scope.select(AblationArm.A8, 0.25);
            assertEquals(1, sel.buildGraphTraversalOptions(
                    callersPlan, QueryIntent.CLASS, 12,
                    EdgeTraversalProfile.CALLERS,
                    EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                    null, false).maxTier());
        }
    }

    @Test
    void promotedMethodDepthReachesDenseSelectionInProductionAndEvaluation() {
        var config = new IntentRetrievalConfig();
        var rc = new RetrievalConfig();
        var vectors = mock(org.springframework.ai.vectorstore.VectorStore.class);
        List<Integer> depths = new ArrayList<>();
        when(vectors.similaritySearch(any(org.springframework.ai.vectorstore.SearchRequest.class))).thenAnswer(inv -> {
            int depth = inv.<org.springframework.ai.vectorstore.SearchRequest>getArgument(0).getTopK();
            depths.add(depth);
            return java.util.stream.IntStream.range(0, depth).mapToObj(i -> new Document("doc" + i,
                    "void submit() {}", java.util.Map.of("chunkId", "doc" + i, "repositoryId", "repo",
                    "type", "METHOD", "className", "OrderService", "elementName", "submit" + i))).toList();
        });
        var symbols = new SymbolExtractor();
        var selector = new RetrievalStrategySelector(vectors, mock(org.springframework.jdbc.core.JdbcTemplate.class),
                symbols, config, null, new com.fasterxml.jackson.databind.ObjectMapper(), null, null, null,
                rc, null, null, null, null);
        var service = new RetrievalServiceImpl(mock(QueryIntentClassifier.class), selector,
                new RetrievalReranker(config, rc), symbols, config, rc);
        String query = "Who calls OrderService.submit?";
        assertEquals(12, service.retrieve(query, 0, "repo", ChatMode.EXPLAIN_METHOD, RetrievalStrategy.DENSE).size());
        assertEquals(5, service.retrieve("Where is parse defined?", 0, "repo",
                ChatMode.EXPLAIN_METHOD, RetrievalStrategy.DENSE).size());
        var options = new AblationRunOptions(1, 1, 0, false, true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        try (var scope = new EvaluationScope(options, 10, 10000, 0)) {
            scope.select(AblationArm.A9, 0.25);
            assertEquals(12, service.retrieve(query, 0, "repo", ChatMode.EXPLAIN_METHOD, RetrievalStrategy.DENSE).size());
        }
        assertEquals(List.of(12, config.getRawTopK(QueryIntent.METHOD), 12), depths);
    }

    @Test
    void structuredAdmissionProtectsDirectCallSitesAlongsideGraphDiscoveriesAndTracksCap() {
        var config = new IntentRetrievalConfig();
        var rc = new RetrievalConfig();
        rc.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        rc.setStructuredProtectedBaselineShare(0.5);
        rc.setStructuredReservedGraphShare(0.5);
        rc.setStructuredMaxGraphOnlySlots(4);
        rc.setCallSitesEnabled(true);

        var selector = new RetrievalStrategySelector(
                mock(org.springframework.ai.vectorstore.VectorStore.class),
                mock(org.springframework.jdbc.core.JdbcTemplate.class),
                new SymbolExtractor(), config, null, new com.fasterxml.jackson.databind.ObjectMapper(),
                null, null, null, rc, null, null, null, null);

        StructuralQueryPlan plan = StructuralQueryPlanner.plan("Who calls OrderService.submit?", QueryIntent.RELATIONSHIP);
        // poolCap = 8, protectedBaseline = 4, discoveryCap = 4 -> 2 call-sites protected + 2 graph discoveries
        RetrievalConfig.EffectiveRetrievalPolicy policy =
                RetrievalConfig.resolveEffectivePolicy(rc, plan, null, 8, 8);

        List<Document> baseline = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            baseline.add(new Document("base-" + i, "void m" + i + "() {}", java.util.Map.of(
                    "chunkId", "base-" + i, "repositoryId", "repo", "generationId", "gen",
                    "type", "METHOD", "className", "Owner" + i, "elementName", "m" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.05 - i * 0.002,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));
        }

        List<Document> graphDocs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String gid = "graph-" + i;
            GraphPath p = new GraphPath("seed", "EXPLICIT", 1.0, "gen",
                    List.of(new GraphPathStep("e-" + i, GraphEdgeKind.CALLS, "INCOMING", "DIRECT", 1, 0.9,
                            gid, "seed", "Caller" + i + ".go", "OrderService.submit",
                            "com.acme.Caller" + i + ".go()", "com.acme.OrderService.submit()")),
                    1, 0.9 - i * 0.05, 0.9 - i * 0.05, 1, "repo");
            graphDocs.add(new Document(gid, "void go() {}", java.util.Map.of(
                    "chunkId", gid, "repositoryId", "repo", "generationId", "gen",
                    "type", "METHOD", "className", "Caller" + i, "elementName", "go",
                    RetrievalConstants.METADATA_GRAPH_STATUS, "coherent",
                    RetrievalConstants.METADATA_GRAPH_GENERATION_ID, "gen",
                    RetrievalConstants.METADATA_GRAPH_PATHS, List.of(p),
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));
        }

        List<Document> callSites = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String cid = "call-" + i;
            java.util.Map<String, Object> cMeta = new java.util.LinkedHashMap<>(java.util.Map.of(
                    "chunkId", cid, "repositoryId", "repo", "generationId", "gen",
                    "type", "METHOD", "className", "CallOwner" + i, "elementName", "invoke",
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_CALL_SITE)));
            GraphEvidenceMerger.applyCallSiteEvidence(cMeta, List.of(new CallSiteEvidence(
                    CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL,
                    CallSiteEvidence.AnswerClassification.DIRECT_ANSWER,
                    "OrderService.submit", "OrderService", "submit", cid,
                    "CallOwner" + i, "invoke", "CallOwner" + i + ".java", 10 + i, true, true, "DIRECT")));
            callSites.add(new Document(cid, "void invoke() {}", cMeta));
        }

        var options = new AblationRunOptions(1, 1, 0, false, true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        try (var scope = new EvaluationScope(options, 8, 10000, 0)) {
            scope.select(AblationArm.A9, 0.25);
            scope.trace = new EvaluationScope.Trace();
            List<Document> admitted = selector.admitStructuredEvidenceOnce(
                    baseline, graphDocs, callSites, List.of(), plan, policy, "repo");
            assertEquals(8, admitted.size(), "Admission must respect unchanged poolCap=8");
            List<String> ids = admitted.stream().map(Document::getId).toList();
            assertTrue(ids.contains("call-0") && ids.contains("call-1"),
                    "Verified direct call-site answers must not be displaced by weaker graph hits: " + ids);
            assertTrue(ids.contains("graph-0") && ids.contains("graph-1"),
                    "Complementary graph discoveries must retain reserved slots: " + ids);
            // 4 graph candidates (2 admitted, 2 dropped) + 3 direct call-sites (2 admitted, 1 dropped) = 3 dropped
            assertEquals(3, scope.trace.graphCounters.snapshotAdmission().rejectedAdmissionCap());

            rc.setStructuredProtectedBaselineShare(1.0);
            var protectedPolicy = RetrievalConfig.resolveEffectivePolicy(rc, plan, null, 8, 8);
            var protectedPool = selector.admitStructuredEvidenceOnce(
                    baseline, graphDocs, callSites, List.of(), plan, protectedPolicy, "repo");
            assertEquals(baseline.stream().map(Document::getId).toList(),
                    protectedPool.stream().map(Document::getId).toList());
        }
    }

    @Test
    void nestedLocalizationQueryStaysOffEvenWithQualifiedOwnerTarget() {
        RetrievalConfig rc = new RetrievalConfig();
        RetrievalStrategySelector sel = selector(rc, mock(CodeGraphService.class));
        StructuralQueryPlan locPlan = StructuralQueryPlanner.plan(
                "Where is Alpha$Builder defined?", QueryIntent.CLASS);
        assertEquals(RetrievalConfig.GraphActivation.OFF,
                rc.resolveGraphActivation(locPlan, RetrievalStrategy.HYBRID).activation());
    }
}
