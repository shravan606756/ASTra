package com.shravan.jcode_intelligence.service.evaluation.ablation;

import com.shravan.jcode_intelligence.service.ArchitectureAnalyzer;
import com.shravan.jcode_intelligence.service.ArchitectureContextBuilder;
import com.shravan.jcode_intelligence.service.BenchmarkDatasetProvider;
import com.shravan.jcode_intelligence.service.RetrievalEvaluator;
import com.shravan.jcode_intelligence.service.RetrievalService;
import com.shravan.jcode_intelligence.llm.PromptBuilder;
import com.shravan.jcode_intelligence.llm.PromptContextResult;
import com.shravan.jcode_intelligence.llm.PromptRouter;
import com.shravan.jcode_intelligence.llm.PromptTemplateLoader;
import com.shravan.jcode_intelligence.model.benchmark.*;
import com.shravan.jcode_intelligence.graph.GraphEdgeKind;
import com.shravan.jcode_intelligence.graph.GraphPath;
import com.shravan.jcode_intelligence.graph.GraphPathStep;
import com.shravan.jcode_intelligence.graph.GraphTraversalHit;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.StructuralQueryPlan;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AblationEvidenceTest {
    private final RetrievalEvaluator evaluator = new RetrievalEvaluator();
    private final ObjectMapper json = new ObjectMapper();

    @Test void validatesOptionalV21AnnotationsWithoutChangingV2() throws Exception {
        var loader = new BenchmarkDatasetProvider();
        try (var stream = getClass().getResourceAsStream("/benchmarks/javaparser-graph-rag.json")) {
            ObjectNode suite = (ObjectNode) json.readTree(stream);
            assertEquals("2.0.0", loader.readAndValidate(suite).getVersion());
            suite.put("version", "2.1.0");
            var query = (ObjectNode) suite.at("/queries/0");
            var group = query.putArray("requiredEvidenceGroups").addObject().put("groupId", "main");
            group.putArray("alternativeEvidenceSets").addArray().add(1);
            var plan = query.putObject("expectedPlan");
            plan.putArray("targets").add("Example");
            var clause = plan.putArray("clauses").addObject().put("relation", "CALLERS").put("direction", "INCOMING");
            clause.putArray("anchors").add("Example");
            var paths = query.putArray("alternativeExpectedEdgePaths");
            paths.addArray().addObject().put("sourceSymbol", "A").put("edgeKind", "CALLS").put("targetSymbol", "B");
            assertEquals("2.1.0", loader.readAndValidate(suite).getVersion());
            group.put("groupId", "   ");
            assertThrows(IllegalArgumentException.class, () -> loader.readAndValidate(suite));
            group.put("groupId", "main");
            group.putArray("alternativeEvidenceSets").addArray().add(999);
            assertThrows(IllegalArgumentException.class, () -> loader.readAndValidate(suite));
            group.putArray("alternativeEvidenceSets").addArray().add(1);
            clause.put("direction", "invalid");
            assertThrows(Exception.class, () -> loader.readAndValidate(suite));
            clause.put("direction", "INCOMING");
            paths.addArray();
            assertThrows(IllegalArgumentException.class, () -> loader.readAndValidate(suite));
        }
}

private static RelevantChunkDefinition judgment(String symbol, EvidenceRole role) {
    var gt = new RelevantChunkDefinition(symbol + ".java", symbol, 3);
    gt.setOwner("p." + symbol);
    gt.setChunkType("CLASS");
    gt.setEvidenceForm("DECLARATION");
    gt.setRole(role);
    return gt;
}

private static Document declaration(String symbol) {
    return new Document("class " + symbol + " {}", Map.of("filePath", symbol + ".java",
            "chunkId", "p." + symbol + "::CLASS", "className", symbol,
            "elementName", symbol, "type", "CLASS", "summarized", true));
    }

    @Test void cutoff50SeparatesRolesAndUsesActualPrefix() {
        var truth = List.of(judgment("A", EvidenceRole.ANCHOR), judgment("B", EvidenceRole.ANSWER));
        List<Document> docs = new ArrayList<>(Collections.nCopies(49, declaration("C")));
        docs.set(1, declaration("A"));
        docs.add(declaration("B"));
        var metrics = evaluator.evaluateQuery(docs, truth, null).getCutoffMetrics();
        assertEquals(0.5, metrics.get(50).anchorOnlyMrr());
        assertEquals(0.0, metrics.get(25).answerReciprocalRank());
        assertEquals(0.02, metrics.get(50).answerReciprocalRank());
        assertEquals(1.0, metrics.get(50).recall());
        var shortList = evaluator.evaluateQuery(docs.subList(0, 2), truth, null);
        assertEquals(0.5, shortList.getCutoffMetrics().get(50).reciprocalRank());
    }

    @Test void alternativesAndCompletePathRequireAllMembersOfOneAlternative() {
        var q = new BenchmarkQueryDefinition();
        q.setRelevantChunks(List.of(judgment("A", EvidenceRole.ANCHOR), judgment("B", EvidenceRole.ANSWER)));
        q.setRequiredEvidenceGroups(List.of(new RequiredEvidenceGroup("one", null, List.of(List.of(1), List.of(2))),
                new RequiredEvidenceGroup("both", null, List.of(List.of(1, 2)))));
        q.setAlternativeExpectedEdgePaths(List.of(List.of(new ExpectedEdgeDefinition("A", "CALLS", "B"),
                new ExpectedEdgeDefinition("B", "CALLS", "C"))));
        var part = evaluator.scoreEvidence(q, List.of(declaration("A")), List.of("A -[CALLS]-> B"));
        assertEquals(0.5, part.requiredEvidenceGroupCoverage());
        assertFalse(part.completePathSuccess());
        var full = evaluator.scoreEvidence(q, List.of(declaration("A"), declaration("B")),
                List.of("A -[CALLS]-> B", "B -[CALLS]-> C"));
        assertEquals(1.0, full.requiredEvidenceGroupCoverage());
        assertTrue(full.completePathSuccess());
    }

    @Test void followsGraphThroughLossAndPromptAndRecordsPlan() {
        try (var scope = new EvaluationScope(new AblationRunOptions(1, 10, 50, false, false, null), 10, 500, 0)) {
            scope.select(AblationArm.A9, 0);
            var trace = new EvaluationScope.Trace();
            var q = new BenchmarkQueryDefinition();
            q.setRelevantChunks(List.of(judgment("A", EvidenceRole.ANSWER), judgment("B", EvidenceRole.ANSWER)));
            trace.plan = ExpectedQueryPlan.from(new StructuralQueryPlan("q", QueryIntent.CLASS, List.of(), List.of()));
            q.setExpectedPlan(trace.plan);
            var a = declaration("A");
            var b = declaration("B");
            for (String name : List.of("A", "B")) {
                var node = new GraphNodeRecord("r", "g", name, "p." + name + "::CLASS", null, null,
                        "CLASS", "p", name, name, null, null, name + ".java", 1, 2, null, List.of(), List.of());
                trace.hits.add(new GraphTraversalHit(name, 1.0, 1, node, List.of()));
            }
            trace.hydrated.add(a);
            var diag = new RetrievalService.RetrievalDiagnostics(List.of(b), List.of(a,b), Map.of(),
                    QueryIntent.CLASS, AblationArm.A9.getStrategy(), "heuristic", 20, 10, 10);
            var obs = QueryObservation.measure(evaluator, q, diag, List.of(b),
                    new PromptContextResult("short", List.of(), List.of(b)), 2, trace);
            assertEquals(1.0, obs.preHydrationGraphRecall());
            assertEquals(0.5, obs.postHydrationGraphRecall());
            assertEquals(Set.of(1), obs.fusionRerankEvidenceLoss());
            assertTrue(obs.planCorrect());
            assertEquals(Set.of(2), obs.ranked().answerIds());
            assertTrue(obs.delivered().answerIds().isEmpty());
            assertEquals(5, obs.deliveredCharacters());
        }
    }

    @Test void promptBuilderRecordsRenderedContextCharsOnEmptyCandidates() {
        var router = mock(PromptRouter.class);
        var loader = mock(PromptTemplateLoader.class);
        when(router.route(QueryIntent.CLASS)).thenReturn("class.st");
        when(loader.getTemplate(anyString())).thenReturn("{{repository}} {{question}} {{context}}");
        var builder = new PromptBuilder(router, loader,
                mock(ArchitectureContextBuilder.class), new ArchitectureAnalyzer());

        try (var scope = new EvaluationScope(new AblationRunOptions(1, 10, 50, false, false, null), 10, 500, 0)) {
            scope.select(AblationArm.A9, 0.25);
            scope.trace = new EvaluationScope.Trace();
            var result = builder.buildBenchmarkPromptContext("q", List.of(), "repo", QueryIntent.CLASS, true);
            assertTrue(result.suppliedDocuments().isEmpty());
            assertTrue(scope.trace.renderedContextChars > 0);
            assertTrue(result.promptText().contains("No relevant code chunks were found in the indexed repository."));
        }

        try (var tightScope = new EvaluationScope(new AblationRunOptions(1, 10, 50, false, false, null), 10, 10, 0)) {
            tightScope.select(AblationArm.A9, 0.25);
            tightScope.trace = new EvaluationScope.Trace();
            tightScope.trace.renderedContextChars = 99;
            var zeroResult = builder.buildBenchmarkPromptContext("q", List.of(), "repo", QueryIntent.CLASS, true);
            assertEquals(0, tightScope.trace.renderedContextChars);
            assertFalse(zeroResult.promptText().contains("No relevant code chunks were found"));
        }
    }

    @Test void completePathSuccessRejectsDisconnectedStructuredPaths() {
        var q = new BenchmarkQueryDefinition();
        q.setRelevantChunks(List.of(judgment("Foo", EvidenceRole.ANCHOR), judgment("Bar", EvidenceRole.ANSWER)));
        q.setExpectedEdges(List.of(
                new ExpectedEdgeDefinition("Foo.run", "CALLS", "step"),
                new ExpectedEdgeDefinition("step", "CALLS", "Bar.end")));

        var disconnectedStep1 = new GraphPathStep("e1", GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.9,
                "nFoo", "nB1", "Foo.run", "Alpha.step");
        var disconnectedStep2 = new GraphPathStep("e2", GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.9,
                "nB2", "nBar", "Beta.step", "Bar.end");
        var disconnectedPath = GraphPath.of("nFoo", "EXPLICIT", 1.0, "gen",
                List.of(disconnectedStep1, disconnectedStep2), 0.9, 0.85);
        var docDisconnected = new Document("class Bar {}", Map.of(
                "filePath", "Bar.java", "chunkId", "p.Bar::CLASS", "className", "Bar",
                "elementName", "Bar", "type", "CLASS", "summarized", true,
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(disconnectedPath)));
        assertFalse(evaluator.scoreEvidence(q, List.of(docDisconnected), null).completePathSuccess());

        var connectedStep2 = new GraphPathStep("e3", GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.9,
                "nB1", "nBar", "Alpha.step", "Bar.end");
        var connectedPath = GraphPath.of("nFoo", "EXPLICIT", 1.0, "gen",
                List.of(disconnectedStep1, connectedStep2), 0.9, 0.85);
        var docConnected = new Document("class Bar {}", Map.of(
                "filePath", "Bar.java", "chunkId", "p.Bar::CLASS", "className", "Bar",
                "elementName", "Bar", "type", "CLASS", "summarized", true,
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(connectedPath)));
        assertTrue(evaluator.scoreEvidence(q, List.of(docConnected), null).completePathSuccess());
        assertFalse(evaluator.scoreEvidence(q, List.of(docConnected), List.of(disconnectedStep1.toTriplet())).completePathSuccess());
    }

    @Test void preHydrationMatchesMethodFragmentNodeForMethodAnswer() {
        try (var scope = new EvaluationScope(new AblationRunOptions(1, 10, 50, false, false, null), 10, 500, 0)) {
            scope.select(AblationArm.A9, 0);
            var trace = new EvaluationScope.Trace();
            var gt = new RelevantChunkDefinition("p/Foo.java", "run", 10, 40, 3);
            gt.setOwner("p.Foo");
            gt.setChunkType("METHOD");
            gt.setSignature("run(int)");
            gt.setEvidenceForm("BODY");
            gt.setRole(EvidenceRole.ANSWER);
            var q = new BenchmarkQueryDefinition();
            q.setRelevantChunks(List.of(gt));

            var fragNode = new GraphNodeRecord("r", "g", "frag-1",
                    "p.Foo::METHOD_FRAGMENT::METHOD::run(int)#fragment0",
                    "p.Foo::METHOD::run(int)",
                    "p.Foo", "METHOD_FRAGMENT", "p", "Foo", "run#fragment0",
                    "void run(int)", "run(int)", "p/Foo.java", 12, 20, null, List.of(), List.of());
            trace.hits.add(new GraphTraversalHit("frag-1", 1.0, 1, fragNode, List.of()));

            var fragDoc = new Document("body", Map.of(
                    "chunkId", "p.Foo::METHOD_FRAGMENT::METHOD::run(int)#fragment0",
                    "parentCallableId", "p.Foo::METHOD::run(int)",
                    "filePath", "p/Foo.java", "className", "Foo", "elementName", "run#fragment0",
                    "identityKey", "run(int)", "type", "METHOD_FRAGMENT", "startLine", 12, "endLine", 20));
            trace.hydrated.add(fragDoc);

            var diag = new RetrievalService.RetrievalDiagnostics(List.of(fragDoc), List.of(fragDoc), Map.of(),
                    QueryIntent.METHOD, AblationArm.A9.getStrategy(), "heuristic", 10, 5, 5);
            var obs = QueryObservation.measure(evaluator, q, diag, List.of(fragDoc),
                    new PromptContextResult("body", List.of(), List.of(fragDoc)), 2, trace);
            assertEquals(1.0, obs.preHydrationGraphRecall());
            assertEquals(1.0, obs.postHydrationGraphRecall());
        }
    }
}
