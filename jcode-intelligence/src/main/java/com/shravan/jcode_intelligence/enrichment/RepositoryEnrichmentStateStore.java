package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.model.enrichment.EnrichmentAttemptStatus;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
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
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ACID PostgreSQL store tracking repository Stage 1 provenance and Stage 2 structural
 * enrichment status ({@code ABSENT}, {@code BUILDING}, {@code READY}, {@code DEGRADED},
 * {@code FAILED}, {@code PROVENANCE_MISSING}) fenced against stale {@code sparse_generation_id} transitions.
 */
@Repository
public class RepositoryEnrichmentStateStore {

    private static final Logger log = LoggerFactory.getLogger(RepositoryEnrichmentStateStore.class);
    private static final String TABLE_NAME = "repository_enrichment_state";

    private static final List<String> DDL_STATEMENTS = List.of(
            """
            CREATE TABLE IF NOT EXISTS repository_enrichment_state (
                repository_id VARCHAR(255) PRIMARY KEY,
                sparse_generation_id VARCHAR(255),
                source_type VARCHAR(32),
                source_location TEXT,
                git_branch VARCHAR(255),
                commit_sha VARCHAR(128),
                workspace_fingerprint VARCHAR(128),
                enrichment_status VARCHAR(32) NOT NULL,
                call_sites_generation_id VARCHAR(255),
                graph_generation_id VARCHAR(255),
                last_error TEXT,
                attempt_status VARCHAR(32),
                building_attempt_token VARCHAR(36),
                attempt_error TEXT,
                started_at TIMESTAMPTZ,
                updated_at TIMESTAMPTZ NOT NULL
            )
            """,
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS sparse_generation_id VARCHAR(255)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS source_type VARCHAR(32)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS source_location TEXT",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS git_branch VARCHAR(255)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS commit_sha VARCHAR(128)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS workspace_fingerprint VARCHAR(128)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS enrichment_status VARCHAR(32)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS call_sites_generation_id VARCHAR(255)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS graph_generation_id VARCHAR(255)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS last_error TEXT",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS attempt_status VARCHAR(32)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS attempt_error TEXT",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS building_attempt_token VARCHAR(36)",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS started_at TIMESTAMPTZ",
            "ALTER TABLE repository_enrichment_state ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ"
    );

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean(false);
    private final Object schemaLock = new Object();
    private final ConcurrentHashMap<String, String> activeBuildingAttemptTokens = new ConcurrentHashMap<>();
    private final ThreadLocal<String> lastAcquiredAttemptToken = new ThreadLocal<>();

    @Autowired
    public RepositoryEnrichmentStateStore(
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

    public RepositoryEnrichmentStateStore(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, null);
    }

    /**
     * Best-effort schema bootstrap during bean initialization; logs and defers if the database is not ready yet.
     */
    @PostConstruct
    public void initBestEffort() {
        if (jdbcTemplate == null || jdbcTemplate.getDataSource() == null) {
            return;
        }
        try {
            initializeSchema();
        } catch (Exception e) {
            log.warn("Deferring repository enrichment state schema initialization until database is ready: {}",
                    e.getMessage());
        }
    }

    /**
     * Applies additive DDL statements for {@code repository_enrichment_state} idempotently.
     */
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

    /**
     * Ensures the {@code repository_enrichment_state} schema exists before executing queries or updates.
     */
    public void ensureSchema() {
        if (jdbcTemplate == null) {
            throw new IllegalStateException("JdbcTemplate is not configured for RepositoryEnrichmentStateStore");
        }
        if (!schemaInitialized.get()) {
            initializeSchema();
        }
    }

    /**
     * Atomically upserts Stage 1 publication metadata and resets Stage 2 enrichment status to {@code ABSENT}.
     */
    public void recordStage1Published(String repositoryId,
                                      String sparseGenerationId,
                                      EnrichmentSourceType sourceType,
                                      String sourceLocation,
                                      String gitBranch,
                                      String commitSha) {
        recordStage1PublishedInternal(
                repositoryId, sparseGenerationId, sourceType, sourceLocation, gitBranch, commitSha, null);
    }

    /**
     * Atomically upserts Stage 1 publication metadata (including {@code workspaceFingerprint})
     * and resets Stage 2 enrichment status to {@code ABSENT}.
     */
    public void recordStage1Published(String repositoryId,
                                      String sparseGenerationId,
                                      EnrichmentSourceType sourceType,
                                      String sourceLocation,
                                      String gitBranch,
                                      String commitSha,
                                      String workspaceFingerprint) {
        if (trimToNull(workspaceFingerprint) == null) {
            recordStage1Published(
                    repositoryId, sparseGenerationId, sourceType, sourceLocation, gitBranch, commitSha);
            return;
        }
        recordStage1PublishedInternal(
                repositoryId, sparseGenerationId, sourceType, sourceLocation, gitBranch, commitSha,
                workspaceFingerprint);
    }

