package com.shravan.jcode_intelligence.config;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Provider- and model-aware embedding token budget configuration.
 *
 * <p>Calibrated by default to {@code nomic-embed-text}'s 2,048-token context window
 * with 128 reserved headroom tokens (yielding 1,920 usable tokens per document),
 * while allowing reconfiguration for 512-, 2,048-, or 8,192-token models.
 */
@Configuration
@ConfigurationProperties(prefix = "astra.embedding")
public class EmbeddingBudgetConfig {

    /** Strategy for estimating embedding tokens from converted document text. */
    public enum TokenEstimatorType {
        CODE_AWARE,
        CHAR_APPROX
    }

    /** Policy applied when a converted document exceeds the effective token or character budget. */
    public enum ContextOverflowPolicy {
        REFRAGMENT,
        FAIL
    }

    /** Nested Ollama-specific options bound under {@code astra.embedding.ollama.*}. */
    public static class OllamaOptionsProperties {
        private Boolean truncate = Boolean.FALSE;
        private Integer numCtx;
        private String keepAlive;

        public Boolean getTruncate() {
            return truncate;
        }

        public void setTruncate(Boolean truncate) {
            this.truncate = truncate;
        }

        public Integer getNumCtx() {
            return numCtx;
        }

        public void setNumCtx(Integer numCtx) {
            this.numCtx = numCtx;
        }

        public String getKeepAlive() {
            return keepAlive;
        }

        public void setKeepAlive(String keepAlive) {
            this.keepAlive = keepAlive;
        }
    }

    private int contextTokens = 2048;
    private int reservedTokens = 128;
    private TokenEstimatorType tokenEstimator = TokenEstimatorType.CODE_AWARE;
    private ContextOverflowPolicy contextOverflowPolicy = ContextOverflowPolicy.REFRAGMENT;
    private OllamaOptionsProperties ollama = new OllamaOptionsProperties();

    public EmbeddingBudgetConfig() {
    }

    public EmbeddingBudgetConfig(int contextTokens, int reservedTokens) {
        this(contextTokens, reservedTokens, TokenEstimatorType.CODE_AWARE, ContextOverflowPolicy.REFRAGMENT);
    }

    public EmbeddingBudgetConfig(
            int contextTokens,
            int reservedTokens,
            TokenEstimatorType tokenEstimator,
            ContextOverflowPolicy contextOverflowPolicy) {
        this.contextTokens = contextTokens;
        this.reservedTokens = reservedTokens;
        this.tokenEstimator = tokenEstimator != null ? tokenEstimator : TokenEstimatorType.CODE_AWARE;
        this.contextOverflowPolicy = contextOverflowPolicy != null
                ? contextOverflowPolicy
                : ContextOverflowPolicy.REFRAGMENT;
        validate();
    }

    @PostConstruct
    public void validate() {
        if (contextTokens <= 0) {
            throw new IllegalArgumentException(
                    "astra.embedding.context-tokens must be positive, got: " + contextTokens);
        }
        if (reservedTokens < 0) {
            throw new IllegalArgumentException(
                    "astra.embedding.reserved-tokens must be non-negative, got: " + reservedTokens);
        }
        if (contextTokens - reservedTokens <= 0) {
            throw new IllegalArgumentException(String.format(
                    "Effective embedding token budget (contextTokens=%d - reservedTokens=%d) must be positive",
                    contextTokens, reservedTokens));
        }
        if (tokenEstimator == null) {
            tokenEstimator = TokenEstimatorType.CODE_AWARE;
        }
        if (contextOverflowPolicy == null) {
            contextOverflowPolicy = ContextOverflowPolicy.REFRAGMENT;
        }
        if (ollama == null) {
            ollama = new OllamaOptionsProperties();
        }
    }

    /**
     * Returns the usable embedding token ceiling ({@code contextTokens - reservedTokens}).
     */
    public int getEffectiveTokenBudget() {
        int effective = contextTokens - reservedTokens;
        if (effective <= 0) {
            throw new IllegalArgumentException(String.format(
                    "Effective embedding token budget (contextTokens=%d - reservedTokens=%d) must be positive",
                    contextTokens, reservedTokens));
        }
        return effective;
    }

    public int getContextTokens() {
        return contextTokens;
    }

    public void setContextTokens(int contextTokens) {
        if (contextTokens <= 0) {
            throw new IllegalArgumentException(
                    "astra.embedding.context-tokens must be positive, got: " + contextTokens);
        }
        this.contextTokens = contextTokens;
    }

    public int getReservedTokens() {
        return reservedTokens;
    }

    public void setReservedTokens(int reservedTokens) {
        if (reservedTokens < 0) {
            throw new IllegalArgumentException(
                    "astra.embedding.reserved-tokens must be non-negative, got: " + reservedTokens);
        }
        this.reservedTokens = reservedTokens;
    }

    public TokenEstimatorType getTokenEstimator() {
        return tokenEstimator;
    }

    public void setTokenEstimator(TokenEstimatorType tokenEstimator) {
        this.tokenEstimator = tokenEstimator != null ? tokenEstimator : TokenEstimatorType.CODE_AWARE;
    }

    public ContextOverflowPolicy getContextOverflowPolicy() {
        return contextOverflowPolicy;
    }

    public void setContextOverflowPolicy(ContextOverflowPolicy contextOverflowPolicy) {
        this.contextOverflowPolicy = contextOverflowPolicy != null
                ? contextOverflowPolicy
                : ContextOverflowPolicy.REFRAGMENT;
    }

    public OllamaOptionsProperties getOllama() {
        return ollama;
    }

    public void setOllama(OllamaOptionsProperties ollama) {
        this.ollama = ollama != null ? ollama : new OllamaOptionsProperties();
    }
}
