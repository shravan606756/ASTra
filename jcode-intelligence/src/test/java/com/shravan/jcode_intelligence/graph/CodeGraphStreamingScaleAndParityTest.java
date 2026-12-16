package com.shravan.jcode_intelligence.graph;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.parser.TypeSolverSupport;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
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
                    edgesByRepoGen
                            .computeIfAbsent(e.repositoryId() + "|" + e.generationId(), k -> new LinkedHashMap<>())
                            .put(e.edgeId(), e);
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
                    return (List<T>) matched;
                }
                if (sql.contains("node_id = ANY (?)")) {
                    Set<String> ids = new HashSet<>(Arrays.asList(((MockSqlArray) params.get(2)).values));
                    return (List<T>) ids.stream().map(nodeMap::get).filter(Objects::nonNull).toList();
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
