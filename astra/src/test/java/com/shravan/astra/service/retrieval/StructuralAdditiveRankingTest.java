package com.shravan.astra.service.retrieval;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.model.calls.CallSiteEvidence;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphPathStep;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.*;

import static com.shravan.astra.service.retrieval.RetrievalConstants.*;
import static org.junit.jupiter.api.Assertions.*;

class StructuralAdditiveRankingTest {
    private final IntentRetrievalConfig weights = new IntentRetrievalConfig();

    private RetrievalReranker reranker(boolean graphEnabled, RetrievalConfig.HeuristicRankingMode mode) {
        RetrievalConfig config = new RetrievalConfig();
        config.setGraphEnabled(graphEnabled);
        config.setHeuristicRankingMode(mode);
        config.setDefaultGraphWeight(0.3);
        weights.setDiversityEnabled(false);
        return new RetrievalReranker(weights, config);
    }

    private static Document method(String id, String owner, String member, String signature, Double rrf) {
        Map<String, Object> meta = new LinkedHashMap<>(Map.of(
                "repositoryId", "repo", "generationId", "gen", "type", "METHOD",
                "className", owner, "elementName", member, "identityKey", signature,
                "filePath", "src/main/java/" + owner + ".java", "chunkId", id));
        if (rrf != null) {
            meta.put(METADATA_RRF_SCORE, rrf);
            meta.put(METADATA_RETRIEVAL_ROUTES, Set.of(ROUTE_VECTOR, ROUTE_SPARSE));
        }
        return new Document(id, "void " + member + "() {}", meta);
    }

    private static GraphPath path(String seedId, String target, String docId, String edgeId,
                                  GraphEdgeKind kind, String direction, Integer tier,
                                  String resolution, double confidence, double traversalScore) {
        boolean incoming = "INCOMING".equals(direction);
        GraphPathStep step = new GraphPathStep(edgeId, kind, direction, resolution, tier, 1,
                incoming ? docId : seedId, incoming ? seedId : docId,
                incoming ? "Caller.run" : target, incoming ? target : "Caller.run");
        return new GraphPath(seedId, "EXPLICIT", 1, "gen", List.of(step), 1,
                traversalScore, confidence, tier, "repo");
    }

    private static Document graph(Document doc, GraphPath... paths) {
        Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
        meta.put(METADATA_GRAPH_PATHS, List.of(paths));
        meta.put(METADATA_GRAPH_SCORE, 100.0);
        meta.put(METADATA_CANDIDATE_ORIGIN, ORIGIN_UNIQUE_GRAPH_DISCOVERY);
        meta.put(METADATA_RETRIEVAL_ROUTES, Set.of(ROUTE_GRAPH));
        return doc.mutate().metadata(meta).build();
    }

    private static GraphPath caller(String seed, String binding, String doc, String edge, Integer tier, double confidence) {
        return path(seed, binding, doc, edge, GraphEdgeKind.CALLS, "INCOMING", tier, "DIRECT", confidence, 0.99);
    }

    private static StructuralEvidenceAssessment assess(Document doc, StructuralQueryPlan plan) {
        return StructuralEvidenceAssessment.assess(doc, plan, 2);
    }

    @Test
    void eachConfiguredFeatureAddsItsDocumentedContribution() {
        RetrievalReranker reranker = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        double baseline = 0.37;
        double[][] cases = {
                {0.6, 0, 0, 0, 0, 0.14 * 0.6},
                {0, 0.6, 0, 0, 0, 0.12 * 0.6},
                {0, 0, 0.6, 0, 0, 0.08 * 0.6},
                {0, 0, 0, 0.6, 0, 0.08 * 0.6},
                {0, 0, 0, 0, 0.6, -0.08 * 0.6},
                {0, 0, 0, 0, 0, 0},
                {1, 0.8, 0.5, 0.85, 0.25, 0.14 + 0.12 * 0.8 + 0.08 * 0.5 + 0.08 * 0.85 - 0.08 * 0.25}
        };
        for (double[] c : cases) {
            var evidence = new StructuralEvidenceAssessment(c[0], c[1], c[2], c[3], Set.of(), Set.of());
            assertEquals(baseline + c[5], reranker.structuredScore(baseline, evidence, c[4]), 1e-10);
        }
        for (int i = 0; i <= 4; i++) {
            assertEquals(new double[]{0, 0.5, Math.log(3) / Math.log(4), 1, 1}[i],
                    StructuralEvidenceAssessment.seedSupport(i), 1e-10);
        }
    }

