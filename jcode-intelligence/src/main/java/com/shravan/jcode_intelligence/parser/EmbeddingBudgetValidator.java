package com.shravan.jcode_intelligence.parser;

import com.shravan.jcode_intelligence.exception.EmbeddingException;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Pre-embedding validation and observability component.
 *
 * <p>Audits document sizes before vector storage using a fixed-capacity min-heap ({@code O(20)} memory)
 * and enforces both the configured token budget and hard character safety ceiling.
 * If any document exceeds the configured embedding budget, this validator logs
 * comprehensive diagnostics and throws an {@link EmbeddingException} before
 * the embedding model can fail.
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
     * Audits all documents and throws an exception if any document exceeds the embedding token or char limit.
     */
    public void validateAndAudit(List<Document> documents, List<CodeChunk> originalChunks) {
        if (documents == null || documents.isEmpty()) {
            return;
        }

        int maxDocumentChars = budgetEstimator.getMaxDocumentBudget();
        int maxDocumentTokens = budgetEstimator.getMaxDocumentTokens();
        PriorityQueue<DocumentAudit> topAuditsHeap = new PriorityQueue<>(TOP_AUDIT_LIMIT + 1, AUDIT_MIN_HEAP_ORDER);
        DocumentAudit violatingAudit = null;

        for (int i = 0; i < documents.size(); i++) {
            Document doc = documents.get(i);
            String text = doc.getText() != null ? doc.getText() : "";
            int chars = text.length();
            int estTokens = budgetEstimator.estimateTokens(text);

            boolean exceedsLimit = chars > maxDocumentChars || estTokens > maxDocumentTokens;
            boolean qualifiesForTopAudit = topAuditsHeap.size() < TOP_AUDIT_LIMIT
                    || comparePrimitivesToAudit(chars, estTokens, i, topAuditsHeap.peek()) > 0;

            if (!exceedsLimit && !qualifiesForTopAudit) {
                continue;
            }

            Map<String, Object> meta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();
            String type = String.valueOf(meta.getOrDefault("type", "UNKNOWN"));
            String className = String.valueOf(meta.getOrDefault("className", "UNKNOWN"));
            String elementName = String.valueOf(meta.getOrDefault("elementName", "UNKNOWN"));
            String filePath = String.valueOf(meta.getOrDefault("filePath", "UNKNOWN"));
            String chunkId = String.valueOf(meta.getOrDefault("chunkId", "UNKNOWN"));

            DocumentAudit audit = new DocumentAudit(i, type, className, elementName, filePath, chars, estTokens, chunkId);

            if (qualifiesForTopAudit) {
                if (topAuditsHeap.size() < TOP_AUDIT_LIMIT) {
                    topAuditsHeap.offer(audit);
                } else {
                    topAuditsHeap.poll();
                    topAuditsHeap.offer(audit);
                }
            }

            if (exceedsLimit && violatingAudit == null) {
                violatingAudit = audit;
            }
        }

        List<DocumentAudit> topAudits = new ArrayList<>(topAuditsHeap);
        topAudits.sort(AUDIT_MIN_HEAP_ORDER.reversed());

        log.info("=== EMBEDDING BUDGET OBSERVABILITY LOG (TOP 20 LARGEST DOCUMENTS) ===");
        for (int i = 0; i < topAudits.size(); i++) {
            DocumentAudit a = topAudits.get(i);
            log.info(String.format("TOP-%-2d [Index %-4d] %-15s | %-25s | %-25s | chunkId=%s | chars=%-6d | estTokens=%-5d | path=%s",
                    i + 1, a.index(), a.type(), a.className(), a.elementName(), a.chunkId(), a.charCount(), a.estimatedTokens(), a.filePath()));
        }
        log.info("==========================================================================================");

        if (violatingAudit != null) {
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
