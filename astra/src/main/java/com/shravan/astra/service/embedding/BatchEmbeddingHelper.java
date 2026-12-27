package com.shravan.astra.service.embedding;

import com.shravan.astra.model.indexing.EmbeddedRecord;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Helper that encapsulates per-batch embedding generation and staging to {@link EmbeddingQueue}.
 *
 * <p>Shared between whole-repository single-pass (NORMAL) and streaming (LARGE) indexing pipelines.
 * Includes progressive retries with exponential backoff to handle transient OS socket exhaustion
 * (WSAENOBUFS / port binding failures) and temporary Ollama cold-start / connection timeouts.
 */
public class BatchEmbeddingHelper {

    private static final Logger log = LoggerFactory.getLogger(BatchEmbeddingHelper.class);

    public static final int MAX_BISECTION_DEPTH = 10;
    public static final int MAX_RECOVERY_CALLS_PER_SUB_BATCH = 64;
    public static final int MAX_SINGLE_DOC_REDUCTION_ATTEMPTS = 5;
    public static final int MIN_EMBEDDING_CHARS = 512;
    public static final double REDUCTION_KEEP_RATIO = 0.67;

    public static final String METADATA_EMBEDDING_TEXT_REDUCED = "embedding_text_reduced";
    public static final String METADATA_EMBEDDING_ORIGINAL_CHARS = "embedding_original_chars";
    public static final String METADATA_EMBEDDING_REDUCED_CHARS = "embedding_reduced_chars";

    private static final Pattern HTTP_400_PATTERN = Pattern.compile("(?i).*\\b400\\b.*");
    private static final Pattern AUTH_STATUS_PATTERN = Pattern.compile("(?i).*\\b(?:401|403)\\b.*");

    private final EmbeddingQueue embeddingQueue;
    private final EmbeddingModel embeddingModel;
    private final int maxRetries;
    private final long initialBackoffMs;

    public BatchEmbeddingHelper(EmbeddingQueue embeddingQueue, EmbeddingModel embeddingModel) {
        this(embeddingQueue, embeddingModel, 5, 2000L);
    }

    public BatchEmbeddingHelper(EmbeddingQueue embeddingQueue, EmbeddingModel embeddingModel, int maxRetries, long initialBackoffMs) {
        this.embeddingQueue = Objects.requireNonNull(embeddingQueue, "embeddingQueue must not be null");
        this.embeddingModel = Objects.requireNonNull(embeddingModel, "embeddingModel must not be null");
        this.maxRetries = Math.max(1, maxRetries);
        this.initialBackoffMs = Math.max(50L, initialBackoffMs);
    }

    /**
     * Generates embeddings for a batch of documents with progressive retry on transient socket/connection errors,
     * validates vector completeness, builds {@link EmbeddedRecord} instances with deterministic IDs, and stages
     * them to the bounded {@link EmbeddingQueue}.
     *
     * <p><strong>Validation &amp; Invariants:</strong>
     * <ul>
     *   <li>Ensures provider returns an embedding list matching the input text count 1:1. Any mismatch or null
     *       response fails fast with an {@link IllegalStateException} before staging.</li>
     *   <li>Rejects empty (0-length) or null embedding vectors to protect downstream pgvector persistence.</li>
     *   <li>Computes deterministic record IDs formatted as {@code repo:chunkId:sha256(content)}, guaranteeing
     *       idempotent persistence across re-indexing runs.</li>
     * </ul>
     *
     * @param repositoryId repository identifier
     * @param jobId        job identifier
     * @param batch        list of documents to embed and stage
     * @return the list of embedded records staged to the queue
     * @throws IllegalStateException if provider returns mismatched or empty embeddings
     * @throws RuntimeException      if thread is interrupted while awaiting queue staging capacity
     */
    /**
     * Generates embeddings and stages documents to the queue, tagging each record's metadata
     * with the active generation ID and revision to preserve snapshot coherence and filter stale data.
     *
     * @param repositoryId repository identifier
     * @param jobId        job identifier
     * @param batch        list of documents to embed and stage
     * @param generationId active sparse index generation ID (optional, nullable)
     * @param revision     source revision or commit hash (optional, nullable)
     * @return the list of embedded records staged to the queue
     */
    public List<EmbeddedRecord> embedAndStage(String repositoryId, String jobId, List<Document> batch,
                                              String generationId, String revision) {
        return embedAndStage(repositoryId, jobId, batch, generationId, revision, EmbeddingBatchContext.NONE);
    }

