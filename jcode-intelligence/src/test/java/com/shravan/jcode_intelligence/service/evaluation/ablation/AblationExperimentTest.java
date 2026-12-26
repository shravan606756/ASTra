package com.shravan.jcode_intelligence.service.evaluation.ablation;

import com.shravan.jcode_intelligence.service.*;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationReport.*;
import com.shravan.jcode_intelligence.config.*;
import com.shravan.jcode_intelligence.llm.*;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.benchmark.*;
import com.shravan.jcode_intelligence.controller.BenchmarkController;
import com.shravan.jcode_intelligence.cli.commands.BenchmarkCommand;
import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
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
        var rc = new RetrievalConfig();
        var options = new AblationRunOptions(1, 0, 75, true, false, RetrievalConfig.HeuristicRankingMode.LEGACY);
        try (var scope = new EvaluationScope(options, 5, 150, 0)) {
            scope.select(AblationArm.A6, 0.5);
            assertTrue(EvaluationScope.rankOnly());
            assertFalse(rc.isGraphEnabled());
            assertTrue(rc.isCallSitesEnabled());
            var plan = new com.shravan.jcode_intelligence.model.StructuralQueryPlan("q", QueryIntent.RELATIONSHIP, List.of(), List.of());
            assertTrue(rc.resolveEffectivePolicy(plan, RetrievalStrategy.HYBRID, 75, 50).callSitesPermitted());
            scope.select(AblationArm.A9, 0.5);
            assertEquals(2, rc.getGraphMaxTier());
            assertEquals(2, rc.getGraphMaxHops());
            assertTrue(rc.isGraphEnabled());
        }
        assertFalse(EvaluationScope.rankOnly());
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

        var state = mock(com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState.class);
        when(state.sparseGenerationId()).thenReturn("s1");
        when(state.callSitesGenerationId()).thenReturn("c1");
        when(state.graphGenerationId()).thenReturn("g1");
        when(state.commitSha()).thenReturn("a".repeat(40));
        when(state.sourceLocation()).thenReturn("https://github.com/javaparser/javaparser.git");
        var states = mock(RepositoryEnrichmentStateStore.class);
        when(states.findByRepositoryId("jp-local")).thenReturn(Optional.of(state));
        when(states.getEffectiveStatus("jp-local", "s1")).thenReturn(
                com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.READY);

        var sparse = mock(LuceneGenerationStore.class);
        var prov = mock(com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance.class);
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

        var graphRecord = mock(com.shravan.jcode_intelligence.graph.GraphGenerationRecord.class);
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
}
