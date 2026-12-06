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

    @Test
    @DisplayName("(a) High un-fused graph_score never compresses RRF consensus range or outranks RRF consensus docs")
    void testGraphScoreNeverCompressesRrfRangeOrOutranksConsensus() {
        config.setWRetrieval(10.0);
        config.setWCompleteness(2.0);

        Document rrfTop = new Document("rrfTop", "top consensus", Map.of(
                "type", "METHOD",
                "elementName", "alpha",
                RetrievalConstants.METADATA_RRF_SCORE, 0.023,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE));

        // Has lower RRF score plus full metadata completeness (would overtake rrfTop if RRF spread is compressed by graph_score=0.85)
        Document rrfSecond = new Document("rrfSecond", "second consensus", Map.of(
                "type", "METHOD",
                "elementName", "beta",
                "javadoc", "full javadoc",
                "signature", "void beta()",
                "relationships", Map.of("calls", List.of("x")),
                RetrievalConstants.METADATA_RRF_SCORE, 0.016,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE));

        Document graphNeighbor = new Document("graphOnly", "peripheral neighbor", Map.of(
                "type", "METHOD",
                "elementName", "unrelatedHelper",
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.85,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));

        List<Document> ranked = reranker.rerank(
                List.of(graphNeighbor, rrfSecond, rrfTop),
                QueryIntent.METHOD, "targetMethod", 3);

        assertEquals(List.of("rrfTop", "rrfSecond", "graphOnly"),
                ranked.stream().map(Document::getId).toList(),
                "RRF spread must stay uncompressed and un-fused graph_score=0.85 must stay below both DENSE_AND_SPARSE consensus hits");
    }

    @Test
    @DisplayName("(b) Mixed RRF, dense, sparse, graph, and unscored SQL channels preserve monotonic intra-channel ordering")
    void testMixedChannelsPreserveMonotonicOrderAndNeutralSqlFloor() {
        config.setWRetrieval(10.0);
        config.setWCompleteness(0.0);
        config.setNeutralRetrievalScore(0.5);

        Document rrfHigh = new Document("rrfHigh", "c", Map.of(
                "type", "METHOD", RetrievalConstants.METADATA_RRF_SCORE, 0.024,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE));
        Document rrfLow = new Document("rrfLow", "c", Map.of(
                "type", "METHOD", RetrievalConstants.METADATA_RRF_SCORE, 0.012,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE));

        Document denseHigh = new Document("denseHigh", "c", Map.of(
                "type", "METHOD", RetrievalConstants.METADATA_DENSE_SCORE, 0.92));
        Document denseLow = new Document("denseLow", "c", Map.of(
                "type", "METHOD", RetrievalConstants.METADATA_DENSE_SCORE, 0.55));

        Document sparseHigh = new Document("sparseHigh", "c", Map.of(
                "type", "METHOD", RetrievalConstants.METADATA_SPARSE_SCORE, 14.5));
        Document sparseLow = new Document("sparseLow", "c", Map.of(
                "type", "METHOD", RetrievalConstants.METADATA_SPARSE_SCORE, 3.2));

        Document sqlUnscored = new Document("sqlUnscored", "c", Map.of(
                "type", "METHOD",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_METADATA)));

        Document graphHigh = new Document("graphHigh", "c", Map.of(
                "type", "METHOD", RetrievalConstants.METADATA_GRAPH_SCORE, 0.90,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));
        Document graphLow = new Document("graphLow", "c", Map.of(
                "type", "METHOD", RetrievalConstants.METADATA_GRAPH_SCORE, 0.40,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));

        List<Document> ranked = reranker.rerank(
                List.of(graphLow, sparseLow, denseLow, rrfLow, sqlUnscored, graphHigh, sparseHigh, denseHigh, rrfHigh),
                QueryIntent.METHOD, null, 10);

        List<String> ids = ranked.stream().map(Document::getId).toList();
        assertTrue(ids.indexOf("rrfHigh") < ids.indexOf("rrfLow"), "Higher RRF score must rank ahead of lower RRF score");
        assertTrue(ids.indexOf("denseHigh") < ids.indexOf("denseLow"), "Higher dense score must rank ahead of lower dense score");
        assertTrue(ids.indexOf("sparseHigh") < ids.indexOf("sparseLow"), "Higher sparse score must rank ahead of lower sparse score");
        assertTrue(ids.indexOf("graphHigh") < ids.indexOf("graphLow"), "Higher graph score must rank ahead of lower graph score");
        assertTrue(ids.indexOf("sqlUnscored") < ids.indexOf("graphHigh"),
                "Unscored SQL metadata match (neutral 0.5) must rank ahead of peripheral un-fused graph match (<=0.35)");
        assertTrue(ids.indexOf("rrfLow") < ids.indexOf("graphHigh"),
                "Lower-ranked DENSE_AND_SPARSE consensus hit must stay ahead of un-fused graph_score=0.90 neighbor");
    }

    @Test
    @DisplayName("(c) Diversity with maxSiblingChunks=2 and finalTopK=50 never drops primary target-class chunks behind peripheral graph neighbors")
    void testDiversityLargeTopKPreservesTargetClassChunksOverPeripheralGraphNeighbors() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setNeutralRetrievalScore(0.5);

        List<Document> candidates = new ArrayList<>();
        // 6 overloaded/sibling target-class chunks matching primary class "OrderService"
        for (int i = 1; i <= 6; i++) {
            candidates.add(new Document("target-" + i, "void process(Arg" + i + ") {}", Map.of(
                    "type", "METHOD",
                    "packageName", "com.acme.orders",
                    "className", "OrderService",
                    "elementName", "process",
                    "filePath", "src/main/java/com/acme/orders/OrderService.java",
                    RetrievalConstants.METADATA_RRF_SCORE, 0.022 - (i * 0.0005),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }

        // 8 distinct non-target primary dense/sparse docs
        for (int i = 1; i <= 8; i++) {
            candidates.add(new Document("primary-" + i, "void helper" + i + "() {}", Map.of(
                    "type", "METHOD",
                    "packageName", "com.acme.util" + i,
                    "className", "Util" + i,
                    "elementName", "helper" + i,
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.85 - (i * 0.02),
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));
        }

        // 45 peripheral graph-only neighbors (enough so total candidates = 59 > finalTopK = 50)
        // Mix both un-fused GRAPH_SCORE docs and 3-list RRF GRAPH_ONLY docs
        for (int i = 1; i <= 45; i++) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("type", "METHOD");
            meta.put("packageName", "com.acme.peripheral" + i);
            meta.put("className", "Peripheral" + i);
            meta.put("elementName", "extra" + i);
            meta.put(RetrievalConstants.METADATA_GRAPH_SCORE, 0.90 - (i * 0.01));
            meta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
            if (i % 2 == 0) {
                meta.put(RetrievalConstants.METADATA_RRF_SCORE, 0.006 - (i * 0.00005));
                meta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY);
            }
            candidates.add(new Document("graph-" + i, "void extra" + i + "() {}", meta));
        }

        List<Document> top50 = reranker.rerankWithSymbols(
                candidates, QueryIntent.METHOD, "OrderService", List.of("OrderService"), 50);

        assertEquals(50, top50.size());
        for (int i = 1; i <= 6; i++) {
            String targetId = "target-" + i;
            assertTrue(top50.stream().anyMatch(d -> targetId.equals(d.getId())),
                    "Primary target-class chunk " + targetId + " must not be displaced out of top-50 by peripheral graph neighbors");
        }

        // Also check RESERVED_SLOT parent policy does not displace deferred target-class chunks
        config.setParentSlotStrategy("RESERVED_SLOT");
        config.setMaxParentSlots(1);
        List<Document> reservedTop50 = reranker.rerankWithSymbols(
                candidates, QueryIntent.METHOD, "OrderService", List.of("OrderService"), 50);
        assertEquals(50, reservedTop50.size());
        for (int i = 1; i <= 6; i++) {
            String targetId = "target-" + i;
            assertTrue(reservedTop50.stream().anyMatch(d -> targetId.equals(d.getId())),
                    "Under RESERVED_SLOT, primary target-class chunk " + targetId + " must remain in top-50");
        }

        config.setParentSlotStrategy("PREPEND");
        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("(d) Handles empty metadata, non-finite values, zero-span pools, and deterministic tie-breaking")
    void testZeroSpanEmptyMetadataNonFiniteAndDeterministicTies() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(1);

        // Documents with empty metadata + zero-span identical RRF scores + non-finite score fallback
        Document a = new Document("doc-a", "a", Map.of(
                RetrievalConstants.METADATA_RRF_SCORE, 0.016));
        Document b = new Document("doc-b", "b", Map.of(
                RetrievalConstants.METADATA_RRF_SCORE, 0.016));
        Document cEmpty = new Document("doc-c", "c", Map.of());
        Document dNaN = new Document("doc-d", "d", Map.of(
                RetrievalConstants.METADATA_DENSE_SCORE, Double.NaN));

        // Encounter order must break ties deterministically even with zero-span RRF pool and empty/NaN metadata
        List<Document> result = reranker.rerank(
                Arrays.asList(null, a, b, cEmpty, dNaN), QueryIntent.METHOD, null, 4);
        assertEquals(4, result.size());
        assertEquals("doc-a", result.get(0).getId());
        assertEquals("doc-b", result.get(1).getId());
        // cEmpty and dNaN must keep distinct sibling keys (not collapse into ":::") and stay in encounter order
        assertEquals("doc-c", result.get(2).getId());
        assertEquals("doc-d", result.get(3).getId());

        // Single zero-span graph candidate + empty metadata docs must remain finite and deterministic
        Document gSingle = new Document("doc-g", "g", Map.of(RetrievalConstants.METADATA_GRAPH_SCORE, 0.7));
        List<Document> singleGraphResult = reranker.rerank(
                List.of(cEmpty, gSingle), QueryIntent.METHOD, null, 2);
        assertEquals(List.of("doc-c", "doc-g"), singleGraphResult.stream().map(Document::getId).toList());

        assertTrue(reranker.rerank(List.of(a), QueryIntent.METHOD, null, 0).isEmpty());
        assertTrue(reranker.rerank(List.of(a), QueryIntent.METHOD, null, -5).isEmpty());

        config.setDiversityEnabled(false);
    }
}
