package com.shravan.jcode_intelligence.service.enrichment;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;
import com.github.javaparser.Problem;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
import com.shravan.jcode_intelligence.parser.TypeSolverSupport;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class StructuralEnrichmentDiagnosticsTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Real JavaParser parse problem logging surfaces count, up to 3 verbose line/col messages, folded whitespace, and 240-char truncation")
    void testRealJavaParserParseProblemLoggingAndFormattingBounds() throws Exception {
        // 1. Direct formatter contract verification (count, 3-problem cap, whitespace folding, 240-char limit)
        assertEquals("problems=0: [no compilation unit produced]",
                StructuralEnrichmentService.formatParseFailureDiagnostics(null));

        String overlong = "ErrPrefix_" + "Z".repeat(280);
        ParseResult<Object> synthetic = new ParseResult<>(
                null,
                List.of(
                        new Problem("multi\n   line\t\tproblem\r\nfolded", null, null),
                        new Problem(overlong, null, null),
                        new Problem("third problem", null, null),
                        new Problem("fourth hidden", null, null),
                        new Problem("fifth hidden", null, null)),
                null);
        String formatted = StructuralEnrichmentService.formatParseFailureDiagnostics(synthetic);
        assertTrue(formatted.startsWith("problems=5: ["), formatted);
        assertTrue(formatted.contains("multi line problem folded"), formatted);
        assertTrue(formatted.contains("ErrPrefix_" + "Z".repeat(227) + "..."), formatted);
        assertFalse(formatted.contains("ErrPrefix_" + "Z".repeat(228)), "Each problem must cap at 240 chars");
        assertFalse(formatted.contains("fourth hidden"));
        assertTrue(formatted.endsWith("| (+2 more)]"), formatted);

        // 2. End-to-end Stage 2 logging on a real multi-error Java source file
        Path project = tempDir.resolve("parse-diag-proj");
        Path pkg = project.resolve("src/main/java/com/diag");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Good.java"),
                "package com.diag;\npublic class Good { public void ok() {} }\n",
                StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("BrokenMultiError.java"), """
                package com.diag;
                public class BrokenMultiError {
                    void e1() { int a = ; }
                    void e2() { int b = ; }
                    void e3() { int c = ; }
                    void e4() { int d = ; }
                    void e5() { int e = ; }
                }
                """, StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-diag").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-diag"), luceneStore);
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-diag";
        StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());
        service.setWorkerCount(1);

        Logger svcLogger = (Logger) LoggerFactory.getLogger(StructuralEnrichmentService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        svcLogger.addAppender(appender);
        try {
            EnrichResponse response = service.enrich(repoId);
            assertEquals("DEGRADED", response.getStatus());
            assertTrue(response.getMessage().contains("BrokenMultiError.java"));

            String workerErrorLog = appender.list.stream()
                    .filter(ev -> ev.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(msg -> msg.contains("[STAGE-2 WORKER ERROR]") && msg.contains("BrokenMultiError.java"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected [STAGE-2 WORKER ERROR] log for BrokenMultiError.java"));

            assertTrue(workerErrorLog.contains("error='ParseFailure(problems="), workerErrorLog);
            assertTrue(workerErrorLog.contains("(line "), "Verbose line/col must be logged: " + workerErrorLog);
            assertTrue(workerErrorLog.contains("| (+"), "Expected truncated (+N more) problem count: " + workerErrorLog);
            assertFalse(workerErrorLog.contains("\n") || workerErrorLog.contains("\r") || workerErrorLog.contains("\t"),
                    "Log line must remain single-line with whitespace folded: " + workerErrorLog);
        } finally {
            svcLogger.detachAppender(appender);
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    void reportsPinnedAndInlineStage1ReuseAndExtractionProgressAcrossDefaultRotation() throws Exception {
        Path project = tempDir.resolve("progress-git");
        Path pkg = Files.createDirectories(project.resolve("src/main/java/progress"));
        int fileCount = TypeSolverSupport.DEFAULT_SOLVER_ROTATION_FILES + 1;
        for (int i = 0; i < fileCount; i++) {
            Files.writeString(pkg.resolve("Unit" + i + ".java"), "package progress; class Unit" + i + " {}");
        }
        String sha;
        try (Git git = Git.init().setDirectory(project.toFile()).setInitialBranch("main").call()) {
            git.add().addFilepattern(".").call();
            sha = git.commit().setMessage("fixture").setAuthor("test", "test@example.invalid")
                    .setCommitter("test", "test@example.invalid").call().getName();
        }

        String repoId = "repo-progress";
        RetrievalConfig config = new RetrievalConfig();
        config.setIndexDir(tempDir.resolve("sparse-progress").toString());
        var mapper = new LuceneDocumentMapper();
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        var states = new RepositoryEnrichmentStateStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        var logger = (Logger) LoggerFactory.getLogger(StructuralEnrichmentService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try (var lucene = new LuceneGenerationStore(config, mapper, new LuceneQueryBuilder(config));
             var calls = new CallSiteIndexStore(tempDir.resolve("calls-progress"), lucene)) {
            var staging = lucene.stageGeneration(repoId, sha);
            String generation = staging.getGenerationName();
            staging.writeDocuments(List.of(new Document("stage1", "class Unit0 {}",
                    Map.of("repositoryId", repoId, "generationId", generation, "filePath", "src/main/java/progress/Unit0.java"))));
            String url = project.toUri().toString();
            var provenance = new Stage1Provenance(generation, EnrichmentSourceType.GIT, url, "main", sha,
                    WorkspaceFingerprint.compute(project).fingerprint(), fileCount, Instant.now());
            lucene.publishGeneration(staging, provenance);
            states.recordStage1Published(repoId, provenance);

            var service = new StructuralEnrichmentService(new RepositoryConcurrencyManager(), states, lucene, null,
                    new CallSiteExtractor(), calls, null, null, new GitServiceImpl(), new JavaSourceDiscovery()) {
                @Override
                JavaParser createWorkerJavaParser(TypeSolver solver) {
                    JavaParserFacade.get(solver);
                    return super.createWorkerJavaParser(solver);
                }
            };
            service.setWorkerCount(1);

            assertEquals("READY", service.enrich(repoId).getStatus());
            assertEquals(1, service.getLastAttemptSolverMetrics().totalSolverRotations());
            assertEquals(2, service.getLastAttemptSolverMetrics().totalFacadeEvictions());
            List<String> messages = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertTrue(messages.stream().anyMatch(msg -> msg.contains("[STAGE-2 START]")
                    && msg.contains("source=GIT_PINNED_COMMIT") && msg.contains("commit='" + sha + "'")
                    && msg.contains("reusingStage1Gen='" + generation + "'") && msg.contains("reEmbedding=false")));
            var progressPattern = java.util.regex.Pattern.compile("completed=(\\d+)/" + fileCount + "\\b");
            assertTrue(messages.stream().anyMatch(msg -> {
                if (!msg.contains("[STAGE-2 PROGRESS]") || !msg.contains("rateFilesPerSec=")) {
                    return false;
                }
                var matcher = progressPattern.matcher(msg);
                if (!matcher.find()) {
                    return false;
                }
                int completed = Integer.parseInt(matcher.group(1));
                return completed > 0 && completed < fileCount;
            }), "Expected intermediate [STAGE-2 PROGRESS] update with 0 < completed < " + fileCount);
            assertTrue(messages.stream().anyMatch(msg -> msg.contains("[STAGE-2 PROGRESS]")
                    && msg.contains("completed=" + fileCount + "/" + fileCount + " (100%)")
                    && msg.contains("activeWorkers=") && msg.contains("cacheEntries=") && msg.contains("cacheEvictions=")
                    && msg.contains("rotations=1") && msg.contains("writerQueueDepth=")));

            logs.list.clear();
            assertEquals("READY", service.enrichWithWorkspace(repoId, project).getStatus());
            assertTrue(logs.list.stream().map(ILoggingEvent::getFormattedMessage).anyMatch(msg ->
                    msg.contains("[STAGE-2 START]") && msg.contains("source=LOCAL_WORKSPACE")
                            && msg.contains("reusingStage1Gen='" + generation + "'")));
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    @DisplayName("Adaptive worker-cap boundaries (64 vs 65 source roots; 5000 vs 5001 files) and override (largeRepoWorkerCap=0)")
    void testAdaptiveWorkerCapBoundariesAndOverride() throws Exception {
        assertEquals(2, StructuralEnrichmentService.DEFAULT_LARGE_REPO_WORKER_CAP);
        assertEquals(64, StructuralEnrichmentService.LARGE_REPO_SOURCE_ROOTS_THRESHOLD);
        assertEquals(5_000, StructuralEnrichmentService.LARGE_REPO_FILES_THRESHOLD);

        // Helper boundary verification
        assertEquals(4, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 2, 64, 100));
        assertEquals(2, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 2, 65, 100));
        assertEquals(4, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 2, 10, 5_000));
        assertEquals(2, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 2, 10, 5_001));
        assertEquals(4, StructuralEnrichmentService.resolveStage2RequestedWorkerCap(4, 0, 65, 5_001));

        // 1. End-to-end source roots boundary: 64 vs 65 real source roots + largeRepoWorkerCap=0 override
        Path repo65 = tempDir.resolve("roots-65");
        for (int i = 0; i < 65; i++) {
            Path p = repo65.resolve("m" + i + "/src/main/java/com/r" + i + "/C" + i + ".java");
            Files.createDirectories(p.getParent());
            Files.writeString(p, "package com.r" + i + ";\npublic class C" + i + " {}\n", StandardCharsets.UTF_8);
        }

        // Subtree 64-root repo vs 65-root repo: create 64 roots under separate dir
        Path repo64 = tempDir.resolve("roots-64");
        for (int i = 0; i < 64; i++) {
            Path p = repo64.resolve("m" + i + "/src/main/java/com/r" + i + "/C" + i + ".java");
            Files.createDirectories(p.getParent());
            Files.writeString(p, "package com.r" + i + ";\npublic class C" + i + " {}\n", StandardCharsets.UTF_8);
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-cap").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-cap"), luceneStore);
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        StructuralEnrichmentServiceTest.publishStage1LocalRepo("r64", repo64, luceneStore, stateStore, mock(VectorStore.class));
        StructuralEnrichmentServiceTest.publishStage1LocalRepo("r65", repo65, luceneStore, stateStore, mock(VectorStore.class));

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());
        assertThrows(IllegalArgumentException.class, () -> service.setLargeRepoWorkerCap(-1));
        service.setWorkerCount(4);

        Logger svcLogger = (Logger) LoggerFactory.getLogger(StructuralEnrichmentService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        svcLogger.addAppender(appender);
        try {
            AtomicInteger capturedPoolWorkers = new AtomicInteger(-1);
            service.setExtractionExecutorFactory((workers, prefix) -> {
                capturedPoolWorkers.set(workers);
                return Executors.newFixedThreadPool(workers);
            });

            // 64 roots -> uncapped (min(4, processors))
            service.setLargeRepoWorkerCap(2);
            assertEquals("READY", service.enrich("r64").getStatus());
            int expectedUncapped = Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors()));
            assertEquals(expectedUncapped, capturedPoolWorkers.get());
            assertTrue(hasConfigLog(appender, "r64", 64, 64, expectedUncapped));

            // 65 roots with cap=2 -> clamped to min(2, expectedUncapped)
            appender.list.clear();
            assertEquals("READY", service.enrich("r65").getStatus());
            int expectedCapped = Math.min(2, expectedUncapped);
            assertEquals(expectedCapped, capturedPoolWorkers.get());
            assertTrue(hasConfigLog(appender, "r65", 65, 65, expectedCapped));

            // 65 roots with cap=0 -> override disables cap
            appender.list.clear();
            service.setLargeRepoWorkerCap(0);
            assertEquals("READY", service.enrich("r65").getStatus());
            assertEquals(expectedUncapped, capturedPoolWorkers.get());
            assertTrue(hasConfigLog(appender, "r65", 65, 65, expectedUncapped));

            // 2. End-to-end 5000 vs 5001 eligible files boundary using controlled JavaSourceDiscovery + fast stop at executor start
            Path fileRepo = tempDir.resolve("files-boundary");
            Path singleFile = fileRepo.resolve("src/main/java/com/f/Seed.java");
            Files.createDirectories(singleFile.getParent());
            Files.writeString(singleFile, "package com.f;\npublic class Seed {}\n", StandardCharsets.UTF_8);
            StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                    "rf5k", fileRepo, luceneStore, stateStore, mock(VectorStore.class));

            JavaSourceDiscovery discoverySpy = spy(new JavaSourceDiscovery());
            List<Path> list5000 = repeatedPaths(singleFile, 5_000);
            List<Path> list5001 = repeatedPaths(singleFile, 5_001);

            StructuralEnrichmentService boundaryService = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), callSiteStore,
                    new CodeGraphExtractor(), graphService,
                    new GitServiceImpl(), discoverySpy);
            boundaryService.setWorkerCount(4);
            boundaryService.setLargeRepoWorkerCap(2);

            AtomicInteger workersSeen = new AtomicInteger(-1);
            boundaryService.setExtractionExecutorFactory((workers, prefix) -> {
                workersSeen.set(workers);
                throw new IllegalStateException("stop-after-config");
            });

            // Note: verifyPreExtractionParity discovers once (expects real list of 1), then Stage 2 discovers once
            doReturn(List.of(singleFile), list5000).when(discoverySpy).discover(any());
            appender.list.clear();
            assertThrows(IllegalStateException.class, () -> boundaryService.enrich("rf5k"));
            assertEquals(expectedUncapped, workersSeen.get());
            assertTrue(hasConfigLog(appender, "rf5k", 1, 5_000, expectedUncapped));

            // Re-seed rf5k to ABSENT? Same sparseGen can retry cleanly after FAILED
            doReturn(List.of(singleFile), list5001).when(discoverySpy).discover(any());
            appender.list.clear();
            assertThrows(IllegalStateException.class, () -> boundaryService.enrich("rf5k"));
            assertEquals(expectedCapped, workersSeen.get());
            assertTrue(hasConfigLog(appender, "rf5k", 1, 5_001, expectedCapped));

            boundaryService.setLargeRepoWorkerCap(0);
            doReturn(List.of(singleFile), list5001).when(discoverySpy).discover(any());
            appender.list.clear();
            assertThrows(IllegalStateException.class, () -> boundaryService.enrich("rf5k"));
            assertEquals(expectedUncapped, workersSeen.get());
            assertTrue(hasConfigLog(appender, "rf5k", 1, 5_001, expectedUncapped));
        } finally {
            svcLogger.detachAppender(appender);
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Default queue capacity (16) enforces backpressure and observes exact high-water mark excluding POISON")
    void testDefaultQueueCapacity16AndHighWaterMarkObservation() throws Exception {
        assertEquals(16, StructuralEnrichmentService.DEFAULT_WRITER_QUEUE_CAPACITY);

        // 1. Direct WriterBlockingQueue at default capacity 16
        StructuralEnrichmentService.WriterBlockingQueue q = new StructuralEnrichmentService.WriterBlockingQueue(
                StructuralEnrichmentService.DEFAULT_WRITER_QUEUE_CAPACITY);
        var item = new StructuralEnrichmentService.FileExtractionPayload(List.of(), null, false);
        for (int i = 0; i < 16; i++) {
            assertTrue(q.offer(item, 50, TimeUnit.MILLISECONDS));
        }
        assertEquals(16, q.getHighWaterMark());
        assertFalse(q.offer(item, 15, TimeUnit.MILLISECONDS), "17th item must block at default capacity 16");
        assertNotNull(q.take());
        assertTrue(q.offer(StructuralEnrichmentService.POISON, 50, TimeUnit.MILLISECONDS));
        assertEquals(16, q.getHighWaterMark(), "POISON must never count toward writerQueueHighWaterMark");

        // 2. End-to-end enrichment with default capacity (16) and deterministic latch releasing writer on 17th extraction
        Path project = tempDir.resolve("queue16-proj");
        Path pkg = project.resolve("src/main/java/com/q16");
        Files.createDirectories(pkg);
        for (int i = 0; i < 18; i++) {
            Files.writeString(pkg.resolve("Unit" + i + ".java"),
                    "package com.q16;\npublic class Unit" + i + " { public void f() {} }\n",
                    StandardCharsets.UTF_8);
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-q16").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-q16"), luceneStore);
        var jdbc = new StructuralEnrichmentServiceTest.InMemoryJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(
                jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, StructuralEnrichmentServiceTest.noopTxManager());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-q16";
        StructuralEnrichmentServiceTest.publishStage1LocalRepo(
                repoId, project, luceneStore, stateStore, mock(VectorStore.class));

        CallSiteExtractor callSiteSpy = spy(new CallSiteExtractor());
        CountDownLatch allowWriterDrain = new CountDownLatch(1);
        AtomicInteger extractedFiles = new AtomicInteger(0);
        doAnswer(inv -> {
            // With 1 worker, items 1..16 are already offered & queued before file 17 starts extracting
            if (extractedFiles.incrementAndGet() == 17) {
                allowWriterDrain.countDown();
            }
            return inv.callRealMethod();
        }).when(callSiteSpy).extractFromCompilationUnit(any(), any(), any());

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                callSiteSpy, callSiteStore,
                new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery());
        // Intentionally leave writerQueueCapacity at its default (16)
        service.setWorkerCount(1);
        service.setWriterExecutorFactory(id -> Executors.newSingleThreadExecutor(r -> new Thread(() -> {
            try {
                allowWriterDrain.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            r.run();
        }, "latched-writer-" + id)));

        Logger svcLogger = (Logger) LoggerFactory.getLogger(StructuralEnrichmentService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        svcLogger.addAppender(appender);
        try {
            EnrichResponse response = service.enrich(repoId);
            assertEquals("READY", response.getStatus());
            var metrics = service.getLastAttemptSolverMetrics();
            assertNotNull(metrics);
            assertEquals(16, metrics.writerQueueHighWaterMark(),
                    "Default capacity=16 filled to 16 payloads before drain must record highWaterMark=16 (excluding POISON)");

            assertTrue(appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .anyMatch(msg -> msg.contains("[STAGE-2 CONFIG]") && msg.contains("writerQueueCapacity=16")));
            assertTrue(appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .anyMatch(msg -> msg.contains("[STAGE-2 METRICS]") && msg.contains("writerQueueHighWaterMark=16")));
        } finally {
            allowWriterDrain.countDown();
            svcLogger.detachAppender(appender);
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    private static boolean hasConfigLog(ListAppender<ILoggingEvent> appender,
                                        String repoId,
                                        int expectedRoots,
                                        int expectedFiles,
                                        int expectedWorkers) {
        return appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .anyMatch(msg -> msg.contains("[STAGE-2 CONFIG]")
                        && msg.contains("repo='" + repoId + "'")
                        && msg.contains("sourceRoots=" + expectedRoots)
                        && msg.contains("eligibleFiles=" + expectedFiles)
                        && msg.contains("actualWorkers=" + expectedWorkers));
    }

    private static List<Path> repeatedPaths(Path p, int count) {
        List<Path> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(p);
        }
        return list;
    }
}
