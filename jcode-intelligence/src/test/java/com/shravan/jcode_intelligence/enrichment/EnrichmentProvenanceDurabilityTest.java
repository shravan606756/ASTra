package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.exception.EnrichmentSourceException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.graph.GraphEdgeRecord;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentAttemptStatus;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsCalculator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.BatchEmbeddingHelper;
import com.shravan.jcode_intelligence.service.EmbeddingQueue;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.service.impl.IndexingServiceImpl;
import com.shravan.jcode_intelligence.service.streaming.StreamingIndexingService;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import java.util.Objects;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies Stage 1 -> Stage 2 provenance durability across DB write outages, simulated JVM restarts,
 * crash-before-flip protection, cross-generation origin isolation, and legacy pgvector adoption.
 */
class EnrichmentProvenanceDurabilityTest {

    @TempDir
    Path tempDir;

    @Test
    void startupRetriesPendingDensePromotionForCurrentGeneration() {
        LuceneGenerationStore sparseStore = mock(LuceneGenerationStore.class);
        RepositoryManagementService denseStore = mock(RepositoryManagementService.class);
        when(sparseStore.isSparseEnabled()).thenReturn(true);
        when(sparseStore.listRepositories()).thenReturn(List.of("repo"));
        when(sparseStore.getCurrentGeneration("repo")).thenReturn(Optional.of("g2"));
        when(denseStore.supportsStagedVectorPromotion()).thenReturn(true);
        when(denseStore.findRepositoriesWithPendingDensePromotions()).thenReturn(java.util.Set.of("repo"));
        when(denseStore.promoteStagedVectors("repo", "g2"))
                .thenThrow(new TransientDataAccessResourceException("database unavailable"))
                .thenReturn(2);

        EnrichmentStartupRecovery recovery = new EnrichmentStartupRecovery(
                null, null, null, sparseStore, new RepositoryConcurrencyManager(), denseStore);
        recovery.recoverOnStartup();
        recovery.recoverOnStartup();

        verify(denseStore, times(2)).promoteStagedVectors("repo", "g2");
        verify(denseStore, never()).promoteStagedVectors("repo", "g1");
        verify(denseStore, never()).discardStagedVectors(anyString(), anyString());
    }

    @Test
    @DisplayName("Clean startup acquires zero repository locks and skips promoteStagedVectors and provenance mutation")
    void cleanStartupAcquiresZeroLocksAndSkipsPromotions() {
        LuceneGenerationStore sparseStore = mock(LuceneGenerationStore.class);
        RepositoryManagementService denseStore = mock(RepositoryManagementService.class);
        RepositoryEnrichmentStateStore stateStore = mock(RepositoryEnrichmentStateStore.class);
        RepositoryConcurrencyManager concurrencyManager = spy(new RepositoryConcurrencyManager());

        when(sparseStore.isSparseEnabled()).thenReturn(true);
        when(sparseStore.listRepositories()).thenReturn(List.of("clean-repo-a", "clean-repo-b"));
        when(sparseStore.getCurrentGeneration("clean-repo-a")).thenReturn(Optional.of("g1"));
        when(sparseStore.getCurrentGeneration("clean-repo-b")).thenReturn(Optional.of("g2"));
        Stage1Provenance provA = new Stage1Provenance(
                "g1", EnrichmentSourceType.LOCAL, "/tmp/a", null, null, "fp-a", 5, Instant.now());
        Stage1Provenance provB = new Stage1Provenance(
                "g2", EnrichmentSourceType.GIT, "https://example.com/b.git", "main", "deadbeef", "fp-b", 8, Instant.now());
        when(sparseStore.inspectProvenance("clean-repo-a", "g1"))
                .thenReturn(LuceneGenerationStore.ProvenanceLookupResult.valid(provA));
        when(sparseStore.inspectProvenance("clean-repo-b", "g2"))
                .thenReturn(LuceneGenerationStore.ProvenanceLookupResult.valid(provB));
        when(stateStore.findByRepositoryId("clean-repo-a")).thenReturn(Optional.of(
                new RepositoryEnrichmentState("clean-repo-a", "g1", EnrichmentSourceType.LOCAL, "/tmp/a",
                        null, null, "fp-a", EnrichmentStatus.READY, "g1", "g1", null, Instant.now(), Instant.now())));
        when(stateStore.findByRepositoryId("clean-repo-b")).thenReturn(Optional.of(
                new RepositoryEnrichmentState("clean-repo-b", "g2", EnrichmentSourceType.GIT, "https://example.com/b.git",
                        "main", "deadbeef", "fp-b", EnrichmentStatus.ABSENT, null, null, null, Instant.now(), Instant.now())));

        when(denseStore.supportsStagedVectorPromotion()).thenReturn(true);
        when(denseStore.findRepositoriesWithPendingDensePromotions()).thenReturn(java.util.Set.of());

        EnrichmentStartupRecovery recovery = new EnrichmentStartupRecovery(
                stateStore, null, null, sparseStore, concurrencyManager, denseStore);
        EnrichmentStartupRecovery.RecoverySummary summary = recovery.recoverOnStartup();

        assertEquals(0, summary.reconciledProvenanceRepos());
        verify(concurrencyManager, never()).tryAcquire(anyString());
        verify(denseStore, never()).promoteStagedVectors(anyString(), anyString());
    }

    @Test
    @DisplayName("Dirty startup locks only affected repositories and skips gracefully under lock contention")
    void dirtyStartupLocksOnlyAffectedReposAndSkipsOnContention() {
        LuceneGenerationStore sparseStore = mock(LuceneGenerationStore.class);
        RepositoryManagementService denseStore = mock(RepositoryManagementService.class);
        RepositoryEnrichmentStateStore stateStore = mock(RepositoryEnrichmentStateStore.class);
        RepositoryConcurrencyManager concurrencyManager = spy(new RepositoryConcurrencyManager());

        when(sparseStore.isSparseEnabled()).thenReturn(true);
        when(sparseStore.listRepositories()).thenReturn(List.of("clean-repo", "pending-repo", "reconcile-repo"));
        when(sparseStore.getCurrentGeneration("clean-repo")).thenReturn(Optional.of("g1"));
        when(sparseStore.getCurrentGeneration("pending-repo")).thenReturn(Optional.of("g2"));
        when(sparseStore.getCurrentGeneration("reconcile-repo")).thenReturn(Optional.of("g3"));

        Stage1Provenance provClean = new Stage1Provenance(
                "g1", EnrichmentSourceType.LOCAL, "/tmp/clean", null, null, "fp-clean", 3, Instant.now());
        Stage1Provenance provPending = new Stage1Provenance(
                "g2", EnrichmentSourceType.LOCAL, "/tmp/pending", null, null, "fp-pend", 3, Instant.now());
        Stage1Provenance provReconcile = new Stage1Provenance(
                "g3", EnrichmentSourceType.LOCAL, "/tmp/reconcile", null, null, "fp-rec", 4, Instant.now());

        when(sparseStore.inspectProvenance("clean-repo", "g1"))
                .thenReturn(LuceneGenerationStore.ProvenanceLookupResult.valid(provClean));
        when(sparseStore.inspectProvenance("pending-repo", "g2"))
                .thenReturn(LuceneGenerationStore.ProvenanceLookupResult.valid(provPending));
        when(sparseStore.inspectProvenance("reconcile-repo", "g3"))
                .thenReturn(LuceneGenerationStore.ProvenanceLookupResult.valid(provReconcile));

        when(stateStore.findByRepositoryId("clean-repo")).thenReturn(Optional.of(
                new RepositoryEnrichmentState("clean-repo", "g1", EnrichmentSourceType.LOCAL, "/tmp/clean",
                        null, null, "fp-clean", EnrichmentStatus.READY, "g1", "g1", null, Instant.now(), Instant.now())));
        when(stateStore.findByRepositoryId("pending-repo")).thenReturn(Optional.of(
                new RepositoryEnrichmentState("pending-repo", "g2", EnrichmentSourceType.LOCAL, "/tmp/pending",
                        null, null, "fp-pend", EnrichmentStatus.ABSENT, null, null, null, Instant.now(), Instant.now())));
        when(stateStore.findByRepositoryId("reconcile-repo")).thenReturn(Optional.empty());
        when(stateStore.reconstructStage1IfStateUnchanged("reconcile-repo", provReconcile, null)).thenReturn(true);

        when(denseStore.supportsStagedVectorPromotion()).thenReturn(true);
        when(denseStore.findRepositoriesWithPendingDensePromotions()).thenReturn(java.util.Set.of("pending-repo"));

        EnrichmentStartupRecovery recovery = new EnrichmentStartupRecovery(
                stateStore, null, null, sparseStore, concurrencyManager, denseStore);
        EnrichmentStartupRecovery.RecoverySummary summary = recovery.recoverOnStartup();

        assertEquals(1, summary.reconciledProvenanceRepos());
        verify(concurrencyManager, never()).tryAcquire("clean-repo");
        verify(concurrencyManager, times(1)).tryAcquire("pending-repo");
        verify(concurrencyManager, times(1)).tryAcquire("reconcile-repo");
        verify(denseStore).promoteStagedVectors("pending-repo", "g2");
        verify(denseStore, never()).promoteStagedVectors("clean-repo", "g1");

        // Contention case: lock already held -> recovery skips gracefully without throwing
        RepositoryConcurrencyManager busyManager = mock(RepositoryConcurrencyManager.class);
        when(busyManager.tryAcquire(anyString())).thenReturn(false);
        EnrichmentStartupRecovery contendedRecovery = new EnrichmentStartupRecovery(
                stateStore, null, null, sparseStore, busyManager, denseStore);
        EnrichmentStartupRecovery.RecoverySummary contendedSummary = contendedRecovery.recoverOnStartup();
        assertEquals(0, contendedSummary.reconciledProvenanceRepos());
        verify(denseStore, times(1)).promoteStagedVectors("pending-repo", "g2");
    }

