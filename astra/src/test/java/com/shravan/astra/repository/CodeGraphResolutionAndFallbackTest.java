package com.shravan.astra.repository;

import com.shravan.astra.graph.CodeGraphExtractor;
import com.shravan.astra.graph.CodeGraphService;
import com.shravan.astra.graph.GraphStagingSession;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphCoherenceResult;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphGenerationRecord;
import com.shravan.astra.model.graph.GraphGenerationStatus;
import com.shravan.astra.model.graph.GraphNodeRecord;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.model.graph.WeightedGraphSeed;
import com.shravan.astra.service.architecture.ArchitectureContextBuilder;
import com.shravan.astra.service.indexing.RepositoryConcurrencyManager;
import com.shravan.astra.service.retrieval.QueryIntentClassifier;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import com.shravan.astra.service.retrieval.RetrievalReranker;
import com.shravan.astra.service.retrieval.RetrievalStrategySelector;
import com.shravan.astra.service.retrieval.SymbolExtractor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.JavaParser;
import com.shravan.astra.config.ChunkingConfig;
import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.JavaParserConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.converter.DocumentConverter;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.model.CodeChunk;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.parser.*;
import com.shravan.astra.service.*;
import com.shravan.astra.service.impl.RepositoryManagementServiceImpl;
import com.shravan.astra.service.impl.RetrievalServiceImpl;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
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
        retrievalConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();

        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                vectorStore, jdbcTemplate, new SymbolExtractor(), intentConfig,
                new ArchitectureContextBuilder(jdbcTemplate), new ObjectMapper(),
                Runnable::run, luceneStore, new com.shravan.astra.sparse.fusion.ReciprocalRankFusion(retrievalConfig),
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
        var lucene = new com.shravan.astra.sparse.store.LuceneGenerationStore(
                retCfg,
                new com.shravan.astra.sparse.mapper.LuceneDocumentMapper(),
                new com.shravan.astra.sparse.query.LuceneQueryBuilder(retCfg));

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

    @Test
    @DisplayName("Disambiguates overloaded constructor refs via Java param applicability & varargs while returning null on ambiguous/incompatible candidates")
    void testOverloadedConstructorReferenceDisambiguation() throws Exception {
        Path repo = tempDir.resolve("repo-ctor-ref");
        writeJava(repo, "com/acme/Holder.java", """
                package com.acme;
                import java.util.function.BiFunction;
                import java.util.function.Function;
                import java.util.function.IntFunction;
                import java.util.function.Supplier;
                public class Holder {
                    public Holder(String s) {}
                    public Holder(Integer i) {}
                    public Holder(String first, int... rest) {}

                    public static Function<String, Holder> byString() { return Holder::new; }
                    public static Function<Integer, Holder> byInteger() { return Holder::new; }
                    public static BiFunction<String, Integer, Holder> byVarargs() { return Holder::new; }
                    public static Supplier<Holder> noMatchingNullary() { return null; }

                    public static class SpecificTargets {
                        public SpecificTargets(Object o) {}
                        public SpecificTargets(String s) {}
                        public SpecificTargets(long l) {}
                        public SpecificTargets(int i) {}

                        public static Function<String, SpecificTargets> stringVsObject() { return SpecificTargets::new; }
                        public static IntFunction<SpecificTargets> intVsLong() { return SpecificTargets::new; }
                    }

                    public static class ArrayTargets {
                        public ArrayTargets(int[] ints) {}
                        public ArrayTargets(String... varargs) {}

                        public static Function<String[], ArrayTargets> arrayOnVarargs() { return ArrayTargets::new; }
                    }
                }
                """);

        ChunkingConfig chunkingConfig = new ChunkingConfig();
        MetadataExtractor meta = new MetadataExtractor();
        CharBasedBudgetEstimator budgetEstimator = new CharBasedBudgetEstimator(chunkingConfig);
        ChunkGenerator chunkGenerator = new ChunkGenerator(
                meta, new ClassSummaryBuilder(budgetEstimator), new MethodFragmenter(meta, budgetEstimator), budgetEstimator);
        JavaProjectParser projectParser = new JavaProjectParser(new JavaParserConfig().javaParser(), new AstVisitor(chunkGenerator));
        List<Path> files = List.of(repo.resolve("com/acme/Holder.java"));
        List<CodeChunk> chunks = projectParser.parse(repo, files);
        chunks.forEach(c -> c.setRepositoryId("repo-ctor-ref"));
        List<Document> docs = new DocumentConverter().convert(chunks);

        CodeGraphExtractor extractor = new CodeGraphExtractor(meta);
        List<GraphNodeRecord> nodes = extractor.toGraphNodes("repo-ctor-ref", "g1", docs);
        CodeGraphExtractor.ExtractionContext ctx = extractor.createContext(repo, files, "repo-ctor-ref", "g1");
        List<CodeGraphExtractor.FileObservations> obs = List.of(extractor.extractFromFile(ctx, files.get(0)));
        List<GraphEdgeRecord> edges = extractor.resolveEdges("repo-ctor-ref", "g1", nodes, obs);

        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.METHOD_REF
                                && e.sourceChunkId().contains("byString")
                                && e.targetChunkId().contains("Holder(java.lang.String)")),
                "Function<String, Holder> must match Holder(String)");
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.METHOD_REF
                                && e.sourceChunkId().contains("byInteger")
                                && e.targetChunkId().contains("Holder(java.lang.Integer)")),
                "Function<Integer, Holder> must match Holder(Integer)");
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.METHOD_REF
                                && e.sourceChunkId().contains("byVarargs")
                                && e.targetChunkId().contains("Holder(java.lang.String,int[])")),
                "BiFunction<String, Integer, Holder> must match Holder(String, int...) varargs");
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.METHOD_REF
                                && e.sourceChunkId().contains("stringVsObject")
                                && e.targetChunkId().contains("SpecificTargets(java.lang.String)")),
                "Function<String, SpecificTargets> must select most specific SpecificTargets(String) over SpecificTargets(Object)");
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.METHOD_REF
                                && e.sourceChunkId().contains("intVsLong")
                                && e.targetChunkId().contains("SpecificTargets(int)")),
                "IntFunction<SpecificTargets> must select most specific SpecificTargets(int) over SpecificTargets(long)");
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.METHOD_REF
                                && e.sourceChunkId().contains("arrayOnVarargs")
                                && e.targetChunkId().contains("ArrayTargets(java.lang.String[])")),
                "Function<String[], ArrayTargets> must match variadic ArrayTargets(String...) in fixed-arity array mode");
    }

    @Test
    @DisplayName("CodeGraphStore propagates table-probe errors, deletes partial schemas, and handles superseded snapshots as UNAVAILABLE")
    void testGraphStoreTableProbeErrorsPartialSchemaAndUnavailableSnapshot() throws Exception {
        JdbcTemplate failingProbeJdbc = mock(JdbcTemplate.class);
        javax.sql.DataSource failingDs = mock(javax.sql.DataSource.class);
        when(failingProbeJdbc.getDataSource()).thenReturn(failingDs);
        when(failingProbeJdbc.execute(any(org.springframework.jdbc.core.ConnectionCallback.class)))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"));
        CodeGraphStore failingStore = new CodeGraphStore(failingProbeJdbc);
        assertThrows(org.springframework.dao.DataAccessResourceFailureException.class,
                () -> failingStore.deleteRepositoryGraph("repo-fail"));

        // Partial schema (edges exists, nodes/generations absent) must delete from existing table without DDL
        JdbcTemplate partialJdbc = mock(JdbcTemplate.class);
        javax.sql.DataSource partialDs = mock(javax.sql.DataSource.class);
        java.sql.Connection conn = mock(java.sql.Connection.class);
        java.sql.DatabaseMetaData meta = mock(java.sql.DatabaseMetaData.class);
        java.sql.ResultSet yesRs = mock(java.sql.ResultSet.class);
        java.sql.ResultSet noRs = mock(java.sql.ResultSet.class);
        when(yesRs.next()).thenReturn(true, false);
        when(noRs.next()).thenReturn(false);
        when(meta.getTables(any(), any(), org.mockito.ArgumentMatchers.argThat(t -> "code_graph_edges".equalsIgnoreCase(t)), any()))
                .thenReturn(yesRs);
        when(meta.getTables(any(), any(), org.mockito.ArgumentMatchers.argThat(t -> !"code_graph_edges".equalsIgnoreCase(t)), any()))
                .thenReturn(noRs);
        when(conn.getMetaData()).thenReturn(meta);
        when(partialDs.getConnection()).thenReturn(conn);
        when(partialJdbc.getDataSource()).thenReturn(partialDs);
        when(partialJdbc.execute(any(org.springframework.jdbc.core.ConnectionCallback.class))).thenAnswer(inv -> {
            org.springframework.jdbc.core.ConnectionCallback<?> cb = inv.getArgument(0);
            return cb.doInConnection(conn);
        });
        when(partialJdbc.update(contains("DELETE FROM code_graph_edges"), eq("repo-partial"))).thenReturn(3);
        CodeGraphStore partialStore = new CodeGraphStore(partialJdbc);
        assertEquals(3, partialStore.deleteRepositoryGraph("repo-partial"));
        verify(partialJdbc).update("DELETE FROM code_graph_edges WHERE repository_id = ?", "repo-partial");
        verify(partialJdbc, never()).update(contains("code_graph_nodes"), anyString());

        // Superseded/missing snapshot during traversal maps to UNAVAILABLE in CodeGraphService (never COHERENT)
        CodeGraphStore storeMock = mock(CodeGraphStore.class);
        when(storeMock.assessCoherence("repo-gone", null)).thenReturn(GraphCoherenceResult.coherent("gen-old", "gen-old"));
        when(storeMock.traverseGeneration(anyString(), anyString(), anyCollection(), anyCollection(), any(), anyBoolean()))
                .thenThrow(new CodeGraphStore.GenerationUnavailableException("Generation pruned"));
        CodeGraphService svc = new CodeGraphService(new CodeGraphExtractor(), storeMock);
        CodeGraphService.GraphRetrievalOutcome outcome = svc.expandConnectedNodes(
                "repo-gone", List.of("n1"), List.of(), GraphTraversalOptions.defaults());
        assertFalse(outcome.isUsable());
        assertEquals("UNAVAILABLE", outcome.coherence().status());

        // Uncached SQL traversal uses score-ordered settlement matching cached traversal (S->B(1.0)->C(1.0)=0.7225 > S->A(0.5)=0.425 under maxVisitedNodes=2)
        GraphEdgeRecord sb = new GraphEdgeRecord("repo-sql", "g1", "e1", "S", "B", GraphEdgeKind.CALLS, "EXACT", "S", "B", "S.java", 1, 1, "B", "b()", "", 1, 1.0);
        GraphEdgeRecord bc = new GraphEdgeRecord("repo-sql", "g1", "e2", "B", "C", GraphEdgeKind.CALLS, "EXACT", "B", "C", "B.java", 1, 1, "C", "c()", "", 1, 1.0);
        GraphEdgeRecord sa = new GraphEdgeRecord("repo-sql", "g1", "e3", "S", "A", GraphEdgeKind.CALLS, "INHERITED", "S", "A", "S.java", 2, 1, "A", "a()", "", 2, 0.50);
        Map<String, GraphNodeRecord> nodeMap = Map.of(
                "S", new GraphNodeRecord("repo-sql", "g1", "S", "S", "S", null, "METHOD", "p", "C", "s", "s()", "s()", "S.java", 1, 2, null, List.of(), List.of()),
                "A", new GraphNodeRecord("repo-sql", "g1", "A", "A", "A", null, "METHOD", "p", "C", "a", "a()", "a()", "A.java", 1, 2, null, List.of(), List.of()),
                "B", new GraphNodeRecord("repo-sql", "g1", "B", "B", "B", null, "METHOD", "p", "C", "b", "b()", "b()", "B.java", 1, 2, null, List.of(), List.of()),
                "C", new GraphNodeRecord("repo-sql", "g1", "C", "C", "C", null, "METHOD", "p", "C", "c", "c()", "c()", "C.java", 1, 2, null, List.of(), List.of())
        );
        List<GraphEdgeRecord> allEdges = List.of(sb, bc, sa);
        JdbcTemplate sqlJdbc = new JdbcTemplate() {
            @Override
            public void execute(String sql) {
            }

            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
                if (sql != null && sql.contains("code_graph_generations")) {
                    @SuppressWarnings("unchecked")
                    List<T> ok = (List<T>) List.of(1);
                    return ok;
                }
                return List.of();
            }

            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.PreparedStatementSetter pss, org.springframework.jdbc.core.RowMapper<T> rowMapper) {
                try {
                    List<String[]> capturedArrays = new ArrayList<>();
                    java.sql.Connection c = mock(java.sql.Connection.class);
                    when(c.createArrayOf(eq("text"), any(Object[].class))).thenAnswer(inv -> {
                        Object[] objs = inv.getArgument(1);
                        String[] arr = Arrays.copyOf(objs, objs.length, String[].class);
                        capturedArrays.add(arr);
                        return mock(java.sql.Array.class);
                    });
                    java.sql.PreparedStatement ps = mock(java.sql.PreparedStatement.class);
                    when(ps.getConnection()).thenReturn(c);
                    pss.setValues(ps);
                    Set<String> ids = capturedArrays.isEmpty() ? Set.of() : Set.of(capturedArrays.get(0));
                    if (sql != null && sql.contains("AS neighbor_degree")) {
                        Map<String, Set<String>> degMap = new HashMap<>();
                        for (GraphEdgeRecord e : allEdges) {
                            if (e.sourceNodeId() != null && e.targetNodeId() != null
                                    && !e.sourceNodeId().equals(e.targetNodeId())) {
                                if (ids.contains(e.sourceNodeId())) {
                                    degMap.computeIfAbsent(e.sourceNodeId(), k -> new HashSet<>()).add(e.targetNodeId());
                                }
                                if (ids.contains(e.targetNodeId())) {
                                    degMap.computeIfAbsent(e.targetNodeId(), k -> new HashSet<>()).add(e.sourceNodeId());
                                }
                            }
                        }
                        List<Map.Entry<String, Integer>> degRows = new ArrayList<>();
                        degMap.forEach((k, v) -> degRows.add(Map.entry(k, v.size())));
                        @SuppressWarnings("unchecked")
                        List<T> matched = (List<T>) degRows;
                        return matched;
                    }
                    if (sql != null && sql.contains("FROM code_graph_edges")) {
                        @SuppressWarnings("unchecked")
                        List<T> matched = (List<T>) allEdges.stream()
                                .filter(e -> ids.contains(e.sourceNodeId()) || ids.contains(e.targetNodeId()))
                                .toList();
                        return matched;
                    }
                    if (sql != null && sql.contains("FROM code_graph_nodes")) {
                        @SuppressWarnings("unchecked")
                        List<T> matched = (List<T>) ids.stream().map(nodeMap::get).filter(Objects::nonNull).toList();
                        return matched;
                    }
                    return List.of();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };
        CodeGraphStore sqlStore = new CodeGraphStore(sqlJdbc);
        GraphTraversalOptions tightOpts = new GraphTraversalOptions(2, 0.85, 0.1, 2, 10, 2, 10);
        List<GraphTraversalHit> uncachedHits = sqlStore.traverseGeneration("repo-sql", "g1", Set.of("S"), List.of(), tightOpts, false);
        assertEquals(List.of("B", "C"), uncachedHits.stream().map(GraphTraversalHit::nodeId).toList());
    }

    @Test
    @DisplayName("(b)(c) Single-flight getOrLoadSnapshot coalesces concurrent cold loads, enforces epoch fencing, and cold fallback matches warm cache")
    void testSnapshotSingleFlightCoalescingFencingAndColdFallbackParity() throws Exception {
        String repo = "repo-coalesce";
        String gen = "gen-1";
        List<GraphNodeRecord> nodes = List.of(
                new GraphNodeRecord(repo, gen, "S", "S", "S", null, "CLASS", "p", "S", "S", "S", "S", "S.java", 1, 5, null, List.of(), List.of()),
                new GraphNodeRecord(repo, gen, "B", "B", "B", null, "METHOD", "p", "C", "b", "b()", "b()", "B.java", 1, 5, null, List.of(), List.of()),
                new GraphNodeRecord(repo, gen, "C", "C", "C", null, "METHOD", "p", "C", "c", "c()", "c()", "C.java", 1, 5, null, List.of(), List.of())
        );
        List<GraphEdgeRecord> edges = List.of(
                new GraphEdgeRecord(repo, gen, "e1", "S", "B", GraphEdgeKind.CALLS, "EXACT", "S", "B", "S.java", 2, 1, "C", "b()", "", 1, 1.0),
                new GraphEdgeRecord(repo, gen, "e2", "B", "C", GraphEdgeKind.CALLS, "EXACT", "B", "C", "B.java", 2, 1, "C", "c()", "", 1, 1.0)
        );
        Map<String, GraphNodeRecord> nodeMap = Map.of("S", nodes.get(0), "B", nodes.get(1), "C", nodes.get(2));

        java.util.concurrent.atomic.AtomicInteger fullNodeScanCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger fullEdgeScanCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.CountDownLatch inLoadGate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch loadStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean throwOnNodeScan = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean gateEnabled = new java.util.concurrent.atomic.AtomicBoolean(true);

        JdbcTemplate mockJdbc = new JdbcTemplate() {
            @Override public void execute(String sql) {}

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
                if (sql != null && sql.contains("code_graph_generations")) {
                    return (List<T>) List.of(1);
                }
                if (sql != null && sql.contains("FROM code_graph_nodes")) {
                    fullNodeScanCount.incrementAndGet();
                    loadStarted.countDown();
                    if (gateEnabled.get()) {
                        try {
                            assertTrue(inLoadGate.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    if (throwOnNodeScan.get()) {
                        throw new RuntimeException("Simulated SQL failure during snapshot load");
                    }
                    return (List<T>) nodes;
                }
                if (sql != null && sql.contains("FROM code_graph_edges")) {
                    fullEdgeScanCount.incrementAndGet();
                    return (List<T>) edges;
                }
                return List.of();
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, org.springframework.jdbc.core.PreparedStatementSetter pss,
                                     org.springframework.jdbc.core.RowMapper<T> rowMapper) {
                try {
                    List<String[]> captured = new ArrayList<>();
                    java.sql.Connection c = mock(java.sql.Connection.class);
                    when(c.createArrayOf(eq("text"), any(Object[].class))).thenAnswer(inv -> {
                        Object[] objs = inv.getArgument(1);
                        captured.add(Arrays.copyOf(objs, objs.length, String[].class));
                        return mock(java.sql.Array.class);
                    });
                    java.sql.PreparedStatement ps = mock(java.sql.PreparedStatement.class);
                    when(ps.getConnection()).thenReturn(c);
                    pss.setValues(ps);
                    Set<String> ids = captured.isEmpty() ? Set.of() : Set.of(captured.get(0));
                    if (sql != null && sql.contains("AS neighbor_degree")) {
                        Map<String, Set<String>> degMap = new HashMap<>();
                        for (GraphEdgeRecord e : edges) {
                            if (e.sourceNodeId() != null && e.targetNodeId() != null
                                    && !e.sourceNodeId().equals(e.targetNodeId())) {
                                if (ids.contains(e.sourceNodeId())) {
                                    degMap.computeIfAbsent(e.sourceNodeId(), k -> new HashSet<>()).add(e.targetNodeId());
                                }
                                if (ids.contains(e.targetNodeId())) {
                                    degMap.computeIfAbsent(e.targetNodeId(), k -> new HashSet<>()).add(e.sourceNodeId());
                                }
                            }
                        }
                        List<Map.Entry<String, Integer>> degRows = new ArrayList<>();
                        degMap.forEach((k, v) -> degRows.add(Map.entry(k, v.size())));
                        return (List<T>) degRows;
                    }
                    if (sql != null && sql.contains("FROM code_graph_edges")) {
                        return (List<T>) edges.stream()
                                .filter(e -> ids.contains(e.sourceNodeId()) || ids.contains(e.targetNodeId()))
                                .toList();
                    }
                    if (sql != null && sql.contains("FROM code_graph_nodes")) {
                        return (List<T>) ids.stream().map(nodeMap::get).filter(Objects::nonNull).toList();
                    }
                    return List.of();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };

        CodeGraphStore store = new CodeGraphStore(mockJdbc);
        store.initializeSchema();

        // 1. Concurrent cold-start getOrLoadSnapshot calls coalesce into a single DB scan
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<CodeGraphStore.GenerationGraphSnapshot>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> store.getOrLoadSnapshot(repo, gen)));
            }
            assertTrue(loadStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            Thread.sleep(50); // allow remaining 3 threads to join the same in-flight load
            inLoadGate.countDown();

            CodeGraphStore.GenerationGraphSnapshot first = futures.get(0).get(5, java.util.concurrent.TimeUnit.SECONDS);
            for (var f : futures) {
                assertSame(first, f.get(5, java.util.concurrent.TimeUnit.SECONDS),
                        "All coalesced callers must receive the same snapshot instance");
            }
            assertEquals(1, fullNodeScanCount.get(), "Coalesced concurrent load must run node SELECT * once");
            assertEquals(1, fullEdgeScanCount.get(), "Coalesced concurrent load must run edge SELECT * once");

            // 2. Evicting/superseding mid-load fences ALL coalesced callers with GenerationUnavailableException
            store.clearCache();
            fullNodeScanCount.set(0);
            java.util.concurrent.CountDownLatch fenceLoadStarted = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch fenceRelease = new java.util.concurrent.CountDownLatch(1);
            CodeGraphStore fencedStore = new CodeGraphStore(new JdbcTemplate() {
                @Override public void execute(String sql) {}
                @Override
                @SuppressWarnings("unchecked")
                public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rm, Object... args) {
                    if (sql != null && sql.contains("code_graph_generations")) return (List<T>) List.of(1);
                    if (sql != null && sql.contains("FROM code_graph_nodes")) {
                        fenceLoadStarted.countDown();
                        try { assertTrue(fenceRelease.await(5, java.util.concurrent.TimeUnit.SECONDS)); } catch (InterruptedException ignored) {}
                        return (List<T>) nodes;
                    }
                    if (sql != null && sql.contains("FROM code_graph_edges")) return (List<T>) edges;
                    return List.of();
                }
            });
            fencedStore.initializeSchema();
            var f1 = pool.submit(() -> fencedStore.getOrLoadSnapshot(repo, gen));
            var f2 = pool.submit(() -> fencedStore.getOrLoadSnapshot(repo, gen));
            assertTrue(fenceLoadStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            Thread.sleep(50);
            fencedStore.evictCache(repo); // bumps repoCacheEpochs mid-load
            fenceRelease.countDown();

            for (var f : List.of(f1, f2)) {
                var ex = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> f.get(5, java.util.concurrent.TimeUnit.SECONDS));
                assertInstanceOf(CodeGraphStore.GenerationUnavailableException.class, ex.getCause());
            }

            // 3. Cold traverseGeneration(..., true) serves via indexed SQL cleanly even if async warming fails,
            //    and matches warm snapshot traversal identically once warmed.
            store.clearCache();
            gateEnabled.set(false);
            throwOnNodeScan.set(true);
            GraphTraversalOptions opts = new GraphTraversalOptions(2, 0.85, 0.1, 2, 10, 10, 10);
            List<GraphTraversalHit> coldHitsDuringSqlFailure = store.traverseGeneration(
                    repo, gen, Set.of("S"), List.of(), opts, true);
            assertEquals(List.of("B", "C"), coldHitsDuringSqlFailure.stream().map(GraphTraversalHit::nodeId).toList());
            store.warmSnapshotAsync(repo, gen).get(5, java.util.concurrent.TimeUnit.SECONDS);

            // Allow warming to succeed now and verify warm snapshot matches cold SQL fallback bit-for-bit
            throwOnNodeScan.set(false);
            store.warmSnapshotAsync(repo, gen).get(5, java.util.concurrent.TimeUnit.SECONDS);
            List<GraphTraversalHit> warmHits = store.traverseGeneration(
                    repo, gen, Set.of("S"), List.of(), opts, true);
            assertEquals(coldHitsDuringSqlFailure, warmHits,
                    "Warm cached snapshot traversal must match cold indexed SQL fallback identically");
            store.shutdownSnapshotWarmer();
            fencedStore.shutdownSnapshotWarmer();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("(a)(b)(c) Startup and early repository warming populate snapshotCache non-blockingly, survive uninitialized schemas, and fence superseded generations")
    void testStartupAndEarlyWarmingNonBlockingUninitializedGracefulAndEpochFenced() throws Exception {
        String repo = "warm-early-repo";
        String gen1 = "g-1";
        List<GraphNodeRecord> nodes = List.of(
                new GraphNodeRecord(repo, gen1, "S", "S::C", "S::L", null,
                        "CLASS", "com.acme", "S", "S", "S", "S", "S.java", 1, 10, null, List.of(), List.of("public")),
                new GraphNodeRecord(repo, gen1, "N", "N::C", "N::L", null,
                        "METHOD", "com.acme", "S", "run", "run()", "run()", "S.java", 12, 20, null, List.of(), List.of("public"))
        );
        List<GraphEdgeRecord> edges = List.of(
                new GraphEdgeRecord(repo, gen1, "e1", "S", "N", GraphEdgeKind.CALLS, "EXACT",
                        "S::C", "N::C", "S.java", 15, 4, "S", "S::run", "run()", 1, 1.0)
        );

        // (a) Delayed SQL scan proves onApplicationReady() / warmActiveGenerationAsync returns immediately (non-blocking)
        // and populates snapshotCache so subsequent WORKFLOW traversal runs with 0 SQL round-trips
        javax.sql.DataSource mockDs = mock(javax.sql.DataSource.class);
        java.util.concurrent.CountDownLatch scanStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseScan = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger fullScanSqlCalls = new java.util.concurrent.atomic.AtomicInteger(0);

        JdbcTemplate gatedJdbc = new JdbcTemplate() {
            @Override public javax.sql.DataSource getDataSource() { return mockDs; }
            @Override public void execute(String sql) {}

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rm, Object... args) {
                if (sql != null && sql.contains("SELECT repository_id, generation_id")) {
                    return (List<T>) List.of(Map.entry(repo, gen1));
                }
                if (sql != null && sql.contains("SELECT 1 FROM code_graph_generations")) {
                    return (List<T>) List.of(1);
                }
                if (sql != null && sql.contains("FROM code_graph_nodes")) {
                    fullScanSqlCalls.incrementAndGet();
                    scanStarted.countDown();
                    try { assertTrue(releaseScan.await(5, java.util.concurrent.TimeUnit.SECONDS)); } catch (InterruptedException ignored) {}
                    return (List<T>) nodes;
                }
                if (sql != null && sql.contains("FROM code_graph_edges")) {
                    return (List<T>) edges;
                }
                return List.of();
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
                if (sql != null && sql.contains("SELECT generation_id FROM code_graph_generations")) {
                    return (List<T>) List.of(gen1);
                }
                return List.of();
            }
        };

        org.springframework.transaction.PlatformTransactionManager stubTxMgr =
                new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
                    @Override protected Object doGetTransaction() { return new Object(); }
                    @Override protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {}
                    @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                    @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                };
        CodeGraphStore store = new CodeGraphStore(gatedJdbc, stubTxMgr);
        com.shravan.astra.config.RetrievalConfig retCfg =
                new com.shravan.astra.config.RetrievalConfig();
        retCfg.setGraphEnabled(true);
        CodeGraphService service = new CodeGraphService(new CodeGraphExtractor(), store, null, retCfg);

        // Non-blocking startup event returns immediately before DB scan finishes
        long t0 = System.nanoTime();
        var startupFuture = service.warmActiveRepositoriesOnStartupAsync();
        long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertTrue(scanStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertFalse(startupFuture.isDone(), "Startup warmer must run asynchronously without blocking caller");
        assertTrue(elapsedMs < 1000, "Startup warmer return must be non-blocking, took " + elapsedMs + "ms");

        // Trigger early SKIPPED_BY_INTENT-like warm concurrently: coalesces cleanly into the same in-flight load
        var earlyFuture = service.warmActiveGenerationAsync(repo);
        releaseScan.countDown();
        startupFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        earlyFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);

        assertEquals(1, fullScanSqlCalls.get(), "Startup + early warm must coalesce into a single node scan");
        assertTrue(store.hasCachedSnapshot(repo, gen1), "snapshotCache must contain warmed generation before first WORKFLOW query");

        // Traversal after warming incurs 0 extra SQL queries
        fullScanSqlCalls.set(0);
        List<GraphTraversalHit> hits = store.traverseGeneration(
                repo, gen1, Set.of("S"), List.of(), GraphTraversalOptions.defaults(), true);
        assertEquals(List.of("N"), hits.stream().map(GraphTraversalHit::nodeId).toList());
        assertEquals(0, fullScanSqlCalls.get());

        // (b) Mocked/null DataSource and uninitialized DB schema fail gracefully without throwing on ApplicationReady
        CodeGraphStore nullDsStore = new CodeGraphStore(new JdbcTemplate() {
            @Override public javax.sql.DataSource getDataSource() { return null; }
        });
        CodeGraphService nullDsService = new CodeGraphService(new CodeGraphExtractor(), nullDsStore, null, retCfg);
        assertDoesNotThrow(nullDsService::onApplicationReady);
        assertDoesNotThrow(() -> nullDsService.warmActiveGenerationAsync(repo).get(5, java.util.concurrent.TimeUnit.SECONDS));

        CodeGraphStore uninitSchemaStore = new CodeGraphStore(new JdbcTemplate() {
            @Override public javax.sql.DataSource getDataSource() { return mockDs; }
            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rm, Object... args) {
                throw new org.springframework.jdbc.BadSqlGrammarException("startup", sql,
                        new java.sql.SQLException("ERROR: relation \"code_graph_generations\" does not exist"));
            }
            @Override
            public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
                throw new org.springframework.jdbc.BadSqlGrammarException("early", sql,
                        new java.sql.SQLException("ERROR: relation \"code_graph_generations\" does not exist"));
            }
        });
        CodeGraphService uninitService = new CodeGraphService(new CodeGraphExtractor(), uninitSchemaStore, null, retCfg);
        assertDoesNotThrow(uninitService::onApplicationReady);
        assertDoesNotThrow(() -> uninitService.warmActiveRepositoriesOnStartupAsync().get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertDoesNotThrow(() -> uninitService.warmActiveGenerationAsync(repo).get(5, java.util.concurrent.TimeUnit.SECONDS));

        // (c) Concurrent warming + evictCache supersession respects repoCacheEpochs and never caches stale snapshot
        java.util.concurrent.CountDownLatch raceStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch raceRelease = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean isGen1Active = new java.util.concurrent.atomic.AtomicBoolean(true);
        CodeGraphStore racingStore = new CodeGraphStore(new JdbcTemplate() {
            @Override public javax.sql.DataSource getDataSource() { return mockDs; }
            @Override public void execute(String sql) {}
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rm, Object... args) {
                if (sql != null && sql.contains("SELECT 1 FROM code_graph_generations")) {
                    return isGen1Active.get() ? (List<T>) List.of(1) : List.of();
                }
                if (sql != null && sql.contains("FROM code_graph_nodes")) {
                    raceStarted.countDown();
                    try { assertTrue(raceRelease.await(5, java.util.concurrent.TimeUnit.SECONDS)); } catch (InterruptedException ignored) {}
                    return (List<T>) nodes;
                }
                if (sql != null && sql.contains("FROM code_graph_edges")) {
                    return (List<T>) edges;
                }
                return List.of();
            }
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
                return (List<T>) List.of(gen1);
            }
        }, stubTxMgr);
        racingStore.initializeSchema();
        long epochBefore = racingStore.getCacheEpoch(repo);
        var racingWarm = racingStore.warmActiveGenerationForRepositoryAsync(repo);
        assertTrue(raceStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // Supersede generation and bump repoCacheEpochs mid-warm
        isGen1Active.set(false);
        racingStore.evictCache(repo);
        assertTrue(racingStore.getCacheEpoch(repo) > epochBefore);
        raceRelease.countDown();
        racingWarm.get(5, java.util.concurrent.TimeUnit.SECONDS);

        assertFalse(racingStore.hasCachedSnapshot(repo, gen1),
                "Superseded generation warmed concurrently with evictCache must NOT be inserted into snapshotCache");

        // Clean @PreDestroy shutdown prevents post-shutdown task rejections
        store.shutdownSnapshotWarmer();
        assertDoesNotThrow(() -> service.warmActiveGenerationAsync(repo).get(5, java.util.concurrent.TimeUnit.SECONDS));
        nullDsStore.shutdownSnapshotWarmer();
        uninitSchemaStore.shutdownSnapshotWarmer();
        racingStore.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Multi-module duplicate logical IDs isolate generic overrides, polymorphic fan-out, and hierarchy edges by source file path")
    void testMultiModuleDuplicateLogicalIdsIsolatedByFilePath() {
        CodeGraphExtractor extractor = new CodeGraphExtractor();
        String repo = "multi-mod-repo";
        String gen = "gen-mm-1";
        // Put module-0 first in line/chunkId sort order so list.get(0) would pick module-0 without filePath matching
        String pathB = "module-0/src/main/java/com/acme/Box.java";
        String pathA = "module-a/src/main/java/com/acme/Box.java";
        String callerPath = "module-a/src/main/java/com/acme/Caller.java";

        String baseTypeChunkId = "com.acme.BaseBox::INTERFACE::BaseBox";
        String boxTypeChunkId = "com.acme.Box::CLASS::Box";
        GraphNodeRecord superA = new GraphNodeRecord(
                repo, gen, "node-super-a", baseTypeChunkId, baseTypeChunkId, null,
                "INTERFACE", "com.acme", "BaseBox", "BaseBox",
                "public interface BaseBox<T>", null, pathA, 10, 15, null, List.of(), List.of("public"));
        GraphNodeRecord superB = new GraphNodeRecord(
                repo, gen, "node-super-b", baseTypeChunkId, baseTypeChunkId, null,
                "INTERFACE", "com.acme", "BaseBox", "BaseBox",
                "public interface BaseBox<T>", null, pathB, 1, 5, null, List.of(), List.of("public"));
        GraphNodeRecord subTypeA = new GraphNodeRecord(
                repo, gen, "node-sub-a", boxTypeChunkId, boxTypeChunkId, null,
                "CLASS", "com.acme", "Box", "Box",
                "public class Box implements BaseBox<String>", null, pathA, 17, 25,
                null, List.of("com.acme.BaseBox"), List.of("public"));
        GraphNodeRecord subTypeB = new GraphNodeRecord(
                repo, gen, "node-sub-b", boxTypeChunkId, boxTypeChunkId, null,
                "CLASS", "com.acme", "Box", "Box",
                "public class Box implements BaseBox<String>", null, pathB, 7, 15,
                null, List.of("com.acme.BaseBox"), List.of("public"));

        // Intentionally reuse identical logicalId/chunkId across module 0 and module A
        String sharedSubMethodLogicalId = "com.acme.Box::METHOD::get(java.lang.String)";
        String baseMethodChunkId = "com.acme.BaseBox::METHOD::get(java.lang.Object)";
        GraphNodeRecord baseMethodA = new GraphNodeRecord(
                repo, gen, "node-base-m-a", baseMethodChunkId, baseMethodChunkId,
                superA.chunkId(), "METHOD", "com.acme", "BaseBox", "get",
                "T get(T value)", "get(java.lang.Object)", pathA, 11, 14, null, List.of(), List.of("public"));
        GraphNodeRecord subMethodA = new GraphNodeRecord(
                repo, gen, "node-sub-m-a", sharedSubMethodLogicalId, sharedSubMethodLogicalId,
                subTypeA.chunkId(), "METHOD", "com.acme", "Box", "get",
                "public String get(String value)", "get(java.lang.String)", pathA, 18, 22,
                null, List.of(), List.of("public"));
        GraphNodeRecord subMethodB = new GraphNodeRecord(
                repo, gen, "node-sub-m-b", sharedSubMethodLogicalId, sharedSubMethodLogicalId,
                subTypeB.chunkId(), "METHOD", "com.acme", "Box", "get",
                "public String get(String value)", "get(java.lang.String)", pathB, 8, 12,
                null, List.of(), List.of("public"));
        String callerChunkId = "com.acme.Caller::METHOD::run()";
        GraphNodeRecord callerMethod = new GraphNodeRecord(
                repo, gen, "node-caller", callerChunkId, callerChunkId,
                "com.acme.Caller::CLASS::Caller", "METHOD", "com.acme", "Caller", "run",
                "void run()", "run()", callerPath, 3, 6, null, List.of(), List.of("public"));

        CodeGraphExtractor.FileObservations obsA = new CodeGraphExtractor.FileObservations(
                pathA,
                List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                        "com.acme.Box", false, null, List.of("com.acme.BaseBox"), List.of("com.acme.BaseBox"), pathA, 7)),
                List.of(),
                List.of(),
                List.of(new CodeGraphExtractor.OverrideRelationObservation(
                        sharedSubMethodLogicalId, "com.acme.Box", "com.acme.BaseBox", "get(java.lang.Object)", pathA))
        );
        CodeGraphExtractor.FileObservations callerObs = new CodeGraphExtractor.FileObservations(
                callerPath,
                List.of(),
                List.of(),
                List.of(new CodeGraphExtractor.InvocationObservation(
                        callerMethod.logicalId(), "com.acme.Caller", callerPath, 4, 8,
                        GraphEdgeKind.CALLS, "EXACT_SYMBOL_SOLVER",
                        "com.acme.BaseBox", "get(java.lang.Object)", "METHOD",
                        "com.acme.BaseBox", false, false, true, false, false, "box.get(x)")),
                List.of()
        );

        List<GraphEdgeRecord> edges = extractor.resolveEdges(
                repo, gen,
                List.of(superA, superB, subTypeA, subTypeB, baseMethodA, subMethodA, subMethodB, callerMethod),
                List.of(obsA, callerObs));

        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.IMPLEMENTS && subTypeA.nodeId().equals(e.sourceNodeId())),
                "Module A Box must keep its IMPLEMENTS edge");
        assertFalse(edges.stream().anyMatch(e -> subMethodB.nodeId().equals(e.sourceNodeId())
                        || subMethodB.nodeId().equals(e.targetNodeId())
                        || subTypeB.nodeId().equals(e.sourceNodeId())),
                "Module B duplicate nodes must never receive module A's hierarchy, override, or dispatch edges: " + edges);
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.OVERRIDES
                                && subMethodA.nodeId().equals(e.sourceNodeId())
                                && baseMethodA.nodeId().equals(e.targetNodeId())),
                "Module A override edge must resolve to module A method node");
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.INTERFACE_DISPATCH
                                && callerMethod.nodeId().equals(e.sourceNodeId())
                                && subMethodA.nodeId().equals(e.targetNodeId())),
                "Polymorphic dispatch must fan out only to module A's override node");
    }

    @Test
    @DisplayName("Streaming retention accounting charges variable observation/node payload sizes without double-counting updates")
    void testStreamingMemoryBudgetVariableStringSizingAndReplacementDelta() throws IOException {
        Path projectRoot = tempDir.resolve("streaming-budget-proj");
        Path javaFile = projectRoot.resolve("src/main/java/com/acme/Worker.java");
        Files.createDirectories(javaFile.getParent());
        StringBuilder calls = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            calls.append("        helper(\"payload-")
                    .append(i)
                    .append("-")
                    .append("a".repeat(160))
                    .append("\");\n");
        }
        Files.writeString(javaFile, """
                package com.acme;
                public class Worker {
                    void helper(String s) {}
                    void run() {
                """ + calls + """
                    }
                }
                """, StandardCharsets.UTF_8);

        CodeGraphStore mockStore = mock(CodeGraphStore.class);
        when(mockStore.beginStaging(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(new GraphStagingSession("repo-stream", "gen-1", "job-1", "sparse-1", "rev-1", 1L));

        CodeGraphService service = new CodeGraphService(new CodeGraphExtractor(), mockStore);
        service.setStreamingMemoryBudgetBytes(4096L);

        // 1. Re-staging the same node ID 20 times (~2.6KB each) must charge delta ~0 on overwrites and stay within 4KB
        CodeGraphService.StreamingGraphSession nodeSession = service.startStreamingSession(
                "repo-stream", "gen-1", "job-1", "sparse-1", "rev-1", projectRoot, List.of(javaFile));
        Document mediumDoc = new Document("doc-stable", "content", Map.of(
                "chunkId", "doc-stable",
                "type", "METHOD",
                "packageName", "com.acme",
                "className", "Worker",
                "elementName", "helper",
                "signature", "void helper(" + "S".repeat(1100) + ")",
                "filePath", "src/main/java/com/acme/Worker.java"
        ));
        for (int i = 0; i < 20; i++) {
            service.stageStreamingDocumentsSlice(nodeSession, List.of(mediumDoc));
        }
        assertTrue(nodeSession.isCoherentSoFar(),
                "Updating existing node in place must not double-count retained bytes");

        // 2. A single slice exceeding variable-size byte budget (signature ~6KB UTF-16) must trip budget cleanly
        Document hugeDoc = new Document("doc-huge", "content", Map.of(
                "chunkId", "doc-huge",
                "type", "METHOD",
                "signature", "void huge(" + "X".repeat(3000) + ")"
        ));
        service.stageStreamingDocumentsSlice(nodeSession, List.of(hugeDoc));
        assertFalse(nodeSession.isCoherentSoFar(),
                "Large variable-size metadata on GraphNodeRecord must trip streaming memory budget");
        assertTrue(nodeSession.getIncoherenceReason().contains("budget exceeded"),
                nodeSession.getIncoherenceReason());
        verify(mockStore, atLeastOnce()).discardStagingGeneration(any(), contains("budget exceeded"));

        // 3. Large invocation snippets across AST observations must likewise trigger observation byte budget
        CodeGraphService.StreamingGraphSession astSession = service.startStreamingSession(
                "repo-stream", "gen-2", "job-2", "sparse-2", "rev-2", projectRoot, List.of(javaFile));
        service.recordStreamingFileAst(astSession, javaFile);
        assertFalse(astSession.isCoherentSoFar(),
                "Large FileObservations snippets must trip streaming memory budget");
        assertTrue(astSession.getIncoherenceReason().contains("budget exceeded"),
                astSession.getIncoherenceReason());
    }

    @Test
    @DisplayName("Whole-repo pre-staging discovery failure acquires and passes generationSeq fence when recording incoherence")
    void testFailWholeRepositorySessionAcquiresGenerationSeqFence() {
        CodeGraphStore mockStore = mock(CodeGraphStore.class);
        GraphStagingSession fencedStaging = new GraphStagingSession(
                "repo-fence", "gen-failed", "job-failed", "sparse-failed", "rev-failed", 42L);
        when(mockStore.beginStaging("repo-fence", "gen-failed", "job-failed", "sparse-failed", "rev-failed"))
                .thenReturn(fencedStaging);

        CodeGraphService service = new CodeGraphService(new CodeGraphExtractor(), mockStore);
        CodeGraphService.WholeRepoSession handle = service.failWholeRepositorySession(
                "repo-fence", "gen-failed", "job-failed", "sparse-failed", "rev-failed",
                new IllegalStateException("file discovery failed"));

        InOrder order = inOrder(mockStore);
        order.verify(mockStore).beginStaging("repo-fence", "gen-failed", "job-failed", "sparse-failed", "rev-failed");
        order.verify(mockStore).discardStagingGeneration(eq(fencedStaging), contains("file discovery failed"));

        service.completeWholeRepositoryPublication(handle);
        verify(mockStore).recordIncoherentGeneration(
                eq("repo-fence"), eq("gen-failed"), eq("job-failed"), eq("sparse-failed"), eq("rev-failed"),
                contains("file discovery failed"), eq(42L));
    }

    @Test
    void linkageErrorDuringCodeGraphExtractionDoesNotAbortFileObservations() throws Exception {
        Path repoRoot = tempDir.resolve("linkage-graph-repo");
        Path srcRoot = repoRoot.resolve("src/main/java");
        Path callerFile = srcRoot.resolve("com/example/BrokenJCacheGraphCaller.java");
        writeJava(srcRoot, "com/example/BrokenJCacheGraphCaller.java", """
                package com.example;

                import com.missing.JCacheSupport;
                import java.util.function.Function;

                public class BrokenJCacheGraphCaller {
                    public void invoke(JCacheSupport support) {
                        Function<JCacheSupport, Object> fn = JCacheSupport::getDetails;
                        healthyLocal();
                    }

                    public void healthyLocal() {}
                }
                """);

        com.github.javaparser.resolution.TypeSolver linkageFailingSolver =
                new com.github.javaparser.resolution.TypeSolver() {
                    private com.github.javaparser.resolution.TypeSolver parent;

                    @Override
                    public com.github.javaparser.resolution.TypeSolver getParent() {
                        return parent;
                    }

                    @Override
                    public void setParent(com.github.javaparser.resolution.TypeSolver parent) {
                        this.parent = parent;
                    }

                    @Override
                    public com.github.javaparser.resolution.model.SymbolReference<
                            com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
                        if ("com.missing.JCacheSupport".equals(name) || "JCacheSupport".equals(name)) {
                            throw new NoClassDefFoundError("javax/cache/annotation/CacheMethodDetails");
                        }
                        return com.github.javaparser.resolution.model.SymbolReference.unsolved();
                    }

                    @Override
                    public com.github.javaparser.resolution.model.SymbolReference<
                            com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration> tryToSolveTypeInModule(
                            String qualifiedModuleName, String simpleTypeName) {
                        return com.github.javaparser.resolution.model.SymbolReference.unsolved();
                    }
                };

        com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver combined =
                new com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver(
                        linkageFailingSolver,
                        new com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver(srcRoot),
                        new com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver(true));

        CodeGraphExtractor extractor = new CodeGraphExtractor();
        CodeGraphExtractor.ExtractionContext ctx = extractor.createContextWithSolver(
                repoRoot, combined, "linkage-graph-repo", "gen-1");

        CodeGraphExtractor.FileObservations obs = extractor.extractFromFile(ctx, callerFile);
        assertNotNull(obs);
        assertTrue(obs.callableModifiers().stream().anyMatch(m -> m.logicalChunkId().contains("invoke")));
        assertTrue(obs.callableModifiers().stream().anyMatch(m -> m.logicalChunkId().contains("healthyLocal")));
        assertTrue(obs.invocations().stream().anyMatch(inv -> inv.calleeIdentityKey().contains("healthyLocal")));
    }

    @Test
    @DisplayName("Multi-module duplicate BaseBox/SubBox observations in both modules stay strictly isolated per module")
    void testMultiModuleExtendsAndOverridesIsolatedAcrossBothModules() {
        CodeGraphExtractor extractor = new CodeGraphExtractor();
        String repo = "dual-mod-repo";
        String gen = "gen-dm-1";
        String path0Base = "module-0/src/main/java/com/acme/BaseBox.java";
        String path0Sub = "module-0/src/main/java/com/acme/SubBox.java";
        String pathABase = "module-a/src/main/java/com/acme/BaseBox.java";
        String pathASub = "module-a/src/main/java/com/acme/SubBox.java";

        GraphNodeRecord baseType0 = new GraphNodeRecord(
                repo, gen, "n0-base", "com.acme.BaseBox::INTERFACE::BaseBox", "com.acme.BaseBox::INTERFACE::BaseBox",
                null, "INTERFACE", "com.acme", "BaseBox", "BaseBox", "interface BaseBox<T>", null,
                path0Base, 1, 10, null, List.of(), List.of("public"));
        GraphNodeRecord baseTypeA = new GraphNodeRecord(
                repo, gen, "na-base", "com.acme.BaseBox::INTERFACE::BaseBox", "com.acme.BaseBox::INTERFACE::BaseBox",
                null, "INTERFACE", "com.acme", "BaseBox", "BaseBox", "interface BaseBox<T>", null,
                pathABase, 1, 10, null, List.of(), List.of("public"));

        GraphNodeRecord subType0 = new GraphNodeRecord(
                repo, gen, "n0-sub", "com.acme.SubBox::CLASS::SubBox", "com.acme.SubBox::CLASS::SubBox",
                null, "CLASS", "com.acme", "SubBox", "SubBox", "class SubBox implements BaseBox<Integer>", null,
                path0Sub, 1, 15, null, List.of("com.acme.BaseBox"), List.of("public"));
        GraphNodeRecord subTypeA = new GraphNodeRecord(
                repo, gen, "na-sub", "com.acme.SubBox::CLASS::SubBox", "com.acme.SubBox::CLASS::SubBox",
                null, "CLASS", "com.acme", "SubBox", "SubBox", "class SubBox implements BaseBox<String>", null,
                pathASub, 1, 15, null, List.of("com.acme.BaseBox"), List.of("public"));

        String baseMethodId = "com.acme.BaseBox::METHOD::get(java.lang.Object)";
        String subMethodId0 = "com.acme.SubBox::METHOD::get(java.lang.Integer)";
        String subMethodIdA = "com.acme.SubBox::METHOD::get(java.lang.String)";
        GraphNodeRecord baseMethod0 = new GraphNodeRecord(
                repo, gen, "n0-base-m", baseMethodId, baseMethodId, baseType0.chunkId(), "METHOD",
                "com.acme", "BaseBox", "get", "T get(T v)", "get(java.lang.Object)",
                path0Base, 2, 5, null, List.of(), List.of("public"));
        GraphNodeRecord baseMethodA = new GraphNodeRecord(
                repo, gen, "na-base-m", baseMethodId, baseMethodId, baseTypeA.chunkId(), "METHOD",
                "com.acme", "BaseBox", "get", "T get(T v)", "get(java.lang.Object)",
                pathABase, 2, 5, null, List.of(), List.of("public"));
        GraphNodeRecord subMethod0 = new GraphNodeRecord(
                repo, gen, "n0-sub-m", subMethodId0, subMethodId0, subType0.chunkId(), "METHOD",
                "com.acme", "SubBox", "get", "Integer get(Integer v)", "get(java.lang.Integer)",
                path0Sub, 2, 5, null, List.of(), List.of("public"));
        GraphNodeRecord subMethodA = new GraphNodeRecord(
                repo, gen, "na-sub-m", subMethodIdA, subMethodIdA, subTypeA.chunkId(), "METHOD",
                "com.acme", "SubBox", "get", "String get(String v)", "get(java.lang.String)",
                pathASub, 2, 5, null, List.of(), List.of("public"));

        CodeGraphExtractor.FileObservations obsSub0 = new CodeGraphExtractor.FileObservations(
                path0Sub,
                List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                        "com.acme.SubBox", false, null, List.of("com.acme.BaseBox"), List.of("com.acme.BaseBox"), path0Sub, 1)),
                List.of(),
                List.of(new CodeGraphExtractor.InvocationObservation(
                        subMethodId0, "com.acme.SubBox", path0Sub, 3, 5,
                        GraphEdgeKind.CALLS, "EXACT_SYMBOL_SOLVER",
                        "com.acme.BaseBox", "get(java.lang.Object)", "METHOD",
                        "com.acme.BaseBox", false, false, true, false, false, "base.get(v)")),
                List.of(new CodeGraphExtractor.OverrideRelationObservation(
                        subMethodId0, "com.acme.SubBox", "com.acme.BaseBox", "get(java.lang.Object)", path0Sub))
        );
        CodeGraphExtractor.FileObservations obsSubA = new CodeGraphExtractor.FileObservations(
                pathASub,
                List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                        "com.acme.SubBox", false, null, List.of("com.acme.BaseBox"), List.of("com.acme.BaseBox"), pathASub, 1)),
                List.of(),
                List.of(new CodeGraphExtractor.InvocationObservation(
                        subMethodIdA, "com.acme.SubBox", pathASub, 3, 5,
                        GraphEdgeKind.CALLS, "EXACT_SYMBOL_SOLVER",
                        "com.acme.BaseBox", "get(java.lang.Object)", "METHOD",
                        "com.acme.BaseBox", false, false, true, false, false, "base.get(v)")),
                List.of(new CodeGraphExtractor.OverrideRelationObservation(
                        subMethodIdA, "com.acme.SubBox", "com.acme.BaseBox", "get(java.lang.Object)", pathASub))
        );

        List<GraphNodeRecord> allNodes = List.of(
                baseType0, baseTypeA, subType0, subTypeA, baseMethod0, baseMethodA, subMethod0, subMethodA);
        Map<String, GraphNodeRecord> nodeById = new HashMap<>();
        allNodes.forEach(n -> nodeById.put(n.nodeId(), n));

        List<GraphEdgeRecord> edges = extractor.resolveEdges(
                repo, gen, allNodes, List.of(obsSub0, obsSubA));

        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.OVERRIDES
                                && subMethod0.nodeId().equals(e.sourceNodeId())
                                && baseMethod0.nodeId().equals(e.targetNodeId())),
                "module-0 SubBox.get must override module-0 BaseBox.get");
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.OVERRIDES
                                && subMethodA.nodeId().equals(e.sourceNodeId())
                                && baseMethodA.nodeId().equals(e.targetNodeId())),
                "module-a SubBox.get must override module-a BaseBox.get");

        for (GraphEdgeRecord edge : edges) {
            String srcMod = nodeById.get(edge.sourceNodeId()).filePath().startsWith("module-0/") ? "module-0" : "module-a";
            String tgtMod = nodeById.get(edge.targetNodeId()).filePath().startsWith("module-0/") ? "module-0" : "module-a";
            assertEquals(srcMod, tgtMod, "Detected cross-module edge: " + edge);
        }
    }

    @Test
    @DisplayName("Failed Stage 2 retry does not poison coherent ACTIVE generation, stale sparse is distinguished from INCOHERENT, and global cleanupAbandonedSessions sweeps STAGING rows")
    void testRetryNonPoisoningStaleSparseDistinctionAndGlobalStagingCleanup() throws Exception {
        String repo = "repo-retry-stale";
        GraphGenerationRecord activeG1 = new GraphGenerationRecord(
                repo, "g1", "job-1", "sparse-gen-1", "sha-1", 1L,
                GraphGenerationStatus.ACTIVE, true, null, true, 10, 20);
        GraphGenerationRecord failedRetryG2 = new GraphGenerationRecord(
                repo, "g2", "job-2", "sparse-gen-1", "sha-1", 2L,
                GraphGenerationStatus.INCOHERENT, false, "Retry OOM", false, 0, 0);

        @SuppressWarnings("unchecked")
        JdbcTemplate coherenceJdbc = new JdbcTemplate() {
            @Override
            public void execute(String sql) {}

            @Override
            public javax.sql.DataSource getDataSource() {
                return mock(javax.sql.DataSource.class);
            }

            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
                if (sql != null && sql.contains("FROM code_graph_generations")) {
                    try {
                        List<T> rows = new ArrayList<>();
                        for (GraphGenerationRecord rec : List.of(failedRetryG2, activeG1)) {
                            rows.add(rowMapper.mapRow(mockGenerationResultSet(rec), rows.size()));
                        }
                        return rows;
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return List.of();
            }
        };

        CodeGraphStore store = new CodeGraphStore(coherenceJdbc);

        // 1. Failed retry G2 (seq 2 > G1 seq 1) must NOT poison coherent ACTIVE G1 for sparse-gen-1 OR null expectation
        GraphCoherenceResult nullSparseResult = store.assessCoherence(repo, null);
        assertTrue(nullSparseResult.usable(), "Failed retry must not poison coherent ACTIVE G1 when expectedSparse is null: " + nullSparseResult);
        assertEquals("COHERENT", nullSparseResult.status());
        assertEquals("g1", nullSparseResult.activeGenerationId());

        GraphCoherenceResult matchingSparseResult = store.assessCoherence(repo, "sparse-gen-1");
        assertTrue(matchingSparseResult.usable());
        assertEquals("COHERENT", matchingSparseResult.status());
        assertFalse(matchingSparseResult.isStaleSparseGeneration());

        // 2. Newer Stage 1 sparse-gen-2 with G1 still bound to sparse-gen-1 reports GENERATION_MISMATCH + STALE_SPARSE_GENERATION
        GraphCoherenceResult staleResult = store.assessCoherence(repo, "sparse-gen-2");
        assertFalse(staleResult.usable());
        assertEquals("GENERATION_MISMATCH", staleResult.status());
        assertTrue(staleResult.isStaleSparseGeneration(), "Expected stale sparse distinction: " + staleResult);
        assertEquals(GraphCoherenceResult.STATUS_DETAIL_STALE_SPARSE_GENERATION, staleResult.effectiveDetailStatus());
        assertTrue(store.isStaleForSparseGeneration(repo, "sparse-gen-2"));

        // 3. Real INCOHERENT row for sparse-gen-2 is NOT misclassified as clean STALE_SPARSE_GENERATION
        GraphGenerationRecord failedG2NewSparse = new GraphGenerationRecord(
                repo, "g3", "job-3", "sparse-gen-2", "sha-2", 3L,
                GraphGenerationStatus.INCOHERENT, false, "Parser crashed", false, 0, 0);
        JdbcTemplate incoherentNewSparseJdbc = new JdbcTemplate() {
            @Override public void execute(String sql) {}
            @Override public javax.sql.DataSource getDataSource() { return mock(javax.sql.DataSource.class); }
            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
                try {
                    List<T> rows = new ArrayList<>();
                    for (GraphGenerationRecord rec : List.of(failedG2NewSparse, activeG1)) {
                        rows.add(rowMapper.mapRow(mockGenerationResultSet(rec), rows.size()));
                    }
                    return rows;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };
        CodeGraphStore incoherentStore = new CodeGraphStore(incoherentNewSparseJdbc);
        GraphCoherenceResult incoherentRes = incoherentStore.assessCoherence(repo, "sparse-gen-2");
        assertEquals("INCOHERENT", incoherentRes.status());
        assertFalse(incoherentRes.isStaleSparseGeneration());
        assertFalse(incoherentStore.isStaleForSparseGeneration(repo, "sparse-gen-2"));

        // 4. cleanupAbandonedSessions(Duration.ZERO) skips DDL if graph tables are absent, and deletes STAGING rows across repos when present
        JdbcTemplate noTableJdbc = mock(JdbcTemplate.class);
        javax.sql.DataSource noTableDs = mock(javax.sql.DataSource.class);
        java.sql.Connection noTableConn = mock(java.sql.Connection.class);
        java.sql.DatabaseMetaData noTableMeta = mock(java.sql.DatabaseMetaData.class);
        java.sql.ResultSet emptyRs = mock(java.sql.ResultSet.class);
        when(emptyRs.next()).thenReturn(false);
        when(noTableMeta.getTables(any(), any(), anyString(), any())).thenReturn(emptyRs);
        when(noTableConn.getMetaData()).thenReturn(noTableMeta);
        when(noTableDs.getConnection()).thenReturn(noTableConn);
        when(noTableJdbc.getDataSource()).thenReturn(noTableDs);
        when(noTableJdbc.execute(any(org.springframework.jdbc.core.ConnectionCallback.class))).thenAnswer(inv ->
                ((org.springframework.jdbc.core.ConnectionCallback<?>) inv.getArgument(0)).doInConnection(noTableConn));
        assertEquals(0, new CodeGraphStore(noTableJdbc).cleanupAbandonedSessions(java.time.Duration.ZERO));
        verify(noTableJdbc, never()).execute(contains("CREATE TABLE"));

        JdbcTemplate stagingJdbc = mock(JdbcTemplate.class);
        javax.sql.DataSource stagingDs = mock(javax.sql.DataSource.class);
        java.sql.Connection stagingConn = mock(java.sql.Connection.class);
        java.sql.DatabaseMetaData stagingMeta = mock(java.sql.DatabaseMetaData.class);
        java.sql.ResultSet presentRs = mock(java.sql.ResultSet.class);
        when(presentRs.next()).thenReturn(true, false, true, false, true, false);
        when(stagingMeta.getTables(any(), any(), anyString(), any())).thenReturn(presentRs);
        when(stagingConn.getMetaData()).thenReturn(stagingMeta);
        when(stagingDs.getConnection()).thenReturn(stagingConn);
        when(stagingJdbc.getDataSource()).thenReturn(stagingDs);
        when(stagingJdbc.execute(any(org.springframework.jdbc.core.ConnectionCallback.class))).thenAnswer(inv ->
                ((org.springframework.jdbc.core.ConnectionCallback<?>) inv.getArgument(0)).doInConnection(stagingConn));
        when(stagingJdbc.queryForList(contains("status = 'STAGING'"), eq(String.class)))
                .thenReturn(List.of("repo-1", "repo-2"));
        when(stagingJdbc.update(contains("DELETE FROM code_graph_generations"))).thenReturn(2);
        when(stagingJdbc.update(contains("DELETE FROM code_graph_edges"), anyString())).thenReturn(1);
        when(stagingJdbc.update(contains("DELETE FROM code_graph_nodes"), anyString())).thenReturn(1);

        CodeGraphStore cleanupStore = new CodeGraphStore(stagingJdbc);
        int cleaned = cleanupStore.cleanupAbandonedSessions(java.time.Duration.ZERO);
        assertEquals(6, cleaned);
        verify(stagingJdbc).update(contains("DELETE FROM code_graph_generations"));
    }

    @Test
    @DisplayName("Pass 2: expandConnectedNodesWithFrontier enforces pre/post sparse coherence and discards hits on mid-retrieval swap")
    void testFrontierCoherenceInvalidationMidRetrievalDiscardsHits() {
        String repo = "frontier-coherence-repo";
        LuceneGenerationStore lucene = mock(LuceneGenerationStore.class);
        when(lucene.hasCurrentPointerFile(repo)).thenReturn(true);
        when(lucene.isGenerationReady(repo)).thenReturn(true);
        // Sparse flips from g1 before traversal to g2 after traversal
        when(lucene.getCurrentGeneration(repo))
                .thenReturn(Optional.of("g1"))
                .thenReturn(Optional.of("g2"));

        CodeGraphStore store = mock(CodeGraphStore.class);
        when(store.assessCoherence(repo, "g1"))
                .thenReturn(GraphCoherenceResult.coherent("graph-g1", "g1"));
        when(store.traverseGeneration(eq(repo), eq("graph-g1"), anyCollection(), anyCollection(), any(), eq(true)))
                .thenReturn(List.of(new GraphTraversalHit("h1", 0.9, 1, null, List.of("A -[CALLS]-> B"),
                        List.of(), 0.9, 1, "graph-g1")));

        CodeGraphService svc = new CodeGraphService(new CodeGraphExtractor(), store, lucene);
        var plan = com.shravan.astra.service.retrieval.StructuralQueryPlanner.plan(
                "Who calls Svc.run()?", com.shravan.astra.model.retrieval.QueryIntent.RELATIONSHIP);
        List<WeightedGraphSeed> seeds = List.of(new WeightedGraphSeed("s1", 0.95));

        CodeGraphService.GraphRetrievalOutcome outcome = svc.expandConnectedNodesWithFrontier(
                repo, plan, seeds, new GraphTraversalOptions(3, 0.85, 0.25, 2, 16, 50, 10));
        assertFalse(outcome.isUsable(), "Sparse generation swap mid-traversal must fail coherence");
        assertEquals("GENERATION_MISMATCH", outcome.coherence().status());
        assertTrue(outcome.hits().isEmpty(), "Failed coherence must discard all traversal hits");
        assertTrue(outcome.neighborNodeIds().isEmpty());

        // Verify 2-hop cap is enforced on plan-driven traversal options even when caller passed maxHops=3
        org.mockito.ArgumentCaptor<GraphTraversalOptions> optsCaptor =
                org.mockito.ArgumentCaptor.forClass(GraphTraversalOptions.class);
        verify(store).traverseGeneration(eq(repo), eq("graph-g1"), anyCollection(), anyCollection(), optsCaptor.capture(), eq(true));
        assertEquals(2, optsCaptor.getValue().maxHops(), "Plan-driven traversal must cap depth at 2 hops");
        assertEquals(EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING, optsCaptor.getValue().relationPolicy());
    }

    @Test
    @DisplayName("CodeGraphStore SQL fallback splits source/target predicates via UNION ALL, deduplicates edges, excludes self-loops, and paginates cursors")
    void testSqlFallbackUnionAllPaginationDeduplicationAndDistinctDegrees() {
        String repo = "repo-union-sql";
        String gen = "gen-sql-1";
        Map<String, GraphNodeRecord> nodeMap = new LinkedHashMap<>();
        nodeMap.put("S", new GraphNodeRecord(repo, gen, "S", "S", "S", null, "CLASS", "p", "S", "S", "S", "S", "src/main/java/S.java", 1, 5, null, List.of(), List.of()));
        nodeMap.put("B", new GraphNodeRecord(repo, gen, "B", "B", "B", null, "CLASS", "p", "B", "B", "B", "B", "src/main/java/B.java", 1, 5, null, List.of(), List.of()));

        List<GraphEdgeRecord> allEdges = new ArrayList<>();
        // Bidirectional edges between S and B + self-loop on S -> S (distinct degree of S wrt {B} + 513 N_i nodes)
        allEdges.add(new GraphEdgeRecord(repo, gen, "e-0000-self", "S", "S", GraphEdgeKind.CALLS, "EXACT",
                "S", "S", "src/main/java/S.java", 2, 1, "S", "s()", "", 1, 1.0));
        allEdges.add(new GraphEdgeRecord(repo, gen, "e-0001-sb", "S", "B", GraphEdgeKind.CALLS, "EXACT",
                "S", "B", "src/main/java/S.java", 3, 1, "B", "b()", "", 1, 1.0));
        allEdges.add(new GraphEdgeRecord(repo, gen, "e-0002-bs", "B", "S", GraphEdgeKind.CALLS, "EXACT",
                "B", "S", "src/main/java/B.java", 4, 1, "S", "s()", "", 1, 1.0));
        // 513 incoming edges from unique nodes N_001..N_513 -> S so pagination requires 2 SQL pages (>512)
        for (int i = 1; i <= 513; i++) {
            String nid = String.format("N%03d", i);
            nodeMap.put(nid, new GraphNodeRecord(repo, gen, nid, nid, nid, null, "METHOD", "p", nid, "m", "m()", "m()",
                    "src/main/java/" + nid + ".java", 1, 5, null, List.of(), List.of()));
            allEdges.add(new GraphEdgeRecord(repo, gen, String.format("e-%04d", i + 10), nid, "S", GraphEdgeKind.CALLS, "EXACT",
                    nid, "S", "src/main/java/" + nid + ".java", 5, 1, "S", "s()", "", 1, 1.0));
        }

        List<String> capturedSql = new ArrayList<>();
        List<String> capturedCursors = new ArrayList<>();
        List<Integer> capturedParamCounts = new ArrayList<>();

        JdbcTemplate sqlJdbc = new JdbcTemplate() {
            @Override
            public void execute(String sql) {}

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
                if (sql != null && sql.contains("code_graph_generations")) {
                    return (List<T>) List.of(1);
                }
                return List.of();
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql,
                                     org.springframework.jdbc.core.PreparedStatementSetter pss,
                                     org.springframework.jdbc.core.RowMapper<T> rowMapper) {
                try {
                    List<String[]> arrays = new ArrayList<>();
                    Map<Integer, String> strParams = new HashMap<>();
                    Map<Integer, Integer> intParams = new HashMap<>();
                    Map<Integer, java.sql.Array> arrParams = new HashMap<>();
                    java.sql.Connection conn = mock(java.sql.Connection.class);
                    when(conn.createArrayOf(eq("text"), any(Object[].class))).thenAnswer(inv -> {
                        Object[] objs = inv.getArgument(1);
                        String[] arr = Arrays.copyOf(objs, objs.length, String[].class);
                        arrays.add(arr);
                        return mock(java.sql.Array.class);
                    });
                    java.sql.PreparedStatement ps = mock(java.sql.PreparedStatement.class);
                    when(ps.getConnection()).thenReturn(conn);
                    org.mockito.Mockito.doAnswer(inv -> {
                        strParams.put(inv.getArgument(0), inv.getArgument(1));
                        return null;
                    }).when(ps).setString(anyInt(), any());
                    org.mockito.Mockito.doAnswer(inv -> {
                        intParams.put(inv.getArgument(0), inv.getArgument(1));
                        return null;
                    }).when(ps).setInt(anyInt(), anyInt());
                    org.mockito.Mockito.doAnswer(inv -> {
                        arrParams.put(inv.getArgument(0), inv.getArgument(1));
                        return null;
                    }).when(ps).setArray(anyInt(), any());

                    pss.setValues(ps);

                    if (sql != null && sql.contains("FROM edge_page p")) {
                        capturedSql.add(sql);
                        String repoArg = strParams.get(1);
                        String genArg = strParams.get(2);
                        int maxTier = intParams.get(3);
                        String cursor = strParams.get(5);
                        assertNotNull(arrParams.get(4));
                        assertNotNull(arrParams.get(9));
                        assertEquals(repoArg, strParams.get(6));
                        assertEquals(genArg, strParams.get(7));
                        assertEquals(maxTier, intParams.get(8));
                        assertEquals(cursor, strParams.get(10));
                        assertEquals(maxTier, intParams.get(11));
                        assertEquals(maxTier, intParams.get(12));
                        capturedCursors.add(cursor);
                        capturedParamCounts.add(strParams.size() + intParams.size() + arrParams.size());

                        Set<String> batchIds = Set.of(arrays.get(0));
                        // Simulate UNION ALL (source branch + target branch) then DISTINCT ON (edge_id) ORDER BY edge_id ASC LIMIT 512
                        List<GraphEdgeRecord> unionCandidates = new ArrayList<>();
                        for (GraphEdgeRecord e : allEdges) {
                            if (e.edgeTier() <= maxTier && e.edgeId().compareTo(cursor) > 0 && batchIds.contains(e.sourceNodeId())) {
                                unionCandidates.add(e);
                            }
                        }
                        for (GraphEdgeRecord e : allEdges) {
                            if (e.edgeTier() <= maxTier && e.edgeId().compareTo(cursor) > 0 && batchIds.contains(e.targetNodeId())) {
                                unionCandidates.add(e);
                            }
                        }
                        Map<String, GraphEdgeRecord> distinctByEdgeId = new LinkedHashMap<>();
                        unionCandidates.stream()
                                .sorted(Comparator.comparing(GraphEdgeRecord::edgeId))
                                .forEach(e -> distinctByEdgeId.putIfAbsent(e.edgeId(), e));
                        List<GraphEdgeRecord> page = distinctByEdgeId.values().stream().limit(512).toList();
                        return (List<T>) page;
                    }
                    if (sql != null && sql.contains("AS neighbor_degree")) {
                        Set<String> ids = Set.of(arrays.get(0));
                        Map<String, Set<String>> degMap = new HashMap<>();
                        for (GraphEdgeRecord e : allEdges) {
                            if (!e.sourceNodeId().equals(e.targetNodeId())) {
                                if (ids.contains(e.sourceNodeId())) {
                                    degMap.computeIfAbsent(e.sourceNodeId(), k -> new HashSet<>()).add(e.targetNodeId());
                                }
                                if (ids.contains(e.targetNodeId())) {
                                    degMap.computeIfAbsent(e.targetNodeId(), k -> new HashSet<>()).add(e.sourceNodeId());
                                }
                            }
                        }
                        List<Map.Entry<String, Integer>> rows = new ArrayList<>();
                        degMap.forEach((k, v) -> rows.add(Map.entry(k, v.size())));
                        return (List<T>) rows;
                    }
                    if (sql != null && sql.contains("FROM code_graph_nodes")) {
                        Set<String> ids = Set.of(arrays.get(0));
                        return (List<T>) ids.stream().map(nodeMap::get).filter(Objects::nonNull).toList();
                    }
                    return List.of();
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };

        CodeGraphStore store = new CodeGraphStore(sqlJdbc);
        GraphTraversalOptions opts = new GraphTraversalOptions(
                1, 0.85, 0.0, 2, 1000, 1000, 1000, EdgeTraversalProfile.BALANCED);
        List<GraphTraversalHit> hits = store.traverseGeneration(repo, gen, Set.of("S"), List.of(), opts, false);

        // Verify SQL structure eliminates OR predicates and joins degrees via UNION ALL equality branches
        assertEquals(2, capturedSql.size(), "516 distinct S-incident edges must paginate across 2 pages (512 + 4)");
        String sql = capturedSql.get(0);
        assertFalse(sql.contains("OR target_node_id"), "Must not use OR target_node_id predicate: " + sql);
        assertFalse(sql.contains("OR e.target_node_id"), "Must not use OR e.target_node_id join predicate: " + sql);
        assertTrue(sql.contains("DISTINCT ON (edge_id)"), "Must deduplicate unioned candidate edges on edge_id");
        assertTrue(sql.contains("UNION ALL"), "Must split source and target branches with UNION ALL");
        assertTrue(sql.contains("COUNT(DISTINCT neighbor_id)"), "Must count distinct endpoint neighbors");
        assertEquals(List.of("", "e-0519"), capturedCursors, "Second page cursor must advance to 512th edge_id");
        assertEquals(List.of(12, 12), capturedParamCounts, "Both cursor pages must bind all 12 SQL parameters");

        // Self-loop S->S must be excluded; all 514 distinct neighbors (B + N001..N513) must be returned once each
        assertEquals(514, hits.size(), "Expected B plus N001..N513 (excluding self-loop S->S)");
        assertFalse(hits.stream().anyMatch(h -> "S".equals(h.nodeId())));
        assertEquals(514, hits.stream().map(GraphTraversalHit::nodeId).distinct().count());

        // Verify multi-seed batch containing both S and B deduplicates mutual edges (S->B, B->S) on edge_id
        List<GraphTraversalHit> multiSeedHits = store.traverseGeneration(repo, gen, Set.of("S", "B"), List.of(), opts, false);
        assertEquals(513, multiSeedHits.size(), "Expected N001..N513 when both S and B are seeds (excluding self-loop & seeds)");
        assertEquals(513, multiSeedHits.stream().map(GraphTraversalHit::nodeId).distinct().count());
    }

    private static java.sql.ResultSet mockGenerationResultSet(GraphGenerationRecord rec) throws java.sql.SQLException {
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getString("repository_id")).thenReturn(rec.repositoryId());
        when(rs.getString("generation_id")).thenReturn(rec.generationId());
        when(rs.getString("job_id")).thenReturn(rec.jobId());
        when(rs.getString("sparse_generation_id")).thenReturn(rec.sparseGenerationId());
        when(rs.getString("revision")).thenReturn(rec.revision());
        when(rs.getLong("generation_seq")).thenReturn(rec.generationSeq());
        when(rs.getString("status")).thenReturn(rec.status().name());
        when(rs.getBoolean("coherent")).thenReturn(rec.coherent());
        when(rs.getString("incoherence_reason")).thenReturn(rec.incoherenceReason());
        when(rs.getBoolean("is_active")).thenReturn(rec.active());
        when(rs.getInt("node_count")).thenReturn(rec.nodeCount());
        when(rs.getInt("edge_count")).thenReturn(rec.edgeCount());
        return rs;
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