    @Test
    void verifiesBoundDirectionalWitnessesAndPureConfidenceWithoutCountingAliases() {
        StructuralQueryPlan plan = StructuralQueryPlanner.plan(
                "Who calls A.one and B.two and C.three?", QueryIntent.RELATIONSHIP);
        Document candidate = method("caller", "Caller", "run", "run()", null);
        GraphPath first = caller("s1", "A.one", "caller", "e1", 1, 0.64);
        GraphPath sameSeed = caller("s1", "A.one", "caller", "e2", 1, 0.60);
        GraphPath alias = caller("alias-s1", "A.one", "caller", "e3", 1, 0.63);
        GraphPath incompatible = path("s2", "B.two", "caller", "e4", GraphEdgeKind.CALLS,
                "OUTGOING", 1, "DIRECT", 1, 1);
        GraphPath unrelated = caller("s3", "Unrelated.one", "caller", "e5", 1, 1);
        GraphPath missingTier = caller("s4", "C.three", "caller", "e6", null, 1);
        var one = assess(graph(candidate, first, first, sameSeed, alias, incompatible, unrelated, missingTier), plan);
        assertEquals(1, one.relation());
        assertEquals(0.64, one.confidence());
        assertEquals(0.5, one.seedSupport(), 1e-10);
        assertEquals(0.85, one.role()); // only one coordinated clause
        GraphPath second = caller("s2", "B.two", "caller", "e7", 1, 0.7);
        GraphPath third = caller("s3", "C.three", "caller", "e8", 1, 0.61);
        assertEquals(Math.log(3) / Math.log(4), assess(graph(candidate, first, second), plan).seedSupport(), 1e-10);
        assertEquals(1, assess(graph(candidate, first, second, third), plan).seedSupport());
        assertEquals(0.7, assess(graph(candidate, first, second), plan).confidence());
        assertFalse(assess(graph(candidate, missingTier, unrelated, incompatible), plan).verified());

        GraphPath weak = caller("s1", "A.one", "caller", "weak", 2, 0.9);
        assertFalse(assess(graph(candidate, weak, sameSeed), plan).pathKeys().contains("weak"));
        assertFalse(assess(graph(candidate, weak, incompatible), plan).verified());
        assertTrue(assess(graph(candidate, weak, second), plan).pathKeys().contains("weak"));
        GraphPath badMode = path("s2", "B.two", "caller", "bad", GraphEdgeKind.CALLS,
                "INCOMING", 1, "HEURISTIC", 1, 1);
        assertFalse(assess(graph(candidate, badMode), plan).verified());

        Map<String, Object> scalar = new LinkedHashMap<>(candidate.getMetadata());
        scalar.put(METADATA_EDGE_TIER, 1);
        assertFalse(assess(candidate.mutate().metadata(scalar).build(), plan).verified());
        GraphPath wrongGeneration = new GraphPath(first.seedNodeId(), first.seedOrigin(), 1, "other",
                first.steps(), 1, 1, 1, 1, "repo");
        GraphPath wrongRepo = new GraphPath(first.seedNodeId(), first.seedOrigin(), 1, "gen",
                first.steps(), 1, 1, 1, 1, "different");
        assertFalse(assess(graph(candidate, wrongGeneration, wrongRepo), plan).verified());
    }

    @Test
    void multiHopUsesMinimumDirectionAndClauseSpecificTargetBinding() {
        Document candidate = method("caller", "Caller", "run", "run()", null);
        var plan = StructuralQueryPlanner.plan("Who calls A.one and what does B.two call?", QueryIntent.RELATIONSHIP);
        GraphPath incoming = caller("s1", "A.one", "caller", "incoming", 1, 0.7);
        GraphPath outgoing = path("s2", "B.two", "caller", "outgoing", GraphEdgeKind.CALLS,
                "OUTGOING", 1, "DIRECT", 0.6, 1);
        assertEquals(0.85, assess(graph(candidate, incoming), plan).role());
        assertEquals(1.0, assess(graph(candidate, incoming, outgoing), plan).role());
        GraphPathStep first = new GraphPathStep("first", GraphEdgeKind.CALLS, "INCOMING", "DIRECT", 1,
                1, "middle", "s1", "Mid.work", "A.one");
        GraphPathStep last = new GraphPathStep("last", GraphEdgeKind.OVERRIDES, "INCOMING", "OVERRIDE", 1,
                1, "caller", "middle", "Caller.run", "Mid.work");
        GraphPath mixed = GraphPath.of("s1", "EXPLICIT", 1, "gen", List.of(first, last), 0.99, 0.85);
        assertEquals(0.4, StructuralEvidenceAssessment.pathCompatibility(mixed,
                EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING));
        var mixedEvidence = assess(graph(candidate, mixed), plan);
        assertEquals(0.4, mixedEvidence.relation());
        assertEquals(mixed.pathConfidence(), mixedEvidence.confidence());
    }

    @Test
    void callSiteWitnessHasNoExtraCoefficientAndRequiresActualTargetAndCaller() {
        var plan = StructuralQueryPlanner.plan("Who calls A.one(String)?", QueryIntent.CLASS);
        Document doc = method("caller", "Caller", "run", "run()", null);
        for (var category : CallSiteEvidence.CallSiteCategory.values()) {
            CallSiteEvidence call = new CallSiteEvidence(category, CallSiteEvidence.AnswerClassification.DIRECT_ANSWER,
                    "A.one(String)", "A", "one", "caller", "Caller", "run", "Caller.java", 12,
                    true, true, "DIRECT");
            Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
            GraphEvidenceMerger.applyCallSiteEvidence(meta, List.of(call, call));
            var evidence = assess(doc.mutate().metadata(meta).build(), plan);
            boolean direct = category == CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL
                    || category == CallSiteEvidence.CallSiteCategory.INTERFACE_DISPATCH;
            assertEquals(direct, evidence.verified(), category.name());
            if (direct) {
                assertEquals(1, evidence.relation());
                assertEquals(category == CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL ? 1 : 0.85, evidence.confidence());
                assertEquals(0, evidence.seedSupport());
                assertEquals(0.85, evidence.role());
                var reranker = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
                double score = reranker.structuredScore(0, evidence, 0);
                weights.setWStructuralCallSite(99);
                assertEquals(score, reranker.structuredScore(0, evidence, 0));
            }
            assertFalse(assess(doc.mutate().metadata(meta).build(),
                    StructuralQueryPlanner.plan("Who calls B.one(String)?", QueryIntent.CLASS)).verified());
            assertFalse(assess(doc.mutate().metadata(meta).build(),
                    StructuralQueryPlanner.plan("Who calls A.one(int)?", QueryIntent.CLASS)).verified());
            assertFalse(assess(doc.mutate().metadata(meta).build(),
                    StructuralQueryPlanner.plan("What does A.one(String) call?", QueryIntent.METHOD)).verified());
        }
    }

