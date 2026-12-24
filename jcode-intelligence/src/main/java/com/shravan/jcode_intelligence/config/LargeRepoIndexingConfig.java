package com.shravan.jcode_intelligence.config;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration for the large-repository streaming indexing pipeline.
 *
 * <p>Controls the base and maximum chunk pass sizing for streaming waves when indexing
 * repositories classified as LARGE, as well as the memory-pressure hysteresis thresholds
 * and flush cooldown intervals.
 */
@Configuration
public class LargeRepoIndexingConfig {

    /**
     * Base chunk batch size accumulated per streaming wave in the LARGE repository pipeline.
     * Default is 2000 chunks.
     */
    @Value("${astra.indexing.large-repo.batch-size:2000}")
    private int batchSize = 2000;

    /**
     * Hard upper cap on dynamically calculated streaming pass size in chunks.
     * Prevents multi-gigabyte heaps from buffering tens of thousands of chunks in one wave.
     */
    @Value("${astra.indexing.large-repo.max-pass-chunks:4000}")
    private int maxPassChunks = 4000;

    /**
     * Legacy/baseline safety headroom fraction of max heap for memory relief flushes (0.25 default in code).
     */
    private double safetyHeadroomFraction = 0.25;
    private boolean safetyHeadroomFractionConfigured;

    @Value("${astra.indexing.large-repo.safety-headroom-fraction:#{null}}")
    void configureSafetyHeadroomFraction(Double value) {
        if (value != null) {
            setSafetyHeadroomFraction(value);
        }
    }

    /**
     * Fraction of max heap below which moderate memory pressure mode is entered.
     */
    private double enterPressureHeadroomFraction = 0.35;
    private boolean enterPressureHeadroomFractionConfigured;

    @Value("${astra.indexing.large-repo.enter-pressure-headroom-fraction:#{null}}")
    void configureEnterPressureHeadroomFraction(Double value) {
        if (value != null) {
            setEnterPressureHeadroomFraction(value);
        }
    }

    /**
     * Fraction of max heap above which moderate memory pressure mode is exited (hysteresis band).
     */
    private double exitPressureHeadroomFraction = 0.45;
    private boolean exitPressureHeadroomFractionConfigured;

    @Value("${astra.indexing.large-repo.exit-pressure-headroom-fraction:#{null}}")
    void configureExitPressureHeadroomFraction(Double value) {
        if (value != null) {
            setExitPressureHeadroomFraction(value);
        }
    }

    /**
     * Fraction of max heap below which critical memory pressure overrides batch floors and cooldowns.
     */
    private double criticalPressureHeadroomFraction = 0.10;
    private boolean criticalPressureHeadroomFractionConfigured;

    @Value("${astra.indexing.large-repo.critical-pressure-headroom-fraction:#{null}}")
    void configureCriticalPressureHeadroomFraction(Double value) {
        if (value != null) {
            setCriticalPressureHeadroomFraction(value);
        }
    }

    /**
     * Minimum buffered chunk floor required before flushing under moderate pressure.
     */
    @Value("${astra.indexing.large-repo.min-pressure-flush-chunks:100}")
    private int minPressureFlushChunks = 100;

    /**
     * Minimum elapsed milliseconds between consecutive moderate-pressure flushes.
     */
    @Value("${astra.indexing.large-repo.pressure-flush-cooldown-ms:2000}")
    private long pressureFlushCooldownMs = 2000L;

    /**
     * Minimum elapsed milliseconds between rate-limited memory-pressure WARN log lines.
     */
    @Value("${astra.indexing.large-repo.pressure-log-cooldown-ms:5000}")
    private long pressureLogCooldownMs = 5000L;

    public LargeRepoIndexingConfig() {
    }

    public LargeRepoIndexingConfig(int batchSize) {
        this.batchSize = batchSize;
        validate();
    }

    public LargeRepoIndexingConfig(int batchSize, double safetyHeadroomFraction) {
        this.batchSize = batchSize;
        this.safetyHeadroomFraction = safetyHeadroomFraction;
        this.safetyHeadroomFractionConfigured = true;
        validate();
    }

