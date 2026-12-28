package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.model.benchmark.ExpectedQueryPlan;
import org.springframework.ai.document.Document;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Explicitly propagated only to retrieval tasks submitted by the evaluation thread. */
public final class EvaluationScope implements AutoCloseable {
    private static final ThreadLocal<EvaluationScope> CURRENT = new ThreadLocal<>();
    private final EvaluationScope previous;

    public final AblationRunOptions options;
    public final int docs;
    public final int chars;
    public final int reserve;
    public AblationArm arm;
    String graphGeneration;
    public double threshold;
    public Trace trace;

    /**
     * Returns {@code true} only when an active evaluation scope explicitly opts into isolated
     * rank-only {@code LEGACY} scoring ({@code options.legacyRankOnly() == true} and
     * {@code options.scoringMode() == LEGACY}). Production-faithful {@code LEGACY} runs return
     * {@code false}.
     */
    public static boolean rankOnly() {
        EvaluationScope scope = current();
        return scope != null
                && scope.options.legacyRankOnly()
                && scope.options.scoringMode()
                        == com.shravan.astra.config.RetrievalConfig.HeuristicRankingMode.LEGACY;
    }

    public static final class Trace {
        public volatile int requestedDepth;
        public int rawPoolSize;
        public int renderedContextChars;
        public boolean graphSnapshotOversized;
        public volatile int traversalCandidateLimit;
        public volatile int traversalVisitLimit;
        public int inputCap;
        public long graphCacheBytes;
        public int cachedSnapshots;
        public final Map<String, Long> nanos = new ConcurrentHashMap<>();
        public final List<com.shravan.astra.model.graph.GraphTraversalHit> hits = Collections.synchronizedList(new ArrayList<>());
        public final List<Document> hydrated = Collections.synchronizedList(new ArrayList<>());
        public final List<Document> fusionInput = Collections.synchronizedList(new ArrayList<>());
        public volatile ExpectedQueryPlan plan;
        public volatile int hops;
        public volatile int tier;
        public volatile int pairs;
        public volatile com.shravan.astra.config.RetrievalConfig.EffectiveRetrievalPolicy policy;
        public long heapHighWater;
        public boolean degradedDenseFallback;
        public boolean degradedSparseFallback;
        public boolean rerankerFallback;
        public final GraphTraceCounters graphCounters = new GraphTraceCounters();

        public void sampleHeap() {
            Runtime jvm = Runtime.getRuntime();
            heapHighWater = Math.max(heapHighWater, jvm.totalMemory() - jvm.freeMemory());
        }
    }

    /**
     * Thread-safe, strictly bounded per-query counters covering graph execution path, seed
     * resolution, traversal pruning, hydration misses, and structured admission rejections.
     * Each query owns a fresh instance inside its {@link Trace}; no mutable state is shared
     * across concurrent queries.
     */
    public static final class GraphTraceCounters {
        private final AtomicReference<QueryObservation.GraphExecutionPath> executionPath =
                new AtomicReference<>(QueryObservation.GraphExecutionPath.NONE);
        private final AtomicInteger intendedSeeds = new AtomicInteger();
        private final AtomicInteger resolvedSeeds = new AtomicInteger();
        private final AtomicInteger ambiguousSeeds = new AtomicInteger();
        private final AtomicInteger missingSeeds = new AtomicInteger();
        private final AtomicInteger prunedByThreshold = new AtomicInteger();
        private final AtomicInteger prunedByFanOut = new AtomicInteger();
        private final AtomicInteger prunedByVisitCap = new AtomicInteger();
        private final AtomicInteger prunedByCandidateCap = new AtomicInteger();
        private final AtomicInteger missingUuid = new AtomicInteger();
        private final AtomicInteger missingDocument = new AtomicInteger();
        private final AtomicInteger generationMismatch = new AtomicInteger();
        private final AtomicInteger testProdFiltered = new AtomicInteger();
        private final AtomicInteger rejectedUnverifiedMode = new AtomicInteger();
        private final AtomicInteger rejectedMethodRef = new AtomicInteger();
        private final AtomicInteger rejectedUncorroboratedTier2 = new AtomicInteger();
        private final AtomicInteger rejectedAnchorMismatch = new AtomicInteger();
        private final AtomicInteger rejectedUncertainPlan = new AtomicInteger();
        private final AtomicInteger rejectedAdmissionCap = new AtomicInteger();

        /**
         * Records an execution path using deterministic precedence so multi-policy queries
         * surface the most degraded path actually executed:
         * {@code SQL_FALLBACK > SNAPSHOT > TRAVERSAL_CACHE > NONE}.
         */
        public void recordExecutionPath(QueryObservation.GraphExecutionPath path) {
            if (path == null) {
                return;
            }
            executionPath.accumulateAndGet(path, (current, incoming) ->
                    pathPrecedence(incoming) > pathPrecedence(current) ? incoming : current);
        }

        private static int pathPrecedence(QueryObservation.GraphExecutionPath path) {
            return switch (path) {
                case NONE -> 0;
                case TRAVERSAL_CACHE -> 1;
                case SNAPSHOT -> 2;
                case SQL_FALLBACK -> 3;
            };
        }