    /**
     * Atomically upserts Stage 1 publication metadata strictly from a durable {@link Stage1Provenance} manifest.
     */
    public void recordStage1Published(String repositoryId, Stage1Provenance provenance) {
        if (provenance == null) {
            throw new IllegalArgumentException("provenance must not be null");
        }
        recordStage1Published(
                repositoryId,
                provenance.sparseGenerationId(),
                provenance.sourceType(),
                provenance.location(),
                provenance.branch(),
                provenance.commitSha(),
                provenance.workspaceFingerprint());
    }

    /**
     * Conditionally reconstructs Stage 1 provenance state only if the persisted row still
     * matches {@code expectedPriorState} (or does not exist when {@code expectedPriorState == null}).
     * Prevents background/startup reconciliation from overwriting concurrent enrichment or newer Stage 1 state.
     *
     * @return {@code true} if the row was inserted or updated; {@code false} if skipped due to concurrent modification
     */
    public boolean reconstructStage1IfStateUnchanged(String repositoryId,
                                                     Stage1Provenance provenance,
                                                     RepositoryEnrichmentState expectedPriorState) {
        if (jdbcTemplate == null || provenance == null) {
            return false;
        }
        String repo = requireNonBlank(repositoryId, "repositoryId");
        String sparseGen = trimToNull(provenance.sparseGenerationId());
        String srcType = provenance.sourceType() != null ? provenance.sourceType().name() : null;
        String srcLoc = trimToNull(provenance.location());
        String branch = trimToNull(provenance.branch());
        String sha = trimToNull(provenance.commitSha());
        String fingerprint = trimToNull(provenance.workspaceFingerprint());

        if (provenance.sourceType() == EnrichmentSourceType.GIT && sha == null) {
            throw new IllegalArgumentException(
                    "Non-legacy GIT Stage 1 provenance requires a non-blank commitSha for repository '" + repo + "'");
        }

        ensureSchema();
        Integer updated = inTransaction(() -> {
            if (expectedPriorState == null) {
                return jdbcTemplate.update(
                        """
                        INSERT INTO repository_enrichment_state (
                            repository_id, sparse_generation_id, source_type, source_location,
                            git_branch, commit_sha, workspace_fingerprint, enrichment_status,
                            call_sites_generation_id, graph_generation_id, last_error,
                            attempt_status, attempt_error, started_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, 'ABSENT', NULL, NULL, NULL, 'IDLE', NULL, NULL, NOW())
                        ON CONFLICT (repository_id) DO NOTHING
                        """,
                        repo, sparseGen, srcType, srcLoc, branch, sha, fingerprint
                );
            }
            String expectedAttempt = expectedPriorState.attemptStatus() != null
                    ? expectedPriorState.attemptStatus().name()
                    : "IDLE";
            return jdbcTemplate.update(
                    """
                    UPDATE repository_enrichment_state
                    SET sparse_generation_id = ?,
                        source_type = ?,
                        source_location = ?,
                        git_branch = ?,
                        commit_sha = ?,
                        workspace_fingerprint = ?,
                        enrichment_status = 'ABSENT',
                        call_sites_generation_id = NULL,
                        graph_generation_id = NULL,
                        last_error = NULL,
                        attempt_status = 'IDLE',
                        building_attempt_token = NULL,
                        attempt_error = NULL,
                        started_at = NULL,
                        updated_at = NOW()
                    WHERE repository_id = ?
                      AND sparse_generation_id IS NOT DISTINCT FROM ?
                      AND enrichment_status = ?
                      AND call_sites_generation_id IS NOT DISTINCT FROM ?
                      AND graph_generation_id IS NOT DISTINCT FROM ?
                      AND COALESCE(attempt_status, 'IDLE') = ?
                    """,
                    sparseGen, srcType, srcLoc, branch, sha, fingerprint,
                    repo,
                    expectedPriorState.sparseGenerationId(),
                    expectedPriorState.enrichmentStatus().name(),
                    expectedPriorState.callSitesGenerationId(),
                    expectedPriorState.graphGenerationId(),
                    expectedAttempt
            );
        });
        return updated != null && updated == 1;
    }