    @Test
    @DisplayName("DB write failure on G2 + simulated JVM restart recovers G2 exact GIT origin/branch/commitSha from Lucene provenance.json")
    void testDbWriteFailurePlusSimulatedRestartRecoversExactOriginAndCommit() throws Exception {
        Path sparseDir = tempDir.resolve("sparse-restart");
        Path callSiteDir = tempDir.resolve("cs-restart");
        Path repoADir = tempDir.resolve("git-repo-a");
        Path repoBDir = tempDir.resolve("git-repo-b");

        String shaA = initGitRepo(repoADir, "main", "AlphaService",
                "package com.acme; public class AlphaService { public void runA() { helpA(); } private void helpA() {} }");
        String shaB = initGitRepo(repoBDir, "release", "BetaService",
                "package com.acme; public class BetaService { public void runB() { helpB(); } private void helpB() {} }");
        assertNotEquals(shaA, shaB);

        String repoAUrl = repoADir.toUri().toString();
        String repoBUrl = repoBDir.toUri().toString();
        String repoId = "shared-git-repo";

        DurabilityJdbc sharedJdbc = new DurabilityJdbc();
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(sparseDir.toString());
        rc.setSparseEnabled(true);

        LuceneGenerationStore store1 = new LuceneGenerationStore(rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        RepositoryEnrichmentStateStore stateStore1 = new RepositoryEnrichmentStateStore(sharedJdbc, noopTx());
        IndexingServiceImpl indexer1 = buildIndexer(sharedJdbc, store1, stateStore1);

        // 1. Index G1 from GIT repo A (branch=main, commitSha=shaA)
        assertTrue(indexer1.indexGitRepository(repoAUrl, repoId, "main") > 0);
        String g1 = store1.getCurrentGeneration(repoId).orElseThrow();
        RepositoryEnrichmentState s1 = stateStore1.findByRepositoryId(repoId).orElseThrow();
        assertEquals(g1, s1.sparseGenerationId());
        assertEquals(EnrichmentSourceType.GIT, s1.sourceType());
        assertEquals(repoAUrl, s1.sourceLocation());
        assertEquals("main", s1.gitBranch());
        assertEquals(shaA, s1.commitSha());
        assertTrue(Files.isRegularFile(sparseDir.resolve(repoId).resolve(g1).resolve(LuceneGenerationStore.PROVENANCE_MANIFEST_FILE)));

        // 2. Re-index G2 from GIT repo B (branch=release, commitSha=shaB) while injecting DB write failure
        sharedJdbc.failNextEnrichmentUpsert.set(true);
        assertTrue(indexer1.indexGitRepository(repoBUrl, repoId, "release") > 0);
        String g2 = store1.getCurrentGeneration(repoId).orElseThrow();
        assertNotEquals(g1, g2);

        // Verify durable provenance.json for G2 on disk BEFORE closing store1
        Stage1Provenance diskProv2 = store1.readProvenance(repoId, g2).orElseThrow();
        assertEquals(EnrichmentSourceType.GIT, diskProv2.sourceType());
        assertEquals(repoBUrl, diskProv2.location());
        assertEquals("release", diskProv2.branch());
        assertEquals(shaB, diskProv2.commitSha());
        assertTrue(diskProv2.indexedFileCount() >= 1);

        // DB STILL holds stale G1 row (repo A, main, shaA) because G2 upsert failed!
        RepositoryEnrichmentState staleDbBeforeRestart = stateStore1.findByRepositoryId(repoId).orElseThrow();
        assertEquals(g1, staleDbBeforeRestart.sparseGenerationId());
        assertEquals(repoAUrl, staleDbBeforeRestart.sourceLocation());
        assertEquals("main", staleDbBeforeRestart.gitBranch());
        assertEquals(shaA, staleDbBeforeRestart.commitSha());

        // 3. Close store1 and instantiate fresh stores/services (simulating JVM restart with zero volatile state)
        store1.close();
        sharedJdbc.failNextEnrichmentUpsert.set(false);

        LuceneDocumentMapper mapper2 = new LuceneDocumentMapper();
        LuceneGenerationStore store2 = new LuceneGenerationStore(rc, mapper2, new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStore2 = new CallSiteIndexStore(callSiteDir, store2);
        RepositoryEnrichmentStateStore stateStore2 = new RepositoryEnrichmentStateStore(sharedJdbc, noopTx());
        CodeGraphStore graphStore2 = new CodeGraphStore(sharedJdbc, noopTx());
        graphStore2.shutdownSnapshotWarmer();
        CodeGraphService graphService2 = new CodeGraphService(new CodeGraphExtractor(), graphStore2, store2);
        Stage1ChunkHydrator hydrator2 = new Stage1ChunkHydrator(store2, sharedJdbc, new EmbeddingQueueConfig(), mapper2, rc);
        GitServiceImpl gitSpy = spy(new GitServiceImpl());

        EnrichmentStartupRecovery recovery = new EnrichmentStartupRecovery(stateStore2, graphStore2, csStore2, store2);
        try {
            var recoverySummary = recovery.recoverOnStartup();
            assertEquals(1, recoverySummary.reconciledProvenanceRepos());

            RepositoryEnrichmentState recovered = stateStore2.findByRepositoryId(repoId).orElseThrow();
            assertEquals(g2, recovered.sparseGenerationId());
            assertEquals(EnrichmentStatus.ABSENT, recovered.enrichmentStatus());
            assertEquals(EnrichmentSourceType.GIT, recovered.sourceType());
            assertEquals(repoBUrl, recovered.sourceLocation(), "Must recover G2 origin (repo B), never G1 (repo A)");
            assertEquals("release", recovered.gitBranch(), "Must recover G2 branch (release), never G1 (main)");
            assertEquals(shaB, recovered.commitSha(), "Must recover exact G2 commitSha, never null or G1 shaA");

            StructuralEnrichmentService enrichmentService2 = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore2, store2, hydrator2,
                    new CallSiteExtractor(), csStore2, new CodeGraphExtractor(), graphService2,
                    gitSpy, new JavaSourceDiscovery(), sharedJdbc, new EmbeddingQueueConfig());

            try (Git git = Git.open(repoBDir.toFile())) {
                Files.writeString(repoBDir.resolve("src/main/java/com/acme/BetaService.java"),
                        "package com.acme; public class BetaService { void newerMethod() {} }");
                git.add().addFilepattern(".").call();
                git.commit().setMessage("Advance release after Stage 1")
                        .setAuthor("test", "test@example.invalid")
                        .setCommitter("test", "test@example.invalid").call();
            }
            EnrichResponse enrichResp = enrichmentService2.enrich(repoId);
            assertEquals("READY", enrichResp.getStatus());
            assertEquals(g2, enrichResp.getSparseGenerationId());
            verify(gitSpy).cloneRepositoryAtCommit(repoBUrl, "release", shaB);
            verify(gitSpy, never()).cloneRepository(anyString(), any());
            verify(gitSpy, never()).cloneRepositoryAtCommit(eq(repoAUrl), any(), any());
        } finally {
            csStore2.close();
            store2.close();
            graphStore2.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Active G2 without provenance.json never inherits G1 GIT origin/branch or clears commitSha, and fails closed")
    void testNoCrossGenerationOriginRelabelingAndLegacyBranchFallback() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-norelabel").toString());
        rc.setSparseEnabled(true);

        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("cs-norelabel"), luceneStore);
        DurabilityJdbc jdbc = new DurabilityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-no-relabel";
        GitService gitMock = mock(GitService.class);

        try {
            // Seed G1 (GIT, repo A, main, aaa111) as READY
            var g1Session = luceneStore.stageGeneration(repoId, "aaa111");
            String g1 = g1Session.getGenerationName();
            g1Session.writeDocuments(List.of(new Document("d1", "class A {}", Map.of(
                    "repositoryId", repoId, "generationId", g1,
                    "filePath", "src/A.java", "className", "A", "elementName", "A", "type", "CLASS", "chunkId", "A::CLASS"))));
            luceneStore.publishGeneration(g1Session, new Stage1Provenance(
                    g1, EnrichmentSourceType.GIT, "https://example.com/repo-a.git", "main", "aaa111", null, 1, Instant.now()));
            stateStore.recordStage1Published(repoId, g1, EnrichmentSourceType.GIT, "https://example.com/repo-a.git", "main", "aaa111");
            assertTrue(stateStore.tryMarkBuilding(repoId, g1));
            assertTrue(stateStore.markCompleted(repoId, g1, EnrichmentStatus.READY, "cs-1", "cg-1", null));

            // Activate G2 in Lucene WITHOUT provenance.json
            var g2Session = luceneStore.stageGeneration(repoId);
            String g2 = g2Session.getGenerationName();
            g2Session.writeDocuments(List.of(new Document("d2", "class B {}", Map.of(
                    "repositoryId", repoId, "generationId", g2,
                    "filePath", "src/B.java", "className", "B", "elementName", "B", "type", "CLASS", "chunkId", "B::CLASS"))));
            luceneStore.publishGeneration(g2Session);
            assertTrue(luceneStore.readProvenance(repoId, g2).isEmpty());

            // Run startup recovery -> must fail closed to PROVENANCE_MISSING and never copy G1 origin
            EnrichmentStartupRecovery recovery = new EnrichmentStartupRecovery(stateStore, graphStore, csStore, luceneStore);
            recovery.recoverOnStartup();

            RepositoryEnrichmentState reconciled = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(g2, reconciled.sparseGenerationId());
            assertEquals(EnrichmentStatus.PROVENANCE_MISSING, reconciled.enrichmentStatus());
            assertNull(reconciled.sourceType(), "G1 sourceType must not be copied onto G2");
            assertNull(reconciled.sourceLocation(), "G1 location must not be copied onto G2");
            assertNull(reconciled.gitBranch(), "G1 branch must not be copied onto G2");
            assertNull(reconciled.commitSha(), "G2 must not retain unverified GIT origin");
            assertEquals(EnrichmentStatus.PROVENANCE_MISSING, stateStore.getEffectiveStatus(repoId, g2));

            StructuralEnrichmentService enrichService = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), csStore, new CodeGraphExtractor(), graphService,
                    gitMock, new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());

            EnrichmentSourceException ex = assertThrows(EnrichmentSourceException.class,
                    () -> enrichService.enrich(repoId));
            assertTrue(ex.getMessage().toLowerCase().contains("re-index")
                            || ex.getMessage().toLowerCase().contains("provenance"),
                    "Failure message must instruct Stage 1 re-index: " + ex.getMessage());

            // Legacy GIT state without a pin uses branch checkout, never a pinned fetch.
            String repoUnverifiedGit = "repo-git-null-sha";
            var sGit = luceneStore.stageGeneration(repoUnverifiedGit);
            String gGit = sGit.getGenerationName();
            sGit.writeDocuments(List.of(new Document("d3", "class C {}", Map.of(
                    "repositoryId", repoUnverifiedGit, "generationId", gGit,
                    "filePath", "src/C.java", "className", "C", "elementName", "C", "type", "CLASS", "chunkId", "C::CLASS"))));
            luceneStore.publishGeneration(sGit);
            jdbc.injectRawStateRow(new RepositoryEnrichmentState(
                    repoUnverifiedGit, gGit, EnrichmentSourceType.GIT, "https://example.com/repo-c.git", "main", null,
                    "sha256:" + "a".repeat(64), EnrichmentStatus.ABSENT, null, null, null, null, Instant.now()));

            when(gitMock.cloneRepository("https://example.com/repo-c.git", "main"))
                    .thenThrow(new IOException("fixture branch unavailable"));
            assertThrows(EnrichmentSourceException.class, () -> enrichService.enrich(repoUnverifiedGit));
            verify(gitMock).cloneRepository("https://example.com/repo-c.git", "main");
            verify(gitMock, never()).cloneRepositoryAtCommit(any(), any(), any());

            // Unpinned GIT state with NEITHER commitSha NOR workspaceFingerprint must fail fast in preflight without cloning or leaking lock
            String repoUnverifiedNoFp = "repo-git-no-sha-no-fp";
            var sGitNoFp = luceneStore.stageGeneration(repoUnverifiedNoFp);
            String gGitNoFp = sGitNoFp.getGenerationName();
            sGitNoFp.writeDocuments(List.of(new Document("d4", "class D {}", Map.of(
                    "repositoryId", repoUnverifiedNoFp, "generationId", gGitNoFp,
                    "filePath", "src/D.java", "className", "D", "elementName", "D", "type", "CLASS", "chunkId", "D::CLASS"))));
            luceneStore.publishGeneration(sGitNoFp);
            jdbc.injectRawStateRow(new RepositoryEnrichmentState(
                    repoUnverifiedNoFp, gGitNoFp, EnrichmentSourceType.GIT, "https://example.com/repo-d.git", "main", null,
                    null, EnrichmentStatus.ABSENT, null, null, null, null, Instant.now()));

            RepositoryConcurrencyManager preflightLockMgr = new RepositoryConcurrencyManager();
            StructuralEnrichmentService lockedCheckService = new StructuralEnrichmentService(
                    preflightLockMgr, stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), csStore, new CodeGraphExtractor(), graphService,
                    gitMock, new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());
            clearInvocations(gitMock);
            EnrichmentSourceException noPinEx = assertThrows(EnrichmentSourceException.class,
                    () -> lockedCheckService.enrich(repoUnverifiedNoFp));
            assertTrue(noPinEx.getMessage().contains("commitSha") && noPinEx.getMessage().contains("workspaceFingerprint"),
                    noPinEx.getMessage());
            verify(gitMock, never()).cloneRepository(anyString(), any());
            verify(gitMock, never()).cloneRepositoryAtCommit(any(), any(), any());
            assertFalse(preflightLockMgr.isLocked(repoUnverifiedNoFp),
                    "Preflight rejection must release repository lock cleanly");
        } finally {
            csStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Crash or provenance manifest failure before CURRENT flip leaves G1 active generation, provenance, and READY state untouched")
    void testCrashBeforeSparseFlipPreservesG1ActiveGenerationProvenanceAndReadyState() throws Exception {
        Path project = tempDir.resolve("crash-before-flip-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Core.java"),
                "package com.acme; public class Core { public void ping() { pong(); } private void pong() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-crash").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        AtomicBoolean failManifestWrite = new AtomicBoolean(false);
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc)) {
            @Override
            protected void writeProvenanceManifest(Path stagingDir, Stage1Provenance provenance) throws IOException {
                if (failManifestWrite.get()) {
                    throw new IOException("Simulated fsync failure writing provenance.json");
                }
                super.writeProvenanceManifest(stagingDir, provenance);
            }
        };
        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("cs-crash"), luceneStore);
        DurabilityJdbc jdbc = new DurabilityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-crash-before-flip";
        try {
            IndexingServiceImpl indexer = buildIndexer(jdbc, luceneStore, stateStore);
            assertTrue(indexer.indexProject(project.toString(), repoId) > 0);
            String g1 = luceneStore.getCurrentGeneration(repoId).orElseThrow();
            Stage1Provenance g1Prov = luceneStore.readActiveProvenance(repoId).orElseThrow();

            StructuralEnrichmentService enrichService = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), csStore, new CodeGraphExtractor(), graphService,
                    new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());
            EnrichResponse ready1 = enrichService.enrich(repoId);
            assertEquals("READY", ready1.getStatus());

            // Simulate failure after G2 docs are staged when writing/fsyncing G2 provenance.json (before STEP 5 vector deletion & CURRENT flip)
            Files.writeString(pkg.resolve("Core.java"),
                    "package com.acme; public class Core { public void ping2() { pong(); } private void pong() {} }",
                    StandardCharsets.UTF_8);
            jdbc.vectorDeletes.set(0);
            failManifestWrite.set(true);
            assertThrows(RuntimeException.class, () -> indexer.indexProject(project.toString(), repoId));
            assertEquals(0, jdbc.vectorDeletes.get(),
                    "Live G1 vectors must NOT be deleted when staging G2 provenance.json fails");

            // Also run startup recovery cleanly
            failManifestWrite.set(false);
            new EnrichmentStartupRecovery(stateStore, graphStore, csStore, luceneStore).recoverOnStartup();

            // G1 active generation, provenance manifest, and Stage 2 READY state remain untouched
            assertEquals(Optional.of(g1), luceneStore.getCurrentGeneration(repoId));
            assertEquals(g1Prov, luceneStore.readActiveProvenance(repoId).orElseThrow());
            RepositoryEnrichmentState preserved = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(g1, preserved.sparseGenerationId());
            assertEquals(EnrichmentStatus.READY, preserved.enrichmentStatus());
            assertEquals(ready1.getCallSitesGenerationId(), preserved.callSitesGenerationId());
            assertEquals(ready1.getGraphGenerationId(), preserved.graphGenerationId());
        } finally {
            csStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Legacy vector_store-only repository (no DB state row, no provenance.json) adopts cleanly via --path")
    void testLegacyVectorStoreAdoptionRemainsIntact() throws Exception {
        Path project = tempDir.resolve("legacy-adoption-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("LegacyService.java"),
                "package com.acme; public class LegacyService { public void start() { run(); } private void run() {} }",
                StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-legacy").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("cs-legacy"), luceneStore);
        DurabilityJdbc jdbc = new DurabilityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "legacy-jp";
        seedLegacyVectorChunks(repoId, project, "legacy-gen-7", jdbc);

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), csStore, new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());

        try {
            // Startup recovery leaves legacy repo clean (no false PROVENANCE_MISSING)
            new EnrichmentStartupRecovery(stateStore, graphStore, csStore, luceneStore).recoverOnStartup();
            assertTrue(stateStore.findByRepositoryId(repoId).isEmpty());

            // Enrich without --path prompts for local path
            EnrichmentSourceException missingPathEx = assertThrows(EnrichmentSourceException.class,
                    () -> service.enrich(repoId));
            assertTrue(missingPathEx.getMessage().contains("--path"));

            // Enrich with --path adopts and reaches READY
            EnrichResponse first = service.enrich(repoId, project);
            assertEquals("READY", first.getStatus());
            assertEquals("legacy-gen-7", first.getSparseGenerationId());
            assertTrue(first.getCallSiteCount() >= 1);
            assertTrue(first.getGraphEdgeCount() >= 1);

            RepositoryEnrichmentState adopted = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentSourceType.LOCAL, adopted.sourceType());
            assertEquals(project.toAbsolutePath().normalize().toString(), adopted.sourceLocation());
            assertEquals(EnrichmentStatus.READY, adopted.enrichmentStatus());
        } finally {
            csStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Streaming Stage 1 writes durable provenance.json before CURRENT flip, survives DB failure, and preserves G1 on crash before flip")
    void testStreamingPipelineDurableProvenanceAndCrashSafety() throws Exception {
        Path project = tempDir.resolve("streaming-durability-proj");
        String sha1 = initGitRepo(project, "main", "StreamSvc",
                "package com.acme; public class StreamSvc { public void run() { work(); } private void work() {} }");
        Path sourceFile = project.resolve("src/main/java/com/acme/StreamSvc.java");

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-stream-dur").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        AtomicBoolean failManifestWrite = new AtomicBoolean(false);
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc)) {
            @Override
            protected void writeProvenanceManifest(Path stagingDir, Stage1Provenance provenance) throws IOException {
                if (failManifestWrite.get()) {
                    throw new IOException("Simulated streaming provenance fsync error");
                }
                super.writeProvenanceManifest(stagingDir, provenance);
            }
        };
        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("cs-stream-dur"), luceneStore);
        DurabilityJdbc jdbc = new DurabilityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);

        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        EmbeddingQueue mockQueue = mock(EmbeddingQueue.class);
        when(mockQueue.getCapacity()).thenReturn(64);
        when(mockQueue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(java.util.Set.of("ok"));
        when(mockQueue.getPersistedRecordIds(anyString())).thenReturn(java.util.Set.of("ok"));
        @SuppressWarnings("unchecked")
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(mock(EmbeddingModel.class));
        RepositoryManagementService mockMgmt = mock(RepositoryManagementService.class);
        when(mockMgmt.getRepositoryVectorIds(anyString())).thenReturn(Collections.emptySet());

        StreamingIndexingService streaming = new StreamingIndexingService(
                jpp, new DocumentConverter(), new EmbeddingBudgetValidator(be), new PackageSummaryGenerator(),
                new LargeRepoIndexingConfig(), cc, mockQueue, modelProvider, mockMgmt,
                mock(BatchEmbeddingHelper.class), null, luceneStore, null, null, null, stateStore);

        String repoId = "stream-dur-repo";
        try {
            // 1. Streaming Stage 1 succeeds with durable DB failure injected -> provenance.json is still durable on disk
            jdbc.failNextEnrichmentUpsert.set(true);
            int submitted = streaming.index(repoId, project, List.of(sourceFile), sha1,
                    EnrichmentSourceType.GIT, project.toUri().toString(), "main");
            assertTrue(submitted > 0);
            assertTrue(stateStore.findByRepositoryId(repoId).isEmpty());
            String g1 = luceneStore.getCurrentGeneration(repoId).orElseThrow();
            Stage1Provenance diskProv1 = luceneStore.readProvenance(repoId, g1).orElseThrow();
            assertEquals(EnrichmentSourceType.GIT, diskProv1.sourceType());
            assertEquals("main", diskProv1.branch());
            assertEquals(sha1, diskProv1.commitSha());
            assertEquals(1, diskProv1.indexedFileCount());

            // 2. Startup recovery reconstructs DB row from provenance.json and enrichment reaches READY
            jdbc.failNextEnrichmentUpsert.set(false);
            new EnrichmentStartupRecovery(stateStore, graphStore, csStore, luceneStore).recoverOnStartup();
            RepositoryEnrichmentState recovered = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(g1, recovered.sparseGenerationId());
            assertEquals(sha1, recovered.commitSha());

            StructuralEnrichmentService enrichSvc = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore,
                    new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc),
                    new CallSiteExtractor(), csStore, new CodeGraphExtractor(), graphService,
                    new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());
            assertEquals("READY", enrichSvc.enrich(repoId).getStatus());

            // 3. Simulated streaming crash before CURRENT flip preserves G1 active generation, provenance, and READY
            failManifestWrite.set(true);
            assertThrows(RuntimeException.class, () -> streaming.index(repoId, project, List.of(sourceFile), sha1,
                    EnrichmentSourceType.GIT, project.toUri().toString(), "main"));
            assertEquals(Optional.of(g1), luceneStore.getCurrentGeneration(repoId));
            assertEquals(diskProv1, luceneStore.readActiveProvenance(repoId).orElseThrow());
            assertEquals(EnrichmentStatus.READY, stateStore.findByRepositoryId(repoId).orElseThrow().enrichmentStatus());
        } finally {
            csStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Startup provenance reconciliation skips locked repos and refuses CAS overwrite of concurrent READY state")
    void testStartupReconciliationSkipsLockedRepoAndPreservesConcurrentEnrichment() throws Exception {
        Path project = tempDir.resolve("conc-reconcile-repo");
        Files.createDirectories(project.resolve("src/main/java/com/acme"));
        Path src = project.resolve("src/main/java/com/acme/Worker.java");
        Files.writeString(src, "package com.acme; public class Worker { void run() {} }\n", StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("lucene-conc").toString());
        LuceneQueryBuilder qb = new LuceneQueryBuilder(rc);
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, new LuceneDocumentMapper(), qb);
        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("cs-conc"), luceneStore);
        DurabilityJdbc jdbc = new DurabilityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        graphStore.shutdownSnapshotWarmer();
        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();

        String repoId = "conc-reconcile-repo";
        try {
            Stage1Provenance prov = new Stage1Provenance(
                    "placeholder", EnrichmentSourceType.LOCAL, project.toString(), null, null, null, 1, Instant.now());
            LuceneGenerationStore.StagingSession g1Stage = luceneStore.stageGeneration(repoId);
            String g1 = g1Stage.getGenerationName();
            Stage1Provenance prov1 = new Stage1Provenance(
                    g1, prov.sourceType(), prov.location(), null, null, null, 1, Instant.now());
            g1Stage.writeDocuments(List.of(new Document("w1", "void run() {}", Map.of(
                    "repositoryId", repoId, "generationId", g1,
                    "filePath", "src/main/java/com/acme/Worker.java", "className", "Worker",
                    "elementName", "run", "type", "METHOD", "chunkId", "com.acme.Worker::METHOD::run()"))));
            g1Stage.setProvenance(prov1);
            luceneStore.publishGeneration(g1Stage);

            // 1. When concurrent enrichment holds the repo lock, startup recovery skips reconciliation cleanly
            assertTrue(concurrencyManager.tryAcquire(repoId));
            try {
                EnrichmentStartupRecovery recovery = new EnrichmentStartupRecovery(
                        stateStore, graphStore, csStore, luceneStore, concurrencyManager);
                EnrichmentStartupRecovery.RecoverySummary summary = recovery.recoverOnStartup();
                assertEquals(0, summary.reconciledProvenanceRepos());
                assertTrue(stateStore.findByRepositoryId(repoId).isEmpty());
            } finally {
                concurrencyManager.release(repoId);
            }

            // 2. Simulate read-before-write race where concurrent enrichment reaches READY before reconciler's DB write
            stateStore.recordStage1Published(repoId, prov1);
            assertTrue(stateStore.tryMarkBuilding(repoId, g1));
            assertTrue(stateStore.markCompleted(repoId, g1, EnrichmentStatus.READY, "cs-conc-1", "g-conc-1", null));

            RepositoryEnrichmentState staleAbsent = new RepositoryEnrichmentState(
                    repoId, "prior-old-gen", EnrichmentSourceType.LOCAL, project.toString(), null, null, null,
                    EnrichmentStatus.ABSENT, null, null, null, null, Instant.now());
            assertFalse(stateStore.reconstructStage1IfStateUnchanged(repoId, prov1, null));
            assertFalse(stateStore.reconstructStage1IfStateUnchanged(repoId, prov1, staleAbsent));
            RepositoryEnrichmentState afterRace = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertEquals(EnrichmentStatus.READY, afterRace.enrichmentStatus());
            assertEquals("cs-conc-1", afterRace.callSitesGenerationId());
            assertEquals("g-conc-1", afterRace.graphGenerationId());
        } finally {
            csStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Stage 1 derives fingerprints from exact parsed bytes in NORMAL/STREAMING and rejects credential-bearing Git URLs")
    void testParsedByteFingerprintParityAndCredentialFreeGitUrls() throws Exception {
        Path project = tempDir.resolve("parsed-bytes-fp");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path usedFile = pkg.resolve("Used.java");
        Path extraFile = pkg.resolve("Extra.java");
        String originalUsed = "package com.acme; public class Used { public void run() {} }\n";
        Files.writeString(usedFile, originalUsed, StandardCharsets.UTF_8);
        Files.writeString(extraFile, "package com.acme; public class Extra { public void skip() {} }\n", StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-fp-bytes").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        DurabilityJdbc jdbc = new DurabilityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());

        // 1. Mutate file AFTER JavaProjectParser reads it and BEFORE sparse staging -> fingerprint matches exact parsed bytes!
        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser mutatingAfterParse = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be))) {
            @Override
            public List<CodeChunk> parse(Path root, List<Path> files) {
                List<CodeChunk> chunks = super.parse(root, files);
                try {
                    Files.writeString(usedFile, originalUsed + "\n// mutated post-parse on disk\n", StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                }
                return chunks;
            }
        };
        IndexingServiceImpl normalIndexer = new IndexingServiceImpl(
                mutatingAfterParse, new DocumentConverter(), mock(VectorStore.class), new GitServiceImpl(), jdbc,
                new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(be), cc, mock(RepositoryManagementService.class),
                new RepositoryConcurrencyManager(), null, null, null, null, null,
                luceneStore, null, null, null, stateStore, null);

        try {
            assertTrue(normalIndexer.indexProject(project.toString(), "repo-fp-normal-bytes") > 0);
            Stage1Provenance normalProv = luceneStore.readActiveProvenance("repo-fp-normal-bytes").orElseThrow();
            WorkspaceFingerprint.Result expectedExactTwoFiles = WorkspaceFingerprint.computeFromEntries(List.of(
                    WorkspaceFingerprint.digestBytes(project, usedFile, originalUsed.getBytes(StandardCharsets.UTF_8)),
                    WorkspaceFingerprint.digestBytes(project, extraFile, Files.readAllBytes(extraFile))));
            assertEquals(expectedExactTwoFiles.fingerprint(), normalProv.workspaceFingerprint(),
                    "NORMAL Stage 1 fingerprint must reflect exact bytes parsed into chunks, not post-parse disk edits");

            // 2. STREAMING fingerprints only processed eligibleFiles (excluding Extra.java) from exact parsed bytes
            Files.writeString(usedFile, originalUsed, StandardCharsets.UTF_8);
            EmbeddingQueue mockQueue = mock(EmbeddingQueue.class);
            when(mockQueue.getCapacity()).thenReturn(64);
            when(mockQueue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(java.util.Set.of("ok"));
            when(mockQueue.getPersistedRecordIds(anyString())).thenReturn(java.util.Set.of("ok"));
            @SuppressWarnings("unchecked")
            ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
            when(modelProvider.getIfAvailable()).thenReturn(mock(EmbeddingModel.class));
            RepositoryManagementService mockMgmt = mock(RepositoryManagementService.class);
            when(mockMgmt.getRepositoryVectorIds(anyString())).thenReturn(Collections.emptySet());
            JavaProjectParser cleanParser = new JavaProjectParser(
                    new JavaParserConfig().javaParser(),
                    new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
            StreamingIndexingService streaming = new StreamingIndexingService(
                    cleanParser, new DocumentConverter(), new EmbeddingBudgetValidator(be), new PackageSummaryGenerator(),
                    new LargeRepoIndexingConfig(), cc, mockQueue, modelProvider, mockMgmt,
                    mock(BatchEmbeddingHelper.class), null, luceneStore, null, null, null, stateStore);

            streaming.index("repo-fp-stream-subset", project, List.of(usedFile), "sha-sub",
                    EnrichmentSourceType.LOCAL, project.toUri().toString(), "main");
            Stage1Provenance streamProv = luceneStore.readActiveProvenance("repo-fp-stream-subset").orElseThrow();
            assertEquals(1, streamProv.indexedFileCount(),
                    "STREAMING must fingerprint only processed eligibleFiles instead of rediscovering directory");
            assertEquals(WorkspaceFingerprint.compute(project, List.of(usedFile)).fingerprint(), streamProv.workspaceFingerprint());

            // 3. Reject URLs containing embedded userinfo in NORMAL clone path, STREAMING, and Stage1Provenance
            GitService gitMock = mock(GitService.class);
            IndexingServiceImpl gitGuardIndexer = new IndexingServiceImpl(
                    cleanParser, new DocumentConverter(), mock(VectorStore.class), gitMock, jdbc,
                    new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                    new EmbeddingBudgetValidator(be), cc, mock(RepositoryManagementService.class),
                    new RepositoryConcurrencyManager(), null, null, null, null, null,
                    luceneStore, null, null, null, stateStore, null);
            assertThrows(IllegalArgumentException.class, () ->
                    gitGuardIndexer.indexGitRepository("https://user:secret@github.com/org/repo.git", "cred-repo", "main"));
            assertThrows(IllegalArgumentException.class, () ->
                    gitGuardIndexer.indexGitRepository("https://token@github.com/org/repo.git", "cred-repo", "main"));
            assertThrows(IllegalArgumentException.class, () ->
                    gitGuardIndexer.indexGitRepository("git@github.com:org/repo.git", "cred-repo", "main"));
            verify(gitMock, never()).cloneRepository(anyString(), any());
            assertTrue(stateStore.findByRepositoryId("cred-repo").isEmpty());

            assertThrows(IllegalArgumentException.class, () ->
                    new GitServiceImpl().cloneRepository("https://user:pass@github.com/org/repo.git", "main", tempDir.resolve("unused")));
            assertThrows(IllegalArgumentException.class, () ->
                    streaming.index("cred-stream", project, List.of(usedFile), "sha-cred",
                            EnrichmentSourceType.GIT, "https://user:token@github.com/org/repo.git", "main"));

            // Credential-free URL validates cleanly
            Stage1Provenance cleanGitProv = new Stage1Provenance(
                    "g-clean", EnrichmentSourceType.GIT, "https://github.com/org/repo.git",
                    "main", "deadbeef", null, 1, Instant.now());
            cleanGitProv.validateForPublication("g-clean");
        } finally {
            luceneStore.close();
        }
    }

    private IndexingServiceImpl buildIndexer(JdbcTemplate jdbc,
                                             LuceneGenerationStore luceneStore,
                                             RepositoryEnrichmentStateStore stateStore) {
        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        return new IndexingServiceImpl(
                jpp, new DocumentConverter(), mock(VectorStore.class), new GitServiceImpl(), jdbc,
                new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(be), cc, mock(RepositoryManagementService.class),
                new RepositoryConcurrencyManager(), null, null, null, null, null,
                luceneStore, null, null, null, stateStore, null);
    }

    private static String initGitRepo(Path dir, String branch, String className, String source) throws Exception {
        Path pkg = dir.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve(className + ".java"), source, StandardCharsets.UTF_8);
        try (Git git = Git.init().setDirectory(dir.toFile()).setInitialBranch(branch).call()) {
            git.add().addFilepattern(".").call();
            return git.commit().setMessage("init " + className).setAuthor("Tester", "t@example.com").call().getId().getName();
        }
    }

    private static void seedLegacyVectorChunks(String repoId, Path projectRoot, String generationId, DurabilityJdbc jdbc)
            throws IOException {
        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        List<CodeChunk> chunks = new ArrayList<>(jpp.parse(projectRoot));
        chunks.forEach(c -> c.setRepositoryId(repoId));
        List<Document> docs = new DocumentConverter().convert(chunks);
        com.google.gson.Gson gson = new com.google.gson.Gson();
        for (Document doc : docs) {
            Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
            if (generationId != null) {
                meta.put(RetrievalConstants.METADATA_GENERATION_ID, generationId);
            } else {
                meta.remove(RetrievalConstants.METADATA_GENERATION_ID);
            }
            jdbc.vectorRows.add(new DurabilityJdbc.VectorRow(repoId, doc.getId(), generationId, gson.toJson(meta)));
        }
    }

    private static PlatformTransactionManager noopTx() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition def) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static final class DurabilityJdbc extends JdbcTemplate {
        final AtomicBoolean failNextEnrichmentUpsert = new AtomicBoolean(false);
        final AtomicInteger vectorDeletes = new AtomicInteger(0);
        private final AtomicLong seqGen = new AtomicLong(0L);
        private final Map<String, RepositoryEnrichmentState> states = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GenRow>> graphGens = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphNodeRecord>> graphNodes = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphEdgeRecord>> graphEdges = new ConcurrentHashMap<>();
        final List<VectorRow> vectorRows = Collections.synchronizedList(new ArrayList<>());

        void injectRawStateRow(RepositoryEnrichmentState state) {
            states.put(state.repositoryId(), state);
        }

        @Override
        public DataSource getDataSource() {
            return mock(DataSource.class);
        }

        @Override
        public void execute(String sql) {
        }

        @Override
        public synchronized int update(String sql) {
            return update(sql, new Object[0]);
        }

        private final java.util.Map<Object, Object> buildingTokens = new java.util.HashMap<>();

        @Override
        public synchronized int update(String sql, Object... args) {
            if (sql.contains("DELETE FROM vector_store")) {
                vectorDeletes.incrementAndGet();
                return 0;
            }
            if (sql.contains("enrichment_status = 'PROVENANCE_MISSING'")) {
                if (sql.contains("UPDATE repository_enrichment_state")) {
                    String repo = (String) args[2];
                    RepositoryEnrichmentState cur = states.get(repo);
                    if (cur == null) {
                        return 0;
                    }
                    if (sql.contains("AND sparse_generation_id IS NOT DISTINCT FROM ?")) {
                        String curAttempt = cur.attemptStatus() != null ? cur.attemptStatus().name() : "IDLE";
                        if (!Objects.equals(args[3], cur.sparseGenerationId())
                                || !Objects.equals(args[4], cur.enrichmentStatus().name())
                                || !Objects.equals(args[5], cur.callSitesGenerationId())
                                || !Objects.equals(args[6], cur.graphGenerationId())
                                || !Objects.equals(args[7], curAttempt)) {
                            return 0;
                        }
                    }
                    states.put(repo, new RepositoryEnrichmentState(
                            repo, (String) args[0], null, null, null, null, null,
                            EnrichmentStatus.PROVENANCE_MISSING, null, null, (String) args[1], null, Instant.now()));
                    return 1;
                }
                String repo = (String) args[0];
                if (sql.contains("ON CONFLICT (repository_id) DO NOTHING") && states.containsKey(repo)) {
                    return 0;
                }
                states.put(repo, new RepositoryEnrichmentState(
                        repo, (String) args[1], null, null, null, null, null,
                        EnrichmentStatus.PROVENANCE_MISSING, null, null, (String) args[2], null, Instant.now()));
                return 1;
            }
            if (sql.contains("UPDATE repository_enrichment_state")
                    && sql.contains("AND sparse_generation_id IS NOT DISTINCT FROM ?")) {
                String repo = (String) args[6];
                RepositoryEnrichmentState cur = states.get(repo);
                if (cur == null) {
                    return 0;
                }
                String curAttempt = cur.attemptStatus() != null ? cur.attemptStatus().name() : "IDLE";
                if (!Objects.equals(args[7], cur.sparseGenerationId())
                        || !Objects.equals(args[8], cur.enrichmentStatus().name())
                        || !Objects.equals(args[9], cur.callSitesGenerationId())
                        || !Objects.equals(args[10], cur.graphGenerationId())
                        || !Objects.equals(args[11], curAttempt)) {
                    return 0;
                }
                EnrichmentSourceType srcType = args[1] != null
                        ? EnrichmentSourceType.valueOf((String) args[1])
                        : null;
                states.put(repo, new RepositoryEnrichmentState(
                        repo, (String) args[0], srcType, (String) args[2], (String) args[3],
                        (String) args[4], (String) args[5], EnrichmentStatus.ABSENT,
                        null, null, null, null, Instant.now()));
                return 1;
            }
            if (sql.contains("INSERT INTO repository_enrichment_state")) {
                if (failNextEnrichmentUpsert.compareAndSet(true, false)) {
                    throw new TransientDataAccessResourceException("Simulated DB outage writing provenance");
                }
                String repo = (String) args[0];
                if (sql.contains("ON CONFLICT (repository_id) DO NOTHING") && states.containsKey(repo)) {
                    return 0;
                }
                EnrichmentSourceType srcType = args[2] != null
                        ? EnrichmentSourceType.valueOf((String) args[2])
                        : null;
                states.put(repo, new RepositoryEnrichmentState(
                        repo,
                        (String) args[1],
                        srcType,
                        (String) args[3],
                        (String) args[4],
                        (String) args[5],
                        args.length > 6 ? (String) args[6] : null,
                        EnrichmentStatus.ABSENT,
                        null, null, null, null, Instant.now()));
                return 1;
            }
            if (sql.contains("building_attempt_token = ?,")) {
                RepositoryEnrichmentState cur = states.get((String) args[1]);
                EnrichmentAttemptStatus curAttempt = cur != null && cur.attemptStatus() != null
                        ? cur.attemptStatus()
                        : EnrichmentAttemptStatus.IDLE;
                if (cur != null && args[2].equals(cur.sparseGenerationId())
                        && cur.enrichmentStatus() != EnrichmentStatus.BUILDING
                        && curAttempt != EnrichmentAttemptStatus.BUILDING) {
                    boolean alreadyPublished = cur.enrichmentStatus() == EnrichmentStatus.READY
                            || cur.enrichmentStatus() == EnrichmentStatus.DEGRADED;
                    states.put(cur.repositoryId(), new RepositoryEnrichmentState(
                            cur.repositoryId(), cur.sparseGenerationId(), cur.sourceType(), cur.sourceLocation(),
                            cur.gitBranch(), cur.commitSha(), cur.workspaceFingerprint(),
                            alreadyPublished ? cur.enrichmentStatus() : EnrichmentStatus.BUILDING,
                            cur.callSitesGenerationId(), cur.graphGenerationId(),
                            alreadyPublished ? cur.lastError() : null,
                            Instant.now(), Instant.now(),
                            EnrichmentAttemptStatus.BUILDING, null));
                    buildingTokens.put(args[1], args[0]);
                    return 1;
                }
                return 0;
            }
            if (sql.contains("SET enrichment_status = ?")) {
                RepositoryEnrichmentState cur = states.get((String) args[5]);
                if (cur != null && args[6].equals(cur.sparseGenerationId())) {
                    states.put(cur.repositoryId(), new RepositoryEnrichmentState(
                            cur.repositoryId(), cur.sparseGenerationId(), cur.sourceType(), cur.sourceLocation(),
                            cur.gitBranch(), cur.commitSha(), cur.workspaceFingerprint(),
                            EnrichmentStatus.valueOf((String) args[0]),
                            (String) args[1], (String) args[2], (String) args[3],
                            cur.startedAt(), Instant.now(),
                            EnrichmentAttemptStatus.SUCCEEDED, (String) args[4]));
                    return 1;
                }
                return 0;
            }
            if (sql.contains("attempt_status = 'FAILED'") && sql.contains("WHERE repository_id = ?")) {
                RepositoryEnrichmentState cur = states.get((String) args[2]);
                if (cur != null && args[3].equals(cur.sparseGenerationId())) {
                    String normSql = sql.replaceAll("\\s+", " ").trim().toLowerCase(java.util.Locale.ROOT);
                    String whereClause = normSql.substring(normSql.indexOf(" where "));
                    if (args.length == 5) {
                        assertTrue(whereClause.contains("attempt_status = 'building'")
                                        && whereClause.contains("building_attempt_token = ?"),
                                "Expected SQL WHERE clause to enforce attempt_status='BUILDING' and building_attempt_token=?, got: " + sql);
                        if (!(cur.attemptStatus() == EnrichmentAttemptStatus.BUILDING)
                                || !args[4].equals(buildingTokens.get(args[2]))) {
                            return 0;
                        }
                    }
                    if (sql.contains("enrichment_status <> 'BUILDING'")
                            && ((cur.enrichmentStatus() == EnrichmentStatus.BUILDING) || (cur.attemptStatus() == EnrichmentAttemptStatus.BUILDING))) {
                        return 0;
                    }
                    buildingTokens.remove(args[2]);
                    boolean alreadyPublished = cur.enrichmentStatus() == EnrichmentStatus.READY
                            || cur.enrichmentStatus() == EnrichmentStatus.DEGRADED;
                    states.put(cur.repositoryId(), new RepositoryEnrichmentState(
                            cur.repositoryId(), cur.sparseGenerationId(), cur.sourceType(), cur.sourceLocation(),
                            cur.gitBranch(), cur.commitSha(), cur.workspaceFingerprint(),
                            alreadyPublished ? cur.enrichmentStatus() : EnrichmentStatus.FAILED,
                            cur.callSitesGenerationId(), cur.graphGenerationId(),
                            alreadyPublished ? cur.lastError() : (String) args[0],
                            cur.startedAt(), Instant.now(),
                            EnrichmentAttemptStatus.FAILED, (String) args[1]));
                    return 1;
                }
                return 0;
            }
            if (sql.contains("INSERT INTO code_graph_generations")) {
                String repo = (String) args[0];
                String gen = (String) args[1];
                graphGens.computeIfAbsent(repo, k -> new LinkedHashMap<>())
                        .put(gen, new GenRow(repo, gen, (String) args[2], (String) args[3],
                                (String) args[4], seqGen.incrementAndGet()));
                return 1;
            }
            if (sql.contains("SET status = 'SUPERSEDED'")) {
                String repo = (String) args[0];
                String cur = (String) args[1];
                for (GenRow g : graphGens.getOrDefault(repo, Map.of()).values()) {
                    if (g.active && !cur.equals(g.gen)) {
                        g.active = false;
                        g.status = "SUPERSEDED";
                    }
                }
                return 1;
            }
            if (sql.contains("SET status = 'ACTIVE'")) {
                GenRow g = graphGens.getOrDefault(args[2], Map.of()).get(args[3]);
                if (g != null && "STAGING".equals(g.status)) {
                    g.status = "ACTIVE";
                    g.active = true;
                    g.coherent = true;
                    g.nodeCount = (Integer) args[0];
                    g.edgeCount = (Integer) args[1];
                    return 1;
                }
                return 0;
            }
            return 0;
        }

        @Override
        public synchronized int[] batchUpdate(String sql, BatchPreparedStatementSetter pss) {
            return new int[]{pss.getBatchSize()};
        }

        @Override
        public synchronized <T> int[][] batchUpdate(String sql, Collection<T> batchArgs, int batchSize,
                                                    ParameterizedPreparedStatementSetter<T> pss) {
            for (T item : batchArgs) {
                if (item instanceof GraphNodeRecord n) {
                    graphNodes.computeIfAbsent(n.repositoryId() + "|" + n.generationId(), k -> new LinkedHashMap<>())
                            .put(n.nodeId(), n);
                } else if (item instanceof GraphEdgeRecord e) {
                    graphEdges.computeIfAbsent(e.repositoryId() + "|" + e.generationId(), k -> new LinkedHashMap<>())
                            .put(e.edgeId(), e);
                }
            }
            return new int[][]{{batchArgs.size()}};
        }

        @Override
        public synchronized <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            if (sql.contains("SELECT generation_seq FROM code_graph_generations")) {
                GenRow g = graphGens.getOrDefault(args[0], Map.of()).get(args[1]);
                return requiredType.cast(g != null ? g.seq : 0L);
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_edges e")) {
                Map<String, GraphNodeRecord> nodes = graphNodes.getOrDefault(args[0] + "|" + args[1], Map.of());
                Map<String, GraphEdgeRecord> edges = graphEdges.getOrDefault(args[0] + "|" + args[1], Map.of());
                int dangling = 0;
                for (GraphEdgeRecord e : edges.values()) {
                    if (!nodes.containsKey(e.sourceNodeId()) || !nodes.containsKey(e.targetNodeId())) {
                        dangling++;
                    }
                }
                return requiredType.cast(dangling);
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_nodes")) {
                return requiredType.cast(graphNodes.getOrDefault(args[0] + "|" + args[1], Map.of()).size());
            }
            if (sql.contains("SELECT COUNT(*) FROM code_graph_edges")) {
                return requiredType.cast(graphEdges.getOrDefault(args[0] + "|" + args[1], Map.of()).size());
            }
            if (sql.contains("SELECT COUNT(*) FROM") && sql.contains("vector_store")) {
                String repo = String.valueOf(args[0]);
                int cnt = (int) vectorRows.stream().filter(r -> repo.equals(r.repoId)).count();
                return requiredType.cast(cnt);
            }
            return null;
        }

        @Override
        public synchronized List<Map<String, Object>> queryForList(String sql, Object... args) {
            if (sql.contains("SELECT node_count, edge_count FROM code_graph_generations")) {
                GenRow g = graphGens.getOrDefault(args[0], Map.of()).get(args[1]);
                if (g != null && g.active && g.coherent && "ACTIVE".equals(g.status)) {
                    return List.of(Map.of("node_count", g.nodeCount, "edge_count", g.edgeCount));
                }
            }
            return List.of();
        }

        @Override
        public synchronized <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("FROM repository_enrichment_state") && args.length == 1) {
                RepositoryEnrichmentState s = states.get(args[0]);
                return s != null ? List.of((T) s) : List.of();
            }
            if (sql.contains("FROM code_graph_generations")) {
                Collection<GenRow> candidates = args.length >= 2
                        ? Optional.ofNullable(graphGens.getOrDefault(args[0], Map.of()).get((String) args[1])).map(List::of).orElse(List.of())
                        : graphGens.getOrDefault(args[0], Map.of()).values();
                try {
                    List<T> rows = new ArrayList<>();
                    int idx = 0;
                    for (GenRow g : candidates.stream().sorted(Comparator.comparingLong(x -> x.seq)).toList()) {
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("repository_id")).thenReturn(g.repo);
                        when(rs.getString("generation_id")).thenReturn(g.gen);
                        when(rs.getString("job_id")).thenReturn(g.jobId);
                        when(rs.getString("sparse_generation_id")).thenReturn(g.sparseGen);
                        when(rs.getString("revision")).thenReturn(g.revision);
                        when(rs.getLong("generation_seq")).thenReturn(g.seq);
                        when(rs.getString("status")).thenReturn(g.status);
                        when(rs.getBoolean("coherent")).thenReturn(g.coherent);
                        when(rs.getString("incoherence_reason")).thenReturn(null);
                        when(rs.getBoolean("is_active")).thenReturn(g.active);
                        when(rs.getInt("node_count")).thenReturn(g.nodeCount);
                        when(rs.getInt("edge_count")).thenReturn(g.edgeCount);
                        rows.add(rowMapper.mapRow(rs, idx++));
                    }
                    return rows;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            if (sql.contains("vector_store")) {
                try {
                    if (sql.contains("SELECT metadata->>'generationId'")) {
                        String repo = String.valueOf(args[0]);
                        for (VectorRow v : vectorRows) {
                            if (repo.equals(v.repoId) && v.generationId != null && !v.generationId.isBlank()) {
                                ResultSet rs = mock(ResultSet.class);
                                when(rs.getString(1)).thenReturn(v.generationId);
                                return List.of(rowMapper.mapRow(rs, 0));
                            }
                        }
                        return List.of();
                    }
                    String repo = String.valueOf(args[0]);
                    String gen = String.valueOf(args[1]);
                    boolean allowNull = sql.contains("IS NULL");
                    String cursor = args.length == 4 ? String.valueOf(args[2]) : null;
                    int limit = (Integer) args[args.length - 1];
                    List<VectorRow> matched = vectorRows.stream()
                            .filter(v -> repo.equals(v.repoId))
                            .filter(v -> gen.equals(v.generationId) || (allowNull && v.generationId == null))
                            .filter(v -> cursor == null || v.docId.compareTo(cursor) > 0)
                            .sorted(Comparator.comparing(v -> v.docId))
                            .limit(limit)
                            .toList();
                    List<T> rows = new ArrayList<>(matched.size());
                    for (int i = 0; i < matched.size(); i++) {
                        VectorRow v = matched.get(i);
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("doc_id")).thenReturn(v.docId);
                        when(rs.getString("metadata_json")).thenReturn(v.metadataJson);
                        rows.add(rowMapper.mapRow(rs, i));
                    }
                    return rows;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            return List.of();
        }

        private record VectorRow(String repoId, String docId, String generationId, String metadataJson) {
        }

        private static final class GenRow {
            final String repo;
            final String gen;
            final String jobId;
            final String sparseGen;
            final String revision;
            final long seq;
            String status = "STAGING";
            boolean active = false;
            boolean coherent = true;
            int nodeCount = 0;
            int edgeCount = 0;

            GenRow(String repo, String gen, String jobId, String sparseGen, String revision, long seq) {
                this.repo = repo;
                this.gen = gen;
                this.jobId = jobId;
                this.sparseGen = sparseGen;
                this.revision = revision;
                this.seq = seq;
            }
        }
    }
}
