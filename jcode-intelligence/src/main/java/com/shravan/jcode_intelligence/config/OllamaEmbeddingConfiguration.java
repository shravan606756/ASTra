package com.shravan.jcode_intelligence.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationConvention;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.model.SpringAIModelProperties;
import org.springframework.ai.model.SpringAIModels;
import org.springframework.ai.model.ollama.autoconfigure.OllamaEmbeddingProperties;
import org.springframework.ai.model.ollama.autoconfigure.OllamaInitializationProperties;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaEmbeddingOptions;
import org.springframework.ai.ollama.management.ModelManagementOptions;
import org.springframework.ai.ollama.management.PullModelStrategy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Explicit {@link OllamaEmbeddingOptions} and {@link OllamaEmbeddingModel} configuration.
 *
 * <p>Spring AI 2.1.0's {@link OllamaEmbeddingProperties#toOptions()} only copies {@code model},
 * {@code truncate}, and {@code keepAlive}, ignoring {@code numCtx}. This configuration builds
 * explicit options using {@link OllamaEmbeddingOptions#builder()} with deterministic
 * {@code truncate(false)} default and optional configured {@code numCtx}.
 */
@Configuration
@ConditionalOnClass(OllamaEmbeddingModel.class)
@EnableConfigurationProperties({
        OllamaEmbeddingProperties.class,
        OllamaInitializationProperties.class,
        EmbeddingBudgetConfig.class
})
public class OllamaEmbeddingConfiguration {

    @Bean
    public OllamaEmbeddingOptions ollamaEmbeddingOptions(
            OllamaEmbeddingProperties ollamaProperties,
            EmbeddingBudgetConfig budgetConfig,
            @Value("${spring.ai.ollama.embedding.options.num-ctx:#{null}}") Integer legacyOptionsNumCtx) {
        OllamaEmbeddingOptions.Builder builder = OllamaEmbeddingOptions.builder();
        if (ollamaProperties.getModel() != null && !ollamaProperties.getModel().isBlank()) {
            builder.model(ollamaProperties.getModel());
        }

        Boolean configuredTruncate = ollamaProperties.getTruncate() != null
                ? ollamaProperties.getTruncate()
                : (budgetConfig != null && budgetConfig.getOllama() != null
                        ? budgetConfig.getOllama().getTruncate()
                        : null);
        builder.truncate(configuredTruncate != null ? configuredTruncate : Boolean.FALSE);

        String keepAlive = ollamaProperties.getKeepAlive() != null
                ? ollamaProperties.getKeepAlive()
                : (budgetConfig != null && budgetConfig.getOllama() != null
                        ? budgetConfig.getOllama().getKeepAlive()
                        : null);
        if (keepAlive != null && !keepAlive.isBlank()) {
            builder.keepAlive(keepAlive);
        }

        Integer numCtx = (budgetConfig != null && budgetConfig.getOllama() != null
                && budgetConfig.getOllama().getNumCtx() != null)
                ? budgetConfig.getOllama().getNumCtx()
                : legacyOptionsNumCtx;
        if (numCtx != null && numCtx > 0) {
            builder.numCtx(numCtx);
        }

        return builder.build();
    }

    @Bean
    @ConditionalOnBean(OllamaApi.class)
    @ConditionalOnMissingBean(OllamaEmbeddingModel.class)
    @ConditionalOnProperty(
            name = SpringAIModelProperties.EMBEDDING_MODEL,
            havingValue = SpringAIModels.OLLAMA,
            matchIfMissing = true)
    public OllamaEmbeddingModel ollamaEmbeddingModel(
            OllamaApi ollamaApi,
            OllamaEmbeddingOptions ollamaEmbeddingOptions,
            OllamaInitializationProperties initProperties,
            ObjectProvider<ObservationRegistry> observationRegistry,
            ObjectProvider<EmbeddingModelObservationConvention> observationConvention) {
        PullModelStrategy pullStrategy = initProperties.getEmbedding().isInclude()
                ? initProperties.getPullModelStrategy()
                : PullModelStrategy.NEVER;

        ObservationRegistry resolvedRegistry = (observationRegistry != null)
                ? observationRegistry.getIfUnique(() -> ObservationRegistry.NOOP)
                : ObservationRegistry.NOOP;
        if (resolvedRegistry == null) {
            resolvedRegistry = ObservationRegistry.NOOP;
        }

        OllamaEmbeddingModel embeddingModel = new OllamaEmbeddingModel(
                ollamaApi,
                ollamaEmbeddingOptions,
                resolvedRegistry,
                new ModelManagementOptions(
                        pullStrategy,
                        initProperties.getEmbedding().getAdditionalModels(),
                        initProperties.getTimeout(),
                        initProperties.getMaxRetries())) {
            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                if (request != null && !(request.getOptions() instanceof OllamaEmbeddingOptions)) {
                    EmbeddingOptions reqOpts = request.getOptions();
                    OllamaEmbeddingOptions.Builder merged = OllamaEmbeddingOptions.builder()
                            .model(reqOpts != null
                                    ? ModelOptionsUtils.mergeOption(reqOpts.getModel(), ollamaEmbeddingOptions.getModel())
                                    : ollamaEmbeddingOptions.getModel())
                            .dimensions(reqOpts != null
                                    ? ModelOptionsUtils.mergeOption(reqOpts.getDimensions(), ollamaEmbeddingOptions.getDimensions())
                                    : ollamaEmbeddingOptions.getDimensions())
                            .keepAlive(ollamaEmbeddingOptions.getKeepAlive())
                            .truncate(ollamaEmbeddingOptions.getTruncate())
                            .numCtx(ollamaEmbeddingOptions.getNumCtx())
                            .useNUMA(ollamaEmbeddingOptions.getUseNUMA())
                            .numBatch(ollamaEmbeddingOptions.getNumBatch())
                            .numGPU(ollamaEmbeddingOptions.getNumGPU())
                            .mainGPU(ollamaEmbeddingOptions.getMainGPU())
                            .lowVRAM(ollamaEmbeddingOptions.getLowVRAM())
                            .f16KV(ollamaEmbeddingOptions.getF16KV())
                            .logitsAll(ollamaEmbeddingOptions.getLogitsAll())
                            .vocabOnly(ollamaEmbeddingOptions.getVocabOnly())
                            .useMMap(ollamaEmbeddingOptions.getUseMMap())
                            .useMLock(ollamaEmbeddingOptions.getUseMLock())
                            .numThread(ollamaEmbeddingOptions.getNumThread());
                    return super.call(new EmbeddingRequest(request.getInstructions(), merged.build()));
                }
                return super.call(request);
            }
        };
        if (observationConvention != null) {
            observationConvention.ifAvailable(embeddingModel::setObservationConvention);
        }
        return embeddingModel;
    }
}
