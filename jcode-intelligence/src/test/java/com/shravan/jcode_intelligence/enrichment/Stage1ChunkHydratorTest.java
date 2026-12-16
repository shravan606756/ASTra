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
}
