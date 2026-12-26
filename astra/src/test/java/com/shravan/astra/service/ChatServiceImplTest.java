package com.shravan.astra.service;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.dto.request.ChatRequest;
import com.shravan.astra.dto.response.CallLookupResponse;
import com.shravan.astra.dto.response.ChatResponse;
import com.shravan.astra.dto.response.ChunkResponse;
import com.shravan.astra.llm.LLMClient;
import com.shravan.astra.llm.PromptBuilder;
import com.shravan.astra.llm.PromptContextResult;
import com.shravan.astra.llm.PromptRouter;
import com.shravan.astra.llm.PromptTemplateLoader;
import com.shravan.astra.llm.ResponseFormatter;
import com.shravan.astra.model.QueryIntent;
import com.shravan.astra.service.calls.CallsService;
import com.shravan.astra.service.impl.ChatServiceImpl;
import com.shravan.astra.service.impl.RetrievalServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests verifying budget-aware document passing, debug metadata generation, and
 * source consolidation in {@link ChatServiceImpl}.
 */
class ChatServiceImplTest {

    private StubRetrievalService retrievalService;
    private StubPromptBuilder promptBuilder;
    private StubLLMClient llmClient;
    private RecordingResponseFormatter responseFormatter;
    private TestConfig config;
    private ChatServiceImpl chatService;

    @BeforeEach
    void setUp() {
        retrievalService = new StubRetrievalService();
        promptBuilder = new StubPromptBuilder();
        llmClient = new StubLLMClient();
        responseFormatter = new RecordingResponseFormatter();
        config = new TestConfig();

        chatService = new ChatServiceImpl(
                retrievalService,
                promptBuilder,
                llmClient,
                responseFormatter,
                config
        );
    }

    @Test
    @DisplayName("ChatServiceImpl passes exclusively supplied documents to ResponseFormatter, omitting budget drops")
    void testAnswerPassesOnlySuppliedDocumentsToResponseFormatter() {
        Document d1 = new Document("d1", Map.of("chunkId", "D1", "type", "METHOD", "filePath", "src/D1.java"));
        Document d2 = new Document("d2", Map.of("chunkId", "D2", "type", "METHOD", "filePath", "src/D2.java"));
        Document d3 = new Document("d3", Map.of("chunkId", "D3", "type", "METHOD", "filePath", "src/D3.java"));
        Document d4 = new Document("d4", Map.of("chunkId", "D4", "type", "METHOD", "filePath", "src/D4.java"));

        // Retrieved candidate list contains all 4 documents
        retrievalService.documentsToReturn = List.of(d1, d2, d3, d4);

        // Prompt builder budget keeps only d1 and d2
        promptBuilder.resultToReturn = new PromptContextResult(
                "Assembled Prompt",
                List.of(d1, d2),
                List.of(d3, d4)
        );

        ChatRequest request = new ChatRequest("Explain execution flow", 10, "repo-1");
        ChatResponse response = chatService.answer(request);

        assertNotNull(response);
        assertEquals("Generated answer", response.getAnswer());

        // Verify that ResponseFormatter received ONLY supplied documents
        assertNotNull(responseFormatter.receivedDocuments);
        assertEquals(2, responseFormatter.receivedDocuments.size(), "ResponseFormatter must receive only budgeted supplied docs");
        assertTrue(responseFormatter.receivedDocuments.contains(d1));
        assertTrue(responseFormatter.receivedDocuments.contains(d2));
        assertFalse(responseFormatter.receivedDocuments.contains(d3), "Omitted document D3 must not be sent to ResponseFormatter");
        assertFalse(responseFormatter.receivedDocuments.contains(d4), "Omitted document D4 must not be sent to ResponseFormatter");

        assertEquals(2, response.getSources().size());
        assertNotNull(response.getGroupedSources());
        assertEquals(2, response.getGroupedSources().size(), "Each distinct file must have a grouped source entry");
    }

    @Test
    @DisplayName("Debug metrics: retrievedChunkCount, suppliedChunkCount, and omittedChunkCount populated when enabled")
    void testAnswerDebugMetricsPopulatedWhenDebugEnabled() {
        config.debug = true;

        Document d1 = new Document("d1", Map.of("chunkId", "D1", "type", "METHOD"));
        Document d2 = new Document("d2", Map.of("chunkId", "D2", "type", "METHOD"));
        Document d3 = new Document("d3", Map.of("chunkId", "D3", "type", "METHOD"));

        retrievalService.documentsToReturn = List.of(d1, d2, d3);
        promptBuilder.resultToReturn = new PromptContextResult(
                "Prompt text",
                List.of(d1),
                List.of(d2, d3)
        );

        ChatRequest request = new ChatRequest("Explain flow", 10, "repo-1");
        ChatResponse response = chatService.answer(request);

        assertNotNull(response);
        assertEquals(3, response.getRetrievedChunkCount(), "Total retrieved count before budget");
        assertEquals(1, response.getSuppliedChunkCount(), "Supplied count within budget");
        assertEquals(2, response.getOmittedChunkCount(), "Omitted count dropped by budget");
    }

