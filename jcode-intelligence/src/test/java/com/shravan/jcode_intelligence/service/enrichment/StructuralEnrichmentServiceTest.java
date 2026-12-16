package com.shravan.jcode_intelligence.service.enrichment;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.exception.IndexingConflictException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.graph.GraphEdgeRecord;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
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
import com.shravan.jcode_intelligence.service.IndexingService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.service.impl.IndexingServiceImpl;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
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
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class StructuralEnrichmentServiceTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Stage 2 enriches once per file across 4+ workers with bounded queue, isolates per-file syntax/LinkageError failures, and transitions ABSENT -> BUILDING -> READY/DEGRADED without re-embedding")
    void testSingleParseMultiWorkerBoundedWriterAndPerFileIsolation() throws Exception {
        Path projectRoot = tempDir.resolve("sample-proj");
        Path src = projectRoot.resolve("src/main/java/com/acme");
        Files.createDirectories(src);
        Files.writeString(src.resolve("Greeter.java"), """
                package com.acme;
                public class Greeter {
                    public String greet(String who) { return "hi " + who; }
                }
                """, StandardCharsets.UTF_8);
        for (int i = 0; i < 8; i++) {
            Files.writeString(src.resolve("Caller" + i + ".java"), """
                    package com.acme;
                    public class Caller%d {
                        private final Greeter g = new Greeter();
                        public String run(String name) { return g.greet(name); }
                    }
                    """.formatted(i), StandardCharsets.UTF_8);
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse").toString());
        LuceneDocumentMapper docMapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, docMapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("callsites"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        CodeGraphExtractor rawGraphExtractor = new CodeGraphExtractor();
        CodeGraphExtractor graphExtractorSpy = spy(rawGraphExtractor);
        CodeGraphService graphService = new CodeGraphService(graphExtractorSpy, graphStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), docMapper, rc);
        CallSiteExtractor callSiteExtractorSpy = spy(new CallSiteExtractor());
        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();

        // Publish pure Stage 1 without inline call-sites/graph
        String repoId = "repo-s2-unit";
        VectorStore vectorStore = mock(VectorStore.class);
        String sparseGen = publishStage1LocalRepo(repoId, projectRoot, luceneStore, stateStore, vectorStore);
        clearInvocations(vectorStore);
        assertEquals(EnrichmentStatus.ABSENT, stateStore.getEffectiveStatus(repoId, sparseGen));

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrencyManager,
                stateStore,
                luceneStore,
                hydrator,
                callSiteExtractorSpy,
                callSiteStore,
                graphExtractorSpy,
                graphService,
                new GitServiceImpl(),
                new JavaSourceDiscovery());
        service.setWorkerCount(4);
        service.setWriterQueueCapacity(3);

        try {
            // Spy on call-site session state observation via state transitions
            List<EnrichmentStatus> seenStatuses = Collections.synchronizedList(new ArrayList<>());
            doAnswer(inv -> {
                stateStore.findByRepositoryId(repoId).ifPresent(s -> seenStatuses.add(s.enrichmentStatus()));
                return inv.callRealMethod();
            }).when(graphExtractorSpy).extractFromCompilationUnit(any(), any(), any());

            EnrichResponse readyResp = service.enrich(repoId);

            assertEquals("READY", readyResp.getStatus());
            assertEquals(sparseGen, readyResp.getSparseGenerationId());
            assertNotNull(readyResp.getCallSitesGenerationId());
            assertNotNull(readyResp.getGraphGenerationId());
            assertTrue(readyResp.getCallSiteCount() >= 8);
            assertTrue(readyResp.getGraphNodeCount() > 0);
            assertTrue(readyResp.getGraphEdgeCount() > 0);
            assertTrue(seenStatuses.contains(EnrichmentStatus.BUILDING),
                    "State must transition through BUILDING during Stage 2 extraction");
            assertEquals(EnrichmentStatus.READY, stateStore.getEffectiveStatus(repoId, sparseGen));
            assertEquals(sparseGen, luceneStore.getCurrentGeneration(repoId).orElse(null),
                    "Stage 2 must never overwrite or mutate Stage 1 sparse generation");
            verifyNoInteractions(vectorStore);

            // Single-parse guarantee: extractFromFile must never be invoked; only extractFromCompilationUnit
            verify(callSiteExtractorSpy, times(9)).extractFromCompilationUnit(any(), any(), any());
            verify(callSiteExtractorSpy, never()).extractFromFile(any(), any());
            verify(graphExtractorSpy, times(9)).extractFromCompilationUnit(any(), any(), any());
            verify(graphExtractorSpy, never()).extractFromFile(any(), any());

            // Now add a syntax-broken file and inject isolated LinkageError in CallSiteExtractor on Caller0.java
            Files.writeString(src.resolve("BrokenSyntax.java"), "package com.acme; public class BrokenSyntax { void bad( ", StandardCharsets.UTF_8);
            doAnswer(inv -> {
                Path p = inv.getArgument(1);
                if (p.getFileName().toString().equals("Caller0.java")) {
                    throw new NoClassDefFoundError("javax/cache/FakeMissingType");
                }
                return inv.callRealMethod();
            }).when(callSiteExtractorSpy).extractFromCompilationUnit(any(), any(), any());

            EnrichResponse degradedResp = service.enrich(repoId);
            assertEquals("DEGRADED", degradedResp.getStatus());
            assertEquals(EnrichmentStatus.DEGRADED, stateStore.getEffectiveStatus(repoId, sparseGen));
            assertTrue(degradedResp.getCallSiteCount() >= 7, "Healthy files must still produce call sites");
            assertTrue(degradedResp.getGraphEdgeCount() > 0, "CodeGraphExtractor must still succeed even on Caller0 LinkageError");
            assertTrue(degradedResp.getMessage().contains("BrokenSyntax.java")
                    || degradedResp.getMessage().contains("Caller0.java"));
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Overlapping enrich rejects concurrent caller with IndexingConflictException (409) without blocking read lookups")
    void testConcurrentEnrichConflictAndNonBlockingReads() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-lock").toString());
        LuceneDocumentMapper docMapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, docMapper, new LuceneQueryBuilder(rc));
        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();

        Path proj = tempDir.resolve("lock-proj");
        Files.createDirectories(proj.resolve("src/main/java/com/acme"));
        Files.writeString(proj.resolve("src/main/java/com/acme/A.java"), "package com.acme; public class A {}", StandardCharsets.UTF_8);
        String sparseGen = publishStage1LocalRepo("repo-lock", proj, luceneStore, stateStore, mock(VectorStore.class));

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrencyManager, stateStore, luceneStore, null, null, null, null, null, null, null);

        CountDownLatch lockedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            concurrencyManager.acquireOrThrow("repo-lock");
            try {
                lockedLatch.countDown();
                releaseLatch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                concurrencyManager.release("repo-lock");
            }
        });
        holder.start();
        assertTrue(lockedLatch.await(5, TimeUnit.SECONDS));
        try {
            assertThrows(IndexingConflictException.class, () -> service.enrich("repo-lock"));
            assertEquals(Optional.of(sparseGen), luceneStore.getCurrentGeneration("repo-lock"),
                    "Read lookups must remain unblocked while repository lock is held");
        } finally {
            releaseLatch.countDown();
            holder.join(5000);
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("includeGraph=true runs Stage 2 after pure Stage 1 commits, keeps Stage 1 live on Stage 2 failure, and clones Git BEFORE tempDir cleanup")
    void testIncludeGraphOptInPartialFailureAndGitWorkspaceBeforeCleanup() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-opt").toString());
        LuceneDocumentMapper docMapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, docMapper, new LuceneQueryBuilder(rc));
        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();

        // Prepare a bare/normal local git repo for GitServiceImpl.cloneRepository
        Path remoteRepo = tempDir.resolve("remote-git-src");
        Files.createDirectories(remoteRepo.resolve("src/main/java/com/acme"));
        Files.writeString(remoteRepo.resolve("src/main/java/com/acme/Hello.java"),
                "package com.acme; public class Hello { public void hi() {} }", StandardCharsets.UTF_8);
        try (Git git = Git.init().setDirectory(remoteRepo.toFile()).call()) {
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
        }

        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));

        VectorStore vectorStore = mock(VectorStore.class);
        RepositoryManagementService mgmt = mock(RepositoryManagementService.class);
        StructuralEnrichmentService mockEnrich = mock(StructuralEnrichmentService.class);

        AtomicReference<Path> seenWorkspaceDuringEnrich = new AtomicReference<>();
        AtomicBoolean workspaceExistedAtEnrichCall = new AtomicBoolean(false);
        when(mockEnrich.enrichWithWorkspace(eq("repo-git-opt"), any(Path.class))).thenAnswer(inv -> {
            Path ws = inv.getArgument(1);
            seenWorkspaceDuringEnrich.set(ws);
            workspaceExistedAtEnrichCall.set(Files.isDirectory(ws));
            return new EnrichResponse("repo-git-opt", "READY", "s1", "cs1", "g1", 3, 5, 2, 12L, "ok");
        });

        when(mockEnrich.enrichWithWorkspace(eq("repo-local-partial-fail"), any(Path.class)))
                .thenThrow(new RuntimeException("Simulated Stage 2 failure"));

        IndexingServiceImpl indexingService = new IndexingServiceImpl(
                jpp,
                new DocumentConverter(),
                vectorStore,
                new GitServiceImpl(),
                jdbc,
                new PackageSummaryGenerator(),
                new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(be),
                cc,
                mgmt,
                concurrencyManager,
                null,
                null,
                null,
                null,
                null,
                luceneStore,
                null,
                null,
                null,
                stateStore,
                mockEnrich);

        try {
            // 1. Git with includeGraph=true must invoke Stage 2 before tempDir is deleted
            IndexingService.IndexExecutionResult gitRes = indexingService.indexGitRepository(
                    remoteRepo.toUri().toString(), "repo-git-opt", null, true);
            assertTrue(gitRes.indexedChunksCount() > 0);
            assertEquals("READY", gitRes.enrichmentStatus());
            assertTrue(workspaceExistedAtEnrichCall.get(),
                    "Temporary Git clone workspace must still exist on disk when Stage 2 runs");
            assertNotNull(seenWorkspaceDuringEnrich.get());
            assertFalse(Files.exists(seenWorkspaceDuringEnrich.get()),
                    "Temporary Git clone workspace must be deleted after includeGraph=true completes");

            // 2. Local with includeGraph=true when Stage 2 fails must return Stage 1 chunks and keep sparse index intact
            Path localProj = tempDir.resolve("local-partial-proj");
            Files.createDirectories(localProj.resolve("src/main/java/com/acme"));
            Files.writeString(localProj.resolve("src/main/java/com/acme/Svc.java"),
                    "package com.acme; public class Svc { public void ok() {} }", StandardCharsets.UTF_8);

            IndexingService.IndexExecutionResult localFailRes =
                    indexingService.indexProject(localProj.toString(), "repo-local-partial-fail", true);
            assertTrue(localFailRes.indexedChunksCount() > 0, "Stage 1 chunk count must still be returned");
            assertEquals("FAILED", localFailRes.enrichmentStatus());
            assertTrue(localFailRes.enrichmentMessage().contains("Simulated Stage 2 failure"));
            assertTrue(luceneStore.getCurrentGeneration("repo-local-partial-fail").isPresent(),
                    "Stage 1 Lucene generation must remain intact when Stage 2 fails");
            verify(vectorStore, atLeastOnce()).add(anyList());
        } finally {
            luceneStore.close();
        }
    }

    private static String publishStage1LocalRepo(String repoId,
                                                Path projectRoot,
                                                LuceneGenerationStore luceneStore,
                                                RepositoryEnrichmentStateStore stateStore,
                                                VectorStore vectorStore) throws IOException {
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

        LuceneGenerationStore.StagingSession staging = luceneStore.stageGeneration(repoId, "rev-1");
        String gen = staging.getGenerationName();
        List<Document> tagged = new ArrayList<>(docs.size());
        for (Document d : docs) {
            Map<String, Object> m = new LinkedHashMap<>(d.getMetadata());
            m.put(RetrievalConstants.METADATA_GENERATION_ID, gen);
            tagged.add(d.mutate().metadata(m).build());
        }
        staging.writeDocuments(tagged);
        luceneStore.publishGeneration(staging);
        vectorStore.add(tagged);
        stateStore.recordStage1Published(repoId, gen, EnrichmentSourceType.LOCAL, projectRoot.toString(), null, null);
        return gen;
    }

    private static PlatformTransactionManager noopTxManager() {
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

    @SuppressWarnings("unchecked")
    private static final class InMemoryJdbc extends JdbcTemplate {
        private final AtomicLong seqGen = new AtomicLong(0L);
        private final Map<String, MutableStateRow> states = new ConcurrentHashMap<>();
        private final Map<String, Map<String, MutableGen>> graphGens = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphNodeRecord>> graphNodes = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphEdgeRecord>> graphEdges = new ConcurrentHashMap<>();

        @Override
        public DataSource getDataSource() {
            return mock(DataSource.class);
        }

        @Override
        public void execute(String sql) {
        }

        @Override
        public synchronized int update(String sql) {
            return update(sql, new Object[0]);
        }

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
                r.enrichmentStatus = "ABSENT";
                r.updatedAt = Instant.now();
                states.put(r.repositoryId, r);
                return 1;
            }
            if (sql.contains("SET enrichment_status = 'BUILDING'")) {
                MutableStateRow r = states.get(args[0]);
                if (r != null && args[1].equals(r.sparseGenerationId) && !"BUILDING".equals(r.enrichmentStatus)) {
                    r.enrichmentStatus = "BUILDING";
                    r.startedAt = Instant.now();
                    r.updatedAt = Instant.now();
                    r.lastError = null;
                    return 1;
                }
                return 0;
            }
            if (sql.contains("SET enrichment_status = ?")) {
                MutableStateRow r = states.get(args[4]);
                if (r != null && args[5].equals(r.sparseGenerationId)) {
                    r.enrichmentStatus = (String) args[0];
                    r.callSitesGenerationId = (String) args[1];
                    r.graphGenerationId = (String) args[2];
                    r.lastError = (String) args[3];
                    r.updatedAt = Instant.now();
                    return 1;
                }
                return 0;
            }
            if (sql.contains("SET enrichment_status = 'FAILED'") && sql.contains("WHERE repository_id = ?")) {
                MutableStateRow r = states.get(args[1]);
                if (r != null && args[2].equals(r.sparseGenerationId)) {
                    r.enrichmentStatus = "FAILED";
                    r.lastError = (String) args[0];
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

        @Override
        public synchronized int[] batchUpdate(String sql, BatchPreparedStatementSetter pss) {
            return new int[]{pss.getBatchSize()};
        }

        @Override
        public synchronized <T> int[][] batchUpdate(String sql, Collection<T> batchArgs, int batchSize, ParameterizedPreparedStatementSetter<T> pss) {
            for (T item : batchArgs) {
                if (item instanceof GraphNodeRecord n) {
                    graphNodes.computeIfAbsent(n.repositoryId() + "|" + n.generationId(), k -> new LinkedHashMap<>())
                            .put(n.nodeId(), n);
                } else if (item instanceof GraphEdgeRecord e) {
                    graphEdges.computeIfAbsent(e.repositoryId() + "|" + e.generationId(), k -> new LinkedHashMap<>())
                            .put(e.edgeId(), e);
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
        public synchronized List<Map<String, Object>> queryForList(String sql, Object... args) {
            if (sql.contains("SELECT node_count, edge_count FROM code_graph_generations")) {
                MutableGen g = graphGens.getOrDefault(args[0], Map.of()).get(args[1]);
                if (g != null && g.active && g.coherent && "ACTIVE".equals(g.status)) {
                    return List.of(Map.of("node_count", g.nodeCount, "edge_count", g.edgeCount));
                }
            }
            return List.of();
        }

        @Override
        public synchronized <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("FROM repository_enrichment_state") && args.length == 1) {
                MutableStateRow r = states.get(args[0]);
                if (r == null) {
                    return List.of();
                }
                try {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString("repository_id")).thenReturn(r.repositoryId);
                    when(rs.getString("sparse_generation_id")).thenReturn(r.sparseGenerationId);
                    when(rs.getString("source_type")).thenReturn(r.sourceType);
                    when(rs.getString("source_location")).thenReturn(r.sourceLocation);
                    when(rs.getString("git_branch")).thenReturn(r.gitBranch);
                    when(rs.getString("commit_sha")).thenReturn(r.commitSha);
                    when(rs.getString("enrichment_status")).thenReturn(r.enrichmentStatus);
                    when(rs.getString("call_sites_generation_id")).thenReturn(r.callSitesGenerationId);
                    when(rs.getString("graph_generation_id")).thenReturn(r.graphGenerationId);
                    when(rs.getString("last_error")).thenReturn(r.lastError);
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
                try {
                    List<T> rows = new ArrayList<>();
                    int idx = 0;
                    for (MutableGen g : candidates.stream().sorted(Comparator.comparingLong(x -> x.seq)).toList()) {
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
            String enrichmentStatus;
            String callSitesGenerationId;
            String graphGenerationId;
            String lastError;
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