    private void recordStage1PublishedInternal(String repositoryId,
                                               String sparseGenerationId,
                                               EnrichmentSourceType sourceType,
                                               String sourceLocation,
                                               String gitBranch,
                                               String commitSha,
                                               String workspaceFingerprint) {
        String repo = requireNonBlank(repositoryId, "repositoryId");
        String sparseGen = trimToNull(sparseGenerationId);
        String srcType = sourceType != null ? sourceType.name() : null;
        String srcLoc = trimToNull(sourceLocation);
        String branch = trimToNull(gitBranch);
        String sha = trimToNull(commitSha);
        String fingerprint = trimToNull(workspaceFingerprint);

        if (sourceType == EnrichmentSourceType.GIT && sha == null) {
            throw new IllegalArgumentException(
                    "Non-legacy GIT Stage 1 provenance requires a non-blank commitSha for repository '" + repo + "'");
        }

        ensureSchema();
        inTransactionVoid(() -> jdbcTemplate.update(
                """
                INSERT INTO repository_enrichment_state (
                    repository_id, sparse_generation_id, source_type, source_location,
                    git_branch, commit_sha, workspace_fingerprint, enrichment_status,
                    call_sites_generation_id, graph_generation_id, last_error,
                    attempt_status, attempt_error, started_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 'ABSENT', NULL, NULL, NULL, 'IDLE', NULL, NULL, NOW())
                ON CONFLICT (repository_id) DO UPDATE SET
                    sparse_generation_id = EXCLUDED.sparse_generation_id,
                    source_type = EXCLUDED.source_type,
                    source_location = EXCLUDED.source_location,
                    git_branch = EXCLUDED.git_branch,
                    commit_sha = EXCLUDED.commit_sha,
                    workspace_fingerprint = EXCLUDED.workspace_fingerprint,
                    enrichment_status = 'ABSENT',
                    call_sites_generation_id = NULL,
                    graph_generation_id = NULL,
                    last_error = NULL,
                    attempt_status = 'IDLE',
                    building_attempt_token = NULL,
                    attempt_error = NULL,
                    started_at = NULL,
                    updated_at = NOW()
                """,
                repo, sparseGen, srcType, srcLoc, branch, sha, fingerprint
        ));
    }

    /**
     * Atomically acquires the {@code BUILDING} attempt lock for {@code expectedSparseGenerationId}.
     * Reader-facing {@code enrichment_status} transitions to {@code BUILDING} only when no published
     * {@code READY} or {@code DEGRADED} enrichment already exists for {@code expectedSparseGenerationId};
     * otherwise only {@code attempt_status} / {@code attempt_error} are updated so published reads remain usable.
     *
     * @return {@code true} if transitioned from non-{@code BUILDING} on matching {@code sparse_generation_id}
     */
    public boolean tryMarkBuilding(String repositoryId, String expectedSparseGenerationId) {
        if (jdbcTemplate == null) {
            return false;
        }
        String repo = trimToNull(repositoryId);
        String expected = trimToNull(expectedSparseGenerationId);
        if (repo == null || expected == null) {
            return false;
        }
        ensureSchema();
        String token = UUID.randomUUID().toString();
        Integer updated = inTransaction(() -> jdbcTemplate.update(
                """
                UPDATE repository_enrichment_state
                SET enrichment_status = CASE
                        WHEN enrichment_status IN ('READY', 'DEGRADED') THEN enrichment_status
                        ELSE 'BUILDING'
                    END,
                    last_error = CASE
                        WHEN enrichment_status IN ('READY', 'DEGRADED') THEN last_error
                        ELSE NULL
                    END,
                    attempt_status = 'BUILDING',
                    building_attempt_token = ?,
                    attempt_error = NULL,
                    started_at = NOW(),
                    updated_at = NOW()
                WHERE repository_id = ?
                  AND sparse_generation_id = ?
                  AND enrichment_status <> 'BUILDING'
                  AND COALESCE(attempt_status, 'IDLE') <> 'BUILDING'
                """,
                token, repo, expected
        ));
        if (updated != null && updated == 1) {
            activeBuildingAttemptTokens.put(repo, token);
            lastAcquiredAttemptToken.set(token);
            return true;
        }
        lastAcquiredAttemptToken.remove();
        return false;
    }

    /**
     * Returns and clears the current thread's most recently acquired {@code BUILDING} ownership token.
     */
    public String consumeLastAcquiredAttemptToken() {
        String token = lastAcquiredAttemptToken.get();
        lastAcquiredAttemptToken.remove();
        return token;
    }

    /**
     * Releases the in-JVM {@code BUILDING} ownership token if still held by the calling attempt.
     */
    public void releaseBuildingAttemptOwnership(String repositoryId, String attemptToken) {
        String repo = trimToNull(repositoryId);
        if (repo != null && attemptToken != null) {
            activeBuildingAttemptTokens.remove(repo, attemptToken);
        }
    }

    /**
     * Returns whether this JVM currently holds an active {@code BUILDING} attempt ownership token for {@code repositoryId}.
     */
    public boolean hasActiveBuildingAttemptOwnership(String repositoryId) {
        String repo = trimToNull(repositoryId);
        return repo != null && activeBuildingAttemptTokens.containsKey(repo);
    }