    @Test
    @DisplayName("Debug metrics remain null when debug mode is disabled")
    void testAnswerDebugMetricsNullWhenDebugDisabled() {
        config.debug = false;

        Document d1 = new Document("d1", Map.of("chunkId", "D1", "type", "METHOD"));
        retrievalService.documentsToReturn = List.of(d1);
        promptBuilder.resultToReturn = new PromptContextResult("Prompt text", List.of(d1), List.of());

        ChatRequest request = new ChatRequest("Explain flow", 10, "repo-1");
        ChatResponse response = chatService.answer(request);

        assertNotNull(response);
        assertNull(response.getRetrievedChunkCount());
        assertNull(response.getSuppliedChunkCount());
        assertNull(response.getOmittedChunkCount());
        assertNull(response.getCallLookup(), "Non-CALLS requests must leave callLookup null");
    }

    @Test
    @DisplayName("ChatMode.CALLS routes through CallsService without invoking retrieval/prompt pipeline directly")
    void testCallsModeDelegatesToCallsServiceWithoutChangingDefaultChatBehavior() {
        CallLookupResponse mockLookup = new CallLookupResponse();
        mockLookup.setStatus("FOUND");
        mockLookup.setNormalizedTarget("execute()");
        ChatResponse expected = new ChatResponse("execute()", "Summary of verified callers", List.of());
        expected.setCallLookup(mockLookup);

        CallsService stubCallsService = org.mockito.Mockito.mock(CallsService.class);
        ChatRequest callsReq = ChatRequest.forCalls("execute()", "repo-1");
        org.mockito.Mockito.when(stubCallsService.lookup(callsReq)).thenReturn(expected);

        ChatServiceImpl serviceWithCalls = new ChatServiceImpl(
                new RetrievalServiceImpl(null, null, null, null, null) {
                    @Override
                    public QueryIntent classifyIntent(String query, ChatMode mode) {
                        throw new AssertionError("RetrievalService must not run for ChatMode.CALLS");
                    }
                },
                promptBuilder,
                llmClient,
                responseFormatter,
                config,
                stubCallsService
        );

        ChatResponse actual = serviceWithCalls.answer(callsReq);
        assertSame(expected, actual);
        assertNotNull(actual.getCallLookup());
        assertEquals("FOUND", actual.getCallLookup().getStatus());
        org.mockito.Mockito.verify(stubCallsService).lookup(callsReq);
    }

    @Test
    @DisplayName("Live chat enables citations, rewrites verified file/package tags to [1]/[2], reuses indices, and strips hallucinations")
    void testLiveCitationsVerifyRewriteAndStrip() {
        Document fileDoc = new Document("void createBackup() {}", Map.of(
                "chunkId", "M1",
                "type", "METHOD",
                "repositoryId", "repo-1",
                "packageName", "com.example.backup",
                "className", "BackupServiceImpl",
                "elementName", "createBackup",
                "filePath", "src/main/java/com/example/backup/BackupServiceImpl.java",
                "startLine", 42,
                "endLine", 78
        ));
        Document fileDoc2 = new Document("void restore() {}", Map.of(
                "chunkId", "M2",
                "type", "METHOD",
                "repositoryId", "repo-1",
                "packageName", "com.example.backup",
                "className", "BackupServiceImpl",
                "elementName", "restore",
                "filePath", "src/main/java/com/example/backup/BackupServiceImpl.java",
                "startLine", 80,
                "endLine", 110
        ));
        Document pkgDoc = new Document("Package: com.example.backup.strategy", Map.of(
                "chunkId", "P1",
                "type", "PACKAGE",
                "repositoryId", "repo-1",
                "packageName", "com.example.backup.strategy",
                "elementName", "com.example.backup.strategy",
                "startLine", 1,
                "endLine", 1
        ));
        Document uncitedDoc = new Document("class Helper {}", Map.of(
                "chunkId", "C1",
                "type", "CLASS",
                "repositoryId", "repo-1",
                "packageName", "com.example.util",
                "className", "Helper",
                "elementName", "Helper",
                "filePath", "src/main/java/com/example/util/Helper.java",
                "startLine", 1,
                "endLine", 20
        ));

        retrievalService.documentsToReturn = List.of(uncitedDoc, pkgDoc, fileDoc, fileDoc2);
        promptBuilder.resultToReturn = new PromptContextResult(
                "Prompt",
                List.of(uncitedDoc, pkgDoc, fileDoc, fileDoc2),
                List.of()
        );
        llmClient.answerToReturn = "Backup creation runs in BackupServiceImpl "
                + "[cite: BackupServiceImpl.java:42-78#createBackup] "
                + "and restoration is in the same class [cite: src/main/java/com/example/backup/BackupServiceImpl.java:85-95]. "
                + "Strategies live in [cite: package:com.example.backup.strategy]. "
                + "Hallucinated claim [cite: Fake.java:10-20#nope] and [cite: UNKNOWN:1-1#foo].";

        ChatRequest request = new ChatRequest("Explain backups", 10, "repo-1");
        request.setMode(ChatMode.PROJECT_SUMMARY);
        ChatResponse response = chatService.answer(request);

        assertEquals(ChatMode.PROJECT_SUMMARY, promptBuilder.lastMode);
        assertTrue(promptBuilder.lastIncludeCitations, "Live chat must enable includeCitations by default");

        String answer = response.getAnswer();
        assertTrue(answer.contains("[1]"), "Expected first verified citation index [1]");
        assertTrue(answer.contains("[2]"), "Expected second verified citation index [2]");
        assertFalse(answer.contains("[3]"), "Same grouped file must reuse index [1]");
        assertFalse(answer.contains("[cite:"), "No raw [cite: ...] markers may leak");
        assertFalse(answer.contains("UNKNOWN:1-1"), "Hallucinated UNKNOWN:1-1 must be stripped");
        assertEquals(
                "Backup creation runs in BackupServiceImpl [1] "
                        + "and restoration is in the same class [1]. "
                        + "Strategies live in [2]. "
                        + "Hallucinated claim and.",
                answer
        );

        assertEquals(3, response.getGroupedSources().size());
        assertEquals(1, response.getGroupedSources().get(0).getCitationIndex());
        assertEquals("src/main/java/com/example/backup/BackupServiceImpl.java", response.getGroupedSources().get(0).getFilePath());
        assertEquals(2, response.getGroupedSources().get(1).getCitationIndex());
        assertEquals("PACKAGE", response.getGroupedSources().get(1).getSourceType());
        assertEquals("com.example.backup.strategy", response.getGroupedSources().get(1).getPackageName());
        assertNull(response.getGroupedSources().get(2).getCitationIndex(), "Uncited source must remain last with null citationIndex");
        assertEquals("src/main/java/com/example/util/Helper.java", response.getGroupedSources().get(2).getFilePath());
    }

