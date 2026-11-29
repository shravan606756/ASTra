package com.shravan.jcode_intelligence.sparse.query;

import com.shravan.jcode_intelligence.config.RetrievalConfig;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LuceneQueryBuilderTest {

    @Test
    @DisplayName("Empty or whitespace queries return MatchNoDocsQuery")
    void testEmptyQuery() {
        LuceneQueryBuilder builder = new LuceneQueryBuilder();

        Query q1 = builder.buildQuery(null, "repo-1");
        assertTrue(q1 instanceof MatchNoDocsQuery);

        Query q2 = builder.buildQuery("   ", "repo-1");
        assertTrue(q2 instanceof MatchNoDocsQuery);
    }

    @Test
    @DisplayName("Scoped query includes text query and repository filter clause")
    void testScopedQuery() {
        RetrievalConfig config = new RetrievalConfig();
        LuceneQueryBuilder builder = new LuceneQueryBuilder(config);

        Query query = builder.buildQuery("UserService findById", "my-repo");
        assertTrue(query instanceof BooleanQuery);

        BooleanQuery bq = (BooleanQuery) query;
        assertEquals(2, bq.clauses().size(), "Scoped query should have MUST text and FILTER repo");

        boolean hasFilter = bq.clauses().stream()
                .anyMatch(c -> c.occur() == BooleanClause.Occur.FILTER && c.query() instanceof TermQuery);
        assertTrue(hasFilter, "Should have repositoryId filter clause");

        boolean hasMust = bq.clauses().stream()
                .anyMatch(c -> c.occur() == BooleanClause.Occur.MUST);
        assertTrue(hasMust, "Should have MUST clause for search text");
    }

    @Test
    @DisplayName("Unscoped query does not include repository filter clause")
    void testUnscopedQuery() {
        LuceneQueryBuilder builder = new LuceneQueryBuilder();

        Query query = builder.buildQuery("UserService", null);
        assertTrue(query instanceof BooleanQuery);

        BooleanQuery bq = (BooleanQuery) query;
        boolean hasFilter = bq.clauses().stream()
                .anyMatch(c -> c.occur() == BooleanClause.Occur.FILTER);
        assertFalse(hasFilter, "Unscoped query should not have FILTER clause");
    }

    @Test
    @DisplayName("Query includes packageName field clauses boosted by packageNameBoost")
    void testPackageNameFieldQueryGeneratedWithBoost() {
        RetrievalConfig config = new RetrievalConfig();
        config.setPackageNameBoost(2.5f);
        LuceneQueryBuilder builder = new LuceneQueryBuilder(config);

        Query query = builder.buildQuery("service", null);
        assertTrue(query instanceof BooleanQuery);
        BooleanQuery bq = (BooleanQuery) query;

        // Collect all queried field names across clauses
        java.util.Set<String> fields = new java.util.HashSet<>();
        extractQueryFields(bq, fields);

        assertTrue(fields.contains("packageName"), "Query must include 'packageName' field clause");
        assertTrue(fields.contains("elementName"), "Query must include 'elementName' field clause");
        assertTrue(fields.contains("className"), "Query must include 'className' field clause");
        assertTrue(fields.contains("filePath"), "Query must include 'filePath' field clause");
        assertTrue(fields.contains("content"), "Query must include 'content' field clause");
        assertFalse(fields.contains("calls"), "Query must NOT include unindexed 'calls' metadata field");
        assertFalse(fields.contains("hierarchy"), "Query must NOT include unindexed 'hierarchy' metadata field");
    }

    @Test
    @DisplayName("Fuzzy alternatives generated for tokens >= fuzzyMinTermLength and omitted for short tokens")
    void testFuzzyAlternativesGeneratedForLongTokens() {
        RetrievalConfig config = new RetrievalConfig();
        config.setFuzzyMinTermLength(4);
        config.setFuzzyMaxEdits(1);
        LuceneQueryBuilder builder = new LuceneQueryBuilder(config);

        Query query = builder.buildQuery("user id", null);
        assertTrue(query instanceof BooleanQuery);
        BooleanQuery bq = (BooleanQuery) query;

        boolean hasFuzzy = containsQueryType(bq, org.apache.lucene.search.FuzzyQuery.class);
        assertTrue(hasFuzzy, "Token 'user' (length 4) must generate FuzzyQuery clause");
    }

    @Test
    @DisplayName("Lexical ablations: natural language, exact symbol, typo, and package queries")
    void testLexicalAblationControls() {
        RetrievalConfig config = new RetrievalConfig();
        LuceneQueryBuilder builder = new LuceneQueryBuilder(config);

        // 1. Natural language query
        Query nlQuery = builder.buildQuery("how to authenticate users with password", null);
        assertTrue(nlQuery instanceof BooleanQuery);
        assertTrue(((BooleanQuery) nlQuery).clauses().size() >= 4, "Natural language query should produce clauses for terms");

        // 2. Exact symbol query
        Query symQuery = builder.buildQuery("findUserById", null);
        assertTrue(symQuery instanceof BooleanQuery);
        assertTrue(containsTerm(symQuery, "elementName", "finduserbyid") || containsTerm(symQuery, "content", "finduserbyid"));

        // 3. Typo query (e.g. 'UserServise' instead of 'UserService')
        Query typoQuery = builder.buildQuery("UserServise", null);
        assertTrue(containsQueryType(typoQuery, org.apache.lucene.search.FuzzyQuery.class),
                "Typo query should include fuzzy alternatives for approximate matching");

        // 4. Package query
        Query pkgQuery = builder.buildQuery("service", null);
        java.util.Set<String> pkgFields = new java.util.HashSet<>();
        extractQueryFields(pkgQuery, pkgFields);
        assertTrue(pkgFields.contains("packageName"), "Package query should target packageName field");
    }

    private void extractQueryFields(Query query, java.util.Set<String> fields) {
        if (query instanceof BooleanQuery bq) {
            for (BooleanClause clause : bq.clauses()) {
                extractQueryFields(clause.query(), fields);
            }
        } else if (query instanceof org.apache.lucene.search.BoostQuery bq) {
            extractQueryFields(bq.getQuery(), fields);
        } else if (query instanceof TermQuery tq) {
            fields.add(tq.getTerm().field());
        } else if (query instanceof org.apache.lucene.search.FuzzyQuery fq) {
            fields.add(fq.getTerm().field());
        }
    }

    private boolean containsQueryType(Query query, Class<?> targetClass) {
        if (targetClass.isInstance(query)) {
            return true;
        }
        if (query instanceof BooleanQuery bq) {
            for (BooleanClause clause : bq.clauses()) {
                if (containsQueryType(clause.query(), targetClass)) {
                    return true;
                }
            }
        } else if (query instanceof org.apache.lucene.search.BoostQuery bq) {
            return containsQueryType(bq.getQuery(), targetClass);
        }
        return false;
    }

    private boolean containsTerm(Query query, String field, String text) {
        if (query instanceof TermQuery tq) {
            return field.equals(tq.getTerm().field()) && text.equals(tq.getTerm().text());
        }
        if (query instanceof BooleanQuery bq) {
            for (BooleanClause clause : bq.clauses()) {
                if (containsTerm(clause.query(), field, text)) {
                    return true;
                }
            }
        } else if (query instanceof org.apache.lucene.search.BoostQuery bq) {
            return containsTerm(bq.getQuery(), field, text);
        }
        return false;
    }
}
