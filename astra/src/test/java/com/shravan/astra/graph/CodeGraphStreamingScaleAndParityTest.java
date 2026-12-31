package com.shravan.astra.graph;

import com.shravan.astra.repository.CodeGraphStore;
import com.shravan.astra.repository.Stage1ChunkHydrator;


import com.shravan.astra.config.ChunkingConfig;
import com.shravan.astra.config.EmbeddingQueueConfig;
import com.shravan.astra.config.JavaParserConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.converter.DocumentConverter;
import com.shravan.astra.model.CodeChunk;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphNodeRecord;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.model.graph.WeightedGraphSeed;
import com.shravan.astra.parser.AstVisitor;
import com.shravan.astra.parser.CharBasedBudgetEstimator;
import com.shravan.astra.parser.ChunkGenerator;
import com.shravan.astra.parser.ClassSummaryBuilder;
import com.shravan.astra.parser.EmbeddingBudgetValidator;
import com.shravan.astra.parser.JavaProjectParser;
import com.shravan.astra.parser.JavaSourceDiscovery;
import com.shravan.astra.parser.MetadataExtractor;
import com.shravan.astra.parser.MethodFragmenter;
import com.shravan.astra.parser.PackageSummaryGenerator;
import com.shravan.astra.parser.TypeSolverSupport;
import com.shravan.astra.sparse.mapper.LuceneDocumentMapper;
import com.shravan.astra.sparse.query.LuceneQueryBuilder;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CodeGraphStreamingScaleAndParityTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Stage 2 SlimNodeCatalog + hydrated Lucene streaming produces bit-for-bit identical GraphNodeRecords and GraphEdgeRecords to whole-repo resolveEdges")
    void testStage2StreamingBitForBitParityWithWholeRepoResolution() throws Exception {
        Path projectRoot = tempDir.resolve("parity-repo");
        Path modARoot = projectRoot.resolve("module-a/src/main/java");
        Path modBRoot = projectRoot.resolve("module-b/src/main/java");

        writeJava(modARoot, "com/acme/Processor.java", """
                package com.acme;
                public interface Processor {
                    String handle(String input);
                }
                """);
        writeJava(modARoot, "com/acme/BaseHandler.java", """
                package com.acme;
                public abstract class BaseHandler<T> implements Processor {
                    protected final String prefix = "base";
                    public T echo(T item) { return item; }
                    @Override
                    public String handle(String input) { return prefix + ":" + input; }
                }
                """);
        String bigBody = buildOversizedBody(260);
        writeJava(modARoot, "com/acme/ConcreteHandler.java", """
                package com.acme;
                import java.util.function.Function;
                import java.util.function.Supplier;
                public class ConcreteHandler extends BaseHandler<String> {
                    private final Processor delegate;
                    public ConcreteHandler(Processor delegate) {
                        this.delegate = delegate;
                    }
                    @Override
                    public String echo(String item) {
                        Supplier<ConcreteHandler> ctorRef = () -> new ConcreteHandler(this);
                        Function<String, String> fn = delegate::handle;
                %s
                        return super.echo(fn.apply(item));
                    }
                    public String drive(String raw) {
                        return echo(raw);
                    }
                }
                """.formatted(bigBody));
        writeJava(modARoot, "com/acme/AltProcessor.java", """
                package com.acme;
                public class AltProcessor implements Processor {
                    @Override
                    public String handle(String input) { return input.toUpperCase(); }
                }
                """);
        writeJava(modARoot, "com/acme/SharedBox.java", """
                package com.acme;
                public class SharedBox {
                    public String value() { return "a"; }
                }
                """);
        writeJava(modBRoot, "com/acme/SharedBox.java", """
                package com.acme;
                public class SharedBox {
                    public String value() { return "b"; }
                }
                """);

        List<Path> eligibleFiles = new JavaSourceDiscovery().discover(projectRoot);
        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));

        List<CodeChunk> elementChunks = jpp.parse(projectRoot, eligibleFiles);
        List<CodeChunk> packageChunks = new PackageSummaryGenerator().generatePackageSummaries(elementChunks);
        List<CodeChunk> allChunks = new ArrayList<>(elementChunks);
        allChunks.addAll(packageChunks);
        allChunks.forEach(c -> c.setRepositoryId("repo-parity"));
        assertTrue(allChunks.stream().anyMatch(c -> "METHOD_FRAGMENT".equals(c.getType())));
        assertTrue(allChunks.stream().anyMatch(c -> "FIELD".equals(c.getType())));
        assertTrue(allChunks.stream().anyMatch(c -> "PACKAGE".equals(c.getType())));

        List<Document> docs = new DocumentConverter().convert(allChunks);

        // Publish sparse generation for hydration
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-parity").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        LuceneGenerationStore.StagingSession sparseStaging = luceneStore.stageGeneration("repo-parity", "sha-1");
        String genId = sparseStaging.getGenerationName();
        sparseStaging.writeDocuments(docs);
        luceneStore.publishGeneration(sparseStaging);

        // Extract observations once per parsed CU
        Set<Path> roots = TypeSolverSupport.inferSourceRoots(projectRoot, eligibleFiles);
        var solver = TypeSolverSupport.createTypeSolver(roots);
        var parser = TypeSolverSupport.createJavaParser(solver);
        CodeGraphExtractor extractor = new CodeGraphExtractor(me);
        var ctx = extractor.createContextWithParser(projectRoot, solver, parser, "repo-parity", genId);
        List<CodeGraphExtractor.FileObservations> observations = new ArrayList<>();
        for (Path f : eligibleFiles) {
            var parsed = parser.parse(f);
            assertTrue(parsed.isSuccessful());
            observations.add(extractor.extractFromCompilationUnit(ctx, f, parsed.getResult().orElseThrow()));
        }

        // Classic whole-repo path
        List<GraphNodeRecord> classicNodes = extractor.toGraphNodes("repo-parity", genId, docs);
        List<GraphEdgeRecord> classicEdges = extractor.resolveEdges("repo-parity", genId, classicNodes, observations);
        assertFalse(classicEdges.isEmpty());

        // Stage 2 hydrated + SlimNodeCatalog + batched spillable path (using small batchSize & low spill threshold!)
        InMemoryGraphJdbc graphJdbc = new InMemoryGraphJdbc();
        CodeGraphStore graphStore = new CodeGraphStore(graphJdbc, noopTxManager());
        graphStore.setStageBatchSize(10);
        CodeGraphService graphService = new CodeGraphService(extractor, graphStore, luceneStore, rc);
        graphService.setStage2BatchSize(10);
        graphService.setStage2InMemoryInvocationLimit(2);

        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, null, new EmbeddingQueueConfig(), mapper, rc);
        CodeGraphService.Stage2GraphSession session = graphService.startStage2Session(
                "repo-parity", genId, "job-parity", genId, "sha-1");
        try {
            hydrator.streamStage1Chunks("repo-parity", genId, view -> graphService.ingestStage2ChunkView(session, view));
            for (CodeGraphExtractor.FileObservations obs : observations) {
                graphService.recordStage2FileObservations(session, obs);
            }
            graphService.flushAndStageStage2Edges(session);
            graphService.completeStage2Publication(session);
        } finally {
            luceneStore.close();
        }

        assertTrue(session.isPublished(), "Stage 2 parity session must publish coherently: " + session.getIncoherenceReason());
        assertTrue(session.getNodeFlushBatchCount() >= 2);
        List<GraphNodeRecord> stage2Nodes = graphJdbc.getActiveNodes("repo-parity", genId);
        List<GraphEdgeRecord> stage2Edges = graphJdbc.getActiveEdges("repo-parity", genId);

        assertEquals(new LinkedHashSet<>(classicNodes), new LinkedHashSet<>(stage2Nodes),
                "Stage 2 hydrated nodes must match classic toGraphNodes bit-for-bit");
        assertEquals(new LinkedHashSet<>(classicEdges), new LinkedHashSet<>(stage2Edges),
                "Stage 2 SlimNodeCatalog + spill edges must match classic resolveEdges bit-for-bit");
        assertEquals(classicEdges.size(), stage2Edges.size());
    }

    @Test
    @DisplayName("Stage 2 scales past old node/memory caps in bounded batches, skips snapshotCache above threshold, serves identical uncached SQL results, and enforces LRU cache bound")
    void testAboveCapScaleBatchingSnapshotCacheThresholdAndLruEviction() throws Exception {
        InMemoryGraphJdbc graphJdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(graphJdbc, noopTxManager());
        store.setStageBatchSize(50);
        store.setSnapshotCacheMaxNodes(100);
        store.setSnapshotCacheMaxEdges(200);
        store.setSnapshotCacheMaxRepositories(2);

        CodeGraphExtractor extractor = new CodeGraphExtractor();
        CodeGraphService service = new CodeGraphService(extractor, store);
        service.setStage2BatchSize(50);
        service.setStage2InMemoryInvocationLimit(100);

        // Stream 1,100 nodes (>1000) and >2,000 invocations (forcing spill + 44+ edge batches, well above snapshotCache maxNodes=100)
        String repo = "big-stage2-repo";
        String gen = "gen-big-1";
        CodeGraphService.Stage2GraphSession session = service.startStage2Session(repo, gen, "job-big", "sparse-big", "sha-big");

        List<GraphNodeRecord> syntheticNodes = new ArrayList<>(1100);
        List<CodeGraphExtractor.InvocationObservation> invocations = new ArrayList<>(2200);
        for (int i = 0; i < 550; i++) {
            String className = "Cls" + i;
            String fqn = "com.big." + className;
            String filePath = "src/main/java/com/big/" + className + ".java";
            String typeChunk = fqn + "::CLASS";
            String methodChunk = fqn + "::METHOD::work()";
            syntheticNodes.add(new GraphNodeRecord(
                    repo, gen, "node-t-" + i, typeChunk, typeChunk, null,
                    "CLASS", "com.big", className, className, "public class " + className, className,
                    filePath, 1, 20, null, List.of(), List.of("public")));
            syntheticNodes.add(new GraphNodeRecord(
                    repo, gen, "node-m-" + i, methodChunk, methodChunk, typeChunk,
                    "METHOD", "com.big", className, "work", "public void work()", "work()",
                    filePath, 3, 18, null, List.of(), List.of("public")));
        }

        // Feed through Stage 2 node batcher + per-file invocation batches generating 2,200 distinct call edges
        service.ingestStage2NodesBatch(session, syntheticNodes);
        for (int i = 0; i < 550; i++) {
            String srcFqn = "com.big.Cls" + i;
            String srcMethodChunk = srcFqn + "::METHOD::work()";
            String filePath = "src/main/java/com/big/Cls" + i + ".java";
            List<CodeGraphExtractor.InvocationObservation> fileInvs = new ArrayList<>(4);
            for (int offset = 1; offset <= 4; offset++) {
                int targetIdx = (i + offset) % 550;
                String tgtFqn = "com.big.Cls" + targetIdx;
                fileInvs.add(new CodeGraphExtractor.InvocationObservation(
                        srcMethodChunk, srcFqn, filePath, 5 + offset, offset * 3,
                        GraphEdgeKind.CALLS, "EXACT_SYMBOL_SOLVER",
                        tgtFqn, "work()", "METHOD", tgtFqn,
                        false, false, false, false, false, "callee" + offset + ".work()"));
            }
            invocations.addAll(fileInvs);
            service.recordStage2FileObservations(session, new CodeGraphExtractor.FileObservations(
                    filePath,
                    List.of(),
                    List.of(),
                    fileInvs,
                    List.of()));
        }

        service.flushAndStageStage2Edges(session);
        service.completeStage2Publication(session);

        assertTrue(session.isPublished(), "Above-cap Stage 2 session must succeed cleanly without INCOHERENT abort");
        assertNull(session.getIncoherenceReason());
        assertEquals(1100, session.getPersistedNodeCount());
        assertEquals(2200, session.getPersistedEdgeCount());
        assertTrue(session.getNodeFlushBatchCount() >= 22, "Expected >= 22 bounded node batches, got " + session.getNodeFlushBatchCount());
        assertTrue(session.getEdgeFlushBatchCount() >= 44, "Expected >= 44 bounded edge batches, got " + session.getEdgeFlushBatchCount());

        // Wait briefly for publishGeneration -> warmSnapshotAsync completion (should skip oversized graph!)
        store.warmSnapshotAsync(repo, gen).get(5, TimeUnit.SECONDS);
        assertNull(store.getOrLoadSnapshot(repo, gen), "Oversized generation must skip snapshotCache loading");
        assertTrue(store.isGenerationMarkedOversized(repo, gen));
        assertEquals(0, store.getSnapshotCacheSize());

        // Traversal with useCache=true transparently routes to uncached SQL and matches useCache=false identically
        GraphTraversalOptions opts = new GraphTraversalOptions(
                2, 0.85, 0.25, 1, 16, 50, 10, EdgeTraversalProfile.WORKFLOW_FLOW);
        List<GraphTraversalHit> viaCacheFlag = store.traverseGeneration(
                repo, gen, Set.of("node-m-0"), List.of(), opts, true);
        List<GraphTraversalHit> viaUncachedSql = store.traverseGeneration(
                repo, gen, Set.of("node-m-0"), List.of(), opts, false);
        assertEquals(viaUncachedSql, viaCacheFlag);
        assertFalse(viaCacheFlag.isEmpty());
        assertEquals(0, store.getSnapshotCacheSize());

        // Disable background snapshot warming before controlled LRU loads so async warm tasks cannot alter LRU access order
        store.shutdownSnapshotWarmer();

        // LRU bound check: 3 small repos (below maxNodes=100) with maxRepositories=2 evicts oldest repo
        for (int r = 1; r <= 3; r++) {
            String smallRepo = "small-lru-" + r;
            String smallGen = "g-lru-" + r;
            GraphStagingSession s = store.beginStaging(smallRepo, smallGen, "j-" + r, "sp-" + r, "rev-" + r);
            store.upsertStagedNodes(s, List.of(
                    new GraphNodeRecord(smallRepo, smallGen, "sn-" + r + "-1", "com.s.A::METHOD::m1()",
                            "com.s.A::METHOD::m1()", "com.s.A::CLASS", "METHOD", "com.s", "A", "m1",
                            "void m1()", "m1()", "src/A.java", 1, 5, null, List.of(), List.of()),
                    new GraphNodeRecord(smallRepo, smallGen, "sn-" + r + "-2", "com.s.B::METHOD::m2()",
                            "com.s.B::METHOD::m2()", "com.s.B::CLASS", "METHOD", "com.s", "B", "m2",
                            "void m2()", "m2()", "src/B.java", 1, 5, null, List.of(), List.of())));
            store.upsertStagedEdges(s, List.of(
                    new GraphEdgeRecord(smallRepo, smallGen, "se-" + r, "sn-" + r + "-1", "sn-" + r + "-2",
                            GraphEdgeKind.CALLS, "EXACT", "com.s.A::METHOD::m1()", "com.s.B::METHOD::m2()",
                            "src/A.java", 2, 4, "com.s.B", "m2()", "b.m2()", 1, 1.0)));
            store.publishGeneration(s);
            assertNotNull(store.getOrLoadSnapshot(smallRepo, smallGen));
        }
        assertEquals(2, store.getSnapshotCacheSize(), "snapshotCache must stay bounded at maxRepositories=2 via LRU eviction");
        assertFalse(store.hasCachedSnapshot("small-lru-1", "g-lru-1"), "Oldest small-lru-1 must be LRU-evicted");
        assertTrue(store.hasCachedSnapshot("small-lru-2", "g-lru-2"));
        assertTrue(store.hasCachedSnapshot("small-lru-3", "g-lru-3"));
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Stage 2 callable flags are scoped by normalized declaration path across modules and shared with same-file fragments")
    void testCrossModuleCallableFlagsAndFragmentsScopedByPath() {
        String repo = "repo-flags-scope";
        String gen = "g-flags";
        String pathA = "module-a/src/main/java/com/acme/Worker.java";
        String pathB = "module-b/src/main/java/com/acme/Worker.java";
        String basePathA = "module-a/src/main/java/com/acme/BaseWorker.java";

        List<GraphNodeRecord> nodes = List.of(
                new GraphNodeRecord(repo, gen, "base-t-a", "com.acme.BaseWorker::INTERFACE", "com.acme.BaseWorker::INTERFACE",
                        null, "INTERFACE", "com.acme", "BaseWorker", "BaseWorker", "interface BaseWorker", "BaseWorker",
                        basePathA, 1, 10, null, List.of(), List.of("public")),
                new GraphNodeRecord(repo, gen, "base-m-a", "com.acme.BaseWorker::METHOD::run()", "com.acme.BaseWorker::METHOD::run()",
                        "com.acme.BaseWorker::INTERFACE", "METHOD", "com.acme", "BaseWorker", "run", "void run()", "run()",
                        basePathA, 2, 4, null, List.of(), List.of("public")),
                new GraphNodeRecord(repo, gen, "sub-t-a", "com.acme.Worker::CLASS", "com.acme.Worker::CLASS",
                        null, "CLASS", "com.acme", "Worker", "Worker", "class Worker", "Worker",
                        pathA, 1, 20, null, List.of("com.acme.BaseWorker"), List.of("public")),
                new GraphNodeRecord(repo, gen, "sub-m-a", "com.acme.Worker::METHOD::run()", "com.acme.Worker::METHOD::run()",
                        "com.acme.Worker::CLASS", "METHOD", "com.acme", "Worker", "run", "public void run()", "run()",
                        pathA, 3, 18, null, List.of(), List.of("public")),
                new GraphNodeRecord(repo, gen, "sub-f-a", "com.acme.Worker::METHOD::run()::frag-1", "com.acme.Worker::METHOD::run()",
                        "com.acme.Worker::CLASS", "METHOD_FRAGMENT", "com.acme", "Worker", "run", "public void run()", "run()",
                        pathA, 10, 18, null, List.of(), List.of("public")),
                new GraphNodeRecord(repo, gen, "sub-t-b", "com.acme.Worker::CLASS", "com.acme.Worker::CLASS",
                        null, "CLASS", "com.acme", "Worker", "Worker", "class Worker", "Worker",
                        pathB, 1, 20, null, List.of(), List.of("public")),
                new GraphNodeRecord(repo, gen, "sub-m-b", "com.acme.Worker::METHOD::run()", "com.acme.Worker::METHOD::run()",
                        "com.acme.Worker::CLASS", "METHOD", "com.acme", "Worker", "run", "private void run()", "run()",
                        pathB, 3, 10, null, List.of(), List.of("private"))
        );

        List<CodeGraphExtractor.FileObservations> obs = List.of(
                new CodeGraphExtractor.FileObservations(
                        basePathA,
                        List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                                "com.acme.BaseWorker", true, null, List.of(), List.of(), basePathA, 1)),
                        List.of(new CodeGraphExtractor.CallableModifiersObservation(
                                "com.acme.BaseWorker::METHOD::run()", false, false, false, false, basePathA)),
                        List.of()),
                new CodeGraphExtractor.FileObservations(
                        pathA,
                        List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                                "com.acme.Worker", false, null, List.of("com.acme.BaseWorker"), List.of("com.acme.BaseWorker"), pathA, 1)),
                        List.of(new CodeGraphExtractor.CallableModifiersObservation(
                                "com.acme.Worker::METHOD::run()", false, false, false, false, pathA)),
                        List.of()),
                new CodeGraphExtractor.FileObservations(
                        pathB,
                        List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                                "com.acme.Worker", false, null, List.of(), List.of(), pathB, 1)),
                        List.of(new CodeGraphExtractor.CallableModifiersObservation(
                                "com.acme.Worker::METHOD::run()", false, true, false, false, pathB)),
                        List.of())
        );

        CodeGraphExtractor extractor = new CodeGraphExtractor();
        List<GraphEdgeRecord> edges = extractor.resolveEdges(repo, gen, nodes, obs);
        assertTrue(edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.OVERRIDES
                                && "sub-m-a".equals(e.sourceNodeId())
                                && "base-m-a".equals(e.targetNodeId())),
                "module-a public override must not be suppressed by module-b private declaration with same logicalId");
    }

    @Test
    @DisplayName("Stage 2 deduplicates cross-batch edges on staged key (DO NOTHING) and reports unique persistedEdgeCount when in-memory file set evicts")
    void testBoundedEdgeDedupAndCrossBatchUniqueEdgeCount() {
        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphService service = new CodeGraphService(new CodeGraphExtractor(), store);
        service.setStage2BatchSize(100);
        service.setStage2InMemoryInvocationLimit(10_000);

        String repo = "repo-dedup-count";
        String gen = "gen-dedup";
        CodeGraphService.Stage2GraphSession session = service.startStage2Session(repo, gen, "job-dedup", "sp-dedup", "rev-1");

        String filePath = "src/main/java/com/acme/HugeCaller.java";
        List<GraphNodeRecord> nodes = new ArrayList<>();
        nodes.add(new GraphNodeRecord(repo, gen, "src-t", "com.acme.HugeCaller::CLASS", "com.acme.HugeCaller::CLASS",
                null, "CLASS", "com.acme", "HugeCaller", "HugeCaller", "class HugeCaller", "HugeCaller",
                filePath, 1, 9000, null, List.of(), List.of("public")));
        nodes.add(new GraphNodeRecord(repo, gen, "src-m", "com.acme.HugeCaller::METHOD::drive()", "com.acme.HugeCaller::METHOD::drive()",
                "com.acme.HugeCaller::CLASS", "METHOD", "com.acme", "HugeCaller", "drive", "void drive()", "drive()",
                filePath, 2, 9000, null, List.of(), List.of("public")));
        nodes.add(new GraphNodeRecord(repo, gen, "tgt-t", "com.acme.Callee::CLASS", "com.acme.Callee::CLASS",
                null, "CLASS", "com.acme", "Callee", "Callee", "class Callee", "Callee",
                "src/main/java/com/acme/Callee.java", 1, 20, null, List.of(), List.of("public")));
        nodes.add(new GraphNodeRecord(repo, gen, "tgt-m", "com.acme.Callee::METHOD::step()", "com.acme.Callee::METHOD::step()",
                "com.acme.Callee::CLASS", "METHOD", "com.acme", "Callee", "step", "void step()", "step()",
                "src/main/java/com/acme/Callee.java", 2, 10, null, List.of(), List.of("public")));
        service.ingestStage2NodesBatch(session, nodes);

        // Emit 4,205 unique line invocations followed by a duplicate of line 10 (evicted after > 4,096 entries in seenInCurrentFile)
        List<CodeGraphExtractor.InvocationObservation> invs = new ArrayList<>(4210);
        for (int line = 10; line < 4215; line++) {
            invs.add(new CodeGraphExtractor.InvocationObservation(
                    "com.acme.HugeCaller::METHOD::drive()", "com.acme.HugeCaller", filePath, line, 5,
                    GraphEdgeKind.CALLS, "EXACT_SYMBOL_SOLVER",
                    "com.acme.Callee", "step()", "METHOD", "com.acme.Callee",
                    false, false, false, false, false, "first-" + line));
        }
        invs.add(new CodeGraphExtractor.InvocationObservation(
                "com.acme.HugeCaller::METHOD::drive()", "com.acme.HugeCaller", filePath, 10, 5,
                GraphEdgeKind.CALLS, "EXACT_SYMBOL_SOLVER",
                "com.acme.Callee", "step()", "METHOD", "com.acme.Callee",
                false, false, false, false, false, "duplicate-later-line10"));

        service.recordStage2FileObservations(session, new CodeGraphExtractor.FileObservations(
                filePath, List.of(), List.of(), invs, List.of()));
        service.flushAndStageStage2Edges(session);
        service.completeStage2Publication(session);

        assertTrue(session.isPublished());
        assertEquals(4205, session.getPersistedEdgeCount(),
                "persistedEdgeCount must reflect unique persisted edges rather than sink deliveries");
        GraphEdgeRecord firstLine10 = jdbc.getActiveEdges(repo, gen).stream()
                .filter(e -> e.callLine() == 10)
                .findFirst()
                .orElseThrow();
        assertEquals("first-10", firstLine10.snippet(),
                "First-wins duplicate-selection rule must be preserved across batches via DO NOTHING");
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Stage 2 hierarchy budget degrades graph incoherently before full index allocation independently of invocation spill limit")
    void testStage2HierarchyBudgetDegradesBeforeEdgeResolution() {
        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphService service = new CodeGraphService(new CodeGraphExtractor(), store);
        service.setStage2InMemoryInvocationLimit(100_000);
        service.setStage2HierarchyMemoryBudgetBytes(300L);

        String repo = "repo-hier-budget";
        String gen = "gen-hier-budget";
        CodeGraphService.Stage2GraphSession session = service.startStage2Session(repo, gen, "job-hb", "sp-hb", "rev-hb");

        for (int i = 0; i < 10 && session.isCoherentSoFar(); i++) {
            service.recordStage2FileObservations(session, new CodeGraphExtractor.FileObservations(
                    "src/main/java/com/acme/T" + i + ".java",
                    List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                            "com.acme.T" + i, false, "com.acme.Base",
                            List.of("com.acme.I1", "com.acme.I2"),
                            List.of("com.acme.Base", "com.acme.I1", "com.acme.I2"),
                            "src/main/java/com/acme/T" + i + ".java", 1)),
                    List.of(), List.of(), List.of()));
        }

        assertFalse(session.isCoherentSoFar(),
                "Exceeding independent hierarchy budget must mark Stage 2 graph incoherent before edge staging");
        assertNotNull(session.getIncoherenceReason());
        service.flushAndStageStage2Edges(session);
        service.completeStage2Publication(session);
        assertFalse(session.isPublished());
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Missing or truncated Stage 2 invocation spill aborts edge staging and blocks graph publication")
    void testCorruptedOrMissingInvocationSpillFailsStage2Publication() throws Exception {
        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphService service = new CodeGraphService(new CodeGraphExtractor(), store);
        service.setStage2InMemoryInvocationLimit(1);

        String repo = "repo-spill-corrupt";
        String gen = "gen-spill-corrupt";
        CodeGraphService.Stage2GraphSession session = service.startStage2Session(repo, gen, "job-sp", "sp-sp", "rev-sp");

        String filePath = "src/main/java/com/acme/Caller.java";
        service.ingestStage2NodesBatch(session, List.of(
                new GraphNodeRecord(repo, gen, "n1", "com.acme.Caller::CLASS", "com.acme.Caller::CLASS",
                        null, "CLASS", "com.acme", "Caller", "Caller", "class Caller", "Caller",
                        filePath, 1, 20, null, List.of(), List.of()),
                new GraphNodeRecord(repo, gen, "n2", "com.acme.Caller::METHOD::go()", "com.acme.Caller::METHOD::go()",
                        "com.acme.Caller::CLASS", "METHOD", "com.acme", "Caller", "go", "void go()", "go()",
                        filePath, 2, 10, null, List.of(), List.of())
        ));
        service.recordStage2FileObservations(session, new CodeGraphExtractor.FileObservations(
                filePath,
                List.of(),
                List.of(),
                List.of(
                        new CodeGraphExtractor.InvocationObservation(
                                "com.acme.Caller::METHOD::go()", "com.acme.Caller", filePath, 3, 5,
                                GraphEdgeKind.CALLS, "EXACT", "com.acme.Caller", "go()", "METHOD",
                                "com.acme.Caller", false, false, false, false, false, "go()"),
                        new CodeGraphExtractor.InvocationObservation(
                                "com.acme.Caller::METHOD::go()", "com.acme.Caller", filePath, 4, 5,
                                GraphEdgeKind.CALLS, "EXACT", "com.acme.Caller", "go()", "METHOD",
                                "com.acme.Caller", false, false, false, false, false, "go()")),
                List.of()));

        var spillField = CodeGraphService.Stage2GraphSession.class.getDeclaredField("invocationSpillPath");
        spillField.setAccessible(true);
        Path spillPath = (Path) spillField.get(session);
        assertNotNull(spillPath);
        assertTrue(Files.exists(spillPath));

        // Corrupt spill file by deleting it before flushAndStageStage2Edges
        Files.deleteIfExists(spillPath);

        service.flushAndStageStage2Edges(session);
        assertFalse(session.isCoherentSoFar(), "Missing invocation spill must mark Stage 2 session incoherent");
        service.completeStage2Publication(session);
        assertFalse(session.isPublished(), "Missing invocation spill must block graph publication");
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Spill-writer cleanup closes underlying stream directly even when flush fails and clears reference")
    void testSpillWriterCleanupClosesStreamDirectlyWhenFlushFails() throws Exception {
        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphService service = new CodeGraphService(new CodeGraphExtractor(), store);

        CodeGraphService.Stage2GraphSession session = service.startStage2Session(
                "repo-spill-close", "gen-spill-close", "job-sc", "sp-sc", "rev-sc");

        AtomicBoolean underlyingClosed = new AtomicBoolean(false);
        java.io.OutputStream failingOnFlushUnderlying = new java.io.OutputStream() {
            @Override
            public void write(int b) {}

            @Override
            public void flush() throws IOException {
                throw new IOException("Simulated flush failure");
            }

            @Override
            public void close() throws IOException {
                underlyingClosed.set(true);
            }
        };

        var spillOutField = CodeGraphService.Stage2GraphSession.class.getDeclaredField("invocationSpillOut");
        spillOutField.setAccessible(true);
        spillOutField.set(session, new java.io.DataOutputStream(failingOnFlushUnderlying));

        service.flushAndStageStage2Edges(session);
        assertTrue(underlyingClosed.get(),
                "closeSpillWriterOrThrowLocked must invoke close() directly so underlying stream is closed even when flush throws");
        assertNull(spillOutField.get(session), "invocationSpillOut reference must be cleared");
        assertFalse(session.isCoherentSoFar(), "Spill close failure must mark session incoherent");
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("SlimNodeCatalog retains compact FIELD projection for resolveSourceNode so field initializer edges emit field UUID")
    void testFieldInitializerInvocationResolvesToFieldUuidInStage2() throws Exception {
        Path projectRoot = tempDir.resolve("field-init-repo");
        Path src = projectRoot.resolve("src/main/java/com/acme");
        Files.createDirectories(src);
        Files.writeString(src.resolve("DepClient.java"), """
                package com.acme;
                public class DepClient {
                    public DepClient() {}
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(src.resolve("OrderOwner.java"), """
                package com.acme;
                public class OrderOwner {
                    private final DepClient client = new DepClient();
                }
                """, StandardCharsets.UTF_8);

        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));

        String repo = "repo-field-init";
        String gen = "gen-field-init";
        List<CodeChunk> chunks = jpp.parse(projectRoot);
        chunks.forEach(c -> c.setRepositoryId(repo));
        List<Document> docs = new DocumentConverter().convert(chunks);

        CodeGraphExtractor extractor = new CodeGraphExtractor(me);
        List<GraphNodeRecord> nodes = extractor.toGraphNodes(repo, gen, docs);
        GraphNodeRecord fieldNode = nodes.stream()
                .filter(n -> "FIELD".equals(n.nodeType()) && "client".equals(n.elementName()))
                .findFirst()
                .orElseThrow();

        CodeGraphExtractor.SlimNodeCatalog catalog = CodeGraphExtractor.SlimNodeCatalog.fromNodes(nodes);
        assertTrue(catalog.byChunkId.containsKey(fieldNode.chunkId()),
                "Compact FIELD projection must be present in byChunkId");
        assertFalse(catalog.byLogicalId.containsKey(fieldNode.chunkId()),
                "FIELD must not be indexed in byLogicalId");
        assertFalse(catalog.typeNodesByFqn.containsKey(fieldNode.chunkId()),
                "FIELD must not be added to typeNodesByFqn");
        assertNull(catalog.findCallableNode("com.acme.OrderOwner", "FIELD", "client", fieldNode.filePath(), "com.acme"),
                "FIELD must not be added to callablesByOwnerAndKey");
        assertEquals(2, catalog.methodsByOwnerFqn.getOrDefault("com.acme.OrderOwner", List.of()).size() + 2,
                "FIELD must not pollute methodsByOwnerFqn");
        assertTrue(catalog.methodsByOwnerFqn.getOrDefault("com.acme.OrderOwner", List.of()).isEmpty(),
                "OrderOwner without methods must have no entries in methodsByOwnerFqn");

        List<Path> javaFiles = new JavaSourceDiscovery().discover(projectRoot);
        List<CodeGraphExtractor.FileObservations> obs = extractor.extractObservationsAll(projectRoot, javaFiles, repo, gen);
        List<GraphEdgeRecord> wholeRepoEdges = extractor.resolveEdges(repo, gen, nodes, obs);

        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphService service = new CodeGraphService(extractor, store);
        CodeGraphService.Stage2GraphSession session = service.startStage2Session(repo, gen, "job-fi", "sp-fi", "rev-fi");
        service.ingestStage2NodesBatch(session, nodes);
        obs.forEach(fo -> service.recordStage2FileObservations(session, fo));
        service.flushAndStageStage2Edges(session);
        service.completeStage2Publication(session);

        List<GraphEdgeRecord> stage2Edges = jdbc.getActiveEdges(repo, gen);
        assertEquals(Set.copyOf(wholeRepoEdges), Set.copyOf(stage2Edges));
        assertTrue(stage2Edges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.CONSTRUCTOR_CALL
                                && fieldNode.nodeId().equals(e.sourceNodeId())
                                && "DepClient()".equals(e.calleeIdentityKey())),
                "Field initializer call edge must use the FIELD node UUID as sourceNodeId");
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Stage 2 override memory budget degrades graph incoherently independently of hierarchy and invocation budgets")
    void testStage2OverrideBudgetDegradesBeforeEdgeResolution() {
        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphService service = new CodeGraphService(new CodeGraphExtractor(), store);
        service.setStage2InMemoryInvocationLimit(100_000);
        service.setStage2HierarchyMemoryBudgetBytes(10_000_000L);
        service.setStage2OverrideMemoryBudgetBytes(300L);

        String repo = "repo-ov-budget";
        String gen = "gen-ov-budget";
        CodeGraphService.Stage2GraphSession session = service.startStage2Session(repo, gen, "job-ob", "sp-ob", "rev-ob");

        for (int i = 0; i < 10 && session.isCoherentSoFar(); i++) {
            String path = "src/main/java/com/acme/Sub" + i + ".java";
            service.recordStage2FileObservations(session, new CodeGraphExtractor.FileObservations(
                    path,
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(new CodeGraphExtractor.OverrideRelationObservation(
                            "com.acme.Sub" + i + "::METHOD::m()",
                            "com.acme.Sub" + i,
                            "com.acme.Base",
                            "m()",
                            path))));
        }

        assertFalse(session.isCoherentSoFar(),
                "Exceeding independent override budget must mark Stage 2 graph incoherent before edge staging");
        assertNotNull(session.getIncoherenceReason());
        assertTrue(session.getIncoherenceReason().contains("override retention budget"));
        service.flushAndStageStage2Edges(session);
        service.completeStage2Publication(session);
        assertFalse(session.isPublished());
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Stage 2 retains bridge ancestry across excluded intermediate type so Root.step() dispatches to Leaf.step() without indexing Mid")
    void testStage2RetainsAncestryAcrossExcludedIntermediateType() throws Exception {
        Path allSrc = tempDir.resolve("bridge-all");
        writeJava(allSrc, "src/main/java/com/acme/Root.java", """
                package com.acme;
                public class Root {
                    public void step() {}
                }
                """);
        writeJava(allSrc, "src/main/java/com/acme/Mid.java", """
                package com.acme;
                public class Mid extends Root {
                }
                """);
        writeJava(allSrc, "src/main/java/com/acme/Leaf.java", """
                package com.acme;
                public class Leaf extends Mid {
                    @Override
                    public void step() {}
                }
                """);
        writeJava(allSrc, "src/main/java/com/acme/Caller.java", """
                package com.acme;
                public class Caller {
                    public void drive(Root root) {
                        root.step();
                    }
                }
                """);

        // Index only Root, Leaf, and Caller (excluding Mid as if filtered out), while TypeSolver resolves full source root
        List<Path> indexedFiles = List.of(
                allSrc.resolve("src/main/java/com/acme/Root.java"),
                allSrc.resolve("src/main/java/com/acme/Leaf.java"),
                allSrc.resolve("src/main/java/com/acme/Caller.java"));

        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));

        String repo = "repo-bridge";
        String gen = "gen-bridge";
        List<CodeChunk> chunks = new ArrayList<>(jpp.parse(allSrc, indexedFiles));
        chunks.forEach(c -> c.setRepositoryId(repo));
        List<Document> docs = new DocumentConverter().convert(chunks);

        CodeGraphExtractor extractor = new CodeGraphExtractor(me);
        var solver = TypeSolverSupport.createTypeSolver(TypeSolverSupport.inferSourceRoots(allSrc, List.of(
                allSrc.resolve("src/main/java/com/acme/Root.java"),
                allSrc.resolve("src/main/java/com/acme/Mid.java"),
                allSrc.resolve("src/main/java/com/acme/Leaf.java"),
                allSrc.resolve("src/main/java/com/acme/Caller.java"))));
        var parser = TypeSolverSupport.createJavaParser(solver);
        var ctx = extractor.createContextWithParser(allSrc, solver, parser, repo, gen);

        List<CodeGraphExtractor.FileObservations> obs = new ArrayList<>();
        for (Path f : indexedFiles) {
            var parsed = parser.parse(f);
            assertTrue(parsed.isSuccessful());
            obs.add(extractor.extractFromCompilationUnit(ctx, f, parsed.getResult().orElseThrow()));
        }

        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphService service = new CodeGraphService(extractor, store);
        CodeGraphService.Stage2GraphSession session = service.startStage2Session(repo, gen, "job-br", "sp-br", "rev-br");

        List<GraphNodeRecord> nodes = extractor.toGraphNodes(repo, gen, docs);
        service.ingestStage2NodesBatch(session, nodes);
        obs.forEach(fo -> service.recordStage2FileObservations(session, fo));
        service.flushAndStageStage2Edges(session);
        service.completeStage2Publication(session);

        assertTrue(session.isPublished(), "Session must publish coherently");
        List<GraphNodeRecord> activeNodes = jdbc.getActiveNodes(repo, gen);
        List<GraphEdgeRecord> activeEdges = jdbc.getActiveEdges(repo, gen);

        assertTrue(activeNodes.stream().noneMatch(n -> "Mid".equals(n.className())),
                "Excluded intermediate type Mid must not have a graph node");
        assertTrue(activeEdges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.OVERRIDES
                                && "Leaf.step()".equals(e.sourceNodeId() != null ? activeNodes.stream()
                                        .filter(n -> n.nodeId().equals(e.sourceNodeId()))
                                        .map(n -> n.className() + "." + n.identityKey())
                                        .findFirst().orElse("") : "")),
                "Leaf.step() must emit OVERRIDES edge across excluded Mid to Root.step()");
        assertTrue(activeEdges.stream().anyMatch(e ->
                        e.edgeKind() == GraphEdgeKind.CALLS
                                && "OVERRIDE_FAN_OUT".equals(e.resolutionMode())
                                && activeNodes.stream().anyMatch(n ->
                                        n.nodeId().equals(e.targetNodeId())
                                                && "Leaf".equals(n.className())
                                                && "step".equals(n.elementName()))),
                "Caller.drive(Root) must dispatch across excluded Mid to Leaf.step()");
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Step 1 Gate: Stage 2 cyclic inheritance terminates without StackOverflowError and preserves bit-for-bit graph parity")
    void testStage2CyclicInheritanceTerminatesWithoutStackOverflowAndPreservesParity() {
        String repo = "repo-cyclic-inherit";
        String gen = "gen-cyclic-1";

        List<GraphNodeRecord> nodes = List.of(
                new GraphNodeRecord(repo, gen, "ca-t", "com.cyc.CycleA::CLASS", "com.cyc.CycleA::CLASS",
                        null, "CLASS", "com.cyc", "CycleA", "CycleA", "class CycleA extends CycleB", "CycleA",
                        "src/main/java/com/cyc/CycleA.java", 1, 10, null, List.of("com.cyc.CycleB"), List.of("public")),
                new GraphNodeRecord(repo, gen, "ca-m", "com.cyc.CycleA::METHOD::ping()", "com.cyc.CycleA::METHOD::ping()",
                        "com.cyc.CycleA::CLASS", "METHOD", "com.cyc", "CycleA", "ping", "public void ping()", "ping()",
                        "src/main/java/com/cyc/CycleA.java", 3, 6, null, List.of(), List.of("public")),
                new GraphNodeRecord(repo, gen, "cb-t", "com.cyc.CycleB::CLASS", "com.cyc.CycleB::CLASS",
                        null, "CLASS", "com.cyc", "CycleB", "CycleB", "class CycleB extends CycleA", "CycleB",
                        "src/main/java/com/cyc/CycleB.java", 1, 10, null, List.of("com.cyc.CycleA"), List.of("public")),
                new GraphNodeRecord(repo, gen, "cb-m", "com.cyc.CycleB::METHOD::ping()", "com.cyc.CycleB::METHOD::ping()",
                        "com.cyc.CycleB::CLASS", "METHOD", "com.cyc", "CycleB", "ping", "public void ping()", "ping()",
                        "src/main/java/com/cyc/CycleB.java", 3, 6, null, List.of(), List.of("public")),
                new GraphNodeRecord(repo, gen, "ix-t", "com.cyc.IfaceX::INTERFACE", "com.cyc.IfaceX::INTERFACE",
                        null, "INTERFACE", "com.cyc", "IfaceX", "IfaceX", "interface IfaceX extends IfaceY", "IfaceX",
                        "src/main/java/com/cyc/IfaceX.java", 1, 5, null, List.of("com.cyc.IfaceY"), List.of("public")),
                new GraphNodeRecord(repo, gen, "iy-t", "com.cyc.IfaceY::INTERFACE", "com.cyc.IfaceY::INTERFACE",
                        null, "INTERFACE", "com.cyc", "IfaceY", "IfaceY", "interface IfaceY extends IfaceX", "IfaceY",
                        "src/main/java/com/cyc/IfaceY.java", 1, 5, null, List.of("com.cyc.IfaceX"), List.of("public"))
        );

        List<CodeGraphExtractor.FileObservations> observations = List.of(
                new CodeGraphExtractor.FileObservations(
                        "src/main/java/com/cyc/CycleA.java",
                        List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                                "com.cyc.CycleA", false, "com.cyc.CycleB",
                                List.of("com.cyc.IfaceX"),
                                List.of("com.cyc.CycleB", "com.cyc.CycleA", "com.cyc.IfaceX", "com.cyc.IfaceY"),
                                "src/main/java/com/cyc/CycleA.java", 1)),
                        List.of(),
                        List.of(),
                        List.of()),
                new CodeGraphExtractor.FileObservations(
                        "src/main/java/com/cyc/CycleB.java",
                        List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                                "com.cyc.CycleB", false, "com.cyc.CycleA",
                                List.of(),
                                List.of("com.cyc.CycleA", "com.cyc.CycleB"),
                                "src/main/java/com/cyc/CycleB.java", 1)),
                        List.of(),
                        List.of(),
                        List.of()),
                new CodeGraphExtractor.FileObservations(
                        "src/main/java/com/cyc/IfaceX.java",
                        List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                                "com.cyc.IfaceX", true, null,
                                List.of("com.cyc.IfaceY"),
                                List.of("com.cyc.IfaceY", "com.cyc.IfaceX"),
                                "src/main/java/com/cyc/IfaceX.java", 1)),
                        List.of(),
                        List.of(),
                        List.of()),
                new CodeGraphExtractor.FileObservations(
                        "src/main/java/com/cyc/IfaceY.java",
                        List.of(new CodeGraphExtractor.TypeHierarchyObservation(
                                "com.cyc.IfaceY", true, null,
                                List.of("com.cyc.IfaceX"),
                                List.of("com.cyc.IfaceX", "com.cyc.IfaceY"),
                                "src/main/java/com/cyc/IfaceY.java", 1)),
                        List.of(),
                        List.of(),
                        List.of())
        );

        CodeGraphExtractor extractor = new CodeGraphExtractor();
        List<GraphEdgeRecord> classicEdges = extractor.resolveEdges(repo, gen, nodes, observations);
        assertFalse(classicEdges.isEmpty(), "Expected reciprocal EXTENDS/IMPLEMENTS/OVERRIDES edges");

        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphService service = new CodeGraphService(extractor, store);
        CodeGraphService.Stage2GraphSession session = service.startStage2Session(repo, gen, "job-cyc", "sp-cyc", "rev-cyc");

        service.ingestStage2NodesBatch(session, nodes);
        for (CodeGraphExtractor.FileObservations fo : observations) {
            service.recordStage2FileObservations(session, fo);
        }
        service.flushAndStageStage2Edges(session);
        service.completeStage2Publication(session);

        assertTrue(session.isPublished(), "Cyclic hierarchy Stage 2 session must terminate and publish coherently");
        List<GraphNodeRecord> stage2Nodes = jdbc.getActiveNodes(repo, gen);
        List<GraphEdgeRecord> stage2Edges = jdbc.getActiveEdges(repo, gen);
        assertEquals(new LinkedHashSet<>(nodes), new LinkedHashSet<>(stage2Nodes));
        assertEquals(new LinkedHashSet<>(classicEdges), new LinkedHashSet<>(stage2Edges),
                "Stage 2 cyclic-inheritance edges must match classic resolveEdges bit-for-bit");
        assertTrue(stage2Edges.stream().anyMatch(e -> e.edgeKind() == GraphEdgeKind.EXTENDS
                && "ca-t".equals(e.sourceNodeId()) && "cb-t".equals(e.targetNodeId())));
        assertTrue(stage2Edges.stream().anyMatch(e -> e.edgeKind() == GraphEdgeKind.EXTENDS
                && "cb-t".equals(e.sourceNodeId()) && "ca-t".equals(e.targetNodeId())));
        assertTrue(stage2Edges.stream().anyMatch(e -> e.edgeKind() == GraphEdgeKind.OVERRIDES));
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Uncached SQL fallback keeps best edge per eligible neighbor without parallel-edge starvation and preserves tie order")
    void testUncachedSqlFallbackCollapsesParallelEdgesAndPreservesBestPerNeighbor() {
        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        String repo = "repo-parallel-sql";
        String gen = "gen-parallel-sql";
        GraphStagingSession st = store.beginStaging(repo, gen, "job-ps", "sp-ps", "rev-ps");

        List<GraphNodeRecord> nodes = List.of(
                new GraphNodeRecord(repo, gen, "S", "com.acme.S::METHOD::go()", "com.acme.S::METHOD::go()",
                        null, "METHOD", "com.acme", "S", "go", "void go()", "go()", "src/S.java", 1, 10, null, List.of(), List.of()),
                new GraphNodeRecord(repo, gen, "A", "com.acme.A::METHOD::hot()", "com.acme.A::METHOD::hot()",
                        null, "METHOD", "com.acme", "A", "hot", "void hot()", "hot()", "src/A.java", 1, 10, null, List.of(), List.of()),
                new GraphNodeRecord(repo, gen, "B", "com.acme.B::METHOD::other()", "com.acme.B::METHOD::other()",
                        null, "METHOD", "com.acme", "B", "other", "void other()", "other()", "src/B.java", 1, 10, null, List.of(), List.of())
        );
        List<GraphEdgeRecord> edges = new ArrayList<>();
        // 800 parallel lower-weight CALLS edges from S -> A plus 1 strongest tie-breaker edge "e-best-a"
        for (int i = 0; i < 800; i++) {
            edges.add(new GraphEdgeRecord(repo, gen, String.format("e-a-%04d", i), "S", "A",
                    GraphEdgeKind.CALLS, "EXACT", "S", "A", "src/S.java", 10 + i, 1, "A", "hot()", "a.hot()", 1, 0.90));
        }
        edges.add(new GraphEdgeRecord(repo, gen, "e-a-best-tie", "S", "A",
                GraphEdgeKind.CALLS, "EXACT", "S", "A", "src/S.java", 5, 1, "A", "hot()", "a.hot()", 1, 0.95));
        edges.add(new GraphEdgeRecord(repo, gen, "e-b-1", "S", "B",
                GraphEdgeKind.CALLS, "EXACT", "S", "B", "src/S.java", 999, 1, "B", "other()", "b.other()", 1, 0.85));

        store.upsertStagedNodes(st, nodes);
        store.upsertStagedEdges(st, edges);
        store.publishGeneration(st);

        GraphTraversalOptions opts = new GraphTraversalOptions(
                1, 0.85, 0.1, 1, 2, 10, 10, EdgeTraversalProfile.BALANCED);
        List<GraphTraversalHit> uncached = store.traverseGeneration(repo, gen, Set.of("S"), List.of(), opts, false);
        assertEquals(List.of("A", "B"), uncached.stream().map(GraphTraversalHit::nodeId).toList(),
                "800 parallel edges to A must not starve B from 2-slot fanout");
        assertEquals(0.95 * 0.85, uncached.get(0).score(), 1e-6,
                "Best parallel edge to A must win");
        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Pass 2: SQL vs cached parity under weighted frontier, cycles, relation policies, and preferential fanout caps")
    void testPass2SqlVsCacheParityWithWeightedFrontierCyclesAndRelationPolicies() {
        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        String repo = "p2-parity";
        String gen = "p2-gen";
        GraphStagingSession st = store.beginStaging(repo, gen, "job-p2", gen, "rev-p2");

        List<GraphNodeRecord> nodes = new ArrayList<>();
        nodes.add(new GraphNodeRecord(repo, gen, "S_STRONG", "S1", "L1", null, "CLASS", "p", "S1", "S1", "S1", "S1", "S1.java", 1, 10, null, List.of(), List.of()));
        nodes.add(new GraphNodeRecord(repo, gen, "S_WEAK", "S2", "L2", null, "CLASS", "p", "S2", "S2", "S2", "S2", "S2.java", 1, 10, null, List.of(), List.of()));
        nodes.add(new GraphNodeRecord(repo, gen, "I_IMPL", "I1", "LI1", null, "CLASS", "p", "I1", "I1", "I1", "I1", "I1.java", 1, 10, null, List.of(), List.of()));
        nodes.add(new GraphNodeRecord(repo, gen, "I_SUB", "I2", "LI2", null, "CLASS", "p", "I2", "I2", "I2", "I2", "I2.java", 1, 10, null, List.of(), List.of()));
        nodes.add(new GraphNodeRecord(repo, gen, "C1", "C1", "LC1", null, "METHOD", "p", "C1", "c1", "c1()", "c1()", "C1.java", 1, 10, null, List.of(), List.of()));
        for (int i = 0; i < 6; i++) {
            String wid = "W_" + i;
            nodes.add(new GraphNodeRecord(repo, gen, wid, wid, "LW" + i, null, "METHOD", "p", wid, "w" + i, "w" + i + "()", "w" + i + "()", wid + ".java", 1, 10, null, List.of(), List.of()));
        }

        List<GraphEdgeRecord> edges = new ArrayList<>();
        // Implementors hierarchy cycle + 2-hop subtype chain into S_STRONG
        edges.add(new GraphEdgeRecord(repo, gen, "e-impl", "I_IMPL", "S_STRONG", GraphEdgeKind.IMPLEMENTS, "EXACT", "I1", "S1", "I1.java", 1, 1, "S1", "S1", "", 1, 0.95));
        edges.add(new GraphEdgeRecord(repo, gen, "e-sub", "I_SUB", "I_IMPL", GraphEdgeKind.EXTENDS, "EXACT", "I2", "I1", "I2.java", 1, 1, "I1", "I1", "", 1, 0.95));
        edges.add(new GraphEdgeRecord(repo, gen, "e-cyc", "S_STRONG", "I_SUB", GraphEdgeKind.EXTENDS, "EXACT", "S1", "I2", "S1.java", 1, 1, "I2", "I2", "", 1, 0.95));
        // Strong outgoing CALLS + corroboration into S_WEAK
        edges.add(new GraphEdgeRecord(repo, gen, "e-call", "S_STRONG", "C1", GraphEdgeKind.CALLS, "DIRECT", "S1", "C1", "S1.java", 5, 1, "C1", "c1()", "", 1, 0.95));
        edges.add(new GraphEdgeRecord(repo, gen, "e-cor", "C1", "S_WEAK", GraphEdgeKind.CALLS, "DIRECT", "C1", "S2", "C1.java", 8, 1, "S2", "S2", "", 1, 0.90));
        // Parallel seed-to-seed edges compete under the same retention policy in SQL and snapshots.
        edges.add(new GraphEdgeRecord(repo, gen, "e-seed-direct", "S_STRONG", "S_WEAK", GraphEdgeKind.CALLS, "DIRECT", "S1", "S2", "S1.java", 5, 1, "S2", "S2", "", 1, 0.95));
        edges.add(new GraphEdgeRecord(repo, gen, "e-seed-parallel", "S_STRONG", "S_WEAK", GraphEdgeKind.INTERFACE_DISPATCH, "DIRECT", "S1", "S2", "S1.java", 5, 1, "S2", "S2", "", 2, 0.55));
        // Weak seed fanout candidates (S_WEAK weight 0.50 gets preferential fanout < maxFanoutPerNode=6)
        for (int i = 0; i < 6; i++) {
            edges.add(new GraphEdgeRecord(repo, gen, "e-w-" + i, "S_WEAK", "W_" + i, GraphEdgeKind.CALLS, "DIRECT", "S2", "W_" + i, "S2.java", 10 + i, 1, "W_" + i, "w" + i + "()", "", 1, 0.90 - i * 0.05));
        }

        store.upsertStagedNodes(st, nodes);
        store.upsertStagedEdges(st, edges);
        store.publishGeneration(st);

        List<WeightedGraphSeed> seeds = List.of(
                new WeightedGraphSeed("S_STRONG", "S_STRONG", "S1", "S1", "S1",
                        WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, 1.0, true),
                new WeightedGraphSeed("S_WEAK", "S_WEAK", "S2", "S2", "S2",
                        WeightedGraphSeed.SeedOrigin.SINGLE_BRANCH_TEXT_MATCH, 0.50, false)
        );

        GraphTraversalOptions implOpts = new GraphTraversalOptions(
                2, 0.85, 0.15, 2, 6, 50, 20,
                EdgeTraversalProfile.HIERARCHY,
                EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_INCOMING,
                seeds, Set.of("S_STRONG"));
        GraphTraversalOptions wfOpts = implOpts
                .withProfile(EdgeTraversalProfile.WORKFLOW_FLOW)
                .withRelationPolicy(EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED);

        store.clearCache();
        List<GraphTraversalHit> implSql = store.traverseGeneration(repo, gen, Set.of("S_STRONG", "S_WEAK"), List.of(), implOpts, false);
        assertNotNull(store.getOrLoadSnapshot(repo, gen));
        List<GraphTraversalHit> implCached = store.traverseGeneration(repo, gen, Set.of("S_STRONG", "S_WEAK"), List.of(), implOpts, true);
        assertEquals(implSql, implCached, "SQL and snapshot cache must match bit-for-bit on IMPLEMENTATIONS_INCOMING with cycles");
        assertTrue(implCached.stream().anyMatch(h -> "I_IMPL".equals(h.nodeId()) && h.hops() == 1));
        assertTrue(implCached.stream().anyMatch(h -> "I_SUB".equals(h.nodeId()) && h.hops() == 2));
        assertFalse(implCached.stream().anyMatch(h -> "C1".equals(h.nodeId())),
                "IMPLEMENTATIONS_INCOMING must exclude CALLS edges");

        List<GraphTraversalHit> wfCached = store.traverseGeneration(repo, gen, Set.of("S_STRONG", "S_WEAK"), List.of(), wfOpts, true);
        List<GraphTraversalHit> wfSql = store.traverseGeneration(repo, gen, Set.of("S_STRONG", "S_WEAK"), List.of(), wfOpts, false);
        assertEquals(wfSql, wfCached, "SQL and snapshot cache must match bit-for-bit on WORKFLOW_MIXED");
        long weakFanoutHits = wfCached.stream().filter(h -> h.nodeId().startsWith("W_")).count();
        assertTrue(weakFanoutHits <= 3, "Weak 0.50 seed fanout must be preferentially scaled below maxFanout=6: got " + weakFanoutHits);

        store.shutdownSnapshotWarmer();
    }

    @Test
    @DisplayName("Nested types, fragmented callables, and synthetic entry methods stay strictly isolated across repos and generations")
    void nestedTypesAndFragmentsStayIsolatedAcrossRepositoriesAndGenerations() {
        InMemoryGraphJdbc jdbc = new InMemoryGraphJdbc();
        CodeGraphStore store = new CodeGraphStore(jdbc, noopTxManager());
        for (String[] target : List.of(
                new String[]{"repo-iso-a", "gen-1"},
                new String[]{"repo-iso-b", "gen-1"},
                new String[]{"repo-iso-a", "gen-2"})) {
            String r = target[0];
            String g = target[1];
            GraphStagingSession st = store.beginStaging(r, g, "job-" + r + "-" + g, g, "rev-1");
            String tag = r + "_" + g;
            GraphNodeRecord typeNode = new GraphNodeRecord(r, g, "type-" + tag,
                    "p.Outer.Inner::CLASS", "p.Outer.Inner::CLASS", "p.Outer::CLASS",
                    "CLASS", "p", "Outer$Inner", "Inner", null, null, "Outer.java", 1, 50, null, List.of(), List.of("public"));
            GraphNodeRecord frag0 = new GraphNodeRecord(r, g, "frag0-" + tag,
                    "p.Outer.Inner::METHOD_FRAGMENT::METHOD::run()#fragment0",
                    "p.Outer.Inner::METHOD::run()", "p.Outer.Inner::CLASS",
                    "METHOD_FRAGMENT", "p", "Outer$Inner", "run#fragment0", "void run()", "run()",
                    "Outer.java", 10, 20, null, List.of(), List.of("public"));
            GraphNodeRecord frag1 = new GraphNodeRecord(r, g, "frag1-" + tag,
                    "p.Outer.Inner::METHOD_FRAGMENT::METHOD::run()#fragment1",
                    "p.Outer.Inner::METHOD::run()", "p.Outer.Inner::CLASS",
                    "METHOD_FRAGMENT", "p", "Outer$Inner", "run#fragment1", "void run()", "run()",
                    "Outer.java", 21, 35, null, List.of(), List.of("public"));
            GraphNodeRecord sink = new GraphNodeRecord(r, g, "sink-" + tag,
                    "p.Sink::METHOD::done()", "p.Sink::METHOD::done()", "p.Sink::CLASS",
                    "METHOD", "p", "Sink", "done", "void done()", "done()",
                    "Sink.java", 1, 10, null, List.of(), List.of("public"));
            GraphNodeRecord leaf = new GraphNodeRecord(r, g, "leaf-" + tag,
                    "p.Leaf::METHOD::end()", "p.Leaf::METHOD::end()", "p.Leaf::CLASS",
                    "METHOD", "p", "Leaf", "end", "void end()", "end()",
                    "Leaf.java", 1, 10, null, List.of(), List.of("public"));
            store.upsertStagedNodes(st, List.of(typeNode, frag0, frag1, sink, leaf));
            store.upsertStagedEdges(st, List.of(
                    new GraphEdgeRecord(r, g, "e1-" + tag, frag1.nodeId(), sink.nodeId(),
                            GraphEdgeKind.CALLS, "DIRECT", frag1.chunkId(), sink.chunkId(),
                            "Outer.java", 25, 1, "Sink", "done()", null, 1, 0.95),
                    new GraphEdgeRecord(r, g, "e2-" + tag, sink.nodeId(), leaf.nodeId(),
                            GraphEdgeKind.CALLS, "DIRECT", sink.chunkId(), leaf.chunkId(),
                            "Sink.java", 5, 1, "Leaf", "end()", null, 1, 0.90)
            ));
            store.publishGeneration(st);
        }

        List<WeightedGraphSeed> seeds = List.of(new WeightedGraphSeed(
                "sym:Outer$Inner", null, "Outer$Inner", "Outer$Inner", "Outer$Inner",
                WeightedGraphSeed.SeedOrigin.SYMBOL_FALLBACK, 0.85, true));
        GraphTraversalOptions wfOpts = new GraphTraversalOptions(
                2, 0.85, 0.10, 2, 10, 50, 20,
                EdgeTraversalProfile.WORKFLOW_FLOW,
                EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED,
                seeds, Set.of());

        store.clearCache();
        List<GraphTraversalHit> sqlHits = store.traverseGeneration(
                "repo-iso-a", "gen-2", Set.of(), List.of("Outer$Inner"), wfOpts, false);
        assertNotNull(store.getOrLoadSnapshot("repo-iso-a", "gen-2"));
        List<GraphTraversalHit> cachedHits = store.traverseGeneration(
                "repo-iso-a", "gen-2", Set.of(), List.of("Outer$Inner"), wfOpts, true);
        assertEquals(cachedHits, sqlHits);
        Set<String> reachedIds = cachedHits.stream().map(GraphTraversalHit::nodeId).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of("sink-repo-iso-a_gen-2", "leaf-repo-iso-a_gen-2"), reachedIds,
                "Traversal must stay strictly scoped to active (repo-iso-a, gen-2): " + reachedIds);
        assertThrows(CodeGraphStore.GenerationUnavailableException.class, () ->
                store.traverseGeneration("repo-iso-a", "gen-1", Set.of(), List.of("Outer$Inner"), wfOpts, false));
        store.shutdownSnapshotWarmer();
    }

    private static String buildOversizedBody(int lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            sb.append("        String s").append(i).append(" = \"line-\" + ").append(i).append(";\n");
        }
        return sb.toString();
    }

    private static void writeJava(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static PlatformTransactionManager noopTxManager() {
        return new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition def) {
                return new SimpleTransactionStatus();
            }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
    }

    /**
     * Thread-safe in-memory JdbcTemplate backing code_graph_generations, code_graph_nodes, and
     * code_graph_edges for end-to-end offline Stage 2 staging, publication, snapshot, and SQL traversal tests.
     */
    @SuppressWarnings("unchecked")
    private static final class InMemoryGraphJdbc extends JdbcTemplate {
        private final AtomicLong seqGen = new AtomicLong(0L);
        private final Map<String, Map<String, MutableGen>> gens = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphNodeRecord>> nodesByRepoGen = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphEdgeRecord>> edgesByRepoGen = new ConcurrentHashMap<>();

        @Override
        public DataSource getDataSource() {
            return mock(DataSource.class);
        }

        @Override
        public void execute(String sql) {}

        List<GraphNodeRecord> getActiveNodes(String repo, String gen) {
            return new ArrayList<>(nodesByRepoGen.getOrDefault(repo + "|" + gen, Map.of()).values());
        }

        List<GraphEdgeRecord> getActiveEdges(String repo, String gen) {
            return new ArrayList<>(edgesByRepoGen.getOrDefault(repo + "|" + gen, Map.of()).values());
        }

        @Override
        public synchronized <T> int[][] batchUpdate(String sql,
                                                    Collection<T> batchArgs,
                                                    int batchSize,
                                                    ParameterizedPreparedStatementSetter<T> pss) {
            for (T item : batchArgs) {
                if (item instanceof GraphNodeRecord n) {
                    nodesByRepoGen
                            .computeIfAbsent(n.repositoryId() + "|" + n.generationId(), k -> new LinkedHashMap<>())
                            .put(n.nodeId(), n);
                } else if (item instanceof GraphEdgeRecord e) {
                    Map<String, GraphEdgeRecord> target = edgesByRepoGen
                            .computeIfAbsent(e.repositoryId() + "|" + e.generationId(), k -> new LinkedHashMap<>());
                    if (sql != null && sql.contains("DO NOTHING")) {
                        target.putIfAbsent(e.edgeId(), e);
                    } else {
                        target.put(e.edgeId(), e);
                    }
                }
            }
            return new int[][]{{batchArgs.size()}};
        }

        @Override
        public synchronized <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            if (sql.contains("SELECT generation_seq FROM code_graph_generations")) {
                MutableGen g = gens.getOrDefault(args[0], Map.of()).get(args[1]);
                return requiredType.cast(g != null ? g.seq : 0L);
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_edges e")) {
                Map<String, GraphNodeRecord> nodes = nodesByRepoGen.getOrDefault(args[0] + "|" + args[1], Map.of());
                Map<String, GraphEdgeRecord> edges = edgesByRepoGen.getOrDefault(args[0] + "|" + args[1], Map.of());
                int dangling = 0;
                for (GraphEdgeRecord e : edges.values()) {
                    if (!nodes.containsKey(e.sourceNodeId()) || !nodes.containsKey(e.targetNodeId())) {
                        dangling++;
                    }
                }
                return requiredType.cast(dangling);
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_nodes")) {
                return requiredType.cast(nodesByRepoGen.getOrDefault(args[0] + "|" + args[1], Map.of()).size());
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_edges")) {
                return requiredType.cast(edgesByRepoGen.getOrDefault(args[0] + "|" + args[1], Map.of()).size());
            }
            return null;
        }

        @Override
        public synchronized List<Map<String, Object>> queryForList(String sql, Object... args) {
            if (sql.contains("SELECT node_count, edge_count FROM code_graph_generations")) {
                MutableGen g = gens.getOrDefault(args[0], Map.of()).get(args[1]);
                if (g != null && g.active && g.coherent && "ACTIVE".equals(g.status)) {
                    return List.of(Map.of("node_count", g.nodeCount, "edge_count", g.edgeCount));
                }
                return List.of();
            }
            return List.of();
        }

        @Override
        public synchronized int update(String sql, Object... args) {
            if (sql.contains("INSERT INTO code_graph_generations")) {
                String repo = (String) args[0];
                String gen = (String) args[1];
                MutableGen row = new MutableGen(repo, gen, (String) args[2], (String) args[3], (String) args[4], seqGen.incrementAndGet());
                gens.computeIfAbsent(repo, k -> new LinkedHashMap<>()).put(gen, row);
                return 1;
            }
            if (sql.contains("SET status = 'SUPERSEDED'")) {
                String repo = (String) args[0];
                String currentGen = (String) args[1];
                for (MutableGen g : gens.getOrDefault(repo, Map.of()).values()) {
                    if (g.active && !currentGen.equals(g.gen)) {
                        g.active = false;
                        g.status = "SUPERSEDED";
                    }
                }
                return 1;
            }
            if (sql.contains("SET status = 'ACTIVE'")) {
                int nodeCount = (Integer) args[0];
                int edgeCount = (Integer) args[1];
                String repo = (String) args[2];
                String gen = (String) args[3];
                MutableGen g = gens.getOrDefault(repo, Map.of()).get(gen);
                if (g != null && "STAGING".equals(g.status)) {
                    g.status = "ACTIVE";
                    g.active = true;
                    g.coherent = true;
                    g.nodeCount = nodeCount;
                    g.edgeCount = edgeCount;
                    return 1;
                }
                return 0;
            }
            return 0;
        }

        @Override
        public synchronized <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("FROM code_graph_generations")) {
                if (sql.contains("SELECT 1")) {
                    String repo = (String) args[0];
                    String gen = (String) args[1];
                    MutableGen g = gens.getOrDefault(repo, Map.of()).get(gen);
                    return (g != null && g.active && g.coherent && "ACTIVE".equals(g.status))
                            ? (List<T>) List.of(1) : List.of();
                }
                String repo = (String) args[0];
                Collection<MutableGen> candidates = args.length >= 2
                        ? Optional.ofNullable(gens.getOrDefault(repo, Map.of()).get((String) args[1])).map(List::of).orElse(List.of())
                        : gens.getOrDefault(repo, Map.of()).values();
                if (candidates.isEmpty()) {
                    return List.of();
                }
                try {
                    List<T> rows = new ArrayList<>();
                    int rowIdx = 0;
                    for (MutableGen g : candidates.stream().sorted(Comparator.comparingLong(x -> x.seq)).toList()) {
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("generation_id")).thenReturn(g.gen);
                        when(rs.getString("job_id")).thenReturn(g.jobId);
                        when(rs.getString("sparse_generation_id")).thenReturn(g.sparseGen);
                        when(rs.getString("revision")).thenReturn(g.revision);
                        when(rs.getLong("generation_seq")).thenReturn(g.seq);
                        when(rs.getString("status")).thenReturn(g.status);
                        when(rs.getBoolean("is_active")).thenReturn(g.active);
                        rows.add(rowMapper.mapRow(rs, rowIdx++));
                    }
                    return rows;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            if (sql.contains("FROM code_graph_nodes")) {
                List<GraphNodeRecord> list = new ArrayList<>(nodesByRepoGen.getOrDefault(args[0] + "|" + args[1], Map.of()).values());
                list.sort(Comparator.comparing(GraphNodeRecord::chunkId).thenComparing(GraphNodeRecord::nodeId));
                return (List<T>) list;
            }
            if (sql.contains("FROM code_graph_edges")) {
                List<GraphEdgeRecord> list = new ArrayList<>(edgesByRepoGen.getOrDefault(args[0] + "|" + args[1], Map.of()).values());
                list.sort(Comparator.comparing(GraphEdgeRecord::sourceNodeId)
                        .thenComparing(GraphEdgeRecord::targetNodeId)
                        .thenComparing(e -> e.edgeKind().name())
                        .thenComparingInt(GraphEdgeRecord::callLine)
                        .thenComparingInt(GraphEdgeRecord::callColumn)
                        .thenComparing(GraphEdgeRecord::edgeId));
                return (List<T>) list;
            }
            return List.of();
        }

        @Override
        public <T> List<T> query(String sql, PreparedStatementSetter pss, RowMapper<T> rowMapper) {
            try {
                List<Object> params = new ArrayList<>();
                Connection c = mock(Connection.class);
                when(c.createArrayOf(org.mockito.ArgumentMatchers.eq("text"),
                        org.mockito.ArgumentMatchers.any(Object[].class))).thenAnswer(inv -> {
                    Object[] objs = inv.getArgument(1);
                    return new MockSqlArray(Arrays.copyOf(objs, objs.length, String[].class));
                });
                PreparedStatement ps = mock(PreparedStatement.class);
                when(ps.getConnection()).thenReturn(c);
                org.mockito.Mockito.doAnswer(inv -> { params.add(inv.getArgument(1)); return null; })
                        .when(ps).setInt(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
                org.mockito.Mockito.doAnswer(inv -> { params.add(inv.getArgument(1)); return null; })
                        .when(ps).setString(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyString());
                org.mockito.Mockito.doAnswer(inv -> { params.add(inv.getArgument(1)); return null; })
                        .when(ps).setArray(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any());
                pss.setValues(ps);

                String repo = String.valueOf(params.get(0));
                String gen = String.valueOf(params.get(1));
                Map<String, GraphNodeRecord> nodeMap = nodesByRepoGen.getOrDefault(repo + "|" + gen, Map.of());
                Map<String, GraphEdgeRecord> edgeMap = edgesByRepoGen.getOrDefault(repo + "|" + gen, Map.of());

                if (sql.contains("AS neighbor_degree")) {
                    int maxTier = (Integer) params.get(2);
                    Set<String> targetNodes = new HashSet<>(Arrays.asList(((MockSqlArray) params.get(3)).values));
                    Map<String, Set<String>> nbrs = new HashMap<>();
                    for (GraphEdgeRecord e : edgeMap.values()) {
                        if (e.edgeTier() <= maxTier && e.edgeWeight() > 0.0 && !e.sourceNodeId().equals(e.targetNodeId())) {
                            if (targetNodes.contains(e.sourceNodeId())) {
                                nbrs.computeIfAbsent(e.sourceNodeId(), k -> new HashSet<>()).add(e.targetNodeId());
                            }
                            if (targetNodes.contains(e.targetNodeId())) {
                                nbrs.computeIfAbsent(e.targetNodeId(), k -> new HashSet<>()).add(e.sourceNodeId());
                            }
                        }
                    }
                    List<Map.Entry<String, Integer>> out = new ArrayList<>();
                    nbrs.forEach((k, v) -> out.add(Map.entry(k, v.size())));
                    return (List<T>) out;
                }
                if (sql.contains("AND edge_tier <= ?")) {
                    int maxTier = (Integer) params.get(2);
                    Set<String> ids = new HashSet<>();
                    params.stream().filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast)
                            .forEach(a -> ids.addAll(Arrays.asList(a.values)));
                    List<GraphEdgeRecord> matched = edgeMap.values().stream()
                            .filter(e -> e.edgeTier() <= maxTier && (ids.contains(e.sourceNodeId()) || ids.contains(e.targetNodeId())))
                            .sorted(Comparator.comparingDouble(GraphEdgeRecord::edgeWeight).reversed()
                                    .thenComparingInt(GraphEdgeRecord::edgeTier)
                                    .thenComparing(e -> e.edgeKind().name())
                                    .thenComparing(GraphEdgeRecord::edgeId))
                            .toList();
                    if (sql.contains("AND edge_id > ?")) {
                        String cursor = (String) params.get(sql.contains("UNION ALL") ? 4 : 5);
                        matched = matched.stream().filter(e -> e.edgeId().compareTo(cursor) > 0)
                                .sorted(Comparator.comparing(GraphEdgeRecord::edgeId)).limit(512).toList();
                    }
                    return (List<T>) matched;
                }
                if (sql.contains("node_id = ANY (?)")) {
                    Set<String> ids = new HashSet<>(Arrays.asList(((MockSqlArray) params.get(2)).values));
                    return (List<T>) ids.stream().map(nodeMap::get).filter(Objects::nonNull).toList();
                }
                if (sql.contains("logical_id = ANY (?)")) {
                    Set<String> logicalIds = new HashSet<>(Arrays.asList(((MockSqlArray) params.get(2)).values));
                    return (List<T>) nodeMap.values().stream()
                            .filter(n -> "METHOD_FRAGMENT".equalsIgnoreCase(n.nodeType())
                                    && n.logicalId() != null && logicalIds.contains(n.logicalId()))
                            .sorted(Comparator.comparingInt(GraphNodeRecord::startLine)
                                    .thenComparing(GraphNodeRecord::chunkId)
                                    .thenComparing(GraphNodeRecord::nodeId))
                            .toList();
                }
                if (sql.contains("parent_chunk_id = ANY (?)")) {
                    List<MockSqlArray> arrays = params.stream()
                            .filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast).toList();
                    Set<String> parents = arrays.size() > 0 ? Set.of(arrays.get(0).values) : Set.of();
                    Set<String> classes = arrays.size() > 1 ? Set.of(arrays.get(1).values) : Set.of();
                    return (List<T>) nodeMap.values().stream()
                            .filter(n -> ("METHOD".equalsIgnoreCase(n.nodeType())
                                            || "METHOD_FRAGMENT".equalsIgnoreCase(n.nodeType()))
                                    && ((n.parentChunkId() != null && parents.contains(n.parentChunkId()))
                                            || (n.className() != null && classes.contains(n.className()))))
                            .sorted(Comparator.comparing(GraphNodeRecord::chunkId).thenComparing(GraphNodeRecord::nodeId))
                            .toList();
                }
                if (sql.contains("element_name = ANY (?)")) {
                    Set<String> syms = new HashSet<>();
                    params.stream().filter(p -> p instanceof MockSqlArray).map(MockSqlArray.class::cast)
                            .forEach(a -> syms.addAll(Arrays.asList(a.values)));
                    return (List<T>) nodeMap.values().stream()
                            .filter(n -> syms.contains(n.elementName()) || syms.contains(n.className()) || syms.contains(n.chunkId()))
                            .sorted(Comparator.comparing(GraphNodeRecord::chunkId).thenComparing(GraphNodeRecord::nodeId))
                            .toList();
                }
                return List.of();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        private static final class MutableGen {
            final String repo;
            final String gen;
            final String jobId;
            final String sparseGen;
            final String revision;
            final long seq;
            String status = "STAGING";
            boolean active = false;
            boolean coherent = true;
            int nodeCount = 0;
            int edgeCount = 0;

            MutableGen(String repo, String gen, String jobId, String sparseGen, String revision, long seq) {
                this.repo = repo;
                this.gen = gen;
                this.jobId = jobId;
                this.sparseGen = sparseGen;
                this.revision = revision;
                this.seq = seq;
            }
        }

        private record MockSqlArray(String[] values) implements Array {
            @Override public String getBaseTypeName() { return "text"; }
            @Override public int getBaseType() { return java.sql.Types.VARCHAR; }
            @Override public Object getArray() { return values; }
            @Override public Object getArray(Map<String, Class<?>> map) { return values; }
            @Override public Object getArray(long index, int count) { return values; }
            @Override public Object getArray(long index, int count, Map<String, Class<?>> map) { return values; }
            @Override public ResultSet getResultSet() { return null; }
            @Override public ResultSet getResultSet(Map<String, Class<?>> map) { return null; }
            @Override public ResultSet getResultSet(long index, int count) { return null; }
            @Override public ResultSet getResultSet(long index, int count, Map<String, Class<?>> map) { return null; }
            @Override public void free() {}
        }
    }
}
