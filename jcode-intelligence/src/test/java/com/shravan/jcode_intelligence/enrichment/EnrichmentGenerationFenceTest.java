package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.exception.EnrichmentGenerationFenceException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.graph.GraphCoherenceResult;
import com.shravan.jcode_intelligence.graph.GraphEdgeRecord;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentAttemptStatus;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EnrichmentGenerationFenceTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Concurrent Stage 1 advance (sparseGen1 -> sparseGen2) mid-enrichment aborts Stage 2 publication, cleans stage-* / STAGING artifacts, and preserves sparseGen2 as ABSENT")
    void testConcurrentStage1ReindexFencesAndCleansStage2Staging() throws Exception {
        Path proj = tempDir.resolve("fence-repo");
        Path src = proj.resolve("src/main/java/com/acme");
        Files.createDirectories(src);
        Files.writeString(src.resolve("Worker.java"),
                "package com.acme; public class Worker { public void run() { work(); } private void work() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse").toString());
        Path callSitesDir = tempDir.resolve("callsites");
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(callSitesDir, luceneStore);

        FenceJdbc jdbc = new FenceJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        CodeGraphService graphServiceSpy = spy(new CodeGraphService(new CodeGraphExtractor(), graphStore));
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-fence";
        String sparseGen1 = publishSparseGen(repoId, proj, "sha-1", luceneStore, stateStore);
        AtomicReference<String> sparseGen2Ref = new AtomicReference<>();

        doAnswer(inv -> {
            Object res = inv.callRealMethod();
            // Simulate concurrent Stage 1 re-index advancing Lucene + enrichment state to sparseGen2 mid-Stage 2
            String s2 = publishSparseGen(repoId, proj, "sha-2", luceneStore, stateStore);
            sparseGen2Ref.set(s2);
            return res;
        }).when(graphServiceSpy).flushAndStageStage2Edges(any());

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(),
                stateStore,
                luceneStore,
                hydrator,
                new CallSiteExtractor(),
                callSiteStore,
                new CodeGraphExtractor(),
                graphServiceSpy,
                new GitServiceImpl(),
                new JavaSourceDiscovery());

        try {
            assertThrows(EnrichmentGenerationFenceException.class, () -> service.enrich(repoId));

            String sparseGen2 = sparseGen2Ref.get();
            assertNotNull(sparseGen2);
            assertNotEquals(sparseGen1, sparseGen2);
            assertEquals(Optional.of(sparseGen2), luceneStore.getCurrentGeneration(repoId),
                    "Live Stage 1 generation must remain at sparseGen2");
            assertEquals(EnrichmentStatus.ABSENT, stateStore.getEffectiveStatus(repoId, sparseGen2),
                    "Fenced Stage 2 must never overwrite newer sparseGen2 ABSENT status");
            assertFalse(callSiteStore.hasIndex(repoId),
                    "Fenced Stage 2 must not publish a CURRENT call-site generation");

            Path csRepoDir = callSitesDir.resolve(repoId);
            if (Files.exists(csRepoDir)) {
                try (var stream = Files.list(csRepoDir)) {
                    List<Path> stageDirs = stream
                            .filter(p -> p.getFileName().toString().startsWith("stage-"))
                            .toList();
                    assertTrue(stageDirs.isEmpty(), "stage-* directories must be cleaned up on fence abort: " + stageDirs);
                }
            }
            assertTrue(jdbc.getGraphGenerations(repoId).stream().noneMatch(g -> "STAGING".equals(g.status)),
                    "No STAGING code_graph_generations rows may remain after fence abort");
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Failed Stage 2 retry (G2) on sparseGen1 marks repository_enrichment_state FAILED without poisoning prior coherent ACTIVE graph G1")
    void testFailedStage2RetryDoesNotPoisonPriorCoherentGraph() throws Exception {
        Path proj = tempDir.resolve("retry-repo");
        Path src = proj.resolve("src/main/java/com/acme");
        Files.createDirectories(src);
        Files.writeString(src.resolve("ServiceA.java"),
                "package com.acme; public class ServiceA { public void execute() { helper(); } private void helper() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-retry").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("callsites-retry"), luceneStore);

        FenceJdbc jdbc = new FenceJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStoreSpy = spy(new CodeGraphStore(jdbc, noopTx()));
        // Disable background snapshot warming on the Mockito spy so warmer threads never race Mockito invocation state.
        graphStoreSpy.shutdownSnapshotWarmer();
        AtomicBoolean failPublish = new AtomicBoolean(false);
        doAnswer(inv -> {
            if (failPublish.get()) {
                throw new IllegalStateException("Simulated DB timeout publishing G2");
            }
            return inv.callRealMethod();
        }).when(graphStoreSpy).publishGeneration(any());
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStoreSpy);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-retry-poison";
        String sparseGen1 = publishSparseGen(repoId, proj, "sha-1", luceneStore, stateStore);

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(),
                stateStore,
                luceneStore,
                hydrator,
                new CallSiteExtractor(),
                callSiteStore,
                new CodeGraphExtractor(),
                graphService,
                new GitServiceImpl(),
                new JavaSourceDiscovery());

        try {
            // Run 1: G1 succeeds cleanly -> COHERENT ACTIVE G1 + READY
            EnrichResponse first = service.enrich(repoId);
            assertEquals("READY", first.getStatus());
            String g1 = first.getGraphGenerationId();
            assertNotNull(g1);
            assertEquals(EnrichmentStatus.READY, stateStore.getEffectiveStatus(repoId, sparseGen1));
            GraphCoherenceResult c1 = graphStoreSpy.assessCoherence(repoId, sparseGen1);
            assertTrue(c1.usable());
            assertEquals("COHERENT", c1.status());
            assertEquals(g1, c1.activeGenerationId());

            // Run 2: Force failure inside CodeGraphStore during G2 retry
            failPublish.set(true);

            EnrichResponse second = service.enrich(repoId);
            assertEquals("DEGRADED", second.getStatus(),
                    "Call sites published while G2 graph failed -> DEGRADED");
            assertNull(second.getGraphGenerationId());

            // Now fail Stage 2 completely during edge resolution on Run 3 (while throwing before call-site publish)
            CodeGraphService failingGraphService = spy(graphService);
            doThrow(new IllegalStateException("Simulated Stage 2 total crash"))
                    .when(failingGraphService).flushAndStageStage2Edges(any());

            StructuralEnrichmentService failingService = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(),
                    stateStore,
                    luceneStore,
                    hydrator,
                    new CallSiteExtractor(),
                    callSiteStore,
                    new CodeGraphExtractor(),
                    failingGraphService,
                    new GitServiceImpl(),
                    new JavaSourceDiscovery());

            assertThrows(IllegalStateException.class, () -> failingService.enrich(repoId));
            var preservedState = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.DEGRADED, stateStore.getEffectiveStatus(repoId, sparseGen1),
                    "Failed retry after published DEGRADED state must preserve DEGRADED readiness");
            assertEquals(second.getCallSitesGenerationId(), preservedState.callSitesGenerationId());
            assertEquals(EnrichmentAttemptStatus.FAILED, preservedState.attemptStatus());
            assertTrue(preservedState.attemptError() != null
                    && preservedState.attemptError().contains("Simulated Stage 2 total crash"));

            GraphCoherenceResult cAfter = graphStoreSpy.assessCoherence(repoId, sparseGen1);
            assertTrue(cAfter.usable());
            assertEquals("COHERENT", cAfter.status(),
                    "Failed retry G2/G3 must NEVER poison prior coherent ACTIVE generation G1 in CodeGraphStore");
            assertEquals(g1, cAfter.activeGenerationId());
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStoreSpy.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("VirtualMachineErrors (StackOverflowError and OutOfMemoryError) settle BUILDING claim as FAILED safely while preserving stale-generation and prior-published guarantees")
    void testVirtualMachineErrorsSettleBuildingClaimAsFailedWhilePreservingFences() throws Exception {
        Path proj = tempDir.resolve("soe-repo");
        Path src = proj.resolve("src/main/java/com/acme");
        Files.createDirectories(src);
        Files.writeString(src.resolve("Worker.java"),
                "package com.acme; public class Worker { public void run() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-soe").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("callsites-soe"), luceneStore);

        FenceJdbc jdbc = new FenceJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore);
        Stage1ChunkHydrator hydratorSpy = spy(new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc));

        String repoId = "repo-soe";
        String sparseGen = publishSparseGen(repoId, proj, "sha-1", luceneStore, stateStore);

        StackOverflowError expectedSoe = new StackOverflowError("deep AST recursion");
        OutOfMemoryError expectedOom = new OutOfMemoryError("simulated OOM");
        AtomicReference<VirtualMachineError> errorToThrow = new AtomicReference<>(expectedSoe);
        AtomicBoolean triggerThrow = new AtomicBoolean(true);
        doAnswer(inv -> {
            if (triggerThrow.get()) {
                throw errorToThrow.get();
            }
            return inv.callRealMethod();
        }).when(hydratorSpy).streamStage1Chunks(any(), any(), any());

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(),
                stateStore,
                luceneStore,
                hydratorSpy,
                new CallSiteExtractor(),
                callSiteStore,
                new CodeGraphExtractor(),
                graphService,
                new GitServiceImpl(),
                new JavaSourceDiscovery());

        try {
            StackOverflowError thrownSoe = assertThrows(StackOverflowError.class, () -> service.enrich(repoId));
            assertSame(expectedSoe, thrownSoe);
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, sparseGen),
                    "StackOverflowError must settle generation-scoped BUILDING claim to FAILED");
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));

            // OutOfMemoryError must also settle the fenced BUILDING claim to FAILED, clean staging, and rethrow verbatim
            errorToThrow.set(expectedOom);
            OutOfMemoryError thrownOom = assertThrows(OutOfMemoryError.class, () -> service.enrich(repoId));
            assertSame(expectedOom, thrownOom);
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, sparseGen),
                    "OutOfMemoryError must settle fenced BUILDING claim to FAILED rather than leaving BUILDING");
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));
            assertTrue(jdbc.getGraphGenerations(repoId).stream().noneMatch(g -> "STAGING".equals(g.status)));

            // Prior-published READY + ACTIVE graph guarantee stays intact when retry hits OutOfMemoryError
            triggerThrow.set(false);
            EnrichResponse readyResp = service.enrich(repoId);
            assertEquals("READY", readyResp.getStatus());
            String activeGraphGen = readyResp.getGraphGenerationId();
            assertNotNull(activeGraphGen);

            triggerThrow.set(true);
            OutOfMemoryError retryOom = assertThrows(OutOfMemoryError.class, () -> service.enrich(repoId));
            assertSame(expectedOom, retryOom);
            RepositoryEnrichmentState afterRetryOom = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.READY, afterRetryOom.enrichmentStatus(),
                    "Retry OOM must preserve already-published READY status");
            assertEquals(EnrichmentAttemptStatus.FAILED, afterRetryOom.attemptStatus(),
                    "Retry OOM must record attempt failure");
            assertEquals(activeGraphGen, graphStore.assessCoherence(repoId, sparseGen).activeGenerationId(),
                    "Retry OOM must preserve prior coherent ACTIVE graph generation");

            // Stale-generation fencing: if Stage 1 advances mid-attempt before OOM, newer ABSENT row is never overwritten
            String repoStale = "repo-oom-stale";
            String s1 = publishSparseGen(repoStale, proj, "sha-1", luceneStore, stateStore);
            AtomicReference<String> s2Ref = new AtomicReference<>();
            doAnswer(inv -> {
                s2Ref.set(publishSparseGen(repoStale, proj, "sha-2", luceneStore, stateStore));
                throw expectedOom;
            }).when(hydratorSpy).streamStage1Chunks(eq(repoStale), eq(s1), any());
            assertSame(expectedOom, assertThrows(OutOfMemoryError.class, () -> service.enrich(repoStale)));
            assertEquals(EnrichmentStatus.ABSENT, stateStore.getEffectiveStatus(repoStale, s2Ref.get()),
                    "Fenced OOM failure must never overwrite newer sparseGen2 ABSENT status");
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    private static String publishSparseGen(String repoId,
                                           Path projectRoot,
                                           String revision,
                                           LuceneGenerationStore luceneStore,
                                           RepositoryEnrichmentStateStore stateStore) throws IOException {
        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        List<CodeChunk> chunks = new ArrayList<>(jpp.parse(projectRoot));
        chunks.addAll(new PackageSummaryGenerator().generatePackageSummaries(chunks));
        chunks.forEach(c -> c.setRepositoryId(repoId));
        List<Document> docs = new DocumentConverter().convert(chunks);

        LuceneGenerationStore.StagingSession session = luceneStore.stageGeneration(repoId, revision);
        String gen = session.getGenerationName();
        List<Document> tagged = new ArrayList<>(docs.size());
        for (Document d : docs) {
            Map<String, Object> m = new LinkedHashMap<>(d.getMetadata());
            m.put(RetrievalConstants.METADATA_GENERATION_ID, gen);
            tagged.add(d.mutate().metadata(m).build());
        }
        session.writeDocuments(tagged);
        String fp = WorkspaceFingerprint.compute(projectRoot).fingerprint();
        session.setProvenance(new com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance(
                gen, EnrichmentSourceType.LOCAL, projectRoot.toAbsolutePath().normalize().toString(),
                null, revision, fp, 1, Instant.now()));
        luceneStore.publishGeneration(session);
        stateStore.recordStage1Published(
                repoId, gen, EnrichmentSourceType.LOCAL, projectRoot.toString(), null, revision, fp);
        return gen;
    }

    private static PlatformTransactionManager noopTx() {
        return new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition def) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
    }

    @SuppressWarnings("unchecked")
    private static final class FenceJdbc extends JdbcTemplate {
        private final AtomicLong seqGen = new AtomicLong(0L);
        private final Map<String, MutableStateRow> states = new ConcurrentHashMap<>();
        private final Map<String, Map<String, MutableGen>> graphGens = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphNodeRecord>> graphNodes = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphEdgeRecord>> graphEdges = new ConcurrentHashMap<>();

        List<MutableGen> getGraphGenerations(String repo) {
            return new ArrayList<>(graphGens.getOrDefault(repo, Map.of()).values());
        }

        @Override public DataSource getDataSource() { return mock(DataSource.class); }
        @Override public void execute(String sql) {}
        @Override public synchronized int update(String sql) { return update(sql, new Object[0]); }

        private final java.util.Map<Object, Object> buildingTokens = new java.util.HashMap<>();

        @Override
        public synchronized int update(String sql, Object... args) {
            if (sql.contains("INSERT INTO repository_enrichment_state")) {
                MutableStateRow r = new MutableStateRow();
                r.repositoryId = (String) args[0];
                r.sparseGenerationId = (String) args[1];
                r.sourceType = (String) args[2];
                r.sourceLocation = (String) args[3];
                r.gitBranch = (String) args[4];
                r.commitSha = (String) args[5];
                r.workspaceFingerprint = args.length > 6 ? (String) args[6] : null;
                r.enrichmentStatus = "ABSENT";
                r.attemptStatus = "IDLE";
                r.attemptError = null;
                r.updatedAt = Instant.now();
                states.put(r.repositoryId, r);
                return 1;
            }
            if (sql.contains("building_attempt_token = ?,")) {
                MutableStateRow r = states.get(args[1]);
                String curAttempt = r != null && r.attemptStatus != null ? r.attemptStatus : "IDLE";
                if (r != null && args[2].equals(r.sparseGenerationId)
                        && !"BUILDING".equals(r.enrichmentStatus)
                        && !"BUILDING".equals(curAttempt)) {
                    boolean alreadyPublished = "READY".equals(r.enrichmentStatus) || "DEGRADED".equals(r.enrichmentStatus);
                    if (!alreadyPublished) {
                        r.enrichmentStatus = "BUILDING";
                        r.lastError = null;
                    }
                    r.attemptStatus = "BUILDING";
                    r.attemptError = null;
                    r.startedAt = Instant.now();
                    r.updatedAt = Instant.now();
                    buildingTokens.put(args[1], args[0]);
                    return 1;
                }
                return 0;
            }
            if (sql.contains("SET enrichment_status = ?")) {
                MutableStateRow r = states.get(args[5]);
                if (r != null && args[6].equals(r.sparseGenerationId)) {
                    r.enrichmentStatus = (String) args[0];
                    r.callSitesGenerationId = (String) args[1];
                    r.graphGenerationId = (String) args[2];
                    r.lastError = (String) args[3];
                    r.attemptStatus = "SUCCEEDED";
                    r.attemptError = (String) args[4];
                    r.updatedAt = Instant.now();
                    return 1;
                }
                return 0;
            }
            if (sql.contains("attempt_status = 'FAILED'") && sql.contains("WHERE repository_id = ?")) {
                MutableStateRow r = states.get(args[2]);
                if (r != null && args[3].equals(r.sparseGenerationId)) {
                    String normSql = sql.replaceAll("\\s+", " ").trim().toLowerCase(java.util.Locale.ROOT);
                    String whereClause = normSql.substring(normSql.indexOf(" where "));
                    if (args.length == 5) {
                        assertTrue(whereClause.contains("attempt_status = 'building'")
                                        && whereClause.contains("building_attempt_token = ?"),
                                "Expected SQL WHERE clause to enforce attempt_status='BUILDING' and building_attempt_token=?, got: " + sql);
                        if (!("BUILDING".equals(r.attemptStatus))
                                || !args[4].equals(buildingTokens.get(args[2]))) {
                            return 0;
                        }
                    }
                    if (sql.contains("enrichment_status <> 'BUILDING'")
                            && (("BUILDING".equals(r.enrichmentStatus)) || ("BUILDING".equals(r.attemptStatus)))) {
                        return 0;
                    }
                    buildingTokens.remove(args[2]);
                    boolean alreadyPublished = "READY".equals(r.enrichmentStatus) || "DEGRADED".equals(r.enrichmentStatus);
                    if (!alreadyPublished) {
                        r.enrichmentStatus = "FAILED";
                        r.lastError = (String) args[0];
                    }
                    r.attemptStatus = "FAILED";
                    r.attemptError = (String) args[1];
                    r.updatedAt = Instant.now();
                    return 1;
                }
                return 0;
            }
            if (sql.contains("INSERT INTO code_graph_generations")) {
                String repo = (String) args[0];
                String gen = (String) args[1];
                MutableGen row = new MutableGen(repo, gen, (String) args[2], (String) args[3], (String) args[4], seqGen.incrementAndGet());
                graphGens.computeIfAbsent(repo, k -> new LinkedHashMap<>()).put(gen, row);
                return 1;
            }
            if (sql.contains("SET status = 'SUPERSEDED'")) {
                String repo = (String) args[0];
                String cur = (String) args[1];
                for (MutableGen g : graphGens.getOrDefault(repo, Map.of()).values()) {
                    if (g.active && !cur.equals(g.gen)) {
                        g.active = false;
                        g.status = "SUPERSEDED";
                    }
                }
                return 1;
            }
            if (sql.contains("SET status = 'ACTIVE'")) {
                MutableGen g = graphGens.getOrDefault(args[2], Map.of()).get(args[3]);
                if (g != null && "STAGING".equals(g.status)) {
                    g.status = "ACTIVE";
                    g.active = true;
                    g.coherent = true;
                    g.nodeCount = (Integer) args[0];
                    g.edgeCount = (Integer) args[1];
                    return 1;
                }
                return 0;
            }
            if (sql.contains("SET status = 'INCOHERENT'")) {
                String reason = (String) args[0];
                String repo = (String) args[1];
                String gen = (String) args[2];
                MutableGen g = graphGens.getOrDefault(repo, Map.of()).get(gen);
                if (g != null && !g.active) {
                    g.status = "INCOHERENT";
                    g.coherent = false;
                    g.incoherenceReason = reason;
                    return 1;
                }
                return 0;
            }
            if (sql.contains("DELETE FROM code_graph_edges") && args.length >= 2) {
                graphEdges.remove(args[0] + "|" + args[1]);
                return 1;
            }
            if (sql.contains("DELETE FROM code_graph_nodes") && args.length >= 2) {
                graphNodes.remove(args[0] + "|" + args[1]);
                return 1;
            }
            if (sql.contains("DELETE FROM code_graph_generations") && args.length >= 2) {
                Map<String, MutableGen> byRepo = graphGens.get(args[0]);
                if (byRepo != null) {
                    MutableGen g = byRepo.get(args[1]);
                    if (g != null && "STAGING".equals(g.status) && !g.active) {
                        byRepo.remove(args[1]);
                        graphNodes.remove(args[0] + "|" + args[1]);
                        graphEdges.remove(args[0] + "|" + args[1]);
                        return 1;
                    }
                }
            }
            return 0;
        }

        @Override public synchronized int[] batchUpdate(String sql, BatchPreparedStatementSetter pss) { return new int[]{pss.getBatchSize()}; }

        @Override
        public synchronized <T> int[][] batchUpdate(String sql, Collection<T> batchArgs, int batchSize, ParameterizedPreparedStatementSetter<T> pss) {
            for (T item : batchArgs) {
                if (item instanceof GraphNodeRecord n) {
                    graphNodes.computeIfAbsent(n.repositoryId() + "|" + n.generationId(), k -> new LinkedHashMap<>()).put(n.nodeId(), n);
                } else if (item instanceof GraphEdgeRecord e) {
                    graphEdges.computeIfAbsent(e.repositoryId() + "|" + e.generationId(), k -> new LinkedHashMap<>()).put(e.edgeId(), e);
                }
            }
            return new int[][]{{batchArgs.size()}};
        }

        @Override
        public synchronized <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            if (sql.contains("SELECT generation_seq FROM code_graph_generations")) {
                MutableGen g = graphGens.getOrDefault(args[0], Map.of()).get(args[1]);
                return requiredType.cast(g != null ? g.seq : 0L);
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_edges e")) {
                Map<String, GraphNodeRecord> nodes = graphNodes.getOrDefault(args[0] + "|" + args[1], Map.of());
                Map<String, GraphEdgeRecord> edges = graphEdges.getOrDefault(args[0] + "|" + args[1], Map.of());
                int dangling = 0;
                for (GraphEdgeRecord e : edges.values()) {
                    if (!nodes.containsKey(e.sourceNodeId()) || !nodes.containsKey(e.targetNodeId())) {
                        dangling++;
                    }
                }
                return requiredType.cast(dangling);
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_nodes")) {
                return requiredType.cast(graphNodes.getOrDefault(args[0] + "|" + args[1], Map.of()).size());
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_edges")) {
                return requiredType.cast(graphEdges.getOrDefault(args[0] + "|" + args[1], Map.of()).size());
            }
            return null;
        }

        @Override
        public synchronized <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("FROM repository_enrichment_state") && args.length == 1) {
                MutableStateRow r = states.get(args[0]);
                if (r == null) return List.of();
                try {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString("repository_id")).thenReturn(r.repositoryId);
                    when(rs.getString("sparse_generation_id")).thenReturn(r.sparseGenerationId);
                    when(rs.getString("source_type")).thenReturn(r.sourceType);
                    when(rs.getString("source_location")).thenReturn(r.sourceLocation);
                    when(rs.getString("git_branch")).thenReturn(r.gitBranch);
                    when(rs.getString("commit_sha")).thenReturn(r.commitSha);
                    when(rs.getString("workspace_fingerprint")).thenReturn(r.workspaceFingerprint);
                    when(rs.getString("enrichment_status")).thenReturn(r.enrichmentStatus);
                    when(rs.getString("call_sites_generation_id")).thenReturn(r.callSitesGenerationId);
                    when(rs.getString("graph_generation_id")).thenReturn(r.graphGenerationId);
                    when(rs.getString("last_error")).thenReturn(r.lastError);
                    when(rs.getString("attempt_status")).thenReturn(r.attemptStatus);
                    when(rs.getString("attempt_error")).thenReturn(r.attemptError);
                    when(rs.getTimestamp("started_at")).thenReturn(r.startedAt != null ? Timestamp.from(r.startedAt) : null);
                    when(rs.getTimestamp("updated_at")).thenReturn(r.updatedAt != null ? Timestamp.from(r.updatedAt) : null);
                    return List.of(rowMapper.mapRow(rs, 0));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            if (sql.contains("FROM code_graph_generations")) {
                Collection<MutableGen> candidates = args.length >= 2
                        ? Optional.ofNullable(graphGens.getOrDefault(args[0], Map.of()).get((String) args[1])).map(List::of).orElse(List.of())
                        : graphGens.getOrDefault(args[0], Map.of()).values();
                Comparator<MutableGen> order = sql.contains("DESC")
                        ? Comparator.comparingLong((MutableGen x) -> x.seq).reversed()
                        : Comparator.comparingLong(x -> x.seq);
                try {
                    List<T> rows = new ArrayList<>();
                    int idx = 0;
                    for (MutableGen g : candidates.stream().sorted(order).toList()) {
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("repository_id")).thenReturn(g.repo);
                        when(rs.getString("generation_id")).thenReturn(g.gen);
                        when(rs.getString("job_id")).thenReturn(g.jobId);
                        when(rs.getString("sparse_generation_id")).thenReturn(g.sparseGen);
                        when(rs.getString("revision")).thenReturn(g.revision);
                        when(rs.getLong("generation_seq")).thenReturn(g.seq);
                        when(rs.getString("status")).thenReturn(g.status);
                        when(rs.getBoolean("coherent")).thenReturn(g.coherent);
                        when(rs.getString("incoherence_reason")).thenReturn(g.incoherenceReason);
                        when(rs.getBoolean("is_active")).thenReturn(g.active);
                        when(rs.getInt("node_count")).thenReturn(g.nodeCount);
                        when(rs.getInt("edge_count")).thenReturn(g.edgeCount);
                        rows.add(rowMapper.mapRow(rs, idx++));
                    }
                    return rows;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            return List.of();
        }

        private static final class MutableStateRow {
            String repositoryId;
            String sparseGenerationId;
            String sourceType;
            String sourceLocation;
            String gitBranch;
            String commitSha;
            String workspaceFingerprint;
            String enrichmentStatus;
            String callSitesGenerationId;
            String graphGenerationId;
            String lastError;
            String attemptStatus;
            String attemptError;
            Instant startedAt;
            Instant updatedAt;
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
            String incoherenceReason = null;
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
    }
}
