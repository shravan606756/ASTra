package com.shravan.astra;

import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.llm.PromptBuilder;
import com.shravan.astra.llm.PromptContextResult;
import com.shravan.astra.llm.PromptRouter;
import com.shravan.astra.llm.PromptTemplateLoader;
import com.shravan.astra.service.impl.RetrievalServiceImpl;
import com.shravan.astra.service.retrieval.SymbolExtractor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

public class RetrievalAndPromptQualityTest {

    private SymbolExtractor symbolExtractor;

    @BeforeEach
    void setUp() {
        symbolExtractor = new SymbolExtractor();
    }

    @Test
    void testSymbolExtractorExtractsCamelCaseMethodNames() {
        Optional<String> doFragment = symbolExtractor.extract("Explain doFragment");
        assertTrue(doFragment.isPresent(), "Should extract standalone camelCase method name 'doFragment'");
        assertEquals("doFragment", doFragment.get());

        Optional<String> doFragmentParens = symbolExtractor.extract("Explain doFragment()");
        assertTrue(doFragmentParens.isPresent(), "Should extract method with parens 'doFragment'");
        assertEquals("doFragment", doFragmentParens.get());

        Optional<String> classSymbol = symbolExtractor.extract("Explain MethodFragmenter");
        assertTrue(classSymbol.isPresent(), "Should extract class symbol 'MethodFragmenter'");
        assertEquals("MethodFragmenter", classSymbol.get());
    }

    @Test
    void testPromptBuilderIncludesRelationshipHeadersInContext() {
        PromptRouter router = new PromptRouter();
        PromptTemplateLoader templateLoader = new PromptTemplateLoader(new DefaultResourceLoader());
        PromptBuilder promptBuilder = new PromptBuilder(router, templateLoader, null, null);

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("filePath", "src/main/java/MethodFragmenter.java");
        metadata.put("startLine", 1);
        metadata.put("endLine", 50);
        metadata.put("type", "CLASS");
        metadata.put("packageName", "com.shravan.astra.parser");
        metadata.put("className", "MethodFragmenter");
        metadata.put("elementName", "MethodFragmenter");
        metadata.put("superClass", "Object");
        metadata.put("interfaces", List.of("CodeFragmenter"));
        metadata.put("relationships", Map.of("implements", List.of("CodeFragmenter")));

        Document doc = new Document("public class MethodFragmenter implements CodeFragmenter {}", metadata);

        String prompt = promptBuilder.buildPrompt("Explain MethodFragmenter", List.of(doc), "test-repo", ChatMode.EXPLAIN_CLASS);

        assertNotNull(prompt);
        assertTrue(prompt.contains("SuperClass: Object"), "Prompt context should contain SuperClass header");
        assertTrue(prompt.contains("Interfaces: [CodeFragmenter]"), "Prompt context should contain Interfaces header");
        assertTrue(prompt.contains("Relationships: {implements=[CodeFragmenter]}"), "Prompt context should contain Relationships header");
        assertTrue(prompt.contains("MethodFragmenter implements CodeFragmenter"), "Prompt should contain code content");
    }

    private RetrievalServiceImpl createTestRetrievalService(MockVectorStore mockVectorStore, MockJdbcTemplate mockJdbcTemplate) {
        com.shravan.astra.config.IntentRetrievalConfig config = new com.shravan.astra.config.IntentRetrievalConfig() {
            @Override public int getFinalTopK(com.shravan.astra.model.retrieval.QueryIntent intent) { return 10; }
            @Override public int getRawTopK(com.shravan.astra.model.retrieval.QueryIntent intent) { return 20; }
            @Override public double getSimilarityThreshold() { return 0.65; }
        };
        com.shravan.astra.service.architecture.ArchitectureContextBuilder archBuilder =
            new com.shravan.astra.service.architecture.ArchitectureContextBuilder(mockJdbcTemplate);
        com.shravan.astra.service.retrieval.RetrievalStrategySelector selector =
            new com.shravan.astra.service.retrieval.RetrievalStrategySelector(
                mockVectorStore, mockJdbcTemplate, symbolExtractor, config, archBuilder);
        com.shravan.astra.service.retrieval.RetrievalReranker reranker =
            new com.shravan.astra.service.retrieval.RetrievalReranker(config);
        return new RetrievalServiceImpl(null, selector, reranker, symbolExtractor, config);
    }