    /**
     * Reclaims an abandoned {@code BUILDING} attempt once database connectivity returns, fenced by
     * live in-JVM attempt ownership and exact CAS comparison against {@code observedBuildingState}.
     * Preserves already-published {@code READY}/{@code DEGRADED} status and Stage 2 generation IDs.
     *
     * @return {@code true} if an unowned abandoned {@code BUILDING} state was reclaimed cleanly
     */
    public boolean reclaimAbandonedBuildingAttemptIfUnowned(String repositoryId,
                                                           RepositoryEnrichmentState observedBuildingState) {
        if (jdbcTemplate == null || observedBuildingState == null) {
            return false;
        }
        String repo = trimToNull(repositoryId);
        if (repo == null || activeBuildingAttemptTokens.containsKey(repo)) {
            return false;
        }
        String expectedAttempt = observedBuildingState.attemptStatus() != null
                ? observedBuildingState.attemptStatus().name()
                : "IDLE";
        String expectedStatus = observedBuildingState.enrichmentStatus() != null
                ? observedBuildingState.enrichmentStatus().name()
                : "BUILDING";
        Timestamp expectedStartedAt = observedBuildingState.startedAt() != null
                ? Timestamp.from(observedBuildingState.startedAt())
                : null;
        String reclaimReason = "Recovered abandoned BUILDING enrichment attempt before retry";

        ensureSchema();
        Integer updated = inTransaction(() -> jdbcTemplate.update(
                """
                UPDATE repository_enrichment_state
                SET enrichment_status = CASE
                        WHEN enrichment_status IN ('READY', 'DEGRADED') THEN enrichment_status
                        ELSE 'FAILED'
                    END,
                    last_error = CASE
                        WHEN enrichment_status IN ('READY', 'DEGRADED') THEN last_error
                        ELSE ?
                    END,
                    attempt_status = 'FAILED',
                    building_attempt_token = NULL,
                    attempt_error = ?,
                    updated_at = NOW()
                WHERE repository_id = ?
                  AND (enrichment_status = 'BUILDING' OR COALESCE(attempt_status, 'IDLE') = 'BUILDING')
                  AND sparse_generation_id IS NOT DISTINCT FROM ?
                  AND enrichment_status = ?
                  AND COALESCE(attempt_status, 'IDLE') = ?
                  AND started_at IS NOT DISTINCT FROM ?
                """,
                reclaimReason,
                reclaimReason,
                repo,
                observedBuildingState.sparseGenerationId(),
                expectedStatus,
                expectedAttempt,
                expectedStartedAt
        ));
        return updated != null && updated == 1;
    }

    /**
     * Atomically completes enrichment as {@code READY} or {@code DEGRADED} only when
     * {@code sparse_generation_id} still matches {@code expectedSparseGenerationId}.
     */
    public boolean markCompleted(String repositoryId,
                                 String expectedSparseGenerationId,
                                 EnrichmentStatus finalStatus,
                                 String callSitesGenerationId,
                                 String graphGenerationId,
                                 String diagnosticNote) {
        if (finalStatus != EnrichmentStatus.READY && finalStatus != EnrichmentStatus.DEGRADED) {
            throw new IllegalArgumentException(
                    "markCompleted finalStatus must be READY or DEGRADED, got: " + finalStatus);
        }
        if (jdbcTemplate == null) {
            return false;
        }
        String repo = trimToNull(repositoryId);
        String expected = trimToNull(expectedSparseGenerationId);
        if (repo == null || expected == null) {
            return false;
        }
        String csGen = trimToNull(callSitesGenerationId);
        String graphGen = trimToNull(graphGenerationId);
        String note = trimToNull(diagnosticNote);

        ensureSchema();
        Integer updated = inTransaction(() -> jdbcTemplate.update(
                """
                UPDATE repository_enrichment_state
                SET enrichment_status = ?,
                    call_sites_generation_id = ?,
                    graph_generation_id = ?,
                    last_error = ?,
                    attempt_status = 'SUCCEEDED',
                    building_attempt_token = NULL,
                    attempt_error = ?,
                    updated_at = NOW()
                WHERE repository_id = ?
                  AND sparse_generation_id = ?
                """,
                finalStatus.name(), csGen, graphGen, note, note, repo, expected
        ));
        boolean committed = updated != null && updated == 1;
        if (committed) {
            activeBuildingAttemptTokens.remove(repo);
        }
        return committed;
    }

    /**
     * Atomically records Stage 2 attempt failure when {@code sparse_generation_id} matches.
     * Preserves already-published {@code READY}/{@code DEGRADED} readiness and generation IDs,
     * updating only {@code attempt_status} and {@code attempt_error}; otherwise transitions
     * {@code enrichment_status} to {@code FAILED}.
     */
    public boolean markFailed(String repositoryId, String expectedSparseGenerationId, String errorMessage) {
        return updateFailure(repositoryId, expectedSparseGenerationId, errorMessage, null, false);
    }

    public boolean markFailed(String repositoryId, String expectedSparseGenerationId,
                              String attemptToken, String errorMessage) {
        if (attemptToken == null || attemptToken.isBlank()) {
            return false;
        }
        return updateFailure(repositoryId, expectedSparseGenerationId, errorMessage, attemptToken, false);
    }

