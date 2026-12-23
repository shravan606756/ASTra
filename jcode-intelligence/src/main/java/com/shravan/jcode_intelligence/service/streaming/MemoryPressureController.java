package com.shravan.jcode_intelligence.service.streaming;

import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Stateful heap-pressure controller using hysteresis, minimum flush chunk floors,
 * flush cooldowns, and rate-limited warning logs to eliminate per-file micro-flush thrashing
 * without ever invoking {@code System.gc()}.
 */
public class MemoryPressureController {

    private static final Logger log = LoggerFactory.getLogger(MemoryPressureController.class);

    public enum FlushTrigger {
        NONE,
        MODERATE,
        CRITICAL
    }

    public record HeapSnapshot(long usedBytes, long maxBytes) {
        public long availableBytes() {
            return Math.max(0L, maxBytes - usedBytes);
        }

        public double availableFraction() {
            if (maxBytes <= 0L) {
                return 0.0;
            }
            return Math.max(0.0, Math.min(1.0, (double) availableBytes() / (double) maxBytes));
        }

        public static HeapSnapshot captureFromRuntime() {
            Runtime runtime = Runtime.getRuntime();
            long max = runtime.maxMemory();
            long used = runtime.totalMemory() - runtime.freeMemory();
            return new HeapSnapshot(used, max);
        }
    }

    public record PressureDecision(
            boolean shouldFlush,
            FlushTrigger trigger,
            boolean inPressure,
            HeapSnapshot snapshot) {
    }

    private final LargeRepoIndexingConfig config;
    private final Supplier<HeapSnapshot> heapSampler;
    private final Clock clock;

    private boolean inPressure = false;
    private boolean hasFlushed = false;
    private long lastFlushMillis = 0L;
    private boolean hasLogged = false;
    private long lastLogMillis = 0L;

    public MemoryPressureController(LargeRepoIndexingConfig config) {
        this(config, HeapSnapshot::captureFromRuntime, Clock.systemUTC());
    }

    public MemoryPressureController(
            LargeRepoIndexingConfig config,
            Supplier<HeapSnapshot> heapSampler,
            Clock clock) {
        this.config = config != null ? config : new LargeRepoIndexingConfig();
        this.heapSampler = Objects.requireNonNull(heapSampler, "heapSampler must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public HeapSnapshot sampleHeap() {
        HeapSnapshot sampled = heapSampler.get();
        return sampled != null ? sampled : HeapSnapshot.captureFromRuntime();
    }

    public boolean isInPressure() {
        return inPressure;
    }

    /**
     * Evaluates current JVM heap pressure and updates hysteresis state.
     *
     * @param bufferedChunks number of chunks currently held in the streaming buffer
     * @param queueSize      current size of downstream {@code EmbeddingQueue}
     * @param activeWorkers  current number of active worker tasks/permits in flight
     * @return pressure decision indicating whether an early flush should happen now
     */
    public PressureDecision evaluateFlush(int bufferedChunks, int queueSize, int activeWorkers) {
        HeapSnapshot snapshot = sampleHeap();
        double availFraction = snapshot.availableFraction();
        updateHysteresisState(availFraction);

        if (bufferedChunks <= 0) {
            return new PressureDecision(false, FlushTrigger.NONE, inPressure, snapshot);
        }

        long nowMillis = clock.millis();

        // Critical emergency relief overrides minimum batch size and cooldown
        if (availFraction < config.getCriticalPressureHeadroomFraction()) {
            hasFlushed = true;
            lastFlushMillis = nowMillis;
            logPressureWarnIfAllowed(nowMillis, FlushTrigger.CRITICAL, snapshot, bufferedChunks, queueSize, activeWorkers);
            return new PressureDecision(true, FlushTrigger.CRITICAL, inPressure, snapshot);
        }

        if (!inPressure) {
            return new PressureDecision(false, FlushTrigger.NONE, false, snapshot);
        }

        // Moderate pressure: require minimum chunk floor AND cooldown
        if (bufferedChunks < config.getMinPressureFlushChunks()) {
            return new PressureDecision(false, FlushTrigger.NONE, true, snapshot);
        }

        if (hasFlushed && (nowMillis - lastFlushMillis < config.getPressureFlushCooldownMs())) {
            return new PressureDecision(false, FlushTrigger.NONE, true, snapshot);
        }

        hasFlushed = true;
        lastFlushMillis = nowMillis;
        logPressureWarnIfAllowed(nowMillis, FlushTrigger.MODERATE, snapshot, bufferedChunks, queueSize, activeWorkers);
        return new PressureDecision(true, FlushTrigger.MODERATE, true, snapshot);
    }

    private void updateHysteresisState(double availFraction) {
        if (availFraction < config.getEnterPressureHeadroomFraction()) {
            inPressure = true;
        } else if (inPressure && availFraction > config.getExitPressureHeadroomFraction()) {
            inPressure = false;
        }
    }

    private void logPressureWarnIfAllowed(
            long nowMillis,
            FlushTrigger trigger,
            HeapSnapshot snapshot,
            int bufferedChunks,
            int queueSize,
            int activeWorkers) {
        if (hasLogged && (nowMillis - lastLogMillis < config.getPressureLogCooldownMs())) {
            return;
        }
        hasLogged = true;
        lastLogMillis = nowMillis;
        long availableMb = snapshot.availableBytes() / (1024L * 1024L);
        long maxMb = snapshot.maxBytes() / (1024L * 1024L);
        log.warn(
                "[STREAMING MEMORY PRESSURE FLUSH] trigger={} availableMb={} maxMb={} bufferedChunks={} queueSize={} activeWorkers={}",
                trigger, availableMb, maxMb, bufferedChunks, queueSize, activeWorkers);
    }
}
