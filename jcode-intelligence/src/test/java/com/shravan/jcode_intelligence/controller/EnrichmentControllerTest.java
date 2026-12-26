package com.shravan.jcode_intelligence.controller;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.exception.GlobalExceptionHandler;
import com.shravan.jcode_intelligence.exception.IndexingConflictException;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.graph.CodeGraphStore;
import com.shravan.jcode_intelligence.graph.GraphEdgeRecord;
import com.shravan.jcode_intelligence.graph.GraphNodeRecord;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentAttemptStatus;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.IndexingService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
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
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EnrichmentControllerTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("POST /api/v1/repositories/{id}/enrich handles LOCAL, GIT commit_sha check & drift, missing source, 404 unindexed, 409 lock conflict")
    void testEnrichEndpointHttpMappingsAndSourceResolution() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse").toString());
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(rc, mapper, new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStore = new CallSiteIndexStore(tempDir.resolve("callsites"), luceneStore);

        ControllerJdbc jdbc = new ControllerJdbc();
        RepositoryEnrichmentStateStore stateStore = new RepositoryEnrichmentStateStore(jdbc, noopTx());
        CodeGraphStore graphStore = new CodeGraphStore(jdbc, noopTx());
        CodeGraphService graphService = new CodeGraphService(new CodeGraphExtractor(), graphStore);
        Stage1ChunkHydrator hydrator = new Stage1ChunkHydrator(luceneStore, jdbc, new EmbeddingQueueConfig(), mapper, rc);
        RepositoryConcurrencyManager concurrencyManager = new RepositoryConcurrencyManager();

        StructuralEnrichmentService enrichService = new StructuralEnrichmentService(
                concurrencyManager,
                stateStore,
                luceneStore,
                hydrator,
                new CallSiteExtractor(),
                callSiteStore,
                new CodeGraphExtractor(),
                graphService,
                new GitServiceImpl(),
                new JavaSourceDiscovery());

        IndexingService indexingServiceMock = mock(IndexingService.class);
        when(indexingServiceMock.indexGitRepository(
                "https://github.com/org/repo.git", "repo-opt-git", "main", true))
                .thenReturn(new IndexingService.IndexExecutionResult(25, "READY", "ok"));
        when(indexingServiceMock.indexProject("/tmp/local-opt", "repo-opt-local", true))
                .thenReturn(new IndexingService.IndexExecutionResult(14, "FAILED", "Stage 2 error"));

        MockMvc mvc = MockMvcBuilders
                .standaloneSetup(new EnrichmentController(enrichService), new IndexController(indexingServiceMock))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        try {
            // 1. Unindexed repo -> 404 Not Found
            mvc.perform(post("/api/v1/repositories/missing-repo/enrich"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.status").value(404));

            // 2. LOCAL repo -> 200 OK
            Path localProj = tempDir.resolve("local-proj");
            Files.createDirectories(localProj.resolve("src/main/java/com/acme"));
            Files.writeString(localProj.resolve("src/main/java/com/acme/Foo.java"),
                    "package com.acme; public class Foo { public void a() { b(); } private void b() {} }",
                    StandardCharsets.UTF_8);
            String localGen = publishSparse(
                    "repo-local-ok", localProj, EnrichmentSourceType.LOCAL, localProj.toString(), null, null,
                    luceneStore, stateStore);

            mvc.perform(post("/api/v1/repositories/repo-local-ok/enrich"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.repositoryId").value("repo-local-ok"))
                    .andExpect(jsonPath("$.status").value("READY"))
                    .andExpect(jsonPath("$.sparseGenerationId").value(localGen))
                    .andExpect(jsonPath("$.graphNodeCount").isNumber())
                    .andExpect(jsonPath("$.graphEdgeCount").isNumber());

            // 3. Deleted local source directory -> 422 Unprocessable Entity + FAILED
            Path goneProj = tempDir.resolve("deleted-proj");
            Files.createDirectories(goneProj.resolve("src/main/java/com/acme"));
            Files.writeString(goneProj.resolve("src/main/java/com/acme/Gone.java"),
                    "package com.acme; public class Gone {}", StandardCharsets.UTF_8);
            String goneGen = publishSparse(
                    "repo-local-gone", goneProj, EnrichmentSourceType.LOCAL, goneProj.toString(), null, null,
                    luceneStore, stateStore);
            org.springframework.util.FileSystemUtils.deleteRecursively(goneProj);

            mvc.perform(post("/api/v1/repositories/repo-local-gone/enrich"))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.status").value(422));
            assertEquals(EnrichmentStatus.FAILED, stateStore.getEffectiveStatus("repo-local-gone", goneGen));

            // 4. GIT repo -> clones at recorded commit_sha -> 200 OK
            Path remoteGit = tempDir.resolve("remote-git");
            Files.createDirectories(remoteGit.resolve("src/main/java/com/acme"));
            Files.writeString(remoteGit.resolve("src/main/java/com/acme/GitSvc.java"),
                    "package com.acme; public class GitSvc { public void m1() { m2(); } private void m2() {} }",
                    StandardCharsets.UTF_8);
            String sha1;
            String branchName;
            try (Git git = Git.init().setDirectory(remoteGit.toFile()).call()) {
                git.add().addFilepattern(".").call();
                var commit1 = git.commit().setMessage("v1").setAuthor("t", "t@e.com").setCommitter("t", "t@e.com").call();
                sha1 = commit1.getId().getName();
                branchName = git.getRepository().getBranch();
            }
            String gitGen = publishSparse(
                    "repo-git-ok", remoteGit, EnrichmentSourceType.GIT, remoteGit.toUri().toString(), branchName, sha1,
                    luceneStore, stateStore);

            mvc.perform(post("/api/v1/repositories/repo-git-ok/enrich"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("READY"))
                    .andExpect(jsonPath("$.sparseGenerationId").value(gitGen));

            // A newer remote tip leaves the original Stage 1 snapshot usable.
            Files.writeString(remoteGit.resolve("src/main/java/com/acme/GitSvc.java"),
                    "package com.acme; public class GitSvc { public void m1() { m3(); } private void m3() {} }",
                    StandardCharsets.UTF_8);
            try (Git git = Git.open(remoteGit.toFile())) {
                git.add().addFilepattern(".").call();
                git.commit().setMessage("v2").setAuthor("t", "t@e.com").setCommitter("t", "t@e.com").call();
            }

            mvc.perform(post("/api/v1/repositories/repo-git-ok/enrich"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("READY"))
                    .andExpect(jsonPath("$.sparseGenerationId").value(gitGen));
            var publishedGit = stateStore.findByRepositoryId("repo-git-ok").orElseThrow();

            // An unavailable origin still returns 422 and preserves the published generations.
            Files.move(remoteGit, tempDir.resolve("offline-origin"));
            mvc.perform(post("/api/v1/repositories/repo-git-ok/enrich"))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message", containsString("Failed to clone Git source")));
            var preservedGit = stateStore.findByRepositoryId("repo-git-ok").orElseThrow();
            assertEquals(EnrichmentStatus.READY, preservedGit.enrichmentStatus());
            assertEquals(publishedGit.callSitesGenerationId(), preservedGit.callSitesGenerationId());
            assertEquals(publishedGit.graphGenerationId(), preservedGit.graphGenerationId());
            assertEquals(EnrichmentAttemptStatus.FAILED, preservedGit.attemptStatus());
            assertTrue(preservedGit.attemptError().contains("Failed to clone Git source"));

            // 6. Active lock conflict -> 409 Conflict
            concurrencyManager.acquireOrThrow("repo-local-ok");
            try {
                mvc.perform(post("/api/v1/repositories/repo-local-ok/enrich")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"projectPath\":\"" + localProj.toString().replace("\\", "\\\\") + "\"}"))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.status").value(409));
            } finally {
                concurrencyManager.release("repo-local-ok");
            }

            // 7. POST /api/v1/index/git & /local with includeGraph=true forward flag and surface enrichment fields
            mvc.perform(post("/api/v1/index/git")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"gitUrl\":\"https://github.com/org/repo.git\",\"repositoryId\":\"repo-opt-git\",\"branch\":\"main\",\"includeGraph\":true}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("SUCCESS"))
                    .andExpect(jsonPath("$.indexedChunksCount").value(25))
                    .andExpect(jsonPath("$.enrichmentStatus").value("READY"));

            mvc.perform(post("/api/v1/index/local")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"projectPath\":\"/tmp/local-opt\",\"repositoryId\":\"repo-opt-local\",\"includeGraph\":true}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("SUCCESS"))
                    .andExpect(jsonPath("$.indexedChunksCount").value(14))
                    .andExpect(jsonPath("$.enrichmentStatus").value("FAILED"))
                    .andExpect(jsonPath("$.enrichmentMessage").value("Stage 2 error"));

            verify(indexingServiceMock).indexGitRepository("https://github.com/org/repo.git", "repo-opt-git", "main", true);
            verify(indexingServiceMock).indexProject("/tmp/local-opt", "repo-opt-local", true);
        } finally {
            callSiteStore.close();
            luceneStore.close();
            graphStore.shutdownSnapshotWarmer();
        }
    }

    private static String publishSparse(String repoId,
                                        Path srcDir,
                                        EnrichmentSourceType srcType,
                                        String srcLocation,
                                        String gitBranch,
                                        String commitSha,
                                        LuceneGenerationStore luceneStore,
                                        RepositoryEnrichmentStateStore stateStore) throws IOException {
        MetadataExtractor me = new MetadataExtractor();
        ChunkingConfig cc = new ChunkingConfig();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        List<CodeChunk> chunks = new ArrayList<>(jpp.parse(srcDir));
        chunks.addAll(new PackageSummaryGenerator().generatePackageSummaries(chunks));
        chunks.forEach(c -> c.setRepositoryId(repoId));
        List<Document> docs = new DocumentConverter().convert(chunks);

        LuceneGenerationStore.StagingSession staging = luceneStore.stageGeneration(repoId, commitSha);
        String gen = staging.getGenerationName();
        List<Document> tagged = new ArrayList<>(docs.size());
        for (Document d : docs) {
            Map<String, Object> m = new LinkedHashMap<>(d.getMetadata());
            m.put(RetrievalConstants.METADATA_GENERATION_ID, gen);
            tagged.add(d.mutate().metadata(m).build());
        }
        staging.writeDocuments(tagged);
        String fp = com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint.compute(srcDir).fingerprint();
        staging.setProvenance(new com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance(
                gen, srcType, srcLocation, gitBranch, commitSha, fp, 1, Instant.now()));
        luceneStore.publishGeneration(staging);
        stateStore.recordStage1Published(repoId, gen, srcType, srcLocation, gitBranch, commitSha, fp);
        return gen;
    }

    private static PlatformTransactionManager noopTx() {
        return new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition def) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        };
    }

    @SuppressWarnings("unchecked")
    private static final class ControllerJdbc extends JdbcTemplate {
        private final AtomicLong seqGen = new AtomicLong(0L);
        private final Map<String, MutableStateRow> states = new ConcurrentHashMap<>();
        private final Map<String, Map<String, MutableGen>> graphGens = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphNodeRecord>> graphNodes = new ConcurrentHashMap<>();
        private final Map<String, Map<String, GraphEdgeRecord>> graphEdges = new ConcurrentHashMap<>();

        @Override public DataSource getDataSource() { return mock(DataSource.class); }
        @Override public void execute(String sql) {}
        @Override public synchronized int update(String sql) { return update(sql, new Object[0]); }

        private final java.util.Map<Object, Object> buildingTokens = new java.util.HashMap<>();

        @Override
        public synchronized int update(String sql, Object... args) {
            if (sql.contains("INSERT INTO repository_enrichment_state")) {
                MutableStateRow r = new MutableStateRow();
                r.repositoryId = (String) args[0];
                r.sparseGenerationId = (String) args[1];
                r.sourceType = (String) args[2];
                r.sourceLocation = (String) args[3];
                r.gitBranch = (String) args[4];
                r.commitSha = (String) args[5];
                r.workspaceFingerprint = args.length > 6 ? (String) args[6] : null;
                r.enrichmentStatus = "ABSENT";
                r.attemptStatus = "IDLE";
                r.attemptError = null;
                r.updatedAt = Instant.now();
                states.put(r.repositoryId, r);
                return 1;
            }
            if (sql.contains("building_attempt_token = ?,")) {
                MutableStateRow r = states.get(args[1]);
                String curAttempt = r != null && r.attemptStatus != null ? r.attemptStatus : "IDLE";
                if (r != null && args[2].equals(r.sparseGenerationId)
                        && !"BUILDING".equals(r.enrichmentStatus)
                        && !"BUILDING".equals(curAttempt)) {
                    boolean alreadyPublished = "READY".equals(r.enrichmentStatus) || "DEGRADED".equals(r.enrichmentStatus);
                    if (!alreadyPublished) {
                        r.enrichmentStatus = "BUILDING";
                        r.lastError = null;
                    }
                    r.attemptStatus = "BUILDING";
                    r.attemptError = null;
                    r.startedAt = Instant.now();
                    r.updatedAt = Instant.now();
                    buildingTokens.put(args[1], args[0]);
                    return 1;
                }
                return 0;
            }
            if (sql.contains("SET enrichment_status = ?")) {
                MutableStateRow r = states.get(args[5]);
                if (r != null && args[6].equals(r.sparseGenerationId)) {
                    r.enrichmentStatus = (String) args[0];
                    r.callSitesGenerationId = (String) args[1];
                    r.graphGenerationId = (String) args[2];
                    r.lastError = (String) args[3];
                    r.attemptStatus = "SUCCEEDED";
                    r.attemptError = (String) args[4];
                    r.updatedAt = Instant.now();
                    return 1;
                }
                return 0;
            }
            if (sql.contains("attempt_status = 'FAILED'") && sql.contains("WHERE repository_id = ?")) {
                MutableStateRow r = states.get(args[2]);
                if (r != null && args[3].equals(r.sparseGenerationId)) {
                    if (args.length == 5 && (!("BUILDING".equals(r.attemptStatus))
                            || !args[4].equals(buildingTokens.get(args[2])))) {
                        return 0;
                    }
                    if (sql.contains("enrichment_status <> 'BUILDING'")
                            && (("BUILDING".equals(r.enrichmentStatus)) || ("BUILDING".equals(r.attemptStatus)))) {
                        return 0;
                    }
                    buildingTokens.remove(args[2]);
                    boolean alreadyPublished = "READY".equals(r.enrichmentStatus) || "DEGRADED".equals(r.enrichmentStatus);
                    if (!alreadyPublished) {
                        r.enrichmentStatus = "FAILED";
                        r.lastError = (String) args[0];
                    }
                    r.attemptStatus = "FAILED";
                    r.attemptError = (String) args[1];
                    r.updatedAt = Instant.now();
                    return 1;
                }
                return 0;
            }
            if (sql.contains("INSERT INTO code_graph_generations")) {
                String repo = (String) args[0];
                String gen = (String) args[1];
                MutableGen row = new MutableGen(repo, gen, (String) args[2], (String) args[3], (String) args[4], seqGen.incrementAndGet());
                graphGens.computeIfAbsent(repo, k -> new LinkedHashMap<>()).put(gen, row);
                return 1;
            }
            if (sql.contains("SET status = 'SUPERSEDED'")) {
                String repo = (String) args[0];
                String cur = (String) args[1];
                for (MutableGen g : graphGens.getOrDefault(repo, Map.of()).values()) {
                    if (g.active && !cur.equals(g.gen)) {
                        g.active = false;
                        g.status = "SUPERSEDED";
                    }
                }
                return 1;
            }
            if (sql.contains("SET status = 'ACTIVE'")) {
                MutableGen g = graphGens.getOrDefault(args[2], Map.of()).get(args[3]);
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

        @Override public synchronized int[] batchUpdate(String sql, BatchPreparedStatementSetter pss) { return new int[]{pss.getBatchSize()}; }

        @Override
        public synchronized <T> int[][] batchUpdate(String sql, Collection<T> batchArgs, int batchSize, ParameterizedPreparedStatementSetter<T> pss) {
            for (T item : batchArgs) {
                if (item instanceof GraphNodeRecord n) {
                    graphNodes.computeIfAbsent(n.repositoryId() + "|" + n.generationId(), k -> new LinkedHashMap<>()).put(n.nodeId(), n);
                } else if (item instanceof GraphEdgeRecord e) {
                    graphEdges.computeIfAbsent(e.repositoryId() + "|" + e.generationId(), k -> new LinkedHashMap<>()).put(e.edgeId(), e);
                }
            }
            return new int[][]{{batchArgs.size()}};
        }

        @Override
        public synchronized <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            if (sql.contains("SELECT generation_seq FROM code_graph_generations")) {
                MutableGen g = graphGens.getOrDefault(args[0], Map.of()).get(args[1]);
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
            return null;
        }

        @Override
        public synchronized <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            if (sql.contains("FROM repository_enrichment_state") && args.length == 1) {
                MutableStateRow r = states.get(args[0]);
                if (r == null) return List.of();
                try {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString("repository_id")).thenReturn(r.repositoryId);
                    when(rs.getString("sparse_generation_id")).thenReturn(r.sparseGenerationId);
                    when(rs.getString("source_type")).thenReturn(r.sourceType);
                    when(rs.getString("source_location")).thenReturn(r.sourceLocation);
                    when(rs.getString("git_branch")).thenReturn(r.gitBranch);
                    when(rs.getString("commit_sha")).thenReturn(r.commitSha);
                    when(rs.getString("workspace_fingerprint")).thenReturn(r.workspaceFingerprint);
                    when(rs.getString("enrichment_status")).thenReturn(r.enrichmentStatus);
                    when(rs.getString("call_sites_generation_id")).thenReturn(r.callSitesGenerationId);
                    when(rs.getString("graph_generation_id")).thenReturn(r.graphGenerationId);
                    when(rs.getString("last_error")).thenReturn(r.lastError);
                    when(rs.getString("attempt_status")).thenReturn(r.attemptStatus);
                    when(rs.getString("attempt_error")).thenReturn(r.attemptError);
                    when(rs.getTimestamp("started_at")).thenReturn(r.startedAt != null ? Timestamp.from(r.startedAt) : null);
                    when(rs.getTimestamp("updated_at")).thenReturn(r.updatedAt != null ? Timestamp.from(r.updatedAt) : null);
                    return List.of(rowMapper.mapRow(rs, 0));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            if (sql.contains("FROM code_graph_generations")) {
                Collection<MutableGen> candidates = args.length >= 2
                        ? Optional.ofNullable(graphGens.getOrDefault(args[0], Map.of()).get((String) args[1])).map(List::of).orElse(List.of())
                        : graphGens.getOrDefault(args[0], Map.of()).values();
                try {
                    List<T> rows = new ArrayList<>();
                    int idx = 0;
                    for (MutableGen g : candidates.stream().sorted(Comparator.comparingLong(x -> x.seq)).toList()) {
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("repository_id")).thenReturn(g.repo);
                        when(rs.getString("generation_id")).thenReturn(g.gen);
                        when(rs.getString("job_id")).thenReturn(g.jobId);
                        when(rs.getString("sparse_generation_id")).thenReturn(g.sparseGen);
                        when(rs.getString("revision")).thenReturn(g.revision);
                        when(rs.getLong("generation_seq")).thenReturn(g.seq);
                        when(rs.getString("status")).thenReturn(g.status);
                        when(rs.getBoolean("coherent")).thenReturn(g.coherent);
                        when(rs.getString("incoherence_reason")).thenReturn(g.incoherenceReason);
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
            return List.of();
        }

        private static final class MutableStateRow {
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

        private static final class MutableGen {
            final String repo;
            final String gen;
            final String jobId;
            final String sparseGen;
            final String revision;
            final long seq;
            String status = "STAGING";
            boolean active = false;
            boolean coherent = true;
            String incoherenceReason = null;
            int nodeCount = 0;
            int edgeCount = 0;

            MutableGen(String repo, String gen, String jobId, String sparseGen, String revision, long seq) {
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
