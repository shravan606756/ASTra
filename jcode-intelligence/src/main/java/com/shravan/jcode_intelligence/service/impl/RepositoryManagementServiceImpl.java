package com.shravan.jcode_intelligence.service.impl;

import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.service.ArchitectureContextBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

@Service
public class RepositoryManagementServiceImpl implements RepositoryManagementService {

    private static final Logger log = LoggerFactory.getLogger(RepositoryManagementServiceImpl.class);

    private final JdbcTemplate jdbcTemplate;
    private final RepositoryConcurrencyManager concurrencyManager;
    private final LuceneGenerationStore luceneGenerationStore;
    private final CallSiteIndexStore callSiteIndexStore;
    private final CodeGraphService codeGraphService;
    private final RepositoryEnrichmentStateStore repositoryEnrichmentStateStore;
    private final ArchitectureContextBuilder architectureContextBuilder;
    private final EmbeddingQueueConfig config;
    private final String targetTableName;

    public RepositoryManagementServiceImpl(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, new RepositoryConcurrencyManager(), null, null, null, null);
    }

    public RepositoryManagementServiceImpl(JdbcTemplate jdbcTemplate,
            RepositoryConcurrencyManager concurrencyManager) {
        this(jdbcTemplate, concurrencyManager, null, null, null, null);
    }

    public RepositoryManagementServiceImpl(JdbcTemplate jdbcTemplate,
            RepositoryConcurrencyManager concurrencyManager,
            LuceneGenerationStore luceneGenerationStore) {
        this(jdbcTemplate, concurrencyManager, luceneGenerationStore, null, null, null);
    }

    public RepositoryManagementServiceImpl(JdbcTemplate jdbcTemplate,
            RepositoryConcurrencyManager concurrencyManager,
            LuceneGenerationStore luceneGenerationStore,
            EmbeddingQueueConfig config) {
        this(jdbcTemplate, concurrencyManager, luceneGenerationStore, config, null, null);
    }

    public RepositoryManagementServiceImpl(JdbcTemplate jdbcTemplate,
            RepositoryConcurrencyManager concurrencyManager,
            LuceneGenerationStore luceneGenerationStore,
            EmbeddingQueueConfig config,
            CallSiteIndexStore callSiteIndexStore) {
        this(jdbcTemplate, concurrencyManager, luceneGenerationStore, config, callSiteIndexStore, null);
    }

    public RepositoryManagementServiceImpl(JdbcTemplate jdbcTemplate,
            RepositoryConcurrencyManager concurrencyManager,
            LuceneGenerationStore luceneGenerationStore,
            EmbeddingQueueConfig config,
            CallSiteIndexStore callSiteIndexStore,
            CodeGraphService codeGraphService) {
        this(jdbcTemplate, concurrencyManager, luceneGenerationStore, config, callSiteIndexStore, codeGraphService, null);
    }

    public RepositoryManagementServiceImpl(JdbcTemplate jdbcTemplate,
            RepositoryConcurrencyManager concurrencyManager,
            LuceneGenerationStore luceneGenerationStore,
            EmbeddingQueueConfig config,
            CallSiteIndexStore callSiteIndexStore,
            CodeGraphService codeGraphService,
            RepositoryEnrichmentStateStore repositoryEnrichmentStateStore) {
        this(jdbcTemplate, concurrencyManager, luceneGenerationStore, config, callSiteIndexStore,
                codeGraphService, repositoryEnrichmentStateStore, null);
    }

    @Autowired
    public RepositoryManagementServiceImpl(JdbcTemplate jdbcTemplate,
            @Autowired(required = false) RepositoryConcurrencyManager concurrencyManager,
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore,
            @Autowired(required = false) EmbeddingQueueConfig config,
            @Autowired(required = false) CallSiteIndexStore callSiteIndexStore,
            @Autowired(required = false) CodeGraphService codeGraphService,
            @Autowired(required = false) RepositoryEnrichmentStateStore repositoryEnrichmentStateStore,
            @Autowired(required = false) ArchitectureContextBuilder architectureContextBuilder) {
        this.jdbcTemplate = jdbcTemplate;
        this.concurrencyManager = concurrencyManager != null ? concurrencyManager : new RepositoryConcurrencyManager();
        this.luceneGenerationStore = luceneGenerationStore;
        this.callSiteIndexStore = callSiteIndexStore;
        this.codeGraphService = codeGraphService;
        this.repositoryEnrichmentStateStore = repositoryEnrichmentStateStore;
        this.architectureContextBuilder = architectureContextBuilder;
        this.config = config != null ? config : new EmbeddingQueueConfig();
        this.targetTableName = this.config.getQualifiedTableName();
    }

    @jakarta.annotation.PostConstruct
    public void init() {
        String createTableSql = """
                    CREATE TABLE IF NOT EXISTS repository_statistics (
                        repository_id VARCHAR PRIMARY KEY,
                        total_chunks INT,
                        packages INT,
                        classes INT,
                        interfaces INT,
                        enums INT,
                        records INT,
                        fields INT,
                        constructors INT,
                        methods INT,
                        fragments INT,
                        largest_class VARCHAR,
                        largest_method VARCHAR,
                        indexing_time_ms BIGINT,
                        status VARCHAR DEFAULT 'CONSISTENT'
                    )
                """;
        jdbcTemplate.execute(createTableSql);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS repository_dense_promotion_pending (
                    repository_id VARCHAR NOT NULL,
                    generation_id VARCHAR NOT NULL,
                    PRIMARY KEY (repository_id, generation_id)
                )
                """);
        try {
            jdbcTemplate.execute("ALTER TABLE repository_statistics ADD COLUMN IF NOT EXISTS status VARCHAR DEFAULT 'CONSISTENT'");
        } catch (Exception ignored) {
            // For in-memory or databases where column already exists
        }
    }

    @Override
    public List<String> listRepositories() {
        // Also ensure repositories are returned if they exist in vector table OR
        // repository_statistics OR sparse index
        String sql = "SELECT DISTINCT repository_id FROM repository_statistics UNION SELECT DISTINCT metadata->>'repositoryId' FROM "
                + targetTableName + " WHERE metadata->>'repositoryId' IS NOT NULL";
        List<String> sqlRepos = jdbcTemplate.queryForList(sql, String.class);
        if (luceneGenerationStore != null) {
            Set<String> allRepos = new TreeSet<>(sqlRepos);
            allRepos.addAll(luceneGenerationStore.listRepositories());
            return new ArrayList<>(allRepos);
        }
        return sqlRepos;
    }

    @Override
    public boolean hasUsableIndex(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return false;
        }
        String safeRepoId = repositoryId.trim();

        String statusSql = "SELECT status FROM repository_statistics WHERE repository_id = ?";
        List<String> statuses = jdbcTemplate.queryForList(statusSql, String.class, safeRepoId);
        for (String status : statuses) {
            if ("INCONSISTENT".equalsIgnoreCase(status != null ? status.trim() : "")) {
                return false;
            }
        }

        String vectorSql = "SELECT EXISTS(SELECT 1 FROM " + targetTableName + " WHERE metadata->>'repositoryId' = ?)";
        Boolean hasDense = jdbcTemplate.queryForObject(vectorSql, Boolean.class, safeRepoId);
        if (Boolean.TRUE.equals(hasDense)) {
            return true;
        }

        if (luceneGenerationStore != null && LuceneGenerationStore.isValidRepositoryId(safeRepoId)) {
            return luceneGenerationStore.isGenerationReady(safeRepoId);
        }
        return false;
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public boolean removeRepository(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank for repository deletion");
        }
        String safeRepoId = repositoryId.trim();
        if (concurrencyManager != null) {
            concurrencyManager.acquireOrThrow(safeRepoId);
        }
        boolean releaseInSynchronization = false;
        try {
            boolean isSafeSparseId = LuceneGenerationStore.isValidRepositoryId(safeRepoId);
            // Check sparse and call-site existence before SQL deletion only if ID is safe for filesystem store
            boolean sparseExisted = isSafeSparseId && (luceneGenerationStore != null) && luceneGenerationStore.hasIndex(safeRepoId);
            boolean callSiteExisted = isSafeSparseId && (callSiteIndexStore != null) && callSiteIndexStore.hasIndex(safeRepoId);

            String sqlVector = "DELETE FROM " + targetTableName + " WHERE metadata->>'repositoryId' = ?";
            int deletedVectors = jdbcTemplate.update(sqlVector, safeRepoId);

            String sqlStats = "DELETE FROM repository_statistics WHERE repository_id = ?";
            int deletedStats = jdbcTemplate.update(sqlStats, safeRepoId);

            int deletedGraphRows = (codeGraphService != null) ? codeGraphService.deleteRepositoryGraph(safeRepoId) : 0;

            int deletedEnrichmentRows = (repositoryEnrichmentStateStore != null)
                    ? repositoryEnrichmentStateStore.deleteByRepositoryId(safeRepoId)
                    : 0;

            boolean removed = deletedVectors > 0 || deletedStats > 0 || deletedGraphRows > 0
                    || deletedEnrichmentRows > 0 || sparseExisted || callSiteExisted;

            boolean needsPostCommitCleanup = removed && isSafeSparseId && (luceneGenerationStore != null || callSiteIndexStore != null);
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    && TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        if (needsPostCommitCleanup) {
                            if (luceneGenerationStore != null) {
                                luceneGenerationStore.deleteRepositoryIndex(safeRepoId);
                            }
                            if (callSiteIndexStore != null) {
                                callSiteIndexStore.deleteRepositoryIndex(safeRepoId);
                            }
                        }
                    }

                    @Override
                    public void afterCompletion(int status) {
                        if (concurrencyManager != null) {
                            concurrencyManager.release(safeRepoId);
                        }
                    }
                });
                releaseInSynchronization = true;
            } else if (needsPostCommitCleanup) {
                if (luceneGenerationStore != null) {
                    luceneGenerationStore.deleteRepositoryIndex(safeRepoId);
                }
                if (callSiteIndexStore != null) {
                    callSiteIndexStore.deleteRepositoryIndex(safeRepoId);
                }
            }

            return removed;
        } finally {
            if (!releaseInSynchronization && concurrencyManager != null) {
                concurrencyManager.release(safeRepoId);
            }
        }
    }

    private String normalizeRepoId(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank");
        }
        return repositoryId.trim();
    }

    @Override
    public void saveRepositoryStats(String repositoryId,
            com.shravan.jcode_intelligence.model.IndexingStatistics stats) {
        String sql = """
                    INSERT INTO repository_statistics (
                        repository_id, total_chunks, packages, classes, interfaces, enums, records, fields, constructors, methods, fragments,
                        largest_class, largest_method, indexing_time_ms, status
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'CONSISTENT')
                    ON CONFLICT (repository_id) DO UPDATE SET
                        total_chunks = EXCLUDED.total_chunks,
                        packages = EXCLUDED.packages,
                        classes = EXCLUDED.classes,
                        interfaces = EXCLUDED.interfaces,
                        enums = EXCLUDED.enums,
                        records = EXCLUDED.records,
                        fields = EXCLUDED.fields,
                        constructors = EXCLUDED.constructors,
                        methods = EXCLUDED.methods,
                        fragments = EXCLUDED.fragments,
                        largest_class = EXCLUDED.largest_class,
                        largest_method = EXCLUDED.largest_method,
                        indexing_time_ms = EXCLUDED.indexing_time_ms,
                        status = 'CONSISTENT'
                """;

        jdbcTemplate.update(sql,
                repositoryId,
                stats.getTotalChunks(),
                stats.getPackages(),
                stats.getClasses(),
                stats.getInterfaces(),
                stats.getEnums(),
                stats.getRecords(),
                stats.getFields(),
                stats.getConstructors(),
                stats.getMethods(),
                stats.getFragments(),
                stats.getLargestClassName(),
                stats.getLargestMethodName(),
                stats.getIndexingDurationMs());
    }

    @Override
    public com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO getRepositoryStats(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank");
        }
        String safeRepoId = repositoryId.trim();
        String sql = "SELECT * FROM repository_statistics WHERE repository_id = ?";

        com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO dto = jdbcTemplate.query(sql, rs -> {
            if (rs.next()) {
                String status = "CONSISTENT";
                try {
                    String colVal = rs.getString("status");
                    if (colVal != null && !colVal.isBlank()) {
                        status = colVal;
                    }
                } catch (Exception ignored) {}

                return new com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO(
                        rs.getInt("packages"),
                        rs.getInt("classes"),
                        rs.getInt("interfaces"),
                        rs.getInt("enums"),
                        rs.getInt("records"),
                        rs.getInt("fields"),
                        rs.getInt("constructors"),
                        rs.getInt("methods"),
                        rs.getInt("fragments"),
                        rs.getInt("total_chunks"),
                        rs.getString("largest_class"),
                        rs.getString("largest_method"),
                        rs.getLong("indexing_time_ms"),
                        status);
            }
            return new com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO();
        }, safeRepoId);
        if (dto != null) {
            try {
                String liveSparseGen = (luceneGenerationStore != null && LuceneGenerationStore.isValidRepositoryId(safeRepoId))
                        ? luceneGenerationStore.getCurrentGeneration(safeRepoId).orElse(null)
                        : null;
                String stateGraphGenId = null;
                boolean blockedByMissingPublishedGraph = false;
                if (repositoryEnrichmentStateStore != null) {
                    var stateOpt = repositoryEnrichmentStateStore.findByRepositoryId(safeRepoId);
                    if (stateOpt.isPresent() || liveSparseGen != null) {
                        var eff = repositoryEnrichmentStateStore.getEffectiveStatus(safeRepoId, liveSparseGen);
                        dto.setEnrichmentStatus(eff.name());
                        if (eff == com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.ABSENT
                                || eff == com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus.PROVENANCE_MISSING) {
                            blockedByMissingPublishedGraph = true;
                        }
                    }
                    if (stateOpt.isPresent()) {
                        var state = stateOpt.get();
                        boolean stateMatchesLiveSparse = liveSparseGen == null
                                || liveSparseGen.equals(state.sparseGenerationId());
                        if (stateMatchesLiveSparse) {
                            if (state.sourceLocation() != null && !state.sourceLocation().isBlank()) {
                                dto.setSourceLocation(state.sourceLocation().trim());
                            }
                            if (state.sourceType() != null) {
                                dto.setSourceType(state.sourceType().name());
                            }
                            if (state.commitSha() != null && !state.commitSha().isBlank()) {
                                dto.setCommitSha(state.commitSha().trim());
                            }
                        }
                        if (state.graphGenerationId() == null || state.graphGenerationId().isBlank()) {
                            blockedByMissingPublishedGraph = true;
                        } else {
                            stateGraphGenId = state.graphGenerationId().trim();
                        }
                    }
                }
                if (!blockedByMissingPublishedGraph && codeGraphService != null && codeGraphService.getStore() != null) {
                    final String expectedGraphGenId = stateGraphGenId;
                    codeGraphService.getStore().getActiveGeneration(safeRepoId).ifPresent(activeGraph -> {
                        boolean graphGenMatches = expectedGraphGenId == null
                                || expectedGraphGenId.equals(activeGraph.generationId());
                        boolean sparseGenMatches = liveSparseGen == null
                                || activeGraph.sparseGenerationId() == null
                                || liveSparseGen.equals(activeGraph.sparseGenerationId());
                        if (graphGenMatches && sparseGenMatches) {
                            dto.setGraphNodeCount((long) activeGraph.nodeCount());
                            dto.setGraphEdgeCount((long) activeGraph.edgeCount());
                        }
                    });
                }
                if (luceneGenerationStore != null && LuceneGenerationStore.isValidRepositoryId(safeRepoId)
                        && (dto.getSourceLocation() == null || dto.getCommitSha() == null || dto.getSourceType() == null)) {
                    luceneGenerationStore.readActiveProvenance(safeRepoId).ifPresent(prov -> {
                        if (dto.getSourceLocation() == null && prov.location() != null && !prov.location().isBlank()) {
                            dto.setSourceLocation(prov.location().trim());
                        }
                        if (dto.getSourceType() == null && prov.sourceType() != null) {
                            dto.setSourceType(prov.sourceType().name());
                        }
                        if (dto.getCommitSha() == null && prov.commitSha() != null && !prov.commitSha().isBlank()) {
                            dto.setCommitSha(prov.commitSha().trim());
                        }
                    });
                    if (dto.getCommitSha() == null) {
                        luceneGenerationStore.readActiveLegacyIdentity(safeRepoId).ifPresent(identity -> {
                            if (identity.revision() != null && !identity.revision().isBlank()) {
                                dto.setCommitSha(identity.revision().trim());
                            }
                        });
                    }
                }
            } catch (Exception e) {
                log.debug("Unable to resolve enrichment status or provenance for repository '{}' stats: {}",
                        safeRepoId, e.getMessage());
            }
        }
        return dto;
    }

    @Override
    public void markRepositoryInconsistent(String repositoryId, String reason) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return;
        }
        String safeRepoId = repositoryId.trim();
        log.warn("[REPOSITORY INCONSISTENT] Marking repository '{}' as INCONSISTENT: {}", safeRepoId, reason);
        String sql = """
                INSERT INTO repository_statistics (repository_id, status)
                VALUES (?, 'INCONSISTENT')
                ON CONFLICT (repository_id) DO UPDATE SET status = 'INCONSISTENT'
                """;
        try {
            jdbcTemplate.update(sql, safeRepoId);
        } catch (Exception e) {
            log.error("Failed to mark repository '{}' as INCONSISTENT: {}", safeRepoId, e.getMessage(), e);
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Failed to mark repository '" + safeRepoId + "' as INCONSISTENT", e);
        }
    }

    @Override
    public int deleteRepositoryVectors(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return 0;
        }
        String safeRepoId = repositoryId.trim();
        String sql = "DELETE FROM " + targetTableName + " WHERE metadata->>'repositoryId' = ?";
        return jdbcTemplate.update(sql, safeRepoId);
    }

    @Override
    public int deleteVectorsByIds(java.util.Collection<String> vectorIds) {
        if (vectorIds == null || vectorIds.isEmpty()) {
            return 0;
        }
        List<String> validIds = vectorIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (validIds.isEmpty()) {
            return 0;
        }
        String sql = "DELETE FROM " + targetTableName + " WHERE id = ?::uuid";
        int[][] batchResults = jdbcTemplate.batchUpdate(sql, validIds, 500, (ps, id) -> ps.setString(1, id));
        int totalDeleted = 0;
        for (int[] batch : batchResults) {
            for (int count : batch) {
                if (count > 0) {
                    totalDeleted += count;
                }
            }
        }
        return totalDeleted;
    }

    @Override
    public Set<String> getRepositoryVectorIds(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return Collections.emptySet();
        }
        String safeRepoId = repositoryId.trim();
        String sql = "SELECT id::text FROM " + targetTableName + " WHERE metadata->>'repositoryId' = ?";
        try {
            List<String> ids = jdbcTemplate.query(sql, (rs, rowNum) -> rs.getString(1), safeRepoId);
            return new HashSet<>(ids);
        } catch (Exception e) {
            log.error("Failed to retrieve existing vector IDs for repository '{}': {}", safeRepoId, e.getMessage(), e);
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Failed to retrieve existing vector IDs for repository " + safeRepoId, e);
        }
    }

    @Override
    public int retagVectorGeneration(Collection<String> vectorIds, String generationId) {
        if (vectorIds == null || vectorIds.isEmpty()) {
            return 0;
        }
        List<String> validIds = vectorIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (validIds.isEmpty()) {
            return 0;
        }
        try {
            int totalUpdated = 0;
            if (generationId != null && !generationId.isBlank()) {
                String sql = "UPDATE " + targetTableName + " SET metadata = jsonb_set(metadata, '{generationId}', to_jsonb(?::text)) WHERE id = ?::uuid";
                int[][] batchResults = jdbcTemplate.batchUpdate(sql, validIds, 500, (ps, id) -> {
                    ps.setString(1, generationId);
                    ps.setString(2, id);
                });
                for (int[] batch : batchResults) {
                    for (int count : batch) {
                        if (count > 0) totalUpdated += count;
                    }
                }
            } else {
                String sql = "UPDATE " + targetTableName + " SET metadata = metadata - 'generationId' WHERE id = ?::uuid";
                int[][] batchResults = jdbcTemplate.batchUpdate(sql, validIds, 500, (ps, id) -> ps.setString(1, id));
                for (int[] batch : batchResults) {
                    for (int count : batch) {
                        if (count > 0) totalUpdated += count;
                    }
                }
            }
            return totalUpdated;
        } catch (Exception e) {
            log.warn("Failed to retag vector generation metadata: {}", e.getMessage());
            return 0;
        }
    }

    @Override
    public boolean supportsStagedVectorPromotion() {
        return jdbcTemplate != null;
    }

    @Override
    public void markStagedVectorPromotionPending(String repositoryId, String stagedGenerationId) {
        jdbcTemplate.update("""
                INSERT INTO repository_dense_promotion_pending (repository_id, generation_id)
                VALUES (?, ?) ON CONFLICT DO NOTHING
                """, repositoryId.trim(), stagedGenerationId.trim());
    }

    @Override
    public Set<String> findRepositoriesWithPendingDensePromotions() {
        return findRepositoriesWithPendingDensePromotionsInternal().repositories();
    }

    @Override
    public Optional<Set<String>> findRepositoriesWithPendingDensePromotionsIfComplete() {
        PendingPromotionDiscovery discovery = findRepositoriesWithPendingDensePromotionsInternal();
        return discovery.complete() ? Optional.of(discovery.repositories()) : Optional.empty();
    }

    private record PendingPromotionDiscovery(Set<String> repositories, boolean complete) {
    }

    private PendingPromotionDiscovery findRepositoriesWithPendingDensePromotionsInternal() {
        if (jdbcTemplate == null) {
            return new PendingPromotionDiscovery(Collections.emptySet(), true);
        }
        Set<String> pending = new LinkedHashSet<>();
        boolean markerOk = queryPendingRepoColumn(
                "SELECT DISTINCT repository_id FROM repository_dense_promotion_pending WHERE repository_id IS NOT NULL",
                "repository_dense_promotion_pending",
                pending);
        boolean stagedOk = queryPendingRepoColumn(
                "SELECT DISTINCT metadata->>'_stagedRepoId' FROM " + targetTableName
                        + " WHERE (metadata->>'_stagedRepoId') IS NOT NULL",
                targetTableName,
                pending);
        return new PendingPromotionDiscovery(pending, markerOk && stagedOk);
    }

    private boolean queryPendingRepoColumn(String sql, String sourceLabel, Set<String> out) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                List<String> rows = jdbcTemplate.queryForList(sql, String.class);
                if (rows != null) {
                    for (String repoId : rows) {
                        if (repoId != null && !repoId.isBlank()) {
                            out.add(repoId.trim());
                        }
                    }
                }
                return true;
            } catch (Exception e) {
                if (isMissingRelationError(e)) {
                    log.debug("Skipping {} lookup during startup check (table not initialized): {}",
                            sourceLabel, e.getMessage());
                    return true;
                }
                if (attempt == 1) {
                    log.debug("Retrying startup pending-promotion lookup on {} after error: {}",
                            sourceLabel, e.getMessage());
                } else {
                    log.warn("Failed startup pending-promotion lookup on {}; falling back to per-repository scan: {}",
                            sourceLabel, e.getMessage());
                }
            }
        }
        return false;
    }

    private static boolean isMissingRelationError(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            if (cur instanceof java.sql.SQLException sqlEx
                    && ("42P01".equals(sqlEx.getSQLState()) || "42S02".equals(sqlEx.getSQLState()))) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(java.util.Locale.ROOT);
                if ((lower.contains("relation") && lower.contains("does not exist"))
                        || lower.contains("no such table")
                        || (lower.contains("table") && lower.contains("not found"))) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public int promoteStagedVectors(String repositoryId, String stagedGenerationId) {
        if (jdbcTemplate == null || repositoryId == null || repositoryId.isBlank()
                || stagedGenerationId == null || stagedGenerationId.isBlank()) {
            return 0;
        }
        String safeRepoId = repositoryId.trim();
        String safeGenId = stagedGenerationId.trim();
        String promoteSql = String.format("""
                INSERT INTO %s (id, content, metadata, embedding)
                SELECT (metadata->>'_stagedTargetId')::uuid,
                       content,
                       ((metadata::jsonb - '_stagedTargetId' - '_stagedGenerationId' - '_stagedRepoId')
                           || jsonb_build_object('repositoryId', ?::text))::jsonb,
                       embedding
                FROM %s
                WHERE metadata->>'_stagedRepoId' = ?
                  AND metadata->>'_stagedGenerationId' = ?
                ON CONFLICT (id) DO UPDATE SET
                    content = EXCLUDED.content,
                    metadata = EXCLUDED.metadata,
                    embedding = EXCLUDED.embedding
                """, targetTableName, targetTableName);
        int promoted = jdbcTemplate.update(promoteSql, safeRepoId, safeRepoId, safeGenId);
        // A pending marker covers even an empty generation. Existing staged rows also
        // identify interrupted promotions created before the marker was introduced.
        boolean pending = promoted > 0 || Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM repository_dense_promotion_pending
                    WHERE repository_id = ? AND generation_id = ?)
                """, Boolean.class, safeRepoId, safeGenId));
        int deletedObsolete = 0;
        if (pending) {
            deletedObsolete = jdbcTemplate.update("DELETE FROM " + targetTableName
                    + " WHERE metadata->>'repositoryId' = ? AND metadata->>'generationId' IS DISTINCT FROM ?",
                    safeRepoId, safeGenId);
            discardStagedVectors(safeRepoId, safeGenId);
        }
        if (promoted > 0 || deletedObsolete > 0) {
            invalidateArchitectureStatsCache(safeRepoId);
        }
        return promoted;
    }

    /**
     * Invalidates cached chunk-type statistics for {@code repositoryId} once the surrounding
     * transaction commits (or immediately if no transaction synchronization is active).
     */
    private void invalidateArchitectureStatsCache(String repositoryId) {
        if (architectureContextBuilder == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    architectureContextBuilder.invalidateChunkTypeStatsCache(repositoryId);
                }
            });
        } else {
            architectureContextBuilder.invalidateChunkTypeStatsCache(repositoryId);
        }
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public int discardStagedVectors(String repositoryId, String stagedGenerationId) {
        if (jdbcTemplate == null || repositoryId == null || repositoryId.isBlank()
                || stagedGenerationId == null || stagedGenerationId.isBlank()) {
            return 0;
        }
        String safeRepoId = repositoryId.trim();
        String safeGenId = stagedGenerationId.trim();
        String deleteSql = String.format("""
                DELETE FROM %s
                WHERE metadata->>'_stagedRepoId' = ?
                  AND metadata->>'_stagedGenerationId' = ?
                """, targetTableName);
        int discarded = jdbcTemplate.update(deleteSql, safeRepoId, safeGenId);
        jdbcTemplate.update("""
                DELETE FROM repository_dense_promotion_pending
                WHERE repository_id = ? AND generation_id = ?
                """, safeRepoId, safeGenId);
        return discarded;
    }
}