    public List<EmbeddedRecord> embedAndStage(String repositoryId, String jobId, List<Document> batch,
                                              String generationId, String revision,
                                              EmbeddingBatchContext context) {
        if (batch == null || batch.isEmpty()) {
            return List.of();
        }
        if ((generationId == null || generationId.isBlank()) && (revision == null || revision.isBlank())) {
            return embedAndStage(repositoryId, jobId, batch, context);
        }

        List<Document> enrichedBatch = new ArrayList<>(batch.size());
        for (Document doc : batch) {
            Map<String, Object> meta = new LinkedHashMap<>();
            if (doc.getMetadata() != null) {
                meta.putAll(doc.getMetadata());
            }
            if (generationId != null && !generationId.isBlank()) {
                meta.put(RetrievalConstants.METADATA_GENERATION_ID, generationId);
            }
            if (revision != null && !revision.isBlank()) {
                meta.put(RetrievalConstants.METADATA_REVISION, revision);
            }
            enrichedBatch.add(doc.mutate().metadata(meta).build());
        }

        return embedAndStage(repositoryId, jobId, enrichedBatch, context);
    }

    public List<EmbeddedRecord> embedAndStage(String repositoryId, String jobId, List<Document> batch) {
        return embedAndStage(repositoryId, jobId, batch, EmbeddingBatchContext.NONE);
    }

    public List<EmbeddedRecord> embedAndStage(String repositoryId, String jobId, List<Document> batch,
                                              EmbeddingBatchContext context) {
        if (batch == null || batch.isEmpty()) {
            return List.of();
        }
        EmbeddingBatchContext effectiveContext = context != null ? context : EmbeddingBatchContext.NONE;

        List<Document> stagedDocs = new ArrayList<>(batch);
        float[][] resolvedVectors = new float[batch.size()][];
        AtomicInteger recoveryBudget = new AtomicInteger(MAX_RECOVERY_CALLS_PER_SUB_BATCH);

        resolveSliceEmbeddings(
                repositoryId, jobId, effectiveContext,
                batch, 0, batch.size(), 0, recoveryBudget,
                stagedDocs, resolvedVectors);

        List<EmbeddedRecord> records = new ArrayList<>(stagedDocs.size());
        for (int j = 0; j < stagedDocs.size(); j++) {
            Document doc = stagedDocs.get(j);
            Map<String, Object> docMeta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();
            String chunkId = (String) docMeta.get("chunkId");
            String recordId = (doc.getId() != null && !doc.getId().isBlank())
                    ? doc.getId()
                    : EmbeddedRecord.generateDeterministicId(repositoryId, chunkId, doc.getText());
            float[] embedding = resolvedVectors[j];
            if (embedding == null || embedding.length == 0) {
                throw new IllegalStateException(String.format(
                        "Embedding provider returned empty or null vector for document %d (chunkId: %s) in repo '%s'",
                        j, chunkId, repositoryId));
            }
            records.add(new EmbeddedRecord(
                    recordId,
                    jobId,
                    repositoryId,
                    doc.getText(),
                    docMeta,
                    embedding,
                    new CompletableFuture<>()
            ));
        }

        try {
            embeddingQueue.submitAll(records);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while staging records to embedding queue", e);
        }

        return records;
    }

