package com.shravan.astra.llm;

import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.service.architecture.ArchitectureAnalyzer;
import com.shravan.astra.service.architecture.ArchitectureContextBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.lang.reflect.Field;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class PromptBuilderTest {

    private PromptRouter router;
    private PromptTemplateLoader templateLoader;
    private ArchitectureContextBuilder archBuilder;
    private ArchitectureAnalyzer archAnalyzer;
    private PromptBuilder promptBuilder;

    @BeforeEach
    void setUp() {
        router = new PromptRouter();
        templateLoader = new PromptTemplateLoader(new DefaultResourceLoader());
        archBuilder = new ArchitectureContextBuilder(new StubJdbcTemplate());
        archAnalyzer = new ArchitectureAnalyzer();
        promptBuilder = new PromptBuilder(router, templateLoader, archBuilder, archAnalyzer);
    }

    @Test
    @DisplayName("Within budget: all candidate documents are supplied and omitted list is empty")
    void testBuildPromptContext_withinBudget() {
        Map<String, Object> meta1 = Map.of("type", "CLASS", "className", "ServiceA", "filePath", "src/ServiceA.java");
        Map<String, Object> meta2 = Map.of("type", "METHOD", "elementName", "doSomething", "filePath", "src/ServiceA.java");

        Document doc1 = new Document("class ServiceA {}", meta1);
        Document doc2 = new Document("void doSomething() {}", meta2);

        PromptContextResult result = promptBuilder.buildPromptContext("Explain ServiceA", List.of(doc1, doc2), "repo-1", QueryIntent.CLASS);

        assertNotNull(result);
        assertNotNull(result.promptText());
        assertFalse(result.promptText().isBlank());
        assertEquals(2, result.suppliedDocuments().size());
        assertTrue(result.omittedDocuments().isEmpty());
    }

    @Test
    @DisplayName("Exceeds max document count: truncates at limit and accurately populates omitted documents")
    void testBuildPromptContext_exceedsMaxDocuments() {
        List<Document> docs = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            Map<String, Object> meta = Map.of("type", "METHOD", "elementName", "m" + i, "chunkId", "CHUNK_" + i);
            docs.add(new Document("void m" + i + "() {}", meta));
        }

        PromptContextResult result = promptBuilder.buildPromptContext("query", docs, "repo-1", QueryIntent.METHOD);

        assertEquals(20, result.suppliedDocuments().size(), "Must cap at default maxContextDocuments (20)");
        assertEquals(5, result.omittedDocuments().size(), "Remaining 5 documents must be in omitted list");
        assertEquals("CHUNK_20", result.omittedDocuments().get(0).getMetadata().get("chunkId"));
        assertEquals("CHUNK_24", result.omittedDocuments().get(4).getMetadata().get("chunkId"));
    }

    @Test
    @DisplayName("Exceeds character size budget: truncates at budget threshold and tracks omitted documents")
    void testBuildPromptContext_exceedsSizeBudget() throws Exception {
        // Set a small budget using reflection for precise boundary verification
        Field maxContextSizeField = PromptBuilder.class.getDeclaredField("maxContextSize");
        maxContextSizeField.setAccessible(true);
        maxContextSizeField.setInt(promptBuilder, 1000);

        Field reservedField = PromptBuilder.class.getDeclaredField("reservedResponseSize");
        reservedField.setAccessible(true);
        reservedField.setInt(promptBuilder, 200);
        // Available budget = 800 chars

        // Doc text length = 200 chars + 150 header = 350 chars per doc.
        // 2 docs = 700 chars (< 800). 3rd doc would exceed 800 (1050 > 800).
        String payload = "A".repeat(200);

        Document d1 = new Document(payload, Map.of("type", "METHOD", "chunkId", "D1"));
        Document d2 = new Document(payload, Map.of("type", "METHOD", "chunkId", "D2"));
        Document d3 = new Document(payload, Map.of("type", "METHOD", "chunkId", "D3"));

        PromptContextResult result = promptBuilder.buildPromptContext("query", List.of(d1, d2, d3), "repo-1", QueryIntent.METHOD);

        assertEquals(2, result.suppliedDocuments().size());
        assertEquals(1, result.omittedDocuments().size());
        assertEquals("D3", result.omittedDocuments().get(0).getMetadata().get("chunkId"));
    }

    @Test
    @DisplayName("Architecture mode: drops FIELD and METHOD_FRAGMENT chunks from supplied context and marks them omitted")
    void testBuildPromptContext_architectureModeExcludesFieldAndMethodFragments() {
        Map<String, Object> pkgMeta = Map.of("type", "PACKAGE", "packageName", "com.example", "chunkId", "PKG");
        Map<String, Object> classMeta = Map.of("type", "CLASS", "className", "AppService", "chunkId", "CLS");
        Map<String, Object> ifaceMeta = Map.of("type", "INTERFACE", "className", "AppInterface", "chunkId", "IFACE");
        Map<String, Object> fieldMeta = Map.of("type", "FIELD", "elementName", "logger", "chunkId", "FLD");
        Map<String, Object> fragMeta = Map.of("type", "METHOD_FRAGMENT", "elementName", "loopFrag", "chunkId", "FRAG");

        Document pkgDoc = new Document("package com.example summary", pkgMeta);
        Document clsDoc = new Document("class AppService {}", classMeta);
        Document ifaceDoc = new Document("interface AppInterface {}", ifaceMeta);
        Document fieldDoc = new Document("private static final Logger log;", fieldMeta);
        Document fragDoc = new Document("for (int i=0; i<10; i++) {}", fragMeta);

        List<Document> candidates = List.of(pkgDoc, clsDoc, ifaceDoc, fieldDoc, fragDoc);

        PromptContextResult result = promptBuilder.buildPromptContext("Explain architecture", candidates, "repo-1", QueryIntent.ARCHITECTURE);

        List<String> suppliedIds = result.suppliedDocuments().stream()
                .map(d -> String.valueOf(d.getMetadata().get("chunkId")))
                .toList();

        List<String> omittedIds = result.omittedDocuments().stream()
                .map(d -> String.valueOf(d.getMetadata().get("chunkId")))
                .toList();

        // FIELD and METHOD_FRAGMENT must NOT be in supplied context
        assertFalse(suppliedIds.contains("FLD"), "FIELD chunks must be excluded from architecture supplied context");
        assertFalse(suppliedIds.contains("FRAG"), "METHOD_FRAGMENT chunks must be excluded from architecture supplied context");

        // FIELD and METHOD_FRAGMENT must be recorded as omitted
        assertTrue(omittedIds.contains("FLD"), "FIELD chunk must be present in omitted documents");
        assertTrue(omittedIds.contains("FRAG"), "METHOD_FRAGMENT chunk must be present in omitted documents");
    }

    @Test
    @DisplayName("Legacy buildPrompt overloads delegate to buildPromptContext seamlessly")
    void testLegacyBuildPromptDelegation() {
        Document doc = new Document("class Foo {}", Map.of("type", "CLASS", "className", "Foo"));

        String legacyText = promptBuilder.buildPrompt("query", List.of(doc));
        PromptContextResult contextResult = promptBuilder.buildPromptContext("query", List.of(doc));

        assertNotNull(legacyText);
        assertEquals(contextResult.promptText(), legacyText);
    }

    @Test
    @DisplayName("Opt-in citations flag true selects citation template requesting inline citations")
    void testBuildPromptContext_optInCitations() {
        Document doc = new Document("class Foo {}", Map.of("type", "CLASS", "className", "Foo"));

        PromptContextResult result = promptBuilder.buildPromptContext(
                "Explain Foo", List.of(doc), "repo-1", QueryIntent.CLASS, true);

        assertNotNull(result);
        assertNotNull(result.promptText());
        assertTrue(result.promptText().contains("[cite: path/File.java:start-end#Symbol]"),
                "Citation template must request [cite: path/File.java:start-end#Symbol]");
        assertFalse(result.promptText().contains("package:<packageName>"),
                "Benchmark citation.st must stay strictly file-path/line-range compatible");
    }

    @Test
    @DisplayName("Live 6-arg prompt includes package citation rule only when PACKAGE chunks are present")
    void testLivePromptPackageCitationInstructionConditional() {
        Document classDoc = new Document("class Foo {}", Map.of(
                "type", "CLASS",
                "className", "Foo",
                "filePath", "src/Foo.java",
                "startLine", 1,
                "endLine", 10
        ));
        Document pkgDoc = new Document("Package: com.example", Map.of(
                "type", "PACKAGE",
                "packageName", "com.example",
                "elementName", "com.example",
                "startLine", 1,
                "endLine", 1
        ));

        PromptContextResult fileOnly = promptBuilder.buildPromptContext(
                "Explain Foo", List.of(classDoc), "repo-1", QueryIntent.CLASS, ChatMode.EXPLAIN_CLASS, true);
        assertTrue(fileOnly.promptText().contains("[cite: path/File.java:start-end#Symbol]"));
        assertFalse(fileOnly.promptText().contains("[cite: package:<packageName>]"));

        PromptContextResult withPkg = promptBuilder.buildPromptContext(
                "Explain architecture", List.of(pkgDoc, classDoc), "repo-1",
                QueryIntent.ARCHITECTURE, ChatMode.ARCHITECTURE, true);
        assertTrue(withPkg.promptText().contains("[cite: path/File.java:start-end#Symbol]"));
        assertTrue(withPkg.promptText().contains("[cite: package:<packageName>]"));
    }

    @Test
    @DisplayName("ArchitectureAnalyzer omits Lines when endLine is missing or less than startLine")
    void testArchitectureAnalyzerOmitsInvalidStartOnlyLineRanges() {
        Document missingEnd = new Document("class MissingEnd {}", Map.of(
                "type", "CLASS",
                "packageName", "com.example",
                "className", "MissingEnd",
                "elementName", "MissingEnd",
                "filePath", "src/MissingEnd.java",
                "startLine", 15
        ));
        Document invertedRange = new Document("class InvertedRange {}", Map.of(
                "type", "CLASS",
                "packageName", "com.example",
                "className", "InvertedRange",
                "elementName", "InvertedRange",
                "filePath", "src/InvertedRange.java",
                "startLine", 40,
                "endLine", 20
        ));

        PromptContextResult result = promptBuilder.buildPromptContext(
                "Explain architecture", List.of(missingEnd, invertedRange), "repo-1", QueryIntent.ARCHITECTURE);
        String prompt = result.promptText();

        assertTrue(prompt.contains("File: src/MissingEnd.java\n"));
        assertFalse(prompt.contains("File: src/MissingEnd.java | Lines:"));
        assertTrue(prompt.contains("File: src/InvertedRange.java\n"));
        assertFalse(prompt.contains("File: src/InvertedRange.java | Lines:"));
    }

    @Test
    @DisplayName("Default buildPromptContext overload defaults to includeCitations=false preserving intent template")
    void testBuildPromptContext_defaultPreservesIntentTemplate() {
        Document doc = new Document("void doWork() {}", Map.of("type", "METHOD", "elementName", "doWork"));

        PromptContextResult result = promptBuilder.buildPromptContext(
                "Explain doWork", List.of(doc), "repo-1", QueryIntent.METHOD);

        assertNotNull(result);
        assertNotNull(result.promptText());
        assertFalse(result.promptText().contains("[cite: path/File.java:start-end#Symbol]"),
                "Default chat must not include citation template instructions");
    }

    @Test
    @DisplayName("PACKAGE chunks format as package:<name> without UNKNOWN:1-1 in both standard and graph modes")
    void testPackageChunkSourceLabeling_noUnknown1To1() {
        Map<String, Object> pkgMeta = Map.of(
                "type", "PACKAGE",
                "packageName", "com.example.backup",
                "elementName", "com.example.backup",
                "startLine", 1,
                "endLine", 1
        );
        Document pkgDoc = new Document("Package: com.example.backup", pkgMeta);

        PromptContextResult standardResult = promptBuilder.buildPromptContext(
                "Explain backup package", List.of(pkgDoc), "repo-1", QueryIntent.PACKAGE);
        assertTrue(standardResult.promptText().contains("package:com.example.backup"),
                "Standard prompt must label PACKAGE chunks as package:<name>");
        assertFalse(standardResult.promptText().contains("UNKNOWN:1-1"));
        assertFalse(standardResult.promptText().contains("(Lines 1-1)"));

        Map<String, Object> graphPkgMeta = new HashMap<>(pkgMeta);
        graphPkgMeta.put(com.shravan.astra.service.retrieval.RetrievalConstants.METADATA_RETRIEVAL_ROUTES,
                List.of(com.shravan.astra.service.retrieval.RetrievalConstants.ROUTE_GRAPH));
        Document graphPkgDoc = new Document("Package: com.example.backup", graphPkgMeta);

        PromptContextResult graphResult = promptBuilder.buildPromptContext(
                "Explain architecture", List.of(graphPkgDoc), "repo-1", QueryIntent.ARCHITECTURE);
        assertTrue(graphResult.promptText().contains("=== SOURCE LOCATIONS ==="),
                "Graph architecture prompt must include SOURCE LOCATIONS section");
        assertTrue(graphResult.promptText().contains("package:com.example.backup"),
                "Graph architecture SOURCE LOCATIONS must label PACKAGE chunks as package:<name>");
        assertFalse(graphResult.promptText().contains("UNKNOWN:1-1"));
    }

    @Test
    @DisplayName("ArchitectureAnalyzer includes File and Lines for file-backed chunks and omits them for PACKAGE chunks")
    void testArchitectureMode_includesFileAndLinesForCodeChunksOnly() {
        Document pkgDoc = new Document("Package: com.example.service", Map.of(
                "type", "PACKAGE",
                "packageName", "com.example.service",
                "elementName", "com.example.service",
                "startLine", 1,
                "endLine", 1
        ));
        Document classDoc = new Document("class BackupService {}", Map.of(
                "type", "CLASS",
                "packageName", "com.example.service",
                "className", "BackupService",
                "elementName", "BackupService",
                "filePath", "src/main/java/com/example/service/BackupService.java",
                "startLine", 10,
                "endLine", 120
        ));
        Document methodDoc = new Document("void createBackup() {}", Map.of(
                "type", "METHOD",
                "packageName", "com.example.service",
                "className", "BackupService",
                "elementName", "createBackup",
                "signature", "void createBackup()",
                "filePath", "src/main/java/com/example/service/BackupService.java",
                "startLine", 42,
                "endLine", 78
        ));

        PromptContextResult result = promptBuilder.buildPromptContext(
                "Explain architecture", List.of(pkgDoc, classDoc, methodDoc), "repo-1", QueryIntent.ARCHITECTURE);

        String prompt = result.promptText();
        assertTrue(prompt.contains("Package: com.example.service"));
        assertTrue(prompt.contains("File: src/main/java/com/example/service/BackupService.java | Lines: 10-120"));
        assertTrue(prompt.contains("File: src/main/java/com/example/service/BackupService.java | Lines: 42-78"));
        assertFalse(prompt.contains("Lines: 1-1"));
        assertFalse(prompt.contains("UNKNOWN:1-1"));
    }

    @Test
    @DisplayName("ChatMode.PROJECT_SUMMARY routes to summarize-project.st while preserving architectural context")
    void testProjectSummaryModeRoutesToSummarizeProjectTemplate() {
        Document pkgDoc = new Document("Package: com.example.core", Map.of(
                "type", "PACKAGE",
                "packageName", "com.example.core",
                "elementName", "com.example.core",
                "startLine", 1,
                "endLine", 1
        ));
        Document clsDoc = new Document("class Engine {}", Map.of(
                "type", "CLASS",
                "packageName", "com.example.core",
                "className", "Engine",
                "elementName", "Engine",
                "filePath", "src/main/java/com/example/core/Engine.java",
                "startLine", 5,
                "endLine", 50
        ));

        PromptContextResult noCiteResult = promptBuilder.buildPromptContext(
                "Provide a project summary", List.of(pkgDoc, clsDoc), "repo-1",
                QueryIntent.ARCHITECTURE, ChatMode.PROJECT_SUMMARY, false);
        assertTrue(noCiteResult.promptText().contains("PROJECT SUMMARY:"),
                "PROJECT_SUMMARY must use summarize-project.st");
        assertFalse(noCiteResult.promptText().contains("ARCHITECTURE OVERVIEW:"),
                "PROJECT_SUMMARY must not use architecture.st");
        assertTrue(noCiteResult.promptText().contains("File: src/main/java/com/example/core/Engine.java | Lines: 5-50"),
                "PROJECT_SUMMARY must keep architectural context formatting");

        PromptContextResult citeResult = promptBuilder.buildPromptContext(
                "Provide a project summary", List.of(pkgDoc, clsDoc), "repo-1",
                QueryIntent.ARCHITECTURE, ChatMode.PROJECT_SUMMARY, true);
        assertTrue(citeResult.promptText().contains("PROJECT SUMMARY:"));
        assertTrue(citeResult.promptText().contains("[cite: path/File.java:start-end#Symbol]"));
        assertTrue(citeResult.promptText().contains("[cite: package:<packageName>]"));
    }

    private static class StubJdbcTemplate extends JdbcTemplate {
        @Override
        @SuppressWarnings("unchecked")
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            if (requiredType == Integer.class) {
                return (T) Integer.valueOf(1);
            }
            return null;
        }

        @Override
        public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
            return List.of();
        }
    }
}

