package com.shravan.jcode_intelligence.service.reranking;

import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.service.RetrievalReranker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class CrossEncoderRerankerTest {

    private final IntentRetrievalConfig config = new IntentRetrievalConfig();
    private final RetrievalReranker heuristicReranker = new RetrievalReranker(config);

    @Test
    @DisplayName("name() returns 'cross-encoder'")
    void testName() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(heuristicReranker);
        assertEquals("cross-encoder", reranker.name());
        reranker.close();
    }

    @Test
    @DisplayName("formatChunkText correctly prefixes class, element, and signature metadata")
    void testFormatChunkText() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(heuristicReranker);

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("className", "CompilationUnit");
        metadata.put("elementName", "getImports");
        metadata.put("signature", "public NodeList<ImportDeclaration> getImports()");
        Document doc = Document.builder()
                .id("doc-1")
                .text("return this.imports;")
                .metadata(metadata)
                .build();

        String formatted = reranker.formatChunkText(doc);
        assertTrue(formatted.contains("Class: CompilationUnit"));
        assertTrue(formatted.contains("Element: getImports"));
        assertTrue(formatted.contains("Signature: public NodeList<ImportDeclaration> getImports()"));
        assertTrue(formatted.contains("return this.imports;"));
        reranker.close();
    }

    @Test
    @DisplayName("formatChunkText handles missing metadata gracefully")
    void testFormatChunkTextMissingMetadata() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(heuristicReranker);

        Document doc = Document.builder()
                .id("doc-2")
                .text("plain text chunk")
                .metadata(Collections.emptyMap())
                .build();

        String formatted = reranker.formatChunkText(doc);
        assertEquals("plain text chunk", formatted);
        reranker.close();
    }

    @Test
    @DisplayName("rerank falls back to heuristic order when model file does not exist")
    void testFallbackWhenModelMissing() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                true,
                "nonexistent-models/model.onnx",
                "nonexistent-models/tokenizer.json",
                512,
                10
        );

        List<Document> docs = new ArrayList<>();
        docs.add(Document.builder().id("1").text("chunk 1").metadata(Map.of("type", "FIELD")).build());
        docs.add(Document.builder().id("2").text("chunk 2").metadata(Map.of("type", "CLASS")).build());
        docs.add(Document.builder().id("3").text("chunk 3").metadata(Map.of("type", "METHOD")).build());

        List<Document> result = reranker.rerank(docs, "find method", QueryIntent.METHOD, 2);

        assertNotNull(result);
        assertEquals(2, result.size());
        // In heuristic METHOD intent, METHOD is ranked top
        assertEquals("3", result.get(0).getId());
        assertFalse(reranker.isInitialized());
        reranker.close();
    }

    @Test
    @DisplayName("rerank falls back to heuristic order when disabled")
    void testFallbackWhenDisabled() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                false,
                "models/ms-marco-MiniLM-L-6-v2.onnx",
                "models/tokenizer.json",
                512,
                10
        );

        List<Document> docs = List.of(
                Document.builder().id("1").text("doc 1").metadata(Map.of("type", "CLASS")).build(),
                Document.builder().id("2").text("doc 2").metadata(Map.of("type", "METHOD")).build()
        );

        List<Document> result = reranker.rerank(docs, "test query", QueryIntent.METHOD, 5);
        assertEquals(2, result.size());
        assertEquals("2", result.get(0).getId()); // METHOD preferred
        reranker.close();
    }

    @Test
    @DisplayName("rerank falls back to heuristic order when query is null or blank")
    void testFallbackWhenQueryBlank() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                true,
                "nonexistent.onnx",
                "nonexistent.json",
                512,
                10
        );

        List<Document> docs = List.of(
                Document.builder().id("1").text("doc 1").metadata(Map.of("type", "CLASS")).build()
        );

        List<Document> resultNull = reranker.rerank(docs, null, QueryIntent.CLASS, 5);
        assertEquals(1, resultNull.size());

        List<Document> resultBlank = reranker.rerank(docs, "   ", QueryIntent.CLASS, 5);
        assertEquals(1, resultBlank.size());
        reranker.close();
    }

    @Test
    @DisplayName("close() is safe and idempotent")
    void testCloseIdempotent() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(heuristicReranker);
        assertDoesNotThrow(reranker::close);
        assertDoesNotThrow(reranker::close);
    }

    @Test
    @DisplayName("Reports fallback reason, sequence length token limit, and reranked prefix limit")
    void testReportsFallbackReasonAndTokenLimits() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                true,
                "missing/model.onnx",
                "missing/tokenizer.json",
                512,
                10
        );

        List<Document> docs = List.of(
                Document.builder().id("1").text("doc 1").metadata(Map.of("type", "CLASS")).build(),
                Document.builder().id("2").text("doc 2").metadata(Map.of("type", "METHOD")).build()
        );

        CrossEncoderReranker.RerankOutcome outcome = reranker.rerankWithReport(docs, "test query", QueryIntent.METHOD, 2);
        List<Document> result = outcome.documents();

        CrossEncoderReranker.CrossEncoderReport report = outcome.report();
        assertNotNull(report);
        assertEquals("heuristic", report.actualReranker());
        assertTrue(report.fallbackTriggered());
        assertNotNull(report.fallbackReason());
        assertTrue(report.fallbackReason().contains("missing/model.onnx") || report.fallbackReason().contains("not found"));
        assertEquals(512, report.modelInputTokenLimit());
        assertEquals(0, report.rerankedPrefix());

        // Document metadata tagging
        assertNotNull(result.get(0).getMetadata());
        assertEquals("heuristic", result.get(0).getMetadata().get("reranker_actual"));
        assertEquals(512, result.get(0).getMetadata().get("reranker_token_limit"));
        assertEquals(0, result.get(0).getMetadata().get("reranker_prefix"));

        reranker.close();
    }

    @Test
    @DisplayName("Reports fallback reason when cross-encoder is disabled")
    void testReportsFallbackWhenDisabled() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                false,
                "models/model.onnx",
                "models/tokenizer.json",
                256,
                8
        );

        List<Document> docs = List.of(
                Document.builder().id("1").text("doc 1").metadata(Map.of("type", "CLASS")).build()
        );

        CrossEncoderReranker.RerankOutcome outcome = reranker.rerankWithReport(docs, "query", QueryIntent.CLASS, 1);
        CrossEncoderReranker.CrossEncoderReport report = outcome.report();
        assertNotNull(report);
        assertEquals("heuristic", report.actualReranker());
        assertTrue(report.fallbackTriggered());
        assertTrue(report.fallbackReason().contains("disabled"));
        assertEquals(256, report.modelInputTokenLimit());
        assertEquals(0, report.rerankedPrefix());

        reranker.close();
    }

    @Test
    @DisplayName("Qualified call Node.remove() prioritizes method in container class via multi-symbol heuristic pre-ranking")
    void testQualifiedCallHeuristicPreRankingNodeRemove() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                false, // heuristic fallback mode to observe pre-ranking directly
                "models/model.onnx",
                "models/tokenizer.json",
                512,
                10
        );

        Document nodeRemoveDoc = Document.builder()
                .id("node-remove")
                .text("public boolean remove() { return false; }")
                .metadata(Map.of("className", "Node", "elementName", "remove", "type", "METHOD"))
                .build();
        Document nodeReplaceDoc = Document.builder()
                .id("node-replace")
                .text("public boolean replace() { return false; }")
                .metadata(Map.of("className", "Node", "elementName", "replace", "type", "METHOD"))
                .build();
        Document otherRemoveDoc = Document.builder()
                .id("other-remove")
                .text("public boolean remove() { return false; }")
                .metadata(Map.of("className", "OtherList", "elementName", "remove", "type", "METHOD"))
                .build();
        Document nodeClassDoc = Document.builder()
                .id("node-class")
                .text("public abstract class Node {}")
                .metadata(Map.of("className", "Node", "elementName", "Node", "type", "CLASS"))
                .build();

        List<Document> docs = List.of(otherRemoveDoc, nodeClassDoc, nodeReplaceDoc, nodeRemoveDoc);

        // When passing targetSymbol = "remove" (primary) and targetSymbols = ["Node", "remove"]
        List<Document> ranked = reranker.rerank(
                docs, "Explain Node.remove() method", QueryIntent.METHOD, "remove", List.of("Node", "remove"), 4
        );

        assertNotNull(ranked);
        assertEquals(4, ranked.size());
        assertEquals("node-remove", ranked.get(0).getId(),
                "Node.remove() matching both container class 'Node' and callable 'remove' must rank #1");

        reranker.close();
    }

    @Test
    @DisplayName("Cross-encoder prefix selection admits primary symbol matches ahead of secondary-only matches")
    void testCrossEncoderPrefixSelectionPrioritizesPrimaryOverSecondaryOnly() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                false, // heuristic fallback mode to observe prefix selection directly
                "models/model.onnx",
                "models/tokenizer.json",
                512,
                2 // maxCandidates = 2: Only top 2 heuristic candidates are selected into prefix!
        );

        // Doc 1: Matches primary symbol "unlink" (element)
        Document dPrimary = Document.builder()
                .id("doc-primary")
                .text("void unlink() {}")
                .metadata(Map.of("elementName", "unlink", "className", "OtherClass", "type", "METHOD", "score", 0.5))
                .build();

        // Doc 2: Matches BOTH primary "unlink" and secondary "Node"
        Document dBoth = Document.builder()
                .id("doc-both")
                .text("class Node { void unlink() {} }")
                .metadata(Map.of("elementName", "unlink", "className", "Node", "type", "METHOD", "score", 0.5))
                .build();

        // Doc 3: Matches ONLY secondary "Node", but has higher retrieval score (0.99)
        Document dSecondaryOnly = Document.builder()
                .id("doc-secondary-only")
                .text("class Node {}")
                .metadata(Map.of("elementName", "Node", "className", "Node", "type", "CLASS", "score", 0.99))
                .build();

        List<Document> docs = List.of(dSecondaryOnly, dPrimary, dBoth);

        // Rerank requesting top 2 candidates with primarySymbol="unlink" and symbols=["unlink", "Node"]
        List<Document> result = reranker.rerank(
                docs, "How does Node.remove call unlink()?", QueryIntent.METHOD, "unlink", List.of("unlink", "Node"), 2
        );

        assertEquals(2, result.size());
        assertEquals("doc-both", result.get(0).getId(), "Document matching both symbols must rank #1");
        assertEquals("doc-primary", result.get(1).getId(), "Document matching primary target must be selected in prefix ahead of secondary-only match");
        assertFalse(result.stream().anyMatch(d -> "doc-secondary-only".equals(d.getId())),
                "Secondary-only match must not displace the primary target from the prefix");

        reranker.close();
    }

    @Test
    @DisplayName("Concurrent requests receive distinct isolated CrossEncoderReports with different fallback outcomes without shared state contamination")
    void testConcurrentRequestsProduceDistinctIsolatedReports() throws Exception {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                true,
                "nonexistent-models/missing-model.onnx",
                "nonexistent-models/tokenizer.json",
                512,
                10
        );

        List<Document> docs = List.of(
                Document.builder().id("1").text("doc 1").metadata(Map.of("type", "CLASS")).build(),
                Document.builder().id("2").text("doc 2").metadata(Map.of("type", "METHOD")).build()
        );

        int threads = 20;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<CrossEncoderReranker.RerankOutcome>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final boolean emptyQuery = (i % 2 == 0);
            futures.add(executor.submit(() -> {
                startGate.await();
                String query = emptyQuery ? "" : "valid query for search";
                return reranker.rerankWithReport(docs, query, QueryIntent.METHOD, 2);
            }));
        }

        startGate.countDown();
        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));

        for (int i = 0; i < threads; i++) {
            CrossEncoderReranker.RerankOutcome outcome = futures.get(i).get();
            assertNotNull(outcome);
            assertNotNull(outcome.report());
            boolean emptyQuery = (i % 2 == 0);
            if (emptyQuery) {
                assertEquals("Query is empty or blank", outcome.report().fallbackReason(),
                        "Empty query thread must receive 'Query is empty or blank' fallback");
                assertEquals("Query is empty or blank", outcome.documents().get(0).getMetadata().get("reranker_fallback_reason"));
            } else {
                assertTrue(outcome.report().fallbackReason().contains("nonexistent-models") || outcome.report().fallbackReason().contains("not found"),
                        "Non-empty query thread must receive missing model initialization failure reason");
                assertTrue(outcome.documents().get(0).getMetadata().get("reranker_fallback_reason").toString().contains("nonexistent-models")
                        || outcome.documents().get(0).getMetadata().get("reranker_fallback_reason").toString().contains("not found"));
            }
        }

        reranker.close();
    }

    @Test
    @DisplayName("Fallback reports zero rerankedPrefix when cross-encoder is skipped, even with fewer documents than maxCandidates")
    void testFallbackReportsZeroRerankedPrefixWithFewerDocumentsThanMaxCandidates() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                false, // disabled -> fallback
                "nonexistent-models/model.onnx",
                "nonexistent-models/tokenizer.json",
                512,
                10 // maxCandidates = 10
        );

        List<Document> docs = List.of(
                Document.builder().id("1").text("doc 1").metadata(Map.of("type", "CLASS")).build(),
                Document.builder().id("2").text("doc 2").metadata(Map.of("type", "METHOD")).build()
        ); // 2 docs < maxCandidates (10)

        CrossEncoderReranker.RerankOutcome outcome = reranker.rerankWithReport(docs, "search query", QueryIntent.METHOD, 5);

        assertNotNull(outcome);
        CrossEncoderReranker.CrossEncoderReport report = outcome.report();
        assertNotNull(report);
        assertTrue(report.fallbackTriggered(), "Fallback must be triggered");
        assertEquals("heuristic", report.actualReranker());
        assertEquals(0, report.rerankedPrefix(), "Fallback must report 0 for rerankedPrefix, not maxCandidates");

        reranker.close();
    }

    @Test
    @DisplayName("CrossEncoderReranker forwards raw query to heuristic reranker so field queries retain FIELD chunks")
    void testCrossEncoderForwardsQuerySoFieldQueriesRetainFieldChunks() {
        CrossEncoderReranker reranker = new CrossEncoderReranker(
                heuristicReranker,
                false,
                "nonexistent-models/model.onnx",
                "nonexistent-models/tokenizer.json",
                512,
                10
        );

        Document configClassDoc = Document.builder()
                .id("config-class")
                .text("public class Config { int timeoutMs = 1000; }")
                .metadata(Map.of(
                        "className", "Config",
                        "elementName", "Config",
                        "type", "CLASS",
                        "rrf_score", 0.030,
                        "fusion_provenance", "DENSE_AND_SPARSE",
                        "dense_rank", 1,
                        "sparse_rank", 1
                ))
                .build();
        Document helperMethodDoc = Document.builder()
                .id("helper-method")
                .text("public void reset() {}")
                .metadata(Map.of(
                        "className", "OtherHelper",
                        "elementName", "reset",
                        "type", "METHOD",
                        "rrf_score", 0.029,
                        "fusion_provenance", "DENSE_AND_SPARSE",
                        "dense_rank", 2,
                        "sparse_rank", 2
                ))
                .build();
        Document timeoutFieldDoc = Document.builder()
                .id("timeout-field")
                .text("private int timeoutMs = 1000;")
                .metadata(Map.of(
                        "className", "Config",
                        "elementName", "timeoutMs",
                        "type", "FIELD",
                        "rrf_score", 0.025,
                        "fusion_provenance", "DENSE_ONLY",
                        "dense_rank", 3
                ))
                .build();

        List<Document> candidates = List.of(configClassDoc, helperMethodDoc, timeoutFieldDoc);

        // When query mentions "field" and matches FIELD element timeoutMs, query forwarding exempts FIELD suppression
        CrossEncoderReranker.RerankOutcome fieldQueryOutcome = reranker.rerankWithReport(
                candidates,
                "What does the timeoutMs field in Config control?",
                QueryIntent.CLASS,
                "Config",
                List.of("Config", "timeoutMs"),
                2);
        List<String> fieldQueryIds = fieldQueryOutcome.documents().stream().map(Document::getId).toList();
        assertTrue(fieldQueryIds.contains("timeout-field"),
                "Field-level query must forward query to heuristic reranker and keep FIELD chunk in top-2: " + fieldQueryIds);

        // Contrast: without a field cue in query, Config declaration collision suppresses non-field-query FIELD chunk out of top-2
        CrossEncoderReranker.RerankOutcome classQueryOutcome = reranker.rerankWithReport(
                candidates,
                "Explain Config class",
                QueryIntent.CLASS,
                "Config",
                List.of("Config", "timeoutMs"),
                2);
        List<String> classQueryIds = classQueryOutcome.documents().stream().map(Document::getId).toList();
        assertFalse(classQueryIds.contains("timeout-field"),
                "Non-field CLASS query should still suppress colliding FIELD chunk out of top-2: " + classQueryIds);

        reranker.close();
    }
}
