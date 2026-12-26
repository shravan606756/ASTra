package com.shravan.jcode_intelligence.service.streaming;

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
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StreamingIndexingServiceSparseTest {

    @TempDir
    Path tempDir;

    private JavaProjectParser parser;
    private DocumentConverter converter;
    private EmbeddingBudgetValidator budgetValidator;
    private PackageSummaryGenerator summaryGenerator;
    private LargeRepoIndexingConfig largeRepoConfig;
    private ChunkingConfig chunkingConfig;
    private EmbeddingQueue embeddingQueue;
    private EmbeddingModel embeddingModel;
    private ObjectProvider<EmbeddingModel> modelProvider;
    private RepositoryManagementService repoMgmtService;
    private BatchEmbeddingHelper helper;

    private RetrievalConfig retrievalConfig;
    private LuceneGenerationStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        parser = mock(JavaProjectParser.class);
        converter = new DocumentConverter();
        budgetValidator = mock(EmbeddingBudgetValidator.class);
        summaryGenerator = mock(PackageSummaryGenerator.class);
        largeRepoConfig = new LargeRepoIndexingConfig(10, 0.25);
        chunkingConfig = mock(ChunkingConfig.class);
        when(chunkingConfig.getBatchSize()).thenReturn(5);
        when(chunkingConfig.getMaxParallelWorkers()).thenReturn(2);

        embeddingQueue = mock(EmbeddingQueue.class);
        when(embeddingQueue.getCapacity()).thenReturn(100);

        embeddingModel = mock(EmbeddingModel.class);
        modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(embeddingModel);

        repoMgmtService = mock(RepositoryManagementService.class);
        helper = mock(BatchEmbeddingHelper.class);

        PackageSummaryGenerator.Accumulator accumulator = mock(PackageSummaryGenerator.Accumulator.class);
        when(summaryGenerator.createAccumulator()).thenReturn(accumulator);
        when(accumulator.generateSummaries()).thenReturn(List.of());

        retrievalConfig = new RetrievalConfig();
        retrievalConfig.setIndexDir(tempDir.resolve("sparse-index").toString());
        store = new LuceneGenerationStore(retrievalConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retrievalConfig));
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    @Test
    @DisplayName("Stages slices and package summaries before dispatch and publishes after persistence wait")
    void testStreamingSparseStagedBeforeDispatchAndPublishedAfterWait() throws Exception {
        String repoId = "streaming-repo";
        Path file1 = tempDir.resolve("File1.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c1");
        c1.setElementName("UserService");
        c1.setContent("public class UserService {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));

        CodeChunk pkgChunk = new CodeChunk();
        pkgChunk.setId("pkg-1");
        pkgChunk.setElementName("com.example");
        pkgChunk.setContent("package com.example;");

        PackageSummaryGenerator.Accumulator accumulator = mock(PackageSummaryGenerator.Accumulator.class);
        when(summaryGenerator.createAccumulator()).thenReturn(accumulator);
        when(accumulator.generateSummaries()).thenReturn(List.of(pkgChunk));

        LuceneGenerationStore spyStore = spy(store);

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, spyStore
        );

        int count = service.index(repoId, List.of(file1));
        assertEquals(2, count, "Should submit 1 file chunk + 1 package summary chunk");

        InOrder inOrder = inOrder(spyStore, embeddingQueue);
        inOrder.verify(spyStore).stageGeneration(eq(repoId));
        inOrder.verify(embeddingQueue).completeJob(anyString());
        inOrder.verify(embeddingQueue).awaitJobCompletion(anyString(), any(Duration.class));
        inOrder.verify(spyStore).publishGeneration(any(LuceneGenerationStore.StagingSession.class));

        assertTrue(spyStore.hasIndex(repoId));
        assertEquals(2, spyStore.getDocumentCount(repoId));

        List<Document> searchResults = spyStore.search(repoId, "UserService", 5);
        assertFalse(searchResults.isEmpty());
        assertEquals("UserService", searchResults.get(0).getMetadata().get("elementName"));
    }

    @Test
    @DisplayName("Discards staging session when persistence wait fails")
    void testStreamingFailureDiscardsSparseSession() throws Exception {
        String repoId = "streaming-fail";
        Path file1 = tempDir.resolve("File1.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c1");
        c1.setContent("public class FailService {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        doThrow(new RuntimeException("Persistence timeout")).when(embeddingQueue).awaitJobCompletion(anyString(), any());

        LuceneGenerationStore spyStore = spy(store);

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, spyStore
        );

        assertThrows(RuntimeException.class, () -> service.index(repoId, List.of(file1)));

        verify(spyStore).stageGeneration(eq(repoId));
        verify(spyStore).discardGeneration(any(LuceneGenerationStore.StagingSession.class));
        verify(spyStore, never()).publishGeneration(any());
        assertFalse(spyStore.hasIndex(repoId));
    }

    @Test
    @DisplayName("Demonstrates stale-row asymmetry: new sparse run cleans up obsolete chunks")
    void testStaleRowAsymmetry() throws Exception {
        String repoId = "asymmetry-repo";

        // Initial run with 2 files
        Path fileA = tempDir.resolve("A.java");
        Path fileB = tempDir.resolve("B.java");

        CodeChunk chunkA = new CodeChunk();
        chunkA.setId("c-a");
        chunkA.setElementName("CustomerProfile");
        chunkA.setContent("public class CustomerProfile {}");

        CodeChunk chunkB = new CodeChunk();
        chunkB.setId("c-b");
        chunkB.setElementName("InvoiceLedger");
        chunkB.setContent("public class InvoiceLedger {}");

        when(parser.parse(List.of(fileA))).thenReturn(List.of(chunkA));
        when(parser.parse(List.of(fileB))).thenReturn(List.of(chunkB));

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, store
        );

        service.index(repoId, List.of(fileA, fileB));
        assertEquals(2, store.getDocumentCount(repoId));

        // Re-run with file B deleted (only file A indexed)
        service.index(repoId, List.of(fileA));

        // Sparse index atomically replaces generation: InvoiceLedger is immediately gone!
        assertEquals(1, store.getDocumentCount(repoId));
        assertTrue(store.search(repoId, "InvoiceLedger", 5).isEmpty(),
                "Sparse generation must exclude deleted file B without requiring manual delete");
        assertFalse(store.search(repoId, "CustomerProfile", 5).isEmpty());
    }

    @Test
    @DisplayName("Optionality: succeeds without sparse store when luceneGenerationStore is null")
    void testOptionalSparseStoreInStreaming() throws Exception {
        String repoId = "no-sparse-streaming";
        Path file1 = tempDir.resolve("File1.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c1");
        c1.setContent("public class Simple {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, null // null sparse store
        );

        int count = service.index(repoId, List.of(file1));
        assertEquals(1, count);
        verify(embeddingQueue).completeJob(anyString());
    }

    @Test
    @DisplayName("Streaming failure deletes only job-scoped vector IDs and preserves pre-existing repository vectors")
    void testStreamingFailureRollsBackOnlyJobStagedVectors() {
        String repoId = "fail-scoped-repo";
        Path file1 = tempDir.resolve("FailFile.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-fail-1");
        c1.setContent("public class FailTest {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        doThrow(new RuntimeException("Embedding model crashed")).when(helper)
                .embedAndStage(anyString(), anyString(), anyList(), any(EmbeddingBatchContext.class));
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("persisted-id-1"));

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, store
        );

        assertThrows(RuntimeException.class, () -> service.index(repoId, List.of(file1)));

        // Job-scoped rollback was called with persisted IDs
        verify(repoMgmtService).deleteVectorsByIds(eq(Set.of("persisted-id-1")));
        // CRITICAL: deleteRepositoryVectors must NEVER be called to preserve pre-existing vectors
        verify(repoMgmtService, never()).deleteRepositoryVectors(anyString());
        // Repository marked inconsistent
        verify(repoMgmtService).markRepositoryInconsistent(eq(repoId), anyString());
    }

    @Test
    @DisplayName("Sparse publish failure in streaming deletes only job-scoped vector IDs and preserves pre-existing vectors")
    void testStreamingSparsePublishFailureRollsBackOnlyJobStagedVectors() throws Exception {
        String repoId = "sparse-fail-scoped-repo";
        Path file1 = tempDir.resolve("SparseFailFile.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-sparse-fail-1");
        c1.setContent("public class SparseFailTest {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("persisted-id-2"));

        LuceneGenerationStore spyStore = spy(store);
        doThrow(new RuntimeException("Lucene disk write failed")).when(spyStore).publishGeneration(any());

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, spyStore
        );

        assertThrows(RuntimeException.class, () -> service.index(repoId, List.of(file1)));

        // Job-scoped rollback was called with persisted IDs
        verify(repoMgmtService).deleteVectorsByIds(eq(Set.of("persisted-id-2")));
        // CRITICAL: deleteRepositoryVectors must NEVER be called
        verify(repoMgmtService, never()).deleteRepositoryVectors(anyString());
        // Repository marked inconsistent
        verify(repoMgmtService).markRepositoryInconsistent(eq(repoId), contains("Sparse publish failed"));
    }

    @Test
    @DisplayName("Streaming re-indexing failure strictly preserves pre-existing dense vectors from previous successful run")
    void testStreamingFailurePreservesPreExistingVectorsOnReindex() {
        String repoId = "reindex-repo";
        Path file1 = tempDir.resolve("ReindexFile.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-reindex-1");
        c1.setContent("public class ReindexTest {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        // Repository already had pre-existing vectors from previous run -> uses staged vector writes
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Set.of("old-vec-1", "old-vec-2"));
        when(repoMgmtService.supportsStagedVectorPromotion()).thenReturn(true);
        // Current job re-persisted old-vec-1
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("old-vec-1"));
        doThrow(new RuntimeException("Embedding worker failed")).when(helper)
                .embedAndStage(anyString(), anyString(), anyList(), any(EmbeddingBatchContext.class));

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, store
        );

        assertThrows(RuntimeException.class, () -> service.index(repoId, List.of(file1)));

        // Pre-existing vectors must NOT be deleted; only staged G2 vectors are discarded
        verify(repoMgmtService, never()).deleteVectorsByIds(any());
        verify(repoMgmtService, never()).deleteRepositoryVectors(anyString());
        verify(repoMgmtService).discardStagedVectors(eq(repoId), anyString());
        // Repository marked inconsistent
        verify(repoMgmtService).markRepositoryInconsistent(eq(repoId), anyString());
    }

    @Test
    @DisplayName("Streaming re-indexing success safely cleans up obsolete vectors from previous runs while preserving re-persisted vectors")
    void testStreamingReindexSuccessCleansUpObsoleteVectors() throws Exception {
        String repoId = "reindex-success-repo";
        Path file1 = tempDir.resolve("ReindexSuccessFile.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-reindex-success-1");
        c1.setRepositoryId(repoId);
        c1.setContent("public class ReindexSuccessTest {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        String retainedTargetId = DocumentIdGenerator.generateDeterministicId(c1);
        // Repository had 2 vectors previously: old-obsolete-vec and retainedTargetId
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Set.of("old-obsolete-vec", retainedTargetId));
        when(repoMgmtService.supportsStagedVectorPromotion()).thenReturn(true);
        // Current job persisted staged ID(s)
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("staged-1"));

        LuceneGenerationStore spyStore = spy(store);

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, spyStore
        );

        int count = service.index(repoId, List.of(file1));
        assertTrue(count > 0);

        // Verification: obsolete vector from previous run must be deleted
        verify(repoMgmtService).deleteVectorsByIds(eq(Set.of("old-obsolete-vec")));
        // Retained vector and newly persisted vector must NOT be deleted
        verify(repoMgmtService, never()).deleteRepositoryVectors(anyString());
        // Repository must NOT be marked inconsistent on success
        verify(repoMgmtService, never()).markRepositoryInconsistent(eq(repoId), anyString());
        // Queue tracking state must be cleaned up on success
        verify(embeddingQueue).cleanupJob(anyString());
    }

    @Test
    @DisplayName("Streaming re-indexing with real queue completion lifecycle preserves re-upserted vectors and removes obsolete vectors")
    void testStreamingReindexRealQueueLifecyclePreservesReUpsertedVectors() throws Exception {
        String repoId = "real-queue-repo";
        Path file1 = tempDir.resolve("RealLifecycleFile.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("retained-chunk-id");
        c1.setRepositoryId(repoId);
        c1.setContent("public class RealLifecycleTest {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));

        // Repository had 2 pre-existing vectors: "old-obsolete-id" and the deterministic ID for c1
        String retainedDocId = DocumentIdGenerator.generateDeterministicId(c1);
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Set.of("old-obsolete-id", retainedDocId));
        when(repoMgmtService.supportsStagedVectorPromotion()).thenReturn(true);

        // Use a real EmbeddingQueue instance to verify actual completion lifecycle
        EmbeddingQueue realQueue = new EmbeddingQueue(new EmbeddingQueueConfig(200, 50, 10, 150, 2, 3, 50));
        java.util.concurrent.atomic.AtomicReference<String> capturedJobId = new java.util.concurrent.atomic.AtomicReference<>();

        // When helper.embedAndStage is invoked by the streaming pipeline, simulate real staging & persistence in realQueue
        doAnswer(invocation -> {
            String invocationJobId = invocation.getArgument(1);
            capturedJobId.set(invocationJobId);
            List<Document> subBatch = invocation.getArgument(2);
            for (Document doc : subBatch) {
                EmbeddedRecord record = new EmbeddedRecord(
                        doc.getId(), invocationJobId, repoId, doc.getText(),
                        doc.getMetadata(), new float[]{0.1f}, new CompletableFuture<>()
                );
                realQueue.submit(record);
                realQueue.recordPersisted(record);
            }
            return null;
        }).when(helper).embedAndStage(eq(repoId), anyString(), anyList(), any(EmbeddingBatchContext.class));

        LuceneGenerationStore spyStore = spy(store);

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, realQueue, modelProvider,
                repoMgmtService, helper, null, spyStore
        );

        int count = service.index(repoId, List.of(file1));
        assertTrue(count > 0);

        // Verification: only old-obsolete-id must be deleted; retainedDocId was re-persisted so it must NOT be deleted
        verify(repoMgmtService).deleteVectorsByIds(eq(Set.of("old-obsolete-id")));
        verify(repoMgmtService, never()).deleteVectorsByIds(argThat(set -> set.contains(retainedDocId)));
        verify(repoMgmtService, never()).deleteRepositoryVectors(anyString());
        verify(repoMgmtService, never()).markRepositoryInconsistent(eq(repoId), anyString());

        // Tracking state should be cleaned up after successful completion
        assertNotNull(capturedJobId.get());
        assertTrue(realQueue.getPersistedRecordIds(capturedJobId.get()).isEmpty());
        assertEquals(0, realQueue.getActiveJobCount());
    }

    @Test
    @DisplayName("Settlement timeout defers/skips vector deletion while in-flight writers may still commit")
    void testStreamingFailureSkipsDeleteWhenSettlementTimesOut() throws Exception {
        String repoId = "settle-timeout-repo";
        Path file1 = tempDir.resolve("TimeoutFile.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-timeout-1");
        c1.setContent("public class TimeoutTest {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        doThrow(new RuntimeException("Worker failed")).when(helper)
                .embedAndStage(anyString(), anyString(), anyList(), any(EmbeddingBatchContext.class));
        // Settlement wait times out
        doThrow(new TimeoutException("In-flight records did not settle")).when(embeddingQueue).awaitJobSettled(anyString(), any());
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("p-1"));

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, store
        );

        assertThrows(RuntimeException.class, () -> service.index(repoId, List.of(file1)));

        // Because settlement timed out, vector deletion must be skipped to avoid race with in-flight writers
        verify(repoMgmtService, never()).deleteVectorsByIds(any());
        verify(repoMgmtService, never()).deleteRepositoryVectors(anyString());
        verify(repoMgmtService).markRepositoryInconsistent(eq(repoId), anyString());
    }

    @Test
    @DisplayName("Failed existing-vector lookup propagates error, skips dense rollback, and disposes staging session and queue resources")
    void testFailedExistingVectorLookupDisposesResourcesAndPreservesVectors() throws Exception {
        String repoId = "lookup-fail-repo";
        Path file1 = tempDir.resolve("LookupFailFile.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-lookup-fail-1");
        c1.setContent("public class LookupFailTest {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));

        // Simulate database lookup failure
        doThrow(new org.springframework.dao.CannotAcquireLockException("Database connection timeout"))
                .when(repoMgmtService).getRepositoryVectorIds(eq(repoId));

        LuceneGenerationStore spyStore = spy(store);

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, spyStore
        );

        org.springframework.dao.CannotAcquireLockException thrown = assertThrows(
                org.springframework.dao.CannotAcquireLockException.class,
                () -> service.index(repoId, List.of(file1)),
                "Lookup failure must be propagated out of streaming index pipeline"
        );
        assertTrue(thrown.getMessage().contains("Database connection timeout"));

        // Staging session must be discarded and never published
        verify(spyStore).stageGeneration(eq(repoId));
        verify(spyStore).discardGeneration(any(LuceneGenerationStore.StagingSession.class));
        verify(spyStore, never()).publishGeneration(any());

        // Queue resources must be failed and cleaned up
        verify(embeddingQueue).failJob(anyString(), any());
        verify(embeddingQueue).cleanupJob(anyString());

        // Writers must never have been dispatched
        verify(helper, never()).embedAndStage(anyString(), anyString(), anyList(), any(EmbeddingBatchContext.class));

        // Dense vectors must NEVER be rolled back / deleted
        verify(repoMgmtService, never()).deleteVectorsByIds(any());
        verify(repoMgmtService, never()).deleteRepositoryVectors(anyString());
        // Since lookup failed before writes occurred, repository must not be marked inconsistent
        verify(repoMgmtService, never()).markRepositoryInconsistent(eq(repoId), anyString());
    }

    @Test
    @DisplayName("Reindexing across unchanged, edited, deleted and renamed files publishes exact sparse snapshot and cleans obsolete dense vectors while retaining unchanged rows")
    void testReindexUnchangedEditedDeletedRenamedFilesLifecycle() throws Exception {
        String repoId = "reindex-parity-repo";

        CodeChunk chunkUnchanged = new CodeChunk();
        chunkUnchanged.setId("c-unchanged");
        chunkUnchanged.setRepositoryId(repoId);
        chunkUnchanged.setContent("public class Unchanged {}");

        CodeChunk chunkEdited = new CodeChunk();
        chunkEdited.setId("c-edited");
        chunkEdited.setRepositoryId(repoId);
        chunkEdited.setContent("public class Edited { void v2() {} }");

        CodeChunk chunkRenamed = new CodeChunk();
        chunkRenamed.setId("c-renamed");
        chunkRenamed.setRepositoryId(repoId);
        chunkRenamed.setContent("public class Renamed {}");

        // Initial pre-existing dense vector IDs representing:
        // - idUnchanged: file remains unchanged (matches deterministic ID of chunkUnchanged)
        // - idEditedV1: file was edited in this revision
        // - idDeleted: file was removed from the repo
        // - idOldNamed: file was renamed to NewName.java
        String idUnchanged = DocumentIdGenerator.generateDeterministicId(chunkUnchanged);
        String idEditedV1 = "id-edited-v1";
        String idDeleted = "id-deleted";
        String idOldNamed = "id-old-named";
        Set<String> preExistingIds = Set.of(idUnchanged, idEditedV1, idDeleted, idOldNamed);

        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(preExistingIds);
        when(repoMgmtService.supportsStagedVectorPromotion()).thenReturn(true);

        // Files in the new revision: Unchanged.java, Edited.java, Renamed.java
        Path fileUnchanged = tempDir.resolve("Unchanged.java");
        Path fileEdited = tempDir.resolve("Edited.java");
        Path fileRenamed = tempDir.resolve("Renamed.java");

        when(parser.parse(List.of(fileUnchanged))).thenReturn(List.of(chunkUnchanged));
        when(parser.parse(List.of(fileEdited))).thenReturn(List.of(chunkEdited));
        when(parser.parse(List.of(fileRenamed))).thenReturn(List.of(chunkRenamed));

        // When helper is called, it simulates queue staging
        String idEditedV2 = "id-edited-v2";
        String idRenamedNew = "id-renamed-new";
        Set<String> newPersistedIds = Set.of(idUnchanged, idEditedV2, idRenamedNew);

        when(embeddingQueue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(newPersistedIds);
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(newPersistedIds);

        LuceneGenerationStore spyStore = spy(store);

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, spyStore
        );

        int submittedDocs = service.index(repoId, List.of(fileUnchanged, fileEdited, fileRenamed), "commit-v2");

        // Verify:
        // 1. Exactly 3 documents were submitted
        assertEquals(3, submittedDocs);

        // 2. Sparse generation was published (exact snapshot of the 3 new files)
        verify(spyStore).publishGeneration(any(LuceneGenerationStore.StagingSession.class));
        assertTrue(spyStore.isGenerationReady(repoId));

        // 3. Post-success cleanup deleted obsolete vector IDs:
        // obsolete = preExisting - newPersisted = {idEditedV1, idDeleted, idOldNamed}
        // idUnchanged was in newPersisted, so it was retained!
        Set<String> expectedObsolete = Set.of(idEditedV1, idDeleted, idOldNamed);
        verify(repoMgmtService).deleteVectorsByIds(argThat(ids ->
                ids.size() == 3 && ids.containsAll(expectedObsolete) && !ids.contains(idUnchanged)));
    }

    @Test
    @DisplayName("Publication failure after streaming persistence discards sparse session and reports store divergence")
    void testPublicationFailureAfterPersistenceDiscardsSparseAndReportsDivergence() throws Exception {
        String repoId = "pub-fail-repo";
        Path file1 = tempDir.resolve("PubFail.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-pub-fail");
        c1.setContent("public class PubFail {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Collections.emptySet());
        when(embeddingQueue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(Set.of("p-pub-1"));
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("p-pub-1"));

        LuceneGenerationStore failingStore = mock(LuceneGenerationStore.class);
        LuceneGenerationStore.StagingSession mockSession = mock(LuceneGenerationStore.StagingSession.class);
        when(mockSession.getGenerationName()).thenReturn("gen-pub-fail");
        when(failingStore.stageGeneration(eq(repoId))).thenReturn(mockSession);
        when(failingStore.stageGeneration(eq(repoId), any())).thenReturn(mockSession);
        doThrow(new IOException("Disk I/O error atomic pointer swap failed")).when(failingStore).publishGeneration(mockSession);

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, failingStore
        );

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> service.index(repoId, List.of(file1)));
        assertTrue(thrown.getMessage().contains("Sparse publish failed after streaming persistence"));

        // Verify uncommitted sparse session was discarded
        verify(failingStore).discardGeneration(mockSession);
    }

    @Test
    @DisplayName("Non-staged streaming reindex on existing repository fails fast before dispatching writes or overwriting live vectors")
    void testNonStagedReindexFailsFastWithoutMutatingLiveVectors() throws Exception {
        String repoId = "reindex-fail-nonstaged-repo";
        Path file1 = tempDir.resolve("FailNonStagedFile.java");

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-nonstaged-1");
        c1.setContent("public class FailNonStagedTest {}");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));

        LuceneGenerationStore spyStore = spy(store);
        doReturn(java.util.Optional.of("gen_100000_prioractive")).when(spyStore).getCurrentGeneration(eq(repoId));

        // Repository has pre-existing live vectors, but staged vector promotion is NOT supported
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Set.of("retained-vec-id"));
        when(repoMgmtService.supportsStagedVectorPromotion()).thenReturn(false);

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, spyStore
        );

        IllegalStateException thrown = assertThrows(
                IllegalStateException.class,
                () -> service.index(repoId, List.of(file1)));
        assertTrue(thrown.getMessage().contains("requires staged vector writes and promotion support"));

        // Zero workers dispatched, zero live vectors touched, zero retag fallback
        verify(helper, never()).embedAndStage(anyString(), anyString(), anyList());
        verify(helper, never()).embedAndStage(anyString(), anyString(), anyList(), any(EmbeddingBatchContext.class));
        verify(repoMgmtService, never()).deleteVectorsByIds(any());
        verify(repoMgmtService, never()).retagVectorGeneration(any(), any());
        verify(repoMgmtService, never()).markRepositoryInconsistent(anyString(), anyString());
        verify(spyStore, never()).publishGeneration(any());
    }

    @Test
    @DisplayName("Staged dense writes isolate G2 rows from live G1 payloads on sparse publish failure and promote/prune on success")
    void testStagedDenseWritesIsolateG1OnFailureAndPromoteOnSuccess() throws Exception {
        String repoId = "staged-g2-repo";
        Path fileKeep = tempDir.resolve("Keep.java");
        java.nio.file.Files.writeString(fileKeep, "public class Keep {}", java.nio.charset.StandardCharsets.UTF_8);

        CodeChunk cKeep = new CodeChunk();
        cKeep.setId("c-keep");
        cKeep.setRepositoryId(repoId);
        cKeep.setContent("public class Keep {}");
        when(parser.parse(List.of(fileKeep))).thenReturn(List.of(cKeep));

        String keepId = DocumentIdGenerator.generateDeterministicId(cKeep);
        String obsoleteId = "22222222-2222-2222-2222-222222222222";
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Set.of(keepId, obsoleteId));
        when(repoMgmtService.supportsStagedVectorPromotion()).thenReturn(true);

        // 1. Failure during publishGeneration -> staged writes carry staging metadata/IDs, discardStagedVectors runs, G1 untouched!
        LuceneGenerationStore failingStore = mock(LuceneGenerationStore.class);
        LuceneGenerationStore.StagingSession failSession = mock(LuceneGenerationStore.StagingSession.class);
        when(failSession.getGenerationName()).thenReturn("gen_fail_2");
        when(failingStore.stageGeneration(eq(repoId))).thenReturn(failSession);
        doThrow(new IOException("publish fail")).when(failingStore).publishGeneration(failSession);

        List<Document> capturedBatches = new java.util.ArrayList<>();
        doAnswer(inv -> {
            List<Document> docs = inv.getArgument(2);
            capturedBatches.addAll(docs);
            return null;
        }).when(helper).embedAndStage(eq(repoId), anyString(), anyList(), any(EmbeddingBatchContext.class));

        StreamingIndexingService failingSvc = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, failingStore);
        RuntimeException discardFailure = new RuntimeException("discard failed");
        doThrow(discardFailure).when(repoMgmtService).discardStagedVectors(repoId, "gen_fail_2");
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> failingSvc.index(repoId, List.of(fileKeep)));
        assertTrue(failure.getMessage().contains("publish fail"));
        assertTrue(java.util.Arrays.asList(failure.getSuppressed()).contains(discardFailure));
        verify(repoMgmtService).markRepositoryInconsistent(eq(repoId), anyString());
        verify(embeddingQueue).markJobUnresolvedFenced(anyString());
        verify(embeddingQueue, never()).cleanupJob(anyString());

        assertEquals(1, capturedBatches.size());
        Document stagedDoc = capturedBatches.get(0);
        assertNotEquals(keepId, stagedDoc.getId(), "Staged G2 write must not overwrite live G1 vector ID before commit");
        assertNull(stagedDoc.getMetadata().get("repositoryId"), "Staged row must omit live repositoryId until promotion");
        assertEquals(repoId, stagedDoc.getMetadata().get("_stagedRepoId"));
        assertEquals("gen_fail_2", stagedDoc.getMetadata().get("_stagedGenerationId"));
        assertEquals(keepId, stagedDoc.getMetadata().get("_stagedTargetId"));

        verify(repoMgmtService, never()).promoteStagedVectors(anyString(), anyString());
        verify(repoMgmtService).discardStagedVectors(repoId, "gen_fail_2");
        verify(repoMgmtService, never()).deleteVectorsByIds(any());

        // 2. Success -> promoteStagedVectors runs after publishGeneration and removes only obsolete G1 rows
        clearInvocations(repoMgmtService);
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Set.of(keepId, obsoleteId));
        when(repoMgmtService.supportsStagedVectorPromotion()).thenReturn(true);

        StreamingIndexingService okSvc = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, store);
        int submitted = okSvc.index(repoId, List.of(fileKeep));
        assertEquals(1, submitted);

        InOrder promotionOrder = inOrder(repoMgmtService);
        promotionOrder.verify(repoMgmtService).markStagedVectorPromotionPending(eq(repoId), anyString());
        promotionOrder.verify(repoMgmtService).promoteStagedVectors(eq(repoId), anyString());
        verify(repoMgmtService).deleteVectorsByIds(eq(Set.of(obsoleteId)));
        verify(repoMgmtService, never()).deleteVectorsByIds(argThat(s -> s.contains(keepId)));
    }

    @Test
    @DisplayName("Closed-admission registerJob failure discards staged graph and sparse sessions cleanly")
    void testClosedAdmissionRegisterJobFailureDiscardsGraphAndSparseSessions() throws Exception {
        String repoId = "closed-admission-repo";
        Path file1 = tempDir.resolve("ClosedAdmission.java");
        java.nio.file.Files.writeString(file1, "public class ClosedAdmission {}");

        LuceneGenerationStore spyStore = spy(store);
        com.shravan.jcode_intelligence.graph.CodeGraphService mockGraphService =
                mock(com.shravan.jcode_intelligence.graph.CodeGraphService.class);
        com.shravan.jcode_intelligence.graph.CodeGraphService.StreamingGraphSession graphSession =
                mock(com.shravan.jcode_intelligence.graph.CodeGraphService.StreamingGraphSession.class);
        when(mockGraphService.startStreamingSession(eq(repoId), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(graphSession);

        doThrow(new IllegalStateException("Cannot register job; embedding queue admission is closed"))
                .when(embeddingQueue).registerJob(anyString(), eq(repoId), anyInt(), anyInt(), anyInt());

        StreamingIndexingService service = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGenerator,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, spyStore, null, null, mockGraphService
        );

        IllegalStateException thrown = assertThrows(
                IllegalStateException.class,
                () -> service.index(repoId, java.util.List.of(file1)));
        assertTrue(thrown.getMessage().contains("admission is closed"));

        verify(mockGraphService, never()).startStreamingSession(any(), any(), any(), any(), any(), any(), any());
        verify(mockGraphService, never()).completeStreamingPublication(any());
        verify(spyStore).discardGeneration(any(LuceneGenerationStore.StagingSession.class));
        verify(embeddingQueue, never()).failJob(anyString(), any());
        verify(embeddingQueue).cleanupJob(anyString());
    }

    @Test
    @DisplayName("Streaming Stage 1 skips graph/call-sites and StructuralEnrichmentService aligns Lucene, CallSite, and Graph with zero stage dirs")
    void testStreamingGenerationLockstepAlignsSparseCallSiteAndGraph() throws Exception {
        String repoId = "lockstep-ok-repo";
        Path srcDir = tempDir.resolve("repo-src/com/example");
        java.nio.file.Files.createDirectories(srcDir);
        Path file1 = srcDir.resolve("LockstepService.java");
        java.nio.file.Files.writeString(file1, """
                package com.example;
                public class LockstepService {
                    public void run() { helper(); }
                    private void helper() {}
                }
                """);

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-lockstep-1");
        c1.setFilePath("com/example/LockstepService.java");
        c1.setClassName("LockstepService");
        c1.setMethodName("run");
        c1.setType("METHOD");
        c1.setContent("public void run() { helper(); }");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        when(parser.parse(any(Path.class), eq(List.of(file1)))).thenReturn(List.of(c1));
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Collections.emptySet());
        when(embeddingQueue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(Set.of("p-lockstep-1"));
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("p-lockstep-1"));

        Path callSiteDir = tempDir.resolve("call-sites");
        com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore callSiteStore =
                new com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore(callSiteDir, store);
        com.shravan.jcode_intelligence.parser.CallSiteExtractor callSiteExtractor =
                new com.shravan.jcode_intelligence.parser.CallSiteExtractor();

        com.shravan.jcode_intelligence.graph.CodeGraphService mockGraphService =
                mock(com.shravan.jcode_intelligence.graph.CodeGraphService.class);
        com.shravan.jcode_intelligence.graph.CodeGraphService.Stage2GraphSession graphSession =
                mock(com.shravan.jcode_intelligence.graph.CodeGraphService.Stage2GraphSession.class);
        when(graphSession.getGenerationId()).thenReturn("g-lockstep-1");
        when(graphSession.isCoherentSoFar()).thenReturn(true);
        when(graphSession.isPublished()).thenReturn(true);
        when(mockGraphService.startStage2Session(eq(repoId), anyString(), anyString(), anyString(), any()))
                .thenReturn(graphSession);

        try {
            StreamingIndexingService service = new StreamingIndexingService(
                    parser, converter, budgetValidator, summaryGenerator,
                    largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                    repoMgmtService, helper, null, store, callSiteExtractor, callSiteStore, mockGraphService
            );

            int submitted = service.index(repoId, tempDir.resolve("repo-src"), List.of(file1), "rev-lockstep-1");
            assertEquals(1, submitted);

            // Pure Stage 1 never touches CallSiteIndexStore or CodeGraphService
            String liveSparseGen = store.getCurrentGeneration(repoId).orElseThrow();
            assertEquals(com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore.IndexStatus.ENRICHMENT_REQUIRED,
                    callSiteStore.inspectRepository(repoId).status());
            verifyNoInteractions(mockGraphService);

            // Stage 2 StructuralEnrichmentService aligns CallSite and Graph to liveSparseGen
            var mockStateStore = mock(com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore.class);
            when(mockStateStore.tryMarkBuilding(anyString(), anyString())).thenReturn(true);
            when(mockStateStore.markCompleted(anyString(), anyString(), any(), any(), any(), any())).thenReturn(true);
            var mapper = new LuceneDocumentMapper();
            var hydrator = new com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator(
                    store, null, new EmbeddingQueueConfig(), mapper, new RetrievalConfig());
            var enrichmentService = new com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService(
                    new com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager(),
                    mockStateStore,
                    store,
                    hydrator,
                    callSiteExtractor,
                    callSiteStore,
                    new com.shravan.jcode_intelligence.graph.CodeGraphExtractor(),
                    mockGraphService,
                    new com.shravan.jcode_intelligence.service.impl.GitServiceImpl(),
                    new com.shravan.jcode_intelligence.parser.JavaSourceDiscovery()
            );
            var enrichResp = enrichmentService.enrichWithWorkspace(repoId, tempDir.resolve("repo-src"));
            assertEquals("READY", enrichResp.getStatus());

            com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore.IndexInspection inspection =
                    callSiteStore.inspectRepository(repoId);
            assertEquals(com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore.IndexStatus.READY, inspection.status());
            assertEquals(liveSparseGen, inspection.sparseGenerationId());
            assertTrue(inspection.recordCount() > 0);

            verify(mockGraphService).startStage2Session(
                    eq(repoId), anyString(), anyString(), eq(liveSparseGen), any());
            verify(mockGraphService).flushAndStageStage2Edges(graphSession);
            verify(mockGraphService).completeStage2Publication(graphSession);

            assertEquals(0L, countStageDirs(tempDir.resolve("sparse-index").resolve(repoId)));
            assertEquals(0L, countStageDirs(callSiteDir.resolve(repoId)));
        } finally {
            callSiteStore.close();
        }
    }

    @Test
    @DisplayName("Streaming sparse v2 failure keeps prior v1 sparse & call-site generations aligned and cleans staging dirs")
    void testStreamingFailureAfterCallSitePublishRollsBackAndCleansStagingDirs() throws Exception {
        String repoId = "lockstep-rollback-repo";
        Path srcDir = tempDir.resolve("rollback-src/com/example");
        java.nio.file.Files.createDirectories(srcDir);
        Path file1 = srcDir.resolve("RollbackService.java");
        java.nio.file.Files.writeString(file1, """
                package com.example;
                public class RollbackService {
                    public void run() { helper(); }
                    private void helper() {}
                }
                """);

        CodeChunk c1 = new CodeChunk();
        c1.setId("c-rollback-1");
        c1.setFilePath("com/example/RollbackService.java");
        c1.setClassName("RollbackService");
        c1.setMethodName("run");
        c1.setType("METHOD");
        c1.setContent("public void run() { helper(); }");

        when(parser.parse(List.of(file1))).thenReturn(List.of(c1));
        when(parser.parse(any(Path.class), eq(List.of(file1)))).thenReturn(List.of(c1));
        when(repoMgmtService.getRepositoryVectorIds(eq(repoId))).thenReturn(Collections.emptySet());
        when(embeddingQueue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(Set.of("p-rb-1"));
        when(embeddingQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of("p-rb-1"));

        Path callSiteDir = tempDir.resolve("call-sites-rb");
        LuceneGenerationStore spyStore = spy(store);
        com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore callSiteStore =
                new com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore(callSiteDir, spyStore);
        com.shravan.jcode_intelligence.parser.CallSiteExtractor callSiteExtractor =
                new com.shravan.jcode_intelligence.parser.CallSiteExtractor();

        com.shravan.jcode_intelligence.graph.CodeGraphService mockGraphService =
                mock(com.shravan.jcode_intelligence.graph.CodeGraphService.class);
        com.shravan.jcode_intelligence.graph.CodeGraphService.Stage2GraphSession v1Graph =
                mock(com.shravan.jcode_intelligence.graph.CodeGraphService.Stage2GraphSession.class);
        when(v1Graph.getGenerationId()).thenReturn("g-rb-1");
        when(v1Graph.isPublished()).thenReturn(true);
        when(mockGraphService.startStage2Session(eq(repoId), anyString(), anyString(), anyString(), any()))
                .thenReturn(v1Graph);

        try {
            StreamingIndexingService service = new StreamingIndexingService(
                    parser, converter, budgetValidator, summaryGenerator,
                    largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                    repoMgmtService, helper, null, spyStore, callSiteExtractor, callSiteStore, mockGraphService
            );

            // Stage 1 v1 + Stage 2 v1 succeed cleanly
            service.index(repoId, tempDir.resolve("rollback-src"), List.of(file1), "rev-1");
            var mockStateStore = mock(com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore.class);
            when(mockStateStore.tryMarkBuilding(anyString(), anyString())).thenReturn(true);
            when(mockStateStore.markCompleted(anyString(), anyString(), any(), any(), any(), any())).thenReturn(true);
            var mapper = new LuceneDocumentMapper();
            var hydrator = new com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator(
                    spyStore, null, new EmbeddingQueueConfig(), mapper, new RetrievalConfig());
            var enrichmentService = new com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService(
                    new com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager(),
                    mockStateStore,
                    spyStore,
                    hydrator,
                    callSiteExtractor,
                    callSiteStore,
                    new com.shravan.jcode_intelligence.graph.CodeGraphExtractor(),
                    mockGraphService,
                    new com.shravan.jcode_intelligence.service.impl.GitServiceImpl(),
                    new com.shravan.jcode_intelligence.parser.JavaSourceDiscovery()
            );
            assertEquals("READY", enrichmentService.enrichWithWorkspace(repoId, tempDir.resolve("rollback-src")).getStatus());
            String v1SparseGen = spyStore.getCurrentGeneration(repoId).orElseThrow();
            String v1CallSiteGen = callSiteStore.inspectRepository(repoId).generationId();
            assertEquals(v1SparseGen, callSiteStore.inspectRepository(repoId).sparseGenerationId());

            // Stage 1 v2 fails when LuceneGenerationStore attempts to publish
            doThrow(new IOException("Simulated sparse publish disk error"))
                    .when(spyStore).publishGeneration(any(LuceneGenerationStore.StagingSession.class));

            RuntimeException thrown = assertThrows(
                    RuntimeException.class,
                    () -> service.index(repoId, tempDir.resolve("rollback-src"), List.of(file1), "rev-2"));
            assertTrue(thrown.getMessage().contains("Sparse publish failed"));

            // Prior aligned v1 generation must remain active in both stores
            assertEquals(v1SparseGen, spyStore.getCurrentGeneration(repoId).orElseThrow());
            com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore.IndexInspection inspection =
                    callSiteStore.inspectRepository(repoId);
            assertEquals(com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore.IndexStatus.READY, inspection.status());
            assertEquals(v1CallSiteGen, inspection.generationId());
            assertEquals(v1SparseGen, inspection.sparseGenerationId());

            assertEquals(0L, countStageDirs(tempDir.resolve("sparse-index").resolve(repoId)));
            assertEquals(0L, countStageDirs(callSiteDir.resolve(repoId)));
        } finally {
            callSiteStore.close();
        }
    }

    private static long countStageDirs(Path repoDir) throws IOException {
        if (!java.nio.file.Files.isDirectory(repoDir)) {
            return 0L;
        }
        try (var stream = java.nio.file.Files.list(repoDir)) {
            return stream.filter(p -> p.getFileName().toString().startsWith("stage-")).count();
        }
    }
}
