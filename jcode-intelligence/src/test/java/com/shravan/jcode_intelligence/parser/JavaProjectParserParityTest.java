package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JavaProjectParserParityTest {

    private JavaProjectParser parser;
    private JavaSourceDiscovery discovery;

    @BeforeEach
    void setUp() {
        JavaParserConfig configFactory = new JavaParserConfig();
        JavaParser javaParser = configFactory.javaParser();

        MetadataExtractor metadataExtractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        ChunkingConfig chunkingConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() { return 6000; }
            @Override
            public int getMaxFragmentChars() { return 3000; }
        };
        ChunkBudgetEstimator budgetEstimator = new CharBasedBudgetEstimator(chunkingConfig);

        MethodFragmenter methodFragmenter = new MethodFragmenter(metadataExtractor, budgetEstimator);
        ChunkGenerator chunkGenerator = new ChunkGenerator(
                metadataExtractor, summaryBuilder, methodFragmenter, budgetEstimator);
        AstVisitor astVisitor = new AstVisitor(chunkGenerator);

        discovery = new JavaSourceDiscovery();
        parser = new JavaProjectParser(javaParser, astVisitor, discovery);
    }

    @Test
    @DisplayName("Parser parity: root-based parse and discovered-list parse produce identical chunk IDs")
    void testParserParityRootBasedVsDiscoveredList(@TempDir Path tempDir) throws IOException {
        // Create sample project structure with multiple classes, methods, and fields
        Path serviceFile = tempDir.resolve("src/main/java/com/example/UserService.java");
        Files.createDirectories(serviceFile.getParent());
        Files.writeString(serviceFile, """
                package com.example;

                public class UserService {
                    private String serviceName;

                    public UserService(String name) {
                        this.serviceName = name;
                    }

                    public String getServiceName() {
                        return serviceName;
                    }

                    public void processUser(String userId) {
                        System.out.println("Processing: " + userId);
                    }
                }
                """);

        Path modelFile = tempDir.resolve("src/main/java/com/example/User.java");
        Files.createDirectories(modelFile.getParent());
        Files.writeString(modelFile, """
                package com.example;

                public class User {
                    private Long id;
                    private String email;

                    public Long getId() { return id; }
                    public String getEmail() { return email; }
                }
                """);

        Path testFile = tempDir.resolve("src/test/java/com/example/UserServiceTest.java");
        Files.createDirectories(testFile.getParent());
        Files.writeString(testFile, """
                package com.example;

                public class UserServiceTest {
                    public void testProcessUser() {
                        // test logic
                    }
                }
                """);

        // Excluded target file
        Path excludedFile = tempDir.resolve("target/classes/Excluded.java");
        Files.createDirectories(excludedFile.getParent());
        Files.writeString(excludedFile, "public class Excluded {}");

        // 1. Parse using root-based method
        List<CodeChunk> rootChunks = parser.parse(tempDir);
        List<String> rootChunkIds = rootChunks.stream().map(CodeChunk::getId).toList();

        // 2. Discover files first, then parse using list-based method
        List<Path> discoveredFiles = discovery.discover(tempDir);
        List<CodeChunk> listChunks = parser.parse(discoveredFiles);
        List<String> listChunkIds = listChunks.stream().map(CodeChunk::getId).toList();

        // Verify chunk ID parity
        assertFalse(rootChunkIds.isEmpty(), "Root-based parse must produce chunks");
        assertEquals(rootChunkIds, listChunkIds,
                "Root-based parsing and list-based parsing must yield identical chunk IDs in the same order");

        // Verify full chunk parity (type, className, chunkId)
        assertEquals(rootChunks.size(), listChunks.size());
        for (int i = 0; i < rootChunks.size(); i++) {
            CodeChunk c1 = rootChunks.get(i);
            CodeChunk c2 = listChunks.get(i);
            assertEquals(c1.getId(), c2.getId());
            assertEquals(c1.getClassName(), c2.getClassName());
            assertEquals(c1.getType(), c2.getType());
            assertEquals(c1.getContent(), c2.getContent());
        }

        // 3. Parity for parseCompilationUnits
        List<CompilationUnit> rootUnits = parser.parseCompilationUnits(tempDir);
        List<CompilationUnit> listUnits = parser.parseCompilationUnits(discoveredFiles);
        assertEquals(rootUnits.size(), listUnits.size(),
                "parseCompilationUnits(Path) and parseCompilationUnits(List<Path>) must produce equal unit counts");
    }

    @Test
    @DisplayName("Default discovery constructor operates identically")
    void testDefaultDiscoveryConstructor(@TempDir Path tempDir) throws IOException {
        JavaParserConfig configFactory = new JavaParserConfig();
        JavaParser javaParser = configFactory.javaParser();

        MetadataExtractor metadataExtractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        ChunkingConfig chunkingConfig = new ChunkingConfig();
        ChunkBudgetEstimator budgetEstimator = new CharBasedBudgetEstimator(chunkingConfig);
        MethodFragmenter methodFragmenter = new MethodFragmenter(metadataExtractor, budgetEstimator);
        ChunkGenerator chunkGenerator = new ChunkGenerator(
                metadataExtractor, summaryBuilder, methodFragmenter, budgetEstimator);
        AstVisitor astVisitor = new AstVisitor(chunkGenerator);

        // Uses the 2-arg constructor that retains default discovery
        JavaProjectParser defaultParser = new JavaProjectParser(javaParser, astVisitor);

        Path file = tempDir.resolve("src/main/java/DefaultTest.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "public class DefaultTest { public void hello() {} }");

        List<CodeChunk> chunks = defaultParser.parse(tempDir);
        assertFalse(chunks.isEmpty(), "Default discovery constructor must successfully discover and parse sources");
    }

    @Test
    @DisplayName("Parser parity with records, nested records, and multi-variable fields")
    void testParserParityWithRecordsAndMultiVariableFields(@TempDir Path tempDir) throws IOException {
        Path complexFile = tempDir.resolve("src/main/java/com/example/ComplexData.java");
        Files.createDirectories(complexFile.getParent());
        Files.writeString(complexFile, """
                package com.example;

                public class ComplexData {
                    private int width, height, depth;

                    public record Coordinate(double latitude, double longitude) {
                        public static final Coordinate ORIGIN = new Coordinate(0.0, 0.0);
                        public Coordinate {
                            if (latitude < -90.0 || latitude > 90.0) throw new IllegalArgumentException();
                        }
                    }

                    public void compute() {
                        System.out.println("compute");
                    }
                }
                """);

        List<Path> discoveredFiles = discovery.discoverJavaFiles(tempDir);
        List<CodeChunk> rootChunks = parser.parse(tempDir);
        List<CodeChunk> listChunks = parser.parse(discoveredFiles);

        assertEquals(rootChunks.size(), listChunks.size());
        for (int i = 0; i < rootChunks.size(); i++) {
            CodeChunk c1 = rootChunks.get(i);
            CodeChunk c2 = listChunks.get(i);
            assertEquals(c1.getId(), c2.getId());
            assertEquals(c1.getType(), c2.getType());
            assertEquals(c1.getElementName(), c2.getElementName());
            assertEquals(c1.getContent(), c2.getContent());
        }
    }

    @Test
    @DisplayName("Parser preserves legitimate repository directories (temp/, nested com/x/temp/, and repo-core/) with distinct storage IDs")
    void testParserPreservesLegitimateRepositoryDirectories(@TempDir Path tempDir) throws IOException {
        Path checkoutRoot = tempDir.resolve("astra-repo-checkout");
        Files.createDirectories(checkoutRoot);

        Path tempFile = checkoutRoot.resolve("temp/src/main/java/com/example/A.java");
        Path srcFile = checkoutRoot.resolve("src/main/java/com/example/A.java");
        Path nestedTempFile = checkoutRoot.resolve("src/main/java/com/x/temp/A.java");
        Path repoCoreFile = checkoutRoot.resolve("repo-core/src/main/java/com/example/A.java");

        Files.createDirectories(tempFile.getParent());
        Files.createDirectories(srcFile.getParent());
        Files.createDirectories(nestedTempFile.getParent());
        Files.createDirectories(repoCoreFile.getParent());

        String sourceCode = """
                package com.example;

                public class A {
                    public void run() {
                        System.out.println("execute");
                    }
                }
                """;
        String nestedSourceCode = """
                package com.x.temp;

                public class A {
                    public void run() {
                        System.out.println("execute");
                    }
                }
                """;

        Files.writeString(tempFile, sourceCode);
        Files.writeString(srcFile, sourceCode);
        Files.writeString(nestedTempFile, nestedSourceCode);
        Files.writeString(repoCoreFile, sourceCode);

        List<Path> files = List.of(tempFile, srcFile, nestedTempFile, repoCoreFile);
        List<CodeChunk> chunks = parser.parse(checkoutRoot, files);

        assertFalse(chunks.isEmpty());

        List<CodeChunk> methodChunks = chunks.stream()
                .filter(c -> "run".equals(c.getElementName()))
                .toList();

        assertEquals(4, methodChunks.size(), "Should have exactly 4 run() method chunks");

        CodeChunk tempChunk = methodChunks.stream()
                .filter(c -> "temp/src/main/java/com/example/A.java".equals(c.getFilePath()))
                .findFirst()
                .orElseThrow();
        CodeChunk srcChunk = methodChunks.stream()
                .filter(c -> "src/main/java/com/example/A.java".equals(c.getFilePath()))
                .findFirst()
                .orElseThrow();
        CodeChunk nestedChunk = methodChunks.stream()
                .filter(c -> "src/main/java/com/x/temp/A.java".equals(c.getFilePath()))
                .findFirst()
                .orElseThrow();
        CodeChunk repoCoreChunk = methodChunks.stream()
                .filter(c -> "repo-core/src/main/java/com/example/A.java".equals(c.getFilePath()))
                .findFirst()
                .orElseThrow();

        assertEquals("temp/src/main/java/com/example/A.java", tempChunk.getFilePath());
        assertEquals("src/main/java/com/example/A.java", srcChunk.getFilePath());
        assertEquals("src/main/java/com/x/temp/A.java", nestedChunk.getFilePath());
        assertEquals("repo-core/src/main/java/com/example/A.java", repoCoreChunk.getFilePath());

        // Check storage IDs via DocumentIdGenerator
        String idTemp = DocumentIdGenerator.generateDeterministicId(tempChunk);
        String idSrc = DocumentIdGenerator.generateDeterministicId(srcChunk);
        String idNested = DocumentIdGenerator.generateDeterministicId(nestedChunk);
        String idRepoCore = DocumentIdGenerator.generateDeterministicId(repoCoreChunk);

        assertNotEquals(idTemp, idSrc, "temp/src/... and src/... must produce distinct deterministic storage IDs");
        assertNotEquals(idRepoCore, idSrc, "repo-core/... and src/... must produce distinct deterministic storage IDs");
        assertNotEquals(idNested, idSrc, "nested com/x/temp/... and src/... must produce distinct deterministic storage IDs");
        assertNotEquals(idTemp, idRepoCore, "temp/... and repo-core/... must produce distinct deterministic storage IDs");

        java.util.Set<String> uniqueIds = java.util.Set.of(idTemp, idSrc, idNested, idRepoCore);
        assertEquals(4, uniqueIds.size(), "All 4 chunks must produce distinct deterministic storage IDs");
    }
}
