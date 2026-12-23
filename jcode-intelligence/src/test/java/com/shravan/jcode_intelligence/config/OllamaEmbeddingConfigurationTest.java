package com.shravan.jcode_intelligence.config;

import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationConvention;
import org.springframework.ai.model.ollama.autoconfigure.OllamaEmbeddingProperties;
import org.springframework.ai.model.ollama.autoconfigure.OllamaInitializationProperties;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaEmbeddingOptions;
import org.springframework.ai.ollama.management.PullModelStrategy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.ai.model.ollama.autoconfigure.OllamaApiAutoConfiguration;
import org.springframework.ai.model.ollama.autoconfigure.OllamaEmbeddingAutoConfiguration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OllamaEmbeddingConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(EmbeddingBudgetConfig.class, OllamaEmbeddingConfiguration.class)
            .withConfiguration(AutoConfigurations.of(OllamaApiAutoConfiguration.class,
                    OllamaEmbeddingAutoConfiguration.class));

    @Test
    void autoConfiguredApiUsesCustomEmbeddingModel() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://localhost:11434/api/embed"))
                .andExpect(jsonPath("$.truncate", is(false)))
                .andExpect(jsonPath("$.options.num_ctx", is(2048)))
                .andRespond(withSuccess("{\"model\":\"nomic-embed-text\",\"embeddings\":[[0.1,0.2,0.3]]}",
                        MediaType.APPLICATION_JSON));

        runner.withBean(RestClient.Builder.class, () -> builder)
                .withPropertyValues("astra.embedding.ollama.num-ctx=2048",
                        "spring.ai.ollama.embedding.model=nomic-embed-text")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(1, context.getBeansOfType(EmbeddingBudgetConfig.class).size());
                    assertEquals(1, context.getBeansOfType(OllamaEmbeddingModel.class).size());
                    OllamaEmbeddingModel model = context.getBean(OllamaEmbeddingModel.class);
                    assertEquals(OllamaEmbeddingConfiguration.class, model.getClass().getEnclosingClass());
                    model.embed(List.of("sample"));
                    server.verify();
                });
    }

    @Test
    void openAiProviderDoesNotRequireOllama() {
        runner.withPropertyValues("astra.embedding.provider=openai", "spring.ai.model.embedding=openai")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(1, context.getBeansOfType(EmbeddingBudgetConfig.class).size());
                    assertTrue(context.getBeansOfType(OllamaEmbeddingModel.class).isEmpty());
                });
        runner.withPropertyValues("astra.embedding.provider=openai")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertFalse(context.containsBean("ollamaEmbeddingOptions"));
                });
        new ApplicationContextRunner()
                .withUserConfiguration(EmbeddingBudgetConfig.class, OllamaEmbeddingConfiguration.class)
                .withPropertyValues("astra.embedding.provider=openai")
                .run(context -> assertNull(context.getStartupFailure()));
    }

    @Test
    @DisplayName("Serializes model, truncate=false, and configured num_ctx on /api/embed wire payload")
    @SuppressWarnings("unchecked")
    void serializesEffectiveContextAndTruncationOptions() {
        OllamaEmbeddingProperties ollamaProperties = new OllamaEmbeddingProperties();
        ollamaProperties.setModel("nomic-embed-text");

        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(2048, 128);
        budgetConfig.getOllama().setTruncate(false);
        budgetConfig.getOllama().setNumCtx(2048);

        OllamaEmbeddingConfiguration config = new OllamaEmbeddingConfiguration();
        OllamaEmbeddingOptions options = config.ollamaEmbeddingOptions(ollamaProperties, budgetConfig, null);

        assertEquals("nomic-embed-text", options.getModel());
        assertEquals(Boolean.FALSE, options.getTruncate());
        assertEquals(2048, options.getNumCtx());

        RestClient.Builder restClientBuilder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restClientBuilder).build();
        server.expect(requestTo("http://localhost:11434/api/embed"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.model", is("nomic-embed-text")))
                .andExpect(jsonPath("$.truncate", is(false)))
                .andExpect(jsonPath("$.options.num_ctx", is(2048)))
                .andRespond(withSuccess(
                        "{\"model\":\"nomic-embed-text\",\"embeddings\":[[0.1,0.2,0.3]],\"prompt_eval_count\":4}",
                        MediaType.APPLICATION_JSON));

        OllamaApi ollamaApi = OllamaApi.builder()
                .baseUrl("http://localhost:11434")
                .restClientBuilder(restClientBuilder)
                .build();

        OllamaInitializationProperties initProps = new OllamaInitializationProperties();
        initProps.setPullModelStrategy(PullModelStrategy.NEVER);

        ObjectProvider<ObservationRegistry> obsRegistryProvider = mock(ObjectProvider.class);
        ObjectProvider<EmbeddingModelObservationConvention> obsConvProvider = mock(ObjectProvider.class);

        OllamaEmbeddingModel model = config.ollamaEmbeddingModel(
                ollamaApi, options, initProps, obsRegistryProvider, obsConvProvider);

        List<float[]> result = model.embed(List.of("public class Sample {}"));
        assertEquals(1, result.size());
        assertArrayEquals(new float[]{0.1f, 0.2f, 0.3f}, result.get(0));
        server.verify();
    }
}
