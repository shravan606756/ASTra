package com.shravan.jcode_intelligence;

import com.shravan.jcode_intelligence.service.IndexingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

@Component
@Profile("dev-runner")
public class ParserTestRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(ParserTestRunner.class);
    private final IndexingService indexingService;

    public ParserTestRunner(IndexingService indexingService) {
        this.indexingService = indexingService;
    }

    @Override
    public void run(String... args) throws Exception {
        Path defaultPath = Path.of("src", "main", "java");
        if (!Files.exists(defaultPath)) {
            Path nestedPath = Path.of("jcode-intelligence", "src", "main", "java");
            if (Files.exists(nestedPath)) {
                defaultPath = nestedPath;
            }
        }
        String projectPath = (args != null && args.length > 0 && args[0] != null && !args[0].isBlank())
                ? Path.of(args[0]).toAbsolutePath().normalize().toString()
                : defaultPath.toAbsolutePath().normalize().toString();

        log.info("STARTING DEV RUNNER INDEXING for path: {}", projectPath);
        int count = indexingService.indexProject(projectPath);
        log.info("DEV RUNNER INDEXING FINISHED. Indexed {} documents.", count);
    }
}