        public void addIntendedSeeds(int delta) { addNonNegative(intendedSeeds, delta); }
        public void addResolvedSeeds(int delta) { addNonNegative(resolvedSeeds, delta); }
        public void addAmbiguousSeeds(int delta) { addNonNegative(ambiguousSeeds, delta); }
        public void addMissingSeeds(int delta) { addNonNegative(missingSeeds, delta); }
        public void addPrunedByThreshold(int delta) { addNonNegative(prunedByThreshold, delta); }
        public void addPrunedByFanOut(int delta) { addNonNegative(prunedByFanOut, delta); }
        public void addPrunedByVisitCap(int delta) { addNonNegative(prunedByVisitCap, delta); }
        public void addPrunedByCandidateCap(int delta) { addNonNegative(prunedByCandidateCap, delta); }
        public void addMissingUuid(int delta) { addNonNegative(missingUuid, delta); }
        public void addMissingDocument(int delta) { addNonNegative(missingDocument, delta); }
        public void addGenerationMismatch(int delta) { addNonNegative(generationMismatch, delta); }
        public void addTestProdFiltered(int delta) { addNonNegative(testProdFiltered, delta); }
        public void addRejectedUnverifiedMode(int delta) { addNonNegative(rejectedUnverifiedMode, delta); }
        public void addRejectedMethodRef(int delta) { addNonNegative(rejectedMethodRef, delta); }
        public void addRejectedUncorroboratedTier2(int delta) { addNonNegative(rejectedUncorroboratedTier2, delta); }
        public void addRejectedAnchorMismatch(int delta) { addNonNegative(rejectedAnchorMismatch, delta); }
        public void addRejectedUncertainPlan(int delta) { addNonNegative(rejectedUncertainPlan, delta); }
        public void addRejectedAdmissionCap(int delta) { addNonNegative(rejectedAdmissionCap, delta); }

        public QueryObservation.GraphExecutionPath executionPath() {
            return executionPath.get();
        }

        public QueryObservation.GraphTraversalCounters snapshotTraversal() {
            return new QueryObservation.GraphTraversalCounters(
                    intendedSeeds.get(), resolvedSeeds.get(), ambiguousSeeds.get(), missingSeeds.get(),
                    prunedByThreshold.get(), prunedByFanOut.get(), prunedByVisitCap.get(), prunedByCandidateCap.get());
        }

        public QueryObservation.HydrationMissCounters snapshotHydration() {
            return new QueryObservation.HydrationMissCounters(
                    missingUuid.get(), missingDocument.get(), generationMismatch.get(), testProdFiltered.get());
        }

        public QueryObservation.StructuralAdmissionCounters snapshotAdmission() {
            return new QueryObservation.StructuralAdmissionCounters(
                    rejectedUnverifiedMode.get(), rejectedMethodRef.get(), rejectedUncorroboratedTier2.get(),
                    rejectedAnchorMismatch.get(), rejectedUncertainPlan.get(), rejectedAdmissionCap.get());
        }

        private static void addNonNegative(AtomicInteger target, int delta) {
            if (delta > 0) {
                target.addAndGet(delta);
            }
        }
    }

    public EvaluationScope(AblationRunOptions options, int docs, int chars, int reserve) {
        this.options = options;
        this.docs = docs;
        this.chars = chars;
        this.reserve = reserve;
        previous = current();
        CURRENT.set(this);
    }

    public static EvaluationScope current() { return CURRENT.get(); }
    public static Trace trace() { return current() == null ? null : current().trace; }

    public static AblationRunOptions.Mechanisms mechanisms() {
        return current() == null ? DEFAULTS : current().mechanisms;
    }

    private static final AblationRunOptions.Mechanisms DEFAULTS = AblationRunOptions.Mechanisms.forArm(AblationArm.A9);
    private AblationRunOptions.Mechanisms mechanisms = DEFAULTS;

    public void select(AblationArm selected, double minScore) {
        arm = selected;
        mechanisms = AblationRunOptions.Mechanisms.forArm(selected);
        threshold = minScore;
        trace = null;
    }

    @Override public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }

    /** Snapshot the request before asynchronous completion, including exceptional timeouts. */
    public record Snapshot(AblationRunOptions options, int docs, int chars, int reserve,
                           AblationArm arm, double threshold, Trace trace) {
        /**
         * Forks a worker {@link EvaluationScope} from this snapshot, preserving {@code null} arm
         * and default mechanisms for observation-only scopes.
         */
        public EvaluationScope fork() {
            var worker = new EvaluationScope(options, docs, chars, reserve);
            if (arm != null) {
                worker.select(arm, threshold);
            } else {
                worker.threshold = threshold;
            }
            worker.trace = trace;
            return worker;
        }
    }

    public static Snapshot snapshot() {
        var scope = current();
        return scope == null ? null : new Snapshot(scope.options, scope.docs, scope.chars, scope.reserve,
                scope.arm, scope.threshold, scope.trace);
    }

    /**
     * Wraps {@code work} so it executes under a forked snapshot of the caller's {@link EvaluationScope}
     * and closes the worker scope cleanly on completion.
     */
    public static <T> Supplier<T> propagate(Supplier<T> work) {
        var caller = snapshot();
        if (caller == null) return work;
        return () -> {
            try (var worker = caller.fork()) {
                return work.get();
            }
        };
    }

    public static void fusionInput(List<Document> docs) {
        Trace trace = trace();
        if (trace != null && docs != null) trace.fusionInput.addAll(docs);
    }

    public static <T> T timed(String stage, Supplier<T> work) {
        Trace trace = trace();
        if (trace == null) return work.get();
        long start = System.nanoTime();
        try {
            return work.get();
        } finally {
            trace.nanos.merge(stage, System.nanoTime() - start, Long::sum);
        }
    }
}
