package com.shravan.astra.llm;

import com.shravan.astra.dto.response.ChunkResponse;
import com.shravan.astra.dto.response.GroupedSourceResponse;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Formats retrieved and budgeted {@link Document} instances into client-facing
 * {@link ChunkResponse} DTOs with path normalization and coordinate-level deduplication.
 */
@Component
public class ResponseFormatter {

    /**
     * Converts a collection of documents into deduplicated, path-normalized {@link ChunkResponse} records.
     * Keeps the first document for each key formed from repository ID, normalized path,
     * start and end lines, and element name, preserving encounter order. A nonblank
     * chunk ID replaces the coordinate portion only when the path and element name
     * are empty and both line numbers are zero. Missing or nonnumeric lines become zero.
     *
     * @param documents list of supplied context documents (nullable)
     * @return deduplicated list of formatted chunk responses; empty for null or empty input
     * @throws NullPointerException if a document is null
     * @throws ClassCastException if a document's chunkId metadata is non-null and not a String
     */
    public List<ChunkResponse> formatChunks(List<Document> documents) {
        List<ChunkResponse> responses = new ArrayList<>();
        if (documents == null || documents.isEmpty()) {
            return responses;
        }

        Set<String> seenKeys = new LinkedHashSet<>();

        for (Document doc : documents) {
            Map<String, Object> meta = doc.getMetadata();
            String type = String.valueOf(meta.getOrDefault("type", ""));
            String repoId = String.valueOf(meta.getOrDefault("repositoryId", "default"));
            String packageName = String.valueOf(meta.getOrDefault("packageName", ""));
            String className = String.valueOf(meta.getOrDefault("className", ""));
            String elementName = String.valueOf(meta.getOrDefault("elementName", ""));
            String signature = String.valueOf(meta.getOrDefault("signature", ""));
            String rawPath = String.valueOf(meta.getOrDefault("filePath", ""));
            String normalizedPath = normalizeFilePath(rawPath);

            int startLine = meta.get("startLine") instanceof Number ? ((Number) meta.get("startLine")).intValue() : 0;
            int endLine = meta.get("endLine") instanceof Number ? ((Number) meta.get("endLine")).intValue() : 0;

            String chunkId = (String) meta.get("chunkId");
            // Coordinate tuple: (repositoryId, normalizedFilePath, startLine, endLine, elementName)
            // aligned with Issue #44. chunkId serves as secondary fallback when coordinate attributes are absent.
            String deduplicationKey = String.format("%s:%s:%d:%d:%s", repoId, normalizedPath, startLine, endLine, elementName);
            if (normalizedPath.isEmpty() && startLine == 0 && endLine == 0 && elementName.isEmpty() && chunkId != null && !chunkId.isBlank()) {
                deduplicationKey = String.format("%s:id:%s", repoId, chunkId);
            }

            if (seenKeys.add(deduplicationKey)) {
                ChunkResponse response = new ChunkResponse(
                        type,
                        repoId,
                        packageName,
                        className,
                        elementName,
                        signature,
                        normalizedPath,
                        startLine,
                        endLine,
                        doc.getText()
                );
                responses.add(response);
            }
        }
        return responses;
    }

    /**
     * Trims leading and trailing whitespace and replaces backslashes with forward slashes ('/').
     *
     * @param rawPath raw file path string (nullable)
     * @return normalized forward-slash path, or empty string if input was null/blank
     */
    public String normalizeFilePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        return rawPath.trim().replace('\\', '/');
    }

    /**
     * Groups granular chunk responses by their source file and enclosing class header.
     * Consolidates multiple method and snippet ranges into a single source file entry
     * while preserving all underlying granular {@link ChunkResponse} coordinate records.
     *
     * @param chunks list of formatted chunk responses
     * @return consolidated list of grouped source responses
     */
    public List<GroupedSourceResponse> groupSourcesByFile(List<ChunkResponse> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }

        Map<String, GroupedSourceResponse> groupedMap = new LinkedHashMap<>();

        for (ChunkResponse chunk : chunks) {
            String repoId = chunk.getRepositoryId() != null ? chunk.getRepositoryId() : "default";
            String filePath = normalizeFilePath(chunk.getFilePath());
            String pkgName = resolvePackageName(chunk);
            boolean isPackage = isPackageChunk(chunk, filePath, pkgName);

            String groupKey = isPackage
                    ? repoId + ":PACKAGE:" + (pkgName.isBlank() ? "default" : pkgName)
                    : repoId + ":" + filePath;

            GroupedSourceResponse group = groupedMap.computeIfAbsent(groupKey, k -> {
                GroupedSourceResponse g = new GroupedSourceResponse();
                g.setRepositoryId(repoId);
                g.setFilePath(isPackage ? "" : filePath);
                g.setClassName(chunk.getClassName());
                g.setSourceType(isPackage ? "PACKAGE" : "FILE");
                g.setPackageName(pkgName.isBlank() ? null : pkgName);
                return g;
            });

            if ((group.getClassName() == null || group.getClassName().isBlank())
                    && chunk.getClassName() != null && !chunk.getClassName().isBlank()) {
                group.setClassName(chunk.getClassName());
            }
            if ((group.getPackageName() == null || group.getPackageName().isBlank())
                    && !pkgName.isBlank()) {
                group.setPackageName(pkgName);
            }

            group.getChunks().add(chunk);

            if (!isPackage && chunk.getStartLine() > 0 && chunk.getEndLine() >= chunk.getStartLine()) {
                String range = chunk.getStartLine() + "-" + chunk.getEndLine();
                if (!group.getLineRanges().contains(range)) {
                    group.getLineRanges().add(range);
                }
            }

            if (!isPackage) {
                String symbol = chunk.getElementName();
                if (symbol == null || symbol.isBlank()) {
                    symbol = chunk.getClassName();
                }
                if (symbol != null && !symbol.isBlank()) {
                    String trimmed = symbol.trim();
                    if (!group.getSymbols().contains(trimmed)) {
                        group.getSymbols().add(trimmed);
                    }
                }
            }
        }

        return new ArrayList<>(groupedMap.values());
    }

    private boolean isPackageChunk(ChunkResponse chunk, String normalizedFilePath, String pkgName) {
        if (chunk == null) {
            return false;
        }
        if ("PACKAGE".equalsIgnoreCase(chunk.getType())) {
            return true;
        }
        return normalizedFilePath.isBlank()
                && (chunk.getClassName() == null || chunk.getClassName().isBlank())
                && !pkgName.isBlank()
                && (chunk.getType() == null || chunk.getType().isBlank());
    }

    private String resolvePackageName(ChunkResponse chunk) {
        if (chunk == null) {
            return "";
        }
        if (chunk.getPackageName() != null && !chunk.getPackageName().isBlank()) {
            return chunk.getPackageName().trim();
        }
        if ("PACKAGE".equalsIgnoreCase(chunk.getType())
                && chunk.getElementName() != null && !chunk.getElementName().isBlank()) {
            return chunk.getElementName().trim();
        }
        return "";
    }
}