    @Test
    @DisplayName("Disabling live citations skips citation template injection and leaves raw answer untouched")
    void testCitationsDisabledPassesFalse() {
        chatService.setCitationsEnabled(false);

        Document d1 = new Document("d1", Map.of("chunkId", "D1", "type", "METHOD", "filePath", "src/D1.java"));
        retrievalService.documentsToReturn = List.of(d1);
        promptBuilder.resultToReturn = new PromptContextResult("Prompt", List.of(d1), List.of());
        llmClient.answerToReturn = "Plain answer";

        ChatResponse response = chatService.answer(new ChatRequest("Explain D1", 5, "repo-1"));

        assertFalse(promptBuilder.lastIncludeCitations);
        assertEquals("Plain answer", response.getAnswer());
        assertNull(response.getGroupedSources().get(0).getCitationIndex());
    }

    // ── Test Doubles ──────────────────────────────────────────

    private static class StubRetrievalService extends RetrievalServiceImpl {
        List<Document> documentsToReturn = List.of();

        public StubRetrievalService() {
            super(null, null, null, null, null);
        }

        @Override
        public QueryIntent classifyIntent(String query, ChatMode mode) {
            return QueryIntent.METHOD;
        }

        @Override
        public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) {
            return documentsToReturn;
        }

        @Override
        public Map<String, Integer> computeChunkTypeCounts(List<Document> docs) {
            return Map.of("METHOD", docs != null ? docs.size() : 0);
        }
    }

    private static class StubPromptBuilder extends PromptBuilder {
        PromptContextResult resultToReturn;
        ChatMode lastMode;
        boolean lastIncludeCitations;

        public StubPromptBuilder() {
            super(new PromptRouter(), new PromptTemplateLoader(new DefaultResourceLoader()), null, null);
        }

        @Override
        public PromptContextResult buildPromptContext(String query, List<Document> contextDocuments,
                                                      String repositoryId, QueryIntent intent,
                                                      ChatMode mode, boolean includeCitations) {
            this.lastMode = mode;
            this.lastIncludeCitations = includeCitations;
            return resultToReturn;
        }
    }

    private static class StubLLMClient extends LLMClient {
        String answerToReturn = "Generated answer";

        public StubLLMClient() {
            super(null);
        }

        @Override
        public String generateAnswer(String promptText) {
            return answerToReturn;
        }
    }

    private static class RecordingResponseFormatter extends ResponseFormatter {
        List<Document> receivedDocuments;

        @Override
        public List<ChunkResponse> formatChunks(List<Document> documents) {
            this.receivedDocuments = documents;
            return super.formatChunks(documents);
        }
    }

    private static class TestConfig extends IntentRetrievalConfig {
        boolean debug = false;

        @Override public int getFinalTopK(QueryIntent intent) { return 10; }
        @Override public int getRawTopK(QueryIntent intent) { return 20; }
        @Override public double getSimilarityThreshold() { return 0.65; }
        @Override public boolean isDebugIntentEnabled() { return debug; }
    }
}

