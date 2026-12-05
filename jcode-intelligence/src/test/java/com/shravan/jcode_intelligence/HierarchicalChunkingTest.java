package com.shravan.jcode_intelligence;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.IndexingStatistics;
import com.shravan.jcode_intelligence.parser.*;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive test suite for the refined hierarchical AST-aware chunking
 * system.
 */
public class HierarchicalChunkingTest {

    private JavaParser javaParser;
    private ChunkGenerator chunkGenerator;
    private AstVisitor astVisitor;
    private ChunkingConfig defaultConfig;
    private ChunkBudgetEstimator budgetEstimator;

    @BeforeEach
    void setUp() {
        javaParser = new JavaParserConfig().javaParser();
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        defaultConfig = createConfig(6000, 3000);
        budgetEstimator = new CharBasedBudgetEstimator(defaultConfig);
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, budgetEstimator);
        chunkGenerator = new ChunkGenerator(extractor, summaryBuilder, fragmenter, budgetEstimator);
        astVisitor = new AstVisitor(chunkGenerator);
    }

    // ═══════════════════════════════════════════════════════════
    // Test 1: Normal class decomposition
    // ═══════════════════════════════════════════════════════════

    @Test
    void testNormalClassProducesHierarchicalChunks() {
        String code = """
                package com.example.service;

                import java.util.List;

                /**
                 * Manages user accounts.
                 */
                @Service
                public class UserService extends BaseService implements Serializable {

                    private final UserRepository repo;
                    private int maxRetries;

                    public UserService(UserRepository repo) {
                        this.repo = repo;
                    }

                    public User findById(long id) {
                        return repo.findById(id).orElseThrow();
                    }

                    public List<User> findAll() {
                        return repo.findAll();
                    }

                    private void validateUser(User user) {
                        if (user == null) throw new IllegalArgumentException();
                    }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        // Should produce: 1 CLASS + 2 FIELD + 1 CONSTRUCTOR + 3 METHOD = 7 chunks
        assertChunkCount(chunks, "CLASS", 1);
        assertChunkCount(chunks, "FIELD", 2);
        assertChunkCount(chunks, "CONSTRUCTOR", 1);
        assertChunkCount(chunks, "METHOD", 3);
        assertEquals(7, chunks.size(), "Total chunks should be 7");

        CodeChunk classChunk = findChunkByType(chunks, "CLASS");
        assertNotNull(classChunk);
        assertTrue(classChunk.getContent().contains("class UserService"));
        assertTrue(classChunk.getContent().contains("extends BaseService"));
        assertTrue(classChunk.getContent().contains("implements Serializable"));
        assertFalse(classChunk.getContent().contains("repo.findById(id).orElseThrow()"),
                "Class summary should not contain method body code");

        // Verify relationship metadata
        assertNotNull(classChunk.getRelationships());
        assertEquals("BaseService", classChunk.getSuperClass());
        assertTrue(classChunk.getRelationships().containsKey("extends"));
        assertTrue(classChunk.getRelationships().get("extends").contains("BaseService"));
        assertTrue(classChunk.getRelationships().containsKey("implements"));
        assertTrue(classChunk.getRelationships().get("implements").contains("Serializable"));

        // All member chunks should reference the class as parent
        for (CodeChunk chunk : chunks) {
            if (!"CLASS".equals(chunk.getType())) {
                assertNotNull(chunk.getParentChunkId(), chunk.getType() + " chunk should have parentChunkId");
                assertEquals(classChunk.getId(), chunk.getParentChunkId());
            }
        }
    }

    // ═══════════════════════════════════════════════════════════
    // Test 2: Nested Class (INNER_CLASS removed -> represented as CLASS)
    // ═══════════════════════════════════════════════════════════

    @Test
    void testInnerClassesRepresentedAsClassWithNestingMetadata() {
        String code = """
                package com.example;

                public class Outer {
                    private int x;

                    public void outerMethod() {
                        System.out.println("outer");
                    }

                    public static class Inner {
                        private String name;

                        public void innerMethod() {
                            System.out.println("inner");
                        }

                        public static class DeepInner {
                            public void deepMethod() {
                                System.out.println("deep");
                            }
                        }
                    }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        // Verify INNER_CLASS type does NOT exist anymore
        long innerClassTypeCount = chunks.stream().filter(c -> "INNER_CLASS".equals(c.getType())).count();
        assertEquals(0, innerClassTypeCount, "INNER_CLASS chunk type should be removed");

        // Outer: CLASS (depth 0)
        // Inner: CLASS (depth 1, outerClassName=Outer)
        // DeepInner: CLASS (depth 2, outerClassName=Inner)
        assertChunkCount(chunks, "CLASS", 3);

        CodeChunk outer = chunks.stream()
                .filter(c -> "CLASS".equals(c.getType()) && "Outer".equals(c.getElementName()))
                .findFirst().orElseThrow();
        assertEquals(0, outer.getNestingDepth());
        assertNull(outer.getOuterClassName());

        CodeChunk inner = chunks.stream()
                .filter(c -> "CLASS".equals(c.getType()) && "Inner".equals(c.getElementName()))
                .findFirst().orElseThrow();
        assertEquals(1, inner.getNestingDepth());
        assertEquals("Outer", inner.getOuterClassName());
        assertEquals(outer.getId(), inner.getParentChunkId());

        CodeChunk deepInner = chunks.stream()
                .filter(c -> "CLASS".equals(c.getType()) && "DeepInner".equals(c.getElementName()))
                .findFirst().orElseThrow();
        assertEquals(2, deepInner.getNestingDepth());
        assertEquals("Inner", deepInner.getOuterClassName());
        assertEquals(inner.getId(), deepInner.getParentChunkId());
    }

    // ═══════════════════════════════════════════════════════════
    // Test 3: Method Fragment Context Preamble
    // ═══════════════════════════════════════════════════════════

    @Test
    void testMethodFragmentationIncludesMinimalPrecedingContext() {
        ChunkingConfig tinyConfig = createConfig(200, 100);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);

        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        String code = """
                package com.example;
                public class BigProcessor {
                    public void execute() {
                        String inputData = "start";
                        int count = 42;
                        System.out.println(inputData);
                        System.out.println(count);
                        String secondVar = "next";
                        System.out.println(secondVar);
                    }
                }
                """;

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);

        List<CodeChunk> fragments = chunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()))
                .toList();

        assertTrue(fragments.size() >= 2, "Should produce multiple fragments");

        // Fragment 1 (index 1) should contain variable declarations from Fragment 0
        CodeChunk secondFragment = fragments.get(1);
        assertTrue(secondFragment.isFragmented());
        assertTrue(secondFragment.getContent().contains("// Fragment 1 of method"));
    }

    @Test
    void testTwoClassesInSameFileWithIdenticalOversizedMethodsProduceDistinctFragmentIds() {
        ChunkingConfig tinyConfig = createConfig(50, 25);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        String code = """
                package com.example.service;

                public class ServiceAlpha {
                    public void execute() {
                        String a = "step1";
                        String b = "step2";
                        String c = "step3";
                        System.out.println(a + b + c);
                    }
                }

                class ServiceBeta {
                    public void execute() {
                        String a = "step1";
                        String b = "step2";
                        String c = "step3";
                        System.out.println(a + b + c);
                    }
                }
                """;

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);

        List<CodeChunk> fragments = chunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()))
                .toList();

        assertFalse(fragments.isEmpty(), "Should produce fragments for oversized methods");

        // Fragments from ServiceAlpha and ServiceBeta must have non-null, stable chunk
        // IDs
        for (CodeChunk frag : fragments) {
            assertNotNull(frag.getId(), "Fragment chunk ID must not be null");
            assertNotNull(frag.getParentChunkId(), "Fragment parentChunkId must not be null");
            assertTrue(frag.getId().contains("METHOD_FRAGMENT"), "Fragment chunk ID must indicate fragment type");
        }

        List<CodeChunk> alphaFrags = fragments.stream()
                .filter(c -> c.getParentChunkId().contains("ServiceAlpha"))
                .toList();
        List<CodeChunk> betaFrags = fragments.stream()
                .filter(c -> c.getParentChunkId().contains("ServiceBeta"))
                .toList();

        assertFalse(alphaFrags.isEmpty(), "ServiceAlpha should have fragments");
        assertFalse(betaFrags.isEmpty(), "ServiceBeta should have fragments");
        assertEquals(alphaFrags.size(), betaFrags.size(),
                "Both identical methods should produce the same number of fragments");

        // Convert chunks to documents (which invokes DocumentIdGenerator)
        DocumentConverter converter = new DocumentConverter();
        List<org.springframework.ai.document.Document> docs = converter.convert(fragments);

        Set<String> docIds = docs.stream().map(org.springframework.ai.document.Document::getId)
                .collect(Collectors.toSet());
        assertEquals(docs.size(), docIds.size(),
                "All converted fragment document IDs must be unique across classes in the same file");

        for (int i = 0; i < alphaFrags.size(); i++) {
            CodeChunk aFrag = alphaFrags.get(i);
            CodeChunk bFrag = betaFrags.get(i);

            assertNotEquals(aFrag.getId(), bFrag.getId(),
                    "Fragment chunk IDs must differ between ServiceAlpha and ServiceBeta at index " + i);

            String aDocId = DocumentIdGenerator.generateDeterministicId(aFrag);
            String bDocId = DocumentIdGenerator.generateDeterministicId(bFrag);

            assertNotEquals(aDocId, bDocId,
                    "Fragment document IDs must differ between ServiceAlpha and ServiceBeta for corresponding fragment index "
                            + i);
        }
    }

    @Test
    void testTwoOversizedOverloadedMethodsInSameClassProduceDistinctChunkIds() {
        ChunkingConfig tinyConfig = createConfig(50, 25);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        String code = """
                package com.example.service;

                public class OverloadedService {
                    public void process(String data) {
                        String a = "step1";
                        String b = "step2";
                        String c = "step3";
                        System.out.println(a + b + c + data);
                    }

                    public void process(int count) {
                        String a = "step1";
                        String b = "step2";
                        String c = "step3";
                        System.out.println(a + b + c + count);
                    }
                }
                """;

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);

        List<CodeChunk> fragments = chunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()))
                .toList();

        assertFalse(fragments.isEmpty(), "Should produce fragments for overloaded methods");

        List<CodeChunk> stringOverloadFrags = fragments.stream()
                .filter(c -> c.getSignature() != null && c.getSignature().contains("String data"))
                .toList();
        List<CodeChunk> intOverloadFrags = fragments.stream()
                .filter(c -> c.getSignature() != null && c.getSignature().contains("int count"))
                .toList();

        assertFalse(stringOverloadFrags.isEmpty(), "process(String) must produce fragments");
        assertFalse(intOverloadFrags.isEmpty(), "process(int) must produce fragments");

        // Verify that chunk IDs and document UUIDs differ between corresponding
        // fragments of the overloads
        for (int i = 0; i < Math.min(stringOverloadFrags.size(), intOverloadFrags.size()); i++) {
            CodeChunk strFrag = stringOverloadFrags.get(i);
            CodeChunk intFrag = intOverloadFrags.get(i);

            assertNotEquals(strFrag.getId(), intFrag.getId(),
                    "Fragment chunk IDs must differ between overloaded methods for fragment index " + i);
            assertTrue(strFrag.getId().contains("process(java.lang.String)"),
                    "Chunk ID should incorporate String overload signature");
            assertTrue(intFrag.getId().contains("process(int)"), "Chunk ID should incorporate int overload signature");

            String strDocId = DocumentIdGenerator.generateDeterministicId(strFrag);
            String intDocId = DocumentIdGenerator.generateDeterministicId(intFrag);
            assertNotEquals(strDocId, intDocId,
                    "Document UUIDs must differ between overloaded methods for fragment index " + i);
        }
    }

    @Test
    void testUnfragmentedOverloadedMethodsAndConstructorsProduceDistinctChunkIds() {
        String code = """
                package com.example.math;

                public class Calculator {
                    public Calculator(String mode) {}
                    public Calculator(String mode, int precision) {}

                    public int calculate(int a, int b) {
                        return a + b;
                    }

                    public double calculate(double a, double b) {
                        return a + b;
                    }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        List<CodeChunk> methods = chunks.stream().filter(c -> "METHOD".equals(c.getType())).toList();
        assertEquals(2, methods.size(), "Should have 2 methods");

        CodeChunk intCalc = methods.stream().filter(m -> m.getSignature().contains("int a")).findFirst().orElseThrow();
        CodeChunk doubleCalc = methods.stream().filter(m -> m.getSignature().contains("double a")).findFirst()
                .orElseThrow();

        assertNotEquals(intCalc.getId(), doubleCalc.getId(), "Overloaded methods must have distinct chunk IDs");
        assertTrue(intCalc.getId().contains("calculate"), "Chunk ID must contain method name");
        assertTrue(intCalc.getId().contains("int a") || intCalc.getId().contains("int"),
                "Chunk ID must contain overload signature");
        assertTrue(doubleCalc.getId().contains("double a") || doubleCalc.getId().contains("double"),
                "Chunk ID must contain overload signature");

        List<CodeChunk> constructors = chunks.stream().filter(c -> "CONSTRUCTOR".equals(c.getType())).toList();
        assertEquals(2, constructors.size(), "Should have 2 constructors");

        CodeChunk ctor1 = constructors.stream().filter(c -> !c.getSignature().contains("precision")).findFirst()
                .orElseThrow();
        CodeChunk ctor2 = constructors.stream().filter(c -> c.getSignature().contains("precision")).findFirst()
                .orElseThrow();

        assertNotEquals(ctor1.getId(), ctor2.getId(), "Overloaded constructors must have distinct chunk IDs");
        assertTrue(ctor1.getId().contains("Calculator(java.lang.String)"));
        assertTrue(ctor2.getId().contains("Calculator(java.lang.String,int)"));
    }

    @Test
    void testCallableChunkIdAndUuidInvariantToHarmlessEdits() {
        String codeBefore = """
                package com.example.service;

                import java.io.IOException;

                public class OrderService {
                    public OrderService(String name, int retries) throws IOException {
                        // init
                    }

                    public synchronized final void processOrder(int orderId, String customerTag) throws IOException {
                        System.out.println(orderId);
                    }
                }
                """;

        String codeAfter = """
                package com.example.service;

                public class OrderService {
                    // Removed public and throws, renamed parameters
                    OrderService(String orderServiceName, int retryCount) {
                        // init
                    }

                    // Removed public, synchronized, final, and throws, renamed parameters
                    void processOrder(int id, String tag) {
                        System.out.println(id);
                    }
                }
                """;

        List<CodeChunk> chunksBefore = parseAndChunk(codeBefore);
        List<CodeChunk> chunksAfter = parseAndChunk(codeAfter);

        CodeChunk methodBefore = chunksBefore.stream().filter(c -> "METHOD".equals(c.getType())).findFirst()
                .orElseThrow();
        CodeChunk methodAfter = chunksAfter.stream().filter(c -> "METHOD".equals(c.getType())).findFirst()
                .orElseThrow();

        // Chunk IDs must match exactly
        assertEquals(methodBefore.getId(), methodAfter.getId(),
                "Method chunk ID must be invariant to harmless edits in modifiers, throws clause, and parameter names");
        assertEquals("com.example.service.OrderService::CLASS::METHOD::processOrder(int,java.lang.String)", methodBefore.getId());

        // Document UUIDs must match exactly
        assertEquals(DocumentIdGenerator.generateDeterministicId(methodBefore),
                DocumentIdGenerator.generateDeterministicId(methodAfter),
                "Method document UUID must remain invariant to harmless edits in callable signature");

        // Constructor chunk IDs and UUIDs must match exactly
        CodeChunk ctorBefore = chunksBefore.stream().filter(c -> "CONSTRUCTOR".equals(c.getType())).findFirst()
                .orElseThrow();
        CodeChunk ctorAfter = chunksAfter.stream().filter(c -> "CONSTRUCTOR".equals(c.getType())).findFirst()
                .orElseThrow();

        assertEquals(ctorBefore.getId(), ctorAfter.getId(),
                "Constructor chunk ID must be invariant to harmless edits");
        assertEquals("com.example.service.OrderService::CLASS::CONSTRUCTOR::OrderService(java.lang.String,int)", ctorBefore.getId());
        assertEquals(DocumentIdGenerator.generateDeterministicId(ctorBefore),
                DocumentIdGenerator.generateDeterministicId(ctorAfter),
                "Constructor document UUID must remain invariant to harmless edits");

        // Display signatures retain full declaration details
        assertNotEquals(methodBefore.getSignature(), methodAfter.getSignature(),
                "Full declaration string is retained in signature for display/search metadata");
    }

    @Test
    void testDeeplyNestedClassesProduceFullAncestorOwnerChainInChunkId() {
        String code = """
                package com.example;

                public class Level1 {
                    public static class Level2 {
                        public static class Level3 {
                            public static class Level4 {
                                public void doWork() {}
                            }
                        }
                    }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        CodeChunk level4 = chunks.stream()
                .filter(c -> "CLASS".equals(c.getType()) && "Level4".equals(c.getElementName()))
                .findFirst().orElseThrow();

        assertEquals("com.example.Level1.Level2.Level3.Level4::CLASS", level4.getId(),
                "Deeply nested class chunk ID must include full ancestor owner chain");
    }

    @Test
    void testMethodFragmentsAssignParentCallableIdAndLogicalId() {
        ChunkingConfig tinyConfig = createConfig(50, 25);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        String code = """
                package com.example.service;

                public class WorkerService {
                    public void work(String task) {
                        String a = "step1";
                        String b = "step2";
                        String c = "step3";
                        System.out.println(a + b + c + task);
                    }
                }
                """;

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);
        List<CodeChunk> fragments = chunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()))
                .toList();

        assertFalse(fragments.isEmpty(), "Should produce fragments");

        for (CodeChunk frag : fragments) {
            assertNotNull(frag.getParentCallableId(), "Fragment must have non-null parentCallableId");
            assertNotNull(frag.getLogicalId(), "Fragment must have non-null logicalId");
            assertTrue(frag.getParentCallableId().contains("::METHOD::"),
                    "parentCallableId must reference parent METHOD");
            assertTrue(frag.getParentCallableId().contains("work"), "parentCallableId must contain method identity");
            assertTrue(frag.getLogicalId().endsWith("#fragment" + frag.getFragmentIndex()),
                    "logicalId must end with fragment index");
        }
    }

    // ═══════════════════════════════════════════════════════════
    // Test 4: Package Summary Generation
    // ═══════════════════════════════════════════════════════════

    @Test
    void testPackageSummaryGeneration() {
        String code1 = "package com.example.foo; public class FooOne {}";
        String code2 = "package com.example.foo; public class FooTwo {}";
        String code3 = "package com.example.bar; public class BarOne {}";

        List<CodeChunk> chunks1 = parseAndChunk(code1);
        List<CodeChunk> chunks2 = parseAndChunk(code2);
        List<CodeChunk> chunks3 = parseAndChunk(code3);

        List<CodeChunk> allElementChunks = new ArrayList<>();
        allElementChunks.addAll(chunks1);
        allElementChunks.addAll(chunks2);
        allElementChunks.addAll(chunks3);

        PackageSummaryGenerator pkgGen = new PackageSummaryGenerator();
        List<CodeChunk> pkgSummaries = pkgGen.generatePackageSummaries(allElementChunks);

        // Exactly 2 package summaries: com.example.foo and com.example.bar
        assertEquals(2, pkgSummaries.size());

        CodeChunk fooPkg = pkgSummaries.stream()
                .filter(p -> "com.example.foo".equals(p.getPackageName()))
                .findFirst().orElseThrow();
        assertEquals("PACKAGE", fooPkg.getType());
        assertTrue(fooPkg.getContent().contains("FooOne"));
        assertTrue(fooPkg.getContent().contains("FooTwo"));
    }

    // ═══════════════════════════════════════════════════════════
    // Test 5: Indexing Statistics Calculation
    // ═══════════════════════════════════════════════════════════

    @Test
    void testIndexingStatisticsCalculation() {
        String code = """
                package com.example;
                public class Sample {
                    private int x;
                    public Sample() {}
                    public void foo() {}
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);
        IndexingStatisticsCalculator calc = new IndexingStatisticsCalculator();
        IndexingStatistics stats = calc.calculate(chunks, 100);

        assertEquals(1, stats.getPackages());
        assertEquals(1, stats.getClasses());
        assertEquals(1, stats.getFields());
        assertEquals(1, stats.getConstructors());
        assertEquals(1, stats.getMethods());
        assertEquals(4, stats.getTotalChunks());
        assertEquals("Sample", stats.getLargestClassName());
    }

    // ═══════════════════════════════════════════════════════════
    // Test 6: Self-indexing ASTra Codebase
    // ═══════════════════════════════════════════════════════════

    @Test
    void testSelfIndexingWithStatisticsAndPackageSummaries() throws Exception {
        JavaProjectParser parser = new JavaProjectParser(javaParser, astVisitor);

        List<CodeChunk> elementChunks = parser.parse(java.nio.file.Path.of("src/main/java"));
        PackageSummaryGenerator pkgGen = new PackageSummaryGenerator();
        List<CodeChunk> pkgSummaries = pkgGen.generatePackageSummaries(elementChunks);

        List<CodeChunk> allChunks = new ArrayList<>(elementChunks);
        allChunks.addAll(pkgSummaries);

        IndexingStatisticsCalculator calc = new IndexingStatisticsCalculator();
        IndexingStatistics stats = calc.calculate(allChunks, 500);

        System.out.println(stats);

        // Verify package summaries
        assertTrue(stats.getPackages() > 0);
        assertTrue(pkgSummaries.size() == stats.getPackages(),
                "Package summary count should match unique package count");

        // Verify INNER_CLASS is 0
        long innerClassCount = allChunks.stream().filter(c -> "INNER_CLASS".equals(c.getType())).count();
        assertEquals(0, innerClassCount, "No INNER_CLASS chunks should exist");

        // Diagnostic metadata checks
        for (CodeChunk chunk : elementChunks) {
            assertTrue(chunk.getContentLength() > 0, "contentLength should be set");
            assertTrue(chunk.getOriginalElementLength() > 0, "originalElementLength should be set");
        }
    }

    // ═══════════════════════════════════════════════════════════
    // Test 7: Exact source reconstruction on giant lines
    // ═══════════════════════════════════════════════════════════

    @Test
    void testExactSourceReconstructionAndNoCharacterLossInGiantLines() {
        ChunkingConfig tinyConfig = createConfig(300, 150);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        // A single statement with a giant 500-char string literal on one line
        String giantPayload = "A".repeat(500);
        String code = """
                package com.example.giant;

                public class GiantLineService {
                    public void processGiant() {
                        System.out.println("%s");
                    }
                }
                """.formatted(giantPayload);

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);
        List<CodeChunk> fragments = chunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()))
                .toList();

        assertFalse(fragments.isEmpty(), "Must produce sub-fragments for giant line");

        // Collect all fragment bodies and verify the entire 500-char payload is
        // preserved without truncation
        StringBuilder reconstructedPayload = new StringBuilder();
        for (CodeChunk frag : fragments) {
            String content = frag.getContent();
            for (char ch : content.toCharArray()) {
                if (ch == 'A') {
                    reconstructedPayload.append(ch);
                }
            }
            assertTrue(frag.getContentLength() <= tinyEstimator.getMaxDocumentBudget(),
                    "Each fragment must stay strictly within document budget");
        }

        assertEquals(500, reconstructedPayload.length(),
                "Every single character of the oversized single line must be preserved across sub-fragments without dropping suffixes");

        // Verify explicit continuation marker exists
        boolean hasContinuationMarker = fragments.stream()
                .anyMatch(f -> f.getContent().contains("// ... [sub-fragment line continued"));
        assertTrue(hasContinuationMarker, "Sub-fragmented giant line must explicitly mark continuation");
    }

    @Test
    void testSubFragmentLineNumbersClampedToStatementEndLine() {
        ChunkingConfig tinyConfig = createConfig(100, 60);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        // A statement spanning lines 6 to 10 with multiple lines
        String code = """
                package com.example.subfrag;

                public class MultiLineStatementService {
                    public void process() {
                        String result = "Line 1"
                                + "Line 2 is long enough to trigger sub fragmentation"
                                + "Line 3 is also long enough"
                                + "Line 4 is the end";
                        System.out.println(result);
                    }
                }
                """;

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);
        List<CodeChunk> fragments = chunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()))
                .toList();

        assertFalse(fragments.isEmpty(), "Must produce fragments");
        for (CodeChunk frag : fragments) {
            assertTrue(frag.getStartLine() >= 5, "Start line must be within method");
            assertTrue(frag.getEndLine() <= 11,
                    "End line must be clamped to statement / method end line, actual: " + frag.getEndLine());
            assertTrue(frag.getStartLine() <= frag.getEndLine(), "Start line must be <= end line");
        }
    }

    @Test
    void testDocumentMetadataContainsIdentityVersionV2() {
        String code = """
                package com.example.version;

                public class VersionService {
                    public void test() {}
                }
                """;
        List<CodeChunk> chunks = parseAndChunk(code);
        assertFalse(chunks.isEmpty());
        for (CodeChunk chunk : chunks) {
            assertEquals("v2", chunk.getIdentityVersion(), "CodeChunk must have identityVersion v2");
            org.springframework.ai.document.Document doc = new com.shravan.jcode_intelligence.converter.DocumentConverter()
                    .convert(chunk);
            assertEquals("v2", doc.getMetadata().get("identity_version"),
                    "Converted document must carry identity_version=v2");
        }
    }

    // ═══════════════════════════════════════════════════════════
    // Test 8: Multi-group local variable retention across intervening fragments
    // ═══════════════════════════════════════════════════════════

    @Test
    void testMultiGroupLocalVariablesRetainedAcrossNonDeclaringInterveningFragments() {
        ChunkingConfig tinyConfig = createConfig(100, 60);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        // Group 0 declares a & b. Group 1 only executes without declarations. Group 2
        // executes.
        String code = """
                package com.example.scope;

                public class ScopeService {
                    public void execute() {
                        String rootA = "seedA";
                        int rootB = 100;
                        System.out.println("intervening step 1 with heavy statements but no declarations");
                        System.out.println("intervening step 2 with heavy statements but no declarations");
                        System.out.println("third group referencing earlier locals: " + rootA + rootB);
                    }
                }
                """;

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);
        List<CodeChunk> fragments = chunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()))
                .toList();

        assertTrue(fragments.size() >= 3, "Expected at least 3 fragments due to small budget");

        // In the 3rd fragment (index 2), rootA and rootB must be present in the
        // declarations preamble
        CodeChunk thirdFragment = fragments.get(2);
        assertTrue(thirdFragment.getContent().contains("rootA"),
                "Variables declared in group 0 must be retained in group 2 even when group 1 has no declarations");
        assertTrue(thirdFragment.getContent().contains("rootB"),
                "Variables declared in group 0 must be retained in group 2 even when group 1 has no declarations");
    }

    // ═══════════════════════════════════════════════════════════
    // Test 9: Compact package, owner, hierarchy & class purpose header in callables
    // ═══════════════════════════════════════════════════════════

    @Test
    void testCompactPackageOwnerHierarchyClassPurposeHeaderInCallables() {
        String code = """
                package com.example.order;

                /**
                 * Handles enterprise order processing and payment verification.
                 */
                public class OrderService extends BaseService implements OrderProcessor {
                    public OrderService() {}
                    public void placeOrder(String orderId) {
                        System.out.println(orderId);
                    }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        CodeChunk methodChunk = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()))
                .findFirst().orElseThrow();

        String content = methodChunk.getContent();
        assertTrue(content.contains("// Package: com.example.order"), "Must contain package header");
        assertTrue(content.contains("// Enclosing: OrderService extends BaseService implements OrderProcessor"),
                "Must contain enclosing class with hierarchy");
        assertTrue(content.contains("// Class Purpose: Handles enterprise order processing and payment verification."),
                "Must extract concise 1-sentence class purpose from Javadoc");
        assertTrue(content.contains("public void placeOrder(String orderId)"),
                "Must retain complete callable body");

        CodeChunk ctorChunk = chunks.stream()
                .filter(c -> "CONSTRUCTOR".equals(c.getType()))
                .findFirst().orElseThrow();
        assertTrue(ctorChunk.getContent().contains("// Enclosing: OrderService"),
                "Constructor must have enclosing header");
    }

    // ═══════════════════════════════════════════════════════════
    // Test 10: Record decomposition with components, constructors, fields & nested
    // enums
    // ═══════════════════════════════════════════════════════════

    @Test
    void testRecordDecompositionWithComponentsConstructorsFieldsAndNestedTypes() {
        String code = """
                package com.example.geo;

                public record Point(int x, int y) {
                    public static final Point ORIGIN = new Point(0, 0);

                    public Point {
                        if (x < 0 || y < 0) throw new IllegalArgumentException();
                    }

                    public int manhattanDistance() {
                        return Math.abs(x) + Math.abs(y);
                    }

                    public enum Axis { X, Y }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        assertChunkCount(chunks, "RECORD", 1);
        assertChunkCount(chunks, "FIELD", 1);
        assertChunkCount(chunks, "CONSTRUCTOR", 1);
        assertChunkCount(chunks, "METHOD", 1);
        assertChunkCount(chunks, "ENUM", 1);

        CodeChunk recordChunk = findChunkByType(chunks, "RECORD");
        assertTrue(recordChunk.getContent().contains("record Point(int x, int y)"),
                "Record summary must capture record components in header");

        CodeChunk fieldChunk = findChunkByType(chunks, "FIELD");
        assertEquals("ORIGIN", fieldChunk.getElementName());
        assertTrue(fieldChunk.getContent().contains("Point ORIGIN"));

        CodeChunk ctorChunk = findChunkByType(chunks, "CONSTRUCTOR");
        assertTrue(ctorChunk.getContent().contains("throw new IllegalArgumentException"));

        CodeChunk enumChunk = findChunkByType(chunks, "ENUM");
        assertEquals("Axis", enumChunk.getElementName());
        assertEquals("Point", enumChunk.getOuterClassName());
    }

    // ═══════════════════════════════════════════════════════════
    // Test 11: Multi-variable field declaration captures all declared variables
    // ═══════════════════════════════════════════════════════════

    @Test
    void testMultiVariableFieldDeclarationCapturesAllVariables() {
        String code = """
                package com.example.geom;

                public class Box {
                    private int width, height, depth;
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);
        CodeChunk fieldChunk = findChunkByType(chunks, "FIELD");
        assertNotNull(fieldChunk);
        assertEquals("width", fieldChunk.getElementName());
        assertNotNull(fieldChunk.getRelationships());
        assertTrue(fieldChunk.getRelationships().containsKey("declaresVariables"));
        assertEquals(List.of("width", "height", "depth"), fieldChunk.getRelationships().get("declaresVariables"));
        assertTrue(fieldChunk.getContent().contains("private int width, height, depth;"));
    }

    // ═══════════════════════════════════════════════════════════
    // Test 12: DocumentConverter ensures context reaches embedded text
    // ═══════════════════════════════════════════════════════════

    @Test
    void testDocumentConverterEnsuresContextReachesEmbeddedText() {
        DocumentConverter converter = new DocumentConverter();
        CodeChunk rawChunk = new CodeChunk();
        rawChunk.setType("METHOD");
        rawChunk.setPackageName("com.example.service");
        rawChunk.setClassName("PaymentService");
        rawChunk.setElementName("charge");
        rawChunk.setLogicalId("com.example.service.PaymentService::METHOD::charge");
        rawChunk.setContent("public void charge(double amt) { process(amt); }");

        org.springframework.ai.document.Document doc = converter.convert(rawChunk);
        String embeddedText = doc.getText();
        assertTrue(embeddedText.contains("// Package: com.example.service"));
        assertTrue(embeddedText.contains("// Enclosing: PaymentService"));
        assertTrue(embeddedText.contains("// Logical ID: com.example.service.PaymentService::METHOD::charge"));
        assertTrue(embeddedText.contains("public void charge(double amt)"));
    }

    // ═══════════════════════════════════════════════════════════
    // Test 13: Top-level enum emits nested types such as records and classes
    // ═══════════════════════════════════════════════════════════

    @Test
    void testTopLevelEnumEmitsNestedTypesSuchAsRecordsAndClasses() {
        String code = """
                package com.example.status;

                public enum OperationStatus {
                    SUCCESS,
                    FAILURE;

                    private final String code;

                    OperationStatus() {
                        this.code = name();
                    }

                    public String getCode() {
                        return code;
                    }

                    public record StatusDetail(String message, int errorCode) {
                        public boolean isCritical() {
                            return errorCode >= 500;
                        }
                    }

                    public static class Metadata {
                        private final long timestamp = System.currentTimeMillis();

                        public long getTimestamp() {
                            return timestamp;
                        }
                    }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        assertChunkCount(chunks, "ENUM", 1);
        assertChunkCount(chunks, "FIELD", 2);
        assertChunkCount(chunks, "CONSTRUCTOR", 1);
        assertChunkCount(chunks, "METHOD", 3);
        assertChunkCount(chunks, "RECORD", 1);
        assertChunkCount(chunks, "CLASS", 1);

        CodeChunk enumChunk = findChunkByType(chunks, "ENUM");
        assertNotNull(enumChunk);
        assertEquals("OperationStatus", enumChunk.getElementName());

        CodeChunk recordChunk = findChunkByType(chunks, "RECORD");
        assertNotNull(recordChunk);
        assertEquals("StatusDetail", recordChunk.getElementName());
        assertEquals("OperationStatus", recordChunk.getOuterClassName());
        assertEquals(enumChunk.getId(), recordChunk.getParentChunkId());
        assertEquals(1, recordChunk.getNestingDepth());

        CodeChunk classChunk = findChunkByType(chunks, "CLASS");
        assertNotNull(classChunk);
        assertEquals("Metadata", classChunk.getElementName());
        assertEquals("OperationStatus", classChunk.getOuterClassName());
        assertEquals(enumChunk.getId(), classChunk.getParentChunkId());
        assertEquals(1, classChunk.getNestingDepth());
    }

    // ═══════════════════════════════════════════════════════════
    // Test 14: Fragmented constructor and same-named method do not collide
    // ═══════════════════════════════════════════════════════════

    @Test
    void testFragmentedConstructorAndSameNamedMethodDoNotCollide() {
        ChunkingConfig tinyConfig = createConfig(100, 60);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        String code = """
                package com.example.service;

                public class Handler {
                    public Handler(String input) {
                        System.out.println("ctor fragment statement one: " + input);
                        System.out.println("ctor fragment statement two: " + input);
                        System.out.println("ctor fragment statement three: " + input);
                    }

                    public void Handler(String input) {
                        System.out.println("method fragment statement one: " + input);
                        System.out.println("method fragment statement two: " + input);
                        System.out.println("method fragment statement three: " + input);
                    }
                }
                """;

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);
        List<CodeChunk> fragments = chunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()))
                .toList();

        assertFalse(fragments.isEmpty(), "Fragments must be produced");

        List<CodeChunk> ctorFrags = fragments.stream()
                .filter(c -> c.getParentCallableId() != null && c.getParentCallableId().contains("::CONSTRUCTOR::"))
                .toList();
        List<CodeChunk> methodFrags = fragments.stream()
                .filter(c -> c.getParentCallableId() != null && c.getParentCallableId().contains("::METHOD::"))
                .toList();

        assertFalse(ctorFrags.isEmpty(), "Constructor fragments must be present");
        assertFalse(methodFrags.isEmpty(), "Method fragments must be present");

        for (CodeChunk cf : ctorFrags) {
            assertTrue(cf.getId().contains("::CONSTRUCTOR::"),
                    "Constructor fragment chunk ID must contain CONSTRUCTOR: " + cf.getId());
        }
        for (CodeChunk mf : methodFrags) {
            assertTrue(mf.getId().contains("::METHOD::"),
                    "Method fragment chunk ID must contain METHOD: " + mf.getId());
        }

        Set<String> allIds = fragments.stream().map(CodeChunk::getId).collect(Collectors.toSet());
        assertEquals(fragments.size(), allIds.size(), "All fragment IDs must be unique without collisions");
    }

    // ═══════════════════════════════════════════════════════════
    // Test 15: Method and constructor varargs overloads have distinct chunk and document IDs
    // ═══════════════════════════════════════════════════════════

    @Test
    void testMethodAndConstructorVarargsOverloadsHaveDistinctChunkAndDocumentIds() {
        String code = """
                package com.example.varargs;

                public class VarargsService {
                    public VarargsService(String val) {
                        System.out.println(val);
                    }

                    public VarargsService(String... vals) {
                        System.out.println(vals.length);
                    }

                    public void handle(String val) {
                        System.out.println(val);
                    }

                    public void handle(String... vals) {
                        System.out.println(vals.length);
                    }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        List<CodeChunk> ctors = chunks.stream().filter(c -> "CONSTRUCTOR".equals(c.getType())).toList();
        assertEquals(2, ctors.size(), "Must have 2 constructor chunks");
        assertNotEquals(ctors.get(0).getId(), ctors.get(1).getId(), "Constructor chunk IDs must differ");
        assertNotEquals(
                DocumentIdGenerator.generateDeterministicId(ctors.get(0)),
                DocumentIdGenerator.generateDeterministicId(ctors.get(1)),
                "Constructor deterministic document IDs must differ"
        );
        assertTrue(ctors.stream().anyMatch(c -> c.getId().contains("VarargsService(java.lang.String)")));
        assertTrue(ctors.stream().anyMatch(c -> c.getId().contains("VarargsService(java.lang.String[])")));

        List<CodeChunk> methods = chunks.stream().filter(c -> "METHOD".equals(c.getType())).toList();
        assertEquals(2, methods.size(), "Must have 2 method chunks");
        assertNotEquals(methods.get(0).getId(), methods.get(1).getId(), "Method chunk IDs must differ");
        assertNotEquals(
                DocumentIdGenerator.generateDeterministicId(methods.get(0)),
                DocumentIdGenerator.generateDeterministicId(methods.get(1)),
                "Method deterministic document IDs must differ"
        );
        assertTrue(methods.stream().anyMatch(c -> c.getId().contains("handle(java.lang.String)")));
        assertTrue(methods.stream().anyMatch(c -> c.getId().contains("handle(java.lang.String[])")));
    }

    // ═══════════════════════════════════════════════════════════
    // Test 16: Record with compact and delegating no-arg constructor
    // ═══════════════════════════════════════════════════════════

    @Test
    void testRecordWithCompactAndDelegatingNoArgConstructor() {
        String code = """
                package com.example.records;

                public record User(String name, int age) {
                    public User {
                        if (age < 0) throw new IllegalArgumentException("negative age");
                    }

                    public User() {
                        this("anonymous", 0);
                    }
                }
                """;

        List<CodeChunk> chunks = parseAndChunk(code);

        List<CodeChunk> ctors = chunks.stream().filter(c -> "CONSTRUCTOR".equals(c.getType())).toList();
        assertEquals(2, ctors.size(), "Expected compact constructor and delegating no-arg constructor");

        CodeChunk compactCtor = ctors.stream()
                .filter(c -> c.getId().contains("User(java.lang.String,int)"))
                .findFirst().orElseThrow();
        CodeChunk noArgCtor = ctors.stream()
                .filter(c -> c.getId().contains("User()"))
                .findFirst().orElseThrow();

        assertNotEquals(compactCtor.getId(), noArgCtor.getId(), "Chunk IDs must not collide");
        assertNotEquals(
                DocumentIdGenerator.generateDeterministicId(compactCtor),
                DocumentIdGenerator.generateDeterministicId(noArgCtor),
                "Deterministic storage UUIDs must differ"
        );
        assertEquals("User(java.lang.String,int)", compactCtor.getSignature());
        assertEquals("User()", noArgCtor.getIdentityKey());
        assertTrue(noArgCtor.getSignature().contains("User()"));
    }

    // ═══════════════════════════════════════════════════════════
    // Test 17: Method exceeding budget only when combined with context header is fragmented
    // ═══════════════════════════════════════════════════════════

    @Test
    void testMethodExceedingBudgetOnlyWhenCombinedWithContextHeaderIsFragmented() {
        ChunkingConfig tinyConfig = createConfig(80, 50);
        ChunkBudgetEstimator tinyEstimator = new CharBasedBudgetEstimator(tinyConfig);
        MetadataExtractor extractor = new MetadataExtractor();
        ClassSummaryBuilder summaryBuilder = new ClassSummaryBuilder();
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, tinyEstimator);
        ChunkGenerator gen = new ChunkGenerator(extractor, summaryBuilder, fragmenter, tinyEstimator);
        AstVisitor visitor = new AstVisitor(gen);

        String code = """
                package com.example.service;

                public class OrderService extends BaseService implements OrderProcessor {
                    public void smallMethod() {
                        System.out.println("hello");
                    }
                }
                """;

        List<CodeChunk> chunks = parseFromVisitor(code, visitor);
        boolean hasFragments = chunks.stream().anyMatch(c -> "METHOD_FRAGMENT".equals(c.getType()));
        assertTrue(hasFragments, "Method exceeding budget when combined with context header must be fragmented");
    }

    // ═══════════════════════════════════════════════════════════
    // Utility methods
    // ═══════════════════════════════════════════════════════════

    private List<CodeChunk> parseAndChunk(String code) {
        return parseFromVisitor(code, astVisitor);
    }

    private List<CodeChunk> parseFromVisitor(String code, AstVisitor visitor) {
        ParseResult<CompilationUnit> result = javaParser.parse(code);
        assertTrue(result.isSuccessful(), "Code should parse successfully");

        CompilationUnit cu = result.getResult().orElseThrow();
        List<CodeChunk> chunks = new ArrayList<>();
        visitor.visit(cu, chunks);
        return chunks;
    }

    private void assertChunkCount(List<CodeChunk> chunks, String type, int expected) {
        long actual = chunks.stream().filter(c -> type.equals(c.getType())).count();
        assertEquals(expected, actual,
                String.format("Expected %d %s chunks but found %d. All types: %s",
                        expected, type, actual,
                        chunks.stream().map(c -> c.getType() + ":" + c.getElementName())
                                .collect(Collectors.joining(", "))));
    }

    private CodeChunk findChunkByType(List<CodeChunk> chunks, String type) {
        return chunks.stream()
                .filter(c -> type.equals(c.getType()))
                .findFirst()
                .orElse(null);
    }

    private ChunkingConfig createConfig(int maxMethodChars, int maxFragmentChars) {
        return new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return maxMethodChars;
            }

            @Override
            public int getMaxFragmentChars() {
                return maxFragmentChars;
            }
        };
    }
}
