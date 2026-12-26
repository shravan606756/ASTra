package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.model.EmbeddedRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe, bounded staging queue decoupling chunk embedding generation from database persistence.
 *
 * <p>Enforces backpressure on producers when queue capacity is reached, tracks per-job
 * completion and failure isolation, and drains heterogeneous (mixed-job) batches to eliminate
 * partial-batch deadlocks.
 */
@Component
public class EmbeddingQueue {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingQueue.class);

    /** EWMA smoothing factor for inter-arrival time tracking. */
    public static final double EWMA_ALPHA = 0.2;
    /** Multiplier applied to EWMA for quiet-window timeout computation. */
    public static final double QUIET_WINDOW_MULTIPLIER = 1.5;

    /** Lifecycle state for a tracked indexing job in the embedding queue. */
    public enum JobState {
        ACTIVE,
        FAILED_FENCED,
        SETTLED,
        UNRESOLVED_FENCED
    }

    /** Snapshot of a job's tracking state and settlement counters. */
    public record JobSettlementSummary(
            String jobId,
            String repositoryId,
            JobState state,
            int submittedCount,
            int persistedCount,
            int failedCount,
            int cancelledCount,
            int distinctPersistedIds
    ) {}

    private static final int MAX_TOMBSTONED_JOBS = 4096;
    public static final int MAX_RETAINED_ERROR_MESSAGES = 100;

    /** Reasons for triggering a dynamic batch flush. */
    public enum FlushReason {
        TARGET_REACHED,
        TERMINAL_FLUSH,
        QUIET_WINDOW_ELAPSED,
        MAX_WAIT_EXCEEDED,
        EMPTY_IDLE
    }

    private final EmbeddingQueueConfig config;
    private final int capacity;
    private final ArrayDeque<EmbeddedRecord> buffer;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition recordsAvailable = lock.newCondition();
    private final Condition recordsDrained = lock.newCondition();

    private long lastSubmissionNanos = 0;
    private double ewmaInterArrivalNanos = 0;
    private long firstRecordArrivalNanos = 0;
    private volatile FlushReason lastFlushReason = FlushReason.EMPTY_IDLE;

    private final ConcurrentHashMap<String, JobTracker> activeJobs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> completedJobPersistedIds = new ConcurrentHashMap<>();
    private final Set<String> failedJobs = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Throwable> failedJobCauses = new ConcurrentHashMap<>();
    private final Map<String, JobState> tombstonedJobs = Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(128, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, JobState> eldest) {
                    return size() > MAX_TOMBSTONED_JOBS;
                }
            });
    private final AtomicBoolean admissionClosed = new AtomicBoolean(false);

    /**
     * Constructs an {@code EmbeddingQueue} with properties from {@link EmbeddingQueueConfig}.
     *
     * @param config queue configuration; null uses a capacity of 2000, and configured
     *               capacities below 10 are raised to 10
     */
    public EmbeddingQueue(EmbeddingQueueConfig config) {
        this.config = config != null ? config : new EmbeddingQueueConfig();
        this.capacity = Math.max(10, this.config.getCapacity());
        this.buffer = new ArrayDeque<>(this.capacity);
    }

    /**
     * Closes admission of new records into the queue.
     * Rejects subsequent submissions immediately to support graceful shutdown.
     */
    public void closeAdmission() {
        admissionClosed.set(true);
        log.info("Closed admission to embedding queue; subsequent submissions will be rejected");
        lock.lock();
        try {
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Opens admission of new records into the queue.
     * Invoked when persistence writers start or restart.
     */
    public void openAdmission() {
        admissionClosed.set(false);
        log.info("Opened admission to embedding queue; new submissions will be accepted");
        lock.lock();
        try {
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Checks if queue admission is closed.
     *
     * @return true if admission is closed, false otherwise
     */
    public boolean isAdmissionClosed() {
        return admissionClosed.get();
    }

    /**
     * Registers a new indexing job in the queue tracker before submitting records.
     *
     * @param jobId        unique job identifier; an existing job is left unchanged
     * @param repositoryId associated repository identifier
     * @throws IllegalStateException if admission is closed
     */
    public void registerJob(String jobId, String repositoryId) {
        registerJob(jobId, repositoryId, null);
    }

    /**
     * Registers a new indexing job in the queue tracker with concurrency and workload hints.
     *
     * @param jobId              unique job identifier; an existing job is left unchanged
     * @param repositoryId       associated repository identifier
     * @param effectiveWorkers   effective number of parallel worker threads producing embeddings
     * @param producerBatchSize  chunk batch size produced per worker embedding call
     * @param totalDocuments     total number of documents to be processed by this job
     * @throws IllegalStateException if admission is closed
     */
    public void registerJob(String jobId, String repositoryId, int effectiveWorkers, int producerBatchSize, int totalDocuments) {
        registerJob(jobId, repositoryId, new JobHint(effectiveWorkers, producerBatchSize, totalDocuments));
    }

    private void registerJob(String jobId, String repositoryId, JobHint hint) {
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("jobId must not be null or blank");
        }
        if (admissionClosed.get()) {
            throw new IllegalStateException("Cannot register job; embedding queue admission is closed");
        }
        JobState tomb = tombstonedJobs.get(jobId);
        if (tomb != null || failedJobs.contains(jobId)) {
            throw new IllegalStateException("Cannot register closed or fenced job: " + jobId + " (state=" + tomb + ")");
        }
        activeJobs.computeIfAbsent(jobId, id -> new JobTracker(id, repositoryId, hint));
        log.info("Registered indexing job: {} for repository: {} with hint: {}", jobId, repositoryId, hint);
        lock.lock();
        try {
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Computes the aggregated target batch size across active submitting jobs under the queue lock.
     *
     * <p>Unhinted jobs do not contribute when at least one submitting job has a hint.
     *
     * @param fallbackAdaptiveTargetSize target used when no submitting job has a hint
     * @param maxBatchSize               maximum persistence batch size boundary
     * @return target clamped to at least 1 and at most {@code min(maxBatchSize, capacity)}
     *         when that upper bound is positive; otherwise 1
     */
    public int computeDynamicTarget(int fallbackAdaptiveTargetSize, int maxBatchSize) {
        lock.lock();
        try {
            int sum = 0;
            boolean anyHintedJob = false;
            for (JobTracker tracker : activeJobs.values()) {
                if (!tracker.submissionsCompleted.get() && !tracker.isFailed() && tracker.getHint() != null) {
                    anyHintedJob = true;
                    JobHint h = tracker.getHint();
                    long wave = (long) h.effectiveWorkers() * h.producerBatchSize();
                    long jobTarget = Math.min(wave, (long) h.totalDocuments());
                    sum += (int) jobTarget;
                }
            }
            int rawTarget = anyHintedJob ? sum : fallbackAdaptiveTargetSize;
            int upper = Math.min(maxBatchSize, capacity);
            return Math.max(1, Math.min(rawTarget, upper));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Computes the dynamic target using configured adaptive target size.
     *
     * @param maxBatchSize maximum persistence batch size
     * @return clamped target batch size
     */
    public int computeDynamicTarget(int maxBatchSize) {
        return computeDynamicTarget(config.getAdaptiveTargetSize(), maxBatchSize);
    }

    /**
     * Returns the most recent flush reason determined during dynamic batch draining.
     *
     * @return flush reason
     */
    public FlushReason getLastFlushReason() {
        return lastFlushReason;
    }

    /**
     * Returns the current EWMA of inter-arrival time in nanoseconds.
     *
     * @return EWMA inter-arrival time in nanoseconds
     */
    public double getEwmaInterArrivalNanos() {
        lock.lock();
        try {
            return ewmaInterArrivalNanos;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Submits an embedded record to the queue, blocking if capacity is full to apply backpressure.
     *
     * <p>A missing job is registered automatically. A null record is ignored.
     *
     * @param record self-contained embedded record
     * @throws InterruptedException if interrupted while waiting for queue space
     * @throws IllegalStateException if admission is closed or the owning job has failed
     */
    public void submit(EmbeddedRecord record) throws InterruptedException {
        if (record == null) {
            return;
        }

        if (admissionClosed.get()) {
            record.acknowledgement().completeExceptionally(
                    new IllegalStateException("Embedding queue admission is closed"));
            throw new IllegalStateException("Cannot submit record; embedding queue admission is closed");
        }

        JobTracker tracker = activeJobs.get(record.jobId());
        if (tracker == null) {
            IllegalStateException ex = new IllegalStateException(
                    "Cannot submit record; job is unregistered or already cleaned up: " + record.jobId());
            record.acknowledgement().completeExceptionally(ex);
            throw ex;
        }

        if (tracker.isFailed() || tracker.getState() != JobState.ACTIVE
                || failedJobs.contains(record.jobId()) || isTombstoned(record.jobId())) {
            record.acknowledgement().completeExceptionally(
                    new IllegalStateException("Cannot submit record; job is failed or fenced: " + record.jobId()));
            throw new IllegalStateException("Job " + record.jobId() + " has failed or is fenced; aborting submission");
        }

        tracker.submittedCount.incrementAndGet();
        lock.lock();
        try {
            long waitNanos = TimeUnit.MILLISECONDS.toNanos(100);
            while (buffer.size() >= capacity) {
                if (tracker.isFailed() || failedJobs.contains(record.jobId()) || admissionClosed.get()) {
                    tracker.submittedCount.decrementAndGet();
                    String msg = (admissionClosed.get())
                            ? "Embedding queue admission closed while awaiting queue capacity"
                            : "Job " + record.jobId() + " failed while awaiting queue capacity";
                    record.acknowledgement().completeExceptionally(new IllegalStateException(msg));
                    recordsAvailable.signalAll();
                    recordsDrained.signalAll();
                    lock.unlock();
                    checkJobTerminalState(tracker);
                    throw new IllegalStateException(msg);
                }
                waitNanos = recordsDrained.awaitNanos(waitNanos);
                if (waitNanos <= 0) {
                    waitNanos = TimeUnit.MILLISECONDS.toNanos(100);
                }
            }

            // Recheck admission and job failure immediately before insertion
            if (tracker.isFailed() || failedJobs.contains(record.jobId()) || admissionClosed.get()) {
                tracker.submittedCount.decrementAndGet();
                String msg = (admissionClosed.get())
                        ? "Embedding queue admission closed while awaiting queue capacity"
                        : "Job " + record.jobId() + " failed while awaiting queue capacity";
                record.acknowledgement().completeExceptionally(new IllegalStateException(msg));
                recordsAvailable.signalAll();
                recordsDrained.signalAll();
                lock.unlock();
                checkJobTerminalState(tracker);
                throw new IllegalStateException(msg);
            }

            if (buffer.isEmpty()) {
                firstRecordArrivalNanos = System.nanoTime();
            }
            buffer.addLast(record);

            // Record EWMA event
            long now = System.nanoTime();
            if (lastSubmissionNanos != 0) {
                long interval = now - lastSubmissionNanos;
                ewmaInterArrivalNanos = EWMA_ALPHA * interval + (1.0 - EWMA_ALPHA) * ewmaInterArrivalNanos;
            }
            lastSubmissionNanos = now;

            recordsAvailable.signalAll();
        } catch (InterruptedException e) {
            tracker.submittedCount.decrementAndGet();
            record.acknowledgement().completeExceptionally(e);
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
            lock.unlock();
            checkJobTerminalState(tracker);
            throw e;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * Submits a collection of embedded records to the queue atomically, applying backpressure
     * if the queue does not have enough remaining capacity. All records must belong to the same job.
     * The entire batch becomes visible to writers only when full capacity is admitted.
     *
     * @param records list of embedded records to submit; null or empty is ignored
     * @throws InterruptedException if interrupted while waiting for queue space
     * @throws IllegalArgumentException if records in the batch belong to different jobs
     * @throws IllegalStateException if admission is closed, the owning job has failed, or the
     *                               batch exceeds queue capacity; rejected records are acknowledged exceptionally
     */
    public void submitAll(List<EmbeddedRecord> records) throws InterruptedException {
        if (records == null || records.isEmpty()) {
            return;
        }

        if (admissionClosed.get()) {
            for (EmbeddedRecord r : records) {
                r.acknowledgement().completeExceptionally(
                        new IllegalStateException("Embedding queue admission is closed"));
            }
            throw new IllegalStateException("Cannot submit records; embedding queue admission is closed");
        }

        String jobId = records.get(0).jobId();
        String repoId = records.get(0).repositoryId();

        for (EmbeddedRecord r : records) {
            if (!jobId.equals(r.jobId())) {
                throw new IllegalArgumentException(
                        "submitAll requires all records to belong to the same job: expected " + jobId + ", found " + r.jobId());
            }
        }

        int count = records.size();
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker == null) {
            String reason = isTombstoned(jobId)
                    ? "Job " + jobId + " is closed or fenced (state=" + tombstonedJobs.get(jobId) + "); rejecting submission"
                    : "Job " + jobId + " is not registered; rejecting submission";
            IllegalStateException ex = new IllegalStateException(reason);
            for (EmbeddedRecord r : records) {
                r.acknowledgement().completeExceptionally(ex);
            }
            throw ex;
        }

        if (tracker.isFailed() || tracker.getState() != JobState.ACTIVE
                || failedJobs.contains(jobId) || isTombstoned(jobId)) {
            IllegalStateException ex = new IllegalStateException(
                    "Job " + jobId + " has already failed or is fenced (state=" + tracker.getState() + "); aborting submission");
            for (EmbeddedRecord r : records) {
                r.acknowledgement().completeExceptionally(ex);
            }
            throw ex;
        }

        // Reject oversized submitAll calls immediately, roll back count, and acknowledge each record exceptionally
        if (count > capacity) {
            tracker.submittedCount.addAndGet(count);
            tracker.submittedCount.addAndGet(-count);
            String msg = "Batch size " + count + " exceeds queue capacity " + capacity;
            IllegalStateException ex = new IllegalStateException(msg);
            for (EmbeddedRecord r : records) {
                r.acknowledgement().completeExceptionally(ex);
            }
            checkJobTerminalState(tracker);
            throw ex;
        }

        tracker.submittedCount.addAndGet(count);

        lock.lock();
        try {
            long waitNanos = TimeUnit.MILLISECONDS.toNanos(100);
            while (buffer.size() + count > capacity) {
                if (tracker.isFailed() || failedJobs.contains(jobId) || admissionClosed.get()) {
                    tracker.submittedCount.addAndGet(-count);
                    String msg = admissionClosed.get()
                            ? "Embedding queue admission closed while awaiting queue capacity"
                            : "Job " + jobId + " failed while awaiting queue capacity";
                    IllegalStateException ex = new IllegalStateException(msg);
                    for (EmbeddedRecord r : records) {
                        r.acknowledgement().completeExceptionally(ex);
                    }
                    recordsAvailable.signalAll();
                    recordsDrained.signalAll();
                    lock.unlock();
                    checkJobTerminalState(tracker);
                    throw ex;
                }
                waitNanos = recordsDrained.awaitNanos(waitNanos);
                if (waitNanos <= 0) {
                    waitNanos = TimeUnit.MILLISECONDS.toNanos(100);
                }
            }

            // Recheck admission and job failure immediately before insertion
            if (tracker.isFailed() || failedJobs.contains(jobId) || admissionClosed.get()) {
                tracker.submittedCount.addAndGet(-count);
                String msg = admissionClosed.get()
                        ? "Embedding queue admission closed while awaiting queue capacity"
                        : "Job " + jobId + " failed while awaiting queue capacity";
                IllegalStateException ex = new IllegalStateException(msg);
                for (EmbeddedRecord r : records) {
                    r.acknowledgement().completeExceptionally(ex);
                }
                recordsAvailable.signalAll();
                recordsDrained.signalAll();
                lock.unlock();
                checkJobTerminalState(tracker);
                throw ex;
            }

            if (buffer.isEmpty()) {
                firstRecordArrivalNanos = System.nanoTime();
            }
            buffer.addAll(records);

            // Record EWMA event
            long now = System.nanoTime();
            if (lastSubmissionNanos != 0) {
                long interval = now - lastSubmissionNanos;
                ewmaInterArrivalNanos = EWMA_ALPHA * interval + (1.0 - EWMA_ALPHA) * ewmaInterArrivalNanos;
            }
            lastSubmissionNanos = now;

            recordsAvailable.signalAll();
        } catch (InterruptedException e) {
            tracker.submittedCount.addAndGet(-count);
            for (EmbeddedRecord r : records) {
                r.acknowledgement().completeExceptionally(e);
            }
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
            lock.unlock();
            checkJobTerminalState(tracker);
            throw e;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * Signals that the producer has finished submitting all records for the specified job.
     *
     * @param jobId indexing job identifier
     */
    public void completeJob(String jobId) {
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker != null) {
            tracker.submissionsCompleted.set(true);
            log.info("Job {} signaled submission complete (total submitted: {})", jobId, tracker.submittedCount.get());
            checkJobTerminalState(tracker);
        }
        lock.lock();
        try {
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Marks an indexing job as failed and releases callers waiting for its completion.
     * Queued entries are discarded and acknowledged exceptionally when drained; entries
     * already drained are not cancelled by this method.
     *
     * @param jobId indexing job identifier
     * @param cause root cause of the failure
     */
    public void failJob(String jobId, Throwable cause) {
        if (jobId != null) {
            failedJobs.add(jobId);
            if (cause != null) {
                failedJobCauses.put(jobId, cause);
            }
        }
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker != null) {
            tracker.submissionsCompleted.set(true);
            tracker.markFailed(cause);
            tracker.setState(JobState.FAILED_FENCED);
            log.error("Job {} marked failed: {}", jobId, cause != null ? cause.getMessage() : "Unknown error");
            checkJobTerminalState(tracker);
        } else if (jobId != null) {
            tombstonedJobs.put(jobId, JobState.FAILED_FENCED);
        }
        lock.lock();
        try {
            java.util.Iterator<EmbeddedRecord> it = buffer.iterator();
            while (it.hasNext()) {
                EmbeddedRecord next = it.next();
                if (jobId != null && jobId.equals(next.jobId())) {
                    it.remove();
                    acknowledgeCancelled(next);
                }
            }
            if (buffer.isEmpty()) {
                firstRecordArrivalNanos = 0;
            }
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Checks whether an indexing job is marked as failed, cancelled, or failure-tombstoned.
     *
     * @param jobId indexing job identifier
     * @return true if the job is marked failed or fenced
     */
    public boolean isJobFailed(String jobId) {
        if (jobId == null) {
            return false;
        }
        if (failedJobs.contains(jobId) || failedJobCauses.containsKey(jobId)) {
            return true;
        }
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker != null) {
            JobState s = tracker.getState();
            return tracker.isFailed() || s == JobState.FAILED_FENCED || s == JobState.UNRESOLVED_FENCED;
        }
        JobState tomb = tombstonedJobs.get(jobId);
        return tomb == JobState.FAILED_FENCED || tomb == JobState.UNRESOLVED_FENCED;
    }

    /**
     * Returns whether {@code jobId} currently holds a tombstone in the closed/failed set.
     */
    public boolean isTombstoned(String jobId) {
        return jobId != null && tombstonedJobs.containsKey(jobId);
    }

    /**
     * Marks a failed job as {@link JobState#UNRESOLVED_FENCED} so its tracker, failure fence,
     * and persisted-ID accounting are preserved until manual inspection or recovery.
     */
    public void markJobUnresolvedFenced(String jobId) {
        if (jobId == null) {
            return;
        }
        failedJobs.add(jobId);
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker != null) {
            tracker.submissionsCompleted.set(true);
            tracker.markFailed(failedJobCauses.getOrDefault(jobId,
                    new IllegalStateException("Job " + jobId + " left unresolved-fenced")));
            tracker.setState(JobState.UNRESOLVED_FENCED);
        } else {
            tombstonedJobs.put(jobId, JobState.UNRESOLVED_FENCED);
        }
        lock.lock();
        try {
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the current {@link JobState} for {@code jobId} (checking active trackers and tombstones).
     */
    public JobState getJobState(String jobId) {
        if (jobId == null) {
            return null;
        }
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker != null) {
            return tracker.getState();
        }
        return tombstonedJobs.get(jobId);
    }

    /**
     * Returns all job IDs currently held in {@link JobState#UNRESOLVED_FENCED} across both
     * active trackers and retained tombstones.
     */
    public Set<String> getUnresolvedFencedJobIds() {
        Set<String> result = new java.util.LinkedHashSet<>();
        for (JobTracker tracker : activeJobs.values()) {
            if (tracker.getState() == JobState.UNRESOLVED_FENCED) {
                result.add(tracker.getJobId());
            }
        }
        synchronized (tombstonedJobs) {
            for (Map.Entry<String, JobState> entry : tombstonedJobs.entrySet()) {
                if (entry.getValue() == JobState.UNRESOLVED_FENCED) {
                    result.add(entry.getKey());
                }
            }
        }
        return Collections.unmodifiableSet(result);
    }

    /**
     * Returns the current number of persisted records tracked for an active job, or 0 if not active.
     */
    public int getJobPersistedCount(String jobId) {
        if (jobId == null) {
            return 0;
        }
        JobTracker tracker = activeJobs.get(jobId);
        return tracker != null ? tracker.persistedCount.get() : 0;
    }

    /**
     * Returns a point-in-time summary of counters and state for {@code jobId}, or {@code null} if untracked.
     */
    public JobSettlementSummary getJobSummary(String jobId) {
        if (jobId == null) {
            return null;
        }
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker != null) {
            return new JobSettlementSummary(
                    tracker.jobId,
                    tracker.repositoryId,
                    tracker.getState(),
                    tracker.submittedCount.get(),
                    tracker.persistedCount.get(),
                    tracker.failedCount.get(),
                    tracker.cancelledCount.get(),
                    tracker.persistedRecordIds.size());
        }
        JobState tomb = tombstonedJobs.get(jobId);
        if (tomb != null) {
            return new JobSettlementSummary(jobId, null, tomb, 0, 0, 0, 0,
                    completedJobPersistedIds.getOrDefault(jobId, Set.of()).size());
        }
        return null;
    }

    /**
     * Awaits all in-flight and pending persistence operations for a job to settle (either persisted or failed).
     *
     * <p>Safe to invoke on both active and failed jobs. If the job is not tracked or has zero in-flight records,
     * returns immediately.
     *
     * @param jobId   indexing job identifier
     * @param timeout maximum duration to wait
     * @throws InterruptedException if interrupted while waiting
     * @throws TimeoutException     if in-flight records do not settle within the timeout
     */
    public void awaitJobSettled(String jobId, Duration timeout) throws InterruptedException, TimeoutException {
        if (jobId == null) {
            return;
        }
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker == null) {
            if (completedJobPersistedIds.containsKey(jobId) || tombstonedJobs.get(jobId) == JobState.SETTLED) {
                return;
            }
            if (failedJobs.contains(jobId) || failedJobCauses.containsKey(jobId)) {
                throw new IllegalStateException("Job " + jobId + " tracker missing while marked failed; cannot verify persistence settlement");
            }
            return;
        }
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        lock.lock();
        try {
            while (tracker.persistedCount.get() + tracker.failedCount.get() < tracker.submittedCount.get()) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    throw new TimeoutException(String.format(
                            "Job %s in-flight persistence did not settle within %s (submitted: %d, persisted: %d, failed: %d)",
                            jobId, timeout, tracker.submittedCount.get(), tracker.persistedCount.get(), tracker.failedCount.get()));
                }
                recordsDrained.awaitNanos(Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(100)));
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves the set of document/record IDs that were successfully persisted to the database for this job.
     *
     * @param jobId indexing job identifier
     * @return set of persisted record IDs (empty set if none or untracked)
     */
    public Set<String> getPersistedRecordIds(String jobId) {
        if (jobId == null) {
            return Collections.emptySet();
        }
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker != null) {
            return new java.util.HashSet<>(tracker.persistedRecordIds);
        }
        Set<String> completedSnapshot = completedJobPersistedIds.get(jobId);
        if (completedSnapshot != null) {
            return new java.util.HashSet<>(completedSnapshot);
        }
        return Collections.emptySet();
    }

    /**
     * Awaits completion of all records submitted by a job after submissions are complete.
     * Returns immediately if the job is not tracked. A timeout marks the job as failed;
     * a completed job is removed from tracking before this method returns or throws.
     *
     * @param jobId   indexing job identifier
     * @param timeout maximum duration to wait
     * @return snapshot set of persisted record IDs
     * @throws Exception if the job fails, times out, or the wait is interrupted; a job's
     *                   exception cause is rethrown, while a non-exception cause is wrapped
     */
    public Set<String> awaitJobCompletion(String jobId, Duration timeout) throws Exception {
        JobTracker tracker = activeJobs.get(jobId);
        if (tracker == null) {
            Set<String> completedSnapshot = completedJobPersistedIds.get(jobId);
            if (completedSnapshot != null) {
                return new java.util.HashSet<>(completedSnapshot);
            }
            Throwable failure = failedJobCauses.remove(jobId);
            if (failure != null) {
                failedJobs.remove(jobId);
                if (failure instanceof Exception ex) {
                    throw ex;
                }
                throw new RuntimeException(failure);
            }
            return Collections.emptySet();
        }
        try {
            tracker.completionFuture.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            Set<String> snapshot = new java.util.HashSet<>(tracker.persistedRecordIds);
            completedJobPersistedIds.put(jobId, snapshot);
            return snapshot;
        } catch (TimeoutException e) {
            failJob(jobId, new TimeoutException(String.format("Job %s timed out after %s", jobId, timeout)));
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new RuntimeException(cause);
        } finally {
            if (tracker.completionFuture.isDone() && !tracker.isFailed()) {
                completedJobPersistedIds.putIfAbsent(jobId, new java.util.HashSet<>(tracker.persistedRecordIds));
                tracker.setState(JobState.SETTLED);
                activeJobs.remove(jobId);
                failedJobs.remove(jobId);
                failedJobCauses.remove(jobId);
                tombstonedJobs.put(jobId, JobState.SETTLED);
            }
        }
    }

    /**
     * Checks whether all currently active jobs have completed record submissions.
     *
     * @return true if there are active jobs and all have completed submissions, or if no active jobs exist
     */
    public boolean areAllSubmissionsCompleted() {
        if (activeJobs.isEmpty()) {
            return true;
        }
        for (JobTracker tracker : activeJobs.values()) {
            if (!tracker.submissionsCompleted.get() && !tracker.isFailed()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Drains available records across active jobs. If the queue is empty, waits up to
     * {@code timeoutMs} for the first record; after draining, may wait another {@code timeoutMs}
     * for a full batch while submissions remain in progress. Cancelled records are acknowledged
     * exceptionally and omitted from the result.
     *
     * @param maxBatchSize maximum number of active records to return; must be nonnegative
     * @param timeoutMs    wait per phase in milliseconds; nonpositive values do not wait
     * @return active records, possibly empty even if cancelled entries were drained
     * @throws InterruptedException if interrupted while waiting; already drained active records
     *                              are restored to the queue
     */
    public List<EmbeddedRecord> drainBatch(int maxBatchSize, long timeoutMs) throws InterruptedException {
        List<EmbeddedRecord> batch = new ArrayList<>(maxBatchSize);
        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);

        lock.lock();
        try {
            // Phase 1: Wait for the first record
            long remainingNanos = timeoutNanos;
            while (buffer.isEmpty()) {
                if (areAllSubmissionsCompleted() || admissionClosed.get() || remainingNanos <= 0) {
                    return batch; // early return or timeout with empty buffer
                }
                remainingNanos = recordsAvailable.awaitNanos(remainingNanos);
            }

            // Drain available records from buffer
            drainAvailableInto(batch, maxBatchSize);

            // Phase 2: Accumulate more records if batch is not full and submissions still in progress
            if (batch.size() < maxBatchSize && !areAllSubmissionsCompleted()) {
                long accumulationDeadline = System.nanoTime() + timeoutNanos;
                while (batch.size() < maxBatchSize && !areAllSubmissionsCompleted()) {
                    long remaining = accumulationDeadline - System.nanoTime();
                    if (remaining <= 0) {
                        break;
                    }
                    recordsAvailable.awaitNanos(remaining);
                    drainAvailableInto(batch, maxBatchSize);
                }
            }

            if (buffer.isEmpty()) {
                firstRecordArrivalNanos = 0;
            }
        } catch (InterruptedException e) {
            // Restore already-removed records to buffer head in reverse order
            for (int i = batch.size() - 1; i >= 0; i--) {
                buffer.addFirst(batch.get(i));
            }
            batch.clear();
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
            lock.unlock();
            throw e;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }

        // Signal producers that space has been freed
        lock.lock();
        try {
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }

        return batch;
    }

    /**
     * Drains records using the supplied target and configured quiet window and maximum wait.
     *
     * @param targetBatchSize target dynamic batch size
     * @param maxBatchSize    maximum batch size constraint
     * @return active records, possibly empty, including when all removed records were cancelled
     * @throws InterruptedException if interrupted while awaiting records
     */
    public List<EmbeddedRecord> drainDynamicBatch(int targetBatchSize, int maxBatchSize) throws InterruptedException {
        return drainDynamicBatch(targetBatchSize, maxBatchSize,
                config.getQuietWindowMinMs(), config.getQuietWindowMaxMs(), config.getMaxWaitMs());
    }

    /**
     * Drains records using the supplied target, quiet window, and job completion status.
     *
     * <p>Evaluates flush predicates under the lock and retains records in the buffer until:
     * <ul>
     *     <li>Target batch size is reached</li>
     *     <li>All submissions are completed or admission closed (terminal flush)</li>
     *     <li>Quiet window {@code clamp(min, max, 1.5 * EMA)} has elapsed without new arrivals</li>
     *     <li>Time since the buffer last became nonempty reaches {@code maxWaitMs}</li>
     * </ul>
     * If the buffer is empty and submissions remain active, waits for records or a terminal signal.
     * Cancelled records are acknowledged exceptionally and omitted from the result.
     *
     * @param targetBatchSize target dynamic batch size
     * @param maxBatchSize    maximum batch size constraint
     * @param quietMinMs      minimum quiet window in milliseconds
     * @param quietMaxMs      maximum quiet window in milliseconds
     * @param maxWaitMs       maximum time in milliseconds since the buffer became nonempty before flushing
     * @return active records, possibly empty, including when all removed records were cancelled
     * @throws InterruptedException if interrupted while awaiting records
     */
    public List<EmbeddedRecord> drainDynamicBatch(int targetBatchSize, int maxBatchSize,
                                                  long quietMinMs, long quietMaxMs, long maxWaitMs) throws InterruptedException {
        List<EmbeddedRecord> batch = new ArrayList<>(maxBatchSize);

        lock.lock();
        try {
            while (true) {
                long now = System.nanoTime();
                boolean allCompleted = areAllSubmissionsCompleted();
                if (allCompleted) {
                    lastSubmissionNanos = 0;
                    ewmaInterArrivalNanos = 0;
                }

                if (!buffer.isEmpty()) {
                    if (buffer.size() >= targetBatchSize) {
                        lastFlushReason = FlushReason.TARGET_REACHED;
                        break;
                    }
                    if (allCompleted || admissionClosed.get()) {
                        lastFlushReason = FlushReason.TERMINAL_FLUSH;
                        break;
                    }

                    long quietWindowNanos;
                    if (ewmaInterArrivalNanos <= 0) {
                        quietWindowNanos = TimeUnit.MILLISECONDS.toNanos(quietMinMs);
                    } else {
                        long minNanos = TimeUnit.MILLISECONDS.toNanos(quietMinMs);
                        long maxNanos = TimeUnit.MILLISECONDS.toNanos(quietMaxMs);
                        long candidate = (long) (QUIET_WINDOW_MULTIPLIER * ewmaInterArrivalNanos);
                        quietWindowNanos = Math.max(minNanos, Math.min(maxNanos, candidate));
                    }

                    if (lastSubmissionNanos > 0 && (now - lastSubmissionNanos >= quietWindowNanos)) {
                        lastFlushReason = FlushReason.QUIET_WINDOW_ELAPSED;
                        break;
                    }

                    long maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
                    if (firstRecordArrivalNanos > 0 && (now - firstRecordArrivalNanos >= maxWaitNanos)) {
                        lastFlushReason = FlushReason.MAX_WAIT_EXCEEDED;
                        break;
                    }

                    // Await nearest deadline
                    long timeUntilQuiet = (lastSubmissionNanos > 0)
                            ? (lastSubmissionNanos + quietWindowNanos - now)
                            : quietWindowNanos;
                    long timeUntilMaxWait = (firstRecordArrivalNanos > 0)
                            ? (firstRecordArrivalNanos + maxWaitNanos - now)
                            : maxWaitNanos;
                    long waitNanos = Math.min(Math.max(1L, timeUntilQuiet), Math.max(1L, timeUntilMaxWait));

                    recordsAvailable.awaitNanos(waitNanos);
                } else {
                    // Buffer is empty
                    if (admissionClosed.get()) {
                        lastFlushReason = FlushReason.TERMINAL_FLUSH;
                        return batch;
                    }
                    long idleBoundNanos = TimeUnit.MILLISECONDS.toNanos(quietMinMs);
                    recordsAvailable.awaitNanos(idleBoundNanos);
                    if (buffer.isEmpty()) {
                        lastFlushReason = admissionClosed.get() ? FlushReason.TERMINAL_FLUSH : FlushReason.EMPTY_IDLE;
                        return batch;
                    }
                }
            }

            drainAvailableInto(batch, maxBatchSize);
            if (buffer.isEmpty()) {
                firstRecordArrivalNanos = 0;
            }
        } catch (InterruptedException e) {
            for (int i = batch.size() - 1; i >= 0; i--) {
                buffer.addFirst(batch.get(i));
            }
            batch.clear();
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
            lock.unlock();
            throw e;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }

        lock.lock();
        try {
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }

        return batch;
    }

    /**
     * Drains available records from the buffer into the batch, skipping cancelled records.
     * Signals {@code recordsDrained} after each removal.
     * Must be called while holding the lock.
     */
    private void drainAvailableInto(List<EmbeddedRecord> batch, int maxBatchSize) {
        while (batch.size() < maxBatchSize) {
            EmbeddedRecord next = buffer.pollFirst();
            if (next == null) {
                break;
            }
            recordsDrained.signal();
            if (isRecordActive(next)) {
                batch.add(next);
            } else {
                acknowledgeCancelled(next);
            }
        }
    }

    /**
     * Cleans up tracking state for a cleanly completed or cleanly settled &amp; rolled-back job.
     *
     * <p>If a failed job still has unsettled in-flight records or was already marked {@link JobState#UNRESOLVED_FENCED},
     * tracking state and failure fence are preserved in {@link JobState#UNRESOLVED_FENCED} rather than erased.
     * Cleaned jobs transition into the bounded tombstone set so stale workers cannot resurrect them.
     *
     * @param jobId indexing job identifier
     */
    public void cleanupJob(String jobId) {
        if (jobId != null) {
            JobTracker tracker = activeJobs.get(jobId);
            if (tracker != null && (tracker.isFailed() || failedJobs.contains(jobId))) {
                boolean settled = tracker.persistedCount.get() + tracker.failedCount.get() >= tracker.submittedCount.get();
                if (!settled || tracker.getState() == JobState.UNRESOLVED_FENCED) {
                    tracker.setState(JobState.UNRESOLVED_FENCED);
                    failedJobs.add(jobId);
                    log.warn("Refusing to clear unresolved failure fence for job '{}' (submitted={}, persisted={}, failed={}, state={})",
                            jobId, tracker.submittedCount.get(), tracker.persistedCount.get(),
                            tracker.failedCount.get(), tracker.getState());
                    return;
                }
                tombstonedJobs.put(jobId, JobState.FAILED_FENCED);
                activeJobs.remove(jobId);
                failedJobs.remove(jobId);
                failedJobCauses.remove(jobId);
                completedJobPersistedIds.remove(jobId);
            } else {
                boolean failedBefore = failedJobs.remove(jobId) || failedJobCauses.remove(jobId) != null;
                tombstonedJobs.put(jobId, failedBefore ? JobState.FAILED_FENCED : JobState.SETTLED);
                activeJobs.remove(jobId);
                completedJobPersistedIds.remove(jobId);
            }
        }
        lock.lock();
        try {
            recordsAvailable.signalAll();
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Records cancellation of an embedded record (discarded in queue or skipped in single-record writer fallback).
     *
     * @param record cancelled record
     * @param cause  cancellation reason
     */
    public void recordCancelled(EmbeddedRecord record, Throwable cause) {
        if (record == null) {
            return;
        }
        record.acknowledgement().completeExceptionally(
                cause != null ? cause : new IllegalStateException("Record cancelled for job " + record.jobId()));
        if (record.jobId() != null) {
            failedJobs.add(record.jobId());
            if (cause != null) {
                failedJobCauses.putIfAbsent(record.jobId(), cause);
            }
        }
        JobTracker tracker = activeJobs.get(record.jobId());
        if (tracker != null) {
            tracker.cancelledCount.incrementAndGet();
            tracker.failedCount.incrementAndGet();
            tracker.markFailed(cause);
            tracker.setState(JobState.FAILED_FENCED);
            checkJobTerminalState(tracker);
            lock.lock();
            try {
                recordsAvailable.signalAll();
                recordsDrained.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Records successful persistence of an embedded record, resolving its acknowledgement future.
     *
     * @param record successfully persisted record
     */
    public void recordPersisted(EmbeddedRecord record) {
        if (record == null) {
            return;
        }
        record.acknowledgement().complete(null);

        JobTracker tracker = activeJobs.get(record.jobId());
        if (tracker != null) {
            if (record.id() != null && !record.id().isBlank()) {
                tracker.persistedRecordIds.add(record.id());
            }
            tracker.persistedCount.incrementAndGet();
            checkJobTerminalState(tracker);
            lock.lock();
            try {
                recordsDrained.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Records failure to persist an embedded record, failing its acknowledgement future.
     *
     * @param record failed record
     * @param cause  underlying persistence exception
     */
    public void recordFailed(EmbeddedRecord record, Throwable cause) {
        if (record == null) {
            return;
        }
        record.acknowledgement().completeExceptionally(cause);

        if (record.jobId() != null) {
            failedJobs.add(record.jobId());
            if (cause != null) {
                failedJobCauses.put(record.jobId(), cause);
            }
        }

        JobTracker tracker = activeJobs.get(record.jobId());
        if (tracker != null) {
            tracker.failedCount.incrementAndGet();
            tracker.addRetainedError(cause != null ? cause.getMessage() : "Unknown write error");
            tracker.markFailed(cause);
            tracker.setState(JobState.FAILED_FENCED);
            checkJobTerminalState(tracker);
            lock.lock();
            try {
                recordsAvailable.signalAll();
                recordsDrained.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Drains all remaining records from the queue and marks them as failed.
     * Invoked during writer shutdown to prevent hanging producers.
     *
     * @param cause root cause of the writer shutdown or failure
     */
    public void drainAndFailRemaining(Throwable cause) {
        closeAdmission();
        List<EmbeddedRecord> remaining;
        lock.lock();
        try {
            remaining = new ArrayList<>(buffer);
            buffer.clear();
            firstRecordArrivalNanos = 0;
            recordsDrained.signalAll();
        } finally {
            lock.unlock();
        }
        for (EmbeddedRecord record : remaining) {
            recordFailed(record, cause);
        }
        for (JobTracker tracker : activeJobs.values()) {
            tracker.markFailed(cause);
            checkJobTerminalState(tracker);
        }
        // Do not clear failedJobs or failedJobCauses here so waiting callers in awaitJobCompletion
        // can observe failure before retirement
        activeJobs.clear();
        completedJobPersistedIds.clear();
    }

    /**
     * Returns the current number of staged records waiting in the queue.
     *
     * @return queue size
     */
    public int size() {
        lock.lock();
        try {
            return buffer.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the configured queue capacity.
     *
     * @return queue capacity
     */
    public int getCapacity() {
        return capacity;
    }

    /**
     * Returns the current number of active tracked indexing jobs.
     *
     * @return active job count
     */
    public int getActiveJobCount() {
        return activeJobs.size();
    }

    private boolean isRecordActive(EmbeddedRecord record) {
        if (record == null || (record.jobId() != null && failedJobs.contains(record.jobId()))) {
            return false;
        }
        JobTracker tracker = activeJobs.get(record.jobId());
        return tracker != null && !tracker.isFailed();
    }

    private void acknowledgeCancelled(EmbeddedRecord record) {
        record.acknowledgement().completeExceptionally(
                new IllegalStateException("Record discarded: job " + record.jobId() + " was cancelled or failed"));
        JobTracker tracker = activeJobs.get(record.jobId());
        if (tracker != null) {
            tracker.cancelledCount.incrementAndGet();
            tracker.failedCount.incrementAndGet();
            checkJobTerminalState(tracker);
        }
    }

    private void checkJobTerminalState(JobTracker tracker) {
        if (tracker.submissionsCompleted.get()) {
            int total = tracker.submittedCount.get();
            int persisted = tracker.persistedCount.get();
            int failed = tracker.failedCount.get();

            if (persisted + failed >= total) {
                if (!tracker.isFailed()) {
                    if (failed == 0) {
                        tracker.setState(JobState.SETTLED);
                        completedJobPersistedIds.put(tracker.jobId, new java.util.HashSet<>(tracker.persistedRecordIds));
                        tracker.completionFuture.complete(null);
                        log.info("Job {} completed successfully (all {} records persisted)", tracker.jobId, persisted);
                    } else {
                        tracker.setState(JobState.FAILED_FENCED);
                        tracker.markFailed(new RuntimeException(
                                String.format("Job %s finished with %d failed record(s) out of %d total", tracker.jobId, failed, total)));
                    }
                }
                lock.lock();
                try {
                    recordsDrained.signalAll();
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    /**
     * Immutable workload and concurrency hint provided during job registration.
     *
     * @param effectiveWorkers   effective number of parallel worker threads producing embeddings
     * @param producerBatchSize  chunk batch size produced per worker embedding call
     * @param totalDocuments     total number of documents to be processed by this job
     */
    public record JobHint(int effectiveWorkers, int producerBatchSize, int totalDocuments) {}

    /**
     * Internal tracking state for an individual indexing job.
     */
    public static class JobTracker {
        private final String jobId;
        private final String repositoryId;
        private final JobHint hint;
        private final AtomicInteger submittedCount = new AtomicInteger(0);
        private final AtomicInteger persistedCount = new AtomicInteger(0);
        private final AtomicInteger failedCount = new AtomicInteger(0);
        private final AtomicInteger cancelledCount = new AtomicInteger(0);
        private final AtomicBoolean submissionsCompleted = new AtomicBoolean(false);
        private final AtomicBoolean failed = new AtomicBoolean(false);
        private final AtomicReference<JobState> state = new AtomicReference<>(JobState.ACTIVE);
        private final CompletableFuture<Void> completionFuture = new CompletableFuture<>();
        private final List<String> recordErrors = Collections.synchronizedList(new ArrayList<>());
        private final Set<String> persistedRecordIds = ConcurrentHashMap.newKeySet();

        public JobTracker(String jobId, String repositoryId) {
            this(jobId, repositoryId, null);
        }

        public JobTracker(String jobId, String repositoryId, JobHint hint) {
            this.jobId = jobId;
            this.repositoryId = repositoryId;
            this.hint = hint;
        }

        public JobHint getHint() {
            return hint;
        }

        public boolean isFailed() {
            return failed.get();
        }

        public void markFailed(Throwable cause) {
            if (failed.compareAndSet(false, true)) {
                completionFuture.completeExceptionally(cause != null ? cause : new RuntimeException("Job failed"));
            }
        }

        public String getJobId() {
            return jobId;
        }

        public String getRepositoryId() {
            return repositoryId;
        }

        public int getSubmittedCount() {
            return submittedCount.get();
        }

        public int getPersistedCount() {
            return persistedCount.get();
        }

        public int getFailedCount() {
            return failedCount.get();
        }

        public int getCancelledCount() {
            return cancelledCount.get();
        }

        public JobState getState() {
            return state.get();
        }

        void setState(JobState newState) {
            if (newState == null) {
                return;
            }
            state.updateAndGet(current ->
                    current == JobState.UNRESOLVED_FENCED ? current : newState);
        }

        public CompletableFuture<Void> getCompletionFuture() {
            return completionFuture;
        }

        void addRetainedError(String message) {
            synchronized (recordErrors) {
                if (recordErrors.size() < MAX_RETAINED_ERROR_MESSAGES) {
                    recordErrors.add(message != null ? message : "Unknown persistence error");
                }
            }
        }

        public List<String> getRecordErrors() {
            synchronized (recordErrors) {
                return List.copyOf(recordErrors);
            }
        }
    }

    /**
     * Returns an immutable snapshot of retained error messages for an active job tracker
     * (bounded by {@link #MAX_RETAINED_ERROR_MESSAGES}).
     */
    public List<String> getRetainedErrorMessages(String jobId) {
        if (jobId == null) {
            return List.of();
        }
        JobTracker tracker = activeJobs.get(jobId);
        return tracker != null ? tracker.getRecordErrors() : List.of();
    }
}
