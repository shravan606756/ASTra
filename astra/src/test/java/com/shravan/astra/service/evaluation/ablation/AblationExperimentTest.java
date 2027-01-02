package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.dto.request.AblationRequest;
import com.shravan.astra.service.evaluation.BenchmarkDatasetProvider;
import com.shravan.astra.service.evaluation.RetrievalBenchmark;
import com.shravan.astra.service.evaluation.RetrievalEvaluator;

import com.shravan.astra.service.*;
import com.shravan.astra.dto.response.AblationReport.*;
import com.shravan.astra.config.*;
import com.shravan.astra.llm.*;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.benchmark.*;
import com.shravan.astra.cli.client.ApiClient;
import com.shravan.astra.cli.commands.BenchmarkCommand;
import com.shravan.astra.cli.ui.ConsoleUI;
import com.shravan.astra.controller.BenchmarkController;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.repository.CodeGraphStore;
import com.shravan.astra.repository.RepositoryEnrichmentStateStore;
import com.shravan.astra.sparse.store.CallSiteIndexStore;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AblationExperimentTest {
    @TempDir Path directory;

    @Test void controlsAreSingleMechanismScopedAndPropagated() throws Exception {
        var rc = new RetrievalConfig();
        var original = rc.resolveHeuristicRankingMode();
        var defaults = EvaluationScope.mechanisms();
        var options = new AblationRunOptions(1, 83, 77, true, true,
                RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        try (var scope = new EvaluationScope(options, 7, 701, 0)) {
            for (var arm : AblationArm.mechanisms()) {
                scope.select(arm, 0.25);
                var settings = EvaluationScope.mechanisms();
                int changes = 0;
                for (var field : settings.getClass().getRecordComponents()) {
                    var getter = field.getAccessor();
                    if (!getter.invoke(defaults).equals(getter.invoke(settings))) changes++;
                }
                assertEquals(arm == AblationArm.A9 ? 0 : 1, changes, arm.name());
                assertEquals(settings, java.util.concurrent.CompletableFuture.supplyAsync(
                        EvaluationScope.propagate(EvaluationScope::mechanisms)).join());
                assertEquals(77, rc.getMaxCandidateDepth());
                assertEquals(options.scoringMode(), rc.resolveHeuristicRankingMode());
            }
        }
        assertEquals(original, rc.resolveHeuristicRankingMode());
        assertSame(defaults, EvaluationScope.mechanisms());
        assertNull(EvaluationScope.current());
    }

    private AblationSuiteReport simulate() {
        var service = mock(RetrievalService.class);
        when(service.retrieveWithDiagnostics(anyString(), eq(75), eq(50), eq("sample"),
                eq(ChatMode.AUTO), any(RetrievalStrategy.class), eq("heuristic")))
                .thenReturn(new RetrievalService.RetrievalDiagnostics(List.of(), List.of(), Map.of(),
                        QueryIntent.CLASS, RetrievalStrategy.HYBRID, "heuristic", 31, 19, 12));
        var builder = mock(PromptBuilder.class);
        when(builder.buildBenchmarkPromptContext(anyString(), anyList(), eq("sample"), any(), eq(true)))
                .thenReturn(new PromptContextResult("context", List.of(), List.of()));
        var runner = new AblationBenchmarkRunner(service, new RetrievalEvaluator(), builder,
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null);
        var suite = new BenchmarkSuite();
        suite.setSuiteName("unit");
        var q = new BenchmarkQueryDefinition();
        q.setQueryId("fixture");
        q.setQuery("fixture");
        suite.setQueries(List.of(q));
        var inv = new ArmInvariantConfig("sample", "digest", "heuristic", 50, 10, 10000, 0,
                null, null, null, null, null, WarmColdState.COLD, 0, 0, false);
        return runner.runArms(suite, List.of(AblationArm.A4, AblationArm.A6, AblationArm.A9), inv,
                new AblationRunOptions(2, 99, 75, true, false, null));
    }

    @Test void balancedAcrossIncompleteQueryCountAndSeedReproducible() {
        var report = simulate();
        var order = report.executionOrder();
        assertEquals(18, order.size());
        assertEquals(order.stream().map(ArmExecutionTiming::armId).toList(),
                simulate().executionOrder().stream().map(ArmExecutionTiming::armId).toList());
        for (var arm : report.armResults()) {
            assertEquals(6, arm.queryResults().size());
            for (int slot = 0; slot < 3; slot++) {
                int position = slot;
                assertEquals(2, order.stream().filter(e -> e.executionIndex() % 3 == position
                        && e.armId().equals(arm.arm().getArmId())).count());
            }
            assertEquals(new Percentiles(12, 12, 12), arm.stageLatencyMs().get("rerank"));
            assertEquals(75, arm.queryResults().getFirst().getObservation().candidateCap());
        }
        assertEquals(new Percentiles(2, 4, 4), Percentiles.of(List.of(2d, 4d, 3d, 1d)));
    }

    @Test void scoringTraversalAndDepthCrossIndependently() {
        var request = new AblationRequest("repo", "unit", null, "legacy-vs-structured", null, null, null,
                75, 50, null, null, null, null, "both", "both");
        assertEquals("both", request.scoring());
        assertEquals(List.of(false, true), request.fixedTraversalModes());
        assertEquals(List.of(false, true), request.productionDepthModes());
        assertEquals(List.of(AblationArm.A6, AblationArm.A9), AblationRunOptions.arms(request.arms()));
        assertNull(request.legacyRankOnly());
        assertFalse(request.isLegacyRankOnly());
        var rc = new RetrievalConfig();
        var prodLegacyOptions = new AblationRunOptions(1, 0, 75, true, false, RetrievalConfig.HeuristicRankingMode.LEGACY);
        try (var scope = new EvaluationScope(prodLegacyOptions, 5, 150, 0)) {
            scope.select(AblationArm.A6, 0.5);
            assertFalse(EvaluationScope.rankOnly(), "Default LEGACY options must stay production-faithful");
            assertFalse(rc.isGraphEnabled());
            assertTrue(rc.isCallSitesEnabled());
            var plan = new com.shravan.astra.model.retrieval.StructuralQueryPlan("q", QueryIntent.RELATIONSHIP, List.of(), List.of());
            assertTrue(rc.resolveEffectivePolicy(plan, RetrievalStrategy.HYBRID, 75, 50).callSitesPermitted());
            scope.select(AblationArm.A9, 0.5);
            assertEquals(2, rc.getGraphMaxTier());
            assertEquals(2, rc.getGraphMaxHops());
            assertTrue(rc.isGraphEnabled());
        }
        var rankOnlyOptions = new AblationRunOptions(1, 0, 75, true, false,
                RetrievalConfig.HeuristicRankingMode.LEGACY, true);
        try (var scope = new EvaluationScope(rankOnlyOptions, 5, 150, 0)) {
            scope.select(AblationArm.A9, 0.5);
            assertTrue(EvaluationScope.rankOnly(), "Explicit legacyRankOnly=true must activate rank-only LEGACY");
        }
        var structuredOptions = new AblationRunOptions(1, 0, 75, true, false,
                RetrievalConfig.HeuristicRankingMode.STRUCTURED, true);
        try (var scope = new EvaluationScope(structuredOptions, 5, 150, 0)) {
            scope.select(AblationArm.A9, 0.5);
            assertFalse(EvaluationScope.rankOnly(), "legacyRankOnly must never affect STRUCTURED mode");
        }
        assertFalse(EvaluationScope.rankOnly());
    }

    @Test void a10ThresholdRelaxationDoesNotBleedIntoNonTier3Arms() {
        var rc = new RetrievalConfig();
        rc.setGraphMinScoreThreshold(0.45);
        rc.setGraphHopDecay(0.7);
        rc.setGraphMaxHops(2);
        double expectedTier3Base = com.shravan.astra.model.graph.GraphEdgeRecord.defaultWeight(
                com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "HEURISTIC");
        double expectedA10Threshold = Math.max(0.0, expectedTier3Base * Math.pow(0.7, 2) - 1e-4);
        assertTrue(expectedA10Threshold < 0.45, "Fixture must exercise Tier-3 relaxation");

        Map<String, Double> seenWithoutA10 = new HashMap<>();
        Map<String, Double> seenWithA10 = new HashMap<>();
        var reportWithoutA10 = runCapturingThresholds(rc, List.of(AblationArm.A6, AblationArm.A9), seenWithoutA10);
        var reportWithA10 = runCapturingThresholds(rc, List.of(AblationArm.A6, AblationArm.A9, AblationArm.A10), seenWithA10);

        assertEquals(0.45, seenWithoutA10.get("A6"), 1e-9);
        assertEquals(0.45, seenWithoutA10.get("A9"), 1e-9);
        assertEquals(0.45, seenWithA10.get("A6"), 1e-9);
        assertEquals(0.45, seenWithA10.get("A9"), 1e-9, "A10 must not lower A9's graphMinScoreThreshold");
        assertEquals(expectedA10Threshold, seenWithA10.get("A10"), 1e-9);

        var a9Without = reportWithoutA10.armResults().stream().filter(r -> r.arm() == AblationArm.A9).findFirst().orElseThrow();
        var a9With = reportWithA10.armResults().stream().filter(r -> r.arm() == AblationArm.A9).findFirst().orElseThrow();
        var a10With = reportWithA10.armResults().stream().filter(r -> r.arm() == AblationArm.A10).findFirst().orElseThrow();
        assertEquals(0.45, a9Without.pinnedMetadata().graphMinScoreThreshold(), 1e-9);
        assertEquals(0.45, a9With.pinnedMetadata().graphMinScoreThreshold(), 1e-9);
        assertEquals(expectedA10Threshold, a10With.pinnedMetadata().graphMinScoreThreshold(), 1e-9);
        assertFalse(a9With.pinnedMetadata().legacyRankOnly());

        var limits = reportWithA10.invariants();
        var runner = new AblationBenchmarkRunner(mock(RetrievalService.class), new RetrievalEvaluator(),
                mock(PromptBuilder.class), rc, new IntentRetrievalConfig(), null, null);
        var opts = new AblationRunOptions(1, 7, 75, true, false, RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        assertEquals(0.45, (Double) runner.effectivePolicy(AblationArm.A9, List.of(AblationArm.A6, AblationArm.A9, AblationArm.A10), opts, limits)
                .get("graphMinScoreThreshold"), 1e-9);
        assertEquals(expectedA10Threshold, (Double) runner.effectivePolicy(AblationArm.A10, List.of(AblationArm.A6, AblationArm.A9, AblationArm.A10), opts, limits)
                .get("graphMinScoreThreshold"), 1e-9);
    }

    private AblationSuiteReport runCapturingThresholds(RetrievalConfig rc,
                                                       List<AblationArm> arms,
                                                       Map<String, Double> observedThresholds) {
        var service = mock(RetrievalService.class);
        when(service.retrieveWithDiagnostics(anyString(), eq(75), eq(50), eq("sample"),
                eq(ChatMode.AUTO), any(RetrievalStrategy.class), eq("heuristic")))
                .thenAnswer(inv -> {
                    var scope = EvaluationScope.current();
                    if (scope != null && scope.arm != null) {
                        observedThresholds.put(scope.arm.getArmId(), rc.getGraphMinScoreThreshold());
                    }
                    return new RetrievalService.RetrievalDiagnostics(List.of(), List.of(), Map.of(),
                            QueryIntent.RELATIONSHIP, RetrievalStrategy.HYBRID, "heuristic", 10, 5, 5);
                });
        var builder = mock(PromptBuilder.class);
        when(builder.buildBenchmarkPromptContext(anyString(), anyList(), eq("sample"), any(), eq(true)))
                .thenReturn(new PromptContextResult("context", List.of(), List.of()));
        var runner = new AblationBenchmarkRunner(service, new RetrievalEvaluator(), builder,
                rc, new IntentRetrievalConfig(), null, null);
        var suite = new BenchmarkSuite();
        suite.setSuiteName("unit");
        var q = new BenchmarkQueryDefinition();
        q.setQueryId("Q1");
        q.setQuery("Who calls Alpha?");
        suite.setQueries(List.of(q));
        var inv = new ArmInvariantConfig("sample", "digest", "heuristic", 50, 10, 10000, 0,
                null, null, null, null, null, WarmColdState.COLD, 0, 0, false);
        return runner.runArms(suite, arms, inv,
                new AblationRunOptions(1, 7, 75, true, false, RetrievalConfig.HeuristicRankingMode.STRUCTURED));
    }

    @Test void legacyProductionAndLegacyRankOnlyBehaveDistinctlyAndDeterministically() {
        var intentConfig = new IntentRetrievalConfig();
        var rc = new RetrievalConfig();
        rc.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.LEGACY);
        var reranker = new com.shravan.astra.service.retrieval.RetrievalReranker(intentConfig, rc);

        List<org.springframework.ai.document.Document> candidates = new ArrayList<>();
        // Six single-branch primary docs so the protected top-5 anchor floor leaves slot 6 open
        // for strong graph discovery under production-faithful LEGACY (finalTopK = 6).
        for (int i = 1; i <= 6; i++) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("type", "METHOD");
            meta.put("className", "Alpha" + i);
            meta.put("elementName", "step" + i);
            meta.put("filePath", "src/Alpha" + i + ".java");
            meta.put("startLine", 1);
            meta.put("endLine", 10);
            meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_RRF_SCORE, 0.032 - (i * 0.002));
            meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_FUSION_PROVENANCE,
                    com.shravan.astra.service.retrieval.RetrievalConstants.PROVENANCE_DENSE_ONLY);
            candidates.add(new org.springframework.ai.document.Document("d" + i, meta));
        }
        Map<String, Object> g1Meta = new HashMap<>();
        g1Meta.put("type", "METHOD");
        g1Meta.put("className", "Gamma");
        g1Meta.put("elementName", "callee");
        g1Meta.put("filePath", "src/Gamma.java");
        g1Meta.put("startLine", 1);
        g1Meta.put("endLine", 10);
        g1Meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_RRF_SCORE, 0.005);
        g1Meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_GRAPH_SCORE, 0.95);
        g1Meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_GRAPH_RANK, 1);
        g1Meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_GRAPH_HOP, 1);
        g1Meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_EDGE_TIER, 1);
        g1Meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_FUSION_PROVENANCE,
                com.shravan.astra.service.retrieval.RetrievalConstants.PROVENANCE_GRAPH_ONLY);
        g1Meta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_RETRIEVAL_ROUTES, List.of("graph"));
        candidates.add(new org.springframework.ai.document.Document("g1", g1Meta));

        var prodOpts = new AblationRunOptions(1, 1, 75, true, false, RetrievalConfig.HeuristicRankingMode.LEGACY, false);
        var rankOnlyOpts = new AblationRunOptions(1, 1, 75, true, false, RetrievalConfig.HeuristicRankingMode.LEGACY, true);

        List<String> prodRun1 = runLegacyRerank(reranker, candidates, prodOpts);
        List<String> prodRun2 = runLegacyRerank(reranker, candidates, prodOpts);
        List<String> rankOnlyRun1 = runLegacyRerank(reranker, candidates, rankOnlyOpts);
        List<String> rankOnlyRun2 = runLegacyRerank(reranker, candidates, rankOnlyOpts);

        assertEquals(prodRun1, prodRun2, "Production-faithful LEGACY must be deterministic");
        assertEquals(rankOnlyRun1, rankOnlyRun2, "Rank-only LEGACY must be deterministic");
        assertTrue(prodRun1.contains("Gamma"), "Production-faithful LEGACY must retain strong graph discovery slot");
        assertFalse(rankOnlyRun1.contains("Gamma"), "Rank-only LEGACY must disable graph slot overrides");
        assertEquals(List.of("Alpha1", "Alpha2", "Alpha3", "Alpha4", "Alpha5", "Alpha6"), rankOnlyRun1);
    }

    private List<String> runLegacyRerank(com.shravan.astra.service.retrieval.RetrievalReranker reranker,
                                         List<org.springframework.ai.document.Document> candidates,
                                         AblationRunOptions opts) {
        try (var scope = new EvaluationScope(opts, 10, 10000, 0)) {
            scope.select(AblationArm.A9, 0.4);
            return reranker.rerank(candidates, "how does processing work", QueryIntent.WORKFLOW, 6).stream()
                    .map(d -> String.valueOf(d.getMetadata().get("className")))
                    .toList();
        }
    }

    @Test void pinsLegacyGenerationPropertiesAndRejectsMismatches() throws Exception {
        var config = mock(RetrievalConfig.class);
        when(config.getIndexDir()).thenReturn(directory.toString());
        var sparse = new LuceneGenerationStore(config, null, null);
        var repo = sparse.resolveRepoDir("sample");
        String id = "gen_1234567890123_" + "a".repeat(32);
        var active = Files.createDirectories(repo.resolve(id));
        Files.writeString(repo.resolve("CURRENT"), id);
        var metadata = active.resolve("generation.properties");
        var states = mock(RepositoryEnrichmentStateStore.class);
        var calls = mock(CallSiteIndexStore.class);
        var graph = mock(CodeGraphStore.class);
        when(states.findByRepositoryId("sample")).thenReturn(Optional.of(mock()));
        when(graph.getActiveGeneration("sample")).thenReturn(Optional.of(mock()));
        when(calls.inspectRepository("sample")).thenReturn(mock());
        var state = states.findByRepositoryId("sample").orElseThrow();
        var record = graph.getActiveGeneration("sample").orElseThrow();
        var call = calls.inspectRepository("sample");
        String sha = "b".repeat(40);
        when(state.sparseGenerationId()).thenReturn(id);
        when(state.commitSha()).thenReturn(sha);
        when(state.callSitesGenerationId()).thenReturn("calls");
        when(state.graphGenerationId()).thenReturn("graph");
        when(call.isReady()).thenReturn(true);
        when(call.generationId()).thenReturn("calls");
        when(call.sparseGenerationId()).thenReturn(id);
        when(call.revision()).thenReturn(sha);
        when(record.coherent()).thenReturn(true);
        when(record.generationId()).thenReturn("graph");
        when(record.sparseGenerationId()).thenReturn(id);
        when(record.revision()).thenReturn(sha);
        when(states.getEffectiveStatus("sample", id)).thenAnswer(invocation ->
                Enum.valueOf(invocation.getMethod().getReturnType().asSubclass(Enum.class), "READY"));

        var reader = new GenerationPin.Reader(states, sparse, calls, graph);
        assertTrue(assertThrows(IllegalStateException.class, () -> reader.capture("sample"))
                .getMessage().contains("generation.properties"));
        String props = "generationId=" + id + "\nrevision=" + sha + "\n";
        Files.writeString(metadata, props);
        assertEquals(new GenerationPin("sample", sha, id, "calls", "graph", "READY"), reader.capture("sample"));
        for (String invalid : List.of(props.replace(sha, "wrong"), props.replace(sha, " "),
                props.replace(id, "wrong"), props.replace(id, ""))) {
            Files.writeString(metadata, invalid);
            assertThrows(IllegalStateException.class, () -> reader.capture("sample"));
        }
        Files.writeString(metadata, props);
        when(record.revision()).thenReturn("other");
        assertThrows(IllegalStateException.class, () -> reader.capture("sample"));
        when(record.revision()).thenReturn(sha);
        when(call.sparseGenerationId()).thenReturn("other");
        assertThrows(IllegalStateException.class, () -> reader.capture("sample"));
        sparse.close();
    }

    @Test void changesInAnyPublicationPreventExport() {
        var a = new GenerationPin("r", "x", "s", "c", "g", "READY");
        a.assertSame(a);
        for (var changed : List.of(new GenerationPin("r","x","s2","c","g","READY"),
                new GenerationPin("r","x","s","c2","g","READY"),
                new GenerationPin("r","x","s","c","g2","READY"),
                new GenerationPin("r","x","s","c","g","DEGRADED"))) {
            assertThrows(IllegalStateException.class, () -> a.assertSame(changed));
        }
    }

    @Test void cliAndControllerForwardToTheSameExperiment() throws Exception {
        var client = mock(ApiClient.class);
        var response = new AblationExperimentService.Export("test", 2, 8);
        when(client.runAblation(any())).thenReturn(response);
        new BenchmarkCommand(client, null, mock(ConsoleUI.class)).execute(
                List.of("--ablation", "--repo", "repo", "--arms", "scoring", "--cycles", "2",
                        "--candidate-cap", "100", "--no-verify", "--no-analyze"));
        var capture = org.mockito.ArgumentCaptor.forClass(AblationRequest.class);
        verify(client).runAblation(capture.capture());
        var req = capture.getValue();
        assertEquals(2, req.cycles());
        assertEquals(100, req.candidateCap());
        assertEquals("BOTH", req.scoring());
        var service = mock(AblationExperimentService.class);
        when(service.run(req)).thenReturn(response);
        assertEquals(response, new BenchmarkController(mock(RetrievalBenchmark.class), service).runAblation(req));
        verify(service).run(req);
    }

    @Test void exportPinsInputsAndIncludesMachineReadableResults() throws Exception {
        var mapper = new ObjectMapper();
        var service = new AblationExperimentService(mock(AblationBenchmarkRunner.class), null, new RetrievalConfig(), null, mapper,
                ".", ".", "a".repeat(40));
        var pin = new GenerationPin("sample", "a".repeat(40), "s", "c", "g", "READY");
        var dataset = new AblationExperimentService.Dataset(new BenchmarkSuite(), "hash");
        var request = new AblationRequest("sample", "unit", null, "A4,A6,A9", null, 2, 99L,
                75, 50, 10, 10000, "results", null, null, null);
        var options = new AblationRunOptions(2, 99, 75, true, false, null);
        var result = service.export(directory, request, dataset, "b".repeat(40), true, pin, pin, List.of(
                new AblationExperimentService.Comparison(options, AblationRunOptions.arms(request.arms()), simulate())));
        var dir = Path.of(result.directory());
        var metadata = mapper.readTree(dir.resolve("experiment-manifest.json").toFile());
        assertTrue(metadata.path("generationsEqual").asBoolean());
        assertEquals(18, metadata.at("/comparisons/0/executionOrder").size());
        assertEquals(64, metadata.at("/comparisons/0/fileSha256").asText().length());
        assertTrue(AblationExperimentService.matchesRevision("tag@" + "a".repeat(40), "a".repeat(40)));
        assertFalse(AblationExperimentService.matchesRevision("wrong" + "a".repeat(40), "a".repeat(40)));
        var report = mapper.readTree(dir.resolve("queries-0.json").toFile());
        assertEquals(75, report.at("/armResults/0/queryResults/0/observation/candidateCap").asInt());
        assertThrows(IllegalArgumentException.class, () -> AblationExperimentService.confined(directory, "../escape"));
    }

    @Test void observationOnlyScopeForksCleanlyAndClosesThroughPropagate() throws Exception {
        var options = new AblationRunOptions(1, 83, 50, false, false, null);
        var defaults = EvaluationScope.mechanisms();
        try (var scope = new EvaluationScope(options, 10, 5000, 0)) {
            scope.threshold = 0.42;
            scope.trace = new EvaluationScope.Trace();
            var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var workerSeen = java.util.concurrent.CompletableFuture.supplyAsync(
                        EvaluationScope.propagate(() -> {
                            var current = EvaluationScope.current();
                            assertNotNull(current);
                            assertNull(current.arm);
                            assertEquals(defaults, EvaluationScope.mechanisms());
                            assertEquals(0.42, current.threshold, 1e-9);
                            assertSame(scope.trace, EvaluationScope.trace());
                            return EvaluationScope.mechanisms();
                        }), executor).join();
                assertEquals(defaults, workerSeen);
                assertNull(java.util.concurrent.CompletableFuture.supplyAsync(EvaluationScope::current, executor).join(),
                        "Worker thread scope must close cleanly after propagate()");
            } finally {
                executor.shutdownNow();
            }
        }
        assertNull(EvaluationScope.current());
    }

    @Test void ablationRunnerReadsActiveOllamaPropertyAndFallsBackWhenUnconfigured() throws Exception {
        var autowiredCtor = Arrays.stream(AblationBenchmarkRunner.class.getDeclaredConstructors())
                .filter(c -> c.isAnnotationPresent(org.springframework.beans.factory.annotation.Autowired.class))
                .findFirst().orElseThrow();
        var valueAnnotation = Arrays.stream(autowiredCtor.getParameterAnnotations())
                .flatMap(Arrays::stream)
                .filter(org.springframework.beans.factory.annotation.Value.class::isInstance)
                .map(org.springframework.beans.factory.annotation.Value.class::cast)
                .filter(v -> v.value().contains("embedding"))
                .findFirst().orElseThrow();
        assertTrue(valueAnnotation.value().contains("spring.ai.ollama.embedding.options.model"),
                valueAnnotation.value());
        assertFalse(valueAnnotation.value().contains("unknown"), valueAnnotation.value());

        var service = mock(RetrievalService.class);
        when(service.retrieveWithDiagnostics(anyString(), eq(75), eq(50), eq("sample"),
                eq(ChatMode.AUTO), any(RetrievalStrategy.class), eq("heuristic")))
                .thenReturn(new RetrievalService.RetrievalDiagnostics(List.of(), List.of(), Map.of(),
                        QueryIntent.CLASS, RetrievalStrategy.HYBRID, "heuristic", 10, 5, 5));
        var builder = mock(PromptBuilder.class);
        when(builder.buildBenchmarkPromptContext(anyString(), anyList(), eq("sample"), any(), eq(true)))
                .thenReturn(new PromptContextResult("context", List.of(), List.of()));
        var runner = new AblationBenchmarkRunner(service, new RetrievalEvaluator(), builder,
                new RetrievalConfig(), new IntentRetrievalConfig(), null, null, null, null, null);
        var suite = new BenchmarkSuite();
        suite.setSuiteName("unit");
        var q = new BenchmarkQueryDefinition();
        q.setQueryId("fixture");
        q.setQuery("fixture");
        suite.setQueries(List.of(q));
        var inv = new ArmInvariantConfig("sample", "digest", "heuristic", 50, 10, 10000, 0,
                null, null, "custom-embed-model", null, null, WarmColdState.COLD, 0, 0, false);
        var report = runner.runArms(suite, List.of(AblationArm.A4), inv,
                new AblationRunOptions(1, 1, 75, true, false, null));
        assertEquals("custom-embed-model", report.armResults().getFirst().pinnedMetadata().embeddingModel());
    }

    @Test void allowsAliasedLocalIndexMatchingOfficialSuiteProvenanceAndRejectsMismatchedRepo() throws Exception {
        var runner = mock(AblationBenchmarkRunner.class);
        var invConfig = new ArmInvariantConfig("jp-local", "g1", "heuristic", 50, 10, 10000, 0,
                null, "a".repeat(40), "embed", null, null, WarmColdState.WARM, 0, 0, false);
        when(runner.runArms(any(), anyList(), any(), any())).thenReturn(
                new AblationSuiteReport("javaparser-graph-rag", "jp-local", invConfig, List.of()));
        when(runner.effectivePolicy(any(), anyList(), any(), any())).thenReturn(Map.of());

        var datasets = mock(BenchmarkDatasetProvider.class);
        var q = new BenchmarkQueryDefinition();
        q.setQueryId("S01");
        q.setQuery("Where is CompilationUnit?");
        q.setRepositoryId("javaparser");
        var suite = new BenchmarkSuite("javaparser-graph-rag", "", "2.1.0", "javaparser", List.of(q));
        when(datasets.getSuite("javaparser-graph-rag")).thenReturn(suite);
        when(datasets.fingerprint(suite)).thenReturn("e".repeat(64));

        var state = mock(com.shravan.astra.model.enrichment.RepositoryEnrichmentState.class);
        when(state.sparseGenerationId()).thenReturn("s1");
        when(state.callSitesGenerationId()).thenReturn("c1");
        when(state.graphGenerationId()).thenReturn("g1");
        when(state.commitSha()).thenReturn("a".repeat(40));
        when(state.sourceLocation()).thenReturn("https://github.com/javaparser/javaparser.git");
        var states = mock(RepositoryEnrichmentStateStore.class);
        when(states.findByRepositoryId("jp-local")).thenReturn(Optional.of(state));
        when(states.getEffectiveStatus("jp-local", "s1")).thenReturn(
                com.shravan.astra.model.enrichment.EnrichmentStatus.READY);

        var sparse = mock(LuceneGenerationStore.class);
        var prov = mock(com.shravan.astra.model.enrichment.Stage1Provenance.class);
        when(prov.sparseGenerationId()).thenReturn("s1");
        when(prov.commitSha()).thenReturn("a".repeat(40));
        when(prov.location()).thenReturn("https://github.com/javaparser/javaparser.git");
        when(sparse.readActiveProvenance("jp-local")).thenReturn(Optional.of(prov));

        var calls = mock(CallSiteIndexStore.class);
        when(calls.inspectRepository("jp-local")).thenReturn(mock());
        var call = calls.inspectRepository("jp-local");
        when(call.isReady()).thenReturn(true);
        when(call.generationId()).thenReturn("c1");
        when(call.sparseGenerationId()).thenReturn("s1");
        when(call.revision()).thenReturn("a".repeat(40));

        var graphRecord = mock(com.shravan.astra.model.graph.GraphGenerationRecord.class);
        when(graphRecord.coherent()).thenReturn(true);
        when(graphRecord.generationId()).thenReturn("g1");
        when(graphRecord.sparseGenerationId()).thenReturn("s1");
        when(graphRecord.revision()).thenReturn("a".repeat(40));
        var graph = mock(CodeGraphStore.class);
        when(graph.getActiveGeneration("jp-local")).thenReturn(Optional.of(graphRecord));

        var reader = new GenerationPin.Reader(states, sparse, calls, graph);
        var expSvc = new AblationExperimentService(runner, datasets, new RetrievalConfig(), reader,
                new ObjectMapper(), ".", directory.resolve("exports").toString(), "f".repeat(40));

        var req = new AblationRequest("jp-local", "javaparser-graph-rag", null, "A6",
                WarmColdState.WARM, 1, 83L, 50, 50, 10, 10000, "run1", "STRUCTURED", "fixed", "fixed");
        var export = expSvc.run(req);
        assertEquals(1, export.comparisons());
        verify(runner).runArms(eq(suite), anyList(), argThat(inv -> "jp-local".equals(inv.repositoryId())), any());

        // Mismatched repository suite still throws Repository mismatch
        var r4jQ = new BenchmarkQueryDefinition();
        r4jQ.setQueryId("R01");
        r4jQ.setQuery("CircuitBreaker");
        r4jQ.setRepositoryId("resilience4j");
        var r4jSuite = new BenchmarkSuite("resilience4j-graph-rag", "", "2.1.0", "resilience4j", List.of(r4jQ));
        when(datasets.getSuite("resilience4j-graph-rag")).thenReturn(r4jSuite);
        when(datasets.fingerprint(r4jSuite)).thenReturn("e".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> expSvc.run(new AblationRequest(
                "jp-local", "resilience4j-graph-rag", null, "A6",
                WarmColdState.WARM, 1, 83L, 50, 50, 10, 10000, "run2", "STRUCTURED", "fixed", "fixed")));

        // Ephemeral (persist=false) export uses system temp outside outputRoot instead of leaving runs under outputRoot
        Path managedRoot = directory.resolve("managed-runs");
        var ephemeralExport = expSvc.export(managedRoot, new AblationRequest("jp-local", "javaparser-graph-rag", null, "A6",
                WarmColdState.WARM, 1, 83L, 50, 50, 10, 10000, "run3", "STRUCTURED", "fixed", "fixed", false),
                new AblationExperimentService.Dataset(suite, "e".repeat(64)), "f".repeat(40), false,
                reader.capture("jp-local"), reader.capture("jp-local"), List.of());
        Path exportedPath = Path.of(ephemeralExport.directory());
        try {
            assertFalse(exportedPath.startsWith(managedRoot), "Ephemeral export should not reside under outputRoot");
            assertFalse(Files.exists(managedRoot), "outputRoot must not be created for ephemeral exports");
        } finally {
            for (Path p : Files.walk(exportedPath).sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    @Test void allowsLocalAstraAliasForV2ControlSuiteWhileRejectingUnrelatedRepos() throws Exception {
        var runner = mock(AblationBenchmarkRunner.class);
        var invConfig = new ArmInvariantConfig("astra-local", "g1", "heuristic", 50, 10, 10000, 0,
                null, "a".repeat(40), "embed", null, null, WarmColdState.WARM, 0, 0, false);
        when(runner.runArms(any(), anyList(), any(), any())).thenReturn(
                new AblationSuiteReport("astra-control-path-complete-v2", "astra-local", invConfig, List.of()));
        when(runner.effectivePolicy(any(), anyList(), any(), any())).thenReturn(Map.of());

        var datasets = mock(BenchmarkDatasetProvider.class);
        var q = new BenchmarkQueryDefinition();
        q.setQueryId("CTL-LOC-CLASS");
        q.setQuery("Where is QueryIntentClassifier defined?");
        q.setRepositoryId("astra");
        var v2Suite = new BenchmarkSuite("astra-control-path-complete-v2", "", "2.1.0", "astra", List.of(q));
        when(datasets.getSuite("astra-control-path-complete-v2")).thenReturn(v2Suite);
        when(datasets.fingerprint(v2Suite)).thenReturn("e".repeat(64));

        var stateAstra = mock(com.shravan.astra.model.enrichment.RepositoryEnrichmentState.class);
        when(stateAstra.sparseGenerationId()).thenReturn("s1");
        when(stateAstra.callSitesGenerationId()).thenReturn("c1");
        when(stateAstra.graphGenerationId()).thenReturn("g1");
        when(stateAstra.commitSha()).thenReturn("a".repeat(40));
        when(stateAstra.sourceLocation()).thenReturn("https://github.com/shravan606756/ASTra.git");

        var stateJp = mock(com.shravan.astra.model.enrichment.RepositoryEnrichmentState.class);
        when(stateJp.sparseGenerationId()).thenReturn("s2");
        when(stateJp.callSitesGenerationId()).thenReturn("c2");
        when(stateJp.graphGenerationId()).thenReturn("g2");
        when(stateJp.commitSha()).thenReturn("b".repeat(40));
        when(stateJp.sourceLocation()).thenReturn("https://github.com/javaparser/javaparser.git");

        var states = mock(RepositoryEnrichmentStateStore.class);
        when(states.findByRepositoryId("astra-local")).thenReturn(Optional.of(stateAstra));
        when(states.findByRepositoryId("jp-local")).thenReturn(Optional.of(stateJp));
        when(states.getEffectiveStatus("astra-local", "s1")).thenReturn(
                com.shravan.astra.model.enrichment.EnrichmentStatus.READY);
        when(states.getEffectiveStatus("jp-local", "s2")).thenReturn(
                com.shravan.astra.model.enrichment.EnrichmentStatus.READY);

        var sparse = mock(LuceneGenerationStore.class);
        var provAstra = mock(com.shravan.astra.model.enrichment.Stage1Provenance.class);
        when(provAstra.sparseGenerationId()).thenReturn("s1");
        when(provAstra.commitSha()).thenReturn("a".repeat(40));
        when(provAstra.location()).thenReturn("https://github.com/shravan606756/ASTra.git");
        when(sparse.readActiveProvenance("astra-local")).thenReturn(Optional.of(provAstra));

        var provJp = mock(com.shravan.astra.model.enrichment.Stage1Provenance.class);
        when(provJp.sparseGenerationId()).thenReturn("s2");
        when(provJp.commitSha()).thenReturn("b".repeat(40));
        when(provJp.location()).thenReturn("https://github.com/javaparser/javaparser.git");
        when(sparse.readActiveProvenance("jp-local")).thenReturn(Optional.of(provJp));

        var calls = mock(CallSiteIndexStore.class);
        when(calls.inspectRepository("astra-local")).thenReturn(mock());
        var callMock = calls.inspectRepository("astra-local");
        when(callMock.isReady()).thenReturn(true);
        when(callMock.generationId()).thenReturn("c1");
        when(callMock.sparseGenerationId()).thenReturn("s1");
        when(callMock.revision()).thenReturn("a".repeat(40));

        when(calls.inspectRepository("jp-local")).thenReturn(mock());
        var jpCallMock = calls.inspectRepository("jp-local");
        when(jpCallMock.isReady()).thenReturn(true);
        when(jpCallMock.generationId()).thenReturn("c2");
        when(jpCallMock.sparseGenerationId()).thenReturn("s2");
        when(jpCallMock.revision()).thenReturn("b".repeat(40));

        var graphAstra = mock(com.shravan.astra.model.graph.GraphGenerationRecord.class);
        when(graphAstra.coherent()).thenReturn(true);
        when(graphAstra.generationId()).thenReturn("g1");
        when(graphAstra.sparseGenerationId()).thenReturn("s1");
        when(graphAstra.revision()).thenReturn("a".repeat(40));

        var graphJp = mock(com.shravan.astra.model.graph.GraphGenerationRecord.class);
        when(graphJp.coherent()).thenReturn(true);
        when(graphJp.generationId()).thenReturn("g2");
        when(graphJp.sparseGenerationId()).thenReturn("s2");
        when(graphJp.revision()).thenReturn("b".repeat(40));

        var graph = mock(CodeGraphStore.class);
        when(graph.getActiveGeneration("astra-local")).thenReturn(Optional.of(graphAstra));
        when(graph.getActiveGeneration("jp-local")).thenReturn(Optional.of(graphJp));

        var reader = new GenerationPin.Reader(states, sparse, calls, graph);
        var expSvc = new AblationExperimentService(runner, datasets, new RetrievalConfig(), reader,
                new ObjectMapper(), ".", directory.resolve("exports").toString(), "f".repeat(40));

        var req = new AblationRequest("astra-local", "astra-control-path-complete-v2", null, "A6,A9",
                WarmColdState.WARM, 1, 83L, 50, 50, 10, 10000, "astra-v2", "STRUCTURED", "policy", "fixed");
        var export = expSvc.run(req);
        assertEquals(1, export.comparisons());
        verify(runner).runArms(eq(v2Suite), anyList(), argThat(inv -> "astra-local".equals(inv.repositoryId())), any());

        IllegalArgumentException mismatch = assertThrows(IllegalArgumentException.class, () -> expSvc.run(
                new AblationRequest("jp-local", "astra-control-path-complete-v2", null, "A6",
                        WarmColdState.WARM, 1, 83L, 50, 50, 10, 10000, "bad-v2", "STRUCTURED", "policy", "fixed")));
        assertTrue(mismatch.getMessage().contains("Repository mismatch"), mismatch.getMessage());
    }
}
