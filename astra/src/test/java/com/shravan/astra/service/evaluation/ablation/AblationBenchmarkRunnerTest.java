package com.shravan.astra.service.evaluation.ablation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.llm.LLMClient;
import com.shravan.astra.llm.LLMResponse;
import com.shravan.astra.llm.PromptBuilder;
import com.shravan.astra.llm.PromptRouter;
import com.shravan.astra.llm.PromptTemplateLoader;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.astra.model.benchmark.BenchmarkSuite;
import com.shravan.astra.model.benchmark.ExpectedEdgeDefinition;
import com.shravan.astra.model.benchmark.RelevantChunkDefinition;
import com.shravan.astra.service.RetrievalService;
import com.shravan.astra.service.architecture.ArchitectureAnalyzer;
import com.shravan.astra.service.architecture.ArchitectureContextBuilder;
import com.shravan.astra.service.evaluation.RetrievalEvaluator;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import com.shravan.astra.dto.response.AblationReport.*;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO;
import com.shravan.astra.service.evaluation.citation.CitationMetricsCalculator;
import com.shravan.astra.service.evaluation.citation.CitationParser;
import com.shravan.astra.service.evaluation.citation.CitationValidator;
import com.shravan.astra.service.evaluation.generation.GenerationBenchmarkRunner;
import com.shravan.astra.service.evaluation.generation.GenerationEvaluator;
import com.shravan.astra.service.evaluation.generation.LlmRetryHelper;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.document.Document;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic CI test suite validating the controlled {@code A2}..{@code A10} evaluation harness,
 * invariant enforcement, post-trim span fraction, shown-span signature-only evidence rules,
 * edge precision/recall, revision-aware citation/faithfulness judging, pinned metadata, and
 * failure/fallback tracking without live LLM inference.
 */
class AblationBenchmarkRunnerTest {

    @TempDir
    Path tempDir;

