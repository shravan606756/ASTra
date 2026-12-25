package com.shravan.jcode_intelligence.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.dto.request.BenchmarkRequest;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.dto.response.BenchmarkResponse;
import com.shravan.jcode_intelligence.dto.response.QueryBenchmarkResultDTO;
import com.shravan.jcode_intelligence.exception.BenchmarkConflictException;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkSuite;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.shravan.jcode_intelligence.model.benchmark.RelevantChunkDefinition;
import com.shravan.jcode_intelligence.service.RetrievalBenchmark.BenchmarkResult;
import com.shravan.jcode_intelligence.service.impl.RetrievalServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RetrievalBenchmarkTest {

    private BenchmarkDatasetProvider datasetProvider;
    private RetrievalEvaluator evaluator;
    private QueryIntentClassifier intentClassifier;

    @BeforeEach
    void setUp() {
        datasetProvider = new BenchmarkDatasetProvider(new ObjectMapper());
        datasetProvider.init();
        evaluator = new RetrievalEvaluator();
        intentClassifier = new QueryIntentClassifier();
    }

    @Test
    @DisplayName("Executes full benchmark suite from external dataset and returns typed response")
    void testRunBenchmarkWithExternalDataset() {
        Document matchDoc = new Document("stub LexicalPreservingPrinter content", Map.of(
                "filePath", "com/github/javaparser/printer/lexicalpreservation/LexicalPreservingPrinter.java",
                "className", "LexicalPreservingPrinter",
                "elementName", "LexicalPreservingPrinter",
                "type", "CLASS"
        ));

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of(matchDoc)),
                intentClassifier,
                datasetProvider,
                evaluator
        );

        BenchmarkRequest request = new BenchmarkRequest("javaparser", "javaparser-graph-rag", 5, "DENSE_ONLY", false);
        BenchmarkResponse response = benchmark.runBenchmark(request);

        assertNotNull(response);
        assertEquals("javaparser", response.getRepositoryId());
        assertEquals("javaparser-graph-rag", response.getSuiteName());
        assertEquals(5, response.getTopK());
        assertEquals(30, response.getResults().size(), "Should evaluate all 30 queries in default suite");

        assertNotNull(response.getSummary());
        assertEquals(30, response.getSummary().getTotalQueries());
        assertEquals(30, response.getSummary().getSuccessfulQueries());
        assertEquals(0, response.getSummary().getFailedQueries());
        assertTrue(response.getSummary().getHitRateAt5() >= 0.0);
        assertTrue(response.getSummary().getAvgTotalLatencyMs() >= 0.0);
    }

    @Test
    @DisplayName("Query failure is isolated: failing query does not crash benchmark suite")
    void testSimulatedQueryFailureDoesNotAbortSuite() {
        // Create a custom 3-query suite
        BenchmarkSuite testSuite = new BenchmarkSuite(
                "fault-tolerance-suite", "Testing resilience", "1.0", "test-repo",
                List.of(
                        new BenchmarkQueryDefinition("Q1", "Query 1", "Class identification", "test-repo", "CLASS", List.of(), "a1", List.of()),
                        new BenchmarkQueryDefinition("Q2", "Query 2 FAILS", "Method implementation", "test-repo", "METHOD", List.of(), "a2", List.of()),
                        new BenchmarkQueryDefinition("Q3", "Query 3", "Exception handling", "test-repo", "CLASS", List.of(), "a3", List.of())
                )
        );
        datasetProvider.registerSuite(testSuite);

        // Retrieval service that throws on query containing "FAILS"
        RetrievalServiceImpl faultInjectingService = new RetrievalServiceImpl(null, null, null, null, null) {
            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) {
                if (query.contains("FAILS")) {
                    throw new RuntimeException("Simulated Vector DB Connection Timeout");
                }
                return List.of(new Document("ok", Map.of("type", "CLASS")));
            }

            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) {
                return retrieve(query, topK, repositoryId, mode, null);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                faultInjectingService,
                intentClassifier,
                datasetProvider,
                evaluator
        );

        BenchmarkRequest request = new BenchmarkRequest("test-repo", "fault-tolerance-suite", 5, "DENSE_ONLY", false);
        BenchmarkResponse response = benchmark.runBenchmark(request);

        assertNotNull(response);
        assertEquals(3, response.getResults().size());

        // Query 1: SUCCESS
        assertEquals("SUCCESS", response.getResults().get(0).getStatus());
        assertNull(response.getResults().get(0).getErrorMessage());

        // Query 2: FAILED with error message preserved
        assertEquals("FAILED", response.getResults().get(1).getStatus());
        assertNotNull(response.getResults().get(1).getErrorMessage());
        assertTrue(response.getResults().get(1).getErrorMessage().contains("Simulated Vector DB Connection Timeout"));

        // Query 3: SUCCESS (suite continued execution!)
        assertEquals("SUCCESS", response.getResults().get(2).getStatus());

        // Summary counts
        assertEquals(2, response.getSummary().getSuccessfulQueries());
        assertEquals(1, response.getSummary().getFailedQueries());
        assertEquals(1, response.getSummary().getFailureCount());
        assertEquals(1, response.getSummary().getTimeoutCount(), "Query failure containing timeout should increment timeoutCount");
        assertEquals("DENSE", response.getEffectiveStrategy());
        assertEquals(1, response.getFailedQueryCount());
    }

    @Test
    @DisplayName("Concurrency guard rejects simultaneous benchmark runs with BenchmarkConflictException")
    void testConcurrencyGuardRejectsOverlappingRuns() throws Exception {
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch blockLatch = new CountDownLatch(1);

        BenchmarkSuite singleQuerySuite = new BenchmarkSuite(
                "concurrency-suite", "Testing concurrency", "1.0", "test-repo",
                List.of(new BenchmarkQueryDefinition("Q1", "Slow query", "Class identification", "test-repo", "CLASS", List.of(), "ans", List.of()))
        );
        datasetProvider.registerSuite(singleQuerySuite);

        RetrievalServiceImpl slowService = new RetrievalServiceImpl(null, null, null, null, null) {
            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) {
                try {
                    startLatch.countDown();
                    blockLatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
                return List.of();
            }

            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) {
                return retrieve(query, topK, repositoryId, mode, null);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(slowService, intentClassifier, datasetProvider, evaluator);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> firstRun = executor.submit(() -> {
                benchmark.runBenchmark(new BenchmarkRequest("test-repo", "concurrency-suite", 5, "DENSE_ONLY", false));
            });

            // Wait until first run is inside execution
            assertTrue(startLatch.await(3, TimeUnit.SECONDS));

            // Second run while first is active should throw BenchmarkConflictException
            assertThrows(BenchmarkConflictException.class, () -> {
                benchmark.runBenchmark(new BenchmarkRequest("test-repo", "concurrency-suite", 5, "DENSE_ONLY", false));
            });

            blockLatch.countDown(); // unblock first run
            firstRun.get(3, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Validates repository existence when RepositoryManagementService is present")
    void testRepositoryValidationRejectsUnindexedRepo() {
        RepositoryManagementService mockRepoService = new RepositoryManagementService() {
            @Override public List<String> listRepositories() { return List.of("repo-alpha", "repo-beta"); }
            @Override public boolean removeRepository(String repositoryId) { return false; }
            @Override public void saveRepositoryStats(String repositoryId, com.shravan.jcode_intelligence.model.IndexingStatistics stats) {}
            @Override public com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO getRepositoryStats(String repositoryId) { return null; }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of()),
                intentClassifier,
                datasetProvider,
                evaluator,
                mockRepoService,
                new ObjectMapper(),
                "target/benchmark-runs/"
        );

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                benchmark.runBenchmark(new BenchmarkRequest("unindexed-repo-999")));

        assertTrue(ex.getMessage().contains("Repository 'unindexed-repo-999' is not indexed"));
    }

    @Test
    @DisplayName("Legacy runBenchmark(repositoryId) adapter functions cleanly")
    void testLegacyAdapterMethod() {
        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of(new Document("test", Map.of("type", "CLASS", "elementName", "TestElement")))),
                intentClassifier,
                datasetProvider,
                evaluator
        );

        List<BenchmarkResult> results = benchmark.runBenchmark("javaparser");
        assertNotNull(results);
        assertEquals(30, results.size());
        for (BenchmarkResult res : results) {
            assertNotNull(res.query());
            assertNotNull(res.classifiedIntent());
            assertTrue(res.latencyMs() >= 0);
        }
    }

    @Test
    @DisplayName("Custom questions without ground truth report operational metrics and omit IR quality metrics")
    void testCustomQuestionsWithoutGroundTruth() {
        Document doc1 = new Document("chunk 1", Map.of("filePath", "src/Parser.java", "elementName", "Parser", "type", "CLASS", "chunkId", "c1"));
        Document doc2 = new Document("chunk 2", Map.of("filePath", "src/Lexer.java", "elementName", "Lexer", "type", "CLASS", "chunkId", "c2"));

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of(doc1, doc2)),
                intentClassifier,
                datasetProvider,
                evaluator
        );

        BenchmarkRequest request = new BenchmarkRequest("javaparser", List.of(
                "Where is the main parser entry point?",
                "How does the application handle syntax errors?"
        ));

        BenchmarkResponse response = benchmark.runBenchmark(request);

        assertNotNull(response);
        assertEquals("CUSTOM_QUESTIONS", response.getMode());
        assertEquals("javaparser", response.getRepositoryName());
        assertEquals(2, response.getResults().size());

        // Per-query verification
        for (QueryBenchmarkResultDTO qr : response.getResults()) {
            assertEquals("SUCCESS", qr.getStatus());
            assertFalse(qr.isHasGroundTruth(), "Custom question without GT must have hasGroundTruth = false");
            assertNull(qr.getQualityMetrics(), "Quality metrics must be null when GT is absent");
            assertNotNull(qr.getOperationalMetrics());
            assertEquals(2, qr.getRetrievedChunks().size());
            assertNull(qr.getRetrievedChunks().get(0).getRelevant(), "Chunk relevance must be null when GT absent");
            assertNull(qr.getRetrievedChunks().get(0).getRelevanceGrade(), "Relevance grade must be null when GT absent");
        }

        // Summary verification
        assertNotNull(response.getSummary());
        assertFalse(response.getSummary().isHasGroundTruth());
        assertNull(response.getSummary().getHitRateAt5());
        assertNull(response.getSummary().getRecallAt5());
        assertNull(response.getSummary().getPrecisionAt5());
        assertNull(response.getSummary().getMrr());
        assertNull(response.getSummary().getNdcgAt5());
        assertEquals(2, response.getSummary().getTotalQueries());
        assertEquals(2, response.getSummary().getSuccessfulQueries());
        assertEquals(0, response.getSummary().getFailedQueries());
        assertEquals(2.0, response.getSummary().getAvgRetrievedChunks());
    }

    @Test
    @DisplayName("Custom questions with ground truth calculate IR quality metrics")
    void testCustomQuestionsWithGroundTruth() {
        Document doc = new Document("chunk 1", Map.of("filePath", "src/Parser.java", "elementName", "parse", "type", "METHOD", "chunkId", "c1"));

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of(doc)),
                intentClassifier,
                datasetProvider,
                evaluator
        );

        BenchmarkRequest request = new BenchmarkRequest("javaparser");
        request.setCustomQuestions(List.of(
                new com.shravan.jcode_intelligence.dto.request.CustomBenchmarkQuestionDTO(
                        "custom-1",
                        "Where is the parser method?",
                        "Method",
                        "METHOD",
                        List.of(new RelevantChunkDefinition("src/Parser.java", "parse", 3)),
                        "Reference answer"
                )
        ));

        BenchmarkResponse response = benchmark.runBenchmark(request);

        assertNotNull(response);
        assertEquals("CUSTOM_QUESTIONS", response.getMode());
        assertEquals(1, response.getResults().size());

        QueryBenchmarkResultDTO qr = response.getResults().get(0);
        assertTrue(qr.isHasGroundTruth());
        assertNotNull(qr.getQualityMetrics());
        assertEquals(1.0, qr.getQualityMetrics().getHitRateAt5());
        assertEquals(1.0, qr.getQualityMetrics().getRecallAt5());

        assertNotNull(response.getSummary());
        assertTrue(response.getSummary().isHasGroundTruth());
        assertEquals(1.0, response.getSummary().getHitRateAt5());
        assertEquals(1.0, response.getSummary().getMrr());
    }

    @Test
    @DisplayName("Repository resolution handles case-insensitivity and ambiguous names")
    void testRepositoryResolutionCaseInsensitiveAndAmbiguous() {
        RepositoryManagementService mockRepoService = new RepositoryManagementService() {
            @Override public List<String> listRepositories() { return List.of("javaparser", "spring-boot", "spring-framework"); }
            @Override public boolean removeRepository(String repositoryId) { return false; }
            @Override public void saveRepositoryStats(String repositoryId, com.shravan.jcode_intelligence.model.IndexingStatistics stats) {}
            @Override public com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO getRepositoryStats(String repositoryId) { return null; }
        };

        AtomicInteger retrieveCalledWith = new AtomicInteger(0);
        RetrievalServiceImpl recordingService = new RetrievalServiceImpl(null, null, null, null, null) {
            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) {
                if ("javaparser".equals(repositoryId)) {
                    retrieveCalledWith.incrementAndGet();
                }
                return List.of();
            }

            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) {
                return retrieve(query, topK, repositoryId, mode, null);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                recordingService, intentClassifier, datasetProvider, evaluator,
                mockRepoService, new ObjectMapper(), "target/benchmark-runs/"
        );

        // 1. Case-insensitive match ("JavaParser" -> "javaparser")
        BenchmarkRequest requestCase = new BenchmarkRequest("JavaParser", List.of("Where is parser?"));
        BenchmarkResponse response = benchmark.runBenchmark(requestCase);
        assertEquals("javaparser", response.getRepositoryName());
        assertEquals(1, retrieveCalledWith.get());

        // 2. Ambiguous match ("spring" matches spring-boot and spring-framework)
        BenchmarkRequest requestAmbiguous = new BenchmarkRequest("spring", List.of("Where is Spring?"));
        IllegalArgumentException exAmbiguous = assertThrows(IllegalArgumentException.class, () ->
                benchmark.runBenchmark(requestAmbiguous));
        assertTrue(exAmbiguous.getMessage().contains("Ambiguous repository name 'spring'"));

        // 3. Unindexed repo
        BenchmarkRequest requestMissing = new BenchmarkRequest("unknown-repo", List.of("Where is unknown?"));
        IllegalArgumentException exMissing = assertThrows(IllegalArgumentException.class, () ->
                benchmark.runBenchmark(requestMissing));
        assertTrue(exMissing.getMessage().contains("Repository 'unknown-repo' is not indexed"));
    }

    @Test
    @DisplayName("Empty repository list rejects requested repository as unindexed")
    void testEmptyRepositoryListRejectsRepo() {
        RepositoryManagementService emptyRepoService = new RepositoryManagementService() {
            @Override public List<String> listRepositories() { return Collections.emptyList(); }
            @Override public boolean removeRepository(String repositoryId) { return false; }
            @Override public void saveRepositoryStats(String repositoryId, com.shravan.jcode_intelligence.model.IndexingStatistics stats) {}
            @Override public com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO getRepositoryStats(String repositoryId) { return null; }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of()),
                intentClassifier,
                datasetProvider,
                evaluator,
                emptyRepoService
        );

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                benchmark.runBenchmark(new BenchmarkRequest("any-repo")));
        assertTrue(ex.getMessage().contains("Repository 'any-repo' is not indexed"));
    }

    @Test
    @DisplayName("Asynchronous execution flag is rejected until non-blocking mode is implemented")
    void testAsyncExecutionRejected() {
        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of()),
                intentClassifier,
                datasetProvider,
                evaluator
        );

        BenchmarkRequest request = new BenchmarkRequest("javaparser");
        request.setAsync(true);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                benchmark.runBenchmark(request));
        assertTrue(ex.getMessage().contains("Asynchronous benchmark execution is not yet supported"));
    }

    @Test
    @DisplayName("Unsupported retrievalConfiguration is rejected with clear error")
    void testUnsupportedRetrievalConfigurationRejected() {
        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of()),
                intentClassifier,
                datasetProvider,
                evaluator
        );

        BenchmarkRequest request = new BenchmarkRequest("javaparser");
        request.setRetrievalConfiguration("NON_EXISTENT_MODE");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                benchmark.runBenchmark(request));
        assertTrue(ex.getMessage().contains("Unsupported retrievalConfiguration"));
    }

    @Test
    @DisplayName("Strategy overrides map DENSE_ONLY, SPARSE_ONLY, HYBRID_RRF to ChatMode.AUTO with matching strategy")
    void testStrategyOverridesMapping() {
        List<RetrievalStrategy> capturedStrategies = new ArrayList<>();
        List<ChatMode> capturedModes = new ArrayList<>();

        RetrievalServiceImpl recordingService = new RetrievalServiceImpl(null, null, null, null, null) {
            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) {
                capturedModes.add(mode);
                capturedStrategies.add(strategy);
                return List.of(new Document("test", Map.of("type", "CLASS")));
            }

            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) {
                return retrieve(query, topK, repositoryId, mode, null);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(recordingService, intentClassifier, datasetProvider, evaluator);

        // 1. DENSE_ONLY
        BenchmarkRequest denseReq = new BenchmarkRequest("test-repo", List.of("Where is class?"));
        denseReq.setRetrievalConfiguration("DENSE_ONLY");
        BenchmarkResponse denseResp = benchmark.runBenchmark(denseReq);
        assertEquals("DENSE", denseResp.getEffectiveStrategy());
        assertEquals(RetrievalStrategy.DENSE, capturedStrategies.get(0));
        assertEquals(ChatMode.AUTO, capturedModes.get(0));

        // 2. SPARSE_ONLY
        BenchmarkRequest sparseReq = new BenchmarkRequest("test-repo", List.of("Where is class?"));
        sparseReq.setRetrievalConfiguration("SPARSE_ONLY");
        BenchmarkResponse sparseResp = benchmark.runBenchmark(sparseReq);
        assertEquals("SPARSE", sparseResp.getEffectiveStrategy());
        assertEquals(RetrievalStrategy.SPARSE, capturedStrategies.get(1));
        assertEquals(ChatMode.AUTO, capturedModes.get(1));

        // 3. HYBRID_RRF
        BenchmarkRequest hybridReq = new BenchmarkRequest("test-repo", List.of("Where is class?"));
        hybridReq.setRetrievalConfiguration("HYBRID_RRF");
        BenchmarkResponse hybridResp = benchmark.runBenchmark(hybridReq);
        assertEquals("HYBRID", hybridResp.getEffectiveStrategy());
        assertEquals(RetrievalStrategy.HYBRID, capturedStrategies.get(2));
        assertEquals(ChatMode.AUTO, capturedModes.get(2));

        // 4. AUTO (uses default, passes null strategyOverride to retrieve so default is resolved)
        BenchmarkRequest autoReq = new BenchmarkRequest("test-repo", List.of("Where is class?"));
        autoReq.setRetrievalConfiguration("AUTO");
        BenchmarkResponse autoResp = benchmark.runBenchmark(autoReq);
        assertEquals("DENSE", autoResp.getEffectiveStrategy());
        assertEquals(ChatMode.AUTO, capturedModes.get(3));

        // 5. Explicit ChatMode (e.g. EXPLAIN_CLASS)
        BenchmarkRequest explicitReq = new BenchmarkRequest("test-repo", List.of("Where is class?"));
        explicitReq.setRetrievalConfiguration("EXPLAIN_CLASS");
        BenchmarkResponse explicitResp = benchmark.runBenchmark(explicitReq);
        assertEquals("DENSE", explicitResp.getEffectiveStrategy());
        assertEquals(ChatMode.EXPLAIN_CLASS, capturedModes.get(4));
    }

    @Test
    @DisplayName("Benchmark execution handles topK=50 with fewer retrieved chunks safely")
    void testRunBenchmarkWithTopK50AndFewerRetrievedChunks() {
        // Return only 2 documents when topK=50
        Document doc1 = new Document("chunk 1", Map.of(
                "filePath", "com/github/javaparser/ast/visitor/GenericVisitorWithDefaultsPrintVisitor.java",
                "className", "GenericVisitorWithDefaultsPrintVisitor",
                "elementName", "visit",
                "type", "METHOD"
        ));
        Document doc2 = new Document("chunk 2", Map.of(
                "filePath", "com/github/javaparser/JavaParser.java",
                "className", "JavaParser",
                "elementName", "parse",
                "type", "METHOD"
        ));

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                new FixedDocumentsRetrievalService(List.of(doc1, doc2)),
                intentClassifier,
                datasetProvider,
                evaluator
        );

        BenchmarkRequest request = new BenchmarkRequest("javaparser", "javaparser-graph-rag", 50, "HYBRID_RRF", false);
        BenchmarkResponse response = benchmark.runBenchmark(request);

        assertNotNull(response);
        assertEquals(50, response.getTopK());
        assertEquals(30, response.getResults().size());
        for (QueryBenchmarkResultDTO qr : response.getResults()) {
            assertEquals("SUCCESS", qr.getStatus());
            assertNotNull(qr.getRetrievedChunks());
            // Since retrieval returned 2 docs, retrievedChunks should be 2 <= topK
            assertEquals(2, qr.getRetrievedChunks().size());
        }
    }

    @Test
    void benchmarkRetrievalCapsCandidatesBeforeRerankingAndPreservesNormalDefaults() {
        RetrievalStrategySelector selector = org.mockito.Mockito.mock(RetrievalStrategySelector.class);
        RetrievalReranker reranker = org.mockito.Mockito.mock(RetrievalReranker.class);
        org.mockito.Mockito.when(reranker.name()).thenReturn("heuristic");
        List<Document> candidates = java.util.stream.IntStream.range(0, 6)
                .mapToObj(i -> new Document("candidate-" + i, Map.of("type", "CLASS"))).toList();
        org.mockito.Mockito.when(selector.retrieve("find class", QueryIntent.CLASS, "test", RetrievalStrategy.DENSE))
                .thenReturn(candidates);
        org.mockito.Mockito.when(reranker.rerank(org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.nullable(String.class), org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(invocation -> {
                    List<Document> input = invocation.getArgument(0);
                    int output = invocation.getArgument(5);
                    return input.subList(0, Math.min(output, input.size()));
                });
        org.mockito.Mockito.when(reranker.rerank(org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.any(com.shravan.jcode_intelligence.model.StructuralQueryPlan.class),
                        org.mockito.ArgumentMatchers.nullable(String.class), org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(invocation -> {
                    List<Document> input = invocation.getArgument(0);
                    int output = invocation.getArgument(4);
                    return input.subList(0, Math.min(output, input.size()));
                });
        RetrievalServiceImpl service = new RetrievalServiceImpl(intentClassifier, selector, reranker,
                new SymbolExtractor(), new com.shravan.jcode_intelligence.config.IntentRetrievalConfig(), new RetrievalConfig());
        var benchmark = service.retrieveWithDiagnostics("find class", 4, 2, "test", ChatMode.EXPLAIN_CLASS,
                RetrievalStrategy.DENSE, "heuristic");
        assertEquals(4, benchmark.rawDocuments().size());
        assertEquals(4, benchmark.rerankedPrefix());
        assertEquals(2, benchmark.documents().size());
        org.mockito.Mockito.verify(selector).setRequestedTopKOverride(4);
        var normal = service.retrieveWithDiagnostics("find class", 2, "test", ChatMode.EXPLAIN_CLASS,
                RetrievalStrategy.DENSE, "heuristic");
        assertEquals(6, normal.rawDocuments().size());
        assertEquals(2, normal.documents().size());
        org.mockito.Mockito.verify(selector).setRequestedTopKOverride(2);
    }

    @Test
    @DisplayName("Benchmark graphEnabled request flag overrides RetrievalConfig cleanly per run and restores prior state")
    void testGraphEnabledOverrideScopedPerBenchmarkRun() {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);

        List<Boolean> observedGraphFlags = new ArrayList<>();
        RetrievalServiceImpl capturingService = new RetrievalServiceImpl(null, null, null, null, null, rc, null) {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int candidateInputCap, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategyName) {
                observedGraphFlags.add(rc.isGraphEnabled());
                return new RetrievalDiagnostics(List.of(), List.of(), Map.of(), QueryIntent.UNKNOWN,
                        RetrievalStrategy.HYBRID, "heuristic", 1L, 0L, 0L);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                capturingService, intentClassifier, datasetProvider, evaluator,
                null, null, "target/benchmark-runs/", rc);

        BenchmarkRequest nonGraphReq = new BenchmarkRequest("javaparser", List.of("How does parser work?"));
        nonGraphReq.setRetrievalConfiguration("HYBRID_RRF");
        nonGraphReq.setGraphEnabled(false);

        BenchmarkResponse nonGraphResp = benchmark.runBenchmark(nonGraphReq);
        assertEquals(Boolean.FALSE, nonGraphResp.getGraphEnabled());
        assertEquals(List.of(false), observedGraphFlags);
        assertTrue(rc.isGraphEnabled(), "Global RetrievalConfig.graphEnabled must remain unaffected after benchmark");

        observedGraphFlags.clear();
        BenchmarkRequest withGraphReq = new BenchmarkRequest("javaparser", List.of("How does parser work?"));
        withGraphReq.setRetrievalConfiguration("HYBRID_RRF");
        withGraphReq.setGraphEnabled(true);

        BenchmarkResponse withGraphResp = benchmark.runBenchmark(withGraphReq);
        assertEquals(Boolean.TRUE, withGraphResp.getGraphEnabled());
        assertEquals(List.of(true), observedGraphFlags);
    }

    @Test
    @DisplayName("Benchmark distinguishes unavailable fallback, graph not run, and coherent zero hits in response and saved history")
    void testGraphOutcomeReportedSeparatelyFromConfigEnabled(@org.junit.jupiter.api.io.TempDir java.nio.file.Path historyTempDir) throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);

        RetrievalServiceImpl outcomeService = new RetrievalServiceImpl(null, null, null, null, null, rc, null) {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int candidateInputCap, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategyName) {
                if (query.contains("fallback")) {
                    return new RetrievalDiagnostics(List.of(), List.of(), Map.of(), QueryIntent.METHOD,
                            RetrievalStrategy.HYBRID, "heuristic", 1L, 0L, 0L,
                            "heuristic", null, 0, 0, "NOT_INDEXED", "No active graph generation");
                }
                if (query.contains("notrun")) {
                    return new RetrievalDiagnostics(List.of(), List.of(), Map.of(), QueryIntent.METHOD,
                            RetrievalStrategy.HYBRID, "heuristic", 1L, 0L, 0L,
                            "heuristic", null, 0, 0, null, null);
                }
                // Coherent traversal with 0 graph hits
                return new RetrievalDiagnostics(List.of(), List.of(), Map.of(), QueryIntent.METHOD,
                        RetrievalStrategy.HYBRID, "heuristic", 1L, 0L, 0L,
                        "heuristic", null, 0, 0, "COHERENT", null);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                outcomeService, intentClassifier, datasetProvider, evaluator,
                null, null, historyTempDir.toString(), rc);

        BenchmarkRequest fallbackReq = new BenchmarkRequest("javaparser", List.of("fallback query"));
        fallbackReq.setRetrievalConfiguration("HYBRID_RRF");
        fallbackReq.setGraphEnabled(true);
        BenchmarkResponse fallbackResp = benchmark.runBenchmark(fallbackReq);
        assertEquals(Boolean.TRUE, fallbackResp.getGraphEnabled());
        assertEquals("NOT_INDEXED", fallbackResp.getGraphStatus());
        assertEquals("No active graph generation", fallbackResp.getGraphFallbackReason());
        assertEquals(1, fallbackResp.getSummary().getGraphFallbackCount());
        assertEquals("NOT_INDEXED", fallbackResp.getResults().get(0).getGraphStatus());
        assertEquals("No active graph generation", fallbackResp.getResults().get(0).getGraphFallbackReason());

        BenchmarkRequest notRunReq = new BenchmarkRequest("javaparser", List.of("notrun query"));
        notRunReq.setRetrievalConfiguration("HYBRID_RRF");
        notRunReq.setGraphEnabled(true);
        BenchmarkResponse notRunResp = benchmark.runBenchmark(notRunReq);
        assertEquals("NOT_RUN", notRunResp.getGraphStatus());
        assertEquals("NOT_RUN", notRunResp.getResults().get(0).getGraphStatus());
        assertEquals(1, notRunResp.getSummary().getGraphFallbackCount());

        BenchmarkRequest coherentZeroReq = new BenchmarkRequest("javaparser", List.of("coherent zero hits"));
        coherentZeroReq.setRetrievalConfiguration("HYBRID_RRF");
        coherentZeroReq.setGraphEnabled(true);
        BenchmarkResponse coherentZeroResp = benchmark.runBenchmark(coherentZeroReq);
        assertEquals("COHERENT_NO_HITS", coherentZeroResp.getGraphStatus());
        assertNull(coherentZeroResp.getGraphFallbackReason());
        assertEquals(0, coherentZeroResp.getSummary().getGraphFallbackCount());
        assertEquals("COHERENT", coherentZeroResp.getResults().get(0).getGraphStatus());
        assertEquals(0, coherentZeroResp.getResults().get(0).getGraphCandidateCount());

        // Verify persisted JSON history retained graphStatus and graphFallbackReason
        List<java.nio.file.Path> savedFiles;
        try (var stream = java.nio.file.Files.list(historyTempDir)) {
            savedFiles = stream.filter(p -> p.getFileName().toString().endsWith(".json")).toList();
        }
        assertEquals(3, savedFiles.size());
        String allJson = savedFiles.stream().map(p -> {
            try { return java.nio.file.Files.readString(p); } catch (Exception e) { throw new RuntimeException(e); }
        }).collect(java.util.stream.Collectors.joining("\n"));
        assertTrue(allJson.contains("NOT_INDEXED"));
        assertTrue(allJson.contains("No active graph generation"));
        assertTrue(allJson.contains("NOT_RUN"));
        assertTrue(allJson.contains("COHERENT_NO_HITS"));
    }

    @Test
    @DisplayName("Intent-gated graph skipping emits SKIPPED_BY_INTENT on CLASS/METHOD/SEARCH without incrementing graphFallbackCount")
    void testIntentGatedGraphSkippingDoesNotCountAsFallback(@org.junit.jupiter.api.io.TempDir java.nio.file.Path historyTempDir) throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);
        rc.setSparseEnabled(true);

        com.shravan.jcode_intelligence.config.IntentRetrievalConfig ic = new com.shravan.jcode_intelligence.config.IntentRetrievalConfig();
        String repoId = "repo-intent-gate";

        org.springframework.ai.vectorstore.VectorStore vs = org.mockito.Mockito.mock(org.springframework.ai.vectorstore.VectorStore.class);
        Document doc = new Document("doc-1", "public class Foo { void bar() {} }",
                Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "C1", "filePath", "src/Foo.java"));
        org.mockito.Mockito.when(vs.similaritySearch(org.mockito.ArgumentMatchers.any(org.springframework.ai.vectorstore.SearchRequest.class)))
                .thenReturn(List.of(doc));

        org.springframework.jdbc.core.JdbcTemplate jt = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.mockito.Mockito.when(jt.query(org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(Object[].class),
                        org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Object>>any()))
                .thenReturn(List.of());

        com.shravan.jcode_intelligence.graph.CodeGraphService mockGraph =
                org.mockito.Mockito.mock(com.shravan.jcode_intelligence.graph.CodeGraphService.class);
        org.mockito.Mockito.when(mockGraph.expandConnectedNodes(
                        org.mockito.ArgumentMatchers.eq(repoId),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.shravan.jcode_intelligence.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.jcode_intelligence.graph.GraphCoherenceResult.coherent("g1", "g1"),
                        List.of(), List.of()));

        RetrievalStrategySelector realSelector = new RetrievalStrategySelector(
                vs, jt, new SymbolExtractor(), ic, new ArchitectureContextBuilder(jt),
                new com.fasterxml.jackson.databind.ObjectMapper(), Runnable::run, null,
                new com.shravan.jcode_intelligence.sparse.fusion.ReciprocalRankFusion(rc),
                rc, null, null, null, mockGraph);

        RetrievalServiceImpl realService = new RetrievalServiceImpl(
                intentClassifier, realSelector, new RetrievalReranker(ic),
                new SymbolExtractor(), ic, rc, List.of(new RetrievalReranker(ic)));

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                realService, intentClassifier, datasetProvider, evaluator,
                null, null, historyTempDir.toString(), rc);

        // 1. Single-entity queries ONLY (CLASS, METHOD, SEARCH) -> SKIPPED_BY_INTENT, 0 expandConnectedNodes, 0 fallbacks
        BenchmarkRequest singleReq = new BenchmarkRequest(repoId, List.of(
                "Explain Foo class",
                "What does bar method do",
                "find references to baz"));
        singleReq.setRetrievalConfiguration("HYBRID_RRF");
        singleReq.setGraphEnabled(true);

        BenchmarkResponse singleResp = benchmark.runBenchmark(singleReq);
        assertEquals(0, singleResp.getSummary().getGraphFallbackCount(),
                "Intent-gated skipping on CLASS/METHOD/SEARCH must not increment graphFallbackCount");
        assertEquals("SKIPPED_BY_INTENT", singleResp.getGraphStatus());
        assertNull(singleResp.getGraphFallbackReason());
        assertTrue(singleResp.getResults().stream()
                .allMatch(r -> "SKIPPED_BY_INTENT".equals(r.getGraphStatus())));
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never()).expandConnectedNodes(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        // 2. Mixed suite: CLASS/METHOD (SKIPPED_BY_INTENT) + WORKFLOW (COHERENT) -> 1 graph invocation, 0 fallbacks
        BenchmarkRequest mixedReq = new BenchmarkRequest(repoId, List.of(
                "Explain Foo class",
                "How does the checkout workflow execute end to end"));
        mixedReq.setRetrievalConfiguration("HYBRID_RRF");
        mixedReq.setGraphEnabled(true);

        BenchmarkResponse mixedResp = benchmark.runBenchmark(mixedReq);
        assertEquals(0, mixedResp.getSummary().getGraphFallbackCount(),
                "Mixed single-entity skipped + coherent workflow must report 0 fallbacks");
        assertEquals("COHERENT_NO_HITS", mixedResp.getGraphStatus());
        assertNull(mixedResp.getGraphFallbackReason());
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(1)).expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        // 3. Mixed suite with pure definition CLASS (SKIPPED_BY_INTENT) + selective behavioral CLASS/METHOD (COHERENT) -> 0 fallbacks
        org.mockito.Mockito.clearInvocations(mockGraph);
        BenchmarkRequest selectiveMixedReq = new BenchmarkRequest(repoId, List.of(
                "Explain Foo class",
                "Where is ParseProblemException defined and when is it thrown?",
                "How does MethodCallExpr compute its argument types?"));
        selectiveMixedReq.setRetrievalConfiguration("HYBRID_RRF");
        selectiveMixedReq.setGraphEnabled(true);

        BenchmarkResponse selectiveMixedResp = benchmark.runBenchmark(selectiveMixedReq);
        assertEquals(0, selectiveMixedResp.getSummary().getGraphFallbackCount(),
                "Mixed SKIPPED_BY_INTENT + selective COHERENT CLASS/METHOD suite must report 0 fallbacks");
        assertEquals("COHERENT_NO_HITS", selectiveMixedResp.getGraphStatus());
        assertEquals("SKIPPED_BY_INTENT", selectiveMixedResp.getResults().get(0).getGraphStatus());
        assertEquals("COHERENT", selectiveMixedResp.getResults().get(1).getGraphStatus());
        assertEquals("COHERENT", selectiveMixedResp.getResults().get(2).getGraphStatus());
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(2)).expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("Benchmark --no-graph isolates call-sites and graph warming and restores overrides even on error while keeping on-graph untouched")
    void testBenchmarkNoGraphCallSiteOverrideAndCleanup(@org.junit.jupiter.api.io.TempDir java.nio.file.Path historyTempDir) {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);
        rc.setCallSitesEnabled(true);

        com.shravan.jcode_intelligence.graph.CodeGraphService mockGraph =
                org.mockito.Mockito.mock(com.shravan.jcode_intelligence.graph.CodeGraphService.class);
        org.mockito.Mockito.when(mockGraph.warmActiveGenerationAsync(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));

        List<Boolean> observedCallSites = new ArrayList<>();
        List<Boolean> observedGraph = new ArrayList<>();
        RetrievalServiceImpl capturingService = new RetrievalServiceImpl(null, null, null, null, null, rc) {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int candidateInputCap, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                observedCallSites.add(rc.isCallSitesEnabled());
                observedGraph.add(rc.isGraphEnabled());
                return new RetrievalDiagnostics(List.of(), List.of(), Map.of(),
                        QueryIntent.RELATIONSHIP, strategy, "heuristic", 1L, 1L, 0L);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                capturingService, intentClassifier, datasetProvider, evaluator,
                null, null, historyTempDir.toString(), rc, null, false, mockGraph);

        // 1. --no-graph across DENSE_ONLY, SPARSE_ONLY, HYBRID_RRF sets both overrides to false, skips warming, and cleans up
        for (String cfg : List.of("DENSE_ONLY", "SPARSE_ONLY", "HYBRID_RRF")) {
            BenchmarkRequest req = new BenchmarkRequest("iso-repo", List.of("Who calls Foo?"));
            req.setRetrievalConfiguration(cfg);
            req.setGraphEnabled(Boolean.FALSE);
            benchmark.runBenchmark(req);
            assertNull(rc.getGraphEnabledOverride(), "graphEnabledOverride must be cleared after " + cfg);
            assertNull(rc.getCallSitesEnabledOverride(), "callSitesEnabledOverride must be cleared after " + cfg);
        }
        assertEquals(List.of(false, false, false), observedCallSites);
        assertEquals(List.of(false, false, false), observedGraph);
        org.mockito.Mockito.verifyNoInteractions(mockGraph);

        // 2. Overrides are restored even if suite loading throws mid-try
        BenchmarkRequest badSuiteReq = new BenchmarkRequest("iso-repo", "nonexistent-suite-xyz", 5, "HYBRID_RRF", false);
        badSuiteReq.setGraphEnabled(Boolean.FALSE);
        assertThrows(IllegalArgumentException.class, () -> benchmark.runBenchmark(badSuiteReq));
        assertNull(rc.getGraphEnabledOverride());
        assertNull(rc.getCallSitesEnabledOverride());

        // 3. on-graph (default graphEnabled=true, HYBRID_RRF without --no-graph) preserves pre-change call-site & warming behavior
        observedCallSites.clear();
        observedGraph.clear();
        BenchmarkRequest onGraphHybridReq = new BenchmarkRequest("iso-repo", List.of("Who calls Foo?"));
        onGraphHybridReq.setRetrievalConfiguration("HYBRID_RRF");
        benchmark.runBenchmark(onGraphHybridReq);
        assertEquals(List.of(true), observedCallSites);
        assertEquals(List.of(true), observedGraph);
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(1)).warmActiveGenerationAsync("iso-repo");
        assertNull(rc.getCallSitesEnabledOverride());
        assertNull(rc.getGraphEnabledOverride());

        // 4. DENSE_ONLY and SPARSE_ONLY resolve effectiveGraphEnabled=false even when graphEnabled is omitted
        org.mockito.Mockito.clearInvocations(mockGraph);
        observedCallSites.clear();
        observedGraph.clear();
        com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore absentStateStore =
                org.mockito.Mockito.mock(com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore.class);
        org.mockito.Mockito.when(absentStateStore.getEffectiveStatus(org.mockito.ArgumentMatchers.eq("iso-repo"), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.ABSENT);
        RetrievalBenchmark unenrichedCheckBenchmark = new RetrievalBenchmark(
                capturingService, intentClassifier, datasetProvider, evaluator,
                null, null, historyTempDir.toString(), rc, null, false, mockGraph, absentStateStore, null);

        for (String singleCfg : List.of("DENSE_ONLY", "SPARSE_ONLY")) {
            BenchmarkRequest singleReq = new BenchmarkRequest("iso-repo", List.of("Who calls Foo?"));
            singleReq.setRetrievalConfiguration(singleCfg);
            BenchmarkResponse resp = unenrichedCheckBenchmark.runBenchmark(singleReq);
            assertEquals(Boolean.FALSE, resp.getGraphEnabled(), singleCfg + " must resolve graphEnabled=false when omitted");
            assertNull(rc.getGraphEnabledOverride(), "graphEnabledOverride must be restored after " + singleCfg);
            assertNull(rc.getCallSitesEnabledOverride(), "callSitesEnabledOverride must be restored after " + singleCfg);
        }
        assertEquals(List.of(false, false), observedCallSites);
        assertEquals(List.of(false, false), observedGraph);
        org.mockito.Mockito.verifyNoInteractions(mockGraph);

        // Graph-enabled HYBRID_RRF still fails fast on unenriched repository
        BenchmarkRequest hybridUnenrichedReq = new BenchmarkRequest("iso-repo", List.of("Who calls Foo?"));
        hybridUnenrichedReq.setRetrievalConfiguration("HYBRID_RRF");
        assertThrows(IllegalStateException.class, () -> unenrichedCheckBenchmark.runBenchmark(hybridUnenrichedReq));
        assertNull(rc.getGraphEnabledOverride());
        assertNull(rc.getCallSitesEnabledOverride());
    }

    @Test
    @DisplayName("Annotated topK=5 run passes exact depth 5 without floor inflation and evaluates strictly at cutoff 5")
    void testAnnotatedTopK5HasNoOutputFloorAndEvaluatesAtDepth5(@org.junit.jupiter.api.io.TempDir java.nio.file.Path historyTempDir) {
        BenchmarkSuite annotatedSuite = new BenchmarkSuite(
                "depth5-suite", "Annotated depth 5 suite", "1.0.0", "depth-repo",
                List.of(new BenchmarkQueryDefinition(
                        "Q1", "How does targetMethod work?", "Method implementation", "depth-repo", "METHOD",
                        List.of(new RelevantChunkDefinition("src/Target.java", "targetMethod", 1, 5, 3)),
                        "Answer", List.of("src/Target.java"))));
        datasetProvider.registerSuite(annotatedSuite);

        List<Document> eightDocs = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            eightDocs.add(new Document("filler-" + i, "void f" + i + "() {}", Map.of(
                    "filePath", "src/Filler" + i + ".java",
                    "className", "Filler" + i,
                    "elementName", "f" + i,
                    "type", "METHOD")));
        }
        eightDocs.add(new Document("target-6", "void targetMethod() {}", Map.of(
                "filePath", "src/Target.java",
                "className", "Target",
                "elementName", "targetMethod",
                "type", "METHOD",
                "startLine", 1,
                "endLine", 5)));
        eightDocs.add(new Document("filler-7", "void f7() {}", Map.of("filePath", "src/Filler7.java", "type", "METHOD")));
        eightDocs.add(new Document("filler-8", "void f8() {}", Map.of("filePath", "src/Filler8.java", "type", "METHOD")));

        List<Integer> capturedOutputTopKs = new ArrayList<>();
        List<Integer> capturedCandidateCaps = new ArrayList<>();
        RetrievalConfig rc = new RetrievalConfig();
        RetrievalServiceImpl capturingService = new RetrievalServiceImpl(null, null, null, null, null, rc) {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int candidateInputCap, int topK,
                                                                String repositoryId, ChatMode mode,
                                                                RetrievalStrategy strategy, String rerankingStrategy) {
                capturedCandidateCaps.add(candidateInputCap);
                capturedOutputTopKs.add(topK);
                // Return all 8 docs to verify runner also strictly truncates/evaluates at requested topK=5
                return new RetrievalDiagnostics(eightDocs, eightDocs, Map.of("vector", 8),
                        QueryIntent.METHOD, strategy, "heuristic", 1L, 1L, 0L);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                capturingService, intentClassifier, datasetProvider, evaluator,
                null, null, historyTempDir.toString(), rc);

        BenchmarkRequest request = new BenchmarkRequest("depth-repo", "depth5-suite", 5, "DENSE_ONLY", false);
        BenchmarkResponse response = benchmark.runBenchmark(request);

        assertEquals(List.of(5), capturedOutputTopKs, "Expected exact topK=5 without 20/25 minimum floor");
        assertEquals(List.of(rc.getMaxCandidateDepth()), capturedCandidateCaps);
        QueryBenchmarkResultDTO q1Result = response.getResults().get(0);
        assertEquals("SUCCESS", q1Result.getStatus());
        assertEquals(5, q1Result.getRetrievedChunks().size());
        assertEquals(0.0, q1Result.getQualityMetrics().getContextRecall(), 1e-9);
        assertEquals(0.0, q1Result.getQualityMetrics().getReciprocalRank(), 1e-9);
        assertEquals(0.0, q1Result.getQualityMetrics().getCutoffMetrics().get(10).hitRate(), 1e-9);
        assertEquals(0.0, q1Result.getQualityMetrics().getCutoffMetrics().get(10).recall(), 1e-9);
    }

    @Test
    @DisplayName("Malformed null relevantChunks entry in custom question records FAILED query safely and lets remaining queries run")
    void testNullRelevantChunkInCustomQuestionRecordsFailureWithoutAbortingSuite(@org.junit.jupiter.api.io.TempDir java.nio.file.Path historyTempDir) {
        RetrievalServiceImpl stubService = new RetrievalServiceImpl(null, null, null, null, null) {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int candidateInputCap, int topK,
                                                                String repositoryId, ChatMode mode,
                                                                RetrievalStrategy strategy, String rerankingStrategy) {
                Document doc = new Document("doc-ok", "class Ok { void run() {} }", Map.of(
                        "filePath", "src/Ok.java",
                        "className", "Ok",
                        "elementName", "run",
                        "type", "METHOD",
                        "startLine", 1,
                        "endLine", 5));
                return new RetrievalDiagnostics(List.of(doc), List.of(doc), Map.of("vector", 1),
                        QueryIntent.METHOD, strategy, "heuristic", 1L, 1L, 0L);
            }
        };

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                stubService, intentClassifier, datasetProvider, evaluator,
                null, null, historyTempDir.toString());

        com.shravan.jcode_intelligence.dto.request.CustomBenchmarkQuestionDTO malformedOnlyNull =
                new com.shravan.jcode_intelligence.dto.request.CustomBenchmarkQuestionDTO();
        malformedOnlyNull.setQueryId("custom-null-1");
        malformedOnlyNull.setQuery("How does broken custom GT run?");
        malformedOnlyNull.setRelevantChunks(Collections.singletonList(null));

        com.shravan.jcode_intelligence.dto.request.CustomBenchmarkQuestionDTO malformedMixed =
                new com.shravan.jcode_intelligence.dto.request.CustomBenchmarkQuestionDTO();
        malformedMixed.setQueryId("custom-null-2");
        malformedMixed.setQuery("How does mixed custom GT run?");
        RelevantChunkDefinition validGt = new RelevantChunkDefinition("src/Ok.java", "run", 1, 5, 3);
        malformedMixed.setRelevantChunks(Arrays.asList(null, validGt));

        com.shravan.jcode_intelligence.dto.request.CustomBenchmarkQuestionDTO validCustom =
                new com.shravan.jcode_intelligence.dto.request.CustomBenchmarkQuestionDTO();
        validCustom.setQueryId("custom-ok-3");
        validCustom.setQuery("How does Ok.run work?");
        validCustom.setRelevantChunks(List.of(validGt));

        BenchmarkRequest req = new BenchmarkRequest("custom-repo");
        req.setRetrievalConfiguration("DENSE_ONLY");
        req.setTopK(5);
        req.setCustomQuestions(List.of(malformedOnlyNull, malformedMixed, validCustom));

        BenchmarkResponse resp = benchmark.runBenchmark(req);
        assertEquals(3, resp.getResults().size());

        QueryBenchmarkResultDTO r1 = resp.getResults().get(0);
        assertEquals("FAILED", r1.getStatus());
        assertFalse(r1.isHasGroundTruth());
        assertNull(r1.getQualityMetrics());

        QueryBenchmarkResultDTO r2 = resp.getResults().get(1);
        assertEquals("FAILED", r2.getStatus());
        assertTrue(r2.isHasGroundTruth());
        assertNotNull(r2.getQualityMetrics());
        assertEquals(0.0, r2.getQualityMetrics().getContextRecall(), 1e-9);
        assertEquals(List.of(validGt), r2.getUnmatchedGroundTruths());

        QueryBenchmarkResultDTO r3 = resp.getResults().get(2);
        assertEquals("SUCCESS", r3.getStatus());
        assertEquals(1.0, r3.getQualityMetrics().getContextRecall(), 1e-9);

        assertEquals(2, resp.getSummary().getFailedQueries());
        assertEquals(1, resp.getSummary().getSuccessfulQueries());
    }

    @Test
    @DisplayName("Scopes heuristicRankingMode ThreadLocal override per benchmark run and restores prior state in finally")
    void testHeuristicRankingModeOverrideScopedAndRestored() {
        RetrievalConfig cfg = new RetrievalConfig();
        cfg.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.LEGACY);
        cfg.setGraphEnabled(false);

        List<RetrievalConfig.HeuristicRankingMode> observedModes = new ArrayList<>();
        RetrievalServiceImpl capturingService = new RetrievalServiceImpl(null, null, null, null, null) {
            @Override
            public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) {
                observedModes.add(cfg.resolveHeuristicRankingMode());
                return List.of();
            }
        };

        BenchmarkSuite tinySuite = new BenchmarkSuite(
                "ranking-toggle-suite", "Toggle", "1.0", "repo-toggle",
                List.of(new BenchmarkQueryDefinition("Q1", "How does Foo.bar work?", "Class", "repo-toggle", "METHOD", List.of(), "", List.of()))
        );
        datasetProvider.registerSuite(tinySuite);

        RetrievalBenchmark benchmark = new RetrievalBenchmark(
                capturingService, intentClassifier, datasetProvider, evaluator,
                null, new ObjectMapper(), "target/benchmark-runs/", cfg);

        BenchmarkRequest structuredReq = new BenchmarkRequest("repo-toggle", "ranking-toggle-suite", 5, "DENSE_ONLY", false);
        structuredReq.setHeuristicRankingMode("STRUCTURED");
        var response = benchmark.runBenchmark(structuredReq);
        assertEquals("STRUCTURED", response.getSummary().getHeuristicRankingMode());
        assertEquals("STRUCTURED", new ObjectMapper().valueToTree(response.getSummary()).get("heuristicRankingMode").asText());

        assertEquals(List.of(RetrievalConfig.HeuristicRankingMode.STRUCTURED), observedModes);
        assertEquals(RetrievalConfig.HeuristicRankingMode.LEGACY, cfg.resolveHeuristicRankingMode(),
                "ThreadLocal heuristicRankingMode override must clear cleanly after runBenchmark");

        BenchmarkRequest invalidReq = new BenchmarkRequest("repo-toggle", "ranking-toggle-suite", 5, "DENSE_ONLY", false);
        invalidReq.setHeuristicRankingMode("UNKNOWN_MODE");
        assertThrows(IllegalArgumentException.class, () -> benchmark.runBenchmark(invalidReq));
        assertNull(cfg.getHeuristicRankingModeOverride());
    }

    // ── Stub Retrieval Service ────────────────────────────────

    private static class FixedDocumentsRetrievalService extends RetrievalServiceImpl {
        private final List<Document> documents;

        FixedDocumentsRetrievalService(List<Document> documents) {
            super(null, null, null, null, null);
            this.documents = documents;
        }

        @Override
        public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) {
            return documents;
        }

        @Override
        public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) {
            return documents;
        }
    }
}
