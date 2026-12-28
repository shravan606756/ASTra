package com.shravan.astra.repository;

import com.shravan.astra.service.embedding.EmbeddingQueue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.config.EmbeddingQueueConfig;
import com.shravan.astra.model.indexing.EmbeddedRecord;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background persistence writer that drains embedded records from {@link EmbeddingQueue}
 * and executes bounded, idempotent bulk upserts into PostgreSQL's {@code vector_store}.
 *
 * <p>Employs deterministic RFC-4122 record IDs and {@code ON CONFLICT (id)} updates to guarantee
 * write idempotency during network retries, and uses progressive k-way partitioning down to
 * {@code minBatchSize} when oversized payloads fail.
 */
@Component
public class PgVectorBulkWriter implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PgVectorBulkWriter.class);

    private final EmbeddingQueue queue;
    private final JdbcTemplate jdbcTemplate;
    private final EmbeddingQueueConfig config;
    private final ObjectMapper objectMapper;
    private final String targetTableName;
    private final String upsertSql;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService writerExecutor;

    /**
     * Constructs a {@code PgVectorBulkWriter}.
     *
     * @param queue        shared staging embedding queue
     * @param jdbcTemplate Spring JDBC template
     * @param config       embedding queue configuration
     * @param objectMapper Jackson object mapper for metadata serialization
     */
    public PgVectorBulkWriter(EmbeddingQueue queue,
                              JdbcTemplate jdbcTemplate,
                              EmbeddingQueueConfig config,
                              ObjectMapper objectMapper) {
        this.queue = queue;
        this.jdbcTemplate = jdbcTemplate;
        this.config = config != null ? config : new EmbeddingQueueConfig();
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.targetTableName = this.config.getQualifiedTableName();
        this.upsertSql = String.format("""
                INSERT INTO %s (id, content, metadata, embedding)
                VALUES (?::uuid, ?, ?::json, ?::vector)
                ON CONFLICT (id) DO UPDATE SET
                    content = EXCLUDED.content,
                    metadata = EXCLUDED.metadata,
                    embedding = EXCLUDED.embedding
                """, targetTableName);
    }

    /**
     * Returns the target schema-qualified table name for PGVector persistence.
     *
     * @return fully qualified target table name
     */
    public String getTargetTableName() {
        return targetTableName;
    }

    /**
     * Returns the parameterized SQL upsert statement.
     *
     * @return SQL upsert statement
     */
    public String getUpsertSql() {
        return upsertSql;
    }

    /** Starts the configured daemon workers if the writer is not already running. */
    @Override
    @PostConstruct
    public void start() {
        if (running.compareAndSet(false, true)) {
            queue.openAdmission();
            int workers = Math.max(1, config.getWriterCount());
            java.util.concurrent.atomic.AtomicInteger threadIndex = new java.util.concurrent.atomic.AtomicInteger(1);
            writerExecutor = Executors.newFixedThreadPool(workers, r -> {
                Thread t = new Thread(r, "astra-writer-" + threadIndex.getAndIncrement());
                t.setDaemon(true);
                return t;
            });

            log.info("Starting {} PGVector bulk persistence writer worker(s) for table {} (batch size: {}, flush timeout: {} ms, dynamic: {})",
                    workers, targetTableName, config.getBatchSize(), config.getFlushIntervalMs(), config.isDynamicBatchingEnabled());

            for (int i = 0; i < workers; i++) {
                writerExecutor.submit(this::writerLoop);
            }
        }
    }

    /**
     * Requests the workers to stop, allowing up to three seconds for them to drain the queue before
     * requesting interruption. An interrupted caller retains its interrupt status.
     */
    @Override
    @PreDestroy
    public void stop() {
        if (running.compareAndSet(true, false)) {
            log.info("Stopping PGVector bulk persistence writers, closing queue admission and draining remaining items...");
            queue.closeAdmission();
            if (writerExecutor != null) {
                writerExecutor.shutdown();
                try {
                    if (!writerExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                        writerExecutor.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    writerExecutor.shutdownNow();
                }
            }
            queue.drainAndFailRemaining(new IllegalStateException("PgVectorBulkWriter stopped while records were pending"));
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void writerLoop() {
        while (running.get() || queue.size() > 0) {
            try {
                List<EmbeddedRecord> batch;
                if (config.isDynamicBatchingEnabled()) {
                    int target = queue.computeDynamicTarget(config.getBatchSize());
                    batch = queue.drainDynamicBatch(target, config.getBatchSize());
                    if (batch != null && !batch.isEmpty()) {
                        log.debug("[DYNAMIC BATCH DRAIN] Drained {} records (target: {}, reason: {})",
                                batch.size(), target, queue.getLastFlushReason());
                    }
                } else {
                    batch = queue.drainBatch(config.getBatchSize(), config.getFlushIntervalMs());
                }

                if (batch != null && !batch.isEmpty()) {
                    persistWithAdaptiveSplitting(batch, 0);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("Unexpected error in PGVector persistence writer loop", e);
            }
        }
    }

    /**
     * Persists a batch and acknowledges its records, delegating to progressive k-way partitioning starting at k=2.
     *
     * @param batch   list of records to persist
     * @param attempt current retry count; normally zero for a new batch
     */
    public void persistWithAdaptiveSplitting(List<EmbeddedRecord> batch, int attempt) {
        persistWithAdaptiveSplitting(batch, attempt, 2);
    }

    /**
     * Persists a batch with progressive k-way partitioning and exponential backoff retry.
     *
     * <p>Successful writes acknowledge their records. Connection failures are retried as a whole
     * batch while retries remain. Other failures are retried when splitting is unavailable.
     * When retries are exhausted and no split is made, a multi-record batch is attempted one record at a time;
     * failed records are acknowledged exceptionally. Interruption during backoff restores the
     * interrupt status and starts the same fallback.
     *
     * <p>On size-related failure, calculates {@code effectiveK = min(k, floor(size / minBatchSize))}.
     * If at least two parts are possible, splits into contiguous near-equal parts whose sizes differ
     * by at most one, persisting them sequentially with {@code k + 1} and a reset attempt counter.
     *
     * @param batch   records to persist; null or empty is ignored
     * @param attempt current retry count
     * @param k       progressive partition divisor starting at 2
     */
    public void persistWithAdaptiveSplitting(List<EmbeddedRecord> batch, int attempt, int k) {
        if (batch == null || batch.isEmpty()) {
            return;
        }

        // Filter out records whose job has failed to prevent committing rows after failure or cleanup
        List<EmbeddedRecord> activeRecords = new ArrayList<>(batch.size());
        for (EmbeddedRecord record : batch) {
            if (record != null && queue.isJobFailed(record.jobId())) {
                log.info("Discarding in-flight record {} for failed job '{}'", record.id(), record.jobId());
                queue.recordCancelled(record, new IllegalStateException("Job " + record.jobId() + " was failed or cancelled"));
            } else if (record != null) {
                activeRecords.add(record);
            }
        }
        if (activeRecords.isEmpty()) {
            return;
        }
        List<EmbeddedRecord> effectiveBatch = activeRecords.size() == batch.size() ? batch : activeRecords;

        try {
            long persistStart = System.currentTimeMillis();
            executeBulkUpsert(effectiveBatch);
            long persistDuration = System.currentTimeMillis() - persistStart;
            log.info("[PGVECTOR BULK PERSISTENCE] Persisted bulk batch of {} vector record(s) to PostgreSQL {} in {} ms",
                    effectiveBatch.size(), targetTableName, persistDuration);
            for (EmbeddedRecord record : effectiveBatch) {
                queue.recordPersisted(record);
            }
        } catch (Exception ex) {
            log.warn("Bulk insert of {} records failed: {}", effectiveBatch.size(), ex.getMessage());

            // 1. If it's a transient connection error, retry directly with exponential backoff without splitting
            if (isTransientConnectionError(ex) && attempt < config.getMaxRetries()) {
                long backoff = config.getRetryBackoffMs() * (1L << attempt);
                log.info("Retrying connection error for batch of {} records (attempt {}/{}) after {} ms exponential backoff",
                        effectiveBatch.size(), attempt + 1, config.getMaxRetries(), backoff);
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    failOrFallback(effectiveBatch, ex);
                    return;
                }
                persistWithAdaptiveSplitting(effectiveBatch, attempt + 1, k);
                return;
            }

            // 2. Progressive k-way partitioning for size-related failures where sub-batches can be >= minBatchSize
            int effectiveK = Math.min(k, effectiveBatch.size() / config.getMinBatchSize());
            if (isSizeRelatedError(ex) && effectiveK >= 2) {
                int baseSize = effectiveBatch.size() / effectiveK;
                int remainder = effectiveBatch.size() % effectiveK;
                List<List<EmbeddedRecord>> parts = new ArrayList<>(effectiveK);
                List<Integer> partSizes = new ArrayList<>(effectiveK);
                int offset = 0;
                for (int i = 0; i < effectiveK; i++) {
                    int partSize = baseSize + (i < remainder ? 1 : 0);
                    parts.add(effectiveBatch.subList(offset, offset + partSize));
                    partSizes.add(partSize);
                    offset += partSize;
                }

                log.info("Splitting size-failed batch of {} records into {} sub-batches (k={}, effectiveK={}): {}",
                        effectiveBatch.size(), effectiveK, k, effectiveK, partSizes);

                for (List<EmbeddedRecord> part : parts) {
                    persistWithAdaptiveSplitting(part, 0, k + 1);
                }
                return;
            }

            // 3. For non-size errors or batches that cannot be split, retry with exponential backoff up to maxRetries
            if (attempt < config.getMaxRetries()) {
                long backoff = config.getRetryBackoffMs() * (1L << attempt);
                log.info("Retrying failed batch of {} records (attempt {}/{}) after {} ms exponential backoff",
                        effectiveBatch.size(), attempt + 1, config.getMaxRetries(), backoff);
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    failOrFallback(effectiveBatch, ex);
                    return;
                }
                persistWithAdaptiveSplitting(effectiveBatch, attempt + 1, k);
            } else {
                // 4. Exhausted retries; isolate or fail
                log.error("Exhausted all retries for batch of {} records; isolating records",
                        effectiveBatch.size(), ex);
                failOrFallback(effectiveBatch, ex);
            }
        }
    }

    /** Identifies size failures from SQL state classes 53/54 or matching messages in the exception chain. */
    private boolean isSizeRelatedError(Throwable ex) {
        if (ex == null) {
            return false;
        }

        // 1. Inspect SQLSTATE through cause chain and SQLException.getNextException()
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = ex;
        while (current != null && visited.add(current)) {
            if (current instanceof SQLException sqlEx) {
                SQLException next = sqlEx;
                while (next != null) {
                    String state = next.getSQLState();
                    if (state != null && (state.startsWith("53") || state.startsWith("54"))) {
                        return true;
                    }
                    next = next.getNextException();
                    if (next != null && !visited.add(next)) {
                        break;
                    }
                }
            }
            current = current.getCause();
        }

        // 2. Existing message fallback
        visited.clear();
        current = ex;
        while (current != null && visited.add(current)) {
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("payload too large") || lower.contains("too large")
                        || lower.contains("statement too long") || lower.contains("maximum statement size")
                        || lower.contains("exceeded") || lower.contains("limit") || lower.contains("data truncation")
                        || lower.contains("string data, right truncation") || lower.contains("value too long")
                        || lower.contains("batch update size exceeded") || lower.contains("size limit")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private void failOrFallback(List<EmbeddedRecord> batch, Throwable ex) {
        if (batch.size() > 1) {
            log.warn("Isolating failing records via single-record persistence fallback for {} records", batch.size());
            for (EmbeddedRecord record : batch) {
                if (record == null) {
                    continue;
                }
                if (queue.isJobFailed(record.jobId())) {
                    log.info("Cancelling single-record fallback upsert for record {} of failed job '{}'",
                            record.id(), record.jobId());
                    queue.recordCancelled(record, new IllegalStateException(
                            "Job " + record.jobId() + " was failed or cancelled"));
                    continue;
                }
                try {
                    executeBulkUpsert(List.of(record));
                    queue.recordPersisted(record);
                } catch (Exception singleEx) {
                    log.error("Failed single-record persistence for record {}: {}", record.id(), singleEx.getMessage());
                    queue.recordFailed(record, singleEx);
                }
            }
        } else {
            failBatch(batch, ex);
        }
    }

    /** Identifies connection failures from SQL state class 08 or matching messages in the exception chain. */
    private boolean isTransientConnectionError(Throwable ex) {
        if (ex == null) {
            return false;
        }

        // 1. Inspect SQLSTATE through cause chain and SQLException.getNextException()
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = ex;
        while (current != null && visited.add(current)) {
            if (current instanceof SQLException sqlEx) {
                SQLException next = sqlEx;
                while (next != null) {
                    String state = next.getSQLState();
                    if (state != null && state.startsWith("08")) {
                        return true;
                    }
                    next = next.getNextException();
                    if (next != null && !visited.add(next)) {
                        break;
                    }
                }
            }
            current = current.getCause();
        }

        // 2. Existing message fallback
        visited.clear();
        current = ex;
        while (current != null && visited.add(current)) {
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("connection") || lower.contains("timeout") || lower.contains("refused")
                        || lower.contains("reset") || lower.contains("closed") || lower.contains("broken pipe")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private void executeBulkUpsert(List<EmbeddedRecord> batch) {
        jdbcTemplate.batchUpdate(upsertSql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                EmbeddedRecord record = batch.get(i);
                ps.setString(1, record.id());
                ps.setString(2, record.content());
                try {
                    ps.setString(3, objectMapper.writeValueAsString(record.metadata()));
                } catch (JsonProcessingException e) {
                    throw new SQLException("Failed to serialize metadata to JSON for record: " + record.id(), e);
                }
                ps.setString(4, formatVector(record.embedding()));
            }

            @Override
            public int getBatchSize() {
                return batch.size();
            }
        });
    }

    private void failBatch(List<EmbeddedRecord> batch, Throwable cause) {
        for (EmbeddedRecord record : batch) {
            queue.recordFailed(record, cause);
        }
    }

    /**
     * Formats a floating-point array into PostgreSQL's {@code vector} literal syntax: {@code [0.1,0.2,...]}.
     *
     * @param vector array of float values
     * @return vector string representation, or {@code []} for a null or empty array
     */
    public static String formatVector(float[] vector) {
        if (vector == null || vector.length == 0) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder(vector.length * 8 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