    private static Document doc(String id, String file, String cls, String elem, int start, int end,
                                String code, Map<String, Object> extra) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("repositoryId", "ablation-repo");
        meta.put("filePath", file);
        meta.put("className", cls);
        meta.put("elementName", elem);
        meta.put("methodName", elem);
        meta.put("type", cls.equals(elem) ? "CLASS" : "METHOD");
        meta.put("startLine", start);
        meta.put("endLine", end);
        meta.put("chunkId", id);
        if (extra != null) {
            meta.putAll(extra);
        }
        return new Document(id, code, meta);
    }

    private static PromptBuilder createPromptBuilder() {
        JdbcTemplate stubJdbc = new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                return requiredType == Integer.class ? (T) Integer.valueOf(1) : null;
            }

            @Override
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                return List.of();
            }
        };
        return new PromptBuilder(new PromptRouter(), new PromptTemplateLoader(new DefaultResourceLoader()),
                new ArchitectureContextBuilder(stubJdbc), new ArchitectureAnalyzer());
    }

    @Test
    @DisplayName("Runs A2..A10 under pinned invariants with Recall@5/10/20, MRR, nDCG@10, edge P/R, clean checkout citation/faithfulness, and fallbacks")
    void testA2ThroughA10StandardSuiteDeterministicOnCleanPinnedCheckout() throws Exception {
        // 1. Create clean pinned JGit checkout
        Path repoDir = tempDir.resolve("clean-checkout");
        Path pkg = repoDir.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path entryFile = pkg.resolve("Controller.java");
        Path serviceFile = pkg.resolve("PaymentService.java");
        Path implFile = pkg.resolve("CardProcessor.java");

        Files.writeString(entryFile, """
                package com.acme;
                public class Controller {
                    public void handle() {
                        new PaymentService().process();
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(serviceFile, """
                package com.acme;
                public class PaymentService {
                    public void process() {
                        new CardProcessor().charge();
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(implFile, """
                package com.acme;
                public class CardProcessor {
                    public void charge() {
                    }
                }
                """, StandardCharsets.UTF_8);

        String pinnedRevision;
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            git.add().addFilepattern(".").call();
            RevCommit commit = git.commit().setMessage("Pinned fixture").setAuthor("CI", "ci@test").call();
            pinnedRevision = commit.getId().getName();
        }

        // 2. Capture indexing metrics once for shared indexed content across all arms A2..A10
        AblationBenchmarkRunner.IndexingMeasurement idxMeasure = AblationBenchmarkRunner.measureIndexing(() -> {
            // deterministic lightweight indexing simulation
            int sum = 0;
            for (int i = 0; i < 100; i++) sum += i;
            assertTrue(sum > 0);
        });
        assertTrue(idxMeasure.peakHeapBytes() > 0);

        Document entryDoc = doc("doc-ctrl", "src/main/java/com/acme/Controller.java", "Controller", "handle",
                3, 5, "public void handle() { new PaymentService().process(); }", Map.of());
        Document serviceDoc = doc("doc-svc", "src/main/java/com/acme/PaymentService.java", "PaymentService", "process",
                3, 5, "public void process() { new CardProcessor().charge(); }",
                Map.of(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH),
                        RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("Controller.handle -[CALLS]-> PaymentService.process")));
        Document serviceDocPlain = doc("doc-svc", "src/main/java/com/acme/PaymentService.java", "PaymentService", "process",
                3, 5, "public void process() { new CardProcessor().charge(); }", Map.of());
        Document implDoc = doc("doc-impl", "src/main/java/com/acme/CardProcessor.java", "CardProcessor", "charge",
                3, 4, "public void charge() {}",
                Map.of(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH),
                        RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of(
                                "Controller.handle -[CALLS]-> PaymentService.process",
                                "PaymentService.process -[INTERFACE_DISPATCH]-> CardProcessor.charge")));
        List<Document> distractors = new ArrayList<>();
        for (int i = 0; i < 18; i++) {
            distractors.add(doc("noise-" + i, "src/main/java/com/acme/PaymentService.java", "PaymentService", "noop" + i,
                    1, 2, "void noop" + i + "() {}", Map.of()));
        }

        RetrievalConfig retrievalConfig = new RetrievalConfig();
        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        PromptBuilder promptBuilder = createPromptBuilder();

        // RetrievalService deterministic arm-aware mock returning consistent behavior per arm
        RetrievalService armAwareRetrieval = new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                if ("Q_FAIL".equals(query)) {
                    throw new RuntimeException("Simulated retrieval timeout");
                }
                List<Document> docs = new ArrayList<>();
                Map<String, Object> fallbackMeta = new LinkedHashMap<>(entryDoc.getMetadata());
                if (strategy == RetrievalStrategy.SPARSE) {
                    // Simulate dense degradation flag cleanly only when tested
                    docs.add(entryDoc);
                } else if (!retrievalConfig.isGraphEnabled()) {
                    docs.add(entryDoc);
                    docs.addAll(distractors.subList(0, 8));
                    docs.add(serviceDocPlain); // untagged copy pushed beyond rank 5 in non-graph arms
                } else {
                    docs.add(entryDoc);
                    docs.add(serviceDoc);
                    if (retrievalConfig.getGraphMaxTier() >= 2 && retrievalConfig.getGraphMaxHops() >= 2) {
                        docs.add(implDoc);
                    }
                    docs.addAll(distractors);
                }
                String graphStatus = retrievalConfig.isGraphEnabled()
                        ? (retrievalConfig.getGraphMaxTier() >= 3 ? "COHERENT" : "COHERENT")
                        : null;
                return new RetrievalDiagnostics(
                        docs.subList(0, Math.min(topK, docs.size())),
                        docs,
                        Map.of("vector", docs.size()),
                        QueryIntent.RELATIONSHIP,
                        strategy,
                        rerankingStrategy,
                        8L, 5L, 2L,
                        rerankingStrategy,
                        null, 512, Math.min(10, docs.size()),
                        graphStatus, null
                );
            }

            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
            @Override public List<Document> retrieve(String query) { return List.of(); }
        };

        // Deterministic offline LLMClient serving both generator & judge calls
        LLMClient deterministicLlm = new LLMClient(null) {
            @Override
            public LLMResponse generateWithUsage(String prompt, ChatOptions options) {
                if (prompt != null && prompt.contains("CLAIM VERIFICATION")) {
                    // Fallback match
                    return judgeResponse();
                }
                if (prompt != null && prompt.contains("INLINE CITATIONS TO VERIFY")) {
                    return judgeResponse();
                }
                return new LLMResponse(
                        "Controller handles request [cite: src/main/java/com/acme/Controller.java:3-5#handle].",
                        120, 30, 15L, "det-gen-model");
            }

            private LLMResponse judgeResponse() {
                return new LLMResponse("""
                        {
                          "claims": [
                            { "claim": "Controller invokes handle", "verdict": "SUPPORTED" }
                          ],
                          "relevancyRating": 5,
                          "correctnessRating": 5,
                          "citationVerdicts": [
                            { "citationIndex": 0, "verdict": "SUPPORTED", "rationale": "Exact span match" }
                          ]
                        }
                        """, 90, 25, 10L, "det-judge-model");
            }
        };

        PromptTemplateLoader tplLoader = new PromptTemplateLoader(new DefaultResourceLoader());
        GenerationBenchmarkRunner genRunner = new GenerationBenchmarkRunner(
                promptBuilder,
                deterministicLlm,
                new LlmRetryHelper(1, 0, 1.0, 0, 0),
                new CitationParser(),
                new CitationValidator(),
                new CitationMetricsCalculator(),
                new GenerationEvaluator(deterministicLlm, new LlmRetryHelper(1, 0, 1.0, 0, 0), tplLoader),
                10
        );

        BenchmarkQueryDefinition q1 = new BenchmarkQueryDefinition(
                "Q1", "How does Controller handle trigger CardProcessor charge?", "Workflow", "ablation-repo",
                "RELATIONSHIP",
                List.of(
                        new RelevantChunkDefinition("src/main/java/com/acme/Controller.java", "handle", 3, 5, 3),
                        new RelevantChunkDefinition("src/main/java/com/acme/PaymentService.java", "process", 3, 5, 3),
                        new RelevantChunkDefinition("src/main/java/com/acme/CardProcessor.java", "charge", 3, 4, 2)
                ),
                "Controller.handle invokes PaymentService.process and CardProcessor.charge.",
                List.of("src/main/java/com/acme/Controller.java")
        );
        q1.setExpectedEdges(List.of(
                new ExpectedEdgeDefinition("Controller.handle", "CALLS", "PaymentService.process"),
                new ExpectedEdgeDefinition("PaymentService.process", "INTERFACE_DISPATCH", "CardProcessor.charge")
        ));
        q1.setSourceRevision(pinnedRevision);

        BenchmarkQueryDefinition qFail = new BenchmarkQueryDefinition(
                "Q_FAIL", "Q_FAIL", "Negative", "ablation-repo",
                "RELATIONSHIP", List.of(), null, List.of());

        BenchmarkSuite suite = new BenchmarkSuite("ci-ablation", "Clean pinned checkout ablation", "1.0",
                "ablation-repo", List.of(q1, qFail));
        suite.setSourceRevision(pinnedRevision);

        ArmInvariantConfig invariants = new ArmInvariantConfig(
                "ablation-repo",
                "idx-sha256-fixed",
                "heuristic",
                12,
                5,      // shared prompt doc limit
                6000,   // shared prompt size
                500,    // shared reserve
                repoDir.toString(),
                pinnedRevision,
                "det-embed-768",
                "det-gen-model",
                new JudgeSettings("det-judge-model", 0.0, true, AblationArm.sha256Hex("generation-judge.st")),
                WarmColdState.COLD,
                idxMeasure.indexTimeMs(),
                idxMeasure.peakHeapBytes(),
                true
        );

        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                armAwareRetrieval, new RetrievalEvaluator(), promptBuilder,
                retrievalConfig, intentConfig, null, genRunner);

        AblationSuiteReport report = runner.runStandardSuite(suite, invariants);

        // Must run all 9 arms A2..A10
        assertEquals(9, report.armResults().size());
        Set<String> checksums = new HashSet<>();
        ArmEvaluationResult a4 = null;
        ArmEvaluationResult a9 = null;

        for (ArmEvaluationResult res : report.armResults()) {
            PinnedRunMetadata pin = res.pinnedMetadata();
            assertEquals("heuristic", pin.rerankingStrategy());
            assertEquals(12, pin.finalTopK());
            assertEquals(5, pin.maxContextDocuments());
            assertEquals(6000, pin.maxContextSize());
            assertEquals(500, pin.reservedResponseSize());
            assertEquals("idx-sha256-fixed", pin.indexedContentDigest());
            assertEquals(pinnedRevision, pin.sourceRevision());
            assertEquals("MATCHED", pin.revisionStatus(), "Clean pinned checkout must verify MATCHED");
            assertEquals(WarmColdState.COLD, pin.warmColdState());
            assertEquals("det-embed-768", pin.embeddingModel());
            assertEquals("det-gen-model", pin.generationModel());
            assertNotNull(pin.hardware());
            assertTrue(checksums.add(pin.policyChecksum()), "Each distinct arm policy must produce a unique SHA-256 checksum");

            ArmEvaluationMetrics m = res.metrics();
            assertNotNull(m.recallAt5());
            assertNotNull(m.recallAt10());
            assertNotNull(m.recallAt20());
            assertNotNull(m.mrr());
            assertNotNull(m.ndcgAt10());
            assertNotNull(m.suppliedSpanFraction());
            assertNotNull(m.allEvidenceHitRate());
            assertNotNull(m.contextPrecision());
            assertNotNull(m.edgePrecision());
            assertNotNull(m.edgeRecall());
            assertEquals(1.0, m.faithfulness(), 0.0001);
            assertEquals(1.0, m.citationPrecision(), 0.0001);
            assertEquals(1.0, m.citationRecall(), 0.0001);
            assertTrue(m.totalPromptTokens() > 0);
            assertTrue(res.failuresAndFallbacks().failedQueries() == 1, "Q_FAIL timeout failure must be recorded");
            assertEquals(1, res.failuresAndFallbacks().timeoutQueries());

            if (res.arm() == AblationArm.A4) a4 = res;
            if (res.arm() == AblationArm.A9) a9 = res;
        }

        assertNotNull(a4);
        assertNotNull(a9);
        assertTrue(a9.metrics().recallAt5() > a4.metrics().recallAt5(),
                "Graph arm A9 must exceed non-graph A4 on Recall@5");
        assertEquals(1.0, a9.metrics().suppliedSpanFraction(), 0.0001);
        assertEquals(1.0, a9.metrics().allEvidenceHitRate(), 0.0001);
        assertEquals(1.0, a9.metrics().edgeRecall(), 0.0001);
        assertEquals(1.0, a9.metrics().edgePrecision(), 0.0001);
        assertEquals(0.0, a4.metrics().edgeRecall(), 0.0001);

        String markdown = report.formatMarkdownTable();
        assertTrue(markdown.contains("| A2 |"));
        assertTrue(markdown.contains("| A10 |"));
    }

    @Test
    @DisplayName("Dirty git checkout withholds citation & faithfulness judging via revision-aware path")
    void testDirtyCheckoutWithholdsCitationAndFaithfulness() throws Exception {
        Path repoDir = tempDir.resolve("dirty-checkout");
        Path pkg = repoDir.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path f = pkg.resolve("Foo.java");
        Files.writeString(f, "package com.acme;\npublic class Foo {\n public void run() {}\n}\n", StandardCharsets.UTF_8);

        String rev;
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            git.add().addFilepattern(".").call();
            rev = git.commit().setMessage("init").setAuthor("CI", "ci@test").call().getId().getName();
        }
        // Dirty working tree after commit
        Files.writeString(f, "package com.acme;\npublic class Foo {\n public void run() { /* dirty */ }\n}\n", StandardCharsets.UTF_8);

        Document d = doc("d1", "src/main/java/com/acme/Foo.java", "Foo", "run", 2, 4, "public void run() {}", Map.of());
        RetrievalService fixedSvc = mockService(d, "COHERENT", null);
        LLMClient stubLlm = new LLMClient(null) {
            @Override
            public LLMResponse generateWithUsage(String prompt, ChatOptions options) {
                if (prompt.contains("INLINE CITATIONS TO VERIFY")) {
                    return new LLMResponse("{\"claims\":[{\"claim\":\"c\",\"verdict\":\"SUPPORTED\"}],\"relevancyRating\":5,\"correctnessRating\":5,\"citationVerdicts\":[]}", 10, 10, 5L, "j");
                }
                return new LLMResponse("Foo runs [cite: src/main/java/com/acme/Foo.java:2-4#run].", 10, 10, 5L, "g");
            }
        };

        PromptBuilder pb = createPromptBuilder();
        GenerationBenchmarkRunner genRunner = new GenerationBenchmarkRunner(
                pb, stubLlm, new LlmRetryHelper(1, 0, 1.0, 0, 0),
                new CitationParser(), new CitationValidator(), new CitationMetricsCalculator(),
                new GenerationEvaluator(stubLlm, new LlmRetryHelper(1, 0, 1.0, 0, 0),
                        new PromptTemplateLoader(new DefaultResourceLoader())),
                10);

        BenchmarkQueryDefinition q = new BenchmarkQueryDefinition(
                "Q1", "Explain Foo.run", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/Foo.java", "run", 2, 4, 3)),
                "Foo runs.", List.of("src/main/java/com/acme/Foo.java"));
        BenchmarkSuite suite = new BenchmarkSuite("dirty-check", "", "1.0", "ablation-repo", List.of(q));

        ArmInvariantConfig invariants = new ArmInvariantConfig(
                "ablation-repo", "idx-1", "heuristic", 5, 5, 4000, 200,
                repoDir.toString(), rev, "embed", "gen",
                new JudgeSettings("j", 0.0, true, "digest"),
                WarmColdState.WARM, 12L, 1024L, true);

        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                fixedSvc, new RetrievalEvaluator(), pb,
                new RetrievalConfig(), new IntentRetrievalConfig(), null, genRunner);

        AblationSuiteReport report = runner.runArms(suite, List.of(AblationArm.A9), invariants);
        ArmEvaluationResult res = report.armResults().get(0);

        assertEquals("DIRTY", res.pinnedMetadata().revisionStatus());
        assertEquals(WarmColdState.WARM, res.pinnedMetadata().warmColdState());
        assertNull(res.metrics().faithfulness(), "Faithfulness must not be reported when checkout is DIRTY");
        assertNull(res.metrics().citationPrecision(), "Citation precision must be null when checkout is DIRTY");
        assertNull(res.metrics().citationRecall(), "Citation recall must be null when checkout is DIRTY");
        assertEquals(1, res.failuresAndFallbacks().skippedCitations());

        var qr = res.queryResults().get(0);
        assertNull(qr.getCitationValidation().getCitationCorrectness(),
                "Per-query citationCorrectness must be withheld on DIRTY checkout");
        assertNull(qr.getCitationValidation().getExpectedSourceRecall(),
                "Per-query expectedSourceRecall must be withheld on DIRTY checkout");
        assertNull(qr.getGenerationResult().getFaithfulness(),
                "Per-query faithfulness must be withheld on DIRTY checkout");
        assertNull(qr.getGenerationResult().getCitationPrecision(),
                "Per-query citationPrecision must be withheld on DIRTY checkout");
    }

    @Test
    @DisplayName("Signature-only evidence is credited ONLY for shown spans and excludes omitted signatures or omitted docs")
    void testSignatureOnlyEvidenceOnlyCountsShownSpans() {
        RetrievalEvaluator evaluator = new RetrievalEvaluator();

        String shownClassText = """
                public class Service {
                    public void shownMethod(String arg);
                    // ... 2 additional method signatures omitted from class summary
                    // hiddenMethod() omitted
                }
                """;
        Document sigChunkShown = doc("sig-1", "src/main/java/com/acme/Service.java", "Service", "Service",
                1, 50, shownClassText, Map.of("signatureOnly", true));

        Document sigChunkDifferentSpan = doc("sig-2", "src/main/java/com/acme/Service.java", "Service", "other",
                60, 80, "public void outsideMethod();", Map.of("signatureOnly", true));

        RelevantChunkDefinition gtShown = new RelevantChunkDefinition("src/main/java/com/acme/Service.java", "shownMethod", 10, 20, 2);
        gtShown.setSignatureOnly(true);

        RelevantChunkDefinition gtOmittedComment = new RelevantChunkDefinition("src/main/java/com/acme/Service.java", "hiddenMethod", 30, 40, 2);
        gtOmittedComment.setSignatureOnly(true);

        RelevantChunkDefinition gtOutOfSpan = new RelevantChunkDefinition("src/main/java/com/acme/Service.java", "outsideMethod", 5, 15, 2);
        gtOutOfSpan.setSignatureOnly(true);

        assertTrue(evaluator.matchesShownSpanSignatureOnly(sigChunkShown, gtShown),
                "Shown signature inside overlapping span must be credited");
        assertFalse(evaluator.matchesShownSpanSignatureOnly(sigChunkShown, gtOmittedComment),
                "Omitted signature comment must NOT be credited as signature-only evidence");
        assertFalse(evaluator.matchesShownSpanSignatureOnly(sigChunkDifferentSpan, gtOutOfSpan),
                "Signature in non-overlapping [60-80] span must NOT satisfy [5-15]");

        // Prompt-trimmed evaluation counts ONLY supplied documents (not omitted docs)
        // Use a document with matching path, span, and signature in supplied vs omitted positions
        Document matchingSigDoc = doc("sig-match", "src/main/java/com/acme/Service.java", "Service", "shownMethod",
                10, 20, "public void shownMethod(String arg) {}", Map.of("signatureOnly", true));
        RetrievalEvaluator.SuppliedAndEdgeMetrics metricsSupplied = evaluator.evaluateSuppliedAndEdges(
                List.of(matchingSigDoc), List.of(gtShown, gtOmittedComment), List.of());
        assertEquals(0.5, metricsSupplied.suppliedSpanFraction(), 1e-6);
        assertEquals(1, metricsSupplied.signatureOnlyMatchedCount());

        RetrievalEvaluator.SuppliedAndEdgeMetrics metricsOmitted = evaluator.evaluateSuppliedAndEdges(
                List.of(), List.of(gtShown, gtOmittedComment), List.of());
        assertEquals(0.0, metricsOmitted.suppliedSpanFraction(), 1e-6);
        assertEquals(0, metricsOmitted.signatureOnlyMatchedCount());

        RetrievalEvaluator.SuppliedAndEdgeMetrics metrics = evaluator.evaluateSuppliedAndEdges(
                List.of(sigChunkShown), List.of(gtShown, gtOmittedComment, gtOutOfSpan), List.of());
        assertEquals(1.0 / 3.0, metrics.suppliedSpanFraction(), 1e-6);
        assertEquals(1, metrics.signatureOnlyMatchedCount());
    }

    @Test
    @DisplayName("Records dense, sparse, graph, and reranker fallback counts and runs deterministically without LLM inference")
    void testFallbackCountsAndDeterministicNoInferenceMode() {
        Document fallbackDoc = doc("df-1", "src/main/java/com/acme/A.java", "A", "m", 1, 5, "void m() {}",
                Map.of(RetrievalConstants.METADATA_RETRIEVAL_STATUS, RetrievalConstants.STATUS_DEGRADED_SPARSE_UNAVAILABLE));

        RetrievalService fallbackSvc = new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                return new RetrievalDiagnostics(List.of(fallbackDoc), List.of(fallbackDoc), Map.of("vector", 1),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 6L, 4L, 1L,
                        "heuristic", "ONNX session unavailable", 512, 1,
                        "INCOHERENT", "Graph stale generation");
            }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
            @Override public List<Document> retrieve(String query) { return List.of(); }
        };

        PromptBuilder pb = createPromptBuilder();
        BenchmarkQueryDefinition q = new BenchmarkQueryDefinition(
                "Q1", "Explain m", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/A.java", "m", 1, 5, 3)),
                null, List.of());
        BenchmarkSuite suite = new BenchmarkSuite("fallback-ci", "", "1.0", "ablation-repo", List.of(q));

        ArmInvariantConfig ciConfig = new ArmInvariantConfig(
                "ablation-repo", "idx-ci", "cross-encoder", 5, 5, 4000, 200,
                null, "rev-ci", "stub-embed", "none",
                new JudgeSettings("none", 0.0, true, "none"),
                WarmColdState.COLD, 5L, 2048L, false);

        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                fallbackSvc, new RetrievalEvaluator(), pb,
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);

        AblationSuiteReport report = runner.runArms(suite, List.of(AblationArm.A9), ciConfig);
        ArmEvaluationResult res = report.armResults().get(0);

        assertEquals(0, res.failuresAndFallbacks().failedQueries());
        assertEquals(1, res.failuresAndFallbacks().degradedSparseFallbacks());
        assertEquals(1, res.failuresAndFallbacks().graphFallbacks());
        assertEquals(1, res.failuresAndFallbacks().rerankerFallbacks());
        assertEquals(3, res.failuresAndFallbacks().totalFallbacks());
        assertTrue(res.queryResults().get(0).getObservation().degradedSparseFallback());
        assertFalse(res.queryResults().get(0).getObservation().degradedDenseFallback());
        assertTrue(res.queryResults().get(0).getObservation().rerankerFallback());
        assertNull(res.metrics().faithfulness(), "No live LLM inference when evaluateGeneration=false");
        assertTrue(res.metrics().totalPromptTokens() > 0, "Deterministic prompt token estimate must still be populated");
    }

    @Test
    @DisplayName("Tracks explicit NOT_RUN fallback on graph-enabled null graphStatus separately from DISABLED and zero-match COHERENT")
    void testGraphNotRunAccountingDistinctFromDisabledAndCoherentZeroMatch() {
        Document plainDoc = doc("p1", "src/main/java/com/acme/A.java", "A", "m", 1, 5, "void m() {}", Map.of());
        BenchmarkQueryDefinition q = new BenchmarkQueryDefinition(
                "Q1", "Explain m", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/A.java", "m", 1, 5, 3)),
                null, List.of());
        BenchmarkSuite suite = new BenchmarkSuite("graph-state", "", "1.0", "ablation-repo", List.of(q));
        ArmInvariantConfig cfg = new ArmInvariantConfig(
                "ablation-repo", "idx-1", "heuristic", 5, 5, 4000, 200,
                null, "rev-1", "stub-embed", "none",
                new JudgeSettings("none", 0.0, false, "none"),
                WarmColdState.COLD, 1L, 1024L, false);

        // 1. Graph-disabled arm (A4) with null graphStatus -> DISABLED, 0 graph fallbacks, 0 not-run
        AblationBenchmarkRunner runnerNullStatus = new AblationBenchmarkRunner(
                mockService(plainDoc, null, null), new RetrievalEvaluator(), createPromptBuilder(),
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);
        ArmEvaluationResult disabledRes = runnerNullStatus.runArms(suite, List.of(AblationArm.A4), cfg).armResults().get(0);
        assertEquals("DISABLED", disabledRes.queryResults().get(0).getGraphStatus());
        assertEquals(0, disabledRes.failuresAndFallbacks().graphFallbacks());
        assertEquals(0, disabledRes.failuresAndFallbacks().graphNotRunCount());

        // 2. Graph-enabled arm (A9) with null graphStatus -> NOT_RUN fallback counted explicitly
        ArmEvaluationResult notRunRes = runnerNullStatus.runArms(suite, List.of(AblationArm.A9), cfg).armResults().get(0);
        assertEquals("NOT_RUN", notRunRes.queryResults().get(0).getGraphStatus());
        assertEquals(1, notRunRes.failuresAndFallbacks().graphFallbacks());
        assertEquals(1, notRunRes.failuresAndFallbacks().graphNotRunCount());

        // 3. Graph-enabled arm (A9) with COHERENT status and zero graph hits -> COHERENT, 0 graph fallbacks
        AblationBenchmarkRunner runnerCoherent = new AblationBenchmarkRunner(
                mockService(plainDoc, "COHERENT", null), new RetrievalEvaluator(), createPromptBuilder(),
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);
        ArmEvaluationResult coherentZeroMatch = runnerCoherent.runArms(suite, List.of(AblationArm.A9), cfg).armResults().get(0);
        assertEquals("COHERENT", coherentZeroMatch.queryResults().get(0).getGraphStatus());
        assertEquals(0, coherentZeroMatch.failuresAndFallbacks().graphFallbacks());
        assertEquals(0, coherentZeroMatch.failuresAndFallbacks().graphNotRunCount());

        // 4. Graph-enabled arm (A9) with SKIPPED_BY_INTENT -> recorded explicitly with 0 fallbacks & 0 not-run
        AblationBenchmarkRunner runnerSkippedByIntent = new AblationBenchmarkRunner(
                mockService(plainDoc, "SKIPPED_BY_INTENT", null), new RetrievalEvaluator(), createPromptBuilder(),
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);
        ArmEvaluationResult skippedRes = runnerSkippedByIntent.runArms(suite, List.of(AblationArm.A9), cfg).armResults().get(0);
        assertEquals("SKIPPED_BY_INTENT", skippedRes.queryResults().get(0).getGraphStatus());
        assertEquals(0, skippedRes.failuresAndFallbacks().graphFallbacks());
        assertEquals(0, skippedRes.failuresAndFallbacks().graphNotRunCount());
    }

    @Test
    @DisplayName("ConfigSnapshot captures and restores graphIntentWeights and all graph knobs across normal and failing runs")
    void testConfigSnapshotRestoresGraphIntentWeightsAndFieldsOnSuccessAndThrow() {
        Document plainDoc = doc("p1", "src/main/java/com/acme/A.java", "A", "m", 1, 5, "void m() {}", Map.of("generationId", "g1"));
        BenchmarkQueryDefinition q = new BenchmarkQueryDefinition(
                "Q1", "Explain m", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/A.java", "m", 1, 5, 3)),
                null, List.of());
        BenchmarkSuite suite = new BenchmarkSuite("snap-state", "", "1.0", "ablation-repo", List.of(q));
        ArmInvariantConfig cfg = new ArmInvariantConfig(
                "ablation-repo", "UNAVAILABLE:test", "heuristic", 5, 5, 4000, 200,
                null, "rev-1", "stub-embed", "none",
                new JudgeSettings("none", 0.0, false, "none"),
                WarmColdState.COLD, 1L, 1024L, false);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setDefaultGraphWeight(0.42);
        rc.setGraphHopDecay(0.77);
        rc.setGraphMaxFanoutPerNode(16);
        rc.setGraphMaxVisitedNodes(120);
        rc.setGraphMaxCandidates(14);
        rc.setGraphMinScoreThreshold(0.28);
        rc.setGraphWeight(QueryIntent.METHOD, 0.11);
        rc.setGraphWeight(QueryIntent.WORKFLOW, 0.66);

        RetrievalService mutatingService = new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                rc.setDefaultGraphWeight(0.99);
                rc.setGraphHopDecay(0.5);
                rc.setGraphMaxFanoutPerNode(99);
                rc.setGraphMaxVisitedNodes(500);
                rc.setGraphMaxCandidates(88);
                rc.setGraphWeight(QueryIntent.METHOD, 0.88);
                rc.setGraphWeight(QueryIntent.WORKFLOW, 0.0);
                return new RetrievalDiagnostics(List.of(plainDoc), List.of(plainDoc), Map.of("vector", 1),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 1L, 1L, 0L,
                        rerankingStrategy, null, 512, 1, "COHERENT", null);
            }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
            @Override public List<Document> retrieve(String query) { return List.of(); }
        };

        AblationBenchmarkRunner okRunner = new AblationBenchmarkRunner(
                mutatingService, new RetrievalEvaluator(), createPromptBuilder(),
                rc, new IntentRetrievalConfig(), null, null);
        okRunner.runArms(suite, List.of(AblationArm.A7), cfg);

        assertEquals(0.42, rc.getDefaultGraphWeight(), 1e-9);
        assertEquals(0.77, rc.getGraphHopDecay(), 1e-9);
        assertEquals(16, rc.getGraphMaxFanoutPerNode());
        assertEquals(120, rc.getGraphMaxVisitedNodes());
        assertEquals(14, rc.getGraphMaxCandidates());
        assertEquals(0.28, rc.getGraphMinScoreThreshold(), 1e-9);
        assertEquals(0.11, rc.getGraphWeight(QueryIntent.METHOD), 1e-9);
        assertEquals(0.66, rc.getGraphWeight(QueryIntent.WORKFLOW), 1e-9);

        // Throwing run via mixed generations across two queries must still restore every captured field
        BenchmarkQueryDefinition q2 = new BenchmarkQueryDefinition(
                "Q2", "Explain n", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/B.java", "n", 1, 5, 3)),
                null, List.of());
        BenchmarkSuite twoQuerySuite = new BenchmarkSuite("snap-state-2", "", "1.0", "ablation-repo", List.of(q, q2));
        Document badDoc = doc("p2", "src/main/java/com/acme/B.java", "B", "n", 1, 5, "void n() {}", Map.of("generationId", "g2"));
        RetrievalService throwingMutatingService = new RetrievalService() {
            int calls = 0;
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                rc.setGraphWeight(QueryIntent.METHOD, 0.99);
                rc.setGraphMaxVisitedNodes(777);
                Document d = (calls++ == 0) ? plainDoc : badDoc;
                return new RetrievalDiagnostics(List.of(d), List.of(d), Map.of(),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 1L, 0L, 0L,
                        rerankingStrategy, null, 512, 1, "COHERENT", null);
            }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
            @Override public List<Document> retrieve(String query) { return List.of(); }
        };
        AblationBenchmarkRunner failRunner = new AblationBenchmarkRunner(
                throwingMutatingService, new RetrievalEvaluator(), createPromptBuilder(),
                rc, new IntentRetrievalConfig(), null, null);
        assertThrows(RuntimeException.class, () -> failRunner.runArms(twoQuerySuite, List.of(AblationArm.A7), cfg));
        assertEquals(0.11, rc.getGraphWeight(QueryIntent.METHOD), 1e-9);
        assertEquals(0.66, rc.getGraphWeight(QueryIntent.WORKFLOW), 1e-9);
        assertEquals(120, rc.getGraphMaxVisitedNodes());
        assertEquals(0.28, rc.getGraphMinScoreThreshold(), 1e-9);
    }

    @Test
    @DisplayName("Benchmark applies uniform <=20 docs and <=16000 rendered char limit to non-graph & graph arms and derives delegate provenance")
    void testUniformPromptLimitsAcrossArmsAndDelegateProvenance() throws Exception {
        Path repoDir = tempDir.resolve("uniform-repo");
        Files.createDirectories(repoDir.resolve("src/main/java/com/acme"));
        Path f = repoDir.resolve("src/main/java/com/acme/Big.java");
        Files.writeString(f, "package com.acme;\npublic class Big { public void m() {} }\n", StandardCharsets.UTF_8);
        String rev;
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            git.add().addFilepattern(".").call();
            rev = git.commit().setMessage("clean").setAuthor("CI", "ci@test").call().getId().getName();
        }

        List<Document> manyDocs = new ArrayList<>();
        String body = "void m() { " + "x".repeat(600) + " }";
        for (int i = 0; i < 25; i++) {
            manyDocs.add(doc("doc-" + i, "src/main/java/com/acme/Big.java", "Big", "m" + i,
                    1, 2, body, Map.of("generationId", "gen-uniform-1")));
        }

        RetrievalConfig rc = new RetrievalConfig();
        RetrievalService svc = new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                List<Document> docs = new ArrayList<>(25);
                for (Document base : manyDocs) {
                    if (rc.isGraphEnabled()) {
                        Map<String, Object> m = new LinkedHashMap<>(base.getMetadata());
                        m.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
                        m.put(RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("Big.a -[CALLS]-> Big.b"));
                        docs.add(new Document(base.getId(), base.getText(), m));
                    } else {
                        docs.add(base);
                    }
                }
                return new RetrievalDiagnostics(docs, docs, Map.of("vector", docs.size()),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 5L, 3L, 1L,
                        rerankingStrategy, null, 512, docs.size(),
                        rc.isGraphEnabled() ? "COHERENT" : null, null);
            }
            @Override public List<Document> retrieve(String q, int k, String r, ChatMode m, RetrievalStrategy s) { return List.of(); }
            @Override public List<Document> retrieve(String q, int k, String r, ChatMode m) { return List.of(); }
            @Override public List<Document> retrieve(String q, int k, String r) { return List.of(); }
            @Override public List<Document> retrieve(String q, int k) { return List.of(); }
            @Override public List<Document> retrieve(String q) { return List.of(); }
        };

        PromptBuilder pb = createPromptBuilder();
        LLMClient llm = new LLMClient(null) {
            @Override
            public LLMResponse generateWithUsage(String prompt, ChatOptions options) {
                if (prompt.contains("INLINE CITATIONS TO VERIFY")) {
                    return new LLMResponse("{\"claims\":[],\"relevancyRating\":5,\"correctnessRating\":5,\"citationVerdicts\":[]}",
                            10, 10, 2L, "actual-judge-model");
                }
                return new LLMResponse("Ok [cite: src/main/java/com/acme/Big.java:1-2#m].",
                        10, 10, 2L, "actual-gen-model");
            }
        };
        GenerationEvaluator genEval = new GenerationEvaluator(
                llm, new LlmRetryHelper(1, 0, 1.0, 0, 0), new PromptTemplateLoader(new DefaultResourceLoader()));
        GenerationBenchmarkRunner genRunner = new GenerationBenchmarkRunner(
                pb, llm, new LlmRetryHelper(1, 0, 1.0, 0, 0),
                new CitationParser(), new CitationValidator(), new CitationMetricsCalculator(), genEval, 10);

        // Configure deliberately higher caller limits (30 docs, 25000 chars) to verify uniform clamping to (20, 18000)
        ArmInvariantConfig invariants = new ArmInvariantConfig(
                "ablation-repo", "caller-placeholder", "heuristic", 25, 30, 25_000, 2_000,
                repoDir.toString(), rev, "caller-embed", "caller-gen",
                new JudgeSettings("caller-judge", 0.9, false, "caller-digest"),
                WarmColdState.COLD, 1L, 1024L, true);

        BenchmarkSuite suite = new BenchmarkSuite("uniform", "", "1.0", "ablation-repo",
                List.of(new BenchmarkQueryDefinition("Q1", "Explain Big", "Method", "ablation-repo",
                        "METHOD", List.of(), "ok", List.of())));
        suite.setSourceRevision(rev);

        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                svc, new RetrievalEvaluator(), pb, rc, new IntentRetrievalConfig(), null, genRunner,
                null, "actual-embed-model");

        AblationSuiteReport report = runner.runArms(suite, List.of(AblationArm.A4, AblationArm.A9), invariants);

        // Both report invariants and per-arm metadata must record effective clamped limits & active delegate provenance
        assertEquals(20, report.invariants().maxContextDocuments());
        assertEquals(18_000, report.invariants().maxContextSize());
        assertEquals(2_000, report.invariants().reservedResponseSize());
        assertNotEquals("caller-placeholder", report.invariants().indexedContentDigest());

        for (ArmEvaluationResult ar : report.armResults()) {
            assertEquals(20, ar.pinnedMetadata().maxContextDocuments());
            assertEquals(18_000, ar.pinnedMetadata().maxContextSize());
            assertEquals("actual-embed-model", ar.pinnedMetadata().embeddingModel());
            assertEquals("actual-gen-model", ar.pinnedMetadata().generationModel());
            assertEquals("actual-judge-model", ar.pinnedMetadata().judgeSettings().judgeModel());
            assertEquals(genEval.getTemperature(), ar.pinnedMetadata().judgeSettings().temperature(), 1e-6);
            assertEquals(genEval.getJudgeTemplateDigest(), ar.pinnedMetadata().judgeSettings().judgeTemplateDigest());
            assertEquals(report.invariants().indexedContentDigest(), ar.pinnedMetadata().indexedContentDigest());
            assertTrue(ar.metrics().suppliedSpanFraction() == null || ar.metrics().suppliedSpanFraction() >= 0.0);
        }

        // Normal non-graph PromptBuilder outside benchmark keeps its non-graph caller behavior when limits > 20
        pb.setMaxContextDocuments(25);
        pb.setMaxContextSize(40_000);
        pb.setReservedResponseSize(0);
        assertEquals(25, pb.buildPromptContext("Explain", manyDocs, "ablation-repo", QueryIntent.METHOD, false)
                .suppliedDocuments().size());
    }

    @Test
    @DisplayName("Rejects suite when indexed generation changes between arms and withholds scores when expected revision is blank")
    void testRejectsGenerationDriftAndWithholdsUnpinnedBlankRevisionScores() throws Exception {
        Path repoDir = tempDir.resolve("unpinned-clean");
        Files.createDirectories(repoDir.resolve("src/main/java/com/acme"));
        Files.writeString(repoDir.resolve("src/main/java/com/acme/A.java"),
                "package com.acme;\npublic class A { public void run() {} }\n", StandardCharsets.UTF_8);
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor("CI", "ci@test").call();
        }

        RetrievalConfig rc = new RetrievalConfig();
        Document gen1Doc = doc("g1", "src/main/java/com/acme/A.java", "A", "run", 1, 2, "void run() {}",
                Map.of("generationId", "gen-1"));
        Document gen2Doc = doc("g2", "src/main/java/com/acme/A.java", "A", "run", 1, 2, "void run() {}",
                Map.of("generationId", "gen-2"));

        RetrievalService driftingSvc = new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                Document chosen = rc.isGraphEnabled() ? gen2Doc : gen1Doc;
                return new RetrievalDiagnostics(List.of(chosen), List.of(chosen), Map.of("vector", 1),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 1L, 1L, 0L,
                        rerankingStrategy, null, 512, 1, rc.isGraphEnabled() ? "COHERENT" : null, null);
            }
            @Override public List<Document> retrieve(String q, int k, String r, ChatMode m, RetrievalStrategy s) { return List.of(); }
            @Override public List<Document> retrieve(String q, int k, String r, ChatMode m) { return List.of(); }
            @Override public List<Document> retrieve(String q, int k, String r) { return List.of(); }
            @Override public List<Document> retrieve(String q, int k) { return List.of(); }
            @Override public List<Document> retrieve(String q) { return List.of(); }
        };

        PromptBuilder pb = createPromptBuilder();
        BenchmarkSuite suite = new BenchmarkSuite("unpinned-suite", "", "1.0", "ablation-repo",
                List.of(new BenchmarkQueryDefinition("Q1", "Explain run", "Method", "ablation-repo",
                        "METHOD", List.of(), "ok", List.of("src/main/java/com/acme/A.java"))));

        ArmInvariantConfig driftCfg = new ArmInvariantConfig(
                "ablation-repo", "idx", "heuristic", 5, 5, 4000, 200,
                null, null, "e", "g", new JudgeSettings("j", 0.0, true, "d"),
                WarmColdState.COLD, 1L, 1024L, false);
        AblationBenchmarkRunner driftRunner = new AblationBenchmarkRunner(
                driftingSvc, new RetrievalEvaluator(), pb, rc, new IntentRetrievalConfig(), null, null);
        assertThrows(IllegalStateException.class,
                () -> driftRunner.runArms(suite, List.of(AblationArm.A4, AblationArm.A9), driftCfg),
                "Suite must fail when indexed generation changes between arms");

        // Blank expected revision on clean checkout must NOT publish MATCHED scores
        LLMClient stubLlm = new LLMClient(null) {
            @Override
            public LLMResponse generateWithUsage(String prompt, ChatOptions options) {
                if (prompt.contains("INLINE CITATIONS TO VERIFY")) {
                    return new LLMResponse("{\"claims\":[{\"claim\":\"c\",\"verdict\":\"SUPPORTED\"}],\"relevancyRating\":5,\"correctnessRating\":5,\"citationVerdicts\":[]}", 10, 10, 2L, "j");
                }
                return new LLMResponse("Runs [cite: src/main/java/com/acme/A.java:1-2#run].", 10, 10, 2L, "g");
            }
        };
        GenerationBenchmarkRunner genRunner = new GenerationBenchmarkRunner(
                pb, stubLlm, new LlmRetryHelper(1, 0, 1.0, 0, 0),
                new CitationParser(), new CitationValidator(), new CitationMetricsCalculator(),
                new GenerationEvaluator(stubLlm, new LlmRetryHelper(1, 0, 1.0, 0, 0),
                        new PromptTemplateLoader(new DefaultResourceLoader())),
                10);
        ArmInvariantConfig blankRevCfg = new ArmInvariantConfig(
                "ablation-repo", "idx", "heuristic", 5, 5, 4000, 200,
                repoDir.toString(), "   ", "e", "g", new JudgeSettings("j", 0.0, true, "d"),
                WarmColdState.COLD, 1L, 1024L, true);
        AblationBenchmarkRunner unpinnedRunner = new AblationBenchmarkRunner(
                mockService(gen1Doc, "COHERENT", null), new RetrievalEvaluator(), pb,
                new RetrievalConfig(), new IntentRetrievalConfig(), null, genRunner);

        ArmEvaluationResult unpinnedRes = unpinnedRunner.runArms(suite, List.of(AblationArm.A9), blankRevCfg).armResults().get(0);
        assertEquals("UNPINNED", unpinnedRes.pinnedMetadata().revisionStatus());
        assertNull(unpinnedRes.metrics().faithfulness());
        assertNull(unpinnedRes.metrics().citationPrecision());
        assertNull(unpinnedRes.metrics().citationRecall());
        var qr = unpinnedRes.queryResults().get(0);
        assertEquals("UNPINNED", qr.getCitationValidation().getRevisionStatus());
        assertNull(qr.getCitationValidation().getCitationCorrectness());
        assertNull(qr.getGenerationResult().getFaithfulness());
        assertNull(qr.getGenerationResult().getCitationPrecision());
    }

    @Test
    @DisplayName("Validates null genRunner rejection, per-intent checksum, alternating arm order, CiteP precision, and Tier 3 default weight scoring")
    void testGenerationConfigGuardChecksumsExecutionOrderCitePAndTier3DefaultWeight() {
        PromptBuilder pb = createPromptBuilder();
        BenchmarkQueryDefinition q1 = new BenchmarkQueryDefinition(
                "Q1", "Explain m", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/A.java", "m", 1, 5, 3)),
                null, List.of());
        BenchmarkQueryDefinition q2 = new BenchmarkQueryDefinition(
                "Q2", "Explain n", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/A.java", "n", 6, 10, 3)),
                null, List.of());
        BenchmarkSuite suite = new BenchmarkSuite("order-check", "", "1.0", "ablation-repo", List.of(q1, q2));
        Document docA = doc("d1", "src/main/java/com/acme/A.java", "A", "m", 1, 5, "void m() {}", Map.of());

        // 1. evaluateGeneration=true with null generationBenchmarkRunner must reject before running arms
        ArmInvariantConfig genEnabledCfg = new ArmInvariantConfig(
                "ablation-repo", "idx", "heuristic", 5, 5, 4000, 200,
                tempDir.toString(), "rev", "e", "g", null,
                WarmColdState.COLD, 1L, 1024L, true);
        AblationBenchmarkRunner nullGenRunner = new AblationBenchmarkRunner(
                mockService(docA, "COHERENT", null), new RetrievalEvaluator(), pb,
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);
        assertThrows(IllegalStateException.class,
                () -> nullGenRunner.runArms(suite, List.of(AblationArm.A4), genEnabledCfg));

        // 2. Per-intent weight changes must change policy checksum
        RetrievalConfig rc1 = new RetrievalConfig();
        RetrievalConfig rc2 = new RetrievalConfig();
        rc2.setGraphWeight(QueryIntent.METHOD, 0.77);
        IntentRetrievalConfig ic = new IntentRetrievalConfig();
        ArmInvariantConfig retOnlyCfg = new ArmInvariantConfig(
                "ablation-repo", "idx", "heuristic", 5, 5, 4000, 200,
                null, null, "e", null, null,
                WarmColdState.COLD, 1L, 1024L, false);
        assertNotEquals(
                AblationArm.A9.computePolicyChecksum(rc1, ic, retOnlyCfg),
                AblationArm.A9.computePolicyChecksum(rc2, ic, retOnlyCfg),
                "Policy checksum must include per-intent weights");

        // 2b. Policy checksum must distinguish LEGACY vs STRUCTURED and active STRUCTURED pool/rerank parameters
        RetrievalConfig legacyModeCfg = new RetrievalConfig();
        legacyModeCfg.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.LEGACY);
        RetrievalConfig structuredModeCfg = new RetrievalConfig();
        structuredModeCfg.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        assertNotEquals(
                AblationArm.A9.computePolicyChecksum(legacyModeCfg, ic, retOnlyCfg),
                AblationArm.A9.computePolicyChecksum(structuredModeCfg, ic, retOnlyCfg),
                "Policy checksum must include heuristicRankingMode");

        RetrievalConfig structuredSlotModified = new RetrievalConfig();
        structuredSlotModified.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        structuredSlotModified.setStructuredMaxGraphOnlySlots(3);
        assertNotEquals(
                AblationArm.A9.computePolicyChecksum(structuredModeCfg, ic, retOnlyCfg),
                AblationArm.A9.computePolicyChecksum(structuredSlotModified, ic, retOnlyCfg),
                "Policy checksum must include active STRUCTURED pool settings");

        IntentRetrievalConfig icStructModified = new IntentRetrievalConfig();
        icStructModified.setWStructuralRelation(99.0);
        assertNotEquals(
                AblationArm.A9.computePolicyChecksum(structuredModeCfg, ic, retOnlyCfg),
                AblationArm.A9.computePolicyChecksum(structuredModeCfg, icStructModified, retOnlyCfg),
                "Policy checksum must include active STRUCTURED rerank weights");

        // 3. Alternating/rotated execution order across samples preserves A2..A10 report order + unavailable Tier 3 status when 0 Tier 3 edges
        com.shravan.astra.repository.CodeGraphStore mockStore =
                org.mockito.Mockito.mock(com.shravan.astra.repository.CodeGraphStore.class);
        org.mockito.Mockito.when(mockStore.getActiveGeneration("ablation-repo")).thenReturn(Optional.of(
                new com.shravan.astra.model.graph.GraphGenerationRecord(
                        "ablation-repo", "g1", "j1", "s1", "rev", 1L,
                        com.shravan.astra.model.graph.GraphGenerationStatus.ACTIVE,
                        true, null, true, 5, 5)));
        org.mockito.Mockito.when(mockStore.countEdgesByTier("ablation-repo", "g1", 3)).thenReturn(0);

        AblationBenchmarkRunner retOnlyRunner = new AblationBenchmarkRunner(
                mockService(docA, "COHERENT", null), new RetrievalEvaluator(), pb,
                rc1, ic, mockStore, null);
        AblationSuiteReport report = retOnlyRunner.runArms(
                suite, List.of(AblationArm.A4, AblationArm.A9, AblationArm.A10), retOnlyCfg);
        assertEquals(List.of(AblationArm.A4, AblationArm.A9, AblationArm.A10),
                report.armResults().stream().map(ArmEvaluationResult::arm).toList());
        assertEquals(6, report.executionOrder().size());
        // Q1 starts with A4; Q2 starts with A9 (rotated order across samples)
        assertEquals("A4", report.executionOrder().get(0).armId());
        assertEquals("Q1", report.executionOrder().get(0).queryId());
        assertEquals("A9", report.executionOrder().get(3).armId());
        assertEquals("Q2", report.executionOrder().get(3).queryId());
        assertNotNull(report.tier3ComparisonStatus());
        assertTrue(report.tier3ComparisonStatus().contains("UNAVAILABLE"));

        // 4. Default-weight (0.25) Tier 3 WEAK edge constructed via GraphEdgeRecord passes A10 shared decay threshold while excluded by A9
        var weakEdge = new com.shravan.astra.model.graph.GraphEdgeRecord(
                "repo", "g1", "e-weak", "S", "T",
                com.shravan.astra.model.graph.GraphEdgeKind.CALLS,
                "WEAK", "cS", "cT", "F.java", 1, 1, "C", "m()", "");
        assertEquals(3, weakEdge.edgeTier());
        assertEquals(0.25, weakEdge.edgeWeight(), 1e-9);
        assertEquals(0.25, rc1.getGraphMinScoreThreshold(), 1e-9,
                "Original graphMinScoreThreshold must be restored after ablation run");
        double decayedWeakScore = 1.0 * weakEdge.edgeWeight() * rc1.getGraphHopDecay();
        assertTrue(decayedWeakScore >= 0.15,
                "Default-weight Tier 3 1-hop score (" + decayedWeakScore + ") passes shared benchmark threshold 0.15");

        // 5. No-graph-only runs skip CodeGraphStore completely (succeed cleanly without UNAVAILABLE),
        //    whereas graph-enabled runs still mark failing graph store as UNAVAILABLE while letting zero-recall arms proceed; mixed generations fail fast.
        com.shravan.astra.repository.CodeGraphStore failingGraphStore =
                org.mockito.Mockito.mock(com.shravan.astra.repository.CodeGraphStore.class);
        org.mockito.Mockito.when(failingGraphStore.getActiveGeneration("ablation-repo"))
                .thenThrow(new RuntimeException("graph db unavailable"));
        RetrievalService zeroDocForA3 = new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                List<Document> docs = (strategy == RetrievalStrategy.SPARSE) ? List.of() : List.of(docA);
                return new RetrievalDiagnostics(docs, docs, Map.of("vector", docs.size()),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 5L, 3L, 1L,
                        rerankingStrategy, null, 512, docs.size(), null, null);
            }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
            @Override public List<Document> retrieve(String query) { return List.of(); }
        };
        AblationBenchmarkRunner unavailStoreRunner = new AblationBenchmarkRunner(
                zeroDocForA3, new RetrievalEvaluator(), pb, rc1, ic, failingGraphStore, null);
        AblationSuiteReport noGraphOnlyReport = unavailStoreRunner.runArms(
                suite, List.of(AblationArm.A2, AblationArm.A3, AblationArm.A6), retOnlyCfg);
        assertEquals(3, noGraphOnlyReport.armResults().size());
        assertFalse(noGraphOnlyReport.invariants().indexedContentDigest().startsWith("UNAVAILABLE:"));
        assertNull(noGraphOnlyReport.tier3ComparisonStatus());
        org.mockito.Mockito.verifyNoInteractions(failingGraphStore);
        assertNull(rc1.getCallSitesEnabledOverride(), "callSitesEnabledOverride must be cleared after ablation run");
        assertNull(rc1.getGraphEnabledOverride(), "graphEnabledOverride must be cleared after ablation run");

        // Graph-enabled mixed run ([A2, A9]) still queries CodeGraphStore and marks publication UNAVAILABLE on store failure
        AblationSuiteReport a9UnavailReport = unavailStoreRunner.runArms(
                suite, List.of(AblationArm.A2, AblationArm.A9), retOnlyCfg);
        assertEquals(2, a9UnavailReport.armResults().size());
        assertTrue(a9UnavailReport.invariants().indexedContentDigest().startsWith("UNAVAILABLE:"));
        assertTrue(a9UnavailReport.tier3ComparisonStatus().contains("UNAVAILABLE"));
        assertEquals(a9UnavailReport.invariants().indexedContentDigest(),
                a9UnavailReport.armResults().get(1).pinnedMetadata().indexedContentDigest());

        // Mixed generations observed across docs inside an arm must abort arm instead of swallowing as query failure
        Document docFirstGen = Document.builder().id("doc-first").text("void m() {}")
                .metadata(Map.of("filePath", "src/A.java", "generationId", "g1")).build();
        Document docOtherGen = Document.builder().id("doc-other").text("void other() {}")
                .metadata(Map.of("filePath", "src/Other.java", "generationId", "g2")).build();
        AblationBenchmarkRunner mixedGenRunner = new AblationBenchmarkRunner(
                new RetrievalService() {
                    int calls = 0;
                    @Override
                    public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                        ChatMode mode, RetrievalStrategy strategy,
                                                                        String rerankingStrategy) {
                        Document pick = (calls++ == 0) ? docFirstGen : docOtherGen;
                        return new RetrievalDiagnostics(List.of(pick), List.of(pick), Map.of(),
                                QueryIntent.METHOD, strategy, rerankingStrategy, 1L, 0L, 0L);
                    }
                    @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
                    @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
                    @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
                    @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
                    @Override public List<Document> retrieve(String query) { return List.of(); }
                },
                new RetrievalEvaluator(), pb, rc1, ic, mockStore, null);
        assertThrows(IllegalStateException.class,
                () -> mixedGenRunner.runArms(suite, List.of(AblationArm.A2), retOnlyCfg));
        assertEquals(0.25, rc1.getGraphMinScoreThreshold(), 1e-9,
                "Original graphMinScoreThreshold must be restored even when ablation run throws");
        assertNull(rc1.getCallSitesEnabledOverride(),
                "callSitesEnabledOverride must be restored even when ablation run throws");
        assertNull(rc1.getGraphEnabledOverride(),
                "graphEnabledOverride must be restored even when ablation run throws");

        // 6. Tier 3 minScoreThreshold scales dynamically with hopDecay^min(2, maxHops) for A10 only
        //    while A9 remains pinned to the configured threshold, keeping Tier 3 comparison AVAILABLE
        RetrievalConfig rcTier3 = new RetrievalConfig();
        rcTier3.setGraphMaxHops(2);
        rcTier3.setGraphHopDecay(0.45);
        rcTier3.setGraphMinScoreThreshold(0.25);
        com.shravan.astra.repository.CodeGraphStore tier3Store =
                org.mockito.Mockito.mock(com.shravan.astra.repository.CodeGraphStore.class);
        org.mockito.Mockito.when(tier3Store.getActiveGeneration("ablation-repo")).thenReturn(Optional.of(
                new com.shravan.astra.model.graph.GraphGenerationRecord(
                        "ablation-repo", "g1", "j1", "s1", "rev", 1L,
                        com.shravan.astra.model.graph.GraphGenerationStatus.ACTIVE,
                        true, null, true, 5, 5)));
        org.mockito.Mockito.when(tier3Store.countEdgesByTier("ablation-repo", "g1", 3)).thenReturn(4);
        Map<String, Double> observedThresholdByArm = new java.util.LinkedHashMap<>();
        RetrievalService thresholdCapturingService = new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                EvaluationScope scope = EvaluationScope.current();
                if (scope != null && scope.arm != null) {
                    observedThresholdByArm.put(scope.arm.getArmId(), rcTier3.getGraphMinScoreThreshold());
                }
                return new RetrievalDiagnostics(List.of(docA), List.of(docA), Map.of("vector", 1, "graph", 1),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 5L, 3L, 1L,
                        rerankingStrategy, "COHERENT", 512, 1, null, null);
            }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
            @Override public List<Document> retrieve(String query) { return List.of(); }
        };
        AblationBenchmarkRunner tier3Runner = new AblationBenchmarkRunner(
                thresholdCapturingService, new RetrievalEvaluator(), pb, rcTier3, ic, tier3Store, null);
        AblationSuiteReport tier3Report = tier3Runner.runArms(
                suite, List.of(AblationArm.A9, AblationArm.A10), retOnlyCfg);
        double expectedTier3Threshold = 0.25 * 0.45 * 0.45 - 1e-4;
        assertEquals(0.25, observedThresholdByArm.get("A9"), 1e-9,
                "A9 must remain pinned to configured graphMinScoreThreshold even when A10 is in the run");
        assertEquals(expectedTier3Threshold, observedThresholdByArm.get("A10"), 1e-9,
                "A10 threshold must derive dynamically from HEURISTIC weight and hopDecay^2");
        assertTrue(tier3Report.tier3ComparisonStatus().startsWith("AVAILABLE"),
                "Dynamic Tier 3 threshold must keep 2-hop Tier 3 comparison eligible: " + tier3Report.tier3ComparisonStatus());
        assertEquals(0.25, rcTier3.getGraphMinScoreThreshold(), 1e-9);

        // 7. Graph-disabled arms (A2, A3) remain valid via sparse pinning even if codeGraphStore fails mid-run
        com.shravan.astra.sparse.store.LuceneGenerationStore stableLucene =
                org.mockito.Mockito.mock(com.shravan.astra.sparse.store.LuceneGenerationStore.class);
        org.mockito.Mockito.when(stableLucene.getCurrentGeneration("ablation-repo")).thenReturn(Optional.of("s1"));
        com.shravan.astra.repository.CodeGraphStore flakyMidRunGraphStore =
                org.mockito.Mockito.mock(com.shravan.astra.repository.CodeGraphStore.class);
        org.mockito.Mockito.when(flakyMidRunGraphStore.getActiveGeneration("ablation-repo"))
                .thenReturn(Optional.of(new com.shravan.astra.model.graph.GraphGenerationRecord(
                        "ablation-repo", "g1", "j1", "s1", "rev", 1L,
                        com.shravan.astra.model.graph.GraphGenerationStatus.ACTIVE,
                        true, null, true, 5, 5)))
                .thenThrow(new RuntimeException("transient graph pool failure"));
        AblationBenchmarkRunner sparsePinnedRunner = new AblationBenchmarkRunner(
                zeroDocForA3, new RetrievalEvaluator(), pb, rc1, ic, flakyMidRunGraphStore, null, stableLucene, null);
        AblationSuiteReport sparseOnlyReport = sparsePinnedRunner.runArms(
                suite, List.of(AblationArm.A2, AblationArm.A3), retOnlyCfg);
        assertEquals(2, sparseOnlyReport.armResults().size());
        assertFalse(sparseOnlyReport.invariants().indexedContentDigest().startsWith("UNAVAILABLE:"),
                "Sparse-only run must keep sparse publication valid when codeGraphStore degrades mid-run: "
                        + sparseOnlyReport.invariants().indexedContentDigest());
        assertEquals(sparseOnlyReport.armResults().get(0).pinnedMetadata().indexedContentDigest(),
                sparseOnlyReport.armResults().get(1).pinnedMetadata().indexedContentDigest());
    }

    @Test
    @DisplayName("Ablation WARM run with finalTopK=5 passes depth 5 in warmup and evaluation without 20/25 floor")
    void testFinalTopK5GovernsWarmupAndEvaluationWithoutDepthFloor() {
        List<Document> eightDocs = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            eightDocs.add(doc("f" + i, "src/main/java/com/acme/Filler" + i + ".java",
                    "Filler" + i, "f" + i, 1, 5, "void f" + i + "() {}", Map.of()));
        }
        eightDocs.add(doc("target-6", "src/main/java/com/acme/Target.java",
                "Target", "targetMethod", 1, 5, "void targetMethod() {}", Map.of()));
        eightDocs.add(doc("f7", "src/main/java/com/acme/Filler7.java", "Filler7", "f7", 1, 5, "void f7() {}", Map.of()));
        eightDocs.add(doc("f8", "src/main/java/com/acme/Filler8.java", "Filler8", "f8", 1, 5, "void f8() {}", Map.of()));

        List<Integer> capturedOutputDepths = new ArrayList<>();
        List<Integer> capturedCandidateCaps = new ArrayList<>();
        RetrievalService capturingService = new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int candidateInputCap, int outputTopK,
                                                                String repositoryId, ChatMode mode,
                                                                RetrievalStrategy strategy, String rerankingStrategy) {
                capturedCandidateCaps.add(candidateInputCap);
                capturedOutputDepths.add(outputTopK);
                return new RetrievalDiagnostics(eightDocs, eightDocs, Map.of("vector", 8),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 3L, 2L, 1L);
            }

            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                throw new AssertionError("Expected 7-arg benchmark overload");
            }

            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
            @Override public List<Document> retrieve(String query) { return List.of(); }
        };

        BenchmarkQueryDefinition q1 = new BenchmarkQueryDefinition(
                "Q1", "Explain targetMethod", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/Target.java", "targetMethod", 1, 5, 3)),
                null, List.of("src/main/java/com/acme/Target.java"));
        BenchmarkQueryDefinition q2 = new BenchmarkQueryDefinition(
                "Q2", "Explain f1", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/Filler1.java", "f1", 1, 5, 3)),
                null, List.of("src/main/java/com/acme/Filler1.java"));
        BenchmarkSuite suite = new BenchmarkSuite("depth5-ablation", "", "1.0", "ablation-repo", List.of(q1, q2));

        RetrievalConfig rc = new RetrievalConfig();
        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                capturingService, new RetrievalEvaluator(), createPromptBuilder(),
                rc, new IntentRetrievalConfig(), null, null);

        ArmInvariantConfig warmDepth5Cfg = new ArmInvariantConfig(
                "ablation-repo", "idx-depth5", "heuristic", 5, 5, 4000, 200,
                null, "rev-1", "stub-embed", "none",
                new JudgeSettings("none", 0.0, false, "none"),
                WarmColdState.WARM, 1L, 1024L, false);

        AblationSuiteReport report = runner.runArms(suite, List.of(AblationArm.A2), warmDepth5Cfg);

        // 2 warmup queries + 2 timed queries = 4 calls, every one strictly passing finalTopK=5 (not 20 or 25)
        assertEquals(List.of(5, 5, 5, 5), capturedOutputDepths);
        assertEquals(Collections.nCopies(4, rc.getMaxCandidateDepth()), capturedCandidateCaps);
        var q1Res = report.armResults().get(0).queryResults().get(0);
        assertEquals(5, q1Res.getRetrievedChunks().size());
        assertEquals(0.0, q1Res.getQualityMetrics().getContextRecall(), 1e-9);
        assertEquals(0.0, q1Res.getQualityMetrics().getReciprocalRank(), 1e-9);
        assertEquals(0.0, q1Res.getQualityMetrics().getCutoffMetrics().get(10).recall(), 1e-9);
    }

    @Test
    @DisplayName("Legacy suite with null relevantChunks entry records FAILED safely without aborting subsequent ablation queries")
    void testNullRelevantChunkEntryRecordsFailureSafelyAndContinuesArmExecution() {
        Document okDoc = doc("ok-1", "src/main/java/com/acme/Ok.java", "Ok", "run", 1, 5, "void run() {}", Map.of());
        RelevantChunkDefinition validGt = new RelevantChunkDefinition("src/main/java/com/acme/Ok.java", "run", 1, 5, 3);

        BenchmarkQueryDefinition qNullOnly = new BenchmarkQueryDefinition(
                "Q1", "Broken null-only GT", "Method", "ablation-repo", "METHOD",
                Collections.singletonList(null), null, List.of());
        BenchmarkQueryDefinition qMixedNull = new BenchmarkQueryDefinition(
                "Q2", "Mixed null and valid GT", "Method", "ablation-repo", "METHOD",
                Arrays.asList(null, validGt), null, List.of());
        BenchmarkQueryDefinition qValid = new BenchmarkQueryDefinition(
                "Q3", "Valid query continues", "Method", "ablation-repo", "METHOD",
                List.of(validGt), null, List.of("src/main/java/com/acme/Ok.java"));
        BenchmarkSuite suite = new BenchmarkSuite("null-gt-ablation", "", "1.0.0", "ablation-repo",
                List.of(qNullOnly, qMixedNull, qValid));

        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                mockService(okDoc, null, null), new RetrievalEvaluator(), createPromptBuilder(),
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);

        ArmInvariantConfig cfg = new ArmInvariantConfig(
                "ablation-repo", "idx-null-gt", "heuristic", 5, 5, 4000, 200,
                null, "rev-1", "stub-embed", "none",
                new JudgeSettings("none", 0.0, false, "none"),
                WarmColdState.COLD, 1L, 1024L, false);

        AblationSuiteReport report = runner.runArms(suite, List.of(AblationArm.A2), cfg);
        ArmEvaluationResult armRes = report.armResults().get(0);
        assertEquals(3, armRes.queryResults().size());
        assertEquals(2, armRes.failuresAndFallbacks().failedQueries());

        var r1 = armRes.queryResults().get(0);
        assertEquals("FAILED", r1.getStatus());
        assertFalse(r1.isHasGroundTruth());
        assertNull(r1.getQualityMetrics());

        var r2 = armRes.queryResults().get(1);
        assertEquals("FAILED", r2.getStatus());
        assertTrue(r2.isHasGroundTruth());
        assertEquals(List.of(validGt), r2.getUnmatchedGroundTruths());
        assertNotNull(r2.getQualityMetrics());
        assertEquals(0.0, r2.getQualityMetrics().getContextRecall(), 1e-9);
        assertEquals(0.0, r2.getQualityMetrics().getSuppliedSpanFraction(), 1e-9);

        var r3 = armRes.queryResults().get(2);
        assertEquals("SUCCESS", r3.getStatus());
        assertEquals(1.0, r3.getQualityMetrics().getContextRecall(), 1e-9);

        // Q2 (zeroed GT failure) + Q3 (1.0) averaged across annotated queries -> 0.5
        assertEquals(0.5, armRes.metrics().cutoffMetrics().get(5).recall(), 1e-9);
    }

    @Test
    @DisplayName("Clamps available context budget to zero when reservedResponseSize exceeds maxContextSize")
    void testClampsBudgetWhenReservedResponseSizeExceedsMaxContextSize() {
        Document doc = doc("d1", "src/main/java/com/acme/A.java", "A", "m", 1, 5, "void m() {}", Map.of());
        BenchmarkQueryDefinition q = new BenchmarkQueryDefinition(
                "Q1", "Explain m", "Method", "ablation-repo", "METHOD",
                List.of(new RelevantChunkDefinition("src/main/java/com/acme/A.java", "m", 1, 5, 3)),
                null, List.of());
        BenchmarkSuite suite = new BenchmarkSuite("zero-budget", "", "1.0", "ablation-repo", List.of(q));
        ArmInvariantConfig zeroBudgetConfig = new ArmInvariantConfig(
                "ablation-repo", "idx-1", "heuristic", 5, 5, 100, 500,
                null, "rev-1", "stub-embed", "none",
                new JudgeSettings("none", 0.0, false, "none"),
                WarmColdState.COLD, 1L, 1024L, false);

        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                mockService(doc, "COHERENT", null), new RetrievalEvaluator(), createPromptBuilder(),
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);
        AblationSuiteReport report = runner.runArms(suite, List.of(AblationArm.A4), zeroBudgetConfig);
        assertEquals(0, report.armResults().get(0).failuresAndFallbacks().failedQueries());
        assertEquals("SUCCESS", report.armResults().get(0).queryResults().get(0).getStatus());
        assertEquals(0, report.armResults().get(0).queryResults().get(0).getObservation().contextCharacters());
    }

    @Test
    @DisplayName("Aligns top-level and arm edgeRecall with alternativeExpectedEdgePaths parity against observation.delivered")
    void testTopLevelEdgeRecallAlignsWithAlternativeExpectedEdgePaths() {
        Document graphDoc = doc("doc-alt", "src/main/java/com/acme/Controller.java", "Controller", "handle",
                3, 5, "public void handle() { new PaymentService().process(); }",
                Map.of(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH),
                        RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of(
                                "Controller.handle -[CALLS]-> PaymentService.process",
                                "PaymentService.process -[INTERFACE_DISPATCH]-> CardProcessor.charge")));

        RelevantChunkDefinition gt = new RelevantChunkDefinition(
                "src/main/java/com/acme/Controller.java", "handle", 3, 5, 3);

        List<ExpectedEdgeDefinition> nonMatchingPrimary = List.of(
                new ExpectedEdgeDefinition("Controller.handle", "CALLS", "PrimaryProcessor.charge"));
        List<List<ExpectedEdgeDefinition>> altPaths = List.of(List.of(
                new ExpectedEdgeDefinition("Controller.handle", "CALLS", "PaymentService.process"),
                new ExpectedEdgeDefinition("PaymentService.process", "INTERFACE_DISPATCH", "CardProcessor.charge")));

        BenchmarkQueryDefinition qWithNonMatchingPrimary = new BenchmarkQueryDefinition(
                "Q-ALT-1", "How does Controller.handle dispatch payment?", "Relationship", "ablation-repo", "RELATIONSHIP",
                List.of(gt), null, List.of());
        qWithNonMatchingPrimary.setExpectedEdges(nonMatchingPrimary);
        qWithNonMatchingPrimary.setAlternativeExpectedEdgePaths(altPaths);

        BenchmarkQueryDefinition qAltOnly = new BenchmarkQueryDefinition(
                "Q-ALT-2", "Trace Controller.handle execution", "Workflow", "ablation-repo", "WORKFLOW",
                List.of(gt), null, List.of());
        qAltOnly.setExpectedEdges(List.of());
        qAltOnly.setAlternativeExpectedEdgePaths(altPaths);

        BenchmarkSuite suite = new BenchmarkSuite("alt-edge-suite", "", "2.1.0", "ablation-repo",
                List.of(qWithNonMatchingPrimary, qAltOnly));
        ArmInvariantConfig cfg = new ArmInvariantConfig(
                "ablation-repo", "idx-1", "heuristic", 5, 5, 4000, 200,
                null, "rev-1", "stub-embed", "none",
                new JudgeSettings("none", 0.0, false, "none"),
                WarmColdState.COLD, 1L, 1024L, false);

        AblationBenchmarkRunner runner = new AblationBenchmarkRunner(
                mockService(graphDoc, "COHERENT", null), new RetrievalEvaluator(), createPromptBuilder(),
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);
        AblationSuiteReport report = runner.runArms(suite, List.of(AblationArm.A9), cfg);
        ArmEvaluationResult armRes = report.armResults().get(0);

        assertEquals(2, armRes.queryResults().size());
        for (QueryBenchmarkResultDTO qr : armRes.queryResults()) {
            assertEquals(1.0, qr.getQualityMetrics().getEdgeRecall(), 1e-9);
            assertEquals(1.0, qr.getQualityMetrics().getEdgePrecision(), 1e-9);
            assertEquals(qr.getObservation().delivered().edgeRecall(), qr.getQualityMetrics().getEdgeRecall(), 1e-9);
            assertEquals(qr.getObservation().delivered().edgePrecision(), qr.getQualityMetrics().getEdgePrecision(), 1e-9);
        }
        assertEquals(1.0, armRes.metrics().edgeRecall(), 1e-9);
        assertEquals(1.0, armRes.metrics().edgePrecision(), 1e-9);
    }

    private static RetrievalService mockService(Document d, String graphStatus, String fallbackReason) {
        return new RetrievalService() {
            @Override
            public RetrievalDiagnostics retrieveWithDiagnostics(String query, int topK, String repositoryId,
                                                                ChatMode mode, RetrievalStrategy strategy,
                                                                String rerankingStrategy) {
                return new RetrievalDiagnostics(List.of(d), List.of(d), Map.of("vector", 1),
                        QueryIntent.METHOD, strategy, rerankingStrategy, 5L, 3L, 1L,
                        rerankingStrategy, fallbackReason, 512, 1, graphStatus, null);
            }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId, ChatMode mode) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK, String repositoryId) { return List.of(); }
            @Override public List<Document> retrieve(String query, int topK) { return List.of(); }
            @Override public List<Document> retrieve(String query) { return List.of(); }
        };
    }
}
