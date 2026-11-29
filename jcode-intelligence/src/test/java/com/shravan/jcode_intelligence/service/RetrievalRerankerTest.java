package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.model.QueryIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RetrievalRerankerTest {

    private IntentRetrievalConfig config;
    private RetrievalReranker reranker;

    @BeforeEach
    void setUp() {
        config = new IntentRetrievalConfig();
        config.setWRetrieval(10.0);
        config.setWSymbol(1.0);
        config.setWCompleteness(1.0);
        config.setNeutralRetrievalScore(0.5);
        reranker = new RetrievalReranker(config);
    }

    @Test
    @DisplayName("Strategy name is heuristic")
    void testStrategyName() {
        assertEquals("heuristic", reranker.name());
    }

    @Test
    @DisplayName("Handles null and empty document lists gracefully")
    void testNullAndEmptyHandling() {
        assertTrue(reranker.rerank(null, QueryIntent.METHOD, null, 5).isEmpty());
        assertTrue(reranker.rerank(List.of(), QueryIntent.METHOD, null, 5).isEmpty());
    }

    @Test
    @DisplayName("Applies per-set min-max normalization preferring rrfScore over denseScore")
    void testMinMaxNormalizationAndRrfPreference() {
        // Doc 1 has rrfScore=0.08 and denseScore=0.9
        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "METHOD");
        m1.put("elementName", "foo");
        m1.put(RetrievalConstants.METADATA_RRF_SCORE, 0.08);
        m1.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.9);
        Document d1 = new Document("d1", "content1", m1);

        // Doc 2 has rrfScore=0.04 and denseScore=0.95
        Map<String, Object> m2 = new HashMap<>();
        m2.put("type", "METHOD");
        m2.put("elementName", "bar");
        m2.put(RetrievalConstants.METADATA_RRF_SCORE, 0.04);
        m2.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.95);
        Document d2 = new Document("d2", "content2", m2);

        // Doc 3 has rrfScore=0.02
        Map<String, Object> m3 = new HashMap<>();
        m3.put("type", "METHOD");
        m3.put("elementName", "baz");
        m3.put(RetrievalConstants.METADATA_RRF_SCORE, 0.02);
        Document d3 = new Document("d3", "content3", m3);

        // For METHOD intent: chunk weight is identical for all three.
        // rrfScore: min=0.02, max=0.08.
        // d1 norm = (0.08 - 0.02) / (0.08 - 0.02) = 1.0 -> retrieval bonus = 10.0 * 1.0 = 10.0
        // d2 norm = (0.04 - 0.02) / (0.08 - 0.02) = 0.3333 -> retrieval bonus = 10.0 * 0.3333 = 3.333
        // d3 norm = (0.02 - 0.02) / (0.08 - 0.02) = 0.0 -> retrieval bonus = 10.0 * 0.0 = 0.0
        // Because rrfScore is preferred, d1 ranks above d2 despite d2 having a higher denseScore!
        List<Document> reranked = reranker.rerank(List.of(d3, d2, d1), QueryIntent.METHOD, null, 5);

        assertEquals(3, reranked.size());
        assertEquals("d1", reranked.get(0).getId());
        assertEquals("d2", reranked.get(1).getId());
        assertEquals("d3", reranked.get(2).getId());
    }

    @Test
    @DisplayName("Unscored candidates receive configurable neutral score when other candidates are scored")
    void testNeutralScoreForUnscoredCandidate() {
        // d1: scored 1.0 (max)
        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "CLASS");
        m1.put(RetrievalConstants.METADATA_DENSE_SCORE, 1.0);
        Document d1 = new Document("d1", "class 1", m1);

        // d2: unscored -> should get neutral score = 0.5
        Map<String, Object> m2 = new HashMap<>();
        m2.put("type", "CLASS");
        Document d2 = new Document("d2", "class 2", m2);

        // d3: scored 0.0 (min)
        Map<String, Object> m3 = new HashMap<>();
        m3.put("type", "CLASS");
        m3.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.0);
        Document d3 = new Document("d3", "class 3", m3);

        List<Document> reranked = reranker.rerank(List.of(d3, d2, d1), QueryIntent.CLASS, null, 3);

        assertEquals(3, reranked.size());
        assertEquals("d1", reranked.get(0).getId(), "d1 with max score (1.0) must rank first");
        assertEquals("d2", reranked.get(1).getId(), "d2 with neutral score (0.5) must rank second");
        assertEquals("d3", reranked.get(2).getId(), "d3 with min score (0.0) must rank third");
    }

    @Test
    @DisplayName("Entirely unscored candidate set skips the retrieval term")
    void testEntirelyUnscoredSetSkipsRetrievalTerm() {
        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "METHOD");
        m1.put("elementName", "searchUser");
        Document d1 = new Document("d1", "content1", m1);

        Map<String, Object> m2 = new HashMap<>();
        m2.put("type", "CLASS");
        m2.put("className", "UserService");
        Document d2 = new Document("d2", "content2", m2);

        // Neither document has denseScore or rrfScore.
        // For CLASS intent, CLASS chunk weight is 2.0 (score: 20.0), METHOD chunk weight is 1.0 (score: 10.0).
        // Since retrieval term is skipped (0.0), CLASS must rank first solely based on type and symbol weights.
        List<Document> reranked = reranker.rerank(List.of(d1, d2), QueryIntent.CLASS, null, 2);

        assertEquals(2, reranked.size());
        assertEquals("d2", reranked.get(0).getId(), "CLASS chunk must win under CLASS intent when unscored");
    }

    @Test
    @DisplayName("Preserves exact symbol matches and partial fragment matches")
    void testExactSymbolMatches() {
        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "METHOD");
        m1.put("elementName", "executeJob");
        Document d1 = new Document("d1", "content1", m1);

        Map<String, Object> m2 = new HashMap<>();
        m2.put("type", "METHOD");
        m2.put("elementName", "executeJob#1"); // fragment match (+90)
        Document d2 = new Document("d2", "content2", m2);

        Map<String, Object> m3 = new HashMap<>();
        m3.put("type", "CLASS");
        m3.put("className", "executeJob"); // class match (+80)
        Document d3 = new Document("d3", "content3", m3);

        Map<String, Object> m4 = new HashMap<>();
        m4.put("type", "METHOD");
        m4.put("elementName", "otherMethod"); // no match (0)
        Document d4 = new Document("d4", "content4", m4);

        List<Document> reranked = reranker.rerank(List.of(d4, d3, d2, d1), QueryIntent.METHOD, "executeJob", 4);

        assertEquals(4, reranked.size());
        assertEquals("d1", reranked.get(0).getId(), "Exact element match (+100) must rank first");
        assertEquals("d2", reranked.get(1).getId(), "Fragment match (+90) must rank second");
        assertEquals("d3", reranked.get(2).getId(), "Class match (+80) must rank third");
        assertEquals("d4", reranked.get(3).getId(), "Non-matching must rank last");
    }

    @Test
    @DisplayName("Preserves intent-specific FIELD behavior: filtered in ARCHITECTURE, demoted in DESIGN and PACKAGE")
    void testFieldChunkBehavior() {
        Map<String, Object> fieldMeta = new HashMap<>();
        fieldMeta.put("type", "FIELD");
        Document fieldDoc = new Document("f1", "private int count;", fieldMeta);

        Map<String, Object> classMeta = new HashMap<>();
        classMeta.put("type", "CLASS");
        Document classDoc = new Document("c1", "public class Engine {}", classMeta);

        // 1. In ARCHITECTURE intent, FIELD chunks are strictly excluded (0 returned)
        List<Document> archResult = reranker.rerank(List.of(fieldDoc, classDoc), QueryIntent.ARCHITECTURE, null, 5);
        assertEquals(1, archResult.size());
        assertEquals("c1", archResult.get(0).getId());

        // 2. In DESIGN intent, FIELD chunks receive -30 demotion
        List<Document> designResult = reranker.rerank(List.of(fieldDoc, classDoc), QueryIntent.DESIGN, null, 5);
        assertEquals(2, designResult.size());
        assertEquals("c1", designResult.get(0).getId());
        assertEquals("f1", designResult.get(1).getId());
    }

    @Test
    @DisplayName("Maintains stable ties preserving encounter order for equal-scoring documents")
    void testStableTies() {
        Map<String, Object> m1 = Map.of("type", "METHOD", "elementName", "test");
        Map<String, Object> m2 = Map.of("type", "METHOD", "elementName", "test");
        Map<String, Object> m3 = Map.of("type", "METHOD", "elementName", "test");

        Document d1 = new Document("d1", "m1", m1);
        Document d2 = new Document("d2", "m2", m2);
        Document d3 = new Document("d3", "m3", m3);

        List<Document> reranked = reranker.rerank(List.of(d1, d2, d3), QueryIntent.METHOD, null, 3);
        assertEquals(List.of("d1", "d2", "d3"), reranked.stream().map(Document::getId).toList());

        List<Document> reversed = reranker.rerank(List.of(d3, d2, d1), QueryIntent.METHOD, null, 3);
        assertEquals(List.of("d3", "d2", "d1"), reversed.stream().map(Document::getId).toList());
    }

    @Test
    @DisplayName("Completeness tie-breaker remains strictly below w_retrieval even if misconfigured")
    void testCompletenessTieBreakerBelowWRetrieval() {
        // Set wCompleteness higher than wRetrieval to test bounding
        config.setWRetrieval(5.0);
        config.setWCompleteness(50.0); // should be clamped below 5.0

        Map<String, Object> completeMeta = new HashMap<>();
        completeMeta.put("type", "METHOD");
        completeMeta.put("javadoc", "Some doc");
        completeMeta.put("signature", "public void run()");
        completeMeta.put("relationships", Map.of("calls", List.of("m2")));
        completeMeta.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.1); // lower retrieval score

        Map<String, Object> incompleteMeta = new HashMap<>();
        incompleteMeta.put("type", "METHOD");
        incompleteMeta.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.9); // higher retrieval score

        Document completeDoc = new Document("complete", "code", completeMeta);
        Document highRetrievalDoc = new Document("retrievalWinner", "code", incompleteMeta);

        // High retrieval doc has normalized retrieval score = 1.0 (5.0 points)
        // Complete doc has normalized retrieval score = 0.0 (0.0 points) + completeness bonus (< 5.0 points)
        // High retrieval doc MUST still win because completeness bonus cannot exceed wRetrieval!
        List<Document> result = reranker.rerank(List.of(completeDoc, highRetrievalDoc), QueryIntent.METHOD, null, 2);

        assertEquals("retrievalWinner", result.get(0).getId(),
                "Higher retrieval score must dominate completeness bonus because completeness is bounded below w_retrieval");
    }

    @Test
    @DisplayName("Truncates results to finalTopK")
    void testTruncation() {
        List<Document> docs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            docs.add(new Document("d" + i, "code", Map.of("type", "METHOD")));
        }

        List<Document> top5 = reranker.rerank(docs, QueryIntent.METHOD, null, 5);
        assertEquals(5, top5.size());

        List<Document> top10 = reranker.rerank(docs, QueryIntent.METHOD, null, 10);
        assertEquals(10, top10.size());
    }

    @Test
    @DisplayName("Multi-symbol matching awards bonuses for any matching symbol in multi-symbol queries")
    void testMultiSymbolMatching() {
        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "METHOD");
        m1.put("elementName", "execute");
        m1.put("className", "Command");
        Document d1 = new Document("d1", "execute code", m1);

        Map<String, Object> m2 = new HashMap<>();
        m2.put("type", "CLASS");
        m2.put("className", "ApiClient");
        m2.put("elementName", "ApiClient");
        Document d2 = new Document("d2", "ApiClient code", m2);

        Map<String, Object> m3 = new HashMap<>();
        m3.put("type", "METHOD");
        m3.put("elementName", "unrelated");
        Document d3 = new Document("d3", "unrelated code", m3);

        List<Document> result = reranker.rerankWithSymbols(List.of(d3, d2, d1), QueryIntent.WORKFLOW, List.of("ApiClient", "execute"), 3);

        assertEquals(3, result.size());
        // Both d1 and d2 received symbol bonuses, so both should outrank unrelated d3
        assertTrue(result.indexOf(d1) < result.indexOf(d3));
        assertTrue(result.indexOf(d2) < result.indexOf(d3));
    }

    @Test
    @DisplayName("Test-source demotion heavily demotes test files compared to production sources")
    void testSourceDemotion() {
        Map<String, Object> prodMeta = new HashMap<>();
        prodMeta.put("type", "METHOD");
        prodMeta.put("elementName", "parse");
        prodMeta.put("filePath", "src/main/java/com/shravan/Parser.java");
        Document prodDoc = new Document("prod", "prod code", prodMeta);

        Map<String, Object> testMeta = new HashMap<>();
        testMeta.put("type", "METHOD");
        testMeta.put("elementName", "parse");
        testMeta.put("filePath", "src/test/java/com/shravan/ParserTest.java");
        Document testDoc = new Document("test", "test code", testMeta);

        List<Document> result = reranker.rerank(List.of(testDoc, prodDoc), QueryIntent.METHOD, "parse", 2);

        assertEquals("prod", result.get(0).getId(), "Production source must rank first due to -35 test demotion");
        assertEquals("test", result.get(1).getId());
    }

    @Test
    @DisplayName("RESERVED_SLOT parent slot policy prevents parent class summaries from crowding out primary method chunks")
    void testReservedSlotPreventsMethodDisplacement() {
        config.setParentSlotStrategy("RESERVED_SLOT");
        config.setMaxParentSlots(1);

        // 3 parent class summaries
        Document p1 = new Document("p1", "parent 1", Map.of("type", "CLASS", "className", "P1", "is_parent_context", true));
        Document p2 = new Document("p2", "parent 2", Map.of("type", "CLASS", "className", "P2", "is_parent_context", true));
        Document p3 = new Document("p3", "parent 3", Map.of("type", "CLASS", "className", "P3", "is_parent_context", true));

        // 2 method chunks
        Document m1 = new Document("m1", "method 1", Map.of("type", "METHOD", "elementName", "runTask", RetrievalConstants.METADATA_DENSE_SCORE, 0.9));
        Document m2 = new Document("m2", "method 2", Map.of("type", "METHOD", "elementName", "doStep", RetrievalConstants.METADATA_DENSE_SCORE, 0.8));

        // In METHOD intent at finalTopK=3:
        // Under RESERVED_SLOT with maxParentSlots=1, at most 1 parent is admitted into top 3, allowing both methods to be included!
        List<Document> result = reranker.rerank(List.of(p1, p2, p3, m1, m2), QueryIntent.METHOD, "runTask", 3);

        assertEquals(3, result.size());
        assertTrue(result.contains(m1), "Matching method m1 must be included in top 3");
        assertTrue(result.contains(m2), "Method m2 must be included in top 3 and not displaced by parent summaries");
        long parentCount = result.stream().filter(d -> Boolean.TRUE.equals(d.getMetadata().get("is_parent_context"))).count();
        assertEquals(1, parentCount, "At most 1 parent summary admitted into top 3 under RESERVED_SLOT");

        config.setParentSlotStrategy("PREPEND");
    }

    @Test
    @DisplayName("Diversity reranking prevents sibling overloads from monopolizing top ranks")
    void testDiversityRerankingPreventsSiblingOverloadMonopoly() {
        // 4 overloads of VoidVisitorAdapter::visit
        Document v1 = new Document("v1", "visit 1", Map.of("type", "METHOD", "className", "VoidVisitorAdapter", "elementName", "visit", RetrievalConstants.METADATA_DENSE_SCORE, 0.95));
        Document v2 = new Document("v2", "visit 2", Map.of("type", "METHOD", "className", "VoidVisitorAdapter", "elementName", "visit", RetrievalConstants.METADATA_DENSE_SCORE, 0.94));
        Document v3 = new Document("v3", "visit 3", Map.of("type", "METHOD", "className", "VoidVisitorAdapter", "elementName", "visit", RetrievalConstants.METADATA_DENSE_SCORE, 0.93));
        Document v4 = new Document("v4", "visit 4", Map.of("type", "METHOD", "className", "VoidVisitorAdapter", "elementName", "visit", RetrievalConstants.METADATA_DENSE_SCORE, 0.92));

        // 1 complementary method Node::accept
        Document acc = new Document("acc", "accept", Map.of("type", "METHOD", "className", "Node", "elementName", "accept", RetrievalConstants.METADATA_DENSE_SCORE, 0.85));

        // 1. Without diversity enabled (baseline), all 4 visits occupy top 4, pushing acc to rank 5
        config.setDiversityEnabled(false);
        List<Document> baselineResult = reranker.rerank(List.of(v1, v2, v3, v4, acc), QueryIntent.METHOD, "visit", 3);
        assertEquals(3, baselineResult.size());
        assertEquals("v1", baselineResult.get(0).getId());
        assertEquals("v2", baselineResult.get(1).getId());
        assertEquals("v3", baselineResult.get(2).getId());
        assertFalse(baselineResult.contains(acc), "Without diversity, acc is pushed out of top 3 by sibling overloads");

        // 2. With diversity enabled and maxSiblingChunks = 2, only 2 visits occupy top 2, admitting acc into rank 3!
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        List<Document> diverseTop3 = reranker.rerank(List.of(v1, v2, v3, v4, acc), QueryIntent.METHOD, "visit", 3);
        assertEquals(3, diverseTop3.size());
        assertEquals("v1", diverseTop3.get(0).getId());
        assertEquals("v2", diverseTop3.get(1).getId());
        assertEquals("acc", diverseTop3.get(2).getId(), "With diversity, acc enters top 3 because 3rd sibling overload is deferred");

        // 3. At top 5, all overloads are preserved (deferred siblings fill remaining slots)
        List<Document> diverseTop5 = reranker.rerank(List.of(v1, v2, v3, v4, acc), QueryIntent.METHOD, "visit", 5);
        assertEquals(5, diverseTop5.size());
        assertTrue(diverseTop5.contains(v3), "Deferred sibling v3 is preserved in top 5");
        assertTrue(diverseTop5.contains(v4), "Deferred sibling v4 is preserved in top 5");

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("Same-named classes and members across different packages do not share sibling group")
    void testSameNamedMembersAcrossDifferentPackagesDoNotCollide() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(1);

        // Document in package com.github.javaparser.ast
        Document d1 = new Document("d1", "node 1", Map.of(
                "type", "CLASS", "className", "Node", "elementName", "Node", "packageName", "com.github.javaparser.ast",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.95));

        // Document in package org.somewhere.else with same class name "Node"
        Document d2 = new Document("d2", "node 2", Map.of(
                "type", "CLASS", "className", "Node", "elementName", "Node", "packageName", "org.somewhere.else",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.94));

        // Under maxSiblingChunks=1, both d1 and d2 MUST be admitted because their packages differ!
        List<Document> result = reranker.rerank(List.of(d1, d2), QueryIntent.CLASS, "Node", 2);
        assertEquals(2, result.size());
        assertEquals("d1", result.get(0).getId());
        assertEquals("d2", result.get(1).getId(), "d2 must not be treated as sibling of d1 because packages differ");

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("Multi-symbol reranking gives primary match precedence over secondary-only match and grants multi-symbol bonus")
    void testPrimaryMatchPrecedenceOverSecondaryOnlyMatch() {
        // Doc 1 (matches primary symbol "unlink" and secondary symbol "Node"): Method in Node class
        Document dBoth = new Document("dBoth", "void unlink() {}", Map.of(
                "type", "METHOD", "methodName", "unlink", "elementName", "unlink", "className", "Node",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.70));

        // Doc 2 (matches primary symbol "unlink" ONLY): Method in another class
        Document dPrimaryOnly = new Document("dPrimaryOnly", "void unlink() {}", Map.of(
                "type", "METHOD", "methodName", "unlink", "elementName", "unlink", "className", "OtherClass",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.70));

        // Doc 3 (matches secondary symbol "Node" ONLY): Has higher base retrieval score!
        Document dSecondaryOnly = new Document("dSecondaryOnly", "class Node {}", Map.of(
                "type", "CLASS", "className", "Node", "elementName", "Node",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.99));

        // Primary: "unlink", Target symbols: ["unlink", "Node"]
        List<Document> result = reranker.rerankWithSymbols(
                List.of(dSecondaryOnly, dPrimaryOnly, dBoth),
                QueryIntent.METHOD,
                "unlink",
                List.of("unlink", "Node"),
                3
        );

        assertEquals(3, result.size());
        assertEquals("dBoth", result.get(0).getId(), "Document matching both primary and secondary symbols must rank #1");
        assertEquals("dPrimaryOnly", result.get(1).getId(), "Document matching primary target must rank ahead of secondary-only match");
        assertEquals("dSecondaryOnly", result.get(2).getId(), "Secondary-only match must not take a slot ahead of the primary target");
    }

    @Test
    @DisplayName("Exact class query grants combined element and class bonuses to matching type chunks")
    void testExactClassQueryReceivesCombinedElementAndClassBonus() {
        // Doc 1: CLASS chunk where both elementName and className match "OrderService"
        Document dClass = new Document("dClass", "class OrderService {}", Map.of(
                "type", "CLASS", "className", "OrderService", "elementName", "OrderService",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.80));

        // Doc 2: METHOD chunk inside OrderService where only className matches
        Document dMethod = new Document("dMethod", "void process() {}", Map.of(
                "type", "METHOD", "className", "OrderService", "elementName", "process",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.85));

        // Doc 3: Unrelated class
        Document dOther = new Document("dOther", "class OtherService {}", Map.of(
                "type", "CLASS", "className", "OtherService", "elementName", "OtherService",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.90));

        List<Document> result = reranker.rerank(List.of(dOther, dMethod, dClass), QueryIntent.CLASS, "OrderService", 3);

        assertEquals(3, result.size());
        assertEquals("dClass", result.get(0).getId(), "Exact class chunk with both element and class match must rank #1");
    }
}