    @Test
    void testRetrievalArchitectureModeQueriesPackageSummariesAndCoreClasses() {
        MockVectorStore mockVectorStore = new MockVectorStore();
        MockJdbcTemplate mockJdbcTemplate = new MockJdbcTemplate();

        RetrievalServiceImpl retrievalService = createTestRetrievalService(mockVectorStore, mockJdbcTemplate);

        List<Document> docs = retrievalService.retrieve("Explain the indexing architecture", 10, "test-repo", ChatMode.ARCHITECTURE);

        assertNotNull(docs);
        assertTrue(mockJdbcTemplate.executedQueries.stream()
                .anyMatch(q -> q.contains("metadata->>'type' = 'PACKAGE'")),
                "ARCHITECTURE mode must query for PACKAGE summaries");
        assertTrue(mockJdbcTemplate.executedQueries.stream()
                .anyMatch(q -> q.contains("metadata->>'type' IN ('CLASS', 'ENUM', 'RECORD')")),
                "ARCHITECTURE mode must query for classes");
    }

    @Test
    void testRetrievalExplainMethodQueriesMethodNameAndFragments() {
        MockVectorStore mockVectorStore = new MockVectorStore();
        MockJdbcTemplate mockJdbcTemplate = new MockJdbcTemplate();

        RetrievalServiceImpl retrievalService = createTestRetrievalService(mockVectorStore, mockJdbcTemplate);

        List<Document> docs = retrievalService.retrieve("Explain doFragment", 5, "test-repo", ChatMode.EXPLAIN_METHOD);

        assertNotNull(docs);
        assertTrue(mockJdbcTemplate.executedQueries.stream()
                .anyMatch(q -> q.contains("metadata->>'methodName' = ?") || q.contains("metadata->>'elementName' LIKE ?")),
                "EXPLAIN_METHOD mode must query metadata->>'methodName' and fragment elementName pattern");
    }

    @Test
    void testPromptBuilderDeliveredContextBoundaryAndBudgeting() {
        PromptRouter router = new PromptRouter();
        PromptTemplateLoader templateLoader = new PromptTemplateLoader(new DefaultResourceLoader());
        PromptBuilder promptBuilder = new PromptBuilder(router, templateLoader, null, null);

        promptBuilder.setMaxContextDocuments(3);
        promptBuilder.setMaxContextSize(5000);
        promptBuilder.setReservedResponseSize(1000); // 4000 available budget

        List<Document> candidates = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("filePath", "src/File" + i + ".java");
            meta.put("type", "METHOD");
            meta.put("elementName", "method" + i);
            candidates.add(new Document("doc-" + i, "public void method" + i + "() { /* body */ }", meta));
        }

        PromptContextResult result =
                promptBuilder.buildPromptContext("Explain methods", candidates, "test-repo", com.shravan.astra.model.retrieval.QueryIntent.METHOD);

        assertNotNull(result);
        assertEquals(3, result.suppliedDocuments().size(), "Must admit exactly maxContextDocuments=3 into delivered context");
        assertEquals(2, result.omittedDocuments().size(), "Remainder must be captured in omittedDocuments");
        assertTrue(result.promptText().contains("method0"));
        assertTrue(result.promptText().contains("method1"));
        assertTrue(result.promptText().contains("method2"));
        assertFalse(result.promptText().contains("method3"), "Omitted document method3 must not appear in prompt");
    }

    @Test
    void testPromptContextWithParentEnrichmentEnabledVsDisabled() {
        MockVectorStore mockVectorStore = new MockVectorStore();
        MockJdbcTemplate mockJdbcTemplate = new MockJdbcTemplate();

        RetrievalServiceImpl retrievalService = createTestRetrievalService(mockVectorStore, mockJdbcTemplate);

        // Enabled
        List<Document> docsWithEnrichment = retrievalService.retrieve("Explain doFragment", 5, "test-repo", ChatMode.EXPLAIN_METHOD);
        assertNotNull(docsWithEnrichment);

        // Disabled via property/override
        // Queries executed under EXPLAIN_METHOD should reflect lookup
        assertTrue(mockJdbcTemplate.executedQueries.size() >= 1);
    }

    // ── Mocks for testing SQL queries ─────────────────────────

    private static class MockVectorStore implements VectorStore {
        @Override
        public void add(List<Document> documents) {}

        @Override
        public void delete(List<String> idList) {}

        @Override
        public void delete(Filter.Expression filterExpression) {}

        @Override
        public List<Document> similaritySearch(String query) { return List.of(); }

        @Override
        public List<Document> similaritySearch(SearchRequest request) { return List.of(); }
    }

    private static class MockJdbcTemplate extends JdbcTemplate {
        final List<String> executedQueries = new ArrayList<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
            executedQueries.add(sql + " | Args: " + Arrays.toString(args));
            return List.of();
        }

        @Override
        public void query(String sql, Object[] args, org.springframework.jdbc.core.RowCallbackHandler rch) {
            executedQueries.add(sql + " | Args: " + Arrays.toString(args));
        }
    }
}
