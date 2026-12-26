package com.shravan.jcode_intelligence.service.enrichment;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import com.shravan.jcode_intelligence.exception.EnrichmentGenerationFenceException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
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
import com.shravan.jcode_intelligence.parser.TypeSolverSupport;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

class StructuralEnrichmentLifecycleTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Worker failure marks new generation fenced FAILED, leaves zero failed staging artifacts, and preserves prior published READY generation")
    void testWorkerFailureFencesNewGenerationAndPreservesPriorPublished() throws Exception {
        Path project = tempDir.resolve("worker-fail-proj");
        Path pkg = project.resolve("src/main/java/com/wf");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Alpha.java"),
                "package com.wf;\npublic class Alpha { public void go() { new Beta().run(); } }\n",
                StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("Beta.java"),
                "package com.wf;\npublic class Beta { public void run() {} }\n",
                StandardCharsets.UTF_8);

        Path callSiteRoot = tempDir.resolve("cs-wf");
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-wf").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(callSiteRoot, luceneStore);
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-wf";
        String gen1 = StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        CallSiteExtractor callSiteSpy = spy(new CallSiteExtractor());
        RepositoryConcurrencyManager concurrency = new RepositoryConcurrencyManager();
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrency, stateStore, luceneStore, hydrator,
                callSiteSpy, callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());
        service.setWorkerCount(2);

        try {
            EnrichResponse ready1 = service.enrich(repoId);
            assertEquals("READY", ready1.getStatus());
            String csGen1 = ready1.getCallSitesGenerationId();
            String graphGen1 = ready1.getGraphGenerationId();
            assertNotNull(csGen1);
            assertNotNull(graphGen1);

            // Publish Stage 1 gen2, then fail worker inside CallSiteExtractor
            Files.writeString(pkg.resolve("Gamma.java"),
                    "package com.wf;\npublic class Gamma { public void work() {} }\n",
                    StandardCharsets.UTF_8);
            String gen2 = StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                    repoId, project, luceneStore, stateStore, mock(VectorStore.class));

            doThrow(new AssertionError("injected-worker-failure"))
                    .when(callSiteSpy).extractFromCompilationUnit(any(), any(), any());

            AssertionError ex = assertThrows(AssertionError.class, () -> service.enrich(repoId));
            assertTrue(ex.getMessage().contains("injected-worker-failure"));

            // New generation gen2 is fenced FAILED with no published artifacts
            RepositoryEnrichmentState afterFail = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(gen2, afterFail.sparseGenerationId());
            assertEquals(EnrichmentStatus.FAILED, afterFail.enrichmentStatus());
            assertNull(afterFail.callSitesGenerationId());
            assertNull(afterFail.graphGenerationId());
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));
            assertFalse(concurrency.isLocked(repoId));

            // Zero lingering staging dirs for call sites and zero STAGING/new READY graph generations
            Path repoCsDir = callSiteRoot.resolve(repoId);
            try (var stream = Files.list(repoCsDir)) {
                assertFalse(stream.anyMatch(p -> p.getFileName().toString().startsWith("stage-")),
                        "Failed run must discard all call-site staging directories");
            }
            var latestGraph = graphStore.getLatestGeneration(repoId).orElseThrow();
            assertNotEquals("STAGING", latestGraph.status(), "Failed run must discard STAGING graph generations");
            assertEquals(graphGen1, graphStore.getActiveGeneration(repoId).orElseThrow().generationId(),
                    "Prior published READY graph generation must remain preserved");

            // Prior published gen1 call-site generation remains untouched
            assertEquals("gen-" + csGen1, callSiteStore.getCurrentGeneration(repoId).orElse(null));
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Writer failure while producer is blocked on full queue unblocks producer cleanly and fails attempt")
    void testWriterFailureWhileProducerBlockedOnFullQueue() throws Exception {
        Path project = tempDir.resolve("fullq-fail-proj");
        Path pkg = project.resolve("src/main/java/com/fq");
        Files.createDirectories(pkg);
        for (int i = 0; i < 4; i++) {
            Files.writeString(pkg.resolve("Item" + i + ".java"),
                    "package com.fq;\npublic class Item" + i + " { public void f() { g(); } private void g() {} }\n",
                    StandardCharsets.UTF_8);
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-fq").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("cs-fq"), luceneStore));
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-fq";
        String gen1 = StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        CountDownLatch producerBlocked = new CountDownLatch(1);
        IllegalStateException writerFailure = new IllegalStateException("writer-failed-while-producer-blocked");
        doAnswer(inv -> {
            if (!producerBlocked.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Producer never waited on the full queue");
            }
            throw writerFailure;
        }).when(callSiteStoreSpy).addRecords(any(), any());

        RepositoryConcurrencyManager concurrency = new RepositoryConcurrencyManager();
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrency, stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStoreSpy,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());
        service.setWorkerCount(1);
        service.setWriterQueueCapacity(1);

        service.setWriterQueueFullObserver(producerBlocked::countDown);
        ExecutorService coordinator = newTestCoordinator();
        try {
            assertSame(writerFailure, awaitFailure(coordinator.submit(() -> service.enrich(repoId))));
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, gen1));
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));
            assertFalse(concurrency.isLocked(repoId));
        } finally {
            producerBlocked.countDown();
            coordinator.shutdownNow();
            callSiteStoreSpy.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("1-worker managed executor cancels active blocked worker task cleanly on fatal writer failure")
    void testOneWorkerManagedExecutorCancellationOnWriterFailure() throws Exception {
        Path project = tempDir.resolve("cancel-1w-proj");
        Path pkg = project.resolve("src/main/java/com/c1");
        Files.createDirectories(pkg);
        for (int i = 0; i < 3; i++) {
            Files.writeString(pkg.resolve("One" + i + ".java"),
                    "package com.c1;\npublic class One" + i + " { public void a() { b(); } private void b() {} }\n",
                    StandardCharsets.UTF_8);
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-c1").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("cs-c1"), luceneStore));
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-c1";
        String gen = StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        CountDownLatch workerBlocked = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch secondTimeout = new CountDownLatch(1);
        AtomicBoolean workerInterrupted = new AtomicBoolean(false);
        AtomicInteger timeouts = new AtomicInteger();
        AtomicInteger callIdx = new AtomicInteger();
        OutOfMemoryError writerFailure = new OutOfMemoryError("primary writer OOM");

        CallSiteExtractor callSiteSpy = spy(new CallSiteExtractor());
        doAnswer(inv -> {
            if (callIdx.incrementAndGet() == 2) {
                workerBlocked.countDown();
                while (releaseWorker.getCount() != 0) {
                    try {
                        releaseWorker.await();
                    } catch (InterruptedException ignored) {
                        workerInterrupted.set(true);
                    }
                }
            }
            return inv.callRealMethod();
        }).when(callSiteSpy).extractFromCompilationUnit(any(), any(), any());
        doAnswer(inv -> {
            if (!workerBlocked.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Worker never entered the second file");
            }
            throw writerFailure;
        }).when(callSiteStoreSpy).addRecords(any(), any());

        RepositoryConcurrencyManager concurrency = new RepositoryConcurrencyManager();
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrency, stateStore, luceneStore, hydrator, callSiteSpy, callSiteStoreSpy,
                new CodeGraphExtractor(), graphService, new GitServiceImpl(), new JavaSourceDiscovery());
        service.setWorkerCount(1);
        service.setExecutorShutdownWaitMillis(20);
        service.setTeardownLogCooldownMillis(1);
        service.setTeardownTimeoutObserver((executor, waitedMs) -> {
            if (executor.endsWith("-extract")) {
                if (timeouts.incrementAndGet() == 1) {
                    throw new OutOfMemoryError("secondary teardown observer OOM");
                }
                secondTimeout.countDown();
            }
        });

        Logger logger = (Logger) LoggerFactory.getLogger(TypeSolverSupport.class);
        AtomicBoolean failedTimeoutLog = new AtomicBoolean();
        ListAppender<ILoggingEvent> logs = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                if (event.getLevel() == Level.ERROR
                        && event.getFormattedMessage().contains("[STAGE-2 TEARDOWN WAIT]")
                        && failedTimeoutLog.compareAndSet(false, true)) {
                    throw new OutOfMemoryError("secondary teardown logging OOM");
                }
            }
        };
        logs.start();
        logger.addAppender(logs);
        ExecutorService coordinator = newTestCoordinator();
        try {
            Future<EnrichResponse> attempt = coordinator.submit(() -> service.enrich(repoId));
            assertTrue(secondTimeout.await(10, TimeUnit.SECONDS), "Cancellation must reach the timed join");
            assertTrue(workerInterrupted.get());
            assertTrue(failedTimeoutLog.get());
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, gen));
            assertTrue(stateStore.hasActiveBuildingAttemptOwnership(repoId));
            assertTrue(concurrency.isLocked(repoId));
            assertFalse(attempt.isDone());
            verify(callSiteStoreSpy, never()).discardGeneration(any());

            releaseWorker.countDown();
            assertSame(writerFailure, awaitFailure(attempt));
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));
            assertFalse(concurrency.isLocked(repoId));
            assertTrue(logs.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR
                    && event.getFormattedMessage().contains("[STAGE-2 TEARDOWN WAIT]")));
        } finally {
            workerBlocked.countDown();
            releaseWorker.countDown();
            coordinator.shutdownNow();
            logger.detachAppender(logs);
            callSiteStoreSpy.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Coordinator interruption cancels execution, restores coordinator interrupt flag, discards staging, and releases lock")
    void testCoordinatorInterruptionRestoresInterruptFlagAndCleansUp() throws Exception {
        Path project = tempDir.resolve("coord-int-proj");
        Path pkg = project.resolve("src/main/java/com/ci");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Coord.java"),
                "package com.ci;\npublic class Coord { public void x() {} }\n",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-ci").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-ci"), luceneStore);
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-ci";
        String gen = StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        Thread coordinatorThread = Thread.currentThread();
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch allowWorkerFinish = new CountDownLatch(1);
        CallSiteExtractor callSiteSpy = spy(new CallSiteExtractor());
        doAnswer(inv -> {
            workerEntered.countDown();
            coordinatorThread.interrupt();
            allowWorkerFinish.await(10, TimeUnit.SECONDS);
            return inv.callRealMethod();
        }).when(callSiteSpy).extractFromCompilationUnit(any(), any(), any());

        RepositoryConcurrencyManager concurrency = new RepositoryConcurrencyManager();
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrency, stateStore, luceneStore, hydrator,
                callSiteSpy, callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());
        service.setWorkerCount(1);

        try {
            assertThrows(RuntimeException.class, () -> service.enrich(repoId));
            assertTrue(Thread.currentThread().isInterrupted(),
                    "Coordinator interrupt flag must be restored upon exit");
            Thread.interrupted(); // clear before assertions below

            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, gen));
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));
            assertFalse(concurrency.isLocked(repoId));
        } finally {
            allowWorkerFinish.countDown();
            Thread.interrupted();
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Worker and writer shutdown timeouts emit ERROR log, retain workspace/staging/lock until termination, and follow exact teardown order")
    void testWorkerAndWriterShutdownTimeoutsErrorLogAndExactTeardownOrder() throws Exception {
        // Part A: Writer shutdown timeout on GIT-cloned workspace verifying retention during timeout wait and exact teardown sequence
        Path originRepo = tempDir.resolve("git-origin-timeout");
        Path pkg = originRepo.resolve("src/main/java/com/to");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("One.java"),
                "package com.to;\npublic class One { public void a() { b(); } private void b() {} }\n",
                StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("Two.java"),
                "package com.to;\npublic class Two { public void c() { d(); } private void d() {} }\n",
                StandardCharsets.UTF_8);

        String commitSha;
        try (Git git = Git.init().setDirectory(originRepo.toFile()).call()) {
            git.add().addFilepattern(".").call();
            commitSha = git.commit().setMessage("init").call().getName();
        }

        Path callSiteRoot = tempDir.resolve("cs-to");
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-to").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStoreSpy = spy(new CallSiteIndexStore(callSiteRoot, luceneStore));
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStoreSpy = spy(new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager()));
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphServiceSpy = spy(new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore));
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-git-timeout";
        String fp = WorkspaceFingerprint.compute(originRepo).fingerprint();

        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        List<CodeChunk> chunks = new ArrayList<>(jpp.parse(originRepo));
        chunks.addAll(new PackageSummaryGenerator().generatePackageSummaries(chunks));
        chunks.forEach(c -> c.setRepositoryId(repoId));
        List<Document> docs = new DocumentConverter().convert(chunks);
        LuceneGenerationStore.StagingSession st = luceneStore.stageGeneration(repoId, commitSha);
        String sparseGen = st.getGenerationName();
        List<Document> tagged = docs.stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>(d.getMetadata());
            m.put(RetrievalConstants.METADATA_GENERATION_ID, sparseGen);
            return d.mutate().metadata(m).build();
        }).toList();
        st.writeDocuments(tagged);
        st.setProvenance(new Stage1Provenance(
                sparseGen, EnrichmentSourceType.GIT, originRepo.toUri().toString(),
                "master", commitSha, fp, 2, Instant.now()));
        luceneStore.publishGeneration(st);
        stateStoreSpy.recordStage1Published(
                repoId, sparseGen, EnrichmentSourceType.GIT, originRepo.toUri().toString(), "master", commitSha, fp);

        List<String> timeline = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Path> ownedCloneRef = new AtomicReference<>();
        GitServiceImpl gitServiceSpy = spy(new GitServiceImpl());
        doAnswer(inv -> {
            Path cloned = (Path) inv.callRealMethod();
            ownedCloneRef.set(cloned);
            return cloned;
        }).when(gitServiceSpy).cloneRepositoryAtCommit(any(), any(), any());
        doAnswer(inv -> {
            timeline.add("delete-owned-clone");
            return inv.callRealMethod();
        }).when(gitServiceSpy).cleanupRepository(any(), anyBoolean());

        CountDownLatch writerStalled = new CountDownLatch(1);
        CountDownLatch releaseStuckWriter = new CountDownLatch(1);

        CallSiteExtractor callSiteSpy = spy(new CallSiteExtractor());
        AtomicInteger extractIdx = new AtomicInteger(0);
        doAnswer(inv -> {
            int idx = extractIdx.incrementAndGet();
            if (idx == 1) {
                return inv.callRealMethod();
            }
            // Wait until writer is parked inside addRecords(), then throw fatal error to initiate teardown while writer stalls
            writerStalled.await(10, TimeUnit.SECONDS);
            throw new AssertionError("trigger-writer-teardown-timeout");
        }).when(callSiteSpy).extractFromCompilationUnit(any(), any(), any());

        doAnswer(inv -> {
            writerStalled.countDown();
            while (releaseStuckWriter.getCount() > 0) {
                try {
                    releaseStuckWriter.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
            return inv.callRealMethod();
        }).when(callSiteStoreSpy).addRecords(any(), any());

        doAnswer(inv -> {
            timeline.add("discard-callsites");
            return inv.callRealMethod();
        }).when(callSiteStoreSpy).discardGeneration(any());
        doAnswer(inv -> {
            timeline.add("discard-graph");
            return inv.callRealMethod();
        }).when(graphServiceSpy).discardStage2Session(any(), any());
        doAnswer(inv -> {
            timeline.add("release-attempt");
            return inv.callRealMethod();
        }).when(stateStoreSpy).releaseBuildingAttemptOwnership(any(), any());

        RepositoryConcurrencyManager concurrencySpy = spy(new RepositoryConcurrencyManager());
        doAnswer(inv -> {
            timeline.add("release-lock");
            return inv.callRealMethod();
        }).when(concurrencySpy).release(repoId);

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                concurrencySpy, stateStoreSpy, luceneStore, hydrator,
                callSiteSpy, callSiteStoreSpy,
                new CodeGraphExtractor(), graphServiceSpy,
                gitServiceSpy, new JavaSourceDiscovery());
        service.setWorkerCount(1);
        service.setExecutorShutdownWaitMillis(15L);
        service.setTeardownLogCooldownMillis(60_000L);
        service.setExtractionExecutorFactory((w, p) ->
                new StructuralEnrichmentServiceTest.TrackingExecutorService(Executors.newFixedThreadPool(w), "worker", timeline));
        service.setWriterExecutorFactory(id ->
                new StructuralEnrichmentServiceTest.TrackingExecutorService(Executors.newSingleThreadExecutor(), "writer", timeline));

        AtomicBoolean verifiedHeldDuringWriterTimeout = new AtomicBoolean(false);
        service.setTeardownTimeoutObserver((executorName, waitedMs) -> {
            if ("stage2-writer".equals(executorName)) {
                Path clone = ownedCloneRef.get();
                boolean cloneExists = clone != null && Files.isDirectory(clone);
                boolean lockHeld = concurrencySpy.isLocked(repoId);
                boolean stageCallSiteExists = false;
                try (var s = Files.list(callSiteRoot.resolve(repoId))) {
                    stageCallSiteExists = s.anyMatch(p -> p.getFileName().toString().startsWith("stage-"));
                } catch (Exception ignored) {
                }
                verifiedHeldDuringWriterTimeout.set(cloneExists && lockHeld && stageCallSiteExists);
                releaseStuckWriter.countDown();
            }
        });

        Logger tsLogger = (Logger) LoggerFactory.getLogger(TypeSolverSupport.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        tsLogger.addAppender(appender);
        ExecutorService coordinator = newTestCoordinator();
        try {
            Throwable thrown = awaitFailure(coordinator.submit(() -> service.enrich(repoId)));
            assertInstanceOf(AssertionError.class, thrown);
            assertTrue(thrown.getMessage().contains("trigger-writer-teardown-timeout"));
            assertTrue(verifiedHeldDuringWriterTimeout.get(),
                    "During writer teardown wait timeout, workspace, staging, and repository lock MUST stay held");

            long writerErrorLogs = appender.list.stream()
                    .filter(ev -> ev.getLevel() == Level.ERROR
                            && ev.getFormattedMessage().contains("[STAGE-2 TEARDOWN WAIT]")
                            && ev.getFormattedMessage().contains("executor='stage2-writer'"))
                    .count();
            assertTrue(writerErrorLogs >= 1L, "Expected ERROR [STAGE-2 TEARDOWN WAIT] for stage2-writer");

            int workerJoin = timeline.indexOf("terminated:worker");
            int writerJoin = timeline.indexOf("terminated:writer");
            int discardCs = timeline.indexOf("discard-callsites");
            int discardGraph = timeline.indexOf("discard-graph");
            int deleteClone = timeline.indexOf("delete-owned-clone");
            int releaseAttempt = timeline.indexOf("release-attempt");
            int releaseLock = timeline.indexOf("release-lock");

            assertTrue(workerJoin >= 0 && writerJoin > workerJoin, "writer must join after worker: " + timeline);
            assertTrue(discardCs > writerJoin && discardGraph > writerJoin, "staging discard must follow writer join: " + timeline);
            assertTrue(deleteClone > discardCs && deleteClone > discardGraph, "owned-clone deletion must follow staging discard: " + timeline);
            assertTrue(releaseAttempt > deleteClone, "attempt release must follow owned-clone deletion: " + timeline);
            assertTrue(releaseLock > releaseAttempt, "lock release must follow attempt release: " + timeline);

            assertFalse(Files.exists(ownedCloneRef.get()));
            assertFalse(stateStoreSpy.hasActiveBuildingAttemptOwnership(repoId));
            assertFalse(concurrencySpy.isLocked(repoId));

            // Part B: Worker shutdown timeout (when >= 2 CPUs allow 2 parallel extraction workers)
            if (Runtime.getRuntime().availableProcessors() >= 2) {
                Path workerProj = tempDir.resolve("worker-timeout-proj");
                Path wp = workerProj.resolve("src/main/java/com/wt");
                Files.createDirectories(wp);
                for (int i = 0; i < 4; i++) {
                    Files.writeString(wp.resolve("W" + i + ".java"),
                            "package com.wt;\npublic class W" + i + " { public void f() {} }\n",
                            StandardCharsets.UTF_8);
                }
                String wRepo = "repo-worker-timeout";
                StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                        wRepo, workerProj, luceneStore, stateStoreSpy, mock(VectorStore.class));

                CountDownLatch worker1Stalled = new CountDownLatch(1);
                CountDownLatch releaseStuckWorker = new CountDownLatch(1);
                CallSiteExtractor workerTimeoutSpy = spy(new CallSiteExtractor());
                AtomicInteger wCount = new AtomicInteger(0);
                doAnswer(inv -> {
                    if (wCount.incrementAndGet() == 1) {
                        worker1Stalled.countDown();
                        while (releaseStuckWorker.getCount() > 0) {
                            try {
                                releaseStuckWorker.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                            }
                        }
                        return inv.callRealMethod();
                    }
                    worker1Stalled.await(10, TimeUnit.SECONDS);
                    throw new AssertionError("trigger-worker-teardown-timeout");
                }).when(workerTimeoutSpy).extractFromCompilationUnit(any(), any(), any());

                StructuralEnrichmentService workerTimeoutService = new StructuralEnrichmentService(
                        concurrencySpy, stateStoreSpy, luceneStore, hydrator,
                        workerTimeoutSpy, callSiteStoreSpy,
                        new CodeGraphExtractor(), graphServiceSpy,
                        new GitServiceImpl(), new JavaSourceDiscovery());
                workerTimeoutService.setWorkerCount(2);
                workerTimeoutService.setExecutorShutdownWaitMillis(15L);
                workerTimeoutService.setTeardownLogCooldownMillis(60_000L);
                AtomicBoolean observedWorkerTimeout = new AtomicBoolean(false);
                workerTimeoutService.setTeardownTimeoutObserver((execName, waitedMs) -> {
                    if (execName.contains("extract") && concurrencySpy.isLocked(wRepo)) {
                        observedWorkerTimeout.set(true);
                    }
                    releaseStuckWorker.countDown();
                });

                try {
                    appender.list.clear();
                    reset(callSiteStoreSpy);
                    Throwable wtEx = awaitFailure(coordinator.submit(() -> workerTimeoutService.enrich(wRepo)));
                    assertInstanceOf(AssertionError.class, wtEx);
                    assertTrue(wtEx.getMessage().contains("trigger-worker-teardown-timeout"));
                    assertTrue(observedWorkerTimeout.get(), "Worker teardown timeout must preserve lock until worker exits");
                    assertTrue(appender.list.stream().anyMatch(ev ->
                            ev.getLevel() == Level.ERROR
                                    && ev.getFormattedMessage().contains("[STAGE-2 TEARDOWN WAIT]")
                                    && ev.getFormattedMessage().contains("stage2-enrichment-extract")));
                    assertFalse(concurrencySpy.isLocked(wRepo));
                } finally {
                    worker1Stalled.countDown();
                    releaseStuckWorker.countDown();
                }
            }
        } finally {
            writerStalled.countDown();
            releaseStuckWriter.countDown();
            coordinator.shutdownNow();
            tsLogger.detachAppender(appender);
            if (ownedCloneRef.get() != null) {
                new GitServiceImpl().cleanupRepository(ownedCloneRef.get(), true);
            }
            callSiteStoreSpy.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Injected OutOfMemoryError from worker or writer propagates identical Error instance and marks fenced FAILED")
    void testInjectedOutOfMemoryErrorPropagationFromWorkerAndWriter() throws Exception {
        Path project = tempDir.resolve("oom-both-proj");
        Path pkg = project.resolve("src/main/java/com/oom");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("App.java"),
                "package com.oom;\npublic class App { public void m() { n(); } private void n() {} }\n",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-oom").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("cs-oom"), luceneStore));
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-oom-both";
        String gen1 = StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        CallSiteExtractor callSiteSpy = spy(new CallSiteExtractor());
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                callSiteSpy, callSiteStoreSpy,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());
        service.setWorkerCount(1);

        try {
            // 1. Worker executor OutOfMemoryError
            OutOfMemoryError workerOom = new OutOfMemoryError("worker-heap-oom");
            doThrow(workerOom).when(callSiteSpy).extractFromCompilationUnit(any(), any(), any());

            OutOfMemoryError thrownWorker = assertThrows(OutOfMemoryError.class, () -> service.enrich(repoId));
            assertSame(workerOom, thrownWorker);
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, gen1));

            // 2. Reset worker spy and inject writer OutOfMemoryError
            reset(callSiteSpy);
            String gen2 = StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                    repoId, project, luceneStore, stateStore, mock(VectorStore.class));
            OutOfMemoryError writerOom = new OutOfMemoryError("writer-heap-oom");
            doThrow(writerOom).when(callSiteStoreSpy).addRecords(any(), any());

            OutOfMemoryError thrownWriter = assertThrows(OutOfMemoryError.class, () -> service.enrich(repoId));
            assertSame(writerOom, thrownWriter);
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, gen2));
        } finally {
            callSiteStoreSpy.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Injected writer StackOverflowError at real observation boundary propagates identical Error instance and fences FAILED")
    void testInjectedWriterStackOverflowErrorAtObservationBoundary() throws Exception {
        Path project = tempDir.resolve("soe-writer-proj");
        Path pkg = project.resolve("src/main/java/com/soe");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Obs.java"),
                "package com.soe;\npublic class Obs { public void a() {} }\n",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-soe").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-soe"), luceneStore);
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphServiceSpy = spy(new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore));
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-soe";
        String gen = StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        StackOverflowError writerSoe = new StackOverflowError("synthetic-writer-observation-soe");
        doThrow(writerSoe).when(graphServiceSpy).recordStage2FileObservations(any(), any());

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphServiceSpy,
                new GitServiceImpl(), new JavaSourceDiscovery());
        service.setWorkerCount(1);

        try {
            StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> service.enrich(repoId));
            assertSame(writerSoe, thrown);
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus(repoId, gen));
            assertFalse(stateStore.hasActiveBuildingAttemptOwnership(repoId));
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Inline caller-owned clone directory is preserved by Stage 2 and stale generation handoff is fenced")
    void testInlineCallerOwnedClonePreservedAndStaleGenerationFenced() throws Exception {
        Path callerClone = tempDir.resolve("caller-owned-clone");
        Path pkg = callerClone.resolve("src/main/java/com/inl");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Svc.java"),
                "package com.inl;\npublic class Svc { public void call() { helper(); } private void helper() {} }\n",
                StandardCharsets.UTF_8);

        String commitSha;
        try (Git git = Git.init().setDirectory(callerClone.toFile()).call()) {
            git.add().addFilepattern(".").call();
            commitSha = git.commit().setMessage("inline init").call().getName();
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-inline").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-inline"), luceneStore);
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-inline-clone";
        String gen1 = publishStage1GitRepo(repoId, callerClone, commitSha, luceneStore, stateStore);

        GitServiceImpl gitServiceSpy = spy(new GitServiceImpl());
        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                gitServiceSpy, new JavaSourceDiscovery());

        try {
            // 1. Inline handoff with matching sparse generation succeeds and MUST NOT delete callerOwnedClone
            EnrichResponse ok = service.enrichWithWorkspace(repoId, callerClone, gen1);
            assertEquals("READY", ok.getStatus());
            assertTrue(Files.isDirectory(callerClone), "Caller-owned inline clone directory must NOT be deleted");
            verify(gitServiceSpy, never()).cleanupRepository(any(), anyBoolean());

            // 2. Stage 1 advances to gen2; calling with stale expected gen1 must throw EnrichmentGenerationFenceException
            //    and preserve gen2 as ABSENT without deleting callerClone
            String gen2 = publishStage1GitRepo(repoId, callerClone, commitSha, luceneStore, stateStore);
            assertThrows(EnrichmentGenerationFenceException.class,
                    () -> service.enrichWithWorkspace(repoId, callerClone, gen1));
            assertEquals(EnrichmentStatus.ABSENT, stateStore.getEffectiveStatus(repoId, gen2));
            assertTrue(Files.isDirectory(callerClone));
            verify(gitServiceSpy, never()).cleanupRepository(any(), anyBoolean());
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    private static ExecutorService newTestCoordinator() {
        return Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("test-coordinator").factory());
    }

    private static Throwable awaitFailure(Future<EnrichResponse> attempt) {
        return assertThrows(ExecutionException.class, () -> attempt.get(15, TimeUnit.SECONDS)).getCause();
    }

    private static String publishStage1GitRepo(String repoId,
                                              Path repoDir,
                                              String commitSha,
                                              LuceneGenerationStore luceneStore,
                                              RepositoryEnrichmentStateStore stateStore) throws Exception {
        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        List<CodeChunk> chunks = new ArrayList<>(jpp.parse(repoDir));
        chunks.addAll(new PackageSummaryGenerator().generatePackageSummaries(chunks));
        chunks.forEach(c -> c.setRepositoryId(repoId));
        List<Document> docs = new DocumentConverter().convert(chunks);

        LuceneGenerationStore.StagingSession st = luceneStore.stageGeneration(repoId, commitSha);
        String gen = st.getGenerationName();
        List<Document> tagged = docs.stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>(d.getMetadata());
            m.put(RetrievalConstants.METADATA_GENERATION_ID, gen);
            return d.mutate().metadata(m).build();
        }).toList();
        st.writeDocuments(tagged);
        String fp = WorkspaceFingerprint.compute(repoDir).fingerprint();
        st.setProvenance(new Stage1Provenance(
                gen, EnrichmentSourceType.GIT, "https://example.invalid/" + repoId + ".git",
                "main", commitSha, fp, 1, Instant.now()));
        luceneStore.publishGeneration(st);
        stateStore.recordStage1Published(
                repoId, gen, EnrichmentSourceType.GIT,
                "https://example.invalid/" + repoId + ".git", "main", commitSha, fp);
        return gen;
    }
}
