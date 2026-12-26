package com.shravan.jcode_intelligence.service.streaming;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.EmbeddedRecord;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.BatchEmbeddingHelper;
import com.shravan.jcode_intelligence.service.EmbeddingBatchContext;
import com.shravan.jcode_intelligence.service.EmbeddingQueue;
import com.shravan.jcode_intelligence.service.PgVectorBulkWriter;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.impl.RepositoryManagementServiceImpl;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Deterministic concurrency, fencing, qualified table, rollback, and pass-attribution
 * tests for Issue 1 streaming indexing hardening (strictly latch-synchronized, zero sleeps).
 */
class StreamingIndexingHardeningTest {

    @TempDir
    Path tempDir;

    private JavaProjectParser parser;
    private DocumentConverter converter;
    private EmbeddingBudgetValidator budgetValidator;
    private PackageSummaryGenerator summaryGenerator;
    private LargeRepoIndexingConfig largeRepoConfig;
    private ChunkingConfig chunkingConfig;
    private EmbeddingModel embeddingModel;
    private ObjectProvider<EmbeddingModel> modelProvider;
    private LuceneGenerationStore sparseStore;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        parser = mock(JavaProjectParser.class);
        converter = new DocumentConverter();
        budgetValidator = mock(EmbeddingBudgetValidator.class);
        summaryGenerator = mock(PackageSummaryGenerator.class);
        PackageSummaryGenerator.Accumulator acc = mock(PackageSummaryGenerator.Accumulator.class);
        when(summaryGenerator.createAccumulator()).thenReturn(acc);
        when(acc.generateSummaries()).thenReturn(List.of());

        largeRepoConfig = new LargeRepoIndexingConfig(1, 0.25);
        chunkingConfig = mock(ChunkingConfig.class);
        when(chunkingConfig.getBatchSize()).thenReturn(1);
        when(chunkingConfig.getMaxParallelWorkers()).thenReturn(2);

        embeddingModel = mock(EmbeddingModel.class);
        modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(embeddingModel);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-store").toString());
        sparseStore = new LuceneGenerationStore(rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
    }

    @AfterEach
    void tearDown() {
        if (sparseStore != null) {
            sparseStore.close();
        }
    }

    private static CodeChunk chunk(String id, String text) {
        CodeChunk c = new CodeChunk();
        c.setId(id);
        c.setType("CLASS");
        c.setClassName("C_" + id);
        c.setElementName("C_" + id);
        c.setContent(text);
        return c;
    }

    @Test
    @DisplayName("1. Rollback waits for already-drained bulk write acknowledgement before deleting")
    void rollbackWaitsForAlreadyDrainedBulkWrite() throws Exception {
        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(50, 10, 2, 20, 1, 0, 10));
        CountDownLatch writerEntered = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        Set<String> persistedInDb = ConcurrentHashMap.newKeySet();

