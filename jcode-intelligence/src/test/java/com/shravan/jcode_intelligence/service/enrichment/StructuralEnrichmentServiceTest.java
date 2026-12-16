package com.shravan.jcode_intelligence.service.enrichment;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.resolution.TypeSolver;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.enrichment.ChunkMetadataView;
import com.shravan.jcode_intelligence.exception.EnrichmentNotIndexedException;
import com.shravan.jcode_intelligence.exception.EnrichmentSourceException;
import com.shravan.jcode_intelligence.exception.IndexingConflictException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.graph.GraphEdgeRecord;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.parser.TypeSolverSupport;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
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
        graphStore.shutdownSnapshotWarmer();
        CodeGraphExtractor rawGraphExtractor = new CodeGraphExtractor();
        CodeGraphExtractor graphExtractorSpy = spy(rawGraphExtractor);
        CodeGraphService graphServiceSpy = spy(new CodeGraphService(graphExtractorSpy, graphStore));
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), docMapper, rc);
        CallSiteExtractor callSiteExtractorSpy = spy(new CallSiteExtractor());
        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();

        // Publish pure Stage 1 without inline call-sites/graph
        String repoId = "repo-s2-unit";
        VectorStore vectorStore = mock(VectorStore.class);
        String sparseGen = publishStage1LocalRepo(repoId, projectRoot, luceneStore, stateStore, vectorStore);
        clearInvocations(vectorStore);
        assertEquals(EnrichmentStatus.ABSENT, stateStore.getEffectiveStatus(repoId, sparseGen));

        Map<String, AtomicInteger> parseCountsByFile = new ConcurrentHashMap<>();
        AtomicInteger totalParses = new AtomicInteger(0);
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrencyManager,
                stateStore,
                luceneStore,
                hydrator,
                callSiteExtractorSpy,
                callSiteStore,
                graphExtractorSpy,
                graphServiceSpy,
                new GitServiceImpl(),
                new JavaSourceDiscovery()) {
            @Override
            JavaParser createWorkerJavaParser(TypeSolver solver) {
                JavaParser realParser = super.createWorkerJavaParser(solver);
                JavaParser parserSpy = spy(realParser);
                try {
                    doAnswer(inv -> {
                        Path file = inv.getArgument(0);
                        totalParses.incrementAndGet();
                        parseCountsByFile.computeIfAbsent(file.getFileName().toString(), k -> new AtomicInteger()).incrementAndGet();
                        return inv.callRealMethod();
                    }).when(parserSpy).parse(any(Path.class));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return parserSpy;
            }
        };
        service.setWorkerCount(4);
        service.setWriterQueueCapacity(3);

        CountDownLatch releaseWriterLatch = new CountDownLatch(1);
        try {
            int expectedWorkers = Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors()));
            CyclicBarrier parallelBarrier = expectedWorkers >= 2 ? new CyclicBarrier(2) : null;
            CountDownLatch writerPausedLatch = new CountDownLatch(1);
            CountDownLatch backpressureReachedLatch = new CountDownLatch(5);
            AtomicBoolean pauseFirstWrite = new AtomicBoolean(true);
            AtomicInteger writerDeliveriesDuringPause = new AtomicInteger(0);
            Set<Long> workerThreadIdsDuringPause = ConcurrentHashMap.newKeySet();

            doAnswer(inv -> {
                if (pauseFirstWrite.compareAndSet(true, false)) {
                    writerDeliveriesDuringPause.incrementAndGet();
                    writerPausedLatch.countDown();
                    releaseWriterLatch.await(5, TimeUnit.SECONDS);
                }
                return inv.callRealMethod();
            }).when(graphServiceSpy).recordStage2FileObservations(any(), any());

            // Spy on call-site session state observation via state transitions + concurrent worker coordination
            List<EnrichmentStatus> seenStatuses = Collections.synchronizedList(new ArrayList<>());
            AtomicBoolean barrierUsed = new AtomicBoolean(false);
            doAnswer(inv -> {
                stateStore.findByRepositoryId(repoId).ifPresent(s -> seenStatuses.add(s.enrichmentStatus()));
                if (releaseWriterLatch.getCount() > 0) {
                    workerThreadIdsDuringPause.add(Thread.currentThread().threadId());
                    if (parallelBarrier != null && !barrierUsed.get()) {
                        try {
                            parallelBarrier.await(2, TimeUnit.SECONDS);
                            barrierUsed.set(true);
                        } catch (Exception ignored) {
                            barrierUsed.set(true);
                        }
                    }
                    backpressureReachedLatch.countDown();
                }
                return inv.callRealMethod();
            }).when(graphExtractorSpy).extractFromCompilationUnit(any(), any(), any());

            CompletableFuture<EnrichResponse> enrichFuture = CompletableFuture.supplyAsync(() -> service.enrich(repoId));
            assertTrue(writerPausedLatch.await(5, TimeUnit.SECONDS), "Writer must pause on first payload");
            assertTrue(backpressureReachedLatch.await(5, TimeUnit.SECONDS),
                    "Workers must fill 3-slot queue and hit backpressure");
            if (expectedWorkers >= 2) {
                assertTrue(workerThreadIdsDuringPause.size() >= 2,
                        "Expected >=2 concurrent worker threads executing during writer pause, got: " + workerThreadIdsDuringPause.size());
            }
            assertEquals(1, writerDeliveriesDuringPause.get(), "Writer must still be paused on first payload");
            assertTrue(totalParses.get() < 9,
                    "3-slot queue backpressure must prevent all 9 files from completing while writer is paused (parsed=" + totalParses.get() + ")");

            releaseWriterLatch.countDown();
            EnrichResponse readyResp = enrichFuture.get(15, TimeUnit.SECONDS);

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

            // Single-parse guarantee: parser.parse(Path) + extractFromCompilationUnit invoked once per file (9 files)
            assertEquals(9, parseCountsByFile.size(), "Each of the 9 source files must be parsed once");
            parseCountsByFile.forEach((name, count) ->
                    assertEquals(1, count.get(), "File " + name + " must be parsed exactly once"));
            verify(callSiteExtractorSpy, times(9)).extractFromCompilationUnit(any(), any(), any());
            verify(callSiteExtractorSpy, never()).extractFromFile(any(), any());
            verify(graphExtractorSpy, times(9)).extractFromCompilationUnit(any(), any(), any());
            verify(graphExtractorSpy, never()).extractFromFile(any(), any());

            // Now add a syntax-broken file and inject isolated LinkageError in CallSiteExtractor on Caller0.java
            clearInvocations(graphExtractorSpy, callSiteExtractorSpy);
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
            assertTrue(degradedResp.getMessage().contains("BrokenSyntax.java"),
                    "Diagnostic must report BrokenSyntax.java parse failure: " + degradedResp.getMessage());
            assertTrue(degradedResp.getMessage().contains("Caller0.java"),
                    "Diagnostic must report Caller0.java LinkageError: " + degradedResp.getMessage());
            verify(graphExtractorSpy).extractFromCompilationUnit(
                    any(), argThat(p -> "Caller0.java".equals(p.getFileName().toString())), any());
        } finally {
            releaseWriterLatch.countDown();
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
            assertTrue(holder.isAlive(), "Lock holder must still be gated when testing non-blocking read");
            Optional<String> readGen = CompletableFuture
                    .supplyAsync(() -> luceneStore.getCurrentGeneration("repo-lock"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(Optional.of(sparseGen), readGen,
                    "Read lookups must remain unblocked while repository lock is held");
        } finally {
            releaseLatch.countDown();
            holder.join(5000);
            assertFalse(holder.isAlive(), "Lock holder thread must terminate cleanly");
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
        AtomicBoolean currentPointerObservedAtEnrich = new AtomicBoolean(false);
        when(mockEnrich.enrichWithWorkspace(eq("repo-git-opt"), any(Path.class), anyString())).thenAnswer(inv -> {
            Path ws = inv.getArgument(1);
            String expectedSparse = inv.getArgument(2);
            assertTrue(luceneStore.hasCurrentPointerFile("repo-git-opt"),
                    "CURRENT pointer must exist before inline Stage 2 runs");
            String liveSparse = luceneStore.getCurrentGeneration("repo-git-opt").orElseThrow();
            assertEquals(liveSparse, expectedSparse);
            RepositoryEnrichmentState persisted = stateStore.findByRepositoryId("repo-git-opt").orElseThrow();
            assertEquals(liveSparse, persisted.sparseGenerationId(),
                    "Persisted Stage 1 provenance must match live CURRENT generation at enrichment time");
            assertEquals(EnrichmentSourceType.GIT, persisted.sourceType());
            assertEquals(remoteRepo.toUri().toString(), persisted.sourceLocation());
            assertNotNull(persisted.commitSha());
            currentPointerObservedAtEnrich.set(true);
            seenWorkspaceDuringEnrich.set(ws);
            return new EnrichResponse("repo-git-opt", "READY", expectedSparse, "cs1", "g1", 3, 5, 2, 12L, "ok");
        });

        when(mockEnrich.enrichWithWorkspace(eq("repo-local-partial-fail"), any(Path.class), anyString()))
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
            assertTrue(currentPointerObservedAtEnrich.get(),
                    "Stage 1 CURRENT pointer and provenance must already be persisted when inline Stage 2 runs");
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
            verify(vectorStore, atLeastOnce()).add(argThat(docs ->
                    docs.stream().anyMatch(d -> "repo-local-partial-fail".equals(d.getMetadata().get("repositoryId")))));
        } finally {
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("Inline includeGraph handoff fences stale Stage 1 generation and reports FAILED without modifying newer generation")
    void testInlineOptInFencesStaleGenerationAndPreservesNewerGeneration() throws Exception {
        Path project = tempDir.resolve("inline-fence-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Worker.java"),
                "package com.acme; public class Worker { public void run() {} }", StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-inline-fence").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-inline-fence"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);
        RepositoryConcurrencyManager cm = new RepositoryConcurrencyManager();

        StructuralEnrichmentService realEnrich = new StructuralEnrichmentService(
                cm, stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());

        String repoId = "repo-inline-fence";
        VectorStore vectorStore = mock(VectorStore.class);
        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));

        AtomicReference<String> gen1Ref = new AtomicReference<>();
        AtomicReference<String> gen2Ref = new AtomicReference<>();
        StructuralEnrichmentService racingEnrich = spy(realEnrich);
        doAnswer(inv -> {
            String expectedGen1 = inv.getArgument(2);
            gen1Ref.set(expectedGen1);
            // Concurrent Stage 1 re-index advances live generation to sparseGen2 before Stage 2 runs
            String g2 = publishStage1LocalRepo(repoId, project, luceneStore, stateStore, vectorStore);
            gen2Ref.set(g2);
            return inv.callRealMethod();
        }).when(racingEnrich).enrichWithWorkspace(eq(repoId), any(Path.class), anyString());

        IndexingServiceImpl indexingService = new IndexingServiceImpl(
                jpp, new DocumentConverter(), vectorStore, new GitServiceImpl(), jdbc,
                new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(be), cc, mock(RepositoryManagementService.class),
                cm, null, null, null, null, null, luceneStore,
                null, null, null, stateStore, racingEnrich);

        try {
            IndexingService.IndexExecutionResult result =
                    indexingService.indexProject(project.toString(), repoId, true);
            assertTrue(result.indexedChunksCount() > 0);
            assertEquals("FAILED", result.enrichmentStatus());
            assertNotNull(gen1Ref.get());
            assertNotNull(gen2Ref.get());
            assertNotEquals(gen1Ref.get(), gen2Ref.get());
            RepositoryEnrichmentState newerState = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(gen2Ref.get(), newerState.sparseGenerationId());
            assertEquals(EnrichmentStatus.ABSENT, newerState.enrichmentStatus(),
                    "Newer Stage 1 generation must remain untouched at ABSENT when fenced");
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("Confirmed-live post-publish error in IndexingServiceImpl records Stage 1 provenance before rethrowing while NOT_LIVE leaves it unchanged")
    void testConfirmedLivePostPublishErrorRecordsProvenanceBeforeRethrow() throws Exception {
        Path project = tempDir.resolve("live-err-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("App.java"),
                "package com.acme; public class App { public void go() {} }", StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-live-err").toString());
        LuceneGenerationStore luceneSpy = spy(new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc)));

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        VectorStore vectorStore = mock(VectorStore.class);
        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));

        IndexingServiceImpl indexer = new IndexingServiceImpl(
                jpp, new DocumentConverter(), vectorStore, new GitServiceImpl(), jdbc,
                new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(be), cc, mock(RepositoryManagementService.class),
                new RepositoryConcurrencyManager(), null, null, null, null, null,
                luceneSpy, null, null, null, stateStore, null);

        try {
            // 1. Confirmed LIVE: publishGeneration succeeds, then getDocumentCount throws
            doThrow(new RuntimeException("Post-publish count failure"))
                    .when(luceneSpy).getDocumentCount("repo-live-err");
            assertThrows(RuntimeException.class, () -> indexer.indexProject(project.toString(), "repo-live-err"));
            String liveGen = luceneSpy.getCurrentGeneration("repo-live-err").orElseThrow();
            RepositoryEnrichmentState recorded = stateStore.findByRepositoryId("repo-live-err").orElseThrow();
            assertEquals(liveGen, recorded.sparseGenerationId(),
                    "Confirmed-live error branch must record Stage 1 provenance for retained sparse generation");

            // 2. NOT_LIVE: publishGeneration fails before committing CURRENT
            doThrow(new RuntimeException("Simulated publish failure"))
                    .when(luceneSpy).publishGeneration(any());
            assertThrows(RuntimeException.class, () -> indexer.indexProject(project.toString(), "repo-not-live-err"));
            assertTrue(stateStore.findByRepositoryId("repo-not-live-err").isEmpty(),
                    "When sparse generation is NOT confirmed live, provenance must remain unrecorded");
        } finally {
            luceneSpy.close();
        }
    }

    @Test
    @DisplayName("Failed Stage 1 provenance write after publish stays non-fatal and recovers cleanly on Stage 2 enrichment")
    void testFailedStage1ProvenanceWriteRemainsRecoverableForEnrichment() throws Exception {
        Path project = tempDir.resolve("prov-recover-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Svc.java"),
                "package com.acme; public class Svc { public void call() {} }", StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-prov-recover").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-prov-recover"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStoreSpy = spy(new RepositoryEnrichmentStateStore(jdbc, noopTxManager()));
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        IndexingServiceImpl indexer = new IndexingServiceImpl(
                jpp, new DocumentConverter(), mock(VectorStore.class), new GitServiceImpl(), jdbc,
                new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(be), cc, mock(RepositoryManagementService.class),
                new RepositoryConcurrencyManager(), null, null, null, null, null,
                luceneStore, null, null, null, stateStoreSpy, null);

        StructuralEnrichmentService enrichmentService = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStoreSpy, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());

        try {
            // Simulate temporary DB failure during Stage 1 provenance write
            doThrow(new RuntimeException("Temporary DB outage"))
                    .doCallRealMethod()
                    .when(stateStoreSpy).recordStage1Published(eq("repo-prov-rec"), any(), any(), any(), any(), any());

            int indexed = indexer.indexProject(project.toString(), "repo-prov-rec");
            assertTrue(indexed > 0, "Stage 1 must complete and stay committed when provenance DB write fails");
            String sparseGen1 = luceneStore.getCurrentGeneration("repo-prov-rec").orElseThrow();
            assertTrue(stateStoreSpy.findByRepositoryId("repo-prov-rec").isEmpty());

            // DB recovers; enrich(repoId) flushes buffered pending provenance and succeeds
            EnrichResponse firstEnrich = enrichmentService.enrich("repo-prov-rec");
            assertEquals("READY", firstEnrich.getStatus());
            assertEquals(sparseGen1, firstEnrich.getSparseGenerationId());

            // Now simulate stale DB row from an earlier generation (without in-memory pending entry) + re-index
            LuceneGenerationStore.StagingSession g2Stage = luceneStore.stageGeneration("repo-prov-rec");
            g2Stage.writeDocuments(List.of(new Document("svc-doc", "void call() {}", Map.of(
                    "repositoryId", "repo-prov-rec", "generationId", g2Stage.getGenerationName(),
                    "filePath", "src/main/java/com/acme/Svc.java", "className", "Svc",
                    "elementName", "call", "type", "METHOD", "chunkId", "com.acme.Svc::METHOD::call()"))));
            luceneStore.publishGeneration(g2Stage);
            String sparseGen2 = g2Stage.getGenerationName();
            // DB row still points at sparseGen1!
            assertEquals(sparseGen1, stateStoreSpy.findByRepositoryId("repo-prov-rec").orElseThrow().sparseGenerationId());

            EnrichResponse repairedEnrich = enrichmentService.enrich("repo-prov-rec");
            assertEquals("READY", repairedEnrich.getStatus());
            assertEquals(sparseGen2, repairedEnrich.getSparseGenerationId(),
                    "Enrichment must repair stale Stage 1 provenance row and complete READY for sparseGen2");
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("Invalid override directory preserves published READY index without BUILDING transition, preserves first-build FAILED reporting, and requires claim for valid rebuilds")
    void testInvalidOverridePreservesReadyIndexAndReportsFirstBuildFailure() throws Exception {
        Path project = tempDir.resolve("override-order-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Svc.java"),
                "package com.acme; public class Svc { public void step() { helper(); } private void helper() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-override").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-override"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStoreSpy = spy(new RepositoryEnrichmentStateStore(jdbc, noopTxManager()));
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-override-order";
        String sparseGen = publishStage1LocalRepo(repoId, project, luceneStore, stateStoreSpy, mock(VectorStore.class));

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStoreSpy, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());

        Path invalidOverride = tempDir.resolve("does-not-exist-workspace");
        try {
            // 1. First build (ABSENT, no published artifacts): invalid override fails without tryMarkBuilding and reports FAILED
            assertThrows(EnrichmentSourceException.class,
                    () -> service.enrichWithWorkspace(repoId, invalidOverride));
            verify(stateStoreSpy, never()).tryMarkBuilding(repoId, sparseGen);
            assertEquals(EnrichmentStatus.FAILED, stateStoreSpy.getEffectiveStatus(repoId, sparseGen),
                    "First-build failure with no usable artifacts must report FAILED");

            // 2. Valid build succeeds -> READY with published artifacts
            EnrichResponse readyResp = service.enrichWithWorkspace(repoId, project);
            assertEquals("READY", readyResp.getStatus());
            String csGen = readyResp.getCallSitesGenerationId();
            String graphGen = readyResp.getGraphGenerationId();
            assertNotNull(csGen);
            assertNotNull(graphGen);
            clearInvocations(stateStoreSpy);

            // 3. Rebuild with invalid override when READY index already exists -> must NOT call tryMarkBuilding or invalidate READY state
            assertThrows(EnrichmentSourceException.class,
                    () -> service.enrichWithWorkspace(repoId, invalidOverride));
            verify(stateStoreSpy, never()).tryMarkBuilding(repoId, sparseGen);
            verify(stateStoreSpy, never()).markFailedSafely(any(), any(), any());
            RepositoryEnrichmentState preserved = stateStoreSpy.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.READY, preserved.enrichmentStatus());
            assertEquals(csGen, preserved.callSitesGenerationId());
            assertEquals(graphGen, preserved.graphGenerationId());

            // 4. Rebuild requires successful BUILDING claim before running
            doReturn(false).when(stateStoreSpy).tryMarkBuilding(repoId, sparseGen);
            assertThrows(IndexingConflictException.class, () -> service.enrichWithWorkspace(repoId, project));
            doCallRealMethod().when(stateStoreSpy).tryMarkBuilding(repoId, sparseGen);

            // 5. Valid rebuild succeeds when claim is acquired
            EnrichResponse rebuilt = service.enrichWithWorkspace(repoId, project);
            assertEquals("READY", rebuilt.getStatus());
            assertNotEquals(csGen, rebuilt.getCallSitesGenerationId());
            assertNotEquals(graphGen, rebuilt.getGraphGenerationId());
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("Graph publication activation failure yields DEGRADED response with null graphGenerationId and zero graph counts")
    void testGraphActivationFailureDegradedOmitsUnpublishedStagingCounts() throws Exception {
        Path project = tempDir.resolve("graph-fail-counts-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Flow.java"),
                "package com.acme; public class Flow { public void run() { step(); } private void step() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-graph-counts").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-graph-counts"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStoreSpy = spy(new CodeGraphStore(jdbc, noopTxManager()));
        graphStoreSpy.shutdownSnapshotWarmer();
        AtomicBoolean failGraphPublish = new AtomicBoolean(true);
        doAnswer(inv -> {
            if (failGraphPublish.get()) {
                throw new IllegalStateException("Simulated graph activation failure");
            }
            return inv.callRealMethod();
        }).when(graphStoreSpy).publishGeneration(any());

        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStoreSpy, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-graph-fail-counts";
        publishStage1LocalRepo(repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());

        try {
            // Activation fails: DEGRADED with graphGenerationId == null must report 0 node/edge counts (not discarded staging counts)
            EnrichResponse degradedResp = service.enrich(repoId);
            assertEquals("DEGRADED", degradedResp.getStatus());
            assertNotNull(degradedResp.getCallSitesGenerationId());
            assertTrue(degradedResp.getCallSiteCount() >= 1);
            assertNull(degradedResp.getGraphGenerationId());
            assertEquals(0, degradedResp.getGraphNodeCount(),
                    "DEGRADED response with unpublished graph must report 0 graphNodeCount");
            assertEquals(0, degradedResp.getGraphEdgeCount(),
                    "DEGRADED response with unpublished graph must report 0 graphEdgeCount");

            // When publication succeeds, actual published counts are populated
            failGraphPublish.set(false);
            EnrichResponse readyResp = service.enrich(repoId);
            assertEquals("READY", readyResp.getStatus());
            assertNotNull(readyResp.getGraphGenerationId());
            assertTrue(readyResp.getGraphNodeCount() > 0);
            assertTrue(readyResp.getGraphEdgeCount() > 0);
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("Legacy pgvector-only repo without Lucene/provenance requires --path (422), adopts generationId, and remembers path on retry; 0-row repo throws 404")
    void testLegacyVectorStoreAdoptionWithExistingGenerationIdAndMissingPathGuard() throws Exception {
        Path project = tempDir.resolve("legacy-proj-with-gen");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("LegacySvc.java"),
                "package com.acme; public class LegacySvc { public void entry() { helper(); } private void helper() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-legacy-gen").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-legacy-gen"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());

        try {
            // 0 rows anywhere -> 404 EnrichmentNotIndexedException
            assertThrows(EnrichmentNotIndexedException.class, () -> service.enrich("missing-legacy-repo"));

            // Seed legacy pgvector chunks for "jp-gen" with an existing generationId (no Lucene index, no state row)
            seedLegacyVectorChunks("jp-gen", project, "gen-legacy-42", jdbc);

            // Missing --path -> 422 EnrichmentSourceException with exact actionable message
            EnrichmentSourceException ex = assertThrows(EnrichmentSourceException.class,
                    () -> service.enrich("jp-gen"));
            assertEquals("Repository 'jp-gen' was indexed before source-origin tracking was added. "
                    + "Re-run with: enrich jp-gen --path <local_project_path>", ex.getMessage());

            // Non-existent --path also triggers 422 guidance
            assertThrows(EnrichmentSourceException.class,
                    () -> service.enrich("jp-gen", tempDir.resolve("does-not-exist")));

            // First enrich with --path adopts gen-legacy-42, records LOCAL origin, hydrates via vector_store, publishes READY
            EnrichResponse first = service.enrich("jp-gen", project);
            assertEquals("READY", first.getStatus());
            assertEquals("gen-legacy-42", first.getSparseGenerationId());
            assertTrue(first.getCallSiteCount() >= 1);
            assertTrue(first.getGraphNodeCount() >= 1);
            assertTrue(first.getGraphEdgeCount() >= 1);

            RepositoryEnrichmentState saved = stateStore.findByRepositoryId("jp-gen").orElseThrow();
            assertEquals(EnrichmentSourceType.LOCAL, saved.sourceType());
            assertEquals(project.toAbsolutePath().normalize().toString(), saved.sourceLocation());
            assertEquals("gen-legacy-42", saved.sparseGenerationId());

            // Subsequent enrich without --path uses remembered LOCAL provenance cleanly
            EnrichResponse retry = service.enrich("jp-gen");
            assertEquals("READY", retry.getStatus());
            assertEquals("gen-legacy-42", retry.getSparseGenerationId());
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("Legacy pgvector-only repo with NULL generationId synthesizes legacy_pgvector_<repo> and hydrates NULL-gen chunks")
    void testLegacyVectorStoreAdoptionWithNullGenerationIdSynthesizesPrefix() throws Exception {
        Path project = tempDir.resolve("legacy-proj-null-gen");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("LegacyNull.java"),
                "package com.acme; public class LegacyNull { public void a() { b(); } private void b() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-legacy-null").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-legacy-null"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());

        try {
            seedLegacyVectorChunks("jp-null", project, null, jdbc);

            EnrichResponse response = service.enrich("jp-null", project);
            assertEquals("READY", response.getStatus());
            assertEquals("legacy_pgvector_jp-null", response.getSparseGenerationId());
            assertTrue(response.getCallSiteCount() >= 1);
            assertTrue(response.getGraphNodeCount() >= 1);
            assertTrue(response.getGraphEdgeCount() >= 1);

            RepositoryEnrichmentState saved = stateStore.findByRepositoryId("jp-null").orElseThrow();
            assertEquals("legacy_pgvector_jp-null", saved.sparseGenerationId());
            assertEquals(EnrichmentStatus.READY, saved.enrichmentStatus());
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    private static void seedLegacyVectorChunks(String repoId, Path projectRoot, String generationId, InMemoryJdbc jdbc)
            throws IOException {
        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        List<CodeChunk> chunks = new ArrayList<>(jpp.parse(projectRoot));
        chunks.forEach(c -> c.setRepositoryId(repoId));
        List<Document> docs = new DocumentConverter().convert(chunks);
        com.google.gson.Gson gson = new com.google.gson.Gson();
        for (Document doc : docs) {
            Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
            if (generationId != null) {
                meta.put(RetrievalConstants.METADATA_GENERATION_ID, generationId);
            } else {
                meta.remove(RetrievalConstants.METADATA_GENERATION_ID);
            }
            jdbc.addVectorRow(repoId, doc.getId(), generationId, gson.toJson(meta));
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
        private final List<MutableVectorRow> vectorRows = Collections.synchronizedList(new ArrayList<>());

        void addVectorRow(String repoId, String docId, String generationId, String metadataJson) {
            vectorRows.add(new MutableVectorRow(repoId, docId, generationId, metadataJson));
        }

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
            if (sql.contains("SELECT COUNT(*) FROM") && sql.contains("vector_store")) {
                String repo = String.valueOf(args[0]);
                int cnt = (int) vectorRows.stream().filter(r -> repo.equals(r.repoId)).count();
                return requiredType.cast(cnt);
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
            if (sql.contains("vector_store")) {
                try {
                    if (sql.contains("SELECT metadata->>'generationId'")) {
                        String repo = String.valueOf(args[0]);
                        for (MutableVectorRow v : vectorRows) {
                            if (repo.equals(v.repoId) && v.generationId != null && !v.generationId.isBlank()) {
                                ResultSet rs = mock(ResultSet.class);
                                when(rs.getString(1)).thenReturn(v.generationId);
                                return List.of(rowMapper.mapRow(rs, 0));
                            }
                        }
                        return List.of();
                    }
                    String repo = String.valueOf(args[0]);
                    String gen = String.valueOf(args[1]);
                    boolean allowNull = sql.contains("IS NULL");
                    String cursor = args.length == 4 ? String.valueOf(args[2]) : null;
                    int limit = (Integer) args[args.length - 1];
                    List<MutableVectorRow> matched = vectorRows.stream()
                            .filter(v -> repo.equals(v.repoId))
                            .filter(v -> gen.equals(v.generationId) || (allowNull && v.generationId == null))
                            .filter(v -> cursor == null || v.docId.compareTo(cursor) > 0)
                            .sorted(Comparator.comparing(v -> v.docId))
                            .limit(limit)
                            .toList();
                    List<T> rows = new ArrayList<>(matched.size());
                    for (int i = 0; i < matched.size(); i++) {
                        MutableVectorRow v = matched.get(i);
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("doc_id")).thenReturn(v.docId);
                        when(rs.getString("metadata_json")).thenReturn(v.metadataJson);
                        rows.add(rowMapper.mapRow(rs, i));
                    }
                    return rows;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            return List.of();
        }

        private record MutableVectorRow(String repoId, String docId, String generationId, String metadataJson) {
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
