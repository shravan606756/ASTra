package com.shravan.jcode_intelligence.parser;

import com.shravan.jcode_intelligence.exception.EmbeddingException;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Pre-embedding validation and observability component.
 *
 * <p>Audits document sizes before vector storage using a fixed-capacity min-heap ({@code O(20)} memory)
 * and enforces both the configured token budget and hard character safety ceiling.
 * Supports single-pass repository auditing via {@link #validateAndAudit(List, List)} as well as
 * low-noise multi-slice streaming validation via {@link #validate(List, AuditAccumulator)} and
 * {@link #logAuditSummary(String, AuditAccumulator)}.
 */
@Component
public class EmbeddingBudgetValidator {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingBudgetValidator.class);

    public static final int TOP_AUDIT_LIMIT = 20;

    private static final Comparator<DocumentAudit> AUDIT_MIN_HEAP_ORDER =
            Comparator.comparingInt(DocumentAudit::charCount)
                    .thenComparingInt(DocumentAudit::estimatedTokens)
                    .thenComparingInt(DocumentAudit::index);

    private final ChunkBudgetEstimator budgetEstimator;

    public EmbeddingBudgetValidator(ChunkBudgetEstimator budgetEstimator) {
        this.budgetEstimator = budgetEstimator;
    }

    public ChunkBudgetEstimator getBudgetEstimator() {
        return budgetEstimator;
    }

    public record DocumentAudit(
            int index,
            String type,
            String className,
            String elementName,
            String filePath,
            int charCount,
            int estimatedTokens,
            String chunkId
    ) {}

    /**
     * Thread-safe, bounded job-scoped accumulator retaining the top-20 largest documents
     * and aggregate validation counters across streaming slices.
     */
    public static final class AuditAccumulator {
        private final PriorityQueue<DocumentAudit> topAuditsHeap =
                new PriorityQueue<>(TOP_AUDIT_LIMIT + 1, AUDIT_MIN_HEAP_ORDER);
        private long validatedDocs;
        private long refragmentedDocs;
        private int maxChars;
        private int maxEstTokens;

        private synchronized int nextGlobalIndex() {
            long current = validatedDocs;
            validatedDocs++;
            return current > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) current;
        }

        private synchronized boolean qualifiesForTopAudit(int chars, int estTokens, int index) {
            return topAuditsHeap.size() < TOP_AUDIT_LIMIT
                    || comparePrimitivesToAudit(chars, estTokens, index, topAuditsHeap.peek()) > 0;
        }

        private synchronized void recordMetrics(int chars, int estTokens, boolean refragmented, DocumentAudit candidate) {
            if (chars > maxChars) {
                maxChars = chars;
            }
            if (estTokens > maxEstTokens) {
                maxEstTokens = estTokens;
            }
            if (refragmented) {
                refragmentedDocs++;
            }
            if (candidate != null && qualifiesForTopAudit(candidate.charCount(), candidate.estimatedTokens(), candidate.index())) {
                if (topAuditsHeap.size() < TOP_AUDIT_LIMIT) {
                    topAuditsHeap.offer(candidate);
                } else {
                    topAuditsHeap.poll();
                    topAuditsHeap.offer(candidate);
                }
            }
        }

        public synchronized long getValidatedDocs() {
            return validatedDocs;
        }

        public synchronized long getRefragmentedDocs() {
            return refragmentedDocs;
        }

        public synchronized int getMaxChars() {
            return maxChars;
        }

        public synchronized int getMaxEstTokens() {
            return maxEstTokens;
        }

        public synchronized List<DocumentAudit> getTopAudits() {
            List<DocumentAudit> sorted = new ArrayList<>(topAuditsHeap);
            sorted.sort(AUDIT_MIN_HEAP_ORDER.reversed());
            return sorted;
        }
    }

    /**
     * Creates a job-scoped {@link AuditAccumulator} for multi-slice streaming validation.
     */
    public AuditAccumulator createAuditAccumulator() {
        return new AuditAccumulator();
    }

    /**
     * Single-pass audit convenience overload without original chunk metadata.
     */
    public void validateAndAudit(List<Document> documents) {
        validateAndAudit(documents, List.of());
    }

    /**
     * Audits all documents in a single-pass run, logs the top-20 table at {@code INFO},
     * and throws an {@link EmbeddingException} if any document exceeds character or token limits.
     */
    public void validateAndAudit(List<Document> documents, List<CodeChunk> originalChunks) {
        if (documents == null || documents.isEmpty()) {
            return;
        }

        AuditAccumulator accumulator = new AuditAccumulator();
        validateInternal(documents, accumulator, true);
        logTopAuditsTable(accumulator.getTopAudits(), false);
    }

    /**
     * Validates a streaming slice against character and token ceilings and feeds {@code accumulator}
     * without emitting per-slice {@code INFO} top-20 tables.
     */
    public void validate(List<Document> documents, AuditAccumulator accumulator) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        AuditAccumulator targetAccumulator = accumulator != null ? accumulator : new AuditAccumulator();
        validateInternal(documents, targetAccumulator, false);
    }

    /**
     * Emits a single concise {@code INFO} summary for the entire streaming job and logs
     * the global top-20 table at {@code DEBUG}.
     */
    public void logAuditSummary(String repoId, AuditAccumulator accumulator) {
        if (accumulator == null) {
            log.info("[EMBEDDING BUDGET AUDIT SUMMARY] repo='{}' validatedDocs=0 refragmentedDocs=0 peakChars=0 peakEstTokens=0 topChunkId='NONE'",
                    repoId);
            return;
        }

        long validatedDocs;
        long refragmentedDocs;
        int peakChars;
        int peakEstTokens;
        List<DocumentAudit> topAudits;
        synchronized (accumulator) {
            validatedDocs = accumulator.getValidatedDocs();
            refragmentedDocs = accumulator.getRefragmentedDocs();
            peakChars = accumulator.getMaxChars();
            peakEstTokens = accumulator.getMaxEstTokens();
            topAudits = accumulator.getTopAudits();
        }
        String topChunkId = topAudits.isEmpty() ? "NONE" : topAudits.get(0).chunkId();

        log.info("[EMBEDDING BUDGET AUDIT SUMMARY] repo='{}' validatedDocs={} refragmentedDocs={} peakChars={} peakEstTokens={} topChunkId='{}'",
                repoId, validatedDocs, refragmentedDocs, peakChars, peakEstTokens, topChunkId);

        if (log.isDebugEnabled() && !topAudits.isEmpty()) {
            logTopAuditsTable(topAudits, true);
        }
    }

    private void validateInternal(List<Document> documents, AuditAccumulator accumulator, boolean singlePassInfoMode) {
        int maxDocumentChars = budgetEstimator.getMaxDocumentBudget();
        int maxDocumentTokens = budgetEstimator.getMaxDocumentTokens();
        int sliceMaxChars = 0;
        int sliceMaxEstTokens = 0;
        DocumentAudit violatingAudit = null;

        for (int i = 0; i < documents.size(); i++) {
            Document doc = documents.get(i);
            String text = doc != null && doc.getText() != null ? doc.getText() : "";
            int chars = text.length();
            int estTokens = budgetEstimator.estimateTokens(text);
            if (chars > sliceMaxChars) {
                sliceMaxChars = chars;
            }
            if (estTokens > sliceMaxEstTokens) {
                sliceMaxEstTokens = estTokens;
            }

            Map<String, Object> meta = (doc != null && doc.getMetadata() != null) ? doc.getMetadata() : Map.of();
            boolean refragmented = meta.get("parent_chunk_id") != null;
            int auditIndex = accumulator.nextGlobalIndex();
            boolean exceedsLimit = chars > maxDocumentChars || estTokens > maxDocumentTokens;
            boolean qualifies = accumulator.qualifiesForTopAudit(chars, estTokens, auditIndex);

            DocumentAudit audit = null;
            if (exceedsLimit || qualifies) {
                audit = extractDocumentAudit(auditIndex, meta, chars, estTokens);
            }

            accumulator.recordMetrics(chars, estTokens, refragmented, audit);

            if (exceedsLimit && violatingAudit == null) {
                violatingAudit = audit;
            }
        }

        if (!singlePassInfoMode && log.isDebugEnabled()) {
            log.debug("[EMBEDDING BUDGET SLICE] docs={} sliceMaxChars={} sliceMaxEstTokens={} totalValidated={}",
                    documents.size(), sliceMaxChars, sliceMaxEstTokens, accumulator.getValidatedDocs());
        }

        if (violatingAudit != null) {
            if (singlePassInfoMode) {
                logTopAuditsTable(accumulator.getTopAudits(), false);
            } else if (log.isDebugEnabled()) {
                logTopAuditsTable(accumulator.getTopAudits(), true);
            }
            String msg = String.format(
                    "PRE-EMBEDDING BUDGET VALIDATION FAILED! Document index %d [%s: %s#%s, chunkId=%s] size (%d chars / ~%d tokens) exceeds maximum limit of %d chars / %d tokens. File: %s",
                    violatingAudit.index(),
                    violatingAudit.type(),
                    violatingAudit.className(),
                    violatingAudit.elementName(),
                    violatingAudit.chunkId(),
                    violatingAudit.charCount(),
                    violatingAudit.estimatedTokens(),
                    maxDocumentChars,
                    maxDocumentTokens,
                    violatingAudit.filePath()
            );
            log.error(msg);
            throw new EmbeddingException(msg);
        }
    }

    private static DocumentAudit extractDocumentAudit(int index, Map<String, Object> meta, int chars, int estTokens) {
        String type = String.valueOf(meta.getOrDefault("type", "UNKNOWN"));
        String className = String.valueOf(meta.getOrDefault("className", "UNKNOWN"));
        String elementName = String.valueOf(meta.getOrDefault("elementName", "UNKNOWN"));
        String filePath = String.valueOf(meta.getOrDefault("filePath", "UNKNOWN"));
        String chunkId = String.valueOf(meta.getOrDefault("chunkId", "UNKNOWN"));
        return new DocumentAudit(index, type, className, elementName, filePath, chars, estTokens, chunkId);
    }

    private static void logTopAuditsTable(List<DocumentAudit> topAudits, boolean debugOnly) {
        logAuditLine(debugOnly, "=== EMBEDDING BUDGET OBSERVABILITY LOG (TOP 20 LARGEST DOCUMENTS) ===");
        for (int i = 0; i < topAudits.size(); i++) {
            DocumentAudit a = topAudits.get(i);
            logAuditLine(debugOnly, String.format(
                    "TOP-%-2d [Index %-4d] %-15s | %-25s | %-25s | chunkId=%s | chars=%-6d | estTokens=%-5d | path=%s",
                    i + 1, a.index(), a.type(), a.className(), a.elementName(), a.chunkId(), a.charCount(), a.estimatedTokens(), a.filePath()));
        }
        logAuditLine(debugOnly, "==========================================================================================");
    }

    private static void logAuditLine(boolean debugOnly, String line) {
        if (debugOnly) {
            log.debug(line);
        } else {
            log.info(line);
        }
    }

    private static int comparePrimitivesToAudit(int chars, int estTokens, int index, DocumentAudit threshold) {
        if (threshold == null) {
            return 1;
        }
        int cmp = Integer.compare(chars, threshold.charCount());
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(estTokens, threshold.estimatedTokens());
        if (cmp != 0) {
            return cmp;
        }
        return Integer.compare(index, threshold.index());
    }
}
