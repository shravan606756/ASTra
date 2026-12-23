package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.StructuralQueryPlan;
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

    @Test
    @DisplayName("(a) WORKFLOW/RELATIONSHIP with 60+ non-graph candidates admits top graph-only collaborators in top-10 and top-50")
    void testMultiHopAdmitsStrongGraphCollaboratorsWithinTopKDespiteNonGraphOverflow() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setMaxClassHelperChunks(3);
        config.setMaxGraphEvidenceSlots(5);

        List<Document> pool = new ArrayList<>();
        // 65 non-graph candidates across AnchorClass helpers and distinct classes (all beating graph raw score)
        for (int i = 1; i <= 40; i++) {
            pool.add(new Document("anchor-" + i, "void helper" + i + "() {}", Map.of(
                    "type", "METHOD",
                    "packageName", "com.acme.printer",
                    "className", "LexicalPreservingPrinter",
                    "elementName", "helper" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.025 - (i * 0.0001),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }
        for (int i = 1; i <= 25; i++) {
            pool.add(new Document("dense-" + i, "void extra" + i + "() {}", Map.of(
                    "type", "METHOD",
                    "packageName", "com.acme.other" + i,
                    "className", "OtherClass" + i,
                    "elementName", "extra" + i,
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.90 - (i * 0.01),
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));
        }

        // 4 strong distinct graph-only collaborators discovered via ROUTE_GRAPH
        for (int i = 1; i <= 4; i++) {
            Map<String, Object> gMeta = new HashMap<>();
            gMeta.put("type", "METHOD");
            gMeta.put("packageName", "com.acme.collab" + i);
            gMeta.put("className", "Collaborator" + i);
            gMeta.put("elementName", "collaborate" + i);
            gMeta.put("edge_tier", 1);
            gMeta.put(RetrievalConstants.METADATA_GRAPH_SCORE, 0.85 - (i * 0.05));
            gMeta.put(RetrievalConstants.METADATA_GRAPH_HOP, 1);
            gMeta.put(RetrievalConstants.METADATA_GRAPH_RANK, i);
            gMeta.put(RetrievalConstants.METADATA_RRF_SCORE, 0.007 - (i * 0.0002));
            gMeta.put(RetrievalConstants.METADATA_RRF_RANK, 50 + i);
            gMeta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY);
            gMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
            pool.add(new Document("graph-collab-" + i, "void collaborate" + i + "() {}", gMeta));
        }

        // At top-10 on WORKFLOW: anchor helpers are capped, and strong graph collaborators reserve slots in top-10
        List<Document> workflowTop10 = reranker.rerankWithSymbols(
                pool, QueryIntent.WORKFLOW, "LexicalPreservingPrinter", List.of("LexicalPreservingPrinter"), 10);
        assertEquals(10, workflowTop10.size());
        long graphInTop10 = workflowTop10.stream().filter(d -> d.getId().startsWith("graph-collab-")).count();
        assertTrue(graphInTop10 >= 3,
                "Expected at least 3 strong graph collaborators in WORKFLOW top-10, got " + graphInTop10);

        // At top-50 on RELATIONSHIP: all 4 distinct strong graph collaborators enter top-50 rather than being dropped
        List<Document> relationshipTop50 = reranker.rerankWithSymbols(
                pool, QueryIntent.RELATIONSHIP, "LexicalPreservingPrinter", List.of("LexicalPreservingPrinter"), 50);
        assertEquals(50, relationshipTop50.size());
        for (int i = 1; i <= 4; i++) {
            String expectedId = "graph-collab-" + i;
            assertTrue(relationshipTop50.stream().anyMatch(d -> expectedId.equals(d.getId())),
                    "Strong graph collaborator " + expectedId + " must enter RELATIONSHIP top-50");
        }

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("(b) Per-class helper cap defers excess same-class helpers and exempts direct member symbol matches")
    void testPerClassHelperCapPreventsAnchorMonopolyAndPreservesDirectSymbolMatch() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setMaxClassHelperChunks(3);
        config.setMaxGraphEvidenceSlots(5);

        List<Document> pool = new ArrayList<>();
        // 20 distinct helper methods on AnchorClass "CompilationUnit" (none matching target method "accept")
        for (int i = 1; i <= 20; i++) {
            pool.add(new Document("cu-helper-" + i, "void helper" + i + "() {}", Map.of(
                    "type", "METHOD",
                    "packageName", "com.github.javaparser.ast",
                    "className", "CompilationUnit",
                    "elementName", "helper" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.025 - (i * 0.0002),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }
        // Explicitly extracted target member on the same class ("CompilationUnit#accept") that appears lower in raw score
        pool.add(new Document("cu-target-method", "void accept() {}", Map.of(
                "type", "METHOD",
                "packageName", "com.github.javaparser.ast",
                "className", "CompilationUnit",
                "elementName", "accept",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.70,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));

        // Graph-discovered callee interface & implementation
        Document calleeIface = new Document("graph-iface", "interface VoidVisitor {}", Map.of(
                "type", "INTERFACE",
                "packageName", "com.github.javaparser.ast.visitor",
                "className", "VoidVisitor",
                "elementName", "VoidVisitor",
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.85,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_RANK, 1,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));
        Document calleeImpl = new Document("graph-impl", "class VoidVisitorAdapter {}", Map.of(
                "type", "CLASS",
                "packageName", "com.github.javaparser.ast.visitor",
                "className", "VoidVisitorAdapter",
                "elementName", "VoidVisitorAdapter",
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.72,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_RANK, 2,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));
        pool.add(calleeIface);
        pool.add(calleeImpl);

        List<Document> top10 = reranker.rerankWithSymbols(
                pool, QueryIntent.WORKFLOW, "CompilationUnit", List.of("CompilationUnit", "accept"), 10);

        assertEquals(10, top10.size());
        List<String> top6Ids = top10.subList(0, 6).stream().map(Document::getId).toList();
        assertTrue(top6Ids.contains("cu-target-method"),
                "Directly matched extracted member cu-target-method must bypass class helper cap: " + top6Ids);
        assertTrue(top6Ids.contains("graph-iface"),
                "Graph-discovered interface must enter ranks 1..6 ahead of excess CompilationUnit helpers: " + top6Ids);
        assertTrue(top6Ids.contains("graph-impl"),
                "Graph-discovered callee must enter ranks 1..6 ahead of excess CompilationUnit helpers: " + top6Ids);

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("(c) CLASS and METHOD single-entity lookups still keep primary targets ahead of all peripheral graph neighbors")
    void testSingleEntityPrecisionPreservedWithoutPeripheralDisplacement() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setMaxClassHelperChunks(3);
        config.setMaxGraphEvidenceSlots(5);

        List<Document> candidates = new ArrayList<>();
        // Exact CLASS primary target + 5 member methods of OrderService
        candidates.add(new Document("order-class", "class OrderService {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.orders",
                "className", "OrderService",
                "elementName", "OrderService",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.85,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));
        for (int i = 1; i <= 5; i++) {
            candidates.add(new Document("order-m" + i, "void m" + i + "() {}", Map.of(
                    "type", "METHOD",
                    "packageName", "com.acme.orders",
                    "className", "OrderService",
                    "elementName", "m" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.022 - (i * 0.001),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }

        // High-scoring strong-looking graph-only neighbors (must NOT displace CLASS/METHOD primary target chunks!)
        for (int i = 1; i <= 4; i++) {
            Map<String, Object> gMeta = new HashMap<>();
            gMeta.put("type", "CLASS");
            gMeta.put("packageName", "com.acme.neighbor" + i);
            gMeta.put("className", "Neighbor" + i);
            gMeta.put("elementName", "Neighbor" + i);
            gMeta.put("edge_tier", 1);
            gMeta.put(RetrievalConstants.METADATA_GRAPH_SCORE, 0.95);
            gMeta.put(RetrievalConstants.METADATA_GRAPH_HOP, 1);
            gMeta.put(RetrievalConstants.METADATA_GRAPH_RANK, i);
            gMeta.put(RetrievalConstants.METADATA_RRF_SCORE, 0.015);
            gMeta.put(RetrievalConstants.METADATA_RRF_RANK, i);
            gMeta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY);
            gMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
            candidates.add(new Document("graph-peripheral-" + i, "class Neighbor" + i + " {}", gMeta));
        }

        List<Document> classTop6 = reranker.rerankWithSymbols(
                candidates, QueryIntent.CLASS, "OrderService", List.of("OrderService"), 6);
        assertEquals("order-class", classTop6.get(0).getId());
        assertFalse(classTop6.stream().anyMatch(d -> d.getId().startsWith("graph-peripheral-")),
                "CLASS intent must keep all 6 OrderService chunks ahead of peripheral graph neighbors");

        List<Document> methodTop6 = reranker.rerankWithSymbols(
                candidates, QueryIntent.METHOD, "m1", List.of("m1", "OrderService"), 6);
        assertEquals("order-m1", methodTop6.get(0).getId());
        assertFalse(methodTop6.stream().anyMatch(d -> d.getId().startsWith("graph-peripheral-")),
                "METHOD intent must keep all primary OrderService chunks ahead of peripheral graph neighbors");

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("CLASS query with matched declaration demotes FIELD noise (e.g., typeSolver fields) below implementation and method chunks")
    void testClassQueryDemotesFieldCollisionsBelowDeclarationAndImplementations() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);

        List<Document> pool = new ArrayList<>();
        // Exact interface declaration match for "TypeSolver"
        pool.add(new Document("ts-iface", "public interface TypeSolver {}", Map.of(
                "type", "INTERFACE",
                "packageName", "com.github.javaparser.resolution",
                "className", "TypeSolver",
                "elementName", "TypeSolver",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.90,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));

        // 10 colliding FIELD chunks named "typeSolver" across unrelated classes (previously scored +100 elementBonus)
        for (int i = 1; i <= 10; i++) {
            pool.add(new Document("field-" + i, "private TypeSolver typeSolver;", Map.of(
                    "type", "FIELD",
                    "packageName", "com.github.javaparser.client" + i,
                    "className", "Client" + i,
                    "elementName", "typeSolver",
                    RetrievalConstants.METADATA_RRF_SCORE, 0.022 - (i * 0.0005),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }

        // Real concrete implementation discovered via 1-hop IMPLEMENTS graph edge
        pool.add(new Document("combined-ts", "public class CombinedTypeSolver implements TypeSolver {}", Map.of(
                "type", "CLASS",
                "packageName", "com.github.javaparser.resolution.typesolvers",
                "className", "CombinedTypeSolver",
                "elementName", "CombinedTypeSolver",
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.90,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_RANK, 1,
                RetrievalConstants.METADATA_RRF_SCORE, 0.004,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));

        List<Document> top8 = reranker.rerankWithSymbols(
                pool, QueryIntent.CLASS, "TypeSolver", List.of("TypeSolver"), 8);
        List<String> top5Ids = top8.subList(0, 5).stream().map(Document::getId).toList();
        assertEquals("ts-iface", top8.get(0).getId());
        assertTrue(top5Ids.contains("combined-ts"),
                "CombinedTypeSolver must outrank typeSolver FIELD noise and enter top-5: " + top5Ids);
        assertTrue(top8.indexOf(pool.get(pool.size() - 1)) < top8.indexOf(pool.get(1)),
                "1-hop CombinedTypeSolver must rank ahead of demoted typeSolver field chunks");

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("WORKFLOW without graph preserves CLASS declarations and lowercase query-matched methods (parse/setup/print) ahead of overflow")
    void testWorkflowWithoutGraphPreservesDeclarationsAndQueryMatchedLowercaseMethods() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setMaxClassHelperChunks(3);
        config.setMaxGraphEvidenceSlots(5);

        List<Document> pool = new ArrayList<>();
        // CLASS + 2 CONSTRUCTORs on JavaParser (previously consumed maxClassHelperChunks=3!)
        pool.add(new Document("jp-class", "public class JavaParser {}", Map.of(
                "type", "CLASS", "packageName", "com.github.javaparser", "className", "JavaParser", "elementName", "JavaParser",
                RetrievalConstants.METADATA_RRF_SCORE, 0.025,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        pool.add(new Document("jp-ctor-1", "public JavaParser() {}", Map.of(
                "type", "CONSTRUCTOR", "packageName", "com.github.javaparser", "className", "JavaParser", "elementName", "JavaParser",
                RetrievalConstants.METADATA_RRF_SCORE, 0.024,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        pool.add(new Document("jp-ctor-2", "public JavaParser(ParserConfiguration c) {}", Map.of(
                "type", "CONSTRUCTOR", "packageName", "com.github.javaparser", "className", "JavaParser", "elementName", "JavaParser",
                RetrievalConstants.METADATA_RRF_SCORE, 0.023,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));

        // 55 unrelated OtherClass candidates (NO graph candidates -> simulating --no-graph)
        for (int i = 1; i <= 55; i++) {
            pool.add(new Document("other-" + i, "void noise" + i + "() {}", Map.of(
                    "type", "METHOD", "packageName", "com.acme.other" + i, "className", "OtherClass" + i, "elementName", "noise" + i,
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.90 - (i * 0.005),
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));
        }

        // Target lowercase method parse() slightly lower in RRF score
        pool.add(new Document("jp-parse", "public ParseResult<CompilationUnit> parse(String code) {}", Map.of(
                "type", "METHOD", "packageName", "com.github.javaparser", "className", "JavaParser", "elementName", "parse",
                RetrievalConstants.METADATA_RRF_SCORE, 0.020,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));

        List<Document> top20 = reranker.rerank(
                pool, "How does JavaParser parse a Java source file?", QueryIntent.WORKFLOW, "JavaParser", List.of("JavaParser"), 20);
        assertTrue(top20.stream().anyMatch(d -> "jp-parse".equals(d.getId())),
                "Lowercase query-matched method JavaParser.parse must remain in top-20 without graph");

        // Even WITH graph candidates active, CLASS declarations + lowercase query-matched methods bypass maxClassHelperChunks!
        pool.add(new Document("graph-pr", "public class ParseResult {}", Map.of(
                "type", "CLASS", "packageName", "com.github.javaparser", "className", "ParseResult", "elementName", "ParseResult",
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.85, RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_RANK, 1, RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));
        List<Document> top20Graph = reranker.rerank(
                pool, "How does JavaParser parse a Java source file?", QueryIntent.WORKFLOW, "JavaParser", List.of("JavaParser"), 20);
        assertTrue(top20Graph.stream().anyMatch(d -> "jp-parse".equals(d.getId())),
                "Lowercase query-matched method JavaParser.parse must bypass class helper cap when graph is active");

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("WORKFLOW and METHOD suppress colliding FIELD symbol bonus (e.g., javaParser fields) when declarations match")
    void testWorkflowAndMethodSuppressFieldSymbolCollision() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);

        Document jpClass = new Document("jp-class", "public class JavaParser {}", Map.of(
                "type", "CLASS", "packageName", "com.github.javaparser", "className", "JavaParser", "elementName", "JavaParser",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.90,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR)));
        Document jpField = new Document("jp-field", "private final JavaParser javaParser;", Map.of(
                "type", "FIELD", "packageName", "com.github.javaparser.symbolsolver", "className", "JavaParserTypeSolver", "elementName", "javaParser",
                RetrievalConstants.METADATA_RRF_SCORE, 0.024,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE)));
        Document sourceRootParse = new Document("sr-parse", "public List<ParseResult> tryToParse() {}", Map.of(
                "type", "METHOD", "packageName", "com.github.javaparser.utils", "className", "SourceRoot", "elementName", "tryToParse",
                RetrievalConstants.METADATA_RRF_SCORE, 0.020,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE)));

        List<Document> wf = reranker.rerank(
                List.of(jpField, jpClass, sourceRootParse), "How does JavaParser parse a Java source file?",
                QueryIntent.WORKFLOW, "JavaParser", List.of("JavaParser"), 3);
        assertEquals("jp-field", wf.get(2).getId(),
                "Colliding javaParser FIELD chunk must be demoted behind SourceRoot.tryToParse in WORKFLOW: " + wf.stream().map(Document::getId).toList());

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("Competitive graph interleaving places strong collaborators inside ranks 5..15 at k=25 and k=50, and calibrates partial graph consensus")
    void testCompetitiveGraphInterleavingAtTop25And50AndCalibratedPartialConsensus() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setMaxClassHelperChunks(4);
        config.setMaxGraphEvidenceSlots(5);

        List<Document> pool = new ArrayList<>();
        // 48 non-graph primary docs across distinct classes (previously pushed graph slots to 21..25 / 46..50)
        for (int i = 1; i <= 48; i++) {
            pool.add(new Document("primary-" + i, "void step" + i + "() {}", Map.of(
                    "type", "METHOD", "packageName", "com.acme.p" + i, "className", "Primary" + i, "elementName", "step" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.030 - (i * 0.0002),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }
        // 3 strong distinct graph collaborators
        for (int i = 1; i <= 3; i++) {
            pool.add(new Document("graph-col-" + i, "void coop" + i + "() {}", Map.of(
                    "type", "METHOD", "packageName", "com.acme.g" + i, "className", "GraphCollab" + i, "elementName", "coop" + i,
                    RetrievalConstants.METADATA_GRAPH_SCORE, 0.85 - (i * 0.05),
                    RetrievalConstants.METADATA_GRAPH_HOP, 1,
                    RetrievalConstants.METADATA_GRAPH_RANK, i,
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));
        }

        List<Document> top25 = reranker.rerank(
                pool, "How does Problem parsing collect problems?", QueryIntent.WORKFLOW, null, List.of(), 25);
        List<String> top15IdsAt25 = top25.subList(0, 15).stream().map(Document::getId).toList();
        assertTrue(top15IdsAt25.contains("graph-col-1") && top15IdsAt25.contains("graph-col-2") && top15IdsAt25.contains("graph-col-3"),
                "Strong graph collaborators must interleave into top-15 (not tail 21..25) at finalTopK=25: " + top15IdsAt25);

        List<Document> top50 = reranker.rerank(
                pool, "How does Problem parsing collect problems?", QueryIntent.WORKFLOW, null, List.of(), 50);
        List<String> top15IdsAt50 = top50.subList(0, 15).stream().map(Document::getId).toList();
        assertTrue(top15IdsAt50.contains("graph-col-1") && top15IdsAt50.contains("graph-col-2") && top15IdsAt50.contains("graph-col-3"),
                "Strong graph collaborators must interleave into top-15 (not tail 46..50) at finalTopK=50: " + top15IdsAt50);

        // Dual DENSE_AND_SPARSE anchor (Problem) stays ahead of SPARSE_AND_GRAPH with weak/non-tier1 graph score
        Document problemDoc = new Document("problem-doc", "class Problem {}", Map.of(
                "type", "CLASS", "className", "Problem", "elementName", "Problem",
                RetrievalConstants.METADATA_RRF_SCORE, 0.025,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE));
        Document weakSparseGraph = new Document("weak-sg", "class GenericAst {}", Map.of(
                "type", "CLASS", "className", "GenericAst", "elementName", "GenericAst",
                RetrievalConstants.METADATA_RRF_SCORE, 0.026,
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.30,
                RetrievalConstants.METADATA_GRAPH_HOP, 2,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_SPARSE_AND_GRAPH));
        Document tailRrf = new Document("tail-doc", "class Tail {}", Map.of(
                "type", "CLASS", "className", "Tail", "elementName", "Tail",
                RetrievalConstants.METADATA_RRF_SCORE, 0.010,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_ONLY));
        List<Document> consensusOrder = reranker.rerank(
                List.of(weakSparseGraph, problemDoc, tailRrf), QueryIntent.WORKFLOW, null, 3);
        assertEquals("problem-doc", consensusOrder.get(0).getId(),
                "DENSE_AND_SPARSE consensus must outrank SPARSE_AND_GRAPH with weak hop-2 graph hit");

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("Top-ranked DENSE_AND_SPARSE seeds stay ahead of deep-tail graph+text hubs and default helper cap retains 5th core method")
    void testTopConsensusSeedNotDisplacedByTailGraphHubs() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setMaxClassHelperChunks(IntentRetrievalConfig.BASELINE_MAX_CLASS_HELPER_CHUNKS);
        config.setWRetrieval(10.0);
        config.setWCompleteness(0.0);

        // Top-1 dense+sparse seed excluded from graphDocs by traversal (rrf_score ~0.01639)
        Document topSeed = new Document("seed-root", "public class SourceRoot {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.utils",
                "className", "SourceRoot",
                "elementName", "SourceRoot",
                RetrievalConstants.METADATA_DENSE_RANK, 1,
                RetrievalConstants.METADATA_SPARSE_RANK, 1,
                RetrievalConstants.METADATA_RRF_SCORE, 0.01639,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE));

        // Deep-tail rank-15 neighbor boosted in 3-list RRF by a rank-1 graph edge (rrf_score ~0.01825)
        Document tailNeighbor = new Document("tail-hub", "public class Log {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.utils",
                "className", "Log",
                "elementName", "Log",
                RetrievalConstants.METADATA_DENSE_RANK, 15,
                RetrievalConstants.METADATA_SPARSE_RANK, 15,
                RetrievalConstants.METADATA_GRAPH_RANK, 1,
                RetrievalConstants.METADATA_RRF_SCORE, 0.01825,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH));

        // Deep sparse-rank-30 utility hub with a 1-hop graph edge must not receive partial consensus boost
        Document weakSparseHub = new Document("weak-sparse-hub", "public class Utils {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.utils",
                "className", "Utils",
                "elementName", "Utils",
                RetrievalConstants.METADATA_SPARSE_RANK, 30,
                RetrievalConstants.METADATA_GRAPH_RANK, 1,
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.90,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_RRF_SCORE, 0.0120,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_SPARSE_AND_GRAPH));

        List<Document> ranked = reranker.rerank(
                List.of(weakSparseHub, tailNeighbor, topSeed), QueryIntent.WORKFLOW, null, 3);
        assertEquals("seed-root", ranked.get(0).getId(),
                "Top-1 DENSE_AND_SPARSE seed must stay ahead of rank-15 DENSE_SPARSE_AND_GRAPH neighbor: "
                        + ranked.stream().map(Document::getId).toList());
        assertEquals("tail-hub", ranked.get(1).getId());

        // Under baseline maxClassHelperChunks=6, the 5th core method on SourceRoot must not be deferred below unrelated classes
        List<Document> pool = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            pool.add(new Document("sr-m-" + i, "void m" + i + "() {}", Map.of(
                    "type", "METHOD",
                    "packageName", "com.acme.utils",
                    "className", "SourceRoot",
                    "elementName", (i == 5 ? "tryToParse" : "helper" + i),
                    RetrievalConstants.METADATA_RRF_SCORE, 0.025 - (i * 0.0005),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }
        for (int i = 1; i <= 5; i++) {
            pool.add(new Document("other-c-" + i, "class Other" + i + " {}", Map.of(
                    "type", "CLASS",
                    "packageName", "com.acme.other" + i,
                    "className", "Other" + i,
                    "elementName", "Other" + i,
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.60 - (i * 0.02),
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));
        }
        pool.add(new Document("graph-c", "class GraphCollab {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.collab",
                "className", "GraphCollab",
                "elementName", "GraphCollab",
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.85,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_RANK, 1,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));

        List<Document> top9 = reranker.rerank(pool, "batch parse files", QueryIntent.WORKFLOW, null, List.of(), 9);
        assertTrue(top9.stream().anyMatch(d -> "sr-m-5".equals(d.getId())),
                "5th SourceRoot method (tryToParse) must not be deferred into tail behind other-c-4/5 under maxClassHelperChunks=6: "
                        + top9.stream().map(Document::getId).toList());

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("Text-RRF anchored reranking prevents 3-list graph weights from displacing top seeds and preserves selective METHOD anchors")
    void testTextRrfAnchorAndSelectiveMethodAnchorCap() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setWRetrieval(10.0);
        config.setWCompleteness(0.0);

        // Excluded top-2 text seed (no graph rank, 2-list RRF ~0.01613)
        Document seedClass = new Document("seed-class", "public class SourceRoot {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.utils",
                "className", "SourceRoot",
                "elementName", "SourceRoot",
                RetrievalConstants.METADATA_DENSE_RANK, 1,
                RetrievalConstants.METADATA_SPARSE_RANK, 3,
                RetrievalConstants.METADATA_RRF_SCORE, 0.01618,
                RetrievalConstants.METADATA_TEXT_RRF_SCORE, 0.01618,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE));

        // 3-list fused neighbor at denseRank=8, sparseRank=20, graphRank=1: inflated 3-list RRF (0.01874)
        // must not outrank seed-class when anchored to textRrfScore (0.01382)
        Document inflatedNeighbor = new Document("inflated-neighbor", "public class Log {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.utils",
                "className", "Log",
                "elementName", "Log",
                RetrievalConstants.METADATA_DENSE_RANK, 8,
                RetrievalConstants.METADATA_SPARSE_RANK, 20,
                RetrievalConstants.METADATA_GRAPH_RANK, 1,
                RetrievalConstants.METADATA_RRF_SCORE, 0.01874,
                RetrievalConstants.METADATA_TEXT_RRF_SCORE, 0.01382,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH));

        // Legitimate dense=12, sparse=12 hit also corroborated by graph retains full consensus over DENSE_ONLY=1
        Document corroboratedMid = new Document("corroborated-mid", "public class Problem {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.utils",
                "className", "Problem",
                "elementName", "Problem",
                RetrievalConstants.METADATA_DENSE_RANK, 12,
                RetrievalConstants.METADATA_SPARSE_RANK, 12,
                RetrievalConstants.METADATA_GRAPH_RANK, 5,
                RetrievalConstants.METADATA_RRF_SCORE, 0.01850,
                RetrievalConstants.METADATA_TEXT_RRF_SCORE, 0.01389,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH));
        Document denseOnlyMid = new Document("dense-only-mid", "public class Other {}", Map.of(
                "type", "CLASS",
                "packageName", "com.acme.utils",
                "className", "Other",
                "elementName", "Other",
                RetrievalConstants.METADATA_DENSE_RANK, 2,
                RetrievalConstants.METADATA_RRF_SCORE, 0.00968,
                RetrievalConstants.METADATA_TEXT_RRF_SCORE, 0.00968,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_ONLY));

        List<Document> workflowRanked = reranker.rerank(
                List.of(inflatedNeighbor, denseOnlyMid, corroboratedMid, seedClass),
                QueryIntent.WORKFLOW, null, 4);
        assertEquals("seed-class", workflowRanked.get(0).getId(),
                "Top seed must remain #1 ahead of 3-list RRF graph-inflated neighbor");
        assertTrue(workflowRanked.stream().map(Document::getId).toList().indexOf("corroborated-mid")
                        < workflowRanked.stream().map(Document::getId).toList().indexOf("dense-only-mid"),
                "Anchored DENSE_SPARSE_AND_GRAPH must retain full consensus ahead of DENSE_ONLY");

        // Selective METHOD with finalTopK=20 keeps rank-10 target anchor ahead of 1-hop graph collaborators
        List<Document> methodPool = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            methodPool.add(new Document("node-m-" + i, "void m" + i + "() {}", Map.of(
                    "type", "METHOD",
                    "packageName", "com.acme.ast",
                    "className", "Node",
                    "elementName", (i == 10 ? "contains" : "helper" + i),
                    RetrievalConstants.METADATA_RRF_SCORE, 0.025 - (i * 0.0005),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE)));
        }
        methodPool.add(new Document("gen-1hop", "void generateNode() {}", Map.of(
                "type", "METHOD",
                "packageName", "com.acme.gen",
                "className", "AcceptGenerator",
                "elementName", "generateNode",
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.90,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_RANK, 1,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));

        List<Document> methodTop20 = reranker.rerankWithSymbols(
                methodPool, "How does Node determine if it contains another node?",
                QueryIntent.METHOD, "Node", List.of("Node", "contains"), 20);
        List<String> methodIds = methodTop20.stream().map(Document::getId).toList();
        assertTrue(methodIds.indexOf("node-m-10") < methodIds.indexOf("gen-1hop"),
                "10th target-symbol anchor (Node.contains) must not be displaced at topK>=20 by 1-hop collaborator: " + methodIds);

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("Precision & top-5 protection: default maxGraphEvidenceSlots=3, strict graphScore>=0.40 gate, top-5 floor, selective after consensus, symmetric class cap")
    void testTightenedGraphPrecisionGatesAndTop5Protection() {
        assertEquals(3, IntentRetrievalConfig.BASELINE_MAX_GRAPH_EVIDENCE_SLOTS);
        assertEquals(3, config.getMaxGraphEvidenceSlots());

        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setMaxClassHelperChunks(6);
        config.setMaxGraphEvidenceSlots(IntentRetrievalConfig.BASELINE_MAX_GRAPH_EVIDENCE_SLOTS);

        // 1. Multi-hop: top-5 primary consensus hits stay strictly in ranks 1..5, and edge_tier=1 / low-rrfRank with graphScore < 0.40 is NOT strong
        List<Document> wfPool = new ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            wfPool.add(new Document("primary-" + i, "void step" + i + "() {}", Map.of(
                    "type", "METHOD", "packageName", "com.acme.wf" + i, "className", "Primary" + i, "elementName", "step" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.028 - (i * 0.001),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }
        Map<String, Object> weakMeta = new HashMap<>();
        weakMeta.put("type", "CLASS");
        weakMeta.put("packageName", "com.acme.weak");
        weakMeta.put("className", "WeakTier1");
        weakMeta.put("elementName", "WeakTier1");
        weakMeta.put("edge_tier", 1);
        weakMeta.put(RetrievalConstants.METADATA_GRAPH_SCORE, 0.30);
        weakMeta.put(RetrievalConstants.METADATA_GRAPH_HOP, 1);
        weakMeta.put(RetrievalConstants.METADATA_GRAPH_RANK, 1);
        weakMeta.put(RetrievalConstants.METADATA_RRF_RANK, 3);
        weakMeta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY);
        weakMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
        wfPool.add(new Document("weak-tier1-graph", "class WeakTier1 {}", weakMeta));
        Map<String, Object> strongMeta = new HashMap<>();
        strongMeta.put("type", "CLASS");
        strongMeta.put("packageName", "com.acme.strong");
        strongMeta.put("className", "StrongCollab");
        strongMeta.put("elementName", "StrongCollab");
        strongMeta.put("edge_tier", 1);
        strongMeta.put(RetrievalConstants.METADATA_GRAPH_SCORE, 0.85);
        strongMeta.put(RetrievalConstants.METADATA_GRAPH_HOP, 1);
        strongMeta.put(RetrievalConstants.METADATA_GRAPH_RANK, 2);
        strongMeta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY);
        strongMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
        wfPool.add(new Document("strong-graph", "class StrongCollab {}", strongMeta));

        List<Document> wfTop5 = reranker.rerankWithSymbols(wfPool, QueryIntent.WORKFLOW, null, List.of(), 5);
        List<String> wfTop5Ids = wfTop5.stream().map(Document::getId).toList();
        assertEquals(List.of("primary-1", "primary-2", "primary-3", "primary-4", "primary-5"), wfTop5Ids,
                "Multi-hop top-5 must strictly protect primary consensus hits ahead of graph discoveries");

        List<Document> wfTop8 = reranker.rerankWithSymbols(wfPool, QueryIntent.WORKFLOW, null, List.of(), 8);
        List<String> wfTop8Ids = wfTop8.stream().map(Document::getId).toList();
        assertTrue(wfTop8Ids.contains("strong-graph"), "Verified graphScore>=0.40 collaborator must enter top-8: " + wfTop8Ids);
        assertFalse(wfTop8Ids.contains("weak-tier1-graph"),
                "Graph-only doc with graphScore=0.30 (<0.40) must NOT qualify as strong even with edge_tier=1/rrfRank=3: " + wfTop8Ids);

        // 2. Single-entity selective: selective slots go AFTER top nonTargetPrimary consensus hits and require hop==1 && graphScore>=0.50
        List<Document> clsPool = new ArrayList<>();
        clsPool.add(new Document("target-cls", "class TargetCls {}", Map.of(
                "type", "CLASS", "packageName", "com.acme.t", "className", "TargetCls", "elementName", "TargetCls",
                RetrievalConstants.METADATA_RRF_SCORE, 0.030,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE)));
        for (int i = 1; i <= 4; i++) {
            clsPool.add(new Document("consensus-nontarget-" + i, "class Consensus" + i + " {}", Map.of(
                    "type", "CLASS", "packageName", "com.acme.cn" + i, "className", "Consensus" + i, "elementName", "Consensus" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.025 - (i * 0.001),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE)));
        }
        clsPool.add(new Document("single-branch-tail", "class TailDoc {}", Map.of(
                "type", "CLASS", "packageName", "com.acme.tail", "className", "TailDoc", "elementName", "TailDoc",
                RetrievalConstants.METADATA_RRF_SCORE, 0.010,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_ONLY)));
        Map<String, Object> selWeakMeta = new HashMap<>();
        selWeakMeta.put("type", "CLASS");
        selWeakMeta.put("packageName", "com.acme.sw");
        selWeakMeta.put("className", "WeakSel");
        selWeakMeta.put("elementName", "WeakSel");
        selWeakMeta.put("edge_tier", 1);
        selWeakMeta.put(RetrievalConstants.METADATA_GRAPH_SCORE, 0.35);
        selWeakMeta.put(RetrievalConstants.METADATA_GRAPH_HOP, 1);
        selWeakMeta.put(RetrievalConstants.METADATA_GRAPH_RANK, 1);
        selWeakMeta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY);
        selWeakMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
        clsPool.add(new Document("sel-weak-035", "class WeakSel {}", selWeakMeta));
        clsPool.add(new Document("sel-strong-075", "class StrongSel {}", Map.of(
                "type", "CLASS", "packageName", "com.acme.ss", "className", "StrongSel", "elementName", "StrongSel",
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.75,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_RANK, 2,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));

        List<Document> clsTop7 = reranker.rerankWithSymbols(clsPool, QueryIntent.CLASS, "TargetCls", List.of("TargetCls"), 7);
        List<String> clsIds = clsTop7.stream().map(Document::getId).toList();
        assertTrue(clsIds.indexOf("consensus-nontarget-4") < clsIds.indexOf("sel-strong-075"),
                "Selective 1-hop graph slot must be placed after top nonTargetPrimary consensus hits: " + clsIds);
        assertTrue(clsIds.indexOf("sel-strong-075") < clsIds.indexOf("single-branch-tail"),
                "Selective 1-hop >=0.50 graph slot must stay ahead of single-branch nonTargetPrimary tail: " + clsIds);
        assertFalse(clsIds.contains("sel-weak-035"),
                "Selective 1-hop graph doc with graphScore=0.35 (<0.50) must be excluded from selective slots: " + clsIds);

        // 3. Symmetric applyClassHelperCap between no-graph and on-graph runs (same primary ordering)
        List<Document> noGraphPool = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            noGraphPool.add(new Document("same-cls-" + i, "void h" + i + "() {}", Map.of(
                    "type", "METHOD", "packageName", "com.acme.sym", "className", "SymCls", "elementName", "h" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.030 - (i * 0.001),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE)));
        }
        noGraphPool.add(new Document("other-cls", "void other() {}", Map.of(
                "type", "METHOD", "packageName", "com.acme.other", "className", "OtherCls", "elementName", "other",
                RetrievalConstants.METADATA_RRF_SCORE, 0.015,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_ONLY)));

        List<String> noGraphSymIds = reranker.rerankWithSymbols(noGraphPool, QueryIntent.WORKFLOW, null, List.of(), 9)
                .stream().map(Document::getId).toList();
        assertTrue(noGraphSymIds.indexOf("other-cls") < noGraphSymIds.indexOf("same-cls-7"),
                "applyClassHelperCap must operate symmetrically in no-graph mode too (deferring 7th helper after primary non-helper): " + noGraphSymIds);

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("Symmetric owner-conflict exclusion, overload priority, generic member attenuation, and unrelated vs explicit test handling")
    void testQualifiedOwnerConflictOverloadsGenericScalingAndTestFieldPreservation() {
        // 1. Conflicting owner (Other.setup) must NOT get exact-match bonus across graph-OFF (DENSE) and graph-ON (RRF+GRAPH)
        for (boolean graphOn : List.of(false, true)) {
            Document otherSetup = new Document("other-setup", "void setup() {}", Map.of(
                    "type", "METHOD", "className", "OtherPrinter", "elementName", "setup", "methodName", "setup",
                    RetrievalConstants.METADATA_DENSE_SCORE, graphOn ? 0.90 : 0.95,
                    RetrievalConstants.METADATA_RRF_SCORE, graphOn ? 0.030 : 0.030,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, graphOn
                            ? Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_GRAPH)
                            : Set.of(RetrievalConstants.ROUTE_VECTOR)));
            Document lppSetup = new Document("lpp-setup", "void setup(Node n) {}", Map.of(
                    "type", "METHOD", "className", "LexicalPreservingPrinter", "elementName", "setup", "methodName", "setup",
                    "identityKey", "setup(com.github.javaparser.ast.Node)",
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.70,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.020,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR)));
            Document lppPrint = new Document("lpp-print", "String print(Node n) {}", Map.of(
                    "type", "METHOD", "className", "LexicalPreservingPrinter", "elementName", "print", "methodName", "print",
                    "identityKey", "print(com.github.javaparser.ast.Node)",
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.68,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.019,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR)));

            var qualifiedPlan = new com.shravan.jcode_intelligence.model.StructuralQueryPlan(
                    "How do LexicalPreservingPrinter setup and print work?",
                    QueryIntent.RELATIONSHIP,
                    List.of(
                            new com.shravan.jcode_intelligence.model.QualifiedTarget(
                                    "LexicalPreservingPrinter", "setup",
                                    com.shravan.jcode_intelligence.model.QualifiedTarget.EntityKind.METHOD, null),
                            new com.shravan.jcode_intelligence.model.QualifiedTarget(
                                    "LexicalPreservingPrinter", "print",
                                    com.shravan.jcode_intelligence.model.QualifiedTarget.EntityKind.METHOD, null)),
                    List.of(), Map.of());
            List<Document> ranked = reranker.rerank(List.of(otherSetup, lppPrint, lppSetup), qualifiedPlan, 3);
            assertEquals("other-setup", ranked.get(2).getId(),
                    "Owner-conflicting OtherPrinter.setup must rank behind both bound LexicalPreservingPrinter targets (graphOn=" + graphOn + ")");
        }

        // 2. Exact owner + supplied signature outranks wrong overload while preserving overload as alternative
        Document exactOverload = new Document("parse-str", "ParseResult parse(String s) {}", Map.of(
                "type", "METHOD", "className", "JavaParser", "elementName", "parse",
                "identityKey", "parse(java.lang.String)",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.70));
        Document otherOverload = new Document("parse-file", "ParseResult parse(Path p) {}", Map.of(
                "type", "METHOD", "className", "JavaParser", "elementName", "parse",
                "identityKey", "parse(java.nio.file.Path)",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.95));
        Document unrelatedParse = new Document("other-parse", "void parse(String s) {}", Map.of(
                "type", "METHOD", "className", "XmlParser", "elementName", "parse",
                "identityKey", "parse(java.lang.String)",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.99));
        var sigPlan = StructuralQueryPlanner.plan("Explain JavaParser.parse(String)", QueryIntent.METHOD);
        List<Document> sigRanked = reranker.rerank(List.of(unrelatedParse, otherOverload, exactOverload), sigPlan, 3);
        assertEquals(List.of("parse-str", "parse-file", "other-parse"), sigRanked.stream().map(Document::getId).toList());

        // 3. Unqualified generic member attenuation via distinct declaration count reverses order between count=1 and count=64
        Document noisyGet = new Document("noisy-get", "Object get() {}", Map.of(
                "type", "METHOD", "className", "SomeUtil", "elementName", "get",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.40));
        Document higherDenseLookup = new Document("rel-lookup", "class CacheStore { void lookup() {} }", Map.of(
                "type", "METHOD", "className", "CacheStore", "elementName", "lookup",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.95));
        List<com.shravan.jcode_intelligence.model.QualifiedTarget> getOnlyTarget = List.of(
                new com.shravan.jcode_intelligence.model.QualifiedTarget(
                        null, "get", com.shravan.jcode_intelligence.model.QualifiedTarget.EntityKind.METHOD, null));
        var rareGetPlan = new com.shravan.jcode_intelligence.model.StructuralQueryPlan(
                "How does get() work?", QueryIntent.METHOD, getOnlyTarget, List.of(), Map.of("get", 1));
        var freqGetPlan = new com.shravan.jcode_intelligence.model.StructuralQueryPlan(
                "How does get() work?", QueryIntent.METHOD, getOnlyTarget, List.of(), Map.of("get", 64));
        assertEquals("noisy-get", reranker.rerank(List.of(noisyGet, higherDenseLookup), rareGetPlan, 2).get(0).getId(),
                "Rare unqualified 'get' (count=1) receives full exact symbol bonus and beats dense-only mismatch");
        assertEquals("rel-lookup", reranker.rerank(List.of(noisyGet, higherDenseLookup), freqGetPlan, 2).get(0).getId(),
                "Generic unqualified 'get' (count=64) must be attenuated below higher-retrieval candidate");

        // 4. Configured LEGACY test demotion applies identically across LEGACY & graph-OFF STRUCTURED,
        //    while STRUCTURED (graph-ON) strongly demotes unrelated symbol-matching tests below production hits
        Document prodCaller = new Document("prod-caller", "void caller() {}", Map.of(
                "type", "METHOD", "className", "ProdCaller", "elementName", "caller",
                "filePath", "src/main/java/com/acme/ProdCaller.java",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.60));
        Document unrelatedTest = new Document("unrelated-test", "void execute() {}", Map.of(
                "type", "METHOD", "className", "ExecuteIntegrationTest", "elementName", "execute",
                "filePath", "src/test/java/com/acme/ExecuteIntegrationTest.java",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.95));
        Document prodSameName = new Document("prod-exec", "void execute() {}", Map.of(
                "type", "METHOD", "className", "ProdExecutor", "elementName", "execute",
                "filePath", "src/main/java/com/acme/ProdExecutor.java",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.75));
        var prodPlan = StructuralQueryPlanner.plan("Who calls execute()?", QueryIntent.RELATIONSHIP);

        RetrievalConfig legacyOff = new RetrievalConfig();
        legacyOff.setGraphEnabled(false);
        legacyOff.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.LEGACY);
        RetrievalConfig structuredOff = new RetrievalConfig();
        structuredOff.setGraphEnabled(false);
        structuredOff.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        assertEquals(
                new RetrievalReranker(config, legacyOff).rerank(List.of(unrelatedTest, prodSameName), prodPlan, 2)
                        .stream().map(Document::getId).toList(),
                new RetrievalReranker(config, structuredOff).rerank(List.of(unrelatedTest, prodSameName), prodPlan, 2)
                        .stream().map(Document::getId).toList(),
                "LEGACY and graph-OFF STRUCTURED must apply exact configured testDemotion identically");
        assertEquals("prod-exec",
                new RetrievalReranker(config, legacyOff).rerank(List.of(unrelatedTest, prodSameName), prodPlan, 2)
                        .get(0).getId());

        RetrievalConfig structuredOn = new RetrievalConfig();
        structuredOn.setGraphEnabled(true);
        structuredOn.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        RetrievalReranker structuredReranker = new RetrievalReranker(config, structuredOn);
        Document structuredProd = new Document("prod-caller", "void caller() {}", Map.of(
                "type", "METHOD", "className", "ProdCaller", "elementName", "caller",
                "filePath", "src/main/java/com/acme/ProdCaller.java",
                RetrievalConstants.METADATA_DENSE_SCORE, 0.60,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_GRAPH)));
        List<Document> testDemoted = structuredReranker.rerank(List.of(unrelatedTest, structuredProd), prodPlan, 2);
        assertEquals(List.of("prod-caller", "unrelated-test"), testDemoted.stream().map(Document::getId).toList());

        var explicitTestPlan = StructuralQueryPlanner.plan("Show ExecuteIntegrationTest test cases", QueryIntent.CLASS);
        List<Document> explicitTestPreserved = reranker.rerank(List.of(unrelatedTest, prodCaller), explicitTestPlan, 2);
        assertEquals("unrelated-test", explicitTestPreserved.get(0).getId(),
                "Explicitly requested test class must not be penalized by unrelated test demotion");

        Document explicitField = new Document("cfg-field", "int MAX_DEPTH = 10;", Map.of(
                "type", "FIELD", "className", "Config", "elementName", "MAX_DEPTH"));
        Document unrelatedClass = new Document("cfg-cls", "class Config {}", Map.of(
                "type", "CLASS", "className", "Config", "elementName", "Config"));
        var fieldPlan = new com.shravan.jcode_intelligence.model.StructuralQueryPlan(
                "What is configuration field Config.MAX_DEPTH?",
                QueryIntent.ARCHITECTURE,
                List.of(new com.shravan.jcode_intelligence.model.QualifiedTarget(
                        "Config", "MAX_DEPTH", com.shravan.jcode_intelligence.model.QualifiedTarget.EntityKind.FIELD, null)),
                List.of(), Map.of());
        List<Document> fieldRanked = reranker.rerank(List.of(unrelatedClass, explicitField), fieldPlan, 2);
        assertEquals("cfg-field", fieldRanked.get(0).getId(),
                "Explicitly requested FIELD target must be preserved and ranked first even under ARCHITECTURE intent");
    }

    @Test
    @DisplayName("Pass 2: Rejects tier-2 and missing-tier structured graph promotion, and orders categorized call-site answers above weak evidence")
    void testPass2TierPromotionGatingAndCategorizedCallSiteOrdering() {
        config.setDiversityEnabled(true);
        config.setMaxSiblingChunks(2);
        config.setMaxClassHelperChunks(3);
        config.setMaxGraphEvidenceSlots(2);

        List<Document> pool = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            pool.add(new Document("primary-" + i, "void p" + i + "() {}", Map.of(
                    "type", "METHOD", "packageName", "com.acme.p" + i, "className", "P" + i, "elementName", "p" + i,
                    RetrievalConstants.METADATA_RRF_SCORE, 0.030 - (i * 0.001),
                    RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        }
        // Tier-2 and missing-tier candidates with high graphScore + low graphRank must NOT be promoted over consensus/verified tier-1
        pool.add(new Document("g-tier2", "void t2() {}", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("packageName", "com.acme.g2"),
                Map.entry("className", "G2"),
                Map.entry("elementName", "t2"),
                Map.entry(RetrievalConstants.METADATA_EDGE_TIER, 2),
                Map.entry(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE, Boolean.TRUE),
                Map.entry(RetrievalConstants.METADATA_GRAPH_SCORE, 0.92),
                Map.entry(RetrievalConstants.METADATA_GRAPH_HOP, 1),
                Map.entry(RetrievalConstants.METADATA_GRAPH_RANK, 1),
                Map.entry(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY),
                Map.entry(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)))));
        pool.add(new Document("g-missing-tier", "void tMiss() {}", Map.of(
                "type", "METHOD", "packageName", "com.acme.gm", "className", "GM", "elementName", "tMiss",
                RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE, Boolean.TRUE,
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.95,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_RANK, 1,
                RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));
        pool.add(new Document("g-tier1", "void t1() {}", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("packageName", "com.acme.g1"),
                Map.entry("className", "G1"),
                Map.entry("elementName", "t1"),
                Map.entry(RetrievalConstants.METADATA_EDGE_TIER, 1),
                Map.entry(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE, Boolean.TRUE),
                Map.entry(RetrievalConstants.METADATA_GRAPH_SCORE, 0.75),
                Map.entry(RetrievalConstants.METADATA_GRAPH_HOP, 1),
                Map.entry(RetrievalConstants.METADATA_GRAPH_RANK, 3),
                Map.entry(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY),
                Map.entry(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)))));

        List<Document> top6 = reranker.rerankWithSymbols(pool, QueryIntent.WORKFLOW, null, List.of(), 6);
        List<String> top6Ids = top6.stream().map(Document::getId).toList();
        assertTrue(top6Ids.contains("g-tier1"), "Tier-1 verified graph candidate must promote into reserved slot: " + top6Ids);
        assertFalse(top6Ids.contains("g-tier2"), "Tier-2 must not be verified-promoted despite graphRank=1: " + top6Ids);
        assertFalse(top6Ids.contains("g-missing-tier"), "Missing-tier must not be verified-promoted despite graphScore=0.95: " + top6Ids);

        // Categorized call-site ranking: CONFIRMED_CALL & verified INTERFACE_DISPATCH > METHOD_REFERENCE / SPRING_USAGE > UNRESOLVED_CANDIDATE
        Document unresolved = docWithCallSite("cs-unresolved",
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.CallSiteCategory.UNRESOLVED_CANDIDATE,
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification.SUPPORTING_EVIDENCE,
                false);
        Document spring = docWithCallSite("cs-spring",
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.CallSiteCategory.SPRING_USAGE,
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification.SUPPORTING_EVIDENCE,
                true);
        Document verifiedDispatch = docWithCallSite("cs-dispatch-verified",
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.CallSiteCategory.INTERFACE_DISPATCH,
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER,
                true);
        Document confirmed = docWithCallSite("cs-confirmed",
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL,
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER,
                true);

        List<Document> rankedCallers = reranker.rerankWithSymbols(
                List.of(unresolved, spring, verifiedDispatch, confirmed),
                QueryIntent.RELATIONSHIP, "Foo", List.of("Foo"), 4);
        List<String> callerIds = rankedCallers.stream().map(Document::getId).toList();
        assertTrue(callerIds.indexOf("cs-confirmed") < callerIds.indexOf("cs-spring"));
        assertTrue(callerIds.indexOf("cs-dispatch-verified") < callerIds.indexOf("cs-spring"));
        assertTrue(callerIds.indexOf("cs-spring") < callerIds.indexOf("cs-unresolved"),
                "Expected confirmed/verified-dispatch > spring/supporting > unresolved: " + callerIds);

        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("STRUCTURED mode competes by score, preserves declarations and blocks unbound evidence")
    void testStructuredTop5PromotionAndGuardrails() {
        config.setDiversityEnabled(true);
        config.setPrimaryAnchorFloor(5);
        RetrievalConfig rc = new RetrievalConfig();
        rc.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        RetrievalReranker structuredReranker = new RetrievalReranker(config, rc);

        StructuralQueryPlan callersPlan = StructuralQueryPlanner.plan(
                "Who calls Service.execute()?", QueryIntent.RELATIONSHIP);

        // 5 baseline text hits including Service.execute anchor and noisy siblings
        List<Document> pool = new ArrayList<>();
        pool.add(new Document("anchor-exec", "void execute() {}", Map.of(
                "type", "METHOD", "packageName", "com.acme", "className", "Service", "elementName", "execute",
                RetrievalConstants.METADATA_FROZEN_TEXT_NORM, 0.98,
                RetrievalConstants.METADATA_FROZEN_REF_RANK, 1,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE))));
        for (int i = 2; i <= 5; i++) {
            pool.add(new Document("noise-" + i, "void helper" + i + "() {}", Map.of(
                    "type", "METHOD", "packageName", "com.acme", "className", "Noise" + i, "elementName", "helper" + i,
                    RetrievalConstants.METADATA_FROZEN_TEXT_NORM, 0.90 - i * 0.05,
                    RetrievalConstants.METADATA_FROZEN_REF_RANK, i,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));
        }

        // Verified graph-only tier-1 caller with compatible INCOMING CALLS path
        com.shravan.jcode_intelligence.graph.GraphPath callerPath = com.shravan.jcode_intelligence.graph.GraphPath.of(
                "anchor-exec", "EXPLICIT", 1.0, "gen-1",
                List.of(new com.shravan.jcode_intelligence.graph.GraphPathStep(
                        "e-call-1", com.shravan.jcode_intelligence.graph.GraphEdgeKind.CALLS, "INCOMING", "SYMBOL",
                        1, 0.95, "graph-caller-1", "anchor-exec", "CallerA.run", "Service.execute")),
                0.85, 0.85);
        Map<String, Object> graphCallerMeta = new LinkedHashMap<>();
        graphCallerMeta.put("type", "METHOD");
        graphCallerMeta.put("packageName", "com.acme");
        graphCallerMeta.put("className", "CallerA");
        graphCallerMeta.put("elementName", "run");
        graphCallerMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
        graphCallerMeta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY);
        GraphEvidenceMerger.applyTraversalHit(graphCallerMeta, new com.shravan.jcode_intelligence.graph.GraphTraversalHit(
                "graph-caller-1", 0.85, 1, null, null, List.of(callerPath), callerPath.pathConfidence(), 1, "gen-1"));
        pool.add(new Document("graph-caller-1", "void run() { service.execute(); }", graphCallerMeta));

        // Direct verified call-site caller
        Document directCallCaller = docWithCallSite("cs-caller-1",
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL,
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER,
                true);
        pool.add(directCallCaller);

        // Missing-tier graph-only candidate (must NEVER promote into top-5)
        com.shravan.jcode_intelligence.graph.GraphPath missingTierPath = com.shravan.jcode_intelligence.graph.GraphPath.of(
                "anchor-exec", "EXPLICIT", 1.0, "gen-1",
                List.of(new com.shravan.jcode_intelligence.graph.GraphPathStep(
                        "e-miss", com.shravan.jcode_intelligence.graph.GraphEdgeKind.CALLS, "INCOMING", "HEURISTIC",
                        null, 0.99, "missing-tier", "anchor-exec", "Unknown.bad", "Service.execute")),
                0.95, 0.85);
        Map<String, Object> missMeta = new LinkedHashMap<>();
        missMeta.put("type", "METHOD");
        missMeta.put("packageName", "com.acme");
        missMeta.put("className", "Unknown");
        missMeta.put("elementName", "bad");
        missMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
        missMeta.put(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY);
        GraphEvidenceMerger.applyTraversalHit(missMeta, new com.shravan.jcode_intelligence.graph.GraphTraversalHit(
                "missing-tier", 0.95, 1, null, null, List.of(missingTierPath), missingTierPath.pathConfidence(), null, "gen-1"));
        pool.add(new Document("missing-tier", "void bad() {}", missMeta));

        // Unresolved call-site candidate (must NEVER promote into top-5)
        Document unresolvedCaller = docWithCallSite("cs-unresolved-1",
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.CallSiteCategory.UNRESOLVED_CANDIDATE,
                com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification.SUPPORTING_EVIDENCE,
                false);
        pool.add(unresolvedCaller);

        List<Document> top5Structured = structuredReranker.rerankWithPlan(
                pool, callersPlan, "execute", List.of("Service", "execute"), 5);
        List<String> top5Ids = top5Structured.stream().map(Document::getId).toList();
        assertTrue(top5Ids.contains("graph-caller-1"),
                "Verified tier-1 caller must promote into top-5 even with 5 baseline hits: " + top5Ids);
        assertFalse(top5Ids.contains("cs-caller-1"),
                "A direct call to an unrelated target must not promote: " + top5Ids);
        assertFalse(top5Ids.contains("missing-tier"),
                "Missing edge_tier graph hit must not promote into top-5: " + top5Ids);
        assertFalse(top5Ids.contains("cs-unresolved-1"),
                "UNRESOLVED_CANDIDATE must not promote into top-5: " + top5Ids);
        assertEquals("anchor-exec", top5Ids.get(0),
                "The strong requested declaration must remain ahead of weaker discoveries: " + top5Ids);

        // Switching override back to LEGACY leaves 5-primary floor intact
        rc.setHeuristicRankingModeOverride(RetrievalConfig.HeuristicRankingMode.LEGACY);
        List<Document> top5Legacy = structuredReranker.rerankWithPlan(
                pool, callersPlan, "execute", List.of("Service", "execute"), 5);
        List<String> top5LegacyIds = top5Legacy.stream().map(Document::getId).toList();
        assertFalse(top5LegacyIds.contains("graph-caller-1"),
                "LEGACY mode must preserve 5-primary floor at topK=5: " + top5LegacyIds);
        rc.clearHeuristicRankingModeOverride();
        config.setDiversityEnabled(false);
    }

    @Test
    @DisplayName("STRUCTURED mode protects confident LOCALIZATION leading text order and falls back on UNCERTAIN plans")
    void testStructuredLocalizationProtectionAndUncertainFallback() {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        RetrievalReranker reranker = new RetrievalReranker(config, rc);

        Document ref1 = new Document("ref-1", "void parse() {}", Map.of(
                "type", "METHOD", "packageName", "com.acme", "className", "JavaParser", "elementName", "parse",
                RetrievalConstants.METADATA_FROZEN_TEXT_NORM, 0.96,
                RetrievalConstants.METADATA_FROZEN_REF_RANK, 1,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE)));
        Document ref2 = new Document("ref-2", "class JavaParser {}", Map.of(
                "type", "CLASS", "packageName", "com.acme", "className", "JavaParser", "elementName", "JavaParser",
                RetrievalConstants.METADATA_FROZEN_TEXT_NORM, 0.88,
                RetrievalConstants.METADATA_FROZEN_REF_RANK, 2,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR)));
        Document ref3 = new Document("ref-3", "void other() {}", Map.of(
                "type", "METHOD", "packageName", "com.acme", "className", "Other", "elementName", "other",
                RetrievalConstants.METADATA_FROZEN_TEXT_NORM, 0.72,
                RetrievalConstants.METADATA_FROZEN_REF_RANK, 3,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_SPARSE)));
        Document graphOnlyDistractor = new Document("graph-distractor", "void unrelated() {}", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("packageName", "com.acme"),
                Map.entry("className", "Distractor"),
                Map.entry("elementName", "unrelated"),
                Map.entry(RetrievalConstants.METADATA_EDGE_TIER, 1),
                Map.entry(RetrievalConstants.METADATA_GRAPH_SCORE, 0.99),
                Map.entry(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE, 0.99),
                Map.entry(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_GRAPH_ONLY),
                Map.entry(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH))));

        // Confident LOCALIZATION pins compatible leading text hits when graph activation is active (e.g. explicit graph weight)
        rc.setMethodGraphWeight(0.30);
        StructuralQueryPlan locPlan = StructuralQueryPlanner.plan(
                "Where is JavaParser.parse defined?", QueryIntent.METHOD);
        List<Document> locOut = reranker.rerankWithPlan(
                List.of(ref3, graphOnlyDistractor, ref2, ref1), locPlan, "parse", List.of("JavaParser", "parse"), 3);
        assertEquals(List.of("ref-1", "ref-2", "ref-3"), locOut.stream().map(Document::getId).toList());

        // UNCERTAIN plan ignores graph-only distractions and restores exact frozen reference order
        StructuralQueryPlan uncertainPlan = new StructuralQueryPlan(
                "tell me about stuff", QueryIntent.UNKNOWN, List.of(), List.of());
        List<Document> uncertainOut = reranker.rerankWithPlan(
                List.of(graphOnlyDistractor, ref3, ref2, ref1), uncertainPlan, null, List.of(), 4);
        assertEquals(List.of("ref-1", "ref-2", "ref-3"), uncertainOut.stream().map(Document::getId).toList());

        // Graph-disabled parity: LEGACY vs STRUCTURED with graphEnabled=false must produce identical ordered IDs
        RetrievalConfig legacyOff = new RetrievalConfig();
        legacyOff.setGraphEnabled(false);
        legacyOff.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.LEGACY);

        RetrievalConfig structuredOff = new RetrievalConfig();
        structuredOff.setGraphEnabled(false);
        structuredOff.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);

        List<Document> baseCandidates = List.of(
                new Document("b3", "void helper() {}", Map.of("type", "METHOD", "className", "B", "elementName", "helper",
                        RetrievalConstants.METADATA_RRF_SCORE, 0.015)),
                new Document("b1", "void parse() {}", Map.of("type", "METHOD", "className", "JavaParser", "elementName", "parse",
                        RetrievalConstants.METADATA_RRF_SCORE, 0.032)),
                new Document("b2", "class JavaParser {}", Map.of("type", "CLASS", "className", "JavaParser", "elementName", "JavaParser",
                        RetrievalConstants.METADATA_RRF_SCORE, 0.028)));
        StructuralQueryPlan relPlan = StructuralQueryPlanner.plan("Who calls JavaParser.parse()?", QueryIntent.RELATIONSHIP);
        assertEquals(
                new RetrievalReranker(config, legacyOff).rerankWithPlan(
                        baseCandidates, relPlan, "parse", List.of("JavaParser", "parse"), 3)
                        .stream().map(Document::getId).toList(),
                new RetrievalReranker(config, structuredOff).rerankWithPlan(
                        baseCandidates, relPlan, "parse", List.of("JavaParser", "parse"), 3)
                        .stream().map(Document::getId).toList(),
                "Graph-disabled STRUCTURED reranking must match LEGACY bit-for-bit");
    }

    @Test
    @DisplayName("freezeHeuristicReference strips graph-consensus provenance and graph_rank aliases so S_hybrid stays graph-independent")
    void testFreezeHeuristicReferenceStripsGraphConsensusProvenance() {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        RetrievalReranker structured = new RetrievalReranker(config, rc);

        Document tailWithGraphBonus = new Document("tail-graph", "void helper() {}", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("className", "TailHelper"),
                Map.entry("elementName", "helper"),
                Map.entry(RetrievalConstants.METADATA_RRF_SCORE, 0.030),
                Map.entry(RetrievalConstants.METADATA_TEXT_RRF_SCORE, 0.015),
                Map.entry("dense_rank", 1),
                Map.entry("graph_rank", 1),
                Map.entry(RetrievalConstants.METADATA_GRAPH_SCORE, 0.99),
                Map.entry(RetrievalConstants.METADATA_EDGE_TIER, 1),
                Map.entry(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_AND_GRAPH),
                Map.entry(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_GRAPH))));
        Document pureTextTop = new Document("pure-text", "void clean() {}", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("className", "Clean"),
                Map.entry("elementName", "clean"),
                Map.entry(RetrievalConstants.METADATA_RRF_SCORE, 0.025),
                Map.entry(RetrievalConstants.METADATA_TEXT_RRF_SCORE, 0.025),
                Map.entry("dense_rank", 1),
                Map.entry(RetrievalConstants.METADATA_FUSION_PROVENANCE, RetrievalConstants.PROVENANCE_DENSE_ONLY),
                Map.entry(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))));

        StructuralQueryPlan plan = StructuralQueryPlanner.plan("Who calls Foo.bar()?", QueryIntent.RELATIONSHIP);
        List<Document> ranked = structured.rerankWithPlan(
                List.of(tailWithGraphBonus, pureTextTop), plan, "bar", List.of("Foo", "bar"), 2);
        assertEquals(List.of("pure-text", "tail-graph"), ranked.stream().map(Document::getId).toList(),
                "Rebuilding S_hybrid must strip DENSE_AND_GRAPH provenance so partial-graph consensus never inflates text reference order");
    }

    private static Document docWithCallSite(
            String id,
            com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.CallSiteCategory cat,
            com.shravan.jcode_intelligence.model.calls.CallSiteEvidence.AnswerClassification ans,
            boolean verified) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("type", "METHOD");
        meta.put("packageName", "com.acme." + id);
        meta.put("className", "Cls_" + id);
        meta.put("elementName", "call_" + id);
        meta.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.70);
        var ev = new com.shravan.jcode_intelligence.model.calls.CallSiteEvidence(
                cat, ans, "Foo.bar()", "Foo", "bar", "chunk-" + id, "Cls_" + id, "call_" + id, "A.java", 10, true, verified, "");
        GraphEvidenceMerger.applyCallSiteEvidence(meta, List.of(ev));
        return new Document(id, "void call() {}", meta);
    }
}
