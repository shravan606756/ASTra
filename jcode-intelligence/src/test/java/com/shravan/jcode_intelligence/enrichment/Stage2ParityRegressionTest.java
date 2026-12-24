package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.graph.GraphEdgeKind;
import com.shravan.jcode_intelligence.graph.GraphEdgeRecord;
import com.shravan.jcode_intelligence.graph.GraphGenerationRecord;
import com.shravan.jcode_intelligence.graph.GraphGenerationStatus;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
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
import com.shravan.jcode_intelligence.service.BatchEmbeddingHelper;
import com.shravan.jcode_intelligence.service.EmbeddingQueue;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.IndexingService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.calls.CallTargetParser;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.service.impl.IndexingServiceImpl;
import com.shravan.jcode_intelligence.service.streaming.StreamingIndexingService;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies bit-for-bit nodeId / edgeId / canonical edge / call-site parity between:
 * 1. Normal Stage 1 + standalone Stage 2 (StructuralEnrichmentService)
 * 2. Normal inline Stage 1+2 (includeGraph=true)
 * 3. Streaming Stage 1 + standalone Stage 2 (same repositoryId)
 * while confirming zero vector re-embedding occurs during Stage 2 enrichment.
 */
class Stage2ParityRegressionTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Stage 2 standalone, inline includeGraph=true, and Streaming Stage 1 + Stage 2 produce identical graph UUIDs, edges, and call sites with zero Stage 2 re-embedding")
    void testStage2ParityAcrossNormalInlineAndStreamingWithZeroReEmbedding() throws Exception {
        Path project = tempDir.resolve("parity-proj");
        Path pkg = project.resolve("src/main/java/com/acme/parity");
        Files.createDirectories(pkg);
        Path f1 = pkg.resolve("PaymentGateway.java");
        Path f2 = pkg.resolve("StripeGateway.java");
        Path f3 = pkg.resolve("CheckoutService.java");
        Files.writeString(f1, """
                package com.acme.parity;
                public interface PaymentGateway {
                    void charge(int cents);
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(f2, """
                package com.acme.parity;
                public class StripeGateway implements PaymentGateway {
                    @Override
                    public void charge(int cents) { audit(cents); }
                    private void audit(int cents) {}
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(f3, """
                package com.acme.parity;
                public class CheckoutService {
                    public void checkout(PaymentGateway gw) { gw.charge(100); }
                }
                """, StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("callsites"), luceneStore);

        ParityJdbc jdbc = new ParityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);
        RepositoryConcurrencyManager cm = new RepositoryConcurrencyManager();

        StructuralEnrichmentService enrichmentService = new StructuralEnrichmentService(
                cm, stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());

        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser parser = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        DocumentConverter converter = new DocumentConverter();
        PackageSummaryGenerator summaryGen = new PackageSummaryGenerator();
        EmbeddingBudgetValidator budgetValidator = new EmbeddingBudgetValidator(be);

        VectorStore vectorStore = mock(VectorStore.class);
        AtomicInteger vectorAddBatches = new AtomicInteger();
        doAnswer(inv -> {
            vectorAddBatches.incrementAndGet();
            return null;
        }).when(vectorStore).add(anyList());

        EmbeddingQueue mockQueue = mock(EmbeddingQueue.class);
        when(mockQueue.getCapacity()).thenReturn(64);
        when(mockQueue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(Set.of("ok"));
        when(mockQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("ok"));

        @SuppressWarnings("unchecked")
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(mock(EmbeddingModel.class));

        RepositoryManagementService mockRepoMgmt = mock(RepositoryManagementService.class);
        when(mockRepoMgmt.getRepositoryVectorIds(anyString())).thenReturn(Collections.emptySet());

        StreamingIndexingService streamingService = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGen,
                new LargeRepoIndexingConfig(), cc, mockQueue, modelProvider,
                mockRepoMgmt, mock(BatchEmbeddingHelper.class), null, luceneStore,
                null, null, null, stateStore);

        IndexingServiceImpl indexingService = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbc,
                summaryGen, new IndexingStatisticsCalculator(), budgetValidator, cc,
                mockRepoMgmt, cm, null, null,
                null, null, streamingService, luceneStore,
                null, null, null, stateStore, enrichmentService);

        try {
            String repoId = "parity-repo";

            // Arm A: Standalone Stage 1 -> Standalone Stage 2 (ZERO vectorStore.add during Stage 2)
            int s1Docs = indexingService.indexProject(project.toString(), repoId);
            int vectorWritesAfterStage1 = vectorAddBatches.get();
            assertTrue(vectorWritesAfterStage1 > 0);
            var standaloneResp = enrichmentService.enrich(repoId);
            assertEquals("READY", standaloneResp.getStatus());
            assertEquals(vectorWritesAfterStage1, vectorAddBatches.get(),
                    "Stage 2 must NEVER invoke VectorStore.add / re-embed");

            Map<String, String> nodesA = nodeMap(graphStore.getActiveNodes(repoId));
            Map<String, String> edgesA = edgeMap(graphStore.getActiveEdges(repoId));
            Set<String> canonicalA = canonicalEdges(graphStore.getActiveEdges(repoId), nodesA);
            var callsA = callSiteStore.search(repoId, CallTargetParser.parse("charge"), 50);
            assertFalse(edgesA.isEmpty());
            assertEquals(s1Docs, nodesA.size());

            // Arm B: Inline Stage 1 + Stage 2 (includeGraph = true) on SAME repositoryId
            IndexingService.IndexExecutionResult inlineRes = indexingService.indexProject(project.toString(), repoId, true);
            assertEquals("READY", inlineRes.enrichmentStatus());
            assertEquals(s1Docs, inlineRes.indexedChunksCount());

            Map<String, String> nodesB = nodeMap(graphStore.getActiveNodes(repoId));
            Map<String, String> edgesB = edgeMap(graphStore.getActiveEdges(repoId));
            Set<String> canonicalB = canonicalEdges(graphStore.getActiveEdges(repoId), nodesB);
            var callsB = callSiteStore.search(repoId, CallTargetParser.parse("charge"), 50);

            assertEquals(nodesA, nodesB, "nodeId -> chunkId map must be bit-for-bit identical");
            assertEquals(edgesA, edgesB, "edgeId -> descriptor map must be bit-for-bit identical");
            assertEquals(canonicalA, canonicalB);
            assertEquals(callsA.interfaceDispatchCandidates().size() + callsA.confirmedCalls().size(),
                    callsB.interfaceDispatchCandidates().size() + callsB.confirmedCalls().size());

            // Arm C: Streaming Stage 1 + Standalone Stage 2 on SAME repositoryId (zero vectorStore.add)
            int vectorWritesBeforeStream = vectorAddBatches.get();
            int streamDocs = streamingService.index(repoId, project, List.of(f1, f2, f3), "rev-parity");
            assertEquals(s1Docs, streamDocs);
            var streamEnrichResp = enrichmentService.enrichWithWorkspace(repoId, project);
            assertEquals("READY", streamEnrichResp.getStatus());
            assertEquals(vectorWritesBeforeStream, vectorAddBatches.get());

            Map<String, String> nodesC = nodeMap(graphStore.getActiveNodes(repoId));
            Map<String, String> edgesC = edgeMap(graphStore.getActiveEdges(repoId));
            assertEquals(nodesA, nodesC, "Streaming Stage 1 + Stage 2 must yield identical deterministic node_id UUIDs");
            assertEquals(edgesA, edgesC, "Streaming Stage 1 + Stage 2 must yield identical deterministic edge_id UUIDs");
            assertTrue(graphStore.assessCoherence(repoId, luceneStore.getCurrentGeneration(repoId).orElseThrow()).usable());
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    private static Map<String, String> nodeMap(List<GraphNodeRecord> nodes) {
        Map<String, String> m = new TreeMap<>();
        for (GraphNodeRecord n : nodes) {
            m.put(n.nodeId(), n.chunkId() + "|" + n.logicalId() + "|" + n.identityKey());
        }
        return m;
    }

    private static Map<String, String> edgeMap(List<GraphEdgeRecord> edges) {
        Map<String, String> m = new TreeMap<>();
        for (GraphEdgeRecord e : edges) {
            m.put(e.edgeId(), e.sourceNodeId() + "->" + e.targetNodeId()
                    + "|" + e.edgeKind() + "|" + e.edgeTier() + "|" + e.edgeWeight() + "|" + e.resolutionMode());
        }
        return m;
    }

    private static Set<String> canonicalEdges(List<GraphEdgeRecord> edges, Map<String, String> nodes) {
        Set<String> s = new TreeSet<>();
        for (GraphEdgeRecord e : edges) {
            s.add(nodes.get(e.sourceNodeId()) + "-[" + e.edgeKind() + ":" + e.resolutionMode() + "]->"
                    + nodes.get(e.targetNodeId()));
        }
        return s;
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

    private static final class ParityJdbc extends JdbcTemplate {
        private final Map<String, RepositoryEnrichmentState> states = new ConcurrentHashMap<>();
        private final Map<String, GenRow> gens = new ConcurrentHashMap<>();
        private final Map<String, List<GraphNodeRecord>> nodes = new ConcurrentHashMap<>();
        private final Map<String, List<GraphEdgeRecord>> edges = new ConcurrentHashMap<>();
        private final AtomicLong seq = new AtomicLong();
        private final javax.sql.DataSource dataSource = mock(javax.sql.DataSource.class);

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
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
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
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("FROM repository_enrichment_state") && args.length >= 1) {
                RepositoryEnrichmentState s = states.get((String) args[0]);
                return s != null ? List.of((T) s) : List.of();
            }
            if (sql.contains("FROM code_graph_generations") && args.length >= 1) {
                String repo = (String) args[0];
                java.util.Comparator<GenRow> order = sql.contains("DESC")
                        ? java.util.Comparator.comparingLong((GenRow g) -> g.seq).reversed()
                        : java.util.Comparator.comparingLong(g -> g.seq);
                return gens.values().stream()
                        .filter(g -> repo.equals(g.repoId))
                        .filter(g -> !sql.contains("is_active = TRUE") || g.active)
                        .filter(g -> !sql.contains("AND generation_id = ?") || (args.length >= 2 && g.genId.equals(args[1])))
                        .filter(g -> !sql.contains("AND status = ?") || (args.length >= 2 && g.status.equals(args[1])))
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
