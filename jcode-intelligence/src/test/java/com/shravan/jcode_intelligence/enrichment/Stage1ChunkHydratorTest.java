package com.shravan.jcode_intelligence.enrichment;

import com.google.gson.Gson;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Stage1ChunkHydratorTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Lucene StoredFieldVisitor streams exact v3 UUIDs and full metadata without loading content, rejecting mismatched generations")
    void testLuceneMetadataStreamingParityAndGenerationFence() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore store = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        DocumentConverter converter = new DocumentConverter();
        CodeGraphExtractor extractor = new CodeGraphExtractor();

        try {
            CodeChunk typeChunk = new CodeChunk();
            typeChunk.setId("com.acme.OrderService::CLASS");
            typeChunk.setType("CLASS");
            typeChunk.setRepositoryId("repo-hyd");
            typeChunk.setPackageName("com.acme");
            typeChunk.setClassName("OrderService");
            typeChunk.setElementName("OrderService");
            typeChunk.setSignature("public class OrderService extends BaseService implements Auditable");
            typeChunk.setIdentityKey("OrderService");
            typeChunk.setFilePath("src/main/java/com/acme/OrderService.java");
            typeChunk.setStartLine(10);
            typeChunk.setEndLine(120);
            typeChunk.setSuperClass("BaseService");
            typeChunk.setInterfaces(List.of("Auditable"));
            typeChunk.setModifiers(List.of("public"));
            typeChunk.setContent("VERY_LARGE_BODY_SHOULD_NOT_BE_LOADED");

            CodeChunk fragChunk = new CodeChunk();
            fragChunk.setId("com.acme.OrderService::METHOD::place(java.lang.String)#frag0");
            fragChunk.setType("METHOD_FRAGMENT");
            fragChunk.setRepositoryId("repo-hyd");
            fragChunk.setPackageName("com.acme");
            fragChunk.setClassName("OrderService");
            fragChunk.setElementName("place#frag0");
            fragChunk.setMethodName("place");
            fragChunk.setParentCallableId("com.acme.OrderService::METHOD::place(java.lang.String)");
            fragChunk.setParentChunkId("com.acme.OrderService::CLASS");
            fragChunk.setFragmentIndex(0);
            fragChunk.setSignature("public void place(String orderId)");
            fragChunk.setIdentityKey("place(java.lang.String)");
            fragChunk.setFilePath("src/main/java/com/acme/OrderService.java");
            fragChunk.setStartLine(30);
            fragChunk.setEndLine(65);
            fragChunk.setModifiers(List.of("public"));
            fragChunk.setContent("FRAG_BODY_SHOULD_NOT_BE_LOADED");

            Document doc1 = converter.convert(typeChunk);
            Document doc2 = converter.convert(fragChunk);
            List<Document> docs = List.of(doc1, doc2);

            LuceneGenerationStore.StagingSession staging = store.stageGeneration("repo-hyd", "sha-abc");
            String sparseGen = staging.getGenerationName();
            staging.writeDocuments(docs);
            store.publishGeneration(staging);

            Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(store, null, new EmbeddingQueueConfig(), mapper, rc);
            List<ChunkMetadataView> streamedViews = new ArrayList<>();
            Stage1ChunkHydrator.HydrationResult result =
                    hydrator.streamStage1Chunks("repo-hyd", sparseGen, streamedViews::add);

            assertEquals(Stage1ChunkHydrator.HydrationSource.LUCENE, result.source());
            assertEquals(2L, result.count());
            assertEquals(2, streamedViews.size());

            for (ChunkMetadataView view : streamedViews) {
                assertFalse(view.metadata().containsKey("content"), "Metadata stream must never load content");
            }

            List<GraphNodeRecord> expectedNodes = extractor.toGraphNodes("repo-hyd", sparseGen, docs);
            List<GraphNodeRecord> actualNodes = streamedViews.stream()
                    .map(v -> extractor.toGraphNode("repo-hyd", sparseGen, v))
                    .toList();
            assertEquals(expectedNodes, actualNodes,
                    "Hydrated GraphNodeRecords must match DocumentConverter v3 UUIDs and fields bit-for-bit");

            // Fence check: wrong expectedSparseGenerationId must throw SparseGenerationMismatchException
            assertThrows(LuceneGenerationStore.SparseGenerationMismatchException.class, () ->
                    hydrator.streamStage1Chunks("repo-hyd", "gen_wrong_999", v -> {}));
            assertThrows(LuceneGenerationStore.SparseGenerationMismatchException.class, () ->
                    store.streamMetadata("repo-missing", sparseGen, v -> {}));
        } finally {
            store.close();
        }
    }

    @Test
    @DisplayName("vector_store SQL fallback paginates with keyset id > ?::uuid cursor and never selects embedding or content")
    void testVectorStoreKeysetPaginationFallbackWithoutEmbeddingOrContent() throws Exception {
        List<String> capturedSql = new ArrayList<>();
        List<UUID> allIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            allIds.add(UUID.fromString(String.format("00000000-0000-0000-0000-00000000000%d", i + 1)));
        }
        Gson gson = new Gson();

        JdbcTemplate jdbc = new JdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
                capturedSql.add(sql);
                assertFalse(sql.toLowerCase().contains("embedding"), "SQL fallback must never select embedding column");
                assertFalse(sql.toLowerCase().contains("content"), "SQL fallback must never select content column");
                assertTrue(sql.contains("metadata->>'repositoryId' = ?"));
                assertTrue(sql.contains("metadata->>'generationId' = ?"));

                UUID cursor = args.length == 4 ? UUID.fromString(String.valueOf(args[2])) : null;
                int limit = (Integer) args[args.length - 1];
                List<T> page = new ArrayList<>();
                for (int i = 0; i < allIds.size() && page.size() < limit; i++) {
                    UUID id = allIds.get(i);
                    if (cursor != null && id.compareTo(cursor) <= 0) {
                        continue;
                    }
                    try {
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("doc_id")).thenReturn(id.toString());
                        when(rs.getString("metadata_json")).thenReturn(gson.toJson(Map.of(
                                "repositoryId", "repo-sql",
                                "generationId", "gen-1",
                                "chunkId", "com.acme.C::METHOD::m" + i + "()",
                                "type", "METHOD",
                                "startLine", i + 1,
                                "endLine", i + 2
                        )));
                        page.add(rowMapper.mapRow(rs, page.size()));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return page;
            }
        };

        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(
                null, jdbc, new EmbeddingQueueConfig(), new LuceneDocumentMapper(), null);
        hydrator.setSqlPageSize(2);

        List<ChunkMetadataView> hydrated = new ArrayList<>();
        Stage1ChunkHydrator.HydrationResult result =
                hydrator.streamStage1Chunks("repo-sql", "gen-1", hydrated::add);

        assertEquals(Stage1ChunkHydrator.HydrationSource.VECTOR_STORE, result.source());
        assertEquals(5L, result.count());
        assertEquals(5, hydrated.size());
        assertEquals(3, capturedSql.size(), "5 rows with pageSize=2 must execute 3 keyset queries (2+2+1)");
        assertFalse(capturedSql.get(0).contains("AND id > ?::uuid"));
        assertTrue(capturedSql.get(1).contains("AND id > ?::uuid"));
        assertTrue(capturedSql.get(2).contains("AND id > ?::uuid"));
        assertEquals(allIds.stream().map(UUID::toString).toList(),
                hydrated.stream().map(ChunkMetadataView::id).toList());
        assertEquals(1, hydrated.get(0).metadata().get("startLine"));
    }

    @Test
    @DisplayName("Hydration source uses Lucene store enabled state when hydrator RetrievalConfig is null and preserves mismatch error when enabled")
    void testHydrationSourceUsesStoreEnabledStateWithNullConfig() throws Exception {
        Gson gson = new Gson();
        UUID sqlDocId = UUID.fromString("00000000-0000-0000-0000-000000000099");
        JdbcTemplate jdbc = new JdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
                try {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString("doc_id")).thenReturn(sqlDocId.toString());
                    when(rs.getString("metadata_json")).thenReturn(gson.toJson(Map.of(
                            "repositoryId", "repo-disabled",
                            "generationId", "gen-sql",
                            "chunkId", "com.acme.S::CLASS",
                            "type", "CLASS",
                            "startLine", 1,
                            "endLine", 5)));
                    return List.of(rowMapper.mapRow(rs, 0));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        // 1. Store disabled + hydrator retrievalConfig == null -> falls back to SQL
        RetrievalConfig disabledCfg = new RetrievalConfig();
        disabledCfg.setSparseEnabled(false);
        disabledCfg.setIndexDir(tempDir.resolve("sparse-disabled").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore disabledStore = new LuceneGenerationStore(
                disabledCfg, mapper, new LuceneQueryBuilder(disabledCfg));

        try {
            Stage1ChunkHydrator disabledHydrator = new Stage1ChunkHydrator(
                    disabledStore, jdbc, new EmbeddingQueueConfig(), mapper);
            List<ChunkMetadataView> fallbackViews = new ArrayList<>();
            Stage1ChunkHydrator.HydrationResult fallbackRes =
                    disabledHydrator.streamStage1Chunks("repo-disabled", "gen-sql", fallbackViews::add);
            assertEquals(Stage1ChunkHydrator.HydrationSource.VECTOR_STORE, fallbackRes.source());
            assertEquals(1L, fallbackRes.count());
        } finally {
            disabledStore.close();
        }

        // 2. Store enabled with an active generation + hydrator retrievalConfig == null -> stays on Lucene and preserves mismatch errors
        RetrievalConfig enabledCfg = new RetrievalConfig();
        enabledCfg.setSparseEnabled(true);
        enabledCfg.setIndexDir(tempDir.resolve("sparse-enabled").toString());
        LuceneGenerationStore enabledStore = new LuceneGenerationStore(
                enabledCfg, mapper, new LuceneQueryBuilder(enabledCfg));
        try {
            LuceneGenerationStore.StagingSession st = enabledStore.stageGeneration("repo-disabled", "sha-1");
            enabledStore.publishGeneration(st);
            Stage1ChunkHydrator enabledHydrator = new Stage1ChunkHydrator(
                    enabledStore, jdbc, new EmbeddingQueueConfig(), mapper);
            assertThrows(LuceneGenerationStore.SparseGenerationMismatchException.class, () ->
                    enabledHydrator.streamStage1Chunks("repo-disabled", "gen-missing", v -> {}));
        } finally {
            enabledStore.close();
        }
    }

    @Test
    @DisplayName("Enabled Lucene without repo directory falls back to vector_store SQL and supports legacy_pgvector_ NULL generationId matching")
    void testLuceneAbsentFallbackAndLegacyNullGenerationIdSql() throws Exception {
        Gson gson = new Gson();
        List<String> executedSql = new ArrayList<>();
        UUID legacyDocId = UUID.fromString("00000000-0000-0000-0000-000000000123");

        JdbcTemplate jdbc = new JdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
                executedSql.add(sql);
                try {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString("doc_id")).thenReturn(legacyDocId.toString());
                    when(rs.getString("metadata_json")).thenReturn(gson.toJson(Map.of(
                            "repositoryId", "jp",
                            "chunkId", "com.github.javaparser.JavaParser::CLASS",
                            "type", "CLASS",
                            "startLine", 1,
                            "endLine", 50)));
                    return List.of(rowMapper.mapRow(rs, 0));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        RetrievalConfig rc = new RetrievalConfig();
        rc.setSparseEnabled(true);
        rc.setIndexDir(tempDir.resolve("sparse-empty-jp").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore store = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        try {
            Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(
                    store, jdbc, new EmbeddingQueueConfig(), mapper, rc);

            // Lucene has no generation for "jp", and synthesized generation starts with legacy_pgvector_ -> falls back to SQL with IS NULL clause
            List<ChunkMetadataView> views = new ArrayList<>();
            Stage1ChunkHydrator.HydrationResult res =
                    hydrator.streamStage1Chunks("jp", "legacy_pgvector_jp", views::add);

            assertEquals(Stage1ChunkHydrator.HydrationSource.VECTOR_STORE, res.source());
            assertEquals(1L, res.count());
            assertEquals(legacyDocId.toString(), views.get(0).id());
            assertTrue(executedSql.get(0).contains("(metadata->>'generationId' = ? OR metadata->>'generationId' IS NULL)"));

            // Normal generation ID does not include IS NULL in SQL fallback
            executedSql.clear();
            Stage1ChunkHydrator.HydrationResult normalSqlRes =
                    hydrator.streamStage1Chunks("jp", "gen-explicit-99", v -> {});
            assertEquals(Stage1ChunkHydrator.HydrationSource.VECTOR_STORE, normalSqlRes.source());
            assertFalse(executedSql.get(0).contains("IS NULL"));
            assertTrue(executedSql.get(0).contains("metadata->>'generationId' = ?"));

            // Once Lucene DOES publish an active generation for "jp", mismatch throws SparseGenerationMismatchException
            LuceneGenerationStore.StagingSession st = store.stageGeneration("jp", "sha-jp");
            store.publishGeneration(st);
            assertThrows(LuceneGenerationStore.SparseGenerationMismatchException.class, () ->
                    hydrator.streamStage1Chunks("jp", "gen-wrong-xyz", v -> {}));
        } finally {
            store.close();
        }
    }
}