    private void resolveSliceEmbeddings(String repositoryId,
                                        String jobId,
                                        EmbeddingBatchContext context,
                                        List<Document> batch,
                                        int start,
                                        int end,
                                        int depth,
                                        AtomicInteger recoveryBudget,
                                        List<Document> stagedDocs,
                                        float[][] resolvedVectors) {
        int sliceLen = end - start;
        List<String> texts = new ArrayList<>(sliceLen);
        for (int i = start; i < end; i++) {
            texts.add(batch.get(i).getText());
        }

        try {
            List<float[]> embeddings = embedWithRetry(texts, repositoryId, jobId);
            if (embeddings == null || embeddings.size() != texts.size()) {
                throw new IllegalStateException(String.format(
                        "Embedding provider returned %d embedding(s) for %d input text(s) in repo '%s' job '%s'",
                        embeddings != null ? embeddings.size() : 0, texts.size(), repositoryId, jobId));
            }
            for (int j = 0; j < sliceLen; j++) {
                float[] vec = embeddings.get(j);
                if (vec == null || vec.length == 0) {
                    Document doc = batch.get(start + j);
                    String chunkId = doc.getMetadata() != null ? (String) doc.getMetadata().get("chunkId") : null;
                    throw new IllegalStateException(String.format(
                            "Embedding provider returned empty or null vector for document %d (chunkId: %s) in repo '%s'",
                            start + j, chunkId, repositoryId));
                }
                resolvedVectors[start + j] = vec;
            }
        } catch (Throwable t) {
            if (!isContextLengthExceeded(t)) {
                rethrowAsIs(t);
            }
            if (sliceLen > 1) {
                if (depth >= MAX_BISECTION_DEPTH || recoveryBudget.decrementAndGet() < 0) {
                    log.error("[EMBEDDING_CONTEXT_OVERFLOW] repo='{}' job='{}' pass={} subBatch={} sliceStart={} sliceSize={} depth={} recovery=bisection_budget_exhausted",
                            repositoryId, jobId, context.passNumber(), context.subBatchIndex(), start, sliceLen, depth);
                    rethrowAsIs(t);
                }
                int mid = start + (sliceLen / 2);
                resolveSliceEmbeddings(repositoryId, jobId, context, batch, start, mid, depth + 1,
                        recoveryBudget, stagedDocs, resolvedVectors);
                resolveSliceEmbeddings(repositoryId, jobId, context, batch, mid, end, depth + 1,
                        recoveryBudget, stagedDocs, resolvedVectors);
            } else {
                recoverSingleDocumentContextOverflow(
                        repositoryId, jobId, context, batch.get(start), start, recoveryBudget,
                        stagedDocs, resolvedVectors, t);
            }
        }
    }

    private void recoverSingleDocumentContextOverflow(String repositoryId,
                                                      String jobId,
                                                      EmbeddingBatchContext context,
                                                      Document doc,
                                                      int documentIndex,
                                                      AtomicInteger recoveryBudget,
                                                      List<Document> stagedDocs,
                                                      float[][] resolvedVectors,
                                                      Throwable initialError) {
        Map<String, Object> origMeta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();
        String chunkId = String.valueOf(origMeta.getOrDefault("chunkId", "unknown"));
        String filePath = String.valueOf(origMeta.getOrDefault("filePath", "unknown"));
        String chunkType = String.valueOf(origMeta.getOrDefault("type", "unknown"));
        String originalText = doc.getText() != null ? doc.getText() : "";
        int originalChars = originalText.length();
        int estTokens = originalChars / 4;

        log.warn("[EMBEDDING_CONTEXT_OVERFLOW] repo='{}' job='{}' pass={} subBatch={} documentIndex={} chunkId='{}' filePath='{}' chunkType='{}' chars={} estTokens={} recovery=progressive_text_reduction",
                repositoryId, jobId, context.passNumber(), context.subBatchIndex(), documentIndex,
                chunkId, filePath, chunkType, originalChars, estTokens);

        int currentLen = originalChars;
        Throwable lastError = initialError;
        for (int attempt = 1; attempt <= MAX_SINGLE_DOC_REDUCTION_ATTEMPTS; attempt++) {
            if (currentLen <= MIN_EMBEDDING_CHARS || recoveryBudget.decrementAndGet() < 0) {
                break;
            }
            int nextLen = computeReducedLength(originalText, currentLen);
            if (nextLen >= currentLen) {
                break;
            }
            String reducedInput = originalText.substring(0, nextLen);
            try {
                List<float[]> recovered = embedWithRetry(List.of(reducedInput), repositoryId, jobId);
                if (recovered == null || recovered.size() != 1 || recovered.get(0) == null || recovered.get(0).length == 0) {
                    throw new IllegalStateException(String.format(
                            "Embedding provider returned invalid vector after text reduction for document %d (chunkId: %s) in repo '%s'",
                            documentIndex, chunkId, repositoryId));
                }
                resolvedVectors[documentIndex] = recovered.get(0);
                Map<String, Object> updatedMeta = new LinkedHashMap<>(origMeta);
                updatedMeta.put(METADATA_EMBEDDING_TEXT_REDUCED, true);
                updatedMeta.put(METADATA_EMBEDDING_ORIGINAL_CHARS, originalChars);
                updatedMeta.put(METADATA_EMBEDDING_REDUCED_CHARS, nextLen);
                stagedDocs.set(documentIndex, doc.mutate().metadata(updatedMeta).build());
                return;
            } catch (Throwable retryErr) {
                lastError = retryErr;
                if (!isContextLengthExceeded(retryErr)) {
                    log.error("[EMBEDDING_CONTEXT_OVERFLOW] repo='{}' job='{}' pass={} subBatch={} documentIndex={} chunkId='{}' filePath='{}' chunkType='{}' chars={} estTokens={} recovery=non_context_failure",
                            repositoryId, jobId, context.passNumber(), context.subBatchIndex(), documentIndex,
                            chunkId, filePath, chunkType, originalChars, estTokens);
                    rethrowAsIs(retryErr);
                }
                currentLen = nextLen;
            }
        }

        log.error("[EMBEDDING_CONTEXT_OVERFLOW] repo='{}' job='{}' pass={} subBatch={} documentIndex={} chunkId='{}' filePath='{}' chunkType='{}' chars={} estTokens={} recovery=exhausted",
                repositoryId, jobId, context.passNumber(), context.subBatchIndex(), documentIndex,
                chunkId, filePath, chunkType, originalChars, estTokens);
        rethrowAsIs(lastError);
    }