        JdbcTemplate fakeJdbc = mock(JdbcTemplate.class);
        when(fakeJdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class))).thenAnswer(inv -> {
            BatchPreparedStatementSetter setter = inv.getArgument(1);
            PreparedStatement ps = mock(PreparedStatement.class);
            AtomicReference<String> idRef = new AtomicReference<>();
            doAnswer(p -> { idRef.set(p.getArgument(1)); return null; }).when(ps).setString(eq(1), anyString());
            for (int i = 0; i < setter.getBatchSize(); i++) {
                setter.setValues(ps, i);
                persistedInDb.add(idRef.get());
            }
            writerEntered.countDown();
            assertTrue(releaseWriter.await(5, TimeUnit.SECONDS));
            return new int[setter.getBatchSize()];
        });
        PgVectorBulkWriter writer = new PgVectorBulkWriter(queue, fakeJdbc, new EmbeddingQueueConfig(50, 1, 1, 10, 1, 0, 10), new ObjectMapper());
        writer.start();

        try {
            CountDownLatch rollbackDeleteInvoked = new CountDownLatch(1);
            RepositoryManagementService repoMgmt = mock(RepositoryManagementService.class);
            when(repoMgmt.getRepositoryVectorIds("repo-wait")).thenReturn(Set.of());
            when(repoMgmt.deleteVectorsByIds(anyCollection())).thenAnswer(inv -> {
                rollbackDeleteInvoked.countDown();
                return ((Collection<?>) inv.getArgument(0)).size();
            });

            Path f1 = tempDir.resolve("A.java");
            Path f2 = tempDir.resolve("B.java");
            when(parser.parse(List.of(f1))).thenReturn(List.of(chunk("c1", "class A {}")));
            when(parser.parse(List.of(f2))).thenReturn(List.of(chunk("c2", "class B {}")));

            BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);
            AtomicInteger passCalls = new AtomicInteger(0);
            CountDownLatch failTriggered = new CountDownLatch(1);
            doAnswer(inv -> {
                int call = passCalls.incrementAndGet();
                String jobId = inv.getArgument(1);
                List<Document> docs = inv.getArgument(2);
                if (call == 1) {
                    EmbeddedRecord r = new EmbeddedRecord(docs.get(0).getId(), jobId, "repo-wait",
                            docs.get(0).getText(), docs.get(0).getMetadata(), new float[]{0.1f}, new CompletableFuture<>());
                    queue.submitAll(List.of(r));
                    return List.of(r);
                }
                assertTrue(writerEntered.await(5, TimeUnit.SECONDS));
                failTriggered.countDown();
                throw new RuntimeException("pass 2 boom");
            }).when(helper).embedAndStage(eq("repo-wait"), anyString(), anyList(), any(EmbeddingBatchContext.class));

            StreamingIndexingService service = new StreamingIndexingService(
                    parser, converter, budgetValidator, summaryGenerator,
                    largeRepoConfig, chunkingConfig, queue, modelProvider,
                    repoMgmt, helper, null, sparseStore);

            ExecutorService coord = Executors.newSingleThreadExecutor();
            Future<?> idxFuture = coord.submit(() -> assertThrows(RuntimeException.class,
                    () -> service.index("repo-wait", List.of(f1, f2))));

            assertTrue(failTriggered.await(5, TimeUnit.SECONDS));
            assertEquals(1, rollbackDeleteInvoked.getCount(), "Rollback must block while writer holds bulk upsert");
            releaseWriter.countDown();
            idxFuture.get(5, TimeUnit.SECONDS);
            coord.shutdownNow();

            assertEquals(0, rollbackDeleteInvoked.getCount());
            verify(repoMgmt).deleteVectorsByIds(eq(persistedInDb));
        } finally {
            writer.stop();
        }
    }

    @Test
    @DisplayName("2. Rollback includes late-persisted records committed after failure detection")
    void rollbackIncludesLatePersistedRecords() throws Exception {
        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(50, 1, 1, 10, 1, 0, 10));
        CountDownLatch writerHold = new CountDownLatch(1);
        CountDownLatch writerDrained = new CountDownLatch(1);
        Set<String> committedIds = ConcurrentHashMap.newKeySet();

        JdbcTemplate fakeJdbc = mock(JdbcTemplate.class);
        when(fakeJdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class))).thenAnswer(inv -> {
            writerDrained.countDown();
            assertTrue(writerHold.await(5, TimeUnit.SECONDS));
            BatchPreparedStatementSetter setter = inv.getArgument(1);
            PreparedStatement ps = mock(PreparedStatement.class);
            doAnswer(p -> { committedIds.add(p.getArgument(1)); return null; }).when(ps).setString(eq(1), anyString());
            for (int i = 0; i < setter.getBatchSize(); i++) {
                setter.setValues(ps, i);
            }
            return new int[setter.getBatchSize()];
        });
        PgVectorBulkWriter writer = new PgVectorBulkWriter(queue, fakeJdbc, new EmbeddingQueueConfig(50, 1, 1, 10, 1, 0, 10), new ObjectMapper());
        writer.start();

        try {
            RepositoryManagementService repoMgmt = mock(RepositoryManagementService.class);
            when(repoMgmt.getRepositoryVectorIds("repo-late")).thenReturn(Set.of());
            when(repoMgmt.deleteVectorsByIds(anyCollection())).thenReturn(1);

            Path f1 = tempDir.resolve("Late1.java");
            Path f2 = tempDir.resolve("Late2.java");
            when(parser.parse(List.of(f1))).thenReturn(List.of(chunk("l1", "class Late1 {}")));
            when(parser.parse(List.of(f2))).thenReturn(List.of(chunk("l2", "class Late2 {}")));

            BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);
            AtomicInteger callNum = new AtomicInteger(0);
            doAnswer(inv -> {
                String jobId = inv.getArgument(1);
                List<Document> docs = inv.getArgument(2);
                if (callNum.incrementAndGet() == 1) {
                    EmbeddedRecord r = new EmbeddedRecord(docs.get(0).getId(), jobId, "repo-late",
                            docs.get(0).getText(), docs.get(0).getMetadata(), new float[]{0.2f}, new CompletableFuture<>());
                    queue.submitAll(List.of(r));
                    return List.of(r);
                }
                assertTrue(writerDrained.await(5, TimeUnit.SECONDS));
                throw new RuntimeException("fail after batch1 drained");
            }).when(helper).embedAndStage(eq("repo-late"), anyString(), anyList(), any(EmbeddingBatchContext.class));

            StreamingIndexingService service = new StreamingIndexingService(
                    parser, converter, budgetValidator, summaryGenerator,
                    largeRepoConfig, chunkingConfig, queue, modelProvider,
                    repoMgmt, helper, null, sparseStore);

            ExecutorService coord = Executors.newSingleThreadExecutor();
            Future<?> idxFuture = coord.submit(() -> assertThrows(RuntimeException.class,
                    () -> service.index("repo-late", List.of(f1, f2))));
            assertTrue(writerDrained.await(5, TimeUnit.SECONDS));
            writerHold.countDown();
            idxFuture.get(5, TimeUnit.SECONDS);
            coord.shutdownNow();

            assertFalse(committedIds.isEmpty());
            verify(repoMgmt).deleteVectorsByIds(eq(committedIds));
        } finally {
            writer.stop();
        }
    }

    @Test
    @DisplayName("3. Late worker ignoring interruption cannot resurrect a failed and cleaned job")
    void lateEmbeddingCannotResurrectCleanedJob() throws Exception {
        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(20, 5, 1, 50, 1, 0, 10));
        String jobId = "job-resurrect-guard";
        queue.registerJob(jobId, "repo-res");

        // Simulate failure + clean settlement + cleanupJob -> tombstoned
        queue.failJob(jobId, new RuntimeException("upstream failed"));
        queue.awaitJobSettled(jobId, Duration.ofSeconds(1));
        queue.cleanupJob(jobId);

        assertEquals(0, queue.getActiveJobCount());
        assertEquals(EmbeddingQueue.JobState.FAILED_FENCED, queue.getJobState(jobId));
        assertTrue(queue.isJobFailed(jobId));

        EmbeddedRecord lateRecord = new EmbeddedRecord(
                UUID.randomUUID().toString(), jobId, "repo-res", "late content", Map.of(),
                new float[]{0.5f}, new CompletableFuture<>());

        assertThrows(IllegalStateException.class, () -> queue.submitAll(List.of(lateRecord)));
        assertThrows(IllegalStateException.class, () -> queue.submit(lateRecord));
        assertTrue(lateRecord.acknowledgement().isCompletedExceptionally());
        assertEquals(0, queue.size());
        assertEquals(0, queue.getActiveJobCount());
    }

    @Test
    @DisplayName("4. Settlement timeout skips rollback, keeps UNRESOLVED_FENCED state, and resists cleanupJob")
    void settlementTimeoutRetainsFailureFence() throws Exception {
        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(20, 1, 1, 10, 1, 0, 10));
        CountDownLatch writerBlocked = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);

        JdbcTemplate fakeJdbc = mock(JdbcTemplate.class);
        when(fakeJdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class))).thenAnswer(inv -> {
            writerBlocked.countDown();
            assertTrue(releaseWriter.await(5, TimeUnit.SECONDS));
            return new int[]{1};
        });
        PgVectorBulkWriter writer = new PgVectorBulkWriter(queue, fakeJdbc, new EmbeddingQueueConfig(20, 1, 1, 10, 1, 0, 10), new ObjectMapper());
        writer.start();

        try {
            RepositoryManagementService repoMgmt = mock(RepositoryManagementService.class);
            when(repoMgmt.getRepositoryVectorIds("repo-unres")).thenReturn(Set.of());

            Path f1 = tempDir.resolve("U1.java");
            Path f2 = tempDir.resolve("U2.java");
            when(parser.parse(List.of(f1))).thenReturn(List.of(chunk("u1", "class U1 {}")));
            when(parser.parse(List.of(f2))).thenReturn(List.of(chunk("u2", "class U2 {}")));

            AtomicReference<String> jobRef = new AtomicReference<>();
            BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);
            AtomicInteger callNum = new AtomicInteger(0);
            doAnswer(inv -> {
                String jobId = inv.getArgument(1);
                jobRef.set(jobId);
                List<Document> docs = inv.getArgument(2);
                if (callNum.incrementAndGet() == 1) {
                    EmbeddedRecord r = new EmbeddedRecord(docs.get(0).getId(), jobId, "repo-unres",
                            docs.get(0).getText(), docs.get(0).getMetadata(), new float[]{0.3f}, new CompletableFuture<>());
                    queue.submitAll(List.of(r));
                    return List.of(r);
                }
                assertTrue(writerBlocked.await(5, TimeUnit.SECONDS));
                throw new RuntimeException("pass 2 boom");
            }).when(helper).embedAndStage(eq("repo-unres"), anyString(), anyList(), any(EmbeddingBatchContext.class));

            StreamingIndexingService service = new StreamingIndexingService(
                    parser, converter, budgetValidator, summaryGenerator,
                    largeRepoConfig, chunkingConfig, queue, modelProvider,
                    repoMgmt, helper, null, sparseStore);
            service.setSettlementTimeoutForTesting(Duration.ofMillis(40));

            assertThrows(RuntimeException.class, () -> service.index("repo-unres", List.of(f1, f2)));

            String jobId = jobRef.get();
            assertNotNull(jobId);
            assertEquals(EmbeddingQueue.JobState.UNRESOLVED_FENCED, queue.getJobState(jobId));
            assertTrue(queue.getUnresolvedFencedJobIds().contains(jobId));
            assertTrue(queue.isJobFailed(jobId));
            verify(repoMgmt, never()).deleteVectorsByIds(any());
            verify(repoMgmt).markRepositoryInconsistent(eq("repo-unres"), anyString());

            // Calling cleanupJob manually while still unsettled must retain UNRESOLVED_FENCED fence
            queue.cleanupJob(jobId);
            assertEquals(EmbeddingQueue.JobState.UNRESOLVED_FENCED, queue.getJobState(jobId));
            assertTrue(queue.isJobFailed(jobId));

            releaseWriter.countDown();
        } finally {
            writer.stop();
        }
    }

    @Test
    @DisplayName("5. Interrupted settlement preserves interrupt status and keeps UNRESOLVED_FENCED tracking")
    void interruptedRollbackPreservesTracking() throws Exception {
        EmbeddingQueue realQueue = new EmbeddingQueue(new EmbeddingQueueConfig(20, 5, 1, 50, 1, 0, 10));
        EmbeddingQueue spyQueue = spy(realQueue);
        CountDownLatch insideAwaitSettled = new CountDownLatch(1);
        CountDownLatch interruptedInAwait = new CountDownLatch(1);

        doAnswer(inv -> {
            insideAwaitSettled.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException ie) {
                interruptedInAwait.countDown();
                throw ie;
            }
            return null;
        }).when(spyQueue).awaitJobSettled(anyString(), any());

        RepositoryManagementService repoMgmt = mock(RepositoryManagementService.class);
        when(repoMgmt.getRepositoryVectorIds("repo-int")).thenReturn(Set.of());

        Path f1 = tempDir.resolve("Int1.java");
        when(parser.parse(List.of(f1))).thenReturn(List.of(chunk("i1", "class Int1 {}")));
        BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);
        doThrow(new RuntimeException("fail worker")).when(helper)
                .embedAndStage(eq("repo-int"), anyString(), anyList(), any(EmbeddingBatchContext.class));

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, spyQueue, modelProvider,
                repoMgmt, helper, null, sparseStore);

        AtomicBoolean coordinatorInterruptPreserved = new AtomicBoolean(false);
        ExecutorService exec = Executors.newSingleThreadExecutor();
        Future<?> fut = exec.submit(() -> {
            try {
                service.index("repo-int", List.of(f1));
            } catch (RuntimeException expected) {
                coordinatorInterruptPreserved.set(Thread.currentThread().isInterrupted());
            } catch (Exception other) {
                fail(other);
            }
        });

        assertTrue(insideAwaitSettled.await(5, TimeUnit.SECONDS));
        exec.shutdownNow();
        assertTrue(interruptedInAwait.await(5, TimeUnit.SECONDS));
        fut.get(5, TimeUnit.SECONDS);

        assertTrue(coordinatorInterruptPreserved.get(), "Coordinator thread interrupt flag must be restored");
        assertFalse(spyQueue.getUnresolvedFencedJobIds().isEmpty());
        verify(repoMgmt, never()).deleteVectorsByIds(any());
        verify(spyQueue, never()).cleanupJob(anyString());
    }

    @Test
    @DisplayName("6. Single-record fallback checks isJobFailed mid-loop and cancels remaining failed-job records while keeping healthy jobs")
    void singleRecordFallbackChecksFailedJob() throws Exception {
        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(50, 10, 2, 50, 1, 0, 10));
        String failedJob = "job-single-fail";
        String healthyJob = "job-single-healthy";
        queue.registerJob(failedJob, "repo-f");
        queue.registerJob(healthyJob, "repo-h");

        EmbeddedRecord f0 = new EmbeddedRecord(UUID.randomUUID().toString(), failedJob, "repo-f", "f0", Map.of(), new float[]{0.1f}, new CompletableFuture<>());
        EmbeddedRecord f1 = new EmbeddedRecord(UUID.randomUUID().toString(), failedJob, "repo-f", "f1", Map.of(), new float[]{0.2f}, new CompletableFuture<>());
        EmbeddedRecord h0 = new EmbeddedRecord(UUID.randomUUID().toString(), healthyJob, "repo-h", "h0", Map.of(), new float[]{0.3f}, new CompletableFuture<>());
        queue.submitAll(List.of(f0, f1));
        queue.submitAll(List.of(h0));
        List<EmbeddedRecord> drained = queue.drainBatch(10, 50);
        assertEquals(3, drained.size());

        CountDownLatch f0Persisted = new CountDownLatch(1);
        CountDownLatch failTriggered = new CountDownLatch(1);
        List<String> upsertedSingleIds = Collections.synchronizedList(new ArrayList<>());

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class))).thenAnswer(inv -> {
            BatchPreparedStatementSetter setter = inv.getArgument(1);
            if (setter.getBatchSize() > 1) {
                throw new RuntimeException("force single-record fallback");
            }
            PreparedStatement ps = mock(PreparedStatement.class);
            AtomicReference<String> recId = new AtomicReference<>();
            doAnswer(p -> { recId.set(p.getArgument(1)); return null; }).when(ps).setString(eq(1), anyString());
            setter.setValues(ps, 0);
            upsertedSingleIds.add(recId.get());
            if (f0.id().equals(recId.get())) {
                f0Persisted.countDown();
                assertTrue(failTriggered.await(5, TimeUnit.SECONDS));
            }
            return new int[]{1};
        });

        PgVectorBulkWriter writer = new PgVectorBulkWriter(queue, jdbc, new EmbeddingQueueConfig(50, 10, 2, 50, 1, 0, 10), new ObjectMapper());
        ExecutorService exec = Executors.newSingleThreadExecutor();
        Future<?> fut = exec.submit(() -> writer.persistWithAdaptiveSplitting(drained, 0));

        assertTrue(f0Persisted.await(5, TimeUnit.SECONDS));
        queue.failJob(failedJob, new RuntimeException("mid-loop failure"));
        failTriggered.countDown();
        fut.get(5, TimeUnit.SECONDS);
        exec.shutdownNow();

        assertEquals(List.of(f0.id(), h0.id()), upsertedSingleIds, "f1 must be cancelled without JDBC upsert");
        assertTrue(f1.acknowledgement().isCompletedExceptionally());
        assertTrue(h0.acknowledgement().isDone() && !h0.acknowledgement().isCompletedExceptionally());
        assertEquals(1, queue.getJobSummary(failedJob).cancelledCount());
    }

    @Test
    @DisplayName("7. Failed job does not block other healthy concurrent jobs sharing EmbeddingQueue and PgVectorBulkWriter")
    void failedJobDoesNotBlockOtherRepositories() throws Exception {
        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(50, 5, 1, 20, 1, 1, 10));
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Set<String> persistedIds = ConcurrentHashMap.newKeySet();
        when(jdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class))).thenAnswer(inv -> {
            BatchPreparedStatementSetter setter = inv.getArgument(1);
            PreparedStatement ps = mock(PreparedStatement.class);
            doAnswer(p -> { persistedIds.add(p.getArgument(1)); return null; }).when(ps).setString(eq(1), anyString());
            for (int i = 0; i < setter.getBatchSize(); i++) {
                setter.setValues(ps, i);
            }
            return new int[setter.getBatchSize()];
        });

        PgVectorBulkWriter writer = new PgVectorBulkWriter(queue, jdbc, new EmbeddingQueueConfig(50, 5, 1, 20, 1, 1, 10), new ObjectMapper());
        writer.start();
        try {
            queue.registerJob("job-a", "repo-a");
            queue.registerJob("job-b", "repo-b");

            EmbeddedRecord a1 = new EmbeddedRecord(UUID.randomUUID().toString(), "job-a", "repo-a", "a", Map.of(), new float[]{0.1f}, new CompletableFuture<>());
            EmbeddedRecord b1 = new EmbeddedRecord(UUID.randomUUID().toString(), "job-b", "repo-b", "b", Map.of(), new float[]{0.2f}, new CompletableFuture<>());
            EmbeddedRecord b2 = new EmbeddedRecord(UUID.randomUUID().toString(), "job-b", "repo-b", "b2", Map.of(), new float[]{0.3f}, new CompletableFuture<>());

            queue.submitAll(List.of(a1));
            queue.failJob("job-a", new RuntimeException("job-a aborted"));

            queue.submitAll(List.of(b1, b2));
            queue.completeJob("job-b");

            Set<String> jobBIds = queue.awaitJobCompletion("job-b", Duration.ofSeconds(5));
            assertEquals(Set.of(b1.id(), b2.id()), jobBIds);
            assertTrue(persistedIds.containsAll(Set.of(b1.id(), b2.id())));
        } finally {
            writer.stop();
        }
    }

    @Test
    @DisplayName("8. Rollback lookup and deletion SQL target the configured qualified schema.table")
    void rollbackUsesConfiguredQualifiedTable() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        EmbeddingQueueConfig cfg = new EmbeddingQueueConfig();
        cfg.setSchemaName("custom_schema");
        cfg.setTableName("custom_vectors");
        RepositoryManagementServiceImpl service = new RepositoryManagementServiceImpl(
                jdbc, new RepositoryConcurrencyManager(), sparseStore, cfg);

        when(jdbc.query(contains("custom_schema.custom_vectors"), any(org.springframework.jdbc.core.RowMapper.class), eq("repo-t")))
                .thenReturn(List.of("v1"));
        assertEquals(Set.of("v1"), service.getRepositoryVectorIds("repo-t"));
        verify(jdbc).query(eq("SELECT id::text FROM custom_schema.custom_vectors WHERE metadata->>'repositoryId' = ?"),
                any(org.springframework.jdbc.core.RowMapper.class), eq("repo-t"));

        when(jdbc.batchUpdate(anyString(), anyCollection(), eq(500), any())).thenReturn(new int[][]{{1}});
        assertEquals(1, service.deleteVectorsByIds(List.of("v1")));
        verify(jdbc).batchUpdate(eq("DELETE FROM custom_schema.custom_vectors WHERE id = ?::uuid"),
                eq(List.of("v1")), eq(500), any());

        service.deleteRepositoryVectors("repo-t");
        verify(jdbc).update("DELETE FROM custom_schema.custom_vectors WHERE metadata->>'repositoryId' = ?", "repo-t");

        service.listRepositories();
        verify(jdbc).queryForList(contains("FROM custom_schema.custom_vectors"), eq(String.class));
    }

    @Test
    @DisplayName("9. Failed reindex requires staged writes, fails fast when unsupported, and preserves live vectors")
    void failedReindexRequiresStagedWritesAndPreservesOriginalVectors() throws Exception {
        String repoId = "repo-staged-invariant";
        Path f1 = tempDir.resolve("S.java");
        when(parser.parse(List.of(f1))).thenReturn(List.of(chunk("s1", "class S {}")));

        EmbeddingQueue queue = spy(new EmbeddingQueue(new EmbeddingQueueConfig(20, 5, 1, 50, 1, 0, 10)));
        BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);

        RepositoryManagementService nonStagedMgmt = mock(RepositoryManagementService.class);
        when(nonStagedMgmt.getRepositoryVectorIds(repoId)).thenReturn(Set.of("live-v1"));
        when(nonStagedMgmt.supportsStagedVectorPromotion()).thenReturn(false);

        StreamingIndexingService nonStagedSvc = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, queue, modelProvider,
                nonStagedMgmt, helper, null, sparseStore);

        assertThrows(IllegalStateException.class, () -> nonStagedSvc.index(repoId, List.of(f1)));
        verify(helper, never()).embedAndStage(anyString(), anyString(), anyList(), any(EmbeddingBatchContext.class));
        verify(nonStagedMgmt, never()).retagVectorGeneration(any(), any());
        verify(nonStagedMgmt, never()).deleteVectorsByIds(any());
    }

    @Test
    @DisplayName("10. Failure to persist INCONSISTENT status is surfaced cleanly without masking root indexing exception")
    void inconsistentStatusWriteFailureIsSurfaced() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        doThrow(new CannotAcquireLockException("db locked during INCONSISTENT update"))
                .when(jdbc).update(contains("'INCONSISTENT'"), eq("repo-status-err"));

        RepositoryManagementServiceImpl realRepoMgmt = new RepositoryManagementServiceImpl(
                jdbc, new RepositoryConcurrencyManager(), sparseStore);
        assertThrows(CannotAcquireLockException.class,
                () -> realRepoMgmt.markRepositoryInconsistent("repo-status-err", "root reason"));

        when(jdbc.query(contains("FROM public.vector_store"), any(org.springframework.jdbc.core.RowMapper.class), eq("repo-status-err")))
                .thenReturn(List.of());
        EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(20, 5, 1, 50, 1, 0, 10));
        BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);
        doThrow(new IllegalStateException("root indexing crash")).when(helper)
                .embedAndStage(eq("repo-status-err"), anyString(), anyList(), any(EmbeddingBatchContext.class));

        Path f1 = tempDir.resolve("StatusFail.java");
        when(parser.parse(List.of(f1))).thenReturn(List.of(chunk("sf1", "class StatusFail {}")));

        StreamingIndexingService svc = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, queue, modelProvider,
                realRepoMgmt, helper, null, sparseStore);

        IllegalStateException primary = assertThrows(IllegalStateException.class,
                () -> svc.index("repo-status-err", List.of(f1)));
        assertTrue(primary.getMessage().contains("root indexing crash"));
        assertTrue(Arrays.stream(primary.getSuppressed())
                .anyMatch(s -> s instanceof CannotAcquireLockException && s.getMessage().contains("db locked")),
                "Status update failure must be attached as suppressed exception: " + Arrays.toString(primary.getSuppressed()));
    }

    @Test
    @DisplayName("19. Out-of-order worker completion still attributes failure log to its original pass number")
    void correlatesOutOfOrderWorkerFailureToOriginalPass() throws Exception {
        Logger svcLogger = (Logger) LoggerFactory.getLogger(StreamingIndexingService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        svcLogger.addAppender(appender);
        try {
            Path f1 = tempDir.resolve("P1.java");
            Path f2 = tempDir.resolve("P2.java");
            when(parser.parse(List.of(f1))).thenReturn(List.of(chunk("p1", "class P1 {}")));
            when(parser.parse(List.of(f2))).thenReturn(List.of(chunk("p2", "class P2 {}")));

            CountDownLatch pass1Blocked = new CountDownLatch(1);
            CountDownLatch pass2Finished = new CountDownLatch(1);
            EmbeddingQueue queue = new EmbeddingQueue(new EmbeddingQueueConfig(20, 5, 1, 50, 1, 0, 10));
            BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);

            doAnswer(inv -> {
                EmbeddingBatchContext ctx = inv.getArgument(3);
                if (ctx.passNumber() == 1) {
                    pass1Blocked.countDown();
                    assertTrue(pass2Finished.await(5, TimeUnit.SECONDS));
                    throw new RuntimeException("pass1 delayed failure");
                }
                pass2Finished.countDown();
                return List.of();
            }).when(helper).embedAndStage(eq("repo-pass-attr"), anyString(), anyList(), any(EmbeddingBatchContext.class));

            RepositoryManagementService repoMgmt = mock(RepositoryManagementService.class);
            when(repoMgmt.getRepositoryVectorIds("repo-pass-attr")).thenReturn(Set.of());

            StreamingIndexingService svc = new StreamingIndexingService(
                    parser, converter, budgetValidator, summaryGenerator,
                    largeRepoConfig, chunkingConfig, queue, modelProvider,
                    repoMgmt, helper, null, sparseStore);

            assertThrows(RuntimeException.class, () -> svc.index("repo-pass-attr", List.of(f1, f2)));

            List<String> logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertTrue(logs.stream().anyMatch(m -> m.contains("[STREAMING WORKER FAILURE]") && m.contains("pass=1")
                            && m.contains("pass1 delayed failure")),
                    "Worker failure must attribute pass=1 even after pass 2 finishes first: " + logs);
            assertFalse(logs.stream().anyMatch(m -> m.contains("[STREAMING WORKER FAILURE]") && m.contains("pass=2")),
                    "Pass 2 must not be misattributed as failing: " + logs);
        } finally {
            svcLogger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("20. Post-completion sparse publish failure preserves settlement proof, rolls back dense vectors, and cleans completed IDs without UNRESOLVED_FENCED")
    void sparsePublishFailureAfterAwaitJobCompletionRollsBackAndCleansUp() throws Exception {
        EmbeddingQueue realQueue = new EmbeddingQueue(new EmbeddingQueueConfig(20, 5, 1, 10, 1, 0, 10));
        JdbcTemplate fakeJdbc = mock(JdbcTemplate.class);
        when(fakeJdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class))).thenAnswer(inv -> {
            BatchPreparedStatementSetter setter = inv.getArgument(1);
            return new int[setter.getBatchSize()];
        });
        PgVectorBulkWriter writer = new PgVectorBulkWriter(
                realQueue, fakeJdbc, new EmbeddingQueueConfig(20, 1, 1, 10, 1, 0, 10), new ObjectMapper());
        writer.start();

        try {
            RepositoryManagementService repoMgmt = mock(RepositoryManagementService.class);
            when(repoMgmt.getRepositoryVectorIds("repo-pub-fail")).thenReturn(Set.of());
            when(repoMgmt.deleteVectorsByIds(anyCollection())).thenReturn(1);

            LuceneGenerationStore failingSparse = mock(LuceneGenerationStore.class);
            LuceneGenerationStore.StagingSession session = mock(LuceneGenerationStore.StagingSession.class);
            when(session.getGenerationName()).thenReturn("gen_fail_pub");
            when(failingSparse.stageGeneration("repo-pub-fail")).thenReturn(session);
            doThrow(new java.io.IOException("disk full on publish")).when(failingSparse).publishGeneration(session);

            Path f1 = tempDir.resolve("PubFailRealQueue.java");
            when(parser.parse(List.of(f1))).thenReturn(List.of(chunk("pfrq-1", "class PubFailRealQueue {}")));

            AtomicReference<String> jobRef = new AtomicReference<>();
            BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);
            doAnswer(inv -> {
                String jobId = inv.getArgument(1);
                jobRef.set(jobId);
                List<Document> docs = inv.getArgument(2);
                EmbeddedRecord r = new EmbeddedRecord(docs.get(0).getId(), jobId, "repo-pub-fail",
                        docs.get(0).getText(), docs.get(0).getMetadata(), new float[]{0.4f}, new CompletableFuture<>());
                realQueue.submitAll(List.of(r));
                return List.of(r);
            }).when(helper).embedAndStage(eq("repo-pub-fail"), anyString(), anyList(), any(EmbeddingBatchContext.class));

            StreamingIndexingService svc = new StreamingIndexingService(
                    parser, converter, budgetValidator, summaryGenerator,
                    largeRepoConfig, chunkingConfig, realQueue, modelProvider,
                    repoMgmt, helper, null, failingSparse);

            RuntimeException ex = assertThrows(RuntimeException.class,
                    () -> svc.index("repo-pub-fail", List.of(f1)));
            assertTrue(ex.getMessage().contains("Sparse publish failed"));

            String jobId = jobRef.get();
            assertNotNull(jobId);
            verify(repoMgmt).deleteVectorsByIds(argThat(ids -> ids.size() == 1));
            verify(repoMgmt).markRepositoryInconsistent(eq("repo-pub-fail"), anyString());
            assertTrue(realQueue.getUnresolvedFencedJobIds().isEmpty(),
                    "Settled job must not be left in UNRESOLVED_FENCED: " + realQueue.getUnresolvedFencedJobIds());
            assertEquals(EmbeddingQueue.JobState.FAILED_FENCED, realQueue.getJobState(jobId));
            assertTrue(realQueue.getPersistedRecordIds(jobId).isEmpty(),
                    "completedJobPersistedIds snapshot must be cleaned up after rollback");
            assertEquals(0, realQueue.getActiveJobCount());
        } finally {
            writer.stop();
        }
    }
}
