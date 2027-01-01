package com.shravan.astra.service.evaluation;

import com.github.javaparser.JavaParser;
import com.shravan.astra.config.ChunkingConfig;
import com.shravan.astra.config.JavaParserConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.converter.DocumentConverter;
import com.shravan.astra.graph.CodeGraphExtractor;
import com.shravan.astra.model.CodeChunk;
import com.shravan.astra.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.astra.model.benchmark.BenchmarkSuite;
import com.shravan.astra.model.benchmark.EvidenceRole;
import com.shravan.astra.model.benchmark.ExpectedEdgeDefinition;
import com.shravan.astra.model.benchmark.ExpectedQueryPlan;
import com.shravan.astra.model.benchmark.RelevantChunkDefinition;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphNodeRecord;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.parser.AstVisitor;
import com.shravan.astra.parser.CharBasedBudgetEstimator;
import com.shravan.astra.parser.ChunkGenerator;
import com.shravan.astra.parser.ClassSummaryBuilder;
import com.shravan.astra.parser.JavaProjectParser;
import com.shravan.astra.parser.MetadataExtractor;
import com.shravan.astra.parser.MethodFragmenter;
import com.shravan.astra.parser.TypeSolverSupport;
import com.shravan.astra.service.retrieval.QueryIntentClassifier;
import com.shravan.astra.service.retrieval.StructuralQueryPlanner;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that the separately versioned {@code astra-control-path-complete-v2} benchmark suite
 * passes strict v2.1 validation, leaves frozen v1 suites independent, aligns {@code expectedPlan}
 * and {@code expectedIntent} with ASTra's live planner, and grounds every judgment, fragment,
 * and expected edge path in real parsed ASTra source files.
 */
class AstraControlPathCompleteSuiteTest {

    @Test
    void loadsAndValidatesSuiteStructureAndCohorts() {
        BenchmarkDatasetProvider provider = new BenchmarkDatasetProvider();
        BenchmarkSuite suite = provider.getSuite("astra-control-path-complete-v2");

        assertEquals("astra-control-path-complete-v2", suite.getSuiteName());
        assertEquals("2.1.0", suite.getVersion());
        assertEquals("astra", suite.getDefaultRepositoryId());
        assertEquals(18, suite.getQueries().size());

        List<BenchmarkQueryDefinition> localization = suite.getQueries().stream()
                .filter(q -> q.getQueryId().startsWith("CTL-LOC-"))
                .toList();
        assertEquals(5, localization.size());
        for (BenchmarkQueryDefinition q : localization) {
            assertTrue(q.getExpectedEdges() == null || q.getExpectedEdges().isEmpty(),
                    q.getQueryId() + " must keep empty expectedEdges");
            assertTrue(StructuralQueryPlanner.isPureDefinitionOrLocation(q.getQuery()),
                    q.getQueryId() + " must classify as PURE_LOCALIZATION");
            QueryIntent intent = QueryIntent.valueOf(q.getExpectedIntent());
            RetrievalConfig graphEnabledConfig = new RetrievalConfig();
            graphEnabledConfig.setGraphEnabled(true);
            RetrievalConfig.EffectiveRetrievalPolicy policy = graphEnabledConfig
                    .resolveEffectivePolicy(StructuralQueryPlanner.plan(q.getQuery(), intent),
                            RetrievalStrategy.HYBRID, 10, 10);
            assertEquals(RetrievalConfig.GraphActivation.OFF, policy.graphActivation(),
                    q.getQueryId() + " localization control must keep GraphActivation.OFF");
        }

        List<BenchmarkQueryDefinition> negatives = suite.getQueries().stream()
                .filter(q -> q.getQueryId().startsWith("CTL-NEG-"))
                .toList();
        assertEquals(2, negatives.size());
        for (BenchmarkQueryDefinition q : negatives) {
            assertTrue(q.getExpectedEdges() == null || q.getExpectedEdges().isEmpty(),
                    q.getQueryId() + " negative control must expect zero edges");
            assertTrue(q.getAlternativeExpectedEdgePaths() == null || q.getAlternativeExpectedEdgePaths().isEmpty(),
                    q.getQueryId() + " negative control must expect zero alternative edge paths");
        }

        assertTrue(suite.getQueries().stream().anyMatch(q ->
                q.getAlternativeExpectedEdgePaths() != null && !q.getAlternativeExpectedEdgePaths().isEmpty()),
                "Cohort must include queries declaring alternativeExpectedEdgePaths");
        assertTrue(suite.getQueries().stream().allMatch(q ->
                q.getRequiredEvidenceGroups() != null && !q.getRequiredEvidenceGroups().isEmpty()
                        && q.getRelevantChunks().stream().anyMatch(c -> c.getRole() == EvidenceRole.ANSWER)),
                "Every v2.1 query must declare requiredEvidenceGroups and at least one ANSWER judgment");

        // Verify CTL-FRAG-LEASE cannot falsely achieve completePathSuccess from entry edge alone
        BenchmarkQueryDefinition fragQuery = suite.getQueries().stream()
                .filter(q -> "CTL-FRAG-LEASE".equals(q.getQueryId()))
                .findFirst().orElseThrow();
        RetrievalEvaluator evaluator = new RetrievalEvaluator();
        List<String> entryOnlyTriplets = List.of(
                "CallSiteIndexStore.inspectRepository -[CALLS]-> CallSiteIndexStore.inspectAndLeaseSearcher#fragment0");
        var entryOnlyScore = evaluator.scoreEvidence(fragQuery, List.of(), entryOnlyTriplets);
        assertFalse(Boolean.TRUE.equals(entryOnlyScore.completePathSuccess()),
                "Entry-only fragment edge must NOT score as complete path success");
        assertEquals(0.0, entryOnlyScore.edgeRecall(), 1e-9);

        List<String> altDownstreamTriplets = List.of(
                "CallSiteIndexStore.inspectAndLeaseSearcher#fragment68 -[CALLS]-> CallSiteIndexStore$SearcherHolder.release",
                "CallSiteIndexStore$SearcherHolder.release -[CALLS]-> CallSiteIndexStore$SearcherHolder.closeResourcesLocked");
        var downstreamScore = evaluator.scoreEvidence(fragQuery, List.of(), altDownstreamTriplets);
        assertTrue(Boolean.TRUE.equals(downstreamScore.completePathSuccess()),
                "Connected downstream fragment alternative path must achieve complete path success");
        assertEquals(1.0, downstreamScore.edgeRecall(), 1e-9);
    }

