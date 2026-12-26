package com.shravan.astra.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.tags.Tag;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {
    private Server localServer() {
        return new Server().url("http://localhost:8080").description("Local ASTra server");
    }

    @Bean
    OpenAPI astraApi(@Value("${astra.api.version:0.1.0}") String version) {
        return new OpenAPI().info(new Info().title("ASTra API").version(version)
                .description("Index and enrich code, chat with repositories, and evaluate retrieval."))
                .addServersItem(localServer());
    }

    @Bean
    OpenApiCustomizer stableOrdering() {
        return api -> {
            api.setServers(List.of(localServer()));
            api.getTags().sort(Comparator.comparing(Tag::getName));
            var paths = api.getPaths();
            var sorted = new TreeMap<>(paths);
            paths.clear();
            paths.putAll(sorted);
            var components = api.getComponents();
            components.getSchemas().values().forEach(schema -> {
                if (schema.getProperties() != null) {
                    schema.setProperties(new TreeMap<>(schema.getProperties()));
                }
            });
            components.setSchemas(new TreeMap<>(components.getSchemas()));
        };
    }
}
