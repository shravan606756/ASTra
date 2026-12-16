package com.shravan.jcode_intelligence.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkSuite;
import com.shravan.jcode_intelligence.model.benchmark.RelevantChunkDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class BenchmarkDatasetProviderTest {

    private BenchmarkDatasetProvider provider;

    @BeforeEach
    void setUp() {
        provider = new BenchmarkDatasetProvider(new ObjectMapper());
        provider.init();
    }

    @Test
    @DisplayName("Loads default benchmark suite with 50 questions across 7 core categories")
    void testLoadDefaultSuite() {
        BenchmarkSuite suite = provider.getSuite("default");
        assertNotNull(suite, "Default suite should be discovered and loaded");
        assertEquals("default", suite.getSuiteName());
        assertEquals(50, suite.getQueries().size(), "Should contain exactly 50 benchmark queries");

        // Verify all 7 required query categories are represented
        Set<String> categories = suite.getQueries().stream()
                .map(BenchmarkQueryDefinition::getCategory)
                .collect(Collectors.toSet());

        Set<String> expectedCategories = Set.of(
                "Class identification",
                "Method implementation",
                "Multi-class execution flows",
                "Dependencies and caller relationships",
                "Exception handling",
                "Business logic",
                "Configuration and initialization"
        );

        assertTrue(categories.containsAll(expectedCategories),
                "Dataset must cover all 7 required categories: " + categories);

        // Verify ground truth annotations exist for every query
        for (BenchmarkQueryDefinition query : suite.getQueries()) {
            assertNotNull(query.getQueryId(), "queryId must not be null");
            assertNotNull(query.getQuery(), "query must not be null");
            assertNotNull(query.getCategory(), "category must not be null");
            assertNotNull(query.getExpectedIntent(), "expectedIntent must not be null");
            assertFalse(query.getRelevantChunks().isEmpty(),
                    "query " + query.getQueryId() + " must have at least one relevant ground-truth chunk");
        }
    }

    @Test
    @DisplayName("Throws IllegalArgumentException when requesting nonexistent suite")
    void testNonexistentSuiteThrows() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> provider.getSuite("non-existent-suite-404"));

        assertTrue(ex.getMessage().contains("Benchmark suite 'non-existent-suite-404' not found"));
    }

    @Test
    @DisplayName("Loads structural multi-hop suite with 30 validated RELATIONSHIP/WORKFLOW/ARCHITECTURE queries and leaves default untouched")
    void testLoadStructuralSuite() {
        // Default resolution remains unchanged when suiteName is omitted/blank
        BenchmarkSuite defaultFromNull = provider.getSuite(null);
        BenchmarkSuite defaultFromBlank = provider.getSuite("   ");
        assertEquals("default", defaultFromNull.getSuiteName());
        assertEquals(50, defaultFromNull.getQueries().size());
        assertEquals(50, defaultFromBlank.getQueries().size());

        BenchmarkSuite structural = provider.getSuite("structural");
        assertNotNull(structural, "Structural suite should be discovered from structural-benchmark.json");
        assertSame(structural, provider.getSuite("structural-benchmark"));
        assertEquals("structural", structural.getSuiteName());
        assertEquals("1.0.0", structural.getVersion());
        assertEquals("javaparser", structural.getDefaultRepositoryId());
        assertEquals(30, structural.getQueries().size(), "Structural suite must contain exactly 30 queries");

        Map<String, Integer> intentCounts = new HashMap<>();
        Set<String> seenIds = new HashSet<>();
        for (BenchmarkQueryDefinition query : structural.getQueries()) {
            assertNotNull(query.getQueryId());
            assertFalse(query.getQueryId().isBlank());
            assertTrue(seenIds.add(query.getQueryId()), "Duplicate queryId: " + query.getQueryId());
            assertNotNull(query.getQuery());
            assertFalse(query.getQuery().isBlank());
            assertNotNull(query.getCategory());
            assertFalse(query.getCategory().isBlank());
            assertNotNull(query.getExpectedIntent());
            QueryIntent parsedIntent = QueryIntent.valueOf(query.getExpectedIntent());
            assertTrue(Set.of(QueryIntent.RELATIONSHIP, QueryIntent.WORKFLOW, QueryIntent.ARCHITECTURE).contains(parsedIntent),
                    "Unexpected intent in structural suite: " + parsedIntent);
            intentCounts.merge(query.getExpectedIntent(), 1, Integer::sum);

            assertNotNull(query.getRelevantChunks(), "relevantChunks must not be null for " + query.getQueryId());
            assertFalse(query.getRelevantChunks().isEmpty(), "relevantChunks must not be empty for " + query.getQueryId());
            if (parsedIntent == QueryIntent.RELATIONSHIP) {
                assertTrue(query.getRelevantChunks().size() >= 4 && query.getRelevantChunks().size() <= 8,
                        "RELATIONSHIP query " + query.getQueryId() + " must have 4-8 relevantChunks, got " + query.getRelevantChunks().size());
            }
            for (RelevantChunkDefinition chunk : query.getRelevantChunks()) {
                assertNotNull(chunk, "Null chunk in " + query.getQueryId());
                assertNotNull(chunk.getFilePath(), "filePath must not be null in " + query.getQueryId());
                assertFalse(chunk.getFilePath().isBlank(), "filePath must not be blank in " + query.getQueryId());
                assertTrue(chunk.getFilePath().endsWith(".java"), "Expected Java filePath in " + query.getQueryId() + ": " + chunk.getFilePath());
                assertNotNull(chunk.getSymbol(), "symbol must not be null in " + query.getQueryId());
                assertFalse(chunk.getSymbol().isBlank(), "symbol must not be blank in " + query.getQueryId());
                assertTrue(chunk.getRelevance() >= 1, "relevance must be >= 1 in " + query.getQueryId());
            }
            assertNotNull(query.getReferenceAnswer());
            assertFalse(query.getReferenceAnswer().isBlank());
            assertNotNull(query.getExpectedCitations());
            assertFalse(query.getExpectedCitations().isEmpty());
        }

        assertEquals(12, intentCounts.getOrDefault("RELATIONSHIP", 0));
        assertEquals(10, intentCounts.getOrDefault("WORKFLOW", 0));
        assertEquals(8, intentCounts.getOrDefault("ARCHITECTURE", 0));
    }

    @Test
    @DisplayName("Supports registering custom benchmark suites dynamically")
    void testRegisterCustomSuite() {
        BenchmarkSuite custom = new BenchmarkSuite(
                "custom-test-suite",
                "Custom test description",
                "2.0.0",
                "test-repo",
                List.of(new BenchmarkQueryDefinition("Q1", "Test query?", "Class identification", "test-repo", "CLASS", List.of(), "ans", List.of()))
        );

        provider.registerSuite(custom);

        BenchmarkSuite retrieved = provider.getSuite("custom-test-suite");
        assertNotNull(retrieved);
        assertEquals("custom-test-suite", retrieved.getSuiteName());
        assertEquals(1, retrieved.getQueries().size());
    }
}

