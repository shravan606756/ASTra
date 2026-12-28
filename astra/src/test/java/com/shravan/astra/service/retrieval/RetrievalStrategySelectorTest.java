package com.shravan.astra.service.retrieval;

import com.shravan.astra.service.RetrievalService;
import com.shravan.astra.service.architecture.ArchitectureContextBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.config.EmbeddingQueueConfig;
import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.config.VectorStoreConfig;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.sparse.fusion.ReciprocalRankFusion;
import com.shravan.astra.sparse.mapper.LuceneDocumentMapper;
import com.shravan.astra.sparse.query.LuceneQueryBuilder;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentMetadata;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.util.*;
import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RetrievalStrategySelectorTest {

    @TempDir
    Path tempDir;

    private TestJdbcTemplate testJdbcTemplate;
    private TestVectorStore testVectorStore;
    private IntentRetrievalConfig config;
    private ArchitectureContextBuilder archBuilder;
    private SymbolExtractor symbolExtractor;
    private RetrievalStrategySelector selector;

    @BeforeEach
    void setUp() {
        testJdbcTemplate = new TestJdbcTemplate();
        testVectorStore = new TestVectorStore();
        config = new IntentRetrievalConfig() {
            @Override public int getFinalTopK(QueryIntent intent) { return 10; }
            @Override public int getRawTopK(QueryIntent intent) { return 20; }
            @Override public double getSimilarityThreshold() { return 0.65; }
        };
        archBuilder = new ArchitectureContextBuilder(testJdbcTemplate);
        symbolExtractor = new SymbolExtractor();
        selector = new RetrievalStrategySelector(
                testVectorStore,
                testJdbcTemplate,
                symbolExtractor,
                config,
                archBuilder,
                new ObjectMapper()
        );
    }

    @Test
    void scopedAliasMergingPreservesFrozenReferenceAndRejectsIncompatibleGeneration() throws Exception {
        Map<String, Object> baselineMeta = new LinkedHashMap<>(Map.of(
                "repositoryId", "repo", "generationId", "gen", "chunkId", "logical",
                "filePath", "src/main/java/Service.java", "type", "METHOD", "className", "Service",
                "elementName", "run", "identityKey", "run()"));
        baselineMeta.put(RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER, 0.75);
        baselineMeta.put(RetrievalConstants.METADATA_FROZEN_REF_RANK, 2);
        baselineMeta.put(RetrievalConstants.METADATA_FROZEN_HEURISTIC_SCORE, 85.0);
        baselineMeta.put(RetrievalConstants.METADATA_OWNER_CONTEXT, "Service context");
        baselineMeta.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.7);
        Document baseline = new Document("physical-baseline", "void run() {}", baselineMeta);
        Map<String, Object> incomingMeta = new LinkedHashMap<>(baselineMeta);
        incomingMeta.remove(RetrievalConstants.METADATA_OWNER_CONTEXT);
        incomingMeta.put(RetrievalConstants.METADATA_FROZEN_REF_RANK, 99);
        incomingMeta.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.99);
        incomingMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH));
        var path = com.shravan.astra.model.graph.GraphPath.of("seed", "EXPLICIT", 1, "gen",
                List.of(new com.shravan.astra.model.graph.GraphPathStep("edge",
                        com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "DIRECT", 1, 0.9,
                        "seed", "physical-graph", "Anchor.entry", "Service.run")), 0.8, 0.85);
        GraphEvidenceMerger.applyTraversalHit(incomingMeta, new com.shravan.astra.model.graph.GraphTraversalHit(
                "physical-graph", 0.8, 1, null, null, List.of(path), path.pathConfidence(), 1, "gen"));
        Document alias = new Document("physical-graph", "void run() {}", incomingMeta);
        Method merge = RetrievalStrategySelector.class.getDeclaredMethod("mergeDuplicatePreservingFrozenRef", Document.class, Document.class);
        merge.setAccessible(true);
        Document merged = (Document) merge.invoke(selector, baseline, alias);
        assertEquals("physical-baseline", merged.getId());
        assertEquals(2, merged.getMetadata().get(RetrievalConstants.METADATA_FROZEN_REF_RANK));
        assertEquals(0.75, merged.getMetadata().get(RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER));
        assertEquals("Service context", merged.getMetadata().get(RetrievalConstants.METADATA_OWNER_CONTEXT));
        assertEquals(List.of(path), GraphEvidenceMerger.extractPaths(merged.getMetadata()));
        assertEquals(1, merged.getMetadata().get(RetrievalConstants.METADATA_EDGE_TIER));
        incomingMeta.put("generationId", "different");
        Document rejected = (Document) merge.invoke(selector, baseline, alias.mutate().metadata(incomingMeta).build());
        assertEquals(0.7, rejected.getMetadata().get(RetrievalConstants.METADATA_DENSE_SCORE));
        assertTrue(GraphEvidenceMerger.extractPaths(rejected.getMetadata()).isEmpty());
        assertFalse(rejected.getMetadata().containsKey(RetrievalConstants.METADATA_RETRIEVAL_ROUTES));
        incomingMeta.remove("generationId");
        Document unscoped = (Document) merge.invoke(selector, baseline, alias.mutate().metadata(incomingMeta).build());
        assertEquals(0.7, unscoped.getMetadata().get(RetrievalConstants.METADATA_DENSE_SCORE));
        assertTrue(GraphEvidenceMerger.extractPaths(unscoped.getMetadata()).isEmpty());
        assertFalse(unscoped.getMetadata().containsKey(RetrievalConstants.METADATA_RETRIEVAL_ROUTES));
    }

    @Test
    void unscopedVectorSearchRequiresLiveRepositoryMetadataBeforeTopK() {
        selector.performVectorSearch("query", 2, null);
        SearchRequest request = testVectorStore.lastSearchRequest;
        assertEquals(2, request.getTopK());
        String sql = new org.springframework.ai.vectorstore.pgvector.PgVectorFilterExpressionConverter()
                .convertExpression(request.getFilterExpression());
        assertEquals("metadata::jsonb @@ '$.\"repositoryId\" != \"\"'::jsonpath", sql);
    }

    @Test
    @DisplayName("enrichWithParentContext executes 0 database queries when no parent chunks exist")
    void testEnrichWithParentContext_zeroQueriesWhenNoParents() throws Exception {
        Map<String, Object> meta1 = new HashMap<>();
        meta1.put("type", "CLASS");
        meta1.put("chunkId", "C1");
        meta1.put("filePath", "src/Foo.java");
        meta1.put("startLine", 1);
        meta1.put("endLine", 50);

        Map<String, Object> meta2 = new HashMap<>();
        meta2.put("type", "PACKAGE");
        meta2.put("chunkId", "PKG1");

        List<Document> docs = List.of(new Document("class Foo", meta1), new Document("package com", meta2));

        Method enrichMethod = RetrievalStrategySelector.class.getDeclaredMethod("enrichWithParentContext", List.class, String.class);
        enrichMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> result = (List<Document>) enrichMethod.invoke(selector, docs, "test-repo");

        assertEquals(2, result.size());
        assertEquals(0, testJdbcTemplate.executedQueries.size(), "Zero queries must be executed when no parent chunks are requested");
    }

    @Test
    @DisplayName("enrichWithParentContext executes exactly 1 batch query for multiple distinct parents")
    void testEnrichWithParentContext_singleBatchQueryForMultipleParents() throws Exception {
        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "METHOD");
        m1.put("parentChunkId", "P1");
        m1.put("chunkId", "M1");
        m1.put("filePath", "src/Foo.java");
        m1.put("startLine", 10);
        m1.put("endLine", 20);

        Map<String, Object> m2 = new HashMap<>();
        m2.put("type", "CONSTRUCTOR");
        m2.put("parentChunkId", "P2");
        m2.put("chunkId", "M2");
        m2.put("filePath", "src/Bar.java");
        m2.put("startLine", 5);
        m2.put("endLine", 15);

        Map<String, Object> m3 = new HashMap<>();
        m3.put("type", "FIELD");
        m3.put("parentChunkId", "P1"); // Duplicate parent
        m3.put("chunkId", "F1");
        m3.put("filePath", "src/Foo.java");
        m3.put("startLine", 2);
        m3.put("endLine", 4);

        List<Document> docs = List.of(
                new Document("method1", m1),
                new Document("constructor2", m2),
                new Document("field3", m3)
        );

        // Preload mock parent documents in the TestJdbcTemplate
        Map<String, Object> p1Meta = new HashMap<>();
        p1Meta.put("type", "CLASS");
        p1Meta.put("chunkId", "P1");
        p1Meta.put("filePath", "src/Foo.java");
        p1Meta.put("startLine", 1);
        p1Meta.put("endLine", 100);

        Map<String, Object> p2Meta = new HashMap<>();
        p2Meta.put("type", "CLASS");
        p2Meta.put("chunkId", "P2");
        p2Meta.put("filePath", "src/Bar.java");
        p2Meta.put("startLine", 1);
        p2Meta.put("endLine", 80);

        testJdbcTemplate.parentResponses.put("P1", new Document("class Foo summary", p1Meta));
        testJdbcTemplate.parentResponses.put("P2", new Document("class Bar summary", p2Meta));

        Method enrichMethod = RetrievalStrategySelector.class.getDeclaredMethod("enrichWithParentContext", List.class, String.class);
        enrichMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> result = (List<Document>) enrichMethod.invoke(selector, docs, "test-repo");

        assertEquals(1, testJdbcTemplate.executedQueries.size(), "Exactly 1 database query must be executed for batch enrichment");

        String executedSql = testJdbcTemplate.executedQueries.get(0);
        assertTrue(executedSql.contains("metadata->>'chunkId' = ANY (?)"), "SQL must use array ANY comparison: " + executedSql);
        assertTrue(executedSql.contains("metadata->>'repositoryId' = ?"), "SQL must enforce repository isolation: " + executedSql);

        Object[] args = testJdbcTemplate.executedArgs.get(0);
        assertEquals(3, args.length);
        assertTrue(args[0] instanceof String[]);
        String[] idArray = (String[]) args[0];
        assertEquals(2, idArray.length);
        assertEquals("P1", idArray[0]);
        assertEquals("P2", idArray[1]);
        assertArrayEquals(idArray, (String[]) args[1]);
        assertEquals("test-repo", args[2]);

        // Parents are prepended before the 3 member documents
        assertEquals(5, result.size());
        assertEquals("P1", result.get(0).getMetadata().get("chunkId"));
        assertEquals("P2", result.get(1).getMetadata().get("chunkId"));
        assertEquals("M1", result.get(2).getMetadata().get("chunkId"));
        assertEquals("M2", result.get(3).getMetadata().get("chunkId"));
        assertEquals("F1", result.get(4).getMetadata().get("chunkId"));
    }

    @Test
    void enrichesMemberWithRefragmentedClassSummary() throws Exception {
        Document member = new Document("member", Map.of("type", "METHOD", "chunkId", "M1", "parentChunkId", "P1"));
        for (int i = 0; i < 2; i++) {
            String chunkId = "P1#refrag" + i;
            testJdbcTemplate.parentResponses.put(chunkId, new Document("uuid-" + i, "summary " + i,
                    Map.of("type", "CLASS", "chunkId", chunkId, "parent_chunk_id", "P1")));
        }
        Method enrich = RetrievalStrategySelector.class.getDeclaredMethod("enrichWithParentContext", List.class, String.class);
        enrich.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Document> result = (List<Document>) enrich.invoke(selector, List.of(member), "test-repo");
        assertEquals(3, result.size());
        assertEquals(Set.of("uuid-0", "uuid-1"), result.subList(0, 2).stream()
                .map(Document::getId).collect(java.util.stream.Collectors.toSet()));
        assertTrue(testJdbcTemplate.executedQueries.get(0).contains("metadata->>'parent_chunk_id' = ANY (?)"));
    }

    @Test
    @DisplayName("enrichWithParentContext handles unscoped repository without syntax errors")
    void testEnrichWithParentContext_unscopedRepository() throws Exception {
        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "METHOD");
        m1.put("parentChunkId", "P1");

        List<Document> docs = List.of(new Document("method", m1));

        Method enrichMethod = RetrievalStrategySelector.class.getDeclaredMethod("enrichWithParentContext", List.class, String.class);
        enrichMethod.setAccessible(true);

        enrichMethod.invoke(selector, docs, null);

        assertEquals(1, testJdbcTemplate.executedQueries.size());
        String sql = testJdbcTemplate.executedQueries.get(0);
        assertTrue(sql.contains("metadata->>'chunkId' = ANY (?)"));
        assertFalse(sql.contains("metadata->>'repositoryId' = ?"), "Unscoped query must omit repository filter");
        assertEquals(2, testJdbcTemplate.executedArgs.get(0).length);
        assertTrue(testJdbcTemplate.executedArgs.get(0)[0] instanceof String[]);
        assertEquals("P1", ((String[]) testJdbcTemplate.executedArgs.get(0)[0])[0]);
    }

    @Test
    @DisplayName("enrichWithParentContext executes 0 queries when parent is already present in documents")
    void testEnrichWithParentContext_parentAlreadyInDocuments_executesZeroQueries() throws Exception {
        Map<String, Object> p1Meta = new HashMap<>();
        p1Meta.put("type", "CLASS");
        p1Meta.put("chunkId", "P1");
        p1Meta.put("repositoryId", "repo1");
        p1Meta.put("filePath", "src/Foo.java");
        p1Meta.put("startLine", 1);
        p1Meta.put("endLine", 100);

        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "METHOD");
        m1.put("chunkId", "M1");
        m1.put("parentChunkId", "P1");
        m1.put("repositoryId", "repo1");
        m1.put("filePath", "src/Foo.java");
        m1.put("startLine", 10);
        m1.put("endLine", 20);

        Document parentDoc = new Document("class Foo", p1Meta);
        Document memberDoc = new Document("method foo", m1);

        Method enrichMethod = RetrievalStrategySelector.class.getDeclaredMethod("enrichWithParentContext", List.class, String.class);
        enrichMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> result = (List<Document>) enrichMethod.invoke(selector, List.of(parentDoc, memberDoc), "repo1");

        // Parent should not be fetched from DB and executedQueries must be empty (0 queries)
        assertEquals(0, testJdbcTemplate.executedQueries.size(), "Zero queries must be executed when parent is already in documents");
        assertEquals(2, result.size());
        assertEquals("P1", result.get(0).getMetadata().get("chunkId"));
        assertEquals("M1", result.get(1).getMetadata().get("chunkId"));
    }

    @Test
    @DisplayName("parseMetadataJson reuses ObjectMapper and handles null, blank, and malformed inputs gracefully")
    void testParseMetadataJson() throws Exception {
        Method parseMethod = RetrievalStrategySelector.class.getDeclaredMethod("parseMetadataJson", String.class);
        parseMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        Map<String, Object> valid = (Map<String, Object>) parseMethod.invoke(selector, "{\"type\":\"METHOD\",\"rank\":5}");
        assertNotNull(valid);
        assertEquals("METHOD", valid.get("type"));
        assertEquals(5, valid.get("rank"));

        @SuppressWarnings("unchecked")
        Map<String, Object> nullResult = (Map<String, Object>) parseMethod.invoke(selector, (String) null);
        assertNotNull(nullResult);
        assertTrue(nullResult.isEmpty());

        @SuppressWarnings("unchecked")
        Map<String, Object> blankResult = (Map<String, Object>) parseMethod.invoke(selector, "   ");
        assertNotNull(blankResult);
        assertTrue(blankResult.isEmpty());

        @SuppressWarnings("unchecked")
        Map<String, Object> malformedResult = (Map<String, Object>) parseMethod.invoke(selector, "{\"invalid\": json...");
        assertNotNull(malformedResult);
        assertTrue(malformedResult.isEmpty());
    }

    @Test
    @DisplayName("Constructor backward compatibility without ObjectMapper")
    void testConstructorBackwardCompatibility() {
        RetrievalStrategySelector backwardCompatible = new RetrievalStrategySelector(
                testVectorStore,
                testJdbcTemplate,
                symbolExtractor,
                config,
                archBuilder
        );
        assertNotNull(backwardCompatible);
    }

    @Test
    @DisplayName("SQL metadata queries project id, content, and metadata to preserve stored UUIDs")
    void testSqlQueriesPreserveStoredIdProjection() throws Exception {
        Method lookupMethod = RetrievalStrategySelector.class.getDeclaredMethod("lookupMethodBySymbol", String.class, String.class);
        lookupMethod.setAccessible(true);
        lookupMethod.invoke(selector, "testMethod", "test-repo");

        assertFalse(testJdbcTemplate.executedQueries.isEmpty());
        String sql = testJdbcTemplate.executedQueries.get(0);
        assertTrue(sql.startsWith("SELECT id, content, metadata FROM " + selector.getTargetTableName()), "SQL must project id to preserve storage UUID: " + sql);
    }

    @Test
    @DisplayName("SQL metadata queries honor configured non-default schema and table name")
    void testSqlQueriesHonorConfiguredSchemaAndTableName() throws Exception {
        VectorStoreConfig customConfig = new VectorStoreConfig("custom_schema", "custom_vectors");
        RetrievalStrategySelector customSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, null, null, null, customConfig, null);

        assertEquals("custom_schema.custom_vectors", customSelector.getTargetTableName());

        Method lookupMethod = RetrievalStrategySelector.class.getDeclaredMethod("lookupClassBySymbol", String.class, String.class);
        lookupMethod.setAccessible(true);
        lookupMethod.invoke(customSelector, "MyClass", "custom-repo");

        assertFalse(testJdbcTemplate.executedQueries.isEmpty());
        String sql = testJdbcTemplate.executedQueries.get(testJdbcTemplate.executedQueries.size() - 1);
        assertTrue(sql.startsWith("SELECT id, content, metadata FROM custom_schema.custom_vectors"),
                "SQL must use custom schema and table: " + sql);
    }

    @Test
    @DisplayName("Degraded retrieval is reported when sparse index generation is unavailable")
    void testDegradedRetrievalSparseUnavailable() {
        // testVectorStore returns a dense candidate, but sparse store has no index for unindexed-repo
        testVectorStore.defaultSearchResults = List.of(new Document("doc-dense-1", "void doWork() {}", Map.of("repositoryId", "unindexed-repo")));

        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setIndexDir(tempDir.resolve("sparse-store").toString());
        LuceneGenerationStore realLucene = new LuceneGenerationStore(retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        RetrievalStrategySelector degradedSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, realLucene, null, retConfig, null, null);

        List<Document> results = degradedSelector.retrieve("doWork", QueryIntent.METHOD, "unindexed-repo", RetrievalStrategy.HYBRID);

        assertFalse(results.isEmpty());
        Document returned = results.get(0);
        assertEquals(RetrievalConstants.STATUS_DEGRADED_SPARSE_UNAVAILABLE,
                returned.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS));
        assertNotNull(returned.getMetadata().get(RetrievalConstants.METADATA_DEGRADED_REASON));

        realLucene.close();
    }

    @Test
    @DisplayName("Degraded retrieval is reported when dense branch fails")
    void testDegradedRetrievalDenseFailed() throws Exception {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setIndexDir(tempDir.resolve("sparse-store-dense-fail").toString());
        LuceneGenerationStore realLucene = new LuceneGenerationStore(retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        String repoId = "sparse-only-repo";
        var session = realLucene.stageGeneration(repoId);
        session.writeDocuments(List.of(new Document("sparse-doc-1", "void doWork() {}", Map.of("repositoryId", repoId, "elementName", "doWork"))));
        realLucene.publishGeneration(session);

        VectorStore failingVectorStore = mock(VectorStore.class);
        when(failingVectorStore.similaritySearch(any(SearchRequest.class))).thenThrow(new RuntimeException("PGVector database connection timeout"));

        RetrievalStrategySelector degradedSelector = new RetrievalStrategySelector(
                failingVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, realLucene, null, retConfig, null, null);

        List<Document> results = degradedSelector.retrieve("doWork", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID);

        assertFalse(results.isEmpty());
        Document returned = results.get(0);
        assertEquals(RetrievalConstants.STATUS_DEGRADED_DENSE_FAILED,
                returned.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS));
        assertNotNull(returned.getMetadata().get(RetrievalConstants.METADATA_DEGRADED_REASON));

        realLucene.close();
    }

    @Test
    @DisplayName("Ready sparse search with zero hits alongside dense hits reports STATUS_COHERENT with fusion route and rank provenance")
    void testReadySparseSearchWithZeroHitsProducesCoherentFusionProvenance() throws Exception {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setIndexDir(tempDir.resolve("sparse-zero-hits").toString());
        LuceneGenerationStore realLucene = new LuceneGenerationStore(retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        String repoId = "ready-repo";
        var session = realLucene.stageGeneration(repoId);
        // Index a document about something completely different so "doWork" returns 0 hits in sparse search
        session.writeDocuments(List.of(new Document("sparse-other", "void unrelatedMethod() {}", Map.of(
                "repositoryId", repoId, "elementName", "unrelatedMethod"))));
        realLucene.publishGeneration(session);

        VectorStore mockVs = mock(VectorStore.class);
        Document denseDoc = new Document("dense-1", "void doWork() {}", Map.of(
                "repositoryId", repoId, "elementName", "doWork", "type", "METHOD"));
        when(mockVs.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(denseDoc));

        ReciprocalRankFusion realRrf = new ReciprocalRankFusion(retConfig);
        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                mockVs, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, realLucene, realRrf, retConfig, null, null);

        List<Document> results = selector.retrieve("doWork", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID);

        assertFalse(results.isEmpty(), "Should return fused dense results");
        Document resDoc = results.get(0);
        assertEquals(RetrievalConstants.STATUS_COHERENT,
                resDoc.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS),
                "Successful search with zero sparse hits must remain STATUS_COHERENT rather than degraded");
        assertEquals(RetrievalConstants.PROVENANCE_DENSE_ONLY,
                resDoc.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE),
                "Fusion provenance must be recorded as DENSE_ONLY");
        assertNotNull(resDoc.getMetadata().get(RetrievalConstants.METADATA_RRF_SCORE),
                "RRF score must be present");
        assertEquals(1, resDoc.getMetadata().get(RetrievalConstants.METADATA_DENSE_RANK),
                "Dense rank provenance must be recorded");

        realLucene.close();
    }

    @Test
    @DisplayName("Stale revision candidates from previous generations are filtered out during retrieval")
    void testStaleRevisionFiltering() throws Exception {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setIndexDir(tempDir.resolve("sparse-store-stale").toString());
        LuceneGenerationStore realLucene = new LuceneGenerationStore(retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        String repoId = "stale-filter-repo";
        var session = realLucene.stageGeneration(repoId);
        String activeGenId = session.getGenerationName();
        session.writeDocuments(List.of(new Document("doc-fresh", "void fresh() {}", Map.of("repositoryId", repoId, "generationId", activeGenId))));
        realLucene.publishGeneration(session);

        // Vector store returns one fresh document and one stale document from an older generation
        testVectorStore.defaultSearchResults = List.of(
                new Document("doc-fresh", "void fresh() {}", Map.of("repositoryId", repoId, "generationId", activeGenId)),
                new Document("doc-stale", "void old() {}", Map.of("repositoryId", repoId, "generationId", "gen_old_12345"))
        );

        RetrievalStrategySelector filteringSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, realLucene, null, retConfig, null, null);

        List<Document> candidates = filteringSelector.fetchCandidates("fresh", 10, repoId, RetrievalStrategy.DENSE, QueryIntent.METHOD);

        assertEquals(1, candidates.size());
        assertEquals("doc-fresh", candidates.get(0).getId());

        realLucene.close();
    }

    @Test
    @DisplayName("Dense retrieval returns pre-existing vectors overwritten by a failed reindex with unpublished staging generation")
    void testFailedReindexOverwrittenVectorsReturnedInDenseRetrieval() throws Exception {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setIndexDir(tempDir.resolve("sparse-store-failed-reindex").toString());
        LuceneGenerationStore realLucene = new LuceneGenerationStore(retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        String repoId = "failed-reindex-repo";

        // Step 1: Active generation 1 is published
        long now = System.currentTimeMillis();
        var session1 = realLucene.stageGeneration(repoId);
        String activeGenId = session1.getGenerationName();
        session1.writeDocuments(List.of(new Document("doc-active", "void active() {}", Map.of("repositoryId", repoId, "generationId", activeGenId))));
        realLucene.publishGeneration(session1);

        // Step 2: A reindex starts, creating staging generation 2 with newer timestamp
        var session2 = realLucene.stageGeneration(repoId);
        String stagingGenId = session2.getGenerationName();
        // The reindex overwrites existing vector doc-overwritten with stagingGenId, but the reindex fails mid-way
        realLucene.discardGeneration(session2);

        // Verify active generation in Lucene store is still activeGenId, NOT stagingGenId
        assertEquals(Optional.of(activeGenId), realLucene.getCurrentGeneration(repoId));
        assertFalse(realLucene.isPublishedGeneration(repoId, stagingGenId));

        // Step 3: Vector store returns:
        // - doc-overwritten: existed before, overwritten with unpublished staging generation ID
        // - doc-active: tagged with the current active generation
        // - doc-ancient: tagged with an old superseded generation
        String ancientGenId = "gen_" + (now - 100_000L) + "_ancientuuid";
        testVectorStore.defaultSearchResults = List.of(
                new Document("doc-overwritten", "void overwritten() {}", Map.of("repositoryId", repoId, "generationId", stagingGenId)),
                new Document("doc-active", "void active() {}", Map.of("repositoryId", repoId, "generationId", activeGenId)),
                new Document("doc-ancient", "void ancient() {}", Map.of("repositoryId", repoId, "generationId", ancientGenId))
        );

        RetrievalStrategySelector filteringSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, realLucene, null, retConfig, null, null);

        // Step 4: Perform dense retrieval
        List<Document> candidates = filteringSelector.fetchCandidates("query", 10, repoId, RetrievalStrategy.DENSE, QueryIntent.METHOD);

        // Step 5: Assert that dense retrieval still returns doc-overwritten and doc-active, but filters out doc-ancient
        List<String> returnedIds = candidates.stream().map(Document::getId).toList();
        assertTrue(returnedIds.contains("doc-overwritten"), "Dense retrieval must NOT filter out vectors tagged with unpublished staging generation");
        assertTrue(returnedIds.contains("doc-active"), "Dense retrieval must return vectors tagged with active generation");
        assertFalse(returnedIds.contains("doc-ancient"), "Dense retrieval must filter out candidates from strictly older generations");
        assertEquals(2, candidates.size());

        realLucene.close();
    }

    @Test
    @DisplayName("Hybrid fusion filters stale revisions before RRF so stale candidates do not take slots or shorten final list")
    void testHybridFusionFiltersStaleRevisionsBeforeRrfAndDoesNotComeUpShort() throws Exception {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setIndexDir(tempDir.resolve("sparse-store-hybrid-stale").toString());
        LuceneGenerationStore realLucene = new LuceneGenerationStore(retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        String repoId = "hybrid-stale-repo";
        var session = realLucene.stageGeneration(repoId);
        String activeGenId = session.getGenerationName();
        session.writeDocuments(List.of(
                new Document("doc-fresh-sparse", "void freshSparse() {}", Map.of("repositoryId", repoId, "generationId", activeGenId))
        ));
        realLucene.publishGeneration(session);

        String oldGenId = "gen_old_1000";

        // Dense returns 1 stale doc and 1 fresh doc
        testVectorStore.defaultSearchResults = List.of(
                new Document("doc-stale-dense", "void staleDense() {}", Map.of("repositoryId", repoId, "generationId", oldGenId)),
                new Document("doc-fresh-dense", "void freshDense() {}", Map.of("repositoryId", repoId, "generationId", activeGenId))
        );

        RetrievalStrategySelector filteringSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, realLucene, new ReciprocalRankFusion(retConfig), retConfig, null, null);

        // Request rawTopK = 2
        List<Document> candidates = filteringSelector.fetchCandidates("fresh", 2, repoId, RetrievalStrategy.HYBRID, QueryIntent.METHOD);

        // Assert final list has 2 candidates and does NOT come up short with 1
        assertEquals(2, candidates.size(), "Final fused list must contain full rawTopK=2 valid candidates");
        assertTrue(candidates.stream().noneMatch(d -> oldGenId.equals(d.getMetadata().get("generationId"))),
                "No stale generation candidates should be present in final fused list");
        assertTrue(candidates.stream().allMatch(d -> activeGenId.equals(d.getMetadata().get("generationId"))),
                "All candidates in final fused list must belong to the active generation");

        realLucene.close();
    }

    @Test
    @DisplayName("Hybrid retrieval switches to degraded sparse-only when all dense candidates are stale")
    void testHybridRetrievalDegradesToSparseWhenAllDenseCandidatesStale() throws Exception {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setIndexDir(tempDir.resolve("sparse-store-hybrid-degraded").toString());
        LuceneGenerationStore realLucene = new LuceneGenerationStore(retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        String repoId = "hybrid-degraded-repo";
        var session = realLucene.stageGeneration(repoId);
        String activeGenId = session.getGenerationName();
        session.writeDocuments(List.of(
                new Document("doc-fresh-sparse", "void searchMethod() {}", Map.of("repositoryId", repoId, "generationId", activeGenId))
        ));
        realLucene.publishGeneration(session);

        String oldGenId = "gen_old_999";

        // Dense returns ONLY stale docs
        testVectorStore.defaultSearchResults = List.of(
                new Document("doc-stale-dense", "void searchMethod() {}", Map.of("repositoryId", repoId, "generationId", oldGenId))
        );

        RetrievalStrategySelector filteringSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, realLucene, new ReciprocalRankFusion(retConfig), retConfig, null, null);

        List<Document> candidates = filteringSelector.fetchCandidates("searchMethod", 2, repoId, RetrievalStrategy.HYBRID, QueryIntent.METHOD);

        assertEquals(1, candidates.size());
        assertEquals("doc-fresh-sparse", candidates.get(0).getId());
        assertEquals(RetrievalConstants.STATUS_DEGRADED_DENSE_FAILED,
                candidates.get(0).getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS),
                "Should report degraded sparse-only retrieval when all dense candidates are stale");

        realLucene.close();
    }

    @Test
    @DisplayName("Deduplication keeps distinct package summaries separate")
    void testDeduplicateSeparatesDistinctPackageSummaries() throws Exception {
        Map<String, Object> meta1 = new HashMap<>();
        meta1.put("type", "PACKAGE");
        meta1.put("packageName", "com.example.service");
        meta1.put("elementName", "com.example.service");
        Document doc1 = new Document("pkg-uuid-1", "package com.example.service", meta1);

        Map<String, Object> meta2 = new HashMap<>();
        meta2.put("type", "PACKAGE");
        meta2.put("packageName", "com.example.controller");
        meta2.put("elementName", "com.example.controller");
        Document doc2 = new Document("pkg-uuid-2", "package com.example.controller", meta2);

        Method deduplicateMethod = RetrievalStrategySelector.class.getDeclaredMethod("deduplicate", List.class);
        deduplicateMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> deduplicated = (List<Document>) deduplicateMethod.invoke(selector, List.of(doc1, doc2));

        assertEquals(2, deduplicated.size(), "Distinct package summaries must not be conflated");
        assertEquals("pkg-uuid-1", deduplicated.get(0).getId());
        assertEquals("pkg-uuid-2", deduplicated.get(1).getId());
    }

    @Test
    @DisplayName("Deduplication keeps distinct equal-span method fragments separate")
    void testDeduplicateSeparatesDistinctEqualSpanFragments() throws Exception {
        Map<String, Object> meta1 = new HashMap<>();
        meta1.put("type", "METHOD_FRAGMENT");
        meta1.put("chunkId", "com.example.Service::METHOD_FRAGMENT::process(String)#fragment0");
        meta1.put("logicalId", "com.example.Service::METHOD::process(String)#fragment0");
        meta1.put("filePath", "src/main/java/com/example/Service.java");
        meta1.put("startLine", 50);
        meta1.put("endLine", 75);
        meta1.put("fragmentIndex", 0);
        Document frag1 = new Document("uuid-frag-1", "frag 1", meta1);

        Map<String, Object> meta2 = new HashMap<>();
        meta2.put("type", "METHOD_FRAGMENT");
        meta2.put("chunkId", "com.example.Service::METHOD_FRAGMENT::process(int)#fragment0");
        meta2.put("logicalId", "com.example.Service::METHOD::process(int)#fragment0");
        meta2.put("filePath", "src/main/java/com/example/Service.java");
        meta2.put("startLine", 50);
        meta2.put("endLine", 75);
        meta2.put("fragmentIndex", 0);
        Document frag2 = new Document("uuid-frag-2", "frag 2", meta2);

        Method deduplicateMethod = RetrievalStrategySelector.class.getDeclaredMethod("deduplicate", List.class);
        deduplicateMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> deduplicated = (List<Document>) deduplicateMethod.invoke(selector, List.of(frag1, frag2));

        assertEquals(2, deduplicated.size(), "Equal-span fragments of distinct overloads must not be collapsed");
    }

    @Test
    @DisplayName("Deduplication preserves fused RRF score and unions routes when merging with duplicate")
    void testDeduplicatePreservesFusedRrfScoreWhenMergingDuplicates() throws Exception {
        Map<String, Object> fusedMeta = new HashMap<>();
        fusedMeta.put("type", "METHOD");
        fusedMeta.put("chunkId", "com.example.Service::METHOD::execute");
        fusedMeta.put("filePath", "src/main/java/com/example/Service.java");
        fusedMeta.put("startLine", 10);
        fusedMeta.put("endLine", 25);
        fusedMeta.put(RetrievalConstants.METADATA_RRF_SCORE, 0.0325);
        fusedMeta.put("rrf_score", 0.0325);
        fusedMeta.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.88);
        fusedMeta.put("sparse_score", 4.5);
        fusedMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of("vector", "sparse"));
        Document fusedDoc = new Document("uuid-123", "fused content", fusedMeta).mutate().score(0.0325).build();

        // Exact SQL lookup candidate for the same method
        Map<String, Object> sqlMeta = new HashMap<>();
        sqlMeta.put("type", "METHOD");
        sqlMeta.put("chunkId", "com.example.Service::METHOD::execute");
        sqlMeta.put("filePath", "src/main/java/com/example/Service.java");
        sqlMeta.put("startLine", 10);
        sqlMeta.put("endLine", 25);
        sqlMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_METADATA));
        Document sqlDoc = new Document("uuid-123", "fused content", sqlMeta);

        Method deduplicateMethod = RetrievalStrategySelector.class.getDeclaredMethod("deduplicate", List.class);
        deduplicateMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> deduplicated = (List<Document>) deduplicateMethod.invoke(selector, List.of(fusedDoc, sqlDoc));

        assertEquals(1, deduplicated.size());
        Document survivor = deduplicated.get(0);
        assertEquals(0.0325, (Double) survivor.getMetadata().get(RetrievalConstants.METADATA_RRF_SCORE), 1e-6,
                "Fused RRF score must be preserved after merging with SQL candidate");
        assertEquals(0.0325, survivor.getScore(), 1e-6, "Survivor document score must retain fused RRF score");
        assertEquals(0.88, (Double) survivor.getMetadata().get(RetrievalConstants.METADATA_DENSE_SCORE), 1e-6);
        assertEquals(4.5, (Double) survivor.getMetadata().get("sparse_score"), 1e-6);

        @SuppressWarnings("unchecked")
        Set<String> routes = (Set<String>) survivor.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        assertNotNull(routes);
        assertTrue(routes.contains("vector"));
        assertTrue(routes.contains("sparse"));
        assertTrue(routes.contains(RetrievalConstants.ROUTE_METADATA));
    }

    @Test
    @DisplayName("Concurrent retrieval for METHOD intent preserves metadata-first result ordering")
    void testConcurrentRetrievalForMethodPreservesOrder() {
        Map<String, Object> metaExact = new HashMap<>();
        metaExact.put("type", "METHOD");
        metaExact.put("chunkId", "M_EXACT");
        metaExact.put("filePath", "src/Task.java");
        metaExact.put("startLine", 10);
        metaExact.put("endLine", 30);
        Document exactDoc = new Document("executeTask source", metaExact);

        Map<String, Object> metaVector = new HashMap<>();
        metaVector.put("type", "METHOD");
        metaVector.put("chunkId", "M_VECTOR");
        metaVector.put("filePath", "src/Other.java");
        metaVector.put("startLine", 50);
        metaVector.put("endLine", 70);
        Document vectorDoc = new Document("other vector source", metaVector);

        testJdbcTemplate.defaultMethodResponse = List.of(exactDoc);
        testVectorStore.defaultSearchResults = List.of(vectorDoc);

        List<Document> docs = selector.retrieve("executeTask()", QueryIntent.METHOD, "test-repo");

        assertNotNull(docs);
        assertEquals(2, docs.size());
        assertEquals("M_EXACT", docs.get(0).getMetadata().get("chunkId"), "Exact metadata match must appear before vector match");
        assertEquals("M_VECTOR", docs.get(1).getMetadata().get("chunkId"));
    }

    @Test
    @DisplayName("Concurrent retrieval for CLASS intent preserves class, package, and vector ordering")
    void testConcurrentRetrievalForClassPreservesOrder() {
        Map<String, Object> metaClass = new HashMap<>();
        metaClass.put("type", "CLASS");
        metaClass.put("chunkId", "C_EXACT");
        metaClass.put("className", "ParserService");
        metaClass.put("packageName", "com.example");
        metaClass.put("filePath", "src/ParserService.java");
        metaClass.put("startLine", 1);
        metaClass.put("endLine", 100);
        Document classDoc = new Document("class ParserService", metaClass);

        Map<String, Object> metaPackage = new HashMap<>();
        metaPackage.put("type", "PACKAGE");
        metaPackage.put("chunkId", "P_EXACT");
        metaPackage.put("packageName", "com.example");
        metaPackage.put("filePath", "src/package-info.java");
        metaPackage.put("startLine", 1);
        metaPackage.put("endLine", 20);
        Document packageDoc = new Document("package com.example", metaPackage);

        Map<String, Object> metaVector = new HashMap<>();
        metaVector.put("type", "CLASS");
        metaVector.put("chunkId", "C_VECTOR");
        metaVector.put("filePath", "src/OtherService.java");
        metaVector.put("startLine", 1);
        metaVector.put("endLine", 80);
        Document vectorDoc = new Document("other vector service", metaVector);

        testJdbcTemplate.defaultClassResponse = List.of(classDoc);
        testJdbcTemplate.defaultPackageResponse = List.of(packageDoc);
        testVectorStore.defaultSearchResults = List.of(vectorDoc);

        List<Document> docs = selector.retrieve("ParserService", QueryIntent.CLASS, "test-repo");

        assertNotNull(docs);
        assertEquals(3, docs.size());
        assertEquals("C_EXACT", docs.get(0).getMetadata().get("chunkId"), "Exact class match must appear first");
        assertEquals("P_EXACT", docs.get(1).getMetadata().get("chunkId"), "Package match must appear second");
        assertEquals("C_VECTOR", docs.get(2).getMetadata().get("chunkId"), "Vector match must appear third");
    }

    @Test
    @DisplayName("CLASS intent retrieval with MethodFragmenter.java query looks up class symbol and not 'java'")
    void testClassRetrievalWithMethodFragmenterJavaQuery() {
        Map<String, Object> metaClass = new HashMap<>();
        metaClass.put("type", "CLASS");
        metaClass.put("chunkId", "C_METHOD_FRAGMENTER");
        metaClass.put("className", "MethodFragmenter");
        metaClass.put("packageName", "com.shravan");
        metaClass.put("filePath", "src/MethodFragmenter.java");
        metaClass.put("startLine", 1);
        metaClass.put("endLine", 100);
        Document classDoc = new Document("class MethodFragmenter", metaClass);

        testJdbcTemplate.defaultClassResponse = List.of(classDoc);

        List<Document> docs = selector.retrieve("MethodFragmenter.java", QueryIntent.CLASS, "test-repo");

        assertNotNull(docs);
        assertFalse(docs.isEmpty(), "Must retrieve documents for class MethodFragmenter");
        assertEquals("C_METHOD_FRAGMENTER", docs.get(0).getMetadata().get("chunkId"));

        // Verify the exact symbol passed to the SQL lookup
        boolean searchedForMethodFragmenter = testJdbcTemplate.executedArgs.stream()
                .anyMatch(args -> Arrays.asList(args).contains("MethodFragmenter"));
        boolean searchedForJava = testJdbcTemplate.executedArgs.stream()
                .anyMatch(args -> Arrays.asList(args).contains("java"));

        assertTrue(searchedForMethodFragmenter, "Class lookup must query for 'MethodFragmenter'");
        assertFalse(searchedForJava, "Class lookup must NOT query for 'java'");
    }

    @Test
    @DisplayName("Strategy selection routes to DENSE, SPARSE, or HYBRID candidate retrieval")
    void testStrategySelection_Dense_Sparse_Hybrid() {
        Document vectorDoc = new Document("v1", "vector content", Map.of("chunkId", "V1", "filePath", "src/V1.java", "type", "CLASS"));
        Document sparseDoc = new Document("s1", "sparse content", Map.of("chunkId", "S1", "filePath", "src/S1.java", "type", "CLASS"));

        TestVectorStore vs = new TestVectorStore();
        vs.defaultSearchResults = List.of(vectorDoc);

        RetrievalConfig rConfig = new RetrievalConfig();
        TestLuceneStore ls = new TestLuceneStore(rConfig);
        ls.defaultSearchResults = List.of(sparseDoc);

        RetrievalStrategySelector stratSelector = new RetrievalStrategySelector(
                vs, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, ls, new ReciprocalRankFusion(rConfig), rConfig
        );

        // 1. DENSE strategy
        List<Document> denseResults = stratSelector.retrieve("query", QueryIntent.UNKNOWN, "repo-1", RetrievalStrategy.DENSE);
        assertEquals(1, vs.callCount);
        assertEquals(0, ls.callCount);
        assertEquals(1, denseResults.size());
        assertEquals("V1", denseResults.get(0).getMetadata().get("chunkId"));

        // 2. SPARSE strategy
        vs.callCount = 0;
        ls.callCount = 0;
        List<Document> sparseResults = stratSelector.retrieve("query", QueryIntent.UNKNOWN, "repo-1", RetrievalStrategy.SPARSE);
        assertEquals(0, vs.callCount);
        assertEquals(1, ls.callCount);
        assertEquals(1, sparseResults.size());
        assertEquals("S1", sparseResults.get(0).getMetadata().get("chunkId"));

        // 3. HYBRID strategy
        vs.callCount = 0;
        ls.callCount = 0;
        List<Document> hybridResults = stratSelector.retrieve("query", QueryIntent.UNKNOWN, "repo-1", RetrievalStrategy.HYBRID);
        assertEquals(1, vs.callCount);
        assertEquals(1, ls.callCount);
        assertEquals(2, hybridResults.size());
    }

    @Test
    @DisplayName("Package intent retrieval executes strategy-selected candidates (DENSE, SPARSE, HYBRID) and combines with structural elements")
    void testPackageIntent_Dense_Sparse_Hybrid_routesStrategyAndCombinesStructural() {
        Document vectorDoc = new Document("v1", "vector content", Map.of("chunkId", "V_PKG", "filePath", "src/V1.java", "type", "CLASS"));
        Document sparseDoc = new Document("s1", "sparse content", Map.of("chunkId", "S_PKG", "filePath", "src/S1.java", "type", "CLASS"));
        Document fieldDoc = new Document("f1", "field content", Map.of("chunkId", "F1", "filePath", "src/F1.java", "type", "FIELD"));

        TestVectorStore vs = new TestVectorStore();
        RetrievalConfig rConfig = new RetrievalConfig();
        TestLuceneStore ls = new TestLuceneStore(rConfig);

        Document pkgDoc = new Document("pkg", "package summary", Map.of("chunkId", "P1", "filePath", "package-info.java", "type", "PACKAGE"));
        TestJdbcTemplate jdbc = new TestJdbcTemplate();
        jdbc.defaultPackageResponse = List.of(pkgDoc);

        RetrievalStrategySelector stratSelector = new RetrievalStrategySelector(
                vs, jdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, ls, new ReciprocalRankFusion(rConfig), rConfig
        );

        // 1. DENSE strategy with PACKAGE intent
        vs.defaultSearchResults = List.of(vectorDoc, fieldDoc);
        List<Document> denseResults = stratSelector.retrieve("user auth package", QueryIntent.PACKAGE, "repo-1", RetrievalStrategy.DENSE);
        assertEquals(1, vs.callCount, "Vector store must be called in DENSE mode for PACKAGE intent");
        assertEquals(0, ls.callCount, "Lucene store must not be called in DENSE mode");
        assertTrue(denseResults.stream().anyMatch(d -> "P1".equals(d.getMetadata().get("chunkId"))), "Structural PACKAGE chunk must be included");
        assertTrue(denseResults.stream().anyMatch(d -> "V_PKG".equals(d.getMetadata().get("chunkId"))), "Dense candidate must be included");
        assertFalse(denseResults.stream().anyMatch(d -> "F1".equals(d.getMetadata().get("chunkId"))), "FIELD candidate must be excluded from PACKAGE intent");

        // 2. SPARSE strategy with PACKAGE intent
        vs.callCount = 0;
        ls.callCount = 0;
        ls.defaultSearchResults = List.of(sparseDoc);
        List<Document> sparseResults = stratSelector.retrieve("user auth package", QueryIntent.PACKAGE, "repo-1", RetrievalStrategy.SPARSE);
        assertEquals(0, vs.callCount, "Vector store must not be called in SPARSE mode");
        assertEquals(1, ls.callCount, "Lucene store must be called in SPARSE mode for PACKAGE intent");
        assertTrue(sparseResults.stream().anyMatch(d -> "P1".equals(d.getMetadata().get("chunkId"))));
        assertTrue(sparseResults.stream().anyMatch(d -> "S_PKG".equals(d.getMetadata().get("chunkId"))));

        // 3. HYBRID strategy with PACKAGE intent
        vs.callCount = 0;
        ls.callCount = 0;
        vs.defaultSearchResults = List.of(vectorDoc);
        ls.defaultSearchResults = List.of(sparseDoc);
        List<Document> hybridResults = stratSelector.retrieve("user auth package", QueryIntent.PACKAGE, "repo-1", RetrievalStrategy.HYBRID);
        assertEquals(1, vs.callCount, "Vector store must be called in HYBRID mode");
        assertEquals(1, ls.callCount, "Lucene store must be called in HYBRID mode");
        assertTrue(hybridResults.stream().anyMatch(d -> "P1".equals(d.getMetadata().get("chunkId"))));
        assertTrue(hybridResults.stream().anyMatch(d -> "V_PKG".equals(d.getMetadata().get("chunkId"))));
        assertTrue(hybridResults.stream().anyMatch(d -> "S_PKG".equals(d.getMetadata().get("chunkId"))));
    }

    @Test
    @DisplayName("Hybrid search handles branch failures independently without failing request")
    void testIndependentBranchFailureHandling() {
        Document vectorDoc = new Document("v1", "vector content", Map.of("chunkId", "V1", "filePath", "src/V1.java", "type", "CLASS"));
        Document sparseDoc = new Document("s1", "sparse content", Map.of("chunkId", "S1", "filePath", "src/S1.java", "type", "CLASS"));

        TestVectorStore vs = new TestVectorStore();
        RetrievalConfig rConfig = new RetrievalConfig();
        TestLuceneStore ls = new TestLuceneStore(rConfig);

        RetrievalStrategySelector stratSelector = new RetrievalStrategyStrategyWrapper(
                vs, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, ls, new ReciprocalRankFusion(rConfig), rConfig
        );

        // Subcase A: Vector store throws exception, Sparse succeeds
        vs.throwError = true;
        ls.throwError = false;
        ls.defaultSearchResults = List.of(sparseDoc);

        List<Document> resA = stratSelector.retrieve("query", QueryIntent.UNKNOWN, "repo-1", RetrievalStrategy.HYBRID);
        assertNotNull(resA);
        assertEquals(1, resA.size());
        assertEquals("S1", resA.get(0).getMetadata().get("chunkId"));

        // Subcase B: Sparse store throws exception, Vector succeeds
        vs.throwError = false;
        vs.defaultSearchResults = List.of(vectorDoc);
        ls.throwError = true;

        List<Document> resB = stratSelector.retrieve("query", QueryIntent.UNKNOWN, "repo-1", RetrievalStrategy.HYBRID);
        assertNotNull(resB);
        assertEquals(1, resB.size());
        assertEquals("V1", resB.get(0).getMetadata().get("chunkId"));
    }

    @Test
    @DisplayName("Fallback executor core size is configurable with default of 4")
    void testFallbackExecutorCoreSizeConfigurable() throws Exception {
        // 1. Custom core pool size
        RetrievalConfig customConfig = new RetrievalConfig();
        customConfig.setExecutorCorePoolSize(7);

        RetrievalStrategySelector customSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, null, null, customConfig
        );

        Field execField = RetrievalStrategySelector.class.getDeclaredField("retrievalExecutor");
        execField.setAccessible(true);
        ThreadPoolExecutor customExecutor = (ThreadPoolExecutor) execField.get(customSelector);
        assertEquals(7, customExecutor.getCorePoolSize());

        // 2. Default core pool size (4)
        RetrievalConfig defaultConfig = new RetrievalConfig();
        RetrievalStrategySelector defaultSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), null, null, null, defaultConfig
        );
        ThreadPoolExecutor defaultExecutor = (ThreadPoolExecutor) execField.get(defaultSelector);
        assertEquals(4, defaultExecutor.getCorePoolSize());
    }

    @Test
    @DisplayName("Real temporary Lucene index verifies exact identifier and typo fuzzy matching")
    void testRealLuceneExactIdentifierAndTypoSearch(@TempDir Path tempDir) throws Exception {
        RetrievalConfig luceneConfig = new RetrievalConfig();
        luceneConfig.setIndexDir(tempDir.toString());
        luceneConfig.setFuzzyMinTermLength(4);
        luceneConfig.setFuzzyMaxEdits(1);

        try (LuceneGenerationStore realStore = new LuceneGenerationStore(
                luceneConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(luceneConfig))) {

            try (LuceneGenerationStore.StagingSession session = realStore.stageGeneration("repo-test")) {
                Map<String, Object> meta = new HashMap<>();
                meta.put("type", "CLASS");
                meta.put("className", "PaymentProcessingService");
                meta.put("elementName", "PaymentProcessingService");
                meta.put("filePath", "src/PaymentProcessingService.java");
                meta.put("startLine", 1);
                meta.put("endLine", 50);
                meta.put("repositoryId", "repo-test");
                Document doc = new Document("uuid-payment-1",
                        "public class PaymentProcessingService { public void processPayment() {} }", meta);
                session.writeDocuments(List.of(doc));
                realStore.publishGeneration(session);
            }

            RetrievalStrategySelector realSelector = new RetrievalStrategySelector(
                    testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                    new ObjectMapper(), null, realStore, new ReciprocalRankFusion(luceneConfig), luceneConfig
            );

            // 1. Exact identifier search
            List<Document> exactResults = realSelector.retrieve(
                    "PaymentProcessingService", QueryIntent.UNKNOWN, "repo-test", RetrievalStrategy.SPARSE);
            assertFalse(exactResults.isEmpty(), "Exact identifier search must return results");
            assertEquals("uuid-payment-1", exactResults.get(0).getId());

            // 2. Typo query: "PaymentProcessngService" (1 edit distance: missing 'i' in Processing)
            List<Document> typoResults = realSelector.retrieve(
                    "PaymentProcessngService", QueryIntent.UNKNOWN, "repo-test", RetrievalStrategy.SPARSE);
            assertFalse(typoResults.isEmpty(), "Fuzzy search must tolerate typo and find PaymentProcessingService");
            assertEquals("uuid-payment-1", typoResults.get(0).getId());
        }
    }

    @Test
    @DisplayName("Deduplication preserves first-wins order, merges route union, and computes maximum dense score")
    void testDeduplicatePreservesFirstWinsOrderAndMergesMaxDenseScoreAndRouteUnion() throws Exception {
        // Document A (first encountered at index 0)
        Map<String, Object> metaA1 = new HashMap<>();
        metaA1.put("repositoryId", "repo-1");
        metaA1.put("filePath", "src/Service.java");
        metaA1.put("startLine", 10);
        metaA1.put("endLine", 30);
        metaA1.put("type", "METHOD");
        metaA1.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.72);
        metaA1.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, new LinkedHashSet<>(List.of(RetrievalConstants.ROUTE_VECTOR)));
        Document docA1 = new Document("id-A1", "content A", metaA1);

        // Document B (encountered at index 1)
        Map<String, Object> metaB = new HashMap<>();
        metaB.put("repositoryId", "repo-1");
        metaB.put("filePath", "src/Other.java");
        metaB.put("startLine", 5);
        metaB.put("endLine", 15);
        metaB.put("type", "CLASS");
        metaB.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, new LinkedHashSet<>(List.of(RetrievalConstants.ROUTE_METADATA)));
        Document docB = new Document("id-B", "content B", metaB);

        // Document A duplicate (encountered at index 2 with higher dense score and different route)
        Map<String, Object> metaA2 = new HashMap<>();
        metaA2.put("repositoryId", "repo-1");
        metaA2.put("filePath", "src/Service.java");
        metaA2.put("startLine", 10);
        metaA2.put("endLine", 30);
        metaA2.put("type", "METHOD");
        metaA2.put(RetrievalConstants.METADATA_DENSE_SCORE, 0.95);
        metaA2.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, new LinkedHashSet<>(List.of(RetrievalConstants.ROUTE_METADATA)));
        Document docA2 = new Document("id-A2", "content A duplicate", metaA2);

        Method deduplicateMethod = RetrievalStrategySelector.class.getDeclaredMethod("deduplicate", List.class);
        deduplicateMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> result = (List<Document>) deduplicateMethod.invoke(selector, List.of(docA1, docB, docA2));

        // First-wins: exactly 2 documents, A remains at index 0, B remains at index 1
        assertEquals(2, result.size());
        Document survivorA = result.get(0);
        Document survivorB = result.get(1);

        assertEquals("id-A1", survivorA.getId(), "First-wins encounter order must preserve original document identity");
        assertEquals("id-B", survivorB.getId(), "Original ordering of secondary documents must be preserved");

        // Merged dense score: max(0.72, 0.95) = 0.95
        Double mergedDenseScore = (Double) survivorA.getMetadata().get(RetrievalConstants.METADATA_DENSE_SCORE);
        assertNotNull(mergedDenseScore);
        assertEquals(0.95, mergedDenseScore, 0.0001);

        // Route union: contains both vector and metadata
        @SuppressWarnings("unchecked")
        Set<String> mergedRoutes = (Set<String>) survivorA.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        assertNotNull(mergedRoutes);
        assertTrue(mergedRoutes.contains(RetrievalConstants.ROUTE_VECTOR));
        assertTrue(mergedRoutes.contains(RetrievalConstants.ROUTE_METADATA));
    }

    @Test
    @DisplayName("Deduplication safely handles empty metadata maps without NullPointerException")
    void testDeduplicateHandlesNullMetadata() throws Exception {
        Map<String, Object> m1 = new HashMap<>();
        m1.put("filePath", "src/File1.java");
        Document doc1 = Document.builder().id("id-null-1").text("text 1").metadata(m1).build();

        Map<String, Object> m2 = new HashMap<>();
        m2.put("filePath", "src/File2.java");
        Document doc2 = Document.builder().id("id-null-2").text("text 2").metadata(m2).build();

        Method deduplicateMethod = RetrievalStrategySelector.class.getDeclaredMethod("deduplicate", List.class);
        deduplicateMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> result = (List<Document>) deduplicateMethod.invoke(selector, List.of(doc1, doc2));

        assertNotNull(result);
        assertEquals(2, result.size());
    }

    @Test
    @DisplayName("Deduplication creates safe copies without mutating original shared or immutable metadata maps")
    void testDeduplicateDoesNotMutateSharedMaps() throws Exception {
        // Immutable map as metadata
        Map<String, Object> immutableMeta = Map.of(
                "repositoryId", "repo-shared",
                "filePath", "src/Shared.java",
                "startLine", 1,
                "endLine", 10,
                "type", "CLASS"
        );
        Document doc1 = new Document("shared-1", "content 1", immutableMeta);
        Document doc2 = new Document("shared-2", "content 2", immutableMeta);

        Method deduplicateMethod = RetrievalStrategySelector.class.getDeclaredMethod("deduplicate", List.class);
        deduplicateMethod.setAccessible(true);

        // Must not throw UnsupportedOperationException
        @SuppressWarnings("unchecked")
        List<Document> result = (List<Document>) deduplicateMethod.invoke(selector, List.of(doc1, doc2));

        assertEquals(1, result.size());
        // Verify original map remains unmodified
        assertFalse(immutableMeta.containsKey(RetrievalConstants.METADATA_RETRIEVAL_ROUTES));
    }

    @Test
    @DisplayName("performVectorSearch tags candidates with vector route and copies score to denseScore")
    void testPerformVectorSearchTagsVectorRoute() throws Exception {
        Map<String, Object> vecMeta = new HashMap<>();
        vecMeta.put("repositoryId", "repo-vec");
        Document mockDoc = Document.builder()
                .id("vec-1")
                .text("vector match content")
                .metadata(vecMeta)
                .score(0.88)
                .build();

        testVectorStore.defaultSearchResults = List.of(mockDoc);

        Method vectorSearchMethod = RetrievalStrategySelector.class.getDeclaredMethod(
                "performVectorSearch", String.class, int.class, String.class);
        vectorSearchMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> results = (List<Document>) vectorSearchMethod.invoke(selector, "query", 5, "repo-vec");

        assertFalse(results.isEmpty());
        Document returned = results.get(0);
        assertEquals(0.88, returned.getScore());
        assertEquals(0.88, returned.getMetadata().get(RetrievalConstants.METADATA_DENSE_SCORE));

        @SuppressWarnings("unchecked")
        Set<String> routes = (Set<String>) returned.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        assertNotNull(routes);
        assertTrue(routes.contains(RetrievalConstants.ROUTE_VECTOR));
    }

    @Test
    @DisplayName("Expose and document effective depths, thresholds, RRF and architecture cap for each intent")
    void testIntentProfilesAndArchitectureCandidateCap() {
        IntentRetrievalConfig realConfig = new IntentRetrievalConfig();
        RetrievalStrategySelector testSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, realConfig, archBuilder, new ObjectMapper()
        );

        // Verify baseline threshold and architecture candidate cap defaults
        assertEquals(0.50, testSelector.getEffectiveSimilarityThreshold(), 0.001);
        assertEquals(5, realConfig.getArchitectureCandidateCap());

        // Verify profile for all intents
        for (QueryIntent intent : QueryIntent.values()) {
            IntentRetrievalConfig.IntentRetrievalProfile profile = testSelector.getIntentProfile(intent);
            assertNotNull(profile);
            assertEquals(intent, profile.intent());
            assertEquals(0.50, profile.similarityThreshold(), 0.001);
            assertEquals(5, profile.architectureCandidateCap());
            assertEquals(realConfig.getFinalTopK(intent), profile.finalTopK());
            assertEquals(realConfig.getRawTopK(intent), profile.rawTopK());

            if (intent == QueryIntent.ARCHITECTURE) {
                // Raw top-K is 40, but candidate search depth is capped at 5!
                assertEquals(40, profile.rawTopK());
                assertEquals(5, profile.effectiveCandidateDepth(),
                        "Architecture candidate search must be capped at 5 by default");
            } else {
                assertEquals(profile.rawTopK(), profile.effectiveCandidateDepth());
            }
        }

        // Verify widening the architecture candidate cap widens effective candidate depth
        realConfig.setArchitectureCandidateCap(15);
        assertEquals(15, testSelector.getEffectiveCandidateDepth(QueryIntent.ARCHITECTURE, 40));
        assertEquals(15, testSelector.getIntentProfile(QueryIntent.ARCHITECTURE).effectiveCandidateDepth());
    }

    @Test
    @DisplayName("BranchCandidateMetrics isolates dense, sparse, RRF, SQL, and parent context counts and latencies")
    void testIsolatedBranchCandidateMetrics() {
        RetrievalConfig retConfig = new RetrievalConfig();
        TestLuceneStore testLucene = new TestLuceneStore(retConfig);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(retConfig);
        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();

        RetrievalStrategySelector branchSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, intentConfig, archBuilder,
                new ObjectMapper(), null, testLucene, rrf, retConfig, null, null
        );

        // Populate dense candidates
        Map<String, Object> d1Meta = new HashMap<>();
        d1Meta.put("chunkId", "M1");
        d1Meta.put("parentChunkId", "P1");
        d1Meta.put("repositoryId", "repo-1");
        d1Meta.put("type", "METHOD");
        d1Meta.put("elementName", "execute");
        d1Meta.put("filePath", "src/Service.java");
        d1Meta.put("startLine", 10);
        d1Meta.put("endLine", 20);
        Document denseDoc1 = new Document("M1", "public void execute()", d1Meta).mutate().score(0.85).build();

        Map<String, Object> d2Meta = new HashMap<>();
        d2Meta.put("chunkId", "M2");
        d2Meta.put("repositoryId", "repo-1");
        d2Meta.put("type", "METHOD");
        d2Meta.put("elementName", "validate");
        d2Meta.put("filePath", "src/Service.java");
        d2Meta.put("startLine", 30);
        d2Meta.put("endLine", 40);
        Document denseDoc2 = new Document("M2", "public void validate()", d2Meta).mutate().score(0.70).build();

        testVectorStore.defaultSearchResults = List.of(denseDoc1, denseDoc2);

        // Populate sparse candidates (M1 intersects with dense, M3 is sparse-only)
        Map<String, Object> s1Meta = new HashMap<>();
        s1Meta.put("chunkId", "M1");
        s1Meta.put("parentChunkId", "P1");
        s1Meta.put("repositoryId", "repo-1");
        s1Meta.put("type", "METHOD");
        s1Meta.put("elementName", "execute");
        s1Meta.put("filePath", "src/Service.java");
        s1Meta.put("startLine", 10);
        s1Meta.put("endLine", 20);
        Document sparseDoc1 = new Document("M1", "public void execute()", s1Meta).mutate().score(3.2).build();

        Map<String, Object> s3Meta = new HashMap<>();
        s3Meta.put("chunkId", "M3");
        s3Meta.put("repositoryId", "repo-1");
        s3Meta.put("type", "METHOD");
        s3Meta.put("elementName", "calculate");
        s3Meta.put("filePath", "src/Service.java");
        s3Meta.put("startLine", 50);
        s3Meta.put("endLine", 60);
        Document sparseDoc3 = new Document("M3", "public void calculate()", s3Meta).mutate().score(2.1).build();

        testLucene.defaultSearchResults = List.of(sparseDoc1, sparseDoc3);

        // Populate SQL metadata candidate for symbol 'execute'
        Map<String, Object> sqlMeta = new HashMap<>();
        sqlMeta.put("chunkId", "SQL-1");
        sqlMeta.put("repositoryId", "repo-1");
        sqlMeta.put("type", "METHOD");
        sqlMeta.put("elementName", "executeSql");
        sqlMeta.put("filePath", "src/OtherService.java");
        sqlMeta.put("startLine", 10);
        sqlMeta.put("endLine", 25);
        testJdbcTemplate.defaultMethodResponse = List.of(new Document("SQL-1", "void executeSql()", sqlMeta));

        // Populate parent response for P1
        Map<String, Object> p1Meta = new HashMap<>();
        p1Meta.put("chunkId", "P1");
        p1Meta.put("type", "CLASS");
        p1Meta.put("elementName", "Service");
        p1Meta.put("filePath", "src/Service.java");
        p1Meta.put("startLine", 1);
        p1Meta.put("endLine", 100);
        testJdbcTemplate.parentResponses.put("P1", new Document("class Service", p1Meta));

        RetrievalStrategySelector.BranchCandidateMetrics metrics =
                branchSelector.retrieveWithBranchMetrics("execute()", QueryIntent.METHOD, "repo-1", RetrievalStrategy.HYBRID);

        assertNotNull(metrics);
        assertEquals(QueryIntent.METHOD, metrics.intent());
        assertEquals(RetrievalStrategy.HYBRID, metrics.strategy());

        // Isolated counts
        assertEquals(2, metrics.denseCandidateCount(), "Dense branch must yield 2 candidates");
        assertEquals(2, metrics.sparseCandidateCount(), "Sparse branch must yield 2 candidates");
        assertEquals(3, metrics.rrfFusedCount(), "RRF fusion must combine candidates into 3 unique items");
        assertEquals(1, metrics.intersectionCount(), "Exactly 1 candidate (M1) is in both dense and sparse");
        assertEquals(1, metrics.denseOnlyCount(), "Exactly 1 candidate (M2) is dense-only");
        assertEquals(1, metrics.sparseOnlyCount(), "Exactly 1 candidate (M3) is sparse-only");
        assertEquals(1, metrics.sqlCandidateCount(), "SQL metadata lookup must yield 1 candidate");
        assertEquals(1, metrics.parentEnrichmentCount(), "Parent enrichment must yield 1 parent document (P1)");

        // Verify latencies are tracked and non-negative
        assertTrue(metrics.denseLatencyMs() >= 0);
        assertTrue(metrics.sparseLatencyMs() >= 0);
        assertTrue(metrics.rrfLatencyMs() >= 0);
        assertTrue(metrics.totalLatencyMs() >= 0);
    }

    @Test
    @DisplayName("retrieveWithBranchMetrics skips graph expansion and RRF on zero-weight queries while preserving positive-weight HYBRID expansion")
    void testRetrieveWithBranchMetricsPositiveGraphWeightGate() {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setGraphEnabled(true);
        TestLuceneStore testLucene = new TestLuceneStore(retConfig);
        testLucene.throwError = true; // Force unready sparse so dense-only vs RRF distinction is observable
        ReciprocalRankFusion spyRrf = org.mockito.Mockito.spy(new ReciprocalRankFusion(retConfig));
        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        com.shravan.astra.graph.CodeGraphService mockGraphService =
                org.mockito.Mockito.mock(com.shravan.astra.graph.CodeGraphService.class);
        org.mockito.Mockito.when(mockGraphService.expandConnectedNodes(
                        org.mockito.Mockito.anyString(), org.mockito.Mockito.anyList(),
                        org.mockito.Mockito.anyList(), org.mockito.Mockito.any()))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("g1", "s1"),
                        List.of(), List.of()));

        Document denseDoc = new Document("dense-1", "public class Foo {}", Map.of(
                "chunkId", "dense-1",
                "repositoryId", "repo-1",
                "type", "CLASS",
                "className", "Foo",
                "elementName", "Foo",
                "filePath", "src/Foo.java"
        ));
        testVectorStore.defaultSearchResults = List.of(denseDoc);

        RetrievalStrategySelector gatedSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, intentConfig, archBuilder,
                new ObjectMapper(), null, testLucene, spyRrf, retConfig, null, null, null, mockGraphService
        );

        // Zero-weight pure definition CLASS query -> must skip graph traversal and must NOT invoke RRF on dense-only
        RetrievalStrategySelector.BranchCandidateMetrics zeroWeightMetrics = gatedSelector.retrieveWithBranchMetrics(
                "What is Foo?", QueryIntent.CLASS, "repo-1", RetrievalStrategy.HYBRID);
        assertEquals(1, zeroWeightMetrics.denseCandidateCount());
        assertEquals(1, zeroWeightMetrics.rrfFusedCount());
        org.mockito.Mockito.verify(mockGraphService, org.mockito.Mockito.never())
                .expandConnectedNodes(org.mockito.Mockito.anyString(), org.mockito.Mockito.anyList(),
                        org.mockito.Mockito.anyList(), org.mockito.Mockito.any());
        org.mockito.Mockito.verify(spyRrf, org.mockito.Mockito.never())
                .fuse(org.mockito.Mockito.anyList(), org.mockito.Mockito.anyList(),
                        org.mockito.Mockito.anyList(), org.mockito.Mockito.any(), org.mockito.Mockito.anyInt());
        org.mockito.Mockito.verify(spyRrf, org.mockito.Mockito.never())
                .fuse(org.mockito.Mockito.anyList(), org.mockito.Mockito.anyList(),
                        org.mockito.Mockito.anyList(), org.mockito.Mockito.anyDouble(),
                        org.mockito.Mockito.anyDouble(), org.mockito.Mockito.anyDouble(), org.mockito.Mockito.anyInt());

        // Positive-weight WORKFLOW query -> preserves HYBRID graph expansion
        gatedSelector.retrieveWithBranchMetrics(
                "How does Foo execute?", QueryIntent.WORKFLOW, "repo-1", RetrievalStrategy.HYBRID);
        org.mockito.Mockito.verify(mockGraphService, org.mockito.Mockito.times(1))
                .expandConnectedNodes(org.mockito.Mockito.eq("repo-1"), org.mockito.Mockito.anyList(),
                        org.mockito.Mockito.anyList(), org.mockito.Mockito.any());
    }

    @Test
    @DisplayName("Controlled sweep of 0.50 cutoff down to 0.45, 0.40, and unthresholded control verifies lost dense votes and recovery")
    void testControlledThresholdSweepAndLostDenseVotesRecovery() {
        RetrievalConfig retConfig = new RetrievalConfig();
        TestLuceneStore testLucene = new TestLuceneStore(retConfig);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(retConfig);
        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();

        RetrievalStrategySelector sweepSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, intentConfig, archBuilder,
                new ObjectMapper(), null, testLucene, rrf, retConfig, null, null
        );

        testVectorStore.filterByThreshold = true;

        // Set up candidates across similarity score bands:
        // doc-high: 0.85 (band >= 0.80)
        // doc-border: 0.52 (band 0.50 - 0.60)
        // doc-subthreshold: 0.49 (band 0.45 - 0.50; audited critical cutoff!)
        // doc-low: 0.38 (band < 0.40)
        Document docHigh = new Document("doc-high", "High confidence match", Map.of("chunkId", "doc-high"))
                .mutate().score(0.85).build();
        Document docBorder = new Document("doc-border", "Borderline match", Map.of("chunkId", "doc-border"))
                .mutate().score(0.52).build();
        Document docSub = new Document("doc-sub", "Sub-threshold match", Map.of("chunkId", "doc-sub"))
                .mutate().score(0.49).build();
        Document docLow = new Document("doc-low", "Low confidence match", Map.of("chunkId", "doc-low"))
                .mutate().score(0.38).build();

        testVectorStore.defaultSearchResults = List.of(docHigh, docBorder, docSub, docLow);

        // Sparse branch matches doc-high (score 5.0) and doc-sub (score 3.0)
        Document sparseHigh = new Document("doc-high", "High confidence sparse", Map.of("chunkId", "doc-high"))
                .mutate().score(5.0).build();
        Document sparseSub = new Document("doc-sub", "Sub-threshold sparse", Map.of("chunkId", "doc-sub"))
                .mutate().score(3.0).build();

        testLucene.defaultSearchResults = List.of(sparseHigh, sparseSub);

        // ── Sweep 1: Threshold = 0.50 (Audited Baseline) ─────────────────────────
        RetrievalStrategySelector.BranchCandidateMetrics m50 =
                sweepSelector.retrieveWithBranchMetrics("query", QueryIntent.UNKNOWN, "repo-1", RetrievalStrategy.HYBRID, 0.50, 10);

        assertEquals(2, m50.denseCandidateCount(), "At 0.50 threshold, doc-sub (0.49) and doc-low (0.38) are filtered out");
        assertTrue(m50.denseCandidates().stream().noneMatch(d -> d.getId().equals("doc-sub")),
                "doc-sub (0.49) LOST its dense vote at 0.50 cutoff!");

        // BUT doc-sub is RECOVERED via the sparse branch!
        Document recoveredIn50 = m50.rrfCandidates().stream()
                .filter(d -> d.getId().equals("doc-sub"))
                .findFirst()
                .orElse(null);
        assertNotNull(recoveredIn50, "doc-sub (0.49) must be recovered through sparse BM25 branch");
        assertEquals(RetrievalConstants.PROVENANCE_SPARSE_ONLY,
                recoveredIn50.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE),
                "At 0.50, doc-sub has SPARSE_ONLY provenance because dense vote was dropped");
        assertNull(recoveredIn50.getMetadata().get("dense_rank"), "doc-sub has no dense_rank at 0.50");
        assertEquals(2, recoveredIn50.getMetadata().get("sparse_rank"));

        // ── Sweep 2: Threshold = 0.45 (Relaxed Threshold) ───────────────────────
        RetrievalStrategySelector.BranchCandidateMetrics m45 =
                sweepSelector.retrieveWithBranchMetrics("query", QueryIntent.UNKNOWN, "repo-1", RetrievalStrategy.HYBRID, 0.45, 10);

        assertEquals(3, m45.denseCandidateCount(), "At 0.45 threshold, doc-sub (0.49) is retained in dense results");
        assertTrue(m45.denseCandidates().stream().anyMatch(d -> d.getId().equals("doc-sub")),
                "doc-sub (0.49) RETAINS its dense vote at 0.45 threshold!");

        Document fusedIn45 = m45.rrfCandidates().stream()
                .filter(d -> d.getId().equals("doc-sub"))
                .findFirst()
                .orElseThrow();
        assertEquals(RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                fusedIn45.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE),
                "At 0.45, doc-sub achieves DENSE_AND_SPARSE dual-vote provenance");
        assertNotNull(fusedIn45.getMetadata().get("dense_rank"), "doc-sub now receives a dense_rank (rank 3)");
        assertNotNull(fusedIn45.getMetadata().get("sparse_rank"), "doc-sub receives a sparse_rank (rank 2)");

        // Fused score at 0.45 is strictly higher than at 0.50 because of dual-branch reciprocal rank contribution!
        double scoreAt50 = (Double) recoveredIn50.getMetadata().get("rrf_score");
        double scoreAt45 = (Double) fusedIn45.getMetadata().get("rrf_score");
        assertTrue(scoreAt45 > scoreAt50,
                String.format("Dual-vote score at 0.45 (%.6f) must exceed single-vote score at 0.50 (%.6f)", scoreAt45, scoreAt50));

        // ── Sweep 3: Threshold = 0.0 (Unthresholded Control) ─────────────────────
        RetrievalStrategySelector.BranchCandidateMetrics m0 =
                sweepSelector.retrieveWithBranchMetrics("query", QueryIntent.UNKNOWN, "repo-1", RetrievalStrategy.HYBRID, 0.0, 10);

        assertEquals(4, m0.denseCandidateCount(), "At 0.0 unthresholded control, all 4 dense documents pass through");
        assertTrue(m0.denseCandidates().stream().anyMatch(d -> d.getId().equals("doc-low")));
    }

    @Test
    @DisplayName("Depth variation across Top-5 and Top-10 verifies rank composition and delivered context")
    void testDepthVariationAcrossTop5AndRankComposition() {
        RetrievalConfig retConfig = new RetrievalConfig();
        TestLuceneStore testLucene = new TestLuceneStore(retConfig);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(retConfig);
        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();

        RetrievalStrategySelector depthSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, intentConfig, archBuilder,
                new ObjectMapper(), null, testLucene, rrf, retConfig, null, null
        );

        // Create 10 dense candidates
        List<Document> denseList = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("chunkId", "doc-" + i);
            meta.put("elementName", "elem" + i);
            meta.put("filePath", "src/Doc" + i + ".java");
            meta.put("startLine", i);
            meta.put("endLine", i + 10);
            denseList.add(new Document("doc-" + i, "Dense content " + i, meta)
                    .mutate().score(1.0 - (i * 0.05)).build());
        }
        testVectorStore.defaultSearchResults = denseList;

        // Depth 5
        RetrievalStrategySelector.BranchCandidateMetrics mDepth5 =
                depthSelector.retrieveWithBranchMetrics("query", QueryIntent.SEARCH, "repo-1", RetrievalStrategy.DENSE, -1.0, 5);
        assertEquals(5, mDepth5.denseCandidateCount(), "Requested depth 5 must yield exactly 5 dense candidates");
        assertEquals(5, mDepth5.finalDocuments().size());

        // Depth 10
        RetrievalStrategySelector.BranchCandidateMetrics mDepth10 =
                depthSelector.retrieveWithBranchMetrics("query", QueryIntent.SEARCH, "repo-1", RetrievalStrategy.DENSE, -1.0, 10);
        assertEquals(10, mDepth10.denseCandidateCount(), "Requested depth 10 must yield 10 dense candidates");
        assertEquals(10, mDepth10.finalDocuments().size());

        // Top 5 rank order is identical and stable
        for (int i = 0; i < 5; i++) {
            assertEquals(mDepth5.finalDocuments().get(i).getId(), mDepth10.finalDocuments().get(i).getId());
        }
    }

    @Test
    @DisplayName("WORKFLOW strategy executes metadata lookups for multiple detected symbols")
    void testWorkflowMultiSymbolMetadataLookup() {
        selector.retrieve("How does ApiClient execute() in Command?", QueryIntent.WORKFLOW, "test-repo");

        // Should have queried for ApiClient, execute, Command
        boolean queriedApiClient = testJdbcTemplate.executedQueries.stream()
                .anyMatch(q -> q.contains("metadata->>'elementName' = ?") || q.contains("metadata->>'className' = ?"));
        assertTrue(queriedApiClient, "WORKFLOW strategy must query SQL metadata for symbols in multi-symbol query");
        assertTrue(testJdbcTemplate.executedQueries.size() >= 2, "Must execute lookups for multiple symbols");
    }

    @Test
    @DisplayName("Parent enrichment disabled short-circuits without querying parent chunk IDs")
    void testParentEnrichmentDisabled() {
        config.setParentEnrichmentEnabled(false);

        Map<String, Object> methodMeta = new HashMap<>();
        methodMeta.put("type", "METHOD");
        methodMeta.put("chunkId", "M1");
        methodMeta.put("parentChunkId", "PARENT_CLASS_1");
        Document methodDoc = new Document("method code", methodMeta);

        testJdbcTemplate.defaultMethodResponse = List.of(methodDoc);

        List<Document> docs = selector.retrieve("doSomething()", QueryIntent.METHOD, "test-repo");
        assertNotNull(docs);
        assertEquals(1, docs.size());
        assertEquals("M1", docs.get(0).getMetadata().get("chunkId"));

        boolean queriedParent = testJdbcTemplate.executedQueries.stream()
                .anyMatch(q -> q.contains("metadata->>'chunkId' = ANY (?)"));
        assertFalse(queriedParent, "Parent query must not be executed when parent enrichment is disabled");

        config.setParentEnrichmentEnabled(true);
    }

    @Test
    @DisplayName("Parent slot strategy RESERVED_SLOT limits admitted parent class summaries")
    void testParentSlotStrategyReservedSlot() {
        config.setParentEnrichmentEnabled(true);
        config.setParentSlotStrategy("RESERVED_SLOT");
        config.setMaxParentSlots(1);

        Map<String, Object> m1 = new HashMap<>();
        m1.put("type", "METHOD");
        m1.put("chunkId", "M1");
        m1.put("parentChunkId", "P1");
        m1.put("filePath", "src/M1.java");
        m1.put("elementName", "m1");

        Map<String, Object> m2 = new HashMap<>();
        m2.put("type", "METHOD");
        m2.put("chunkId", "M2");
        m2.put("parentChunkId", "P2");
        m2.put("filePath", "src/M2.java");
        m2.put("elementName", "m2");

        Map<String, Object> p1Meta = new HashMap<>();
        p1Meta.put("type", "CLASS");
        p1Meta.put("chunkId", "P1");
        p1Meta.put("className", "ParentClass1");
        p1Meta.put("filePath", "src/P1.java");
        Document p1Doc = new Document("class 1", p1Meta);

        Map<String, Object> p2Meta = new HashMap<>();
        p2Meta.put("type", "CLASS");
        p2Meta.put("chunkId", "P2");
        p2Meta.put("className", "ParentClass2");
        p2Meta.put("filePath", "src/P2.java");
        Document p2Doc = new Document("class 2", p2Meta);

        testJdbcTemplate.parentResponses.put("P1", p1Doc);
        testJdbcTemplate.parentResponses.put("P2", p2Doc);
        testVectorStore.defaultSearchResults = List.of(new Document("d1", m1), new Document("d2", m2));

        List<Document> docs = selector.retrieve("query", QueryIntent.METHOD, "test-repo");
        assertNotNull(docs);

        long parentCount = docs.stream()
                .filter(d -> d.getMetadata() != null && Boolean.TRUE.equals(d.getMetadata().get("is_parent_context")))
                .count();

        assertEquals(1, parentCount, "RESERVED_SLOT with maxParentSlots=1 must admit exactly 1 parent summary");

        config.setParentSlotStrategy("PREPEND");
    }

    @Test
    @DisplayName("SEARCH strategy falls back to candidate search when exact metadata returns empty")
    void testSearchFallbackToCandidateSearch() {
        testJdbcTemplate.defaultMethodResponse = List.of();
        testJdbcTemplate.defaultClassResponse = List.of();

        Map<String, Object> candidateMeta = new HashMap<>();
        candidateMeta.put("type", "METHOD");
        candidateMeta.put("elementName", "fallbackMethod");
        candidateMeta.put("chunkId", "CAND_1");
        candidateMeta.put("filePath", "src/Fallback.java");
        testVectorStore.defaultSearchResults = List.of(new Document("fallback code", candidateMeta));

        List<Document> docs = selector.retrieve("fallbackMethod", QueryIntent.SEARCH, "test-repo");
        assertNotNull(docs);
        assertFalse(docs.isEmpty(), "Must fall back to candidate search when exact metadata is empty");
        assertEquals("CAND_1", docs.get(0).getMetadata().get("chunkId"));
    }

    @Test
    @DisplayName("Graph traversal options cap maxCandidates at graph.max-candidates and reduce it to fit maxVisitedNodes")
    void testBuildGraphTraversalOptionsCapsCandidatesWithinConfiguredVisitedLimit() {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setGraphEnabled(true);
        retConfig.setSparseEnabled(true);
        retConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        retConfig.setGraphMaxCandidates(10);
        retConfig.setGraphMaxVisitedNodes(6);

        TestLuceneStore lucene = new TestLuceneStore(retConfig);
        Document d1 = Document.builder().id("seed-1").text("void findFoo() {}").metadata(Map.of(
                "repositoryId", "repo-budget", "type", "METHOD", "chunkId", "C1")).score(0.9).build();
        testVectorStore.defaultSearchResults = List.of(d1);
        lucene.defaultSearchResults = List.of(d1);

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(any(), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen1", "gen1"),
                        List.of(), List.of()));

        RetrievalStrategySelector graphSelector = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        graphSelector.fetchCandidates("findFoo", 50, "repo-budget", RetrievalStrategy.HYBRID, QueryIntent.METHOD);

        org.mockito.ArgumentCaptor<com.shravan.astra.model.graph.GraphTraversalOptions> optsCaptor =
                org.mockito.ArgumentCaptor.forClass(com.shravan.astra.model.graph.GraphTraversalOptions.class);
        org.mockito.Mockito.verify(mockGraph).expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq("repo-budget"), any(), any(), optsCaptor.capture());
        assertEquals(6, optsCaptor.getValue().maxCandidates(),
                "Candidate budget must be reduced to maxVisitedNodes instead of inflating visited budget");
        assertEquals(6, optsCaptor.getValue().maxVisitedNodes(),
                "Configured graph.max-visited-nodes must not be exceeded");

        retConfig.setGraphMaxVisitedNodes(100);
        graphSelector.fetchCandidates("findFoo", 50, "repo-budget", RetrievalStrategy.HYBRID, QueryIntent.METHOD);
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(2)).expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq("repo-budget"), any(), any(), optsCaptor.capture());
        assertEquals(10, optsCaptor.getValue().maxCandidates(),
                "Candidate budget must be capped at configured graph.max-candidates when visited limit is larger");
        assertEquals(100, optsCaptor.getValue().maxVisitedNodes());
    }

    @Test
    @DisplayName("HYBRID degraded fallback skips 3-list RRF when intent graphWeight is 0 and preserves original scores")
    void testHybridDegradedFallbackRespectsGraphWeightAndPreservesOriginalScores() {
        String repoId = "repo-degraded-gw";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setGraphEnabled(true);
        retConfig.setIndexDir(tempDir.resolve("sparse-degraded-gw").toString());
        LuceneGenerationStore emptyLucene = new LuceneGenerationStore(
                retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        Document denseDoc = Document.builder()
                .id("dense-1")
                .text("void handleOrder() {}")
                .metadata(Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "C_DENSE"))
                .score(0.87)
                .build();
        Document graphDoc = Document.builder()
                .id("graph-1")
                .text("void saveOrder() {}")
                .metadata(Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "C_GRAPH"))
                .build();

        testVectorStore.defaultSearchResults = List.of(denseDoc);

        JdbcTemplate graphLookupJdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql != null && sql.contains("WHERE id::text = ANY (?)")) {
                    return (List<T>) List.of(graphDoc);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen1", "gen1"),
                        List.of("graph-1"),
                        List.of(new com.shravan.astra.model.graph.GraphTraversalHit(
                                "graph-1", 0.91, 1, null, List.of()))));

        retConfig.setGraphWeight(QueryIntent.METHOD, 0.0);
        RetrievalStrategySelector zeroWeightSelector = new RetrievalStrategySelector(
                testVectorStore, graphLookupJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, emptyLucene, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        List<Document> zeroWeightResults = zeroWeightSelector.fetchCandidates(
                "handleOrder", 5, repoId, RetrievalStrategy.HYBRID, QueryIntent.METHOD);
        assertEquals(1, zeroWeightResults.size(),
                "Zero graphWeight must preserve surviving dense hits without fusing graph hits");
        assertEquals("dense-1", zeroWeightResults.get(0).getId());
        assertEquals(0.87, zeroWeightResults.get(0).getScore(), 1e-9,
                "Original dense score must be preserved when graph fallback fusion is skipped");
        assertEquals(RetrievalConstants.STATUS_DEGRADED_SPARSE_UNAVAILABLE,
                zeroWeightResults.get(0).getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS));

        retConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        List<Document> positiveWeightResults = zeroWeightSelector.fetchCandidates(
                "handleOrder", 5, repoId, RetrievalStrategy.HYBRID, QueryIntent.METHOD);
        assertEquals(2, positiveWeightResults.size(),
                "Positive graphWeight must fuse surviving dense hits with graph hits");
        assertTrue(positiveWeightResults.stream().anyMatch(d -> "graph-1".equals(d.getId())));

        emptyLucene.close();
    }

    @Test
    @DisplayName("Single-pass graph expansion preserves hop-1 B while excluding hop-2 C and keeps distinct doc ID triplets isolated")
    void testSinglePassGraphExpansionAndTripletIsolation() {
        String repoId = "repo-single-pass";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setGraphEnabled(true);
        retConfig.setGraphMaxHops(1);
        retConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        retConfig.setGraphWeight(QueryIntent.CLASS, 0.4);
        retConfig.setIndexDir(tempDir.resolve("sparse-single-pass").toString());
        LuceneGenerationStore emptyLucene = new LuceneGenerationStore(
                retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        Document seedA = Document.builder().id("A").text("void a() { b(); }").metadata(Map.of(
                "repositoryId", repoId, "type", "METHOD", "chunkId", "C_A", "filePath", "A.java", "startLine", 1, "endLine", 3))
                .score(0.95).build();
        Document hop1B = Document.builder().id("B").text("void b() { c(); }").metadata(Map.of(
                "repositoryId", repoId, "type", "METHOD", "chunkId", "C_B", "filePath", "B.java", "startLine", 1, "endLine", 3))
                .build();
        Document dupDifferentId = Document.builder().id("A_OTHER").text("void a() { b(); }").metadata(Map.of(
                "repositoryId", repoId, "type", "METHOD", "chunkId", "C_A", "filePath", "A.java", "startLine", 1, "endLine", 3,
                RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("B.b -[CALLS]-> C.c")))
                .build();

        testVectorStore.defaultSearchResults = List.of(seedA, dupDifferentId);
        JdbcTemplate jdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql != null && sql.contains("WHERE id::text = ANY (?)")) {
                    return (List<T>) List.of(hop1B);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen1", "gen1"),
                        List.of("B"),
                        List.of(new com.shravan.astra.model.graph.GraphTraversalHit(
                                "B", 0.85, 1, null, List.of("A.a -[CALLS]-> B.b")))));

        RetrievalStrategySelector singlePassSelector = new RetrievalStrategySelector(
                testVectorStore, jdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, emptyLucene, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        for (QueryIntent intent : List.of(QueryIntent.METHOD, QueryIntent.CLASS, QueryIntent.WORKFLOW, QueryIntent.RELATIONSHIP)) {
            org.mockito.Mockito.clearInvocations(mockGraph);
            List<Document> out = singlePassSelector.retrieve("a", intent, repoId, RetrievalStrategy.HYBRID);
            org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(1)).expandConnectedNodes(
                    org.mockito.ArgumentMatchers.eq(repoId), any(), any(), any());
            assertTrue(out.stream().anyMatch(d -> "B".equals(d.getId())),
                    "1-hop neighbor B must be preserved for intent " + intent);
            Document survivedA = out.stream().filter(d -> "A".equals(d.getId())).findFirst().orElseThrow();
            assertNull(survivedA.getMetadata().get(RetrievalConstants.METADATA_GRAPH_TRIPLETS),
                    "mergeDuplicate must not transfer graphTriplets from distinct doc IDs sharing a dedup key");

            // DENSE and SPARSE must never run graph enrichment even when graphEnabled=true
            org.mockito.Mockito.clearInvocations(mockGraph);
            singlePassSelector.retrieve("a", intent, repoId, RetrievalStrategy.DENSE);
            singlePassSelector.retrieve("a", intent, repoId, RetrievalStrategy.SPARSE);
            org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never()).expandConnectedNodes(
                    any(), any(), any(), any());

            // HYBRID with nonpositive graphWeight for intent must also skip graph traversal & contributions
            double prevWeight = retConfig.getGraphWeight(intent);
            retConfig.setGraphWeight(intent, 0.0);
            try {
                org.mockito.Mockito.clearInvocations(mockGraph);
                List<Document> zeroWeightOut = singlePassSelector.retrieve("a", intent, repoId, RetrievalStrategy.HYBRID);
                org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never()).expandConnectedNodes(
                        any(), any(), any(), any());
                assertFalse(zeroWeightOut.stream().anyMatch(d -> "B".equals(d.getId())),
                        "Nonpositive graphWeight must not contribute graph neighbors for intent " + intent);
            } finally {
                retConfig.setGraphWeight(intent, prevWeight);
            }
        }
        emptyLucene.close();
    }

    @Test
    @DisplayName("Concurrent same-repo queries keep per-query GraphRetrievalOutcome and hydration failure isolated")
    void testConcurrentSameRepoGraphOutcomesAreIsolated() throws Exception {
        String repoId = "repo-concurrent";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(false);
        retConfig.setGraphEnabled(true);
        retConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        retConfig.setIndexDir(tempDir.resolve("sparse-concurrent").toString());
        LuceneGenerationStore emptyLucene = new LuceneGenerationStore(
                retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        Document seedDoc = Document.builder().id("seed-1").text("void entry() {}").metadata(Map.of(
                "repositoryId", repoId, "type", "METHOD", "chunkId", "C1", "filePath", "App.java", "startLine", 1, "endLine", 2))
                .score(0.95).build();
        Document okGraphDoc = Document.builder().id("ok-node").text("void ok() {}").metadata(Map.of(
                "repositoryId", repoId, "type", "METHOD", "chunkId", "C2", "filePath", "Ok.java", "startLine", 1, "endLine", 2))
                .build();

        testVectorStore.defaultSearchResults = List.of(seedDoc);

        java.util.concurrent.CountDownLatch bothExpanded = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch hydrationGate = new java.util.concurrent.CountDownLatch(1);

        JdbcTemplate jdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql != null && sql.contains("WHERE id::text = ANY (?)")) {
                    String[] ids = (String[]) args[0];
                    if (ids.length > 0 && "fail-node".equals(ids[0])) {
                        throw new RuntimeException("simulated hydration db failure");
                    }
                    return (List<T>) List.of(okGraphDoc);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    List<String> syms = inv.getArgument(2);
                    boolean isFailQuery = syms != null && syms.stream().anyMatch(s -> s.contains("failQuery"));
                    bothExpanded.countDown();
                    assertTrue(hydrationGate.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    String targetId = isFailQuery ? "fail-node" : "ok-node";
                    return new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                            com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen1", "gen1"),
                            List.of(targetId),
                            List.of(new com.shravan.astra.model.graph.GraphTraversalHit(
                                    targetId, 0.9, 1, null, List.of())));
                });

        java.util.concurrent.ExecutorService retrievalPool = java.util.concurrent.Executors.newFixedThreadPool(4);
        RetrievalStrategySelector concurrentSelector = new RetrievalStrategySelector(
                testVectorStore, jdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), retrievalPool, emptyLucene, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var okFuture = callers.submit(() -> concurrentSelector.retrieveWithOutcome(
                    "okQuery", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID));
            var failFuture = callers.submit(() -> concurrentSelector.retrieveWithOutcome(
                    "failQuery", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID));

            assertTrue(bothExpanded.await(5, java.util.concurrent.TimeUnit.SECONDS));
            hydrationGate.countDown();

            var okOutcome = okFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
            var failOutcome = failFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);

            assertEquals("COHERENT", okOutcome.graphOutcome().coherence().status());
            assertTrue(okOutcome.documents().stream().anyMatch(d -> "ok-node".equals(d.getId())));

            assertEquals("FAILED", failOutcome.graphOutcome().coherence().status());
            assertTrue(failOutcome.graphOutcome().coherence().reason().contains("simulated hydration db failure"));
        } finally {
            callers.shutdownNow();
            retrievalPool.shutdownNow();
            emptyLucene.close();
        }
    }

    @Test
    @DisplayName("Single-pass 3-list RRF preserves DENSE_AND_SPARSE / DENSE_SPARSE_AND_GRAPH, sparse_rank, and SQL seeds across intents")
    void testSinglePassThreeListRrfPreservesConsensusProvenanceScoresAndSqlSeeds() {
        String repoId = "repo-3list";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setGraphEnabled(true);
        retConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        retConfig.setGraphWeight(QueryIntent.CLASS, 0.4);
        TestLuceneStore lucene = new TestLuceneStore(retConfig);

        Document docConsensus = Document.builder()
                .id("consensus-1")
                .text("void handleConsensus() {}")
                .metadata(Map.of(
                        "repositoryId", repoId, "type", "METHOD", "chunkId", "C_CONS",
                        "elementName", "handleConsensus", "className", "Svc",
                        "filePath", "src/main/java/com/acme/Svc.java", "startLine", 10, "endLine", 20))
                .score(0.92)
                .build();
        Document docAllThree = Document.builder()
                .id("all-three-2")
                .text("void runWorker() {}")
                .metadata(Map.of(
                        "repositoryId", repoId, "type", "METHOD", "chunkId", "C_ALL",
                        "elementName", "runWorker", "className", "Worker",
                        "filePath", "src/main/java/com/acme/Worker.java", "startLine", 30, "endLine", 45))
                .score(0.85)
                .build();
        Document docSqlOnly = Document.builder()
                .id("sql-only-3")
                .text("void handleConsensusHelper() {}")
                .metadata(Map.of(
                        "repositoryId", repoId, "type", "METHOD", "chunkId", "C_SQL",
                        "elementName", "handleConsensusHelper", "className", "Svc",
                        "filePath", "src/main/java/com/acme/Svc.java", "startLine", 22, "endLine", 28))
                .build();
        Document docGraphOnly = Document.builder()
                .id("graph-only-4")
                .text("void downstreamAudit() {}")
                .metadata(Map.of(
                        "repositoryId", repoId, "type", "METHOD", "chunkId", "C_GRAPH",
                        "elementName", "downstreamAudit", "className", "Audit",
                        "filePath", "src/main/java/com/acme/Audit.java", "startLine", 5, "endLine", 15))
                .build();

        testVectorStore.defaultSearchResults = List.of(docConsensus, docAllThree);
        lucene.defaultSearchResults = List.of(docAllThree, docConsensus);

        JdbcTemplate jdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql != null && sql.contains("WHERE id::text = ANY (?)")) {
                    return (List<T>) List.of(docAllThree, docGraphOnly);
                }
                if (sql != null && (sql.contains("metadata->>'methodName' = ?")
                        || sql.contains("metadata->>'elementName' = ?")
                        || sql.contains("metadata->>'className' = ?"))) {
                    return (List<T>) List.of(docSqlOnly, docConsensus);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen1", "gen1"),
                        List.of("all-three-2", "graph-only-4"),
                        List.of(
                                new com.shravan.astra.model.graph.GraphTraversalHit(
                                        "all-three-2", 0.90, 1, null, List.of("Svc.handleConsensus -[CALLS]-> Worker.runWorker")),
                                new com.shravan.astra.model.graph.GraphTraversalHit(
                                        "graph-only-4", 0.70, 1, null, List.of("Worker.runWorker -[CALLS]-> Audit.downstreamAudit")))));

        RetrievalStrategySelector unifiedSelector = new RetrievalStrategySelector(
                testVectorStore, jdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        for (QueryIntent intent : List.of(QueryIntent.METHOD, QueryIntent.CLASS, QueryIntent.WORKFLOW, QueryIntent.RELATIONSHIP)) {
            org.mockito.Mockito.clearInvocations(mockGraph);
            List<Document> out = unifiedSelector.retrieve("handleConsensus()", intent, repoId, RetrievalStrategy.HYBRID);

            @SuppressWarnings("unchecked")
            org.mockito.ArgumentCaptor<List<String>> seedCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
            org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(1)).expandConnectedNodes(
                    org.mockito.ArgumentMatchers.eq(repoId), seedCaptor.capture(), any(), any());
            assertTrue(seedCaptor.getValue().contains("sql-only-3"),
                    "SQL exact match must feed graph seed traversal for intent " + intent);
            assertTrue(seedCaptor.getValue().contains("consensus-1"));
            assertTrue(seedCaptor.getValue().contains("all-three-2"));

            Document consensusOut = out.stream().filter(d -> "consensus-1".equals(d.getId())).findFirst().orElseThrow();
            assertEquals(RetrievalConstants.PROVENANCE_DENSE_AND_SPARSE,
                    consensusOut.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
            assertEquals(1, consensusOut.getMetadata().get(RetrievalConstants.METADATA_DENSE_RANK));
            assertEquals(2, consensusOut.getMetadata().get(RetrievalConstants.METADATA_SPARSE_RANK));
            double wD = retConfig.getDenseWeight(intent);
            double wS = retConfig.getSparseWeight(intent);
            double wG = retConfig.getGraphWeight(intent);
            double expectedConsensusScore = (wD / 61.0) + (wS / 62.0);
            assertEquals(expectedConsensusScore, consensusOut.getScore(), 1e-12,
                    "Consensus hit must keep true 3-list RRF score without dense-list re-scoring");

            Document allThreeOut = out.stream().filter(d -> "all-three-2".equals(d.getId())).findFirst().orElseThrow();
            assertEquals(RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH,
                    allThreeOut.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
            assertEquals(2, allThreeOut.getMetadata().get(RetrievalConstants.METADATA_DENSE_RANK));
            assertEquals(1, allThreeOut.getMetadata().get(RetrievalConstants.METADATA_SPARSE_RANK));
            assertEquals(1, allThreeOut.getMetadata().get(RetrievalConstants.METADATA_GRAPH_RANK));
            double expectedAllThreeScore = (wD / 62.0) + (wS / 61.0) + (wG / 61.0);
            assertEquals(expectedAllThreeScore, allThreeOut.getScore(), 1e-12);

            Document sqlOnlyOut = out.stream().filter(d -> "sql-only-3".equals(d.getId())).findFirst().orElseThrow();
            assertNull(sqlOnlyOut.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE),
                    "SQL-only match must not receive synthetic DENSE_ONLY fusion provenance");
            assertNull(sqlOnlyOut.getScore(),
                    "SQL-only match must not receive synthetic dense-list RRF score");
        }
    }

    @Test
    @DisplayName("All HYBRID intents invoke graph expansion at most once and match 2-list RRF when graph is disabled, zero-weight, or empty")
    void testSingleGraphExpansionAcrossAllIntentsAndTwoListEquivalence() {
        String repoId = "repo-all-intents";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setGraphEnabled(true);
        TestLuceneStore lucene = new TestLuceneStore(retConfig);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(retConfig);

        Document d1 = Document.builder().id("d1").text("alpha logic").metadata(Map.of(
                "repositoryId", repoId, "type", "METHOD", "chunkId", "C1",
                "elementName", "alphaLogic", "filePath", "A.java", "startLine", 1, "endLine", 5)).score(0.9).build();
        Document d2 = Document.builder().id("d2").text("beta logic").metadata(Map.of(
                "repositoryId", repoId, "type", "METHOD", "chunkId", "C2",
                "elementName", "betaLogic", "filePath", "B.java", "startLine", 10, "endLine", 15)).score(0.8).build();
        testVectorStore.defaultSearchResults = List.of(d1, d2);
        lucene.defaultSearchResults = List.of(d2, d1);

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen1", "gen1"),
                        List.of(), List.of()));

        RetrievalStrategySelector selectorAll = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, rrf,
                retConfig, null, null, null, mockGraph);

        for (QueryIntent intent : QueryIntent.values()) {
            retConfig.setGraphWeight(intent, 0.4);
            org.mockito.Mockito.clearInvocations(mockGraph);
            String query = (intent == QueryIntent.SEARCH) ? "how does system handle retries" : "alpha";
            selectorAll.retrieve(query, intent, repoId, RetrievalStrategy.HYBRID);
            org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.atMost(1)).expandConnectedNodes(
                    org.mockito.ArgumentMatchers.eq(repoId), any(), any(), any());
            org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(1)).expandConnectedNodes(
                    org.mockito.ArgumentMatchers.eq(repoId), any(), any(), any());
        }

        // Strict equivalence with 2-list RRF when graphDocs is empty, graphEnabled=false, or graphWeight=0
        List<Document> expectedTwoList = rrf.fuse(
                List.of(d1, d2), List.of(d2, d1), QueryIntent.UNKNOWN, config.getRawTopK(QueryIntent.UNKNOWN));

        List<Document> emptyGraphOut = selectorAll.retrieve("how does flow work", QueryIntent.UNKNOWN, repoId, RetrievalStrategy.HYBRID);
        assertEquals(expectedTwoList.size(), emptyGraphOut.size());
        for (int i = 0; i < expectedTwoList.size(); i++) {
            assertEquals(expectedTwoList.get(i).getId(), emptyGraphOut.get(i).getId());
            assertEquals(expectedTwoList.get(i).getScore(), emptyGraphOut.get(i).getScore(), 1e-12);
            assertEquals(expectedTwoList.get(i).getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE),
                    emptyGraphOut.get(i).getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
        }

        retConfig.setGraphEnabled(false);
        org.mockito.Mockito.clearInvocations(mockGraph);
        List<Document> disabledGraphOut = selectorAll.retrieve("how does flow work", QueryIntent.UNKNOWN, repoId, RetrievalStrategy.HYBRID);
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never()).expandConnectedNodes(any(), any(), any(), any());
        assertEquals(expectedTwoList.size(), disabledGraphOut.size());
        for (int i = 0; i < expectedTwoList.size(); i++) {
            assertEquals(expectedTwoList.get(i).getScore(), disabledGraphOut.get(i).getScore(), 1e-12);
        }

        retConfig.setGraphEnabled(true);
        retConfig.setGraphWeight(QueryIntent.UNKNOWN, 0.0);
        List<Document> zeroWeightOut = selectorAll.retrieve("how does flow work", QueryIntent.UNKNOWN, repoId, RetrievalStrategy.HYBRID);
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never()).expandConnectedNodes(any(), any(), any(), any());
        assertEquals(expectedTwoList.size(), zeroWeightOut.size());
        for (int i = 0; i < expectedTwoList.size(); i++) {
            assertEquals(expectedTwoList.get(i).getScore(), zeroWeightOut.get(i).getScore(), 1e-12);
        }
    }

    @Test
    @DisplayName("Caller topK propagates through RetrievalServiceImpl and 3-list RRF preserves consensus hits at small rawTopK")
    void testCallerTopKPropagationAndThreeListPoolPreservesConsensusHits() {
        String repoId = "repo-topk";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setGraphEnabled(true);
        retConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        retConfig.setMaxCandidateDepth(100);
        TestLuceneStore lucene = new TestLuceneStore(retConfig);

        List<Document> fiftyDocs = new ArrayList<>();
        for (int i = 1; i <= 50; i++) {
            fiftyDocs.add(Document.builder()
                    .id("doc-" + i)
                    .text("void method" + i + "() {}")
                    .metadata(Map.of(
                            "repositoryId", repoId, "type", "METHOD", "chunkId", "C_" + i,
                            "elementName", "method" + i, "filePath", "F" + i + ".java",
                            "startLine", i * 10, "endLine", i * 10 + 5))
                    .score(1.0 - (i * 0.005))
                    .build());
        }
        List<Document> graphExtras = new ArrayList<>();
        List<com.shravan.astra.model.graph.GraphTraversalHit> graphHits = new ArrayList<>();
        List<String> graphIds = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            String gid = "gdoc-" + i;
            graphIds.add(gid);
            graphExtras.add(Document.builder()
                    .id(gid)
                    .text("void graph" + i + "() {}")
                    .metadata(Map.of(
                            "repositoryId", repoId, "type", "METHOD", "chunkId", "CG_" + i,
                            "elementName", "graph" + i, "filePath", "G" + i + ".java",
                            "startLine", i * 10, "endLine", i * 10 + 5))
                    .build());
            graphHits.add(new com.shravan.astra.model.graph.GraphTraversalHit(
                    gid, 0.95 - (i * 0.05), 1, null, List.of()));
        }

        testVectorStore.defaultSearchResults = fiftyDocs;
        lucene.defaultSearchResults = fiftyDocs;

        JdbcTemplate jdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql != null && sql.contains("WHERE id::text = ANY (?)")) {
                    return (List<T>) graphExtras;
                }
                return super.query(sql, args, rowMapper);
            }
        };

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen1", "gen1"),
                        graphIds, graphHits));

        RetrievalStrategySelector realSelector = new RetrievalStrategySelector(
                testVectorStore, jdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        com.shravan.astra.service.impl.RetrievalServiceImpl service =
                new com.shravan.astra.service.impl.RetrievalServiceImpl(
                        new QueryIntentClassifier(),
                        realSelector,
                        new RetrievalReranker(config),
                        symbolExtractor,
                        config,
                        retConfig,
                        List.of(new RetrievalReranker(config)));

        // 1. Caller topK = 50 (> configured rawTopK = 10 for METHOD) propagates through RetrievalServiceImpl
        RetrievalService.RetrievalDiagnostics diag50 = service.retrieveWithDiagnostics(
                "explain workflow", 50, repoId,
                com.shravan.astra.dto.request.ChatMode.EXPLAIN_METHOD,
                RetrievalStrategy.HYBRID, "heuristic");
        assertEquals(50, testVectorStore.lastSearchRequest.getTopK(),
                "Dense branch must fetch caller topK=50 instead of rawTopK=10");
        assertEquals(50, lucene.lastTopK,
                "Sparse branch must fetch caller topK=50 instead of rawTopK=10");
        assertEquals(54, diag50.rawDocuments().size(),
                "All 50 dense/sparse consensus hits + 4 graph hits must survive 3-list RRF");

        // Subsequent default call must NOT see stale requestedTopKOverride from ThreadLocal
        realSelector.retrieve("explain workflow", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID);
        assertEquals(config.getRawTopK(QueryIntent.METHOD), testVectorStore.lastSearchRequest.getTopK(),
                "ThreadLocal requestedTopKOverride must not leak across calls");

        // 2. Small configured rawTopK + 4 disjoint graph hits preserves all consensus hits
        RetrievalConfig smallRetConfig = new RetrievalConfig();
        smallRetConfig.setSparseEnabled(true);
        smallRetConfig.setGraphEnabled(true);
        smallRetConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        IntentRetrievalConfig smallIntentConfig = new IntentRetrievalConfig() {
            @Override public int getFinalTopK(QueryIntent intent) { return 2; }
            @Override public int getRawTopK(QueryIntent intent) { return 4; }
            @Override public double getSimilarityThreshold() { return 0.5; }
        };
        TestLuceneStore smallLucene = new TestLuceneStore(smallRetConfig);
        smallLucene.defaultSearchResults = fiftyDocs.subList(0, 4);
        RetrievalStrategySelector smallPoolSelector = new RetrievalStrategySelector(
                testVectorStore, jdbc, symbolExtractor, smallIntentConfig, archBuilder,
                new ObjectMapper(), Runnable::run, smallLucene, new ReciprocalRankFusion(smallRetConfig),
                smallRetConfig, null, null, null, mockGraph);
        List<Document> smallPool = smallPoolSelector.retrieve(
                "explain workflow", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID);
        assertEquals(8, smallPool.size(),
                "Graph hits must expand pool at small rawTopK=4 rather than evicting top dense/sparse consensus hits");
        for (int i = 1; i <= 4; i++) {
            String expectedId = "doc-" + i;
            assertTrue(smallPool.stream().anyMatch(d -> expectedId.equals(d.getId())),
                    "Top consensus hit " + expectedId + " must not be evicted by graph hits");
        }

        // 3. Respects maxCandidateDepth bound when requestedTopK exceeds it
        retConfig.setMaxCandidateDepth(30);
        List<Document> capped = realSelector.retrieve(
                "explain workflow", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID, 50);
        assertEquals(30, testVectorStore.lastSearchRequest.getTopK());
        assertEquals(30, capped.size(), "Effective limit must stay bounded by maxCandidateDepth");
    }

    @Test
    @DisplayName("Degraded dense/sparse + SQL exact fallback and concurrent topK calls stay isolated without ThreadLocal leakage")
    void testDegradedBranchesWithSqlAndGraphAndConcurrentTopKIsolation() throws Exception {
        String repoId = "repo-degraded-conc";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setGraphEnabled(true);
        retConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        TestLuceneStore lucene = new TestLuceneStore(retConfig);

        List<Document> manyDocs = new ArrayList<>();
        for (int i = 1; i <= 30; i++) {
            manyDocs.add(Document.builder()
                    .id("s-" + i)
                    .text("void step" + i + "() {}")
                    .metadata(Map.of(
                            "repositoryId", repoId, "type", "METHOD", "chunkId", "CS_" + i,
                            "elementName", "step" + i, "filePath", "S" + i + ".java",
                            "startLine", i * 10, "endLine", i * 10 + 5))
                    .score(0.9 - (i * 0.01))
                    .build());
        }
        Document sqlDoc = Document.builder()
                .id("sql-exact")
                .text("void okMethod() {}")
                .metadata(Map.of(
                        "repositoryId", repoId, "type", "METHOD", "chunkId", "C_SQLEXACT",
                        "elementName", "okMethod", "filePath", "Sql.java", "startLine", 1, "endLine", 5))
                .build();
        Document graphDoc = Document.builder()
                .id("graph-neigh")
                .text("void neigh() {}")
                .metadata(Map.of(
                        "repositoryId", repoId, "type", "METHOD", "chunkId", "C_GN",
                        "elementName", "neigh", "filePath", "Graph.java", "startLine", 1, "endLine", 5))
                .build();

        VectorStore failingDense = mock(VectorStore.class);
        when(failingDense.similaritySearch(any(SearchRequest.class)))
                .thenThrow(new RuntimeException("pgvector offline"));
        lucene.defaultSearchResults = List.of(manyDocs.get(0));

        JdbcTemplate jdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql != null && sql.contains("WHERE id::text = ANY (?)")) {
                    return (List<T>) List.of(graphDoc);
                }
                if (sql != null && (sql.contains("metadata->>'methodName' = ?") || sql.contains("metadata->>'elementName' = ?"))) {
                    return (List<T>) List.of(sqlDoc);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen1", "gen1"),
                        List.of("graph-neigh"),
                        List.of(new com.shravan.astra.model.graph.GraphTraversalHit(
                                "graph-neigh", 0.88, 1, null, List.of()))));

        RetrievalStrategySelector degradedSqlSelector = new RetrievalStrategySelector(
                failingDense, jdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        List<Document> degradedOut = degradedSqlSelector.retrieve("okMethod()", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID);
        assertEquals(3, degradedOut.size(), "SQL exact match, sparse survivor, and graph neighbor must all be returned");
        assertTrue(degradedOut.stream().allMatch(d ->
                RetrievalConstants.STATUS_DEGRADED_DENSE_FAILED.equals(
                        d.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS))),
                "All returned documents including SQL exact matches must carry DEGRADED_DENSE_FAILED status");

        // Concurrent queries with differing caller topK on shared executor must remain isolated
        testVectorStore.defaultSearchResults = manyDocs;
        lucene.defaultSearchResults = manyDocs;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            RetrievalStrategySelector concSelector = new RetrievalStrategySelector(
                    testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                    new ObjectMapper(), pool, lucene, new ReciprocalRankFusion(retConfig),
                    retConfig, null, null, null, null);
            var f25 = callers.submit(() -> concSelector.retrieveWithOutcome(
                    "how flow works", QueryIntent.UNKNOWN, repoId, RetrievalStrategy.HYBRID, 25));
            var f12 = callers.submit(() -> concSelector.retrieveWithOutcome(
                    "how flow works", QueryIntent.UNKNOWN, repoId, RetrievalStrategy.HYBRID, 12));

            RetrievalStrategySelector.RetrievalOutcome out25 = f25.get(5, java.util.concurrent.TimeUnit.SECONDS);
            RetrievalStrategySelector.RetrievalOutcome out12 = f12.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(25, out25.documents().size());
            assertEquals(config.getRawTopK(QueryIntent.UNKNOWN), out12.documents().size());
            assertNull(concSelector.consumeLastGraphOutcome(), "Caller ThreadLocal must remain clean after retrieveWithOutcome");
        } finally {
            callers.shutdownNow();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Graph hydration uses native UUID PK predicate (= ANY (?::uuid[])), skips non-UUID IDs on relational DataSource, and enforces generation checks")
    void testGraphHydrationNativeUuidLookupAndNonUuidHandling() throws Exception {
        String repoId = "repo-uuid-hydrate";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(false);
        retConfig.setGraphEnabled(true);
        retConfig.setGraphWeight(QueryIntent.WORKFLOW, 0.5);

        String validUuid1 = UUID.randomUUID().toString();
        String validUuid2MismatchGen = UUID.randomUUID().toString();
        String nonUuidId = "not-a-uuid-id";

        Document validDoc = Document.builder()
                .id(validUuid1)
                .text("void target() {}")
                .metadata(Map.of(
                        "repositoryId", repoId, "type", "METHOD", "chunkId", "C_VALID",
                        "generationId", "gen-live", "filePath", "Target.java", "startLine", 1, "endLine", 5))
                .build();
        Document staleGenDoc = Document.builder()
                .id(validUuid2MismatchGen)
                .text("void stale() {}")
                .metadata(Map.of(
                        "repositoryId", repoId, "type", "METHOD", "chunkId", "C_STALE",
                        "generationId", "gen-old", "filePath", "Stale.java", "startLine", 1, "endLine", 5))
                .build();

        List<String> capturedSql = new ArrayList<>();
        List<Object[]> capturedArgs = new ArrayList<>();
        javax.sql.DataSource mockDs = mock(javax.sql.DataSource.class);
        JdbcTemplate relationalLikeJdbc = new TestJdbcTemplate() {
            @Override
            public javax.sql.DataSource getDataSource() {
                return mockDs;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                capturedSql.add(sql);
                capturedArgs.add(args);
                if (sql != null && sql.contains("WHERE id = ANY (?::uuid[])")) {
                    return (List<T>) List.of(validDoc, staleGenDoc);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        testVectorStore.defaultSearchResults = List.of(Document.builder()
                .id(UUID.randomUUID().toString())
                .text("void seed() {}")
                .metadata(Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "C_SEED",
                        "filePath", "Seed.java", "startLine", 1, "endLine", 5))
                .score(0.9)
                .build());

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen-live", "gen-live"),
                        List.of(validUuid1, validUuid2MismatchGen, nonUuidId),
                        List.of(
                                new com.shravan.astra.model.graph.GraphTraversalHit(validUuid1, 0.9, 1, null, List.of()),
                                new com.shravan.astra.model.graph.GraphTraversalHit(validUuid2MismatchGen, 0.85, 1, null, List.of()),
                                new com.shravan.astra.model.graph.GraphTraversalHit(nonUuidId, 0.8, 1, null, List.of()))));

        RetrievalStrategySelector selectorUuid = new RetrievalStrategySelector(
                testVectorStore, relationalLikeJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, null, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        List<Document> out = selectorUuid.retrieve("seed workflow", QueryIntent.WORKFLOW, repoId, RetrievalStrategy.HYBRID);
        assertTrue(out.stream().anyMatch(d -> validUuid1.equals(d.getId())),
                "Valid matching-generation UUID graph hit must be hydrated");
        assertFalse(out.stream().anyMatch(d -> validUuid2MismatchGen.equals(d.getId())),
                "requiredGen mismatch must still exclude stale vector_store doc");

        String hydrationSql = capturedSql.stream()
                .filter(s -> s != null && s.contains("code_graph_nodes"))
                .findFirst()
                .orElseThrow();
        assertTrue(hydrationSql.contains("WHERE id = ANY (?::uuid[])"),
                "Hydration must use native UUID PK predicate instead of id::text = ANY (?): " + hydrationSql);
        assertFalse(hydrationSql.contains("WHERE id::text = ANY (?)"),
                "Hydration must never defeat PK index with id::text = ANY (?): " + hydrationSql);
        assertTrue(hydrationSql.contains("AND EXISTS (SELECT 1 FROM code_graph_nodes n WHERE n.repository_id = ? AND n.generation_id = ?"),
                "Hydration must preserve code_graph_nodes EXISTS generation check");

        Object[] bindArgs = capturedArgs.get(capturedSql.indexOf(hydrationSql));
        String[] boundUuids = assertInstanceOf(String[].class, bindArgs[0]);
        assertEquals(List.of(validUuid1, validUuid2MismatchGen), Arrays.asList(boundUuids),
                "Only parsed valid UUIDs must be bound into ?::uuid[], safely skipping non-UUID IDs");

        // When only non-UUID IDs exist against a real relational DataSource, skip cleanly without querying id::text = ANY (?)
        capturedSql.clear();
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen-live", "gen-live"),
                        List.of(nonUuidId),
                        List.of(new com.shravan.astra.model.graph.GraphTraversalHit(nonUuidId, 0.8, 1, null, List.of()))));
        selectorUuid.retrieve("seed workflow", QueryIntent.WORKFLOW, repoId, RetrievalStrategy.HYBRID);
        assertTrue(capturedSql.stream().noneMatch(s -> s != null && s.contains("WHERE id::text = ANY (?)")),
                "Relational DataSource must never run id::text = ANY (?) scan on non-UUID IDs");
    }

    @Test
    @DisplayName("(a) WORKFLOW graph traversal excludes lookupClassMembers and FIELD chunks while retaining high-signal dense/sparse and exact seeds")
    void testWorkflowGraphSeedingExcludesClassMembersAndFields() throws Exception {
        String repoId = "repo-wf-seeds";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setGraphEnabled(true);
        retConfig.setGraphMaxCandidates(20);
        retConfig.setGraphMaxTier(2);
        retConfig.setIndexDir(tempDir.resolve("wf-seed-lucene").toString());

        LuceneGenerationStore lucene = new LuceneGenerationStore(
                retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));
        var sess = lucene.stageGeneration(repoId);
        String genId = sess.getGenerationName();

        List<Document> denseHits = new ArrayList<>();
        List<Document> sparseDocs = new ArrayList<>();
        // Top-15 dense hits (1 FIELD at index 0 plus 14 METHOD hits) -> graph seeds must exclude FIELD and cap per branch
        denseHits.add(Document.builder().id("dense-field-0").text("ParseProblem field;")
                .metadata(Map.of("repositoryId", repoId, "type", "FIELD", "chunkId", "D_F0",
                        "className", "ParseProblem", "elementName", "problem", "generationId", genId))
                .score(0.95).build());
        for (int i = 1; i <= 20; i++) {
            Document d = Document.builder().id("dense-" + i).text("void ParseProblemStep" + i + "() {}")
                    .metadata(Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "D_" + i,
                            "className", "ParseResult", "elementName", "step" + i, "generationId", genId))
                    .score(0.90 - i * 0.01).build();
            denseHits.add(d);
            sparseDocs.add(Document.builder().id("sparse-" + i).text("ParseProblem ParseResult sparseStep" + i)
                    .metadata(Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "S_" + i,
                            "className", "SourceRoot", "elementName", "sparseStep" + i, "generationId", genId))
                    .build());
        }
        sparseDocs.add(0, Document.builder().id("sparse-field-0").text("ParseProblem sparseField;")
                .metadata(Map.of("repositoryId", repoId, "type", "FIELD", "chunkId", "S_F0",
                        "className", "ParseProblem", "elementName", "sparseField", "generationId", genId))
                .build());
        sess.writeDocuments(sparseDocs);
        lucene.publishGeneration(sess);

        testVectorStore.defaultSearchResults = denseHits;

        Document exactDecl = Document.builder().id("exact-decl-1").text("class ParseProblem {}")
                .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "chunkId", "EX_DECL",
                        "className", "ParseProblem", "elementName", "ParseProblem", "generationId", genId))
                .build();
        Document memberHelper = Document.builder().id("member-helper-99").text("void unrelatedMember() {}")
                .metadata(Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "MEM_99",
                        "className", "ParseProblem", "elementName", "unrelatedMember", "generationId", genId))
                .build();

        JdbcTemplate wfJdbc = new TestJdbcTemplate() {
            @Override
            public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
                return List.of();
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql != null && sql.contains("elementName") && sql.contains("className")) {
                    return (List<T>) List.of(exactDecl);
                }
                if (sql != null && sql.contains("IN ('METHOD', 'CONSTRUCTOR')")) {
                    return (List<T>) List.of(memberHelper);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        List<String> capturedSeeds = new ArrayList<>();
        com.shravan.astra.model.graph.GraphTraversalOptions[] capturedOpts = new com.shravan.astra.model.graph.GraphTraversalOptions[1];
        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenAnswer(inv -> {
                    Collection<String> seeds = inv.getArgument(1);
                    capturedSeeds.addAll(seeds);
                    capturedOpts[0] = inv.getArgument(3);
                    return new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                            com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gg1", genId),
                            List.of(), List.of());
                });

        RetrievalStrategySelector wfSelector = new RetrievalStrategySelector(
                testVectorStore, wfJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        wfSelector.retrieve("How are ParseProblem instances collected during parsing?",
                QueryIntent.WORKFLOW, repoId, RetrievalStrategy.HYBRID, 50);

        assertFalse(capturedSeeds.isEmpty());
        assertTrue(capturedSeeds.contains("exact-decl-1"), "Exact symbol declaration must seed WORKFLOW graph traversal");
        assertTrue(capturedSeeds.contains("dense-1"), "Top dense hit must seed WORKFLOW graph traversal");
        assertFalse(capturedSeeds.contains("member-helper-99"),
                "Broad lookupClassMembers helper must NOT seed WORKFLOW graph traversal");
        assertFalse(capturedSeeds.contains("dense-field-0"),
                "Dense FIELD chunk must be excluded from WORKFLOW graph seeds");
        assertFalse(capturedSeeds.contains("sparse-field-0"),
                "Sparse FIELD chunk must be excluded from WORKFLOW graph seeds");
        assertFalse(capturedSeeds.contains("dense-20"),
                "Tail dense hits beyond top-12 per branch must be excluded from WORKFLOW graph seeds");

        assertNotNull(capturedOpts[0]);
        assertTrue(capturedOpts[0].maxCandidates() <= 12,
                "WORKFLOW graph traversal budget must be capped <= 12 even when configuredMaxCandidates=20");
        assertEquals(1, capturedOpts[0].maxTier(),
                "WORKFLOW graph traversal must restrict edges to edge_tier <= 1");
        assertEquals(com.shravan.astra.model.graph.EdgeTraversalProfile.WORKFLOW_FLOW, capturedOpts[0].profile());
    }

    @Test
    @DisplayName("(a)(b) Selective CLASS/METHOD 1-hop graph expansion activates for behavioral/interface queries while pure definition queries stay SKIPPED_BY_INTENT")
    void testSelectiveClassAndMethodGraphExpansionAndSkippedDefinitions() {
        String repoId = "repo-selective-cm";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setGraphEnabled(true);
        retConfig.setSparseEnabled(false);
        assertEquals(0.0, retConfig.getGraphWeight(QueryIntent.CLASS), 1e-9);
        assertEquals(0.0, retConfig.getGraphWeight(QueryIntent.METHOD), 1e-9);

        Document abstractNodeDoc = Document.builder().id("node-abs").text("public abstract class Node {}")
                .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "chunkId", "C_NODE",
                        "className", "Node", "elementName", "Node", "modifiers", List.of("public", "abstract")))
                .score(0.92).build();
        Document typeSolverDoc = Document.builder().id("ts-iface").text("public interface TypeSolver {}")
                .metadata(Map.of("repositoryId", repoId, "type", "INTERFACE", "chunkId", "C_TS",
                        "className", "TypeSolver", "elementName", "TypeSolver", "modifiers", List.of("public")))
                .score(0.91).build();
        Document combinedTsDoc = Document.builder().id("ts-impl").text("class CombinedTypeSolver implements TypeSolver { ResolvedReferenceTypeDeclaration tryToSolveType() {} }")
                .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "chunkId", "C_CTS",
                        "className", "CombinedTypeSolver", "elementName", "CombinedTypeSolver"))
                .build();

        testVectorStore.defaultSearchResults = List.of(abstractNodeDoc, typeSolverDoc);

        JdbcTemplate selectiveJdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql != null && sql.contains("WHERE id::text = ANY (?)")) {
                    return (List<T>) List.of(combinedTsDoc);
                }
                if (sql != null && sql.contains("metadata->>'className' = ?")) {
                    Object sym = (args != null && args.length > 0) ? args[0] : null;
                    if ("Node".equals(sym)) return (List<T>) List.of(abstractNodeDoc);
                    if ("TypeSolver".equals(sym)) return (List<T>) List.of(typeSolverDoc);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        List<com.shravan.astra.model.graph.GraphTraversalOptions> recordedOpts = new ArrayList<>();
        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(),
                any(com.shravan.astra.model.graph.GraphTraversalOptions.class)))
                .thenAnswer(inv -> {
                    recordedOpts.add(inv.getArgument(3));
                    return new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                            com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen-sel", "gen-sel"),
                            List.of("ts-impl"),
                            List.of(new com.shravan.astra.model.graph.GraphTraversalHit(
                                    "ts-impl", 0.90, 1, null, List.of("CombinedTypeSolver -[IMPLEMENTS]-> TypeSolver"))));
                });

        RetrievalStrategySelector sel = new RetrievalStrategySelector(
                testVectorStore, selectiveJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, null, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, mockGraph);

        // (a) Pure definition/location queries Q01-Q05 -> SKIPPED_BY_INTENT with 0 graph calls (even abstract Node!)
        for (String pureDef : List.of(
                "Where is LexicalPreservingPrinter implemented?",
                "Explain Node class responsibilities",
                "Which class represents a compilation unit in JavaParser?",
                "Where is MethodDeclaration located?",
                "What is ClassOrInterfaceDeclaration?")) {
            RetrievalStrategySelector.RetrievalOutcome out = sel.retrieveWithOutcome(
                    pureDef, QueryIntent.CLASS, repoId, RetrievalStrategy.HYBRID);
            assertEquals("SKIPPED_BY_INTENT", out.graphOutcome().coherence().status(),
                    "Pure definition query must stay SKIPPED_BY_INTENT: " + pureDef);
        }
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never())
                .expandConnectedNodes(any(), any(), any(), any());
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(1))
                .warmActiveGenerationAsync(repoId);

        // (b1) Interface CLASS query Q38 ("Explain type resolution logic in TypeSolver") -> 1-hop, tier=1, maxCandidates=6, HIERARCHY, fused via RRF
        RetrievalStrategySelector.RetrievalOutcome q38 = sel.retrieveWithOutcome(
                "Explain type resolution logic in TypeSolver", QueryIntent.CLASS, repoId, RetrievalStrategy.HYBRID);
        assertEquals("COHERENT", q38.graphOutcome().coherence().status());
        assertTrue(q38.documents().stream().anyMatch(d -> "ts-impl".equals(d.getId())),
                "1-hop IMPLEMENTS neighbor CombinedTypeSolver must enter Q38 fused candidates");
        Document fusedImpl = q38.documents().stream().filter(d -> "ts-impl".equals(d.getId())).findFirst().orElseThrow();
        assertNotNull(fusedImpl.getMetadata().get(RetrievalConstants.METADATA_RRF_SCORE),
                "Selective CLASS graph hit must receive non-zero conservative 3-list RRF score");

        // (b2) Behavioral CLASS query Q31 ("Where is ParseProblemException defined and when is it thrown?") -> CALLERS
        RetrievalStrategySelector.RetrievalOutcome q31 = sel.retrieveWithOutcome(
                "Where is ParseProblemException defined and when is it thrown?", QueryIntent.CLASS, repoId, RetrievalStrategy.HYBRID);
        assertEquals("COHERENT", q31.graphOutcome().coherence().status());

        // (b3) Behavioral METHOD query Q39 ("How does MethodCallExpr compute its argument types?") -> WORKFLOW_FLOW
        RetrievalStrategySelector.RetrievalOutcome q39 = sel.retrieveWithOutcome(
                "How does MethodCallExpr compute its argument types?", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID);
        assertEquals("COHERENT", q39.graphOutcome().coherence().status());

        assertEquals(3, recordedOpts.size());
        // Issue #106: confident bound structural queries on CLASS/METHOD promote to full 2-hop structural policy
        // (workflow clauses stay Tier 1, relationship clauses allow Tier 2, candidates <= 12).
        for (var opts : recordedOpts) {
            assertEquals(2, opts.maxHops(), "Promoted bound structural query must use 2-hop traversal");
            assertTrue(opts.maxCandidates() <= 12, "Promoted bound structural query must cap maxCandidates <= 12");
        }
        assertEquals(1, recordedOpts.get(0).maxTier(), "Workflow clause keeps maxTier <= 1");
        assertEquals(2, recordedOpts.get(1).maxTier(), "CALLERS clause promotes to maxTier == 2");
        assertEquals(1, recordedOpts.get(2).maxTier(), "Workflow clause keeps maxTier <= 1");
        assertEquals(com.shravan.astra.model.graph.EdgeTraversalProfile.HIERARCHY, recordedOpts.get(0).profile());
        assertEquals(com.shravan.astra.model.graph.EdgeTraversalProfile.CALLERS, recordedOpts.get(1).profile());
        assertEquals(com.shravan.astra.model.graph.EdgeTraversalProfile.WORKFLOW_FLOW, recordedOpts.get(2).profile());
        assertEquals(0.0, retConfig.getGraphWeight(QueryIntent.CLASS), 1e-9,
                "Plan-driven activation must not mutate shared RetrievalConfig graph weight");

        // (c) "method implementation" (Q09 style) must stay SKIPPED_BY_INTENT and FIELD/src/test seeds must be excluded
        RetrievalStrategySelector.RetrievalOutcome q09 = sel.retrieveWithOutcome(
                "Explain findAll() method implementation", QueryIntent.METHOD, repoId, RetrievalStrategy.HYBRID);
        assertEquals("SKIPPED_BY_INTENT", q09.graphOutcome().coherence().status(),
                "'method implementation' must NOT trigger selective hierarchy/graph expansion");

        // Verify combineGraphSeeds filters FIELD & src/test documents across non-WORKFLOW intents too
        @SuppressWarnings("unchecked")
        List<String>[] relSeedCapture = new List[1];
        com.shravan.astra.graph.CodeGraphService seedSpyGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(seedSpyGraph.expandConnectedNodes(org.mockito.ArgumentMatchers.eq(repoId), any(), any(), any()))
                .thenAnswer(inv -> {
                    relSeedCapture[0] = inv.getArgument(1);
                    return new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                            com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen-rel", "gen-rel"),
                            List.of(), List.of());
                });
        Document prodClass = Document.builder().id("prod-1").text("class Node {}")
                .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "className", "Node", "elementName", "Node",
                        "filePath", "javaparser-core/src/main/java/com/github/javaparser/ast/Node.java"))
                .score(0.95).build();
        Document fieldNoise = Document.builder().id("field-noise").text("Node node;")
                .metadata(Map.of("repositoryId", repoId, "type", "FIELD", "className", "Wrapper", "elementName", "node",
                        "filePath", "javaparser-core/src/main/java/Wrapper.java"))
                .score(0.94).build();
        Document testFixture = Document.builder().id("test-fixture").text("class NodeTest {}")
                .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "className", "NodeTest", "elementName", "NodeTest",
                        "filePath", "javaparser-core-testing/src/test/java/NodeTest.java"))
                .score(0.93).build();
        testVectorStore.defaultSearchResults = List.of(prodClass, fieldNoise, testFixture);
        RetrievalStrategySelector relSel = new RetrievalStrategySelector(
                testVectorStore, selectiveJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, null, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, seedSpyGraph);
        relSel.retrieveWithOutcome("Which classes extend Node?", QueryIntent.RELATIONSHIP, repoId, RetrievalStrategy.HYBRID);
        assertNotNull(relSeedCapture[0]);
        assertTrue(relSeedCapture[0].contains("prod-1"));
        assertFalse(relSeedCapture[0].contains("field-noise"), "FIELD chunk must be excluded from RELATIONSHIP seeds");
        assertFalse(relSeedCapture[0].contains("test-fixture"), "src/test/ chunk must be excluded from RELATIONSHIP seeds");
    }

    @Test
    @DisplayName("Non-WORKFLOW seeds bound to 8+8 prioritizing extraSeeds & consensus, RELATIONSHIP maxCandidates<=12, selective skips concrete/unmatched queries")
    void testBoundedNonWorkflowSeedsRelationshipCapAndSelectiveExplicitMention() {
        String repoId = "repo-bounded-seeds";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setGraphEnabled(true);
        retConfig.setSparseEnabled(true);
        assertEquals(0.32, retConfig.getGraphWeight(QueryIntent.RELATIONSHIP), 1e-9);

        TestVectorStore vs = new TestVectorStore();
        TestLuceneStore ls = new TestLuceneStore(retConfig);
        List<Document> dense = new ArrayList<>();
        List<Document> sparse = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            dense.add(Document.builder().id("d-" + i).text("class Dense" + i + " {}")
                    .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "className", "Dense" + i,
                            "filePath", "src/main/java/Dense" + i + ".java"))
                    .score(0.95 - i * 0.01).build());
            sparse.add(Document.builder().id("s-" + i).text("class Sparse" + i + " {}")
                    .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "className", "Sparse" + i,
                            "filePath", "src/main/java/Sparse" + i + ".java"))
                    .score(10.0 - i * 0.2).build());
        }
        // Dual-channel consensus doc appearing late (rank 12 dense, rank 12 sparse) must still be prioritized into top-8 seeds
        Document dualLate = Document.builder().id("dual-late").text("class DualLate {}")
                .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "className", "DualLate",
                        "filePath", "src/main/java/DualLate.java"))
                .score(0.75).build();
        dense.set(11, dualLate);
        sparse.set(11, dualLate);
        vs.defaultSearchResults = dense;
        ls.defaultSearchResults = sparse;

        Document extraSeed = Document.builder().id("extra-sym").text("class ExtraTarget {}")
                .metadata(Map.of("repositoryId", repoId, "type", "CLASS", "className", "ExtraTarget", "elementName", "ExtraTarget",
                        "filePath", "src/main/java/ExtraTarget.java"))
                .build();
        TestJdbcTemplate seedJdbc = new TestJdbcTemplate();
        seedJdbc.defaultClassResponse = List.of(extraSeed);

        List<List<String>> capturedSeeds = new ArrayList<>();
        List<com.shravan.astra.model.graph.GraphTraversalOptions> capturedOpts = new ArrayList<>();
        com.shravan.astra.graph.CodeGraphService spyGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(spyGraph.expandConnectedNodes(org.mockito.ArgumentMatchers.eq(repoId), any(), any(), any()))
                .thenAnswer(inv -> {
                    capturedSeeds.add(inv.getArgument(1));
                    capturedOpts.add(inv.getArgument(3));
                    return new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                            com.shravan.astra.model.graph.GraphCoherenceResult.coherent("gen-b", "gen-b"),
                            List.of(), List.of());
                });

        RetrievalStrategySelector sel = new RetrievalStrategySelector(
                vs, seedJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, ls, new ReciprocalRankFusion(retConfig),
                retConfig, null, null, null, spyGraph);

        sel.retrieveWithOutcome("How does ExtraTarget interact with callers?", QueryIntent.RELATIONSHIP, repoId, RetrievalStrategy.HYBRID);
        assertEquals(1, capturedSeeds.size());
        List<String> relSeeds = capturedSeeds.get(0);
        assertTrue(relSeeds.contains("extra-sym"), "extraSeeds must be prioritized");
        assertTrue(relSeeds.contains("dual-late"), "Dual-channel consensus doc must be prioritized inside bounded branch seeds");
        assertTrue(relSeeds.size() <= 16, "RELATIONSHIP seeds must be bounded to extraSeeds + 8 dense + 8 sparse (deduped), got " + relSeeds.size());
        assertFalse(relSeeds.contains("d-15") || relSeeds.contains("s-15"), "Tail rank-15 docs must not launch graph expansion");
        assertTrue(capturedOpts.get(0).maxCandidates() <= 12,
                "RELATIONSHIP maxCandidates must be capped <= 12, got " + capturedOpts.get(0).maxCandidates());

        // Selective CLASS/METHOD must NOT trigger when querySymbols is empty or for concrete class localization even if abstract Node is in seedDocs
        Document abstractNode = Document.builder().id("abs-node").text("abstract class Node {}")
                .metadata(Map.of("type", "CLASS", "className", "Node", "elementName", "Node", "modifiers", List.of("abstract")))
                .build();
        Document concreteParser = Document.builder().id("cls-jp").text("class JavaParser {}")
                .metadata(Map.of("type", "CLASS", "className", "JavaParser", "elementName", "JavaParser", "modifiers", List.of("public")))
                .build();
        Document ifaceSolver = Document.builder().id("iface-ts").text("interface TypeSolver {}")
                .metadata(Map.of("type", "INTERFACE", "className", "TypeSolver", "elementName", "TypeSolver", "modifiers", List.of("public")))
                .build();

        assertFalse(RetrievalStrategySelector.shouldActivateSelectiveClassOrMethodGraph(
                        "how are syntax nodes structured", QueryIntent.CLASS, List.of(abstractNode), List.of()),
                "Empty querySymbols must not activate selective graph via abstract seed alone");
        assertFalse(RetrievalStrategySelector.shouldActivateSelectiveClassOrMethodGraph(
                        "Show JavaParser configuration fields", QueryIntent.CLASS, List.of(concreteParser, abstractNode), List.of("JavaParser")),
                "Concrete single-class localization query must not activate selective graph");
        assertFalse(RetrievalStrategySelector.shouldActivateSelectiveClassOrMethodGraph(
                        "Show JavaParser configuration fields", QueryIntent.CLASS, List.of(abstractNode), List.of("Node")),
                "Abstract seed matched only via querySymbols must stay off when neither named in query nor accompanied by hierarchy/caller cues");
        assertTrue(RetrievalStrategySelector.shouldActivateSelectiveClassOrMethodGraph(
                        "Show TypeSolver class members", QueryIntent.CLASS, List.of(ifaceSolver), List.of("TypeSolver")),
                "Explicitly named interface in query may activate selective graph");
        assertTrue(RetrievalStrategySelector.shouldActivateSelectiveClassOrMethodGraph(
                        "Show Node subclass options", QueryIntent.CLASS, List.of(abstractNode), List.of("Node")),
                "Explicitly named abstract type with hierarchy cue must activate selective graph");
    }

    @Test
    @DisplayName("no-graph parent mode isolates DENSE, SPARSE, and HYBRID from CallSiteIndexStore and CodeGraphService while preserving on-graph behavior")
    void testNoGraphIsolationVsOnGraphNonRegressionAcrossAllStrategies() {
        String repoId = "isolation-repo";
        Document denseDoc = new Document("dense-1", "class Caller { void a() {} }",
                Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "c-dense-1", "filePath", "src/main/java/Caller.java"));
        Document sparseDoc = new Document("sparse-1", "class Caller { void b() {} }",
                Map.of("repositoryId", repoId, "type", "METHOD", "chunkId", "c-sparse-1", "filePath", "src/main/java/Caller.java"));

        TestVectorStore vs = new TestVectorStore();
        vs.defaultSearchResults = List.of(denseDoc);
        RetrievalConfig rc = new RetrievalConfig();
        TestLuceneStore ls = new TestLuceneStore(rc);
        ls.defaultSearchResults = List.of(sparseDoc);

        com.shravan.astra.sparse.store.CallSiteIndexStore mockCallSites =
                mock(com.shravan.astra.sparse.store.CallSiteIndexStore.class);
        when(mockCallSites.inspectRepository(repoId)).thenReturn(
                new com.shravan.astra.sparse.store.CallSiteIndexStore.IndexInspection(
                        com.shravan.astra.sparse.store.CallSiteIndexStore.IndexStatus.READY,
                        repoId, "g1", "test_gen", 1, "rev-1", 1, "ready"));
        when(mockCallSites.search(org.mockito.ArgumentMatchers.eq(repoId), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(com.shravan.astra.sparse.store.CallSiteIndexStore.SearchResult.unavailable(
                        null,
                        new com.shravan.astra.sparse.store.CallSiteIndexStore.IndexInspection(
                                com.shravan.astra.sparse.store.CallSiteIndexStore.IndexStatus.READY,
                                repoId, "g1", "test_gen", 1, "rev-1", 1, "ready")));

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.warmActiveGenerationAsync(repoId))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
        when(mockGraph.expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(), any()))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.unavailable("No active graph generation"),
                        List.of(), List.of()));

        RetrievalStrategySelector isoSelector = new RetrievalStrategySelector(
                vs, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, ls, new ReciprocalRankFusion(rc),
                rc, null, null, mockCallSites, mockGraph);

        // 1. no-graph (graphEnabled=false): DENSE, SPARSE, and HYBRID must NOT touch CallSiteIndexStore or CodeGraphService
        rc.setGraphEnabled(false);
        rc.setCallSitesEnabled(true);
        rc.clearCallSitesEnabledOverride();
        for (RetrievalStrategy strat : List.of(RetrievalStrategy.DENSE, RetrievalStrategy.SPARSE, RetrievalStrategy.HYBRID)) {
            var outcome = isoSelector.retrieveWithOutcome(
                    "Who calls Node.accept()?", QueryIntent.RELATIONSHIP, repoId, strat);
            assertNotNull(outcome.documents());
            assertTrue(outcome.documents().stream().noneMatch(d -> {
                Object routes = d.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
                return routes != null && routes.toString().contains(RetrievalConstants.ROUTE_CALL_SITE);
            }), "no-graph mode must not emit call_site route docs for strategy " + strat);
        }
        org.mockito.Mockito.verifyNoInteractions(mockCallSites);
        org.mockito.Mockito.verifyNoInteractions(mockGraph);

        // 2. Ablation A6 exception: graphEnabled=false with explicit ThreadLocal callSitesEnabledOverride=TRUE still permits call-sites
        try {
            rc.setCallSitesEnabledOverride(Boolean.TRUE);
            isoSelector.retrieveWithOutcome(
                    "Who calls Node.accept()?", QueryIntent.RELATIONSHIP, repoId, RetrievalStrategy.HYBRID);
            org.mockito.Mockito.verify(mockCallSites, org.mockito.Mockito.times(1)).inspectRepository(repoId);
            org.mockito.Mockito.verifyNoInteractions(mockGraph);
        } finally {
            rc.clearCallSitesEnabledOverride();
        }

        // 3. on-graph (graphEnabled=true): DENSE, SPARSE, and HYBRID preserve pre-change call-site and graph-warming behavior
        org.mockito.Mockito.clearInvocations(mockCallSites, mockGraph);
        rc.setGraphEnabled(true);
        rc.setCallSitesEnabled(true);
        for (RetrievalStrategy strat : List.of(RetrievalStrategy.DENSE, RetrievalStrategy.SPARSE, RetrievalStrategy.HYBRID)) {
            isoSelector.retrieveWithOutcome(
                    "Who calls Node.accept()?", QueryIntent.RELATIONSHIP, repoId, strat);
        }
        org.mockito.Mockito.verify(mockCallSites, org.mockito.Mockito.times(3)).inspectRepository(repoId);
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.atLeastOnce()).warmActiveGenerationAsync(repoId);
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(1)).expandConnectedNodes(
                org.mockito.ArgumentMatchers.eq(repoId), any(), any(), any());

        // 4. Empty/unindexed real CallSiteIndexStore + CodeGraphService in no-graph mode: DENSE, SPARSE, HYBRID succeed cleanly
        com.shravan.astra.sparse.store.CallSiteIndexStore emptyCallSites =
                new com.shravan.astra.sparse.store.CallSiteIndexStore(tempDir.resolve("empty-call-sites"), ls);
        com.shravan.astra.repository.CodeGraphStore emptyGraphStore =
                mock(com.shravan.astra.repository.CodeGraphStore.class);
        com.shravan.astra.graph.CodeGraphService emptyGraphService =
                new com.shravan.astra.graph.CodeGraphService(
                        new com.shravan.astra.graph.CodeGraphExtractor(), emptyGraphStore, ls, rc);
        RetrievalStrategySelector emptyStoresSelector = new RetrievalStrategySelector(
                vs, testJdbcTemplate, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, ls, new ReciprocalRankFusion(rc),
                rc, null, null, emptyCallSites, emptyGraphService);
        try {
            rc.setGraphEnabled(false);
            rc.setCallSitesEnabled(true);
            for (RetrievalStrategy strat : List.of(RetrievalStrategy.DENSE, RetrievalStrategy.SPARSE, RetrievalStrategy.HYBRID)) {
                var outcome = emptyStoresSelector.retrieveWithOutcome(
                        "Who calls Node.accept()?", QueryIntent.RELATIONSHIP, repoId, strat);
                assertNotNull(outcome.documents());
                assertNull(outcome.graphOutcome());
            }
            org.mockito.Mockito.verifyNoInteractions(emptyGraphStore);
        } finally {
            emptyCallSites.close();
        }
    }

    @Test
    @DisplayName("preparePlan binds lowercase members only when named owner declarations support them, counts distinct declarations, and ranks exact overloads first")
    void testPreparePlanLowercaseMembersDistinctCountsAndQualifiedOverloadLookup() {
        String repoId = "plan-repo";
        Document lppSetup = new Document("lpp-setup", "void setup(Node n) {}", Map.of(
                "repositoryId", repoId, "type", "METHOD",
                "packageName", "com.github.javaparser.printer.lexicalpreservation",
                "className", "LexicalPreservingPrinter", "elementName", "setup", "methodName", "setup",
                "identityKey", "setup(com.github.javaparser.ast.Node)",
                "filePath", "src/main/java/com/github/javaparser/printer/lexicalpreservation/LexicalPreservingPrinter.java"));
        Document lppPrint = new Document("lpp-print", "String print(Node n) {}", Map.of(
                "repositoryId", repoId, "type", "METHOD",
                "packageName", "com.github.javaparser.printer.lexicalpreservation",
                "className", "LexicalPreservingPrinter", "elementName", "print", "methodName", "print",
                "identityKey", "print(com.github.javaparser.ast.Node)",
                "filePath", "src/main/java/com/github/javaparser/printer/lexicalpreservation/LexicalPreservingPrinter.java"));
        Document parseString = new Document("jp-parse-str", "ParseResult parse(String code) {}", Map.of(
                "repositoryId", repoId, "type", "METHOD",
                "className", "JavaParser", "elementName", "parse", "methodName", "parse",
                "identityKey", "parse(java.lang.String)",
                "filePath", "src/main/java/com/github/javaparser/JavaParser.java"));
        Document parseReader = new Document("jp-parse-reader", "ParseResult parse(Reader r) {}", Map.of(
                "repositoryId", repoId, "type", "METHOD",
                "className", "JavaParser", "elementName", "parse", "methodName", "parse",
                "identityKey", "parse(java.io.Reader)",
                "filePath", "src/main/java/com/github/javaparser/JavaParser.java"));

        TestJdbcTemplate planJdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql.contains("LexicalPreservingPrinter") || (args != null && args.length > 1
                        && ("LexicalPreservingPrinter".equals(args[0]) || "LexicalPreservingPrinter".equals(args[1])))) {
                    return (List<T>) List.of(lppSetup, lppPrint);
                }
                if (args != null && args.length > 2 && "JavaParser".equals(args[1])) {
                    // Return wrong overload first to verify in-memory overload ranking
                    return (List<T>) List.of(parseReader, parseString);
                }
                return List.of();
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                if (sql.contains("DISTINCT metadata->>'className'") && requiredType == Integer.class
                        && args != null && args.length >= 2 && "get".equals(args[1])) {
                    return requiredType.cast(42);
                }
                return null;
            }
        };

        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);
        rc.setCallSitesEnabled(true);
        // Explicit 0.0 for RELATIONSHIP must keep activation OFF without breaking call-site lookups
        rc.setRelationshipGraphWeight(0.0);

        com.shravan.astra.sparse.store.CallSiteIndexStore mockCallSites =
                mock(com.shravan.astra.sparse.store.CallSiteIndexStore.class);
        when(mockCallSites.inspectRepository(repoId)).thenReturn(
                new com.shravan.astra.sparse.store.CallSiteIndexStore.IndexInspection(
                        com.shravan.astra.sparse.store.CallSiteIndexStore.IndexStatus.READY,
                        repoId, "g1", "cs1", 1, "rev", 1, "ready"));
        when(mockCallSites.search(org.mockito.ArgumentMatchers.eq(repoId), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(com.shravan.astra.sparse.store.CallSiteIndexStore.SearchResult.unavailable(
                        null,
                        new com.shravan.astra.sparse.store.CallSiteIndexStore.IndexInspection(
                                com.shravan.astra.sparse.store.CallSiteIndexStore.IndexStatus.READY,
                                repoId, "g1", "cs1", 1, "rev", 1, "ready")));
        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);

        RetrievalStrategySelector sel = new RetrievalStrategySelector(
                testVectorStore, planJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, null, new ReciprocalRankFusion(rc),
                rc, null, null, mockCallSites, mockGraph);

        // 1. Lowercase operations (setup, print) bound to named owner LexicalPreservingPrinter; unrelated lowercase words ignored
        var boundPlan = sel.preparePlan(
                "How do LexicalPreservingPrinter setup and print modify formatting?",
                QueryIntent.RELATIONSHIP, repoId);
        assertTrue(boundPlan.targets().stream().anyMatch(t ->
                "LexicalPreservingPrinter".equals(t.owner()) && "setup".equals(t.member())));
        assertTrue(boundPlan.targets().stream().anyMatch(t ->
                "LexicalPreservingPrinter".equals(t.owner()) && "print".equals(t.member())));
        assertFalse(boundPlan.targets().stream().anyMatch(t -> "modify".equals(t.member())));

        // 2. Unqualified generic member frequency query counts distinct declarations
        var freqPlan = sel.preparePlan("Who calls get()?", QueryIntent.RELATIONSHIP, repoId);
        assertEquals(42, freqPlan.declarationCounts().get("get"));

        // 3. OFF activation via explicit 0.0 weight preserves call-site lookups and skips graph expansion
        sel.retrieveWithOutcome("Who calls JavaParser.parse(String)?", QueryIntent.RELATIONSHIP, repoId, RetrievalStrategy.HYBRID);
        org.mockito.Mockito.verify(mockCallSites, org.mockito.Mockito.times(1)).inspectRepository(repoId);
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never()).expandConnectedNodes(any(), any(), any(), any());

        // 4. Qualified lookup keeps other overloads as ordinary alternatives, with the matching signature first.
        var overloadPlan = sel.preparePlan("How does JavaParser.parse(String) work?", QueryIntent.METHOD, repoId);
        var branchMetrics = sel.retrieveWithBranchMetrics(overloadPlan, repoId, RetrievalStrategy.DENSE, -1.0, 10);
        assertEquals(2, branchMetrics.sqlCandidates().size());
        assertEquals("jp-parse-str", branchMetrics.sqlCandidates().get(0).getId());
        assertEquals("jp-parse-reader", branchMetrics.sqlCandidates().get(1).getId());
        var overloadFrontier = RetrievalStrategySelector.buildWeightedSeedFrontier(overloadPlan,
                List.of(parseReader, parseString), List.of(), List.of(), false);
        var missingFrontier = RetrievalStrategySelector.buildWeightedSeedFrontier(overloadPlan,
                List.of(parseReader), java.util.stream.IntStream.range(0, 20)
                        .mapToObj(i -> new Document("noise-" + i, "noise", Map.of("className", "Noise" + i, "type", "METHOD", "elementName", "noise"))).toList(),
                List.of(), true);
        assertTrue(missingFrontier.seeds().size() <= 8);
        assertTrue(missingFrontier.seeds().stream().anyMatch(seed -> "JavaParser.parse(String)".equals(seed.symbol())
                && seed.nodeId() == null));
        var exact = overloadFrontier.seeds().stream().filter(seed -> seed.nodeId().equals("jp-parse-str")).findFirst().orElseThrow();
        assertEquals(com.shravan.astra.model.graph.WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, exact.origin());
        assertTrue(overloadFrontier.seeds().stream().filter(seed -> seed.nodeId().equals("jp-parse-reader"))
                .noneMatch(seed -> seed.origin() == com.shravan.astra.model.graph.WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION));
    }

    @Test
    @DisplayName("preparePlan skips DB queries for plain prose, owner-only localization, and already-qualified Owner.member queries and deduplicates repeated unqualified counts")
    void testPreparePlanDbQueryGuardsAndDeduplication() {
        String repoId = "plan-guard-repo";
        java.util.concurrent.atomic.AtomicInteger queryListCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger queryObjectCalls = new java.util.concurrent.atomic.AtomicInteger();

        TestJdbcTemplate countingJdbc = new TestJdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                queryListCalls.incrementAndGet();
                return List.of();
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                queryObjectCalls.incrementAndGet();
                return requiredType == Integer.class ? requiredType.cast(7) : null;
            }
        };

        RetrievalConfig rc = new RetrievalConfig();
        RetrievalStrategySelector sel = new RetrievalStrategySelector(
                testVectorStore, countingJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, null, new ReciprocalRankFusion(rc), rc);

        // 1. Plain prose query -> 0 DB queries
        sel.preparePlan("How does dependency injection work?", QueryIntent.UNKNOWN, repoId);
        assertEquals(0, queryListCalls.get(), "Plain prose must not trigger owner declaration query");
        assertEquals(0, queryObjectCalls.get(), "Plain prose must not trigger unqualified count query");

        // 2. Owner-only type localization / package-qualified owner -> 0 DB queries
        sel.preparePlan("Explain com.github.javaparser.JavaParser class responsibilities", QueryIntent.CLASS, repoId);
        assertEquals(0, queryListCalls.get(), "Owner-only type localization must not trigger owner declaration query");
        assertEquals(0, queryObjectCalls.get(), "Owner-only type localization must not trigger count query");

        // 3. Already-qualified Owner.member query -> 0 DB queries in preparePlan
        sel.preparePlan("Who calls JavaParser.parse(String) and LexicalPreservingPrinter.setup?", QueryIntent.RELATIONSHIP, repoId);
        assertEquals(0, queryListCalls.get(), "Already-qualified Owner.member must not re-query owner declarations");
        assertEquals(0, queryObjectCalls.get(), "Already-qualified Owner.member must not trigger unqualified count query");

        // 4. Repeated unqualified member overloads (foo(int), foo(long)) -> deduplicated to 1 count query
        var repeatedPlan = sel.preparePlan("Who calls foo(int) and foo(long)?", QueryIntent.RELATIONSHIP, repoId);
        assertEquals(0, queryListCalls.get(), "Unqualified members with no named owner must not trigger owner lookup");
        assertEquals(1, queryObjectCalls.get(), "Repeated unqualified member 'foo' must issue exactly one count query");
        assertEquals(7, repeatedPlan.declarationCounts().get("foo"));
    }

    @Test
    @DisplayName("Pass 2: Weighted seed frontier orders origins, deduplicates before budgeting, reserves target coverage, and never seeds unresolved call sites")
    void testPass2WeightedSeedFrontierOrderingCapsAndUnresolvedRejection() {
        var plan = new com.shravan.astra.model.retrieval.StructuralQueryPlan(
                "How do LexicalPreservingPrinter.setup and ConcreteSyntaxModel.output interact?",
                QueryIntent.WORKFLOW,
                List.of(
                        new com.shravan.astra.model.retrieval.QualifiedTarget(
                                "LexicalPreservingPrinter", "setup", com.shravan.astra.model.retrieval.QualifiedTarget.EntityKind.METHOD, null),
                        new com.shravan.astra.model.retrieval.QualifiedTarget(
                                "ConcreteSyntaxModel", "output", com.shravan.astra.model.retrieval.QualifiedTarget.EntityKind.METHOD, null)),
                List.of(),
                Map.of());

        Document exactA = Document.builder().id("exact-a").text("void setup() {}").metadata(Map.of(
                "className", "LexicalPreservingPrinter", "elementName", "setup", "type", "METHOD",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_METADATA))).build();
        Document consensusDoc = Document.builder().id("consensus-b").text("void assist() {}").metadata(Map.of(
                "className", "ConsensusHelper", "elementName", "assist", "type", "METHOD",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_VECTOR))).build();
        Document verifiedCallSite = Document.builder().id("cs-verified").text("void caller() {}").metadata(Map.of(
                "className", "Client", "elementName", "caller", "type", "METHOD",
                RetrievalConstants.METADATA_CALL_SITE_DIRECT_ANSWER, Boolean.TRUE,
                RetrievalConstants.METADATA_CALL_SITE_UNRESOLVED_ONLY, Boolean.FALSE,
                RetrievalConstants.METADATA_CALL_SITE_EVIDENCE, List.of(new com.shravan.astra.model.calls.CallSiteEvidence(
                        com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL,
                        com.shravan.astra.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER,
                        "LexicalPreservingPrinter.setup", "LexicalPreservingPrinter", "setup", "cs-verified",
                        "Client", "caller", "Client.java", 1, true, true, "DIRECT")),
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_CALL_SITE))).build();
        Document unresolvedCallSite = Document.builder().id("cs-unresolved-only").text("void guess() {}").metadata(Map.of(
                "className", "Noise", "elementName", "guess", "type", "METHOD",
                RetrievalConstants.METADATA_CALL_SITE_UNRESOLVED_ONLY, Boolean.TRUE,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_CALL_SITE))).build();
        Document singleBranch = Document.builder().id("single-text").text("void other() {}").metadata(Map.of(
                "className", "Other", "elementName", "other", "type", "METHOD",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_SPARSE))).build();

        // Duplicate exact-a in extraSeeds and denseDocs must be deduplicated BEFORE budget counting
        var frontier = RetrievalStrategySelector.buildWeightedSeedFrontier(
                plan,
                List.of(exactA, unresolvedCallSite, verifiedCallSite),
                List.of(exactA, consensusDoc, singleBranch),
                List.of(consensusDoc),
                false);

        List<String> seedIds = frontier.seeds().stream().map(com.shravan.astra.model.graph.WeightedGraphSeed::seedKey).toList();
        assertFalse(seedIds.contains("cs-unresolved-only"),
                "Unresolved-only call-site candidate must NEVER seed graph expansion: " + seedIds);
        assertEquals(1, seedIds.stream().filter("exact-a"::equals).count(), "Duplicate canonical seed must be deduplicated");
        assertTrue(frontier.explicitAnchorIds().contains("exact-a"));

        var exactSeed = frontier.seeds().stream().filter(s -> "exact-a".equals(s.seedKey())).findFirst().orElseThrow();
        var consensusSeed = frontier.seeds().stream().filter(s -> "consensus-b".equals(s.seedKey())).findFirst().orElseThrow();
        var callSiteSeed = frontier.seeds().stream().filter(s -> "cs-verified".equals(s.seedKey())).findFirst().orElseThrow();
        var singleSeed = frontier.seeds().stream().filter(s -> "single-text".equals(s.seedKey())).findFirst().orElseThrow();

        assertEquals(com.shravan.astra.model.graph.WeightedGraphSeed.SeedOrigin.EXACT_QUALIFIED_DECLARATION, exactSeed.origin());
        assertEquals(com.shravan.astra.model.graph.WeightedGraphSeed.SeedOrigin.DENSE_SPARSE_CONSENSUS, consensusSeed.origin());
        assertTrue(exactSeed.weight() > consensusSeed.weight());
        assertTrue(consensusSeed.weight() > callSiteSeed.weight());
        assertTrue(callSiteSeed.weight() > singleSeed.weight());
    }

    @Test
    @DisplayName("Pass 2: Categorized call-site admission protects qualified multi-target quota, merges chunk+parent occurrences, and preserves OFF graph isolation")
    void testPass2CategorizedCallSiteQuotaFairnessAndGraphOff() throws Exception {
        java.nio.file.Path csDir = java.nio.file.Files.createTempDirectory("cs-quota-test");
        String repoId = "cs-fair-repo";
        LuceneGenerationStore lucene = mock(LuceneGenerationStore.class);
        when(lucene.getCurrentGeneration(repoId)).thenReturn(Optional.of("sg1"));
        when(lucene.isGenerationReady(repoId)).thenReturn(true);

        com.shravan.astra.sparse.store.CallSiteIndexStore store =
                new com.shravan.astra.sparse.store.CallSiteIndexStore(csDir, lucene);
        var staging = store.stageGeneration(repoId, "csg1", "sg1", "rev1");
        List<com.shravan.astra.model.calls.CallSiteRecord> records = new ArrayList<>();
        // Target 1: A.alpha(String) -> 15 confirmed callers
        for (int i = 1; i <= 15; i++) {
            records.add(new com.shravan.astra.model.calls.CallSiteRecord(
                    com.shravan.astra.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                    com.shravan.astra.model.calls.CallKind.METHOD_CALL,
                    repoId, staging.getGenerationId(), "rev1", "CallerA" + i + ".java", i, 1, 20,
                    "com.acme", "CallerA" + i, "run", "run()", "chunk-A-" + i,
                    false, false, "a.alpha(s)", "alpha", "com.acme.A", "A", "alpha(java.lang.String)",
                    List.of("String"), List.of("java.lang.String"), 1, false, true, "DIRECT",
                    "a", "A", "com.acme.A", null, null, false, List.of(), List.of()));
        }
        // Target 2: B.beta(int) -> 15 confirmed callers
        for (int i = 1; i <= 15; i++) {
            records.add(new com.shravan.astra.model.calls.CallSiteRecord(
                    com.shravan.astra.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                    com.shravan.astra.model.calls.CallKind.METHOD_CALL,
                    repoId, staging.getGenerationId(), "rev1", "CallerB" + i + ".java", i, 1, 20,
                    "com.acme", "CallerB" + i, "exec", "exec()", "chunk-B-" + i,
                    false, false, "b.beta(1)", "beta", "com.acme.B", "B", "beta(int)",
                    List.of("int"), List.of("int"), 1, false, true, "DIRECT",
                    "b", "B", "com.acme.B", null, null, false, List.of(), List.of()));
        }
        // Also emit a fragment + parent callable occurrence on chunk-A-1 via UNRESOLVED fallback method "generic()"
        records.add(new com.shravan.astra.model.calls.CallSiteRecord(
                com.shravan.astra.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                com.shravan.astra.model.calls.CallKind.UNRESOLVED_CALL,
                repoId, staging.getGenerationId(), "rev1", "GenericFallback.java", 99, 90, 110,
                "com.acme", "GenericFallback", "doWork", "doWork()", "chunk-unresolved-fallback",
                false, false, "generic()", "generic", null, null, null,
                List.of(), List.of(), 0, false, false, "UNRESOLVED",
                null, null, null, null, null, false, List.of(), List.of()));
        store.addRecords(staging, records);
        store.publishGeneration(staging);

        try {
            when(lucene.lookupByChunkIds(org.mockito.ArgumentMatchers.eq(repoId), any())).thenAnswer(inv -> {
                List<String> chunkIds = inv.getArgument(1);
                List<Document> docs = new ArrayList<>();
                for (String cid : chunkIds) {
                    docs.add(Document.builder().id("doc-" + cid).text("void call() {}").metadata(Map.of(
                            "repositoryId", repoId, "type", "METHOD", "chunkId", cid,
                            "parentCallableId", "chunk-A-1".equals(cid) ? "chunk-B-1" : cid,
                            "filePath", "src/main/java/com/acme/" + cid + ".java",
                            "startLine", 1, "endLine", 20,
                            "className", cid, "elementName", "call_" + cid)).build());
                }
                return docs;
            });

            RetrievalConfig rc = new RetrievalConfig();
            rc.setGraphEnabled(true);
            rc.setCallSitesEnabled(true);
            rc.setRelationshipGraphWeight(0.0); // GraphActivation.OFF while keeping CallSites enabled

            com.shravan.astra.graph.CodeGraphService mockGraph =
                    mock(com.shravan.astra.graph.CodeGraphService.class);

            RetrievalStrategySelector sel = new RetrievalStrategySelector(
                    testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                    new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(rc),
                    rc, null, null, store, mockGraph);

            var outcome = sel.retrieveWithOutcome(
                    "Who calls A.alpha(String) and B.beta(int)?",
                    QueryIntent.RELATIONSHIP, repoId, RetrievalStrategy.HYBRID, 10);

            org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never()).expandConnectedNodes(any(), any(), any(), any());
            org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.never()).expandConnectedNodesWithFrontier(any(), any(), any(), any());
            List<String> docIds = outcome.documents().stream().map(Document::getId).toList();
            long countA = docIds.stream().filter(id -> id.startsWith("doc-chunk-A-")).count();
            long countB = docIds.stream().filter(id -> id.startsWith("doc-chunk-B-")).count();
            assertTrue(countA >= 10 && countB >= 10,
                    "Fair quota distribution must protect both A.alpha and B.beta without starvation: A=" + countA + ", B=" + countB);
            assertFalse(docIds.contains("doc-chunk-unresolved-fallback"),
                    "Unresolved generic fallback must not steal reserved qualified quota");

            Document docA1 = outcome.documents().stream().filter(d -> "doc-chunk-A-1".equals(d.getId())).findFirst().orElseThrow();
            var evidence = GraphEvidenceMerger.extractCallSiteEvidence(docA1.getMetadata());
            assertTrue(evidence.size() >= 2,
                    "Caller chunk linked via parentCallableId must merge distinct CallSiteEvidence occurrences: " + evidence);
            assertEquals(Boolean.TRUE, docA1.getMetadata().get(RetrievalConstants.METADATA_CALL_SITE_DIRECT_ANSWER));
        } finally {
            store.close();
            java.nio.file.Files.walk(csDir)
                    .sorted(Comparator.reverseOrder())
                    .forEach(p -> p.toFile().delete());
        }
    }

    @Test
    @DisplayName("STRUCTURED joint pool freezes 2-list text reference bounds, protects baseline hits, reserves bounded graph slots, and inlines owner context")
    void testStructuredJointPoolFreezesReferenceAndReservesBoundedSlots() {
        TestLuceneStore lucene = new TestLuceneStore(new RetrievalConfig());
        List<Document> dense = new ArrayList<>();
        List<Document> sparse = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            String docId = UUID.nameUUIDFromBytes(("doc-" + i).getBytes()).toString();
            Document d = new Document(docId, "void method" + i + "() {}", Map.of(
                    "chunkId", "chunk-" + i,
                    "type", "METHOD",
                    "className", "Cls" + i,
                    "elementName", "method" + i,
                    "filePath", "src/main/java/com/acme/Cls" + i + ".java"));
            dense.add(d.mutate().score(0.95 - i * 0.05).build());
            sparse.add(d);
        }
        testVectorStore.defaultSearchResults = dense;
        lucene.defaultSearchResults = sparse;

        // Owner parent chunk returned when looking up missing parentChunkId for graph-only method
        String ownerChunkId = "owner-cls-99";
        testJdbcTemplate.parentResponses.put(ownerChunkId, new Document("owner-doc-99", "class GraphOwner {}", Map.of(
                "chunkId", ownerChunkId,
                "type", "CLASS",
                "packageName", "com.acme",
                "className", "GraphOwner",
                "signature", "public class GraphOwner")));

        // Verified graph-only node + unverified missing-tier graph-only node
        String verifiedGraphId = UUID.nameUUIDFromBytes("graph-verified-1".getBytes()).toString();
        String unverifiedGraphId = UUID.nameUUIDFromBytes("graph-unverified-2".getBytes()).toString();
        testJdbcTemplate.defaultTypeResponse = List.of();
        com.shravan.astra.model.graph.GraphPath pVerified = com.shravan.astra.model.graph.GraphPath.of(
                dense.get(0).getId(), "EXPLICIT", 1.0, "test_gen",
                List.of(new com.shravan.astra.model.graph.GraphPathStep(
                        "e-1", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "INCOMING", "SYMBOL",
                        1, 0.90, verifiedGraphId, dense.get(0).getId(), "GraphOwner.discovered", "Cls1.method1")),
                0.85, 0.85);
        com.shravan.astra.model.graph.GraphPath pUnverified = com.shravan.astra.model.graph.GraphPath.of(
                dense.get(0).getId(), "EXPLICIT", 1.0, "test_gen",
                List.of(new com.shravan.astra.model.graph.GraphPathStep(
                        "e-2", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "INCOMING", "HEURISTIC",
                        null, 0.95, unverifiedGraphId, dense.get(0).getId(), "Bad.guess", "Cls1.method1")),
                0.95, 0.85);

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(any(), any(), any(), any())).thenReturn(
                new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("test_gen", "test_gen"),
                        List.of(verifiedGraphId, unverifiedGraphId),
                        List.of(
                                new com.shravan.astra.model.graph.GraphTraversalHit(
                                        verifiedGraphId, 0.85, 1, null, null, List.of(pVerified), pVerified.pathConfidence(), 1, "test_gen"),
                                new com.shravan.astra.model.graph.GraphTraversalHit(
                                        unverifiedGraphId, 0.95, 1, null, null, List.of(pUnverified), pUnverified.pathConfidence(), null, "test_gen"))));

        JdbcTemplate graphJdbc = new TestJdbcTemplate() {
            {
                parentResponses.put(ownerChunkId, testJdbcTemplate.parentResponses.get(ownerChunkId));
            }
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql.contains("id = ANY (?::uuid[])")) {
                    Document gDocVerified = new Document(verifiedGraphId, "void discovered() {}", Map.of(
                            "chunkId", "chunk-g1",
                            "parentChunkId", ownerChunkId,
                            "type", "METHOD",
                            "className", "GraphOwner",
                            "elementName", "discovered",
                            "filePath", "src/main/java/com/acme/GraphOwner.java"));
                    Document gDocUnverified = new Document(unverifiedGraphId, "void guess() {}", Map.of(
                            "chunkId", "chunk-g2",
                            "type", "METHOD",
                            "className", "Bad",
                            "elementName", "guess",
                            "filePath", "src/main/java/com/acme/Bad.java"));
                    return (List<T>) List.of(gDocVerified, gDocUnverified);
                }
                return super.query(sql, args, rowMapper);
            }
        };

        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);
        rc.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);
        IntentRetrievalConfig localConfig = new IntentRetrievalConfig();
        localConfig.setRelationshipTopK(4); // rawTopK = 4 * 2 = 8

        RetrievalStrategySelector sel = new RetrievalStrategySelector(
                testVectorStore, graphJdbc, new SymbolExtractor(), localConfig, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(rc),
                rc, null, null, null, mockGraph);

        var outcome = sel.retrieveWithOutcome(
                "Who calls Cls1.method1()?", QueryIntent.RELATIONSHIP, "repo-struct", RetrievalStrategy.HYBRID, 8);
        List<Document> docs = outcome.documents();
        assertTrue(docs.size() <= 8, "Joint pool must strictly stay within poolCap=8, got " + docs.size());
        List<String> docIds = docs.stream().map(Document::getId).toList();
        assertTrue(docIds.contains(dense.get(0).getId()), "Leading baseline hit must be protected");
        assertTrue(docIds.contains(dense.get(3).getId()), "First half of baseline hits must be protected");
        assertTrue(docIds.contains(verifiedGraphId), "Verified tier-1 graph hit must occupy reserved slot");
        assertFalse(docIds.contains(unverifiedGraphId), "Missing-tier graph hit must be excluded from reserved slots");
        assertNotNull(docs.get(0).getMetadata().get(RetrievalConstants.METADATA_FROZEN_TEXT_NORM));
        assertEquals(1, docs.get(0).getMetadata().get(RetrievalConstants.METADATA_FROZEN_REF_RANK));

        Document verifiedDoc = docs.stream().filter(d -> verifiedGraphId.equals(d.getId())).findFirst().orElseThrow();
        String ownerCtx = String.valueOf(verifiedDoc.getMetadata().get(RetrievalConstants.METADATA_OWNER_CONTEXT));
        assertTrue(ownerCtx.contains("com.acme.GraphOwner"),
                "Graph-only method must carry inline ownerContext instead of adding a parent doc slot: " + ownerCtx);
        assertFalse(docIds.contains("owner-doc-99"),
                "Standalone parent document must not consume a ranked slot when inlined as ownerContext");

        // Distinct clauses execute distinct traversal policies under the original joint budget.
        var singleCaptor = org.mockito.ArgumentCaptor.forClass(com.shravan.astra.model.graph.GraphTraversalOptions.class);
        org.mockito.Mockito.verify(mockGraph).expandConnectedNodes(any(), any(), any(), singleCaptor.capture());
        org.mockito.Mockito.clearInvocations(mockGraph);
        sel.retrieveWithOutcome("Who calls Cls1.method1() and which classes implement Worker?",
                QueryIntent.RELATIONSHIP, "repo-struct", RetrievalStrategy.HYBRID, 8);
        var optionsCaptor = org.mockito.ArgumentCaptor.forClass(com.shravan.astra.model.graph.GraphTraversalOptions.class);
        org.mockito.Mockito.verify(mockGraph, org.mockito.Mockito.times(2))
                .expandConnectedNodes(any(), any(), any(), optionsCaptor.capture());
        var options = optionsCaptor.getAllValues();
        assertEquals(Set.of(com.shravan.astra.model.graph.EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING,
                        com.shravan.astra.model.graph.EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_INCOMING),
                options.stream().map(com.shravan.astra.model.graph.GraphTraversalOptions::relationPolicy).collect(java.util.stream.Collectors.toSet()));
        int singleMax = singleCaptor.getValue().maxCandidates();
        assertTrue(options.get(0).maxCandidates() <= (singleMax + 1) / 2,
                "First clause receives fair share of total candidate budget");
        assertTrue(options.get(1).maxCandidates() <= singleMax,
                "Second clause may consume reallocated unused budget up to total cap");
        assertTrue(options.stream().mapToInt(com.shravan.astra.model.graph.GraphTraversalOptions::maxVisitedNodes).sum() <= rc.getGraphMaxVisitedNodes());
    }

    @Test
    @DisplayName("Graph-disabled parity across all nine intents and unavailable/degraded graph fallback between LEGACY and STRUCTURED")
    void testGraphDisabledAndUnavailableFallbackParityAcrossAllIntents() {
        TestLuceneStore lucene = new TestLuceneStore(new RetrievalConfig());
        List<Document> dense = new ArrayList<>();
        List<Document> sparse = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            String docId = UUID.nameUUIDFromBytes(("parity-" + i).getBytes()).toString();
            Document d = new Document(docId, "void work" + i + "() {}", Map.of(
                    "chunkId", "p-chunk-" + i,
                    "parentChunkId", "p-owner-1",
                    "type", "METHOD",
                    "className", "Service" + i,
                    "elementName", "work" + i,
                    "filePath", "src/main/java/com/acme/Service" + i + ".java"));
            dense.add(d.mutate().score(0.95 - i * 0.03).build());
            sparse.add(d);
        }
        testVectorStore.defaultSearchResults = dense;
        lucene.defaultSearchResults = sparse;

        testJdbcTemplate.parentResponses.put("p-owner-1", new Document("owner-p-1", "class Service1 {}", Map.of(
                "chunkId", "p-owner-1", "type", "CLASS", "packageName", "com.acme", "className", "Service1",
                "filePath", "src/main/java/com/acme/Service1.java")));
        testJdbcTemplate.defaultClassResponse = List.of(new Document("cls-exact", "class Service1 {}", Map.of(
                "chunkId", "cls-exact", "type", "CLASS", "packageName", "com.acme", "className", "Service1",
                "filePath", "src/main/java/com/acme/Service1.java")));
        testJdbcTemplate.defaultMethodResponse = List.of(new Document("meth-exact", "void work1() {}", Map.of(
                "chunkId", "meth-exact", "type", "METHOD", "className", "Service1", "elementName", "work1",
                "filePath", "src/main/java/com/acme/Service1.java")));
        testJdbcTemplate.defaultPackageResponse = List.of(new Document("pkg-exact", "package com.acme", Map.of(
                "chunkId", "pkg-exact", "type", "PACKAGE", "packageName", "com.acme",
                "filePath", "src/main/java/com/acme/package-info.java")));
        testJdbcTemplate.defaultTypeResponse = List.of(new Document("iface-exact", "interface Worker {}", Map.of(
                "chunkId", "iface-exact", "type", "INTERFACE", "packageName", "com.acme", "className", "Worker",
                "filePath", "src/main/java/com/acme/Worker.java")));

        RetrievalConfig legacyCfg = new RetrievalConfig();
        legacyCfg.setGraphEnabled(false);
        legacyCfg.setCallSitesEnabled(true);
        legacyCfg.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.LEGACY);

        RetrievalConfig structuredCfg = new RetrievalConfig();
        structuredCfg.setGraphEnabled(false);
        structuredCfg.setCallSitesEnabled(true);
        structuredCfg.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);

        IntentRetrievalConfig localConfig = new IntentRetrievalConfig();
        RetrievalReranker legacyReranker = new RetrievalReranker(localConfig, legacyCfg);
        RetrievalReranker structuredReranker = new RetrievalReranker(localConfig, structuredCfg);

        RetrievalStrategySelector legacySel = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, localConfig, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(legacyCfg),
                legacyCfg, null, null, null, null);
        RetrievalStrategySelector structuredSel = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, localConfig, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(structuredCfg),
                structuredCfg, null, null, null, null);

        Map<QueryIntent, String> queriesByIntent = new EnumMap<>(QueryIntent.class);
        queriesByIntent.put(QueryIntent.METHOD, "Explain Service1.work1 method");
        queriesByIntent.put(QueryIntent.CLASS, "Explain Service1 class");
        queriesByIntent.put(QueryIntent.SEARCH, "find work1 references");
        queriesByIntent.put(QueryIntent.RELATIONSHIP, "Who calls Service1.work1?");
        queriesByIntent.put(QueryIntent.WORKFLOW, "Trace Service1 workflow");
        queriesByIntent.put(QueryIntent.ARCHITECTURE, "Explain overall architecture");
        queriesByIntent.put(QueryIntent.DESIGN, "Design of Worker abstractions");
        queriesByIntent.put(QueryIntent.PACKAGE, "Packages in com.acme");
        queriesByIntent.put(QueryIntent.UNKNOWN, "general overview");

        for (QueryIntent intent : QueryIntent.values()) {
            String q = queriesByIntent.get(intent);
            StructuralQueryPlan plan = StructuralQueryPlanner.plan(q, intent);
            var legOut = legacySel.retrieveWithOutcome(plan, "repo-parity", RetrievalStrategy.HYBRID, 20);
            var strOut = structuredSel.retrieveWithOutcome(plan, "repo-parity", RetrievalStrategy.HYBRID, 20);

            List<String> legPoolIds = legOut.documents().stream().map(Document::getId).toList();
            List<String> strPoolIds = strOut.documents().stream().map(Document::getId).toList();
            assertEquals(legPoolIds, strPoolIds,
                    "Graph-disabled STRUCTURED selector pool must match LEGACY identically for " + intent);

            List<String> legRankedIds = legacyReranker.rerank(
                    legOut.documents(), plan, "work1", List.of("Service1", "work1"), 10)
                    .stream().map(Document::getId).toList();
            List<String> strRankedIds = structuredReranker.rerank(
                    strOut.documents(), plan, "work1", List.of("Service1", "work1"), 10)
                    .stream().map(Document::getId).toList();
            assertEquals(legRankedIds, strRankedIds,
                    "Graph-disabled STRUCTURED reranked IDs must match LEGACY identically for " + intent);
        }

        // Graph unavailable / empty fallback with graphEnabled=true must also match LEGACY fallback cleanly
        legacyCfg.setGraphEnabled(true);
        structuredCfg.setGraphEnabled(true);
        com.shravan.astra.graph.CodeGraphService emptyGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(emptyGraph.expandConnectedNodes(any(), any(), any(), any())).thenReturn(
                new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.unavailable("No graph available"),
                        List.of(), List.of()));
        RetrievalStrategySelector legFallbackSel = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, localConfig, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(legacyCfg),
                legacyCfg, null, null, null, emptyGraph);
        RetrievalStrategySelector strFallbackSel = new RetrievalStrategySelector(
                testVectorStore, testJdbcTemplate, symbolExtractor, localConfig, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(structuredCfg),
                structuredCfg, null, null, null, emptyGraph);

        var relPlan = StructuralQueryPlanner.plan("Which classes implement GenericVisitor?", QueryIntent.RELATIONSHIP);
        assertEquals(
                legFallbackSel.retrieveWithOutcome(relPlan, "repo-parity", RetrievalStrategy.HYBRID, 20)
                        .documents().stream().map(Document::getId).toList(),
                strFallbackSel.retrieveWithOutcome(relPlan, "repo-parity", RetrievalStrategy.HYBRID, 20)
                        .documents().stream().map(Document::getId).toList(),
                "Graph-unavailable fallback in STRUCTURED must equal LEGACY");

        // Degraded sparse-failure fallback preserves parity
        lucene.throwError = true;
        assertEquals(
                legFallbackSel.retrieveWithOutcome(relPlan, "repo-parity", RetrievalStrategy.HYBRID, 20)
                        .documents().stream().map(Document::getId).toList(),
                strFallbackSel.retrieveWithOutcome(relPlan, "repo-parity", RetrievalStrategy.HYBRID, 20)
                        .documents().stream().map(Document::getId).toList(),
                "Degraded sparse-unavailable fallback in STRUCTURED must equal LEGACY");
    }

    @Test
    @DisplayName("Relation-aware call-site gating prevents S06/S07 broad TYPE flooding while separating caller cap from occurrence aggregation")
    void testRelationAwareCallSiteGatingAndOccurrenceAggregation() throws Exception {
        Path csDir = tempDir.resolve("call-sites-relation-gating");
        String repoId = "repo-rel-gate";
        LuceneGenerationStore lucene = mock(LuceneGenerationStore.class);
        when(lucene.getCurrentGeneration(repoId)).thenReturn(Optional.of("sg1"));
        when(lucene.isGenerationReady(repoId)).thenReturn(true);

        com.shravan.astra.sparse.store.CallSiteIndexStore store =
                new com.shravan.astra.sparse.store.CallSiteIndexStore(csDir, lucene);
        var staging = store.stageGeneration(repoId, "csg1", "sg1", "rev1");
        List<com.shravan.astra.model.calls.CallSiteRecord> records = new ArrayList<>();
        // 40 noisy usages touching GenericVisitor / VoidVisitor types (like S06 / S07)
        for (int i = 1; i <= 40; i++) {
            records.add(new com.shravan.astra.model.calls.CallSiteRecord(
                    com.shravan.astra.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                    com.shravan.astra.model.calls.CallKind.METHOD_CALL,
                    repoId, staging.getGenerationId(), "rev1", "VisitorUsage" + i + ".java", i, 1, 20,
                    "com.acme", "VisitorUsage" + i, "use", "use()", "chunk-usage-" + i,
                    false, false, "visitor.visit(n)", "visit", "com.acme.GenericVisitor", "GenericVisitor", "visit(Node)",
                    List.of("Node"), List.of("Node"), 1, false, true, "DIRECT",
                    "visitor", "GenericVisitor", "com.acme.GenericVisitor", null, null, false, List.of(), List.of()));
            records.add(new com.shravan.astra.model.calls.CallSiteRecord(
                    com.shravan.astra.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                    com.shravan.astra.model.calls.CallKind.METHOD_CALL,
                    repoId, staging.getGenerationId(), "rev1", "VoidUsage" + i + ".java", i, 1, 20,
                    "com.acme", "VoidUsage" + i, "useVoid", "useVoid()", "chunk-void-" + i,
                    false, false, "vv.visit(n)", "visit", "com.acme.VoidVisitor", "VoidVisitor", "visit(Node)",
                    List.of("Node"), List.of("Node"), 1, false, true, "DIRECT",
                    "vv", "VoidVisitor", "com.acme.VoidVisitor", null, null, false, List.of(), List.of()));
        }
        // Plus two qualified methods sharing caller chunk-shared-1 across target A.one and B.two beyond fair per-target slice
        for (int i = 1; i <= 20; i++) {
            String cid = (i == 1) ? "chunk-shared-1" : "chunk-one-" + i;
            records.add(new com.shravan.astra.model.calls.CallSiteRecord(
                    com.shravan.astra.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                    com.shravan.astra.model.calls.CallKind.METHOD_CALL,
                    repoId, staging.getGenerationId(), "rev1", "OneCaller" + i + ".java", i, 1, 20,
                    "com.acme", "OneCaller" + i, "run", "run()", cid,
                    false, false, "a.one()", "one", "com.acme.A", "A", "one()",
                    List.of(), List.of(), 0, false, true, "DIRECT",
                    "a", "A", "com.acme.A", null, null, false, List.of(), List.of()));
        }
        // Second target B.two ALSO called from chunk-shared-1 at index #21 (beyond B's ~12 round-robin slice)
        for (int i = 1; i <= 20; i++) {
            records.add(new com.shravan.astra.model.calls.CallSiteRecord(
                    com.shravan.astra.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                    com.shravan.astra.model.calls.CallKind.METHOD_CALL,
                    repoId, staging.getGenerationId(), "rev1", "TwoCaller" + i + ".java", i, 1, 20,
                    "com.acme", "TwoCaller" + i, "exec", "exec()", "chunk-two-" + i,
                    false, false, "b.two()", "two", "com.acme.B", "B", "two()",
                    List.of(), List.of(), 0, false, true, "DIRECT",
                    "b", "B", "com.acme.B", null, null, false, List.of(), List.of()));
        }
        records.add(new com.shravan.astra.model.calls.CallSiteRecord(
                com.shravan.astra.model.calls.CallSiteRecord.ENTRY_CALL_SITE,
                com.shravan.astra.model.calls.CallKind.METHOD_CALL,
                repoId, staging.getGenerationId(), "rev1", "OneCaller1.java", 55, 1, 80,
                "com.acme", "OneCaller1", "run", "run()", "chunk-shared-1",
                false, false, "b.two()", "two", "com.acme.B", "B", "two()",
                List.of(), List.of(), 0, false, true, "DIRECT",
                "b", "B", "com.acme.B", null, null, false, List.of(), List.of()));

        store.addRecords(staging, records);
        store.publishGeneration(staging);

        try {
            when(lucene.lookupByChunkIds(org.mockito.ArgumentMatchers.eq(repoId), any())).thenAnswer(inv -> {
                List<String> cids = inv.getArgument(1);
                List<Document> out = new ArrayList<>();
                for (String cid : cids) {
                    out.add(Document.builder().id("cs-doc-" + cid).text("void call() {}").metadata(Map.of(
                            "repositoryId", repoId, "type", "METHOD", "chunkId", cid,
                            "className", "CallerCls", "elementName", "call_" + cid,
                            "filePath", "src/main/java/com/acme/" + cid + ".java")).build());
                }
                return out;
            });

            Document implDoc = new Document("impl-generic-visitor", "class CloneVisitor implements GenericVisitor {}", Map.of(
                    "chunkId", "impl-gv-1", "type", "CLASS", "className", "CloneVisitor",
                    "elementName", "CloneVisitor", "filePath", "src/main/java/com/acme/CloneVisitor.java"));
            testVectorStore.defaultSearchResults = List.of(implDoc.mutate().score(0.92).build());
            when(lucene.search(org.mockito.ArgumentMatchers.eq(repoId), any(), org.mockito.ArgumentMatchers.anyInt()))
                    .thenReturn(List.of(implDoc));

            RetrievalConfig rc = new RetrievalConfig();
            rc.setGraphEnabled(true);
            rc.setCallSitesEnabled(true);
            RetrievalStrategySelector sel = new RetrievalStrategySelector(
                    testVectorStore, testJdbcTemplate, symbolExtractor, config, archBuilder,
                    new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(rc),
                    rc, null, null, store, null);

            // 1. S06-style IMPLEMENTATIONS and S07-style INHERITANCE must NOT inject broad TYPE call-site usages
            for (String implQuery : List.of(
                    "Which classes implement GenericVisitor across core AST utilities and symbol solver adapters?",
                    "Which classes implement or extend VoidVisitor and VoidVisitorAdapter?",
                    "What are the callees of A.one()?")) {
                var res = sel.retrieveWithOutcome(implQuery, QueryIntent.RELATIONSHIP, repoId, RetrievalStrategy.HYBRID, 20);
                List<String> ids = res.documents().stream().map(Document::getId).toList();
                assertTrue(ids.contains("impl-generic-visitor"),
                        "Implementation declaration must never be displaced by type usage flooding for: " + implQuery);
                assertTrue(ids.stream().noneMatch(id -> id.startsWith("cs-doc-chunk-usage-") || id.startsWith("cs-doc-chunk-void-")),
                        "Pure IMPLEMENTATIONS/INHERITANCE/CALLEES must not inject broad TYPE call-site callers: " + ids);
            }

            // 2. Genuine CALLERS query admits bounded unique callers AND aggregates ALL multi-target occurrences on chunk-shared-1
            var callersRes = sel.retrieveWithOutcome(
                    "Who calls A.one() and B.two()?", QueryIntent.RELATIONSHIP, repoId, RetrievalStrategy.HYBRID, 25);
            Document sharedCaller = callersRes.documents().stream()
                    .filter(d -> "cs-doc-chunk-shared-1".equals(d.getId()))
                    .findFirst().orElseThrow();
            var sharedEv = GraphEvidenceMerger.extractCallSiteEvidence(sharedCaller.getMetadata());
            assertTrue(sharedEv.stream().anyMatch(e -> "A".equals(e.canonicalTargetOwner()) || e.canonicalTargetOwner().endsWith(".A"))
                            && sharedEv.stream().anyMatch(e -> "B".equals(e.canonicalTargetOwner()) || e.canonicalTargetOwner().endsWith(".B")),
                    "Admitted caller must retain multi-target CallSiteEvidence across both A.one and B.two: " + sharedEv);

            // A CLASS-classified caller query must use exactly the same relationship source.
            var classCallers = sel.retrieveWithOutcome("Who calls A.one()?", QueryIntent.CLASS,
                    repoId, RetrievalStrategy.HYBRID, 25);
            assertTrue(classCallers.documents().stream().anyMatch(d -> d.getId().equals("cs-doc-chunk-shared-1")));
        } finally {
            store.close();
            java.nio.file.Files.walk(csDir)
                    .sorted(Comparator.reverseOrder())
                    .forEach(p -> p.toFile().delete());
        }
    }

    @Test
    @DisplayName("Enforces structured pool budgets across capacities 1..100, zero caps, underfilled hard cap, 0-slot overlap, single-pass qualified preservation, dedup refill, parent reuse, and branch metrics parity")
    void testStructuredBudgetsUnderfilledHardCapsOverlapAndBranchMetricsParity() {
        List<Document> dense = new ArrayList<>();
        List<Document> sparse = new ArrayList<>();
        for (int i = 1; i <= 90; i++) {
            String docId = UUID.nameUUIDFromBytes(("budget-base-" + i).getBytes()).toString();
            Document d = new Document(docId, "void m" + i + "() {}", Map.of(
                    "chunkId", "b-chunk-" + i,
                    "type", "METHOD",
                    "className", "BaseCls",
                    "elementName", "m" + i,
                    "filePath", "src/main/java/com/acme/BaseCls.java"));
            dense.add(d.mutate().score(0.99 - i * 0.005).build());
            sparse.add(d);
        }
        String qualifiedId = UUID.nameUUIDFromBytes("qualified-target-1".getBytes()).toString();
        Document qualifiedDoc = new Document(qualifiedId, "void targetOp() {}", Map.of(
                "chunkId", "q-chunk-1", "type", "METHOD", "className", "TargetOwner", "elementName", "targetOp",
                "filePath", "src/main/java/com/acme/TargetOwner.java"));

        TestLuceneStore lucene = new TestLuceneStore(new RetrievalConfig());
        List<Document> graphOnlyBatch = new ArrayList<>();
        List<com.shravan.astra.model.graph.GraphTraversalHit> graphHits = new ArrayList<>();
        List<String> graphNodeIds = new ArrayList<>();

        // Overlap with baseline doc #1 (consumes 0 discovery slots!)
        String overlapId = dense.get(0).getId();
        var overlapPath = com.shravan.astra.model.graph.GraphPath.of(
                qualifiedId, "EXPLICIT", 1.0, "test_gen",
                List.of(new com.shravan.astra.model.graph.GraphPathStep(
                        "e-ov", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "INCOMING", "SYMBOL",
                        1, 0.90, overlapId, qualifiedId, "BaseCls.m1", "TargetOwner.targetOp")),
                0.88, 0.85);
        graphNodeIds.add(overlapId);
        graphHits.add(new com.shravan.astra.model.graph.GraphTraversalHit(
                overlapId, 0.88, 1, null, null, List.of(overlapPath), overlapPath.pathConfidence(), 1, "test_gen"));

        String ownerChunkId = "shared-parent-owner";
        Map<String, Document> graphDocMap = new LinkedHashMap<>();
        graphDocMap.put(overlapId, dense.get(0));
        for (int g = 1; g <= 12; g++) {
            String gid = UUID.nameUUIDFromBytes(("graph-only-" + g).getBytes()).toString();
            graphNodeIds.add(gid);
            var gp = com.shravan.astra.model.graph.GraphPath.of(
                    qualifiedId, "EXPLICIT", 1.0, "test_gen",
                    List.of(new com.shravan.astra.model.graph.GraphPathStep(
                            "eg-" + g, com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "INCOMING", "SYMBOL",
                            1, 0.90 - g * 0.01, gid, qualifiedId, "G" + g + ".call", "TargetOwner.targetOp")),
                    0.85 - g * 0.01, 0.85);
            graphHits.add(new com.shravan.astra.model.graph.GraphTraversalHit(
                    gid, 0.85 - g * 0.01, 1, null, null, List.of(gp), gp.pathConfidence(), 1, "test_gen"));
            Document gd = new Document(gid, "void call" + g + "() {}", Map.of(
                    "chunkId", "g-chunk-" + g,
                    "parentChunkId", ownerChunkId,
                    "type", "METHOD",
                    "className", "G" + g,
                    "elementName", "call" + g,
                    "filePath", "src/main/java/com/acme/G" + g + ".java"));
            graphDocMap.put(gid, gd);
            graphOnlyBatch.add(gd);
        }

        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(any(), any(), any(), any())).thenReturn(
                new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("test_gen", "test_gen"),
                        graphNodeIds, graphHits));

        java.util.concurrent.atomic.AtomicInteger parentSqlCount = new java.util.concurrent.atomic.AtomicInteger();
        JdbcTemplate budgetJdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql.contains("id = ANY (?::uuid[])")) {
                    List<Document> found = new ArrayList<>();
                    String[] ids = (String[]) args[0];
                    for (String id : ids) {
                        Document doc = graphDocMap.get(id);
                        if (doc != null) found.add(doc);
                    }
                    // Duplicate one entry to verify pre-allocation deduplication refills freed capacity
                    if (!found.isEmpty()) found.add(found.get(0));
                    return (List<T>) found;
                }
                if (sql.contains("metadata->>'elementName' = ?") && sql.contains("className")) {
                    return (List<T>) List.of(qualifiedDoc);
                }
                if (sql.contains("metadata->>'chunkId' = ANY (?)")) {
                    parentSqlCount.incrementAndGet();
                    return (List<T>) List.of(new Document("parent-doc-shared", "class SharedOwner {}", Map.of(
                            "chunkId", ownerChunkId, "type", "CLASS", "packageName", "com.acme",
                            "className", "SharedOwner", "signature", "public class SharedOwner")));
                }
                return List.of();
            }
        };

        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);
        rc.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.STRUCTURED);

        // 1. Worked example: poolCap=100, baselineText=80 (underfilled), eligibleGraphOnly=12, maxGraphOnlySlots=8 -> 8 max!
        testVectorStore.defaultSearchResults = new ArrayList<>(dense.subList(0, 80));
        lucene.defaultSearchResults = new ArrayList<>(sparse.subList(0, 80));
        IntentRetrievalConfig cfg = new IntentRetrievalConfig();
        cfg.setRawFetchMultiplier(1);
        RetrievalStrategySelector sel = new RetrievalStrategySelector(
                testVectorStore, budgetJdbc, symbolExtractor, cfg, archBuilder,
                new ObjectMapper(), Runnable::run, lucene, new ReciprocalRankFusion(rc),
                rc, null, null, null, mockGraph);

        cfg.setRelationshipTopK(100);
        var res100 = sel.retrieveWithOutcome(
                "Who calls TargetOwner.targetOp()?", QueryIntent.RELATIONSHIP, "repo-budget", RetrievalStrategy.HYBRID, 100);
        List<Document> docs100 = res100.documents();
        long graphOnly100 = docs100.stream()
                .filter(d -> RetrievalConstants.ORIGIN_UNIQUE_GRAPH_DISCOVERY.equals(
                        d.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN)))
                .count();
        assertEquals(8, graphOnly100,
                "Hard maxGraphOnlySlots=8 must strictly hold even when baseline (80) is under poolCap (100)");
        assertTrue(docs100.stream().anyMatch(d -> qualifiedId.equals(d.getId())),
                "Qualified TargetOwner.targetOp declaration must stay preserved at front of single-pass pool");
        // Overlapping baseline #1 gained ROUTE_GRAPH without counting toward the 8 graph-only slots
        Document overlappedBase1 = docs100.stream().filter(d -> overlapId.equals(d.getId())).findFirst().orElseThrow();
        assertNotEquals(RetrievalConstants.ORIGIN_UNIQUE_GRAPH_DISCOVERY,
                overlappedBase1.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN));
        assertNotNull(overlappedBase1.getMetadata().get(RetrievalConstants.METADATA_GRAPH_SCORE));
        assertEquals(1, parentSqlCount.get(), "Inline parent lookup must execute at most one deduplicated SQL query");

        // 2. Test capacities {1, 5, 8, 10, 16, 20, 24, 50, 100} on full pools
        testVectorStore.defaultSearchResults = dense;
        lucene.defaultSearchResults = sparse;
        for (int cap : new int[]{1, 5, 8, 10, 16, 20, 24, 50, 100}) {
            cfg.setRelationshipTopK(cap);
            var out = sel.retrieveWithOutcome(
                    "Who calls TargetOwner.targetOp()?", QueryIntent.RELATIONSHIP, "repo-budget", RetrievalStrategy.HYBRID, cap);
            List<Document> pool = out.documents();
            assertTrue(pool.size() <= cap, "Pool must never exceed cap=" + cap + ", got " + pool.size());
            long graphCnt = pool.stream()
                    .filter(d -> RetrievalConstants.ORIGIN_UNIQUE_GRAPH_DISCOVERY.equals(
                            d.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN)))
                    .count();
            int expectedMaxGraph = cap == 1 ? 0 : Math.min(8, cap);
            assertTrue(graphCnt <= expectedMaxGraph,
                    "Unique graph count exceeded bound at cap=" + cap + ": got " + graphCnt);
            long baseCnt = pool.stream()
                    .filter(d -> RetrievalConstants.ORIGIN_BASELINE_TEXT.equals(
                            d.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN))
                            || RetrievalConstants.ORIGIN_QUALIFIED_DECLARATION.equals(
                            d.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN)))
                    .count();
            int expectedMinProtected = (int) Math.ceil(cap * 0.50);
            assertTrue(baseCnt >= expectedMinProtected,
                    "Protected baseline share >=50% violated at cap=" + cap + ": got " + baseCnt);
        }

        // 3. Zero maxGraphOnlySlots & zero reservedGraphShare admit 0 graph-only hits while preserving overlap
        rc.setStructuredMaxGraphOnlySlots(0);
        cfg.setRelationshipTopK(20);
        var zeroMaxRes = sel.retrieveWithOutcome(
                "Who calls TargetOwner.targetOp()?", QueryIntent.RELATIONSHIP, "repo-budget", RetrievalStrategy.HYBRID, 20);
        assertEquals(0, zeroMaxRes.documents().stream()
                .filter(d -> RetrievalConstants.ORIGIN_UNIQUE_GRAPH_DISCOVERY.equals(
                        d.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN)))
                .count(), "Zero maxGraphOnlySlots must admit zero unique graph discoveries");
        rc.setStructuredMaxGraphOnlySlots(RetrievalConfig.BASELINE_STRUCTURED_MAX_GRAPH_ONLY_SLOTS);
        rc.setStructuredReservedGraphShare(0.0);
        var zeroShareRes = sel.retrieveWithOutcome(
                "Who calls TargetOwner.targetOp()?", QueryIntent.RELATIONSHIP, "repo-budget", RetrievalStrategy.HYBRID, 20);
        assertEquals(0, zeroShareRes.documents().stream()
                .filter(d -> RetrievalConstants.ORIGIN_UNIQUE_GRAPH_DISCOVERY.equals(
                        d.getMetadata().get(RetrievalConstants.METADATA_CANDIDATE_ORIGIN)))
                .count(), "Zero reservedGraphShare must admit zero unique graph discoveries");
        rc.setStructuredReservedGraphShare(RetrievalConfig.BASELINE_STRUCTURED_RESERVED_GRAPH_SHARE);

        // 4. Parent enrichment disabled skips parent lookup SQL cleanly
        parentSqlCount.set(0);
        cfg.setParentEnrichmentEnabled(false);
        var noParentOut = sel.retrieveWithOutcome(
                "Who calls TargetOwner.targetOp()?", QueryIntent.RELATIONSHIP, "repo-budget", RetrievalStrategy.HYBRID, 20);
        assertEquals(0, parentSqlCount.get(), "Disabling parent enrichment must execute 0 parent SQL queries");
        assertTrue(noParentOut.documents().stream().noneMatch(d ->
                d.getMetadata().containsKey(RetrievalConstants.METADATA_OWNER_CONTEXT)));

        // 5. retrieveWithBranchMetrics matches retrieveWithOutcome and reports accurate parentDocs count
        cfg.setParentEnrichmentEnabled(true);
        cfg.setRelationshipTopK(20);
        var plan = StructuralQueryPlanner.plan("Who calls TargetOwner.targetOp()?", QueryIntent.RELATIONSHIP);
        var outcomeDocs = sel.retrieveWithOutcome(plan, "repo-budget", RetrievalStrategy.HYBRID, 20).documents();
        var branchMetrics = sel.retrieveWithBranchMetrics(plan, "repo-budget", RetrievalStrategy.HYBRID, -1.0, 20);
        assertEquals(
                outcomeDocs.stream().map(Document::getId).toList(),
                branchMetrics.finalDocuments().stream().map(Document::getId).toList(),
                "retrieveWithBranchMetrics and retrieveWithOutcome must produce identical structured pools");
        assertEquals(branchMetrics.parentDocuments().size(), branchMetrics.parentEnrichmentCount());
    }

    @Test
    @DisplayName("Concurrent LEGACY and STRUCTURED requests remain isolated across worker threads")
    void testConcurrentLegacyAndStructuredIsolation() throws Exception {
        TestLuceneStore lucene = new TestLuceneStore(new RetrievalConfig());
        List<Document> dense = List.of(
                new Document(UUID.nameUUIDFromBytes("conc-1".getBytes()).toString(), "void a() {}", Map.of(
                        "chunkId", "c-1", "type", "METHOD", "className", "Conc", "elementName", "a",
                        "filePath", "src/main/java/com/acme/Conc.java")));
        testVectorStore.defaultSearchResults = dense;
        lucene.defaultSearchResults = dense;

        String graphExtraId = UUID.nameUUIDFromBytes("conc-g-extra".getBytes()).toString();
        com.shravan.astra.graph.CodeGraphService mockGraph =
                mock(com.shravan.astra.graph.CodeGraphService.class);
        var gp = com.shravan.astra.model.graph.GraphPath.of(
                dense.get(0).getId(), "EXPLICIT", 1.0, "test_gen",
                List.of(new com.shravan.astra.model.graph.GraphPathStep(
                        "ec-1", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "INCOMING", "SYMBOL",
                        1, 0.9, graphExtraId, dense.get(0).getId(), "Caller.x", "Conc.a")),
                0.85, 0.85);
        when(mockGraph.expandConnectedNodes(any(), any(), any(), any())).thenReturn(
                new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("test_gen", "test_gen"),
                        List.of(graphExtraId),
                        List.of(new com.shravan.astra.model.graph.GraphTraversalHit(
                                graphExtraId, 0.85, 1, null, null, List.of(gp), gp.pathConfidence(), 1, "test_gen"))));

        JdbcTemplate concJdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                if (sql.contains("id = ANY (?::uuid[])")) {
                    return (List<T>) List.of(new Document(graphExtraId, "void x() {}", Map.of(
                            "chunkId", "c-g", "type", "METHOD", "className", "Caller", "elementName", "x",
                            "filePath", "src/main/java/com/acme/Caller.java")));
                }
                return List.of();
            }
        };

        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);
        rc.setHeuristicRankingMode(RetrievalConfig.HeuristicRankingMode.LEGACY);
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(4);
        RetrievalStrategySelector sel = new RetrievalStrategySelector(
                testVectorStore, concJdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), workers, lucene, new ReciprocalRankFusion(rc),
                rc, null, null, null, mockGraph);

        java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                final boolean useStructuredAndGraph = (i % 2 == 0);
                futures.add(callers.submit(() -> {
                    try {
                        rc.setGraphEnabledOverride(useStructuredAndGraph);
                        rc.setHeuristicRankingModeOverride(useStructuredAndGraph
                                ? RetrievalConfig.HeuristicRankingMode.STRUCTURED
                                : RetrievalConfig.HeuristicRankingMode.LEGACY);
                        var out = sel.retrieveWithOutcome(
                                "Who calls Conc.a()?", QueryIntent.RELATIONSHIP, "repo-conc", RetrievalStrategy.HYBRID, 10);
                        boolean hasGraph = out.documents().stream().anyMatch(d -> graphExtraId.equals(d.getId()));
                        boolean hasOrigin = out.documents().stream().anyMatch(d ->
                                d.getMetadata().containsKey(RetrievalConstants.METADATA_CANDIDATE_ORIGIN));
                        return useStructuredAndGraph ? (hasGraph && hasOrigin) : (!hasGraph && !hasOrigin);
                    } finally {
                        rc.clearGraphEnabledOverride();
                        rc.clearHeuristicRankingModeOverride();
                    }
                }));
            }
            for (var f : futures) {
                assertTrue(f.get(), "Concurrent LEGACY/OFF and STRUCTURED/ON requests must remain completely isolated");
            }
            assertNull(rc.getGraphEnabledOverride());
            assertNull(rc.getHeuristicRankingModeOverride());
        } finally {
            callers.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    @DisplayName("preparePlan scopes owner/signature binding clause-locally and keeps BackupStrategy::new seed target keys parseable")
    void testPreparePlanClauseLocalResolutionAndConstructorSeedTargetKey() {
        TestJdbcTemplate jdbc = new TestJdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                executedQueries.add(sql);
                executedArgs.add(args != null ? args.clone() : new Object[0]);
                if (sql.contains("WHERE (metadata->>'className' = ? OR metadata->>'className' = ?)")) {
                    String owner = String.valueOf(args[0]);
                    if ("OwnerA".equals(owner)) {
                        return (List<T>) List.of(new Document("decl-a-alpha", "void alpha() {}", Map.of(
                                "type", "METHOD", "className", "OwnerA", "elementName", "alpha",
                                "identityKey", "alpha()")));
                    }
                    if ("OwnerB".equals(owner)) {
                        return (List<T>) List.of(new Document("decl-b-beta", "void beta(int x) {}", Map.of(
                                "type", "METHOD", "className", "OwnerB", "elementName", "beta",
                                "identityKey", "beta(int)")));
                    }
                }
                return List.of();
            }
        };
        RetrievalConfig rc = new RetrievalConfig();
        RetrievalStrategySelector sel = new RetrievalStrategySelector(
                testVectorStore, jdbc, symbolExtractor, config, archBuilder,
                new ObjectMapper(), Runnable::run, new TestLuceneStore(rc), new ReciprocalRankFusion(rc), rc);

        // "alpha" appears in clause 1 with OwnerA and must bind only to OwnerA (not OwnerB),
        // while OwnerB does NOT get spurious OwnerB.alpha binding.
        StructuralQueryPlan plan = sel.preparePlan(
                "Who calls OwnerA alpha and who calls OwnerB.beta(int)?", QueryIntent.RELATIONSHIP, "repo-1");
        assertEquals(2, plan.clauses().size());
        assertTrue(plan.clauses().get(0).anchors().stream()
                .anyMatch(t -> "OwnerA".equals(t.owner()) && "alpha".equals(t.member())));
        assertFalse(plan.clauses().get(1).anchors().stream()
                .anyMatch(t -> "OwnerB".equals(t.owner()) && "alpha".equals(t.member())));
        assertTrue(plan.clauses().get(1).anchors().stream()
                .anyMatch(t -> "OwnerB".equals(t.owner()) && "beta".equals(t.member())
                        && List.of("int").equals(t.erasedSignature())));

        // Constructor targets produce parseable "Owner::new" target keys rather than "Owner.<init>"
        StructuralQueryPlan ctorPlan = StructuralQueryPlanner.plan("Who calls BackupStrategy::new?", QueryIntent.RELATIONSHIP);
        assertEquals("BackupStrategy::new", ctorPlan.targets().getFirst().symbol());
        var frontier = RetrievalStrategySelector.buildWeightedSeedFrontier(
                ctorPlan, List.of(), List.of(), List.of(), false);
        assertFalse(frontier.seeds().isEmpty());
        assertEquals("BackupStrategy::new", frontier.seeds().getFirst().targetKey());
        assertNotNull(com.shravan.astra.service.calls.CallTargetParser.parse(frontier.seeds().getFirst().targetKey()));
    }

    // ── Test doubles ──────────────────────────────────────────

    private static class RetrievalStrategyStrategyWrapper extends RetrievalStrategySelector {
        RetrievalStrategyStrategyWrapper(VectorStore vs, JdbcTemplate jt, SymbolExtractor se,
                                         IntentRetrievalConfig c, ArchitectureContextBuilder acb,
                                         ObjectMapper om, java.util.concurrent.Executor exec,
                                         LuceneGenerationStore ls, ReciprocalRankFusion rrf,
                                         RetrievalConfig rc) {
            super(vs, jt, se, c, acb, om, exec, ls, rrf, rc);
        }
    }

    private static class TestLuceneStore extends LuceneGenerationStore {
        List<Document> defaultSearchResults = List.of();
        boolean throwError = false;
        int callCount = 0;
        int lastTopK = -1;

        TestLuceneStore(RetrievalConfig config) {
            super(config, null, null);
        }

        @Override
        public List<Document> search(String repositoryId, String queryStr, int topK) {
            callCount++;
            this.lastTopK = topK;
            if (throwError) {
                throw new RuntimeException("Simulated Lucene index failure");
            }
            return defaultSearchResults;
        }

        @Override
        public boolean isGenerationReady(String repositoryId) {
            return !throwError;
        }

        @Override
        public boolean hasIndex(String repositoryId) {
            return !throwError;
        }

        @Override
        public Optional<String> getCurrentGeneration(String repositoryId) {
            return throwError ? Optional.empty() : Optional.of("test_gen");
        }

        @Override
        public List<Document> searchUnscoped(String queryStr, int topK) {
            callCount++;
            if (throwError) {
                throw new RuntimeException("Simulated Lucene unscoped failure");
            }
            return defaultSearchResults;
        }
    }

    private static class TestVectorStore implements VectorStore {
        List<Document> defaultSearchResults = List.of();
        boolean throwError = false;
        boolean filterByThreshold = false;
        int callCount = 0;
        SearchRequest lastSearchRequest;

        @Override public void add(List<Document> documents) {}
        @Override public void delete(List<String> idList) {}
        @Override public void delete(org.springframework.ai.vectorstore.filter.Filter.Expression filterExpression) {}
        @Override
        public List<Document> similaritySearch(String query) {
            callCount++;
            if (throwError) {
                throw new RuntimeException("Simulated VectorStore failure");
            }
            return defaultSearchResults;
        }
        @Override
        public List<Document> similaritySearch(SearchRequest request) {
            callCount++;
            this.lastSearchRequest = request;
            if (throwError) {
                throw new RuntimeException("Simulated VectorStore failure");
            }
            if (filterByThreshold && request != null && request.getSimilarityThreshold() > 0.0) {
                List<Document> filtered = new ArrayList<>();
                for (Document doc : defaultSearchResults) {
                    double score = doc.getScore() != null ? doc.getScore() : 0.0;
                    if (score >= request.getSimilarityThreshold()) {
                        filtered.add(doc);
                    }
                }
                int limit = (request.getTopK() > 0) ? Math.min(filtered.size(), request.getTopK()) : filtered.size();
                return filtered.subList(0, limit);
            }
            if (request != null && request.getTopK() > 0) {
                int limit = Math.min(defaultSearchResults.size(), request.getTopK());
                return defaultSearchResults.subList(0, limit);
            }
            return defaultSearchResults;
        }
    }

    private static class TestJdbcTemplate extends JdbcTemplate {
        final List<String> executedQueries = new ArrayList<>();
        final List<Object[]> executedArgs = new ArrayList<>();
        final Map<String, Document> parentResponses = new HashMap<>();
        List<Document> defaultMethodResponse = List.of();
        List<Document> defaultClassResponse = List.of();
        List<Document> defaultPackageResponse = List.of();
        List<Document> defaultTypeResponse = List.of();

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
            executedQueries.add(sql);
            executedArgs.add(args != null ? args.clone() : new Object[0]);

            List<T> results = new ArrayList<>();
            if (sql.contains("metadata->>'chunkId' = ANY (?)")) {
                if (args != null && args.length > 0 && args[0] instanceof String[]) {
                    String[] ids = (String[]) args[0];
                    for (String id : ids) {
                        Document doc = parentResponses.get(id);
                        if (doc != null) {
                            results.add((T) doc);
                        }
                        if (sql.contains("metadata->>'parent_chunk_id' = ANY (?)")) {
                            for (Document candidate : parentResponses.values()) {
                                if (id.equals(candidate.getMetadata().get("parent_chunk_id")) && candidate != doc) {
                                    results.add((T) candidate);
                                }
                            }
                        }
                    }
                }
            } else if (sql.contains("metadata->>'type' = ?")) {
                if (args != null && args.length > 0 && "PACKAGE".equals(args[0]) && !defaultPackageResponse.isEmpty()) {
                    results.addAll((List<T>) defaultPackageResponse);
                } else {
                    results.addAll((List<T>) defaultTypeResponse);
                }
            } else if (sql.contains("metadata->>'packageName' = ?")) {
                results.addAll((List<T>) defaultPackageResponse);
            } else if (sql.contains("metadata->>'className' = ?")) {
                results.addAll((List<T>) defaultClassResponse);
            } else if (sql.contains("metadata->>'methodName' = ?") || sql.contains("metadata->>'elementName' LIKE ?")) {
                results.addAll((List<T>) defaultMethodResponse);
            }
            return results;
        }
    }

    @Test
    void searchMetadataHitsStillExpandPromotedPlans() {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setGraphEnabled(true);
        TestLuceneStore sparse = new TestLuceneStore(rc);
        sparse.throwError = true;
        var graph = org.mockito.Mockito.mock(com.shravan.astra.graph.CodeGraphService.class);
        when(graph.expandConnectedNodes(anyString(), anyList(), anyList(), any()))
                .thenReturn(new com.shravan.astra.graph.CodeGraphService.GraphRetrievalOutcome(
                        com.shravan.astra.model.graph.GraphCoherenceResult.coherent("g1", "s1"), List.of(), List.of()));
        Document anchor = new Document("anchor", "void submit() {}", Map.of("chunkId", "anchor",
                "repositoryId", "repo-1", "type", "METHOD", "className", "OrderService", "elementName", "submit"));
        testJdbcTemplate.defaultClassResponse = List.of(anchor);
        testJdbcTemplate.defaultMethodResponse = List.of(anchor);
        testVectorStore.defaultSearchResults = List.of(anchor);
        var selector = new RetrievalStrategySelector(testVectorStore, testJdbcTemplate, symbolExtractor,
                new IntentRetrievalConfig(), archBuilder, new ObjectMapper(), null, sparse,
                new ReciprocalRankFusion(rc), rc, null, null, null, graph);
        for (String query : List.of("Where is OrderService.submit defined?", "What does OrderService.submit use?")) {
            var docs = selector.retrieve(query, QueryIntent.SEARCH, "repo-1", RetrievalStrategy.HYBRID);
            assertEquals(List.of("anchor"), docs.stream().map(Document::getId).toList());
            org.mockito.Mockito.verify(graph, org.mockito.Mockito.times(query.startsWith("Where") ? 0 : 1))
                    .expandConnectedNodes(anyString(), anyList(), anyList(), any());
        }
    }
}
