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

    @Test
    @DisplayName("Rejects cross-package package-private overrides, restricts fan-out to receiver subtypes, links generic overrides, and uses Pareto hop bounds")
    void testVisibilityReceiverGenericOverridesAndParetoTraversal(@TempDir Path tmp) throws Exception {
        Path root = tmp.resolve("graph-edge-rules");
        writeJava(root, "src/main/java/p1/Base.java", """
                package p1;
                public class Base {
                    void pkgMethod() {}
                    public void run() {}
                }
                """);
        writeJava(root, "src/main/java/p1/SubA.java", """
                package p1;
                public class SubA extends Base {
                    void pkgMethod() {}
                    @Override public void run() {}
                }
                """);
        writeJava(root, "src/main/java/p2/SubB.java", """
                package p2;
                import p1.Base;
                public class SubB extends Base {
                    void pkgMethod() {}
                    @Override public void run() {}
                }
                """);
        writeJava(root, "src/main/java/p1/Handler.java", """
                package p1;
                public interface Handler<T> {
                    void handle(T value);
                }
                """);
        writeJava(root, "src/main/java/p1/StringHandler.java", """
                package p1;
                public class StringHandler implements Handler<String> {
                    @Override public void handle(String value) {}
                }
                """);
        writeJava(root, "src/main/java/p1/Client.java", """
                package p1;
                public class Client {
                    public void invokeNarrow(SubA a, Base b, Handler<String> h) {
                        a.run();
                        b.run();
                        h.handle("x");
                    }
                }
                """);

        MetadataExtractor me = new MetadataExtractor();
        var estimator = new CharBasedBudgetEstimator(new ChunkingConfig());
        ChunkGenerator cg = new ChunkGenerator(me, new ClassSummaryBuilder(), new MethodFragmenter(me, estimator), estimator);
        JavaProjectParser jpp = new JavaProjectParser(new JavaParserConfig().javaParser(), new AstVisitor(cg));
        List<Path> files = new JavaSourceDiscovery().discover(root);
        List<CodeChunk> chunks = jpp.parse(root, files);
        chunks.forEach(c -> c.setRepositoryId("r"));
        List<Document> docs = new DocumentConverter().convert(chunks);

        CodeGraphExtractor extractor = new CodeGraphExtractor(me);
        List<GraphNodeRecord> nodes = extractor.toGraphNodes("r", "g1", docs);
        List<CodeGraphExtractor.FileObservations> obs = extractor.extractObservationsAll(root, files, "r", "g1");
        List<GraphEdgeRecord> edges = extractor.resolveEdges("r", "g1", nodes, obs);

        // 1. Package-private cross-package override rejected, same-package accepted
        assertTrue(edges.stream().anyMatch(e -> e.edgeKind() == GraphEdgeKind.OVERRIDES
                && "p1.SubA::CLASS::METHOD::pkgMethod()".equals(e.sourceChunkId())),
                () -> "Expected same-package OVERRIDES edge from SubA.pkgMethod in " + edges);
        assertFalse(edges.stream().anyMatch(e -> e.edgeKind() == GraphEdgeKind.OVERRIDES
                && "p2.SubB::CLASS::METHOD::pkgMethod()".equals(e.sourceChunkId())
                && "p1.Base::CLASS::METHOD::pkgMethod()".equals(e.targetChunkId())));

        // 2. Receiver SubA a.run() must NOT fan out to sibling p2.SubB.run(); Base b.run() DOES include p2.SubB.run()
        assertFalse(edges.stream().anyMatch(e -> e.callLine() == 4
                && "p2.SubB::CLASS::METHOD::run()".equals(e.targetChunkId())),
                () -> "SubA-typed receiver must not fan out to sibling SubB in " + edges);
        assertTrue(edges.stream().anyMatch(e -> e.callLine() == 5
                && "p2.SubB::CLASS::METHOD::run()".equals(e.targetChunkId())),
                () -> "Base-typed receiver must include B.run() fan-out in " + edges);

        // 3. Generic substitution links StringHandler.handle(String) -> Handler<T>.handle(Object)
        assertTrue(edges.stream().anyMatch(e -> e.edgeKind() == GraphEdgeKind.OVERRIDES
                && "p1.StringHandler::CLASS::METHOD::handle(java.lang.String)".equals(e.sourceChunkId())
                && "p1.Handler::INTERFACE::METHOD::handle(java.lang.Object)".equals(e.targetChunkId())),
                () -> "Expected generic OVERRIDES edge StringHandler.handle -> Handler.handle in " + edges);

        // 4. Pareto traversal: higher-score 2-hop path at B must NOT suppress lower-score 1-hop path at B that reaches C at hop 2
        java.util.Map<String, GraphNodeRecord> nodeMap = new java.util.LinkedHashMap<>();
        for (String id : List.of("A1", "A2", "B", "C")) {
            nodeMap.put(id, new GraphNodeRecord(
                    "r", "g1", id, id, id, null, "CLASS", "p", id, id, id, id, "F.java", 1, 5, null, List.of(), List.of("public")));
        }
        var eA1B = new GraphEdgeRecord("r", "g1", "e1", "A1", "B", GraphEdgeKind.CALLS, "DIRECT", "A1", "B", "F.java", 1, 1, "B", "m()", "", 1, 0.5);
        var eA2H = new GraphEdgeRecord("r", "g1", "e2", "A2", "X", GraphEdgeKind.CALLS, "DIRECT", "A2", "X", "F.java", 2, 1, "X", "m()", "", 1, 1.0);
        nodeMap.put("X", new GraphNodeRecord("r", "g1", "X", "X", "X", null, "CLASS", "p", "X", "X", "X", "X", "F.java", 1, 5, null, List.of(), List.of("public")));
        var eXB = new GraphEdgeRecord("r", "g1", "e3", "X", "B", GraphEdgeKind.CALLS, "DIRECT", "X", "B", "F.java", 3, 1, "B", "m()", "", 1, 1.0);
        var eBC = new GraphEdgeRecord("r", "g1", "e4", "B", "C", GraphEdgeKind.CALLS, "DIRECT", "B", "C", "F.java", 4, 1, "C", "m()", "", 1, 0.9);
        java.util.Map<String, List<CodeGraphStore.IncidentEdge>> inc = java.util.Map.of(
                "A1", List.of(new CodeGraphStore.IncidentEdge("B", eA1B)),
                "A2", List.of(new CodeGraphStore.IncidentEdge("X", eA2H)),
                "X", List.of(new CodeGraphStore.IncidentEdge("B", eXB)),
                "B", List.of(new CodeGraphStore.IncidentEdge("C", eBC))
        );
        List<GraphTraversalHit> paretoHits = CodeGraphStore.runBoundedTraversal(
                nodeMap, inc, java.util.Set.of("A1", "A2"),
                new GraphTraversalOptions(2, 0.9, 0.1, 2, 10, 20, 20));
        assertTrue(paretoHits.stream().anyMatch(h -> "C".equals(h.nodeId())),
                "Lower-score 1-hop path A1->B must still expand to C even when A2->X->B arrived at B with higher score at hop 2");
    }

    @Test
    @DisplayName("CodeGraphService enforces streaming budget, degrades on unreadable CURRENT pointer or live swap, and keeps incoherence marker best-effort")
    void testCodeGraphServiceGuardsAndBestEffortMarkers(@TempDir Path tmp) throws Exception {
        RetrievalConfig retCfg = new RetrievalConfig();
        retCfg.setSparseEnabled(true);
        retCfg.setGraphEnabled(true);
        retCfg.setIndexDir(tmp.resolve("sparse-corrupt").toString());
        var lucene = new com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore(
                retCfg,
                new com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper(),
                new com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder(retCfg));

        Path repoDir = tmp.resolve("sparse-corrupt").resolve("repo-corrupt");
        java.nio.file.Files.createDirectories(repoDir);
        java.nio.file.Files.writeString(repoDir.resolve("CURRENT"), "missing-gen-dir\n");

        CodeGraphStore store = mock(CodeGraphStore.class);
        when(store.beginStaging(anyString(), anyString(), anyString(), any(), any())).thenAnswer(inv ->
                new GraphStagingSession(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                        inv.getArgument(3), inv.getArgument(4), 1L));
        doThrow(new RuntimeException("DB write denied")).when(store)
                .recordIncoherentGeneration(anyString(), anyString(), any(), any(), any(), anyString(), org.mockito.ArgumentMatchers.anyLong());

        CodeGraphService svc = new CodeGraphService(new CodeGraphExtractor(), store, lucene, retCfg);

        // 1. Existing unreadable CURRENT pointer when sparse enabled -> degraded INCOHERENT (not null fallback)
        CodeGraphService.GraphRetrievalOutcome corruptOutcome = svc.expandConnectedNodes(
                "repo-corrupt", List.of("n1"), List.of(), GraphTraversalOptions.defaults());
        assertFalse(corruptOutcome.isUsable());
        assertEquals("INCOHERENT", corruptOutcome.coherence().status());

        // 2. Post-traversal swap detected -> hits discarded cleanly
        when(store.assessCoherence("repo-swap", null))
                .thenReturn(GraphCoherenceResult.coherent("gen-1", "gen-1"))
                .thenReturn(GraphCoherenceResult.coherent("gen-2", "gen-2"));
        when(store.traverseGeneration(anyString(), anyString(), anyCollection(), anyCollection(), any(), anyBoolean()))
                .thenReturn(List.of(new GraphTraversalHit("h1", 0.9, 1, null, List.of())));
        CodeGraphService.GraphRetrievalOutcome swapOutcome = svc.expandConnectedNodes(
                "repo-swap", List.of("s1"), List.of(), GraphTraversalOptions.defaults());
        assertFalse(swapOutcome.isUsable());
        assertEquals("GENERATION_MISMATCH", swapOutcome.coherence().status());
        assertTrue(swapOutcome.hits().isEmpty());

        // 3. Streaming memory budget overflow degrades & clears buffers, and recordIncoherentGeneration failure is best-effort
        svc.setMaxStreamingNodes(1);
        CodeGraphService.StreamingGraphSession sess = svc.startStreamingSession(
                "repo-mem", "g-mem", "j-mem", null, null, tmp, List.of());
        svc.stageStreamingDocumentsSlice(sess, List.of(
                new Document("11111111-1111-1111-1111-111111111111", "a", Map.of("chunkId", "A")),
                new Document("22222222-2222-2222-2222-222222222222", "b", Map.of("chunkId", "B"))));
        assertFalse(sess.isCoherentSoFar(), "Exceeding streaming budget must degrade session");
        assertDoesNotThrow(() -> svc.completeStreamingPublication(sess),
                "Incoherence marker DB failure must not fail completion");

        lucene.close();
    }

    private static void writeJava(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Files.writeString(file, content, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void assertEdgePresent(List<GraphEdgeRecord> edges, String targetChunkId, GraphEdgeKind kind) {
        assertTrue(edges.stream().anyMatch(e ->
                        targetChunkId.equals(e.targetChunkId()) && e.edgeKind() == kind),
                () -> "Expected " + kind + " edge to " + targetChunkId + " in " + edges);
    }
}
