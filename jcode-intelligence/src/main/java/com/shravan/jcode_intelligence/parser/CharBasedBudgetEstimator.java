package com.shravan.jcode_intelligence.parser;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingBudgetConfig;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.parser.spi.TokenEstimator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Budget estimator combining fast character-length AST thresholds from {@link ChunkingConfig}
 * with model-aware token budgeting from {@link EmbeddingBudgetConfig}.
 */
@Component
public class CharBasedBudgetEstimator implements ChunkBudgetEstimator {

    private final ChunkingConfig config;
    private final EmbeddingBudgetConfig embeddingBudgetConfig;
    private final TokenEstimator tokenEstimator;

    public CharBasedBudgetEstimator(ChunkingConfig config) {
        this(config, new EmbeddingBudgetConfig());
    }

    @Autowired
    public CharBasedBudgetEstimator(
            ChunkingConfig config,
            @Autowired(required = false) EmbeddingBudgetConfig embeddingBudgetConfig) {
        this(config, embeddingBudgetConfig, resolveTokenEstimator(embeddingBudgetConfig));
    }

    public CharBasedBudgetEstimator(
            ChunkingConfig config,
            EmbeddingBudgetConfig embeddingBudgetConfig,
            TokenEstimator tokenEstimator) {
        this.config = config != null ? config : new ChunkingConfig();
        this.embeddingBudgetConfig = embeddingBudgetConfig != null
                ? embeddingBudgetConfig
                : new EmbeddingBudgetConfig();
        this.tokenEstimator = tokenEstimator != null
                ? tokenEstimator
                : resolveTokenEstimator(this.embeddingBudgetConfig);
    }

    private static TokenEstimator resolveTokenEstimator(EmbeddingBudgetConfig budgetConfig) {
        EmbeddingBudgetConfig effectiveConfig = budgetConfig != null ? budgetConfig : new EmbeddingBudgetConfig();
        int effectiveTokens = effectiveConfig.getEffectiveTokenBudget();
        if (effectiveConfig.getTokenEstimator() == EmbeddingBudgetConfig.TokenEstimatorType.CHAR_APPROX) {
            return text -> text == null ? 0 : text.length() / 4;
        }
        return new CodeAwareTokenEstimator(effectiveTokens);
    }

    @Override
    public boolean exceedsMethodBudget(String content) {
        if (content == null) return false;
        return content.length() > config.getMaxMethodChars();
    }

    @Override
    public boolean exceedsFragmentBudget(String content) {
        if (content == null) return false;
        return content.length() > config.getMaxFragmentChars();
    }

    @Override
    public boolean exceedsDocumentBudget(String content) {
        if (content == null) return false;
        return content.length() > config.getMaxDocumentChars()
                || exceedsDocumentTokenBudget(content);
    }

    @Override
    public int estimateTokens(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        return tokenEstimator.estimateTokens(content);
    }

    @Override
    public int getMaxDocumentTokens() {
        return embeddingBudgetConfig.getEffectiveTokenBudget();
    }

    @Override
    public int getMaxFragmentTokens() {
        int maxDocTokens = getMaxDocumentTokens();
        int maxDocChars = Math.max(1, config.getMaxDocumentChars());
        int maxFragChars = Math.max(1, config.getMaxFragmentChars());
        if (maxFragChars >= maxDocChars) {
            return maxDocTokens;
        }
        long scaled = ((long) maxDocTokens * maxFragChars) / maxDocChars;
        return Math.max(1, (int) Math.min(maxDocTokens, scaled));
    }

    @Override
    public boolean exceedsDocumentTokenBudget(String content) {
        if (content == null) {
            return false;
        }
        return estimateTokens(content) > getMaxDocumentTokens();
    }

    @Override
    public int getMaxMethodBudget() {
        return config.getMaxMethodChars();
    }

    @Override
    public int getMaxFragmentBudget() {
        return config.getMaxFragmentChars();
    }

    @Override
    public int getMaxSummaryMethods() {
        return config.getMaxSummaryMethods();
    }

    @Override
    public int getMaxSummaryFields() {
        return config.getMaxSummaryFields();
    }

    @Override
    public int getMaxFieldBudget() {
        return config.getMaxFieldChars();
    }

    @Override
    public int getMaxDocumentBudget() {
        return config.getMaxDocumentChars();
    }

    public EmbeddingBudgetConfig getEmbeddingBudgetConfig() {
        return embeddingBudgetConfig;
    }
}
