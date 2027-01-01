package com.shravan.astra.service.evaluation;

import com.shravan.astra.service.retrieval.RetrievalConstants;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.StaticJavaParser;
import com.shravan.astra.config.ChunkingConfig;
import com.shravan.astra.converter.DocumentConverter;
import com.shravan.astra.model.CodeChunk;
import com.shravan.astra.parser.*;
import com.shravan.astra.dto.response.BenchmarkSummaryDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.QueryOperationalMetricsDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.QueryQualityMetricsDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.RetrievedChunkDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO;
import com.shravan.astra.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.astra.model.benchmark.BenchmarkSuite;
import com.shravan.astra.model.benchmark.EvidenceRole;
import com.shravan.astra.model.benchmark.ExpectedEdgeDefinition;
import com.shravan.astra.model.benchmark.RelevantChunkDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RetrievalEvaluatorTest {

    private RetrievalEvaluator evaluator;

    @BeforeEach
    void setUp() {
        evaluator = new RetrievalEvaluator();
    }

    @Test
    @DisplayName("HitRate@K correctly identifies presence of relevant chunks within cutoff")
    void testHitRateAtK() {
        List<Integer> grades = List.of(0, 0, 0, 2, 0);

        assertEquals(0.0, evaluator.computeHitRate(grades, 3), 0.0001);
        assertEquals(1.0, evaluator.computeHitRate(grades, 5), 0.0001);
        assertEquals(1.0, evaluator.computeHitRate(grades, 25), 0.0001);

        List<Integer> allIrrelevant = List.of(0, 0, 0, 0);
        assertEquals(0.0, evaluator.computeHitRate(allIrrelevant, 5), 0.0001);

        List<Integer> empty = List.of();
        assertEquals(0.0, evaluator.computeHitRate(empty, 5), 0.0001);
    }

    @Test
    @DisplayName("Precision@K calculates proportion of retrieved relevant chunks over K")
    void testPrecisionAtK() {
        List<Integer> grades = List.of(2, 0, 3, 0, 1);

        // At K=3: 2 relevant chunks out of 3 = 2/3
        assertEquals(2.0 / 3.0, evaluator.computePrecision(grades, 3), 0.0001);

        // At K=5: 3 relevant chunks out of 5 = 3/5
        assertEquals(3.0 / 5.0, evaluator.computePrecision(grades, 5), 0.0001);

        // At K=25: 3 relevant chunks out of 25 = 3/25
        assertEquals(3.0 / 25.0, evaluator.computePrecision(grades, 25), 0.0001);

        // Zero cutoff
        assertEquals(0.0, evaluator.computePrecision(grades, 0), 0.0001);
    }

    @Test
    @DisplayName("ReciprocalRank computes 1 / rank of first relevant chunk")
    void testReciprocalRank() {
        // First relevant at rank 1
        assertEquals(1.0, evaluator.computeReciprocalRank(List.of(3, 0, 1)), 0.0001);

        // First relevant at rank 2
        assertEquals(0.5, evaluator.computeReciprocalRank(List.of(0, 2, 1)), 0.0001);

        // First relevant at rank 3
        assertEquals(1.0 / 3.0, evaluator.computeReciprocalRank(List.of(0, 0, 2, 1)), 0.0001);

        // No relevant chunks
        assertEquals(0.0, evaluator.computeReciprocalRank(List.of(0, 0, 0)), 0.0001);

        // Empty list
        assertEquals(0.0, evaluator.computeReciprocalRank(List.of()), 0.0001);
    }

    @Test
    @DisplayName("NDCG@K calculates graded ranking quality against ideal DCG")
    void testNdcgAtK() {
        List<RelevantChunkDefinition> groundTruth = List.of(
                new RelevantChunkDefinition("Foo.java", "bar", 3),
                new RelevantChunkDefinition("Foo.java", "baz", 2),
                new RelevantChunkDefinition("Foo.java", "qux", 1)
        );

        // Perfect ranking [3, 2, 1]
        List<Integer> perfectGrades = List.of(3, 2, 1);
        assertEquals(1.0, evaluator.computeNdcg(perfectGrades, 3, groundTruth), 0.0001);

        // Inverted ranking [1, 2, 3] should be less than 1.0 but greater than 0
        List<Integer> invertedGrades = List.of(1, 2, 3);
        double invertedNdcg = evaluator.computeNdcg(invertedGrades, 3, groundTruth);
        assertTrue(invertedNdcg > 0.0 && invertedNdcg < 1.0, "Inverted ranking should have NDCG between 0 and 1");

        // Suboptimal ranking [3, 2, 0, 1]
        List<Integer> subOptimal = List.of(3, 2, 0, 1);
        double ndcg3 = evaluator.computeNdcg(subOptimal, 3, groundTruth);
        assertTrue(ndcg3 > 0.9, "NDCG@3 for [3, 2, 0] should be high: " + ndcg3);

        // All irrelevant
        List<Integer> zeroGrades = List.of(0, 0, 0);
        assertEquals(0.0, evaluator.computeNdcg(zeroGrades, 3, groundTruth), 0.0001);

        // Empty ground truth
        assertEquals(0.0, evaluator.computeNdcg(perfectGrades, 3, List.of()), 0.0001);
    }

    @Test
    @DisplayName("ContextPrecision measures relevance density toward top of ranking")
    void testContextPrecision() {
        // [1, 0, 1]: relevant at 1 (prec=1/1), irrelevant at 2, relevant at 3 (prec=2/3)
        // sum = 1.0 + 0.6667 = 1.6667; total relevant = 2; context precision = 0.8333
        List<Integer> grades = List.of(1, 0, 1);
        assertEquals(0.8333, evaluator.computeContextPrecision(grades), 0.001);

        // Perfect [1, 1, 1]: context precision = 1.0
        assertEquals(1.0, evaluator.computeContextPrecision(List.of(2, 2, 2)), 0.0001);

        // None relevant
        assertEquals(0.0, evaluator.computeContextPrecision(List.of(0, 0, 0)), 0.0001);
        assertEquals(0.0, evaluator.computeContextPrecision(List.of()), 0.0001);
    }

    @Test
    @DisplayName("End-to-end evaluateQuery accurately scores documents and populates chunk DTOs")
    void testEvaluateQueryEndToEnd() {
        Document doc1 = createDocument("com/example/UserService.java", "UserService", "findUser");
        Document doc2 = createDocument("com/example/OrderService.java", "OrderService", "createOrder");
        Document doc3 = createDocument("com/example/UserHelper.java", "UserHelper", "formatName");

        List<Document> retrieved = List.of(doc1, doc2, doc3);

        List<RelevantChunkDefinition> groundTruth = List.of(
                new RelevantChunkDefinition("com/example/UserService.java", "findUser", 3),
                new RelevantChunkDefinition("com/example/UserHelper.java", "formatName", 2)
        );

        List<RetrievedChunkDTO> chunkDTOs = new ArrayList<>();
        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(retrieved, groundTruth, chunkDTOs);

        // Check metrics
        assertEquals(1.0, metrics.getHitRateAt3(), 0.0001);
        assertEquals(1.0, metrics.getReciprocalRank(), 0.0001); // doc1 is relevant at rank 1
        assertEquals(1.0, metrics.getRecallAt3(), 0.0001); // 2 of 2 ground truths retrieved
        assertEquals(2.0 / 3.0, metrics.getPrecisionAt3(), 0.0001);
        assertTrue(metrics.getNdcgAt3() > 0.8);
        assertEquals(1.0, metrics.getContextRecall(), 0.0001);

        // Check chunk DTOs
        assertEquals(3, chunkDTOs.size());
        assertTrue(chunkDTOs.get(0).isRelevant());
        assertEquals(3, chunkDTOs.get(0).getRelevanceGrade());
        assertFalse(chunkDTOs.get(1).isRelevant());
        assertEquals(0, chunkDTOs.get(1).getRelevanceGrade());
        assertTrue(chunkDTOs.get(2).isRelevant());
        assertEquals(2, chunkDTOs.get(2).getRelevanceGrade());
    }

    @Test
    @DisplayName("matches handles symbol fragment matching and normalized slashes")
    void testMatchesNormalization() {
        Document doc = createDocument("src\\main\\java\\com\\example\\App.java", "App", "main#String[]");
        RelevantChunkDefinition gt = new RelevantChunkDefinition("com/example/App.java", "main", 3);

        assertTrue(evaluator.matches(doc, gt), "Windows backslash path and method fragment should match");

        RelevantChunkDefinition nonMatch = new RelevantChunkDefinition("com/example/Other.java", "main", 3);
        assertFalse(evaluator.matches(doc, nonMatch));
    }

    @Test
    @DisplayName("evaluateQuery with empty ground truth populates chunks without relevance and returns null metrics")
    void testEvaluateQueryWithoutGroundTruth() {
        Document doc1 = createDocument("src/A.java", "A", "methodA");
        List<RetrievedChunkDTO> chunks = new ArrayList<>();

        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(List.of(doc1), List.of(), chunks);
        assertNull(metrics, "Quality metrics must be null when ground truth is empty");
        assertEquals(1, chunks.size());
        assertNull(chunks.get(0).getRelevant());
        assertNull(chunks.get(0).getRelevanceGrade());
        assertEquals("src/A.java", chunks.get(0).getFilePath());
    }

    @Test
    @DisplayName("aggregateSummary computes p50, p95, and max latency accurately across results")
    void testAggregateSummaryLatencyPercentiles() {
        List<QueryBenchmarkResultDTO> results = new ArrayList<>();
        // 10 queries with latencies: 10, 20, 30, 40, 50, 60, 70, 80, 90, 100
        for (long lat = 10; lat <= 100; lat += 10) {
            QueryBenchmarkResultDTO r = new QueryBenchmarkResultDTO();
            r.setStatus("SUCCESS");
            r.setHasGroundTruth(false);
            r.setOperationalMetrics(new QueryOperationalMetricsDTO(lat, 0L, lat, 0L, 5));
            results.add(r);
        }

        BenchmarkSummaryDTO summary = evaluator.aggregateSummary(results, 1000L, 0);
        assertNotNull(summary);
        assertEquals(55.0, summary.getAvgTotalLatencyMs(), 0.0001);
        assertEquals(50.0, summary.getP50LatencyMs(), 0.0001);
        assertEquals(100.0, summary.getP95LatencyMs(), 0.0001);
        assertEquals(100.0, summary.getMaxLatencyMs(), 0.0001);
    }

    @Test
    @DisplayName("computePercentile correctly resolves nearest rank across various list sizes")
    void testComputePercentile() {
        assertEquals(0.0, evaluator.computePercentile(List.of(), 50.0));
        assertEquals(42.0, evaluator.computePercentile(List.of(42L), 50.0));
        assertEquals(42.0, evaluator.computePercentile(List.of(42L), 95.0));

        List<Long> values = List.of(10L, 20L, 30L, 40L, 50L);
        assertEquals(30.0, evaluator.computePercentile(values, 50.0)); // ceil(2.5)-1 = 2 -> 30
        assertEquals(50.0, evaluator.computePercentile(values, 95.0)); // ceil(4.75)-1 = 4 -> 50
    }

    @Test
    @DisplayName("aggregateSummary omits quality metrics when results contain no ground truth")
    void testAggregateSummaryWithoutGroundTruth() {
        QueryBenchmarkResultDTO qr1 = new QueryBenchmarkResultDTO();
        qr1.setStatus("SUCCESS");
        qr1.setHasGroundTruth(false);
        qr1.setQualityMetrics(null);
        qr1.setOperationalMetrics(new QueryOperationalMetricsDTO(100L, 10L, 20L, 5L, 3));

        BenchmarkSummaryDTO summary = evaluator.aggregateSummary(List.of(qr1), 100L, 0);

        assertNotNull(summary);
        assertFalse(summary.isHasGroundTruth());
        assertNull(summary.getHitRateAt5());
        assertNull(summary.getRecallAt5());
        assertNull(summary.getPrecisionAt5());
        assertNull(summary.getMrr());
        assertNull(summary.getNdcgAt5());
        assertEquals(100.0, summary.getAvgTotalLatencyMs());
        assertEquals(3.0, summary.getAvgRetrievedChunks());
    }

    @Test
    @DisplayName("Duplicate chunks matching same ground truth do not inflate relevance count or precision")
    void testDuplicateGroundTruthDoesNotInflatePrecision() {
        // Two retrieved chunks from same file & symbol
        Document doc1 = createDocument("src/Parser.java", "Parser", "parse");
        Document doc2 = createDocument("src/Parser.java", "Parser", "parse");

        // Only one ground truth expectation
        List<RelevantChunkDefinition> groundTruth = List.of(
                new RelevantChunkDefinition("src/Parser.java", "parse", 3)
        );

        List<RetrievedChunkDTO> chunks = new ArrayList<>();
        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(List.of(doc1, doc2), groundTruth, chunks);

        assertNotNull(metrics);
        // Both chunks match ground truth, with second chunk noted as duplicate
        assertTrue(chunks.get(0).isRelevant());
        assertEquals(3, chunks.get(0).getRelevanceGrade());
        assertTrue(chunks.get(1).isRelevant(), "Both chunks match ground truth evidence");
        assertEquals(3, chunks.get(1).getRelevanceGrade());
        assertTrue(chunks.get(1).getMatchReason().contains("DUPLICATE_OF_PREVIOUS_CHUNK"));

        // Recall@3 should be 1.0 (1/1 retrieved)
        assertEquals(1.0, metrics.getRecallAt3(), 0.0001);
        // Precision@3 is 1 relevant / 3 cutoff = 1/3 (not 2/3)
        assertEquals(1.0 / 3.0, metrics.getPrecisionAt3(), 0.0001);
    }

    @Test
    @DisplayName("Graded relevance changes NDCG@K while binary metrics remain constant")
    void testGradedRelevanceChangesNdcgWhileBinaryMetricsRemainConstant() {
        Document doc1 = createDocument("src/Service.java", "Service", "exec");

        // Case A: High graded relevance (grade 3)
        List<RelevantChunkDefinition> gtGrade3 = List.of(
                new RelevantChunkDefinition("src/Service.java", "exec", 3)
        );
        QueryQualityMetricsDTO metricsA = evaluator.evaluateQuery(List.of(doc1), gtGrade3, new ArrayList<>());

        // Case B: Low graded relevance (grade 1)
        List<RelevantChunkDefinition> gtGrade1 = List.of(
                new RelevantChunkDefinition("src/Service.java", "exec", 1)
        );
        QueryQualityMetricsDTO metricsB = evaluator.evaluateQuery(List.of(doc1), gtGrade1, new ArrayList<>());

        // Binary metrics remain identical at default threshold 1
        assertEquals(metricsA.getHitRateAt3(), metricsB.getHitRateAt3(), 0.0001);
        assertEquals(metricsA.getRecallAt3(), metricsB.getRecallAt3(), 0.0001);
        assertEquals(metricsA.getPrecisionAt3(), metricsB.getPrecisionAt3(), 0.0001);
        assertEquals(metricsA.getReciprocalRank(), metricsB.getReciprocalRank(), 0.0001);

        // When ground truth has multiple chunks, changing the grade ordering strictly alters NDCG
        Document doc2 = createDocument("src/Service.java", "Service", "helper");
        List<Document> retrieved = List.of(doc1, doc2);

        // Ranking matches ideal [3, 1] -> NDCG = 1.0
        List<RelevantChunkDefinition> gtIdeal = List.of(
                new RelevantChunkDefinition("src/Service.java", "exec", 3),
                new RelevantChunkDefinition("src/Service.java", "helper", 1)
        );
        QueryQualityMetricsDTO metricsIdeal = evaluator.evaluateQuery(retrieved, gtIdeal, new ArrayList<>());
        assertEquals(1.0, metricsIdeal.getNdcgAt3(), 0.0001);

        // Ground truth expects [1, 3] but retrieval produced [3, 1] (or vice versa)
        List<RelevantChunkDefinition> gtInverted = List.of(
                new RelevantChunkDefinition("src/Service.java", "exec", 1),
                new RelevantChunkDefinition("src/Service.java", "helper", 3)
        );
        QueryQualityMetricsDTO metricsInverted = evaluator.evaluateQuery(retrieved, gtInverted, new ArrayList<>());
        assertTrue(metricsInverted.getNdcgAt3() < 1.0, "Suboptimal grade ordering must produce NDCG < 1.0");
    }

    @Test
    @DisplayName("Configurable relevanceThreshold correctly filters binary metrics")
    void testConfigurableRelevanceThreshold() {
        Document docGrade1 = createDocument("src/A.java", "A", "m1");
        Document docGrade2 = createDocument("src/B.java", "B", "m2");

        List<RelevantChunkDefinition> groundTruth = List.of(
                new RelevantChunkDefinition("src/A.java", "m1", 1),
                new RelevantChunkDefinition("src/B.java", "m2", 2)
        );

        // Evaluator with threshold = 1 (default)
        RetrievalEvaluator eval1 = new RetrievalEvaluator(1);
        List<RetrievedChunkDTO> chunks1 = new ArrayList<>();
        QueryQualityMetricsDTO metrics1 = eval1.evaluateQuery(List.of(docGrade1, docGrade2), groundTruth, chunks1);

        assertTrue(chunks1.get(0).isRelevant(), "Grade 1 is relevant when threshold is 1");
        assertTrue(chunks1.get(1).isRelevant(), "Grade 2 is relevant when threshold is 1");
        assertEquals(2.0 / 3.0, metrics1.getPrecisionAt3(), 0.0001);
        assertEquals(1.0, metrics1.getRecallAt3(), 0.0001);

        // Evaluator with threshold = 2 (strict)
        RetrievalEvaluator eval2 = new RetrievalEvaluator(2);
        List<RetrievedChunkDTO> chunks2 = new ArrayList<>();
        QueryQualityMetricsDTO metrics2 = eval2.evaluateQuery(List.of(docGrade1, docGrade2), groundTruth, chunks2);

        assertFalse(chunks2.get(0).isRelevant(), "Grade 1 is NOT relevant when threshold is 2");
        assertTrue(chunks2.get(1).isRelevant(), "Grade 2 is relevant when threshold is 2");
        assertEquals(1.0 / 3.0, metrics2.getPrecisionAt3(), 0.0001);
        assertEquals(1.0, metrics2.getRecallAt3(), 0.0001); // 1 relevant chunk retrieved out of 1 thresholded GT
    }

    @Test
    @DisplayName("Datasets without line ranges match dynamically on normalized paths and symbols")
    void testDatasetsWithoutLineRangesMatchDynamically() {
        Map<String, Object> meta = new HashMap<>();
        meta.put("filePath", "javaparser-core/src/main/java/com/github/javaparser/ast/Node.java");
        meta.put("className", "Node");
        meta.put("elementName", "findAll");
        meta.put("type", "METHOD");
        meta.put("startLine", 980);
        meta.put("endLine", 995);
        Document doc = new Document("findAll code", meta);

        // Ground truth with null startLine and null endLine
        RelevantChunkDefinition gtNoLines = new RelevantChunkDefinition("com/github/javaparser/ast/Node.java", "findAll", 3);
        assertNull(gtNoLines.getStartLine());
        assertNull(gtNoLines.getEndLine());

        assertTrue(evaluator.matches(doc, gtNoLines), "Should match dynamically without line ranges");

        List<RetrievedChunkDTO> chunks = new ArrayList<>();
        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(List.of(doc), List.of(gtNoLines), chunks);
        assertNotNull(metrics);
        assertEquals(1.0, metrics.getHitRateAt3(), 0.0001);
        assertTrue(chunks.get(0).isRelevant());
        assertEquals("PATH_AND_SYMBOL_MATCH (EXACT_ELEMENT_MATCH)", chunks.get(0).getMatchReason());
    }

    @Test
    @DisplayName("Overloaded method signatures match base symbol correctly")
    void testOverloadedMethodSignatures() {
        Map<String, Object> meta1 = new HashMap<>();
        meta1.put("filePath", "src/Node.java");
        meta1.put("elementName", "findFirst(Class<T>)");
        meta1.put("type", "METHOD");
        Document doc1 = new Document("code", meta1);

        Map<String, Object> meta2 = new HashMap<>();
        meta2.put("filePath", "src/Node.java");
        meta2.put("elementName", "findFirst(Predicate<Node>)");
        meta2.put("type", "METHOD");
        Document doc2 = new Document("code", meta2);

        Map<String, Object> meta3 = new HashMap<>();
        meta3.put("filePath", "src/Node.java");
        meta3.put("elementName", "findFirst#0");
        meta3.put("type", "METHOD_FRAGMENT");
        Document doc3 = new Document("code", meta3);

        RelevantChunkDefinition gt = new RelevantChunkDefinition("src/Node.java", "findFirst", 3);

        assertTrue(evaluator.matches(doc1, gt), "findFirst(Class<T>) must match findFirst");
        assertTrue(evaluator.matches(doc2, gt), "findFirst(Predicate<Node>) must match findFirst");
        assertTrue(evaluator.matches(doc3, gt), "findFirst#0 fragment must match findFirst");
    }

    @Test
    @DisplayName("Synthetic multi-repository fixture proves evaluation is generic across codebases")
    void testSyntheticMultiRepositoryFixture() {
        // Multi-repo: OrderService in order-service repo
        Document orderDoc = createDocument("services/order-service/src/main/java/com/shop/order/OrderService.java",
                "OrderService", "processPayment");
        // Multi-repo: PaymentProcessor in payment-service repo
        Document paymentDoc = createDocument("services/payment-service/src/main/java/com/shop/payment/PaymentProcessor.java",
                "PaymentProcessor", "chargeCreditCard");

        List<RelevantChunkDefinition> syntheticGt = List.of(
                new RelevantChunkDefinition("com/shop/order/OrderService.java", "processPayment", 3),
                new RelevantChunkDefinition("com/shop/payment/PaymentProcessor.java", "chargeCreditCard", 2)
        );

        List<RetrievedChunkDTO> chunks = new ArrayList<>();
        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(List.of(orderDoc, paymentDoc), syntheticGt, chunks);

        assertNotNull(metrics);
        assertEquals(1.0, metrics.getHitRateAt3(), 0.0001);
        assertEquals(1.0, metrics.getRecallAt3(), 0.0001);
        assertEquals(2.0 / 3.0, metrics.getPrecisionAt3(), 0.0001);
        assertEquals(1.0, metrics.getReciprocalRank(), 0.0001);
        assertTrue(chunks.get(0).isRelevant());
        assertTrue(chunks.get(1).isRelevant());
    }

    @Test
    @DisplayName("findUnmatchedGroundTruths reports only unsatisfied ground-truth chunks with grades")
    void testFindUnmatchedGroundTruths() {
        Document doc1 = createDocument("src/A.java", "A", "m1");

        RelevantChunkDefinition gt1 = new RelevantChunkDefinition("src/A.java", "m1", 3);
        RelevantChunkDefinition gt2 = new RelevantChunkDefinition("src/B.java", "m2", 2);
        RelevantChunkDefinition gt3 = new RelevantChunkDefinition("src/C.java", "m3", 1);

        List<RelevantChunkDefinition> unmatched = evaluator.findUnmatchedGroundTruths(List.of(doc1), List.of(gt1, gt2, gt3));

        assertEquals(2, unmatched.size(), "Should return exactly 2 unmatched ground truths");
        assertEquals("src/B.java", unmatched.get(0).getFilePath());
        assertEquals(2, unmatched.get(0).getRelevance());
        assertEquals("src/C.java", unmatched.get(1).getFilePath());
        assertEquals(1, unmatched.get(1).getRelevance());
    }

    @Test
    @DisplayName("Method chunk inside class does not match class-level ground truth symbol")
    void testMethodChunkDoesNotMatchClassSymbol() {
        // A method named "visit" inside class "LexicalPreservingPrinter"
        Document methodDoc = createDocument("src/LexicalPreservingPrinter.java", "LexicalPreservingPrinter", "visit");
        // A class chunk for "LexicalPreservingPrinter"
        Map<String, Object> classMeta = new HashMap<>();
        classMeta.put("filePath", "src/LexicalPreservingPrinter.java");
        classMeta.put("className", "LexicalPreservingPrinter");
        classMeta.put("elementName", "LexicalPreservingPrinter");
        classMeta.put("type", "CLASS");
        Document classDoc = new Document("class content", classMeta);

        RelevantChunkDefinition gtClass = new RelevantChunkDefinition("src/LexicalPreservingPrinter.java", "LexicalPreservingPrinter", 3);

        assertFalse(evaluator.matches(methodDoc, gtClass), "Method chunk inside class must not falsely match class symbol");
        assertTrue(evaluator.matches(classDoc, gtClass), "Class chunk must match class symbol");
    }

    @Test
    @DisplayName("maxDisplayChunks limits populated retrieved chunks while scoring all candidates")
    void testMaxDisplayChunksLimitsOutput() {
        Document doc1 = createDocument("src/A.java", "A", "m1");
        Document doc2 = createDocument("src/B.java", "B", "m2");
        Document doc3 = createDocument("src/C.java", "C", "m3");

        List<RelevantChunkDefinition> groundTruth = List.of(
                new RelevantChunkDefinition("src/C.java", "m3", 3)
        );

        List<RetrievedChunkDTO> chunks = new ArrayList<>();
        // 3 documents retrieved, but maxDisplayChunks is 2
        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(List.of(doc1, doc2, doc3), groundTruth, chunks, 2);

        // Display list must be capped at 2
        assertEquals(2, chunks.size());
        // But quality metrics should have evaluated doc3 at rank 3!
        assertEquals(1.0, metrics.getHitRateAt3(), 0.0001);
        assertEquals(1.0 / 3.0, metrics.getReciprocalRank(), 0.0001);
    }

    @Test
    @DisplayName("matches rejects path when additional extension characters follow gtPath")
    void testMatchesRejectsFilenameExtensionSubstring() {
        Document backupDoc = createDocument("src/main/java/Foo.java.backup", "Foo", "bar");
        RelevantChunkDefinition gt = new RelevantChunkDefinition("src/main/java/Foo.java", "bar", 3);

        assertFalse(evaluator.matches(backupDoc, gt), "Foo.java.backup must not match Foo.java");
    }

    @Test
    @DisplayName("matches validates line bounds when specified in ground truth")
    void testMatchesLineBounds() {
        Map<String, Object> meta = new HashMap<>();
        meta.put("filePath", "src/Foo.java");
        meta.put("elementName", "bar");
        meta.put("startLine", 10);
        meta.put("endLine", 25);
        Document doc = new Document("code", meta);

        RelevantChunkDefinition overlappingGt = new RelevantChunkDefinition("src/Foo.java", "bar", 20, 35, 3);
        assertTrue(evaluator.matches(doc, overlappingGt), "Overlapping line ranges should match");

        RelevantChunkDefinition nonOverlappingGt = new RelevantChunkDefinition("src/Foo.java", "bar", 50, 80, 3);
        assertFalse(evaluator.matches(doc, nonOverlappingGt), "Non-overlapping line ranges should not match");
    }

    @Test
    @DisplayName("Context recall does not exceed 1.0 when relevanceThreshold > 1 and lower-grade matches exist")
    void testContextRecallWithRelevanceThresholdAboveOne() {
        evaluator.setRelevanceThreshold(2);

        // Ground truths: one with grade 1 (below threshold), one with grade 2 (at threshold)
        List<RelevantChunkDefinition> groundTruths = List.of(
                new RelevantChunkDefinition("src/A.java", "methodLow", 1),
                new RelevantChunkDefinition("src/B.java", "methodHigh", 2)
        );

        // Retrieved documents matching both ground truths
        Document docLow = createDocument("src/A.java", "A", "methodLow");
        Document docHigh = createDocument("src/B.java", "B", "methodHigh");

        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(List.of(docLow, docHigh), groundTruths, new ArrayList<>());

        assertNotNull(metrics);
        // totalRelevantGt is 1 (only methodHigh has grade >= 2)
        // satisfiedRelevantGts should only count methodHigh (grade 2 >= 2)
        // Context recall should be 1 / 1 = 1.0, NOT 2 / 1 = 2.0
        assertEquals(1.0, metrics.getContextRecall(), 0.0001,
                "Context recall must not exceed 1.0 when matched ground truths have grades below threshold");

        // If only docLow is retrieved, context recall should be 0.0 because no chunk met the relevance threshold
        QueryQualityMetricsDTO metricsLowOnly = evaluator.evaluateQuery(List.of(docLow), groundTruths, new ArrayList<>());
        assertNotNull(metricsLowOnly);
        assertEquals(0.0, metricsLowOnly.getContextRecall(), 0.0001,
                "Context recall should be 0.0 when only sub-threshold ground truths match");
    }

    @Test
    @DisplayName("Qualified ground truth symbols reject owner class mismatches rather than falling back to unqualified matching")
    void testQualifiedSymbolRejectsOwnerMismatch() {
        assertEquals("QUALIFIED_METHOD_MATCH",
                evaluator.checkSymbolMatch("work", "Service", "work", "METHOD", "Service.work"));
        assertEquals("QUALIFIED_METHOD_MATCH",
                evaluator.checkSymbolMatch("work", "Service", "work", "METHOD", "com.acme.Service.work(java.lang.String)"));
        assertNull(evaluator.checkSymbolMatch("work", "Other", "work", "METHOD", "Service.work"),
                "Qualified GT Service.work must NOT match element 'work' in unrelated class Other");
        assertNull(evaluator.checkSymbolMatch("work", "Other", "work", "METHOD", "Service#work"));

        // Fully qualified & nested class names match CLASS / CONSTRUCTOR chunks while keeping method strictness
        assertEquals("CLASS_DECLARATION_MATCH",
                evaluator.checkSymbolMatch("Service", "Service", null, "CLASS", "com.acme.Service"));
        assertEquals("CLASS_DECLARATION_MATCH",
                evaluator.checkSymbolMatch("Inner", "Inner", null, "CLASS", "Outer.Inner"));
        assertEquals("CONSTRUCTOR_MATCH",
                evaluator.checkSymbolMatch("Service", "Service", "Service", "CONSTRUCTOR", "com.acme.Service"));
    }

    @Test
    @DisplayName("Qualified nested CLASS ground truth rejects unrelated same-simple-name class across packages")
    void testQualifiedNestedClassRejectsUnrelatedPackageClass() {
        Document unrelatedTopLevel = new Document("class Inner {}", Map.of(
                "filePath", "src/main/java/com/other/Inner.java",
                "packageName", "com.other",
                "className", "Inner",
                "elementName", "Inner",
                "type", "CLASS",
                "chunkId", "com.other.Inner"
        ));
        Document enclosedSimpleNameDoc = new Document("static class Inner {}", Map.of(
                "filePath", "src/main/java/com/acme/Outer.java",
                "packageName", "com.acme",
                "className", "Inner",
                "elementName", "Inner",
                "enclosingClass", "Outer",
                "type", "CLASS",
                "chunkId", "com.acme.Outer.Inner"
        ));

        RelevantChunkDefinition gt = new RelevantChunkDefinition(null, "Outer.Inner", null, null, 3);

        QueryQualityMetricsDTO mismatched = evaluator.evaluateQuery(
                List.of(unrelatedTopLevel), List.of(gt), new ArrayList<>());
        assertEquals(0.0, mismatched.getContextRecall(), 1e-6,
                "Top-level com.other.Inner must NOT match qualified GT Outer.Inner");

        QueryQualityMetricsDTO matched = evaluator.evaluateQuery(
                List.of(enclosedSimpleNameDoc), List.of(gt), new ArrayList<>());
        assertEquals(1.0, matched.getContextRecall(), 1e-6,
                "Enclosed Outer.Inner must still match qualified GT Outer.Inner");
    }

    @Test
    @DisplayName("Package-qualified symbol and FQN matching reject cross-package owners and shadow-prefixed packages")
    void testPackageQualifiedSymbolAndFqnRejectCrossPackageAndShadowPrefix() {
        // 1. Direct 5-arg checkSymbolMatch rejects package-qualified docClass mismatch even without Document metadata
        assertNull(evaluator.checkSymbolMatch("process", "com.other.Service", "process", "METHOD", "com.acme.Service.process"),
                "Package-qualified com.acme.Service.process must reject docClass com.other.Service");
        assertNull(evaluator.checkSymbolMatch("process", "shadow.com.acme.Service", "process", "METHOD", "com.acme.Service#process"),
                "Package-qualified com.acme.Service#process must reject shadow.com.acme.Service");
        assertNull(evaluator.checkSymbolMatch("Service", "shadow.com.acme.Service", null, "CLASS", "com.acme.Service"),
                "Package-qualified CLASS com.acme.Service must reject shadow.com.acme.Service");

        // 2. EvaluateDocument against package-qualified METHOD targets (com.acme.Service.process / com.acme.Service#process)
        Document wrongPackageMethod = new Document("void process() {}", Map.of(
                "filePath", "src/main/java/com/other/Service.java",
                "packageName", "com.other",
                "className", "Service",
                "elementName", "process",
                "methodName", "process",
                "type", "METHOD",
                "fqn", "com.other.Service",
                "chunkId", "com.other.Service::process()"
        ));
        Document rightPackageMethod = new Document("void process() {}", Map.of(
                "filePath", "src/main/java/com/acme/Service.java",
                "packageName", "com.acme",
                "className", "Service",
                "elementName", "process",
                "methodName", "process",
                "type", "METHOD",
                "fqn", "com.acme.Service",
                "chunkId", "com.acme.Service::process()"
        ));
        RelevantChunkDefinition gtDotMethod = new RelevantChunkDefinition(null, "com.acme.Service.process", null, null, 3);
        RelevantChunkDefinition gtHashMethod = new RelevantChunkDefinition(null, "com.acme.Service#process", null, null, 3);

        assertEquals(0.0, evaluator.evaluateQuery(List.of(wrongPackageMethod), List.of(gtDotMethod), new ArrayList<>()).getContextRecall(), 1e-6,
                "com.other.Service#process must NOT match GT com.acme.Service.process");
        assertEquals(0.0, evaluator.evaluateQuery(List.of(wrongPackageMethod), List.of(gtHashMethod), new ArrayList<>()).getContextRecall(), 1e-6,
                "com.other.Service#process must NOT match GT com.acme.Service#process");
        assertEquals(1.0, evaluator.evaluateQuery(List.of(rightPackageMethod), List.of(gtDotMethod), new ArrayList<>()).getContextRecall(), 1e-6);
        assertEquals(1.0, evaluator.evaluateQuery(List.of(rightPackageMethod), List.of(gtHashMethod), new ArrayList<>()).getContextRecall(), 1e-6);

        // 3. Fully-qualified CLASS GT must reject shadow-prefixed FQN even without packageName metadata
        Document shadowClass = new Document("class Service {}", Map.of(
                "filePath", "src/main/java/shadow/com/acme/Service.java",
                "className", "Service",
                "elementName", "Service",
                "type", "CLASS",
                "fqn", "shadow.com.acme.Service",
                "chunkId", "shadow.com.acme.Service::Service"
        ));
        Document exactClass = new Document("class Service {}", Map.of(
                "filePath", "src/main/java/com/acme/Service.java",
                "className", "Service",
                "elementName", "Service",
                "type", "CLASS",
                "fqn", "com.acme.Service",
                "chunkId", "com.acme.Service::Service"
        ));
        RelevantChunkDefinition gtType = new RelevantChunkDefinition(null, "com.acme.Service", null, null, 3);
        assertEquals(0.0, evaluator.evaluateQuery(List.of(shadowClass), List.of(gtType), new ArrayList<>()).getContextRecall(), 1e-6,
                "shadow.com.acme.Service must NOT match package-qualified GT com.acme.Service");
        assertEquals(1.0, evaluator.evaluateQuery(List.of(exactClass), List.of(gtType), new ArrayList<>()).getContextRecall(), 1e-6);
    }


    @Test
    void strictV2IdentityMatchesRealParserAndConverterMetadata() {
        var cu = StaticJavaParser.parse("""
                package p;
                class Outer {
                    static class Inner {
                        int value, secondary;
                        Inner(int n) { value = n; }
                        void work(int n) { value = n; }
                        void work(long n) { value = (int) n; }
                    }
                }
                class Other {
                    static class Inner {
                        void work(int n) {}
                    }
                }
                """);
        String path = "module/src/main/java/p/Outer.java";
        cu.setData(MetadataExtractor.RELATIVE_FILE_PATH_KEY, path);
        var extractor = new MetadataExtractor();
        var budget = new CharBasedBudgetEstimator(new ChunkingConfig());
        var visitor = new AstVisitor(new ChunkGenerator(extractor, new ClassSummaryBuilder(),
                new MethodFragmenter(extractor, budget), budget));
        List<CodeChunk> chunks = new ArrayList<>();
        visitor.visit(cu, chunks);
        List<Document> docs = new DocumentConverter().convert(chunks);

        RelevantChunkDefinition method = v2(path, "p.Outer.Inner", "work", "METHOD", "work(int)", "BODY");
        RelevantChunkDefinition overload = v2(path, "p.Outer.Inner", "work", "METHOD", "work(long)", "BODY");
        RelevantChunkDefinition constructor = v2(path, "p.Outer.Inner", "Inner", "CONSTRUCTOR", "Inner(int)", "BODY");
        RelevantChunkDefinition field = v2(path, "p.Outer.Inner", "value", "FIELD", null, "DECLARATION");
        RelevantChunkDefinition type = v2(path, "p.Outer.Inner", "Inner", "CLASS", null, "DECLARATION");
        List<RelevantChunkDefinition> judgments = List.of(method, overload, constructor, field, type);
        RelevantChunkDefinition secondaryField = v2(path, "p.Outer.Inner", "secondary", "FIELD", null, "DECLARATION");
        assertEquals(1, docs.stream().filter(doc -> evaluator.matches(doc, secondaryField)).count());
        for (RelevantChunkDefinition judgment : judgments) {
            List<Document> matches = docs.stream().filter(doc -> evaluator.matches(doc, judgment)).toList();
            assertEquals(1, matches.size(), judgment.getChunkType() + " " + judgment.getSymbol()
                    + " " + judgment.getSignature());
            assertTrue(evaluator.matchesShownDocument(matches.getFirst(), judgment));
        }
        Document intMethod = docs.stream().filter(doc -> evaluator.matches(doc, method)).findFirst().orElseThrow();
        assertFalse(evaluator.matches(intMethod, overload));
        method.setStartLine(Integer.parseInt(String.valueOf(intMethod.getMetadata().get("startLine"))));
        method.setEndLine(Integer.parseInt(String.valueOf(intMethod.getMetadata().get("endLine"))));
        BenchmarkSuite fixture = new BenchmarkSuite("regression-fixture", "Parsed regression evidence", "2.0.0",
                "fixture", List.of(new BenchmarkQueryDefinition("Q1", "work", "Method", null, "METHOD",
                List.of(method), "work", List.of())));
        BenchmarkV2Validator validator = new BenchmarkV2Validator();
        assertTrue(validator.validateJudgments(fixture, docs, true).isEmpty());
        assertTrue(validator.validateJudgments(fixture, docs, false).isEmpty());
        int originalEnd = method.getEndLine();
        method.setEndLine(originalEnd + 1);
        assertEquals("Q1", validator.validateJudgments(fixture, docs, true).getFirst().queryId());
        method.setEndLine(originalEnd);

        assertFalse(evaluator.matches(intMethod, constructor));
        assertFalse(evaluator.matches(intMethod, type));
        assertFalse(evaluator.matches(intMethod, v2("other/" + path, "p.Outer.Inner", "work",
                "METHOD", "work(int)", "BODY")));

        // Distinct overloads and type/member spans may overlap while ranking credit remains per judgment.
        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(docs, judgments, null);
        assertEquals(1.0, metrics.getContextRecall(), 0.0001);
        assertEquals(1.0, evaluator.evaluateQuery(List.of(intMethod, intMethod), List.of(method), null).getRecallAt3(), 0.0001);
        assertEquals(1.0 / 3.0, evaluator.evaluateQuery(List.of(intMethod, intMethod), List.of(method), null).getPrecisionAt3(), 0.0001);
    }

    @Test
    void v2RequiresValidSpanAndRequestedEvidenceForm() {
        String path = "module/src/main/java/p/Outer.java";
        RelevantChunkDefinition gt = v2(path, "p.Outer.Inner", "work", "METHOD", "work(int)", "BODY");
        gt.setStartLine(12);
        gt.setEndLine(20);
        Map<String, Object> meta = new HashMap<>(Map.of(
                "filePath", path, "chunkId", "p.Outer.Inner::CLASS::METHOD::work(int)",
                "identityKey", "work(int)", "className", "Inner", "elementName", "work",
                "type", "METHOD", "startLine", 10, "endLine", 15));
        assertTrue(evaluator.matches(new Document("void work(int n) {}", meta), gt));
        for (Object invalid : List.of("bad", 0, 16)) {
            meta.put("startLine", invalid);
            assertFalse(evaluator.matches(new Document("void work(int n) {}", meta), gt));
        }
        meta.remove("startLine");
        assertFalse(evaluator.matches(new Document("void work(int n) {}", meta), gt));
        meta.put("startLine", 10);
        gt.setEndLine(null);
        assertFalse(evaluator.matches(new Document("void work(int n) {}", meta), gt));
        gt.setEndLine(20);
        assertFalse(evaluator.matches(new Document("void work(int n);", meta), gt));
        meta.put("signatureOnly", true);
        Document signature = new Document("void work(int n);", meta);
        assertFalse(evaluator.matches(signature, gt));
        assertFalse(evaluator.matchesShownDocument(signature, gt));
        gt.setEvidenceForm("SIGNATURE");
        assertTrue(evaluator.matchesShownDocument(signature, gt));
        assertFalse(evaluator.matchesShownDocument(new Document("// ... work omitted", meta), gt));
        assertEquals(1, evaluator.evaluateSuppliedAndEdges(List.of(signature), List.of(gt), List.of())
                .signatureOnlyMatchedCount());
    }

    @Test
    void repeatedV2DocumentCannotConsumeMultipleJudgments() {
        String path = "module/src/main/java/p/Outer.java";
        RelevantChunkDefinition first = v2(path, "p.Outer.Inner", "work", "METHOD", "work(int)", "BODY");
        first.setStartLine(10);
        first.setEndLine(11);
        RelevantChunkDefinition second = v2(path, "p.Outer.Inner", "work", "METHOD", "work(int)", "BODY");
        second.setStartLine(14);
        second.setEndLine(15);
        Document doc = new Document("void work(int n) {}", Map.of(
                "filePath", path, "chunkId", "p.Outer.Inner::CLASS::METHOD::work(int)",
                "identityKey", "work(int)", "type", "METHOD", "startLine", 10, "endLine", 15));
        QueryQualityMetricsDTO metrics = evaluator.evaluateQuery(List.of(doc, doc), List.of(first, second), null);
        assertEquals(0.5, metrics.getRecallAt3(), 0.0001);
        assertEquals(0.5, metrics.getContextRecall(), 0.0001);
        assertEquals(1.0 / 3.0, metrics.getPrecisionAt3(), 0.0001);
    }

    @Test
    void graphRagClassJudgmentsMatchDeclarations() {
        BenchmarkDatasetProvider provider = new BenchmarkDatasetProvider();
        provider.init();
        var suite = provider.getSuite("javaparser");
        for (String queryId : List.of("S06", "S23")) {
            var query = suite.getQueries().stream().filter(q -> queryId.equals(q.getQueryId())).findFirst().orElseThrow();
            var gt = query.getRelevantChunks().stream().filter(c -> "CLASS".equals(c.getChunkType()))
                    .findFirst().orElseThrow();
            String symbol = gt.getSymbol();
            String type = gt.getChunkType();
            Document doc = new Document("class or member " + symbol, Map.of(
                    "filePath", gt.getFilePath(), "chunkId", gt.getOwner() + "::" + type + "::" + symbol,
                    "className", symbol, "elementName", symbol, "type", type,
                    "qualifiedName", gt.getOwner(),
                    "startLine", gt.getStartLine(), "endLine", gt.getEndLine()));
            assertTrue(evaluator.matches(doc, gt), queryId);
        }
    }


    @Test
    void v2Q38S06S23RequireExactDeclarationKindsAndOwners() {
        String typeSolverOwner = "com.github.javaparser.resolution.TypeSolver";
        String typeSolverPath = "javaparser-core/src/main/java/com/github/javaparser/resolution/TypeSolver.java";
        RelevantChunkDefinition q38 = v2(typeSolverPath, typeSolverOwner, "TypeSolver", "INTERFACE", null, "DECLARATION");
        Document typeSolver = declaration(typeSolverPath, typeSolverOwner, "TypeSolver", "INTERFACE");
        assertTrue(evaluator.matches(typeSolver, q38));
        assertFalse(evaluator.matches(declaration(typeSolverPath, typeSolverOwner, "TypeSolver", "CLASS"), q38));
        assertFalse(evaluator.matches(declaration("other/" + typeSolverPath, typeSolverOwner, "TypeSolver", "INTERFACE"), q38));

        String visitorOwner = "com.github.javaparser.ast.visitor.GenericVisitor";
        String visitorPath = "javaparser-core/src/main/java/com/github/javaparser/ast/visitor/GenericVisitor.java";
        RelevantChunkDefinition s06 = v2(visitorPath, visitorOwner, "GenericVisitor", "INTERFACE", null, "DECLARATION");
        assertTrue(evaluator.matches(declaration(visitorPath, visitorOwner, "GenericVisitor", "INTERFACE"), s06));
        assertFalse(evaluator.matches(declaration(visitorPath, visitorOwner + "Adapter", "GenericVisitor", "INTERFACE"), s06));

        String printer = "com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter";
        String printerPath = "javaparser-core/src/main/java/" + printer.replace('.', '/') + ".java";
        RelevantChunkDefinition s23 = v2(printerPath, printer + ".Observer", "Observer", "CLASS", null, "DECLARATION");
        assertTrue(evaluator.matches(declaration(printerPath, printer + ".Observer", "Observer", "CLASS"), s23));
        assertFalse(evaluator.matches(declaration(printerPath, printer + ".Other.Observer", "Observer", "CLASS"), s23));
        assertFalse(evaluator.matches(declaration(printerPath, printer, "LexicalPreservingPrinter", "CLASS"), s23));
    }

    @Test
    void cutoffLedgerAggregatesAveragePrecisionAndFailedAnnotatedQueries() {
        List<RelevantChunkDefinition> gold = new ArrayList<>();
        List<Document> ranked = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String symbol = "C" + i;
            String path = "src/p/" + symbol + ".java";
            RelevantChunkDefinition gt = v2(path, "p." + symbol, symbol, "CLASS", null, "DECLARATION");
            gold.add(gt);
            if (i < 2) ranked.add(declaration(path, "p." + symbol, symbol, "CLASS"));
        }
        gold.getFirst().setRole(EvidenceRole.ANCHOR);
        QueryQualityMetricsDTO success = evaluator.evaluateQuery(ranked, gold, null);
        assertEquals(2.0 / 3.0, success.getCutoffMetrics().get(3).averagePrecision(), 1e-9);
        assertEquals(0.5, success.getCutoffMetrics().get(5).averagePrecision(), 1e-9);
        assertEquals(0.5, success.getCutoffMetrics().get(5).answerReciprocalRank());
        assertEquals(0.5, success.getAveragePrecision());
        QueryBenchmarkResultDTO failure = successfulResult(evaluator.evaluateQuery(List.of(), gold, null));
        failure.setStatus("FAILED");
        failure.setUnmatchedGroundTruths(gold);
        BenchmarkSummaryDTO summary = evaluator.aggregateSummary(List.of(successfulResult(success), failure), 0, 0);
        assertEquals(1, summary.getFailedQueries());
        assertEquals(0.5, summary.getHitRateAt5());
        assertEquals(0.25, summary.getRecallAt5());
        assertEquals(0.25, summary.getAnswerMrrAt5());
        assertEquals(0.25, summary.getMap());
        assertEquals(0.3333, summary.getCutoffMetrics().get(3).averagePrecision());
        assertEquals(0.25, summary.getCutoffMetrics().get(5).averagePrecision());
    }

    @Test
    void answerMetricsUseSameRanksAndAllGoldStillContributesToConventionalMetrics() {
        String anchorOwner = "p.GenericVisitor";
        String answerOwner = "p.CloneVisitor";
        RelevantChunkDefinition anchor = v2("src/p/GenericVisitor.java", anchorOwner, "GenericVisitor", "INTERFACE", null, "DECLARATION");
        anchor.setRole(EvidenceRole.ANCHOR);
        RelevantChunkDefinition answer = v2("src/p/CloneVisitor.java", answerOwner, "CloneVisitor", "CLASS", null, "DECLARATION");
        answer.setRelevance(2);
        Document anchorDoc = declaration(anchor.getFilePath(), anchorOwner, "GenericVisitor", "INTERFACE");
        Document answerDoc = declaration(answer.getFilePath(), answerOwner, "CloneVisitor", "CLASS");
        List<RelevantChunkDefinition> gold = List.of(anchor, answer);

        QueryQualityMetricsDTO onlyAnchor = evaluator.evaluateQuery(List.of(anchorDoc), gold, null);
        assertEquals(1.0, onlyAnchor.getHitRateAt5());
        assertEquals(1.0, onlyAnchor.getReciprocalRank());
        assertEquals(0.5, onlyAnchor.getAveragePrecision());
        assertEquals(0.0, onlyAnchor.getAnswerHitRateAt5());
        assertEquals(0.0, onlyAnchor.getAnswerReciprocalRankAt5());
        assertEquals(0.0, onlyAnchor.getAnswerNdcgAt5());

        QueryQualityMetricsDTO both = evaluator.evaluateQuery(List.of(anchorDoc, answerDoc), gold, null);
        assertEquals(1.0, both.getContextRecall());
        assertEquals(1.0, both.getNdcgAt5());
        assertEquals(1.0, both.getAveragePrecision());
        assertEquals(1.0, both.getAnswerHitRateAt5());
        assertEquals(0.5, both.getAnswerReciprocalRankAt5());
        assertEquals(1.0 / (Math.log(3) / Math.log(2)), both.getAnswerNdcgAt5(), 1e-9);

        // The same answer at rank four must not count at cutoff three.
        QueryQualityMetricsDTO delayed = evaluator.evaluateQuery(List.of(anchorDoc, anchorDoc, anchorDoc, answerDoc), gold, null);
        assertEquals(0.0, delayed.getAnswerHitRateAt3());
        assertEquals(0.0, delayed.getAnswerReciprocalRankAt3());
        assertEquals(0.0, delayed.getAnswerNdcgAt3());
        assertEquals(0.25, delayed.getAnswerReciprocalRankAt5());
        assertEquals(1.0 / (Math.log(5) / Math.log(2)), delayed.getAnswerNdcgAt5(), 1e-9);
    }

    @Test
    void answerMetricsCannotRematchADocumentAlreadyCreditedToAnAnchor() {
        String path = "src/p/Fields.java";
        RelevantChunkDefinition anchor = v2(path, "p.Fields", "first", "FIELD", null, "DECLARATION");
        anchor.setRole(EvidenceRole.ANCHOR);
        RelevantChunkDefinition answer = v2(path, "p.Fields", "second", "FIELD", null, "DECLARATION");
        answer.setRelevance(2);
        Document shared = new Document("int first, second;", Map.of(
                "filePath", path, "chunkId", "p.Fields::CLASS::FIELD::first",
                "elementName", "first", "type", "FIELD",
                "relationships", Map.of("declaresVariables", List.of("first", "second"))));
        assertTrue(evaluator.matches(shared, anchor));
        assertTrue(evaluator.matches(shared, answer));
        var metrics = evaluator.evaluateQuery(List.of(shared, shared), List.of(anchor, answer), null);
        assertEquals(1.0, metrics.getHitRateAt5());
        assertEquals(0.5, metrics.getContextRecall());
        assertEquals(0.0, metrics.getAnswerHitRateAt5());
        assertEquals(0.0, metrics.getAnswerReciprocalRankAt5());
        assertEquals(0.0, metrics.getAnswerNdcgAt5());
    }

    @Test
    void answerNdcgUsesUniqueEligibleGradedGoldAndLegacyMetricsAreUnavailable() {
        RelevantChunkDefinition high = v2("src/p/A.java", "p.A", "A", "CLASS", null, "DECLARATION");
        RelevantChunkDefinition duplicate = v2("src/p/A.java", "p.A", "A", "CLASS", null, "DECLARATION");
        RelevantChunkDefinition low = v2("src/p/B.java", "p.B", "B", "CLASS", null, "DECLARATION");
        low.setRelevance(2);
        Document a = declaration("src/p/A.java", "p.A", "A", "CLASS");
        Document b = declaration("src/p/B.java", "p.B", "B", "CLASS");
        var graded = evaluator.evaluateQuery(List.of(b, a, a), List.of(high, duplicate, low), null);
        double discount = Math.log(3) / Math.log(2);
        assertEquals((3 + 7 / discount) / (7 + 3 / discount), graded.getAnswerNdcgAt5(), 1e-9);
        assertEquals(1.0, graded.getAnswerReciprocalRankAt5());

        evaluator.setRelevanceThreshold(3);
        var thresholded = evaluator.evaluateQuery(List.of(b, a), List.of(high, duplicate, low), null);
        assertEquals(0.5, thresholded.getAnswerReciprocalRankAt5());
        assertEquals(1.0 / discount, thresholded.getAnswerNdcgAt5(), 1e-9);
        var legacy = evaluator.evaluateQuery(List.of(a), List.of(new RelevantChunkDefinition("src/p/A.java", "A", 3)), null);
        assertNull(legacy.getAnswerHitRateAt5());
        assertNull(legacy.getAnswerReciprocalRankAt5());
        assertNull(legacy.getAnswerNdcgAt5());
        assertFalse(new ObjectMapper().valueToTree(legacy).has("answerHitRateAt5"));

        QueryBenchmarkResultDTO legacyResult = successfulResult(legacy);
        QueryBenchmarkResultDTO answerResult = successfulResult(thresholded);
        BenchmarkSummaryDTO summary = evaluator.aggregateSummary(List.of(legacyResult, answerResult), 0, 0);
        assertEquals(1.0, summary.getAnswerHitRateAt5());
        assertEquals(0.5, summary.getAnswerMrrAt5());
        assertEquals(0.6309, summary.getAnswerNdcgAt5(), 1e-4);
        assertNull(evaluator.aggregateSummary(List.of(legacyResult), 0, 0).getAnswerMrrAt5());
    }

    private static QueryBenchmarkResultDTO successfulResult(QueryQualityMetricsDTO metrics) {
        QueryBenchmarkResultDTO result = new QueryBenchmarkResultDTO();
        result.setStatus("SUCCESS");
        result.setHasGroundTruth(true);
        result.setQualityMetrics(metrics);
        return result;
    }

    @Test
    void completePathSuccessRequiresConsecutiveEndpointIdentityAcrossTripletsAndStructuredPaths() {
        BenchmarkQueryDefinition query = new BenchmarkQueryDefinition();
        query.setRelevantChunks(List.of(v2("src/Foo.java", "p.Foo", "Foo", "CLASS", null, "DECLARATION")));
        query.setExpectedEdges(List.of(
                new ExpectedEdgeDefinition("Foo.run", "CALLS", "step"),
                new ExpectedEdgeDefinition("step", "CALLS", "Bar.end")));

        Document doc = declaration("src/Foo.java", "p.Foo", "Foo", "CLASS");

        // Independent triplet matching would pass suffix check ("step" matches both Alpha.step and Beta.step),
        // but the chain is disconnected because Alpha.step != Beta.step.
        var disconnectedTriplets = evaluator.scoreEvidence(query, List.of(doc),
                List.of("p.Foo.run -[CALLS]-> p.Alpha.step", "p.Beta.step -[CALLS]-> p.Bar.end"));
        assertFalse(disconnectedTriplets.completePathSuccess());

        // Same canonical endpoint (Alpha.step == Alpha.step) connects the chain cleanly.
        var connectedTriplets = evaluator.scoreEvidence(query, List.of(doc),
                List.of("p.Foo.run -[CALLS]-> p.Alpha.step", "p.Alpha.step -[CALLS]-> p.Bar.end"));
        assertTrue(connectedTriplets.completePathSuccess());

        // Structured GraphPathSteps with identical human labels but distinct targetNodeId vs sourceNodeId must fail.
        var s1 = new com.shravan.astra.model.graph.GraphPathStep(
                "e1", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.9,
                "nFoo", "nB1", "Foo.run", "Helper.step");
        var s2MismatchNode = new com.shravan.astra.model.graph.GraphPathStep(
                "e2", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.9,
                "nB2", "nBar", "Helper.step", "Bar.end");
        var disconnectedGraphDoc = new Document("class Foo {}", Map.of(
                "filePath", "src/Foo.java", "chunkId", "p.Foo::CLASS", "className", "Foo",
                "elementName", "Foo", "type", "CLASS", "summarized", true,
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(
                        com.shravan.astra.model.graph.GraphPath.of("nFoo", "EXPLICIT", 1.0, "g1",
                                List.of(s1, s2MismatchNode), 0.9, 0.85))));
        assertFalse(evaluator.scoreEvidence(query, List.of(disconnectedGraphDoc), null).completePathSuccess());

        // INCOMING traversal stores steps from target back to caller; matching consecutive targetNodeId -> sourceNodeId still succeeds.
        var s2SameNode = new com.shravan.astra.model.graph.GraphPathStep(
                "e3", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "INCOMING", "DIRECT", 1, 0.9,
                "nB1", "nBar", "Helper.step", "Bar.end");
        var incomingOrderDoc = new Document("class Foo {}", Map.of(
                "filePath", "src/Foo.java", "chunkId", "p.Foo::CLASS", "className", "Foo",
                "elementName", "Foo", "type", "CLASS", "summarized", true,
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(
                        com.shravan.astra.model.graph.GraphPath.of("nBar", "EXPLICIT", 1.0, "g1",
                                List.of(s2SameNode, s1), 0.9, 0.85))));
        assertTrue(evaluator.scoreEvidence(query, List.of(incomingOrderDoc), null).completePathSuccess());
    }

    @Test
    void legacyEdgeMetricsStillUseExpectedEdgeDefinitions() {
        Document doc = createDocument("src/Outer.java", "Outer", "work");
        var expected = List.of(new ExpectedEdgeDefinition("Outer.work", "CALLS", "Helper.run"));
        var metrics = evaluator.evaluateSuppliedAndEdges(List.of(doc),
                List.of("p.Outer.work -[CALLS]-> p.Helper.run", "p.Outer.work -[CALLS]-> p.Helper.other"),
                List.of(new RelevantChunkDefinition("src/Outer.java", "work", 3)), expected);
        assertEquals(0.5, metrics.edgePrecision());
        assertEquals(1.0, metrics.edgeRecall());
        assertEquals(1.0, metrics.suppliedAllEvidenceHit());
    }

    private static Document declaration(String path, String owner, String symbol, String type) {
        return new Document(type.toLowerCase(Locale.ROOT) + " " + symbol + " {}", Map.of(
                "filePath", path, "chunkId", owner + "::" + type, "className", symbol,
                "elementName", symbol, "type", type, "summarized", true));
    }

    private static RelevantChunkDefinition v2(String path, String owner, String symbol, String type,
                                              String signature, String evidenceForm) {
        RelevantChunkDefinition gt = new RelevantChunkDefinition(path, symbol, 3);
        gt.setOwner(owner);
        gt.setChunkType(type);
        gt.setSignature(signature);
        gt.setEvidenceForm(evidenceForm);
        gt.setRole(EvidenceRole.ANSWER);
        return gt;
    }

    private Document createDocument(String filePath, String className, String elementName) {
        Map<String, Object> meta = new HashMap<>();
        meta.put("filePath", filePath);
        meta.put("className", className);
        meta.put("elementName", elementName);
        meta.put("methodName", elementName);
        meta.put("type", "METHOD");
        meta.put("chunkId", filePath + ":" + elementName);
        return new Document("stub content for " + elementName, meta);
    }

    @Test
    void renderedTripletsOverrideMetadataForAnySupplySize() {
        var docs = List.of(new Document("first", Map.of(RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("a"))),
                new Document("second", Map.of(RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("b"))));
        assertEquals(List.of("a"), RetrievalEvaluator.extractPredictedTriplets(docs, List.of("a")));
        assertEquals(List.of(), RetrievalEvaluator.extractPredictedTriplets(docs, List.of()));
        assertEquals(List.of("a", "b"), RetrievalEvaluator.extractPredictedTriplets(docs, null));
        assertEquals(List.of("b"), RetrievalEvaluator.extractPredictedTriplets(List.of(), List.of("b")));
    }

    @Test
    void evaluateSuppliedAndEdgesMatchesScoreEvidenceForAlternativeExpectedEdgePaths() {
        Document doc = createDocument("src/Outer.java", "Outer", "work");
        RelevantChunkDefinition gt = new RelevantChunkDefinition("src/Outer.java", "work", 3);
        List<ExpectedEdgeDefinition> nonMatchingPrimary = List.of(
                new ExpectedEdgeDefinition("Outer.work", "CALLS", "PrimaryHelper.run"));
        List<List<ExpectedEdgeDefinition>> alternatives = List.of(List.of(
                new ExpectedEdgeDefinition("Outer.work", "CALLS", "AltHelper.stepOne"),
                new ExpectedEdgeDefinition("AltHelper.stepOne", "CALLS", "AltHelper.stepTwo")));
        List<String> matchingAltTriplets = List.of(
                "p.Outer.work -[CALLS]-> p.AltHelper.stepOne",
                "p.AltHelper.stepOne -[CALLS]-> p.AltHelper.stepTwo");

        var query = new BenchmarkQueryDefinition(
                "Q-alt", "How does Outer.work run?", "Relationship", "repo", "RELATIONSHIP",
                List.of(gt), null, List.of());
        query.setExpectedEdges(nonMatchingPrimary);
        query.setAlternativeExpectedEdgePaths(alternatives);

        var supplied = evaluator.evaluateSuppliedAndEdges(
                List.of(doc), matchingAltTriplets, List.of(gt), nonMatchingPrimary, alternatives);
        var evidence = evaluator.scoreEvidence(query, List.of(doc), matchingAltTriplets);
        assertEquals(1.0, supplied.edgeRecall(), 1e-9);
        assertEquals(1.0, supplied.edgePrecision(), 1e-9);
        assertEquals(evidence.edgeRecall(), supplied.edgeRecall(), 1e-9);
        assertEquals(evidence.edgePrecision(), supplied.edgePrecision(), 1e-9);

        // Also match when primary expectedEdges is empty and only alternativeExpectedEdgePaths is set
        query.setExpectedEdges(List.of());
        var suppliedOnlyAlt = evaluator.evaluateSuppliedAndEdges(
                List.of(doc), matchingAltTriplets, List.of(gt), List.of(), alternatives);
        var evidenceOnlyAlt = evaluator.scoreEvidence(query, List.of(doc), matchingAltTriplets);
        assertEquals(1.0, suppliedOnlyAlt.edgeRecall(), 1e-9);
        assertEquals(1.0, suppliedOnlyAlt.edgePrecision(), 1e-9);
        assertEquals(evidenceOnlyAlt.edgeRecall(), suppliedOnlyAlt.edgeRecall(), 1e-9);
        assertEquals(evidenceOnlyAlt.edgePrecision(), suppliedOnlyAlt.edgePrecision(), 1e-9);

        // Non-matching triplets produce 0.0 identically when neither primary nor alternative matches
        List<String> unmatchedTriplets = List.of("p.Outer.work -[CALLS]-> p.Unrelated.noop");
        query.setExpectedEdges(nonMatchingPrimary);
        var suppliedMiss = evaluator.evaluateSuppliedAndEdges(
                List.of(doc), unmatchedTriplets, List.of(gt), nonMatchingPrimary, alternatives);
        var evidenceMiss = evaluator.scoreEvidence(query, List.of(doc), unmatchedTriplets);
        assertEquals(0.0, suppliedMiss.edgeRecall(), 1e-9);
        assertEquals(0.0, suppliedMiss.edgePrecision(), 1e-9);
        assertEquals(evidenceMiss.edgeRecall(), suppliedMiss.edgeRecall(), 1e-9);
        assertEquals(evidenceMiss.edgePrecision(), suppliedMiss.edgePrecision(), 1e-9);
    }

    @Test
    void nullEntryInPrimaryExpectedEdgesPreservesLegacyPrecisionAndRecall() {
        Document doc = createDocument("src/Outer.java", "Outer", "work");
        ExpectedEdgeDefinition validEdge = new ExpectedEdgeDefinition("Outer.work", "CALLS", "Helper.run");
        List<ExpectedEdgeDefinition> primaryWithNull = Arrays.asList(validEdge, null);
        List<String> predicted = List.of("p.Outer.work -[CALLS]-> p.Helper.run");

        var supplied = evaluator.evaluateSuppliedAndEdges(
                List.of(doc), predicted, List.of(), primaryWithNull, null);
        assertEquals(1.0, supplied.edgePrecision(), 1e-9);
        assertEquals(0.5, supplied.edgeRecall(), 1e-9);

        var query = new BenchmarkQueryDefinition(
                "Q-null-edge", "How does Outer.work run?", "Relationship", "repo", "RELATIONSHIP",
                List.of(), null, List.of());
        query.setExpectedEdges(primaryWithNull);
        var evidence = evaluator.scoreEvidence(query, List.of(doc), predicted);
        assertEquals(1.0, evidence.edgePrecision(), 1e-9);
        assertEquals(0.5, evidence.edgeRecall(), 1e-9);
    }

    @Test
    void completePathSuccessBridgesFragmentsByScopedGroupWithoutCrossFileBleed() {
        BenchmarkQueryDefinition query = new BenchmarkQueryDefinition();
        query.setRelevantChunks(List.of(v2("mod-a/src/Worker.java", "p.Worker", "work", "METHOD", "work()", "BODY")));
        query.setExpectedEdges(List.of(
                new ExpectedEdgeDefinition("Caller.go", "CALLS", "Worker.work"),
                new ExpectedEdgeDefinition("Worker.work", "INTERFACE_DISPATCH", "ImplA.handle")));

        String scopedGroup = "repo|gen|mod-a/src/Worker.java|p.Worker|work()|p.Worker::METHOD::work()";
        var step0 = new com.shravan.astra.model.graph.GraphPathStep(
                "e1", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.95,
                "root-caller", "frag-int-0", "Caller.go", "Worker.work#fragment0",
                "p.Caller.go()", "p.Worker.work()", null, null, scopedGroup);
        var step1SameFile = new com.shravan.astra.model.graph.GraphPathStep(
                "e2", com.shravan.astra.model.graph.GraphEdgeKind.INTERFACE_DISPATCH, "OUTGOING", "FAN_OUT", 2, 0.85,
                "frag-int-1", "impl-a", "Worker.work#fragment1", "ImplA.handle",
                "p.Worker.work()", "p.ImplA.handle()", null, scopedGroup, null);
        Document docBridged = new Document("void work() {}", Map.of(
                "filePath", "mod-a/src/Worker.java", "chunkId", "p.Worker::CLASS::METHOD::work()",
                "className", "Worker", "elementName", "work", "type", "METHOD", "identityKey", "work()",
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(
                        com.shravan.astra.model.graph.GraphPath.of("root-caller", "EXPLICIT", 1.0, "gen",
                                List.of(step0, step1SameFile), 0.8, 0.85))));
        // Use non-fragment labels so triplet pattern matches ExpectedEdgeDefinition symbols cleanly
        var step0Clean = new com.shravan.astra.model.graph.GraphPathStep(
                "e1", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.95,
                "root-caller", "frag-int-0", "Caller.go", "Worker.work",
                "p.Caller.go()", "p.Worker.work()", null, null, scopedGroup);
        var step1Clean = new com.shravan.astra.model.graph.GraphPathStep(
                "e2", com.shravan.astra.model.graph.GraphEdgeKind.INTERFACE_DISPATCH, "OUTGOING", "FAN_OUT", 2, 0.85,
                "frag-int-1", "impl-a", "Worker.work", "ImplA.handle",
                "p.Worker.work()", "p.ImplA.handle()", null, scopedGroup, null);
        Document bridged = docBridged.mutate().metadata(Map.of(
                "filePath", "mod-a/src/Worker.java", "chunkId", "p.Worker::CLASS::METHOD::work()",
                "className", "Worker", "elementName", "work", "type", "METHOD", "identityKey", "work()",
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(
                        com.shravan.astra.model.graph.GraphPath.of("root-caller", "EXPLICIT", 1.0, "gen",
                                List.of(step0Clean, step1Clean), 0.8, 0.85)))).build();
        assertTrue(evaluator.scoreEvidence(query, List.of(bridged), null).completePathSuccess(),
                "Distinct fragment endpoints sharing the same scoped fragment group must form a complete path");

        // Cross-file fragment group mismatch must NOT connect distinct fragment node IDs
        String otherFileGroup = "repo|gen|mod-b/src/Worker.java|p.Worker|work()|p.Worker::METHOD::work()";
        var step1CrossFile = new com.shravan.astra.model.graph.GraphPathStep(
                "e3", com.shravan.astra.model.graph.GraphEdgeKind.INTERFACE_DISPATCH, "OUTGOING", "FAN_OUT", 2, 0.85,
                "frag-int-1", "impl-a", "Worker.work", "ImplA.handle",
                "p.Worker.work()", "p.ImplA.handle()", null, otherFileGroup, null);
        Document crossFile = bridged.mutate().metadata(Map.of(
                "filePath", "mod-a/src/Worker.java", "chunkId", "p.Worker::CLASS::METHOD::work()",
                "className", "Worker", "elementName", "work", "type", "METHOD", "identityKey", "work()",
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(
                        com.shravan.astra.model.graph.GraphPath.of("root-caller", "EXPLICIT", 1.0, "gen",
                                List.of(step0Clean, step1CrossFile), 0.8, 0.85)))).build();
        assertFalse(evaluator.scoreEvidence(query, List.of(crossFile), null).completePathSuccess(),
                "Distinct fragment groups across different files must remain disconnected");
    }
}
