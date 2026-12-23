package com.shravan.jcode_intelligence.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shravan.jcode_intelligence.model.EmbeddedRecord;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class BatchEmbeddingHelperTest {

    private EmbeddingQueue mockQueue;
    private EmbeddingModel mockModel;
    private BatchEmbeddingHelper helper;

    @BeforeEach
    void setUp() {
        mockQueue = mock(EmbeddingQueue.class);
        mockModel = mock(EmbeddingModel.class);
        helper = new BatchEmbeddingHelper(mockQueue, mockModel);
    }

    @Test
    @DisplayName("Constructor requires non-null dependencies")
    void testConstructorValidation() {
        assertThrows(NullPointerException.class, () -> new BatchEmbeddingHelper(null, mockModel));
        assertThrows(NullPointerException.class, () -> new BatchEmbeddingHelper(mockQueue, null));
    }

    @Test
    @DisplayName("embedAndStage produces deterministic IDs and stages records to queue")
    void testEmbedAndStageSuccess() throws Exception {
        String id1 = DocumentIdGenerator.generateDeterministicId("repo-1", "chunk-1", "public class A {}");
        String id2 = DocumentIdGenerator.generateDeterministicId("repo-1", "chunk-2", "public class B {}");
        Document doc1 = new Document(id1, "public class A {}", Map.of("chunkId", "chunk-1"));
        Document doc2 = new Document(id2, "public class B {}", Map.of("chunkId", "chunk-2"));
        List<Document> batch = List.of(doc1, doc2);

        float[] emb1 = new float[]{0.1f, 0.2f};
        float[] emb2 = new float[]{0.3f, 0.4f};
        when(mockModel.embed(List.of("public class A {}", "public class B {}")))
                .thenReturn(List.of(emb1, emb2));

        List<EmbeddedRecord> staged = helper.embedAndStage("repo-1", "job-1", batch);

        assertEquals(2, staged.size());

        EmbeddedRecord rec1 = staged.get(0);
        assertEquals("repo-1", rec1.repositoryId());
        assertEquals("job-1", rec1.jobId());
        assertEquals("public class A {}", rec1.content());
        assertEquals(EmbeddedRecord.generateDeterministicId("repo-1", "chunk-1", "public class A {}"), rec1.id());
        assertArrayEquals(emb1, rec1.embedding());

        EmbeddedRecord rec2 = staged.get(1);
        assertEquals("repo-1", rec2.repositoryId());
        assertEquals("job-1", rec2.jobId());
        assertEquals("public class B {}", rec2.content());
        assertEquals(EmbeddedRecord.generateDeterministicId("repo-1", "chunk-2", "public class B {}"), rec2.id());
        assertArrayEquals(emb2, rec2.embedding());

        verify(mockQueue).submitAll(staged);
    }

    @Test
    @DisplayName("Mismatched or empty embeddings throw IllegalStateException and do not stage records")
    void testMismatchedOrEmptyEmbeddingsThrows() {
        Document doc = new Document("class C {}", Map.of("chunkId", "chunk-3"));
        when(mockModel.embed(anyList())).thenReturn(List.of()); // Empty response

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                helper.embedAndStage("repo-1", "job-1", List.of(doc)));

        assertTrue(ex.getMessage().contains("returned 0 embedding(s) for 1 input text(s)"));
        verifyNoInteractions(mockQueue);
    }

    @Test
    @DisplayName("Zero-length embedding vector throws IllegalStateException and does not stage records")
    void testEmptyVectorThrows() {
        Document doc = new Document("class C {}", Map.of("chunkId", "chunk-3"));
        when(mockModel.embed(anyList())).thenReturn(List.of(new float[0])); // Zero-length vector

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                helper.embedAndStage("repo-1", "job-1", List.of(doc)));

        assertTrue(ex.getMessage().contains("empty or null vector"));
        verifyNoInteractions(mockQueue);
    }

    @Test
    @DisplayName("InterruptedException during submitAll re-interrupts and wraps in RuntimeException")
    void testInterruptedExceptionHandling() throws Exception {
        Document doc = new Document("class D {}", Map.of("chunkId", "chunk-4"));
        when(mockModel.embed(anyList())).thenReturn(List.of(new float[]{0.5f}));
        doThrow(new InterruptedException("Queue full"))
                .when(mockQueue).submitAll(anyList());

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                helper.embedAndStage("repo-1", "job-1", List.of(doc)));

        assertTrue(ex.getMessage().contains("Interrupted while staging records to embedding queue"));
        assertTrue(Thread.currentThread().isInterrupted());
        // Clean up interrupt flag
        Thread.interrupted();
    }

    @Test
    @DisplayName("Empty or null batch returns empty list without calling model")
    void testEmptyBatch() {
        assertTrue(helper.embedAndStage("repo", "job", null).isEmpty());
        assertTrue(helper.embedAndStage("repo", "job", List.of()).isEmpty());
        verifyNoInteractions(mockModel);
        verifyNoInteractions(mockQueue);
    }

    @Test
    @DisplayName("BatchEmbeddingWorker alias behaves identically")
    void testWorkerAlias() {
        BatchEmbeddingWorker worker = new BatchEmbeddingWorker(mockQueue, mockModel);
        assertSame(mockQueue, worker.getEmbeddingQueue());
        assertSame(mockModel, worker.getEmbeddingModel());
    }

    @Test
    @DisplayName("Progressive retry recovers from transient Windows socket buffer/bind error")
    void testTransientSocketErrorRetrySuccess() throws Exception {
        BatchEmbeddingHelper retryHelper = new BatchEmbeddingHelper(mockQueue, mockModel, 3, 50L);
        Document doc = new Document("class RetryTest {}", Map.of("chunkId", "chunk-r"));

        String socketErrorMsg = "HTTP 400 - {\"error\":\"Post \\\"http://127.0.0.1:59038/tokenize\\\": dial tcp 127.0.0.1:59038: bind: An operation on a socket could not be performed because the system lacked sufficient buffer space or because a queue was full.\"}";
        float[] validEmb = new float[]{0.1f, 0.2f};

        when(mockModel.embed(anyList()))
                .thenThrow(new RuntimeException(socketErrorMsg))
                .thenReturn(List.of(validEmb));

        List<EmbeddedRecord> staged = retryHelper.embedAndStage("repo-retry", "job-retry", List.of(doc));

        assertEquals(1, staged.size());
        assertArrayEquals(validEmb, staged.get(0).embedding());
        verify(mockModel, times(2)).embed(anyList());
        verify(mockQueue, times(1)).submitAll(anyList());
    }

    @Test
    @DisplayName("Non-transient error fails immediately without retrying")
    void testNonTransientErrorFailsImmediately() {
        BatchEmbeddingHelper retryHelper = new BatchEmbeddingHelper(mockQueue, mockModel, 3, 50L);
        Document doc = new Document("class Bad {}", Map.of("chunkId", "chunk-bad"));

        when(mockModel.embed(anyList()))
                .thenThrow(new IllegalArgumentException("Invalid input token length"));

        assertThrows(IllegalArgumentException.class, () ->
                retryHelper.embedAndStage("repo-err", "job-err", List.of(doc)));

        verify(mockModel, times(1)).embed(anyList());
    }

    @Test
    @DisplayName("11. Bisects context-length 400 and isolates single oversized document in 100-doc sub-batch")
    void bisectsContext400AndIsolatesSingleDocument() throws Exception {
        List<Document> batch = buildIndexedBatch(100, Set.of(37), 2000);
        when(mockModel.embed(anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> texts = (List<String>) inv.getArgument(0);
            for (String text : texts) {
                if (text.length() > 1400) {
                    throw new RuntimeException("HTTP 400 - {\"error\":\"the input length exceeds the context length\"}");
                }
            }
            return fakeVectorsForTexts(texts);
        });

        List<EmbeddedRecord> staged = helper.embedAndStage("repo-bisect", "job-bisect", batch,
                new EmbeddingBatchContext(1, 2));

        assertEquals(100, staged.size());
        assertEquals(Boolean.TRUE, staged.get(37).metadata().get(BatchEmbeddingHelper.METADATA_EMBEDDING_TEXT_REDUCED));
        assertEquals(batch.get(37).getText(), staged.get(37).content(), "Original Document content must remain immutable");
        assertEquals(batch.get(37).getId(), staged.get(37).id(), "Original deterministic ID must remain immutable");
        verify(mockQueue, times(1)).submitAll(staged);
    }

    @Test
    @DisplayName("12. Preserves exact embedding vector order and chunk identity across multi-level bisection")
    void preservesEmbeddingOrderAfterBisection() throws Exception {
        List<Document> batch = buildIndexedBatch(32, Set.of(5, 29), 2000);
        when(mockModel.embed(anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> texts = (List<String>) inv.getArgument(0);
            for (String text : texts) {
                if (text.length() > 1400) {
                    throw new RuntimeException("400 Bad Request: maximum context length exceeded");
                }
            }
            List<float[]> out = new ArrayList<>(texts.size());
            for (String text : texts) {
                int idx = parseDocIndexPrefix(text);
                out.add(new float[]{idx + 0.25f, idx * 2.0f});
            }
            return out;
        });

        List<EmbeddedRecord> staged = helper.embedAndStage("repo-order", "job-order", batch,
                new EmbeddingBatchContext(2, 1));

        assertEquals(32, staged.size());
        for (int i = 0; i < 32; i++) {
            assertEquals("chunk-" + i, staged.get(i).metadata().get("chunkId"));
            assertArrayEquals(new float[]{i + 0.25f, i * 2.0f}, staged.get(i).embedding(),
                    "Mismatch at document index " + i);
        }
    }

    @Test
    @DisplayName("13. Handles multiple oversized documents in different halves without aborting batch")
    void handlesMultipleOversizedDocuments() throws Exception {
        Set<Integer> oversized = Set.of(12, 55, 88);
        List<Document> batch = buildIndexedBatch(100, oversized, 2200);
        when(mockModel.embed(anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> texts = (List<String>) inv.getArgument(0);
            for (String text : texts) {
                if (text.length() > 1500) {
                    throw new RuntimeException("HTTP 400 - context_length_exceeded: too many tokens");
                }
            }
            return fakeVectorsForTexts(texts);
        });

        List<EmbeddedRecord> staged = helper.embedAndStage("repo-multi", "job-multi", batch,
                new EmbeddingBatchContext(1, 1));

        assertEquals(100, staged.size());
        for (int idx : oversized) {
            assertEquals(Boolean.TRUE, staged.get(idx).metadata().get(BatchEmbeddingHelper.METADATA_EMBEDDING_TEXT_REDUCED));
            assertEquals(batch.get(idx).getText().length(),
                    staged.get(idx).metadata().get(BatchEmbeddingHelper.METADATA_EMBEDDING_ORIGINAL_CHARS));
        }
        assertNull(staged.get(0).metadata().get(BatchEmbeddingHelper.METADATA_EMBEDDING_TEXT_REDUCED));
        verify(mockQueue, times(1)).submitAll(staged);
    }

    @Test
    @DisplayName("14. Does not bisect unrelated HTTP 400 errors or auth errors (401/403)")
    void doesNotBisectUnrelated400() {
        List<Document> batch = buildIndexedBatch(8, Set.of(), 200);
        for (String fatalMsg : List.of(
                "HTTP 400 - invalid model 'missing-embed'",
                "HTTP 400 Bad Request: malformed JSON payload",
                "401 Unauthorized: maximum context length")) {
            reset(mockModel, mockQueue);
            when(mockModel.embed(anyList())).thenThrow(new RuntimeException(fatalMsg));

            assertThrows(RuntimeException.class, () ->
                    helper.embedAndStage("repo-fatal", "job-fatal", batch, new EmbeddingBatchContext(1, 1)));
            verify(mockModel, times(1)).embed(anyList());
            verifyNoInteractions(mockQueue);
        }
    }

    @Test
    @DisplayName("15. Retains bounded transient retry policy on HTTP 429 and HTTP 503 without bisection")
    void retainsTransientRetryPolicy() throws Exception {
        BatchEmbeddingHelper fastRetryHelper = new BatchEmbeddingHelper(mockQueue, mockModel, 3, 50L);
        List<Document> batch = buildIndexedBatch(4, Set.of(), 200);
        when(mockModel.embed(anyList()))
                .thenThrow(new RuntimeException("HTTP 429 Too Many Requests"))
                .thenThrow(new RuntimeException("HTTP 503 Service Unavailable"))
                .thenAnswer(inv -> fakeVectorsForTexts(inv.getArgument(0)));

        List<EmbeddedRecord> staged = fastRetryHelper.embedAndStage("repo-transient", "job-transient", batch);
        assertEquals(4, staged.size());
        verify(mockModel, times(3)).embed(anyList());
        verify(mockQueue, times(1)).submitAll(staged);
    }

    @Test
    @DisplayName("16. Never stages duplicate records during bisection or single-document fallback")
    void neverStagesDuplicateRecordsDuringFallback() throws Exception {
        List<Document> batch = buildIndexedBatch(20, Set.of(3, 14), 2000);
        when(mockModel.embed(anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> texts = (List<String>) inv.getArgument(0);
            for (String text : texts) {
                if (text.length() > 1400) {
                    throw new RuntimeException("HTTP 400 - input length exceeds the context length");
                }
            }
            return fakeVectorsForTexts(texts);
        });

        List<List<EmbeddedRecord>> submissions = new ArrayList<>();
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<EmbeddedRecord> recs = (List<EmbeddedRecord>) inv.getArgument(0);
            submissions.add(recs);
            return null;
        }).when(mockQueue).submitAll(anyList());

        helper.embedAndStage("repo-dedup", "job-dedup", batch);

        assertEquals(1, submissions.size(), "submitAll must be called once after entire slice resolves");
        Set<String> ids = new HashSet<>();
        for (EmbeddedRecord rec : submissions.get(0)) {
            assertTrue(ids.add(rec.id()), "Duplicate record staged: " + rec.id());
        }
        assertEquals(20, ids.size());
    }

    @Test
    @DisplayName("17. Bounds bisection and single-document recovery attempts when provider permanently rejects")
    void boundsRecoveryAttempts() {
        AtomicInteger singleDocCalls = new AtomicInteger(0);
        Document oversized = new Document("id-perm", "public void m() {\n" + "x\n".repeat(1500) + "}",
                Map.of("chunkId", "chunk-perm", "filePath", "Perm.java", "type", "METHOD"));
        when(mockModel.embed(anyList())).thenAnswer(inv -> {
            singleDocCalls.incrementAndGet();
            throw new RuntimeException("HTTP 400 - input length exceeds the context length");
        });

        assertThrows(RuntimeException.class, () ->
                helper.embedAndStage("repo-bound-1", "job-bound-1", List.of(oversized)));
        assertTrue(singleDocCalls.get() <= BatchEmbeddingHelper.MAX_SINGLE_DOC_REDUCTION_ATTEMPTS + 1,
                "Single-doc recovery calls must stay bounded: " + singleDocCalls.get());

        AtomicInteger multiDocCalls = new AtomicInteger(0);
        List<Document> batch = buildIndexedBatch(200, Set.of(), 2000);
        doAnswer(inv -> {
            multiDocCalls.incrementAndGet();
            throw new RuntimeException("HTTP 400 - maximum context length");
        }).when(mockModel).embed(anyList());

        assertThrows(RuntimeException.class, () ->
                helper.embedAndStage("repo-bound-multi", "job-bound-multi", batch));
        assertTrue(multiDocCalls.get() <= BatchEmbeddingHelper.MAX_RECOVERY_CALLS_PER_SUB_BATCH + 2,
                "Multi-doc bisection recovery must stay strictly bounded: " + multiDocCalls.get());
        verifyNoInteractions(mockQueue);
    }

    @Test
    @DisplayName("18. Context overflow logs chunk attribution fields without leaking raw source code")
    void contextOverflowLogsChunkIdentityWithoutSourceText() throws Exception {
        Logger helperLogger = (Logger) LoggerFactory.getLogger(BatchEmbeddingHelper.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        helperLogger.addAppender(appender);
        try {
            String sentinel = "SECRET_SOURCE_BODY_XYZ_999";
            String bigBody = "DOC#0\n" + sentinel + "\n" + "int lineValue = 42;\n".repeat(120);
            Document doc = new Document("id-log-1", bigBody, Map.of(
                    "chunkId", "chunk-log-37",
                    "filePath", "src/main/java/com/acme/Huge.java",
                    "type", "METHOD"));

            when(mockModel.embed(anyList())).thenAnswer(inv -> {
                @SuppressWarnings("unchecked")
                List<String> texts = (List<String>) inv.getArgument(0);
                if (texts.get(0).length() > 1600) {
                    throw new RuntimeException("HTTP 400 - input length exceeds the context length");
                }
                return List.of(new float[]{0.9f});
            });

            helper.embedAndStage("repo-log", "job-log", List.of(doc), new EmbeddingBatchContext(3, 7));

            List<String> formattedLogs = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertTrue(formattedLogs.stream().anyMatch(m ->
                            m.contains("pass=3")
                                    && m.contains("subBatch=7")
                                    && m.contains("documentIndex=0")
                                    && m.contains("chunkId='chunk-log-37'")
                                    && m.contains("filePath='src/main/java/com/acme/Huge.java'")
                                    && m.contains("chars=" + bigBody.length())
                                    && m.contains("recovery=progressive_text_reduction")),
                    "Structured overflow log missing attribution fields: " + formattedLogs);
            assertTrue(formattedLogs.stream().noneMatch(m -> m.contains(sentinel)),
                    "Overflow log must never expose source code content: " + formattedLogs);
        } finally {
            helperLogger.detachAppender(appender);
        }
    }

    private static List<Document> buildIndexedBatch(int count, Set<Integer> oversizedIndices, int oversizedChars) {
        List<Document> docs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String header = "DOC#" + i + "\n";
            String body = oversizedIndices.contains(i)
                    ? header + ("void step() { int v = 1; }\n").repeat(Math.max(1, oversizedChars / 26))
                    : header + "void ok() {}";
            Map<String, Object> meta = new HashMap<>();
            meta.put("chunkId", "chunk-" + i);
            meta.put("filePath", "src/main/java/File" + i + ".java");
            meta.put("type", "METHOD");
            String id = DocumentIdGenerator.generateDeterministicId("repo", "chunk-" + i, body);
            docs.add(new Document(id, body, meta));
        }
        return docs;
    }

    private static List<float[]> fakeVectorsForTexts(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        for (String text : texts) {
            int idx = parseDocIndexPrefix(text);
            out.add(new float[]{idx + 0.1f, 1.0f});
        }
        return out;
    }

    private static int parseDocIndexPrefix(String text) {
        int start = text.indexOf("DOC#");
        if (start < 0) {
            return 0;
        }
        int end = text.indexOf('\n', start);
        return Integer.parseInt(text.substring(start + 4, end > start ? end : text.length()).trim());
    }
}