    @Test
    void expectedPlansAndIntentsMatchLivePlannerAndClassifier() {
        BenchmarkSuite suite = new BenchmarkDatasetProvider().getSuite("astra-control-path-complete-v2");
        QueryIntentClassifier classifier = new QueryIntentClassifier();
        List<String> mismatches = new ArrayList<>();

        for (BenchmarkQueryDefinition q : suite.getQueries()) {
            QueryIntent classified = classifier.classify(q.getQuery());
            if (!classified.name().equals(q.getExpectedIntent())) {
                mismatches.add(q.getQueryId() + " intent mismatch: expected " + q.getExpectedIntent()
                        + " but classifier returned " + classified.name());
            }
            StructuralQueryPlan livePlan = StructuralQueryPlanner.plan(q.getQuery(), classified);
            ExpectedQueryPlan actualPlan = ExpectedQueryPlan.from(livePlan);
            if (!actualPlan.equals(q.getExpectedPlan())) {
                mismatches.add(q.getQueryId() + " plan mismatch: expected=" + q.getExpectedPlan()
                        + " actual=" + actualPlan);
            }
        }
        assertTrue(mismatches.isEmpty(), () -> String.join("\n", mismatches));
    }

    @Test
    void sourceGroundedChunksFragmentsAndEdgesMatchRealASTraCode() throws Exception {
        BenchmarkSuite suite = new BenchmarkDatasetProvider().getSuite("astra-control-path-complete-v2");
        RetrievalEvaluator evaluator = new RetrievalEvaluator();

        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path repoRoot = Files.isDirectory(cwd.resolve("astra/src/main/java")) ? cwd : cwd.getParent();
        Path mainSrcRoot = repoRoot.resolve("astra/src/main/java");

        Set<Path> referencedFiles = new LinkedHashSet<>();
        for (BenchmarkQueryDefinition q : suite.getQueries()) {
            for (RelevantChunkDefinition gt : q.getRelevantChunks()) {
                Path file = repoRoot.resolve(gt.getFilePath()).normalize();
                assertTrue(Files.isRegularFile(file), q.getQueryId() + " references missing file " + gt.getFilePath());
                referencedFiles.add(file);
            }
        }
        List<Path> files = List.copyOf(referencedFiles);

        ChunkingConfig chunkingConfig = new ChunkingConfig();
        MetadataExtractor extractorMetadata = new MetadataExtractor();
        CharBasedBudgetEstimator budgetEstimator = new CharBasedBudgetEstimator(chunkingConfig);
        JavaProjectParser projectParser = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(extractorMetadata,
                        new ClassSummaryBuilder(budgetEstimator),
                        new MethodFragmenter(extractorMetadata, budgetEstimator),
                        budgetEstimator)));

        List<CodeChunk> chunks = projectParser.parse(repoRoot, files);
        chunks.forEach(c -> c.setRepositoryId("astra"));
        List<Document> docs = new DocumentConverter().convert(chunks);

        Map<String, List<Document>> docsByPath = new LinkedHashMap<>();
        for (Document doc : docs) {
            String path = String.valueOf(doc.getMetadata().get("filePath")).replace('\\', '/');
            docsByPath.computeIfAbsent(path, ignored -> new ArrayList<>()).add(doc);
        }

        // Verify every annotated judgment matches an actual parsed ASTra document and exact canonical span
        List<String> chunkFailures = new ArrayList<>();
        for (BenchmarkQueryDefinition q : suite.getQueries()) {
            for (RelevantChunkDefinition gt : q.getRelevantChunks()) {
                List<Document> candidates = docsByPath.getOrDefault(gt.getFilePath().replace('\\', '/'), List.of());
                boolean matched = candidates.stream().anyMatch(doc ->
                        evaluator.matches(doc, gt)
                                && String.valueOf(gt.getStartLine()).equals(String.valueOf(doc.getMetadata().get("startLine")))
                                && String.valueOf(gt.getEndLine()).equals(String.valueOf(doc.getMetadata().get("endLine"))));
                if (!matched) {
                    List<String> actualDocs = candidates.stream()
                            .filter(d -> gt.getSymbol().equals(String.valueOf(d.getMetadata().get("elementName")))
                                    || String.valueOf(d.getMetadata().get("elementName")).startsWith(gt.getSymbol() + "#fragment"))
                            .map(d -> "type=" + d.getMetadata().get("type")
                                    + " chunkId=" + d.getMetadata().get("chunkId")
                                    + " ik=" + d.getMetadata().get("identityKey")
                                    + " [" + d.getMetadata().get("startLine") + "-" + d.getMetadata().get("endLine") + "]")
                            .toList();
                    chunkFailures.add(q.getQueryId() + " missing " + gt.getOwner() + "#" + gt.getSymbol()
                            + " " + gt.getChunkType() + " sig=" + gt.getSignature()
                            + " [" + gt.getStartLine() + "-" + gt.getEndLine() + "] actualCandidates=" + actualDocs);
                }
            }
        }
        assertTrue(chunkFailures.isEmpty(), () -> String.join("\n", chunkFailures));

        // Verify fragmented target CallSiteIndexStore.inspectAndLeaseSearcher actually splits into multiple METHOD_FRAGMENTs
        long fragmentCount = docs.stream()
                .filter(d -> "METHOD_FRAGMENT".equals(String.valueOf(d.getMetadata().get("type"))))
                .filter(d -> String.valueOf(d.getMetadata().get("chunkId")).contains("CallSiteIndexStore::"))
                .filter(d -> String.valueOf(d.getMetadata().get("elementName")).startsWith("inspectAndLeaseSearcher#fragment"))
                .count();
        assertTrue(fragmentCount >= 10, "Expected CallSiteIndexStore.inspectAndLeaseSearcher to fragment under default config, got " + fragmentCount);

        // Extract real edges across the referenced ASTra source files and verify every expected edge path
        CodeGraphExtractor graphExtractor = new CodeGraphExtractor(extractorMetadata);
        List<GraphNodeRecord> nodes = graphExtractor.toGraphNodes("astra", "v2-control", docs);
        Map<String, GraphNodeRecord> nodesById = new LinkedHashMap<>();
        for (GraphNodeRecord n : nodes) {
            nodesById.put(n.nodeId(), n);
        }

        var solver = TypeSolverSupport.createTypeSolver(TypeSolverSupport.inferSourceRoots(mainSrcRoot, files));
        JavaParser typedParser = TypeSolverSupport.createJavaParser(solver);
        var ctx = graphExtractor.createContextWithParser(repoRoot, solver, typedParser, "astra", "v2-control");
        List<CodeGraphExtractor.FileObservations> observations = new ArrayList<>();
        for (Path f : files) {
            var parsed = typedParser.parse(f);
            assertTrue(parsed.isSuccessful(), "Failed to parse with TypeSolver: " + f);
            observations.add(graphExtractor.extractFromCompilationUnit(ctx, f, parsed.getResult().orElseThrow()));
        }
        List<GraphEdgeRecord> edges = graphExtractor.resolveEdges("astra", "v2-control", nodes, observations);

        List<String> renderedTriplets = new ArrayList<>();
        for (GraphEdgeRecord edge : edges) {
            renderedTriplets.add(formatTripletLikeStore(edge, nodesById));
        }

        List<String> edgeFailures = new ArrayList<>();
        for (BenchmarkQueryDefinition q : suite.getQueries()) {
            List<ExpectedEdgeDefinition> primary = q.getExpectedEdges();
            if (primary != null) {
                for (ExpectedEdgeDefinition expectedEdge : primary) {
                    if (renderedTriplets.stream().noneMatch(expectedEdge::matchesTriplet)) {
                        edgeFailures.add(q.getQueryId() + " missing primary edge: " + expectedEdge);
                    }
                }
            }
            List<List<ExpectedEdgeDefinition>> altPaths = q.getAlternativeExpectedEdgePaths();
            if (altPaths != null) {
                for (List<ExpectedEdgeDefinition> altPath : altPaths) {
                    for (ExpectedEdgeDefinition expectedEdge : altPath) {
                        if (renderedTriplets.stream().noneMatch(expectedEdge::matchesTriplet)) {
                            edgeFailures.add(q.getQueryId() + " missing alt edge: " + expectedEdge);
                        }
                    }
                }
            }
        }
        assertTrue(edgeFailures.isEmpty(), () -> String.join("\n", edgeFailures));

        // Verify negative controls genuinely have zero connecting edges in ASTra's code graph
        boolean citationToLuceneEdge = edges.stream().anyMatch(e -> {
            GraphNodeRecord src = nodesById.get(e.sourceNodeId());
            GraphNodeRecord tgt = nodesById.get(e.targetNodeId());
            return src != null && tgt != null
                    && "CitationParser".equals(src.className())
                    && "LuceneDocumentMapper".equals(tgt.className());
        });
        assertFalse(citationToLuceneEdge, "CTL-NEG-UNRELATED must have zero real edges from CitationParser to LuceneDocumentMapper");

        boolean callTargetSubclasses = edges.stream().anyMatch(e -> {
            GraphNodeRecord tgt = nodesById.get(e.targetNodeId());
            return tgt != null && "CallTargetParser".equals(tgt.className())
                    && (e.edgeKind() == GraphEdgeKind.EXTENDS || e.edgeKind() == GraphEdgeKind.IMPLEMENTS);
        });
        assertFalse(callTargetSubclasses, "CTL-NEG-FINAL must have zero subclasses/implementations extending CallTargetParser");
    }

    private static String formatTripletLikeStore(GraphEdgeRecord edge, Map<String, GraphNodeRecord> nodesById) {
        GraphNodeRecord src = nodesById.get(edge.sourceNodeId());
        GraphNodeRecord tgt = nodesById.get(edge.targetNodeId());
        String srcLabel = nodeLabel(src, edge.sourceChunkId(), edge.sourceNodeId());
        String tgtLabel = nodeLabel(tgt, edge.targetChunkId(), edge.targetNodeId());
        return srcLabel + " -[" + edge.edgeKind().name() + "]-> " + tgtLabel;
    }

    private static String nodeLabel(GraphNodeRecord node, String fallbackChunkId, String fallbackNodeId) {
        if (node != null) {
            String cls = node.className();
            String elem = node.elementName();
            if (cls != null && !cls.isBlank() && elem != null && !elem.isBlank()) {
                int dollar = cls.lastIndexOf('$');
                String trailing = dollar >= 0 ? cls.substring(dollar + 1) : cls;
                if (!cls.equals(elem) && !trailing.equals(elem)) {
                    return cls.trim() + "." + elem.trim();
                }
                return cls.trim();
            }
            if (cls != null && !cls.isBlank()) {
                return cls.trim();
            }
            if (elem != null && !elem.isBlank()) {
                return elem.trim();
            }
        }
        return fallbackChunkId != null && !fallbackChunkId.isBlank() ? fallbackChunkId : fallbackNodeId;
    }
}
