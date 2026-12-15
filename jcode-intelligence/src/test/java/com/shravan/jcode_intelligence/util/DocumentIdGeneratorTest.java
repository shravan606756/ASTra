package com.shravan.jcode_intelligence.util;

import com.shravan.jcode_intelligence.model.EmbeddedRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DocumentIdGeneratorTest {

    @Test
    @DisplayName("Deterministic ID produces valid RFC-4122 type 3 UUID")
    void testValidRfc4122Type3Uuid() {
        String id = DocumentIdGenerator.generateDeterministicId("repo-1", "chunk-42", "content");
        assertNotNull(id);
        UUID uuid = assertDoesNotThrow(() -> UUID.fromString(id));
        assertEquals(3, uuid.version(), "Must be version 3 name-based UUID");
    }

    @Test
    @DisplayName("Non-blank chunkId takes precedence over content")
    void testChunkIdPrecedence() {
        String id1 = DocumentIdGenerator.generateDeterministicId("repo-1", "chunk-42", "content-A");
        String id2 = DocumentIdGenerator.generateDeterministicId("repo-1", "chunk-42", "content-B");
        assertEquals(id1, id2, "ID must be identical regardless of content when chunkId is non-blank");
    }

    @Test
    @DisplayName("Null or blank chunkId falls back to content")
    void testFallbackToContentWhenChunkIdBlank() {
        String id1 = DocumentIdGenerator.generateDeterministicId("repo-1", null, "content-A");
        String id2 = DocumentIdGenerator.generateDeterministicId("repo-1", "", "content-A");
        String id3 = DocumentIdGenerator.generateDeterministicId("repo-1", "   ", "content-A");
        String id4 = DocumentIdGenerator.generateDeterministicId("repo-1", null, "content-B");

        assertEquals(id1, id2);
        assertEquals(id1, id3);
        assertNotEquals(id1, id4, "Different content must produce different IDs when chunkId is missing");
    }

    @Test
    @DisplayName("Null or blank repositoryId defaults to 'default'")
    void testDefaultRepositoryId() {
        String idDefault = DocumentIdGenerator.generateDeterministicId("default", "chunk-1", "code");
        String idNull = DocumentIdGenerator.generateDeterministicId(null, "chunk-1", "code");
        String idEmpty = DocumentIdGenerator.generateDeterministicId("", "chunk-1", "code");
        String idBlank = DocumentIdGenerator.generateDeterministicId("   ", "chunk-1", "code");

        assertEquals(idDefault, idNull);
        assertEquals(idDefault, idEmpty);
        assertEquals(idDefault, idBlank);
    }

    @Test
    @DisplayName("DocumentIdGenerator and EmbeddedRecord produce identical IDs (parity)")
    void testParityWithEmbeddedRecord() {
        String id1 = DocumentIdGenerator.generateDeterministicId("repo-x", "c-1", "body");
        String id2 = EmbeddedRecord.generateDeterministicId("repo-x", "c-1", "body");
        assertEquals(id1, id2);
    }

    @Test
    @DisplayName("Two overloaded methods in the same class get different IDs")
    void testOverloadedMethodsInSameClassGetDifferentIds() {
        String repo = "my-repo";
        String filePath = "src/main/java/com/example/Calculator.java";
        String chunkId = "com.example.Calculator::METHOD::add";

        String id1 = DocumentIdGenerator.generateDeterministicId(
                repo, filePath, chunkId, "int add(int a, int b)", 10, 15, null, "return a + b;"
        );
        String id2 = DocumentIdGenerator.generateDeterministicId(
                repo, filePath, chunkId, "double add(double a, double b)", 20, 25, null, "return a + b;"
        );

        assertNotEquals(id1, id2, "Overloaded methods with different signatures must have different deterministic IDs");
    }

    @Test
    @DisplayName("Two same-named classes in different files get different IDs")
    void testSameNamedClassesInDifferentFilesGetDifferentIds() {
        String repo = "my-repo";
        String chunkId = "com.example.TestFixture::CLASS";
        String signature = "public class TestFixture";

        String idMain = DocumentIdGenerator.generateDeterministicId(
                repo, "src/main/java/com/example/TestFixture.java", chunkId, signature, 1, 20, null, "public class TestFixture {}"
        );
        String idTest = DocumentIdGenerator.generateDeterministicId(
                repo, "src/test/java/com/example/TestFixture.java", chunkId, signature, 1, 20, null, "public class TestFixture {}"
        );

        assertNotEquals(idMain, idTest, "Classes with same name in different files must have different deterministic IDs");
    }

    @Test
    @DisplayName("Method fragments for the same method get different IDs")
    void testMethodFragmentsGetDifferentIds() {
        String repo = "my-repo";
        String filePath = "src/main/java/com/example/BigMethod.java";
        String chunkId = "com.example.BigMethod::METHOD_FRAGMENT::process";
        String signature = "void process()";

        String frag0 = DocumentIdGenerator.generateDeterministicId(
                repo, filePath, chunkId, signature, 10, 50, 0, "fragment 0"
        );
        String frag1 = DocumentIdGenerator.generateDeterministicId(
                repo, filePath, chunkId, signature, 51, 90, 1, "fragment 1"
        );

        assertNotEquals(frag0, frag1, "Distinct method fragments must have distinct deterministic IDs");
    }

    @Test
    @DisplayName("File path normalization handles backslashes and slashes identically")
    void testFilePathNormalization() {
        String repo = "my-repo";
        String chunkId = "com.example.App::CLASS";
        String sig = "public class App";

        String winId = DocumentIdGenerator.generateDeterministicId(
                repo, "src\\main\\java\\com\\example\\App.java", chunkId, sig, 1, 10, null, "class App {}"
        );
        String unixId = DocumentIdGenerator.generateDeterministicId(
                repo, "src/main/java/com/example/App.java", chunkId, sig, 1, 10, null, "class App {}"
        );

        assertEquals(winId, unixId, "Normalized Windows and Unix paths must yield identical IDs");
    }

    @Test
    @DisplayName("Two classes in the same file with identical oversized method signatures and corresponding fragment indices get distinct IDs")
    void testTwoClassesInSameFileWithIdenticalSignaturesAndFragmentIndices() {
        String repo = "test-repo";
        String filePath = "src/main/java/com/example/MultiClassSource.java";
        String signature = "public void execute(String payload)";

        // Class A fragment 0
        com.shravan.jcode_intelligence.model.CodeChunk classAFrag0 = new com.shravan.jcode_intelligence.model.CodeChunk();
        classAFrag0.setRepositoryId(repo);
        classAFrag0.setFilePath(filePath);
        classAFrag0.setParentChunkId("com.example.ClassA::CLASS");
        classAFrag0.setId("com.example.ClassA::CLASS::METHOD_FRAGMENT::execute#fragment0");
        classAFrag0.setMethodName("execute");
        classAFrag0.setSignature(signature);
        classAFrag0.setStartLine(10);
        classAFrag0.setEndLine(25);
        classAFrag0.setFragmentIndex(0);
        classAFrag0.setContent("// Fragment 0 of ClassA.execute");

        // Class B fragment 0
        com.shravan.jcode_intelligence.model.CodeChunk classBFrag0 = new com.shravan.jcode_intelligence.model.CodeChunk();
        classBFrag0.setRepositoryId(repo);
        classBFrag0.setFilePath(filePath);
        classBFrag0.setParentChunkId("com.example.ClassB::CLASS");
        classBFrag0.setId("com.example.ClassB::CLASS::METHOD_FRAGMENT::execute#fragment0");
        classBFrag0.setMethodName("execute");
        classBFrag0.setSignature(signature);
        classBFrag0.setStartLine(40);
        classBFrag0.setEndLine(55);
        classBFrag0.setFragmentIndex(0);
        classBFrag0.setContent("// Fragment 0 of ClassB.execute");

        String idA0 = DocumentIdGenerator.generateDeterministicId(classAFrag0);
        String idB0 = DocumentIdGenerator.generateDeterministicId(classBFrag0);

        assertNotEquals(idA0, idB0, "Corresponding fragments of identical methods in different classes of the same file must have distinct IDs");

        // Class A fragment 1 and Class B fragment 1
        com.shravan.jcode_intelligence.model.CodeChunk classAFrag1 = new com.shravan.jcode_intelligence.model.CodeChunk();
        classAFrag1.setRepositoryId(repo);
        classAFrag1.setFilePath(filePath);
        classAFrag1.setParentChunkId("com.example.ClassA::CLASS");
        classAFrag1.setId("com.example.ClassA::CLASS::METHOD_FRAGMENT::execute#fragment1");
        classAFrag1.setMethodName("execute");
        classAFrag1.setSignature(signature);
        classAFrag1.setStartLine(26);
        classAFrag1.setEndLine(35);
        classAFrag1.setFragmentIndex(1);

        com.shravan.jcode_intelligence.model.CodeChunk classBFrag1 = new com.shravan.jcode_intelligence.model.CodeChunk();
        classBFrag1.setRepositoryId(repo);
        classBFrag1.setFilePath(filePath);
        classBFrag1.setParentChunkId("com.example.ClassB::CLASS");
        classBFrag1.setId("com.example.ClassB::CLASS::METHOD_FRAGMENT::execute#fragment1");
        classBFrag1.setMethodName("execute");
        classBFrag1.setSignature(signature);
        classBFrag1.setStartLine(56);
        classBFrag1.setEndLine(65);
        classBFrag1.setFragmentIndex(1);

        String idA1 = DocumentIdGenerator.generateDeterministicId(classAFrag1);
        String idB1 = DocumentIdGenerator.generateDeterministicId(classBFrag1);

        assertNotEquals(idA1, idB1, "Fragment 1 of identical methods in different classes of the same file must have distinct IDs");
        assertNotEquals(idA0, idA1, "Fragment 0 and fragment 1 of same class must have distinct IDs");
        assertNotEquals(idB0, idB1, "Fragment 0 and fragment 1 of same class must have distinct IDs");

        // Verify that even if explicit chunkId is null, distinct parent chunk IDs disambiguate same-signature fragments
        com.shravan.jcode_intelligence.model.CodeChunk chunkAWithParentOnly = new com.shravan.jcode_intelligence.model.CodeChunk();
        chunkAWithParentOnly.setRepositoryId(repo);
        chunkAWithParentOnly.setFilePath(filePath);
        chunkAWithParentOnly.setParentChunkId("com.example.ClassA::CLASS");
        chunkAWithParentOnly.setMethodName("execute");
        chunkAWithParentOnly.setSignature(signature);
        chunkAWithParentOnly.setFragmentIndex(0);

        com.shravan.jcode_intelligence.model.CodeChunk chunkBWithParentOnly = new com.shravan.jcode_intelligence.model.CodeChunk();
        chunkBWithParentOnly.setRepositoryId(repo);
        chunkBWithParentOnly.setFilePath(filePath);
        chunkBWithParentOnly.setParentChunkId("com.example.ClassB::CLASS");
        chunkBWithParentOnly.setMethodName("execute");
        chunkBWithParentOnly.setSignature(signature);
        chunkBWithParentOnly.setFragmentIndex(0);

        String idAWithParent = DocumentIdGenerator.generateDeterministicId(chunkAWithParentOnly);
        String idBWithParent = DocumentIdGenerator.generateDeterministicId(chunkBWithParentOnly);
        assertNotEquals(idAWithParent, idBWithParent,
                "Parent chunk IDs must distinguish same-signature fragments in different classes of the same file");

        // Verify line shift invariance for signed chunks: shifting lines must not re-key signed chunks
        com.shravan.jcode_intelligence.model.CodeChunk shiftedA = new com.shravan.jcode_intelligence.model.CodeChunk();
        shiftedA.setRepositoryId(repo);
        shiftedA.setFilePath(filePath);
        shiftedA.setParentChunkId("com.example.ClassA::CLASS");
        shiftedA.setId(classAFrag0.getId());
        shiftedA.setMethodName("execute");
        shiftedA.setSignature(signature);
        shiftedA.setStartLine(classAFrag0.getStartLine() + 10);
        shiftedA.setEndLine(classAFrag0.getEndLine() + 10);
        shiftedA.setFragmentIndex(0);
        assertEquals(idA0, DocumentIdGenerator.generateDeterministicId(shiftedA),
                "Signed chunk IDs must remain invariant to line shifts to prevent re-keying when lines shift above");

        // Unsigned chunks without chunkId rely on line numbers
        String unsigned1 = DocumentIdGenerator.generateDeterministicId(repo, filePath, null, null, 10, 25, null, "content");
        String unsigned2 = DocumentIdGenerator.generateDeterministicId(repo, filePath, null, null, 30, 45, null, "content");
        assertNotEquals(unsigned1, unsigned2, "Unsigned chunks without chunkId must include line range in seed");
    }

    @Test
    @DisplayName("Temporary checkout root invariance: different checkout directories yield identical deterministic UUIDs")
    void testTemporaryCheckoutRootInvariance() {
        String repo = "test-repo";
        String chunkId = "com.example.Service::METHOD::execute";
        String signature = "public void execute()";

        String id1 = DocumentIdGenerator.generateDeterministicId(
                repo, "/tmp/astra-repo-12345/src/main/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );
        String id2 = DocumentIdGenerator.generateDeterministicId(
                repo, "C:\\Users\\runner\\AppData\\Local\\Temp\\astra-repo-67890\\src\\main\\java\\com\\example\\Service.java", chunkId, signature, 10, 20, null, "content"
        );
        String id3 = DocumentIdGenerator.generateDeterministicId(
                repo, "src/main/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );

        assertEquals(id1, id2, "Temporary checkout root prefixes must not change deterministic UUIDs");
        assertEquals(id1, id3, "Normalized relative path and temp-prefixed paths must produce identical UUIDs");
    }

    @Test
    @DisplayName("Submodule paths across temporary checkout roots preserve module while yielding identical UUIDs")
    void testSubmodulePathCheckoutInvariance() {
        String repo = "test-repo";
        String chunkId = "com.example.Service::METHOD::execute";
        String signature = "public void execute()";

        String id1 = DocumentIdGenerator.generateDeterministicId(
                repo, "/tmp/checkout-1/jcode-intelligence/src/main/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );
        String id2 = DocumentIdGenerator.generateDeterministicId(
                repo, "AppData/Local/Temp/junit-123/jcode-intelligence/src/main/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );
        String id3 = DocumentIdGenerator.generateDeterministicId(
                repo, "jcode-intelligence/src/main/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );

        assertEquals(id1, id2, "Submodule paths across different temp checkouts must yield identical UUIDs");
        assertEquals(id1, id3, "Submodule path without temp prefix must match temp-prefixed path");
    }

    @Test
    @DisplayName("Module and source set distinctions produce different deterministic UUIDs")
    void testModuleAndSourceSetDistinctions() {
        String repo = "test-repo";
        String chunkId = "com.example.Service::METHOD::execute";
        String signature = "public void execute()";

        String idMain = DocumentIdGenerator.generateDeterministicId(
                repo, "src/main/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );
        String idTest = DocumentIdGenerator.generateDeterministicId(
                repo, "src/test/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );
        String idModA = DocumentIdGenerator.generateDeterministicId(
                repo, "module-a/src/main/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );
        String idModB = DocumentIdGenerator.generateDeterministicId(
                repo, "module-b/src/main/java/com/example/Service.java", chunkId, signature, 10, 20, null, "content"
        );

        assertNotEquals(idMain, idTest, "main and test source sets must produce distinct UUIDs");
        assertNotEquals(idModA, idModB, "Different modules must produce distinct UUIDs");
    }

    @Test
    @DisplayName("Legitimate repository directories 'temp', nested 'temp', and 'repo-*' modules are preserved during normalization")
    void testLegitimateRepositoryDirectoriesPreserved() {
        assertEquals("temp/src/main/java/A.java", DocumentIdGenerator.normalizeFilePath("temp/src/main/java/A.java"));
        assertEquals("src/main/java/A.java", DocumentIdGenerator.normalizeFilePath("src/main/java/A.java"));
        assertEquals("src/main/java/com/x/temp/A.java", DocumentIdGenerator.normalizeFilePath("src/main/java/com/x/temp/A.java"));
        assertEquals("repo-core/src/main/java/A.java", DocumentIdGenerator.normalizeFilePath("repo-core/src/main/java/A.java"));

        // Windows path variants
        assertEquals("temp/src/main/java/A.java", DocumentIdGenerator.normalizeFilePath("temp\\src\\main\\java\\A.java"));
        assertEquals("src/main/java/com/x/temp/A.java", DocumentIdGenerator.normalizeFilePath("src\\main\\java\\com\\x\\temp\\A.java"));
        assertEquals("repo-core/src/main/java/A.java", DocumentIdGenerator.normalizeFilePath("repo-core\\src\\main\\java\\A.java"));
    }

    @Test
    @DisplayName("Distinct deterministic IDs for legitimate repository directories 'temp', nested 'temp', and 'repo-*' modules")
    void testDistinctDeterministicIdsForLegitimateDirectories() {
        String repo = "my-repo";
        String chunkId = "com.example.A::METHOD::run";
        String signature = "public void run()";
        int startLine = 10;
        int endLine = 20;
        String content = "public void run() { System.out.println(\"hello\"); }";

        String idSrc = DocumentIdGenerator.generateDeterministicId(
                repo, "src/main/java/A.java", chunkId, signature, startLine, endLine, null, content
        );
        String idTemp = DocumentIdGenerator.generateDeterministicId(
                repo, "temp/src/main/java/A.java", chunkId, signature, startLine, endLine, null, content
        );
        String idNestedTemp = DocumentIdGenerator.generateDeterministicId(
                repo, "src/main/java/com/x/temp/A.java", chunkId, signature, startLine, endLine, null, content
        );
        String idRepoCore = DocumentIdGenerator.generateDeterministicId(
                repo, "repo-core/src/main/java/A.java", chunkId, signature, startLine, endLine, null, content
        );

        assertNotEquals(idTemp, idSrc, "temp/src/main/java/A.java and src/main/java/A.java must produce distinct storage IDs");
        assertNotEquals(idRepoCore, idSrc, "repo-core/src/main/java/A.java and src/main/java/A.java must produce distinct storage IDs");
        assertNotEquals(idNestedTemp, idSrc, "src/main/java/com/x/temp/A.java and src/main/java/A.java must produce distinct storage IDs");
        assertNotEquals(idTemp, idRepoCore, "temp/ and repo-core/ must produce distinct storage IDs");
        assertNotEquals(idTemp, idNestedTemp, "temp/ and nested temp/ must produce distinct storage IDs");
    }

    @Test
    @DisplayName("Path normalization with explicit repository checkout root preserves repository structure")
    void testNormalizeFilePathWithExplicitCheckoutRoot() {
        java.nio.file.Path checkoutRoot = java.nio.file.Path.of("/tmp/astra-repo-checkout-12345");

        String p1 = DocumentIdGenerator.normalizeFilePath("/tmp/astra-repo-checkout-12345/temp/src/main/java/A.java", checkoutRoot);
        assertEquals("temp/src/main/java/A.java", p1);

        String p2 = DocumentIdGenerator.normalizeFilePath("/tmp/astra-repo-checkout-12345/src/main/java/A.java", checkoutRoot);
        assertEquals("src/main/java/A.java", p2);

        String p3 = DocumentIdGenerator.normalizeFilePath("/tmp/astra-repo-checkout-12345/src/main/java/com/x/temp/A.java", checkoutRoot);
        assertEquals("src/main/java/com/x/temp/A.java", p3);

        String p4 = DocumentIdGenerator.normalizeFilePath("/tmp/astra-repo-checkout-12345/repo-core/src/main/java/A.java", checkoutRoot);
        assertEquals("repo-core/src/main/java/A.java", p4);
    }

    @Test
    @DisplayName("Callable ID seed and deterministic UUID remain invariant across harmless signature edits")
    void testCallableIdentityKeyInvariantToHarmlessSignatureEdits() {
        String repo = "repo-sig-invariance";
        String path = "src/main/java/com/example/Service.java";
        String chunkId = "com.example.Service::METHOD::calculate(int,String)";

        String sigFull1 = "public synchronized void calculate(int a, String b) throws java.io.IOException";
        String sigFull2 = "void calculate(int count, String filter)";
        String identityKey = "calculate(int,String)";

        String id1 = DocumentIdGenerator.generateDeterministicId(repo, path, chunkId, sigFull1, 10, 20, null, "body");
        String id2 = DocumentIdGenerator.generateDeterministicId(repo, path, chunkId, sigFull2, 10, 20, null, "body");
        String idKey = DocumentIdGenerator.generateDeterministicId(repo, path, chunkId, identityKey, 10, 20, null, "body");

        assertEquals(id1, id2, "ID seed must be invariant to parameter names, modifiers, and throws clause");
        assertEquals(idKey, id1, "ID seed with full declaration must match seed using identity key");

        // Verify extractIdentityKeyFromSignature
        assertEquals("calculate(int,String)", DocumentIdGenerator.extractIdentityKeyFromSignature(sigFull1));
        assertEquals("calculate(int,String)", DocumentIdGenerator.extractIdentityKeyFromSignature(sigFull2));
        assertEquals("calculate(int,String)", DocumentIdGenerator.extractIdentityKeyFromSignature(identityKey));
        assertEquals("execute()", DocumentIdGenerator.extractIdentityKeyFromSignature("public void execute()"));
        assertEquals("execute()", DocumentIdGenerator.extractIdentityKeyFromSignature("execute()"));
        assertEquals("execute()", DocumentIdGenerator.extractIdentityKeyFromSignature("public synchronized void execute() throws Exception"));
        assertEquals("batch(List,String[])", DocumentIdGenerator.extractIdentityKeyFromSignature(
                "public final <T extends Number> void batch(@NotNull List<@NonNull String> items, String @NotNull ... tags) throws IOException"));
        assertEquals("nested(Map.Entry,int[][])", DocumentIdGenerator.extractIdentityKeyFromSignature(
                "void nested(Map.Entry<String, Integer> entry, int[]... matrix)"));
    }

    @Test
    @DisplayName("Windows and Linux checkout roots and path separators produce identical normalized paths and UUIDs")
    void testCrossPlatformWindowsAndLinuxPathsYieldIdenticalIds() {
        java.nio.file.Path winRoot = java.nio.file.Path.of("C:\\workspace\\repo-alpha");
        java.nio.file.Path linuxRoot = java.nio.file.Path.of("/home/ci/workspace/repo-alpha");

        String winNorm = DocumentIdGenerator.normalizeFilePath(
                "C:\\workspace\\repo-alpha\\module-a\\src\\main\\java\\com\\example\\Worker.java", winRoot);
        String linuxNorm = DocumentIdGenerator.normalizeFilePath(
                "/home/ci/workspace/repo-alpha/module-a/src/main/java/com/example/Worker.java", linuxRoot);

        assertEquals("module-a/src/main/java/com/example/Worker.java", winNorm);
        assertEquals(linuxNorm, winNorm);

        String chunkId = "com.example.Worker::CLASS::METHOD::run(java.util.List,java.lang.String[])";
        String winUuid = DocumentIdGenerator.generateDeterministicId("repo-x", winNorm, chunkId, "run(java.util.List,java.lang.String[])", 10, 20, null, "body");
        String linuxUuid = DocumentIdGenerator.generateDeterministicId("repo-x", linuxNorm, chunkId, "run(java.util.List,java.lang.String[])", 45, 55, null, "other body");
        assertEquals(winUuid, linuxUuid);
    }

    @Test
    @DisplayName("Relative checkout roots preserve relative paths while absolute roots normalize dot segments")
    void testRelativePrefixPreservedAndAbsoluteDotSegmentsNormalized() {
        // Relative path 'repo/src/A.java' against relative root 'repo' stays relative to 'repo'
        assertEquals("repo/src/A.java",
                DocumentIdGenerator.normalizeFilePath("repo/src/A.java", java.nio.file.Path.of("repo")));

        // Absolute roots with dot segments collapse equivalently on Linux and Windows spellings
        assertEquals("src/A.java",
                DocumentIdGenerator.normalizeFilePath("/workspace/repo/src/../src/./A.java",
                        java.nio.file.Path.of("/workspace/repo")));
        assertEquals("src/A.java",
                DocumentIdGenerator.normalizeFilePath("C:\\workspace\\repo\\src\\..\\src\\.\\A.java",
                        java.nio.file.Path.of("C:\\workspace\\repo")));

        // Checkout root itself containing dot segments on Unix and Windows spellings
        assertEquals("src/A.java",
                DocumentIdGenerator.normalizeFilePath("/workspace/repo/src/A.java",
                        java.nio.file.Path.of("/workspace/sub/../repo/.")));
        assertEquals("src/A.java",
                DocumentIdGenerator.normalizeFilePath("d:\\workspace\\repo\\src\\A.java",
                        java.nio.file.Path.of("D:\\workspace\\sub\\..\\repo\\.")));
    }

    @Test
    @DisplayName("extractIdentityKeyFromSignature handles quoted annotation parens/commas and post-identifier array dimensions")
    void testSignatureExtractionWithQuotedAnnotationsAndPostNameArrays() {
        // Quoted unbalanced parens & escaped quotes inside annotation literal must preserve parameter types
        assertEquals("f(String)", DocumentIdGenerator.extractIdentityKeyFromSignature(
                "public void f(@Pattern(regexp = \"(abc\\\"def\", flags = 0) String input)"));
        assertNotEquals(
                DocumentIdGenerator.extractIdentityKeyFromSignature("public void f()"),
                DocumentIdGenerator.extractIdentityKeyFromSignature("public void f(@Desc(\"(\") String input)"));

        // Commas inside array-valued annotations must not split parameter list prematurely
        assertEquals("g(List,int)", DocumentIdGenerator.extractIdentityKeyFromSignature(
                "void g(@SuppressWarnings({\"a\", \"b\"}) List<String> items, int count)"));

        // Post-identifier array dimensions must normalize identically to pre-identifier array dimensions
        assertEquals("h(String[],int[][])",
                DocumentIdGenerator.extractIdentityKeyFromSignature("void h(String[] names, int[][] matrix)"));
        assertEquals("h(String[],int[][])",
                DocumentIdGenerator.extractIdentityKeyFromSignature("void h(String names[], int matrix [] [])"));
    }

    @Test
    @DisplayName("Disambiguated UUID seeds include IDENTITY_VERSION (v3) to distinguish from legacy unprefixed seeds")
    void testVersionedSeedDistinguishesCurrentSchemeFromLegacySeeds() {
        assertEquals("v3", DocumentIdGenerator.IDENTITY_VERSION);
        String actual = DocumentIdGenerator.generateDeterministicId(
                "repo-1", "src/A.java", "com.acme.A::CLASS::A", "class A", 1, 10, null, "class A {}");
        String legacyUnprefixed = java.util.UUID.nameUUIDFromBytes(
                "repo-1:src/A.java:com.acme.A::CLASS::A:class A".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
        String expectedV3 = java.util.UUID.nameUUIDFromBytes(
                "v3:repo-1:src/A.java:com.acme.A::CLASS::A:class A".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
        assertNotEquals(legacyUnprefixed, actual);
        assertEquals(expectedV3, actual);

        // Unsigned chunks with a chunkId ignore line range shifts in v3 while retaining filePath + v3 prefix
        String shifted1 = DocumentIdGenerator.generateDeterministicId(
                "repo-1", "src/A.java", "com.acme.A::CLASS::A", null, 1, 10, null, "class A {}");
        String shifted2 = DocumentIdGenerator.generateDeterministicId(
                "repo-1", "src/A.java", "com.acme.A::CLASS::A", null, 20, 40, null, "class A {}");
        assertEquals(shifted1, shifted2);
    }
}
