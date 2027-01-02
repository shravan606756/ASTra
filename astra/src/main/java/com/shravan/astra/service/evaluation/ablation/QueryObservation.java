package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.model.benchmark.*;
import com.shravan.astra.llm.PromptContextResult;
import com.shravan.astra.service.RetrievalService.RetrievalDiagnostics;
import com.shravan.astra.service.evaluation.RetrievalEvaluator.EvidenceScore;
import com.shravan.astra.service.evaluation.RetrievalEvaluator;
import org.springframework.ai.document.Document;
import java.util.*;

/**
 * Per-query retrieval, ranking, prompt-delivery, latency, memory, and bounded read-only
 * stage-loss/pruning telemetry captured during an {@link EvaluationScope} ablation run.
 */
public record QueryObservation(
        int returnedDepth, int requestedDepth, int rawPoolSize, int candidateCount, int candidateCap, int rerankPairCount, long rerankMs,
        int deliveredCharacters, int estimatedTokens, int contextCharacters, int estimatedContextTokens, int requestedHops, int requestedTier,
        int effectiveHops, int effectiveTier, int effectiveCandidateLimit, int effectiveVisitLimit,
        com.shravan.astra.config.RetrievalConfig.EffectiveRetrievalPolicy effectivePolicy,
        ExpectedQueryPlan expectedPlan, ExpectedQueryPlan predictedPlan, Boolean planCorrect,
        Set<Integer> preHydrationAnswerIds, Set<Integer> postHydrationAnswerIds,
        Double preHydrationGraphRecall, Double postHydrationGraphRecall, Double postFusionRerankRecall,
        Set<Integer> fusionRerankEvidenceLoss, EvidenceScore fusionInput, EvidenceScore candidates, EvidenceScore ranked,
        EvidenceScore delivered, Map<Integer, StageHistory> candidateVsRankedVsDelivered,
        Map<String, Double> latencyMs, long usedHeapBytes, long sampledPeakHeapBytes,
        long estimatedGraphCacheBytes, int cachedSnapshots, boolean oversizedSnapshot,
        boolean degradedDenseFallback, boolean degradedSparseFallback, boolean rerankerFallback,
        boolean allEvidenceDepthCapped,
        GraphExecutionPath executionPath,
        GraphTraversalCounters graphTraversalCounters,
        HydrationMissCounters hydrationMissCounters,
        StructuralAdmissionCounters structuralAdmissionCounters) {
    /** Per-judgment membership across the candidate, ranked, and delivered stages. */
    public record StageHistory(boolean candidate, boolean ranked, boolean delivered) {}

    /** Execution backend used by graph traversal for a query ({@code NONE} when graph did not run). */
    public enum GraphExecutionPath {
        NONE,
        SNAPSHOT,
        TRAVERSAL_CACHE,
        SQL_FALLBACK
    }

    /** Bounded scalar counters for graph seed resolution and bounded traversal pruning. */
    public record GraphTraversalCounters(
            int intendedSeeds,
            int resolvedSeeds,
            int ambiguousSeeds,
            int missingSeeds,
            int prunedByThreshold,
            int prunedByFanOut,
            int prunedByVisitCap,
            int prunedByCandidateCap) {
        public static final GraphTraversalCounters ZERO = new GraphTraversalCounters(0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** Bounded scalar counters for query-time graph hit hydration drops. */
    public record HydrationMissCounters(
            int missingUuid,
            int missingDocument,
            int generationMismatch,
            int testProdFiltered) {
        public static final HydrationMissCounters ZERO = new HydrationMissCounters(0, 0, 0, 0);
    }

    /** Bounded scalar counters for structured admission rejections before reranking. */
    public record StructuralAdmissionCounters(
            int rejectedUnverifiedMode,
            int rejectedMethodRef,
            int rejectedUncorroboratedTier2,
            int rejectedAnchorMismatch,
            int rejectedUncertainPlan,
            int rejectedAdmissionCap) {
        public static final StructuralAdmissionCounters ZERO = new StructuralAdmissionCounters(0, 0, 0, 0, 0, 0);
    }

    @com.fasterxml.jackson.annotation.JsonProperty("candidateToRankingLoss")
    public Set<Integer> candidateToRankingLoss() {
        var lost = new TreeSet<>(candidates.answerIds());
        lost.removeAll(ranked.answerIds());
        return lost;
    }

    @com.fasterxml.jackson.annotation.JsonProperty("graphToRankingLoss")
    public Set<Integer> graphToRankingLoss() {
        var lost = new TreeSet<>(postHydrationAnswerIds);
        lost.removeAll(ranked.answerIds());
        return lost;
    }

    /** Answer IDs discovered before hydration ({@code P}) that did not survive hydration ({@code H}). */
    @com.fasterxml.jackson.annotation.JsonProperty("graphHydrationLoss")
    public Set<Integer> graphHydrationLoss() {
        var lost = new TreeSet<>(preHydrationAnswerIds);
        lost.removeAll(postHydrationAnswerIds);
        return lost;
    }

    /** Hydrated graph answer IDs ({@code H}) that were absent from the admitted candidate pool ({@code C}). */
    @com.fasterxml.jackson.annotation.JsonProperty("graphAdmissionLoss")
    public Set<Integer> graphAdmissionLoss() {
        var lost = new TreeSet<>(postHydrationAnswerIds);
        lost.removeAll(candidates.answerIds());
        return lost;
    }

    /** Hydrated and admitted graph answer IDs ({@code H ∩ C}) absent from ranked results ({@code R}). */
    @com.fasterxml.jackson.annotation.JsonProperty("graphRerankingLoss")
    public Set<Integer> graphRerankingLoss() {
        var lost = new TreeSet<>(postHydrationAnswerIds);
        lost.retainAll(candidates.answerIds());
        lost.removeAll(ranked.answerIds());
        return lost;
    }

    /** Hydrated and ranked graph answer IDs ({@code H ∩ R}) absent from prompt-delivered context ({@code D}). */
    @com.fasterxml.jackson.annotation.JsonProperty("graphDeliveryLoss")
    public Set<Integer> graphDeliveryLoss() {
        var lost = new TreeSet<>(postHydrationAnswerIds);
        lost.retainAll(ranked.answerIds());
        lost.removeAll(delivered.answerIds());
        return lost;
    }

    private static Double recall(Set<Integer> answers, Set<Integer> present) {
        return answers.isEmpty() ? null : answers.stream().filter(present::contains).count() / (double) answers.size();
    }

    /**
     * Aggregates stage-by-stage evidence scores, answer losses, planner match, timings, and heap
     * telemetry for a single evaluated query execution.
     */
    public static QueryObservation measure(RetrievalEvaluator evaluator, BenchmarkQueryDefinition query,
                                            RetrievalDiagnostics diag, List<Document> rankedDocs,
                                            PromptContextResult prompt, int tokens, EvaluationScope.Trace trace) {
        List<Document> pool = diag.rawDocuments() == null ? List.of() : diag.rawDocuments();
        var fusionInput = evaluator.scoreEvidence(query, List.copyOf(trace.fusionInput), null);
        var candidates = evaluator.scoreEvidence(query, pool, null);
        var ranked = evaluator.scoreEvidence(query, rankedDocs, null);
        var delivered = evaluator.scoreEvidence(query, prompt.suppliedDocuments(), prompt.renderedTriplets());
        var hydrated = evaluator.scoreEvidence(query, List.copyOf(trace.hydrated), null);
        Set<Integer> answers = new TreeSet<>();
        Set<Integer> discovered = new TreeSet<>();
        Map<Integer, StageHistory> history = new TreeMap<>();
        var chunks = query.getRelevantChunks();
        var hits = List.copyOf(trace.hits);
        for (int i = 0; chunks != null && i < chunks.size(); i++) {
            int id = i + 1;
            var chunk = chunks.get(i);
            if (chunk.getRelevance() < evaluator.getRelevanceThreshold()) continue;
            history.put(id, new StageHistory(candidates.evidenceIds().contains(id),
                    ranked.evidenceIds().contains(id), delivered.evidenceIds().contains(id)));
            if (chunk.getRole() != EvidenceRole.ANSWER) continue;
            answers.add(id);
            // Traversal has declaration metadata only. BODY can be verified only after hydration.
            for (var hit : hits) {
                var node = hit.node();
                if (matchesPreHydrationNode(node, chunk)) {
                    discovered.add(id);
                }
            }
        }
        Set<Integer> lost = new TreeSet<>(hydrated.answerIds());
        lost.addAll(fusionInput.answerIds());
        lost.addAll(candidates.answerIds());
        lost.removeAll(ranked.answerIds());
        Map<String, Double> stages = new TreeMap<>();
        for (String stage : List.of("dense", "sparse", "rrf", "parent", "callSite", "graphTraversal",
                "graphHydration", "admission", "promptAssembly", "endToEnd")) {
            stages.put(stage, trace.nanos.getOrDefault(stage, 0L) / 1e6);
        }
        stages.put("rerank", (double) diag.rerankingLatencyMs());
        stages.put("fusionRerank", stages.get("rrf") + stages.get("admission") + stages.get("rerank"));
        var expected = query.getExpectedPlan();
        var arm = EvaluationScope.current().arm;
        long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        trace.sampleHeap();
        boolean allEvidenceDepthCapped = history.size() > rankedDocs.size();
        var graphCounters = trace.graphCounters;
        return new QueryObservation(rankedDocs.size(), trace.requestedDepth, trace.rawPoolSize, pool.size(), trace.inputCap, trace.pairs,
                diag.rerankingLatencyMs(), prompt.promptText().length(), tokens,
                trace.renderedContextChars, (trace.renderedContextChars + 3) / 4,
                arm.isGraphEnabled() ? arm.getGraphMaxHops() : 0, arm.isGraphEnabled() ? arm.getGraphMaxTier() : 0,
                trace.hops, trace.tier, trace.traversalCandidateLimit, trace.traversalVisitLimit,
                trace.policy, expected, trace.plan,
                expected == null ? null : expected.equals(trace.plan), discovered, hydrated.answerIds(),
                recall(answers, discovered), recall(answers, hydrated.answerIds()), recall(answers, ranked.answerIds()),
                lost, fusionInput, candidates, ranked, delivered, history, stages, used, trace.heapHighWater,
                trace.graphCacheBytes, trace.cachedSnapshots, trace.graphSnapshotOversized,
                trace.degradedDenseFallback, trace.degradedSparseFallback, trace.rerankerFallback,
                allEvidenceDepthCapped,
                graphCounters.executionPath(),
                graphCounters.snapshotTraversal(),
                graphCounters.snapshotHydration(),
                graphCounters.snapshotAdmission());
    }

    private static boolean matchesPreHydrationNode(com.shravan.astra.model.graph.GraphNodeRecord node,
                                                   RelevantChunkDefinition chunk) {
        if (node == null || node.chunkId() == null || !node.chunkId().startsWith(chunk.getOwner() + "::")) {
            return false;
        }
        if (!Objects.equals(
                com.shravan.astra.util.DocumentIdGenerator.normalizeFilePath(node.filePath()),
                com.shravan.astra.util.DocumentIdGenerator.normalizeFilePath(chunk.getFilePath()))) {
            return false;
        }
        boolean typeMatches = Objects.equals(node.nodeType(), chunk.getChunkType());
        if (!typeMatches && "METHOD_FRAGMENT".equals(node.nodeType()) && chunk.getChunkType() != null) {
            String parentCallableId = node.logicalId();
            if ((parentCallableId == null || parentCallableId.isBlank()) && node.chunkId().contains("::METHOD_FRAGMENT::")) {
                parentCallableId = node.chunkId()
                        .replace("::METHOD_FRAGMENT::", "::")
                        .replaceAll("#fragment\\d+$", "");
            }
            if (parentCallableId == null
                    || !parentCallableId.contains("::" + chunk.getChunkType() + "::")) {
                return false;
            }
            String expectedCallablePrefix = chunk.getOwner() + "::" + chunk.getChunkType() + "::";
            if (!parentCallableId.startsWith(expectedCallablePrefix)) {
                return false;
            }
            if (chunk.getSignature() == null && !Objects.equals(chunk.getSymbol(), node.elementName())) {
                String expectedMember = chunk.getSymbol();
                String actualMember = parentCallableId.substring(expectedCallablePrefix.length());
                if (expectedMember == null || (!actualMember.equals(expectedMember)
                        && !actualMember.startsWith(expectedMember + "("))) {
                    return false;
                }
            }
            typeMatches = true;
        }
        if (!typeMatches) {
            return false;
        }
        if (chunk.getSignature() != null) {
            if (!chunk.getSignature().equals(node.identityKey())) {
                return false;
            }
        } else if (!"METHOD_FRAGMENT".equals(node.nodeType())
                && !Objects.equals(chunk.getSymbol(), node.elementName())) {
            return false;
        }
        return chunk.getStartLine() == null
                || (node.startLine() <= chunk.getEndLine() && node.endLine() >= chunk.getStartLine());
    }
}
