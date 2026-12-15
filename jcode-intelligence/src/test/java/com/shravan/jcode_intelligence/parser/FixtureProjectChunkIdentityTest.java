package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end fixture-project tests exercising {@link MetadataExtractor}, {@link ChunkGenerator},
 * {@link MethodFragmenter}, {@link DocumentConverter}, {@link JavaProjectParser}, and
 * {@link DocumentIdGenerator} without any parallel UUID formulas.
 */
class FixtureProjectChunkIdentityTest {

    @TempDir
    Path tempDir;

    private record Pipeline(
            JavaParser javaParser,
            MetadataExtractor extractor,
            JavaProjectParser projectParser,
            DocumentConverter converter
    ) {}

    private Pipeline createPipeline(ChunkingConfig config) {
        JavaParser jp = new JavaParserConfig().javaParser();
        MetadataExtractor extractor = new MetadataExtractor();
        var estimator = new CharBasedBudgetEstimator(config);
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, estimator);
        ChunkGenerator generator = new ChunkGenerator(extractor, new ClassSummaryBuilder(), fragmenter, estimator);
        JavaProjectParser projectParser = new JavaProjectParser(jp, new AstVisitor(generator));
        return new Pipeline(jp, extractor, projectParser, new DocumentConverter());
    }

    private List<CodeChunk> parseProjectChunks(Pipeline p, Path root, String repoId) throws IOException {
        List<CodeChunk> chunks = p.projectParser().parse(root);
        for (CodeChunk chunk : chunks) {
            chunk.setRepositoryId(repoId);
        }
        return chunks;
    }

    @Test
    @DisplayName("AST erasure resolves owner, package, imports, leftmost bounds, varargs, and marks ambiguous externals unverified")
    void testAstErasureAndExternalQualificationInFixtureProject() throws IOException {
        Path project = tempDir.resolve("erasure-fixture");
        writeJava(project, "src/main/java/com/fixture/model/Customer.java", """
                package com.fixture.model;

                public class Customer {
                }
                """);
        writeJava(project, "src/main/java/com/fixture/model/OrderRecord.java", """
                package com.fixture.model;

                import java.util.List;
                import java.util.Map;

                public record OrderRecord<T extends Number & Comparable<T>>(
                        Customer customer,
                        T amount,
                        List<String> tags,
                        String... notes
                ) {
                    public OrderRecord {
                        if (notes == null) {
                            throw new IllegalArgumentException();
                        }
                    }

                    public OrderRecord(Customer customer) {
                        this(customer, null, List.of());
                    }

                    public void attach(Map.Entry<String, Customer> entry) {}
                }
                """);
        writeJava(project, "src/main/java/com/fixture/service/ErasureCases.java", """
                package com.fixture.service;

                import com.ext.alpha.*;
                import com.ext.beta.*;
                import com.fixture.model.Customer;
                import java.util.List;
                import java.util.Map;

                public class ErasureCases<K extends CharSequence, U> {

                    @java.lang.annotation.Target({
                            java.lang.annotation.ElementType.TYPE_USE,
                            java.lang.annotation.ElementType.PARAMETER
                    })
                    public @interface NonNull {}

                    public static class NestedBox {
                        public void acceptStatic(K shadowingNotOuter, U unresolvableVar) {}
                    }

                    public class Inner {
                        public void acceptInner(K outerBound, U unbounded) {}
                    }

                    public void sameArity(@NonNull List<@NonNull String> items, Map<String, @NonNull Integer> map) {}

                    public void sameArity(@NonNull Map<String, Integer> map, List<String> items) {}

                    public <V extends List<@NonNull String> & java.io.Serializable> void genericVarargs(
                            @NonNull V boundArg,
                            Inner innerArg,
                            Map.Entry<String, U> entry,
                            Customer customer,
                            @NonNull String @NonNull [] arr,
                            int[]... matrix,
                            U... vars
                    ) {}

                    public void sameNameTypeVars(K first, U second) {}

                    public void externalWildcard(ExternalWidget widget, List<ExternalWidget> list) {}
                }
                """);

        Pipeline p = createPipeline(new ChunkingConfig());
        List<CodeChunk> chunks = parseProjectChunks(p, project, "repo-erasure");
        List<Document> docs = p.converter().convert(chunks);

        // Verify DocumentConverter delegates directly to DocumentIdGenerator
        assertEquals(chunks.size(), docs.size());
        for (int i = 0; i < chunks.size(); i++) {
            assertEquals(DocumentIdGenerator.generateDeterministicId(chunks.get(i)), docs.get(i).getId(),
                    "Converter UUID must match DocumentIdGenerator with no parallel UUID formula");
        }

        // Record compact constructor uses erased record components: same-package Customer, leftmost bound Number, import List, varargs String[]
        CodeChunk compactCtor = chunks.stream()
                .filter(c -> "CONSTRUCTOR".equals(c.getType()) && "OrderRecord".equals(c.getElementName())
                        && c.getIdentityKey().contains(","))
                .findFirst().orElseThrow();
        assertEquals(
                "OrderRecord(com.fixture.model.Customer,java.lang.Number,java.util.List,java.lang.String[])",
                compactCtor.getIdentityKey());
        CodeChunk auxCtor = chunks.stream()
                .filter(c -> "CONSTRUCTOR".equals(c.getType()) && "OrderRecord(com.fixture.model.Customer)".equals(c.getIdentityKey()))
                .findFirst().orElseThrow();
        assertNotEquals(compactCtor.getId(), auxCtor.getId());

        // Map.Entry resolved via explicit import
        CodeChunk attachMethod = chunks.stream()
                .filter(c -> "attach".equals(c.getElementName()))
                .findFirst().orElseThrow();
        assertEquals("attach(java.util.Map.Entry)", attachMethod.getIdentityKey());

        // Same-arity overloads produce distinct chunkIds and document UUIDs
        List<CodeChunk> sameArity = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "sameArity".equals(c.getElementName()))
                .toList();
        assertEquals(2, sameArity.size());
        assertNotEquals(sameArity.get(0).getId(), sameArity.get(1).getId());
        assertNotEquals(
                DocumentIdGenerator.generateDeterministicId(sameArity.get(0)),
                DocumentIdGenerator.generateDeterministicId(sameArity.get(1)));
        assertTrue(sameArity.stream().anyMatch(c -> "sameArity(java.util.List,java.util.Map)".equals(c.getIdentityKey())));
        assertTrue(sameArity.stream().anyMatch(c -> "sameArity(java.util.Map,java.util.List)".equals(c.getIdentityKey())));

        // Leftmost bound, owner Inner, Map.Entry, array, varargs->[], unbounded->Object[]
        CodeChunk genericVarargs = chunks.stream()
                .filter(c -> "genericVarargs".equals(c.getElementName()))
                .findFirst().orElseThrow();
        assertEquals(
                "genericVarargs(java.util.List,com.fixture.service.ErasureCases.Inner,java.util.Map.Entry,"
                        + "com.fixture.model.Customer,java.lang.String[],int[][],java.lang.Object[])",
                genericVarargs.getIdentityKey());

        // Non-static inner class sees outer type params (CharSequence, Object)
        CodeChunk acceptInner = chunks.stream()
                .filter(c -> "acceptInner".equals(c.getElementName()))
                .findFirst().orElseThrow();
        assertEquals("acceptInner(java.lang.CharSequence,java.lang.Object)", acceptInner.getIdentityKey());

        // Static nested class does NOT inherit outer non-static type parameters K and U: retains unverified deterministic spelling
        CodeChunk acceptStatic = chunks.stream()
                .filter(c -> "acceptStatic".equals(c.getElementName()))
                .findFirst().orElseThrow();
        assertEquals("acceptStatic(K,U)", acceptStatic.getIdentityKey());

        // Wildcard-imported external types keep deterministic spelling and verifiedQualified == false
        List<CompilationUnit> cus = p.projectParser().parseCompilationUnits(
                project, List.of(project.resolve("src/main/java/com/fixture/service/ErasureCases.java")));
        MethodDeclaration extMethod = cus.get(0).findAll(MethodDeclaration.class).stream()
                .filter(m -> "externalWildcard".equals(m.getNameAsString()))
                .findFirst().orElseThrow();
        MetadataExtractor.ErasedType wildcardErased =
                p.extractor().resolveErasedParameterType(extMethod.getParameter(0), extMethod);
        MetadataExtractor.ErasedType explicitImportErased =
                p.extractor().resolveErasedParameterType(extMethod.getParameter(1), extMethod);

        assertEquals("ExternalWidget", wildcardErased.spelling());
        assertFalse(wildcardErased.verifiedQualified(),
                "Wildcard external type must not be treated as a verified resolver match");
        assertEquals("java.util.List", explicitImportErased.spelling());
        assertTrue(explicitImportErased.verifiedQualified(),
                "Explicitly imported java.util.List must be marked verifiedQualified=true");
    }

    @Test
    @DisplayName("Split vs unsplit anchors align, deep nested names preserve ancestor chains, and edits preserve UUIDs")
    void testSplitVsUnsplitDeepNestingCrossPlatformAndEditStability() throws IOException {
        Path projectV1 = tempDir.resolve("stability-v1");
        Path projectV2 = tempDir.resolve("stability-v2");

        String deepV1 = """
                package com.fixture.deep;

                import java.io.IOException;
                import java.util.List;

                public class Outer<T extends Number> {
                    public static class Level1 {
                        public static class Level2 {
                            public static class Level3 {
                                public static class Core {
                                    public Core(String... modes) throws IOException {
                                        String step1 = modes.length > 0 ? modes[0] : "";
                                        String step2 = step1 + "-a";
                                        String step3 = step2 + "-b";
                                        System.out.println(step3);
                                    }

                                    public synchronized <X extends CharSequence & Comparable<X>> void execute(
                                            X input,
                                            List<Level3.Core> refs,
                                            int count
                                    ) throws IOException {
                                        String a = input.toString();
                                        String b = a + refs.size();
                                        String c = b + count;
                                        System.out.println(c);
                                    }
                                }
                            }
                        }
                    }
                }
                """;

        // V2 introduces: 15 blank/comment lines before declarations, modifier removals, throws removal,
        // renamed type param <Y>, renamed parameters, added type-use annotations, and varargs vs array equivalence
        String deepV2 = """
                package com.fixture.deep;

                import java.util.List;
                // line shift 1
                // line shift 2
                // line shift 3
                // line shift 4
                // line shift 5
                // line shift 6
                // line shift 7
                // line shift 8
                // line shift 9
                // line shift 10

                public class Outer<R extends Number> {
                    public static class Level1 {
                        public static class Level2 {
                            public static class Level3 {
                                public static class Core {
                                    Core(String[] args) {
                                        String step1 = args.length > 0 ? args[0] : "";
                                        String step2 = step1 + "-a";
                                        String step3 = step2 + "-b";
                                        System.out.println(step3);
                                    }

                                    <Y extends CharSequence & Comparable<Y>> void execute(
                                            Y value,
                                            final List<Level3.Core> items,
                                            int total
                                    ) {
                                        String a = value.toString();
                                        String b = a + items.size();
                                        String c = b + total;
                                        System.out.println(c);
                                    }
                                }
                            }
                        }
                    }
                }
                """;

        writeJava(projectV1, "src/main/java/com/fixture/deep/Outer.java", deepV1);
        writeJava(projectV2, "src/main/java/com/fixture/deep/Outer.java", deepV2);

        ChunkingConfig normalConfig = new ChunkingConfig();
        ChunkingConfig splitConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return 80;
            }

            @Override
            public int getMaxFragmentChars() {
                return 90;
            }
        };

        Pipeline unsplitPipe = createPipeline(normalConfig);
        Pipeline splitPipe = createPipeline(splitConfig);

        List<CodeChunk> v1UnsplitChunks = parseProjectChunks(unsplitPipe, projectV1, "repo-stability");
        List<CodeChunk> v2UnsplitChunks = parseProjectChunks(unsplitPipe, projectV2, "repo-stability");
        List<CodeChunk> v1SplitChunks = parseProjectChunks(splitPipe, projectV1, "repo-stability");
        List<CodeChunk> v2SplitChunks = parseProjectChunks(splitPipe, projectV2, "repo-stability");

        // Verify deep nested type anchor
        CodeChunk coreType = v1UnsplitChunks.stream()
                .filter(c -> "CLASS".equals(c.getType()) && "Core".equals(c.getElementName()))
                .findFirst().orElseThrow();
        assertEquals("com.fixture.deep.Outer.Level1.Level2.Level3.Core::CLASS", coreType.getId());

        // Verify split vs unsplit anchor alignment for both METHOD and CONSTRUCTOR
        CodeChunk unsplitMethod = v1UnsplitChunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "execute".equals(c.getElementName()))
                .findFirst().orElseThrow();
        CodeChunk unsplitCtor = v1UnsplitChunks.stream()
                .filter(c -> "CONSTRUCTOR".equals(c.getType()) && "Core".equals(c.getElementName()))
                .findFirst().orElseThrow();

        assertEquals(
                "com.fixture.deep.Outer.Level1.Level2.Level3.Core::CLASS::METHOD::execute(java.lang.CharSequence,java.util.List,int)",
                unsplitMethod.getId());
        assertEquals(
                "com.fixture.deep.Outer.Level1.Level2.Level3.Core::CLASS::CONSTRUCTOR::Core(java.lang.String[])",
                unsplitCtor.getId());

        List<CodeChunk> v1MethodFrags = v1SplitChunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()) && "execute".equals(c.getMethodName()))
                .toList();
        List<CodeChunk> v1CtorFrags = v1SplitChunks.stream()
                .filter(c -> "METHOD_FRAGMENT".equals(c.getType()) && "Core".equals(c.getMethodName()))
                .toList();
        assertTrue(v1MethodFrags.size() >= 2, "Expected method to split into multiple fragments");
        assertTrue(v1CtorFrags.size() >= 2, "Expected constructor to split into multiple fragments");

        for (CodeChunk mf : v1MethodFrags) {
            assertEquals(unsplitMethod.getId(), mf.getParentCallableId(),
                    "Split method fragment parentCallableId must match unsplit method chunkId anchor");
            assertNotEquals(unsplitMethod.getId(), mf.getId());
        }
        for (CodeChunk cf : v1CtorFrags) {
            assertEquals(unsplitCtor.getId(), cf.getParentCallableId(),
                    "Split constructor fragment parentCallableId must match unsplit constructor chunkId anchor");
        }

        // Verify Document UUID stability across line, modifier, throws, type-var, varargs/array, and parameter name edits
        Map<String, String> v1UnsplitDocIds = toChunkToDocIdMap(unsplitPipe.converter().convert(v1UnsplitChunks));
        Map<String, String> v2UnsplitDocIds = toChunkToDocIdMap(unsplitPipe.converter().convert(v2UnsplitChunks));
        assertEquals(v1UnsplitDocIds, v2UnsplitDocIds,
                "Unsplit chunk IDs and deterministic UUIDs must stay 100% invariant across harmless edits");

        Map<String, String> v1DocIdsByChunkId = toChunkToDocIdMap(splitPipe.converter().convert(v1SplitChunks));
        Map<String, String> v2DocIdsByChunkId = toChunkToDocIdMap(splitPipe.converter().convert(v2SplitChunks));

        assertEquals(v1DocIdsByChunkId.keySet(), v2DocIdsByChunkId.keySet(),
                "Chunk IDs across unsplit types and split callable fragments must stay identical after harmless edits");
        assertEquals(v1DocIdsByChunkId, v2DocIdsByChunkId,
                "Deterministic UUIDs must stay 100% invariant across line, modifier, throws, parameter name, and varargs->[] edits");

        // Windows and Linux checkout paths yield identical chunkId, filePath, and document UUID
        List<Document> docsFromV1 = unsplitPipe.converter().convert(v1UnsplitChunks);
        String windowsFilePath = "C:\\Users\\runner\\AppData\\Local\\Temp\\astra-repo-999\\src\\main\\java\\com\\fixture\\deep\\Outer.java";
        String linuxFilePath = "/tmp/astra-repo-111/src/main/java/com/fixture/deep/Outer.java";
        assertEquals(
                DocumentIdGenerator.normalizeFilePath(windowsFilePath),
                DocumentIdGenerator.normalizeFilePath(linuxFilePath));
        for (int i = 0; i < v1UnsplitChunks.size(); i++) {
            CodeChunk chunk = v1UnsplitChunks.get(i);
            String winUuid = DocumentIdGenerator.generateDeterministicId(
                    chunk.getRepositoryId(), windowsFilePath, chunk.getId(),
                    chunk.getIdentityKey() != null ? chunk.getIdentityKey() : chunk.getSignature(),
                    chunk.getStartLine(), chunk.getEndLine(), chunk.getFragmentIndex(), chunk.getContent());
            String linuxUuid = DocumentIdGenerator.generateDeterministicId(
                    chunk.getRepositoryId(), linuxFilePath, chunk.getId(),
                    chunk.getIdentityKey() != null ? chunk.getIdentityKey() : chunk.getSignature(),
                    chunk.getStartLine(), chunk.getEndLine(), chunk.getFragmentIndex(), chunk.getContent());
            assertEquals(docsFromV1.get(i).getId(), winUuid);
            assertEquals(winUuid, linuxUuid);
        }
    }

    @Test
    @DisplayName("Resolves inherited member types before package fallback and same-package Process before java.lang.Process")
    void testInheritedMemberTypeAndSamePackageShadowingJavaLang() throws IOException {
        Path project = tempDir.resolve("type-resolution-fixture");
        writeJava(project, "src/main/java/p/Base.java", """
                package p;

                public class Base {
                    public static class Item {}
                }
                """);
        writeJava(project, "src/main/java/p/Process.java", """
                package p;

                public class Process {}
                """);
        writeJava(project, "src/main/java/p/Service.java", """
                package p;

                public class Service extends Base {
                    public void handle(Item item) {}
                    public void handle(Process proc) {}
                }
                """);
        writeJava(project, "src/main/java/other/JdkProcessUser.java", """
                package other;

                public class JdkProcessUser {
                    public void handle(Process proc) {}
                }
                """);

        Pipeline p = createPipeline(new ChunkingConfig());
        List<CodeChunk> chunks = parseProjectChunks(p, project, "repo-shadow");

        CodeChunk itemOverload = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && c.getIdentityKey() != null
                        && c.getIdentityKey().equals("handle(p.Base.Item)"))
                .findFirst().orElse(null);
        assertNotNull(itemOverload, "Inherited member type p.Base.Item must resolve before package fallback p.Item");

        CodeChunk pkgProcess = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && c.getIdentityKey() != null
                        && c.getIdentityKey().equals("handle(p.Process)"))
                .findFirst().orElse(null);
        assertNotNull(pkgProcess, "Same-package p.Process must resolve before java.lang.Process");

        CodeChunk jdkProcess = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && c.getIdentityKey() != null
                        && c.getIdentityKey().equals("handle(java.lang.Process)"))
                .findFirst().orElse(null);
        assertNotNull(jdkProcess, "When no same-package Process exists, java.lang.Process must resolve");

        assertNotEquals(pkgProcess.getId(), jdkProcess.getId(),
                "p.Process and java.lang.Process overloads must yield distinct chunk IDs");
    }

    @Test
    void testDefaultPackageShadowsJavaLangWithoutLeadingDot() throws IOException {
        Path project = Files.createTempDirectory("default-pkg-identity");
        writeJava(project, "src/main/java/Process.java", """
                public class Process {
                }
                """);
        writeJava(project, "src/main/java/DefaultConsumer.java", """
                public class DefaultConsumer {
                    public void handle(Process p) {}
                    public void count(Integer n) {}
                }
                """);

        Pipeline pipeline = createPipeline(new ChunkingConfig());
        List<CodeChunk> chunks = parseProjectChunks(pipeline, project, "default-pkg-repo");

        CodeChunk localProcessMethod = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "handle".equals(c.getElementName()))
                .findFirst().orElse(null);
        assertNotNull(localProcessMethod);
        assertEquals("handle(Process)", localProcessMethod.getIdentityKey(),
                "Default-package Process must shadow java.lang.Process without emitting a leading dot");

        CodeChunk jdkIntegerMethod = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "count".equals(c.getElementName()))
                .findFirst().orElse(null);
        assertNotNull(jdkIntegerMethod);
        assertEquals("count(java.lang.Integer)", jdkIntegerMethod.getIdentityKey(),
                "Undeclared Integer in default package must fall back cleanly to java.lang.Integer");
    }

    @Test
    void testPrivateInheritedMemberRejectedWhileSameCuQualifiedNestedAccepted() throws IOException {
        Path project = Files.createTempDirectory("inherited-visibility-identity");
        writeJava(project, "src/main/java/com/acme/Hidden.java", """
                package com.acme;
                public class Hidden {
                }
                """);
        writeJava(project, "src/main/java/com/acme/Base.java", """
                package com.acme;
                public class Base {
                    private static class Hidden {}
                    protected static class Visible {}
                }
                """);
        writeJava(project, "src/main/java/com/acme/Sub.java", """
                package com.acme;
                public class Sub extends Base {
                    public void takeHidden(Hidden h) {}
                    public void takeVisible(Visible v) {}
                }
                """);
        writeJava(project, "src/main/java/com/acme/Nest.java", """
                package com.acme;
                public class Nest {
                    public static class Base {
                        private static class Item {}
                    }
                    public void takeQualifiedPrivate(Nest.Base.Item item) {}
                }
                """);
        writeJava(project, "src/main/java/com/acme/Widget.java", """
                package com.acme;
                public class Widget {
                }
                """);
        writeJava(project, "src/main/java/com/acme/PeerA.java", """
                package com.acme;
                public class PeerA {
                    public void accept(Widget w) {}
                }
                """);
        writeJava(project, "src/main/java/com/acme/PeerB.java", """
                package com.acme;
                public class PeerB {
                    public void accept(Widget w) {}
                }
                """);

        Pipeline pipeline = createPipeline(new ChunkingConfig());
        List<CodeChunk> chunks = parseProjectChunks(pipeline, project, "vis-repo");

        CodeChunk takeHidden = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "Sub".equals(c.getClassName()) && "takeHidden".equals(c.getElementName()))
                .findFirst().orElse(null);
        assertNotNull(takeHidden);
        assertEquals("takeHidden(com.acme.Hidden)", takeHidden.getIdentityKey(),
                "Private Base.Hidden must NOT be inherited by Sub; top-level com.acme.Hidden must resolve");

        CodeChunk takeVisible = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "Sub".equals(c.getClassName()) && "takeVisible".equals(c.getElementName()))
                .findFirst().orElse(null);
        assertNotNull(takeVisible);
        assertEquals("takeVisible(com.acme.Base.Visible)", takeVisible.getIdentityKey(),
                "Protected Base.Visible must remain inherited by Sub");

        CodeChunk takeQualifiedPrivate = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "Nest".equals(c.getClassName()) && "takeQualifiedPrivate".equals(c.getElementName()))
                .findFirst().orElse(null);
        assertNotNull(takeQualifiedPrivate);
        assertEquals("takeQualifiedPrivate(com.acme.Nest.Base.Item)", takeQualifiedPrivate.getIdentityKey(),
                "Qualified Nest.Base.Item inside the same CompilationUnit must preserve private nested resolution");

        CodeChunk peerA = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "PeerA".equals(c.getClassName()) && "accept".equals(c.getElementName()))
                .findFirst().orElse(null);
        CodeChunk peerB = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "PeerB".equals(c.getClassName()) && "accept".equals(c.getElementName()))
                .findFirst().orElse(null);
        assertNotNull(peerA);
        assertNotNull(peerB);
        assertEquals("accept(com.acme.Widget)", peerA.getIdentityKey());
        assertEquals("accept(com.acme.Widget)", peerB.getIdentityKey());
    }

    @Test
    @DisplayName("Implicitly public interface nested type inherited across a cross-package superclass resolves via actual declaring interface")
    void testInheritedImplicitlyPublicInterfaceMemberResolvesAcrossPackageBoundary() throws IOException {
        Path project = tempDir.resolve("iface-nested-repo");
        writeJava(project, "src/main/java/com/iface/Contract.java", """
                package com.iface;
                public interface Contract {
                    class Payload {}
                }
                """);
        writeJava(project, "src/main/java/com/mid/MiddleBase.java", """
                package com.mid;
                import com.iface.Contract;
                public abstract class MiddleBase implements Contract {
                }
                """);
        writeJava(project, "src/main/java/com/leaf/LeafImpl.java", """
                package com.leaf;
                import com.mid.MiddleBase;
                public class LeafImpl extends MiddleBase {
                    public void handle(Payload p) {}
                }
                """);

        Pipeline pipeline = createPipeline(new ChunkingConfig());
        List<CodeChunk> chunks = parseProjectChunks(pipeline, project, "iface-nested-repo");

        CodeChunk handleChunk = chunks.stream()
                .filter(c -> "METHOD".equals(c.getType()) && "LeafImpl".equals(c.getClassName()) && "handle".equals(c.getElementName()))
                .findFirst().orElse(null);
        assertNotNull(handleChunk);
        assertEquals("handle(com.iface.Contract.Payload)", handleChunk.getIdentityKey(),
                "Implicitly public Contract.Payload inherited via com.mid.MiddleBase must resolve to com.iface.Contract.Payload");
    }

    private static Map<String, String> toChunkToDocIdMap(List<Document> docs) {
        Map<String, String> map = new LinkedHashMap<>();
        Set<String> seenIds = docs.stream().map(Document::getId).collect(Collectors.toSet());
        assertEquals(docs.size(), seenIds.size(), "All document UUIDs in a fixture run must be distinct");
        for (Document d : docs) {
            String cid = String.valueOf(d.getMetadata().get("chunkId"));
            map.put(cid, d.getId());
        }
        return map;
    }

    private static void writeJava(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
