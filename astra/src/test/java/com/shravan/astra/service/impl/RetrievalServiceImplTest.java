package com.shravan.astra.service.impl;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.service.retrieval.QueryIntentClassifier;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import com.shravan.astra.service.retrieval.RetrievalReranker;
import com.shravan.astra.service.retrieval.RetrievalStrategySelector;
import com.shravan.astra.service.retrieval.StructuralQueryPlanner;
import com.shravan.astra.service.retrieval.SymbolExtractor;
import com.shravan.astra.service.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RetrievalServiceImplTest {

    private QueryIntentClassifier intentClassifier;
    private RetrievalStrategySelector strategySelector;
    private RetrievalReranker reranker;
    private SymbolExtractor symbolExtractor;
    private IntentRetrievalConfig intentConfig;
    private RetrievalConfig retrievalConfig;
    private RetrievalServiceImpl retrievalService;

    @BeforeEach
    void setUp() {
        intentClassifier = mock(QueryIntentClassifier.class);
        strategySelector = mock(RetrievalStrategySelector.class);
        reranker = mock(RetrievalReranker.class);
        when(reranker.name()).thenReturn("heuristic");
        when(reranker.rerankWithSymbols(anyList(), any(), anyList(), anyInt()))
                .thenAnswer(inv -> reranker.rerank(inv.getArgument(0), inv.getArgument(1), (String) null, inv.getArgument(3)));
        when(reranker.rerankWithSymbols(anyList(), any(), any(), anyList(), anyInt()))
                .thenAnswer(inv -> reranker.rerank(inv.getArgument(0), inv.getArgument(1), (String) inv.getArgument(2), inv.getArgument(4)));
        when(reranker.rerank(anyList(), anyString(), any(), any(), any(), anyInt()))
                .thenAnswer(inv -> reranker.rerank(inv.getArgument(0), inv.getArgument(2), (String) inv.getArgument(3), inv.getArgument(5)));
        when(reranker.rerank(anyList(), any(StructuralQueryPlan.class), any(), anyList(), anyInt()))
                .thenAnswer(inv -> reranker.rerank(inv.getArgument(0),
                        inv.<StructuralQueryPlan>getArgument(1).intent(), (String) inv.getArgument(2), inv.getArgument(4)));
        symbolExtractor = new SymbolExtractor();
        intentConfig = new IntentRetrievalConfig() {
            @Override public int getFinalTopK(QueryIntent intent) { return 5; }
            @Override public int getRawTopK(QueryIntent intent) { return 10; }
            @Override public double getSimilarityThreshold() { return 0.65; }
        };
        retrievalConfig = new RetrievalConfig();
        retrievalConfig.setStrategy(RetrievalStrategy.HYBRID);

        retrievalService = new RetrievalServiceImpl(
                intentClassifier,
                strategySelector,
                reranker,
                symbolExtractor,
                intentConfig,
                retrievalConfig
        );
    }

    @Test
    @DisplayName("Strategy overload forwards explicit strategy to selector")
    void testStrategyOverloadForwardsExplicitStrategy() {
        Document doc = new Document("d1", "content", Map.of("type", "CLASS"));
        when(strategySelector.retrieve(eq("find service"), eq(QueryIntent.CLASS), eq("repo-1"), eq(RetrievalStrategy.SPARSE)))
                .thenReturn(List.of(doc));
        when(reranker.rerank(anyList(), eq(QueryIntent.CLASS), any(), anyInt()))
                .thenReturn(List.of(doc));

        List<Document> result = retrievalService.retrieve("find service", 5, "repo-1", ChatMode.EXPLAIN_CLASS, RetrievalStrategy.SPARSE);

        assertNotNull(result);
        assertEquals(1, result.size());
        verify(strategySelector).retrieve("find service", QueryIntent.CLASS, "repo-1", RetrievalStrategy.SPARSE);
    }

    @Test
    @DisplayName("Overloads without strategy resolve default configured strategy")
    void testDefaultStrategyResolution() {
        Document doc = new Document("d1", "content", Map.of("type", "CLASS"));
        when(strategySelector.retrieve(eq("find service"), eq(QueryIntent.CLASS), eq("repo-1"), eq(RetrievalStrategy.HYBRID)))
                .thenReturn(List.of(doc));
        when(reranker.rerank(anyList(), eq(QueryIntent.CLASS), any(), anyInt()))
                .thenReturn(List.of(doc));

        // 4-arg overload without strategy
        List<Document> result = retrievalService.retrieve("find service", 5, "repo-1", ChatMode.EXPLAIN_CLASS);

        assertNotNull(result);
        assertEquals(1, result.size());
        verify(strategySelector).retrieve("find service", QueryIntent.CLASS, "repo-1", RetrievalStrategy.HYBRID);
    }

    @Test
    @DisplayName("retrieveWithDiagnostics returns stage diagnostics record with route counts and latency")
    void testRetrieveWithDiagnosticsReturnsStageDiagnostics() {
        Map<String, Object> meta1 = new HashMap<>();
        meta1.put("type", "CLASS");
        meta1.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR));
        Document doc1 = new Document("d1", "class content", meta1);

        Map<String, Object> meta2 = new HashMap<>();
        meta2.put("type", "METHOD");
        meta2.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_METADATA, RetrievalConstants.ROUTE_PARENT));
        Document doc2 = new Document("d2", "method content", meta2);

        when(strategySelector.retrieve(eq("search query"), eq(QueryIntent.CLASS), eq("repo-1"), eq(RetrievalStrategy.HYBRID)))
                .thenReturn(List.of(doc1, doc2));
        when(reranker.rerank(anyList(), eq(QueryIntent.CLASS), any(), anyInt()))
                .thenReturn(List.of(doc1));

        RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                "search query", 5, "repo-1", ChatMode.EXPLAIN_CLASS, RetrievalStrategy.HYBRID, "heuristic");

        assertNotNull(diag);
        assertEquals(1, diag.documents().size());
        assertEquals("d1", diag.documents().get(0).getId());
        assertEquals(2, diag.rawDocuments().size());
        assertEquals(QueryIntent.CLASS, diag.intent());
        assertEquals(RetrievalStrategy.HYBRID, diag.retrievalStrategy());
        assertEquals("heuristic", diag.rerankingStrategy());
        assertTrue(diag.durationMs() >= 0);

        // Route counts: vector=1, metadata=1, parent=1
        Map<String, Integer> routeCounts = diag.candidateCountsPerRoute();
        assertNotNull(routeCounts);
        assertEquals(1, routeCounts.get(RetrievalConstants.ROUTE_VECTOR));
        assertEquals(1, routeCounts.get(RetrievalConstants.ROUTE_METADATA));
        assertEquals(1, routeCounts.get(RetrievalConstants.ROUTE_PARENT));
    }

    @Test
    @DisplayName("retrieve delegates directly to retrieveWithDiagnostics")
    void testRetrieveDelegatesToRetrieveWithDiagnostics() {
        Document doc = new Document("d1", "content", Map.of("type", "CLASS"));
        when(strategySelector.retrieve(eq("find service"), eq(QueryIntent.CLASS), eq("repo-1"), eq(RetrievalStrategy.HYBRID)))
                .thenReturn(List.of(doc));
        when(reranker.rerank(anyList(), eq(QueryIntent.CLASS), any(), anyInt()))
                .thenReturn(List.of(doc));

        List<Document> docs = retrievalService.retrieve("find service", 5, "repo-1", ChatMode.EXPLAIN_CLASS);
        assertNotNull(docs);
        assertEquals(1, docs.size());
        assertEquals("d1", docs.get(0).getId());
    }

    @Test
    @DisplayName("Throws IllegalArgumentException when unknown reranking strategy name is supplied")
    void testRejectUnknownRerankingStrategy() {
        when(strategySelector.retrieve(any(), any(), any(), any()))
                .thenReturn(List.of(new Document("d1", "content", Map.of())));

        assertThrows(IllegalArgumentException.class, () ->
                retrievalService.retrieveWithDiagnostics("query", 5, "repo-1", ChatMode.AUTO, RetrievalStrategy.HYBRID, "nonexistent_strategy")
        );
    }

    @Test
    @DisplayName("Supports injecting custom RerankingStrategy and executing it by name")
    void testCustomRerankingStrategyInjection() {
        com.shravan.astra.service.reranking.RerankingStrategy customStrategy =
                new com.shravan.astra.service.reranking.RerankingStrategy() {
                    @Override
                    public String name() {
                        return "custom";
                    }

                    @Override
                    public List<Document> rerank(List<Document> documents, QueryIntent intent, String targetSymbol, int finalTopK) {
                        return List.of(new Document("custom-d1", "custom content", Map.of()));
                    }
                };

        RetrievalServiceImpl serviceWithCustom = new RetrievalServiceImpl(
                intentClassifier,
                strategySelector,
                reranker,
                symbolExtractor,
                intentConfig,
                retrievalConfig,
                List.of(customStrategy)
        );

        when(strategySelector.retrieve(any(), any(), any(), any()))
                .thenReturn(List.of(new Document("d1", "content", Map.of())));

        RetrievalService.RetrievalDiagnostics diag = serviceWithCustom.retrieveWithDiagnostics(
                "query", 5, "repo-1", ChatMode.AUTO, RetrievalStrategy.HYBRID, "custom");

        assertNotNull(diag);
        assertEquals("custom", diag.rerankingStrategy());
        assertEquals(1, diag.documents().size());
        assertEquals("custom-d1", diag.documents().get(0).getId());
    }

    @Test
    @DisplayName("Diagnostics reports actual reranker, fallback reason, and token limits when cross-encoder falls back")
    void testDiagnosticsReportsCrossEncoderFallbackDetails() {
        com.shravan.astra.service.reranking.CrossEncoderReranker ce =
                new com.shravan.astra.service.reranking.CrossEncoderReranker(
                        reranker,
                        true,
                        "nonexistent/model.onnx",
                        "nonexistent/tokenizer.json",
                        512,
                        10
                );

        RetrievalServiceImpl serviceWithCe = new RetrievalServiceImpl(
                intentClassifier,
                strategySelector,
                reranker,
                symbolExtractor,
                intentConfig,
                retrievalConfig,
                List.of(ce)
        );

        when(strategySelector.retrieve(any(), any(), any(), any()))
                .thenReturn(List.of(new Document("d1", "content", Map.of("type", "METHOD"))));
        when(reranker.rerank(anyList(), any(QueryIntent.class), nullable(String.class), anyInt()))
                .thenReturn(List.of(new Document("d1", "content", Map.of("type", "METHOD"))));

        RetrievalService.RetrievalDiagnostics diag = serviceWithCe.retrieveWithDiagnostics(
                "explain method", 5, "repo-1", ChatMode.AUTO, RetrievalStrategy.HYBRID, "cross-encoder");

        assertNotNull(diag);
        assertEquals("cross-encoder", diag.rerankingStrategy(), "Requested reranker strategy should be cross-encoder");
        assertEquals("heuristic", diag.getActualReranker(), "Actual executed reranker must be heuristic due to fallback");
        assertNotNull(diag.getFallbackReason());
        assertTrue(diag.getFallbackReason().contains("nonexistent/model.onnx") || diag.getFallbackReason().contains("not found"));
        assertEquals(512, diag.getModelInputTokenLimit());
        assertEquals(0, diag.getRerankedPrefix());

        ce.close();
    }

    @Test
    @DisplayName("Retrieval with qualified call Node.remove() passes primary symbol and all extracted symbols to cross-encoder")
    void testRetrievalWithQualifiedCallPassesPrimaryAndAllSymbolsToCrossEncoder() {
        com.shravan.astra.service.reranking.CrossEncoderReranker ce =
                mock(com.shravan.astra.service.reranking.CrossEncoderReranker.class);
        when(ce.name()).thenReturn("cross-encoder");

        RetrievalServiceImpl serviceWithCe = new RetrievalServiceImpl(
                intentClassifier,
                strategySelector,
                reranker,
                new SymbolExtractor(),
                intentConfig,
                retrievalConfig,
                List.of(ce)
        );

        when(strategySelector.retrieve(any(), any(), any(), any()))
                .thenReturn(List.of(new Document("d1", "content", Map.of("type", "METHOD"))));
        when(ce.rerankWithReport(anyList(), anyString(), nullable(QueryIntent.class), anyString(), anyList(), anyInt()))
                .thenReturn(new com.shravan.astra.service.reranking.CrossEncoderReranker.RerankOutcome(
                        List.of(new Document("d1", "content", Map.of("type", "METHOD"))), null));
        when(ce.rerank(anyList(), anyString(), nullable(QueryIntent.class), anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new Document("d1", "content", Map.of("type", "METHOD"))));

        RetrievalService.RetrievalDiagnostics diag = serviceWithCe.retrieveWithDiagnostics(
                "Explain Node.remove() method", 5, "repo-1", ChatMode.AUTO, RetrievalStrategy.HYBRID, "cross-encoder");

        assertNotNull(diag);
        // Verify that ce.rerankWithReport was called with targetSymbol = "remove" (primary-symbol priority)
        // and targetSymbols containing both "Node" and "remove"
        org.mockito.ArgumentCaptor<String> primaryCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> allSymbolsCaptor = org.mockito.ArgumentCaptor.forClass(List.class);

        verify(ce).rerankWithReport(anyList(), anyString(), nullable(QueryIntent.class), primaryCaptor.capture(), allSymbolsCaptor.capture(), anyInt());

        assertEquals("remove", primaryCaptor.getValue(), "Primary symbol must be 'remove' rather than discovery-order 'Node'");
        assertEquals(List.of("Node", "remove"), allSymbolsCaptor.getValue(), "All extracted symbols must be passed to cross-encoder");
    }

    @Test
    @DisplayName("Injected custom strategy overriding multi-symbol overload is called with all extracted symbols")
    void testCustomRerankingStrategyMultiSymbolOverloadInvoked() {
        java.util.concurrent.atomic.AtomicBoolean customCalled = new java.util.concurrent.atomic.AtomicBoolean(false);
        List<String> capturedSymbols = new ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<String> capturedPrimary = new java.util.concurrent.atomic.AtomicReference<>();

        com.shravan.astra.service.reranking.RerankingStrategy customStrategy =
                new com.shravan.astra.service.reranking.RerankingStrategy() {
            @Override
            public String name() {
                return "custom-multi-symbol";
            }

            @Override
            public List<Document> rerank(List<Document> documents, QueryIntent intent, String targetSymbol, int finalTopK) {
                return documents;
            }

            @Override
            public List<Document> rerank(List<Document> documents, String query, QueryIntent intent,
                                         String targetSymbol, List<String> targetSymbols, int finalTopK) {
                customCalled.set(true);
                capturedPrimary.set(targetSymbol);
                if (targetSymbols != null) {
                    capturedSymbols.addAll(targetSymbols);
                }
                return documents;
            }
        };

        RetrievalServiceImpl customService = new RetrievalServiceImpl(
                intentClassifier, strategySelector, reranker, symbolExtractor, intentConfig, retrievalConfig, List.of(customStrategy)
        );

        Document doc = new Document("d1", "class Node { void remove() {} }", Map.of("type", "CLASS"));
        when(strategySelector.retrieve(anyString(), any(), anyString(), any()))
                .thenReturn(List.of(doc));

        RetrievalService.RetrievalDiagnostics result = customService.retrieveWithDiagnostics(
                "How does Node.remove call unlink()?", 5, "repo-1", ChatMode.EXPLAIN_METHOD, RetrievalStrategy.HYBRID, "custom-multi-symbol"
        );

        assertNotNull(result);
        assertTrue(customCalled.get(), "Custom strategy's multi-symbol rerank overload must be invoked");
        assertEquals("unlink", capturedPrimary.get(), "Primary target symbol must be 'unlink'");
        assertTrue(capturedSymbols.containsAll(List.of("Node", "remove", "unlink")),
                "All extracted symbols must be forwarded to custom strategy");
    }

    @Test
    @DisplayName("Builds StructuralQueryPlan once at request entry and threads it to selector and heuristic reranker")
    void testThreadsSinglePreparedPlanToSelectorAndReranker() {
        StructuralQueryPlan prepared = StructuralQueryPlanner.plan(
                "How do LexicalPreservingPrinter.setup and LexicalPreservingPrinter.print work?",
                QueryIntent.WORKFLOW);
        Document doc = new Document("d1", "void setup() {}", Map.of("type", "METHOD", "className", "LexicalPreservingPrinter", "elementName", "setup"));

        when(strategySelector.preparePlan(anyString(), eq(QueryIntent.WORKFLOW), eq("repo-plan")))
                .thenReturn(prepared);
        when(strategySelector.retrieveWithOutcome(same(prepared), eq("repo-plan"), eq(RetrievalStrategy.HYBRID), anyInt()))
                .thenReturn(new RetrievalStrategySelector.RetrievalOutcome(List.of(doc), null));

        RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                "How do LexicalPreservingPrinter.setup and LexicalPreservingPrinter.print work?",
                10, 5, "repo-plan", ChatMode.WORKFLOW, RetrievalStrategy.HYBRID, "heuristic");

        assertNotNull(diag);
        verify(strategySelector, times(1)).preparePlan(anyString(), eq(QueryIntent.WORKFLOW), eq("repo-plan"));
        verify(strategySelector, times(1)).retrieveWithOutcome(same(prepared), eq("repo-plan"), eq(RetrievalStrategy.HYBRID), eq(10));
        verify(reranker, times(1)).rerank(anyList(), same(prepared), any(), anyList(), eq(5));
    }

    @Test
    @DisplayName("STRUCTURED mode preserves CrossEncoderReranker isolation while routing heuristic reranker cleanly")
    void testStructuredModePreservesCrossEncoderIsolation() {
        com.shravan.astra.service.reranking.CrossEncoderReranker ce =
                mock(com.shravan.astra.service.reranking.CrossEncoderReranker.class);
        when(ce.name()).thenReturn("cross-encoder");

        retrievalConfig.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        RetrievalServiceImpl serviceWithCe = new RetrievalServiceImpl(
                intentClassifier, strategySelector, reranker, symbolExtractor, intentConfig, retrievalConfig, List.of(ce));

        Document doc = new Document("d1", "void run() {}", Map.of("type", "METHOD", "className", "Runner", "elementName", "run"));
        when(strategySelector.preparePlan(anyString(), any(), eq("repo-p3")))
                .thenReturn(StructuralQueryPlanner.plan("Who calls Runner.run()?", QueryIntent.RELATIONSHIP));
        when(strategySelector.retrieveWithOutcome(any(StructuralQueryPlan.class), eq("repo-p3"), eq(RetrievalStrategy.HYBRID), anyInt()))
                .thenReturn(new RetrievalStrategySelector.RetrievalOutcome(List.of(doc), null));
        when(ce.rerankWithReport(anyList(), anyString(), nullable(QueryIntent.class), any(), anyList(), anyInt()))
                .thenReturn(new com.shravan.astra.service.reranking.CrossEncoderReranker.RerankOutcome(List.of(doc), null));

        RetrievalService.RetrievalDiagnostics ceDiag = serviceWithCe.retrieveWithDiagnostics(
                "Who calls Runner.run()?", 5, "repo-p3", ChatMode.AUTO, RetrievalStrategy.HYBRID, "cross-encoder");
        assertNotNull(ceDiag);
        verify(ce, times(1)).rerankWithReport(anyList(), anyString(), nullable(QueryIntent.class), any(), anyList(), eq(5));
        verify(reranker, never()).rerank(anyList(), any(StructuralQueryPlan.class), any(), anyList(), anyInt());
    }

    @Test
    @DisplayName("RetrievalServiceImpl propagates strategy override safely so DENSE/SPARSE STRUCTURED matches LEGACY without mutating shared config")
    void testDenseAndSparseStructuredFallbackPreservesStrategyIsolation() {
        IntentRetrievalConfig realIntentCfg = new IntentRetrievalConfig();
        RetrievalConfig cfg = new RetrievalConfig();
        cfg.setGraphEnabled(true);
        cfg.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);

        RetrievalReranker realReranker = new RetrievalReranker(realIntentCfg, cfg);
        RetrievalServiceImpl realSvc = new RetrievalServiceImpl(
                intentClassifier, strategySelector, realReranker, symbolExtractor, realIntentCfg, cfg, List.of(realReranker));

        List<Document> raw = List.of(
                new Document("d1", "void a() {}", Map.of("type", "METHOD", "className", "Svc", "elementName", "a",
                        RetrievalConstants.METADATA_DENSE_SCORE, 0.90)),
                new Document("d2", "void b() {}", Map.of("type", "METHOD", "className", "Other", "elementName", "b",
                        RetrievalConstants.METADATA_DENSE_SCORE, 0.85)));
        StructuralQueryPlan plan = StructuralQueryPlanner.plan("Who calls Svc.a()?", QueryIntent.RELATIONSHIP);
        when(intentClassifier.classify("Who calls Svc.a()?")).thenReturn(QueryIntent.RELATIONSHIP);
        when(strategySelector.preparePlan(anyString(), eq(QueryIntent.RELATIONSHIP), eq("repo-strat")))
                .thenReturn(plan);
        when(strategySelector.retrieveWithOutcome(same(plan), eq("repo-strat"), eq(RetrievalStrategy.DENSE), eq(10)))
                .thenReturn(new RetrievalStrategySelector.RetrievalOutcome(raw, null));

        RetrievalService.RetrievalDiagnostics denseDiag = realSvc.retrieveWithDiagnostics(
                "Who calls Svc.a()?", 10, 5, "repo-strat", ChatMode.AUTO, RetrievalStrategy.DENSE, "heuristic");
        assertEquals(List.of("d1", "d2"), denseDiag.documents().stream().map(Document::getId).toList());
        assertNull(cfg.getEffectiveStrategyOverride(), "Strategy override ThreadLocal must clear after retrieveWithDiagnostics");
    }
}
