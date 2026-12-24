package com.shravan.jcode_intelligence.service.streaming;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.github.javaparser.JavaParser;
import org.slf4j.LoggerFactory;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingBudgetConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import com.shravan.jcode_intelligence.config.MemoryClassificationConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.EmbeddedRecord;
import com.shravan.jcode_intelligence.parser.*;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.service.EmbeddingQueue;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class StreamingIndexingServicePressureTest {

    @TempDir
    Path tempDir;

    private JavaProjectParser realParser;
    private EmbeddingBudgetValidator realBudgetValidator;
    private PackageSummaryGenerator realSummaryGenerator;
    private RepositoryManagementService mockRepoMgmtService;

    @BeforeEach
    void setUp() {
        JavaParser javaParser = new JavaParserConfig().javaParser();
        MetadataExtractor metadataExtractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        ChunkingConfig chunkingConfig = new ChunkingConfig();
        ChunkBudgetEstimator budgetEstimator = new CharBasedBudgetEstimator(chunkingConfig, new EmbeddingBudgetConfig());
        MethodFragmenter fragmenter = new MethodFragmenter(metadataExtractor, budgetEstimator);
        ChunkGenerator generator = new ChunkGenerator(metadataExtractor, summaryBuilder, fragmenter, budgetEstimator);
        AstVisitor visitor = new AstVisitor(generator);
        realParser = new JavaProjectParser(javaParser, visitor, new JavaSourceDiscovery(new IndexableJavaFileFilter()));
        realBudgetValidator = new EmbeddingBudgetValidator(budgetEstimator);
        realSummaryGenerator = new PackageSummaryGenerator();
        mockRepoMgmtService = mock(RepositoryManagementService.class);
    }

    @Test
    @DisplayName("Dynamic pass sizing stays capped at configured maxPassChunks even on 2-8 GiB available heaps")
    @SuppressWarnings("unchecked")
    void dynamicPassSizeNeverExceedsConfiguredMaximum() {
        LargeRepoIndexingConfig largeConfig = new LargeRepoIndexingConfig();
        largeConfig.setBatchSize(2000);
        largeConfig.setMaxPassChunks(4000);

        StreamingIndexingService service = new StreamingIndexingService(
                realParser,
                new DocumentConverter(),
                realBudgetValidator,
                realSummaryGenerator,
                largeConfig,
                new ChunkingConfig(),
                new EmbeddingQueue(new EmbeddingQueueConfig(100, 10, 2, 50, 1, 1, 10)),
                mock(ObjectProvider.class),
                mockRepoMgmtService,
                null,
                new MemoryClassificationConfig(0.4, 600L, null)
        );

        long twoGiB = 2L * 1024L * 1024L * 1024L;
        long eightGiB = 8L * 1024L * 1024L * 1024L;

        int pass2GiB = service.computeDynamicPassBatchSize(
                new MemoryPressureController.HeapSnapshot(0L, twoGiB), false);
        int pass8GiB = service.computeDynamicPassBatchSize(
                new MemoryPressureController.HeapSnapshot(0L, eightGiB), false);
        int passPressure = service.computeDynamicPassBatchSize(
                new MemoryPressureController.HeapSnapshot((long) (eightGiB * 0.7), eightGiB), true);

        assertEquals(4000, pass2GiB);
        assertEquals(4000, pass8GiB);
        assertTrue(passPressure >= largeConfig.getMinPressureFlushChunks() && passPressure < 4000,
                "Pressure mode should shrink target below max cap: " + passPressure);
    }

    @Test
    @DisplayName("Slow embedding provider bounds in-memory prepared Document slices via permit-before-convert backpressure")
    @SuppressWarnings("unchecked")
    void slowEmbeddingProviderBoundsProducerMemory() throws Exception {
        assertBoundedPreparation(false);
    }

    @Test
    void denseChunksBoundExpandedDocumentsWhileWorkersBlock() throws Exception {
        assertBoundedPreparation(true);
    }

    private void assertBoundedPreparation(boolean dense) throws Exception {
        StringBuilder code = new StringBuilder("package p;\npublic class ManyMethods {\n");
        for (int i = 0; i < 19; i++) {
            code.append("    public void m").append(i).append("() { int x = ").append(i).append("; }\n");
        }
        code.append("}\n");
        Path file = tempDir.resolve("ManyMethods.java");
        Files.writeString(file, code.toString()); // 20 chunks total (1 class + 19 methods)

        AtomicInteger preparedChunkCount = new AtomicInteger(0);
        AtomicInteger preparedDocumentCount = new AtomicInteger(0);
        EmbeddingBudgetValidator validator = spy(realBudgetValidator);
        doAnswer(inv -> {
            List<Document> docs = inv.getArgument(0);
            assertTrue(docs.size() <= 2);
            preparedDocumentCount.addAndGet(docs.size());
            return inv.callRealMethod();
        }).when(validator).validate(anyList(), any());
        DocumentConverter spyConverter = spy(new DocumentConverter());
        doAnswer(inv -> {
            List<CodeChunk> chunks = inv.getArgument(0);
            preparedChunkCount.addAndGet(chunks.size());
            List<Document> docs = (List<Document>) inv.callRealMethod();
            if (!dense) {
                return docs;
            }
            String content = "0xabcdef, ".repeat(5000);
            return docs.stream().map(doc -> doc.mutate().text(content).build()).toList();
        }).when(spyConverter).convert(anyList());

        CountDownLatch workersEnteredEmbed = new CountDownLatch(2);
        CountDownLatch releaseWorkers = new CountDownLatch(1);

        EmbeddingModel blockingModel = mock(EmbeddingModel.class);
        when(blockingModel.embed(anyList())).thenAnswer(inv -> {
            workersEnteredEmbed.countDown();
            assertTrue(releaseWorkers.await(10, TimeUnit.SECONDS));
            List<String> texts = inv.getArgument(0);
            List<float[]> embs = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i++) {
                embs.add(new float[]{0.1f, 0.2f});
            }
            return embs;
        });
        ObjectProvider<EmbeddingModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(blockingModel);

        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(100, 10, 2, 50, 1, 1, 10));
        AtomicBoolean drainStop = new AtomicBoolean(false);
        ExecutorService drainerPool = Executors.newSingleThreadExecutor();
        Future<?> drainerFuture = drainerPool.submit(() -> {
            while (!drainStop.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    List<EmbeddedRecord> batch = queue.drainBatch(20, 25);
                    for (EmbeddedRecord r : batch) {
                        queue.recordPersisted(r);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });

        ChunkingConfig chunkConfig = new ChunkingConfig() {
            @Override
            public int getBatchSize() {
                return 2; // sub-slice cap = 2 chunks
            }

            @Override
            public int getMaxParallelWorkers() {
                return 2;
            }
        };

        StreamingIndexingService service = new StreamingIndexingService(
                realParser, spyConverter, validator, realSummaryGenerator,
                new LargeRepoIndexingConfig(20), chunkConfig, queue, provider,
                mockRepoMgmtService, null
        );

        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<Integer> indexingFuture = new CompletableFuture<>();
            AtomicBoolean waitingOnBackpressure = new AtomicBoolean(false);
            Thread producerThread = new Thread(() -> {
                try {
                    indexingFuture.complete(service.index("repo-backpressure", List.of(file)));
                } catch (Throwable t) {
                    indexingFuture.completeExceptionally(t);
                }
            }, "streaming-producer-test");
            producerThread.start();

            assertTrue(workersEnteredEmbed.await(10, TimeUnit.SECONDS),
                    "2 workers must enter embed() and block on latch");

            // Wait deterministically via Thread.State without Thread.sleep until producer parks on permit 3
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadlineNanos) {
                Thread.State st = producerThread.getState();
                if (st == Thread.State.WAITING || st == Thread.State.TIMED_WAITING) {
                    waitingOnBackpressure.set(true);
                    break;
                }
                Thread.onSpinWait();
            }

            assertTrue(waitingOnBackpressure.get(), "Producer must park on worker permit backpressure");
            int preparedWhileBlocked = preparedChunkCount.get();
            assertEquals(4, preparedDocumentCount.get(),
                    "Only two documents per worker may be validated while both workers block");
            assertEquals(dense ? 1 : 4, preparedWhileBlocked,
                    "Dense chunks must dispatch their children before converting further chunks");

            releaseWorkers.countDown();
            int totalDocs = indexingFuture.get(10, TimeUnit.SECONDS);
            if (dense) {
                assertTrue(totalDocs > 21);
                assertEquals(preparedDocumentCount.get(), totalDocs);
            } else {
                assertEquals(21, totalDocs); // 20 element chunks + 1 package summary
            }
        } finally {
            releaseWorkers.countDown();
            drainStop.set(true);
            drainerFuture.cancel(true);
            drainerPool.shutdownNow();
            runner.shutdownNow();
        }
    }

    @Test
    @DisplayName("Final remaining tail chunks (< minPressureFlushChunks) always flush at EOF regardless of pressure")
    @SuppressWarnings("unchecked")
    void finalPartialBatchAlwaysFlushes() throws Exception {
        Path f1 = tempDir.resolve("TailService.java");
        Files.writeString(f1, """
                package com.example.tail;
                public class TailService {
                    private int a;
                    public void one() {}
                    public void two() {}
                }
                """); // 4 chunks + 1 package summary = 5 docs (< minPressureFlushChunks=100)

        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyList())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            List<float[]> embs = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i++) {
                embs.add(new float[]{0.3f, 0.4f});
            }
            return embs;
        });
        ObjectProvider<EmbeddingModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(model);

        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(100, 10, 2, 50, 1, 1, 10));
        AtomicInteger persistedCount = new AtomicInteger(0);
        AtomicBoolean drainStop = new AtomicBoolean(false);
        ExecutorService drainerPool = Executors.newSingleThreadExecutor();
        Future<?> drainerFuture = drainerPool.submit(() -> {
            while (!drainStop.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    List<EmbeddedRecord> batch = queue.drainBatch(10, 25);
                    for (EmbeddedRecord r : batch) {
                        persistedCount.incrementAndGet();
                        queue.recordPersisted(r);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });

        try {
            LargeRepoIndexingConfig largeConfig = new LargeRepoIndexingConfig(2000);
            // Simulate sustained moderate pressure (30% available < 35%) with floor = 100
            MemoryPressureController controller = new MemoryPressureController(
                    largeConfig,
                    () -> new MemoryPressureController.HeapSnapshot(700L * 1024 * 1024, 1000L * 1024 * 1024),
                    Clock.systemUTC());

            StreamingIndexingService service = new StreamingIndexingService(
                    realParser, new DocumentConverter(), realBudgetValidator, realSummaryGenerator,
                    largeConfig, new ChunkingConfig(), queue, provider, mockRepoMgmtService, null);
            service.setPressureControllerForTesting(controller);

            int totalDocs = service.index("repo-eof-tail", List.of(f1));
            assertEquals(5, totalDocs);
            assertEquals(5, persistedCount.get(),
                    "Final partial tail below minPressureFlushChunks=100 must always flush at EOF");
        } finally {
            drainStop.set(true);
            drainerFuture.cancel(true);
            drainerPool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Single-worker final batch exits flushChunkSlice immediately without waiting for an unused permit")
    @SuppressWarnings("unchecked")
    void singleWorkerFinalBatchExitsFlushWithoutWaitingForUnusedPermit() throws Exception {
        Path f1 = tempDir.resolve("SingleWorkerFinal.java");
        Files.writeString(f1, """
                public class SingleWorkerFinal {
                    public void work() {}
                }
                """); // default package (0 package summaries), 2 chunks total -> single pass of 2 docs

        CountDownLatch workerEnteredEmbed = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch flushCompletedAndReachedAwaitWorkers = new CountDownLatch(1);

        EmbeddingModel blockingModel = mock(EmbeddingModel.class);
        when(blockingModel.embed(anyList())).thenAnswer(inv -> {
            workerEnteredEmbed.countDown();
            assertTrue(releaseWorker.await(10, TimeUnit.SECONDS));
            List<String> texts = inv.getArgument(0);
            List<float[]> embs = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i++) {
                embs.add(new float[]{0.2f, 0.3f});
            }
            return embs;
        });
        ObjectProvider<EmbeddingModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(blockingModel);

        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(100, 10, 2, 50, 1, 1, 10));
        AtomicBoolean drainStop = new AtomicBoolean(false);
        ExecutorService drainerPool = Executors.newSingleThreadExecutor();
        Future<?> drainerFuture = drainerPool.submit(() -> {
            while (!drainStop.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    List<EmbeddedRecord> batch = queue.drainBatch(10, 25);
                    for (EmbeddedRecord r : batch) {
                        queue.recordPersisted(r);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });

        Logger streamingLogger = (Logger) LoggerFactory.getLogger(StreamingIndexingService.class);
        AppenderBase<ILoggingEvent> awaitAppender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent eventObject) {
                if (eventObject.getFormattedMessage().contains("[STREAMING STAGE - AWAIT WORKERS]")) {
                    flushCompletedAndReachedAwaitWorkers.countDown();
                }
            }
        };
        awaitAppender.start();
        streamingLogger.addAppender(awaitAppender);

        ChunkingConfig chunkConfig = new ChunkingConfig() {
            @Override
            public int getBatchSize() {
                return 2;
            }

            @Override
            public int getMaxParallelWorkers() {
                return 1;
            }
        };

        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            StreamingIndexingService service = new StreamingIndexingService(
                    realParser, new DocumentConverter(), realBudgetValidator, realSummaryGenerator,
                    new LargeRepoIndexingConfig(2), chunkConfig, queue, provider, mockRepoMgmtService, null);

            Future<Integer> indexingFuture = runner.submit(() -> service.index("repo-single-worker", List.of(f1)));

            assertTrue(workerEnteredEmbed.await(10, TimeUnit.SECONDS),
                    "Single worker must enter embed() for the final batch");
            assertTrue(flushCompletedAndReachedAwaitWorkers.await(5, TimeUnit.SECONDS),
                    "flushChunkSlice() must return immediately after final batch dispatch while single worker still holds permit");

            releaseWorker.countDown();
            assertEquals(2, indexingFuture.get(10, TimeUnit.SECONDS));
        } finally {
            releaseWorker.countDown();
            streamingLogger.detachAppender(awaitAppender);
            awaitAppender.stop();
            drainStop.set(true);
            drainerFuture.cancel(true);
            drainerPool.shutdownNow();
            runner.shutdownNow();
        }
    }
}