    @Test
    void fullReferenceIsStableAndVerifiedDiscoveriesCompeteAtEveryCutoff() {
        var plan = StructuralQueryPlanner.plan("Trace workflow from JavaParser.parse", QueryIntent.WORKFLOW);
        var structured = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        List<Document> baseline = new ArrayList<>();
        baseline.add(method("entry", "JavaParser", "parse", "parse(String)", 0.05));
        for (int i = 0; i < 10; i++) baseline.add(method("base-" + i, "Owner" + i, "work", "work()", 0.04 - i * 0.002));
        Document test = method("test", "JavaParser", "parse", "parse(String)", 2.0);
        Map<String, Object> testMeta = new LinkedHashMap<>(test.getMetadata());
        testMeta.put("filePath", "src/test/java/JavaParser.java");
        baseline.add(test.mutate().metadata(testMeta).build());
        List<Document> reference = structured.freezeHeuristicReference(baseline, plan, "parse", List.of("parse", "JavaParser"));
        assertEquals("entry", reference.getFirst().getId());
        assertEquals("test", reference.getLast().getId());
        assertEquals(1.0, reference.getFirst().getMetadata().get(METADATA_FROZEN_HYBRID_ORDER));

        List<Document> input = new ArrayList<>(reference);
        for (int i = 0; i < 9; i++) {
            String id = "graph-" + i;
            GraphPath p = path("entry", "JavaParser.parse", id, "edge-" + i,
                    GraphEdgeKind.CALLS, "OUTGOING", 1, "DIRECT", 0.9 - i * 0.02, 1);
            input.add(graph(method(id, "SameOwner", "participant" + i, "participant" + i + "()", null), p));
        }
        List<Document> allRanked = structured.rerank(input, plan, "parse", List.of("parse", "JavaParser"), input.size());
        List<String> all = ids(allRanked);
        for (Document baselineDoc : reference) {
            Document retained = allRanked.stream().filter(d -> d.getId().equals(baselineDoc.getId())).findFirst().orElseThrow();
            assertEquals(baselineDoc.getMetadata().get(METADATA_FROZEN_HYBRID_ORDER),
                    retained.getMetadata().get(METADATA_FROZEN_HYBRID_ORDER));
        }
        assertEquals("entry", all.getFirst());
        assertTrue(all.subList(0, 5).stream().filter(id -> id.startsWith("graph")).count() >= 2, all.toString());
        assertTrue(all.subList(0, 15).stream().filter(id -> id.startsWith("graph")).count() >= 2, all.toString());
        assertEquals(9, all.stream().filter(id -> id.startsWith("graph")).count());
        for (int k : List.of(1, 3, 5, 10, 15)) {
            List<Document> shuffled = new ArrayList<>(input);
            Collections.shuffle(shuffled, new Random(k));
            assertEquals(all.subList(0, k), ids(structured.rerank(shuffled, plan, "parse", List.of("parse", "JavaParser"), k)));
        }
        List<Document> reconstructed = structured.freezeHeuristicReference(baseline.reversed(), plan, "parse", List.of("parse", "JavaParser"));
        assertEquals(ids(reference), ids(reconstructed));
        for (int i = 0; i < reference.size(); i++) {
            assertEquals(reference.get(i).getMetadata().get(METADATA_FROZEN_HYBRID_ORDER),
                    reconstructed.get(i).getMetadata().get(METADATA_FROZEN_HYBRID_ORDER));
        }
    }

