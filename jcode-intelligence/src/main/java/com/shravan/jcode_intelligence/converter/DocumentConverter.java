package com.shravan.jcode_intelligence.converter;

import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Converts {@link CodeChunk} instances into Spring AI {@link Document}
 * objects suitable for embedding and storage in vector stores, and provides
 * deterministic pre-staging refragmentation for documents that exceed
 * model-aware token or character embedding budgets.
 *
 * <p>Ensures that no metadata key with a null value is ever added to a Document,
 * fully satisfying Spring AI's requirement that metadata values must never be null.
 */
@Component
public class DocumentConverter {

    private static final Logger log = LoggerFactory.getLogger(DocumentConverter.class);

    public Document convert(CodeChunk chunk) {

        Map<String, Object> metadata = new HashMap<>();

        // ── Core identity ─────────────────────────────────────
        putIfNotNull(metadata, "type", chunk.getType());
        putIfNotNull(metadata, "repositoryId",
                chunk.getRepositoryId() == null || chunk.getRepositoryId().isBlank()
                        ? "default" : chunk.getRepositoryId());
        putIfNotNull(metadata, "packageName", chunk.getPackageName());
        putIfNotNull(metadata, "className", chunk.getClassName());
        putIfNotNull(metadata, "elementName", chunk.getElementName());
        putIfNotNull(metadata, "signature", chunk.getSignature());
        putIfNotNull(metadata, "identityKey", chunk.getIdentityKey());
        putIfNotNull(metadata, DocumentIdGenerator.METADATA_IDENTITY_VERSION,
                chunk.getIdentityVersion() != null ? chunk.getIdentityVersion() : DocumentIdGenerator.IDENTITY_VERSION);
        putIfNotNull(metadata, "filePath", chunk.getFilePath());

        metadata.put("startLine", chunk.getStartLine());
        metadata.put("endLine", chunk.getEndLine());

        putIfNotNull(metadata, "language", chunk.getLanguage());
        putIfNotNull(metadata, "imports", chunk.getImports());
        putIfNotNull(metadata, "annotations", chunk.getAnnotations());
        putIfNotNull(metadata, "modifiers", chunk.getModifiers());

        // ── Hierarchy & Nesting ───────────────────────────────
        putIfNotNull(metadata, "parentChunkId", chunk.getParentChunkId());
        metadata.put("nestingDepth", chunk.getNestingDepth());
        putIfNotNull(metadata, "outerClassName", chunk.getOuterClassName());

        // ── Type-declaration metadata ─────────────────────────
        putIfNotNull(metadata, "javadoc", chunk.getJavadoc());
        putIfNotNull(metadata, "superClass", chunk.getSuperClass());
        putIfNotNull(metadata, "interfaces", chunk.getInterfaces());

        // ── Extensible Relationships ──────────────────────────
        if (chunk.getRelationships() != null && !chunk.getRelationships().isEmpty()) {
            Map<String, List<String>> cleanRels = new HashMap<>();
            for (Map.Entry<String, List<String>> entry : chunk.getRelationships().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isEmpty()) {
                    cleanRels.put(entry.getKey(), entry.getValue());
                }
            }
            putIfNotNull(metadata, "relationships", cleanRels);
        }

        // ── Fragment metadata ─────────────────────────────────
        putIfNotNull(metadata, "fragmentIndex", chunk.getFragmentIndex());
        putIfNotNull(metadata, "methodName", chunk.getMethodName());
        putIfNotNull(metadata, "parentCallableId", chunk.getParentCallableId());
        putIfNotNull(metadata, "logicalId", chunk.getLogicalId());

        // ── Chunk ID for parent-child lookups ─────────────────
        putIfNotNull(metadata, "chunkId", chunk.getId());

        // ── Diagnostics & Sizing ──────────────────────────────
        metadata.put("contentLength", chunk.getContentLength());
        metadata.put("originalElementLength", chunk.getOriginalElementLength());
        metadata.put("summarized", chunk.isSummarized());
        metadata.put("fragmented", chunk.isFragmented());

        if (log.isDebugEnabled()) {
            log.debug("Converted CodeChunk: [element={}, type={}, repositoryId={}, parentChunkId={}]",
                    chunk.getElementName(), chunk.getType(),
                    chunk.getRepositoryId(), chunk.getParentChunkId());
        }

