package com.shravan.jcode_intelligence.parser.spi;

/**
 * Strategy interface for evaluating whether source code content fits
 * within an embedding model's capacity limit.
 */
public interface ChunkBudgetEstimator {

    /**
     * Returns true if the provided text exceeds the maximum allowable method budget.
     */
    boolean exceedsMethodBudget(String content);

    /**
     * Returns true if the provided text exceeds the maximum fragment budget.
     */
    boolean exceedsFragmentBudget(String content);

    /**
     * Returns true if the provided text exceeds the absolute maximum document embedding limit.
     */
    boolean exceedsDocumentBudget(String content);

    int getMaxMethodBudget();

    int getMaxFragmentBudget();

    int getMaxSummaryMethods();

    int getMaxSummaryFields();

    int getMaxFieldBudget();

    int getMaxDocumentBudget();

    /**
     * Estimates the number of model tokens required for {@code content}.
     */
    default int estimateTokens(String content) {
        return content == null ? 0 : content.length() / 4;
    }

    /**
     * Returns the effective maximum usable embedding token budget per document.
     */
    default int getMaxDocumentTokens() {
        return Math.max(1, getMaxDocumentBudget() / 4);
    }

    /**
     * Returns the effective maximum token target per method fragment.
     */
    default int getMaxFragmentTokens() {
        int maxDocChars = Math.max(1, getMaxDocumentBudget());
        int maxDocTokens = Math.max(1, getMaxDocumentTokens());
        long scaled = ((long) maxDocTokens * Math.max(1, getMaxFragmentBudget())) / maxDocChars;
        return Math.max(1, (int) Math.min(maxDocTokens, scaled));
    }

    /**
     * Returns true if the estimated token count of {@code content} exceeds {@link #getMaxDocumentTokens()}.
     */
    default boolean exceedsDocumentTokenBudget(String content) {
        return estimateTokens(content) > getMaxDocumentTokens();
    }
}