    @Test
    void zeroEvidenceAndDegradedChannelsKeepTheCompleteReference() {
        var plan = StructuralQueryPlanner.plan("Where is JavaParser.parse(String) defined?", QueryIntent.METHOD);
        var structured = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        var legacyOff = reranker(false, RetrievalConfig.HeuristicRankingMode.LEGACY);
        var structuredOff = reranker(false, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        Document correct = method("correct", "JavaParser", "parse", "parse(java.lang.String)", null);
        Document overload = method("overload", "JavaParser", "parse", "parse(java.io.Reader)", null);
        Document noisy = method("noisy", "Unrelated", "parse", "parse(String)", null);
        List<Document> baseline = List.of(noisy, overload, correct);
        List<String> expected = ids(legacyOff.rerank(baseline, plan, "parse", List.of("parse", "JavaParser"), 3));
        assertEquals("correct", expected.getFirst());
        assertEquals(expected, ids(structuredOff.rerank(baseline, plan, "parse", List.of("parse", "JavaParser"), 3)));
        List<Document> input = new ArrayList<>(baseline);
        input.add(graph(method("unverified", "Unrelated", "x", "x()", null),
                caller("seed", "JavaParser.parse(String)", "unverified", "e", null, 1)));
        assertEquals(expected, ids(structured.rerank(input, plan, "parse", List.of("parse", "JavaParser"), 5)));

        List<Document> singleton = structured.freezeHeuristicReference(List.of(correct), plan, "parse", List.of("parse"));
        assertEquals(1.0, singleton.getFirst().getMetadata().get(METADATA_FROZEN_HYBRID_ORDER));
        List<Document> unscored = List.of(method("a", "X", "work", "work()", null), method("b", "Y", "work", "work()", null));
        List<Document> tied = structured.freezeHeuristicReference(unscored, plan, "parse", List.of("parse"));
        assertEquals(List.of("a", "b"), ids(tied));
        assertEquals(1.0, tied.getFirst().getMetadata().get(METADATA_FROZEN_HYBRID_ORDER));
        assertEquals(0.5, tied.getLast().getMetadata().get(METADATA_FROZEN_HYBRID_ORDER));
        for (String channel : List.of(METADATA_DENSE_SCORE, METADATA_SPARSE_SCORE)) {
            List<Document> degraded = unscored.stream().map(d -> {
                Map<String, Object> meta = new LinkedHashMap<>(d.getMetadata());
                meta.put(channel, 1.0);
                return d.mutate().metadata(meta).build();
            }).toList();
            assertEquals(List.of("a", "b"), ids(structured.freezeHeuristicReference(degraded, plan, "parse", List.of("parse"))));
        }
    }

    @Test
    void implementationHierarchyAndWorkflowTypeCandidatesUseTheRequestedRelation() {
        record Fixture(String query, QueryIntent intent, String anchor, GraphEdgeKind edge, String direction,
                       String type, String owner) {}
        List<Fixture> fixtures = List.of(
                new Fixture("Which classes implement GenericVisitor?", QueryIntent.CLASS, "GenericVisitor",
                        GraphEdgeKind.IMPLEMENTS, "INCOMING", "CLASS", "CloneVisitor"),
                new Fixture("Which concrete classes extend Statement?", QueryIntent.CLASS, "Statement",
                        GraphEdgeKind.EXTENDS, "INCOMING", "CLASS", "BlockStmt"),
                new Fixture("Which concrete AST expression classes inherit from Expression?", QueryIntent.CLASS, "Expression",
                        GraphEdgeKind.EXTENDS, "INCOMING", "CLASS", "MethodCallExpr"),
                new Fixture("What superclass does MethodCallExpr extend?", QueryIntent.CLASS, "MethodCallExpr",
                        GraphEdgeKind.EXTENDS, "OUTGOING", "CLASS", "Expression"),
                new Fixture("Trace lexical preservation workflow across LexicalPreservingPrinter and PropagatingAstObserver",
                        QueryIntent.WORKFLOW, "LexicalPreservingPrinter", GraphEdgeKind.IMPLEMENTS, "OUTGOING",
                        "INTERFACE", "AstObserver"));
        for (Fixture fixture : fixtures) {
            var plan = StructuralQueryPlanner.plan(fixture.query(), fixture.intent());
            var ranker = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
            Document base = method("entry", fixture.anchor(), "work", "work()", 0.9);
            Map<String, Object> meta = new LinkedHashMap<>(method("good", fixture.owner(), fixture.owner(), fixture.owner(), null).getMetadata());
            meta.put("type", fixture.type());
            Document valid = new Document("good", "class " + fixture.owner(), meta);
            Document bad = valid.mutate().id("bad").build();
            GraphPath matching = path("entry", fixture.anchor(), "good", "correct", fixture.edge(),
                    fixture.direction(), 1, "HIERARCHY", 0.8, 0.1);
            GraphPath wrong = path("entry", fixture.anchor(), "bad", "wrong", GraphEdgeKind.CALLS,
                    "INCOMING", 1, "DIRECT", 0.99, 1);
            if (fixture.intent() == QueryIntent.WORKFLOW) {
                wrong = path("unrelated", "Other", "bad", "wrong", GraphEdgeKind.CALLS,
                        "OUTGOING", 1, "DIRECT", 0.99, 1);
            }
            var goodEvidence = assess(graph(valid, matching), plan);
            assertTrue(goodEvidence.verified(), fixture.query());
            assertFalse(assess(graph(bad, wrong), plan).verified(), fixture.query());
            assertEquals(List.of("entry", "good"), ids(ranker.rerank(List.of(graph(bad, wrong), graph(valid, matching), base),
                    plan, fixture.anchor(), List.of(fixture.anchor()), 3)), fixture.query());
        }
    }

    @Test
    void callSiteAndGraphCorroborateInheritedDispatchOnlyWithMatchingProvenance() {
        var plan = StructuralQueryPlanner.plan("Which visitors and printers invoke Node.accept(String)?", QueryIntent.CLASS);
        Document doc = method("caller", "Visitor", "visit", "visit()", null);
        GraphPath dispatch = path("node", "Node.accept(String)", "caller", "dispatch",
                GraphEdgeKind.INTERFACE_DISPATCH, "INCOMING", 2, "FAN_OUT", 0.8, 1);
        assertFalse(assess(graph(doc, dispatch), plan).verified());

        var verifiedCall = new CallSiteEvidence(CallSiteEvidence.CallSiteCategory.INTERFACE_DISPATCH,
                CallSiteEvidence.AnswerClassification.DIRECT_ANSWER, "Node.accept(String)", "Node", "accept",
                "caller", "Visitor", "visit", "Visitor.java", 1, true, true, "DIRECT",
                "accept(java.lang.String)", "repo", "gen");
        Map<String, Object> meta = new LinkedHashMap<>(graph(doc, dispatch).getMetadata());
        GraphEvidenceMerger.applyCallSiteEvidence(meta, List.of(verifiedCall));
        var withCall = assess(doc.mutate().metadata(meta).build(), plan);
        assertTrue(withCall.verified());
        assertEquals(0.85, withCall.confidence());
        assertEquals(0.5, withCall.seedSupport());
        assertEquals(1.0, withCall.relation());
        assertEquals(0.85, withCall.role());

        for (String signature : List.of("accept(int)", "accept(java.io.Reader)")) {
            var wrong = new CallSiteEvidence(CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL,
                    CallSiteEvidence.AnswerClassification.DIRECT_ANSWER, "Node.accept(String)", "Node", "accept",
                    "caller", "Visitor", "visit", "Visitor.java", 1, true, true, "DIRECT", signature, "repo", "gen");
            Map<String, Object> wrongMeta = new LinkedHashMap<>(graph(doc, dispatch).getMetadata());
            GraphEvidenceMerger.applyCallSiteEvidence(wrongMeta, List.of(wrong));
            assertFalse(assess(doc.mutate().metadata(wrongMeta).build(), plan).verified());
        }
    }

    @Test
    void localizationAndWorkflowPreserveNamedDeclarationsFieldsAndRequestedTests() {
        var ranker = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        for (String symbol : List.of("MethodCallExpr.resolve", "LexicalPreservingPrinter.print", "JavaParser.parse")) {
            String[] parts = symbol.split("\\.");
            var plan = StructuralQueryPlanner.plan("Trace the workflow from " + symbol, QueryIntent.WORKFLOW);
            Document declaration = method("decl", parts[0], parts[1], parts[1] + "()", 0.8);
            GraphPath match = path("decl", symbol, "graph", "e", GraphEdgeKind.CALLS, "OUTGOING", 1, "DIRECT", 0.8, 1);
            Document discovery = graph(method("graph", "Other", "work", "work()", null), match);
            assertEquals(List.of("decl", "graph"), ids(ranker.rerank(List.of(discovery, declaration), plan,
                    parts[1], List.of(parts[0], parts[1]), 2)), symbol);
        }
        Document prod = method("prod", "Parser", "parse", "parse()", 0.1);
        Document test = method("test", "ParserTest", "testParse", "testParse()", 0.99);
        Map<String, Object> testMeta = new LinkedHashMap<>(test.getMetadata());
        testMeta.put("filePath", "src/test/java/ParserTest.java");
        test = test.mutate().metadata(testMeta).build();
        var testPlan = StructuralQueryPlanner.plan("Where is ParserTest.testParse defined?", QueryIntent.METHOD);
        assertEquals("test", ranker.rerank(List.of(prod, test), testPlan, "testParse",
                List.of("ParserTest", "testParse"), 2).getFirst().getId());

        Map<String, Object> fieldMeta = new LinkedHashMap<>(prod.getMetadata());
        fieldMeta.put("type", "FIELD");
        fieldMeta.put("elementName", "count");
        Document field = new Document("field", "int count;", fieldMeta);
        var fieldPlan = StructuralQueryPlanner.plan("Where is Parser.count field defined?", QueryIntent.CLASS);
        assertEquals("field", ranker.rerank(List.of(prod, field), fieldPlan, "count",
                List.of("Parser", "count"), 2).getFirst().getId());
    }

    @Test
    void marginalRedundancyPrefersComplementarySameOwnerEvidenceToLogicalDuplicates() {
        var plan = StructuralQueryPlanner.plan("Who calls A.one?", QueryIntent.RELATIONSHIP);
        var ranker = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        Document anchor = method("entry", "A", "one", "one()", 0.9);
        Document first = graph(method("first", "Caller", "run", "run()", null),
                caller("entry", "A.one", "first", "same-edge", 1, 0.9));
        Document alias = graph(method("alias", "Caller", "run", "run()", null),
                caller("entry", "A.one", "alias", "same-edge", 1, 0.85));
        Map<String, Object> aliasMeta = new LinkedHashMap<>(alias.getMetadata());
        aliasMeta.put("chunkId", "first");
        alias = alias.mutate().metadata(aliasMeta).build();
        Document complementary = graph(method("complement", "Caller", "other", "other()", null),
                caller("entry", "A.one", "complement", "distinct-edge", 1, 0.5));
        assertEquals(List.of("entry", "first", "complement", "alias"), ids(ranker.rerank(
                List.of(alias, complementary, anchor, first), plan, "one", List.of("A", "one"), 4)));
    }

    @Test
    void callSiteOnlyOverrideDoesNotAuthorizeGraphWitnesses() {
        var plan = StructuralQueryPlanner.plan("Who calls A.one?", QueryIntent.RELATIONSHIP);
        RetrievalConfig config = new RetrievalConfig();
        config.setGraphEnabled(false);
        config.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        config.setCallSitesEnabledOverride(true);
        var ranker = new RetrievalReranker(weights, config);
        Document base = method("entry", "A", "one", "one()", 0.9);
        Document graph = graph(method("graph", "Caller", "run", "run()", null),
                caller("entry", "A.one", "graph", "edge", 1, 1));
        Document caller = method("call", "Caller", "other", "other()", null);
        Map<String, Object> meta = new LinkedHashMap<>(caller.getMetadata());
        GraphEvidenceMerger.applyCallSiteEvidence(meta, List.of(new CallSiteEvidence(
                CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL, CallSiteEvidence.AnswerClassification.DIRECT_ANSWER,
                "A.one", "A", "one", "call", "Caller", "other", "Caller.java", 1, true, true, "DIRECT")));
        meta.put(METADATA_CANDIDATE_ORIGIN, ORIGIN_DIRECT_CALL_SITE_DISCOVERY);
        caller = caller.mutate().metadata(meta).build();
        assertEquals(List.of("entry", "call"), ids(ranker.rerank(List.of(graph, caller, base), plan,
                "one", List.of("one", "A"), 3)));
        assertFalse(StructuralEvidenceAssessment.assess(caller, plan, 2, true, false).verified());
    }

    @Test
    void unresolvedCallSiteMetadataDoesNotDropVerifiedGraphPathOrConstructorOverloadKeys() {
        var plan = StructuralQueryPlanner.plan("Who calls A.one?", QueryIntent.RELATIONSHIP);
        Document base = method("mixed", "Caller", "run", "run()", 0.8);
        Document doc = graph(base, caller("entry", "A.one", "mixed", "e-verified", 1, 0.90));
        Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
        meta.put(METADATA_CALL_SITE_UNRESOLVED_ONLY, true);
        GraphEvidenceMerger.applyCallSiteEvidence(meta, List.of(new CallSiteEvidence(
                CallSiteEvidence.CallSiteCategory.UNRESOLVED_CANDIDATE,
                CallSiteEvidence.AnswerClassification.SUPPORTING_EVIDENCE,
                "A.one", "A", "one", "mixed", "Caller", "run", "Caller.java", 10, false, false, "UNRESOLVED")));
        StructuralEvidenceAssessment assessed = assess(doc.mutate().metadata(meta).build(), plan);
        assertTrue(assessed.verified(), "Verified graph paths must still be assessed when doc also carries unresolved call-site metadata");
        assertEquals(1.0, assessed.relation());

        // Constructor seed bindings preserve parameter signatures for overload-safe binding and seed diversity
        GraphPath ctorZero = new GraphPath("s1", "EXACT", 0.9, "gen",
                List.of(new GraphPathStep("e1", GraphEdgeKind.CONSTRUCTOR_CALL, "INCOMING", "DIRECT", 1, 0.9,
                        "c1", "s1", "Caller.run", "A.A", "com.acme.Caller.run()", "com.acme.A::new()")),
                1, 0.8, 0.9, 1, "repo");
        GraphPath ctorStr = new GraphPath("s2", "EXACT", 0.9, "gen",
                List.of(new GraphPathStep("e2", GraphEdgeKind.CONSTRUCTOR_CALL, "INCOMING", "DIRECT", 1, 0.9,
                        "c1", "s2", "Caller.run", "A.A", "com.acme.Caller.run()", "com.acme.A::new(java.lang.String)")),
                1, 0.8, 0.9, 1, "repo");
        assertNotEquals(ctorZero.canonicalSeedKey(), ctorStr.canonicalSeedKey());

        var ctorPlan = StructuralQueryPlanner.plan("Who calls com.acme.A::new?", QueryIntent.RELATIONSHIP);
        Document ctorDoc = graph(method("c1", "Caller", "run", "run()", 0.8), ctorZero, ctorStr);
        StructuralEvidenceAssessment ctorAssessed = assess(ctorDoc, ctorPlan);
        assertTrue(ctorAssessed.verified());
        assertEquals(StructuralEvidenceAssessment.seedSupport(2), ctorAssessed.seedSupport(), 1e-9);
    }

    @Test
    void outgoingImplementationsRejectSuperclassesWhileAllowingSuperclassAsIntermediateHop() {
        var plan = StructuralQueryPlanner.plan("Which interfaces does Foo implement?", QueryIntent.RELATIONSHIP);

        // Superclass Base reached via Foo -[EXTENDS]-> Base must NOT be eligible as an implemented interface answer
        Document baseClass = new Document("base", "class Base {}", Map.of(
                "repositoryId", "repo", "generationId", "gen", "type", "CLASS",
                "className", "Base", "elementName", "Base",
                "filePath", "src/main/java/Base.java", "chunkId", "base"));
        GraphPath extendsOnly = path("foo", "Foo", "base", "e-ext",
                GraphEdgeKind.EXTENDS, "OUTGOING", 1, "DIRECT", 0.90, 0.90);
        assertFalse(assess(graph(baseClass, extendsOnly), plan).verified(),
                "Superclass Base reached via EXTENDS must not verify for 'Which interfaces does Foo implement?'");
        assertEquals(0.0, StructuralEvidenceAssessment.pathCompatibility(
                extendsOnly, EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_OUTGOING));

        // Outgoing interface reached through intermediate superclass: Foo -[EXTENDS]-> Base -[IMPLEMENTS]-> Bar
        Document targetIface = new Document("bar", "interface Bar {}", Map.of(
                "repositoryId", "repo", "generationId", "gen", "type", "INTERFACE",
                "className", "Bar", "elementName", "Bar",
                "filePath", "src/main/java/Bar.java", "chunkId", "bar"));
        GraphPathStep stepExtends = new GraphPathStep("e-ext", GraphEdgeKind.EXTENDS, "OUTGOING", "DIRECT",
                1, 0.90, "foo", "base", "Foo", "Base");
        GraphPathStep stepImplements = new GraphPathStep("e-impl", GraphEdgeKind.IMPLEMENTS, "OUTGOING", "DIRECT",
                1, 0.95, "base", "bar", "Base", "Bar");
        GraphPath viaBase = new GraphPath("foo", "EXPLICIT", 1.0, "gen",
                List.of(stepExtends, stepImplements), 2, 0.85, 0.80, 1, "repo");
        StructuralEvidenceAssessment ifaceAssessed = assess(graph(targetIface, viaBase), plan);
        assertTrue(ifaceAssessed.verified(),
                "Interface Bar reached through intermediate superclass Base must verify for outgoing IMPLEMENTATIONS");
        assertEquals(0.85, ifaceAssessed.relation(), 1e-9);
    }

    @Test
    void verifiedTwoHopGraphDiscoveryCompetesAgainstLargeFrozenReferences() {
        var plan = StructuralQueryPlanner.plan("Who calls A.one(String)?", QueryIntent.RELATIONSHIP);
        var structured = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);

        // Ideal single-seed 2-hop CALLERS discovery: hop decay 0.85^2 = 0.7225, rel=1.0, role=0.55.
        GraphPathStep s1 = new GraphPathStep("e1", GraphEdgeKind.CALLS, "INCOMING", "DIRECT", 1, 0.85,
                "mid", "seed", "Mid.call", "A.one", "com.acme.Mid.call()", "com.acme.A.one(String)");
        GraphPathStep s2 = new GraphPathStep("e2", GraphEdgeKind.CALLS, "INCOMING", "DIRECT", 1, 0.85,
                "disc", "mid", "Caller.go", "Mid.call", "com.acme.Caller.go()", "com.acme.Mid.call()");
        GraphPath twoHop = new GraphPath("seed", "EXPLICIT", 1.0, "gen",
                List.of(s1, s2), 2, 0.7225, 0.7225, 1, "repo");
        Document discovery = graph(method("disc", "Caller", "go", "go()", null), twoHop);

        for (int[] caseCfg : new int[][]{{25, 5}, {100, 10}}) {
            int n = caseCfg[0];
            int cutoff = caseCfg[1];
            List<Document> baseline = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                baseline.add(method("base-" + i, "Owner" + i, "work" + i, "work" + i + "()", 1.0 - i * 0.005));
            }
            List<Document> reference = structured.freezeHeuristicReference(baseline, plan, "one", List.of("one", "A"));
            List<Document> input = new ArrayList<>(reference);
            input.add(discovery);

            List<String> ranked = ids(structured.rerank(input, plan, "one", List.of("one", "A"), cutoff));
            assertTrue(ranked.contains("disc"),
                    "Verified 2-hop discovery must reach top-" + cutoff + " against N=" + n + " baseline: " + ranked);
        }

