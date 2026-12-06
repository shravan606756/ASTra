package com.shravan.jcode_intelligence.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.JavaParser;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.shravan.jcode_intelligence.parser.*;
import com.shravan.jcode_intelligence.service.*;
import com.shravan.jcode_intelligence.service.impl.RepositoryManagementServiceImpl;
import com.shravan.jcode_intelligence.service.impl.RetrievalServiceImpl;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CodeGraphResolutionAndFallbackTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Resolves overloads, interface dispatch fan-out, inheritance overrides, static calls, chains, var, and excludes external/ambiguous non-matches")
    void testAstResolutionConstructsAndNonMatches() throws IOException {
        Path projectRoot = tempDir.resolve("graph-fixture");
        Path pkgDir = projectRoot.resolve("src/main/java/com/acme/demo");
        Files.createDirectories(pkgDir);

        Files.writeString(pkgDir.resolve("Processor.java"), """
                package com.acme.demo;

                public interface Processor {
                    String handle(String input);
                    String handle(Integer code);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("FastProcessor.java"), """
                package com.acme.demo;

                public class FastProcessor implements Processor {
                    @Override
                    public String handle(String input) {
                        return "fast:" + input;
                    }

                    @Override
                    public String handle(Integer code) {
                        return "fast-int:" + code;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("SafeProcessor.java"), """
                package com.acme.demo;

                public class SafeProcessor implements Processor {
                    @Override
                    public String handle(String input) {
                        return "safe:" + input;
                    }

                    @Override
                    public String handle(Integer code) {
                        return "safe-int:" + code;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("BaseWorker.java"), """
                package com.acme.demo;

                public class BaseWorker {
                    public String work(String key) {
                        return inheritedHelper(key);
                    }

                    public String inheritedHelper(String key) {
                        return key.trim();
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("ChildWorker.java"), """
                package com.acme.demo;

                public class ChildWorker extends BaseWorker {
                    @Override
                    public String work(String key) {
                        return super.work(key) + ":" + inheritedHelper(key);
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("ChainFactory.java"), """
                package com.acme.demo;

                public class ChainFactory {
                    public static ChainFactory create() {
                        return new ChainFactory();
                    }

                    public ChainFactory withTag(String tag) {
                        return this;
                    }

                    public String build() {
                        return "done";
                    }

                    public static String println(String s) {
                        return s;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkgDir.resolve("CallerService.java"), """
                package com.acme.demo;

                import java.util.List;
                import java.util.function.Function;
                import java.util.function.Supplier;

                public class CallerService {
                    private final Processor processor = new FastProcessor();

                    public void executeAll() {
                        // Interface dispatch + fan-out to FastProcessor.handle(String) & SafeProcessor.handle(String), NOT handle(Integer)
                        processor.handle("abc");

                        // Overload precision
                        processor.handle(42);

                        // Static call + chain
                        String built = ChainFactory.create().withTag("v1").build();

                        // Local var inference + inheritance/override dispatch
                        var worker = new ChildWorker();
                        worker.work(built);

                        var baseRef = new BaseWorker();
                        baseRef.work("x");

                        // Local var via factory call + for-each var
                        var items = List.of(new FastProcessor(), new SafeProcessor());
                        for (var item : items) {
                            item.handle("loop");
                        }

                        // External calls sharing simple names (List.of, System.out.println) must NEVER link to ChainFactory.println
                        System.out.println(List.of("ext").size());

                        // Valid unambiguous method ref + constructor method ref (Widget::new style)
                        Function<String, String> staticRef = ChainFactory::println;
                        staticRef.apply("ok");
                        Supplier<ChildWorker> ctorRef = ChildWorker::new;
                        ctorRef.get();
                    }

                    public void brokenOrAmbiguous(Object unresolvable) {
                        // Unresolved receiver invoking an internal method name must produce no false edge
                        ((com.external.MissingProcessor) unresolvable).handle("unresolved");
                        // External call
                        String.valueOf(unresolvable);
                    }
                }
                """, StandardCharsets.UTF_8);

        ChunkingConfig chunkingConfig = new ChunkingConfig();
        MetadataExtractor metadataExtractor = new MetadataExtractor();
        CharBasedBudgetEstimator budgetEstimator = new CharBasedBudgetEstimator(chunkingConfig);
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder(budgetEstimator);
        MethodFragmenter fragmenter = new MethodFragmenter(metadataExtractor, budgetEstimator);
        ChunkGenerator chunkGenerator = new ChunkGenerator(metadataExtractor, summaryBuilder, fragmenter, budgetEstimator);
        AstVisitor visitor = new AstVisitor(chunkGenerator);
        JavaParser javaParser = new JavaParserConfig().javaParser();
        JavaProjectParser projectParser = new JavaProjectParser(javaParser, visitor);
        PackageSummaryGenerator pkgGen = new PackageSummaryGenerator();
        DocumentConverter converter = new DocumentConverter();

        List<Path> files = new JavaSourceDiscovery().discover(projectRoot);
        List<CodeChunk> chunks = new ArrayList<>(projectParser.parse(projectRoot, files));
        chunks.addAll(pkgGen.generatePackageSummaries(chunks));
        chunks.forEach(c -> c.setRepositoryId("fixture-repo"));
        List<Document> docs = converter.convert(chunks);

        CodeGraphExtractor graphExtractor = new CodeGraphExtractor(metadataExtractor);
        String genId = "gen-1";
        List<GraphNodeRecord> nodes = graphExtractor.toGraphNodes("fixture-repo", genId, docs);
        CodeGraphExtractor.ExtractionContext ctx = graphExtractor.createContext(projectRoot, files, "fixture-repo", genId);
        List<CodeGraphExtractor.FileObservations> observations = new ArrayList<>();
        for (Path f : files) {
            observations.add(graphExtractor.extractFromFile(ctx, f));
        }
        List<GraphEdgeRecord> edges = graphExtractor.resolveEdges("fixture-repo", genId, nodes, observations);

        // Verify caller edges from CallerService.executeAll()
        String executeAllChunk = "com.acme.demo.CallerService::CLASS::METHOD::executeAll()";
        List<GraphEdgeRecord> executeEdges = edges.stream()
                .filter(e -> executeAllChunk.equals(e.sourceChunkId()))
                .toList();

        // 1. Overloads & Interface dispatch + fan-out grouped strictly by (callLine, callColumn) per invocation site
        List<String> callerLines = Files.readAllLines(pkgDir.resolve("CallerService.java"), StandardCharsets.UTF_8);
        int stringHandleLine = findLineNumberContaining(callerLines, "processor.handle(\"abc\")");
        int intHandleLine = findLineNumberContaining(callerLines, "processor.handle(42)");
        int unresolvedHandleLine = findLineNumberContaining(callerLines, "MissingProcessor) unresolvable).handle(");

        Map<String, Set<String>> handleTargetsBySite = executeEdges.stream()
                .filter(e -> e.edgeKind() == GraphEdgeKind.INTERFACE_DISPATCH
                        && (e.callLine() == stringHandleLine || e.callLine() == intHandleLine))
                .collect(Collectors.groupingBy(
                        e -> e.callLine() + ":" + e.callColumn(),
                        Collectors.mapping(GraphEdgeRecord::targetChunkId, Collectors.toSet())));

        assertEquals(2, handleTargetsBySite.size(),
                "Expected two distinct call sites for processor.handle(String) and processor.handle(Integer)");

        Set<String> stringSiteTargets = handleTargetsBySite.entrySet().stream()
                .filter(en -> en.getKey().startsWith(stringHandleLine + ":"))
                .map(Map.Entry::getValue)
                .findFirst().orElseThrow();
        assertEquals(Set.of(
                "com.acme.demo.Processor::INTERFACE::METHOD::handle(java.lang.String)",
                "com.acme.demo.FastProcessor::CLASS::METHOD::handle(java.lang.String)",
                "com.acme.demo.SafeProcessor::CLASS::METHOD::handle(java.lang.String)"
        ), stringSiteTargets);

        Set<String> intSiteTargets = handleTargetsBySite.entrySet().stream()
                .filter(en -> en.getKey().startsWith(intHandleLine + ":"))
                .map(Map.Entry::getValue)
                .findFirst().orElseThrow();
        assertEquals(Set.of(
                "com.acme.demo.Processor::INTERFACE::METHOD::handle(java.lang.Integer)",
                "com.acme.demo.FastProcessor::CLASS::METHOD::handle(java.lang.Integer)",
                "com.acme.demo.SafeProcessor::CLASS::METHOD::handle(java.lang.Integer)"
        ), intSiteTargets);

        // Unresolved receiver calling internal method name 'handle' must emit NO edge at its call line
        String brokenChunk = "com.acme.demo.CallerService::CLASS::METHOD::brokenOrAmbiguous(java.lang.Object)";
        assertTrue(edges.stream().noneMatch(e ->
                (brokenChunk.equals(e.sourceChunkId()) || e.callLine() == unresolvedHandleLine)
                        && e.filePath().endsWith("CallerService.java")
                        && e.callLine() == unresolvedHandleLine),
                "Unresolved receiver invocation in brokenOrAmbiguous must produce no edge");

        // 2. Static call + chains
        assertEdgePresent(executeEdges, "com.acme.demo.ChainFactory::CLASS::METHOD::create()", GraphEdgeKind.STATIC_CALL);
        assertEdgePresent(executeEdges, "com.acme.demo.ChainFactory::CLASS::METHOD::withTag(java.lang.String)", GraphEdgeKind.CALLS);
        assertEdgePresent(executeEdges, "com.acme.demo.ChainFactory::CLASS::METHOD::build()", GraphEdgeKind.CALLS);
        assertTrue(executeEdges.stream().anyMatch(e ->
                "com.acme.demo.ChainFactory::CLASS::METHOD::withTag(java.lang.String)".equals(e.targetChunkId())
                        && "CHAIN".equals(e.resolutionMode())), "Chained call must be tagged with CHAIN mode");

        // 3. Constructor (implicit zero-arg maps to type node) + var inference (both new and for-each var!)
        assertEdgePresent(executeEdges, "com.acme.demo.ChildWorker::CLASS", GraphEdgeKind.CONSTRUCTOR_CALL);
        assertEdgePresent(executeEdges, "com.acme.demo.ChildWorker::CLASS::METHOD::work(java.lang.String)", GraphEdgeKind.CALLS);
        assertTrue(executeEdges.stream().anyMatch(e ->
                "com.acme.demo.ChildWorker::CLASS::METHOD::work(java.lang.String)".equals(e.targetChunkId())
                        && "VAR".equals(e.resolutionMode())), "var-typed receiver call must resolve and record VAR mode");
        assertEdgePresent(executeEdges, "com.acme.demo.BaseWorker::CLASS::METHOD::work(java.lang.String)", GraphEdgeKind.CALLS);

        // 4. Inheritance & overrides
        String childWorkChunk = "com.acme.demo.ChildWorker::CLASS::METHOD::work(java.lang.String)";
        String baseWorkChunk = "com.acme.demo.BaseWorker::CLASS::METHOD::work(java.lang.String)";
        assertTrue(edges.stream().anyMatch(e ->
                "com.acme.demo.ChildWorker::CLASS".equals(e.sourceChunkId())
                        && "com.acme.demo.BaseWorker::CLASS".equals(e.targetChunkId())
                        && e.edgeKind() == GraphEdgeKind.EXTENDS));
        assertTrue(edges.stream().anyMatch(e ->
                "com.acme.demo.FastProcessor::CLASS".equals(e.sourceChunkId())
                        && "com.acme.demo.Processor::INTERFACE".equals(e.targetChunkId())
                        && e.edgeKind() == GraphEdgeKind.IMPLEMENTS));
        assertTrue(edges.stream().anyMatch(e ->
                childWorkChunk.equals(e.sourceChunkId())
                        && baseWorkChunk.equals(e.targetChunkId())
                        && e.edgeKind() == GraphEdgeKind.OVERRIDES));
        // Inside ChildWorker.work(): super.work(key) -> BaseWorker.work, NOT ChildWorker.work, plus inheritedHelper -> BaseWorker.inheritedHelper
        assertTrue(edges.stream().anyMatch(e ->
                childWorkChunk.equals(e.sourceChunkId())
                        && baseWorkChunk.equals(e.targetChunkId())
                        && e.edgeKind() == GraphEdgeKind.CALLS
                        && "SUPER_CALL".equals(e.resolutionMode())));
        assertTrue(edges.stream().noneMatch(e ->
                childWorkChunk.equals(e.sourceChunkId())
                        && childWorkChunk.equals(e.targetChunkId())
                        && e.edgeKind() == GraphEdgeKind.CALLS), "super.work() must not self-loop back to ChildWorker.work()");
        assertTrue(edges.stream().anyMatch(e ->
                childWorkChunk.equals(e.sourceChunkId())
                        && "com.acme.demo.BaseWorker::CLASS::METHOD::inheritedHelper(java.lang.String)".equals(e.targetChunkId())
                        && e.edgeKind() == GraphEdgeKind.CALLS));

        // 5. Method reference (static + constructor reference ChildWorker::new)
        assertEdgePresent(executeEdges, "com.acme.demo.ChainFactory::CLASS::METHOD::println(java.lang.String)", GraphEdgeKind.METHOD_REF);
        assertEdgePresent(executeEdges, "com.acme.demo.ChildWorker::CLASS", GraphEdgeKind.METHOD_REF);
        // Ensure System.out.println did NOT create a CALLS edge to ChainFactory.println
        assertFalse(executeEdges.stream().anyMatch(e ->
                "com.acme.demo.ChainFactory::CLASS::METHOD::println(java.lang.String)".equals(e.targetChunkId())
                        && e.edgeKind() == GraphEdgeKind.CALLS),
                "External System.out.println must not false-match ChainFactory.println");
    }

    @Test
    @DisplayName("Falls back cleanly to existing retrieval path and records why when graph generation is incoherent")
    void testIncoherentGraphFallbackPreservesExistingRetrievalAndRecordsReason() {
        CodeGraphStore graphStore = mock(CodeGraphStore.class);
        LuceneGenerationStore luceneStore = mock(LuceneGenerationStore.class);
        when(luceneStore.isGenerationReady("repo-incoherent")).thenReturn(true);
        when(luceneStore.getCurrentGeneration("repo-incoherent")).thenReturn(Optional.of("gen-2"));
        when(graphStore.assessCoherence("repo-incoherent", "gen-2"))
                .thenReturn(GraphCoherenceResult.incoherent(null, "gen-2", "AST graph stage failed with StackOverflowError"));

        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);

        VectorStore vectorStore = mock(VectorStore.class);
        Document existingDoc = new Document("uuid-1", "public void findOrder() {}", Map.of(
                "repositoryId", "repo-incoherent",
                "type", "METHOD",
                "elementName", "findOrder",
                "chunkId", "com.acme.OrderService::METHOD::findOrder()",
                "generationId", "gen-2"
        ));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(existingDoc));
        when(luceneStore.search(eq("repo-incoherent"), anyString(), anyInt())).thenReturn(List.of(existingDoc));

        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RetrievalConfig retrievalConfig = new RetrievalConfig();
        retrievalConfig.setStrategy(RetrievalStrategy.HYBRID);
        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();

        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                vectorStore, jdbcTemplate, new SymbolExtractor(), intentConfig,
                new ArchitectureContextBuilder(jdbcTemplate), new ObjectMapper(),
                Runnable::run, luceneStore, new com.shravan.jcode_intelligence.sparse.fusion.ReciprocalRankFusion(retrievalConfig),
                retrievalConfig, null, null, null, graphService);

        RetrievalServiceImpl retrievalService = new RetrievalServiceImpl(
                new QueryIntentClassifier(),
                selector,
                new RetrievalReranker(intentConfig),
                new SymbolExtractor(),
                intentConfig,
                retrievalConfig);

        RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                "how does findOrder work", 5, "repo-incoherent", ChatMode.EXPLAIN_METHOD);

        assertEquals(1, diag.documents().size());
        assertEquals("uuid-1", diag.documents().get(0).getId());
        assertEquals("INCOHERENT", diag.graphStatus());
        assertTrue(diag.graphFallbackReason().contains("StackOverflowError"));
        // Existing dense+sparse coherence metadata remains COHERENT
        assertEquals(RetrievalConstants.STATUS_COHERENT,
                diag.documents().get(0).getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS));
        verify(graphStore, never()).traverseGeneration(
                anyString(), anyString(), anyCollection(), anyCollection(), any(), anyBoolean());
    }

    private static int findLineNumberContaining(List<String> lines, String snippet) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(snippet)) {
                return i + 1;
            }
        }
        throw new AssertionError("Line containing '" + snippet + "' not found");
    }

    @Test
    @DisplayName("RepositoryManagementServiceImpl removes graph rows under concurrency removal guard")
    void testRepositoryRemovalDeletesGraphUnderConcurrencyGuard() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);
        CodeGraphService graphService = mock(CodeGraphService.class);
        when(jdbcTemplate.update(anyString(), eq("repo-remove"))).thenReturn(0);
        when(graphService.deleteRepositoryGraph("repo-remove")).thenReturn(5);

        RepositoryManagementServiceImpl mgmt = new RepositoryManagementServiceImpl(
                jdbcTemplate, concurrencyManager, null, null, null, graphService);

        boolean removed = mgmt.removeRepository("repo-remove");
        assertTrue(removed, "Removal must return true when only graph rows existed");

        InOrder order = inOrder(concurrencyManager, graphService);
        order.verify(concurrencyManager).acquireOrThrow("repo-remove");
        order.verify(graphService).deleteRepositoryGraph("repo-remove");
        order.verify(concurrencyManager).release("repo-remove");
    }

    @Test
    @DisplayName("Excluded seed and path neighbors do not consume per-node fanout cap")
    void testFanoutExcludesSeedsBeforeCapping() {
        List<GraphEdgeRecord> fanoutEdges = List.of(
                new GraphEdgeRecord(
                        "repo", "g1", "e-seed", "S", "SEED2", GraphEdgeKind.CALLS,
                        "DIRECT", "cS", "c2", "F.java", 1, 1, "C", "m()", "", 1, 1.0),
                new GraphEdgeRecord(
                        "repo", "g1", "e-keep", "S", "N1", GraphEdgeKind.CALLS,
                        "DIRECT", "cS", "cN1", "F.java", 2, 1, "C", "m()", "", 1, 0.9)
        );
        java.util.Map<String, GraphNodeRecord> nodeMap = new java.util.LinkedHashMap<>();
        nodeMap.put("S", new GraphNodeRecord(
                "repo", "g1", "S", "cS", "cS", null, "CLASS", "p", "S", "S", "S", "S",
                "F.java", 1, 10, null, List.of(), List.of("public")));
        nodeMap.put("SEED2", new GraphNodeRecord(
                "repo", "g1", "SEED2", "c2", "c2", null, "CLASS", "p", "SEED2", "SEED2", "SEED2", "SEED2",
                "F.java", 1, 10, null, List.of(), List.of("public")));
        nodeMap.put("N1", new GraphNodeRecord(
                "repo", "g1", "N1", "cN1", "cN1", null, "CLASS", "p", "N1", "N1", "N1", "N1",
                "F.java", 1, 10, null, List.of(), List.of("public")));
        java.util.Map<String, List<CodeGraphStore.IncidentEdge>> incMap = java.util.Map.of(
                "S", List.of(
                        new CodeGraphStore.IncidentEdge("SEED2", fanoutEdges.get(0)),
                        new CodeGraphStore.IncidentEdge("N1", fanoutEdges.get(1)))
        );
        List<GraphTraversalHit> hits = CodeGraphStore.runBoundedTraversal(
                nodeMap, incMap, java.util.Set.of("S", "SEED2"),
                new GraphTraversalOptions(1, 0.85, 0.1, 2, 1, 10, 10));
        assertEquals(1, hits.size(), "Excluded seed neighbor must not consume fanout=1 slot");
        assertEquals("N1", hits.get(0).nodeId());
    }

    private static void assertEdgePresent(List<GraphEdgeRecord> edges, String targetChunkId, GraphEdgeKind kind) {
        assertTrue(edges.stream().anyMatch(e ->
                        targetChunkId.equals(e.targetChunkId()) && e.edgeKind() == kind),
                () -> "Expected " + kind + " edge to " + targetChunkId + " in " + edges);
    }
}
