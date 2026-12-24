package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentAttemptStatus;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsCalculator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.service.impl.IndexingServiceImpl;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class RepositoryEnrichmentStateStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void failureRequiresMatchingBuildingAttemptToken() {
        var store = new RepositoryEnrichmentStateStore(new InMemoryStateJdbc(true));
        String repo = "repo-attempt-token";
        String generation = "sparse-token";
        store.recordStage1Published(repo, generation, EnrichmentSourceType.LOCAL, "/project", null, null);
        assertTrue(store.tryMarkBuilding(repo, generation));
        String token = store.consumeLastAcquiredAttemptToken();
        assertNotNull(token);
        assertFalse(store.markFailed(repo, generation, "stale-token", "must not update"));
        assertEquals(EnrichmentAttemptStatus.BUILDING, store.findByRepositoryId(repo).orElseThrow().attemptStatus());
        assertTrue(store.markFailed(repo, generation, token, "owner failed"));
        assertTrue(store.hasActiveBuildingAttemptOwnership(repo));
        assertFalse(store.markFailed(repo, generation, token, "already settled"));
        assertEquals("owner failed", store.findByRepositoryId(repo).orElseThrow().attemptError());
        store.releaseBuildingAttemptOwnership(repo, token);
    }

    @Test
    @DisplayName("Enrichment state lifecycle transitions, sparse generation fencing, crash recovery, and deletion behave deterministically")
    void testEnrichmentStateStoreLifecycleFencingRecoveryAndDeletion() throws Exception {
        InMemoryStateJdbc jdbc = new InMemoryStateJdbc(true);
        RepositoryEnrichmentStateStore store = new RepositoryEnrichmentStateStore(jdbc);

        // 1. Initial ABSENT effective status when row does not exist
        assertEquals(Optional.empty(), store.findByRepositoryId("repo-a"));
        assertEquals(EnrichmentStatus.ABSENT, store.getEffectiveStatus("repo-a", "sparse-1"));

        // 2. recordStage1Published inserts row in ABSENT state
        store.recordStage1Published(
                "repo-a", "sparse-1", EnrichmentSourceType.GIT,
                "https://github.com/org/repo-a.git", "main", "deadbeef1234");
        RepositoryEnrichmentState s1 = store.findByRepositoryId("repo-a").orElseThrow();
        assertEquals("sparse-1", s1.sparseGenerationId());
        assertEquals(EnrichmentSourceType.GIT, s1.sourceType());
        assertEquals("https://github.com/org/repo-a.git", s1.sourceLocation());
        assertEquals("main", s1.gitBranch());
        assertEquals("deadbeef1234", s1.commitSha());
        assertEquals(EnrichmentStatus.ABSENT, s1.enrichmentStatus());
        assertEquals(EnrichmentStatus.ABSENT, store.getEffectiveStatus("repo-a", "sparse-1"));

        // 3. tryMarkBuilding rejects mismatched sparseGenerationId and enforces mutual exclusion across threads
        assertFalse(store.tryMarkBuilding("repo-a", "sparse-wrong"));
        assertFalse(store.tryMarkBuilding("repo-a", " "));

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                gate.await();
                return store.tryMarkBuilding("repo-a", "sparse-1");
            }));
        }
        gate.countDown();
        int acquired = 0;
        for (Future<Boolean> f : futures) {
            if (Boolean.TRUE.equals(f.get())) {
                acquired++;
            }
        }
        pool.shutdown();
        assertEquals(1, acquired, "Exactly one caller must acquire BUILDING lock per sparse generation");
        assertEquals(EnrichmentStatus.BUILDING, store.findByRepositoryId("repo-a").orElseThrow().enrichmentStatus());

        // 4. markCompleted rejects non-READY/DEGRADED and fenced sparseGenerationId mismatch
        assertThrows(IllegalArgumentException.class, () ->
                store.markCompleted("repo-a", "sparse-1", EnrichmentStatus.FAILED, "cs-1", "g-1", "err"));
        assertFalse(store.markCompleted("repo-a", "sparse-wrong", EnrichmentStatus.READY, "cs-1", "g-1", null));

        assertTrue(store.markCompleted("repo-a", "sparse-1", EnrichmentStatus.DEGRADED, "cs-1", null, "graph skipped"));
        RepositoryEnrichmentState degraded = store.findByRepositoryId("repo-a").orElseThrow();
        assertEquals(EnrichmentStatus.DEGRADED, degraded.enrichmentStatus());
        assertEquals("cs-1", degraded.callSitesGenerationId());
        assertNull(degraded.graphGenerationId());
        assertEquals("graph skipped", degraded.lastError());

        // Re-acquiring BUILDING after completion succeeds and can finalize to READY or FAILED
        assertTrue(store.tryMarkBuilding("repo-a", "sparse-1"));
        assertTrue(store.markCompleted("repo-a", "sparse-1", EnrichmentStatus.READY, "cs-2", "g-2", null));
        assertEquals(EnrichmentStatus.READY, store.getEffectiveStatus("repo-a", "sparse-1"));

        // 5. Stage 1 advancing to sparse-2 automatically makes effective status ABSENT for sparse-2
        assertEquals(EnrichmentStatus.ABSENT, store.getEffectiveStatus("repo-a", "sparse-2"));

        // 6. markFailed fenced by sparseGenerationId and preserves READY status while recording attempt failure
        assertFalse(store.markFailed("repo-a", "sparse-other", "boom"));
        assertEquals(EnrichmentStatus.READY, store.findByRepositoryId("repo-a").orElseThrow().enrichmentStatus());
        assertTrue(store.markFailed("repo-a", "sparse-1", "disk full"));
        RepositoryEnrichmentState failedRetry = store.findByRepositoryId("repo-a").orElseThrow();
        assertEquals(EnrichmentStatus.READY, failedRetry.enrichmentStatus(),
                "markFailed on already-READY row must preserve reader-facing READY status");
        assertEquals("cs-2", failedRetry.callSitesGenerationId());
        assertEquals("g-2", failedRetry.graphGenerationId());
        assertEquals(EnrichmentAttemptStatus.FAILED, failedRetry.attemptStatus());
        assertEquals("disk full", failedRetry.attemptError());
        assertNull(failedRetry.lastError());

        // 6b. Retry tryMarkBuilding on READY preserves READY, enforces BUILDING exclusion, and recovers retry crash without demoting READY
        assertTrue(store.tryMarkBuilding("repo-a", "sparse-1"));
        assertFalse(store.tryMarkBuilding("repo-a", "sparse-1"),
                "Concurrent retry must be rejected while attempt_status is BUILDING");
        RepositoryEnrichmentState retryingReady = store.findByRepositoryId("repo-a").orElseThrow();
        assertEquals(EnrichmentStatus.READY, retryingReady.enrichmentStatus());
        assertEquals("cs-2", retryingReady.callSitesGenerationId());
        assertEquals("g-2", retryingReady.graphGenerationId());
        assertEquals(EnrichmentAttemptStatus.BUILDING, retryingReady.attemptStatus());
        assertNull(retryingReady.attemptError());

        assertEquals(1, store.recoverAbandonedBuildingStates());
        RepositoryEnrichmentState recoveredReady = store.findByRepositoryId("repo-a").orElseThrow();
        assertEquals(EnrichmentStatus.READY, recoveredReady.enrichmentStatus(),
                "Restart recovery on retry must preserve READY");
        assertEquals(EnrichmentAttemptStatus.FAILED, recoveredReady.attemptStatus());
        assertTrue(recoveredReady.attemptError().contains("Aborted due to server restart"));

        assertTrue(store.tryMarkBuilding("repo-a", "sparse-1"));
        assertTrue(store.markCompleted("repo-a", "sparse-1", EnrichmentStatus.READY, "cs-3", "g-3", null));
        RepositoryEnrichmentState completedRetry = store.findByRepositoryId("repo-a").orElseThrow();
        assertEquals(EnrichmentStatus.READY, completedRetry.enrichmentStatus());
        assertEquals("cs-3", completedRetry.callSitesGenerationId());
        assertEquals("g-3", completedRetry.graphGenerationId());
        assertEquals(EnrichmentAttemptStatus.SUCCEEDED, completedRetry.attemptStatus());
        assertNull(completedRetry.attemptError());

        // Fresh unenriched repo marks enrichment_status FAILED on markFailed
        store.recordStage1Published("repo-unready", "sparse-u1", EnrichmentSourceType.LOCAL, "/tmp/u", null, null);
        assertTrue(store.markFailed("repo-unready", "sparse-u1", "first build failed"));
        RepositoryEnrichmentState failedFirst = store.findByRepositoryId("repo-unready").orElseThrow();
        assertEquals(EnrichmentStatus.FAILED, failedFirst.enrichmentStatus());
        assertEquals("first build failed", failedFirst.lastError());
        assertEquals(EnrichmentAttemptStatus.FAILED, failedFirst.attemptStatus());
        assertEquals("first build failed", failedFirst.attemptError());
        assertEquals(1, store.deleteByRepositoryId("repo-unready"));

        // 7. Fresh Stage 1 publish resets status to ABSENT and clears old Stage 2 IDs/errors
        store.recordStage1Published("repo-a", "sparse-2", EnrichmentSourceType.LOCAL, "/tmp/repo-a", null, null);
        RepositoryEnrichmentState reset = store.findByRepositoryId("repo-a").orElseThrow();
        assertEquals(EnrichmentStatus.ABSENT, reset.enrichmentStatus());
        assertNull(reset.callSitesGenerationId());
        assertNull(reset.graphGenerationId());
        assertNull(reset.lastError());
        assertNull(reset.startedAt());

        // 8. Crash recovery flips only BUILDING rows to FAILED
        assertTrue(store.tryMarkBuilding("repo-a", "sparse-2"));
        store.recordStage1Published("repo-b", "sparse-b1", EnrichmentSourceType.LOCAL, "/tmp/repo-b", null, null);
        assertEquals(1, store.recoverAbandonedBuildingStates());
        RepositoryEnrichmentState recoveredA = store.findByRepositoryId("repo-a").orElseThrow();
        assertEquals(EnrichmentStatus.FAILED, recoveredA.enrichmentStatus());
        assertTrue(recoveredA.lastError().contains("Aborted due to server restart"));
        assertEquals(EnrichmentStatus.ABSENT, store.findByRepositoryId("repo-b").orElseThrow().enrichmentStatus());

        // 8b. Non-legacy GIT without commitSha rejected; workspaceFingerprint & PROVENANCE_MISSING persist cleanly
        assertThrows(IllegalArgumentException.class, () ->
                store.recordStage1Published("repo-git-bad", "sparse-g1", EnrichmentSourceType.GIT,
                        "https://github.com/org/bad.git", "main", " "));
        store.recordStage1Published("repo-fp", "sparse-fp1", EnrichmentSourceType.LOCAL,
                "/tmp/repo-fp", null, null, "fp-sha256-abc");
        assertEquals("fp-sha256-abc", store.findByRepositoryId("repo-fp").orElseThrow().workspaceFingerprint());
        store.markProvenanceMissing("repo-fp", "sparse-fp2", "missing manifest");
        RepositoryEnrichmentState missingState = store.findByRepositoryId("repo-fp").orElseThrow();
        assertEquals(EnrichmentStatus.PROVENANCE_MISSING, missingState.enrichmentStatus());
        assertEquals("sparse-fp2", missingState.sparseGenerationId());
        assertNull(missingState.sourceLocation());
        assertNull(missingState.commitSha());
        assertEquals(EnrichmentStatus.PROVENANCE_MISSING, store.getEffectiveStatus("repo-fp", "sparse-fp2"));

        // 9. deleteByRepositoryId deletes only target row
        assertEquals(1, store.deleteByRepositoryId("repo-a"));
        assertEquals(Optional.empty(), store.findByRepositoryId("repo-a"));
        assertTrue(store.findByRepositoryId("repo-b").isPresent());

        // 10. Absent table skips DELETE and DDL during deleteByRepositoryId
        InMemoryStateJdbc noTableJdbc = new InMemoryStateJdbc(false, true);
        RepositoryEnrichmentStateStore noTableStore = new RepositoryEnrichmentStateStore(
                noTableJdbc, mock(org.springframework.transaction.PlatformTransactionManager.class));
        assertEquals(0, noTableStore.deleteByRepositoryId("repo-x"));
        assertEquals(0, noTableJdbc.ddlExecutions.get());
        assertEquals(0, noTableJdbc.deleteExecutions.get());
    }

    @Test
    @DisplayName("CAS provenance reconciliation helpers skip updates when concurrent enrichment modifies state")
    void testConditionalReconciliationSkipsConcurrentStateChange() {
        InMemoryStateJdbc jdbc = new InMemoryStateJdbc(true);
        RepositoryEnrichmentStateStore store = new RepositoryEnrichmentStateStore(jdbc);

        com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance manifest =
                new com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance(
                        "sparse-cas-1", EnrichmentSourceType.LOCAL, "/tmp/cas", null, null, null, 2, Instant.now());

        // 1. Concurrent enrichment creates and marks sparse-cas-1 READY after reconciler observed absent row (null)
        store.recordStage1Published(
                "repo-cas", "sparse-cas-1", EnrichmentSourceType.LOCAL, "/tmp/cas", null, null);
        assertTrue(store.tryMarkBuilding("repo-cas", "sparse-cas-1"));
        assertTrue(store.markCompleted("repo-cas", "sparse-cas-1", EnrichmentStatus.READY, "cs-cas", "g-cas", null));

        assertFalse(store.reconstructStage1IfStateUnchanged("repo-cas", manifest, null),
                "Conditional reconstruct from absent prior state must not overwrite concurrently published row");
        RepositoryEnrichmentState preserved = store.findByRepositoryId("repo-cas").orElseThrow();
        assertEquals(EnrichmentStatus.READY, preserved.enrichmentStatus());
        assertEquals("cs-cas", preserved.callSitesGenerationId());
        assertEquals("g-cas", preserved.graphGenerationId());

        // 2. Stale snapshot (ABSENT) observed before READY completion also fails CAS for both reconstruct and PROVENANCE_MISSING
        RepositoryEnrichmentState staleSnapshot = new RepositoryEnrichmentState(
                "repo-cas", "sparse-cas-old", EnrichmentSourceType.LOCAL, "/tmp/cas", null, null, null,
                EnrichmentStatus.ABSENT, null, null, null, null, Instant.now());
        assertFalse(store.reconstructStage1IfStateUnchanged("repo-cas", manifest, staleSnapshot));
        assertFalse(store.markProvenanceMissingIfStateUnchanged("repo-cas", "sparse-cas-2", "stale missing", staleSnapshot));
        assertEquals(EnrichmentStatus.READY, store.findByRepositoryId("repo-cas").orElseThrow().enrichmentStatus());

        // 3. Matching observed snapshot succeeds for both reconstruct and PROVENANCE_MISSING
        assertTrue(store.markProvenanceMissingIfStateUnchanged("repo-cas", "sparse-cas-2", "missing", preserved));
        RepositoryEnrichmentState missing = store.findByRepositoryId("repo-cas").orElseThrow();
        assertEquals(EnrichmentStatus.PROVENANCE_MISSING, missing.enrichmentStatus());
        assertTrue(store.reconstructStage1IfStateUnchanged("repo-cas", manifest, missing));
        assertEquals(EnrichmentStatus.ABSENT, store.findByRepositoryId("repo-cas").orElseThrow().enrichmentStatus());
        assertEquals("sparse-cas-1", store.findByRepositoryId("repo-cas").orElseThrow().sparseGenerationId());
    }

    @Test
    @DisplayName("Finding 4: reclaimAbandonedBuildingAttemptIfUnowned protects live claims and preserves READY while releasing abandoned retries")
    void testReclaimAbandonedBuildingFencesLiveClaimsAndPreservesReady() {
        InMemoryStateJdbc jdbc = new InMemoryStateJdbc(true);
        RepositoryEnrichmentStateStore store = new RepositoryEnrichmentStateStore(jdbc);

        store.recordStage1Published("repo-own", "s-1", EnrichmentSourceType.LOCAL, "/tmp/own", null, null, "fp-1");
        assertTrue(store.tryMarkBuilding("repo-own", "s-1"));
        assertTrue(store.markCompleted("repo-own", "s-1", EnrichmentStatus.READY, "cs-1", "g-1", null));

        // 1. Live claim held in `store` cannot be reclaimed
        assertTrue(store.tryMarkBuilding("repo-own", "s-1"));
        String token = store.consumeLastAcquiredAttemptToken();
        RepositoryEnrichmentState liveRow = store.findByRepositoryId("repo-own").orElseThrow();
        assertFalse(store.reclaimAbandonedBuildingAttemptIfUnowned("repo-own", liveRow),
                "Active in-JVM BUILDING claim must not be reclaimed");

        // Wrong token cannot release live claim
        store.releaseBuildingAttemptOwnership("repo-own", "wrong-token");
        assertFalse(store.reclaimAbandonedBuildingAttemptIfUnowned("repo-own", liveRow));

        // 2. Once finished/released without DB settlement (simulated DB outage), another store or retry reclaims and preserves READY
        store.releaseBuildingAttemptOwnership("repo-own", token);
        assertTrue(store.reclaimAbandonedBuildingAttemptIfUnowned("repo-own", liveRow));
        RepositoryEnrichmentState reclaimed = store.findByRepositoryId("repo-own").orElseThrow();
        assertEquals(EnrichmentStatus.READY, reclaimed.enrichmentStatus(), "Published READY status must be preserved");
        assertEquals("cs-1", reclaimed.callSitesGenerationId());
        assertEquals("g-1", reclaimed.graphGenerationId());
        assertEquals(EnrichmentAttemptStatus.FAILED, reclaimed.attemptStatus());
        assertTrue(store.tryMarkBuilding("repo-own", "s-1"));
    }

    @Test
    @DisplayName("Stage 1 sparse publish failure leaves prior state untouched and never leaves stale BUILDING status")
    void testStage1FailureNeverLeavesStaleBuildingState() throws Exception {
        InMemoryStateJdbc jdbc = new InMemoryStateJdbc(true);
        RepositoryEnrichmentStateStore enrichmentStateStore = new RepositoryEnrichmentStateStore(jdbc);
        enrichmentStateStore.recordStage1Published(
                "repo-s1-fail", "sparse-prev", EnrichmentSourceType.LOCAL, "/tmp/prev", null, "prevsha");
        assertTrue(enrichmentStateStore.tryMarkBuilding("repo-s1-fail", "sparse-prev"));
        assertTrue(enrichmentStateStore.markCompleted(
                "repo-s1-fail", "sparse-prev", EnrichmentStatus.READY, "cs-prev", "g-prev", null));

        Path projectRoot = tempDir.resolve("s1-fail-proj");
        Files.createDirectories(projectRoot.resolve("src/main/java/com/acme"));
        Files.writeString(projectRoot.resolve("src/main/java/com/acme/Demo.java"),
                "package com.acme; public class Demo { public void ping() {} }\n", StandardCharsets.UTF_8);

        LuceneGenerationStore failingSparse = mock(LuceneGenerationStore.class);
        LuceneGenerationStore.StagingSession mockStaging = mock(LuceneGenerationStore.StagingSession.class);
        when(mockStaging.getGenerationName()).thenReturn("sparse-new");
        when(failingSparse.stageGeneration(anyString())).thenReturn(mockStaging);
        doThrow(new java.io.IOException("Simulated sparse publish failure"))
                .when(failingSparse).publishGeneration(mockStaging);

        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("s1-fail-cs"), failingSparse);
        IndexingServiceImpl service = buildIndexingService(
                jdbc, failingSparse, csStore, null, enrichmentStateStore);

        try {
            assertThrows(RuntimeException.class, () -> service.indexProject(projectRoot.toString(), "repo-s1-fail"));
            RepositoryEnrichmentState state = enrichmentStateStore.findByRepositoryId("repo-s1-fail").orElseThrow();
            assertEquals("sparse-prev", state.sparseGenerationId());
            assertEquals(EnrichmentStatus.READY, state.enrichmentStatus(),
                    "Failed Stage 1 must not transition existing state to BUILDING");
        } finally {
            csStore.close();
        }
    }

    @Test
    @DisplayName("EnrichmentStartupRecovery invokes all recovery steps and tolerates failing stores without throwing")
    void testEnrichmentStartupRecoveryCoordinatesAndIsolatesFailures() {
        RepositoryEnrichmentStateStore stateStore = mock(RepositoryEnrichmentStateStore.class);
        CodeGraphStore graphStore = mock(CodeGraphStore.class);
        CallSiteIndexStore callSiteStore = mock(CallSiteIndexStore.class);

        when(stateStore.recoverAbandonedBuildingStates()).thenReturn(2);
        when(graphStore.cleanupAbandonedSessions(Duration.ZERO)).thenReturn(3);
        when(callSiteStore.sweepOrphanedStagingDirs()).thenReturn(1);

        EnrichmentStartupRecovery recovery = new EnrichmentStartupRecovery(stateStore, graphStore, callSiteStore);
        EnrichmentStartupRecovery.RecoverySummary summary = recovery.recoverOnStartup();
        assertEquals(2, summary.recoveredBuildingStates());
        assertEquals(3, summary.cleanedGraphSessions());
        assertEquals(1, summary.sweptCallSiteDirs());

        // Uninitialized/failing DBs must not throw on startup recovery
        when(stateStore.recoverAbandonedBuildingStates()).thenThrow(new RuntimeException("DB offline"));
        when(graphStore.cleanupAbandonedSessions(Duration.ZERO)).thenThrow(new RuntimeException("Schema missing"));
        when(callSiteStore.sweepOrphanedStagingDirs()).thenThrow(new RuntimeException("IO busy"));
        EnrichmentStartupRecovery.RecoverySummary degradedSummary = recovery.recoverOnStartup();
        assertEquals(0, degradedSummary.recoveredBuildingStates());
        assertEquals(0, degradedSummary.cleanedGraphSessions());
        assertEquals(0, degradedSummary.sweptCallSiteDirs());
    }

    @Test
    @DisplayName("Git indexing resolves commitSha/branch, keeps Stage 1 default ABSENT, and routes includeGraph=true through StructuralEnrichmentService")
    void testGitOriginPropagationAndInlineStateRecording() throws Exception {
        Path remoteWork = tempDir.resolve("remote-src");
        Files.createDirectories(remoteWork.resolve("src/main/java/com/acme"));
        Files.writeString(remoteWork.resolve("src/main/java/com/acme/Greeter.java"), """
                package com.acme;
                public class Greeter {
                    public String greet() { return "hi"; }
                }
                """, StandardCharsets.UTF_8);

        String expectedSha;
        try (Git git = Git.init().setDirectory(remoteWork.toFile()).setInitialBranch("main").call()) {
            git.add().addFilepattern(".").call();
            expectedSha = git.commit().setMessage("init").setAuthor("Tester", "test@example.com").call().getId().getName();
        }

        InMemoryStateJdbc jdbc = new InMemoryStateJdbc(true);
        RepositoryEnrichmentStateStore enrichmentStateStore = new RepositoryEnrichmentStateStore(jdbc);
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse").toString());
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("call-sites"), luceneStore);
        CodeGraphService mockGraphService = mock(CodeGraphService.class);
        StructuralEnrichmentService mockEnrichmentService = mock(StructuralEnrichmentService.class);
        when(mockEnrichmentService.enrichWithWorkspace(eq("git-demo-graph"), any(Path.class), anyString()))
                .thenAnswer(inv -> {
                    Path workspace = inv.getArgument(1);
                    String expectedSparse = inv.getArgument(2);
                    assertTrue(Files.isDirectory(workspace), "Workspace must exist prior to temp clone cleanup");
                    String sparseGen = luceneStore.getCurrentGeneration("git-demo-graph").orElseThrow();
                    assertEquals(sparseGen, expectedSparse);
                    enrichmentStateStore.tryMarkBuilding("git-demo-graph", sparseGen);
                    enrichmentStateStore.markCompleted(
                            "git-demo-graph", sparseGen, EnrichmentStatus.READY, "cs-gen-1", sparseGen, null);
                    return new EnrichResponse(
                            "git-demo-graph", "READY", sparseGen, "cs-gen-1", sparseGen, 0, 0, 0, 0L, null);
                });

        IndexingServiceImpl indexingService = buildIndexingService(
                jdbc, luceneStore, callSiteStore, mockGraphService, enrichmentStateStore, mockEnrichmentService);

        try {
            String gitUri = remoteWork.toUri().toString();
            int docs = indexingService.indexGitRepository(gitUri, "git-demo", "main");
            assertTrue(docs > 0);

            String liveSparseGen = luceneStore.getCurrentGeneration("git-demo").orElseThrow();
            RepositoryEnrichmentState state = enrichmentStateStore.findByRepositoryId("git-demo").orElseThrow();
            assertEquals(EnrichmentSourceType.GIT, state.sourceType());
            assertEquals(gitUri, state.sourceLocation());
            assertEquals("main", state.gitBranch());
            assertEquals(expectedSha, state.commitSha());
            assertEquals(liveSparseGen, state.sparseGenerationId());
            assertEquals(EnrichmentStatus.ABSENT, state.enrichmentStatus());
            assertNull(state.callSitesGenerationId());
            assertNull(state.graphGenerationId());
            assertFalse(callSiteStore.hasIndex("git-demo"));
            verifyNoInteractions(mockGraphService);

            var graphResult = indexingService.indexGitRepository(gitUri, "git-demo-graph", "main", true);
            assertTrue(graphResult.indexedChunksCount() > 0);
            assertEquals("READY", graphResult.enrichmentStatus());

            String graphSparseGen = luceneStore.getCurrentGeneration("git-demo-graph").orElseThrow();
            RepositoryEnrichmentState graphState = enrichmentStateStore.findByRepositoryId("git-demo-graph").orElseThrow();
            assertEquals(EnrichmentSourceType.GIT, graphState.sourceType());
            assertEquals(gitUri, graphState.sourceLocation());
            assertEquals("main", graphState.gitBranch());
            assertEquals(expectedSha, graphState.commitSha());
            assertEquals(graphSparseGen, graphState.sparseGenerationId());
            assertEquals(EnrichmentStatus.READY, graphState.enrichmentStatus());
            verify(mockEnrichmentService).enrichWithWorkspace(eq("git-demo-graph"), any(Path.class), eq(graphSparseGen));
        } finally {
            callSiteStore.close();
            luceneStore.close();
        }
    }

    private IndexingServiceImpl buildIndexingService(JdbcTemplate jdbc,
                                                     LuceneGenerationStore luceneStore,
                                                     CallSiteIndexStore callSiteStore,
                                                     CodeGraphService graphService,
                                                     RepositoryEnrichmentStateStore enrichmentStateStore) {
        return buildIndexingService(jdbc, luceneStore, callSiteStore, graphService, enrichmentStateStore, null);
    }

    private IndexingServiceImpl buildIndexingService(JdbcTemplate jdbc,
                                                     LuceneGenerationStore luceneStore,
                                                     CallSiteIndexStore callSiteStore,
                                                     CodeGraphService graphService,
                                                     RepositoryEnrichmentStateStore enrichmentStateStore,
                                                     StructuralEnrichmentService structuralEnrichmentService) {
        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        EmbeddingBudgetValidator bv = new EmbeddingBudgetValidator(be);
        JavaProjectParser parser = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        VectorStore vectorStore = mock(VectorStore.class);
        RepositoryManagementService repoMgmt = mock(RepositoryManagementService.class);
        return new IndexingServiceImpl(
                parser,
                new DocumentConverter(),
                vectorStore,
                new GitServiceImpl(),
                jdbc,
                new PackageSummaryGenerator(),
                new IndexingStatisticsCalculator(),
                bv,
                cc,
                repoMgmt,
                new RepositoryConcurrencyManager(),
                null,
                null,
                null,
                null,
                null,
                luceneStore,
                new com.shravan.jcode_intelligence.parser.CallSiteExtractor(me),
                callSiteStore,
                graphService,
                enrichmentStateStore,
                structuralEnrichmentService);
    }

    /**
     * Lightweight in-memory JdbcTemplate backing repository_enrichment_state SQL statements cleanly
     * without requiring external PostgreSQL connectivity.
     */
    private static final class InMemoryStateJdbc extends JdbcTemplate {
        private final boolean tableExists;
        private final boolean exposeMockDataSource;
        private final Map<String, MutableRow> table = new ConcurrentHashMap<>();
        final AtomicInteger ddlExecutions = new AtomicInteger(0);
        final AtomicInteger deleteExecutions = new AtomicInteger(0);

        private InMemoryStateJdbc(boolean tableExists) {
            this(tableExists, false);
        }

        private InMemoryStateJdbc(boolean tableExists, boolean exposeMockDataSource) {
            this.tableExists = tableExists;
            this.exposeMockDataSource = exposeMockDataSource;
        }

        @Override
        public DataSource getDataSource() {
            return exposeMockDataSource ? mock(DataSource.class) : null;
        }

        @Override
        public void execute(String sql) {
            if (sql != null && (sql.contains("CREATE TABLE") || sql.contains("ALTER TABLE"))) {
                ddlExecutions.incrementAndGet();
            }
        }

        @Override
        public <T> T execute(ConnectionCallback<T> action) {
            try {
                Connection conn = mock(Connection.class);
                DatabaseMetaData meta = mock(DatabaseMetaData.class);
                ResultSet rs = mock(ResultSet.class);
                when(rs.next()).thenReturn(tableExists, false);
                when(meta.getTables(any(), any(), anyString(), any())).thenReturn(rs);
                when(conn.getMetaData()).thenReturn(meta);
                return action.doInConnection(conn);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public synchronized int update(String sql) {
            return update(sql, new Object[0]);
        }

        private final java.util.Map<Object, Object> buildingTokens = new java.util.HashMap<>();

        @Override
        public synchronized int update(String sql, Object... args) {
            if (sql.contains("DELETE FROM vector_store")) {
                return 0;
            }
            if (sql.contains("enrichment_status = 'PROVENANCE_MISSING'")) {
                if (sql.contains("UPDATE repository_enrichment_state")) {
                    String sparseGen = (String) args[0];
                    String err = (String) args[1];
                    String repo = (String) args[2];
                    MutableRow row = table.get(repo);
                    if (row == null) {
                        return 0;
                    }
                    if (sql.contains("AND sparse_generation_id IS NOT DISTINCT FROM ?")) {
                        String curAttempt = row.attemptStatus != null ? row.attemptStatus : "IDLE";
                        if (!Objects.equals(args[3], row.sparseGenerationId)
                                || !Objects.equals(args[4], row.enrichmentStatus)
                                || !Objects.equals(args[5], row.callSitesGenerationId)
                                || !Objects.equals(args[6], row.graphGenerationId)
                                || !Objects.equals(args[7], curAttempt)) {
                            return 0;
                        }
                    }
                    row.sparseGenerationId = sparseGen;
                    row.sourceType = null;
                    row.sourceLocation = null;
                    row.gitBranch = null;
                    row.commitSha = null;
                    row.workspaceFingerprint = null;
                    row.enrichmentStatus = "PROVENANCE_MISSING";
                    row.callSitesGenerationId = null;
                    row.graphGenerationId = null;
                    row.lastError = err;
                    row.attemptStatus = "IDLE";
                    row.attemptError = null;
                    row.startedAt = null;
                    row.updatedAt = Instant.now();
                    return 1;
                }
                String repo = (String) args[0];
                if (sql.contains("ON CONFLICT (repository_id) DO NOTHING") && table.containsKey(repo)) {
                    return 0;
                }
                MutableRow row = new MutableRow();
                row.repositoryId = repo;
                row.sparseGenerationId = (String) args[1];
                row.enrichmentStatus = "PROVENANCE_MISSING";
                row.lastError = (String) args[2];
                row.attemptStatus = "IDLE";
                row.attemptError = null;
                row.updatedAt = Instant.now();
                table.put(repo, row);
                return 1;
            }
            if (sql.contains("UPDATE repository_enrichment_state")
                    && sql.contains("enrichment_status = 'ABSENT'")
                    && sql.contains("AND sparse_generation_id IS NOT DISTINCT FROM ?")) {
                String repo = (String) args[6];
                MutableRow row = table.get(repo);
                if (row == null) {
                    return 0;
                }
                String curAttempt = row.attemptStatus != null ? row.attemptStatus : "IDLE";
                if (!Objects.equals(args[7], row.sparseGenerationId)
                        || !Objects.equals(args[8], row.enrichmentStatus)
                        || !Objects.equals(args[9], row.callSitesGenerationId)
                        || !Objects.equals(args[10], row.graphGenerationId)
                        || !Objects.equals(args[11], curAttempt)) {
                    return 0;
                }
                row.sparseGenerationId = (String) args[0];
                row.sourceType = (String) args[1];
                row.sourceLocation = (String) args[2];
                row.gitBranch = (String) args[3];
                row.commitSha = (String) args[4];
                row.workspaceFingerprint = (String) args[5];
                row.enrichmentStatus = "ABSENT";
                row.callSitesGenerationId = null;
                row.graphGenerationId = null;
                row.lastError = null;
                row.attemptStatus = "IDLE";
                row.attemptError = null;
                row.startedAt = null;
                row.updatedAt = Instant.now();
                return 1;
            }
            if (sql.contains("INSERT INTO repository_enrichment_state")) {
                String repo = (String) args[0];
                if (sql.contains("ON CONFLICT (repository_id) DO NOTHING") && table.containsKey(repo)) {
                    return 0;
                }
                MutableRow row = new MutableRow();
                row.repositoryId = repo;
                row.sparseGenerationId = (String) args[1];
                row.sourceType = (String) args[2];
                row.sourceLocation = (String) args[3];
                row.gitBranch = (String) args[4];
                row.commitSha = (String) args[5];
                row.workspaceFingerprint = args.length > 6 ? (String) args[6] : null;
                row.enrichmentStatus = "ABSENT";
                row.callSitesGenerationId = null;
                row.graphGenerationId = null;
                row.lastError = null;
                row.attemptStatus = "IDLE";
                row.attemptError = null;
                row.startedAt = null;
                row.updatedAt = Instant.now();
                table.put(repo, row);
                return 1;
            }
            if (sql.contains("building_attempt_token = ?,")) {
                String repo = (String) args[1];
                String expected = (String) args[2];
                MutableRow row = table.get(repo);
                String curAttempt = row != null && row.attemptStatus != null ? row.attemptStatus : "IDLE";
                if (row != null && expected.equals(row.sparseGenerationId)
                        && !"BUILDING".equals(row.enrichmentStatus)
                        && !"BUILDING".equals(curAttempt)) {
                    boolean alreadyPublished = "READY".equals(row.enrichmentStatus) || "DEGRADED".equals(row.enrichmentStatus);
                    if (!alreadyPublished) {
                        row.enrichmentStatus = "BUILDING";
                        row.lastError = null;
                    }
                    row.attemptStatus = "BUILDING";
                    row.attemptError = null;
                    row.startedAt = Instant.now();
                    row.updatedAt = Instant.now();
                    buildingTokens.put(args[1], args[0]);
                    return 1;
                }
                return 0;
            }
            if (sql.contains("SET enrichment_status = ?")) {
                String finalStatus = (String) args[0];
                String csGen = (String) args[1];
                String gGen = (String) args[2];
                String note = (String) args[3];
                String attemptErr = (String) args[4];
                String repo = (String) args[5];
                String expected = (String) args[6];
                MutableRow row = table.get(repo);
                if (row != null && expected.equals(row.sparseGenerationId)) {
                    row.enrichmentStatus = finalStatus;
                    row.callSitesGenerationId = csGen;
                    row.graphGenerationId = gGen;
                    row.lastError = note;
                    row.attemptStatus = "SUCCEEDED";
                    row.attemptError = attemptErr;
                    row.updatedAt = Instant.now();
                    return 1;
                }
                return 0;
            }
            if (sql.contains("AND started_at IS NOT DISTINCT FROM ?") && sql.contains("attempt_status = 'FAILED'")) {
                String repo = (String) args[2];
                MutableRow row = table.get(repo);
                if (row == null) {
                    return 0;
                }
                String curAttempt = row.attemptStatus != null ? row.attemptStatus : "IDLE";
                Timestamp curStarted = row.startedAt != null ? Timestamp.from(row.startedAt) : null;
                if ((!"BUILDING".equals(row.enrichmentStatus) && !"BUILDING".equals(curAttempt))
                        || !Objects.equals(args[3], row.sparseGenerationId)
                        || !Objects.equals(args[4], row.enrichmentStatus)
                        || !Objects.equals(args[5], curAttempt)
                        || !Objects.equals(args[6], curStarted)) {
                    return 0;
                }
                boolean alreadyPublished = "READY".equals(row.enrichmentStatus) || "DEGRADED".equals(row.enrichmentStatus);
                if (!alreadyPublished) {
                    row.enrichmentStatus = "FAILED";
                    row.lastError = (String) args[0];
                }
                row.attemptStatus = "FAILED";
                row.attemptError = (String) args[1];
                row.updatedAt = Instant.now();
                return 1;
            }
            if (sql.contains("attempt_status = 'FAILED'") && sql.contains("WHERE repository_id = ?")) {
                String err = (String) args[0];
                String attemptErr = (String) args[1];
                String repo = (String) args[2];
                String expected = (String) args[3];
                MutableRow row = table.get(repo);
                if (row != null && expected.equals(row.sparseGenerationId)) {
                    String normSql = sql.replaceAll("\\s+", " ").trim().toLowerCase(java.util.Locale.ROOT);
                    String whereClause = normSql.substring(normSql.indexOf(" where "));
                    if (args.length == 5) {
                        assertTrue(whereClause.contains("attempt_status = 'building'")
                                        && whereClause.contains("building_attempt_token = ?"),
                                "Expected SQL WHERE clause to enforce attempt_status='BUILDING' and building_attempt_token=?, got: " + sql);
                        if (!("BUILDING".equals(row.attemptStatus))
                                || !args[4].equals(buildingTokens.get(args[2]))) {
                            return 0;
                        }
                    }
                    if (sql.contains("enrichment_status <> 'BUILDING'")
                            && (("BUILDING".equals(row.enrichmentStatus)) || ("BUILDING".equals(row.attemptStatus)))) {
                        return 0;
                    }
                    buildingTokens.remove(args[2]);
                    boolean alreadyPublished = "READY".equals(row.enrichmentStatus) || "DEGRADED".equals(row.enrichmentStatus);
                    if (!alreadyPublished) {
                        row.enrichmentStatus = "FAILED";
                        row.lastError = err;
                    }
                    row.attemptStatus = "FAILED";
                    row.attemptError = attemptErr;
                    row.updatedAt = Instant.now();
                    return 1;
                }
                return 0;
            }
            if (sql.contains("attempt_status = 'FAILED'") && sql.contains("OR attempt_status = 'BUILDING'")) {
                int count = 0;
                for (MutableRow row : table.values()) {
                    if ("BUILDING".equals(row.enrichmentStatus) || "BUILDING".equals(row.attemptStatus)) {
                        if ("BUILDING".equals(row.enrichmentStatus)) {
                            row.enrichmentStatus = "FAILED";
                            row.lastError = "Aborted due to server restart while enrichment was in progress";
                        }
                        row.attemptStatus = "FAILED";
                        row.attemptError = "Aborted due to server restart while enrichment was in progress";
                        row.updatedAt = Instant.now();
                        count++;
                    }
                }
                return count;
            }
            if (sql.contains("DELETE FROM repository_enrichment_state")) {
                deleteExecutions.incrementAndGet();
                String repo = (String) args[0];
                return table.remove(repo) != null ? 1 : 0;
            }
            return 0;
        }

        @Override
        public synchronized <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("FROM repository_enrichment_state") && args.length == 1) {
                MutableRow row = table.get(args[0]);
                if (row == null) {
                    return List.of();
                }
                try {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString("repository_id")).thenReturn(row.repositoryId);
                    when(rs.getString("sparse_generation_id")).thenReturn(row.sparseGenerationId);
                    when(rs.getString("source_type")).thenReturn(row.sourceType);
                    when(rs.getString("source_location")).thenReturn(row.sourceLocation);
                    when(rs.getString("git_branch")).thenReturn(row.gitBranch);
                    when(rs.getString("commit_sha")).thenReturn(row.commitSha);
                    when(rs.getString("workspace_fingerprint")).thenReturn(row.workspaceFingerprint);
                    when(rs.getString("enrichment_status")).thenReturn(row.enrichmentStatus);
                    when(rs.getString("call_sites_generation_id")).thenReturn(row.callSitesGenerationId);
                    when(rs.getString("graph_generation_id")).thenReturn(row.graphGenerationId);
                    when(rs.getString("last_error")).thenReturn(row.lastError);
                    when(rs.getString("attempt_status")).thenReturn(row.attemptStatus);
                    when(rs.getString("attempt_error")).thenReturn(row.attemptError);
                    when(rs.getTimestamp("started_at")).thenReturn(row.startedAt != null ? Timestamp.from(row.startedAt) : null);
                    when(rs.getTimestamp("updated_at")).thenReturn(row.updatedAt != null ? Timestamp.from(row.updatedAt) : null);
                    return List.of(rowMapper.mapRow(rs, 0));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            return List.of();
        }

        private static final class MutableRow {
            String repositoryId;
            String sparseGenerationId;
            String sourceType;
            String sourceLocation;
            String gitBranch;
            String commitSha;
            String workspaceFingerprint;
            String enrichmentStatus;
            String callSitesGenerationId;
            String graphGenerationId;
            String lastError;
            String attemptStatus;
            String attemptError;
            Instant startedAt;
            Instant updatedAt;
        }
    }
}