    private boolean updateFailure(String repositoryId, String expectedSparseGenerationId,
                                  String errorMessage, String attemptToken, boolean preflight) {
        if (jdbcTemplate == null) {
            return false;
        }
        String repo = trimToNull(repositoryId);
        String expected = trimToNull(expectedSparseGenerationId);
        if (repo == null || expected == null) {
            return false;
        }
        String err = trimToNull(errorMessage);
        if (err == null) {
            err = "Stage 2 enrichment failed";
        }
        final String safeErr = err;

        ensureSchema();
        String sql = """
                UPDATE repository_enrichment_state
                SET enrichment_status = CASE
                        WHEN enrichment_status IN ('READY', 'DEGRADED') THEN enrichment_status
                        ELSE 'FAILED'
                    END,
                    last_error = CASE
                        WHEN enrichment_status IN ('READY', 'DEGRADED') THEN last_error
                        ELSE ?
                    END,
                    attempt_status = 'FAILED',
                    building_attempt_token = NULL,
                    attempt_error = ?,
                    updated_at = NOW()
                WHERE repository_id = ?
                  AND sparse_generation_id = ?
                """;
        final String predicate;
        final Object[] args;
        if (attemptToken != null) {
            predicate = " AND attempt_status = 'BUILDING' AND building_attempt_token = ?";
            args = new Object[]{safeErr, safeErr, repo, expected, attemptToken};
        } else if (preflight) {
            predicate = " AND enrichment_status <> 'BUILDING' AND COALESCE(attempt_status, 'IDLE') <> 'BUILDING'";
            args = new Object[]{safeErr, safeErr, repo, expected};
        } else {
            predicate = "";
            args = new Object[]{safeErr, safeErr, repo, expected};
        }
        Integer updated = inTransaction(() -> jdbcTemplate.update(sql + predicate, args));
        boolean committed = updated != null && updated == 1;
        if (committed && attemptToken == null && !preflight) {
            activeBuildingAttemptTokens.remove(repo);
        }
        return committed;
    }

    /**
     * Fetches the persisted Stage 1 provenance and Stage 2 enrichment state for {@code repositoryId}.
     *
     * @param repositoryId target repository identifier
     * @return stored state if present, otherwise empty
     */
    public Optional<RepositoryEnrichmentState> findByRepositoryId(String repositoryId) {
        String repo = trimToNull(repositoryId);
        if (repo == null || jdbcTemplate == null) {
            return Optional.empty();
        }
        ensureSchema();
        List<RepositoryEnrichmentState> rows = jdbcTemplate.query(
                """
                SELECT repository_id, sparse_generation_id, source_type, source_location,
                       git_branch, commit_sha, workspace_fingerprint, enrichment_status, call_sites_generation_id,
                       graph_generation_id, last_error, attempt_status, attempt_error, started_at, updated_at
                FROM repository_enrichment_state
                WHERE repository_id = ?
                """,
                this::mapRow,
                repo
        );
        return rows.stream().findFirst();
    }

    /**
     * Returns the effective readiness against {@code liveSparseGenerationId}, automatically resetting
     * to {@code ABSENT} whenever no state row exists or the live sparse generation has advanced past
     * the recorded {@code sparse_generation_id}.
     */
    public EnrichmentStatus getEffectiveStatus(String repositoryId, String liveSparseGenerationId) {
        Optional<RepositoryEnrichmentState> stateOpt = findByRepositoryId(repositoryId);
        if (stateOpt.isEmpty()) {
            return EnrichmentStatus.ABSENT;
        }
        RepositoryEnrichmentState state = stateOpt.get();
        String liveGen = trimToNull(liveSparseGenerationId);
        if (liveGen != null && !liveGen.equals(state.sparseGenerationId())) {
            return EnrichmentStatus.ABSENT;
        }
        return state.enrichmentStatus() != null ? state.enrichmentStatus() : EnrichmentStatus.ABSENT;
    }

    /**
     * Transitions any orphaned {@code BUILDING} states left behind by a prior server crash to {@code FAILED},
     * while preserving already-published {@code READY}/{@code DEGRADED} rows and settling their
     * {@code attempt_status} to {@code FAILED}.
     */
    public int recoverAbandonedBuildingStates() {
        if (jdbcTemplate == null) {
            return 0;
        }
        ensureSchema();
        Integer recovered = inTransaction(() -> jdbcTemplate.update(
                """
                UPDATE repository_enrichment_state
                SET enrichment_status = CASE
                        WHEN enrichment_status = 'BUILDING' THEN 'FAILED'
                        ELSE enrichment_status
                    END,
                    last_error = CASE
                        WHEN enrichment_status = 'BUILDING'
                            THEN 'Aborted due to server restart while enrichment was in progress'
                        ELSE last_error
                    END,
                    attempt_status = 'FAILED',
                    building_attempt_token = NULL,
                    attempt_error = 'Aborted due to server restart while enrichment was in progress',
                    updated_at = NOW()
                WHERE enrichment_status = 'BUILDING'
                   OR attempt_status = 'BUILDING'
                """
        ));
        activeBuildingAttemptTokens.clear();
        return recovered != null ? recovered : 0;
    }

    /**
     * Deletes the enrichment state row for {@code repositoryId} without emitting schema DDL if the table
     * does not exist yet (safe for transactionally guarded repository removals).
     */
    public int deleteByRepositoryId(String repositoryId) {
        String repo = trimToNull(repositoryId);
        if (repo == null) {
            return 0;
        }
        if (jdbcTemplate == null) {
            return 0;
        }
        if (jdbcTemplate.getDataSource() != null && !isTablePresent()) {
            return 0;
        }
        Integer deleted = inTransaction(() -> jdbcTemplate.update(
                "DELETE FROM repository_enrichment_state WHERE repository_id = ?",
                repo
        ));
        if (deleted != null && deleted > 0) {
            activeBuildingAttemptTokens.remove(repo);
        }
        return deleted != null ? deleted : 0;
    }