    @PostConstruct
    public void validate() {
        if (batchSize <= 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.batch-size must be positive, got: " + batchSize);
        }
        if (maxPassChunks <= 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.max-pass-chunks must be positive, got: " + maxPassChunks);
        }
        if (Double.isNaN(safetyHeadroomFraction) || safetyHeadroomFraction <= 0.0 || safetyHeadroomFraction >= 1.0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.safety-headroom-fraction must be in (0, 1), got: " + safetyHeadroomFraction);
        }
        double effectiveCritical = getCriticalPressureHeadroomFraction();
        double effectiveEnter = getEnterPressureHeadroomFraction();
        double effectiveExit = getExitPressureHeadroomFraction();
        if (Double.isNaN(effectiveCritical)
                || effectiveCritical <= 0.0
                || effectiveCritical >= 1.0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.critical-pressure-headroom-fraction must be in (0, 1), got: "
                            + effectiveCritical);
        }
        if (Double.isNaN(effectiveEnter)
                || effectiveEnter <= effectiveCritical
                || effectiveEnter >= 1.0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.enter-pressure-headroom-fraction must be in (critical, 1), got: "
                            + effectiveEnter);
        }
        if (Double.isNaN(effectiveExit)
                || effectiveExit < effectiveEnter
                || effectiveExit >= 1.0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.exit-pressure-headroom-fraction must be in [enter, 1), got: "
                            + effectiveExit);
        }
        if (minPressureFlushChunks <= 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.min-pressure-flush-chunks must be positive, got: "
                            + minPressureFlushChunks);
        }
        if (pressureFlushCooldownMs < 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.pressure-flush-cooldown-ms must be non-negative, got: "
                            + pressureFlushCooldownMs);
        }
        if (pressureLogCooldownMs < 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.pressure-log-cooldown-ms must be non-negative, got: "
                            + pressureLogCooldownMs);
        }
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.batch-size must be positive, got: " + batchSize);
        }
        this.batchSize = batchSize;
    }

    public int getMaxPassChunks() {
        return maxPassChunks;
    }

    public void setMaxPassChunks(int maxPassChunks) {
        if (maxPassChunks <= 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.max-pass-chunks must be positive, got: " + maxPassChunks);
        }
        this.maxPassChunks = maxPassChunks;
    }

    public double getSafetyHeadroomFraction() {
        return safetyHeadroomFraction;
    }

    public void setSafetyHeadroomFraction(double safetyHeadroomFraction) {
        if (Double.isNaN(safetyHeadroomFraction) || safetyHeadroomFraction <= 0.0 || safetyHeadroomFraction >= 1.0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.safety-headroom-fraction must be in (0, 1), got: " + safetyHeadroomFraction);
        }
        this.safetyHeadroomFraction = safetyHeadroomFraction;
        this.safetyHeadroomFractionConfigured = true;
    }

    public double getEnterPressureHeadroomFraction() {
        return safetyHeadroomFractionConfigured && !enterPressureHeadroomFractionConfigured
                ? safetyHeadroomFraction : enterPressureHeadroomFraction;
    }

    public void setEnterPressureHeadroomFraction(double enterPressureHeadroomFraction) {
        if (Double.isNaN(enterPressureHeadroomFraction)
                || enterPressureHeadroomFraction <= 0.0
                || enterPressureHeadroomFraction >= 1.0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.enter-pressure-headroom-fraction must be in (0, 1), got: "
                            + enterPressureHeadroomFraction);
        }
        this.enterPressureHeadroomFraction = enterPressureHeadroomFraction;
        this.enterPressureHeadroomFractionConfigured = true;
    }

    public double getExitPressureHeadroomFraction() {
        if (safetyHeadroomFractionConfigured && !enterPressureHeadroomFractionConfigured
                && !exitPressureHeadroomFractionConfigured) {
            double effectiveEnter = getEnterPressureHeadroomFraction();
            return effectiveEnter + Math.min(0.10, (1.0 - effectiveEnter) * 0.5);
        }
        return exitPressureHeadroomFraction;
    }

    public void setExitPressureHeadroomFraction(double exitPressureHeadroomFraction) {
        if (Double.isNaN(exitPressureHeadroomFraction)
                || exitPressureHeadroomFraction <= 0.0
                || exitPressureHeadroomFraction >= 1.0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.exit-pressure-headroom-fraction must be in (0, 1), got: "
                            + exitPressureHeadroomFraction);
        }
        this.exitPressureHeadroomFraction = exitPressureHeadroomFraction;
        this.exitPressureHeadroomFractionConfigured = true;
    }

    public double getCriticalPressureHeadroomFraction() {
        if (safetyHeadroomFractionConfigured && !enterPressureHeadroomFractionConfigured
                && !criticalPressureHeadroomFractionConfigured) {
            double effectiveEnter = getEnterPressureHeadroomFraction();
            if (criticalPressureHeadroomFraction >= effectiveEnter) {
                return Math.min(criticalPressureHeadroomFraction, effectiveEnter * 0.5);
            }
        }
        return criticalPressureHeadroomFraction;
    }

    public void setCriticalPressureHeadroomFraction(double criticalPressureHeadroomFraction) {
        if (Double.isNaN(criticalPressureHeadroomFraction)
                || criticalPressureHeadroomFraction <= 0.0
                || criticalPressureHeadroomFraction >= 1.0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.critical-pressure-headroom-fraction must be in (0, 1), got: "
                            + criticalPressureHeadroomFraction);
        }
        this.criticalPressureHeadroomFraction = criticalPressureHeadroomFraction;
        this.criticalPressureHeadroomFractionConfigured = true;
    }

    public int getMinPressureFlushChunks() {
        return minPressureFlushChunks;
    }

    public void setMinPressureFlushChunks(int minPressureFlushChunks) {
        if (minPressureFlushChunks <= 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.min-pressure-flush-chunks must be positive, got: "
                            + minPressureFlushChunks);
        }
        this.minPressureFlushChunks = minPressureFlushChunks;
    }

    public long getPressureFlushCooldownMs() {
        return pressureFlushCooldownMs;
    }

    public void setPressureFlushCooldownMs(long pressureFlushCooldownMs) {
        if (pressureFlushCooldownMs < 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.pressure-flush-cooldown-ms must be non-negative, got: "
                            + pressureFlushCooldownMs);
        }
        this.pressureFlushCooldownMs = pressureFlushCooldownMs;
    }

    public long getPressureLogCooldownMs() {
        return pressureLogCooldownMs;
    }

    public void setPressureLogCooldownMs(long pressureLogCooldownMs) {
        if (pressureLogCooldownMs < 0) {
            throw new IllegalArgumentException(
                    "astra.indexing.large-repo.pressure-log-cooldown-ms must be non-negative, got: "
                            + pressureLogCooldownMs);
        }
        this.pressureLogCooldownMs = pressureLogCooldownMs;
    }
}
