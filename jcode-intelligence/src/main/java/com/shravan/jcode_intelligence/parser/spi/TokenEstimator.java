package com.shravan.jcode_intelligence.parser.spi;

/**
 * Strategy interface for estimating embedding token counts from text.
 */
@FunctionalInterface
public interface TokenEstimator {

    /**
     * Estimates the number of model tokens required to encode {@code text}.
     *
     * @param text document text (nullable)
     * @return estimated non-negative token count
     */
    int estimateTokens(String text);
}
