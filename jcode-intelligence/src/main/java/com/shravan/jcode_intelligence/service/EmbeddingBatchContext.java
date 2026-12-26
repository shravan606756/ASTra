package com.shravan.jcode_intelligence.service;

/**
 * Immutable attribution context identifying the streaming pass and sub-batch
 * from which an embedding batch was dispatched.
 *
 * @param passNumber    1-based streaming pass index (0 when invoked outside streaming passes)
 * @param subBatchIndex 1-based sub-batch index within the pass (0 when unspecified)
 */
public record EmbeddingBatchContext(int passNumber, int subBatchIndex) {
    public static final EmbeddingBatchContext NONE = new EmbeddingBatchContext(0, 0);
}