    private boolean isTablePresent() {
        Boolean present = jdbcTemplate.execute((java.sql.Connection conn) -> {
            var meta = conn.getMetaData();
            String schema = conn.getSchema();
            try (var rs = meta.getTables(null, schema, TABLE_NAME, new String[]{"TABLE"})) {
                if (rs.next()) {
                    return true;
                }
            }
            try (var rsUpper = meta.getTables(null, schema != null ? schema.toUpperCase(Locale.ROOT) : null,
                    TABLE_NAME.toUpperCase(Locale.ROOT), new String[]{"TABLE"})) {
                return rsUpper.next();
            }
        });
        return Boolean.TRUE.equals(present);
    }

    private RepositoryEnrichmentState mapRow(ResultSet rs, int rowNum) throws SQLException {
        String rawType = trimToNull(rs.getString("source_type"));
        EnrichmentSourceType srcType = null;
        if (rawType != null) {
            srcType = EnrichmentSourceType.valueOf(rawType.toUpperCase(Locale.ROOT));
        }
        String rawStatus = trimToNull(rs.getString("enrichment_status"));
        EnrichmentStatus status = rawStatus != null
                ? EnrichmentStatus.valueOf(rawStatus.toUpperCase(Locale.ROOT))
                : EnrichmentStatus.ABSENT;
        String rawAttemptStatus = trimToNull(rs.getString("attempt_status"));
        EnrichmentAttemptStatus attemptStatus = rawAttemptStatus != null
                ? EnrichmentAttemptStatus.valueOf(rawAttemptStatus.toUpperCase(Locale.ROOT))
                : defaultAttemptStatusFor(status);
        return new RepositoryEnrichmentState(
                rs.getString("repository_id"),
                rs.getString("sparse_generation_id"),
                srcType,
                rs.getString("source_location"),
                rs.getString("git_branch"),
                rs.getString("commit_sha"),
                rs.getString("workspace_fingerprint"),
                status,
                rs.getString("call_sites_generation_id"),
                rs.getString("graph_generation_id"),
                rs.getString("last_error"),
                toInstant(rs.getTimestamp("started_at")),
                toInstant(rs.getTimestamp("updated_at")),
                attemptStatus,
                rs.getString("attempt_error")
        );
    }

