package com.shravan.jcode_intelligence.service.calls;

import com.github.javaparser.JavaParser;
import com.google.gson.Gson;
import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.commands.CallsCommand;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.controller.ChatController;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.dto.request.ChatRequest;
import com.shravan.jcode_intelligence.dto.response.CallEvidenceItem;
import com.shravan.jcode_intelligence.dto.response.CallLookupResponse;
import com.shravan.jcode_intelligence.dto.response.ChatResponse;
import com.shravan.jcode_intelligence.exception.GlobalExceptionHandler;
import com.shravan.jcode_intelligence.llm.LLMClient;
import com.shravan.jcode_intelligence.llm.LLMResponse;
import com.shravan.jcode_intelligence.llm.PromptBuilder;
import com.shravan.jcode_intelligence.llm.ResponseFormatter;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsCalculator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.ArchitectureContextBuilder;
import com.shravan.jcode_intelligence.service.BatchEmbeddingHelper;
import com.shravan.jcode_intelligence.service.EmbeddingQueue;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.RetrievalReranker;
import com.shravan.jcode_intelligence.service.RetrievalStrategySelector;
import com.shravan.jcode_intelligence.service.SymbolExtractor;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.ChatServiceImpl;
import com.shravan.jcode_intelligence.service.impl.IndexingServiceImpl;
import com.shravan.jcode_intelligence.service.impl.RepositoryManagementServiceImpl;
import com.shravan.jcode_intelligence.service.impl.RetrievalServiceImpl;
import com.shravan.jcode_intelligence.service.streaming.StreamingIndexingService;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CallsFeatureIntegrationTest {

    @TempDir
    Path tempDir;

    private LuceneGenerationStore sparseStore;
    private CallSiteIndexStore callSiteStore;
    private CallSiteExtractor callSiteExtractor;
    private JavaProjectParser parser;
    private DocumentConverter converter;
    private ChunkingConfig chunkingConfig;
    private PackageSummaryGenerator packageSummaryGenerator;
    private IndexingStatisticsCalculator statisticsCalculator;
    private EmbeddingBudgetValidator budgetValidator;
    private JdbcTemplate jdbcTemplate;
    private VectorStore vectorStore;
    private RetrievalConfig retrievalConfig;
    private StructuralEnrichmentService structuralEnrichmentService;
    private IndexingServiceImpl indexingService;

    @BeforeEach
    void setUp() {
        JavaParser javaParser = new JavaParserConfig().javaParser();
        MetadataExtractor metadataExtractor = new MetadataExtractor();
        chunkingConfig = new ChunkingConfig();
        var budgetEstimator = new CharBasedBudgetEstimator(chunkingConfig);
        ChunkGenerator chunkGenerator = new ChunkGenerator(
                metadataExtractor, new ClassSummaryBuilder(),
                new MethodFragmenter(metadataExtractor, budgetEstimator), budgetEstimator);
        parser = new JavaProjectParser(javaParser, new AstVisitor(chunkGenerator));
        converter = new DocumentConverter();
        packageSummaryGenerator = new PackageSummaryGenerator();
        statisticsCalculator = new IndexingStatisticsCalculator();
        budgetValidator = mock(EmbeddingBudgetValidator.class);

        retrievalConfig = new RetrievalConfig();
        retrievalConfig.setIndexDir(tempDir.resolve("sparse-index").toString());
        retrievalConfig.setSparseEnabled(true);
        LuceneDocumentMapper sparseMapper = new LuceneDocumentMapper();
        sparseStore = new LuceneGenerationStore(
                retrievalConfig, sparseMapper, new LuceneQueryBuilder(retrievalConfig));

        callSiteStore = new CallSiteIndexStore(tempDir.resolve("call-sites"), sparseStore);
        callSiteExtractor = new CallSiteExtractor();

        jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(Boolean.FALSE);
        vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();
        RepositoryEnrichmentStateStore mockEnrichmentStateStore = mock(RepositoryEnrichmentStateStore.class);
        when(mockEnrichmentStateStore.tryMarkBuilding(anyString(), anyString())).thenReturn(true);
        when(mockEnrichmentStateStore.markCompleted(anyString(), anyString(), any(), any(), any(), any()))
                .thenReturn(true);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(
                sparseStore, null, new EmbeddingQueueConfig(), sparseMapper, retrievalConfig);
        structuralEnrichmentService = new StructuralEnrichmentService(
                concurrencyManager,
                mockEnrichmentStateStore,
                sparseStore,
                hydrator,
                callSiteExtractor,
                callSiteStore,
                null,
                null,
                mock(GitService.class),
                new JavaSourceDiscovery()
        );

        indexingService = new IndexingServiceImpl(
                parser,
                converter,
                vectorStore,
                mock(GitService.class),
                jdbcTemplate,
                packageSummaryGenerator,
                statisticsCalculator,
                budgetValidator,
                chunkingConfig,
                mock(RepositoryManagementService.class),
                concurrencyManager,
                null,
                null,
                null,
                null,
                null,
                sparseStore,
                callSiteExtractor,
                callSiteStore,
                null,
                null,
                structuralEnrichmentService
        );
    }

    @AfterEach
    void tearDown() {
        if (callSiteStore != null) {
            callSiteStore.close();
        }
        if (sparseStore != null) {
            sparseStore.close();
        }
    }

    @Test
    @DisplayName("execute and execute() find BackupAsyncWorker lambda call via ChatServiceImpl even with zero dense hits")
    void testResilientDbExecuteAndLambdaCallerWithZeroDenseAndGroundedPrompt() throws IOException {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-resi-fixture"));

        int indexedCount = indexingService.indexProject(fixture.toString(), "fixture-resi", true).indexedChunksCount();
        assertTrue(indexedCount > 0);

        AtomicReference<String> capturedPrompt = new AtomicReference<>();
        LLMClient stubLlm = mock(LLMClient.class);
        when(stubLlm.generate(anyString())).thenAnswer(inv -> {
            capturedPrompt.set(inv.getArgument(0));
            return new LLMResponse(
                    "BackupAsyncWorker.executeBackupWithTimeout invokes strategy.execute inside its lambda.",
                    10, 10, 5L, "test-model");
        });
        CallsService callsService = new CallsService(callSiteStore, sparseStore, null, stubLlm);
        ChatServiceImpl chatService = new ChatServiceImpl(
                mock(RetrievalServiceImpl.class),
                mock(PromptBuilder.class),
                stubLlm,
                new ResponseFormatter(),
                new IntentRetrievalConfig(),
                callsService
        );

        ChatResponse plainResp = chatService.answer(ChatRequest.forCalls("execute", "fixture-resi"));
        ChatResponse parensResp = chatService.answer(ChatRequest.forCalls("execute()", "fixture-resi"));

        CallLookupResponse plainLookup = plainResp.getCallLookup();
        CallLookupResponse parensLookup = parensResp.getCallLookup();
        assertNotNull(plainLookup);
        assertEquals("FOUND", plainLookup.getStatus());
        assertEquals(plainLookup.getConfirmedCalls().size(), parensLookup.getConfirmedCalls().size());
        assertEquals(plainLookup.getInterfaceDispatchCandidates().size(), parensLookup.getInterfaceDispatchCandidates().size());

        // Interface call strategy.execute(job, processHolder) inside BackupAsyncWorker lambda must be present and traceable
        assertTrue(plainLookup.getInterfaceDispatchCandidates().stream().anyMatch(item ->
                        "BackupAsyncWorker".equals(item.getCallerClass())
                                && "executeBackupWithTimeout".equals(item.getCallerMethod())
                                && item.isInLambda()
                                && item.getLine() > 0
                                && item.getFilePath().endsWith("BackupAsyncWorker.java")),
                "Expected BackupAsyncWorker.executeBackupWithTimeout lambda interface call to be returned");

        // Enclosing caller chunk must also be surfaced in ChatResponse.sources despite zero dense vector hits
        assertTrue(plainResp.getSources().stream().anyMatch(src ->
                        "BackupAsyncWorker".equals(src.getClassName())
                                && "executeBackupWithTimeout".equals(src.getElementName())),
                "Expected BackupAsyncWorker.executeBackupWithTimeout in ChatResponse.sources");

        // Verify the LLM prompt received structured evidence, never raw empty retrieval
        assertNotNull(capturedPrompt.get());
        assertTrue(capturedPrompt.get().contains("BackupAsyncWorker"));
        assertTrue(capturedPrompt.get().contains("strategy.execute(job, processHolder)"));
        assertEquals("BackupAsyncWorker.executeBackupWithTimeout invokes strategy.execute inside its lambda.",
                plainResp.getAnswer());

        // Verify RetrievalStrategySelector + RetrievalReranker also rank BackupAsyncWorker caller body within Top-8
        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                vectorStore, jdbcTemplate, new SymbolExtractor(), new IntentRetrievalConfig(),
                mock(ArchitectureContextBuilder.class), null, null, sparseStore, null,
                new RetrievalConfig(), null, null, callSiteStore);
        RetrievalReranker reranker = new RetrievalReranker(new IntentRetrievalConfig());
        List<Document> retrieved = selector.retrieve(
                "Who calls execute()?", QueryIntent.RELATIONSHIP, "fixture-resi", RetrievalStrategy.HYBRID);
        List<Document> reranked = reranker.rerankWithSymbols(
                retrieved, QueryIntent.RELATIONSHIP, "execute", List.of("execute"), 8);
        assertTrue(reranked.stream().anyMatch(d ->
                        "BackupAsyncWorker".equals(d.getMetadata().get("className"))
                                && "executeBackupWithTimeout".equals(d.getMetadata().get("elementName"))),
                "Expected RetrievalReranker Top-8 to retain BackupAsyncWorker.executeBackupWithTimeout via ROUTE_CALL_SITE");
    }

    @Test
    @DisplayName("POST /api/v1/chat routes ChatMode.CALLS with structured callTarget and validates non-CALLS blank queries")
    void testChatControllerCallsRouteAndValidationCompatibility() throws Exception {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-controller"));
        indexingService.indexProject(fixture.toString(), "repo-controller", true);

        CallsService callsService = new CallsService(callSiteStore, sparseStore, null, null);
        ChatServiceImpl chatService = new ChatServiceImpl(
                mock(RetrievalServiceImpl.class),
                mock(PromptBuilder.class),
                mock(LLMClient.class),
                new ResponseFormatter(),
                new IntentRetrievalConfig(),
                callsService
        );
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ChatController(chatService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        // Structurally valid ChatMode.CALLS payload omitting query and passing callTarget
        mockMvc.perform(post("/api/v1/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "mode": "CALLS",
                                  "callTarget": "BackupStrategy.execute",
                                  "repositoryId": "repo-controller"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.callLookup.status").value("FOUND"))
                .andExpect(jsonPath("$.callLookup.normalizedTarget").value("BackupStrategy.execute()"))
                .andExpect(jsonPath("$.callLookup.interfaceDispatchCandidates[0].callerClass").value("BackupAsyncWorker"));

        // Non-CALLS request with blank query reports validation error directly under 'query'
        mockMvc.perform(post("/api/v1/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "mode": "AUTO",
                                  "query": "   ",
                                  "repositoryId": "repo-controller"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details.query").value("Query must not be blank"))
                .andExpect(jsonPath("$.details.queryOrCallTargetValid").doesNotExist());

        // CALLS request with both callTarget and query blank reports validation error under 'callTarget'
        mockMvc.perform(post("/api/v1/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "mode": "CALLS",
                                  "query": "   ",
                                  "repositoryId": "repo-controller"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details.callTarget").exists());
    }

    @Test
    @DisplayName("LLM failure degrades cleanly without losing deterministic call-site results")
    void testLlmFailureGracefulDegradation() throws IOException {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-llm-fail"));
        indexingService.indexProject(fixture.toString(), "repo-llm-fail", true);

        LLMClient failingLlm = mock(LLMClient.class);
        when(failingLlm.generate(anyString())).thenThrow(new RuntimeException("Simulated LLM outage"));
        CallsService service = new CallsService(callSiteStore, sparseStore, null, failingLlm);

        ChatResponse resp = service.lookup(ChatRequest.forCalls("execute", "repo-llm-fail"));
        CallLookupResponse lookup = resp.getCallLookup();
        assertNotNull(lookup);
        assertEquals("FOUND", lookup.getStatus());
        assertNotNull(resp.getAnswer());
        assertTrue(resp.getAnswer().contains("execute()"));
        assertFalse(lookup.getInterfaceDispatchCandidates().isEmpty());
        assertTrue(lookup.getAnalysisLimits().stream().anyMatch(n -> n.contains("Simulated LLM outage")));
    }

    @Test
    @DisplayName("Qualified names, explicit signatures, concrete vs interface dispatch, method refs, recursion, unresolved, and noise exclusions")
    void testDisambiguationAndEdgeCases() throws IOException {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-disambig"));
        indexingService.indexProject(fixture.toString(), "repo-disambig", true);

        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);

        // 1. Qualified BackupStrategy.execute excludes unrelated BackupService.execute(String)
        CallLookupResponse strategyExec = service.lookup(ChatRequest.forCalls("BackupStrategy.execute", "repo-disambig")).getCallLookup();
        assertEquals("FOUND", strategyExec.getStatus());
        assertFalse(strategyExec.getInterfaceDispatchCandidates().isEmpty());
        assertTrue(strategyExec.getConfirmedCalls().stream()
                .noneMatch(i -> "BackupService".equals(i.getCalleeOwner())));

        // 2. Signature execute(String) matches only BackupService.execute(String), not BackupStrategy.execute(BackupJob, ProcessHolder)
        CallLookupResponse strOverload = service.lookup(ChatRequest.forCalls("execute(String)", "repo-disambig")).getCallLookup();
        assertEquals("FOUND", strOverload.getStatus());
        assertTrue(strOverload.getConfirmedCalls().stream()
                .allMatch(i -> "BackupService".equals(i.getCalleeOwner())));
        assertTrue(strOverload.getInterfaceDispatchCandidates().isEmpty());

        // 3. Concrete subtype MongoBackupStrategy.execute keeps direct call confirmed and supertype dispatch separate
        CallLookupResponse mongoExec = service.lookup(ChatRequest.forCalls("MongoBackupStrategy.execute", "repo-disambig")).getCallLookup();
        assertEquals("FOUND", mongoExec.getStatus());
        assertTrue(mongoExec.getConfirmedCalls().stream()
                .anyMatch(i -> "ConcreteDirectCaller".equals(i.getCallerClass())
                        && "MongoBackupStrategy".equals(i.getCalleeOwner())));
        assertTrue(mongoExec.getInterfaceDispatchCandidates().stream()
                .anyMatch(i -> "BackupAsyncWorker".equals(i.getCallerClass())
                        && i.getNote().contains("BackupStrategy")));

        // 4. Method reference BackupStrategy::execute and constructor reference BackupJob::new
        CallLookupResponse methodRefResp = service.lookup(ChatRequest.forCalls("BackupStrategy::execute", "repo-disambig")).getCallLookup();
        assertEquals("FOUND", methodRefResp.getStatus());
        assertEquals(1, methodRefResp.getMethodReferences().size());
        assertEquals("ReferenceCaller", methodRefResp.getMethodReferences().get(0).getCallerClass());
        assertTrue(methodRefResp.getConfirmedCalls().isEmpty());

        CallLookupResponse ctorRefResp = service.lookup(ChatRequest.forCalls("BackupJob::new", "repo-disambig")).getCallLookup();
        assertEquals("FOUND", ctorRefResp.getStatus());
        assertFalse(ctorRefResp.getMethodReferences().isEmpty());

        // 5. Recursive call detection
        CallLookupResponse recursiveResp = service.lookup(ChatRequest.forCalls("retryExecute", "repo-disambig")).getCallLookup();
        assertEquals("FOUND", recursiveResp.getStatus());
        assertTrue(recursiveResp.getConfirmedCalls().stream().anyMatch(CallEvidenceItem::isRecursive));

        // 6. Unresolved receiver call isolated in unresolvedCandidates, comments & string literals excluded
        CallLookupResponse unresolvedResp = service.lookup(ChatRequest.forCalls("externalPing", "repo-disambig")).getCallLookup();
        assertEquals("FOUND", unresolvedResp.getStatus());
        assertTrue(unresolvedResp.getConfirmedCalls().isEmpty());
        assertEquals(1, unresolvedResp.getUnresolvedCandidates().size());
        assertFalse(unresolvedResp.getUnresolvedCandidates().get(0).isResolved());
        assertTrue(unresolvedResp.getUnresolvedCandidates().get(0).getNote().toLowerCase().contains("unresolved"));

        CallLookupResponse noiseResp = service.lookup(ChatRequest.forCalls("fakeCommentOnlyCall", "repo-disambig")).getCallLookup();
        assertEquals("NO_CALLERS", noiseResp.getStatus());
        assertFalse(noiseResp.hasAnyEvidence());
    }

    @Test
    @DisplayName("getSupportedType returns explicit NO_CALLERS, never guessing or calling LLM")
    void testZeroCallersDoesNotInvokeLlm() throws IOException {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-nocallers"));
        indexingService.indexProject(fixture.toString(), "repo-nocallers", true);

        LLMClient failIfCalled = mock(LLMClient.class);
        CallsService service = new CallsService(callSiteStore, sparseStore, null, failIfCalled);
        ChatResponse resp = service.lookup(ChatRequest.forCalls("getSupportedType", "repo-nocallers"));

        verify(failIfCalled, never()).generate(anyString());
        assertEquals("NO_CALLERS", resp.getCallLookup().getStatus());
        assertFalse(resp.getCallLookup().hasAnyEvidence());
        assertFalse(resp.getCallLookup().getAnalysisLimits().isEmpty());
    }

    @Test
    @DisplayName("Repository isolation prevents cross-repo call leakage and removal deletes call-site store")
    void testRepositoryIsolationAndDeletion() throws IOException {
        Path repoA = createResilientStyleFixture(tempDir.resolve("repo-a"));
        Path repoB = tempDir.resolve("repo-b");
        writeJava(repoB, "com/other/OnlyOther.java", """
                package com.other;
                public class OnlyOther {
                    public void otherWork() {}
                }
                """);

        indexingService.indexProject(repoA.toString(), "repo-a", true);
        indexingService.indexProject(repoB.toString(), "repo-b", true);

        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);
        CallLookupResponse aResp = service.lookup(ChatRequest.forCalls("execute", "repo-a")).getCallLookup();
        CallLookupResponse bResp = service.lookup(ChatRequest.forCalls("execute", "repo-b")).getCallLookup();

        assertEquals("FOUND", aResp.getStatus());
        assertEquals("NO_CALLERS", bResp.getStatus());

        RepositoryManagementServiceImpl mgmt = new RepositoryManagementServiceImpl(
                jdbcTemplate, new RepositoryConcurrencyManager(), sparseStore, null, callSiteStore);
        when(jdbcTemplate.update(anyString(), eq("repo-a"))).thenReturn(1);
        assertTrue(mgmt.removeRepository("repo-a"));
        assertFalse(callSiteStore.hasIndex("repo-a"));
        assertTrue(callSiteStore.hasIndex("repo-b"));
    }

    @Test
    @DisplayName("Legacy sparse/vector index detection, generation mismatch, and corrupted store errors never report silent NO_CALLERS")
    void testLegacyMismatchAndLookupFailureStates() throws IOException {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-legacy"));
        IndexingServiceImpl stage1OnlyIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, sparseStore, null, null
        );
        stage1OnlyIndexer.indexProject(fixture.toString(), "repo-stage1-only");

        CallsService service = new CallsService(callSiteStore, sparseStore, jdbcTemplate, null);
        CallLookupResponse unenrichedResp = service.lookup(ChatRequest.forCalls("execute", "repo-stage1-only")).getCallLookup();
        assertEquals("ENRICHMENT_REQUIRED", unenrichedResp.getStatus());
        assertTrue(unenrichedResp.getStatusMessage().toLowerCase().contains("enrichment"));

        // Vector-only legacy repository (no Lucene sparse generation, rows in vector_store) still reports LEGACY_INDEX
        JdbcTemplate legacyJdbc = mock(JdbcTemplate.class);
        when(legacyJdbc.queryForObject(anyString(), eq(Boolean.class), eq("repo-legacy-vec"))).thenReturn(Boolean.TRUE);
        CallsService legacyService = new CallsService(callSiteStore, sparseStore, legacyJdbc, null);
        CallLookupResponse legacyResp = legacyService.lookup(ChatRequest.forCalls("execute", "repo-legacy-vec")).getCallLookup();
        assertEquals("LEGACY_INDEX", legacyResp.getStatus());
        assertTrue(legacyResp.getStatusMessage().toLowerCase().contains("reindex"));

        indexingService.indexProject(fixture.toString(), "repo-mismatch", true);
        var extraSparse = sparseStore.stageGeneration("repo-mismatch");
        extraSparse.writeDocuments(List.of());
        sparseStore.publishGeneration(extraSparse);

        CallLookupResponse mismatchResp = service.lookup(ChatRequest.forCalls("execute", "repo-mismatch")).getCallLookup();
        assertEquals("GENERATION_MISMATCH", mismatchResp.getStatus());

        Path currentPtr = callSiteStore.getBaseDir().resolve("repo-mismatch").resolve("CURRENT");
        Files.writeString(currentPtr, "gen-corrupt-missing", StandardCharsets.UTF_8);
        CallLookupResponse corruptResp = service.lookup(ChatRequest.forCalls("execute", "repo-mismatch")).getCallLookup();
        assertEquals("LOOKUP_FAILED", corruptResp.getStatus());
    }

    @Test
    @DisplayName("Spring targets distinguish @Bean factory, constructor DI, instance calls, and @Async(\"...\")")
    void testSpringTargetsAndReindexRefresh() throws IOException {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-spring"));
        indexingService.indexProject(fixture.toString(), "repo-spring", true);

        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);

        CallLookupResponse beanResp = service.lookup(ChatRequest.forCalls("backupTaskExecutor", "repo-spring")).getCallLookup();
        assertEquals("FOUND", beanResp.getStatus());
        assertTrue(beanResp.getRelatedSpringUsages().stream()
                .anyMatch(i -> "BEAN_FACTORY_DEFINITION".equals(i.getKind())
                        && "AsyncConfig".equals(i.getCallerClass())));
        assertTrue(beanResp.getRelatedSpringUsages().stream()
                .anyMatch(i -> "DI_INJECTION".equals(i.getKind())
                        && "HealthCheckController".equals(i.getCallerClass())));
        assertTrue(beanResp.getRelatedSpringUsages().stream()
                .anyMatch(i -> "ASYNC_ANNOTATION_REFERENCE".equals(i.getKind())
                        && "BackupAsyncWorker".equals(i.getCallerClass())));
        assertTrue(beanResp.getRelatedSpringUsages().stream()
                .anyMatch(i -> "getActiveCount".equals(i.getCalleeName())
                        && "HealthCheckController".equals(i.getCallerClass())));
        assertTrue(beanResp.getAnalysisLimits().stream().anyMatch(n -> n.contains("not verified")));

        CallLookupResponse typeResp = service.lookup(ChatRequest.forCalls("ThreadPoolTaskExecutor", "repo-spring")).getCallLookup();
        assertEquals("FOUND", typeResp.getStatus());
        assertTrue(typeResp.getConfirmedCalls().stream()
                .anyMatch(i -> "CONSTRUCTOR_CALL".equals(i.getKind()) && "AsyncConfig".equals(i.getCallerClass())));
        assertTrue(typeResp.getConfirmedCalls().stream()
                .anyMatch(i -> "METHOD_CALL".equals(i.getKind()) && "HealthCheckController".equals(i.getCallerClass())));
        assertTrue(typeResp.getRelatedSpringUsages().stream()
                .anyMatch(i -> "DI_INJECTION".equals(i.getKind()) && "HealthCheckController".equals(i.getCallerClass())));

        writeJava(fixture, "com/example/worker/ExtraCaller.java", """
                package com.example.worker;
                import com.example.backup.BackupJob;
                import com.example.backup.BackupStrategy;
                import com.example.backup.ProcessHolder;
                public class ExtraCaller {
                    public void runExtra(BackupStrategy strategy, BackupJob job, ProcessHolder holder) {
                        strategy.execute(job, holder);
                    }
                }
                """);
        Files.deleteIfExists(fixture.resolve("com/example/worker/ConcreteDirectCaller.java"));

        indexingService.indexProject(fixture.toString(), "repo-spring", true);
        CallLookupResponse refreshed = service.lookup(ChatRequest.forCalls("BackupStrategy.execute", "repo-spring")).getCallLookup();
        assertEquals("FOUND", refreshed.getStatus());
        assertTrue(refreshed.getInterfaceDispatchCandidates().stream()
                .anyMatch(i -> "ExtraCaller".equals(i.getCallerClass())));
        assertTrue(refreshed.getConfirmedCalls().stream()
                .noneMatch(i -> "ConcreteDirectCaller".equals(i.getCallerClass())));
    }

    @Test
    @DisplayName("StreamingIndexingService populates versioned call-site store alongside sparse generation")
    void testStreamingIndexingPopulatesCallSites() throws Exception {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-streaming"));
        List<Path> files = List.of(
                fixture.resolve("com/example/backup/BackupJob.java"),
                fixture.resolve("com/example/backup/ProcessHolder.java"),
                fixture.resolve("com/example/backup/BackupStrategy.java"),
                fixture.resolve("com/example/worker/BackupAsyncWorker.java")
        );

        EmbeddingQueue queue = mock(EmbeddingQueue.class);
        when(queue.getCapacity()).thenReturn(64);
        when(queue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(Set.of());
        when(queue.getPersistedRecordIds(anyString())).thenReturn(Set.of());

        @SuppressWarnings("unchecked")
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(mock(EmbeddingModel.class));

        BatchEmbeddingHelper helper = mock(BatchEmbeddingHelper.class);

        StreamingIndexingService streaming = new StreamingIndexingService(
                parser,
                converter,
                budgetValidator,
                packageSummaryGenerator,
                new LargeRepoIndexingConfig(),
                chunkingConfig,
                queue,
                modelProvider,
                mock(RepositoryManagementService.class),
                helper,
                null,
                sparseStore,
                callSiteExtractor,
                callSiteStore
        );

        streaming.index("repo-stream", fixture, files, "rev1");
        structuralEnrichmentService.enrichWithWorkspace("repo-stream", fixture);
        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);
        CallLookupResponse resp = service.lookup(ChatRequest.forCalls("execute", "repo-stream")).getCallLookup();
        assertEquals("FOUND", resp.getStatus());
        assertTrue(resp.getInterfaceDispatchCandidates().stream()
                .anyMatch(i -> "BackupAsyncWorker".equals(i.getCallerClass())));
    }

    @Test
    @DisplayName("CLI CallsCommand rejects malformed targets before HTTP call, sends ChatMode.CALLS via /api/v1/chat, and Gson roundtrips ChatResponse")
    void testCliCommandAndGsonRoundTrip() throws IOException {
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-cli"));
        indexingService.indexProject(fixture.toString(), "repo-cli", true);
        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);
        ChatResponse realResp = service.lookup(ChatRequest.forCalls("execute", "repo-cli"));

        Gson gson = new Gson();
        String json = gson.toJson(realResp);
        ChatResponse decoded = gson.fromJson(json, ChatResponse.class);
        assertNotNull(decoded.getCallLookup());
        assertEquals("FOUND", decoded.getCallLookup().getStatus());
        assertEquals(
                realResp.getCallLookup().getInterfaceDispatchCandidates().size(),
                decoded.getCallLookup().getInterfaceDispatchCandidates().size());

        ApiClient mockApi = mock(ApiClient.class);
        when(mockApi.ask(any(ChatRequest.class))).thenReturn(decoded);
        ShellContext ctx = new ShellContext();
        ctx.setCurrentRepository("repo-cli");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream oldOut = System.out;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            CallsCommand cmd = new CallsCommand(mockApi, ctx, new ConsoleUI());
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("who", "calls", "execute")));
            verify(mockApi, never()).ask(any());

            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("execute()")));
            verify(mockApi, times(1)).ask(argThat(req ->
                    req.getMode() == ChatMode.CALLS
                            && "execute()".equals(req.getCallTarget())
                            && "repo-cli".equals(req.getRepositoryId())));
        } finally {
            System.setOut(oldOut);
        }

        String rendered = out.toString(StandardCharsets.UTF_8);
        assertTrue(rendered.contains("BackupAsyncWorker"));
        assertTrue(rendered.contains("Supporting Sources"));
    }

    @Test
    @DisplayName("CallSiteExtractor propagates unreadable file failures while preserving valid empty scans")
    void testUnreadableFileFailureDistinguishableFromEmptyScan() throws IOException {
        Path project = tempDir.resolve("repo-empty-and-missing");
        Path emptyClass = project.resolve("com/example/Marker.java");
        writeJava(project, "com/example/Marker.java", """
                package com.example;
                public class Marker {
                }
                """);

        // Valid class with no calls succeeds with empty list
        List<com.shravan.jcode_intelligence.model.calls.CallSiteRecord> validEmpty =
                callSiteExtractor.extractAll(project, List.of(emptyClass), "repo-empty", "g1", null);
        assertTrue(validEmpty.isEmpty());

        // Missing / unreadable file must throw rather than silently returning List.of()
        Path missingFile = project.resolve("com/example/MissingSource.java");
        assertThrows(UncheckedIOException.class, () ->
                callSiteExtractor.extractAll(project, List.of(missingFile), "repo-empty", "g1", null));
    }

    @Test
    @DisplayName("Coordinated publish failure restores prior call-site generation and rolls back un-live dense vectors")
    void testCoordinatedPublishFailureRollsBackCallSiteToPriorGeneration() throws IOException {
        String repoId = "repo-coord-rollback";
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-coord-proj"));

        // Seed initial Stage 1 + Stage 2 generation cleanly
        LuceneGenerationStore spySparse = spy(sparseStore);
        IndexingServiceImpl initialIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, spySparse, callSiteExtractor, callSiteStore,
                null, null, structuralEnrichmentService
        );
        initialIndexer.indexProject(fixture.toString(), repoId, true);
        String gen1CallSiteDir = callSiteStore.getCurrentGeneration(repoId).orElseThrow();
        String gen1SparseDir = spySparse.getCurrentGeneration(repoId).orElseThrow();

        // Simulate sparse publish failure on Stage 1 reindex -> prior Stage 1 + Stage 2 remain untouched
        doThrow(new RuntimeException("Disk full on sparse publish"))
                .when(spySparse).publishGeneration(any(LuceneGenerationStore.StagingSession.class));
        JdbcTemplate trackingJdbc = mock(JdbcTemplate.class);
        RepositoryManagementService mockRepoMgmt = mock(RepositoryManagementService.class);
        IndexingServiceImpl failingReindexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), trackingJdbc,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mockRepoMgmt, new RepositoryConcurrencyManager(),
                null, null, null, null, null, spySparse, callSiteExtractor, callSiteStore
        );

        assertThrows(RuntimeException.class, () -> failingReindexer.indexProject(fixture.toString(), repoId));

        // Call-site store and sparse store remain aligned at gen1
        assertEquals(gen1CallSiteDir, callSiteStore.getCurrentGeneration(repoId).orElse(null));
        assertEquals(gen1SparseDir, spySparse.getCurrentGeneration(repoId).orElse(null));
        assertEquals(CallSiteIndexStore.IndexStatus.READY, callSiteStore.inspectRepository(repoId).status());

        // Dense vectors were deleted both pre-write and on publish rollback (un-live generation cleaned up)
        verify(trackingJdbc, atLeast(2)).update(contains("DELETE FROM vector_store"), eq(repoId));
        verify(mockRepoMgmt).markRepositoryInconsistent(eq(repoId), anyString());
    }

    @Test
    @DisplayName("Reopening call-site store before reindex retains prior generation when sparse publish fails")
    void testCoordinatedPublishFailureRollsBackCallSiteToPriorGenerationAfterStoreReopen() throws IOException {
        String repoId = "repo-coord-reopen";
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-coord-reopen-proj"));

        // Seed initial Stage 1 + Stage 2 generation cleanly with the original store instance
        IndexingServiceImpl initialIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, sparseStore, callSiteExtractor, callSiteStore,
                null, null, structuralEnrichmentService
        );
        initialIndexer.indexProject(fixture.toString(), repoId, true);
        String gen1CallSiteDir = callSiteStore.getCurrentGeneration(repoId).orElseThrow();
        String gen1SparseDir = sparseStore.getCurrentGeneration(repoId).orElseThrow();

        // Simulate application restart by closing and reopening CallSiteIndexStore on the same directory
        Path callSitesDir = callSiteStore.getBaseDir();
        callSiteStore.close();

        LuceneGenerationStore spySparse = spy(sparseStore);
        doThrow(new RuntimeException("Disk full on sparse publish"))
                .when(spySparse).publishGeneration(any(LuceneGenerationStore.StagingSession.class));

        CallSiteIndexStore reopenedCallSiteStore = new CallSiteIndexStore(callSitesDir, spySparse);
        try {
            RepositoryManagementService mockRepoMgmt = mock(RepositoryManagementService.class);
            IndexingServiceImpl failingReindexer = new IndexingServiceImpl(
                    parser, converter, vectorStore, mock(GitService.class), mock(JdbcTemplate.class),
                    packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                    mockRepoMgmt, new RepositoryConcurrencyManager(),
                    null, null, null, null, null, spySparse, callSiteExtractor, reopenedCallSiteStore
            );

            assertThrows(RuntimeException.class, () -> failingReindexer.indexProject(fixture.toString(), repoId));

            // Prior call-site generation must remain intact after restart and be restored on sparse failure
            assertEquals(gen1CallSiteDir, reopenedCallSiteStore.getCurrentGeneration(repoId).orElse(null));
            assertEquals(gen1SparseDir, spySparse.getCurrentGeneration(repoId).orElse(null));
            assertEquals(CallSiteIndexStore.IndexStatus.READY,
                    reopenedCallSiteStore.inspectRepository(repoId).status());
            verify(mockRepoMgmt).markRepositoryInconsistent(eq(repoId), anyString());
        } finally {
            reopenedCallSiteStore.close();
        }
    }

    @Test
    @DisplayName("Failed call-site rollback during sparse publish failure is checked and surfaced explicitly")
    void testCoordinatedPublishHandlesExplicitRollbackFailure() throws IOException {
        String repoId = "repo-coord-rollback-fail";
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-coord-rollback-fail-proj"));

        IndexingServiceImpl initialIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, sparseStore, callSiteExtractor, callSiteStore,
                null, null, structuralEnrichmentService
        );
        initialIndexer.indexProject(fixture.toString(), repoId, true);
        String gen1CallSiteDir = callSiteStore.getCurrentGeneration(repoId).orElseThrow();
        String gen1SparseDir = sparseStore.getCurrentGeneration(repoId).orElseThrow();

        LuceneGenerationStore spySparse = spy(sparseStore);
        doThrow(new RuntimeException("Disk full on sparse publish"))
                .when(spySparse).publishGeneration(any(LuceneGenerationStore.StagingSession.class));

        CallSiteIndexStore spyCallSite = spy(callSiteStore);

        RepositoryManagementService mockRepoMgmt = mock(RepositoryManagementService.class);
        IndexingServiceImpl failingReindexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), mock(JdbcTemplate.class),
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mockRepoMgmt, new RepositoryConcurrencyManager(),
                null, null, null, null, null, spySparse, callSiteExtractor, spyCallSite
        );

        assertThrows(RuntimeException.class,
                () -> failingReindexer.indexProject(fixture.toString(), repoId));
        assertEquals(gen1CallSiteDir, spyCallSite.getCurrentGeneration(repoId).orElse(null));
        assertEquals(gen1SparseDir, spySparse.getCurrentGeneration(repoId).orElse(null));
        verify(spyCallSite, never()).rollbackToGeneration(anyString(), any(), any());
        verify(mockRepoMgmt).markRepositoryInconsistent(eq(repoId), anyString());
    }

    @Test
    @DisplayName("Exception after sparse publish succeeds (during count check) does not roll back call sites or delete live dense vectors")
    void testPostPublishExceptionAfterSparsePublishKeepsCoordinatedStoresLive() throws IOException {
        String repoId = "repo-post-publish-err";
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-post-publish-proj"));

        IndexingServiceImpl initialIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, sparseStore, callSiteExtractor, callSiteStore,
                null, null, structuralEnrichmentService
        );
        initialIndexer.indexProject(fixture.toString(), repoId, true);
        String gen1CallSiteDir = callSiteStore.getCurrentGeneration(repoId).orElseThrow();
        String gen1SparseDir = sparseStore.getCurrentGeneration(repoId).orElseThrow();

        LuceneGenerationStore spySparse = spy(sparseStore);
        doThrow(new RuntimeException("Simulated getDocumentCount I/O blip"))
                .when(spySparse).getDocumentCount(repoId);

        JdbcTemplate trackingJdbc = mock(JdbcTemplate.class);
        RepositoryManagementService mockRepoMgmt = mock(RepositoryManagementService.class);
        IndexingServiceImpl reindexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), trackingJdbc,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mockRepoMgmt, new RepositoryConcurrencyManager(),
                null, null, null, null, null, spySparse, callSiteExtractor, callSiteStore
        );

        assertThrows(RuntimeException.class, () -> reindexer.indexProject(fixture.toString(), repoId));

        String gen2SparseDir = spySparse.getCurrentGeneration(repoId).orElse(null);
        assertNotEquals(gen1SparseDir, gen2SparseDir);
        assertEquals(gen1CallSiteDir, callSiteStore.getCurrentGeneration(repoId).orElse(null));
        assertEquals("READY", structuralEnrichmentService.enrichWithWorkspace(repoId, fixture).getStatus());
        String gen2CallSiteDir = callSiteStore.getCurrentGeneration(repoId).orElse(null);
        assertNotEquals(gen1CallSiteDir, gen2CallSiteDir);
        assertEquals(gen2SparseDir,
                callSiteStore.inspectRepository(repoId).sparseGenerationId(),
                "Call-site and sparse generations must align after Stage 2 enrichment on newly published generation");
        assertEquals(CallSiteIndexStore.IndexStatus.READY, callSiteStore.inspectRepository(repoId).status());
        // Only the pre-write delete should occur; live dense vectors must not be deleted post-publish
        verify(trackingJdbc, times(1)).update(contains("DELETE FROM vector_store"), eq(repoId));
        verify(mockRepoMgmt, never()).markRepositoryInconsistent(eq(repoId), anyString());
    }

    @Test
    @DisplayName("Partial sparse publish failure after CURRENT update checks live pointer and avoids desynchronizing rollback")
    void testPartialSparsePublishAfterCurrentUpdateKeepsCoordinatedStoresLive() throws IOException {
        String repoId = "repo-partial-publish-err";
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-partial-publish-proj"));

        IndexingServiceImpl initialIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, sparseStore, callSiteExtractor, callSiteStore,
                null, null, structuralEnrichmentService
        );
        initialIndexer.indexProject(fixture.toString(), repoId, true);
        String gen1CallSiteDir = callSiteStore.getCurrentGeneration(repoId).orElseThrow();
        String gen1SparseDir = sparseStore.getCurrentGeneration(repoId).orElseThrow();

        LuceneGenerationStore spySparse = spy(sparseStore);
        doAnswer(invocation -> {
            invocation.callRealMethod(); // Updates sparse CURRENT to staged generation
            throw new IOException("Post-CURRENT cleanup/cache error");
        }).when(spySparse).publishGeneration(any(LuceneGenerationStore.StagingSession.class));

        JdbcTemplate trackingJdbc = mock(JdbcTemplate.class);
        RepositoryManagementService mockRepoMgmt = mock(RepositoryManagementService.class);
        IndexingServiceImpl reindexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), trackingJdbc,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mockRepoMgmt, new RepositoryConcurrencyManager(),
                null, null, null, null, null, spySparse, callSiteExtractor, callSiteStore
        );

        assertThrows(RuntimeException.class, () -> reindexer.indexProject(fixture.toString(), repoId));

        String gen2SparseDir = spySparse.getCurrentGeneration(repoId).orElse(null);
        assertNotEquals(gen1SparseDir, gen2SparseDir);
        assertEquals("READY", structuralEnrichmentService.enrichWithWorkspace(repoId, fixture).getStatus());
        String gen2CallSiteDir = callSiteStore.getCurrentGeneration(repoId).orElse(null);
        assertNotEquals(gen1CallSiteDir, gen2CallSiteDir);
        assertEquals(CallSiteIndexStore.IndexStatus.READY, callSiteStore.inspectRepository(repoId).status());
        verify(spySparse, never()).discardGeneration(any());
        // Only the pre-write delete should occur; live dense vectors must not be deleted
        verify(trackingJdbc, times(1)).update(contains("DELETE FROM vector_store"), eq(repoId));
        verify(mockRepoMgmt, never()).markRepositoryInconsistent(eq(repoId), anyString());
    }

    @Test
    @DisplayName("Overloaded method references without disambiguating functional target are recorded as unresolved instead of resolved=true")
    void testOverloadedMethodReferenceFallbackStaysUnresolved() throws IOException {
        Path project = tempDir.resolve("repo-overload-ref");
        writeJava(project, "com/example/OverloadedFmt.java", """
                package com.example;
                public class OverloadedFmt {
                    public static String format(String s) { return s; }
                    public static String format(int i) { return String.valueOf(i); }
                    public Object useAmbiguous() {
                        // Missing target functional interface triggers fallback
                        MissingTargetHolder.accept(OverloadedFmt::format);
                        return null;
                    }
                }
                """);

        indexingService.indexProject(project.toString(), "repo-overload-ref", true);
        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);
        CallLookupResponse resp = service.lookup(ChatRequest.forCalls("OverloadedFmt::format", "repo-overload-ref"))
                .getCallLookup();

        assertEquals("FOUND", resp.getStatus());
        assertTrue(resp.getMethodReferences().isEmpty(), "Ambiguous overload must not be emitted as resolved");
        assertEquals(1, resp.getUnresolvedCandidates().size());
        assertFalse(resp.getUnresolvedCandidates().get(0).isResolved());
        assertTrue(resp.getUnresolvedCandidates().get(0).getNote().toLowerCase().contains("ambiguous"));
    }

    @Test
    @DisplayName("Calls inside method-local and anonymous classes resolve callerChunkId to indexed enclosing chunks while keeping local identity")
    void testLocalAndAnonymousClassCallersResolveSupportingChunks() throws IOException {
        Path project = tempDir.resolve("repo-local-class");
        writeJava(project, "com/example/OuterService.java", """
                package com.example;
                public class OuterService {
                    public void targetOp() {}
                    public void performWithLocalClass() {
                        class LocalHelper {
                            void invokeLocal() {
                                targetOp();
                            }
                        }
                        Runnable r = new Runnable() {
                            @Override
                            public void run() {
                                targetOp();
                            }
                        };
                        new LocalHelper().invokeLocal();
                        r.run();
                    }
                }
                """);

        indexingService.indexProject(project.toString(), "repo-local-class", true);
        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);
        ChatResponse chatResp = service.lookup(ChatRequest.forCalls("OuterService.targetOp", "repo-local-class"));
        CallLookupResponse lookup = chatResp.getCallLookup();

        assertEquals("FOUND", lookup.getStatus());
        assertEquals(2, lookup.getConfirmedCalls().size());
        assertTrue(lookup.getConfirmedCalls().stream()
                .anyMatch(item -> "LocalHelper".equals(item.getCallerClass())
                        && "invokeLocal".equals(item.getCallerMethod())));
        assertFalse(chatResp.getSources().isEmpty(), "Supporting chunks must resolve for local/anonymous callers");
        assertTrue(chatResp.getSources().stream()
                .anyMatch(src -> "OuterService".equals(src.getClassName())
                        && "performWithLocalClass".equals(src.getElementName())));
    }

    @Test
    @DisplayName("Oversized methods fragmented into METHOD_FRAGMENT chunks still resolve in supportingSources")
    void testOversizedFragmentedMethodSupportsCallerChunkLookup() throws IOException {
        Path project = tempDir.resolve("repo-fragmented");
        StringBuilder statements = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            statements.append("        int step").append(i).append(" = ").append(i).append(" + 1;\n");
        }
        statements.append("        fragmentedTarget();\n");
        writeJava(project, "com/example/BigCaller.java", """
                package com.example;
                public class BigCaller {
                    public void fragmentedTarget() {}
                    public int executeHuge() {
                """ + statements + """
                        return 0;
                    }
                }
                """);

        ChunkingConfig smallBudgetConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return 220;
            }

            @Override
            public int getMaxFragmentChars() {
                return 140;
            }
        };
        JavaParser jp = new JavaParserConfig().javaParser();
        MetadataExtractor meta = new MetadataExtractor();
        var smallEstimator = new CharBasedBudgetEstimator(smallBudgetConfig);
        ChunkGenerator smallGen = new ChunkGenerator(
                meta, new ClassSummaryBuilder(),
                new MethodFragmenter(meta, smallEstimator), smallEstimator);
        JavaProjectParser fragmentingParser = new JavaProjectParser(jp, new AstVisitor(smallGen));

        IndexingServiceImpl fragIndexer = new IndexingServiceImpl(
                fragmentingParser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, smallBudgetConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, sparseStore, callSiteExtractor, callSiteStore,
                null, null, structuralEnrichmentService
        );
        fragIndexer.indexProject(project.toString(), "repo-fragmented", true);

        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);
        ChatResponse chatResp = service.lookup(ChatRequest.forCalls("fragmentedTarget", "repo-fragmented"));
        CallLookupResponse lookup = chatResp.getCallLookup();

        assertEquals("FOUND", lookup.getStatus());
        assertEquals(1, lookup.getConfirmedCalls().size());
        assertTrue(chatResp.getSources().stream()
                .anyMatch(src -> "METHOD_FRAGMENT".equals(src.getType())
                        && src.getContent() != null
                        && src.getContent().contains("fragmentedTarget()")),
                "Expected the METHOD_FRAGMENT containing the call site to be returned in supportingSources");
    }

    @Test
    @DisplayName("CallSiteExtractor propagates StackOverflowError as failure while keeping OutOfMemoryError unmasked")
    void testStackOverflowCaughtWhileOutOfMemoryPropagates() throws Exception {
        Path project = tempDir.resolve("repo-errors");
        Path file = project.resolve("com/example/Simple.java");
        writeJava(project, "com/example/Simple.java", """
                package com.example;
                public class Simple {
                    public void helper() {}
                    public void callIt() {
                        helper();
                    }
                }
                """);

        JavaParser mockStackOverflowParser = mock(JavaParser.class);
        when(mockStackOverflowParser.parse(any(Path.class))).thenThrow(new StackOverflowError("Simulated recursion depth"));
        var ctor = CallSiteExtractor.ExtractionContext.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        CallSiteExtractor.ExtractionContext soCtx = (CallSiteExtractor.ExtractionContext) ctor.newInstance(
                project, mockStackOverflowParser, null, "repo-errors", "g1", null);
        IllegalStateException soEx = assertThrows(IllegalStateException.class,
                () -> callSiteExtractor.extractFromFile(soCtx, file));
        assertInstanceOf(StackOverflowError.class, soEx.getCause());

        JavaParser mockOomParser = mock(JavaParser.class);
        when(mockOomParser.parse(any(Path.class))).thenThrow(new OutOfMemoryError("Simulated OOM"));
        CallSiteExtractor.ExtractionContext oomCtx = (CallSiteExtractor.ExtractionContext) ctor.newInstance(
                project, mockOomParser, null, "repo-errors", "g1", null);
        assertThrows(OutOfMemoryError.class, () -> callSiteExtractor.extractFromFile(oomCtx, file));
    }

    @Test
    @DisplayName("StackOverflowError after partial call collection fails extraction and discards staging generation")
    void testStackOverflowAfterCollectingCallRecordDiscardsStagingGeneration() throws Exception {
        Path project = tempDir.resolve("repo-partial-soe");
        Path file = project.resolve("com/example/PartialCaller.java");
        writeJava(project, "com/example/PartialCaller.java", """
                package com.example;
                public class PartialCaller {
                    public void firstTarget() {}
                    public void secondTarget() {}
                    public void execute() {
                        firstTarget();
                    }
                }
                """);

        var realParse = new JavaParserConfig().javaParser().parse(file);
        var spyCu = spy(realParse.getResult().orElseThrow());
        doThrow(new StackOverflowError("Overflow after collecting call record"))
                .when(spyCu).findAll(com.github.javaparser.ast.expr.ObjectCreationExpr.class);

        JavaParser stubParser = mock(JavaParser.class);
        when(stubParser.parse(file)).thenReturn(new com.github.javaparser.ParseResult<>(spyCu, List.of(), null));

        var ctor = CallSiteExtractor.ExtractionContext.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        CallSiteExtractor.ExtractionContext ctx = (CallSiteExtractor.ExtractionContext) ctor.newInstance(
                project, stubParser, null, "repo-partial-soe", "g1", null);

        IllegalStateException directEx = assertThrows(IllegalStateException.class,
                () -> callSiteExtractor.extractFromFile(ctx, file));
        assertInstanceOf(StackOverflowError.class, directEx.getCause());
        assertTrue(directEx.getMessage().contains("1 record(s)"),
                "Expected failure message after partial collection, got: " + directEx.getMessage());

        // End-to-end through Stage 1 + Stage 2 StructuralEnrichmentService:
        // at least one healthy file reaches staging writer before StackOverflowError aborts extraction,
        // cleanup removes stage-* data, FAILED state is settled (not BUILDING), and a retry succeeds.
        writeJava(project, "com/example/HealthyCaller.java", """
                package com.example;
                public class HealthyCaller {
                    private final PartialCaller target = new PartialCaller();
                    public void invoke() {
                        target.firstTarget();
                    }
                }
                """);

        java.util.concurrent.CountDownLatch writerReceivedHealthy = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean throwSoeOnPartial = new java.util.concurrent.atomic.AtomicBoolean(true);

        CallSiteIndexStore callSiteStoreSpy = spy(callSiteStore);
        doAnswer(inv -> {
            Object res = inv.callRealMethod();
            List<?> batch = inv.getArgument(1);
            if (batch != null && !batch.isEmpty()) {
                writerReceivedHealthy.countDown();
            }
            return res;
        }).when(callSiteStoreSpy).addRecords(any(), anyList());

        CallSiteExtractor spyExtractor = spy(callSiteExtractor);
        doAnswer(inv -> {
            Path p = inv.getArgument(1);
            if (throwSoeOnPartial.get() && "PartialCaller.java".equals(p.getFileName().toString())) {
                assertTrue(writerReceivedHealthy.await(5, java.util.concurrent.TimeUnit.SECONDS),
                        "Healthy file must reach staging writer before StackOverflowError triggers");
                throw new StackOverflowError("Overflow during compilation-unit extraction");
            }
            return inv.callRealMethod();
        }).when(spyExtractor).extractFromCompilationUnit(any(), any(), any());

        java.util.Map<String, Object[]> stateRowHolder = new java.util.concurrent.ConcurrentHashMap<>();
        var buildingTokens = new java.util.HashMap<Object, Object>();
        JdbcTemplate stateJdbc = new JdbcTemplate() {
            @Override
            public void execute(String sql) {}

            @Override
            public synchronized int update(String sql, Object... args) {
                if (sql.contains("INSERT INTO repository_enrichment_state")) {
                    stateRowHolder.put((String) args[0], new Object[]{
                            args[0], args[1], args[2], args[3], args[4], args[5],
                            "ABSENT", null, null, null, null, java.sql.Timestamp.from(java.time.Instant.now()), "IDLE", null,
                            args.length > 6 ? args[6] : null});
                    return 1;
                }
                if (sql.contains("building_attempt_token = ?,")) {
                    Object[] r = stateRowHolder.get(args[1]);
                    String curAttempt = r != null && r[12] != null ? (String) r[12] : "IDLE";
                    if (r != null && args[2].equals(r[1]) && !"BUILDING".equals(r[6]) && !"BUILDING".equals(curAttempt)) {
                        boolean alreadyPublished = "READY".equals(r[6]) || "DEGRADED".equals(r[6]);
                        if (!alreadyPublished) {
                            r[6] = "BUILDING";
                            r[9] = null;
                        }
                        r[10] = java.sql.Timestamp.from(java.time.Instant.now());
                        r[11] = java.sql.Timestamp.from(java.time.Instant.now());
                        r[12] = "BUILDING";
                        r[13] = null;
                        buildingTokens.put(args[1], args[0]);
                        return 1;
                    }
                    return 0;
                }
                if (sql.contains("SET enrichment_status = ?")) {
                    Object[] r = stateRowHolder.get(args[5]);
                    if (r != null && args[6].equals(r[1])) {
                        r[6] = args[0];
                        r[7] = args[1];
                        r[8] = args[2];
                        r[9] = args[3];
                        r[11] = java.sql.Timestamp.from(java.time.Instant.now());
                        r[12] = "SUCCEEDED";
                        r[13] = args[4];
                        return 1;
                    }
                    return 0;
                }
                if (sql.contains("attempt_status = 'FAILED'") && sql.contains("WHERE repository_id = ?")) {
                    Object[] r = stateRowHolder.get(args[2]);
                    if (r != null && args[3].equals(r[1])) {
                        String normSql = sql.replaceAll("\\s+", " ").trim().toLowerCase(java.util.Locale.ROOT);
                        String whereClause = normSql.substring(normSql.indexOf(" where "));
                        if (args.length == 5) {
                            assertTrue(whereClause.contains("attempt_status = 'building'")
                                            && whereClause.contains("building_attempt_token = ?"),
                                    "Expected SQL WHERE clause to enforce attempt_status='BUILDING' and building_attempt_token=?, got: " + sql);
                            if (!("BUILDING".equals(r[12]))
                                    || !args[4].equals(buildingTokens.get(args[2]))) {
                                return 0;
                            }
                        }
                        if (sql.contains("enrichment_status <> 'BUILDING'")
                                && (("BUILDING".equals(r[6])) || ("BUILDING".equals(r[12])))) {
                            return 0;
                        }
                        buildingTokens.remove(args[2]);
                        boolean alreadyPublished = "READY".equals(r[6]) || "DEGRADED".equals(r[6]);
                        if (!alreadyPublished) {
                            r[6] = "FAILED";
                            r[9] = args[0];
                        }
                        r[11] = java.sql.Timestamp.from(java.time.Instant.now());
                        r[12] = "FAILED";
                        r[13] = args[1];
                        return 1;
                    }
                }
                return 0;
            }

            @Override
            public synchronized <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
                Object[] r = stateRowHolder.get(args[0]);
                if (r == null) {
                    return List.of();
                }
                try {
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getString("repository_id")).thenReturn((String) r[0]);
                    when(rs.getString("sparse_generation_id")).thenReturn((String) r[1]);
                    when(rs.getString("source_type")).thenReturn((String) r[2]);
                    when(rs.getString("source_location")).thenReturn((String) r[3]);
                    when(rs.getString("git_branch")).thenReturn((String) r[4]);
                    when(rs.getString("commit_sha")).thenReturn((String) r[5]);
                    when(rs.getString("workspace_fingerprint")).thenReturn((String) r[14]);
                    when(rs.getString("enrichment_status")).thenReturn((String) r[6]);
                    when(rs.getString("call_sites_generation_id")).thenReturn((String) r[7]);
                    when(rs.getString("graph_generation_id")).thenReturn((String) r[8]);
                    when(rs.getString("last_error")).thenReturn((String) r[9]);
                    when(rs.getTimestamp("started_at")).thenReturn((java.sql.Timestamp) r[10]);
                    when(rs.getTimestamp("updated_at")).thenReturn((java.sql.Timestamp) r[11]);
                    when(rs.getString("attempt_status")).thenReturn((String) r[12]);
                    when(rs.getString("attempt_error")).thenReturn((String) r[13]);
                    return List.of(rowMapper.mapRow(rs, 0));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };
        RepositoryEnrichmentStateStore soeStateStore = new RepositoryEnrichmentStateStore(
                stateJdbc,
                new org.springframework.transaction.PlatformTransactionManager() {
                    @Override public org.springframework.transaction.TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition def) {
                        return new org.springframework.transaction.support.SimpleTransactionStatus();
                    }
                    @Override public void commit(org.springframework.transaction.TransactionStatus status) {}
                    @Override public void rollback(org.springframework.transaction.TransactionStatus status) {}
                });

        RepositoryConcurrencyManager soeCm = new RepositoryConcurrencyManager();
        IndexingServiceImpl partialIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mock(RepositoryManagementService.class), soeCm,
                null, null, null, null, null, sparseStore, null, null, null, soeStateStore, null
        );
        partialIndexer.indexProject(project.toString(), "repo-partial-soe");
        String sparseGen = sparseStore.getCurrentGeneration("repo-partial-soe").orElseThrow();

        StructuralEnrichmentService failingEnricher = new StructuralEnrichmentService(
                soeCm,
                soeStateStore,
                sparseStore,
                new Stage1ChunkHydrator(sparseStore, null, new EmbeddingQueueConfig(), new LuceneDocumentMapper(), retrievalConfig),
                spyExtractor,
                callSiteStoreSpy,
                null,
                null,
                mock(GitService.class),
                new JavaSourceDiscovery()
        );
        assertThrows(StackOverflowError.class,
                () -> failingEnricher.enrichWithWorkspace("repo-partial-soe", project));
        assertTrue(writerReceivedHealthy.getCount() == 0,
                "HealthyCaller must have written staged records before StackOverflowError aborted Stage 2");

        // Cleanup removes staged stage-* data, settles FAILED (never BUILDING), and leaves no active call-site generation
        Path repoCallSiteDir = tempDir.resolve("call-sites").resolve("repo-partial-soe");
        if (Files.exists(repoCallSiteDir)) {
            try (var stream = Files.list(repoCallSiteDir)) {
                List<Path> leftoverStage = stream.filter(p -> p.getFileName().toString().startsWith("stage-")).toList();
                assertTrue(leftoverStage.isEmpty(), "Staged call-site directories must be removed after failure: " + leftoverStage);
            }
        }
        assertTrue(callSiteStoreSpy.getCurrentGeneration("repo-partial-soe").isEmpty(),
                "Partial call-site generation must not be published on extraction failure");
        assertEquals(com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.FAILED,
                soeStateStore.getEffectiveStatus("repo-partial-soe", sparseGen),
                "Failed Stage 2 run must not remain in BUILDING status");
        CallsService service = new CallsService(callSiteStoreSpy, sparseStore, null, null,
                new com.shravan.jcode_intelligence.llm.ResponseFormatter(), new IntentRetrievalConfig(), "vector_store", soeStateStore);
        CallLookupResponse lookup = service.lookup(ChatRequest.forCalls("PartialCaller.firstTarget", "repo-partial-soe"))
                .getCallLookup();
        assertEquals("ENRICHMENT_REQUIRED", lookup.getStatus(),
                "Failed Stage 2 must report ENRICHMENT_REQUIRED rather than NO_CALLERS");

        // Subsequent retry completes cleanly
        throwSoeOnPartial.set(false);
        var retryResp = failingEnricher.enrichWithWorkspace("repo-partial-soe", project);
        assertEquals("READY", retryResp.getStatus());
        assertEquals(com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.READY,
                soeStateStore.getEffectiveStatus("repo-partial-soe", sparseGen));
        CallLookupResponse retryLookup = service.lookup(ChatRequest.forCalls("PartialCaller.firstTarget", "repo-partial-soe"))
                .getCallLookup();
        assertEquals("FOUND", retryLookup.getStatus());
    }

    @Test
    @DisplayName("Unknown sparse CURRENT pointer status avoids destructive rollback of dense or call-site state")
    void testUnknownSparseLiveStateSkipsDestructiveRollback() throws IOException {
        String repoId = "repo-unknown-sparse-state";
        Path fixture = createResilientStyleFixture(tempDir.resolve("repo-unknown-sparse-proj"));

        IndexingServiceImpl initialIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, sparseStore, callSiteExtractor, callSiteStore
        );
        initialIndexer.indexProject(fixture.toString(), repoId);

        LuceneGenerationStore spySparse = spy(sparseStore);
        doThrow(new RuntimeException("Simulated publish error"))
                .when(spySparse).publishGeneration(any(LuceneGenerationStore.StagingSession.class));
        doThrow(new RuntimeException("CURRENT check I/O failure"))
                .when(spySparse).getCurrentGeneration(repoId);

        JdbcTemplate trackingJdbc = mock(JdbcTemplate.class);
        RepositoryManagementService mockRepoMgmt = mock(RepositoryManagementService.class);
        IndexingServiceImpl reindexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), trackingJdbc,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, chunkingConfig,
                mockRepoMgmt, new RepositoryConcurrencyManager(),
                null, null, null, null, null, spySparse, callSiteExtractor, callSiteStore
        );

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> reindexer.indexProject(fixture.toString(), repoId));
        assertTrue(ex.getMessage().contains("unknown"), ex.getMessage());

        verify(spySparse, never()).discardGeneration(any());
        verify(trackingJdbc, times(1)).update(contains("DELETE FROM vector_store"), eq(repoId));
        verify(mockRepoMgmt).markRepositoryInconsistent(eq(repoId), contains("unknown"));
    }

    @Test
    @DisplayName("Overloaded method ref assignability matches Integer->Number and rejects unrelated Object candidates")
    void testOverloadedMethodRefAssignabilityAndObjectHandling() throws Exception {
        Path project = tempDir.resolve("repo-overload-assignable");
        Path file = project.resolve("com/example/Converters.java");
        writeJava(project, "com/example/Converters.java", """
                package com.example;
                import java.util.function.Function;
                public class Converters {
                    public static String render(Number n) { return String.valueOf(n); }
                    public static String render(String s) { return s; }
                    public static String strict(String s) { return s; }
                    public static String strict(Integer i) { return String.valueOf(i); }
                    public void use() {
                        Function<Integer, String> intToStr = Converters::render;
                        Function<Object, String> objToStr = Converters::strict;
                    }
                }
                """);

        var combined = new com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver(
                new com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver(project),
                new com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver(false));
        var delegateResolver = new com.github.javaparser.symbolsolver.JavaSymbolSolver(combined);
        com.github.javaparser.resolution.SymbolResolver fallbackTriggerResolver = new com.github.javaparser.resolution.SymbolResolver() {
            @Override
            public <T> T resolveDeclaration(com.github.javaparser.ast.Node node, Class<T> resultClass) {
                if (node instanceof com.github.javaparser.ast.expr.MethodReferenceExpr) {
                    throw new RuntimeException("Force method reference fallback");
                }
                return delegateResolver.resolveDeclaration(node, resultClass);
            }

            @Override
            public <T> T toResolvedType(com.github.javaparser.ast.type.Type javaparserType, Class<T> resultClass) {
                return delegateResolver.toResolvedType(javaparserType, resultClass);
            }

            @Override
            public com.github.javaparser.resolution.types.ResolvedType calculateType(com.github.javaparser.ast.expr.Expression expression) {
                return delegateResolver.calculateType(expression);
            }

            @Override
            public com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration toTypeDeclaration(com.github.javaparser.ast.Node node) {
                return delegateResolver.toTypeDeclaration(node);
            }
        };
        var cfg = new com.github.javaparser.ParserConfiguration()
                .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(fallbackTriggerResolver);
        JavaParser customParser = new JavaParser(cfg);

        var ctor = CallSiteExtractor.ExtractionContext.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        CallSiteExtractor.ExtractionContext ctx = (CallSiteExtractor.ExtractionContext) ctor.newInstance(
                project, customParser, combined, "repo-assign", "g1", null);

        List<com.shravan.jcode_intelligence.model.calls.CallSiteRecord> collected =
                callSiteExtractor.extractFromFile(ctx, file);
        var methodRefs = collected.stream()
                .filter(r -> "render".equals(r.calleeName()) || "strict".equals(r.calleeName()))
                .toList();

        var renderRec = methodRefs.stream().filter(r -> "render".equals(r.calleeName())).findFirst().orElseThrow();
        assertTrue(renderRec.resolved(), "Integer -> Number should disambiguate render(Number)");
        assertEquals(List.of("Number"), renderRec.calleeParamTypesSimple());

        var strictRec = methodRefs.stream().filter(r -> "strict".equals(r.calleeName())).findFirst().orElseThrow();
        assertFalse(strictRec.resolved(),
                "Function<Object, String> must not falsely resolve strict(String)/strict(Integer)");
    }

    @Test
    @DisplayName("Initializer-local classes link callerChunkId to indexed enclosing type chunk while keeping local identity")
    void testInitializerLocalClassLinksToEnclosingTypeChunk() throws IOException {
        Path project = tempDir.resolve("repo-init-local");
        writeJava(project, "com/example/InitOwner.java", """
                package com.example;
                public class InitOwner {
                    public static void initTarget() {}
                    static {
                        class InitHelper {
                            void runInit() {
                                initTarget();
                            }
                        }
                        new InitHelper().runInit();
                    }
                }
                """);

        indexingService.indexProject(project.toString(), "repo-init-local", true);
        CallsService service = new CallsService(callSiteStore, sparseStore, null, null);
        ChatResponse chatResp = service.lookup(ChatRequest.forCalls("InitOwner.initTarget", "repo-init-local"));
        CallLookupResponse lookup = chatResp.getCallLookup();

        assertEquals("FOUND", lookup.getStatus());
        assertEquals(1, lookup.getConfirmedCalls().size());
        assertEquals("InitHelper", lookup.getConfirmedCalls().get(0).getCallerClass());
        assertEquals("runInit", lookup.getConfirmedCalls().get(0).getCallerMethod());
        assertEquals("com.example.InitOwner::CLASS", lookup.getConfirmedCalls().get(0).getCallerChunkId());
        assertFalse(chatResp.getSources().isEmpty(),
                "Enclosing InitOwner::CLASS supporting chunk must be retrieved");
    }

    @Test
    @DisplayName("StackOverflowError in explicit constructor super() propagates instead of being silently dropped")
    void testStackOverflowInExplicitConstructorInvocationPropagates() throws Exception {
        Path project = tempDir.resolve("repo-super-soe");
        Path file = project.resolve("com/example/Child.java");
        writeJava(project, "com/example/Child.java", """
                package com.example;
                public class Child extends Base {
                    public Child(String arg) {
                        super(arg);
                    }
                }
                """);

        com.github.javaparser.resolution.SymbolResolver soResolver = new com.github.javaparser.resolution.SymbolResolver() {
            @Override
            public <T> T resolveDeclaration(com.github.javaparser.ast.Node node, Class<T> resultClass) {
                if (node instanceof com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt) {
                    throw new StackOverflowError("Simulated super() SOE");
                }
                return null;
            }

            @Override
            public <T> T toResolvedType(com.github.javaparser.ast.type.Type javaparserType, Class<T> resultClass) {
                return null;
            }

            @Override
            public com.github.javaparser.resolution.types.ResolvedType calculateType(com.github.javaparser.ast.expr.Expression expression) {
                return null;
            }

            @Override
            public com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration toTypeDeclaration(com.github.javaparser.ast.Node node) {
                return null;
            }
        };
        var cfg = new com.github.javaparser.ParserConfiguration()
                .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(soResolver);
        JavaParser customParser = new JavaParser(cfg);

        var ctor = CallSiteExtractor.ExtractionContext.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        CallSiteExtractor.ExtractionContext ctx = (CallSiteExtractor.ExtractionContext) ctor.newInstance(
                project, customParser, null, "repo-super-soe", "g1", null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> callSiteExtractor.extractFromFile(ctx, file));
        assertInstanceOf(StackOverflowError.class, ex.getCause());
    }

    @Test
    @DisplayName("Supporting lookup paginates past Lucene fragment cap and falls back to DB when line coverage is missing")
    void testSupportingLookupPastFragmentCapAndIncompleteCoverageFallback() throws IOException {
        // Part 1: Real Lucene store with >55 METHOD_FRAGMENT chunks where call is in trailing fragment beyond single-page cap (50)
        Path project = tempDir.resolve("repo-many-fragments");
        StringBuilder statements = new StringBuilder();
        for (int i = 0; i < 180; i++) {
            statements.append("        int varStep").append(i).append(" = ").append(i).append(" * 2;\n");
        }
        statements.append("        lateFragmentTarget();\n");
        writeJava(project, "com/example/HugeCaller.java", """
                package com.example;
                public class HugeCaller {
                    public void lateFragmentTarget() {}
                    public int runManyLines() {
                """ + statements + """
                        return 1;
                    }
                }
                """);

        ChunkingConfig tinyFragmentConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return 160;
            }

            @Override
            public int getMaxFragmentChars() {
                return 90;
            }
        };
        JavaParser jp = new JavaParserConfig().javaParser();
        MetadataExtractor meta = new MetadataExtractor();
        var tinyEstimator = new CharBasedBudgetEstimator(tinyFragmentConfig);
        ChunkGenerator tinyGen = new ChunkGenerator(
                meta, new ClassSummaryBuilder(),
                new MethodFragmenter(meta, tinyEstimator), tinyEstimator);
        JavaProjectParser tinyFragParser = new JavaProjectParser(jp, new AstVisitor(tinyGen));

        IndexingServiceImpl fragIndexer = new IndexingServiceImpl(
                tinyFragParser, converter, vectorStore, mock(GitService.class), jdbcTemplate,
                packageSummaryGenerator, statisticsCalculator, budgetValidator, tinyFragmentConfig,
                mock(RepositoryManagementService.class), new RepositoryConcurrencyManager(),
                null, null, null, null, null, sparseStore, callSiteExtractor, callSiteStore,
                null, null, structuralEnrichmentService
        );
        fragIndexer.indexProject(project.toString(), "repo-many-fragments", true);

        CallsService sparseOnlyService = new CallsService(callSiteStore, sparseStore, null, null);
        ChatResponse sparseResp = sparseOnlyService.lookup(
                ChatRequest.forCalls("lateFragmentTarget", "repo-many-fragments"));
        assertEquals("FOUND", sparseResp.getCallLookup().getStatus());
        String parentCallableId = sparseResp.getCallLookup().getConfirmedCalls().get(0).getCallerChunkId();
        List<Document> allFragments = sparseStore.lookupByChunkIds("repo-many-fragments", List.of(parentCallableId));
        assertTrue(allFragments.size() > 50,
                "Fixture should produce >50 fragments to exceed single-page cap, got " + allFragments.size());
        assertTrue(sparseResp.getSources().stream()
                .anyMatch(src -> src.getContent() != null && src.getContent().contains("lateFragmentTarget()")),
                "Trailing fragment beyond Lucene single-page cap must be returned in supportingSources");

        // Part 2: If sparse returns only an earlier fragment that does not cover callLine, CallsService must fall back to DB
        int callLine = sparseResp.getCallLookup().getConfirmedCalls().get(0).getLine();
        Document earlyOnlyFrag = new Document(
                "early-doc",
                "int early = 0;",
                java.util.Map.of(
                        "type", "METHOD_FRAGMENT",
                        "repositoryId", "repo-many-fragments",
                        "className", "HugeCaller",
                        "elementName", "runManyLines",
                        "chunkId", parentCallableId + "#fragment1",
                        "parentCallableId", parentCallableId,
                        "startLine", 1,
                        "endLine", 5
                ));
        Document coveringDbFrag = new Document(
                "db-covering-doc",
                "lateFragmentTarget();",
                java.util.Map.of(
                        "type", "METHOD_FRAGMENT",
                        "repositoryId", "repo-many-fragments",
                        "className", "HugeCaller",
                        "elementName", "runManyLines",
                        "chunkId", parentCallableId + "#fragmentLast",
                        "parentCallableId", parentCallableId,
                        "startLine", Math.max(6, callLine - 1),
                        "endLine", callLine + 1
                ));

        LuceneGenerationStore partialSparse = mock(LuceneGenerationStore.class);
        when(partialSparse.getCurrentGeneration("repo-many-fragments"))
                .thenReturn(sparseStore.getCurrentGeneration("repo-many-fragments"));
        when(partialSparse.hasIndex("repo-many-fragments")).thenReturn(true);
        when(partialSparse.isGenerationReady("repo-many-fragments")).thenReturn(true);
        when(partialSparse.lookupByChunkIds(eq("repo-many-fragments"), anyList()))
                .thenReturn(List.of(earlyOnlyFrag));

        JdbcTemplate mockDb = mock(JdbcTemplate.class);
        when(mockDb.queryForObject(anyString(), eq(Boolean.class), eq("repo-many-fragments")))
                .thenReturn(Boolean.TRUE);
        when(mockDb.query(anyString(), any(org.springframework.jdbc.core.PreparedStatementSetter.class),
                any(org.springframework.jdbc.core.RowMapper.class)))
                .thenReturn(List.of(coveringDbFrag));

        CallsService fallbackService = new CallsService(callSiteStore, partialSparse, mockDb, null);
        ChatResponse fallbackResp = fallbackService.lookup(
                ChatRequest.forCalls("lateFragmentTarget", "repo-many-fragments"));

        verify(mockDb).query(anyString(), any(org.springframework.jdbc.core.PreparedStatementSetter.class),
                any(org.springframework.jdbc.core.RowMapper.class));
        assertTrue(fallbackResp.getSources().stream()
                .anyMatch(src -> src.getContent() != null && src.getContent().contains("lateFragmentTarget()")),
                "DB fallback must run when sparse fragments miss the call line");
    }

    private Path createResilientStyleFixture(Path root) throws IOException {
        Files.createDirectories(root);
        writeJava(root, "com/example/backup/BackupJob.java", """
                package com.example.backup;
                public class BackupJob {
                    private String id;
                    public BackupJob() {}
                    public String getId() { return id; }
                }
                """);
        writeJava(root, "com/example/backup/ProcessHolder.java", """
                package com.example.backup;
                public class ProcessHolder {
                }
                """);
        writeJava(root, "com/example/backup/BackupStrategy.java", """
                package com.example.backup;
                public interface BackupStrategy {
                    void execute(BackupJob job, ProcessHolder processHolder);
                    String getSupportedType();
                }
                """);
        writeJava(root, "com/example/backup/MongoBackupStrategy.java", """
                package com.example.backup;
                public class MongoBackupStrategy implements BackupStrategy {
                    @Override
                    public void execute(BackupJob job, ProcessHolder processHolder) {}
                    @Override
                    public String getSupportedType() { return "MONGO"; }
                }
                """);
        writeJava(root, "com/example/backup/MySqlBackupStrategy.java", """
                package com.example.backup;
                public class MySqlBackupStrategy implements BackupStrategy {
                    @Override
                    public void execute(BackupJob job, ProcessHolder processHolder) {}
                    @Override
                    public String getSupportedType() { return "MYSQL"; }
                }
                """);
        writeJava(root, "com/example/backup/BackupService.java", """
                package com.example.backup;
                public class BackupService {
                    public void execute(String jobId) {
                        // fakeCommentOnlyCall();
                        String msg = "fakeCommentOnlyCall()";
                    }
                    public void run() {
                        execute("job-1");
                    }
                }
                """);
        writeJava(root, "com/example/worker/BackupAsyncWorker.java", """
                package com.example.worker;
                import com.example.backup.BackupJob;
                import com.example.backup.BackupStrategy;
                import com.example.backup.ProcessHolder;
                import java.util.concurrent.CompletableFuture;
                import org.springframework.scheduling.annotation.Async;
                import org.springframework.stereotype.Component;

                @Component
                public class BackupAsyncWorker {
                    @Async("backupTaskExecutor")
                    public void performBackupAsync(BackupStrategy strategy, BackupJob job, ProcessHolder processHolder) {
                        executeBackupWithTimeout(strategy, job, processHolder);
                    }

                    public void executeBackupWithTimeout(BackupStrategy strategy, BackupJob job, ProcessHolder processHolder) {
                        Runnable task = () -> strategy.execute(job, processHolder);
                        CompletableFuture.runAsync(task);
                    }

                    public void retryExecute(int remaining) {
                        if (remaining > 0) {
                            retryExecute(remaining - 1);
                        }
                    }

                    public void triggerUnresolved(MissingExternalType dep) {
                        dep.externalPing();
                    }
                }
                """);
        writeJava(root, "com/example/worker/ConcreteDirectCaller.java", """
                package com.example.worker;
                import com.example.backup.BackupJob;
                import com.example.backup.MongoBackupStrategy;
                import com.example.backup.ProcessHolder;
                public class ConcreteDirectCaller {
                    public void runMongo(MongoBackupStrategy mongoStrategy, BackupJob job, ProcessHolder holder) {
                        mongoStrategy.execute(job, holder);
                    }
                }
                """);
        writeJava(root, "com/example/worker/ReferenceCaller.java", """
                package com.example.worker;
                import com.example.backup.BackupJob;
                import com.example.backup.BackupStrategy;
                import com.example.backup.ProcessHolder;
                import java.util.function.Supplier;
                public class ReferenceCaller {
                    @FunctionalInterface
                    interface TriOp {
                        void accept(BackupStrategy s, BackupJob j, ProcessHolder p);
                    }
                    public TriOp strategyMethodRef() {
                        return BackupStrategy::execute;
                    }
                    public Supplier<BackupJob> jobConstructorRef() {
                        return BackupJob::new;
                    }
                }
                """);
        writeJava(root, "com/example/config/ThreadPoolTaskExecutor.java", """
                package com.example.config;
                public class ThreadPoolTaskExecutor {
                    public void setCorePoolSize(int size) {}
                    public int getActiveCount() { return 0; }
                }
                """);
        writeJava(root, "com/example/config/AsyncConfig.java", """
                package com.example.config;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                public class AsyncConfig {
                    @Bean(name = "backupTaskExecutor")
                    public ThreadPoolTaskExecutor backupTaskExecutor() {
                        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
                        executor.setCorePoolSize(4);
                        return executor;
                    }
                }
                """);
        writeJava(root, "com/example/api/HealthCheckController.java", """
                package com.example.api;
                import com.example.config.ThreadPoolTaskExecutor;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class HealthCheckController {
                    private final ThreadPoolTaskExecutor backupTaskExecutor;
                    public HealthCheckController(ThreadPoolTaskExecutor backupTaskExecutor) {
                        this.backupTaskExecutor = backupTaskExecutor;
                    }
                    public int activeBackups() {
                        return backupTaskExecutor.getActiveCount();
                    }
                }
                """);
        return root;
    }

    @Test
    @DisplayName("CallSiteExtractor records scope static receiverType for non-cheap scopes on resolved inherited calls")
    void testNonCheapScopeRecordsStaticReceiverTypeOnInheritedMethodCall() throws Exception {
        Path project = tempDir.resolve("repo-noncheap-receiver");
        writeJava(project, "com/example/Base.java", """
                package com.example;
                public class Base {
                    public void inheritedWork() {}
                }
                """);
        writeJava(project, "com/example/Sub.java", """
                package com.example;
                public class Sub extends Base {}
                """);
        writeJava(project, "com/example/Caller.java", """
                package com.example;
                public class Caller {
                    private Sub getSub() { return new Sub(); }
                    public void invoke(Sub cheap) {
                        cheap.inheritedWork();
                        getSub().inheritedWork();
                    }
                }
                """);

        Path callerFile = project.resolve("com/example/Caller.java");
        var roots = com.shravan.jcode_intelligence.parser.TypeSolverSupport.inferSourceRoots(
                project, List.of(
                        project.resolve("com/example/Base.java"),
                        project.resolve("com/example/Sub.java"),
                        callerFile));
        JavaParser parser = new JavaParser(new com.github.javaparser.ParserConfiguration()
                .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(new com.github.javaparser.symbolsolver.JavaSymbolSolver(
                        com.shravan.jcode_intelligence.parser.TypeSolverSupport.createTypeSolver(roots))));

        var ctor = CallSiteExtractor.ExtractionContext.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        CallSiteExtractor.ExtractionContext ctx = (CallSiteExtractor.ExtractionContext) ctor.newInstance(
                project, parser, null, "repo-noncheap-receiver", "g1", null);

        var records = callSiteExtractor.extractFromFile(ctx, callerFile);
        var inheritedCalls = records.stream()
                .filter(r -> "inheritedWork".equals(r.calleeName()))
                .toList();
        assertEquals(2, inheritedCalls.size());
        for (var rec : inheritedCalls) {
            assertEquals("com.example.Base", rec.calleeOwnerFqn());
            assertEquals("com.example.Sub", rec.receiverTypeFqn(),
                    "Both cheap and non-cheap scopes must record static scope type in receiverTypeFqn");
            assertEquals("Sub", rec.receiverTypeSimple());
        }
    }

    @Test
    @DisplayName("CallsService surfaces PROVENANCE_MISSING Stage 1 re-index guidance before generic ENRICHMENT_REQUIRED while keeping ABSENT guidance intact")
    void testProvenanceMissingReportedBeforeGenericEnrichmentRequired() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("calls-prov-sparse").toString());
        rc.setSparseEnabled(true);
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("calls-prov-cs"), luceneStore);
        com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore stateStore =
                mock(com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore.class);

        try {
            // Live sparse index without call sites -> CallSiteIndexStore returns ENRICHMENT_REQUIRED
            LuceneGenerationStore.StagingSession st = luceneStore.stageGeneration("repo-prov-missing");
            String sparseGen = st.getGenerationName();
            st.writeDocuments(List.of(new Document("c1", "void a() {}", java.util.Map.of(
                    "repositoryId", "repo-prov-missing", "generationId", sparseGen,
                    "filePath", "src/A.java", "chunkId", "com.acme.A::METHOD::a()"))));
            luceneStore.publishGeneration(st);

            com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState pmState =
                    new com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState(
                            "repo-prov-missing", sparseGen, null, null, null, null, null,
                            com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.PROVENANCE_MISSING,
                            null, null, "Manifest missing", null, java.time.Instant.now());
            when(stateStore.findByRepositoryId("repo-prov-missing")).thenReturn(java.util.Optional.of(pmState));
            when(stateStore.getEffectiveStatus("repo-prov-missing", sparseGen))
                    .thenReturn(com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.PROVENANCE_MISSING);

            CallsService service = new CallsService(
                    csStore, luceneStore, null, null,
                    new ResponseFormatter(), new IntentRetrievalConfig(), "vector_store", stateStore);

            ChatResponse pmResponse = service.lookup(ChatRequest.forCalls("A.a", "repo-prov-missing"));
            assertEquals("ENRICHMENT_REQUIRED", pmResponse.getCallLookup().getStatus());
            assertTrue(pmResponse.getAnswer().contains("Stage 1 source provenance is missing")
                    && pmResponse.getAnswer().contains("Re-index Stage 1 to restore provenance"),
                    "PROVENANCE_MISSING must surface Stage 1 re-index guidance, got: " + pmResponse.getAnswer());

            // ABSENT repository keeps ordinary structural enrichment message
            LuceneGenerationStore.StagingSession stAbs = luceneStore.stageGeneration("repo-absent");
            String absGen = stAbs.getGenerationName();
            stAbs.writeDocuments(List.of(new Document("c2", "void b() {}", java.util.Map.of(
                    "repositoryId", "repo-absent", "generationId", absGen,
                    "filePath", "src/B.java", "chunkId", "com.acme.B::METHOD::b()"))));
            luceneStore.publishGeneration(stAbs);
            com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState absentState =
                    new com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState(
                            "repo-absent", absGen, null, null, null, null, null,
                            com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.ABSENT,
                            null, null, null, null, java.time.Instant.now());
            when(stateStore.findByRepositoryId("repo-absent")).thenReturn(java.util.Optional.of(absentState));
            when(stateStore.getEffectiveStatus("repo-absent", absGen))
                    .thenReturn(com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.ABSENT);

            ChatResponse absResponse = service.lookup(ChatRequest.forCalls("B.b", "repo-absent"));
            assertEquals("ENRICHMENT_REQUIRED", absResponse.getCallLookup().getStatus());
            assertTrue(absResponse.getAnswer().contains("Run structural enrichment first"),
                    "Ordinarily unenriched ABSENT repo must keep enrichment message, got: " + absResponse.getAnswer());
        } finally {
            csStore.close();
            luceneStore.close();
        }
    }

    private void writeJava(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
