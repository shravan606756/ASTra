package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Streams Stage 1 chunk UUIDs and metadata maps for Stage 2 code-graph node hydration without
 * loading document {@code content} or dense {@code embedding} vectors into memory.
 */
@Component
public class Stage1ChunkHydrator {

    private static final Logger log = LoggerFactory.getLogger(Stage1ChunkHydrator.class);
    public static final int DEFAULT_SQL_PAGE_SIZE = 2000;
    public static final String LEGACY_PGVECTOR_GEN_PREFIX = "legacy_pgvector_";

    public enum HydrationSource {
        LUCENE,
        VECTOR_STORE
    }

    public record HydrationResult(HydrationSource source, long count) {
    }

    private record VectorMetadataRow(String id, String metadataJson) {
    }

    private final LuceneGenerationStore luceneGenerationStore;
    private final JdbcTemplate jdbcTemplate;
    private final LuceneDocumentMapper metadataMapper;
    private final RetrievalConfig retrievalConfig;
    private final String vectorTableName;
    private volatile int sqlPageSize = DEFAULT_SQL_PAGE_SIZE;

    @Autowired
    public Stage1ChunkHydrator(
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore,
            @Autowired(required = false) JdbcTemplate jdbcTemplate,
            @Autowired(required = false) EmbeddingQueueConfig embeddingQueueConfig,
            @Autowired(required = false) LuceneDocumentMapper metadataMapper,
            @Autowired(required = false) RetrievalConfig retrievalConfig) {
        this.luceneGenerationStore = luceneGenerationStore;
        this.jdbcTemplate = jdbcTemplate;
        this.metadataMapper = metadataMapper != null ? metadataMapper : new LuceneDocumentMapper();
        this.retrievalConfig = retrievalConfig;
        EmbeddingQueueConfig effectiveCfg = embeddingQueueConfig != null ? embeddingQueueConfig : new EmbeddingQueueConfig();
        this.vectorTableName = effectiveCfg.getQualifiedTableName();
    }

    public Stage1ChunkHydrator(LuceneGenerationStore luceneGenerationStore,
                               JdbcTemplate jdbcTemplate,
                               EmbeddingQueueConfig embeddingQueueConfig,
                               LuceneDocumentMapper metadataMapper) {
        this(luceneGenerationStore, jdbcTemplate, embeddingQueueConfig, metadataMapper, null);
    }

    public void setSqlPageSize(int sqlPageSize) {
        this.sqlPageSize = Math.max(1, sqlPageSize);
    }

    /**
     * Streams Stage 1 chunks from {@link LuceneGenerationStore} when sparse indexing is active,
     * falling back to keyset-paginated SQL on {@code vector_store} only when Lucene is absent/disabled.
     */
    public HydrationResult streamStage1Chunks(String repositoryId,
                                              String expectedSparseGenerationId,
                                              Consumer<ChunkMetadataView> consumer) throws IOException {
        Objects.requireNonNull(consumer, "consumer must not be null");
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank");
        }
        if (expectedSparseGenerationId == null || expectedSparseGenerationId.isBlank()) {
            throw new IllegalArgumentException("expectedSparseGenerationId must not be null or blank");
        }
        long startMs = System.currentTimeMillis();
        if (canUseLucene()) {
            Optional<String> liveLuceneGen = luceneGenerationStore.getCurrentGeneration(repositoryId);
            if (liveLuceneGen.isPresent() && !liveLuceneGen.get().isBlank()) {
                long count = luceneGenerationStore.streamMetadata(repositoryId, expectedSparseGenerationId, consumer);
                long hydrateMs = System.currentTimeMillis() - startMs;
                log.info("[STAGE-2 HYDRATE] repo='{}' backend={} sparseGen='{}' chunks={} hydrateMs={}",
                        repositoryId, HydrationSource.LUCENE, expectedSparseGenerationId, count, hydrateMs);
                return new HydrationResult(HydrationSource.LUCENE, count);
            }
            if (jdbcTemplate == null) {
                throw new LuceneGenerationStore.SparseGenerationMismatchException(
                        "Lucene index has no active generation for repository '" + repositoryId + "'");
            }
        }
        long count = streamFromVectorStore(repositoryId, expectedSparseGenerationId, consumer);
        long hydrateMs = System.currentTimeMillis() - startMs;
        log.info("[STAGE-2 HYDRATE] repo='{}' backend={} sparseGen='{}' chunks={} hydrateMs={}",
                repositoryId, HydrationSource.VECTOR_STORE, expectedSparseGenerationId, count, hydrateMs);
        return new HydrationResult(HydrationSource.VECTOR_STORE, count);
    }

    /**
     * Keyset-paginated metadata-only scan over {@code vector_store} projecting exclusively
     * {@code id::text} and {@code metadata::text} (never fetching {@code embedding} or {@code content}).
     */
    public long streamFromVectorStore(String repositoryId,
                                      String expectedSparseGenerationId,
                                      Consumer<ChunkMetadataView> consumer) {
        Objects.requireNonNull(consumer, "consumer must not be null");
        if (jdbcTemplate == null) {
            throw new IllegalStateException("JdbcTemplate is required for vector_store hydration fallback");
        }
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank");
        }
        if (expectedSparseGenerationId == null || expectedSparseGenerationId.isBlank()) {
            throw new IllegalArgumentException("expectedSparseGenerationId must not be null or blank");
        }

        String repo = repositoryId.trim();
        String gen = expectedSparseGenerationId.trim();
        int pageSize = Math.max(1, sqlPageSize);
        boolean legacyNullGenAllowed = gen.startsWith(LEGACY_PGVECTOR_GEN_PREFIX);
        String genPredicate = legacyNullGenAllowed
                ? "(metadata->>'generationId' = ? OR metadata->>'generationId' IS NULL)"
                : "metadata->>'generationId' = ?";

        String firstPageSql = "SELECT id::text AS doc_id, metadata::text AS metadata_json FROM " + vectorTableName
                + " WHERE metadata->>'repositoryId' = ? AND " + genPredicate + " ORDER BY id ASC LIMIT ?";
        String nextPageSql = "SELECT id::text AS doc_id, metadata::text AS metadata_json FROM " + vectorTableName
                + " WHERE metadata->>'repositoryId' = ? AND " + genPredicate + " AND id > ?::uuid ORDER BY id ASC LIMIT ?";

        String lastId = null;
        long total = 0L;
        while (true) {
            List<VectorMetadataRow> page = (lastId == null)
                    ? jdbcTemplate.query(
                            firstPageSql,
                            (rs, rowNum) -> new VectorMetadataRow(rs.getString("doc_id"), rs.getString("metadata_json")),
                            repo, gen, pageSize)
                    : jdbcTemplate.query(
                            nextPageSql,
                            (rs, rowNum) -> new VectorMetadataRow(rs.getString("doc_id"), rs.getString("metadata_json")),
                            repo, gen, lastId, pageSize);

            if (page.isEmpty()) {
                break;
            }
            for (VectorMetadataRow row : page) {
                if (row.id() == null || row.id().isBlank()) {
                    continue;
                }
                Map<String, Object> metadata = metadataMapper.parseMetadataJson(row.metadataJson());
                consumer.accept(new ChunkMetadataView(row.id(), metadata));
                total++;
                lastId = row.id();
            }
            if (page.size() < pageSize) {
                break;
            }
        }
        return total;
    }

    private boolean canUseLucene() {
        return luceneGenerationStore != null
                && luceneGenerationStore.isSparseEnabled()
                && (retrievalConfig == null || retrievalConfig.isSparseEnabled());
    }
}
