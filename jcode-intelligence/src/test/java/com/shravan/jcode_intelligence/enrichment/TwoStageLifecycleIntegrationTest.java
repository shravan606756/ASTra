package com.shravan.jcode_intelligence.enrichment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.config.VectorStoreConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.dto.request.ChatRequest;
import com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.graph.GraphEdgeKind;
import com.shravan.jcode_intelligence.graph.GraphEdgeRecord;
import com.shravan.jcode_intelligence.graph.GraphGenerationStatus;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentAttemptStatus;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsCalculator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.ArchitectureContextBuilder;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.IndexingService;
import com.shravan.jcode_intelligence.service.QueryIntentClassifier;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.RetrievalReranker;
import com.shravan.jcode_intelligence.service.RetrievalService;
import com.shravan.jcode_intelligence.service.RetrievalStrategySelector;
import com.shravan.jcode_intelligence.service.SymbolExtractor;
import com.shravan.jcode_intelligence.service.calls.CallsService;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.service.impl.IndexingServiceImpl;
import com.shravan.jcode_intelligence.service.impl.RepositoryManagementServiceImpl;
import com.shravan.jcode_intelligence.service.impl.RetrievalServiceImpl;
import com.shravan.jcode_intelligence.sparse.fusion.ReciprocalRankFusion;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * End-to-end two-stage indexing lifecycle integration test:
 * Stage 1 (ABSENT) -> Stage 2 (READY) -> Stage 1 re-index reset (ABSENT + stale isolation)
 * -> Stage 2 recovery (READY) -> inline includeGraph=true failure resilience -> restart cleanup & removeRepository.
 */
class TwoStageLifecycleIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Full lifecycle: Stage 1 (ABSENT) -> Stage 2 (READY, ROUTE_GRAPH) -> Stage 1 re-index (ABSENT reset) -> Stage 2 re-enrich -> includeGraph failure retention -> removal")
    void testEndToEndTwoStageLifecycle() throws Exception {
        Path project = tempDir.resolve("lifecycle-proj");
        Path pkg = project.resolve("src/main/java/com/acme/life");
        Path hookPkg = project.resolve("src/main/java/com/acme/hook");
        Files.createDirectories(pkg);
        Files.createDirectories(hookPkg);
        Files.writeString(pkg.resolve("BillingService.java"), """
                package com.acme.life;
                public class BillingService {
                    private final LedgerClient ledger = new LedgerClient();
                    public void invoice() { ledger.post(); }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("LedgerClient.java"), """
                package com.acme.life;
                public class LedgerClient {
                    public void post() {}
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(hookPkg.resolve("PaymentHook.java"), """
                package com.acme.hook;
                import com.acme.life.BillingService;
                public class PaymentHook {
                    private final BillingService billing = new BillingService();
                    public void onEvent() { billing.invoice(); }
                }
                """, StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-life").toString());
        rc.setSparseEnabled(true);
        rc.setGraphEnabled(true);
        rc.setCallSitesEnabled(true);

        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore sparseStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-life"), sparseStore);

        Map<String, List<Document>> denseByRepo = new ConcurrentHashMap<>();
        LifecycleJdbc jdbc = new LifecycleJdbc(denseByRepo);
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, sparseStore);
        RepositoryConcurrencyManager cm = new RepositoryConcurrencyManager();
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(sparseStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        StructuralEnrichmentService enrichmentService = new StructuralEnrichmentService(
                cm, stateStore, sparseStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());

        RepositoryManagementServiceImpl repoMgmt = new RepositoryManagementServiceImpl(
                jdbc, cm, sparseStore, new EmbeddingQueueConfig(), callSiteStore, graphService, stateStore);

        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser parser = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        DocumentConverter converter = new DocumentConverter();

        VectorStore vectorStore = mock(VectorStore.class);
        AtomicInteger denseAddCount = new AtomicInteger();
        doAnswer(inv -> {
            List<Document> batch = inv.getArgument(0);
            for (Document d : batch) {
                String r = String.valueOf(d.getMetadata().get("repositoryId"));
                denseByRepo.computeIfAbsent(r, k -> Collections.synchronizedList(new ArrayList<>())).add(d);
            }
            denseAddCount.incrementAndGet();
            return null;
        }).when(vectorStore).add(anyList());
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
            SearchRequest req = inv.getArgument(0);
            String query = req.getQuery();
            if (query != null && query.contains("LedgerClient")) {
                return denseByRepo.getOrDefault("life-repo", List.of()).stream()
                        .filter(d -> d.getText().contains("LedgerClient") || "LedgerClient".equals(d.getMetadata().get("className")))
                        .toList();
            }
            List<Document> billingDocs = denseByRepo.getOrDefault("life-repo", List.of()).stream()
                    .filter(d -> query == null || d.getText().contains("BillingService") || d.getText().contains("invoice"))
                    .toList();
            return billingDocs.isEmpty() ? denseByRepo.getOrDefault("life-repo", List.of()) : billingDocs;
        });

        IndexingServiceImpl indexingService = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbc,
                new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(be), cc, repoMgmt, cm,
                null, null, null, null, null,
                sparseStore, null, null, null, stateStore, enrichmentService);

        CallsService callsService = new CallsService(
                callSiteStore, sparseStore, jdbc, null,
                new com.shravan.jcode_intelligence.llm.ResponseFormatter(),
                new IntentRetrievalConfig(), "vector_store", stateStore);

        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        intentConfig.setSimilarityThreshold(0.0);
        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                vectorStore, jdbc, new SymbolExtractor(), intentConfig,
                new ArchitectureContextBuilder(jdbc), new ObjectMapper(), Runnable::run,
                sparseStore, new ReciprocalRankFusion(rc), rc,
                new VectorStoreConfig("public", "vector_store"), new EmbeddingQueueConfig(),
                callSiteStore, graphService, stateStore);
        RetrievalServiceImpl retrievalService = new RetrievalServiceImpl(
                new QueryIntentClassifier() {
                    @Override
                    public QueryIntent classify(String query) {
                        return QueryIntent.RELATIONSHIP;
                    }
                },
                selector,
                new RetrievalReranker(intentConfig),
                new SymbolExtractor(),
                intentConfig,
                rc);

        try {
            String repoId = "life-repo";

            // 1. Pure Stage 1 index -> ABSENT
            int chunks1 = indexingService.indexProject(project.toString(), repoId);
            assertTrue(chunks1 > 0);
            String sparseGen1 = sparseStore.getCurrentGeneration(repoId).orElseThrow();
            RepositoryStatsDTO stats1 = repoMgmt.getRepositoryStats(repoId);
            assertEquals("ABSENT", stats1.getEnrichmentStatus());
            assertEquals("ENRICHMENT_REQUIRED",
                    callsService.lookup(ChatRequest.forCalls("LedgerClient.post", repoId)).getCallLookup().getStatus());
            var diag1 = retrievalService.retrieveWithDiagnostics(
                    "how does BillingService invoice work", 8, repoId, ChatMode.AUTO, RetrievalStrategy.HYBRID);
            assertEquals("SKIPPED_UNENRICHED", diag1.graphStatus());

            // 2. Standalone Stage 2 -> READY (zero vectorWrites, FOUND callers, COHERENT graph)
            int addsBeforeStage2 = denseAddCount.get();
            var enrich1 = enrichmentService.enrich(repoId);
            assertEquals("READY", enrich1.getStatus());
            assertEquals(addsBeforeStage2, denseAddCount.get(), "Stage 2 must not re-embed vectors");
            assertEquals("READY", repoMgmt.getRepositoryStats(repoId).getEnrichmentStatus());
            assertEquals("FOUND",
                    callsService.lookup(ChatRequest.forCalls("LedgerClient.post", repoId)).getCallLookup().getStatus());
            graphStore.warmActiveRepositoriesAsync(5).join();
            var directExpand = graphService.expandConnectedNodes(
                    repoId, List.of(), List.of("LedgerClient", "post"),
                    com.shravan.jcode_intelligence.graph.GraphTraversalOptions.defaults());
            assertFalse(directExpand.hits().isEmpty(),
                    "Expected graph neighbors from LedgerClient.post, got hits=" + directExpand.hits()
                            + ", coherence=" + directExpand.coherence());
            var diag2 = retrievalService.retrieveWithDiagnostics(
                    "who calls LedgerClient.post", 10, repoId, ChatMode.AUTO, RetrievalStrategy.HYBRID);
            assertEquals("COHERENT", diag2.graphStatus());
            assertTrue(diag2.documents().stream().anyMatch(d -> {
                Object routes = d.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
                return routes instanceof Collection<?> c && c.contains(RetrievalConstants.ROUTE_GRAPH);
            }), "Enriched Stage 2 must emit ROUTE_GRAPH hits on RELATIONSHIP query");

            // 3. Re-index Stage 1 with updated code -> resets effective enrichmentStatus to ABSENT
            Files.writeString(pkg.resolve("LedgerClient.java"), """
                    package com.acme.life;
                    public class LedgerClient {
                        public void post() {}
                        public void settle() {}
                    }
                    """, StandardCharsets.UTF_8);
            indexingService.indexProject(project.toString(), repoId);
            String sparseGen2 = sparseStore.getCurrentGeneration(repoId).orElseThrow();
            assertNotEquals(sparseGen1, sparseGen2);
            assertEquals("ABSENT", repoMgmt.getRepositoryStats(repoId).getEnrichmentStatus());
            assertEquals("ENRICHMENT_REQUIRED",
                    callsService.lookup(ChatRequest.forCalls("LedgerClient.post", repoId)).getCallLookup().getStatus(),
                    "Old sparseGen1 call-site store must not serve FOUND after Stage 1 advance");
            var diagAfterReindex = retrievalService.retrieveWithDiagnostics(
                    "who calls LedgerClient.post", 10, repoId, ChatMode.AUTO, RetrievalStrategy.HYBRID);
            assertEquals("SKIPPED_UNENRICHED", diagAfterReindex.graphStatus());

            // 4. Re-enrich Stage 2 -> READY bound to sparseGen2
            var enrich2 = enrichmentService.enrich(repoId);
            assertEquals("READY", enrich2.getStatus());
            assertEquals(sparseGen2, enrich2.getSparseGenerationId());
            assertEquals("READY", repoMgmt.getRepositoryStats(repoId).getEnrichmentStatus());

            // 5. Inline includeGraph=true with failing Stage 2 retains committed Stage 1 & reports FAILED
            StructuralEnrichmentService failingEnrich = mock(StructuralEnrichmentService.class);
            when(failingEnrich.enrichWithWorkspace(eq("inline-fail-repo"), any(Path.class), anyString()))
                    .thenThrow(new IllegalStateException("Simulated Stage 2 inline outage"));
            IndexingServiceImpl inlineFailIndexer = new IndexingServiceImpl(
                    parser, converter, vectorStore, mock(GitService.class), jdbc,
                    new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                    new EmbeddingBudgetValidator(be), cc, repoMgmt, cm,
                    null, null, null, null, null,
                    sparseStore, null, null, null, stateStore, failingEnrich);
            IndexingService.IndexExecutionResult inlineFailRes =
                    inlineFailIndexer.indexProject(project.toString(), "inline-fail-repo", true);
            assertTrue(inlineFailRes.indexedChunksCount() > 0);
            assertEquals("FAILED", inlineFailRes.enrichmentStatus());
            assertTrue(inlineFailRes.enrichmentMessage().contains("Simulated Stage 2 inline outage"));
            assertTrue(sparseStore.getCurrentGeneration("inline-fail-repo").isPresent(),
                    "Stage 1 must stay committed when inline Stage 2 fails");

            // 6. Startup recovery preserves READY while recovering abandoned retry attempt BUILDING -> FAILED,
            //    and flips unenriched BUILDING -> FAILED, then removeRepository cleans repository_enrichment_state
            stateStore.tryMarkBuilding(repoId, sparseGen2);
            assertEquals("READY", repoMgmt.getRepositoryStats(repoId).getEnrichmentStatus());
            assertEquals(EnrichmentAttemptStatus.BUILDING,
                    stateStore.findByRepositoryId(repoId).orElseThrow().attemptStatus());
            assertEquals(1, stateStore.recoverAbandonedBuildingStates());
            assertEquals("READY", repoMgmt.getRepositoryStats(repoId).getEnrichmentStatus());
            assertEquals(EnrichmentAttemptStatus.FAILED,
                    stateStore.findByRepositoryId(repoId).orElseThrow().attemptStatus());
            assertEquals("FOUND",
                    callsService.lookup(ChatRequest.forCalls("LedgerClient.post", repoId)).getCallLookup().getStatus());

            String inlineFailSparseGen = sparseStore.getCurrentGeneration("inline-fail-repo").orElseThrow();
            assertTrue(stateStore.tryMarkBuilding("inline-fail-repo", inlineFailSparseGen));
            assertEquals("BUILDING", repoMgmt.getRepositoryStats("inline-fail-repo").getEnrichmentStatus());
            assertEquals(1, stateStore.recoverAbandonedBuildingStates());
            assertEquals("FAILED", repoMgmt.getRepositoryStats("inline-fail-repo").getEnrichmentStatus());
            assertEquals("ENRICHMENT_REQUIRED",
                    callsService.lookup(ChatRequest.forCalls("LedgerClient.post", "inline-fail-repo"))
                            .getCallLookup().getStatus());

            assertTrue(repoMgmt.removeRepository(repoId));
            assertTrue(stateStore.findByRepositoryId(repoId).isEmpty());
            assertFalse(callSiteStore.hasIndex(repoId));
        } finally {
            callSiteStore.close();
            sparseStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    private static PlatformTransactionManager noopTx() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition def) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
    }

    private static final class LifecycleJdbc extends JdbcTemplate {
        private final Map<String, List<Document>> denseByRepo;
        private final ObjectMapper json = new ObjectMapper();
        private final Map<String, RepositoryEnrichmentState> states = new ConcurrentHashMap<>();
        private final Map<String, GenRow> gens = new ConcurrentHashMap<>();
        private final Map<String, List<GraphNodeRecord>> nodes = new ConcurrentHashMap<>();
        private final Map<String, List<GraphEdgeRecord>> edges = new ConcurrentHashMap<>();
        private final AtomicLong seq = new AtomicLong();
        private final javax.sql.DataSource dataSource = mock(javax.sql.DataSource.class);

        LifecycleJdbc(Map<String, List<Document>> denseByRepo) {
            this.denseByRepo = denseByRepo;
        }

        @Override
        public javax.sql.DataSource getDataSource() {
            return dataSource;
        }

        private static final class GenRow {
            final String repoId;
            final String genId;
            final String jobId;
            final String sparseGen;
            final String revision;
            final long seq;
            String status;
            boolean active;
            boolean coherent;
            int nodeCount;
            int edgeCount;
            String reason;

            GenRow(String repoId, String genId, String jobId, String sparseGen, String revision, long seq, String status) {
                this.repoId = repoId;
                this.genId = genId;
                this.jobId = jobId;
                this.sparseGen = sparseGen;
                this.revision = revision;
                this.seq = seq;
                this.status = status;
            }
        }

        @Override
        public void execute(String sql) {
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T execute(org.springframework.jdbc.core.ConnectionCallback<T> action) {
            try {
                java.sql.Connection conn = mock(java.sql.Connection.class);
                java.sql.DatabaseMetaData meta = mock(java.sql.DatabaseMetaData.class);
                java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                when(conn.getSchema()).thenReturn("public");
                when(conn.getMetaData()).thenReturn(meta);
                when(meta.getTables(any(), any(), any(), any())).thenReturn(rs);
                when(rs.next()).thenReturn(true);
                return action.doInConnection(conn);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            if (sql.contains("EXISTS (") && sql.contains("vector_store")) {
                return requiredType.cast(Boolean.FALSE);
            }
            if (sql.contains("SELECT generation_seq FROM code_graph_generations")) {
                GenRow g = gens.get((String) args[0] + "|" + (String) args[1]);
                return g != null ? requiredType.cast(g.seq) : null;
            }
            if (sql.contains("SELECT MAX(generation_seq) FROM code_graph_generations")) {
                String repo = (String) args[0];
                long m = gens.values().stream().filter(g -> repo.equals(g.repoId))
                        .mapToLong(g -> g.seq).max().orElse(0L);
                return requiredType.cast(m);
            }
            if (sql.contains("SELECT COALESCE(MAX(generation_seq), 0) + 1")) {
                return requiredType.cast(seq.incrementAndGet());
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_nodes")) {
                long cnt = nodes.getOrDefault((String) args[0] + "|" + (String) args[1], List.of()).size();
                return requiredType == Integer.class ? requiredType.cast((int) cnt) : requiredType.cast(cnt);
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_edges")) {
                List<GraphEdgeRecord> eList = edges.getOrDefault((String) args[0] + "|" + (String) args[1], List.of());
                long cnt;
                if (sql.contains("NOT EXISTS")) {
                    Set<String> valid = new java.util.HashSet<>();
                    for (GraphNodeRecord n : nodes.getOrDefault((String) args[0] + "|" + (String) args[1], List.of())) {
                        valid.add(n.nodeId());
                    }
                    cnt = eList.stream()
                            .filter(e -> !valid.contains(e.sourceNodeId()) || !valid.contains(e.targetNodeId())).count();
                } else {
                    cnt = eList.size();
                }
                return requiredType == Integer.class ? requiredType.cast((int) cnt) : requiredType.cast(cnt);
            }
            return null;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T query(String sql, org.springframework.jdbc.core.ResultSetExtractor<T> rse, Object... args) {
            try {
                ResultSet empty = mock(ResultSet.class);
                when(empty.next()).thenReturn(false);
                return rse.extractData(empty);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
            if (sql.contains("vector_store")
                    && args != null && args.length >= 2
                    && args[0] instanceof String[] ids
                    && args[1] instanceof String repo) {
                Set<String> wanted = Set.of(ids);
                List<T> out = new ArrayList<>();
                int idx = 0;
                for (Document d : denseByRepo.getOrDefault(repo, List.of())) {
                    if (wanted.contains(d.getId())) {
                        try {
                            ResultSet rs = mock(ResultSet.class);
                            when(rs.getString("id")).thenReturn(d.getId());
                            when(rs.getString("content")).thenReturn(d.getText());
                            when(rs.getString("metadata")).thenReturn(json.writeValueAsString(d.getMetadata()));
                            out.add(rowMapper.mapRow(rs, idx++));
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                }
                return out;
            }
            return List.of();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("FROM repository_enrichment_state") && args.length >= 1) {
                RepositoryEnrichmentState s = states.get((String) args[0]);
                return s != null ? List.of((T) s) : List.of();
            }
            if (sql.contains("FROM repository_statistics")) {
                return List.of();
            }
            if (sql.contains("FROM code_graph_generations") && args.length >= 1) {
                String repo = args[0] instanceof String s ? s : null;
                java.util.Comparator<GenRow> order = sql.contains("DESC")
                        ? java.util.Comparator.comparingLong((GenRow g) -> g.seq).reversed()
                        : java.util.Comparator.comparingLong(g -> g.seq);
                return gens.values().stream()
                        .filter(g -> repo == null || repo.equals(g.repoId))
                        .filter(g -> !sql.contains("is_active = TRUE") || g.active)
                        .filter(g -> !sql.contains("AND coherent = TRUE") || g.coherent)
                        .filter(g -> !sql.contains("AND generation_id = ?") || (args.length >= 2 && g.genId.equals(args[1])))
                        .filter(g -> !sql.contains("AND status = ?") || (args.length >= 2 && args[1] instanceof String st && g.status.equals(st)))
                        .sorted(order)
                        .map(g -> {
                            try {
                                ResultSet rs = mock(ResultSet.class);
                                when(rs.getString("repository_id")).thenReturn(g.repoId);
                                when(rs.getString("generation_id")).thenReturn(g.genId);
                                when(rs.getString("job_id")).thenReturn(g.jobId);
                                when(rs.getString("sparse_generation_id")).thenReturn(g.sparseGen);
                                when(rs.getString("revision")).thenReturn(g.revision);
                                when(rs.getLong("generation_seq")).thenReturn(g.seq);
                                when(rs.getString("status")).thenReturn(g.status);
                                when(rs.getBoolean("is_active")).thenReturn(g.active);
                                when(rs.getBoolean("coherent")).thenReturn(g.coherent);
                                when(rs.getInt("node_count")).thenReturn(g.nodeCount);
                                when(rs.getInt("edge_count")).thenReturn(g.edgeCount);
                                when(rs.getString("incoherence_reason")).thenReturn(g.reason);
                                Timestamp now = Timestamp.from(Instant.now());
                                when(rs.getTimestamp("created_at")).thenReturn(now);
                                when(rs.getTimestamp("published_at")).thenReturn(now);
                                return rowMapper.mapRow(rs, 0);
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        }).toList();
            }
            if (sql.contains("FROM code_graph_nodes") && args.length >= 2) {
                return (List<T>) new ArrayList<>(nodes.getOrDefault((String) args[0] + "|" + (String) args[1], List.of()));
            }
            if (sql.contains("FROM code_graph_edges") && args.length >= 2) {
                return (List<T>) new ArrayList<>(edges.getOrDefault((String) args[0] + "|" + (String) args[1], List.of()));
            }
            return List.of();
        }

        @Override
        public int update(String sql) {
            return update(sql, new Object[0]);
        }

        private final java.util.Map<Object, Object> buildingTokens = new java.util.HashMap<>();

        @Override
        public int update(String sql, Object... args) {
            if (sql.contains("INSERT INTO repository_enrichment_state")) {
                String repo = (String) args[0];
                states.put(repo, new RepositoryEnrichmentState(
                        repo, (String) args[1],
                        args[2] != null ? com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType.valueOf((String) args[2]) : null,
                        (String) args[3], (String) args[4], (String) args[5],
                        args.length > 6 ? (String) args[6] : null,
                        EnrichmentStatus.ABSENT, null, null, null, null, Instant.now(),
                        EnrichmentAttemptStatus.IDLE, null));
                return 1;
            }
            if (sql.contains("building_attempt_token = ?,")) {
                RepositoryEnrichmentState cur = states.get((String) args[1]);
                EnrichmentAttemptStatus curAttempt = cur != null && cur.attemptStatus() != null
                        ? cur.attemptStatus()
                        : EnrichmentAttemptStatus.IDLE;
                if (cur != null && args[2].equals(cur.sparseGenerationId())
                        && cur.enrichmentStatus() != EnrichmentStatus.BUILDING
                        && curAttempt != EnrichmentAttemptStatus.BUILDING) {
                    boolean alreadyPublished = cur.enrichmentStatus() == EnrichmentStatus.READY
                            || cur.enrichmentStatus() == EnrichmentStatus.DEGRADED;
                    states.put(cur.repositoryId(), new RepositoryEnrichmentState(
                            cur.repositoryId(), cur.sparseGenerationId(), cur.sourceType(), cur.sourceLocation(),
                            cur.gitBranch(), cur.commitSha(), cur.workspaceFingerprint(),
                            alreadyPublished ? cur.enrichmentStatus() : EnrichmentStatus.BUILDING,
                            cur.callSitesGenerationId(), cur.graphGenerationId(),
                            alreadyPublished ? cur.lastError() : null,
                            Instant.now(), Instant.now(),
                            EnrichmentAttemptStatus.BUILDING, null));
                    buildingTokens.put(args[1], args[0]);
                    return 1;
                }
                return 0;
            }
            if (sql.contains("SET enrichment_status = ?") && sql.contains("call_sites_generation_id")) {
                RepositoryEnrichmentState cur = states.get((String) args[5]);
                if (cur != null && args[6].equals(cur.sparseGenerationId())) {
                    states.put(cur.repositoryId(), new RepositoryEnrichmentState(
                            cur.repositoryId(), cur.sparseGenerationId(), cur.sourceType(), cur.sourceLocation(),
                            cur.gitBranch(), cur.commitSha(), cur.workspaceFingerprint(),
                            EnrichmentStatus.valueOf((String) args[0]),
                            (String) args[1], (String) args[2], (String) args[3],
                            cur.startedAt(), Instant.now(),
                            EnrichmentAttemptStatus.SUCCEEDED, (String) args[4]));
                    return 1;
                }
                return 0;
            }
            if (sql.contains("attempt_status = 'FAILED'") && sql.contains("WHERE repository_id = ?")) {
                RepositoryEnrichmentState cur = states.get((String) args[2]);
                if (cur != null && args[3].equals(cur.sparseGenerationId())) {
                    String normSql = sql.replaceAll("\\s+", " ").trim().toLowerCase(java.util.Locale.ROOT);
                    String whereClause = normSql.substring(normSql.indexOf(" where "));
                    if (args.length == 5) {
                        assertTrue(whereClause.contains("attempt_status = 'building'")
                                        && whereClause.contains("building_attempt_token = ?"),
                                "Expected SQL WHERE clause to enforce attempt_status='BUILDING' and building_attempt_token=?, got: " + sql);
                        if (!(cur.attemptStatus() == EnrichmentAttemptStatus.BUILDING)
                                || !args[4].equals(buildingTokens.get(args[2]))) {
                            return 0;
                        }
                    }
                    if (sql.contains("enrichment_status <> 'BUILDING'")
                            && ((cur.enrichmentStatus() == EnrichmentStatus.BUILDING) || (cur.attemptStatus() == EnrichmentAttemptStatus.BUILDING))) {
                        return 0;
                    }
                    buildingTokens.remove(args[2]);
                    boolean alreadyPublished = cur.enrichmentStatus() == EnrichmentStatus.READY
                            || cur.enrichmentStatus() == EnrichmentStatus.DEGRADED;
                    states.put(cur.repositoryId(), new RepositoryEnrichmentState(
                            cur.repositoryId(), cur.sparseGenerationId(), cur.sourceType(), cur.sourceLocation(),
                            cur.gitBranch(), cur.commitSha(), cur.workspaceFingerprint(),
                            alreadyPublished ? cur.enrichmentStatus() : EnrichmentStatus.FAILED,
                            cur.callSitesGenerationId(), cur.graphGenerationId(),
                            alreadyPublished ? cur.lastError() : (String) args[0],
                            cur.startedAt(), Instant.now(),
                            EnrichmentAttemptStatus.FAILED, (String) args[1]));
                    return 1;
                }
                return 0;
            }
            if (sql.contains("attempt_status = 'FAILED'") && sql.contains("OR attempt_status = 'BUILDING'")) {
                int recovered = 0;
                for (Map.Entry<String, RepositoryEnrichmentState> e : states.entrySet()) {
                    RepositoryEnrichmentState s = e.getValue();
                    if (s.enrichmentStatus() == EnrichmentStatus.BUILDING
                            || s.attemptStatus() == EnrichmentAttemptStatus.BUILDING) {
                        boolean wasBuilding = s.enrichmentStatus() == EnrichmentStatus.BUILDING;
                        states.put(e.getKey(), new RepositoryEnrichmentState(
                                s.repositoryId(), s.sparseGenerationId(), s.sourceType(), s.sourceLocation(),
                                s.gitBranch(), s.commitSha(), s.workspaceFingerprint(),
                                wasBuilding ? EnrichmentStatus.FAILED : s.enrichmentStatus(),
                                s.callSitesGenerationId(), s.graphGenerationId(),
                                wasBuilding ? "Aborted due to server restart while enrichment was in progress" : s.lastError(),
                                s.startedAt(), Instant.now(),
                                EnrichmentAttemptStatus.FAILED,
                                "Aborted due to server restart while enrichment was in progress"));
                        recovered++;
                    }
                }
                return recovered;
            }
            if (sql.contains("DELETE FROM repository_enrichment_state")) {
                return states.remove((String) args[0]) != null ? 1 : 0;
            }
            if ((sql.contains("DELETE FROM code_graph_generations") || sql.contains("DELETE FROM vector_store"))
                    && args.length == 1) {
                String repo = (String) args[0];
                gens.keySet().removeIf(k -> k.startsWith(repo + "|"));
                nodes.keySet().removeIf(k -> k.startsWith(repo + "|"));
                edges.keySet().removeIf(k -> k.startsWith(repo + "|"));
                return 1;
            }
            if (sql.contains("INSERT INTO code_graph_generations")) {
                String repo = (String) args[0];
                String genId = (String) args[1];
                gens.put(repo + "|" + genId, new GenRow(repo, genId, (String) args[2], (String) args[3],
                        (String) args[4], seq.incrementAndGet(), "STAGING"));
                return 1;
            }
            if (sql.contains("UPDATE code_graph_generations") && sql.contains("status = 'SUPERSEDED'")) {
                String repo = (String) args[0];
                String keep = (String) args[1];
                gens.values().stream().filter(g -> repo.equals(g.repoId) && !keep.equals(g.genId) && g.active)
                        .forEach(g -> { g.active = false; g.status = GraphGenerationStatus.SUPERSEDED.name(); });
                return 1;
            }
            if (sql.contains("UPDATE code_graph_generations") && sql.contains("status = 'ACTIVE'")) {
                GenRow g = gens.get((String) args[2] + "|" + (String) args[3]);
                if (g != null) {
                    g.active = true;
                    g.coherent = true;
                    g.status = GraphGenerationStatus.ACTIVE.name();
                    g.nodeCount = ((Number) args[0]).intValue();
                    g.edgeCount = ((Number) args[1]).intValue();
                }
                return 1;
            }
            return 0;
        }

        @Override
        public synchronized <T> int[][] batchUpdate(
                String sql, Collection<T> batchArgs, int batchSize, ParameterizedPreparedStatementSetter<T> pss) {
            for (T item : batchArgs) {
                if (item instanceof GraphNodeRecord r) {
                    nodes.computeIfAbsent(r.repositoryId() + "|" + r.generationId(),
                            k -> Collections.synchronizedList(new ArrayList<>())).add(r);
                } else if (item instanceof GraphEdgeRecord e) {
                    edges.computeIfAbsent(e.repositoryId() + "|" + e.generationId(),
                            k -> Collections.synchronizedList(new ArrayList<>())).add(e);
                }
            }
            return new int[][]{{batchArgs.size()}};
        }
    }
}
