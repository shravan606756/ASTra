package com.shravan.jcode_intelligence.service.evaluation.ablation;

import com.shravan.jcode_intelligence.model.benchmark.ExpectedQueryPlan;
import org.springframework.ai.document.Document;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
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

    /** LEGACY is an evaluation-only request for rank-only graph fusion. */
    public static boolean rankOnly() {
        return current() != null && current().options.scoringMode()
                == com.shravan.jcode_intelligence.config.RetrievalConfig.HeuristicRankingMode.LEGACY;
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
        public final List<com.shravan.jcode_intelligence.graph.GraphTraversalHit> hits = Collections.synchronizedList(new ArrayList<>());
        public final List<Document> hydrated = Collections.synchronizedList(new ArrayList<>());
        public final List<Document> fusionInput = Collections.synchronizedList(new ArrayList<>());
        public volatile ExpectedQueryPlan plan;
        public volatile int hops;
        public volatile int tier;
        public volatile int pairs;
        public volatile com.shravan.jcode_intelligence.config.RetrievalConfig.EffectiveRetrievalPolicy policy;
        public long heapHighWater;
        public boolean degradedDenseFallback;
        public boolean degradedSparseFallback;
        public boolean rerankerFallback;

        public void sampleHeap() {
            Runtime jvm = Runtime.getRuntime();
            heapHighWater = Math.max(heapHighWater, jvm.totalMemory() - jvm.freeMemory());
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
