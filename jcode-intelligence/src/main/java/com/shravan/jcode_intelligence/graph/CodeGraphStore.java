package com.shravan.jcode_intelligence.graph;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ACID PostgreSQL store for versioned, generation-isolated code graphs.
 *
 * <p>Completed generations ({@code ACTIVE} / {@code SUPERSEDED}) are strictly fenced against
 * file retries, failed staging/publication runs, and stale indexing jobs via row-level
 * {@code FOR UPDATE} locking, {@code job_id} ownership checks, and monotonic
 * {@code generation_seq} ordering.
 */
@Repository
public class CodeGraphStore {

    private static final Logger log = LoggerFactory.getLogger(CodeGraphStore.class);
    private static final int BATCH_SIZE = 500;
    private static final String DELIMITER = "\u001F";

    private static final List<String> DDL_STATEMENTS = List.of(
            """
            CREATE TABLE IF NOT EXISTS code_graph_generations (
                repository_id VARCHAR NOT NULL,
                generation_id VARCHAR NOT NULL,
                job_id VARCHAR,
                sparse_generation_id VARCHAR,
                revision VARCHAR,
                generation_seq BIGINT GENERATED ALWAYS AS IDENTITY,
                status VARCHAR NOT NULL,
                coherent BOOLEAN NOT NULL DEFAULT TRUE,
                incoherence_reason TEXT,
                is_active BOOLEAN NOT NULL DEFAULT FALSE,
                node_count INT NOT NULL DEFAULT 0,
                edge_count INT NOT NULL DEFAULT 0,
                created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                published_at TIMESTAMPTZ,
                PRIMARY KEY (repository_id, generation_id)
            )
            """,
            """
            CREATE UNIQUE INDEX IF NOT EXISTS idx_code_graph_gen_active_repo
                ON code_graph_generations (repository_id)
                WHERE is_active = TRUE
            """,
            """
            CREATE TABLE IF NOT EXISTS code_graph_nodes (
                repository_id VARCHAR NOT NULL,
                generation_id VARCHAR NOT NULL,
                node_id VARCHAR NOT NULL,
                chunk_id VARCHAR NOT NULL,
                logical_id VARCHAR,
                parent_chunk_id VARCHAR,
                node_type VARCHAR NOT NULL,
                package_name VARCHAR,
                class_name VARCHAR,
                element_name VARCHAR,
                signature TEXT,
                identity_key TEXT,
                file_path VARCHAR,
                start_line INT NOT NULL DEFAULT 0,
                end_line INT NOT NULL DEFAULT 0,
                super_class VARCHAR,
                interfaces_text TEXT,
                modifiers_text TEXT,
                PRIMARY KEY (repository_id, generation_id, node_id),
                FOREIGN KEY (repository_id, generation_id)
                    REFERENCES code_graph_generations (repository_id, generation_id)
                    ON DELETE CASCADE
            )
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_code_graph_nodes_chunk
                ON code_graph_nodes (repository_id, generation_id, chunk_id)
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_code_graph_nodes_logical
                ON code_graph_nodes (repository_id, generation_id, logical_id)
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_code_graph_nodes_element
                ON code_graph_nodes (repository_id, generation_id, element_name)
            """,
            """
            CREATE TABLE IF NOT EXISTS code_graph_edges (
                repository_id VARCHAR NOT NULL,
                generation_id VARCHAR NOT NULL,
                edge_id VARCHAR NOT NULL,
                source_node_id VARCHAR NOT NULL,
                target_node_id VARCHAR NOT NULL,
                edge_kind VARCHAR NOT NULL,
                resolution_mode VARCHAR NOT NULL,
                source_chunk_id TEXT,
                target_chunk_id TEXT,
                file_path VARCHAR,
                call_line INT NOT NULL DEFAULT 0,
                call_column INT NOT NULL DEFAULT 0,
                callee_owner_fqn VARCHAR,
                callee_identity_key TEXT,
                snippet TEXT,
                edge_tier INT NOT NULL DEFAULT 1,
                edge_weight DOUBLE PRECISION NOT NULL DEFAULT 1.0,
                PRIMARY KEY (repository_id, generation_id, edge_id),
                FOREIGN KEY (repository_id, generation_id)
                    REFERENCES code_graph_generations (repository_id, generation_id)
                    ON DELETE CASCADE
            )
            """,
            """
            ALTER TABLE code_graph_edges
                ADD COLUMN IF NOT EXISTS edge_tier INT NOT NULL DEFAULT 1
            """,
            """
            ALTER TABLE code_graph_edges
                ADD COLUMN IF NOT EXISTS edge_weight DOUBLE PRECISION NOT NULL DEFAULT 1.0
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_code_graph_edges_source
                ON code_graph_edges (repository_id, generation_id, source_node_id)
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_code_graph_edges_target
                ON code_graph_edges (repository_id, generation_id, target_node_id)
            """,
            """
            CREATE INDEX IF NOT EXISTS idx_code_graph_edges_kind
                ON code_graph_edges (repository_id, generation_id, edge_kind)
            """
    );

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);
    private final Object schemaLock = new Object();
    private final Map<GenerationCacheKey, GenerationGraphSnapshot> snapshotCache = new ConcurrentHashMap<>();

    @Autowired
    public CodeGraphStore(
            @Autowired(required = false) JdbcTemplate jdbcTemplate,
            @Autowired(required = false) PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        PlatformTransactionManager resolvedTxMgr = transactionManager;
        if (resolvedTxMgr == null && jdbcTemplate != null) {
            DataSource ds = jdbcTemplate.getDataSource();
            if (ds != null) {
                resolvedTxMgr = new DataSourceTransactionManager(ds);
            }
        }
        this.transactionTemplate = resolvedTxMgr != null ? new TransactionTemplate(resolvedTxMgr) : null;
    }

    public CodeGraphStore(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, null);
    }

    @PostConstruct
    public void initBestEffort() {
        if (jdbcTemplate == null || jdbcTemplate.getDataSource() == null) {
            return;
        }
        try {
            initializeSchema();
        } catch (Exception e) {
            log.warn("Deferring code graph schema initialization until database is ready: {}", e.getMessage());
        }
    }

    public void initializeSchema() {
        if (jdbcTemplate == null) {
            return;
        }
        synchronized (schemaLock) {
            for (String ddl : DDL_STATEMENTS) {
                jdbcTemplate.execute(ddl);
            }
            schemaInitialized.set(true);
        }
    }

    public void ensureSchema() {
        if (jdbcTemplate == null) {
            throw new IllegalStateException("JdbcTemplate is not configured for CodeGraphStore");
        }
        if (!schemaInitialized.get()) {
            initializeSchema();
        }
    }

    // ── Staging & Fencing ─────────────────────────────────────

    /**
     * Opens or idempotently resumes a {@code STAGING} code-graph generation for {@code jobId}.
     * Refuses to reuse any completed, superseded, failed, incoherent, or differently-owned generation.
     */
    public GraphStagingSession beginStaging(String repositoryId,
                                            String generationId,
                                            String jobId,
                                            String sparseGenerationId,
                                            String revision) {
        String repo = requireNonBlank(repositoryId, "repositoryId");
        String gen = requireNonBlank(generationId, "generationId");
        String job = requireNonBlank(jobId, "jobId");
        ensureSchema();

        return inTransaction(status -> {
            List<LockedGenerationRow> existing = jdbcTemplate.query(
                    """
                    SELECT generation_id, job_id, sparse_generation_id, revision, generation_seq, status, is_active
                    FROM code_graph_generations
                    WHERE repository_id = ? AND generation_id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new LockedGenerationRow(
                            rs.getString("generation_id"),
                            rs.getString("job_id"),
                            rs.getString("sparse_generation_id"),
                            rs.getString("revision"),
                            rs.getLong("generation_seq"),
                            rs.getString("status"),
                            rs.getBoolean("is_active")
                    ),
                    repo, gen
            );

            if (!existing.isEmpty()) {
                LockedGenerationRow row = existing.get(0);
                if (!GraphGenerationStatus.STAGING.name().equals(row.status) || row.active) {
                    throw new IllegalStateException(
                            "Cannot stage into finalized generation '" + gen + "' for repository '" + repo
                                    + "' (status=" + row.status + ", active=" + row.active + ")");
                }
                if (row.jobId != null && !row.jobId.equals(job)) {
                    throw new IllegalStateException(
                            "Generation '" + gen + "' for repository '" + repo + "' is owned by job '"
                                    + row.jobId + "', rejecting job '" + job + "'");
                }
                jdbcTemplate.update(
                        """
                        UPDATE code_graph_generations
                        SET sparse_generation_id = COALESCE(?, sparse_generation_id),
                            revision = COALESCE(?, revision),
                            updated_at = NOW()
                        WHERE repository_id = ? AND generation_id = ? AND status = 'STAGING'
                        """,
                        sparseGenerationId, revision, repo, gen
                );
                return new GraphStagingSession(repo, gen, job, sparseGenerationId, revision, row.seq);
            }

            jdbcTemplate.update(
                    """
                    INSERT INTO code_graph_generations (
                        repository_id, generation_id, job_id, sparse_generation_id, revision,
                        status, coherent, is_active, node_count, edge_count
                    ) VALUES (?, ?, ?, ?, ?, 'STAGING', TRUE, FALSE, 0, 0)
                    """,
                    repo, gen, job, sparseGenerationId, revision
            );

            Long seq = jdbcTemplate.queryForObject(
                    "SELECT generation_seq FROM code_graph_generations WHERE repository_id = ? AND generation_id = ?",
                    Long.class,
                    repo, gen
            );
            long resolvedSeq = seq != null ? seq : 0L;
            return new GraphStagingSession(repo, gen, job, sparseGenerationId, revision, resolvedSeq);
        });
    }

    /**
     * Idempotently upserts staged nodes into the session's {@code STAGING} generation.
     * Completed generations and stale jobs are strictly rejected without modifying any rows.
     */
    public void upsertStagedNodes(GraphStagingSession session, Collection<GraphNodeRecord> nodes) {
        if (session == null || nodes == null || nodes.isEmpty()) {
            return;
        }
        ensureWritableSessionState(session);
        ensureSchema();

        Map<String, GraphNodeRecord> deduped = new LinkedHashMap<>();
        for (GraphNodeRecord node : nodes) {
            if (node != null && node.nodeId() != null && !node.nodeId().isBlank()) {
                deduped.put(node.nodeId(), node);
            }
        }
        if (deduped.isEmpty()) {
            return;
        }
        List<GraphNodeRecord> batchList = new ArrayList<>(deduped.values());

        inTransactionVoid(status -> {
            assertStagingOwnershipLocked(session);
            String sql = """
                    INSERT INTO code_graph_nodes (
                        repository_id, generation_id, node_id, chunk_id, logical_id, parent_chunk_id,
                        node_type, package_name, class_name, element_name, signature, identity_key,
                        file_path, start_line, end_line, super_class, interfaces_text, modifiers_text
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (repository_id, generation_id, node_id) DO UPDATE SET
                        chunk_id = EXCLUDED.chunk_id,
                        logical_id = EXCLUDED.logical_id,
                        parent_chunk_id = EXCLUDED.parent_chunk_id,
                        node_type = EXCLUDED.node_type,
                        package_name = EXCLUDED.package_name,
                        class_name = EXCLUDED.class_name,
                        element_name = EXCLUDED.element_name,
                        signature = EXCLUDED.signature,
                        identity_key = EXCLUDED.identity_key,
                        file_path = EXCLUDED.file_path,
                        start_line = EXCLUDED.start_line,
                        end_line = EXCLUDED.end_line,
                        super_class = EXCLUDED.super_class,
                        interfaces_text = EXCLUDED.interfaces_text,
                        modifiers_text = EXCLUDED.modifiers_text
                    """;
            jdbcTemplate.batchUpdate(sql, batchList, BATCH_SIZE, (ps, n) -> {
                ps.setString(1, session.getRepositoryId());
                ps.setString(2, session.getGenerationId());
                ps.setString(3, n.nodeId());
                ps.setString(4, n.chunkId());
                ps.setString(5, n.logicalId());
                ps.setString(6, n.parentChunkId());
                ps.setString(7, n.nodeType());
                ps.setString(8, n.packageName());
                ps.setString(9, n.className());
                ps.setString(10, n.elementName());
                ps.setString(11, n.signature());
                ps.setString(12, n.identityKey());
                ps.setString(13, n.filePath());
                ps.setInt(14, n.startLine());
                ps.setInt(15, n.endLine());
                ps.setString(16, n.superClass());
                ps.setString(17, joinList(n.interfaces()));
                ps.setString(18, joinList(n.modifiers()));
            });
        });
    }

    /**
     * Idempotently upserts staged edges into the session's {@code STAGING} generation.
     * Completed generations and stale jobs are strictly rejected without modifying any rows.
     */
    public void upsertStagedEdges(GraphStagingSession session, Collection<GraphEdgeRecord> edges) {
        if (session == null || edges == null || edges.isEmpty()) {
            return;
        }
        ensureWritableSessionState(session);
        ensureSchema();

        Map<String, GraphEdgeRecord> deduped = new LinkedHashMap<>();
        for (GraphEdgeRecord edge : edges) {
            if (edge != null && edge.edgeId() != null && !edge.edgeId().isBlank()) {
                deduped.put(edge.edgeId(), edge);
            }
        }
        if (deduped.isEmpty()) {
            return;
        }
        List<GraphEdgeRecord> batchList = new ArrayList<>(deduped.values());

        inTransactionVoid(status -> {
            assertStagingOwnershipLocked(session);
            String sql = """
                    INSERT INTO code_graph_edges (
                        repository_id, generation_id, edge_id, source_node_id, target_node_id,
                        edge_kind, resolution_mode, source_chunk_id, target_chunk_id,
                        file_path, call_line, call_column, callee_owner_fqn, callee_identity_key, snippet,
                        edge_tier, edge_weight
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (repository_id, generation_id, edge_id) DO UPDATE SET
                        source_node_id = EXCLUDED.source_node_id,
                        target_node_id = EXCLUDED.target_node_id,
                        edge_kind = EXCLUDED.edge_kind,
                        resolution_mode = EXCLUDED.resolution_mode,
                        source_chunk_id = EXCLUDED.source_chunk_id,
                        target_chunk_id = EXCLUDED.target_chunk_id,
                        file_path = EXCLUDED.file_path,
                        call_line = EXCLUDED.call_line,
                        call_column = EXCLUDED.call_column,
                        callee_owner_fqn = EXCLUDED.callee_owner_fqn,
                        callee_identity_key = EXCLUDED.callee_identity_key,
                        snippet = EXCLUDED.snippet,
                        edge_tier = EXCLUDED.edge_tier,
                        edge_weight = EXCLUDED.edge_weight
                    """;
            jdbcTemplate.batchUpdate(sql, batchList, BATCH_SIZE, (ps, e) -> {
                ps.setString(1, session.getRepositoryId());
                ps.setString(2, session.getGenerationId());
                ps.setString(3, e.edgeId());
                ps.setString(4, e.sourceNodeId());
                ps.setString(5, e.targetNodeId());
                ps.setString(6, e.edgeKind().name());
                ps.setString(7, e.resolutionMode());
                ps.setString(8, e.sourceChunkId());
                ps.setString(9, e.targetChunkId());
                ps.setString(10, e.filePath());
                ps.setInt(11, e.callLine());
                ps.setInt(12, e.callColumn());
                ps.setString(13, e.calleeOwnerFqn());
                ps.setString(14, e.calleeIdentityKey());
                ps.setString(15, e.snippet());
                ps.setInt(16, e.edgeTier());
                ps.setDouble(17, e.edgeWeight());
            });
        });
    }

    /**
     * Atomically verifies coherence, promotes {@code session} to {@code ACTIVE},
     * supersedes the prior active generation, and prunes superseded/failed rows so
     * no stale nodes or edges remain after edits/deletes/renames/signature changes.
     */
    public void publishGeneration(GraphStagingSession session) {
        if (session == null) {
            return;
        }
        ensureWritableSessionState(session);
        ensureSchema();

        inTransactionVoid(status -> {
            List<LockedGenerationRow> repoRows = jdbcTemplate.query(
                    """
                    SELECT generation_id, job_id, sparse_generation_id, revision, generation_seq, status, is_active
                    FROM code_graph_generations
                    WHERE repository_id = ?
                    ORDER BY generation_seq ASC
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new LockedGenerationRow(
                            rs.getString("generation_id"),
                            rs.getString("job_id"),
                            rs.getString("sparse_generation_id"),
                            rs.getString("revision"),
                            rs.getLong("generation_seq"),
                            rs.getString("status"),
                            rs.getBoolean("is_active")
                    ),
                    session.getRepositoryId()
            );

            LockedGenerationRow target = null;
            for (LockedGenerationRow row : repoRows) {
                if (session.getGenerationId().equals(row.generationId)) {
                    target = row;
                    break;
                }
            }
            if (target == null) {
                throw new IllegalStateException(
                        "Cannot publish missing staging generation '" + session.getGenerationId()
                                + "' for repository '" + session.getRepositoryId() + "'");
            }
            if (!GraphGenerationStatus.STAGING.name().equals(target.status) || target.active) {
                throw new IllegalStateException(
                        "Cannot publish generation '" + session.getGenerationId()
                                + "' with status=" + target.status);
            }
            if (target.jobId != null && !target.jobId.equals(session.getJobId())) {
                throw new IllegalStateException(
                        "Stale job '" + session.getJobId() + "' cannot publish generation owned by '"
                                + target.jobId + "'");
            }

            // Reject stale jobs that started before an already-completed newer generation
            for (LockedGenerationRow row : repoRows) {
                if (row.seq > target.seq && !GraphGenerationStatus.STAGING.name().equals(row.status)) {
                    throw new IllegalStateException(
                            "Stale graph publish rejected for repository '" + session.getRepositoryId()
                                    + "' (targetSeq=" + target.seq + ", newerSeq=" + row.seq + ")");
                }
            }

            // Referential coherence check within the staged generation
            Integer danglingCount = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*) FROM code_graph_edges e
                    WHERE e.repository_id = ? AND e.generation_id = ?
                      AND (
                        NOT EXISTS (
                            SELECT 1 FROM code_graph_nodes n
                            WHERE n.repository_id = e.repository_id
                              AND n.generation_id = e.generation_id
                              AND n.node_id = e.source_node_id
                        )
                        OR NOT EXISTS (
                            SELECT 1 FROM code_graph_nodes n
                            WHERE n.repository_id = e.repository_id
                              AND n.generation_id = e.generation_id
                              AND n.node_id = e.target_node_id
                        )
                      )
                    """,
                    Integer.class,
                    session.getRepositoryId(), session.getGenerationId()
            );
            if (danglingCount != null && danglingCount > 0) {
                throw new IllegalStateException(
                        "Graph coherence check failed for generation '" + session.getGenerationId()
                                + "': found " + danglingCount + " dangling edge(s)");
            }

            Integer nodeCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM code_graph_nodes WHERE repository_id = ? AND generation_id = ?",
                    Integer.class, session.getRepositoryId(), session.getGenerationId());
            Integer edgeCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM code_graph_edges WHERE repository_id = ? AND generation_id = ?",
                    Integer.class, session.getRepositoryId(), session.getGenerationId());

            jdbcTemplate.update(
                    """
                    UPDATE code_graph_generations
                    SET status = 'SUPERSEDED', is_active = FALSE, updated_at = NOW()
                    WHERE repository_id = ? AND is_active = TRUE AND generation_id <> ?
                    """,
                    session.getRepositoryId(), session.getGenerationId()
            );

            int updated = jdbcTemplate.update(
                    """
                    UPDATE code_graph_generations
                    SET status = 'ACTIVE',
                        is_active = TRUE,
                        coherent = TRUE,
                        incoherence_reason = NULL,
                        node_count = ?,
                        edge_count = ?,
                        published_at = NOW(),
                        updated_at = NOW()
                    WHERE repository_id = ? AND generation_id = ? AND status = 'STAGING'
                    """,
                    nodeCount != null ? nodeCount : 0,
                    edgeCount != null ? edgeCount : 0,
                    session.getRepositoryId(),
                    session.getGenerationId()
            );
            if (updated != 1) {
                throw new IllegalStateException(
                        "Failed to activate staged generation '" + session.getGenerationId()
                                + "' for repository '" + session.getRepositoryId() + "'");
            }

            // Prune prior superseded/failed/incoherent generations after promotion
            jdbcTemplate.update(
                    """
                    DELETE FROM code_graph_generations
                    WHERE repository_id = ?
                      AND generation_id <> ?
                      AND is_active = FALSE
                      AND status IN ('SUPERSEDED', 'FAILED', 'INCOHERENT')
                    """,
                    session.getRepositoryId(), session.getGenerationId()
            );
        });

        session.markPublished();
        evictCache(session.getRepositoryId());
    }

    /**
     * Discards a {@code STAGING} generation cleanly, leaving completed generations untouched
     * and ensuring zero visibility of uncommitted/failed staging rows.
     */
    public void discardStagingGeneration(GraphStagingSession session, String reason) {
        if (session == null || jdbcTemplate == null) {
            return;
        }
        try {
            ensureSchema();
            inTransactionVoid(status -> {
                jdbcTemplate.update(
                        """
                        DELETE FROM code_graph_generations
                        WHERE repository_id = ?
                          AND generation_id = ?
                          AND job_id = ?
                          AND status = 'STAGING'
                          AND is_active = FALSE
                        """,
                        session.getRepositoryId(), session.getGenerationId(), session.getJobId()
                );
            });
            session.markDiscarded();
            evictCache(session.getRepositoryId());
        } catch (Exception e) {
            log.warn("Failed to discard graph staging generation '{}' for '{}': {}",
                    session.getGenerationId(), session.getRepositoryId(), e.getMessage());
        }
    }

    /**
     * Records that a live generation cannot supply a coherent code graph, discarding any staged
     * nodes/edges for that generation while never modifying completed {@code ACTIVE} generation rows.
     */
    public void recordIncoherentGeneration(String repositoryId,
                                           String generationId,
                                           String jobId,
                                           String sparseGenerationId,
                                           String revision,
                                           String reason) {
        if (repositoryId == null || repositoryId.isBlank() || generationId == null || generationId.isBlank() || jdbcTemplate == null) {
            return;
        }
        String repo = repositoryId.trim();
        String gen = generationId.trim();
        String safeReason = (reason != null && !reason.isBlank()) ? reason.trim() : "Graph generation failed coherence validation";
        ensureSchema();

        inTransactionVoid(status -> {
            List<LockedGenerationRow> rows = jdbcTemplate.query(
                    """
                    SELECT generation_id, job_id, sparse_generation_id, revision, generation_seq, status, is_active
                    FROM code_graph_generations
                    WHERE repository_id = ? AND generation_id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new LockedGenerationRow(
                            rs.getString("generation_id"),
                            rs.getString("job_id"),
                            rs.getString("sparse_generation_id"),
                            rs.getString("revision"),
                            rs.getLong("generation_seq"),
                            rs.getString("status"),
                            rs.getBoolean("is_active")
                    ),
                    repo, gen
            );
            if (!rows.isEmpty()) {
                LockedGenerationRow existing = rows.get(0);
                if (GraphGenerationStatus.ACTIVE.name().equals(existing.status) || existing.active) {
                    log.warn("Refusing to mark active completed generation '{}' of '{}' as INCOHERENT", gen, repo);
                    return;
                }
                if (jobId != null && existing.jobId != null && !jobId.equals(existing.jobId)) {
                    log.warn("Refusing to mark generation '{}' owned by '{}' as INCOHERENT from stale job '{}'",
                            gen, existing.jobId, jobId);
                    return;
                }
                jdbcTemplate.update("DELETE FROM code_graph_edges WHERE repository_id = ? AND generation_id = ?", repo, gen);
                jdbcTemplate.update("DELETE FROM code_graph_nodes WHERE repository_id = ? AND generation_id = ?", repo, gen);
                jdbcTemplate.update(
                        """
                        UPDATE code_graph_generations
                        SET status = 'INCOHERENT',
                            coherent = FALSE,
                            is_active = FALSE,
                            incoherence_reason = ?,
                            sparse_generation_id = COALESCE(?, sparse_generation_id),
                            revision = COALESCE(?, revision),
                            node_count = 0,
                            edge_count = 0,
                            updated_at = NOW()
                        WHERE repository_id = ? AND generation_id = ?
                        """,
                        safeReason, sparseGenerationId, revision, repo, gen
                );
            } else {
                // Only insert if no newer completed generation already superseded it
                Long maxSeq = jdbcTemplate.queryForObject(
                        "SELECT COALESCE(MAX(generation_seq), 0) FROM code_graph_generations WHERE repository_id = ? AND status IN ('ACTIVE', 'SUPERSEDED')",
                        Long.class, repo
                );
                log.debug("Recording incoherent graph generation '{}' for repository '{}' (prior max seq={}): {}",
                        gen, repo, maxSeq, safeReason);
                jdbcTemplate.update(
                        """
                        INSERT INTO code_graph_generations (
                            repository_id, generation_id, job_id, sparse_generation_id, revision,
                            status, coherent, incoherence_reason, is_active, node_count, edge_count
                        ) VALUES (?, ?, ?, ?, ?, 'INCOHERENT', FALSE, ?, FALSE, 0, 0)
                        """,
                        repo, gen, jobId, sparseGenerationId, revision, safeReason
                );
            }
        });
        evictCache(repo);
    }

    /**
     * Deletes all code-graph generations, nodes, and edges for the given repository.
     * Intended to be called under {@link com.shravan.jcode_intelligence.service.impl.RepositoryManagementServiceImpl}'s removal guard.
     *
     * @return total number of removed graph records (generations + nodes + edges)
     */
    public int deleteRepositoryGraph(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank() || jdbcTemplate == null || jdbcTemplate.getDataSource() == null) {
            return 0;
        }
        String repo = repositoryId.trim();
        if (!hasInitializedGraphTables()) {
            evictCache(repo);
            return 0;
        }
        int removed = inTransaction(status -> {
            int deletedEdges = jdbcTemplate.update("DELETE FROM code_graph_edges WHERE repository_id = ?", repo);
            int deletedNodes = jdbcTemplate.update("DELETE FROM code_graph_nodes WHERE repository_id = ?", repo);
            int deletedGens = jdbcTemplate.update("DELETE FROM code_graph_generations WHERE repository_id = ?", repo);
            return deletedEdges + deletedNodes + deletedGens;
        });
        evictCache(repo);
        return removed;
    }

    private boolean hasInitializedGraphTables() {
        try {
            return Boolean.TRUE.equals(jdbcTemplate.execute((java.sql.Connection conn) -> {
                var meta = conn.getMetaData();
                String schema = conn.getSchema();
                return tableExists(meta, schema, "code_graph_generations")
                        && tableExists(meta, schema, "code_graph_nodes")
                        && tableExists(meta, schema, "code_graph_edges");
            }));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean tableExists(java.sql.DatabaseMetaData meta, String schema, String tableName) throws java.sql.SQLException {
        try (var rs = meta.getTables(null, schema, tableName, new String[]{"TABLE"})) {
            if (rs.next()) {
                return true;
            }
        }
        try (var rsUpper = meta.getTables(null, schema != null ? schema.toUpperCase(Locale.ROOT) : null,
                tableName.toUpperCase(Locale.ROOT), new String[]{"TABLE"})) {
            return rsUpper.next();
        }
    }

    // ── Coherence Assessment & Queries ────────────────────────

    /**
     * Assesses whether the repository can supply a coherent active graph matching {@code expectedSparseGenerationId}
     * (if provided).
     */
    public GraphCoherenceResult assessCoherence(String repositoryId, String expectedSparseGenerationId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return GraphCoherenceResult.unavailable("Repository ID is required for code-graph retrieval");
        }
        if (jdbcTemplate == null || jdbcTemplate.getDataSource() == null) {
            return GraphCoherenceResult.unavailable("Code graph database template is unavailable");
        }
        String repo = repositoryId.trim();
        try {
            ensureSchema();
            List<GraphGenerationRecord> generations = jdbcTemplate.query(
                    """
                    SELECT * FROM code_graph_generations
                    WHERE repository_id = ?
                    ORDER BY generation_seq DESC
                    """,
                    this::mapGenerationRow,
                    repo
            );
            if (generations.isEmpty()) {
                return GraphCoherenceResult.unavailable("No code graph generation indexed for repository '" + repo + "'");
            }
            Optional<GraphGenerationRecord> activeOpt = generations.stream()
                    .filter(GraphGenerationRecord::active)
                    .findFirst();
            Optional<GraphGenerationRecord> latestOpt = Optional.of(generations.get(0));

            if (expectedSparseGenerationId != null && !expectedSparseGenerationId.isBlank()) {
                String expected = expectedSparseGenerationId.trim();
                if (activeOpt.isPresent()) {
                    GraphGenerationRecord active = activeOpt.get();
                    boolean matchesExpected = expected.equals(active.sparseGenerationId())
                            || expected.equals(active.generationId());
                    if (matchesExpected) {
                        if (!active.coherent() || active.status() != GraphGenerationStatus.ACTIVE) {
                            String why = firstNonBlank(active.incoherenceReason(),
                                    "Graph generation '" + active.generationId() + "' is not coherent (status=" + active.status() + ")");
                            return GraphCoherenceResult.incoherent(active.generationId(), expected, why);
                        }
                        return GraphCoherenceResult.coherent(active.generationId(), expected);
                    }
                }
                Optional<GraphGenerationRecord> expectedRow = generations.stream()
                        .filter(g -> expected.equals(g.sparseGenerationId()) || expected.equals(g.generationId()))
                        .findFirst();
                if (expectedRow.isPresent()) {
                    GraphGenerationRecord rec = expectedRow.get();
                    String why = firstNonBlank(rec.incoherenceReason(),
                            "Graph generation '" + rec.generationId() + "' for sparse generation '" + expected
                                    + "' is in status " + rec.status() + " and cannot supply a coherent graph");
                    return GraphCoherenceResult.incoherent(activeOpt.map(GraphGenerationRecord::generationId).orElse(null),
                            expected, why);
                }
                if (activeOpt.isPresent()) {
                    GraphGenerationRecord active = activeOpt.get();
                    return GraphCoherenceResult.mismatch(
                            active.generationId(), expected,
                            "Active graph generation '" + active.generationId() + "' (sparse='"
                                    + active.sparseGenerationId() + "') does not match live sparse generation '" + expected + "'");
                }
                GraphGenerationRecord latest = latestOpt.get();
                String why = firstNonBlank(latest.incoherenceReason(),
                        "Latest graph generation '" + latest.generationId() + "' has status " + latest.status());
                return GraphCoherenceResult.incoherent(null, expected, why);
            }

            // No sparse generation expectation (sparse disabled or absent)
            if (latestOpt.isPresent()) {
                GraphGenerationRecord latest = latestOpt.get();
                if (latest.status() == GraphGenerationStatus.INCOHERENT
                        || latest.status() == GraphGenerationStatus.FAILED) {
                    if (activeOpt.isEmpty() || latest.generationSeq() > activeOpt.get().generationSeq()) {
                        String why = firstNonBlank(latest.incoherenceReason(),
                                "Latest graph generation '" + latest.generationId() + "' failed coherence (status=" + latest.status() + ")");
                        return GraphCoherenceResult.incoherent(
                                activeOpt.map(GraphGenerationRecord::generationId).orElse(null),
                                latest.generationId(),
                                why);
                    }
                }
            }
            if (activeOpt.isPresent()) {
                GraphGenerationRecord active = activeOpt.get();
                if (!active.coherent() || active.status() != GraphGenerationStatus.ACTIVE) {
                    return GraphCoherenceResult.incoherent(active.generationId(), active.generationId(),
                            firstNonBlank(active.incoherenceReason(), "Active graph generation is not coherent"));
                }
                return GraphCoherenceResult.coherent(active.generationId(), active.generationId());
            }

            GraphGenerationRecord latest = latestOpt.get();
            return GraphCoherenceResult.unavailable(
                    firstNonBlank(latest.incoherenceReason(),
                            "No active graph generation for repository '" + repo + "' (latest status=" + latest.status() + ")"));
        } catch (Exception e) {
            return GraphCoherenceResult.failed("Failed to query code graph coherence for '" + repo + "': " + e.getMessage());
        }
    }

    public Optional<GraphGenerationRecord> getActiveGeneration(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank() || jdbcTemplate == null) {
            return Optional.empty();
        }
        ensureSchema();
        List<GraphGenerationRecord> rows = jdbcTemplate.query(
                """
                SELECT * FROM code_graph_generations
                WHERE repository_id = ? AND is_active = TRUE
                LIMIT 1
                """,
                this::mapGenerationRow,
                repositoryId.trim()
        );
        return rows.stream().findFirst();
    }

    public Optional<GraphGenerationRecord> getLatestGeneration(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank() || jdbcTemplate == null) {
            return Optional.empty();
        }
        ensureSchema();
        List<GraphGenerationRecord> rows = jdbcTemplate.query(
                """
                SELECT * FROM code_graph_generations
                WHERE repository_id = ?
                ORDER BY generation_seq DESC
                LIMIT 1
                """,
                this::mapGenerationRow,
                repositoryId.trim()
        );
        return rows.stream().findFirst();
    }

    public Optional<GraphGenerationRecord> getGeneration(String repositoryId, String generationId) {
        if (repositoryId == null || repositoryId.isBlank() || generationId == null || generationId.isBlank() || jdbcTemplate == null) {
            return Optional.empty();
        }
        ensureSchema();
        List<GraphGenerationRecord> rows = jdbcTemplate.query(
                """
                SELECT * FROM code_graph_generations
                WHERE repository_id = ? AND generation_id = ?
                """,
                this::mapGenerationRow,
                repositoryId.trim(), generationId.trim()
        );
        return rows.stream().findFirst();
    }

    public List<GraphNodeRecord> getActiveNodes(String repositoryId) {
        Optional<GraphGenerationRecord> active = getActiveGeneration(repositoryId);
        if (active.isEmpty()) {
            return List.of();
        }
        return getNodesForGeneration(repositoryId, active.get().generationId());
    }

    public List<GraphNodeRecord> getNodesForGeneration(String repositoryId, String generationId) {
        if (repositoryId == null || repositoryId.isBlank() || generationId == null || generationId.isBlank() || jdbcTemplate == null) {
            return List.of();
        }
        ensureSchema();
        return jdbcTemplate.query(
                """
                SELECT * FROM code_graph_nodes
                WHERE repository_id = ? AND generation_id = ?
                ORDER BY chunk_id ASC, node_id ASC
                """,
                this::mapNodeRow,
                repositoryId.trim(), generationId.trim()
        );
    }

    public List<GraphEdgeRecord> getActiveEdges(String repositoryId) {
        Optional<GraphGenerationRecord> active = getActiveGeneration(repositoryId);
        if (active.isEmpty()) {
            return List.of();
        }
        return getEdgesForGeneration(repositoryId, active.get().generationId());
    }

    public List<GraphEdgeRecord> getEdgesForGeneration(String repositoryId, String generationId) {
        if (repositoryId == null || repositoryId.isBlank() || generationId == null || generationId.isBlank() || jdbcTemplate == null) {
            return List.of();
        }
        ensureSchema();
        return jdbcTemplate.query(
                """
                SELECT * FROM code_graph_edges
                WHERE repository_id = ? AND generation_id = ?
                ORDER BY source_node_id ASC, target_node_id ASC, edge_kind ASC, call_line ASC, call_column ASC, edge_id ASC
                """,
                this::mapEdgeRow,
                repositoryId.trim(), generationId.trim()
        );
    }

    /**
     * Finds connected neighbor node IDs in the specified coherent generation for a set of seed
     * node IDs or symbol names using default traversal bounds with {@code limit} applied.
     */
    public List<String> findNeighborNodeIds(String repositoryId,
                                            String generationId,
                                            Collection<String> seedNodeIds,
                                            Collection<String> seedSymbols,
                                            int limit) {
        int max = limit > 0 ? limit : 20;
        GraphTraversalOptions defaults = GraphTraversalOptions.defaults();
        GraphTraversalOptions options = new GraphTraversalOptions(
                defaults.maxHops(),
                defaults.hopDecay(),
                defaults.minScoreThreshold(),
                defaults.maxTier(),
                defaults.maxFanoutPerNode(),
                Math.max(defaults.maxVisitedNodes(), max),
                max
        );
        return traverseGeneration(repositoryId, generationId, seedNodeIds, seedSymbols, options, true)
                .stream()
                .map(GraphTraversalHit::nodeId)
                .toList();
    }

    /**
     * Bounded multi-hop weighted traversal within a single coherent generation.
     *
     * <p>When {@code useCache} is {@code true}, reads from an uncapped generation-level snapshot
     * cache so arbitrary query bounds produce identical results between cached and uncached SQL
     * paths with minimal SQL round-trips.
     */
    public List<GraphTraversalHit> traverseGeneration(String repositoryId,
                                                      String generationId,
                                                      Collection<String> seedNodeIds,
                                                      Collection<String> seedSymbols,
                                                      GraphTraversalOptions options,
                                                      boolean useCache) {
        if (repositoryId == null || repositoryId.isBlank() || generationId == null || generationId.isBlank() || jdbcTemplate == null) {
            return List.of();
        }
        String repo = repositoryId.trim();
        String gen = generationId.trim();
        GraphTraversalOptions effective = options != null ? options : GraphTraversalOptions.defaults();

        Set<String> explicitSeeds = new LinkedHashSet<>();
        if (seedNodeIds != null) {
            for (String id : seedNodeIds) {
                if (id != null && !id.isBlank()) {
                    explicitSeeds.add(id.trim());
                }
            }
        }
        List<String> syms = seedSymbols == null ? List.of() : seedSymbols.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (explicitSeeds.isEmpty() && syms.isEmpty()) {
            return List.of();
        }

        if (useCache) {
            GenerationGraphSnapshot snapshot = getOrLoadSnapshot(repo, gen);
            Set<String> resolvedSeeds = new LinkedHashSet<>(explicitSeeds);
            if (!syms.isEmpty()) {
                resolvedSeeds.addAll(snapshot.resolveSymbolNodeIds(syms));
            }
            if (resolvedSeeds.isEmpty()) {
                return List.of();
            }
            return runBoundedTraversal(snapshot.nodesById(), snapshot.incidentEdgesByNode(), resolvedSeeds, effective);
        }

        return traverseGenerationUncachedSql(repo, gen, explicitSeeds, syms, effective);
    }

    public void evictCache(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return;
        }
        String repo = repositoryId.trim();
        snapshotCache.keySet().removeIf(k -> k.repositoryId().equals(repo));
    }

    public void clearCache() {
        snapshotCache.clear();
    }

    private GenerationGraphSnapshot getOrLoadSnapshot(String repo, String gen) {
        GenerationCacheKey key = new GenerationCacheKey(repo, gen);
        GenerationGraphSnapshot cached = snapshotCache.get(key);
        if (cached != null) {
            return cached;
        }
        ensureSchema();
        List<GraphNodeRecord> nodes = jdbcTemplate.query(
                """
                SELECT * FROM code_graph_nodes
                WHERE repository_id = ? AND generation_id = ?
                ORDER BY chunk_id ASC, node_id ASC
                """,
                this::mapNodeRow,
                repo, gen
        );
        List<GraphEdgeRecord> edges = jdbcTemplate.query(
                """
                SELECT * FROM code_graph_edges
                WHERE repository_id = ? AND generation_id = ?
                ORDER BY source_node_id ASC, target_node_id ASC, edge_kind ASC, call_line ASC, call_column ASC, edge_id ASC
                """,
                this::mapEdgeRow,
                repo, gen
        );

        Map<String, GraphNodeRecord> nodesById = new HashMap<>(Math.max(16, nodes.size() * 2));
        for (GraphNodeRecord node : nodes) {
            if (node != null && node.nodeId() != null) {
                nodesById.put(node.nodeId(), node);
            }
        }
        Map<String, List<IncidentEdge>> incidentEdges = new HashMap<>();
        for (GraphEdgeRecord edge : edges) {
            if (edge == null || edge.sourceNodeId() == null || edge.targetNodeId() == null) {
                continue;
            }
            if (edge.sourceNodeId().equals(edge.targetNodeId())) {
                continue;
            }
            incidentEdges.computeIfAbsent(edge.sourceNodeId(), k -> new ArrayList<>())
                    .add(new IncidentEdge(edge.targetNodeId(), edge));
            incidentEdges.computeIfAbsent(edge.targetNodeId(), k -> new ArrayList<>())
                    .add(new IncidentEdge(edge.sourceNodeId(), edge));
        }

        GenerationGraphSnapshot snapshot = new GenerationGraphSnapshot(
                Collections.unmodifiableMap(nodesById),
                freezeIncidentLists(incidentEdges)
        );
        // Only cache non-empty/valid snapshots or when generation row exists; computeIfAbsent-like publish
        snapshotCache.putIfAbsent(key, snapshot);
        return snapshot;
    }

    private List<GraphTraversalHit> traverseGenerationUncachedSql(String repo,
                                                                  String gen,
                                                                  Set<String> explicitSeeds,
                                                                  List<String> syms,
                                                                  GraphTraversalOptions options) {
        ensureSchema();
        Set<String> resolvedSeeds = new LinkedHashSet<>(explicitSeeds);
        if (!syms.isEmpty()) {
            String[] symArray = syms.toArray(new String[0]);
            List<String> matchedBySymbol = jdbcTemplate.query(
                    """
                    SELECT node_id FROM code_graph_nodes
                    WHERE repository_id = ? AND generation_id = ?
                      AND (element_name = ANY (?) OR class_name = ANY (?) OR chunk_id = ANY (?))
                    """,
                    ps -> {
                        ps.setString(1, repo);
                        ps.setString(2, gen);
                        var arr = ps.getConnection().createArrayOf("text", symArray);
                        ps.setArray(3, arr);
                        ps.setArray(4, arr);
                        ps.setArray(5, arr);
                    },
                    (rs, rowNum) -> rs.getString(1)
            );
            resolvedSeeds.addAll(matchedBySymbol);
        }
        if (resolvedSeeds.isEmpty()) {
            return List.of();
        }

        Set<String> expandedForSql = new LinkedHashSet<>();
        Map<String, List<IncidentEdge>> incidentEdges = new HashMap<>();
        Set<String> seenIncidentKeys = new HashSet<>();
        Set<String> nodeIdsToHydrate = new LinkedHashSet<>(resolvedSeeds);

        Comparator<TraversalState> stateOrder = Comparator
                .comparingDouble(TraversalState::score).reversed()
                .thenComparingInt(TraversalState::hops)
                .thenComparing(TraversalState::nodeId);
        PriorityQueue<TraversalState> pq = new PriorityQueue<>(stateOrder);
        Map<String, TraversalState> bestState = new HashMap<>();
        List<String> sortedSeeds = new ArrayList<>(resolvedSeeds);
        Collections.sort(sortedSeeds);
        for (String seedId : sortedSeeds) {
            TraversalState initial = new TraversalState(seedId, 1.0, 0, Set.of(seedId), List.of());
            bestState.put(seedId, initial);
            pq.add(initial);
        }
        Map<String, TraversalState> settledNonSeeds = new LinkedHashMap<>();

        for (int hop = 0; hop < options.maxHops() && !pq.isEmpty(); hop++) {
            List<TraversalState> expandStates = new ArrayList<>();
            Set<String> batch = new LinkedHashSet<>();
            while (!pq.isEmpty()) {
                TraversalState current = pq.poll();
                TraversalState recordedBest = bestState.get(current.nodeId());
                if (recordedBest == null || isStrictlyBetter(recordedBest, current)) {
                    continue;
                }
                if (current.hops() > 0) {
                    if (settledNonSeeds.containsKey(current.nodeId())) {
                        TraversalState prevSettled = settledNonSeeds.get(current.nodeId());
                        if (!isStrictlyBetter(current, prevSettled)) {
                            continue;
                        }
                        settledNonSeeds.put(current.nodeId(), current);
                    } else {
                        if (settledNonSeeds.size() >= options.maxVisitedNodes()) {
                            break;
                        }
                        settledNonSeeds.put(current.nodeId(), current);
                    }
                }
                if (current.hops() < options.maxHops()
                        && current.score() * options.hopDecay() + 1e-12 >= options.minScoreThreshold()
                        && expandedForSql.add(current.nodeId())) {
                    expandStates.add(current);
                    batch.add(current.nodeId());
                } else if (current.hops() < options.maxHops()
                        && incidentEdges.containsKey(current.nodeId())) {
                    expandStates.add(current);
                }
            }
            if (!batch.isEmpty()) {
                String[] batchArr = batch.toArray(new String[0]);
                List<GraphEdgeRecord> hopEdges = jdbcTemplate.query(
                        """
                        SELECT * FROM code_graph_edges
                        WHERE repository_id = ?
                          AND generation_id = ?
                          AND edge_tier <= ?
                          AND (source_node_id = ANY (?) OR target_node_id = ANY (?))
                        ORDER BY edge_weight DESC, edge_tier ASC, edge_kind ASC, edge_id ASC
                        """,
                        ps -> {
                            var arr = ps.getConnection().createArrayOf("text", batchArr);
                            ps.setString(1, repo);
                            ps.setString(2, gen);
                            ps.setInt(3, options.maxTier());
                            ps.setArray(4, arr);
                            ps.setArray(5, arr);
                        },
                        this::mapEdgeRow
                );

                for (GraphEdgeRecord edge : hopEdges) {
                    if (edge == null || edge.sourceNodeId() == null || edge.targetNodeId() == null) {
                        continue;
                    }
                    if (edge.sourceNodeId().equals(edge.targetNodeId())) {
                        continue;
                    }
                    if (batch.contains(edge.sourceNodeId())) {
                        if (seenIncidentKeys.add(edge.sourceNodeId() + "|" + edge.edgeId() + "|" + edge.targetNodeId())) {
                            incidentEdges.computeIfAbsent(edge.sourceNodeId(), k -> new ArrayList<>())
                                    .add(new IncidentEdge(edge.targetNodeId(), edge));
                        }
                    }
                    if (batch.contains(edge.targetNodeId())) {
                        if (seenIncidentKeys.add(edge.targetNodeId() + "|" + edge.edgeId() + "|" + edge.sourceNodeId())) {
                            incidentEdges.computeIfAbsent(edge.targetNodeId(), k -> new ArrayList<>())
                                    .add(new IncidentEdge(edge.sourceNodeId(), edge));
                        }
                    }
                }
            }

            if (expandStates.isEmpty()) {
                break;
            }
            for (TraversalState current : expandStates) {
                List<IncidentEdge> topFanout = selectTopFanoutEdges(
                        incidentEdges.getOrDefault(current.nodeId(), List.of()),
                        options, resolvedSeeds, current.pathNodeIds());
                for (IncidentEdge incident : topFanout) {
                    String neighborId = incident.neighborNodeId();
                    double effectiveWeight = clampWeight(incident.edge().edgeWeight());
                    double nextScore = current.score() * effectiveWeight * options.hopDecay();
                    if (nextScore + 1e-12 < options.minScoreThreshold()) {
                        continue;
                    }
                    int nextHops = current.hops() + 1;
                    List<GraphEdgeRecord> nextEdges = new ArrayList<>(current.pathEdges().size() + 1);
                    nextEdges.addAll(current.pathEdges());
                    nextEdges.add(incident.edge());

                    Set<String> nextPathNodes = new HashSet<>(current.pathNodeIds().size() + 2);
                    nextPathNodes.addAll(current.pathNodeIds());
                    nextPathNodes.add(neighborId);

                    TraversalState candidate = new TraversalState(neighborId, nextScore, nextHops, nextPathNodes, nextEdges);
                    TraversalState existing = bestState.get(neighborId);
                    if (existing == null || isStrictlyBetter(candidate, existing)) {
                        if (!settledNonSeeds.containsKey(neighborId)
                                && settledNonSeeds.size() >= options.maxVisitedNodes()) {
                            continue;
                        }
                        bestState.put(neighborId, candidate);
                        nodeIdsToHydrate.add(neighborId);
                        pq.add(candidate);
                    }
                }
            }
        }

        // Only hydrate nodes referenced by surviving paths / hydrated traversal hits
        for (TraversalState state : bestState.values()) {
            nodeIdsToHydrate.add(state.nodeId());
            for (GraphEdgeRecord e : state.pathEdges()) {
                nodeIdsToHydrate.add(e.sourceNodeId());
                nodeIdsToHydrate.add(e.targetNodeId());
            }
        }

        Map<String, GraphNodeRecord> nodesById = new HashMap<>();
        if (!nodeIdsToHydrate.isEmpty()) {
            String[] idArr = nodeIdsToHydrate.toArray(new String[0]);
            List<GraphNodeRecord> hydrated = jdbcTemplate.query(
                    """
                    SELECT * FROM code_graph_nodes
                    WHERE repository_id = ? AND generation_id = ? AND node_id = ANY (?)
                    """,
                    ps -> {
                        ps.setString(1, repo);
                        ps.setString(2, gen);
                        ps.setArray(3, ps.getConnection().createArrayOf("text", idArr));
                    },
                    this::mapNodeRow
            );
            for (GraphNodeRecord node : hydrated) {
                if (node != null && node.nodeId() != null) {
                    nodesById.put(node.nodeId(), node);
                }
            }
        }
        return runBoundedTraversal(nodesById, incidentEdges, resolvedSeeds, options);
    }

    private static Map<String, List<IncidentEdge>> freezeIncidentLists(Map<String, List<IncidentEdge>> raw) {
        Map<String, List<IncidentEdge>> frozen = new HashMap<>(raw.size() * 2);
        for (Map.Entry<String, List<IncidentEdge>> e : raw.entrySet()) {
            frozen.put(e.getKey(), List.copyOf(e.getValue()));
        }
        return Collections.unmodifiableMap(frozen);
    }

    static List<GraphTraversalHit> runBoundedTraversal(Map<String, GraphNodeRecord> nodesById,
                                                         Map<String, List<IncidentEdge>> incidentEdgesByNode,
                                                         Set<String> resolvedSeeds,
                                                         GraphTraversalOptions options) {
        if (resolvedSeeds == null || resolvedSeeds.isEmpty()) {
            return List.of();
        }
        Comparator<TraversalState> stateOrder = Comparator
                .comparingDouble(TraversalState::score).reversed()
                .thenComparingInt(TraversalState::hops)
                .thenComparing(TraversalState::nodeId);

        PriorityQueue<TraversalState> pq = new PriorityQueue<>(stateOrder);
        Map<String, TraversalState> bestState = new HashMap<>();

        List<String> sortedSeeds = new ArrayList<>(resolvedSeeds);
        Collections.sort(sortedSeeds);
        for (String seedId : sortedSeeds) {
            TraversalState initial = new TraversalState(seedId, 1.0, 0, Set.of(seedId), List.of());
            bestState.put(seedId, initial);
            pq.add(initial);
        }

        Map<String, TraversalState> settledNonSeeds = new LinkedHashMap<>();

        while (!pq.isEmpty()) {
            TraversalState current = pq.poll();
            TraversalState recordedBest = bestState.get(current.nodeId());
            if (recordedBest == null || isStrictlyBetter(recordedBest, current)) {
                continue;
            }
            if (current.hops() > 0) {
                if (settledNonSeeds.containsKey(current.nodeId())) {
                    // Only re-settle if a strictly better path reached it after settlement
                    TraversalState prevSettled = settledNonSeeds.get(current.nodeId());
                    if (!isStrictlyBetter(current, prevSettled)) {
                        continue;
                    }
                    settledNonSeeds.put(current.nodeId(), current);
                } else {
                    if (settledNonSeeds.size() >= options.maxVisitedNodes()) {
                        break;
                    }
                    settledNonSeeds.put(current.nodeId(), current);
                }
            }
            if (current.hops() >= options.maxHops()) {
                continue;
            }

            List<IncidentEdge> topFanout = selectTopFanoutEdges(
                    incidentEdgesByNode.getOrDefault(current.nodeId(), List.of()),
                    options, resolvedSeeds, current.pathNodeIds());
            for (IncidentEdge incident : topFanout) {
                String neighborId = incident.neighborNodeId();
                double effectiveWeight = clampWeight(incident.edge().edgeWeight());
                double nextScore = current.score() * effectiveWeight * options.hopDecay();
                if (nextScore + 1e-12 < options.minScoreThreshold()) {
                    continue;
                }
                int nextHops = current.hops() + 1;
                List<GraphEdgeRecord> nextEdges = new ArrayList<>(current.pathEdges().size() + 1);
                nextEdges.addAll(current.pathEdges());
                nextEdges.add(incident.edge());

                Set<String> nextPathNodes = new HashSet<>(current.pathNodeIds().size() + 2);
                nextPathNodes.addAll(current.pathNodeIds());
                nextPathNodes.add(neighborId);

                TraversalState candidate = new TraversalState(neighborId, nextScore, nextHops, nextPathNodes, nextEdges);
                TraversalState existing = bestState.get(neighborId);
                if (existing == null || isStrictlyBetter(candidate, existing)) {
                    // Notice: if a settled node improves later, only allow if within maxVisitedNodes
                    if (!settledNonSeeds.containsKey(neighborId) && settledNonSeeds.size() >= options.maxVisitedNodes()) {
                        continue;
                    }
                    bestState.put(neighborId, candidate);
                    pq.add(candidate);
                }
            }
        }

        Comparator<GraphTraversalHit> hitOrder = Comparator
                .comparingDouble(GraphTraversalHit::score).reversed()
                .thenComparingInt(GraphTraversalHit::hops)
                .thenComparing(GraphTraversalHit::nodeId);

        List<GraphTraversalHit> hits = new ArrayList<>(settledNonSeeds.size());
        for (TraversalState state : settledNonSeeds.values()) {
            List<String> triplets = new ArrayList<>(state.pathEdges().size());
            for (GraphEdgeRecord edge : state.pathEdges()) {
                triplets.add(formatTriplet(edge, nodesById));
            }
            hits.add(new GraphTraversalHit(
                    state.nodeId(),
                    state.score(),
                    state.hops(),
                    nodesById.get(state.nodeId()),
                    triplets
            ));
        }
        hits.sort(hitOrder);
        if (hits.size() > options.maxCandidates()) {
            return List.copyOf(hits.subList(0, options.maxCandidates()));
        }
        return List.copyOf(hits);
    }

    private static List<IncidentEdge> selectTopFanoutEdges(List<IncidentEdge> rawEdges,
                                                            GraphTraversalOptions options,
                                                            Set<String> resolvedSeeds,
                                                            Set<String> pathNodeIds) {
        if (rawEdges == null || rawEdges.isEmpty()) {
            return List.of();
        }
        Comparator<IncidentEdge> edgeOrder = Comparator
                .comparingDouble((IncidentEdge ie) -> clampWeight(ie.edge().edgeWeight())).reversed()
                .thenComparingInt(ie -> ie.edge().edgeTier())
                .thenComparing(ie -> ie.edge().edgeKind().name())
                .thenComparing(IncidentEdge::neighborNodeId)
                .thenComparing(ie -> ie.edge().edgeId());

        List<IncidentEdge> filtered = new ArrayList<>();
        for (IncidentEdge ie : rawEdges) {
            if (ie == null || ie.edge() == null) {
                continue;
            }
            String neighborId = ie.neighborNodeId();
            if ((resolvedSeeds != null && resolvedSeeds.contains(neighborId))
                    || (pathNodeIds != null && pathNodeIds.contains(neighborId))) {
                continue;
            }
            if (ie.edge().edgeTier() <= options.maxTier() && ie.edge().edgeWeight() > 0.0) {
                filtered.add(ie);
            }
        }
        if (filtered.isEmpty()) {
            return List.of();
        }
        filtered.sort(edgeOrder);

        // Keep the highest-priority edge per distinct neighbor, preserving deterministic order
        Map<String, IncidentEdge> bestPerNeighbor = new LinkedHashMap<>();
        for (IncidentEdge ie : filtered) {
            bestPerNeighbor.putIfAbsent(ie.neighborNodeId(), ie);
            if (bestPerNeighbor.size() >= options.maxFanoutPerNode()) {
                break;
            }
        }
        return List.copyOf(bestPerNeighbor.values());
    }

    private static boolean isStrictlyBetter(TraversalState candidate, TraversalState existing) {
        int scoreCmp = Double.compare(candidate.score(), existing.score());
        if (scoreCmp != 0) {
            return scoreCmp > 0;
        }
        int hopCmp = Integer.compare(candidate.hops(), existing.hops());
        if (hopCmp != 0) {
            return hopCmp < 0;
        }
        String candKey = canonicalEdgePath(candidate.pathEdges());
        String existKey = canonicalEdgePath(existing.pathEdges());
        return candKey.compareTo(existKey) < 0;
    }

    private static String canonicalEdgePath(List<GraphEdgeRecord> edges) {
        if (edges == null || edges.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < edges.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(edges.get(i).edgeId());
        }
        return sb.toString();
    }

    private static double clampWeight(double w) {
        if (Double.isNaN(w) || w <= 0.0) {
            return 0.0;
        }
        return Math.min(w, 1.0);
    }

    static String formatTriplet(GraphEdgeRecord edge, Map<String, GraphNodeRecord> nodesById) {
        String sourceLabel = resolveNodeLabel(nodesById.get(edge.sourceNodeId()), edge.sourceChunkId(), edge.sourceNodeId());
        String targetLabel = resolveNodeLabel(nodesById.get(edge.targetNodeId()), edge.targetChunkId(), edge.targetNodeId());
        String predicate = edge.edgeKind() != null ? edge.edgeKind().name() : "RELATED_TO";
        return sanitizeLine(sourceLabel) + " -[" + predicate + "]-> " + sanitizeLine(targetLabel);
    }

    private static String resolveNodeLabel(GraphNodeRecord node, String fallbackChunkId, String fallbackNodeId) {
        if (node != null) {
            String cls = node.className();
            String elem = node.elementName();
            if (cls != null && !cls.isBlank() && elem != null && !elem.isBlank() && !cls.equals(elem)) {
                return cls.trim() + "." + elem.trim();
            }
            if (elem != null && !elem.isBlank()) {
                return elem.trim();
            }
            if (cls != null && !cls.isBlank()) {
                return cls.trim();
            }
            if (node.chunkId() != null && !node.chunkId().isBlank()) {
                return node.chunkId().trim();
            }
        }
        if (fallbackChunkId != null && !fallbackChunkId.isBlank()) {
            return fallbackChunkId.trim();
        }
        return fallbackNodeId != null ? fallbackNodeId : "unknown";
    }

    private static String sanitizeLine(String value) {
        return value == null ? "" : value.replace('\r', ' ').replace('\n', ' ').trim();
    }

    // ── Internal helpers ──────────────────────────────────────

    private Optional<GraphGenerationRecord> getGenerationBySparseOrGenId(String repo, String sparseOrGenId) {
        List<GraphGenerationRecord> rows = jdbcTemplate.query(
                """
                SELECT * FROM code_graph_generations
                WHERE repository_id = ? AND (sparse_generation_id = ? OR generation_id = ?)
                ORDER BY generation_seq DESC
                LIMIT 1
                """,
                this::mapGenerationRow,
                repo, sparseOrGenId, sparseOrGenId
        );
        return rows.stream().findFirst();
    }

    private void assertStagingOwnershipLocked(GraphStagingSession session) {
        List<LockedGenerationRow> rows = jdbcTemplate.query(
                """
                SELECT generation_id, job_id, sparse_generation_id, revision, generation_seq, status, is_active
                FROM code_graph_generations
                WHERE repository_id = ? AND generation_id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedGenerationRow(
                        rs.getString("generation_id"),
                        rs.getString("job_id"),
                        rs.getString("sparse_generation_id"),
                        rs.getString("revision"),
                        rs.getLong("generation_seq"),
                        rs.getString("status"),
                        rs.getBoolean("is_active")
                ),
                session.getRepositoryId(), session.getGenerationId()
        );
        if (rows.isEmpty()) {
            throw new IllegalStateException(
                    "Staging generation '" + session.getGenerationId() + "' does not exist for repository '"
                            + session.getRepositoryId() + "'");
        }
        LockedGenerationRow row = rows.get(0);
        if (!GraphGenerationStatus.STAGING.name().equals(row.status) || row.active) {
            throw new IllegalStateException(
                    "Generation '" + session.getGenerationId() + "' is finalized (status=" + row.status
                            + ", active=" + row.active + "); refusing mutation");
        }
        if (row.jobId != null && !row.jobId.equals(session.getJobId())) {
            throw new IllegalStateException(
                    "Stale job '" + session.getJobId() + "' rejected; generation owned by '" + row.jobId + "'");
        }
        Long newerFinalized = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM code_graph_generations
                WHERE repository_id = ? AND generation_seq > ? AND status <> 'STAGING'
                """,
                Long.class,
                session.getRepositoryId(), row.seq
        );
        if (newerFinalized != null && newerFinalized > 0) {
            throw new IllegalStateException(
                    "Stale job '" + session.getJobId() + "' rejected because a newer generation already completed for repository '"
                            + session.getRepositoryId() + "'");
        }
    }

    private void ensureWritableSessionState(GraphStagingSession session) {
        if (session.isPublished()) {
            throw new IllegalStateException("GraphStagingSession is already published: " + session.getGenerationId());
        }
        if (session.isDiscarded()) {
            throw new IllegalStateException("GraphStagingSession is already discarded: " + session.getGenerationId());
        }
    }

    private <T> T inTransaction(TransactionCallback<T> callback) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(callback);
        }
        return callback.doInTransaction(null);
    }

    private void inTransactionVoid(java.util.function.Consumer<org.springframework.transaction.TransactionStatus> consumer) {
        inTransaction(status -> {
            consumer.accept(status);
            return null;
        });
    }

    private GraphGenerationRecord mapGenerationRow(ResultSet rs, int rowNum) throws SQLException {
        return new GraphGenerationRecord(
                rs.getString("repository_id"),
                rs.getString("generation_id"),
                rs.getString("job_id"),
                rs.getString("sparse_generation_id"),
                rs.getString("revision"),
                rs.getLong("generation_seq"),
                GraphGenerationStatus.valueOf(rs.getString("status")),
                rs.getBoolean("coherent"),
                rs.getString("incoherence_reason"),
                rs.getBoolean("is_active"),
                rs.getInt("node_count"),
                rs.getInt("edge_count")
        );
    }

    private GraphNodeRecord mapNodeRow(ResultSet rs, int rowNum) throws SQLException {
        return new GraphNodeRecord(
                rs.getString("repository_id"),
                rs.getString("generation_id"),
                rs.getString("node_id"),
                rs.getString("chunk_id"),
                rs.getString("logical_id"),
                rs.getString("parent_chunk_id"),
                rs.getString("node_type"),
                rs.getString("package_name"),
                rs.getString("class_name"),
                rs.getString("element_name"),
                rs.getString("signature"),
                rs.getString("identity_key"),
                rs.getString("file_path"),
                rs.getInt("start_line"),
                rs.getInt("end_line"),
                rs.getString("super_class"),
                splitList(rs.getString("interfaces_text")),
                splitList(rs.getString("modifiers_text"))
        );
    }

    private GraphEdgeRecord mapEdgeRow(ResultSet rs, int rowNum) throws SQLException {
        GraphEdgeKind kind = GraphEdgeKind.valueOf(rs.getString("edge_kind"));
        String resolutionMode = rs.getString("resolution_mode");
        int tier = rs.getInt("edge_tier");
        if (rs.wasNull() || tier <= 0) {
            tier = GraphEdgeRecord.defaultTier(kind, resolutionMode);
        }
        double weight = rs.getDouble("edge_weight");
        if (rs.wasNull() || weight <= 0.0) {
            weight = GraphEdgeRecord.defaultWeight(kind, resolutionMode);
        }
        return new GraphEdgeRecord(
                rs.getString("repository_id"),
                rs.getString("generation_id"),
                rs.getString("edge_id"),
                rs.getString("source_node_id"),
                rs.getString("target_node_id"),
                kind,
                resolutionMode,
                rs.getString("source_chunk_id"),
                rs.getString("target_chunk_id"),
                rs.getString("file_path"),
                rs.getInt("call_line"),
                rs.getInt("call_column"),
                rs.getString("callee_owner_fqn"),
                rs.getString("callee_identity_key"),
                rs.getString("snippet"),
                tier,
                weight
        );
    }

    private static String joinList(List<String> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        return String.join(DELIMITER, items);
    }

    private static List<String> splitList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String[] parts = raw.split(DELIMITER);
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            if (!p.isBlank()) {
                out.add(p);
            }
        }
        return out;
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be null or blank");
        }
        return value.trim();
    }

    private static String firstNonBlank(String a, String b) {
        return (a != null && !a.isBlank()) ? a : b;
    }

    private record GenerationCacheKey(String repositoryId, String generationId) {
    }

    static final class GenerationGraphSnapshot {
        private final Map<String, GraphNodeRecord> nodesById;
        private final Map<String, List<IncidentEdge>> incidentEdgesByNode;

        GenerationGraphSnapshot(Map<String, GraphNodeRecord> nodesById,
                                Map<String, List<IncidentEdge>> incidentEdgesByNode) {
            this.nodesById = nodesById;
            this.incidentEdgesByNode = incidentEdgesByNode;
        }

        Map<String, GraphNodeRecord> nodesById() {
            return nodesById;
        }

        Map<String, List<IncidentEdge>> incidentEdgesByNode() {
            return incidentEdgesByNode;
        }

        Set<String> resolveSymbolNodeIds(Collection<String> symbols) {
            if (symbols == null || symbols.isEmpty()) {
                return Set.of();
            }
            Set<String> symSet = new HashSet<>(symbols);
            Set<String> matched = new LinkedHashSet<>();
            for (GraphNodeRecord node : nodesById.values()) {
                if ((node.elementName() != null && symSet.contains(node.elementName()))
                        || (node.className() != null && symSet.contains(node.className()))
                        || (node.chunkId() != null && symSet.contains(node.chunkId()))) {
                    matched.add(node.nodeId());
                }
            }
            return matched;
        }
    }

    record IncidentEdge(String neighborNodeId, GraphEdgeRecord edge) {
    }

    private record TraversalState(
            String nodeId,
            double score,
            int hops,
            Set<String> pathNodeIds,
            List<GraphEdgeRecord> pathEdges
    ) {
    }

    private record LockedGenerationRow(
            String generationId,
            String jobId,
            String sparseGenerationId,
            String revision,
            long seq,
            String status,
            boolean active
    ) {
    }
}
