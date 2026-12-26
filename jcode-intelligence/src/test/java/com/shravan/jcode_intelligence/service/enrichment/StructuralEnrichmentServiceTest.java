package com.shravan.jcode_intelligence.service.enrichment;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.resolution.TypeSolver;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.request.ChatRequest;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.enrichment.ChunkMetadataView;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import com.shravan.jcode_intelligence.exception.EnrichmentGenerationFenceException;
import com.shravan.jcode_intelligence.exception.EnrichmentNotIndexedException;
import com.shravan.jcode_intelligence.exception.EnrichmentParityException;
import com.shravan.jcode_intelligence.exception.EnrichmentSourceException;
import com.shravan.jcode_intelligence.exception.IndexingConflictException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.graph.GraphEdgeRecord;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.parser.TypeSolverSupport;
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
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsCalculator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.IndexingService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.calls.CallsService;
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
import java.util.Objects;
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
import java.util.concurrent.Executors;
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
            ParseResult<com.github.javaparser.ast.CompilationUnit> parseWorkerFile(
                    JavaParser javaParser,
                    Path workspaceRoot,
                    Path file,
                    Map<String, com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint.FileEntry> observedDigests)
                    throws IOException {
                totalParses.incrementAndGet();
                parseCountsByFile.computeIfAbsent(file.getFileName().toString(), k -> new AtomicInteger()).incrementAndGet();
                return super.parseWorkerFile(javaParser, workspaceRoot, file, observedDigests);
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

            // Now add a syntax-broken file, re-publish Stage 1 so the tree stays fingerprint-coherent,
            // and inject isolated LinkageError in CallSiteExtractor on Caller0.java
            clearInvocations(graphExtractorSpy, callSiteExtractorSpy);
            Files.writeString(src.resolve("BrokenSyntax.java"), "package com.acme; public class BrokenSyntax { void bad( ", StandardCharsets.UTF_8);
            String sparseGen2 = publishStage1LocalRepo(repoId, projectRoot, luceneStore, stateStore, vectorStore);
            doAnswer(inv -> {
                Path p = inv.getArgument(1);
                if (p.getFileName().toString().equals("Caller0.java")) {
                    throw new NoClassDefFoundError("javax/cache/FakeMissingType");
                }
                return inv.callRealMethod();
            }).when(callSiteExtractorSpy).extractFromCompilationUnit(any(), any(), any());

            EnrichResponse degradedResp = service.enrich(repoId);
            assertEquals("DEGRADED", degradedResp.getStatus());
            assertEquals(EnrichmentStatus.DEGRADED, stateStore.getEffectiveStatus(repoId, sparseGen2));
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
                    .when(stateStoreSpy).recordStage1Published(eq("repo-prov-rec"), any(), any(), any(), any(), any(), any());

            int indexed = indexer.indexProject(project.toString(), "repo-prov-rec");
            assertTrue(indexed > 0, "Stage 1 must complete and stay committed when provenance DB write fails");
            String sparseGen1 = luceneStore.getCurrentGeneration("repo-prov-rec").orElseThrow();
            assertTrue(stateStoreSpy.findByRepositoryId("repo-prov-rec").isEmpty());

            // DB recovers; enrich(repoId) flushes buffered pending provenance and succeeds
            EnrichResponse firstEnrich = enrichmentService.enrich("repo-prov-rec");
            assertEquals("READY", firstEnrich.getStatus());
            assertEquals(sparseGen1, firstEnrich.getSparseGenerationId());

            // Re-index G2 WITH durable provenance.json while DB row still points to sparseGen1 (e.g., DB write skipped/failed)
            LuceneGenerationStore.StagingSession g2Stage = luceneStore.stageGeneration("repo-prov-rec");
            g2Stage.writeDocuments(List.of(new Document("svc-doc", "void call() {}", Map.of(
                    "repositoryId", "repo-prov-rec", "generationId", g2Stage.getGenerationName(),
                    "filePath", "src/main/java/com/acme/Svc.java", "className", "Svc",
                    "elementName", "call", "type", "METHOD", "chunkId", "com.acme.Svc::METHOD::call()"))));
            g2Stage.setProvenance(new com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance(
                    g2Stage.getGenerationName(),
                    EnrichmentSourceType.LOCAL,
                    project.toAbsolutePath().normalize().toString(),
                    null,
                    null,
                    WorkspaceFingerprint.compute(project).fingerprint(),
                    1,
                    Instant.now()));
            luceneStore.publishGeneration(g2Stage);
            String sparseGen2 = g2Stage.getGenerationName();
            // DB row still points at sparseGen1!
            assertEquals(sparseGen1, stateStoreSpy.findByRepositoryId("repo-prov-rec").orElseThrow().sparseGenerationId());

            EnrichResponse repairedEnrich = enrichmentService.enrich("repo-prov-rec");
            assertEquals("READY", repairedEnrich.getStatus());
            assertEquals(sparseGen2, repairedEnrich.getSparseGenerationId(),
                    "Enrichment must reconstruct stale Stage 1 DB state from G2's durable provenance.json");

            // Now activate G3 WITHOUT provenance.json while DB holds tracked G2 -> must fail closed (PROVENANCE_MISSING)
            LuceneGenerationStore.StagingSession g3Stage = luceneStore.stageGeneration("repo-prov-rec");
            g3Stage.writeDocuments(List.of(new Document("svc-doc-3", "void call() {}", Map.of(
                    "repositoryId", "repo-prov-rec", "generationId", g3Stage.getGenerationName(),
                    "filePath", "src/main/java/com/acme/Svc.java", "className", "Svc",
                    "elementName", "call", "type", "METHOD", "chunkId", "com.acme.Svc::METHOD::call()"))));
            luceneStore.publishGeneration(g3Stage);
            String sparseGen3 = g3Stage.getGenerationName();
            assertThrows(EnrichmentSourceException.class, () -> enrichmentService.enrich("repo-prov-rec"),
                    "Active generation without provenance.json must fail closed instead of inheriting G2 origin");
            RepositoryEnrichmentState missingState = stateStoreSpy.findByRepositoryId("repo-prov-rec").orElseThrow();
            assertEquals(sparseGen3, missingState.sparseGenerationId());
            assertEquals(EnrichmentStatus.PROVENANCE_MISSING, missingState.enrichmentStatus());
            assertNull(missingState.sourceLocation());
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
            RepositoryEnrichmentState preserved = stateStoreSpy.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.READY, preserved.enrichmentStatus());
            assertEquals(csGen, preserved.callSitesGenerationId());
            assertEquals(graphGen, preserved.graphGenerationId());
            assertEquals(EnrichmentAttemptStatus.FAILED, preserved.attemptStatus());
            assertNotNull(preserved.attemptError());
            assertFalse(preserved.attemptError().isBlank());

            // Another coordinator claims the generation after the preflight state read.
            RepositoryEnrichmentStateStore otherCoordinator = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
            OutOfMemoryError preflightOom = new OutOfMemoryError("preflight OOM");
            JavaSourceDiscovery preflightDiscovery = spy(new JavaSourceDiscovery());
            doAnswer(inv -> {
                assertTrue(otherCoordinator.tryMarkBuilding(repoId, sparseGen));
                throw preflightOom;
            }).when(preflightDiscovery).discover(any());
            StructuralEnrichmentService preflightService = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStoreSpy, luceneStore, hydrator,
                    new CallSiteExtractor(), callSiteStore, new CodeGraphExtractor(), graphService,
                    new GitServiceImpl(), preflightDiscovery);
            assertSame(preflightOom, assertThrows(OutOfMemoryError.class,
                    () -> preflightService.enrichWithWorkspace(repoId, project)));
            RepositoryEnrichmentState afterOom = stateStoreSpy.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.READY, afterOom.enrichmentStatus());
            assertEquals(EnrichmentAttemptStatus.BUILDING, afterOom.attemptStatus());
            assertEquals(csGen, afterOom.callSitesGenerationId());
            String otherToken = otherCoordinator.consumeLastAcquiredAttemptToken();
            assertTrue(otherCoordinator.markFailed(repoId, sparseGen, otherToken, "end test attempt"));
            otherCoordinator.releaseBuildingAttemptOwnership(repoId, otherToken);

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

            CallsService callsService = new CallsService(
                    callSiteStore, luceneStore, jdbc, null,
                    new com.shravan.jcode_intelligence.llm.ResponseFormatter(),
                    new IntentRetrievalConfig(), "vector_store", stateStore);
            assertEquals("FOUND",
                    callsService.lookup(ChatRequest.forCalls("LegacySvc.helper", "jp-gen")).getCallLookup().getStatus(),
                    "CallsService must serve FOUND (not GENERATION_MISMATCH) for adopted legacy repo with Lucene absent");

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

            CallsService callsService = new CallsService(
                    callSiteStore, luceneStore, jdbc, null,
                    new com.shravan.jcode_intelligence.llm.ResponseFormatter(),
                    new IntentRetrievalConfig(), "vector_store", stateStore);
            assertEquals("FOUND",
                    callsService.lookup(ChatRequest.forCalls("LegacyNull.b", "jp-null")).getCallLookup().getStatus(),
                    "CallsService must serve FOUND for adopted untagged legacy_pgvector repository");

            // storedGen fallback must validate vector rows against the stored generation predicate (rejecting mismatched storedGen)
            seedLegacyVectorChunks("jp-gen-mismatch", project, "gen-actual-only", jdbc);
            stateStore.recordStage1Published(
                    "jp-gen-mismatch", "gen-stale-missing", EnrichmentSourceType.LOCAL,
                    project.toAbsolutePath().normalize().toString(), null, null);
            assertThrows(EnrichmentNotIndexedException.class,
                    () -> service.enrich("jp-gen-mismatch", project),
                    "storedGen with 0 matching vector_store chunks must be rejected instead of adopting unrelated generation rows");

            // Finding 3: expectedSparseGenerationId mismatch rejects legacy adoption BEFORE writing provenance
            seedLegacyVectorChunks("jp-expected-fence", project, "gen-legacy-real", jdbc);
            assertThrows(EnrichmentGenerationFenceException.class,
                    () -> service.enrich("jp-expected-fence", project, "gen-wrong-expected"));
            assertTrue(stateStore.findByRepositoryId("jp-expected-fence").isEmpty(),
                    "Legacy adoption must reject expectedSparseGenerationId mismatch before persisting provenance");

            // Finding 6: vector-only retry without --path validates saved sourceLocation against indexed paths
            seedLegacyVectorChunks("jp-retry-path-check", project, "gen-legacy-path-chk", jdbc);
            assertEquals("READY", service.enrich("jp-retry-path-check", project).getStatus());
            Files.deleteIfExists(pkg.resolve("LegacyNull.java"));
            Files.writeString(pkg.resolve("CompletelyDifferent.java"),
                    "package com.acme; public class CompletelyDifferent {}", StandardCharsets.UTF_8);
            assertThrows(EnrichmentParityException.class,
                    () -> service.enrich("jp-retry-path-check"),
                    "Vector-only retry without --path must reject mismatched saved sourceLocation just like --path overrides");
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("UNMANAGED_NO_MANIFEST with live Lucene CURRENT + legacy vector_store adopts cleanly without false fence failure, and reclaims unowned abandoned BUILDING while preserving READY")
    void testUnmanagedLiveLuceneAdoptionAndAbandonedBuildingReclamation() throws Exception {
        Path project = tempDir.resolve("unmanaged-reclaim-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("ServiceA.java"),
                "package com.acme; public class ServiceA { public void run() { work(); } private void work() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-unmanaged").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-unmanaged"), luceneStore);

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
            // Finding 2: UNMANAGED_NO_MANIFEST with live Lucene CURRENT + vector_store chunks succeeds cleanly
            String repoLegacyLucene = "repo-unmanaged-live-lucene";
            LuceneGenerationStore.StagingSession st = luceneStore.stageGeneration(repoLegacyLucene);
            String liveGen = st.getGenerationName();
            st.writeDocuments(List.of(new Document("svc-a-1", "void run() {}", Map.of(
                    "repositoryId", repoLegacyLucene, "generationId", liveGen,
                    "filePath", "src/main/java/com/acme/ServiceA.java", "className", "ServiceA",
                    "elementName", "run", "type", "METHOD", "chunkId", "com.acme.ServiceA::METHOD::run()"))));
            luceneStore.publishGeneration(st);
            seedLegacyVectorChunks(repoLegacyLucene, project, liveGen, jdbc);

            EnrichResponse adoptedResp = service.enrich(repoLegacyLucene, project);
            assertEquals("READY", adoptedResp.getStatus());
            assertEquals(liveGen, adoptedResp.getSparseGenerationId());

            // Finding 4: Unowned abandoned BUILDING attempt on READY repo is reclaimed (preserving READY), while owned claim returns 409
            String repoReclaim = "repo-abandoned-reclaim";
            String managedGen = publishStage1LocalRepo(repoReclaim, project, luceneStore, stateStore, mock(VectorStore.class));
            assertEquals("READY", service.enrich(repoReclaim).getStatus());

            // Simulate prior attempt that left READY + attemptStatus=BUILDING in DB using an external store instance (no live claim on stateStore)
            RepositoryEnrichmentStateStore externalStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
            assertTrue(externalStore.tryMarkBuilding(repoReclaim, managedGen));
            RepositoryEnrichmentState stuck = stateStore.findByRepositoryId(repoReclaim).orElseThrow();
            assertEquals(EnrichmentStatus.READY, stuck.enrichmentStatus());
            assertEquals(EnrichmentAttemptStatus.BUILDING, stuck.attemptStatus());

            // Retry with stateStore reclaims unowned abandoned BUILDING and reaches READY without 409
            EnrichResponse reclaimedResp = service.enrich(repoReclaim);
            assertEquals("READY", reclaimedResp.getStatus());

            // Whereas a live in-JVM claim owned by stateStore itself MUST NOT be cleared and throws 409
            assertTrue(stateStore.tryMarkBuilding(repoReclaim, managedGen));
            assertThrows(IndexingConflictException.class, () -> service.enrich(repoReclaim));
            assertTrue(stateStore.markFailed(repoReclaim, managedGen, "cleanup test claim"));
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Failed enrich retry on READY repo (source refusal or mid-extraction) preserves READY, generation IDs, and CallsService results; successful retry clears attempt error")
    void testRetryFailurePreservesReadyStateAndCallsServiceLookups() throws Exception {
        Path remoteGit = tempDir.resolve("retry-ready-git");
        Path pkg = remoteGit.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Billing.java"), """
                package com.acme;
                public class Billing {
                    public void charge() { settle(); }
                    private void settle() {}
                }
                """, StandardCharsets.UTF_8);

        String sha1;
        String branch;
        try (Git git = Git.init().setDirectory(remoteGit.toFile()).setInitialBranch("main").call()) {
            git.add().addFilepattern(".").call();
            sha1 = git.commit().setMessage("v1").setAuthor("t", "t@e.com").setCommitter("t", "t@e.com").call().getId().getName();
            branch = git.getRepository().getBranch();
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-retry-ready").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-retry-ready"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStoreSpy = spy(new RepositoryEnrichmentStateStore(jdbc, noopTxManager()));
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydratorSpy = spy(new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc));

        String repoId = "repo-retry-ready";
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

        indexer.indexGitRepository(remoteGit.toUri().toString(), repoId, branch);
        String sparseGen1 = luceneStore.getCurrentGeneration(repoId).orElseThrow();

        RepositoryConcurrencyManager concurrency = new RepositoryConcurrencyManager();
        GitServiceImpl gitSpy = spy(new GitServiceImpl());
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrency, stateStoreSpy, luceneStore, hydratorSpy,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                gitSpy, new JavaSourceDiscovery());

        CallsService callsService = new CallsService(
                callSiteStore, luceneStore, null, null,
                new com.shravan.jcode_intelligence.llm.ResponseFormatter(),
                new IntentRetrievalConfig(), "vector_store", stateStoreSpy);

        try {
            // 1. Initial enrichment reaches READY
            EnrichResponse initial = service.enrich(repoId);
            assertEquals("READY", initial.getStatus());
            String csGen1 = initial.getCallSitesGenerationId();
            String graphGen1 = initial.getGraphGenerationId();
            assertNotNull(csGen1);
            assertNotNull(graphGen1);
            assertEquals("FOUND", callsService.lookup(ChatRequest.forCalls("Billing.settle", repoId)).getCallLookup().getStatus());
            clearInvocations(stateStoreSpy);

            // Simulate a backend returning the wrong HEAD. A concurrent claim must survive preflight.
            RepositoryEnrichmentStateStore otherCoordinator = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
            AtomicReference<Path> rejectedClone = new AtomicReference<>();
            doAnswer(inv -> {
                rejectedClone.set(inv.getArgument(0));
                assertTrue(otherCoordinator.tryMarkBuilding(repoId, sparseGen1));
                return new GitService.GitOriginMetadata(branch, "f".repeat(40));
            }).when(gitSpy).resolveRepositoryOrigin(any());

            EnrichmentSourceException srcEx = assertThrows(EnrichmentSourceException.class, () -> service.enrich(repoId));
            assertTrue(srcEx.getMessage().contains("SHA mismatch"));
            verify(gitSpy, atLeastOnce()).cloneRepositoryAtCommit(remoteGit.toUri().toString(), branch, sha1);
            verify(stateStoreSpy, never()).tryMarkBuilding(repoId, sparseGen1);
            assertFalse(concurrency.isLocked(repoId));
            assertFalse(Files.exists(rejectedClone.get()));

            RepositoryEnrichmentState afterSourceFail = stateStoreSpy.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.READY, afterSourceFail.enrichmentStatus());
            assertEquals(csGen1, afterSourceFail.callSitesGenerationId());
            assertEquals(graphGen1, afterSourceFail.graphGenerationId());
            assertEquals(EnrichmentAttemptStatus.BUILDING, afterSourceFail.attemptStatus());
            String otherToken = otherCoordinator.consumeLastAcquiredAttemptToken();
            assertTrue(otherCoordinator.markFailed(repoId, sparseGen1, otherToken, "end test claim"));
            otherCoordinator.releaseBuildingAttemptOwnership(repoId, otherToken);
            doCallRealMethod().when(gitSpy).resolveRepositoryOrigin(any());
            assertEquals("FOUND", callsService.lookup(ChatRequest.forCalls("Billing.settle", repoId)).getCallLookup().getStatus());

            AtomicBoolean sawReadyAndBuildingDuringExtraction = new AtomicBoolean(false);
            doAnswer(inv -> {
                RepositoryEnrichmentState midRun = stateStoreSpy.findByRepositoryId(repoId).orElseThrow();
                if (midRun.enrichmentStatus() == EnrichmentStatus.READY
                        && midRun.attemptStatus() == EnrichmentAttemptStatus.BUILDING) {
                    sawReadyAndBuildingDuringExtraction.set(true);
                }
                throw new IllegalStateException("Simulated mid-extraction hydration crash");
            }).when(hydratorSpy).streamStage1Chunks(eq(repoId), eq(sparseGen1), any());

            assertThrows(IllegalStateException.class, () -> service.enrich(repoId));
            assertTrue(sawReadyAndBuildingDuringExtraction.get(),
                    "During retry on READY repo, status must remain READY while attempt_status is BUILDING");

            RepositoryEnrichmentState afterMidFail = stateStoreSpy.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.READY, afterMidFail.enrichmentStatus());
            assertEquals(csGen1, afterMidFail.callSitesGenerationId());
            assertEquals(graphGen1, afterMidFail.graphGenerationId());
            assertEquals(EnrichmentAttemptStatus.FAILED, afterMidFail.attemptStatus());
            assertTrue(afterMidFail.attemptError() != null
                    && afterMidFail.attemptError().contains("Simulated mid-extraction hydration crash"));
            assertEquals("FOUND", callsService.lookup(ChatRequest.forCalls("Billing.settle", repoId)).getCallLookup().getStatus());

            // 4. Subsequent clean retry succeeds, clears attempt_error, and sets attempt_status=SUCCEEDED
            doCallRealMethod().when(hydratorSpy).streamStage1Chunks(eq(repoId), eq(sparseGen1), any());
            EnrichResponse recovered = service.enrich(repoId);
            assertEquals("READY", recovered.getStatus());
            RepositoryEnrichmentState afterSuccess = stateStoreSpy.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.READY, afterSuccess.enrichmentStatus());
            assertEquals(EnrichmentAttemptStatus.SUCCEEDED, afterSuccess.attemptStatus());
            assertNull(afterSuccess.attemptError());
            assertEquals("FOUND", callsService.lookup(ChatRequest.forCalls("Billing.settle", repoId)).getCallLookup().getStatus());
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("First-time ABSENT failure blocks CallsService (ENRICHMENT_REQUIRED), Stage 1 advance invalidates prior READY, and stale completion write throws conflict")
    void testFirstTimeFailureStage1AdvanceAndStaleCompletionFence() throws Exception {
        Path project = tempDir.resolve("first-fail-and-fence-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Flow.java"), """
                package com.acme;
                public class Flow {
                    public void run() { work(); }
                    private void work() {}
                }
                """, StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-first-fail").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-first-fail"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStoreSpy = spy(new RepositoryEnrichmentStateStore(jdbc, noopTxManager()));
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStoreSpy, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());
        CallsService callsService = new CallsService(
                callSiteStore, luceneStore, null, null,
                new com.shravan.jcode_intelligence.llm.ResponseFormatter(),
                new IntentRetrievalConfig(), "vector_store", stateStoreSpy);

        try {
            // 1. First-time ABSENT repo fails during source resolution -> FAILED + ENRICHMENT_REQUIRED
            String repoFailFirst = "repo-absent-fail";
            Path remoteGit = tempDir.resolve("absent-fail-git");
            Files.createDirectories(remoteGit.resolve("src/main/java/com/acme"));
            Files.writeString(remoteGit.resolve("src/main/java/com/acme/Flow.java"),
                    Files.readString(pkg.resolve("Flow.java")), StandardCharsets.UTF_8);
            String branch;
            try (Git git = Git.init().setDirectory(remoteGit.toFile()).setInitialBranch("main").call()) {
                git.add().addFilepattern(".").call();
                git.commit().setMessage("init").setAuthor("t", "t@e.com").setCommitter("t", "t@e.com").call();
                branch = git.getRepository().getBranch();
            }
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
            indexer.indexGitRepository(remoteGit.toUri().toString(), repoFailFirst, branch);

            // Replace the source with unrelated history so the Stage 1 commit no longer exists.
            Path unrelated = tempDir.resolve("unrelated-history");
            try (Git git = Git.init().setDirectory(unrelated.toFile()).setInitialBranch(branch).call()) {
                Files.writeString(unrelated.resolve("README.md"), "unrelated history");
                git.add().addFilepattern(".").call();
                git.commit().setMessage("replacement").setAuthor("t", "t@e.com").setCommitter("t", "t@e.com").call();
            }
            new GitServiceImpl().cleanupRepository(remoteGit, true);
            Files.move(unrelated, remoteGit);

            assertThrows(EnrichmentSourceException.class, () -> service.enrich(repoFailFirst));
            RepositoryEnrichmentState absentFailedState = stateStoreSpy.findByRepositoryId(repoFailFirst).orElseThrow();
            assertEquals(EnrichmentStatus.FAILED, absentFailedState.enrichmentStatus());
            assertEquals(EnrichmentAttemptStatus.FAILED, absentFailedState.attemptStatus());
            assertEquals("ENRICHMENT_REQUIRED",
                    callsService.lookup(ChatRequest.forCalls("Flow.work", repoFailFirst)).getCallLookup().getStatus());

            // 2. Stage 1 advance G1 (READY) -> G2 (unenriched) invalidates CallsService usability
            String repoAdvance = "repo-stage1-advance";
            indexer.indexProject(project.toString(), repoAdvance);
            EnrichResponse readyG1 = service.enrich(repoAdvance);
            assertEquals("READY", readyG1.getStatus());
            assertEquals("FOUND",
                    callsService.lookup(ChatRequest.forCalls("Flow.work", repoAdvance)).getCallLookup().getStatus());

            Files.writeString(pkg.resolve("Flow.java"),
                    "package com.acme; public class Flow { public void run() { work(); } private void work() {} public void extra() {} }",
                    StandardCharsets.UTF_8);
            indexer.indexProject(project.toString(), repoAdvance);
            assertEquals("ENRICHMENT_REQUIRED",
                    callsService.lookup(ChatRequest.forCalls("Flow.work", repoAdvance)).getCallLookup().getStatus(),
                    "Advancing Stage 1 to G2 must immediately require re-enrichment for CallsService");

            // 3. Stale DB completion rejection (sparse_generation_id advances right before markCompleted commits)
            String repoStaleComplete = "repo-stale-completion";
            indexer.indexProject(project.toString(), repoStaleComplete);
            String sparseG1 = luceneStore.getCurrentGeneration(repoStaleComplete).orElseThrow();

            doAnswer(inv -> {
                // Simulate concurrent Stage 1 DB update to G2 right before markCompleted executes
                stateStoreSpy.recordStage1Published(
                        repoStaleComplete, sparseG1 + "-newer", EnrichmentSourceType.LOCAL,
                        project.toAbsolutePath().normalize().toString(), null, null);
                return inv.callRealMethod();
            }).when(stateStoreSpy).markCompleted(eq(repoStaleComplete), eq(sparseG1), any(), any(), any(), any());

            assertThrows(EnrichmentGenerationFenceException.class,
                    () -> service.enrich(repoStaleComplete),
                    "Stale completion write rejected by DB must throw instead of returning READY");
            RepositoryEnrichmentState newerRow = stateStoreSpy.findByRepositoryId(repoStaleComplete).orElseThrow();
            assertEquals(sparseG1 + "-newer", newerRow.sparseGenerationId());
            assertEquals(EnrichmentStatus.ABSENT, newerRow.enrichmentStatus());
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("1-worker Stage 2 runs on managed executor so writer OOM cancels blocked resolver and propagates exact OutOfMemoryError")
    void testOneWorkerStage2WriterOomCancelsBlockedResolverAndMarksFencedFailed() throws Exception {
        Path project = tempDir.resolve("one-worker-oom");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Alpha.java"),
                "package com.acme; public class Alpha { public void a() { b(); } private void b() {} }",
                StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("Beta.java"),
                "package com.acme; public class Beta { public void c() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-1w-oom").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("cs-1w-oom"), luceneStore));

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);
        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();

        String repoId = "repo-1w-oom";
        String sparseGen = publishStage1LocalRepo(repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        OutOfMemoryError writerOom = new OutOfMemoryError("writer oom boom");
        CountDownLatch writerFailedLatch = new CountDownLatch(1);
        CountDownLatch secondWorkerBlockedLatch = new CountDownLatch(1);
        AtomicBoolean secondWorkerInterrupted = new AtomicBoolean(false);
        AtomicReference<Thread> secondWorkerThread = new AtomicReference<>();

        doAnswer(inv -> {
            assertTrue(secondWorkerBlockedLatch.await(5, TimeUnit.SECONDS),
                    "Worker should enter blocked parse before writer throws OOM");
            writerFailedLatch.countDown();
            throw writerOom;
        }).when(callSiteStoreSpy).addRecords(any(), anyList());

        AtomicInteger parsedIndex = new AtomicInteger(0);
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrencyManager, stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStoreSpy,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery()) {
            @Override
            ParseResult<com.github.javaparser.ast.CompilationUnit> parseWorkerFile(
                    JavaParser javaParser,
                    Path workspaceRoot,
                    Path file,
                    Map<String, WorkspaceFingerprint.FileEntry> observedDigests) throws IOException {
                if (parsedIndex.incrementAndGet() == 2) {
                    secondWorkerThread.set(Thread.currentThread());
                    secondWorkerBlockedLatch.countDown();
                    try {
                        Thread.sleep(30_000L);
                    } catch (InterruptedException ie) {
                        secondWorkerInterrupted.set(true);
                        Thread.currentThread().interrupt();
                    }
                }
                return super.parseWorkerFile(javaParser, workspaceRoot, file, observedDigests);
            }
        };
        service.setWorkerCount(1);

        try {
            OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, () -> service.enrich(repoId));
            assertSame(writerOom, thrown, "Exact original OutOfMemoryError must be rethrown");
            assertTrue(writerFailedLatch.getCount() == 0);
            assertTrue(secondWorkerBlockedLatch.getCount() == 0);
            assertTrue(secondWorkerInterrupted.get(),
                    "1-worker Stage 2 extraction must run on managed executor so writer OOM cancels blocked resolver");
            assertNotSame(Thread.currentThread(), secondWorkerThread.get());
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, sparseGen));
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));
            assertFalse(concurrencyManager.isLocked(repoId));
            assertFalse(callSiteStoreSpy.hasIndex(repoId));
            assertTrue(jdbc.getGraphGenerations(repoId).stream().noneMatch(g -> "STAGING".equals(g.status)));
        } finally {
            secondWorkerBlockedLatch.countDown();
            callSiteStoreSpy.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Genuine StackOverflowError escapes CodeGraphService.recordStage2FileObservations into fatal writer path")
    void testStackOverflowInRecordStage2FileObservationsEscapesIntoFatalWriterPath() throws Exception {
        Path project = tempDir.resolve("cg-soe-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Deep.java"),
                "package com.acme; public class Deep { public void run() { run(); } }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-cg-soe").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-cg-soe"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-cg-soe";
        String sparseGen = publishStage1LocalRepo(repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        StackOverflowError expectedSoe = new StackOverflowError("unexpected graph stack overflow");
        CodeGraphStore graphStoreThrowingSoe = spy(graphStore);
        CodeGraphService serviceSpy = spy(new CodeGraphService(new CodeGraphExtractor(), graphStoreThrowingSoe, luceneStore) {
            @Override
            public void recordStage2FileObservations(Stage2GraphSession session, CodeGraphExtractor.FileObservations obs) {
                super.recordStage2FileObservations(session,
                        new CodeGraphExtractor.FileObservations(obs.filePath(), obs.typeHierarchies(), obs.callableModifiers(), obs.invocations(), obs.overrideRelations()));
            }
        });
        // Trigger StackOverflowError inside recordStage2FileObservations path via extractor catalog/observations hook
        CodeGraphExtractor extractorSpy = spy(new CodeGraphExtractor());
        doThrow(expectedSoe).when(serviceSpy).recordStage2FileObservations(any(), any());
        // Verify directly that real CodeGraphService does NOT catch StackOverflowError inside recordStage2FileObservations
        CodeGraphService throwingRealGraphService = new CodeGraphService(extractorSpy, graphStoreThrowingSoe, luceneStore);
        CodeGraphExtractor.TypeHierarchyObservation soeHierarchy = mock(CodeGraphExtractor.TypeHierarchyObservation.class);
        when(soeHierarchy.typeFqn()).thenThrow(expectedSoe);
        CodeGraphExtractor.FileObservations explodingObs = new CodeGraphExtractor.FileObservations(
                "src/main/java/com/acme/Deep.java",
                List.of(soeHierarchy),
                List.of(),
                List.of(),
                List.of());
        CodeGraphService.Stage2GraphSession directSession = throwingRealGraphService.startStage2Session(
                repoId, "direct-soe-gen", "job-direct", sparseGen, "rev-1");
        assertSame(expectedSoe, assertThrows(StackOverflowError.class,
                () -> throwingRealGraphService.recordStage2FileObservations(directSession, explodingObs)),
                "CodeGraphService.recordStage2FileObservations must let StackOverflowError escape");
        throwingRealGraphService.discardStage2Session(directSession, "cleanup");

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                extractorSpy, serviceSpy,
                new GitServiceImpl(), new JavaSourceDiscovery());

        try {
            StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> service.enrich(repoId));
            assertSame(expectedSoe, thrown);
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, sparseGen));
            assertTrue(jdbc.getGraphGenerations(repoId).stream().noneMatch(g -> "STAGING".equals(g.status)));
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Termination barrier awaits extraction FIRST then writer SECOND, marks FAILED before extended wait while preserving ownership/lock/workspace, and never deletes caller-owned workspace")
    void testTeardownBarrierOrderingRateLimitedWaitAndCleanupInvariants() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Runtime.getRuntime().availableProcessors() >= 2,
                "Requires at least 2 processors for 2 parallel extraction workers");
        Path project = tempDir.resolve("barrier-git-remote");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        for (int i = 0; i < 4; i++) {
            Files.writeString(pkg.resolve("Unit" + i + ".java"),
                    "package com.acme; public class Unit" + i + " { public void f() {} }",
                    StandardCharsets.UTF_8);
        }
        String branch;
        try (Git git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call()) {
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor("t", "t@e.com").setCommitter("t", "t@e.com").call();
            branch = git.getRepository().getBranch();
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-barrier").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        Path csBaseDir = tempDir.resolve("cs-barrier");
        CallSiteIndexStore callSiteStoreSpy = spy(new CallSiteIndexStore(csBaseDir, luceneStore));

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStoreSpy = spy(new RepositoryEnrichmentStateStore(jdbc, noopTxManager()));
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphServiceSpy = spy(new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore));
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);
        RepositoryConcurrencyManager concurrencyManagerSpy = spy(new RepositoryConcurrencyManager());
        GitServiceImpl gitServiceSpy = spy(new GitServiceImpl());

        String repoId = "repo-barrier-git";
        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        IndexingServiceImpl indexer = new IndexingServiceImpl(
                jpp, new DocumentConverter(), mock(VectorStore.class), gitServiceSpy, jdbc,
                new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(be), cc, mock(RepositoryManagementService.class),
                concurrencyManagerSpy, null, null, null, null, null,
                luceneStore, null, null, null, stateStoreSpy, null);
        indexer.indexGitRepository(project.toUri().toString(), repoId, branch);
        String sparseGen = luceneStore.getCurrentGeneration(repoId).orElseThrow();

        List<String> timeline = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch slowWorkerStarted = new CountDownLatch(1);
        CountDownLatch releaseSlowWorker = new CountDownLatch(1);
        AtomicBoolean ownershipDuringWait = new AtomicBoolean(false);
        AtomicBoolean lockDuringWait = new AtomicBoolean(false);
        AtomicBoolean stageDirPresentDuringWait = new AtomicBoolean(false);
        AtomicReference<EnrichmentStatus> statusDuringWait = new AtomicReference<>();
        AtomicInteger timeoutErrorCount = new AtomicInteger(0);

        AtomicInteger workerFileCounter = new AtomicInteger(0);
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrencyManagerSpy, stateStoreSpy, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStoreSpy,
                new CodeGraphExtractor(), graphServiceSpy,
                gitServiceSpy, new JavaSourceDiscovery()) {
            @Override
            ParseResult<com.github.javaparser.ast.CompilationUnit> parseWorkerFile(
                    JavaParser javaParser,
                    Path workspaceRoot,
                    Path file,
                    Map<String, WorkspaceFingerprint.FileEntry> observedDigests) throws IOException {
                int idx = workerFileCounter.incrementAndGet();
                if (idx == 1) {
                    slowWorkerStarted.countDown();
                    while (releaseSlowWorker.getCount() > 0) {
                        try {
                            releaseSlowWorker.await(20, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ignored) {
                            // Keep ignoring interrupts until timeout observer verifies state and releases
                        }
                    }
                    return super.parseWorkerFile(javaParser, workspaceRoot, file, observedDigests);
                }
                try {
                    slowWorkerStarted.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                throw new AssertionError("worker boom");
            }
        };
        service.setWorkerCount(2);
        service.setExecutorShutdownWaitMillis(15L);
        service.setTeardownLogCooldownMillis(5_000L);
        service.setTeardownTimeoutObserver((execName, waitedMs) -> {
            timeoutErrorCount.incrementAndGet();
            timeline.add("timeout-error:" + execName);
            statusDuringWait.set(stateStoreSpy.getEffectiveStatus(repoId, sparseGen));
            ownershipDuringWait.set(stateStoreSpy.hasActiveBuildingAttemptOwnership(repoId));
            lockDuringWait.set(concurrencyManagerSpy.isLocked(repoId));
            Path repoCsDir = csBaseDir.resolve(repoId);
            if (Files.exists(repoCsDir)) {
                try (var s = Files.list(repoCsDir)) {
                    stageDirPresentDuringWait.set(s.anyMatch(p -> p.getFileName().toString().startsWith("stage-")));
                } catch (IOException ignored) {
                }
            }
            releaseSlowWorker.countDown();
        });

        service.setExtractionExecutorFactory((workers, prefix) -> {
            var delegate = Executors.newFixedThreadPool(workers, r -> {
                Thread t = new Thread(r, prefix + "-t");
                t.setDaemon(true);
                return t;
            });
            return new TrackingExecutorService(delegate, "extract", timeline);
        });
        service.setWriterExecutorFactory(rId -> {
            var delegate = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "writer-" + rId);
                t.setDaemon(true);
                return t;
            });
            return new TrackingExecutorService(delegate, "writer", timeline);
        });

        doAnswer(inv -> {
            timeline.add("markFailedSafely");
            return inv.callRealMethod();
        }).when(stateStoreSpy).markFailedSafely(eq(repoId), eq(sparseGen), anyString(), any());
        doAnswer(inv -> {
            timeline.add("discardCallSites");
            return inv.callRealMethod();
        }).when(callSiteStoreSpy).discardGeneration(any());
        doAnswer(inv -> {
            timeline.add("cleanupClone");
            return inv.callRealMethod();
        }).when(gitServiceSpy).cleanupRepository(any(), org.mockito.ArgumentMatchers.anyBoolean());
        doAnswer(inv -> {
            timeline.add("releaseOwnership");
            return inv.callRealMethod();
        }).when(stateStoreSpy).releaseBuildingAttemptOwnership(eq(repoId), any());
        doAnswer(inv -> {
            timeline.add("releaseLock");
            return inv.callRealMethod();
        }).when(concurrencyManagerSpy).release(repoId);

        try {
            AssertionError thrown = assertThrows(AssertionError.class, () -> service.enrich(repoId));
            assertEquals("worker boom", thrown.getMessage());

            assertTrue(timeoutErrorCount.get() >= 1, "Deadline expiry observer must fire");
            assertEquals(EnrichmentStatus.FAILED, statusDuringWait.get(),
                    "Coordinator must persist FAILED BEFORE extended wait finishes");
            assertTrue(ownershipDuringWait.get(), "Attempt token must remain owned until cleanup after termination");
            assertTrue(lockDuringWait.get(), "Repository lock must remain held until cleanup after termination");
            assertTrue(stageDirPresentDuringWait.get(), "Staging directory must stay intact during teardown wait");
            assertFalse(stateStoreSpy.hasActiveBuildingAttemptOwnership(repoId));
            assertFalse(concurrencyManagerSpy.isLocked(repoId));

            int writerShutdownNow = timeline.indexOf("shutdownNow:writer");
            int extractShutdownNow = timeline.indexOf("shutdownNow:extract");
            int extractJoined = timeline.indexOf("terminated:extract");
            int writerJoined = timeline.indexOf("terminated:writer");
            int markFailedIdx = timeline.indexOf("markFailedSafely");
            int timeoutIdx = timeline.indexOf("timeout-error:stage2-enrichment-extract");
            int discardIdx = timeline.indexOf("discardCallSites");
            int cloneIdx = timeline.indexOf("cleanupClone");
            int ownershipIdx = timeline.indexOf("releaseOwnership");
            int lockIdx = timeline.indexOf("releaseLock");

            assertTrue(writerShutdownNow >= 0 && extractShutdownNow >= 0);
            assertTrue(markFailedIdx >= 0 && markFailedIdx < timeoutIdx,
                    "markFailedSafely must run BEFORE extended timeout wait: " + timeline);
            assertTrue(writerShutdownNow < extractJoined && extractShutdownNow < extractJoined,
                    "Both shutdownNow() calls must precede awaiting extraction executor: " + timeline);
            assertTrue(extractJoined < writerJoined,
                    "Extraction executor must terminate BEFORE writer executor is joined: " + timeline);
            assertTrue(writerJoined < discardIdx, "Staging discard must wait until both executors terminate: " + timeline);
            assertTrue(discardIdx < cloneIdx && cloneIdx < ownershipIdx && ownershipIdx < lockIdx,
                    "Cleanup order must be discard -> delete clone -> release ownership -> release lock: " + timeline);

            // Caller-owned inline clone workspace must NEVER be deleted on Stage 2 failure
            Path callerClone = tempDir.resolve("caller-owned-inline-clone");
            Files.createDirectories(callerClone.resolve("src/main/java/com/acme"));
            Files.writeString(callerClone.resolve("src/main/java/com/acme/InlineA.java"),
                    "package com.acme; public class InlineA { public void run() { work(); } private void work() {} }", StandardCharsets.UTF_8);
            String inlineRepo = "repo-caller-clone";
            String inlineSparse = publishStage1LocalRepo(inlineRepo, callerClone, luceneStore, stateStoreSpy, mock(VectorStore.class));

            doThrow(new IllegalStateException("inline failure")).when(callSiteStoreSpy).addRecords(any(), anyList());
            StructuralEnrichmentService inlineService = new StructuralEnrichmentService(
                    concurrencyManagerSpy, stateStoreSpy, luceneStore, hydrator,
                    new CallSiteExtractor(), callSiteStoreSpy,
                    new CodeGraphExtractor(), graphServiceSpy,
                    gitServiceSpy, new JavaSourceDiscovery());
            assertThrows(IllegalStateException.class,
                    () -> inlineService.enrichWithWorkspace(inlineRepo, callerClone, inlineSparse));
            assertTrue(Files.exists(callerClone.resolve("src/main/java/com/acme/InlineA.java")),
                    "Stage 2 failure must NEVER delete caller-owned inline clone workspace");
        } finally {
            callSiteStoreSpy.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Coordinator interruption waits for executors before cleanup, restores interrupt flag after cleanup, and partial startup/cleanup errors never mask primary failure")
    void testCoordinatorInterruptionPartialStartupAndSecondaryCleanupSafety() throws Exception {
        Path project = tempDir.resolve("coord-int-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Solo.java"),
                "package com.acme; public class Solo { public void x() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-coord").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("cs-coord"), luceneStore));

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);
        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();

        String repoId = "repo-coord-int";
        String sparseGen = publishStage1LocalRepo(repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        AtomicBoolean discardSawInterruptedFlag = new AtomicBoolean(false);
        doAnswer(inv -> {
            discardSawInterruptedFlag.set(Thread.currentThread().isInterrupted());
            throw new IllegalStateException("secondary discard failure");
        }).doCallRealMethod().when(callSiteStoreSpy).discardGeneration(any());

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrencyManager, stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStoreSpy,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery()) {
            @Override
            ParseResult<com.github.javaparser.ast.CompilationUnit> parseWorkerFile(
                    JavaParser javaParser,
                    Path workspaceRoot,
                    Path file,
                    Map<String, WorkspaceFingerprint.FileEntry> observedDigests) throws IOException {
                workerEntered.countDown();
                try {
                    Thread.sleep(5_000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    workerExited.countDown();
                }
                return super.parseWorkerFile(javaParser, workspaceRoot, file, observedDigests);
            }
        };
        service.setWorkerCount(1);

        Thread mainThread = Thread.currentThread();
        Thread interrupter = new Thread(() -> {
            try {
                if (workerEntered.await(5, TimeUnit.SECONDS)) {
                    mainThread.interrupt();
                }
            } catch (InterruptedException ignored) {
            }
        });
        interrupter.setDaemon(true);
        interrupter.start();

        try {
            IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> service.enrich(repoId));
            assertTrue(thrown.getMessage().contains("interrupted"),
                    "Primary coordinator interruption must not be masked by secondary discard failure");
            assertTrue(Thread.interrupted(),
                    "Coordinator thread interrupt flag must be restored AFTER teardown and cleanup complete");
            assertFalse(discardSawInterruptedFlag.get(),
                    "Cleanup steps must execute before interrupt flag is restored");
            assertEquals(0, workerExited.getCount(),
                    "Worker must be terminated before enrich returns");
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, sparseGen));
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));
            assertFalse(concurrencyManager.isLocked(repoId));

            // Partial executor startup failure (extraction executor creation throws RejectedExecutionException)
            String repoStartupFail = "repo-startup-fail";
            String sparseStartup = publishStage1LocalRepo(repoStartupFail, project, luceneStore, stateStore, mock(VectorStore.class));
            AtomicBoolean writerWasShutdown = new AtomicBoolean(false);
            AtomicReference<java.util.concurrent.ExecutorService> writerExecRef = new AtomicReference<>();
            service.setWriterExecutorFactory(rId -> {
                var delegate = Executors.newSingleThreadExecutor();
                var tracked = new TrackingExecutorService(delegate, "writer-startup", new ArrayList<>()) {
                    @Override
                    public List<Runnable> shutdownNow() {
                        writerWasShutdown.set(true);
                        return super.shutdownNow();
                    }
                };
                writerExecRef.set(tracked);
                return tracked;
            });
            service.setExtractionExecutorFactory((workers, prefix) -> {
                throw new java.util.concurrent.RejectedExecutionException("pool creation denied");
            });

            java.util.concurrent.RejectedExecutionException startupEx = assertThrows(
                    java.util.concurrent.RejectedExecutionException.class,
                    () -> service.enrich(repoStartupFail));
            assertEquals("pool creation denied", startupEx.getMessage());
            assertTrue(writerWasShutdown.get(), "Writer started before extraction failure must be shut down");
            assertNotNull(writerExecRef.get());
            assertTrue(writerExecRef.get().isTerminated(),
                    "Writer started before extraction failure must be terminated");
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoStartupFail, sparseStartup));
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoStartupFail));
            assertFalse(concurrencyManager.isLocked(repoStartupFail));
        } finally {
            Thread.interrupted();
            callSiteStoreSpy.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    static class TrackingExecutorService extends java.util.concurrent.AbstractExecutorService {
        private final java.util.concurrent.ExecutorService delegate;
        private final String label;
        private final List<String> timeline;
        private final AtomicBoolean terminatedRecorded = new AtomicBoolean(false);

        TrackingExecutorService(java.util.concurrent.ExecutorService delegate, String label, List<String> timeline) {
            this.delegate = delegate;
            this.label = label;
            this.timeline = timeline;
        }

        @Override public void shutdown() { delegate.shutdown(); }
        @Override public List<Runnable> shutdownNow() {
            timeline.add("shutdownNow:" + label);
            return delegate.shutdownNow();
        }
        @Override public boolean isShutdown() { return delegate.isShutdown(); }
        @Override public boolean isTerminated() {
            boolean done = delegate.isTerminated();
            if (done && terminatedRecorded.compareAndSet(false, true)) {
                timeline.add("terminated:" + label);
            }
            return done;
        }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            boolean done = delegate.awaitTermination(timeout, unit);
            if (done && terminatedRecorded.compareAndSet(false, true)) {
                timeline.add("terminated:" + label);
            }
            return done;
        }
        @Override public void execute(Runnable command) { delegate.execute(command); }
    }

    @Test
    @DisplayName("Stage 2 rejects invalid solver config, disables rotation at 0, rotates cleanly with 1 worker, and never creates empty trailing context at EOF")
    void testStage2SolverRotationConfigValidationAndLifecycleMetrics() throws Exception {
        Path project = tempDir.resolve("rotation-proj");
        Path pkg = project.resolve("src/main/java/com/rot");
        Files.createDirectories(pkg);
        for (int i = 0; i < 4; i++) {
            Files.writeString(pkg.resolve("Item" + i + ".java"), """
                    package com.rot;
                    public class Item%d {
                        public void step() { helper(); }
                        private void helper() {}
                    }
                    """.formatted(i), StandardCharsets.UTF_8);
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-rot").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-rot"), luceneStore);

        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-rot";
        publishStage1LocalRepo(repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());

        try {
            assertThrows(IllegalArgumentException.class, () -> service.setSolverParsedFilesCacheLimit(0));
            assertThrows(IllegalArgumentException.class, () -> service.setSolverRotationFiles(-1));

            // 1. 4 files with rotation=2 -> retires context 1 after 2 files, rotates ONCE for file 3,
            //    retires context 2 after file 4 (EOF) without allocating a 3rd trailing context.
            service.setWorkerCount(1);
            service.setSolverParsedFilesCacheLimit(2);
            service.setSolverRotationFiles(2);
            EnrichResponse rot4Resp = service.enrich(repoId);
            assertEquals("READY", rot4Resp.getStatus());
            var rot4Metrics = service.getLastAttemptSolverMetrics();
            assertEquals(1, rot4Metrics.totalSolverRotations(),
                    "4 files with rotation=2 must rotate once and NOT allocate an empty trailing context at EOF");
            assertTrue(rot4Metrics.peakParsedFilesCacheOccupancy() <= 2,
                    "Peak parsedFiles occupancy must stay bounded at limit=2");
            assertTrue(rot4Metrics.totalFacadeEvictions() >= 1);

            // 2. Add 5th unparseable file: degraded file still counts toward rotation -> 2 rotations total
            Files.writeString(pkg.resolve("Bad.java"), "package com.rot; public class Bad { ??? }", StandardCharsets.UTF_8);
            publishStage1LocalRepo(repoId, project, luceneStore, stateStore, mock(VectorStore.class));
            EnrichResponse rot5Resp = service.enrich(repoId);
            assertEquals("DEGRADED", rot5Resp.getStatus());
            assertEquals(2, service.getLastAttemptSolverMetrics().totalSolverRotations(),
                    "5th degraded file after threshold 4 must trigger 2nd rotation cleanly");

            // 3. rotation=0 disables periodic rotation cleanly
            service.setSolverRotationFiles(0);
            EnrichResponse disabledResp = service.enrich(repoId);
            assertEquals("DEGRADED", disabledResp.getStatus());
            assertEquals(0, service.getLastAttemptSolverMetrics().totalSolverRotations(),
                    "solverRotationFiles=0 must disable periodic rotation");
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Phase 3: adaptive large-repo worker cap defaults, validation, and small-input effective worker calculation")
    void testStage2Phase3AdaptiveWorkerCapAndDefaults() {
        assertEquals(16, StructuralEnrichmentService.DEFAULT_WRITER_QUEUE_CAPACITY);
        assertEquals(2, StructuralEnrichmentService.DEFAULT_LARGE_REPO_WORKER_CAP);
        assertEquals(64, StructuralEnrichmentService.LARGE_REPO_SOURCE_ROOTS_THRESHOLD);
        assertEquals(5_000, StructuralEnrichmentService.LARGE_REPO_FILES_THRESHOLD);

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(),
                mock(RepositoryEnrichmentStateStore.class),
                mock(LuceneGenerationStore.class),
                mock(Stage1ChunkHydrator.class),
                new CallSiteExtractor(),
                mock(CallSiteIndexStore.class),
                new CodeGraphExtractor(),
                mock(CodeGraphService.class),
                new GitServiceImpl(),
                new JavaSourceDiscovery());
        assertThrows(IllegalArgumentException.class, () -> service.setLargeRepoWorkerCap(-1));
        service.setLargeRepoWorkerCap(0);

        // Normal repo under both thresholds keeps configured workerCount
        assertEquals(4, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 2, 64, 5_000));
        // Exceeding sourceRoots > 64 OR eligibleFiles > 5000 applies largeRepoWorkerCap
        assertEquals(2, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 2, 65, 100));
        assertEquals(2, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 2, 10, 5_001));
        // largeRepoWorkerCap == 0 disables the adaptive cap
        assertEquals(4, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 0, 200, 10_000));

        // computeEffectiveWorkers applies small-input (< 4 files -> 1 worker) and bounds to maxWorkers
        assertEquals(1, TypeSolverSupport.computeEffectiveWorkers(4, 1));
        assertEquals(1, TypeSolverSupport.computeEffectiveWorkers(4, 3));
        assertEquals(1, TypeSolverSupport.computeEffectiveWorkers(1, 100));
        int cappedForFourFiles = TypeSolverSupport.computeEffectiveWorkers(2, 4);
        assertTrue(cappedForFourFiles >= 1 && cappedForFourFiles <= 2);
    }

    @Test
    @DisplayName("Phase 3: formatParseFailureDiagnostics folds whitespace, caps at 3 problems and 240 chars, and surfaces line/col")
    void testStage2FormatParseFailureDiagnostics() {
        String emptyMsg = StructuralEnrichmentService.formatParseFailureDiagnostics(null);
        assertEquals("problems=0: [no compilation unit produced]", emptyMsg);

        JavaParser parser = new JavaParserConfig().javaParser();
        ParseResult<com.github.javaparser.ast.CompilationUnit> realFailure = parser.parse(
                "package com.diag;\npublic class Bad {\n  void f() {\n    int x = ;\n  }\n}\n");
        assertFalse(realFailure.isSuccessful());
        String realDiag = StructuralEnrichmentService.formatParseFailureDiagnostics(realFailure);
        assertTrue(realDiag.startsWith("problems="), "Unexpected diagnostics prefix: " + realDiag);
        assertTrue(realDiag.contains("(line "), "Expected line/col in verbose parse failure: " + realDiag);

        String longMsg = "B".repeat(300);
        ParseResult<com.github.javaparser.ast.CompilationUnit> synthetic = new ParseResult<>(
                null,
                List.of(
                        new com.github.javaparser.Problem("first\n   line\t\tproblem", null, null),
                        new com.github.javaparser.Problem(longMsg, null, null),
                        new com.github.javaparser.Problem("third problem", null, null),
                        new com.github.javaparser.Problem("fourth omitted", null, null),
                        new com.github.javaparser.Problem("fifth omitted", null, null)),
                null);
        String formatted = StructuralEnrichmentService.formatParseFailureDiagnostics(synthetic);
        assertTrue(formatted.startsWith("problems=5: ["), formatted);
        assertTrue(formatted.contains("first line problem"), "Expected folded whitespace: " + formatted);
        assertTrue(formatted.contains("B".repeat(237) + "..."), "Expected 240-char truncation: " + formatted);
        assertFalse(formatted.contains("fourth omitted"), "Only top 3 problems must be included: " + formatted);
        assertTrue(formatted.endsWith("| (+2 more)]"), "Expected remaining problem count suffix: " + formatted);
    }

    @Test
    @DisplayName("Phase 3: WriterBlockingQueue enforces bounded capacity/FIFO, excludes POISON from high-water mark, and captures metrics on enrich")
    void testStage2WriterBlockingQueueAndHighWaterMarkMetric() throws Exception {
        StructuralEnrichmentService.WriterBlockingQueue queue = new StructuralEnrichmentService.WriterBlockingQueue(2);
        var p1 = new StructuralEnrichmentService.FileExtractionPayload(List.of(), null, false);
        var p2 = new StructuralEnrichmentService.FileExtractionPayload(List.of(), null, false);
        var p3 = new StructuralEnrichmentService.FileExtractionPayload(List.of(), null, false);

        assertTrue(queue.offer(p1, 100, TimeUnit.MILLISECONDS));
        assertTrue(queue.offer(p2, 100, TimeUnit.MILLISECONDS));
        assertEquals(2, queue.getHighWaterMark());
        assertFalse(queue.offer(p3, 20, TimeUnit.MILLISECONDS), "Full queue at capacity 2 must apply backpressure");

        assertSame(p1, queue.take());
        assertTrue(queue.offer(StructuralEnrichmentService.POISON, 100, TimeUnit.MILLISECONDS));
        assertEquals(2, queue.getHighWaterMark(), "POISON sentinel must not inflate highWaterMark");
        assertSame(p2, queue.take());
        assertSame(StructuralEnrichmentService.POISON, queue.take());
        assertTrue(queue.offer(p3, 100, TimeUnit.MILLISECONDS));
        assertSame(p3, queue.take());
        assertEquals(2, queue.getHighWaterMark());

        // End-to-end verification that paused writer observes bounded writerQueueHighWaterMark in SolverLifecycleMetrics
        Path project = tempDir.resolve("hwm-proj");
        Path pkg = project.resolve("src/main/java/com/hwm");
        Files.createDirectories(pkg);
        for (int i = 0; i < 4; i++) {
            Files.writeString(pkg.resolve("Node" + i + ".java"),
                    "package com.hwm;\npublic class Node" + i + " { public void run() {} }\n",
                    StandardCharsets.UTF_8);
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-hwm").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-hwm"), luceneStore);
        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-hwm";
        publishStage1LocalRepo(repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());

        CountDownLatch allowWriterDrain = new CountDownLatch(1);
        AtomicBoolean observedFullQueue = new AtomicBoolean();
        service.setWorkerCount(1);
        service.setWriterQueueCapacity(2);
        service.setWriterQueueFullObserver(() -> {
            observedFullQueue.set(true);
            allowWriterDrain.countDown();
        });
        service.setWriterExecutorFactory(id -> Executors.newSingleThreadExecutor(r -> new Thread(() -> {
            try {
                allowWriterDrain.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            r.run();
        }, "paused-writer-" + id)));

        try {
            EnrichResponse resp = service.enrich(repoId);
            assertEquals("READY", resp.getStatus());
            assertTrue(observedFullQueue.get());
            assertEquals(2, service.getLastAttemptSolverMetrics().writerQueueHighWaterMark());
        } finally {
            allowWriterDrain.countDown();
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    void postRotationDependencyReadParticipatesInParityFence() throws Exception {
        Path project = tempDir.resolve("rotation-digest");
        Path pkg = Files.createDirectories(project.resolve("src/main/java/com/rot"));
        Path dependency = pkg.resolve("ZDependency.java");
        Files.writeString(pkg.resolve("AFirst.java"), "package com.rot; class AFirst {}");
        Files.writeString(pkg.resolve("BCaller.java"),
                "package com.rot; class BCaller { void call() { new ZDependency().invoke(); } }");
        Files.writeString(dependency, "package com.rot; class ZDependency { void invoke() {} }");

        RetrievalConfig config = new RetrievalConfig();
        config.setIndexDir(tempDir.resolve("sparse-rotation-digest").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore lucene = new LuceneGenerationStore(config, mapper, new LuceneQueryBuilder(config));
        CallSiteIndexStore calls = new CallSiteIndexStore(tempDir.resolve("calls-rotation-digest"), lucene);
        InMemoryJdbc jdbc = new InMemoryJdbc();
        RepositoryEnrichmentStateStore state = new RepositoryEnrichmentStateStore(jdbc, noopTxManager());
        CallSiteExtractor extractor = spy(new CallSiteExtractor());
        AtomicBoolean resolved = new AtomicBoolean();
        doAnswer(inv -> {
            Path file = inv.getArgument(1);
            if (file.getFileName().toString().equals("BCaller.java")) {
                com.github.javaparser.ast.CompilationUnit cu = inv.getArgument(2);
                var call = cu.findFirst(com.github.javaparser.ast.expr.MethodCallExpr.class).orElseThrow();
                assertEquals("com.rot.ZDependency", call.resolve().declaringType().getQualifiedName());
                resolved.set(true);
                Files.writeString(dependency,
                        "package com.rot; class ZDependency { void invoke() { int changed = 1; } }");
            }
            return inv.callRealMethod();
        }).when(extractor).extractFromCompilationUnit(any(), any(), any());

        try {
            String repo = "rotation-digest";
            String generation = publishStage1LocalRepo(repo, project, lucene, state, mock(VectorStore.class));
            StructuralEnrichmentService service = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), state, lucene, null, extractor, calls,
                    null, null, null, new JavaSourceDiscovery());
            service.setWorkerCount(1);
            service.setSolverRotationFiles(1);
            EnrichmentParityException failure = assertThrows(EnrichmentParityException.class,
                    () -> service.enrich(repo));
            assertTrue(resolved.get());
            assertTrue(failure.getMessage().contains("Resolved target source"));
            assertTrue(failure.getMessage().contains("ZDependency.java"));
            assertEquals(2, service.getLastAttemptSolverMetrics().totalSolverRotations());
            assertEquals(EnrichmentStatus.FAILED, state.getEffectiveStatus(repo, generation));
        } finally {
            calls.close();
            lucene.close();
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

    static String publishStage1LocalRepo(String repoId,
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
        String fp = WorkspaceFingerprint.compute(projectRoot).fingerprint();
        staging.setProvenance(new com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance(
                gen, EnrichmentSourceType.LOCAL, projectRoot.toAbsolutePath().normalize().toString(),
                null, null, fp, 1, Instant.now()));
        luceneStore.publishGeneration(staging);
        vectorStore.add(tagged);
        stateStore.recordStage1Published(repoId, gen, EnrichmentSourceType.LOCAL, projectRoot.toString(), null, null, fp);
        return gen;
    }

    static PlatformTransactionManager noopTxManager() {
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

    @Test
    @DisplayName("Stage 2 minReadyCoverageRatio classifies >=95% coverage as READY, <95% as DEGRADED, and preserves DEGRADED on store failure")
    void testMinReadyCoverageRatioClassification() throws Exception {
        assertEquals(0.95, StructuralEnrichmentService.DEFAULT_MIN_READY_COVERAGE_RATIO);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-cov").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-cov"), luceneStore);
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
                new GitServiceImpl(), new JavaSourceDiscovery());
        assertThrows(IllegalArgumentException.class, () -> service.setMinReadyCoverageRatio(-0.01));
        assertThrows(IllegalArgumentException.class, () -> service.setMinReadyCoverageRatio(1.01));
        assertThrows(IllegalArgumentException.class, () -> service.setMinReadyCoverageRatio(Double.NaN));

        try {
            // 1. 55 valid + 1 unparseable = 55/56 (~98.2% >= 95%) -> READY with skipped count preserved
            Path projectAbove = tempDir.resolve("proj-cov-above");
            Path pkgAbove = Files.createDirectories(projectAbove.resolve("src/main/java/com/cov"));
            for (int i = 0; i < 55; i++) {
                Files.writeString(pkgAbove.resolve("Ok" + i + ".java"),
                        "package com.cov; public class Ok" + i + " { public int v" + i + "() { return " + i + "; } }",
                        StandardCharsets.UTF_8);
            }
            Files.writeString(pkgAbove.resolve("Broken25.java"),
                    "package com.cov; public class Broken25 { void bad( ",
                    StandardCharsets.UTF_8);
            String genAbove = publishStage1LocalRepo("repo-cov-above", projectAbove, luceneStore, stateStore, mock(VectorStore.class));

            EnrichResponse aboveResp = service.enrich("repo-cov-above");
            assertEquals("READY", aboveResp.getStatus(), "98.2% coverage must classify as READY at default 0.95 threshold");
            assertEquals(EnrichmentStatus.READY, stateStore.getEffectiveStatus("repo-cov-above", genAbove));
            assertTrue(aboveResp.getGraphNodeCount() > 0);
            assertTrue(aboveResp.getMessage().contains("skippedFiles=1/56"), aboveResp.getMessage());
            String persistedNote = stateStore.findByRepositoryId("repo-cov-above").orElseThrow().lastError();
            assertNotNull(persistedNote);
            assertTrue(persistedNote.contains("Broken25.java"), persistedNote);
            assertTrue(persistedNote.contains("skipped/failed=1"), persistedNote);

            // 2. 9 valid + 1 unparseable = 9/10 (90.0% < 95%) -> DEGRADED
            Path projectBelow = tempDir.resolve("proj-cov-below");
            Path pkgBelow = Files.createDirectories(projectBelow.resolve("src/main/java/com/cov"));
            for (int i = 0; i < 9; i++) {
                Files.writeString(pkgBelow.resolve("Small" + i + ".java"),
                        "package com.cov; public class Small" + i + " { public int m() { return " + i + "; } }",
                        StandardCharsets.UTF_8);
            }
            Files.writeString(pkgBelow.resolve("BrokenSmall.java"),
                    "package com.cov; public class BrokenSmall { void bad( ",
                    StandardCharsets.UTF_8);
            String genBelow = publishStage1LocalRepo("repo-cov-below", projectBelow, luceneStore, stateStore, mock(VectorStore.class));

            EnrichResponse belowResp = service.enrich("repo-cov-below");
            assertEquals("DEGRADED", belowResp.getStatus(), "90.0% coverage must classify as DEGRADED at 0.95 threshold");
            assertEquals(EnrichmentStatus.DEGRADED, stateStore.getEffectiveStatus("repo-cov-below", genBelow));

            // 3. 100% file parse coverage + graph store publication failure -> still DEGRADED
            CodeGraphStore failingGraphStore = spy(new CodeGraphStore(jdbc, noopTxManager()));
            failingGraphStore.shutdownSnapshotWarmer();
            doThrow(new IllegalStateException("Simulated graph publication failure"))
                    .when(failingGraphStore).publishGeneration(any());
            CodeGraphService failingGraphService = new CodeGraphService(
                    new CodeGraphExtractor(), failingGraphStore, luceneStore);

            Path projectHealthy = tempDir.resolve("proj-graph-fail");
            Path pkgHealthy = Files.createDirectories(projectHealthy.resolve("src/main/java/com/cov"));
            Files.writeString(pkgHealthy.resolve("HealthyOnly.java"),
                    "package com.cov; public class HealthyOnly { public void run() {} }",
                    StandardCharsets.UTF_8);
            String genGraphFail = publishStage1LocalRepo("repo-graph-fail", projectHealthy, luceneStore, stateStore, mock(VectorStore.class));

            StructuralEnrichmentService graphFailService = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), callSiteStore,
                    new CodeGraphExtractor(), failingGraphService,
                    new GitServiceImpl(), new JavaSourceDiscovery());
            EnrichResponse graphFailResp = graphFailService.enrich("repo-graph-fail");
            assertEquals("DEGRADED", graphFailResp.getStatus(),
                    "Graph store publication failure must remain DEGRADED even at 100% file coverage");
            assertEquals(EnrichmentStatus.DEGRADED, stateStore.getEffectiveStatus("repo-graph-fail", genGraphFail));
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @SuppressWarnings("unchecked")
    static final class InMemoryJdbc extends JdbcTemplate {
        private final AtomicLong seqGen = new AtomicLong(0L);
        private final Map<String, MutableStateRow> states = new ConcurrentHashMap<>();
        private final Map<String, Map<String, MutableGen>> graphGens = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphNodeRecord>> graphNodes = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphEdgeRecord>> graphEdges = new ConcurrentHashMap<>();
        private final List<MutableVectorRow> vectorRows = Collections.synchronizedList(new ArrayList<>());

        void addVectorRow(String repoId, String docId, String generationId, String metadataJson) {
            vectorRows.add(new MutableVectorRow(repoId, docId, generationId, metadataJson));
        }

        List<MutableGen> getGraphGenerations(String repoId) {
            return new ArrayList<>(graphGens.getOrDefault(repoId, Map.of()).values());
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

        private final java.util.Map<Object, Object> buildingTokens = new java.util.HashMap<>();

        @Override
        public synchronized int update(String sql, Object... args) {
            if (sql.contains("enrichment_status = 'PROVENANCE_MISSING'")) {
                if (sql.contains("UPDATE repository_enrichment_state")) {
                    MutableStateRow r = states.get(args[2]);
                    if (r == null) {
                        return 0;
                    }
                    if (sql.contains("AND sparse_generation_id IS NOT DISTINCT FROM ?")) {
                        String curAttempt = r.attemptStatus != null ? r.attemptStatus : "IDLE";
                        if (!Objects.equals(args[3], r.sparseGenerationId)
                                || !Objects.equals(args[4], r.enrichmentStatus)
                                || !Objects.equals(args[5], r.callSitesGenerationId)
                                || !Objects.equals(args[6], r.graphGenerationId)
                                || !Objects.equals(args[7], curAttempt)) {
                            return 0;
                        }
                    }
                    r.sparseGenerationId = (String) args[0];
                    r.sourceType = null;
                    r.sourceLocation = null;
                    r.gitBranch = null;
                    r.commitSha = null;
                    r.workspaceFingerprint = null;
                    r.enrichmentStatus = "PROVENANCE_MISSING";
                    r.callSitesGenerationId = null;
                    r.graphGenerationId = null;
                    r.lastError = (String) args[1];
                    r.attemptStatus = "IDLE";
                    r.attemptError = null;
                    r.startedAt = null;
                    r.updatedAt = Instant.now();
                    return 1;
                }
                String repo = (String) args[0];
                if (sql.contains("ON CONFLICT (repository_id) DO NOTHING") && states.containsKey(repo)) {
                    return 0;
                }
                MutableStateRow r = new MutableStateRow();
                r.repositoryId = repo;
                r.sparseGenerationId = (String) args[1];
                r.enrichmentStatus = "PROVENANCE_MISSING";
                r.lastError = (String) args[2];
                r.attemptStatus = "IDLE";
                r.attemptError = null;
                r.updatedAt = Instant.now();
                states.put(r.repositoryId, r);
                return 1;
            }
            if (sql.contains("UPDATE repository_enrichment_state")
                    && sql.contains("enrichment_status = 'ABSENT'")
                    && sql.contains("AND sparse_generation_id IS NOT DISTINCT FROM ?")) {
                MutableStateRow r = states.get(args[6]);
                if (r == null) {
                    return 0;
                }
                String curAttempt = r.attemptStatus != null ? r.attemptStatus : "IDLE";
                if (!Objects.equals(args[7], r.sparseGenerationId)
                        || !Objects.equals(args[8], r.enrichmentStatus)
                        || !Objects.equals(args[9], r.callSitesGenerationId)
                        || !Objects.equals(args[10], r.graphGenerationId)
                        || !Objects.equals(args[11], curAttempt)) {
                    return 0;
                }
                r.sparseGenerationId = (String) args[0];
                r.sourceType = (String) args[1];
                r.sourceLocation = (String) args[2];
                r.gitBranch = (String) args[3];
                r.commitSha = (String) args[4];
                r.workspaceFingerprint = (String) args[5];
                r.enrichmentStatus = "ABSENT";
                r.callSitesGenerationId = null;
                r.graphGenerationId = null;
                r.lastError = null;
                r.attemptStatus = "IDLE";
                r.attemptError = null;
                r.startedAt = null;
                r.updatedAt = Instant.now();
                return 1;
            }
            if (sql.contains("INSERT INTO repository_enrichment_state")) {
                if (sql.contains("ON CONFLICT (repository_id) DO NOTHING") && states.containsKey(args[0])) {
                    return 0;
                }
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
            if (sql.contains("AND started_at IS NOT DISTINCT FROM ?") && sql.contains("attempt_status = 'FAILED'")) {
                MutableStateRow r = states.get(args[2]);
                if (r == null) {
                    return 0;
                }
                String curAttempt = r.attemptStatus != null ? r.attemptStatus : "IDLE";
                Timestamp curStarted = r.startedAt != null ? Timestamp.from(r.startedAt) : null;
                if ((!"BUILDING".equals(r.enrichmentStatus) && !"BUILDING".equals(curAttempt))
                        || !Objects.equals(args[3], r.sparseGenerationId)
                        || !Objects.equals(args[4], r.enrichmentStatus)
                        || !Objects.equals(args[5], curAttempt)
                        || !Objects.equals(args[6], curStarted)) {
                    return 0;
                }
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
            if (sql.contains("SELECT EXISTS(SELECT 1 FROM") && sql.contains("vector_store")) {
                String repo = String.valueOf(args[0]);
                boolean exists = vectorRows.stream().anyMatch(r -> repo.equals(r.repoId));
                return requiredType.cast(exists);
            }
            if (sql.contains("SELECT COUNT(*) FROM") && sql.contains("vector_store")) {
                String repo = String.valueOf(args[0]);
                if (args.length >= 2) {
                    String gen = String.valueOf(args[1]);
                    boolean allowNull = sql.contains("IS NULL");
                    int cnt = (int) vectorRows.stream()
                            .filter(r -> repo.equals(r.repoId))
                            .filter(r -> gen.equals(r.generationId) || (allowNull && r.generationId == null))
                            .count();
                    return requiredType.cast(cnt);
                }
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
