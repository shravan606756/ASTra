package com.shravan.jcode_intelligence.enrichment;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.config.VectorStoreConfig;
import com.shravan.jcode_intelligence.controller.BenchmarkController;
import com.shravan.jcode_intelligence.dto.request.BenchmarkRequest;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.dto.request.ChatRequest;
import com.shravan.jcode_intelligence.dto.response.CallLookupResponse;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.llm.LLMClient;
import com.shravan.jcode_intelligence.llm.PromptBuilder;
import com.shravan.jcode_intelligence.llm.PromptRouter;
import com.shravan.jcode_intelligence.llm.PromptTemplateLoader;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkSuite;
import com.shravan.jcode_intelligence.model.benchmark.RelevantChunkDefinition;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.service.ArchitectureAnalyzer;
import com.shravan.jcode_intelligence.service.ArchitectureContextBuilder;
import com.shravan.jcode_intelligence.service.BenchmarkDatasetProvider;
import com.shravan.jcode_intelligence.service.QueryIntentClassifier;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.RetrievalBenchmark;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.RetrievalEvaluator;
import com.shravan.jcode_intelligence.service.RetrievalReranker;
import com.shravan.jcode_intelligence.service.RetrievalService;
import com.shravan.jcode_intelligence.service.RetrievalStrategySelector;
import com.shravan.jcode_intelligence.service.SymbolExtractor;
import com.shravan.jcode_intelligence.service.calls.CallsService;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationArm;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationBenchmarkRunner;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationReport;
import com.shravan.jcode_intelligence.service.impl.RetrievalServiceImpl;
import com.shravan.jcode_intelligence.sparse.fusion.ReciprocalRankFusion;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Step 4 guardrails on unenriched (ABSENT / FAILED / BUILDING / post-reindex stale)
 * repositories across CallsService, RetrievalStrategySelector, RetrievalBenchmark,
 * BenchmarkController, and AblationBenchmarkRunner.
 */
class UnenrichedGuardrailRegressionTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("CallsService returns ENRICHMENT_REQUIRED for Stage-1-only, FAILED, and post-reindex ABSENT repos without calling LLM")
    void testCallsServiceEnrichmentRequiredVsLegacyVsCorruption() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-calls").toString());
        LuceneGenerationStore sparseStore = new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("cs-calls"), sparseStore);

        try {
            String repoId = "guardrail-calls-repo";
            var s1 = sparseStore.stageGeneration(repoId);
            s1.writeDocuments(List.of(new Document("d1", "public class S { void run() {} }", Map.of(
                    "repositoryId", repoId,
                    "filePath", "src/S.java",
                    "className", "S",
                    "elementName", "run",
                    "type", "METHOD",
                    "chunkId", "S::run"))));
            sparseStore.publishGeneration(s1);
            String sparseGen1 = s1.getGenerationName();

            RepositoryEnrichmentStateStore stateStore = mock(RepositoryEnrichmentStateStore.class);
            when(stateStore.findByRepositoryId(repoId)).thenReturn(Optional.of(new RepositoryEnrichmentState(
                    repoId, sparseGen1, EnrichmentSourceType.LOCAL, "/tmp/src", null, null,
                    EnrichmentStatus.ABSENT, null, null, null, null, Instant.now())));
            when(stateStore.getEffectiveStatus(anyString(), any())).thenCallRealMethod();

            LLMClient mockLlm = mock(LLMClient.class);
            JdbcTemplate jdbc = mock(JdbcTemplate.class);
            when(jdbc.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(Boolean.FALSE);

            CallsService callsService = new CallsService(
                    callSiteStore, sparseStore, jdbc, mockLlm,
                    new com.shravan.jcode_intelligence.llm.ResponseFormatter(),
                    new IntentRetrievalConfig(), "vector_store", stateStore);

            // 1. Fresh Stage 1 ABSENT -> ENRICHMENT_REQUIRED
            CallLookupResponse absentResp = callsService.lookup(ChatRequest.forCalls("S.run", repoId)).getCallLookup();
            assertEquals("ENRICHMENT_REQUIRED", absentResp.getStatus());
            assertTrue(absentResp.getStatusMessage().toLowerCase().contains("enrichment"));
            verifyNoInteractions(mockLlm);

            // 2. Stage 2 published for sparseGen1, THEN Stage 1 re-indexes to sparseGen2 while stored state still references sparseGen1 (stale READY)
            var csStage = callSiteStore.stageGeneration(repoId, "cs-gen-1", sparseGen1, "rev1");
            callSiteStore.addRecords(csStage, List.of(new com.shravan.jcode_intelligence.model.calls.CallSiteRecord(
                    com.shravan.jcode_intelligence.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                    com.shravan.jcode_intelligence.model.calls.CallKind.METHOD_CALL,
                    repoId, "cs-gen-1", "rev1", "src/Caller.java", 1, 1, 1,
                    "com.acme", "Caller", "go", "go()", "Caller::go",
                    false, false, "run();",
                    "run", "com.acme.S", "S", "run()",
                    List.of(), List.of(), 0, false, true, null,
                    "s", "S", "com.acme.S", null, null, false, List.of(), List.of())));
            callSiteStore.publishGeneration(csStage);

            var s2 = sparseStore.stageGeneration(repoId);
            s2.writeDocuments(List.of(new Document("d2", "public class S { void run() {} }", Map.of(
                    "repositoryId", repoId,
                    "filePath", "src/S.java",
                    "className", "S",
                    "elementName", "run",
                    "type", "METHOD",
                    "chunkId", "S::run"))));
            sparseStore.publishGeneration(s2);
            String sparseGen2 = s2.getGenerationName();

            when(stateStore.findByRepositoryId(repoId)).thenReturn(Optional.of(new RepositoryEnrichmentState(
                    repoId, sparseGen1, EnrichmentSourceType.LOCAL, "/tmp/src", null, null,
                    EnrichmentStatus.READY, csStage.getGenerationId(), sparseGen1, null, null, Instant.now())));

            CallLookupResponse staleReindexResp = callsService.lookup(ChatRequest.forCalls("S.run", repoId)).getCallLookup();
            assertEquals("ENRICHMENT_REQUIRED", staleReindexResp.getStatus(),
                    "Production effective-status calculation on stale stored sparseGen1 must produce ENRICHMENT_REQUIRED");
            assertTrue(staleReindexResp.getStatusMessage().toLowerCase().contains("enrichment"));

            // 3. Separate GENERATION_MISMATCH case: enrichment state is bound to live sparseGen2 READY while call-site index remains on old sparseGen1
            when(stateStore.findByRepositoryId(repoId)).thenReturn(Optional.of(new RepositoryEnrichmentState(
                    repoId, sparseGen2, EnrichmentSourceType.LOCAL, "/tmp/src", null, null,
                    EnrichmentStatus.READY, csStage.getGenerationId(), sparseGen2, null, null, Instant.now())));
            CallLookupResponse mismatchResp = callsService.lookup(ChatRequest.forCalls("S.run", repoId)).getCallLookup();
            assertEquals("GENERATION_MISMATCH", mismatchResp.getStatus());

            // 4. Vector-only legacy repo -> LEGACY_INDEX
            when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq("legacy-vec-only"))).thenReturn(Boolean.TRUE);
            CallLookupResponse legacyResp = callsService.lookup(ChatRequest.forCalls("run", "legacy-vec-only")).getCallLookup();
            assertEquals("LEGACY_INDEX", legacyResp.getStatus());
            verifyNoInteractions(mockLlm);
        } finally {
            callSiteStore.close();
            sparseStore.close();
        }
    }

    @Test
    @DisplayName("RetrievalStrategySelector with graphEnabled=true on ABSENT repo degrades cleanly to HYBRID 2-list RRF with SKIPPED_UNENRICHED and zero fallback WARN")
    void testRetrievalStrategySelectorDegradesCleanlyToSkippedUnenriched() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-ret").toString());
        rc.setSparseEnabled(true);
        rc.setGraphEnabled(true);
        rc.setCallSitesEnabled(true);

        LuceneGenerationStore sparseStore = new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        Document doc = new Document("doc-u1", "public class OrderFlow { public void ship() {} }", Map.of(
                "repositoryId", "repo-unenriched",
                "filePath", "src/OrderFlow.java",
                "className", "OrderFlow",
                "elementName", "ship",
                "type", "METHOD",
                "chunkId", "OrderFlow::ship"));
        var staged = sparseStore.stageGeneration("repo-unenriched");
        staged.writeDocuments(List.of(doc));
        sparseStore.publishGeneration(staged);
        String sparseGen = staged.getGenerationName();

        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc));

        CallSiteIndexStore mockCallSiteStore = mock(CallSiteIndexStore.class);
        CodeGraphService mockGraphService = mock(CodeGraphService.class);
        RepositoryEnrichmentStateStore stateStore = mock(RepositoryEnrichmentStateStore.class);
        when(stateStore.findByRepositoryId("repo-unenriched")).thenReturn(Optional.of(new RepositoryEnrichmentState(
                "repo-unenriched", sparseGen, EnrichmentSourceType.LOCAL, "/tmp/src", null, null,
                EnrichmentStatus.ABSENT, null, null, null, null, Instant.now())));
        when(stateStore.getEffectiveStatus("repo-unenriched", sparseGen)).thenReturn(EnrichmentStatus.ABSENT);

        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        intentConfig.setSimilarityThreshold(0.0);

        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                vectorStore,
                mock(JdbcTemplate.class),
                new SymbolExtractor(),
                intentConfig,
                mock(ArchitectureContextBuilder.class),
                new ObjectMapper(),
                Runnable::run,
                sparseStore,
                new ReciprocalRankFusion(rc),
                rc,
                new VectorStoreConfig("public", "vector_store"),
                new EmbeddingQueueConfig(),
                mockCallSiteStore,
                mockGraphService,
                stateStore);

        RetrievalServiceImpl retrievalService = new RetrievalServiceImpl(
                new QueryIntentClassifier() {
                    @Override
                    public QueryIntent classify(String query) {
                        return QueryIntent.WORKFLOW;
                    }
                },
                selector,
                new RetrievalReranker(intentConfig),
                new SymbolExtractor(),
                intentConfig,
                rc);

        Logger selectorLogger = (Logger) LoggerFactory.getLogger(RetrievalStrategySelector.class);
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        selectorLogger.addAppender(logAppender);

        try {
            RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                    "how does OrderFlow ship work", 5, "repo-unenriched", ChatMode.AUTO, RetrievalStrategy.HYBRID);
            assertFalse(diag.documents().isEmpty());
            assertEquals("SKIPPED_UNENRICHED", diag.graphStatus());
            assertTrue(diag.graphFallbackReason() != null && diag.graphFallbackReason().toLowerCase().contains("absent"));

            verifyNoInteractions(mockCallSiteStore, mockGraphService);

            boolean anyGraphRoute = diag.documents().stream().anyMatch(d -> {
                Object routes = d.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
                return routes instanceof Collection<?> c && c.contains(RetrievalConstants.ROUTE_GRAPH);
            });
            assertFalse(anyGraphRoute, "Unenriched repo must not emit ROUTE_GRAPH documents");

            boolean anyFallbackWarn = logAppender.list.stream()
                    .anyMatch(e -> e.getLevel().isGreaterOrEqual(Level.WARN)
                            && e.getFormattedMessage().contains("[CODE-GRAPH FALLBACK]"));
            assertFalse(anyFallbackWarn, "Expected zero [CODE-GRAPH FALLBACK] WARN logs on unenriched Stage 1 repo");
        } finally {
            selectorLogger.detachAppender(logAppender);
            sparseStore.close();
        }
    }

    @Test
    @DisplayName("RetrievalBenchmark fail-fast on graphEnabled=true with unenriched repo maps to HTTP 400 in BenchmarkController while --no-graph succeeds")
    void testRetrievalBenchmarkAndControllerGuardrails() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-bench").toString());
        rc.setGraphEnabled(false);

        LuceneGenerationStore sparseStore = new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        var staged = sparseStore.stageGeneration("bench-repo");
        staged.writeDocuments(List.of(new Document("b1", "void m() {}", Map.of(
                "repositoryId", "bench-repo", "filePath", "src/A.java", "className", "A", "elementName", "m", "type", "METHOD", "chunkId", "A::m"))));
        sparseStore.publishGeneration(staged);
        String sparseGen = staged.getGenerationName();

        RepositoryEnrichmentStateStore stateStore = mock(RepositoryEnrichmentStateStore.class);
        when(stateStore.getEffectiveStatus("bench-repo", sparseGen)).thenReturn(EnrichmentStatus.ABSENT);

        RetrievalService retrievalService = mock(RetrievalService.class);
        when(retrievalService.retrieveWithDiagnostics(anyString(), anyInt(), anyInt(), eq("bench-repo"), any(), any(), any()))
                .thenReturn(new RetrievalService.RetrievalDiagnostics(
                        List.of(new Document("b1", "void m() {}", Map.of(
                                "filePath", "src/A.java", "elementName", "m", "type", "METHOD", "startLine", 1, "endLine", 1))),
                        List.of(), Map.of("sparse", 1), QueryIntent.WORKFLOW, RetrievalStrategy.HYBRID, "heuristic",
                        5L, 2L, 0L, "heuristic", null, 100, 1, "DISABLED", null));

        RepositoryManagementService repoMgmt = mock(RepositoryManagementService.class);
        when(repoMgmt.listRepositories()).thenReturn(List.of("bench-repo"));
        when(repoMgmt.hasUsableIndex("bench-repo")).thenReturn(true);

        BenchmarkDatasetProvider datasetProvider = new BenchmarkDatasetProvider(new ObjectMapper());
        BenchmarkQueryDefinition q1 = new BenchmarkQueryDefinition(
                "Q1", "how does A m work", "Workflow", "bench-repo", "WORKFLOW",
                List.of(new RelevantChunkDefinition("src/A.java", "m", 1, 1, 1)),
                null, List.of("src/A.java"));
        datasetProvider.registerSuite(new BenchmarkSuite("unit-suite", "desc", "1.0", "bench-repo", List.of(q1)));

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                retrievalService,
                new QueryIntentClassifier(),
                datasetProvider,
                new RetrievalEvaluator(),
                repoMgmt,
                new ObjectMapper(),
                tempDir.resolve("bench-out").toString(),
                rc,
                null,
                false,
                mock(CodeGraphService.class),
                stateStore,
                sparseStore);

        try {
            // 1. graphEnabled = true on ABSENT fails fast before touching retrievalService
            BenchmarkRequest graphReq = new BenchmarkRequest();
            graphReq.setRepositoryId("bench-repo");
            graphReq.setSuiteName("unit-suite");
            graphReq.setTopK(5);
            graphReq.setRetrievalConfiguration("HYBRID_RRF");
            graphReq.setGraphEnabled(true);

            IllegalStateException absentEx = assertThrows(IllegalStateException.class,
                    () -> benchmark.runBenchmark(graphReq));
            assertTrue(absentEx.getMessage().contains("ABSENT"));
            verifyNoInteractions(retrievalService);

            // Controller maps IllegalStateException to HTTP 400 Bad Request
            MockMvc mvc = MockMvcBuilders.standaloneSetup(new BenchmarkController(benchmark)).build();
            mvc.perform(post("/api/v1/benchmark/run")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "repositoryId": "bench-repo",
                                      "suiteName": "unit-suite",
                                      "topK": 5,
                                      "retrievalConfiguration": "HYBRID_RRF",
                                      "graphEnabled": true
                                    }
                                    """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value(400))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ABSENT")));

            // 2. FAILED and BUILDING states also fail fast on graphEnabled = true
            when(stateStore.getEffectiveStatus("bench-repo", sparseGen)).thenReturn(EnrichmentStatus.FAILED);
            assertThrows(IllegalStateException.class, () -> benchmark.runBenchmark(graphReq));
            when(stateStore.getEffectiveStatus("bench-repo", sparseGen)).thenReturn(EnrichmentStatus.BUILDING);
            assertThrows(IllegalStateException.class, () -> benchmark.runBenchmark(graphReq));

            // 3. --no-graph (graphEnabled = false) on ABSENT runs cleanly!
            when(stateStore.getEffectiveStatus("bench-repo", sparseGen)).thenReturn(EnrichmentStatus.ABSENT);
            BenchmarkRequest noGraphReq = new BenchmarkRequest();
            noGraphReq.setRepositoryId("bench-repo");
            noGraphReq.setSuiteName("unit-suite");
            noGraphReq.setTopK(5);
            noGraphReq.setRetrievalConfiguration("HYBRID_RRF");
            noGraphReq.setGraphEnabled(false);

            var noGraphResp = benchmark.runBenchmark(noGraphReq);
            assertNotNull(noGraphResp);
            assertEquals(1, noGraphResp.getSummary().getTotalQueries());
            verify(retrievalService, times(1))
                    .retrieveWithDiagnostics(anyString(), anyInt(), anyInt(), eq("bench-repo"), any(), any(), any());
        } finally {
            sparseStore.close();
        }
    }

    @Test
    @DisplayName("AblationBenchmarkRunner allows A2-A5 on Stage-1-only ABSENT repo and rejects A6-A10 with GenerationInvariantException")
    void testAblationBenchmarkRunnerStage1OnlyVsEnrichedArms() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-abl").toString());
        LuceneGenerationStore sparseStore = new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        var staged = sparseStore.stageGeneration("abl-repo");
        staged.writeDocuments(List.of(new Document("a1", "void m() {}", Map.of(
                "repositoryId", "abl-repo", "filePath", "src/A.java", "generationId", staged.getGenerationName()))));
        sparseStore.publishGeneration(staged);
        String sparseGen = staged.getGenerationName();

        RepositoryEnrichmentStateStore stateStore = mock(RepositoryEnrichmentStateStore.class);
        when(stateStore.getEffectiveStatus("abl-repo", sparseGen)).thenReturn(EnrichmentStatus.ABSENT);

        RetrievalService retrievalService = mock(RetrievalService.class);
        when(retrievalService.retrieveWithDiagnostics(anyString(), anyInt(), anyInt(), eq("abl-repo"), any(), any(), any()))
                .thenAnswer(inv -> {
                    Document doc = new Document("a1", "void m() {}", Map.of(
                            "filePath", "src/A.java", "elementName", "m", "type", "METHOD",
                            "startLine", 1, "endLine", 1, "generationId", sparseGen));
                    return new RetrievalService.RetrievalDiagnostics(
                            List.of(doc), List.of(doc), Map.of("sparse", 1),
                            QueryIntent.WORKFLOW, inv.getArgument(5), "heuristic",
                            3L, 2L, 0L, "heuristic", null, 100, 1, "DISABLED", null);
                });

        JdbcTemplate stubJdbc = new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                return requiredType == Integer.class ? (T) Integer.valueOf(1) : null;
            }
        };
        PromptBuilder pb = new PromptBuilder(
                new PromptRouter(), new PromptTemplateLoader(new DefaultResourceLoader()),
                mock(ArchitectureContextBuilder.class), mock(ArchitectureAnalyzer.class));

        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                retrievalService, new RetrievalEvaluator(), pb,
                rc, new IntentRetrievalConfig(), mock(CodeGraphStore.class),
                null, sparseStore, "nomic-embed-text", stateStore);

        BenchmarkQueryDefinition q1 = new BenchmarkQueryDefinition(
                "Q1", "how does A m work", "Workflow", "abl-repo", "WORKFLOW",
                List.of(new RelevantChunkDefinition("src/A.java", "m", 1, 1, 1)),
                null, List.of("src/A.java"));
        BenchmarkSuite suite = new BenchmarkSuite("abl-suite", "desc", "1.0", "abl-repo", List.of(q1));
        AblationReport.ArmInvariantConfig cfg = new AblationReport.ArmInvariantConfig(
                "abl-repo", "hash", "heuristic", 5, 5, 4000, 400,
                tempDir.toString(), "rev1", "nomic-embed-text", null, null,
                AblationReport.WarmColdState.COLD, 10L, 1024L, false);

        try {
            // A2, A3, A4 run cleanly on ABSENT Stage-1-only repo with zero failures
            AblationReport.AblationSuiteReport stage1Report = runner.runArms(
                    suite, List.of(AblationArm.A2, AblationArm.A3, AblationArm.A4), cfg);
            assertEquals(3, stage1Report.armResults().size());
            assertEquals(List.of("A2", "A3", "A4"),
                    stage1Report.armResults().stream().map(r -> r.arm().getArmId()).toList());
            for (AblationReport.ArmEvaluationResult armResult : stage1Report.armResults()) {
                assertEquals(0, armResult.failuresAndFallbacks().failedQueries(),
                        armResult.arm().getArmId() + " must complete without failed queries");
                assertEquals(1, armResult.queryResults().size());
                assertEquals("SUCCESS", armResult.queryResults().get(0).getStatus(),
                        armResult.arm().getArmId() + " query must report SUCCESS");
            }

            // A6 (call-site arm) and A9 (graph arm) fail fast with GenerationInvariantException
            assertThrows(AblationBenchmarkRunner.GenerationInvariantException.class,
                    () -> runner.runArms(suite, List.of(AblationArm.A6), cfg));
            assertThrows(AblationBenchmarkRunner.GenerationInvariantException.class,
                    () -> runner.runArms(suite, List.of(AblationArm.A2, AblationArm.A9), cfg));
        } finally {
            sparseStore.close();
        }
    }
}