        // Unverified candidate, PURE_LOCALIZATION, uncertain plan, and graph-disabled arm (A6)
        // must preserve exact frozen-reference baseline ordering.
        List<Document> baseline = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            baseline.add(method("base-" + i, "Owner" + i, "work" + i, "work" + i + "()", 1.0 - i * 0.05));
        }
        List<Document> ref = structured.freezeHeuristicReference(baseline, plan, "one", List.of("one", "A"));
        List<String> expectedOrder = ids(ref);

        Document unverified = graph(method("unver", "Other", "x", "x()", null),
                caller("seed", "A.one(String)", "unver", "bad", null, 1));
        List<Document> withUnverified = new ArrayList<>(ref);
        withUnverified.add(unverified);
        assertEquals(expectedOrder, ids(structured.rerank(withUnverified, plan, "one", List.of("one", "A"), 6)));

        var locPlan = StructuralQueryPlanner.plan("Where is A.one(String) defined?", QueryIntent.METHOD);
        List<Document> locInput = new ArrayList<>(structured.freezeHeuristicReference(baseline, locPlan, "one", List.of("one", "A")));
        List<String> locExpected = ids(locInput);
        locInput.add(discovery);
        assertEquals(locExpected, ids(structured.rerank(locInput, locPlan, "one", List.of("one", "A"), 6)));

        var uncertainPlan = StructuralQueryPlanner.plan("Explain how payment processing works", QueryIntent.UNKNOWN);
        List<Document> uncInput = new ArrayList<>(structured.freezeHeuristicReference(baseline, uncertainPlan, null, List.of()));
        List<String> uncExpected = ids(uncInput);
        uncInput.add(discovery);
        assertEquals(uncExpected, ids(structured.rerank(uncInput, uncertainPlan, null, List.of(), 6)));

        var graphDisabled = reranker(false, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        var legacyGraphDisabled = reranker(false, RetrievalConfig.HeuristicRankingMode.LEGACY);
        List<Document> offInput = new ArrayList<>(ref);
        offInput.add(discovery);
        assertEquals(expectedOrder, ids(graphDisabled.rerank(ref, plan, "one", List.of("one", "A"), 6)));
        assertEquals(ids(legacyGraphDisabled.rerank(offInput, plan, "one", List.of("one", "A"), 6)),
                ids(graphDisabled.rerank(offInput, plan, "one", List.of("one", "A"), 6)));
    }

    @Test
    void symmetricRedundancyPenalizesDuplicateBaselineCandidates() {
        var plan = StructuralQueryPlanner.plan("Who calls A.one(String)?", QueryIntent.RELATIONSHIP);
        var structured = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);

        // Two baseline docs share the same owner and identical verified path/edge, while a third
        // slightly lower baseline doc belongs to a distinct owner. Include lower-ranked filler
        // baseline docs so the frozen-reference gap between b-dup2 and b-distinct is smaller than
        // wStructuralRedundancy (0.08).
        GraphPath sharedPath = caller("seed", "A.one(String)", "b-dup1", "shared-edge", 1, 0.90);
        Document b1 = graph(method("b-dup1", "SameOwner", "first", "first()", 0.90), sharedPath);
        Map<String, Object> b1Meta = new LinkedHashMap<>(b1.getMetadata());
        b1Meta.put(METADATA_CANDIDATE_ORIGIN, ORIGIN_BASELINE_TEXT);
        b1 = b1.mutate().metadata(b1Meta).build();

        Document b2 = graph(method("b-dup2", "SameOwner", "second", "second()", 0.89), sharedPath);
        Map<String, Object> b2Meta = new LinkedHashMap<>(b2.getMetadata());
        b2Meta.put(METADATA_CANDIDATE_ORIGIN, ORIGIN_BASELINE_TEXT);
        b2Meta.put(METADATA_GRAPH_NODE_IDS, List.of("b-dup1"));
        b2 = b2.mutate().metadata(b2Meta).build();
        assertTrue(assess(b1, plan).verified());
        assertTrue(assess(b2, plan).verified());

        GraphPath distinctPath = caller("seed", "A.one(String)", "b-distinct", "distinct-edge", 1, 0.90);
        Document b3 = graph(method("b-distinct", "OtherOwner", "third", "third()", 0.88), distinctPath);
        Map<String, Object> b3Meta = new LinkedHashMap<>(b3.getMetadata());
        b3Meta.put(METADATA_CANDIDATE_ORIGIN, ORIGIN_BASELINE_TEXT);
        b3 = b3.mutate().metadata(b3Meta).build();

        List<Document> input = new ArrayList<>(List.of(b1, b2, b3));
        for (int i = 0; i < 17; i++) {
            Document filler = method("filler-" + i, "Filler" + i, "f" + i, "f" + i + "()", 0.50 - i * 0.01);
            input.add(filler);
        }

        List<String> ranked = ids(structured.rerank(input, plan, "one", List.of("one", "A"), 3));
        assertEquals("b-dup1", ranked.get(0));
        assertEquals("b-distinct", ranked.get(1),
                "Duplicate baseline candidate sharing owner and path must be penalized symmetrically: " + ranked);
        assertEquals("b-dup2", ranked.get(2));
    }

    @Test
    void syntheticTypeOwnedWorkflowEntryPathReceivesFullStructuredEvidence() {
        var plan = StructuralQueryPlanner.plan("Trace the OrderService workflow", QueryIntent.WORKFLOW);
        var structured = reranker(true, RetrievalConfig.HeuristicRankingMode.STRUCTURED);

        Document anchor = method("anchor", "OrderService", "OrderService", "OrderService", 0.05);
        Map<String, Object> anchorMeta = new LinkedHashMap<>(anchor.getMetadata());
        anchorMeta.put("type", "CLASS");
        anchor = anchor.mutate().metadata(anchorMeta).build();
        Document noise = method("noise", "Unrelated", "noop", "noop()", 0.01);
        List<Document> frozen = structured.freezeHeuristicReference(
                List.of(anchor, noise), plan, "OrderService", List.of("OrderService"));

        GraphPathStep step = new GraphPathStep(
                "e-wf", GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.90,
                "m-submit", "leaf", "OrderService.submit", "Payment.charge",
                "com.acme.OrderService.submit()", "com.acme.Payment.charge()");
        GraphPath synthetic = new GraphPath(
                "m-submit",
                com.shravan.astra.model.graph.WeightedGraphSeed.SeedOrigin.TYPE_OWNED_ENTRY_METHOD.name(),
                0.78, "gen", List.of(step), 1, 0.75, 0.75, 1, "repo", null);
        Document graphDiscovery = graph(method("leaf", "Payment", "charge", "charge()", null), synthetic);

        assertTrue(assess(graphDiscovery, plan).verified(),
                "Synthetic type-owned workflow entry path must verify against type-only WORKFLOW anchor");
        List<Document> input = new ArrayList<>(frozen);
        input.add(graphDiscovery);
        List<String> ranked = ids(structured.rerank(input, plan, "OrderService", List.of("OrderService"), 3));
        assertTrue(ranked.contains("leaf"), "Ranked results must include 'leaf': " + ranked);
        assertTrue(ranked.contains("noise"), "Ranked results must include 'noise': " + ranked);
        assertTrue(ranked.indexOf("leaf") < ranked.indexOf("noise"),
                "Verified TYPE_OWNED_ENTRY_METHOD discovery must outrank weaker baseline noise: " + ranked);
    }

    private static List<String> ids(List<Document> docs) {
        return docs.stream().map(Document::getId).toList();
    }
}