    private static EnrichmentAttemptStatus defaultAttemptStatusFor(EnrichmentStatus status) {
        if (status == null) {
            return EnrichmentAttemptStatus.IDLE;
        }
        return switch (status) {
            case BUILDING -> EnrichmentAttemptStatus.BUILDING;
            case READY, DEGRADED -> EnrichmentAttemptStatus.SUCCEEDED;
            case FAILED -> EnrichmentAttemptStatus.FAILED;
            case ABSENT, PROVENANCE_MISSING -> EnrichmentAttemptStatus.IDLE;
        };
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    private void inTransactionVoid(Runnable action) {
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> action.run());
        } else {
            action.run();
        }
    }

    private <T> T inTransaction(java.util.function.Supplier<T> supplier) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute((TransactionCallback<T>) status -> supplier.get());
        }
        return supplier.get();
    }

    private static String requireNonBlank(String value, String name) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw new IllegalArgumentException(name + " must not be null or blank");
        }
        return trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Best-effort Stage 1 state recording used by indexing pipelines so transient database failures
     * never obscure a live sparse publication whose durable {@code provenance.json} manifest is already on disk.
     */
    public void recordStage1PublishedSafely(String repositoryId,
                                            String sparseGenerationId,
                                            EnrichmentSourceType sourceType,
                                            String sourceLocation,
                                            String gitBranch,
                                            String commitSha) {
        recordStage1PublishedSafely(
                repositoryId, sparseGenerationId, sourceType, sourceLocation, gitBranch, commitSha, null);
    }

    /**
     * Best-effort Stage 1 state recording including {@code workspaceFingerprint}.
     */
    public void recordStage1PublishedSafely(String repositoryId,
                                            String sparseGenerationId,
                                            EnrichmentSourceType sourceType,
                                            String sourceLocation,
                                            String gitBranch,
                                            String commitSha,
                                            String workspaceFingerprint) {
        try {
            recordStage1Published(
                    repositoryId, sparseGenerationId, sourceType, sourceLocation, gitBranch, commitSha,
                    workspaceFingerprint);
        } catch (Exception e) {
            log.warn("Best-effort Stage 1 enrichment state DB write failed for '{}' ({}); durable Lucene provenance manifest remains authoritative for recovery: {}",
                    repositoryId, sparseGenerationId, e.getMessage());
        }
    }

    /**
     * Best-effort Stage 1 state recording strictly from a durable {@link Stage1Provenance} manifest.
     */
    public void recordStage1PublishedSafely(String repositoryId, Stage1Provenance provenance) {
        if (provenance == null) {
            return;
        }
        recordStage1PublishedSafely(
                repositoryId,
                provenance.sparseGenerationId(),
                provenance.sourceType(),
                provenance.location(),
                provenance.branch(),
                provenance.commitSha(),
                provenance.workspaceFingerprint());
    }

    /**
     * Marks a repository fail-closed as {@code PROVENANCE_MISSING} for {@code activeSparseGenerationId}
     * without copying any source origin fields from any older generation row.
     */
    public void markProvenanceMissing(String repositoryId, String activeSparseGenerationId, String errorMessage) {
        if (jdbcTemplate == null) {
            return;
        }
        String repo = requireNonBlank(repositoryId, "repositoryId");
        String sparseGen = requireNonBlank(activeSparseGenerationId, "activeSparseGenerationId");
        String safeErr = trimToNull(errorMessage);
        if (safeErr == null) {
            safeErr = "Missing durable Stage 1 provenance manifest for sparse generation '" + sparseGen
                    + "'; re-index Stage 1 to restore provenance.";
        }
        final String errFinal = safeErr;
        ensureSchema();
        inTransactionVoid(() -> {
            int updated = jdbcTemplate.update(
                    """
                    UPDATE repository_enrichment_state
                    SET sparse_generation_id = ?,
                        source_type = NULL,
                        source_location = NULL,
                        git_branch = NULL,
                        commit_sha = NULL,
                        workspace_fingerprint = NULL,
                        enrichment_status = 'PROVENANCE_MISSING',
                        call_sites_generation_id = NULL,
                        graph_generation_id = NULL,
                        last_error = ?,
                        attempt_status = 'IDLE',
                        building_attempt_token = NULL,
                        attempt_error = NULL,
                        started_at = NULL,
                        updated_at = NOW()
                    WHERE repository_id = ?
                    """,
                    sparseGen, errFinal, repo
            );
            if (updated == 0) {
                jdbcTemplate.update(
                        """
                        INSERT INTO repository_enrichment_state (
                            repository_id, sparse_generation_id, source_type, source_location,
                            git_branch, commit_sha, workspace_fingerprint, enrichment_status,
                            call_sites_generation_id, graph_generation_id, last_error,
                            attempt_status, attempt_error, started_at, updated_at
                        ) VALUES (?, ?, NULL, NULL, NULL, NULL, NULL, 'PROVENANCE_MISSING', NULL, NULL, ?, 'IDLE', NULL, NULL, NOW())
                        ON CONFLICT (repository_id) DO UPDATE SET
                            sparse_generation_id = EXCLUDED.sparse_generation_id,
                            source_type = NULL,
                            source_location = NULL,
                            git_branch = NULL,
                            commit_sha = NULL,
                            workspace_fingerprint = NULL,
                            enrichment_status = 'PROVENANCE_MISSING',
                            call_sites_generation_id = NULL,
                            graph_generation_id = NULL,
                            last_error = EXCLUDED.last_error,
                            attempt_status = 'IDLE',
                            building_attempt_token = NULL,
                            attempt_error = NULL,
                            started_at = NULL,
                            updated_at = NOW()
                        """,
                        repo, sparseGen, errFinal
                );
            }
        });
    }

    /**
     * Best-effort {@code PROVENANCE_MISSING} transition for recovery paths.
     */
    public void markProvenanceMissingSafely(String repositoryId, String activeSparseGenerationId, String errorMessage) {
        try {
            markProvenanceMissing(repositoryId, activeSparseGenerationId, errorMessage);
        } catch (Exception e) {
            log.warn("Best-effort PROVENANCE_MISSING transition failed for '{}' ({}): {}",
                    repositoryId, activeSparseGenerationId, e.getMessage());
        }
    }

    /**
     * Conditionally marks a repository as {@code PROVENANCE_MISSING} only if the persisted row
     * still matches {@code expectedPriorState} (or does not exist when {@code expectedPriorState == null}).
     * Prevents reconciliation from clobbering state concurrently updated by enrichment or Stage 1 indexing.
     *
     * @return {@code true} if the row was inserted or updated; {@code false} if skipped due to concurrent modification
     */
    public boolean markProvenanceMissingIfStateUnchanged(String repositoryId,
                                                         String activeSparseGenerationId,
                                                         String errorMessage,
                                                         RepositoryEnrichmentState expectedPriorState) {
        if (jdbcTemplate == null) {
            return false;
        }
        String repo = requireNonBlank(repositoryId, "repositoryId");
        String sparseGen = requireNonBlank(activeSparseGenerationId, "activeSparseGenerationId");
        String safeErr = trimToNull(errorMessage);
        if (safeErr == null) {
            safeErr = "Missing durable Stage 1 provenance manifest for sparse generation '" + sparseGen
                    + "'; re-index Stage 1 to restore provenance.";
        }
        final String errFinal = safeErr;
        ensureSchema();
        Integer updated = inTransaction(() -> {
            if (expectedPriorState == null) {
                return jdbcTemplate.update(
                        """
                        INSERT INTO repository_enrichment_state (
                            repository_id, sparse_generation_id, source_type, source_location,
                            git_branch, commit_sha, workspace_fingerprint, enrichment_status,
                            call_sites_generation_id, graph_generation_id, last_error,
                            attempt_status, attempt_error, started_at, updated_at
                        ) VALUES (?, ?, NULL, NULL, NULL, NULL, NULL, 'PROVENANCE_MISSING', NULL, NULL, ?, 'IDLE', NULL, NULL, NOW())
                        ON CONFLICT (repository_id) DO NOTHING
                        """,
                        repo, sparseGen, errFinal
                );
            }
            String expectedAttempt = expectedPriorState.attemptStatus() != null
                    ? expectedPriorState.attemptStatus().name()
                    : "IDLE";
            return jdbcTemplate.update(
                    """
                    UPDATE repository_enrichment_state
                    SET sparse_generation_id = ?,
                        source_type = NULL,
                        source_location = NULL,
                        git_branch = NULL,
                        commit_sha = NULL,
                        workspace_fingerprint = NULL,
                        enrichment_status = 'PROVENANCE_MISSING',
                        call_sites_generation_id = NULL,
                        graph_generation_id = NULL,
                        last_error = ?,
                        attempt_status = 'IDLE',
                        building_attempt_token = NULL,
                        attempt_error = NULL,
                        started_at = NULL,
                        updated_at = NOW()
                    WHERE repository_id = ?
                      AND sparse_generation_id IS NOT DISTINCT FROM ?
                      AND enrichment_status = ?
                      AND call_sites_generation_id IS NOT DISTINCT FROM ?
                      AND graph_generation_id IS NOT DISTINCT FROM ?
                      AND COALESCE(attempt_status, 'IDLE') = ?
                    """,
                    sparseGen, errFinal, repo,
                    expectedPriorState.sparseGenerationId(),
                    expectedPriorState.enrichmentStatus().name(),
                    expectedPriorState.callSitesGenerationId(),
                    expectedPriorState.graphGenerationId(),
                    expectedAttempt
            );
        });
        return updated != null && updated == 1;
    }

    /**
     * Best-effort atomic {@code BUILDING} transition returning {@code false} on error instead of throwing.
     */
    public boolean tryMarkBuildingSafely(String repositoryId, String expectedSparseGenerationId) {
        try {
            return tryMarkBuilding(repositoryId, expectedSparseGenerationId);
        } catch (Exception e) {
            log.warn("Best-effort BUILDING transition failed for '{}' ({}): {}",
                    repositoryId, expectedSparseGenerationId, e.getMessage());
            return false;
        }
    }

    /**
     * Finalizes inline Stage 2 enrichment status as {@code READY}, {@code DEGRADED}, or {@code FAILED}.
     */
    public void completeInlineStage2Safely(String repositoryId,
                                            String sparseGenerationId,
                                            boolean hasCallSiteStore,
                                            boolean callSitePublished,
                                            String callSitesGenerationId,
                                            boolean hasGraphService,
                                            boolean graphPublished,
                                            String graphGenerationId,
                                            String graphFailureReason) {
        try {
            boolean callSiteOk = !hasCallSiteStore || callSitePublished;
            boolean graphOk = !hasGraphService || graphPublished;
            if (callSiteOk && graphOk) {
                markCompleted(
                        repositoryId,
                        sparseGenerationId,
                        EnrichmentStatus.READY,
                        hasCallSiteStore ? callSitesGenerationId : null,
                        hasGraphService ? graphGenerationId : null,
                        null);
                return;
            }
            boolean partialOk = (hasCallSiteStore && callSitePublished) || (hasGraphService && graphPublished);
            if (partialOk) {
                markCompleted(
                        repositoryId,
                        sparseGenerationId,
                        EnrichmentStatus.DEGRADED,
                        callSitePublished ? callSitesGenerationId : null,
                        graphPublished ? graphGenerationId : null,
                        graphFailureReason);
                return;
            }
            markFailed(repositoryId, sparseGenerationId, graphFailureReason);
        } catch (Exception e) {
            log.warn("Best-effort inline Stage 2 completion update failed for '{}' ({}): {}",
                    repositoryId, sparseGenerationId, e.getMessage());
        }
    }

    /**
     * Best-effort {@code FAILED} transition used in failure/cleanup paths so {@code BUILDING} never leaks,
     * while preserving in-JVM attempt ownership until explicit post-teardown cleanup releases it.
     */
    public void markFailedSafely(String repositoryId, String expectedSparseGenerationId,
                                 String attemptToken, String errorMessage) {
        try {
            markFailed(repositoryId, expectedSparseGenerationId, attemptToken, errorMessage);
        } catch (Throwable ignored) {
            // Best effort even when the JVM is already out of memory.
        }
    }

    public void recordPreflightFailureSafely(String repositoryId, String expectedSparseGenerationId,
                                              String errorMessage) {
        try {
            updateFailure(repositoryId, expectedSparseGenerationId, errorMessage, null, true);
        } catch (Throwable ignored) {
            // Preserve the original preflight failure.
        }
    }
}
