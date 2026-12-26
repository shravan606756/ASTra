package com.shravan.jcode_intelligence.service.streaming;

import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MemoryPressureControllerTest {

    private static final long MAX_BYTES = 1_000L * 1024L * 1024L;

    private static MemoryPressureController.HeapSnapshot heapWithAvailablePercent(double pct) {
        long avail = Math.round(MAX_BYTES * pct);
        long used = MAX_BYTES - avail;
        return new MemoryPressureController.HeapSnapshot(used, MAX_BYTES);
    }

    private static Clock mutableClock(AtomicLong millis) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.of("UTC");
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(millis.get());
            }

            @Override
            public long millis() {
                return millis.get();
            }
        };
    }

    @Test
    void legacySafetyThresholdControlsPressureWhenReplacementIsUnset() {
        LargeRepoIndexingConfig config = new LargeRepoIndexingConfig();
        config.setSafetyHeadroomFraction(0.50);
        MemoryPressureController controller = new MemoryPressureController(
                config, () -> heapWithAvailablePercent(0.40), mutableClock(new AtomicLong(10_000)));
        assertTrue(controller.evaluateFlush(100, 0, 0).shouldFlush());
        assertEquals(0.60, config.getExitPressureHeadroomFraction(), 0.0001);
        config.setEnterPressureHeadroomFraction(0.35);
        assertEquals(0.35, config.getEnterPressureHeadroomFraction(), 0.0001);
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.10, 0.50, 0.98})
    @DisplayName("Legacy-only safetyHeadroomFraction produces strictly ordered 0 < critical < enter < exit < 1")
    void legacyOnlySafetyHeadroomDerivesCoherentOrderedThresholds(double legacyHeadroom) {
        LargeRepoIndexingConfig viaSetter = new LargeRepoIndexingConfig();
        viaSetter.setSafetyHeadroomFraction(legacyHeadroom);
        viaSetter.validate();

        double critical = viaSetter.getCriticalPressureHeadroomFraction();
        double enter = viaSetter.getEnterPressureHeadroomFraction();
        double exit = viaSetter.getExitPressureHeadroomFraction();
        assertTrue(0.0 < critical && critical < enter && enter < exit && exit < 1.0,
                String.format("Expected 0 < critical (%s) < enter (%s) < exit (%s) < 1", critical, enter, exit));
        assertEquals(legacyHeadroom, enter, 1e-9);

        LargeRepoIndexingConfig viaCtor = new LargeRepoIndexingConfig(2000, legacyHeadroom);
        assertEquals(enter, viaCtor.getEnterPressureHeadroomFraction(), 1e-9);
        assertEquals(exit, viaCtor.getExitPressureHeadroomFraction(), 1e-9);
        assertEquals(critical, viaCtor.getCriticalPressureHeadroomFraction(), 1e-9);

        new ApplicationContextRunner()
                .withUserConfiguration(LargeRepoIndexingConfig.class)
                .withPropertyValues("astra.indexing.large-repo.safety-headroom-fraction=" + legacyHeadroom)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    LargeRepoIndexingConfig bound = context.getBean(LargeRepoIndexingConfig.class);
                    assertEquals(legacyHeadroom, bound.getEnterPressureHeadroomFraction(), 1e-9);
                    assertTrue(bound.getCriticalPressureHeadroomFraction() < bound.getEnterPressureHeadroomFraction());
                    assertTrue(bound.getExitPressureHeadroomFraction() > bound.getEnterPressureHeadroomFraction());
                    assertTrue(bound.getExitPressureHeadroomFraction() < 1.0);
                });
    }

    @Test
    @DisplayName("Explicitly configured conflicting enter/exit/critical thresholds still fail strict validation")
    void explicitConflictingReplacementThresholdsFailValidation() {
        LargeRepoIndexingConfig enterNotAboveCritical = new LargeRepoIndexingConfig();
        enterNotAboveCritical.setCriticalPressureHeadroomFraction(0.30);
        enterNotAboveCritical.setEnterPressureHeadroomFraction(0.25);
        assertThrows(IllegalArgumentException.class, enterNotAboveCritical::validate);

        LargeRepoIndexingConfig exitBelowEnter = new LargeRepoIndexingConfig();
        exitBelowEnter.setEnterPressureHeadroomFraction(0.50);
        exitBelowEnter.setExitPressureHeadroomFraction(0.45);
        assertThrows(IllegalArgumentException.class, exitBelowEnter::validate);

        LargeRepoIndexingConfig legacyPlusConflictingCritical = new LargeRepoIndexingConfig();
        legacyPlusConflictingCritical.setSafetyHeadroomFraction(0.20);
        legacyPlusConflictingCritical.setCriticalPressureHeadroomFraction(0.20);
        assertThrows(IllegalArgumentException.class, legacyPlusConflictingCritical::validate);
    }

    @Test
    void propertyBindingDistinguishesExplicitThresholdsFromDefaults() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(LargeRepoIndexingConfig.class)
                .withPropertyValues("astra.indexing.large-repo.safety-headroom-fraction=0.50");
        runner.run(context -> {
            LargeRepoIndexingConfig config = context.getBean(LargeRepoIndexingConfig.class);
            assertEquals(0.50, config.getEnterPressureHeadroomFraction());
            assertEquals(0.60, config.getExitPressureHeadroomFraction(), 0.0001);
        });
        runner.withPropertyValues("astra.indexing.large-repo.enter-pressure-headroom-fraction=0.35",
                        "astra.indexing.large-repo.exit-pressure-headroom-fraction=0.45")
                .run(context -> {
                    LargeRepoIndexingConfig config = context.getBean(LargeRepoIndexingConfig.class);
                    assertEquals(0.35, config.getEnterPressureHeadroomFraction());
                    assertEquals(0.45, config.getExitPressureHeadroomFraction());
                });
    }

    @Test
    @DisplayName("Sustained 31% available heap with 4 chunks per file does not flush repeatedly")
    void memoryPressureDoesNotFlushFourChunksRepeatedly() {
        LargeRepoIndexingConfig config = new LargeRepoIndexingConfig();
        AtomicLong now = new AtomicLong(10_000L);
        MemoryPressureController controller = new MemoryPressureController(
                config,
                () -> heapWithAvailablePercent(0.31),
                mutableClock(now));

        for (int file = 0; file < 20; file++) {
            MemoryPressureController.PressureDecision decision = controller.evaluateFlush(4, 0, 2);
            assertFalse(decision.shouldFlush(),
                    "4 buffered chunks at 31% headroom must not trigger micro-flush thrashing");
            assertTrue(decision.inPressure(), "31% headroom should enter moderate pressure");
            now.addAndGet(500);
        }
    }

    @Test
    @DisplayName("Moderate pressure waits until buffered chunks reach minPressureFlushChunks (100)")
    void pressureFlushRespectsMinimumBatchSize() {
        LargeRepoIndexingConfig config = new LargeRepoIndexingConfig();
        AtomicLong now = new AtomicLong(10_000L);
        MemoryPressureController controller = new MemoryPressureController(
                config,
                () -> heapWithAvailablePercent(0.30),
                mutableClock(now));

        assertFalse(controller.evaluateFlush(99, 10, 2).shouldFlush(),
                "99 buffered chunks must not flush under moderate pressure");

        MemoryPressureController.PressureDecision atFloor = controller.evaluateFlush(100, 10, 2);
        assertTrue(atFloor.shouldFlush(), "100 buffered chunks must flush under moderate pressure");
        assertEquals(MemoryPressureController.FlushTrigger.MODERATE, atFloor.trigger());
    }

    @Test
    @DisplayName("Dropping below 10% available heap flushes even a small non-empty buffer immediately")
    void criticalPressureOverridesMinimumBatchSize() {
        LargeRepoIndexingConfig config = new LargeRepoIndexingConfig();
        AtomicLong now = new AtomicLong(10_000L);
        AtomicReference<MemoryPressureController.HeapSnapshot> heap =
                new AtomicReference<>(heapWithAvailablePercent(0.30));

        MemoryPressureController controller = new MemoryPressureController(config, heap::get, mutableClock(now));

        // First flush sets cooldown timestamp
        assertTrue(controller.evaluateFlush(100, 0, 1).shouldFlush());

        // Immediately drop to critical (< 10%) with only 3 chunks inside cooldown
        heap.set(heapWithAvailablePercent(0.08));
        now.addAndGet(10);
        MemoryPressureController.PressureDecision critical = controller.evaluateFlush(3, 0, 1);
        assertTrue(critical.shouldFlush(), "Critical headroom < 10% must override floor and cooldown");
        assertEquals(MemoryPressureController.FlushTrigger.CRITICAL, critical.trigger());
    }

    @Test
    @DisplayName("Pressure hysteresis keeps state active across 34%-40% oscillation and exits cleanly above 45%")
    void pressureModeUsesHysteresis() {
        LargeRepoIndexingConfig config = new LargeRepoIndexingConfig();
        AtomicLong now = new AtomicLong(10_000L);
        AtomicReference<MemoryPressureController.HeapSnapshot> heap =
                new AtomicReference<>(heapWithAvailablePercent(0.50));

        MemoryPressureController controller = new MemoryPressureController(config, heap::get, mutableClock(now));

        assertFalse(controller.evaluateFlush(150, 0, 0).inPressure());

        // Enter moderate pressure below 35%
        heap.set(heapWithAvailablePercent(0.34));
        assertTrue(controller.evaluateFlush(50, 0, 0).inPressure());

        // Recover to 40% (inside 35%-45% hysteresis band) -> stays in pressure without flapping
        heap.set(heapWithAvailablePercent(0.40));
        assertTrue(controller.evaluateFlush(50, 0, 0).inPressure());

        // Cross back down to 36% -> still in pressure
        heap.set(heapWithAvailablePercent(0.36));
        assertTrue(controller.evaluateFlush(50, 0, 0).inPressure());

        // Cross strictly above 45% -> exits cleanly
        heap.set(heapWithAvailablePercent(0.46));
        MemoryPressureController.PressureDecision recovered = controller.evaluateFlush(150, 0, 0);
        assertFalse(recovered.inPressure());
        assertFalse(recovered.shouldFlush());
    }

    @Test
    @DisplayName("Repeated moderate-pressure checks within 2s cooldown wait until clock advances past cooldown")
    void pressureFlushRespectsCooldown() {
        LargeRepoIndexingConfig config = new LargeRepoIndexingConfig();
        AtomicLong now = new AtomicLong(10_000L);
        MemoryPressureController controller = new MemoryPressureController(
                config,
                () -> heapWithAvailablePercent(0.28),
                mutableClock(now));

        assertTrue(controller.evaluateFlush(120, 0, 1).shouldFlush(),
                "Initial moderate pressure flush should fire");

        now.addAndGet(1_000L);
        assertFalse(controller.evaluateFlush(120, 0, 1).shouldFlush(),
                "Flush inside 2000ms cooldown must be suppressed");

        now.addAndGet(999L);
        assertFalse(controller.evaluateFlush(120, 0, 1).shouldFlush(),
                "Flush at 1999ms must still be suppressed");

        now.addAndGet(1L);
        assertTrue(controller.evaluateFlush(120, 0, 1).shouldFlush(),
                "Flush at 2000ms elapsed must be permitted");
    }
}
