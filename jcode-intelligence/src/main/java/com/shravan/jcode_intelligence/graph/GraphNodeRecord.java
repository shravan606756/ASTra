package com.shravan.jcode_intelligence.graph;

import java.util.List;

/**
 * Immutable code-graph node keyed by the canonical deterministic UUID generated via
 * {@link com.shravan.jcode_intelligence.converter.DocumentConverter} /
 * {@link com.shravan.jcode_intelligence.util.DocumentIdGenerator}.
 */
public record GraphNodeRecord(
        String repositoryId,
        String generationId,
        String nodeId,
        String chunkId,
        String logicalId,
        String parentChunkId,
        String nodeType,
        String packageName,
        String className,
        String elementName,
        String signature,
        String identityKey,
        String filePath,
        int startLine,
        int endLine,
        String superClass,
        List<String> interfaces,
        List<String> modifiers
) {
    public GraphNodeRecord {
        interfaces = interfaces != null ? List.copyOf(interfaces) : List.of();
        modifiers = modifiers != null ? List.copyOf(modifiers) : List.of();
    }
}
