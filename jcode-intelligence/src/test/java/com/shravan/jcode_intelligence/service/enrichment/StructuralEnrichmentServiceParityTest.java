package com.shravan.jcode_intelligence.service.enrichment;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.controller.EnrichmentController;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import com.shravan.jcode_intelligence.exception.EnrichmentParityException;
import com.shravan.jcode_intelligence.exception.GlobalExceptionHandler;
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
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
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
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StructuralEnrichmentServiceParityTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("LOCAL workspace drift (modified or added .java) and mid-run TOCTOU edit reject with SOURCE_DRIFT_DETECTED (409) and publish nothing")
    void testLocalWorkspaceDriftAndMidRunToctouRejectedBeforePublish() throws Exception {
        Path project = tempDir.resolve("local-drift-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path orderSvc = pkg.resolve("OrderService.java");
        String originalSource = """
                package com.acme;
                public class OrderService {
                    public void place() { notifyUser(); }
                    private void notifyUser() {}
                }
                """;
        Files.writeString(orderSvc, originalSource, StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-local-drift").toString());
        rc.setSparseEnabled(true);
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("cs-local-drift"), luceneStore));
        ParityJdbc jdbc = new ParityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStoreSpy = spy(new CodeGraphStore(jdbc, noopTx()));
        graphStoreSpy.shutdownSnapshotWarmer();
        CodeGraphService graphServiceSpy = spy(new CodeGraphService(new CodeGraphExtractor(), graphStoreSpy, luceneStore));
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        IndexingServiceImpl indexer = buildIndexer(jdbc, luceneStore, stateStore);
        String repoId = "repo-local-drift";

        try {
            assertTrue(indexer.indexProject(project.toString(), repoId) > 0);
            RepositoryEnrichmentState s1 = stateStore.findByRepositoryId(repoId).orElseThrow();
            assertNotNull(s1.workspaceFingerprint());
            assertTrue(s1.workspaceFingerprint().startsWith("sha256:"));

            StructuralEnrichmentService service = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), csStoreSpy, new CodeGraphExtractor(), graphServiceSpy,
                    new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());

            MockMvc mvc = MockMvcBuilders
                    .standaloneSetup(new EnrichmentController(service))
                    .setControllerAdvice(new GlobalExceptionHandler())
                    .build();

            // 1. Modify a .java file on disk -> SOURCE_DRIFT_DETECTED (409 Conflict), nothing published, not READY
            Files.writeString(orderSvc, originalSource.replace("notifyUser()", "auditOrder()"), StandardCharsets.UTF_8);
            EnrichmentParityException modEx = assertThrows(EnrichmentParityException.class,
                    () -> service.enrich(repoId));
            assertEquals(EnrichmentParityException.ErrorCode.SOURCE_DRIFT_DETECTED, modEx.getErrorCode());
            mvc.perform(post("/api/v1/repositories/" + repoId + "/enrich")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.status").value(409))
                    .andExpect(jsonPath("$.errorCode").value("SOURCE_DRIFT_DETECTED"))
                    .andExpect(jsonPath("$.message", containsString("Re-run 'index'")));
            assertNotEquals(EnrichmentStatus.READY, stateStore.findByRepositoryId(repoId).orElseThrow().enrichmentStatus());
            assertFalse(csStoreSpy.hasIndex(repoId));
            verify(csStoreSpy, never()).publishGeneration(any());
            verify(graphServiceSpy, never()).completeStage2Publication(any());

            // Restore and instead add a new .java file -> SOURCE_DRIFT_DETECTED
            Files.writeString(orderSvc, originalSource, StandardCharsets.UTF_8);
            Path extraFile = pkg.resolve("ExtraHelper.java");
            Files.writeString(extraFile, "package com.acme; public class ExtraHelper {}\n", StandardCharsets.UTF_8);
            EnrichmentParityException addEx = assertThrows(EnrichmentParityException.class,
                    () -> service.enrich(repoId));
            assertEquals(EnrichmentParityException.ErrorCode.SOURCE_DRIFT_DETECTED, addEx.getErrorCode());
            assertNotEquals(EnrichmentStatus.READY, stateStore.findByRepositoryId(repoId).orElseThrow().enrichmentStatus());
            verify(csStoreSpy, never()).publishGeneration(any());
            verify(graphServiceSpy, never()).completeStage2Publication(any());

            // Remove ExtraHelper.java -> matches Stage 1 again, now test mid-enrichment TOCTOU mutation right before worker read
            Files.delete(extraFile);
            AtomicBoolean mutateOnWorkerParse = new AtomicBoolean(true);
            StructuralEnrichmentService toctouService = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), csStoreSpy, new CodeGraphExtractor(), graphServiceSpy,
                    new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig()) {
                @Override
                ParseResult<CompilationUnit> parseWorkerFile(
                        JavaParser javaParser,
                        Path workspaceRoot,
                        Path file,
                        Map<String, WorkspaceFingerprint.FileEntry> observedDigests) throws IOException {
                    if (mutateOnWorkerParse.compareAndSet(true, false)) {
                        Files.writeString(file, originalSource + "\n// mutated mid-run\n", StandardCharsets.UTF_8);
                    }
                    return super.parseWorkerFile(javaParser, workspaceRoot, file, observedDigests);
                }
            };
            EnrichmentParityException toctouEx = assertThrows(EnrichmentParityException.class,
                    () -> toctouService.enrich(repoId));
            assertEquals(EnrichmentParityException.ErrorCode.SOURCE_DRIFT_DETECTED, toctouEx.getErrorCode());
            assertFalse(csStoreSpy.hasIndex(repoId), "Pre-publish TOCTOU check must abort before CallSite publish");
            verify(csStoreSpy, never()).publishGeneration(any());
            verify(graphStoreSpy, never()).publishGeneration(any());
            assertEquals(EnrichmentStatus.FAILED, stateStore.findByRepositoryId(repoId).orElseThrow().enrichmentStatus());
            assertTrue(jdbc.getActiveGraphGens(repoId).isEmpty(), "No active graph generation may be published after TOCTOU abort");
        } finally {
            csStoreSpy.close();
            luceneStore.close();
            graphStoreSpy.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("GIT origin --path override rejects mismatched commit B or edited tree of commit A with WORKSPACE_MISMATCH (409), and allows exact matching tree of commit A")
    void testGitOriginPathOverrideParityEnforcement() throws Exception {
        Path remoteDir = tempDir.resolve("git-remote-parity");
        Path pkg = remoteDir.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path svcFile = pkg.resolve("PaymentSvc.java");
        String commitASource = """
                package com.acme;
                public class PaymentSvc {
                    public void pay() { settle(); }
                    private void settle() {}
                }
                """;
        Files.writeString(svcFile, commitASource, StandardCharsets.UTF_8);

        String commitA;
        String commitB;
        try (Git git = Git.init().setDirectory(remoteDir.toFile()).setInitialBranch("main").call()) {
            git.add().addFilepattern(".").call();
            commitA = git.commit().setMessage("commit A").setAuthor("Tester", "t@example.com").call().getId().getName();
            Files.writeString(svcFile, commitASource.replace("settle()", "charge()"), StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            commitB = git.commit().setMessage("commit B").setAuthor("Tester", "t@example.com").call().getId().getName();
        }
        assertNotEquals(commitA, commitB);

        // Local checkout at commit B
        Path checkoutB = tempDir.resolve("checkout-b");
        try (Git g = Git.cloneRepository().setURI(remoteDir.toUri().toString()).setDirectory(checkoutB.toFile()).setBranch("main").call()) {
            // at commit B (HEAD)
        }

        // Exact matching local tree of commit A (even without .git) + edited copy of commit A
        Path exactTreeA = tempDir.resolve("mirror-tree-a");
        Files.createDirectories(exactTreeA.resolve("src/main/java/com/acme"));
        Files.writeString(exactTreeA.resolve("src/main/java/com/acme/PaymentSvc.java"), commitASource, StandardCharsets.UTF_8);

        Path editedTreeA = tempDir.resolve("edited-tree-a");
        Files.createDirectories(editedTreeA.resolve("src/main/java/com/acme"));
        Files.writeString(editedTreeA.resolve("src/main/java/com/acme/PaymentSvc.java"),
                commitASource + "\n// local unindexed edit\n", StandardCharsets.UTF_8);

        // Checkout remote at commit A temporarily so Stage 1 indexes commit A
        try (Git git = Git.open(remoteDir.toFile())) {
            git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef(commitA).call();
        }

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-git-override").toString());
        rc.setSparseEnabled(true);
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("cs-git-override"), luceneStore));
        ParityJdbc jdbc = new ParityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStoreSpy = spy(new CodeGraphStore(jdbc, noopTx()));
        graphStoreSpy.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStoreSpy, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        IndexingServiceImpl indexer = buildIndexer(jdbc, luceneStore, stateStore);
        String repoId = "git-override-repo";

        try {
            assertTrue(indexer.indexGitRepository(remoteDir.toUri().toString(), repoId, "main") > 0);
            String sparseGen = luceneStore.getCurrentGeneration(repoId).orElseThrow();
            assertEquals(commitA, stateStore.findByRepositoryId(repoId).orElseThrow().commitSha());

            StructuralEnrichmentService service = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), csStoreSpy, new CodeGraphExtractor(), graphService,
                    new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());

            MockMvc mvc = MockMvcBuilders
                    .standaloneSetup(new EnrichmentController(service))
                    .setControllerAdvice(new GlobalExceptionHandler())
                    .build();

            // 1. --path at commit B -> WORKSPACE_MISMATCH (409), zero publication
            EnrichmentParityException exB = assertThrows(EnrichmentParityException.class,
                    () -> service.enrichWithWorkspace(repoId, checkoutB));
            assertEquals(EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH, exB.getErrorCode());
            mvc.perform(post("/api/v1/repositories/" + repoId + "/enrich")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"projectPath\":\"" + checkoutB.toString().replace("\\", "\\\\") + "\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("WORKSPACE_MISMATCH"));
            verify(csStoreSpy, never()).publishGeneration(any());

            // 2. --path pointing to copy of commit A with 1 edited .java file (no .git) -> WORKSPACE_MISMATCH
            EnrichmentParityException exEdited = assertThrows(EnrichmentParityException.class,
                    () -> service.enrichWithWorkspace(repoId, editedTreeA));
            assertEquals(EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH, exEdited.getErrorCode());
            verify(csStoreSpy, never()).publishGeneration(any());

            // 3. --path pointing to exact matching tree of commit A -> READY + coherent generation linkage
            EnrichResponse ready = service.enrichWithWorkspace(repoId, exactTreeA);
            assertEquals("READY", ready.getStatus());
            assertEquals(sparseGen, ready.getSparseGenerationId());
            assertTrue(ready.getCallSiteCount() >= 1);
            assertTrue(ready.getGraphEdgeCount() >= 1);
            assertTrue(graphStoreSpy.assessCoherence(repoId, sparseGen).usable());
        } finally {
            csStoreSpy.close();
            luceneStore.close();
            graphStoreSpy.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Legacy vector_store-only adoption rejects unrelated --path with WORKSPACE_MISMATCH and succeeds on matching source tree")
    void testLegacyAdoptionRejectsUnrelatedDirectoryAndAcceptsMatchingTree() throws Exception {
        Path matchingProject = tempDir.resolve("legacy-jp-real");
        Path pkg = matchingProject.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("ParserNode.java"),
                "package com.acme; public class ParserNode { public void accept() { visit(); } private void visit() {} }",
                StandardCharsets.UTF_8);

        Path unrelatedProject = tempDir.resolve("unrelated-dir");
        Path otherPkg = unrelatedProject.resolve("src/main/java/com/other");
        Files.createDirectories(otherPkg);
        Files.writeString(otherPkg.resolve("CompletelyDifferent.java"),
                "package com.other; public class CompletelyDifferent {}", StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-legacy-parity").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("cs-legacy-parity"), luceneStore);
        ParityJdbc jdbc = new ParityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "legacy-jp-parity";
        seedLegacyVectorChunks(repoId, matchingProject, "legacy-gen-9", jdbc);

        StructuralEnrichmentService service = new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                new CallSiteExtractor(), csStore, new CodeGraphExtractor(), graphService,
                new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());

        try {
            // Unrelated directory -> WORKSPACE_MISMATCH (409) and DB row NOT polluted
            EnrichmentParityException ex = assertThrows(EnrichmentParityException.class,
                    () -> service.enrich(repoId, unrelatedProject));
            assertEquals(EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH, ex.getErrorCode());
            assertTrue(stateStore.findByRepositoryId(repoId).isEmpty(),
                    "Failed unrelated --path must not persist wrong provenance into repository_enrichment_state");

            // Retry with matching directory -> adopts cleanly and reaches READY
            EnrichResponse ok = service.enrich(repoId, matchingProject);
            assertEquals("READY", ok.getStatus());
            assertEquals("legacy-gen-9", ok.getSparseGenerationId());
            assertTrue(ok.getCallSiteCount() >= 1);
            assertTrue(ok.getGraphEdgeCount() >= 1);
        } finally {
            csStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Finding 5: Managed LOCAL generation missing workspaceFingerprint keeps Stage 1 searchable while refusing Stage 2 enrichment")
    void testManagedLocalWithoutFingerprintRefusesEnrichmentWhileKeepingStage1Searchable() throws Exception {
        Path project = tempDir.resolve("managed-no-fp-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("CoreService.java"),
                "package com.acme; public class CoreService { public void run() {} }", StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-no-fp").toString());
        rc.setSparseEnabled(true);
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStore = new CallSiteIndexStore(tempDir.resolve("cs-no-fp"), luceneStore);
        ParityJdbc jdbc = new ParityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        graphStore.shutdownSnapshotWarmer();
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore, luceneStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        String repoId = "repo-managed-no-fp";
        try {
            LuceneGenerationStore.StagingSession stage = luceneStore.stageGeneration(repoId);
            String gen = stage.getGenerationName();
            stage.writeDocuments(List.of(new Document("doc-core", "public class CoreService { public void run() {} }", Map.of(
                    "repositoryId", repoId, "generationId", gen,
                    "filePath", "src/main/java/com/acme/CoreService.java",
                    "className", "CoreService", "elementName", "run", "type", "METHOD",
                    "chunkId", "com.acme.CoreService::METHOD::run()"))));
            Stage1Provenance noFpManifest = new Stage1Provenance(
                    gen, EnrichmentSourceType.LOCAL, project.toAbsolutePath().normalize().toString(),
                    null, null, null, 1, Instant.now());
            luceneStore.publishGeneration(stage, noFpManifest);
            stateStore.recordStage1Published(repoId, noFpManifest);

            // Stage 1 remains published & searchable
            assertEquals(Optional.of(gen), luceneStore.getCurrentGeneration(repoId));
            assertFalse(luceneStore.search(repoId, "CoreService", 5).isEmpty(),
                    "Stage 1 must remain searchable when workspaceFingerprint is missing");

            StructuralEnrichmentService service = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), csStore, new CodeGraphExtractor(), graphService,
                    new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig());

            EnrichmentParityException ex = assertThrows(EnrichmentParityException.class,
                    () -> service.enrich(repoId));
            assertEquals(EnrichmentParityException.ErrorCode.WORKSPACE_MISMATCH, ex.getErrorCode());
            assertTrue(ex.getMessage().contains("missing a verified workspace fingerprint"));
            assertFalse(csStore.hasIndex(repoId));
        } finally {
            csStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    @Test
    @DisplayName("Finding 7: Transient mutation read by JavaParserTypeSolver during call.resolve() and restored before worker parse aborts Stage 2 before publication")
    void testSolverTargetTransientMutationAbortsBeforePublication() throws Exception {
        Path project = tempDir.resolve("solver-toctou-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path alphaCaller = pkg.resolve("AlphaCaller.java");
        Path betaTarget = pkg.resolve("BetaTarget.java");
        String callerSrc = """
                package com.acme;
                public class AlphaCaller {
                    public void invoke() { new BetaTarget().ping(); }
                }
                """;
        String targetOrig = """
                package com.acme;
                public class BetaTarget {
                    public void ping() {}
                }
                """;
        String targetMutated = """
                package com.acme;
                public class BetaTarget {
                    public void ping() { /* transient mutation seen only by solver */ }
                }
                """;
        Files.writeString(alphaCaller, callerSrc, StandardCharsets.UTF_8);
        Files.writeString(betaTarget, targetOrig, StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-solver-toctou").toString());
        rc.setSparseEnabled(true);
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore csStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("cs-solver-toctou"), luceneStore));
        ParityJdbc jdbc = new ParityJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStoreSpy = spy(new CodeGraphStore(jdbc, noopTx()));
        graphStoreSpy.shutdownSnapshotWarmer();
        CodeGraphService graphServiceSpy = spy(new CodeGraphService(new CodeGraphExtractor(), graphStoreSpy, luceneStore));
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);

        IndexingServiceImpl indexer = buildIndexer(jdbc, luceneStore, stateStore);
        String repoId = "repo-solver-toctou";

        try {
            assertTrue(indexer.indexProject(project.toString(), repoId) > 0);

            AtomicBoolean mutatedForSolver = new AtomicBoolean(false);
            StructuralEnrichmentService service = new StructuralEnrichmentService(
                    new RepositoryConcurrencyManager(), stateStore, luceneStore, hydrator,
                    new CallSiteExtractor(), csStoreSpy, new CodeGraphExtractor(), graphServiceSpy,
                    new GitServiceImpl(), new JavaSourceDiscovery(), jdbc, new EmbeddingQueueConfig()) {
                @Override
                ParseResult<CompilationUnit> parseWorkerFile(
                        JavaParser javaParser,
                        Path workspaceRoot,
                        Path file,
                        Map<String, WorkspaceFingerprint.FileEntry> observedDigests) throws IOException {
                    String name = file.getFileName().toString();
                    if ("BetaTarget.java".equals(name) && mutatedForSolver.get()) {
                        // Restore BetaTarget.java before worker parse so observedDigests matches Stage 1
                        Files.writeString(betaTarget, targetOrig, StandardCharsets.UTF_8);
                    }
                    ParseResult<CompilationUnit> res = super.parseWorkerFile(javaParser, workspaceRoot, file, observedDigests);
                    if ("AlphaCaller.java".equals(name) && mutatedForSolver.compareAndSet(false, true)) {
                        // Mutate BetaTarget.java before AlphaCaller calls call.resolve()
                        Files.writeString(betaTarget, targetMutated, StandardCharsets.UTF_8);
                    }
                    return res;
                }
            };

            EnrichmentParityException ex = assertThrows(EnrichmentParityException.class,
                    () -> service.enrich(repoId));
            assertEquals(EnrichmentParityException.ErrorCode.SOURCE_DRIFT_DETECTED, ex.getErrorCode());
            assertTrue(mutatedForSolver.get());
            assertFalse(csStoreSpy.hasIndex(repoId));
            verify(csStoreSpy, never()).publishGeneration(any());
            verify(graphServiceSpy, never()).completeStage2Publication(any());
            assertTrue(jdbc.getActiveGraphGens(repoId).isEmpty());
        } finally {
            csStoreSpy.close();
            luceneStore.close();
            graphStoreSpy.shutdownSnapshotWarmer();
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

    private static void seedLegacyVectorChunks(String repoId, Path projectRoot, String generationId, ParityJdbc jdbc)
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
            jdbc.vectorRows.add(new ParityJdbc.VectorRow(repoId, doc.getId(), generationId, gson.toJson(meta)));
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
    private static final class ParityJdbc extends JdbcTemplate {
        private final AtomicLong seqGen = new AtomicLong(0L);
        private final Map<String, RepositoryEnrichmentState> states = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GenRow>> graphGens = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphNodeRecord>> graphNodes = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphEdgeRecord>> graphEdges = new ConcurrentHashMap<>();
        final List<VectorRow> vectorRows = Collections.synchronizedList(new ArrayList<>());

        List<GenRow> getActiveGraphGens(String repoId) {
            return graphGens.getOrDefault(repoId, Map.of()).values().stream().filter(g -> g.active).toList();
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
                return 0;
            }
            if (sql.contains("enrichment_status = 'PROVENANCE_MISSING'")) {
                if (sql.contains("UPDATE repository_enrichment_state")) {
                    String repo = (String) args[2];
                    RepositoryEnrichmentState cur = states.get(repo);
                    if (cur == null) {
                        return 0;
                    }
                    states.put(repo, new RepositoryEnrichmentState(
                            repo, (String) args[0], null, null, null, null, null,
                            EnrichmentStatus.PROVENANCE_MISSING, null, null, (String) args[1], null, Instant.now()));
                    return 1;
                }
                String repo = (String) args[0];
                states.put(repo, new RepositoryEnrichmentState(
                        repo, (String) args[1], null, null, null, null, null,
                        EnrichmentStatus.PROVENANCE_MISSING, null, null, (String) args[2], null, Instant.now()));
                return 1;
            }
            if (sql.contains("INSERT INTO repository_enrichment_state")) {
                String repo = (String) args[0];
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
            if (sql.contains("DELETE FROM code_graph_generations") && args.length >= 2) {
                Map<String, GenRow> byRepo = graphGens.get(args[0]);
                if (byRepo != null) {
                    GenRow g = byRepo.get(args[1]);
                    if (g != null && "STAGING".equals(g.status) && !g.active) {
                        byRepo.remove(args[1]);
                        graphNodes.remove(args[0] + "|" + args[1]);
                        graphEdges.remove(args[0] + "|" + args[1]);
                        return 1;
                    }
                }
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
                if (args.length >= 2) {
                    String gen = String.valueOf(args[1]);
                    boolean allowNull = sql.contains("IS NULL");
                    int cnt = (int) vectorRows.stream()
                            .filter(r -> repo.equals(r.repoId))
                            .filter(r -> gen.equals(r.generationId) || (allowNull && r.generationId == null))
                            .count();
                    return requiredType.cast(cnt);
                }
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
