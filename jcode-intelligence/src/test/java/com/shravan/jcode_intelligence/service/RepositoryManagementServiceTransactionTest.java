package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.service.impl.RepositoryManagementServiceImpl;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RepositoryManagementServiceTransactionTest {

    @Test
    @DisplayName("Sparse index existence checked before SQL and triggers 204 even if SQL rows are zero")
    void testSparseExistenceCheckedBeforeSql() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        when(store.hasIndex("repo-sparse-only")).thenReturn(true);
        when(jdbcTemplate.update(anyString(), eq("repo-sparse-only"))).thenReturn(0);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        boolean removed = service.removeRepository("repo-sparse-only");

        assertTrue(removed, "Must return true (for 204) when sparse index existed even if SQL deleted rows = 0");
        verify(store).hasIndex("repo-sparse-only");
        verify(store).deleteRepositoryIndex("repo-sparse-only");
    }

    @Test
    @DisplayName("Returns 404 (false) when neither SQL rows nor sparse index exists")
    void testReturnNotFoundWhenNeitherExists() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        when(store.hasIndex("repo-ghost")).thenReturn(false);
        when(jdbcTemplate.update(anyString(), eq("repo-ghost"))).thenReturn(0);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        boolean removed = service.removeRepository("repo-ghost");

        assertFalse(removed, "Must return false (for 404) when repository does not exist anywhere");
        verify(store).hasIndex("repo-ghost");
        verify(store, never()).deleteRepositoryIndex(anyString());
    }

    @Test
    @DisplayName("Deletes sparse data after commit when active transaction is present")
    void testDeleteSparseAfterCommitWithActiveTransaction() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        when(store.hasIndex("repo-tx")).thenReturn(true);
        when(jdbcTemplate.update(anyString(), eq("repo-tx"))).thenReturn(1);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            boolean removed = service.removeRepository("repo-tx");
            assertTrue(removed);

            // Sparse index must NOT be deleted before commit
            verify(store, never()).deleteRepositoryIndex(anyString());

            // Simulate transaction commit
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }

            // Sparse index must be deleted after commit
            verify(store).deleteRepositoryIndex("repo-tx");
        } finally {
            TransactionSynchronizationManager.clear();
        }
    }

    @Test
    @DisplayName("Does not delete sparse data when transaction is rolled back")
    void testSparseDataNotDeletedOnRollback() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        when(store.hasIndex("repo-rollback")).thenReturn(true);
        when(jdbcTemplate.update(anyString(), eq("repo-rollback"))).thenReturn(1);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            boolean removed = service.removeRepository("repo-rollback");
            assertTrue(removed);

            // Rollback occurs (afterCommit is NOT called)
            verify(store, never()).deleteRepositoryIndex(anyString());
        } finally {
            TransactionSynchronizationManager.clear();
        }

        // After clearing, verify sparse deletion was never called
        verify(store, never()).deleteRepositoryIndex(anyString());
    }

    @Test
    @DisplayName("Deletes sparse data immediately when no transaction is active")
    void testDeleteSparseImmediatelyWithoutTransaction() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        when(store.hasIndex("repo-no-tx")).thenReturn(true);
        when(jdbcTemplate.update(anyString(), eq("repo-no-tx"))).thenReturn(1);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        boolean removed = service.removeRepository("repo-no-tx");

        assertTrue(removed);
        verify(store).deleteRepositoryIndex("repo-no-tx");
    }

    @Test
    @DisplayName("Blank or null repositoryId is rejected on removeRepository and leaves default repo intact")
    void testBlankRepositoryIdRejectedOnDeletion() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        assertThrows(IllegalArgumentException.class, () -> service.removeRepository(null));
        assertThrows(IllegalArgumentException.class, () -> service.removeRepository(""));
        assertThrows(IllegalArgumentException.class, () -> service.removeRepository("   "));

        // Verify no interactions with SQL, concurrencyManager, or sparse store
        verifyNoInteractions(jdbcTemplate);
        verifyNoInteractions(store);
        verifyNoInteractions(concurrencyManager);
    }

    @Test
    @DisplayName("Trims valid repository IDs and allows explicit default deletion")
    void testIdNormalization() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        when(store.hasIndex("trimmed-repo")).thenReturn(true);
        when(jdbcTemplate.update(anyString(), eq("trimmed-repo"))).thenReturn(1);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        service.removeRepository("   trimmed-repo   ");
        verify(concurrencyManager).acquireOrThrow("trimmed-repo");
        verify(store).hasIndex("trimmed-repo");
        verify(concurrencyManager).release("trimmed-repo");

        reset(concurrencyManager, store, jdbcTemplate);
        when(store.hasIndex("default")).thenReturn(true);
        when(jdbcTemplate.update(anyString(), eq("default"))).thenReturn(1);

        service.removeRepository("default");
        verify(concurrencyManager).acquireOrThrow("default");
        verify(store).hasIndex("default");
        verify(concurrencyManager).release("default");
    }

    @Test
    @DisplayName("Legacy repository ID repo@v1 is deleted via parameterized SQL and never passed to sparse store")
    void testLegacyRepoAtV1DeletedViaSqlWithoutSparseAccess() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        when(jdbcTemplate.update(eq("DELETE FROM public.vector_store WHERE metadata->>'repositoryId' = ?"), eq("repo@v1")))
                .thenReturn(10);
        when(jdbcTemplate.update(eq("DELETE FROM repository_statistics WHERE repository_id = ?"), eq("repo@v1")))
                .thenReturn(1);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        boolean removed = service.removeRepository("repo@v1");
        assertTrue(removed, "Legacy repo@v1 with SQL rows must return true for successful removal");

        // Concurrency manager locks on the trimmed ID
        verify(concurrencyManager).acquireOrThrow("repo@v1");
        verify(concurrencyManager).release("repo@v1");

        // Parameterized SQL updates executed for repo@v1
        verify(jdbcTemplate).update("DELETE FROM public.vector_store WHERE metadata->>'repositoryId' = ?", "repo@v1");
        verify(jdbcTemplate).update("DELETE FROM repository_statistics WHERE repository_id = ?", "repo@v1");

        // CRITICAL: LuceneGenerationStore must NEVER be called with the unsafe legacy ID
        verify(store, never()).hasIndex(anyString());
        verify(store, never()).deleteRepositoryIndex(anyString());
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("Legacy repository ID repo@v1 statistics can be read via parameterized SQL without sparse store access")
    void testLegacyRepoAtV1StatisticsReadViaSql() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        service.getRepositoryStats("repo@v1");

        verify(jdbcTemplate).query(eq("SELECT * FROM repository_statistics WHERE repository_id = ?"),
                any(org.springframework.jdbc.core.ResultSetExtractor.class), eq("repo@v1"));
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("deleteVectorsByIds executes batch delete parameterized by UUID")
    void testDeleteVectorsByIds() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        when(jdbcTemplate.batchUpdate(anyString(), anyCollection(), anyInt(), any(org.springframework.jdbc.core.ParameterizedPreparedStatementSetter.class)))
                .thenReturn(new int[][]{{1, 1}});

        int deleted = service.deleteVectorsByIds(java.util.List.of("uuid-1", "uuid-2"));
        assertEquals(2, deleted);

        verify(jdbcTemplate).batchUpdate(eq("DELETE FROM public.vector_store WHERE id = ?::uuid"),
                eq(java.util.List.of("uuid-1", "uuid-2")), eq(500), any());
    }

    @Test
    @DisplayName("Default interface methods on RepositoryManagementService provide safe backward-compatible defaults")
    void testDefaultInterfaceMethods() {
        RepositoryManagementService anonymousService = new RepositoryManagementService() {
            @Override
            public java.util.List<String> listRepositories() {
                return java.util.List.of();
            }

            @Override
            public boolean removeRepository(String repositoryId) {
                return false;
            }

            @Override
            public void saveRepositoryStats(String repositoryId, com.shravan.jcode_intelligence.model.IndexingStatistics stats) {}

            @Override
            public com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                return null;
            }
        };

        assertEquals(0, anonymousService.deleteRepositoryVectors("any-repo"));
        assertEquals(0, anonymousService.deleteVectorsByIds(java.util.List.of("uuid-1")));
        assertEquals(java.util.Collections.emptySet(), anonymousService.getRepositoryVectorIds("any-repo"));
        assertDoesNotThrow(() -> anonymousService.markRepositoryInconsistent("any-repo", "reason"));
    }

    @Test
    @DisplayName("getRepositoryVectorIds returns set of IDs on success and propagates DataAccessException on query failure")
    void testGetRepositoryVectorIdsPropagatesFailure() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store);

        when(jdbcTemplate.query(eq("SELECT id::text FROM public.vector_store WHERE metadata->>'repositoryId' = ?"),
                any(org.springframework.jdbc.core.RowMapper.class), eq("repo-success")))
                .thenReturn(java.util.List.of("id-1", "id-2"));

        java.util.Set<String> ids = service.getRepositoryVectorIds("repo-success");
        assertEquals(java.util.Set.of("id-1", "id-2"), ids);

        when(jdbcTemplate.query(eq("SELECT id::text FROM public.vector_store WHERE metadata->>'repositoryId' = ?"),
                any(org.springframework.jdbc.core.RowMapper.class), eq("repo-fail")))
                .thenThrow(new org.springframework.dao.CannotAcquireLockException("Database deadlock"));

        org.springframework.dao.CannotAcquireLockException ex = assertThrows(
                org.springframework.dao.CannotAcquireLockException.class,
                () -> service.getRepositoryVectorIds("repo-fail"),
                "Lookup failure must be propagated rather than converted into empty set"
        );
        assertTrue(ex.getMessage().contains("Database deadlock"));
    }

    @Test
    @DisplayName("retagVectorGeneration targets qualified table name from EmbeddingQueueConfig")
    void testRetagVectorGenerationTargetsQualifiedTableName() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);
        com.shravan.jcode_intelligence.config.EmbeddingQueueConfig config = new com.shravan.jcode_intelligence.config.EmbeddingQueueConfig();
        config.setSchemaName("custom_schema");
        config.setTableName("custom_vectors");

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store, config);

        when(jdbcTemplate.batchUpdate(anyString(), any(java.util.Collection.class), eq(500), any()))
                .thenReturn(new int[][]{{1, 1}});

        int updated = service.retagVectorGeneration(java.util.List.of("id-1", "id-2"), "gen-42");
        assertEquals(2, updated);

        String expectedSql = "UPDATE custom_schema.custom_vectors SET metadata = jsonb_set(metadata, '{generationId}', to_jsonb(?::text)) WHERE id = ?::uuid";
        verify(jdbcTemplate).batchUpdate(eq(expectedSql), eq(java.util.List.of("id-1", "id-2")), eq(500), any());
    }

    @Test
    @DisplayName("retagVectorGeneration removes generationId using qualified table name when generationId is null")
    void testRetagVectorGenerationRemovesGenerationIdWhenNull() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);
        com.shravan.jcode_intelligence.config.EmbeddingQueueConfig config = new com.shravan.jcode_intelligence.config.EmbeddingQueueConfig();
        config.setSchemaName("custom_schema");
        config.setTableName("custom_vectors");

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store, config);

        when(jdbcTemplate.batchUpdate(anyString(), any(java.util.Collection.class), eq(500), any()))
                .thenReturn(new int[][]{{1}});

        int updated = service.retagVectorGeneration(java.util.List.of("id-1"), null);
        assertEquals(1, updated);

        String expectedSql = "UPDATE custom_schema.custom_vectors SET metadata = metadata - 'generationId' WHERE id = ?::uuid";
        verify(jdbcTemplate).batchUpdate(eq(expectedSql), eq(java.util.List.of("id-1")), eq(500), any());
    }

    @Test
    @DisplayName("promoteStagedVectors and discardStagedVectors target staged metadata without touching live rows before commit")
    void testPromoteAndDiscardStagedVectors() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);
        com.shravan.jcode_intelligence.config.EmbeddingQueueConfig config =
                new com.shravan.jcode_intelligence.config.EmbeddingQueueConfig();
        config.setSchemaName("public");
        config.setTableName("vector_store");

        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, concurrencyManager, store, config);
        assertTrue(service.supportsStagedVectorPromotion());

        when(jdbcTemplate.update(contains("ON CONFLICT (id) DO UPDATE"), eq("repo-s"), eq("repo-s"), eq("gen-2")))
                .thenReturn(3);
        when(jdbcTemplate.update(contains("DELETE FROM public.vector_store"), eq("repo-s"), eq("gen-2")))
                .thenReturn(3);

        assertEquals(3, service.promoteStagedVectors("repo-s", "gen-2"));
        verify(jdbcTemplate).update(contains("_stagedTargetId"), eq("repo-s"), eq("repo-s"), eq("gen-2"));
        verify(jdbcTemplate).update(contains("metadata->>'_stagedRepoId' = ?"), eq("repo-s"), eq("gen-2"));
        verify(jdbcTemplate).update(contains("metadata->>'generationId' IS DISTINCT FROM ?"), eq("repo-s"), eq("gen-2"));

        assertEquals(3, service.discardStagedVectors("repo-s", "gen-2"));
    }

    @Test
    void pendingEmptyGenerationPrunesOldDenseRowsAndClearsMarker() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        RepositoryManagementServiceImpl service = new RepositoryManagementServiceImpl(jdbcTemplate);
        service.markStagedVectorPromotionPending("repo-s", "gen-2");
        verify(jdbcTemplate).update(contains("INSERT INTO repository_dense_promotion_pending"),
                eq("repo-s"), eq("gen-2"));
        when(jdbcTemplate.queryForObject(contains("SELECT EXISTS(SELECT 1 FROM repository_dense_promotion_pending"),
                eq(Boolean.class), eq("repo-s"), eq("gen-2"))).thenReturn(true);

        assertEquals(0, service.promoteStagedVectors("repo-s", "gen-2"));
        verify(jdbcTemplate).update(contains("metadata->>'generationId' IS DISTINCT FROM ?"), eq("repo-s"), eq("gen-2"));
        verify(jdbcTemplate).update(contains("DELETE FROM repository_dense_promotion_pending"), eq("repo-s"), eq("gen-2"));
    }

    @Test
    @DisplayName("hasUsableIndex rejects inconsistent statistics rows, accepts dense or sparse-only indexes, and rejects missing indexes")
    void testHasUsableIndexSemantics() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        RepositoryManagementServiceImpl service =
                new RepositoryManagementServiceImpl(jdbcTemplate, new RepositoryConcurrencyManager(), store);

        // 1. Repository retained solely as an INCONSISTENT statistics row -> must be rejected
        when(jdbcTemplate.queryForList(eq("SELECT status FROM repository_statistics WHERE repository_id = ?"),
                eq(String.class), eq("failed-repo")))
                .thenReturn(java.util.List.of("INCONSISTENT"));
        assertFalse(service.hasUsableIndex("failed-repo"));

        // 2. Repository represented in vector_store and not marked INCONSISTENT -> usable
        when(jdbcTemplate.queryForList(eq("SELECT status FROM repository_statistics WHERE repository_id = ?"),
                eq(String.class), eq("dense-repo")))
                .thenReturn(java.util.List.of("CONSISTENT"));
        when(jdbcTemplate.queryForObject(
                eq("SELECT EXISTS(SELECT 1 FROM public.vector_store WHERE metadata->>'repositoryId' = ?)"),
                eq(Boolean.class), eq("dense-repo")))
                .thenReturn(Boolean.TRUE);
        assertTrue(service.hasUsableIndex("dense-repo"));

        // 3. Repository represented ONLY in the sparse store -> usable
        when(jdbcTemplate.queryForList(eq("SELECT status FROM repository_statistics WHERE repository_id = ?"),
                eq(String.class), eq("sparse-only")))
                .thenReturn(java.util.List.of());
        when(jdbcTemplate.queryForObject(
                eq("SELECT EXISTS(SELECT 1 FROM public.vector_store WHERE metadata->>'repositoryId' = ?)"),
                eq(Boolean.class), eq("sparse-only")))
                .thenReturn(Boolean.FALSE);
        when(store.isGenerationReady("sparse-only")).thenReturn(true);
        assertTrue(service.hasUsableIndex("sparse-only"));

        // 4. Repository with only empty/unready backing stores -> rejected
        when(jdbcTemplate.queryForList(eq("SELECT status FROM repository_statistics WHERE repository_id = ?"),
                eq(String.class), eq("empty-repo")))
                .thenReturn(java.util.List.of("CONSISTENT"));
        when(jdbcTemplate.queryForObject(
                eq("SELECT EXISTS(SELECT 1 FROM public.vector_store WHERE metadata->>'repositoryId' = ?)"),
                eq(Boolean.class), eq("empty-repo")))
                .thenReturn(Boolean.FALSE);
        when(store.isGenerationReady("empty-repo")).thenReturn(false);
        assertFalse(service.hasUsableIndex("empty-repo"));
    }

    @Test
    @DisplayName("Holds concurrency guard until afterCompletion in active transactions and succeeds without graph schema DDL")
    void testGuardHeldUntilAfterCompletionAndDeletesWithoutGraphDdl() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        javax.sql.DataSource ds = mock(javax.sql.DataSource.class);
        java.sql.Connection conn = mock(java.sql.Connection.class);
        java.sql.DatabaseMetaData dbMeta = mock(java.sql.DatabaseMetaData.class);
        java.sql.ResultSet emptyTables = mock(java.sql.ResultSet.class);
        when(emptyTables.next()).thenReturn(false);
        when(dbMeta.getTables(any(), any(), anyString(), any())).thenReturn(emptyTables);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(ds.getConnection()).thenReturn(conn);
        when(jdbcTemplate.getDataSource()).thenReturn(ds);
        when(jdbcTemplate.execute(any(org.springframework.jdbc.core.ConnectionCallback.class))).thenAnswer(inv -> {
            org.springframework.jdbc.core.ConnectionCallback<?> cb = inv.getArgument(0);
            return cb.doInConnection(conn);
        });
        when(jdbcTemplate.update(anyString(), eq("repo-no-ddl"))).thenReturn(1);

        com.shravan.jcode_intelligence.graph.CodeGraphStore realStore =
                new com.shravan.jcode_intelligence.graph.CodeGraphStore(jdbcTemplate);
        com.shravan.jcode_intelligence.graph.CodeGraphService graphService =
                new com.shravan.jcode_intelligence.graph.CodeGraphService(
                        new com.shravan.jcode_intelligence.graph.CodeGraphExtractor(), realStore);

        LuceneGenerationStore store = mock(LuceneGenerationStore.class);
        when(store.hasIndex("repo-no-ddl")).thenReturn(true);
        RepositoryConcurrencyManager concurrencyManager = mock(RepositoryConcurrencyManager.class);

        RepositoryManagementServiceImpl service = new RepositoryManagementServiceImpl(
                jdbcTemplate, concurrencyManager, store, null, null, graphService);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertTrue(service.removeRepository("repo-no-ddl"));
            verify(jdbcTemplate, never()).execute(contains("CREATE TABLE"));
            verify(concurrencyManager, never()).release("repo-no-ddl");

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(store).deleteRepositoryIndex("repo-no-ddl");
            verify(concurrencyManager, never()).release("repo-no-ddl");

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            }
            verify(concurrencyManager).release("repo-no-ddl");
        } finally {
            TransactionSynchronizationManager.clear();
        }
    }
}
