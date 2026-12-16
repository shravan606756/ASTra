package com.shravan.jcode_intelligence.enrichment;

import java.util.Collections;
import java.util.Map;

/**
 * Lightweight hydrated projection of a Stage 1 chunk carrying only its deterministic document UUID
 * and metadata map (explicitly excluding document {@code content} and dense {@code embedding}).
 */
public record ChunkMetadataView(
        String id,
        Map<String, Object> metadata
) {
    public ChunkMetadataView {
        metadata = metadata != null ? metadata : Collections.emptyMap();
    }
}
