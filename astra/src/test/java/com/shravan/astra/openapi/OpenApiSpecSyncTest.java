package com.shravan.astra.openapi;

import com.shravan.astra.config.OpenApiConfig;
import com.shravan.astra.service.*;
import com.shravan.astra.service.enrichment.StructuralEnrichmentService;
import com.shravan.astra.service.evaluation.ablation.AblationExperimentService;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(properties = {
        "spring.config.location=optional:classpath:/openapi-test.properties",
        "springdoc.writer-with-default-pretty-printer=true",
        "springdoc.default-produces-media-type=application/json"
})
@Import(OpenApiConfig.class)
@ImportAutoConfiguration({SpringDocConfiguration.class, SpringDocConfigProperties.class, SpringDocWebMvcConfiguration.class})
@MockitoBean(types = {ChatService.class, IndexingService.class, RepositoryManagementService.class,
        StructuralEnrichmentService.class, RetrievalBenchmark.class, BenchmarkDatasetProvider.class,
        AblationExperimentService.class})
class OpenApiSpecSyncTest {
    private static final String UPDATE = "./astra/mvnw -f astra/pom.xml test -Dtest=OpenApiSpecSyncTest -DupdateOpenApi=true";

    @Test
    void matchesPublishedSpec(@Autowired MockMvc mvc) throws Exception {
        String yaml = mvc.perform(get("/v3/api-docs.yaml"))
                .andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8)
                .replace("\r\n", "\n").stripTrailing() + "\n";
        assertThat(yaml).contains("openapi:", "/api/v1/chat:", "/api/v1/index:", "/api/v1/health:",
                "/api/v1/repositories:", "/api/v1/repositories/{repositoryId}/enrich:", "/api/v1/benchmark/run:",
                "http://localhost:8080");
        Path module = Path.of("").toAbsolutePath();
        Path root = Files.exists(module.resolve("astra/pom.xml")) ? module : module.getParent();
        Path spec = root.resolve("docs/openapi.yaml");
        if (Boolean.getBoolean("updateOpenApi")) {
            Files.createDirectories(spec.getParent());
            Files.writeString(spec, yaml);
        } else {
            assertThat(spec).as("Regenerate with %s", UPDATE).exists();
            assertThat(Files.readString(spec).replace("\r\n", "\n")).as("Regenerate with %s", UPDATE).isEqualTo(yaml);
        }
    }
}