        String content = chunk.getContent() != null ? chunk.getContent() : "";
        // Ensure enclosing context and versioned identities reach embedded text if not already present in raw chunk
        if (!content.isBlank() && chunk.getClassName() != null && !chunk.getClassName().isBlank()) {
            if (!content.startsWith("// Package:") && !content.startsWith("// Enclosing:")
                    && !content.startsWith("package ") && !content.startsWith("// (default package)")
                    && !content.startsWith("Package:") && !content.startsWith("// Fragment")) {
                StringBuilder sb = new StringBuilder();
                if (chunk.getPackageName() != null && !chunk.getPackageName().isBlank()) {
                    sb.append("// Package: ").append(chunk.getPackageName()).append("\n");
                }
                sb.append("// Enclosing: ").append(chunk.getClassName()).append("\n");
                if (chunk.getLogicalId() != null && !chunk.getLogicalId().isBlank()) {
                    sb.append("// Logical ID: ").append(chunk.getLogicalId()).append("\n");
                }
                sb.append(content);
                content = sb.toString();
            }
        }
        String docId = DocumentIdGenerator.generateDeterministicId(chunk);
        return new Document(docId, content, metadata);
    }

    public List<Document> convert(List<CodeChunk> chunks) {

        List<Document> documents = new ArrayList<>();

        if (chunks != null) {
            for (CodeChunk chunk : chunks) {
                if (chunk != null) {
                    documents.add(convert(chunk));
                }
            }
        }

        return documents;
    }

    /**
     * Converts {@link CodeChunk}s to {@link Document}s and refragments any document exceeding the
     * effective token or character ceiling before Lucene/pgvector staging.
     */
    public List<Document> convertAndRefragment(List<CodeChunk> chunks, ChunkBudgetEstimator budgetEstimator) {
        return refragmentOversizedDocuments(convert(chunks), budgetEstimator);
    }

    /**
     * Deterministically refragments any {@link Document} exceeding {@code budgetEstimator}'s
     * document character or token ceiling into child {@link Document}s that preserve 100%
     * of the body text and fit within both limits including their converted header prefix.
     *
     * <p>Static so callers with mocked {@link DocumentConverter} beans can invoke refragmentation
     * safely without losing documents to unstubbed mock returns.
     */
    public static List<Document> refragmentOversizedDocuments(
            List<Document> documents,
            ChunkBudgetEstimator budgetEstimator) {
        if (documents == null || documents.isEmpty() || budgetEstimator == null) {
            return documents != null ? documents : List.of();
        }

        List<Document> result = null;
        for (int i = 0; i < documents.size(); i++) {
            Document doc = documents.get(i);
            if (doc == null) {
                continue;
            }
            String text = doc.getText() != null ? doc.getText() : "";
            if (!exceedsBudget(text, budgetEstimator)) {
                if (result != null) {
                    result.add(doc);
                }
                continue;
            }

            if (result == null) {
                result = new ArrayList<>(documents.size() + 4);
                for (int j = 0; j < i; j++) {
                    if (documents.get(j) != null) {
                        result.add(documents.get(j));
                    }
                }
            }
            refragmentDocument(doc, budgetEstimator).forEach(result::add);
        }

        return result != null ? result : documents;
    }

    private static boolean exceedsBudget(String text, ChunkBudgetEstimator budgetEstimator) {
        return text.length() > budgetEstimator.getMaxDocumentBudget()
                || budgetEstimator.estimateTokens(text) > budgetEstimator.getMaxDocumentTokens();
    }

    /** Produces children on demand so streaming dispatch can bound the prepared document buffer. */
    public static Stream<Document> refragmentDocument(Document parentDoc, ChunkBudgetEstimator budgetEstimator) {
        String text = parentDoc.getText() != null ? parentDoc.getText() : "";
        if (budgetEstimator == null || !exceedsBudget(text, budgetEstimator)) {
            return Stream.of(parentDoc);
        }
        int maxChars = Math.max(1, budgetEstimator.getMaxDocumentBudget());
        int maxTokens = Math.max(1, budgetEstimator.getMaxDocumentTokens());

        String headerPrefix = extractHeaderPrefix(text);
        int sourceHeaderLength = headerPrefix.length();
        if (!headerPrefix.isEmpty()) {
            // Only keep header prefix across children if it leaves meaningful room for body content
            if (headerPrefix.length() >= maxChars - 32
                    || budgetEstimator.estimateTokens(headerPrefix) >= maxTokens - 16) {
                headerPrefix = "";
            }
        }
        String body = text.substring(headerPrefix.length());
        if (body.isEmpty()) {
            body = text;
            headerPrefix = "";
        }

        int sourceStartOffset = sourceHeaderLength - headerPrefix.length();
        List<BodySlice> slices = partitionBodyDeterministically(
                body, headerPrefix, sourceStartOffset, maxChars, maxTokens, budgetEstimator);
        int fragmentCount = slices.size();

        Map<String, Object> baseMeta = parentDoc.getMetadata() != null ? parentDoc.getMetadata() : Map.of();
        String parentDocId = (parentDoc.getId() != null && !parentDoc.getId().isBlank())
                ? parentDoc.getId()
                : DocumentIdGenerator.generateDeterministicId(
                        String.valueOf(baseMeta.getOrDefault("repositoryId", "default")),
                        baseMeta.get("chunkId") != null ? String.valueOf(baseMeta.get("chunkId")) : null,
                        text);
        String origChunkId = baseMeta.get("chunkId") != null ? String.valueOf(baseMeta.get("chunkId")) : null;
        String logicalParentChunkId = (origChunkId != null && !origChunkId.isBlank()) ? origChunkId : parentDocId;

        String prefix = headerPrefix;
        String sourceBody = body;
        boolean sourceAligned = isSourceAlignedDocument(baseMeta);
        return IntStream.range(0, fragmentCount).mapToObj(idx -> {
            BodySlice slice = slices.get(idx);
            String childText = prefix + sourceBody.substring(slice.start(), slice.end());
            String childDocId = UUID.nameUUIDFromBytes(
                    (DocumentIdGenerator.IDENTITY_VERSION + ":refrag:" + parentDocId + ":frag" + idx)
                            .getBytes(StandardCharsets.UTF_8))
                    .toString();

            Map<String, Object> childMeta = new LinkedHashMap<>(baseMeta);
            childMeta.put("parent_chunk_id", logicalParentChunkId);
            if (!childMeta.containsKey("parentChunkId") || childMeta.get("parentChunkId") == null) {
                childMeta.put("parentChunkId", logicalParentChunkId);
            }
            if (!childMeta.containsKey("parentCallableId") && origChunkId != null && !origChunkId.isBlank()) {
                childMeta.put("parentCallableId", origChunkId);
            }
            childMeta.put("chunkId", logicalParentChunkId + "#refrag" + idx);
            childMeta.put("fragment_index", idx);
            childMeta.put("fragment_count", fragmentCount);
            childMeta.put("fragmentIndex", idx);
            childMeta.put("fragmented", true);
            childMeta.put("contentLength", childText.length());
            if (baseMeta.containsKey("type") && !childMeta.containsKey("chunkType")) {
                childMeta.put("chunkType", baseMeta.get("type"));
            }

            if (sourceAligned
                    && baseMeta.get("startLine") instanceof Number startLine
                    && baseMeta.get("endLine") instanceof Number endLine) {
                int parentStart = startLine.intValue();
                int parentEnd = endLine.intValue();
                childMeta.put("startLine", Math.min(parentEnd, parentStart + slice.startLineOffset()));
                childMeta.put("endLine", Math.min(parentEnd, parentStart + slice.endLineOffset()));
            }
            return new Document(childDocId, childText, childMeta);
        });
    }

    /**
     * Only verbatim source chunks (methods, constructors, non-summarized fields) have line
     * numbers that correspond 1:1 with newline offsets in their text. Synthesized summaries
     * (CLASS/INTERFACE/ENUM/RECORD/PACKAGE or summarized fields) and {@code METHOD_FRAGMENT}
     * chunks (whose text includes synthetic signature/variable-context preambles) must keep
     * the parent range intact.
     */
    private static boolean isSourceAlignedDocument(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return true;
        }
        if (Boolean.TRUE.equals(metadata.get("summarized"))) {
            return false;
        }
        Object rawType = metadata.get("type");
        if (rawType == null) {
            rawType = metadata.get("chunkType");
        }
        if (rawType == null) {
            return true;
        }
        String type = String.valueOf(rawType);
        return !"CLASS".equals(type)
                && !"INTERFACE".equals(type)
                && !"ENUM".equals(type)
                && !"RECORD".equals(type)
                && !"PACKAGE".equals(type)
                && !"METHOD_FRAGMENT".equals(type);
    }

    private static String extractHeaderPrefix(String text) {
        int pos = 0;
        int len = text.length();
        int headerLines = 0;
        while (pos < len && headerLines < 5) {
            int lineEnd = text.indexOf('\n', pos);
            if (lineEnd < 0) {
                break;
            }
            String line = text.substring(pos, lineEnd);
            if (line.startsWith("// Package:")
                    || line.startsWith("// Enclosing:")
                    || line.startsWith("// Enclosing type:")
                    || line.startsWith("// Class Purpose:")
                    || line.startsWith("// Logical ID:")
                    || line.startsWith("// Fragment ")) {
                pos = lineEnd + 1;
                headerLines++;
            } else {
                break;
            }
        }
        return pos > 0 ? text.substring(0, pos) : "";
    }

    private record BodySlice(int start, int end, int startLineOffset, int endLineOffset) {}

    private static List<BodySlice> partitionBodyDeterministically(
            String body,
            String headerPrefix,
            int sourceStartOffset,
            int maxChars,
            int maxTokens,
            ChunkBudgetEstimator budgetEstimator) {
        List<BodySlice> slices = new ArrayList<>();
        int len = body.length();
        int pos = 0;
        int lineOffset = 0;
        int maxBodyChars = Math.max(1, maxChars - headerPrefix.length());

        while (pos < len) {
            int hardEnd = Math.min(len, pos + maxBodyChars);
            int fitEnd = findMaxFittingEnd(body, pos, hardEnd, headerPrefix, maxTokens, budgetEstimator);

            if (fitEnd < len) {
                int boundaryEnd = safeCodePointEnd(body, pos, snapToCleanBoundary(body, pos, fitEnd));
                if (boundaryEnd > pos
                        && budgetEstimator.estimateTokens(headerPrefix + body.substring(pos, boundaryEnd)) <= maxTokens) {
                    fitEnd = boundaryEnd;
                }
            }
            String adjusted = headerPrefix + body.substring(pos, fitEnd);
            if (adjusted.length() > maxChars || budgetEstimator.estimateTokens(adjusted) > maxTokens) {
                throw new IllegalArgumentException("Cannot fit document slice within embedding budget");
            }
            int startLineOffset = lineOffset;
            for (int i = Math.max(pos, sourceStartOffset); i < fitEnd; i++) {
                if (body.charAt(i) == '\n') {
                    lineOffset++;
                }
            }
            int endLineOffset = lineOffset - (fitEnd > sourceStartOffset
                    && body.charAt(fitEnd - 1) == '\n' ? 1 : 0);
            slices.add(new BodySlice(pos, fitEnd, startLineOffset, endLineOffset));
            pos = fitEnd;
        }
        return slices;
    }

    private static int findMaxFittingEnd(
            String body,
            int start,
            int hardEnd,
            String headerPrefix,
            int maxTokens,
            ChunkBudgetEstimator budgetEstimator) {
        int safeHardEnd = safeCodePointEnd(body, start, hardEnd);
        String candidate = headerPrefix + body.substring(start, safeHardEnd);
        if (budgetEstimator.estimateTokens(candidate) <= maxTokens) {
            return safeHardEnd;
        }
        int lo = start + 1;
        int hi = hardEnd - 1;
        int best = safeCodePointEnd(body, start, lo);
        while (lo <= hi) {
            int mid = lo + (hi - lo) / 2;
            int safeMid = safeCodePointEnd(body, start, mid);
            String slice = headerPrefix + body.substring(start, safeMid);
            if (budgetEstimator.estimateTokens(slice) <= maxTokens) {
                best = safeMid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best;
    }

    private static int safeCodePointEnd(String text, int start, int end) {
        if (end > start && end < text.length()
                && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) {
            return end - 1 > start ? end - 1 : end + 1;
        }
        return end;
    }

    private static int snapToCleanBoundary(String body, int start, int fitEnd) {
        int windowLen = fitEnd - start;
        if (windowLen <= 1) {
            return fitEnd;
        }
        int minAcceptable = start + Math.max(1, windowLen / 2);

        // Prefer newline boundary first (bounded to [minAcceptable, fitEnd) to avoid quadratic scans)
        for (int i = fitEnd - 1; i >= minAcceptable; i--) {
            if (body.charAt(i) == '\n') {
                return i + 1;
            }
        }
        // Prefer statement / list delimiter boundaries
        for (int i = fitEnd - 1; i >= minAcceptable; i--) {
            char c = body.charAt(i);
            if (c == ';') {
                return i + 1;
            }
        }
        // Fallback to whitespace or comma boundary
        for (int i = fitEnd - 1; i >= minAcceptable; i--) {
            char c = body.charAt(i);
            if (Character.isWhitespace(c) || c == ',') {
                return i + 1;
            }
        }
        return fitEnd;
    }

    /**
     * Helper to insert entries into the metadata map ONLY if the value is non-null.
     * Also filters out blank strings and empty collections/maps to keep metadata clean.
     */
    private void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value == null) {
            return;
        }

        if (value instanceof String str) {
            if (!str.isBlank()) {
                map.put(key, str);
            }
        } else if (value instanceof Collection<?> col) {
            if (!col.isEmpty()) {
                map.put(key, col);
            }
        } else if (value instanceof Map<?, ?> m) {
            if (!m.isEmpty()) {
                map.put(key, m);
            }
        } else {
            map.put(key, value);
        }
    }
}