    private static int computeReducedLength(String text, int currentLen) {
        int rawTarget = (int) Math.floor(currentLen * REDUCTION_KEEP_RATIO);
        int targetLen = Math.max(MIN_EMBEDDING_CHARS, Math.min(currentLen - 1, rawTarget));
        if (targetLen <= MIN_EMBEDDING_CHARS) {
            return MIN_EMBEDDING_CHARS;
        }
        int windowStart = Math.max(MIN_EMBEDDING_CHARS, targetLen - 256);
        int newlineBoundary = text.lastIndexOf('\n', targetLen);
        if (newlineBoundary >= windowStart && newlineBoundary < currentLen) {
            return newlineBoundary;
        }
        for (int i = targetLen; i >= windowStart; i--) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }
        return targetLen;
    }

    private static RuntimeException rethrowAsIs(Throwable t) {
        if (t instanceof RuntimeException re) {
            throw re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new RuntimeException("Embedding generation failed", t);
    }

    /**
     * Executes embedding generation with progressive retry and exponential backoff on transient socket/model errors.
     *
     * <p>Handles transient OS socket pool exhaustion (such as Windows Socket error 10055 {@code WSAENOBUFS / bind failed})
     * by backing off progressively (starting at {@code initialBackoffMs} and doubling up to 30 seconds), allowing the
     * operating system kernel time to recycle sockets sitting in {@code TIME_WAIT}. Non-retryable errors (e.g. invalid
     * token lengths, authentication rejections) fail immediately on attempt 1.
     *
     * @param texts        batch of text strings to embed
     * @param repositoryId repository identifier for diagnostic logging
     * @param jobId        job identifier for diagnostic logging
     * @return generated embedding vector array list
     * @throws RuntimeException if retries are exhausted or a non-retryable error occurs
     */
    public List<float[]> embedWithRetry(List<String> texts, String repositoryId, String jobId) {
        long backoff = initialBackoffMs;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                return embeddingModel.embed(texts);
            } catch (Throwable t) {
                if (isContextLengthExceeded(t)) {
                    throw rethrowAsIs(t);
                }
                if (attempt >= maxRetries || !isTransientSocketOrModelError(t)) {
                    log.error("[EMBEDDING FAILURE] Exhausted {} attempt(s) or encountered non-retryable error for repo '{}' job '{}': {}",
                            attempt, repositoryId, jobId, t.getMessage());
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    if (t instanceof Error err) {
                        throw err;
                    }
                    throw new RuntimeException("Failed to generate embeddings after " + attempt + " attempt(s)", t);
                }
                log.warn("[OLLAMA TRANSIENT SOCKET / BUFFER BLIP] Attempt {}/{} failed for repo '{}' ({}: {}). Backing off for {} ms to allow OS TCP TIME_WAIT sockets to recycle...",
                        attempt, maxRetries, repositoryId, t.getClass().getSimpleName(), t.getMessage(), backoff);
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Interrupted while backing off for embedding retry", ie);
                }
                backoff = Math.min(backoff * 2, 30_000L);
            }
        }
        return List.of();
    }

    /**
     * Narrow classifier matching only HTTP 400 errors combined with provider context-length semantics.
     * Excludes unrelated 400 errors (unknown model, malformed JSON) and auth errors (401/403).
     */
    public static boolean isContextLengthExceeded(Throwable t) {
        if (t == null) {
            return false;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean hasHttp400 = false;
        boolean hasAuthError = false;
        boolean hasContextLengthSemantics = false;

        Throwable current = t;
        while (current != null && visited.add(current)) {
            if (current.getClass().getSimpleName().contains("BadRequest")) {
                hasHttp400 = true;
            }
            String msg = current.getMessage();
            if (msg != null && !msg.isBlank()) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (HTTP_400_PATTERN.matcher(lower).matches()) {
                    hasHttp400 = true;
                }
                if (AUTH_STATUS_PATTERN.matcher(lower).matches()) {
                    hasAuthError = true;
                }
                if (lower.contains("input length exceeds the context length")
                        || lower.contains("exceeds the context length")
                        || lower.contains("maximum context length")
                        || lower.contains("context_length_exceeded")
                        || lower.contains("context length exceeded")
                        || lower.contains("too many tokens")) {
                    hasContextLengthSemantics = true;
                }
            }
            current = current.getCause();
        }
        return hasHttp400 && !hasAuthError && hasContextLengthSemantics;
    }

    /**
     * Determines whether an error represents transient socket exhaustion, port binding failure, rate limit, or network blip.
     *
     * <p>Recognizes:
     * <ul>
     *   <li>Windows/Unix socket bind failures and buffer exhaustion ({@code bind: An operation on a socket...},
     *       {@code buffer space}, {@code queue was full}, {@code WSAENOBUFS}).</li>
     *   <li>Connection timeouts, connection resets, and temporary refusal ({@code Connection refused},
     *       {@code dial tcp}, {@code timeout}).</li>
     *   <li>Provider HTTP rate limits and gateway blips ({@code 429 Too Many Requests}, {@code 503 Service Unavailable}).</li>
     * </ul>
     *
     * @param t throwable to inspect
     * @return true if error is considered transient and safe to retry with backoff
     */
    public static boolean isTransientSocketOrModelError(Throwable t) {
        if (t == null) {
            return false;
        }
        String msg = t.getMessage();
        if (msg != null && !msg.isBlank()) {
            String lower = msg.toLowerCase();
            if (lower.contains("bind")
                    || lower.contains("buffer space")
                    || lower.contains("queue was full")
                    || lower.contains("dial tcp")
                    || lower.contains("connection refused")
                    || lower.contains("connectex")
                    || lower.contains("reset by peer")
                    || lower.contains("timed out")
                    || lower.contains("timeout")
                    || lower.contains("too many open files")
                    || lower.contains("503")
                    || lower.contains("502")
                    || lower.contains("504")
                    || lower.contains("429")) {
                return true;
            }
        }
        // Check cause recursively
        return isTransientSocketOrModelError(t.getCause());
    }

    /**
     * Alias for {@link #embedAndStage(String, String, List)}.
     */
    public List<EmbeddedRecord> processBatch(String repositoryId, String jobId, List<Document> batch) {
        return embedAndStage(repositoryId, jobId, batch);
    }

    public EmbeddingQueue getEmbeddingQueue() {
        return embeddingQueue;
    }

    public EmbeddingModel getEmbeddingModel() {
        return embeddingModel;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public long getInitialBackoffMs() {
        return initialBackoffMs;
    }
}
