package com.shravan.astra.repository;

import com.shravan.astra.graph.CodeGraphExtractor;
import com.shravan.astra.graph.CodeGraphService;
import com.shravan.astra.graph.GraphStagingSession;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphCoherenceResult;
import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphGenerationRecord;
import com.shravan.astra.model.graph.GraphGenerationStatus;
import com.shravan.astra.model.graph.GraphNodeRecord;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.service.architecture.ArchitectureContextBuilder;
import com.shravan.astra.service.embedding.BatchEmbeddingHelper;
import com.shravan.astra.service.embedding.EmbeddingQueue;
import com.shravan.astra.service.indexing.RepositoryConcurrencyManager;
import com.shravan.astra.service.retrieval.QueryIntentClassifier;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import com.shravan.astra.service.retrieval.RetrievalReranker;
import com.shravan.astra.service.retrieval.RetrievalStrategySelector;
import com.shravan.astra.service.retrieval.SymbolExtractor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.JavaParser;
import com.shravan.astra.config.*;
import com.shravan.astra.converter.DocumentConverter;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.model.indexing.IndexingStatistics;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.parser.*;
import com.shravan.astra.service.*;
import com.shravan.astra.service.classification.*;
import com.shravan.astra.service.enrichment.StructuralEnrichmentService;
import com.shravan.astra.service.impl.IndexingServiceImpl;
import com.shravan.astra.service.impl.RepositoryManagementServiceImpl;
import com.shravan.astra.service.impl.RetrievalServiceImpl;
import com.shravan.astra.service.streaming.StreamingIndexingService;
import com.shravan.astra.sparse.fusion.ReciprocalRankFusion;
import com.shravan.astra.sparse.mapper.LuceneDocumentMapper;
import com.shravan.astra.sparse.query.LuceneQueryBuilder;
import com.shravan.astra.sparse.store.CallSiteIndexStore;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Live integration test suite executed against PostgreSQL 16 with pgvector.
 */
@EnabledIf("isPg16WithPgVectorAvailable")
class CodeGraphPgVectorIntegrationTest {

    private static final String DEFAULT_URL = "jdbc:postgresql://localhost:55432/jcode_test";
    private static final String DEFAULT_USER = "postgres";
    private static final String DEFAULT_PASS = "postgres";
    private static final int DIMENSIONS = 768;

    @TempDir
    Path tempDir;

    private JdbcTemplate adminJdbcTemplate;
    private String testSchema;
    private JdbcTemplate jdbcTemplate;
    private DataSourceTransactionManager txManager;
    private PgVectorStore vectorStore;
    private EmbeddingModel embeddingModel;
    private EmbeddingQueue embeddingQueue;
    private PgVectorBulkWriter bulkWriter;
    private RetrievalConfig retrievalConfig;
    private LuceneGenerationStore luceneStore;
    private CallSiteIndexStore callSiteIndexStore;
    private CodeGraphStore codeGraphStore;
    private CodeGraphExtractor codeGraphExtractor;
    private CodeGraphService codeGraphService;
    private RepositoryEnrichmentStateStore enrichmentStateStore;
    private StructuralEnrichmentService structuralEnrichmentService;
    private RepositoryConcurrencyManager concurrencyManager;
    private RepositoryManagementServiceImpl repoMgmtService;
    private IndexingServiceImpl indexingService;
    private StreamingIndexingService streamingIndexingService;
    private RetrievalStrategySelector strategySelector;
    private RetrievalServiceImpl retrievalService;

    static boolean isPg16WithPgVectorAvailable() {
        String url = pgUrl();
        try (Connection conn = DriverManager.getConnection(url, pgUser(), pgPass())) {
            try (var stmt = conn.createStatement();
                 var rs = stmt.executeQuery("SELECT version()")) {
                if (!rs.next() || !rs.getString(1).contains("PostgreSQL 16")) {
                    return false;
                }
            }
            try (var stmt = conn.createStatement()) {
                stmt.execute("CREATE EXTENSION IF NOT EXISTS vector");
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String pgUrl() {
        return System.getProperty("astra.pg16.url",
                System.getenv().getOrDefault("ASTRA_PG16_URL", DEFAULT_URL));
    }

    private static String pgUser() {
        return System.getProperty("astra.pg16.user",
                System.getenv().getOrDefault("ASTRA_PG16_USER", DEFAULT_USER));
    }

    private static String pgPass() {
        return System.getProperty("astra.pg16.password",
                System.getenv().getOrDefault("ASTRA_PG16_PASSWORD", DEFAULT_PASS));
    }

    @BeforeEach
    void setUp() {
        testSchema = "astra_it_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource adminDs = new DriverManagerDataSource(pgUrl(), pgUser(), pgPass());
        adminJdbcTemplate = new JdbcTemplate(adminDs);
        adminJdbcTemplate.execute("CREATE EXTENSION IF NOT EXISTS vector");
        adminJdbcTemplate.execute("CREATE SCHEMA " + testSchema);

        String baseUrl = pgUrl();
        String sep = baseUrl.contains("?") ? "&" : "?";
        String isolatedUrl = baseUrl + sep + "currentSchema=" + testSchema + ",public";
        DriverManagerDataSource ds = new DriverManagerDataSource(isolatedUrl, pgUser(), pgPass());
        jdbcTemplate = new JdbcTemplate(ds);
        txManager = new DataSourceTransactionManager(ds);

        jdbcTemplate.execute("""
                CREATE TABLE vector_store (
                    id uuid PRIMARY KEY,
                    content text,
                    metadata jsonb,
                    embedding vector(768)
                )
                """);

        embeddingModel = new DeterministicTestEmbeddingModel(DIMENSIONS);
        vectorStore = PgVectorStore.builder(jdbcTemplate, embeddingModel)
                .schemaName(testSchema)
                .dimensions(DIMENSIONS)
                .distanceType(PgVectorStore.PgDistanceType.COSINE_DISTANCE)
                .initializeSchema(false)
                .build();

        ChunkingConfig chunkingConfig = new ChunkingConfig();

        LargeRepoIndexingConfig largeRepoConfig = new LargeRepoIndexingConfig(3, 0.25);

        EmbeddingQueueConfig queueConfig = new EmbeddingQueueConfig(200, 10, 2, 100, 1, 2, 20);
        queueConfig.setSchemaName(testSchema);
        embeddingQueue = new EmbeddingQueue(queueConfig);
        bulkWriter = new PgVectorBulkWriter(embeddingQueue, jdbcTemplate, queueConfig, new ObjectMapper());
        bulkWriter.start();

        retrievalConfig = new RetrievalConfig();
        retrievalConfig.setIndexDir(tempDir.resolve("sparse-index").toString());
        luceneStore = new LuceneGenerationStore(retrievalConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retrievalConfig));
        callSiteIndexStore = new CallSiteIndexStore(tempDir.resolve("call-sites"), luceneStore);

        MetadataExtractor metadataExtractor = new MetadataExtractor();
        CharBasedBudgetEstimator budgetEstimator = new CharBasedBudgetEstimator(chunkingConfig);
        MethodFragmenter fragmenter = new MethodFragmenter(metadataExtractor, budgetEstimator);
        ChunkGenerator chunkGenerator = new ChunkGenerator(metadataExtractor, new ClassSummaryBuilder(budgetEstimator), fragmenter, budgetEstimator);
        AstVisitor visitor = new AstVisitor(chunkGenerator);
        JavaParser javaParser = new JavaParserConfig().javaParser();
        JavaProjectParser projectParser = new JavaProjectParser(javaParser, visitor);
        PackageSummaryGenerator pkgSummaryGen = new PackageSummaryGenerator();
        DocumentConverter converter = new DocumentConverter();
        EmbeddingBudgetValidator budgetValidator = new EmbeddingBudgetValidator(budgetEstimator);
        IndexingStatisticsCalculator statsCalc = new IndexingStatisticsCalculator();

        codeGraphExtractor = new CodeGraphExtractor(metadataExtractor);
        codeGraphStore = new CodeGraphStore(jdbcTemplate, txManager);
        codeGraphStore.initializeSchema();
        codeGraphService = new CodeGraphService(codeGraphExtractor, codeGraphStore, luceneStore);

        enrichmentStateStore = new RepositoryEnrichmentStateStore(jdbcTemplate, txManager);
        enrichmentStateStore.ensureSchema();

        concurrencyManager = new RepositoryConcurrencyManager();
        repoMgmtService = new RepositoryManagementServiceImpl(
                jdbcTemplate, concurrencyManager, luceneStore, queueConfig, callSiteIndexStore, codeGraphService,
                enrichmentStateStore);
        repoMgmtService.init();

        LuceneDocumentMapper luceneMapper = new LuceneDocumentMapper();
        Stage1ChunkHydrator stage1Hydrator = new Stage1ChunkHydrator(
                luceneStore, jdbcTemplate, queueConfig, luceneMapper, retrievalConfig);
        structuralEnrichmentService = new StructuralEnrichmentService(
                concurrencyManager, enrichmentStateStore, luceneStore, stage1Hydrator,
                new CallSiteExtractor(metadataExtractor), callSiteIndexStore,
                codeGraphExtractor, codeGraphService, null, new JavaSourceDiscovery());

        ObjectProvider<EmbeddingModel> modelProvider = singleBeanProvider(embeddingModel);
        BatchEmbeddingHelper helper = new BatchEmbeddingHelper(embeddingQueue, embeddingModel);
        streamingIndexingService = new StreamingIndexingService(
                projectParser, converter, budgetValidator, pkgSummaryGen,
                largeRepoConfig, chunkingConfig, embeddingQueue, modelProvider,
                repoMgmtService, helper, null, luceneStore,
                new CallSiteExtractor(metadataExtractor), callSiteIndexStore, codeGraphService,
                enrichmentStateStore);

        indexingService = new IndexingServiceImpl(
                projectParser, converter, vectorStore, null, jdbcTemplate,
                pkgSummaryGen, statsCalc, budgetValidator, chunkingConfig,
                repoMgmtService, concurrencyManager, embeddingQueue, modelProvider,
                null, null, streamingIndexingService, luceneStore,
                new CallSiteExtractor(metadataExtractor), callSiteIndexStore, codeGraphService,
                enrichmentStateStore, structuralEnrichmentService);

        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        intentConfig.setSimilarityThreshold(0.0);
        strategySelector = new RetrievalStrategySelector(
                vectorStore, jdbcTemplate, new SymbolExtractor(), intentConfig,
                new ArchitectureContextBuilder(jdbcTemplate), new ObjectMapper(),
                Runnable::run, luceneStore, new ReciprocalRankFusion(retrievalConfig),
                retrievalConfig, new VectorStoreConfig(testSchema, "vector_store"), queueConfig,
                callSiteIndexStore, codeGraphService, enrichmentStateStore);
        retrievalService = new RetrievalServiceImpl(
                new QueryIntentClassifier(), strategySelector, new RetrievalReranker(intentConfig),
                new SymbolExtractor(), intentConfig, retrievalConfig);
    }

    @AfterEach
    void tearDown() {
        if (bulkWriter != null) {
            bulkWriter.stop();
        }
        if (callSiteIndexStore != null) {
            callSiteIndexStore.close();
        }
        if (luceneStore != null) {
            luceneStore.close();
        }
        if (adminJdbcTemplate != null && testSchema != null) {
            adminJdbcTemplate.execute("DROP SCHEMA IF EXISTS " + testSchema + " CASCADE");
        }
    }

    @Test
    void liveRepositoryMetadataFilterExcludesStagedRowsBeforeTopK() {
        Document liveA = new Document(UUID.randomUUID().toString(), "same content", Map.of("repositoryId", "repo-a"));
        Document liveB = new Document(UUID.randomUUID().toString(), "same content", Map.of("repositoryId", "repo-b"));
        List<Document> documents = new ArrayList<>(List.of(liveA, liveB));
        for (int i = 0; i < 5; i++) {
            documents.add(new Document(UUID.randomUUID().toString(), "same content", Map.of("_stagedRepoId", "repo-a")));
        }
        vectorStore.add(documents);

        List<Document> hits = vectorStore.similaritySearch(SearchRequest.builder()
                .query("same content").topK(2).similarityThreshold(0.0)
                .filterExpression("repositoryId != ''").build());
        assertEquals(Set.of(liveA.getId(), liveB.getId()),
                hits.stream().map(Document::getId).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void pendingPromotionSurvivesRollbackAndIsConsumedBySuccessfulRetry() {
        String repo = "repo-promotion";
        String liveId = UUID.randomUUID().toString();
        String obsoleteId = UUID.randomUUID().toString();
        String stagedId = UUID.randomUUID().toString();
        vectorStore.add(List.of(
                new Document(liveId, "G1 content", Map.of("repositoryId", repo, "generationId", "g1")),
                new Document(obsoleteId, "G1 obsolete", Map.of("repositoryId", repo, "generationId", "g1")),
                new Document(stagedId, "G2 content", Map.of("_stagedRepoId", repo,
                        "_stagedGenerationId", "g2", "_stagedTargetId", liveId, "generationId", "g2"))));
        repoMgmtService.markStagedVectorPromotionPending(repo, "g2");
        var transaction = new org.springframework.transaction.support.TransactionTemplate(txManager);

        transaction.executeWithoutResult(status -> {
            assertEquals(1, repoMgmtService.promoteStagedVectors(repo, "g2"));
            status.setRollbackOnly();
        });
        assertEquals("G1 content", jdbcTemplate.queryForObject(
                "SELECT content FROM vector_store WHERE id = ?::uuid", String.class, liveId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM repository_dense_promotion_pending WHERE repository_id = ? AND generation_id = ?",
                Integer.class, repo, "g2"));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM vector_store WHERE id = ?::uuid", Integer.class, stagedId));

        transaction.executeWithoutResult(status -> assertEquals(1, repoMgmtService.promoteStagedVectors(repo, "g2")));
        assertEquals("G2 content", jdbcTemplate.queryForObject(
                "SELECT content FROM vector_store WHERE id = ?::uuid", String.class, liveId));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM vector_store", Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM repository_dense_promotion_pending WHERE repository_id = ? AND generation_id = ?",
                Integer.class, repo, "g2"));
        transaction.executeWithoutResult(status -> assertEquals(0, repoMgmtService.promoteStagedVectors(repo, "g2")));
    }

    @Test
    @DisplayName("PG16: Both pipelines produce identical deterministic node IDs and edges on same fixture")
    void testBothPipelinesProduceMatchingIdsAndEdges() throws Exception {
        Path fixtureRoot = writeFixtureProject(tempDir.resolve("fixture-v1"));
        List<Path> eligible = new JavaSourceDiscovery().discover(fixtureRoot);

        int normalCount = indexingService.indexProject(fixtureRoot.toString(), "repo-normal", true).indexedChunksCount();
        int streamingCount = streamingIndexingService.index("repo-streaming", fixtureRoot, eligible);
        structuralEnrichmentService.enrichWithWorkspace("repo-streaming", fixtureRoot);
        assertEquals(normalCount, streamingCount, "Both pipelines must produce exact same document count");

        List<GraphNodeRecord> normalNodes = codeGraphStore.getActiveNodes("repo-normal");
        List<GraphNodeRecord> streamNodes = codeGraphStore.getActiveNodes("repo-streaming");
        assertEquals(normalCount, normalNodes.size());
        assertEquals(streamNodes.size(), normalNodes.size());

        // Every node_id matches vector_store.id in PG16
        Set<String> normalVectorIds = repoMgmtService.getRepositoryVectorIds("repo-normal");
        Set<String> streamVectorIds = repoMgmtService.getRepositoryVectorIds("repo-streaming");
        assertEquals(normalCount, normalVectorIds.size());
        assertEquals(streamVectorIds.size(), normalVectorIds.size());
        assertTrue(normalVectorIds.containsAll(normalNodes.stream().map(GraphNodeRecord::nodeId).toList()));
        assertTrue(streamVectorIds.containsAll(streamNodes.stream().map(GraphNodeRecord::nodeId).toList()));

        // Map chunkId -> nodeId for each pipeline and assert 100% parity (same chunkId & same deterministic UUID modulo repoId!)
        Map<String, String> normalChunks = new TreeMap<>();
        normalNodes.forEach(n -> normalChunks.put(n.chunkId(), n.nodeId()));
        Map<String, String> streamChunks = new TreeMap<>();
        streamNodes.forEach(n -> streamChunks.put(n.chunkId(), n.nodeId()));
        assertEquals(normalChunks.keySet(), streamChunks.keySet(), "Chunk IDs must match identically across pipelines");

        // Compare canonical edge descriptors across both pipelines
        List<GraphEdgeRecord> normalEdges = codeGraphStore.getActiveEdges("repo-normal");
        List<GraphEdgeRecord> streamEdges = codeGraphStore.getActiveEdges("repo-streaming");
        assertFalse(normalEdges.isEmpty());

        Set<String> normalEdgeSpecs = canonicalEdgeSpecs(normalEdges);
        Set<String> streamEdgeSpecs = canonicalEdgeSpecs(streamEdges);
        assertEquals(normalEdgeSpecs, streamEdgeSpecs,
                "Normal and streaming pipelines must resolve identical graph edges");

        // Run both pipelines against the SAME repositoryId ("repo-same-id") and assert bit-for-bit identical node_id & edge_id UUIDs
        indexingService.indexProject(fixtureRoot.toString(), "repo-same-id", true);
        Map<String, String> sameIdNormalNodes = new TreeMap<>();
        codeGraphStore.getActiveNodes("repo-same-id").forEach(n -> sameIdNormalNodes.put(n.nodeId(), n.chunkId()));
        Map<String, String> sameIdNormalEdges = new TreeMap<>();
        codeGraphStore.getActiveEdges("repo-same-id").forEach(e -> sameIdNormalEdges.put(e.edgeId(),
                e.sourceNodeId() + "->" + e.targetNodeId() + ":" + e.edgeKind() + ":" + e.resolutionMode()));

        repoMgmtService.removeRepository("repo-same-id");
        streamingIndexingService.index("repo-same-id", fixtureRoot, eligible);
        structuralEnrichmentService.enrichWithWorkspace("repo-same-id", fixtureRoot);
        Map<String, String> sameIdStreamNodes = new TreeMap<>();
        codeGraphStore.getActiveNodes("repo-same-id").forEach(n -> sameIdStreamNodes.put(n.nodeId(), n.chunkId()));
        Map<String, String> sameIdStreamEdges = new TreeMap<>();
        codeGraphStore.getActiveEdges("repo-same-id").forEach(e -> sameIdStreamEdges.put(e.edgeId(),
                e.sourceNodeId() + "->" + e.targetNodeId() + ":" + e.edgeKind() + ":" + e.resolutionMode()));

        assertEquals(sameIdNormalNodes, sameIdStreamNodes, "Same repositoryId must yield identical node_id UUIDs across pipelines");
        assertEquals(sameIdNormalEdges, sameIdStreamEdges, "Same repositoryId must yield identical edge_id UUIDs across pipelines");

        // Assert coherence & graph retrieval route on PG16
        RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                "How does CheckoutCoordinator orchestrate PaymentGateway?",
                10, "repo-normal", ChatMode.RELATIONSHIP, RetrievalStrategy.HYBRID);
        assertEquals("COHERENT", diag.graphStatus());
        assertNull(diag.graphFallbackReason());
        assertFalse(diag.documents().isEmpty());
    }

    @Test
    @DisplayName("PG16: No stale rows remain in graph or vector_store after edit, delete, rename, and signature change")
    void testNoStaleRowsAfterEditDeleteRenameAndSignatureChange() throws Exception {
        Path fixtureRoot = writeFixtureProject(tempDir.resolve("fixture-mut"));
        List<Path> v1Files = new JavaSourceDiscovery().discover(fixtureRoot);

        indexingService.indexProject(fixtureRoot.toString(), "mut-normal", true);
        streamingIndexingService.index("mut-stream", fixtureRoot, v1Files);
        structuralEnrichmentService.enrichWithWorkspace("mut-stream", fixtureRoot);

        // Mutate fixture:
        // 1. Delete BankGateway.java
        Files.delete(fixtureRoot.resolve("src/main/java/com/acme/pg/BankGateway.java"));
        // 2. Rename SafeHandler -> FastHandler
        Path oldHandler = fixtureRoot.resolve("src/main/java/com/acme/pg/SafeHandler.java");
        Files.delete(oldHandler);
        Files.writeString(fixtureRoot.resolve("src/main/java/com/acme/pg/FastHandler.java"), """
                package com.acme.pg;

                public class FastHandler extends BaseHandler {
                    @Override
                    public String handle(String key, int priority) {
                        return "fast:" + super.handle(key, priority);
                    }
                }
                """, StandardCharsets.UTF_8);
        // 3. Signature change: BaseHandler.handle(String) -> BaseHandler.handle(String, int)
        Files.writeString(fixtureRoot.resolve("src/main/java/com/acme/pg/BaseHandler.java"), """
                package com.acme.pg;

                public class BaseHandler {
                    public String handle(String key, int priority) {
                        return key + "#" + priority;
                    }
                }
                """, StandardCharsets.UTF_8);
        // 4. Edit CheckoutCoordinator to call new signatures
        Files.writeString(fixtureRoot.resolve("src/main/java/com/acme/pg/CheckoutCoordinator.java"), """
                package com.acme.pg;

                public class CheckoutCoordinator {
                    public void run(PaymentGateway gateway) {
                        gateway.pay(99);
                        var handler = new FastHandler();
                        handler.handle("order", 1);
                    }
                }
                """, StandardCharsets.UTF_8);

        List<Path> v2Files = new JavaSourceDiscovery().discover(fixtureRoot);
        indexingService.indexProject(fixtureRoot.toString(), "mut-normal", true);
        streamingIndexingService.index("mut-stream", fixtureRoot, v2Files);
        structuralEnrichmentService.enrichWithWorkspace("mut-stream", fixtureRoot);

        for (String repo : List.of("mut-normal", "mut-stream")) {
            Integer activeCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM code_graph_generations WHERE repository_id = ? AND is_active = TRUE",
                    Integer.class, repo);
            Integer totalGenCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM code_graph_generations WHERE repository_id = ?",
                    Integer.class, repo);
            assertEquals(1, activeCount);
            assertEquals(1, totalGenCount, "Superseded generation rows must be pruned cleanly");

            List<String> allNodeChunks = jdbcTemplate.queryForList(
                    "SELECT chunk_id FROM code_graph_nodes WHERE repository_id = ?", String.class, repo);
            assertFalse(allNodeChunks.stream().anyMatch(c -> c.contains("BankGateway")), "Deleted class must not remain in nodes");
            assertFalse(allNodeChunks.stream().anyMatch(c -> c.contains("SafeHandler")), "Renamed class must not remain in nodes");
            assertFalse(allNodeChunks.stream().anyMatch(c -> c.contains("handle(java.lang.String)")), "Old signature must not remain in nodes");
            assertTrue(allNodeChunks.contains("com.acme.pg.FastHandler::CLASS::METHOD::handle(java.lang.String,int)"));

            List<String> allVectorChunkIds = jdbcTemplate.queryForList(
                    "SELECT metadata->>'chunkId' FROM vector_store WHERE metadata->>'repositoryId' = ?", String.class, repo);
            assertFalse(allVectorChunkIds.stream().anyMatch(c -> c.contains("BankGateway")), "Deleted class must not remain in vector_store");
            assertFalse(allVectorChunkIds.stream().anyMatch(c -> c.contains("SafeHandler")), "Renamed class must not remain in vector_store");
            assertFalse(allVectorChunkIds.stream().anyMatch(c -> c.contains("handle(java.lang.String)")), "Old signature must not remain in vector_store");
        }
    }

    @Test
    @DisplayName("PG16: Idempotent retries and completed generation protection against file retries and stale jobs")
    void testIdempotentRetriesAndCompletedGenerationUntouched() throws Exception {
        Path fixtureRoot = writeFixtureProject(tempDir.resolve("fixture-retry"));
        indexingService.indexProject(fixtureRoot.toString(), "repo-retry", true);

        GraphGenerationRecord completedG1 = codeGraphStore.getActiveGeneration("repo-retry").orElseThrow();
        List<GraphNodeRecord> nodesBefore = codeGraphStore.getNodesForGeneration("repo-retry", completedG1.generationId());
        List<GraphEdgeRecord> edgesBefore = codeGraphStore.getEdgesForGeneration("repo-retry", completedG1.generationId());

        // Attempt to tamper with completed G1 via stale retry/staging/discard/incoherent calls
        assertThrows(IllegalStateException.class, () ->
                codeGraphStore.beginStaging("repo-retry", completedG1.generationId(), "stale-job", null, null));
        GraphStagingSession spoofedSession = new GraphStagingSession(
                "repo-retry", completedG1.generationId(), "stale-job", completedG1.sparseGenerationId(), null, completedG1.generationSeq());
        assertThrows(IllegalStateException.class, () ->
                codeGraphStore.upsertStagedNodes(spoofedSession, List.of(nodesBefore.get(0))));
        codeGraphStore.discardStagingGeneration(spoofedSession, "stale discard");
        codeGraphStore.recordIncoherentGeneration("repo-retry", completedG1.generationId(), "stale-job", null, null, "stale fail");

        assertEquals(completedG1, codeGraphStore.getActiveGeneration("repo-retry").orElseThrow());
        assertEquals(nodesBefore, codeGraphStore.getNodesForGeneration("repo-retry", completedG1.generationId()));
        assertEquals(edgesBefore, codeGraphStore.getEdgesForGeneration("repo-retry", completedG1.generationId()));

        // Start G_old (lower seq), then complete G2 (higher seq), then have stale G_old fail to overwrite G2
        GraphStagingSession staleEarlySession = codeGraphStore.beginStaging("repo-retry", "gen-stale-early", "job-early", null, null);
        codeGraphStore.upsertStagedNodes(staleEarlySession, nodesBefore);

        indexingService.indexProject(fixtureRoot.toString(), "repo-retry", true);
        GraphGenerationRecord completedG2 = codeGraphStore.getActiveGeneration("repo-retry").orElseThrow();
        assertNotEquals(completedG1.generationId(), completedG2.generationId());

        assertThrows(IllegalStateException.class, () -> codeGraphStore.publishGeneration(staleEarlySession),
                "Stale earlier job must never overwrite newer completed generation");
        assertEquals(completedG2.generationId(), codeGraphStore.getActiveGeneration("repo-retry").orElseThrow().generationId());

        // Idempotent retry on new staging generation (repeating node & edge upserts twice)
        GraphStagingSession idempotentSession = codeGraphStore.beginStaging("repo-retry", "gen-idem", "job-idem", null, null);
        codeGraphStore.upsertStagedNodes(idempotentSession, nodesBefore);
        codeGraphStore.upsertStagedNodes(idempotentSession, nodesBefore);
        codeGraphStore.upsertStagedEdges(idempotentSession, edgesBefore);
        codeGraphStore.upsertStagedEdges(idempotentSession, edgesBefore);
        codeGraphStore.publishGeneration(idempotentSession);

        assertEquals(nodesBefore.size(), codeGraphStore.getActiveNodes("repo-retry").size());
        assertEquals(edgesBefore.size(), codeGraphStore.getActiveEdges("repo-retry").size());
    }

    @Test
    @DisplayName("PG16: Repository isolation and complete deletion under removal guard")
    void testRepositoryIsolationAndRemoval() throws Exception {
        Path fixtureA = writeFixtureProject(tempDir.resolve("iso-a"));
        Path fixtureB = writeFixtureProject(tempDir.resolve("iso-b"));

        indexingService.indexProject(fixtureA.toString(), "iso-repo-a", true);
        indexingService.indexProject(fixtureB.toString(), "iso-repo-b", true);

        assertTrue(repoMgmtService.hasUsableIndex("iso-repo-a"));
        assertTrue(repoMgmtService.hasUsableIndex("iso-repo-b"));

        int repoBNodesBefore = codeGraphStore.getActiveNodes("iso-repo-b").size();
        int repoBEdgesBefore = codeGraphStore.getActiveEdges("iso-repo-b").size();

        assertTrue(repoMgmtService.removeRepository("iso-repo-a"));

        assertFalse(repoMgmtService.hasUsableIndex("iso-repo-a"));
        assertTrue(codeGraphStore.getActiveGeneration("iso-repo-a").isEmpty());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM code_graph_nodes WHERE repository_id = 'iso-repo-a'", Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM code_graph_edges WHERE repository_id = 'iso-repo-a'", Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM vector_store WHERE metadata->>'repositoryId' = 'iso-repo-a'", Integer.class));

        // Repo B remains 100% isolated and untouched
        assertTrue(repoMgmtService.hasUsableIndex("iso-repo-b"));
        assertEquals(repoBNodesBefore, codeGraphStore.getActiveNodes("iso-repo-b").size());
        assertEquals(repoBEdgesBefore, codeGraphStore.getActiveEdges("iso-repo-b").size());
    }

    @Test
    @DisplayName("PG16: Zero visibility after failed staging/publish and existing retrieval fallback with recorded reason")
    void testNoVisibilityAfterFailedStagingOrPublishAndIncoherentFallback() throws Exception {
        Path fixtureRoot = writeFixtureProject(tempDir.resolve("fail-vis"));

        // 1. Direct failed publish (dangling edge) with no prior generation -> zero visibility
        GraphStagingSession broken = codeGraphStore.beginStaging("fail-fresh", "gen-bad", "job-bad", null, null);
        codeGraphStore.upsertStagedEdges(broken, List.of(new GraphEdgeRecord(
                "fail-fresh", "gen-bad", UUID.randomUUID().toString(),
                "missing-src", "missing-dst", GraphEdgeKind.CALLS, "DIRECT",
                "a", "b", "A.java", 1, 1, "A", "b()", "b()"
        )));
        assertThrows(IllegalStateException.class, () -> codeGraphStore.publishGeneration(broken));
        codeGraphStore.discardStagingGeneration(broken, "coherence check failed");
        assertTrue(codeGraphStore.getActiveGeneration("fail-fresh").isEmpty());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM code_graph_edges WHERE repository_id = 'fail-fresh'", Integer.class));

        VectorStore failingVectorStore = mock(VectorStore.class);
        doThrow(new RuntimeException("Simulated dense outage")).when(failingVectorStore).add(any());

        // Also verify whole-repo IndexingServiceImpl failure leaves zero visible graph rows
        ChunkingConfig ccFail = new ChunkingConfig();
        MetadataExtractor meFail = new MetadataExtractor();
        CharBasedBudgetEstimator beFail = new CharBasedBudgetEstimator(ccFail);
        JavaProjectParser jppFail = new JavaProjectParser(new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(meFail, new ClassSummaryBuilder(beFail), new MethodFragmenter(meFail, beFail), beFail)));
        IndexingServiceImpl failingWholeRepo = new IndexingServiceImpl(
                jppFail, new DocumentConverter(), failingVectorStore, null, jdbcTemplate,
                new PackageSummaryGenerator(), new IndexingStatisticsCalculator(),
                new EmbeddingBudgetValidator(beFail), ccFail, repoMgmtService, concurrencyManager,
                null, null, null, null, null, luceneStore,
                new CallSiteExtractor(meFail), callSiteIndexStore, codeGraphService);
        RuntimeException wholeEx = assertThrows(RuntimeException.class, () ->
                failingWholeRepo.indexProject(fixtureRoot.toString(), "fail-whole-repo-fresh"));
        verify(failingVectorStore, atLeastOnce()).add(any());
        assertTrue(hasCauseContaining(wholeEx, "Simulated dense outage"),
                "Expected dense outage cause, got: " + wholeEx.getMessage());
        assertTrue(codeGraphStore.getActiveGeneration("fail-whole-repo-fresh").isEmpty());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM code_graph_nodes WHERE repository_id = 'fail-whole-repo-fresh'", Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM code_graph_edges WHERE repository_id = 'fail-whole-repo-fresh'", Integer.class));

        // 2. Publish G1 cleanly, then fail streaming via queue outage -> G1 untouched, failed G2 invisible
        indexingService.indexProject(fixtureRoot.toString(), "fail-after-g1", true);
        GraphGenerationRecord g1 = codeGraphStore.getActiveGeneration("fail-after-g1").orElseThrow();
        int g1Nodes = g1.nodeCount();
        int g1Edges = g1.edgeCount();

        // Trigger streaming failure via a failing EmbeddingQueue mock
        EmbeddingQueue failingQueue = mock(EmbeddingQueue.class);
        when(failingQueue.getCapacity()).thenReturn(100);
        doThrow(new RuntimeException("Simulated queue outage")).when(failingQueue).awaitJobCompletion(any(), any());
        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        StreamingIndexingService failingStreaming = new StreamingIndexingService(
                jpp, new DocumentConverter(), new EmbeddingBudgetValidator(be), new PackageSummaryGenerator(),
                new LargeRepoIndexingConfig(3, 0.25), cc, failingQueue, singleBeanProvider(embeddingModel),
                repoMgmtService, mock(BatchEmbeddingHelper.class), null, luceneStore,
                new CallSiteExtractor(me), callSiteIndexStore, codeGraphService);

        List<Path> files = new JavaSourceDiscovery().discover(fixtureRoot);
        RuntimeException streamEx = assertThrows(RuntimeException.class, () ->
                failingStreaming.index("fail-after-g1", fixtureRoot, files));
        verify(failingQueue).awaitJobCompletion(any(), any());
        assertTrue(hasCauseContaining(streamEx, "Simulated queue outage"),
                "Expected queue outage cause, got: " + streamEx.getMessage());

        GraphGenerationRecord stillG1 = codeGraphStore.getActiveGeneration("fail-after-g1").orElseThrow();
        assertEquals(g1.generationId(), stillG1.generationId(), "Prior completed generation must remain active after failed run");
        assertEquals(g1Nodes, codeGraphStore.getActiveNodes("fail-after-g1").size());
        assertEquals(g1Edges, codeGraphStore.getActiveEdges("fail-after-g1").size());
        Integer genRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM code_graph_generations WHERE repository_id = 'fail-after-g1'", Integer.class);
        assertEquals(1, genRows, "Failed staging session must be discarded leaving zero staged visibility");

        // 3. Live sparse+dense generation with INCOHERENT graph serves existing retrieval path and records why
        indexingService.indexProject(fixtureRoot.toString(), "repo-incoherent-live", true);
        String liveSparse = luceneStore.getCurrentGeneration("repo-incoherent-live").orElseThrow();
        // Simulate a newer live sparse generation whose graph stage failed
        luceneStore.publishGeneration(stageSingleSparseDoc("repo-incoherent-live", "IncoherentCheck"));
        String newerSparse = luceneStore.getCurrentGeneration("repo-incoherent-live").orElseThrow();
        assertNotEquals(liveSparse, newerSparse);
        enrichmentStateStore.recordStage1Published(
                "repo-incoherent-live", newerSparse, null, fixtureRoot.toString(), null, null);
        enrichmentStateStore.tryMarkBuilding("repo-incoherent-live", newerSparse);
        enrichmentStateStore.markFailed("repo-incoherent-live", newerSparse,
                "Graph construction aborted before publication due to AST resolution failure");
        codeGraphService.getStore().beginStaging("repo-incoherent-live", newerSparse, "job-incoherent", newerSparse, null);
        codeGraphService.getStore().recordIncoherentGeneration(
                "repo-incoherent-live", newerSparse, "job-incoherent", newerSparse, null,
                "Graph construction aborted before publication due to AST resolution failure");

        RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                "CheckoutCoordinator pay", 5, "repo-incoherent-live", ChatMode.WORKFLOW, RetrievalStrategy.HYBRID);
        assertEquals("INCOHERENT", diag.graphStatus());
        assertNotNull(diag.graphFallbackReason());
        assertTrue(diag.graphFallbackReason().contains("AST resolution failure"));
        assertFalse(diag.documents().isEmpty(), "Existing dense/sparse retrieval path must still serve documents");
    }

    @Test
    @DisplayName("PostgreSQL 16: SQL vs uncapped snapshot cache agreement without binding caps and O(1)/O(hops) SQL round-trip counts")
    void testSqlCacheAgreementWithoutBindingCapsAndRoundTripCounts() {
        String repo = "pg-traversal-parity";
        String gen = "gen-pg-1";
        String job = "job-pg-1";

        GraphStagingSession session = codeGraphStore.beginStaging(repo, gen, job, gen, "rev-1");

        List<GraphNodeRecord> nodes = new ArrayList<>();
        nodes.add(pgNode(repo, gen, "S", "Controller", "entry"));
        nodes.add(pgNode(repo, gen, "Bridge", "Service", "bridge"));
        nodes.add(pgNode(repo, gen, "Target", "Repo", "target"));
        nodes.add(pgNode(repo, gen, "WeakTier3", "Legacy", "weak"));
        nodes.add(pgNode(repo, gen, "TieAlpha", "Alpha", "tieA"));
        nodes.add(pgNode(repo, gen, "TieBeta", "Beta", "tieB"));
        for (int i = 0; i < 20; i++) {
            String nid = String.format("Deg%02d", i);
            nodes.add(pgNode(repo, gen, nid, "Fan" + i, "fan" + i));
        }

        List<GraphEdgeRecord> edges = new ArrayList<>();
        edges.add(pgEdge(repo, gen, "e-s-bridge", "S", "Bridge", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        edges.add(pgEdge(repo, gen, "e-bridge-target", "Bridge", "Target", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        edges.add(pgEdge(repo, gen, "e-s-target-weak", "S", "Target", GraphEdgeKind.CALLS, "INHERITED", 2, 0.30));
        edges.add(pgEdge(repo, gen, "e-cycle-back", "Bridge", "S", GraphEdgeKind.CALLS, "EXACT", 1, 0.90));
        edges.add(pgEdge(repo, gen, "e-s-tier3", "S", "WeakTier3", GraphEdgeKind.CALLS, "HEURISTIC", 3, 0.99));
        edges.add(pgEdge(repo, gen, "e-s-tieA", "S", "TieAlpha", GraphEdgeKind.CALLS, "INHERITED", 2, 0.60));
        edges.add(pgEdge(repo, gen, "e-s-tieB", "S", "TieBeta", GraphEdgeKind.CALLS, "INHERITED", 2, 0.60));
        for (int i = 0; i < 20; i++) {
            String nid = String.format("Deg%02d", i);
            edges.add(pgEdge(repo, gen, "e-deg-" + i, "Bridge", nid, GraphEdgeKind.INTERFACE_DISPATCH, "FAN_OUT", 2, 0.80 - (i * 0.01)));
        }

        codeGraphStore.upsertStagedNodes(session, nodes);
        codeGraphStore.upsertStagedEdges(session, edges);
        codeGraphStore.publishGeneration(session);

        AtomicInteger sqlRoundTrips = new AtomicInteger(0);
        javax.sql.DataSource rawDs = Objects.requireNonNull(jdbcTemplate.getDataSource());
        javax.sql.DataSource countingDs = (javax.sql.DataSource) Proxy.newProxyInstance(
                CodeGraphPgVectorIntegrationTest.class.getClassLoader(),
                new Class<?>[]{javax.sql.DataSource.class},
                (proxy, method, args) -> {
                    Object res = method.invoke(rawDs, args);
                    if ("getConnection".equals(method.getName()) && res instanceof Connection conn) {
                        return Proxy.newProxyInstance(
                                CodeGraphPgVectorIntegrationTest.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cp, cm, cArgs) -> {
                                    if ("prepareStatement".equals(cm.getName()) || "createStatement".equals(cm.getName())) {
                                        sqlRoundTrips.incrementAndGet();
                                    }
                                    return cm.invoke(conn, cArgs);
                                });
                    }
                    return res;
                });

        JdbcTemplate countingJdbc = new JdbcTemplate(countingDs);
        CodeGraphStore countingStore = new CodeGraphStore(countingJdbc, txManager);
        countingStore.initializeSchema();

        List<GraphTraversalOptions> optionVariants = List.of(
                new GraphTraversalOptions(2, 0.85, 0.25, 2, 100, 500, 100, EdgeTraversalProfile.BALANCED),      // non-binding caps
                new GraphTraversalOptions(2, 0.85, 0.25, 2, 4, 10, 5, EdgeTraversalProfile.BALANCED),         // binding fanout & candidate caps
                new GraphTraversalOptions(2, 0.85, 0.25, 3, 100, 500, 100, EdgeTraversalProfile.BALANCED),      // includes Tier 3
                new GraphTraversalOptions(1, 0.85, 0.25, 2, 100, 500, 100, EdgeTraversalProfile.BALANCED),      // 1-hop vs 2-hop
                new GraphTraversalOptions(2, 0.85, 0.25, 2, 100, 500, 100, EdgeTraversalProfile.HIERARCHY),
                new GraphTraversalOptions(2, 0.85, 0.25, 2, 100, 500, 100, EdgeTraversalProfile.CALLERS),
                new GraphTraversalOptions(2, 0.85, 0.25, 2, 100, 500, 100, EdgeTraversalProfile.WORKFLOW_FLOW)
        );

        // Cold cache traversal falls back immediately via bounded indexed SQL while async warming runs;
        // explicit startup/early warmActiveRepositoriesAsync & warmActiveGenerationForRepositoryAsync populate
        // snapshotCache, then subsequent calls use 0 SQL round-trips!
        countingStore.clearCache();
        sqlRoundTrips.set(0);
        List<GraphTraversalHit> coldCacheHits = countingStore.traverseGeneration(repo, gen, Set.of("S"), List.of(), optionVariants.get(0), true);
        assertTrue(sqlRoundTrips.get() <= 10, "Cold traversal SQL + background warming must remain bounded (was " + sqlRoundTrips.get() + ")");
        countingStore.warmSnapshotAsync(repo, gen).join();
        assertNotNull(countingStore.getOrLoadSnapshot(repo, gen));

        countingStore.clearCache();
        countingStore.warmActiveGenerationForRepositoryAsync(repo).join();
        sqlRoundTrips.set(0);
        List<GraphTraversalHit> earlyWarmHits = countingStore.traverseGeneration(repo, gen, Set.of("S"), List.of(), optionVariants.get(0), true);
        assertEquals(0, sqlRoundTrips.get(), "Early repository warming must make first traversal a 0-SQL cache hit");
        assertEquals(coldCacheHits, earlyWarmHits);

        sqlRoundTrips.set(0);
        GraphCoherenceResult coh = countingStore.assessCoherence(repo, gen);
        assertTrue(coh.usable());
        assertEquals(1, sqlRoundTrips.get(), "assessCoherence must take 1 SQL round-trip");

        for (GraphTraversalOptions opts : optionVariants) {
            sqlRoundTrips.set(0);
            List<GraphTraversalHit> cachedHits = countingStore.traverseGeneration(repo, gen, Set.of("S"), List.of(), opts, true);
            assertEquals(0, sqlRoundTrips.get(), "Cached snapshot traversal must issue 0 SQL round-trips even for varying caps");

            sqlRoundTrips.set(0);
            List<GraphTraversalHit> sqlHits = countingStore.traverseGeneration(repo, gen, Set.of("S"), List.of(), opts, false);
            assertTrue(sqlRoundTrips.get() <= 2 + 2 * opts.maxHops(),
                    "Uncached SQL traversal round-trips must be bounded O(hops), got " + sqlRoundTrips.get());

            assertEquals(sqlHits, cachedHits, "SQL and uncapped cache must agree identically for options " + opts);
        }
        assertEquals(countingStore.traverseGeneration(repo, gen, Set.of("S"), List.of(), optionVariants.get(0), true),
                coldCacheHits, "Cold indexed SQL fallback must agree identically with warm snapshot traversal");
        assertFalse(coldCacheHits.isEmpty());

        // Regression: high-degree hub seed (sourceDegree >= 100) still yields 1-hop IMPLEMENTS/CALLS hits >= 0.25 with SQL vs cache parity
        String hubRepo = "pg-hub-parity";
        String hubGen = "gen-hub-parity";
        GraphStagingSession hubSession = codeGraphStore.beginStaging(hubRepo, hubGen, "job-hub-p", hubGen, "rev-hub");
        List<GraphNodeRecord> hubNodes = new ArrayList<>();
        hubNodes.add(pgNode(hubRepo, hubGen, "HUB_SEED", "TypeSolverHub", "TypeSolverHub"));
        hubNodes.add(pgNode(hubRepo, hubGen, "IMPL_OK", "CombinedSolverImpl", "CombinedSolverImpl"));
        List<GraphEdgeRecord> hubEdges = new ArrayList<>();
        hubEdges.add(pgEdge(hubRepo, hubGen, "e-hub-impl", "IMPL_OK", "HUB_SEED", GraphEdgeKind.IMPLEMENTS, "EXACT", 1, 0.95));
        for (int i = 0; i < 105; i++) {
            String nid = "H_NOISE_" + i;
            hubNodes.add(pgNode(hubRepo, hubGen, nid, "Noise" + i, "m" + i));
            hubEdges.add(pgEdge(hubRepo, hubGen, "e-hn-" + i, "HUB_SEED", nid, GraphEdgeKind.CALLS, "EXACT", 1, 0.70));
        }
        codeGraphStore.upsertStagedNodes(hubSession, hubNodes);
        codeGraphStore.upsertStagedEdges(hubSession, hubEdges);
        codeGraphStore.publishGeneration(hubSession);

        GraphTraversalOptions hubOpts = new GraphTraversalOptions(1, 0.85, 0.25, 1, 16, 100, 10, EdgeTraversalProfile.HIERARCHY);
        codeGraphStore.clearCache();
        List<GraphTraversalHit> hubUncached = codeGraphStore.traverseGeneration(hubRepo, hubGen, Set.of("HUB_SEED"), List.of(), hubOpts, false);
        codeGraphStore.warmSnapshotAsync(hubRepo, hubGen).join();
        List<GraphTraversalHit> hubCached = codeGraphStore.traverseGeneration(hubRepo, hubGen, Set.of("HUB_SEED"), List.of(), hubOpts, true);
        assertEquals(hubUncached, hubCached, "Live PG16 SQL vs cache parity failed on high-degree hub seed");
        assertTrue(hubCached.stream().anyMatch(h -> "IMPL_OK".equals(h.nodeId()) && h.score() >= 0.25),
                "High-degree seed in live PG16 must keep 1-hop IMPLEMENTS neighbor >= 0.25: " + hubCached);
    }

    @Test
    @DisplayName("PostgreSQL 16: Verifies adjacency index query plans and reproduces why recursive UNION ORDER BY/LIMIT cannot implement beam")
    void testAdjacencyQueryPlansAndRecursiveUnionBeamLimitation() {
        String bulkRepo = "pg-plan-bulk";
        String bulkGen = "gen-plan-bulk";
        GraphStagingSession bulkSession = codeGraphStore.beginStaging(bulkRepo, bulkGen, "job-plan-bulk", bulkGen, "rev-plan");
        List<GraphNodeRecord> bulkNodes = new ArrayList<>();
        List<GraphEdgeRecord> bulkEdges = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            String n = "B" + i;
            bulkNodes.add(pgNode(bulkRepo, bulkGen, n, "Bulk" + i, "m" + i));
            if (i > 0) {
                bulkEdges.add(pgEdge(bulkRepo, bulkGen, "eb-" + i, "B" + (i - 1), n,
                        GraphEdgeKind.CALLS, "EXACT", 1, 0.9));
            }
        }
        codeGraphStore.upsertStagedNodes(bulkSession, bulkNodes);
        codeGraphStore.upsertStagedEdges(bulkSession, bulkEdges);
        codeGraphStore.publishGeneration(bulkSession);

        String targetRepo = "pg-plan-target";
        String targetGen = "gen-plan-target";
        GraphStagingSession s = codeGraphStore.beginStaging(targetRepo, targetGen, "job-plan-t", targetGen, "rev-t");
        List<GraphNodeRecord> targetNodes = new ArrayList<>();
        targetNodes.add(pgNode(targetRepo, targetGen, "S", "Ctrl", "entry"));
        targetNodes.add(pgNode(targetRepo, targetGen, "Bridge", "Svc", "bridge"));
        targetNodes.add(pgNode(targetRepo, targetGen, "Target", "Repo", "target"));
        List<GraphEdgeRecord> targetEdges = new ArrayList<>();
        targetEdges.add(pgEdge(targetRepo, targetGen, "e-sb", "S", "Bridge", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        targetEdges.add(pgEdge(targetRepo, targetGen, "e-bt", "Bridge", "Target", GraphEdgeKind.CALLS, "EXACT", 1, 1.0));
        targetEdges.add(pgEdge(targetRepo, targetGen, "e-st-w", "S", "Target", GraphEdgeKind.CALLS, "INHERITED", 2, 0.30));
        for (int i = 0; i < 400; i++) {
            String dNode = "D" + i;
            targetNodes.add(pgNode(targetRepo, targetGen, dNode, "Distractor" + i, "m" + i));
            if (i > 0) {
                targetEdges.add(pgEdge(targetRepo, targetGen, "ed-" + i, "D" + (i - 1), dNode,
                        GraphEdgeKind.CALLS, "EXACT", 1, 0.9));
            }
        }
        codeGraphStore.upsertStagedNodes(s, targetNodes);
        codeGraphStore.upsertStagedEdges(s, targetEdges);
        codeGraphStore.publishGeneration(s);

        jdbcTemplate.execute("ANALYZE code_graph_nodes");
        jdbcTemplate.execute("ANALYZE code_graph_edges");

        List<String> adjPlanJson = jdbcTemplate.query(
                """
                EXPLAIN (FORMAT JSON)
                SELECT * FROM code_graph_edges
                WHERE repository_id = ?
                  AND generation_id = ?
                  AND edge_tier <= ?
                  AND (source_node_id = ANY (?) OR target_node_id = ANY (?))
                """,
                ps -> {
                    var arr = ps.getConnection().createArrayOf("text", new String[]{"S"});
                    ps.setString(1, targetRepo);
                    ps.setString(2, targetGen);
                    ps.setInt(3, 2);
                    ps.setArray(4, arr);
                    ps.setArray(5, arr);
                },
                (rs, rowNum) -> rs.getString(1)
        );
        String adjPlanRawJson = String.join("\n", adjPlanJson);
        com.fasterxml.jackson.databind.JsonNode rootPlan = assertDoesNotThrow(() -> new ObjectMapper().readTree(adjPlanRawJson));
        assertTrue(hasEndpointIndexCond(rootPlan),
                "Adjacency query index scan must filter on source_node_id or target_node_id in Index Cond, got:\n" + adjPlanRawJson);

        List<String> nodePlan = jdbcTemplate.query(
                """
                EXPLAIN (FORMAT TEXT)
                SELECT * FROM code_graph_nodes
                WHERE repository_id = ? AND generation_id = ? AND node_id = ANY (?)
                """,
                ps -> {
                    var arr = ps.getConnection().createArrayOf("text", new String[]{"S", "Bridge", "Target"});
                    ps.setString(1, targetRepo);
                    ps.setString(2, targetGen);
                    ps.setArray(3, arr);
                },
                (rs, rowNum) -> rs.getString(1)
        );
        String nodePlanText = String.join("\n", nodePlan);
        assertTrue(nodePlanText.contains("Index Scan") || nodePlanText.contains("Bitmap Index Scan"),
                "Node batch lookup must use PK/index scan, got:\n" + nodePlanText);

        // Verify native UUID PK lookup on vector_store uses PK index scan rather than sequential scan
        List<String> vsPlan = jdbcTemplate.query(
                """
                EXPLAIN (FORMAT TEXT)
                SELECT id::text AS id, content, metadata FROM vector_store
                WHERE id = ANY (?::uuid[]) AND metadata->>'repositoryId' = ?
                  AND EXISTS (SELECT 1 FROM code_graph_nodes n WHERE n.repository_id = ?
                    AND n.generation_id = ? AND n.node_id = vector_store.id::text)
                """,
                new Object[]{
                        new String[]{UUID.randomUUID().toString()},
                        targetRepo,
                        targetRepo,
                        targetGen
                },
                (rs, rowNum) -> rs.getString(1)
        );
        String vsPlanText = String.join("\n", vsPlan);
        assertTrue(vsPlanText.contains("Index Scan") || vsPlanText.contains("Bitmap Index Scan"),
                "Graph hydration vector_store PK lookup must use UUID index scan, got:\n" + vsPlanText);
        assertFalse(vsPlanText.contains("Seq Scan on vector_store"),
                "Graph hydration vector_store PK lookup must not sequentially scan vector_store, got:\n" + vsPlanText);

        // Reproduce why ORDER BY / LIMIT on the recursive UNION cannot implement the proposed beam in PG16:
        // 1) Directly attaching ORDER BY / LIMIT to a recursive UNION raises a PostgreSQL SQL feature-not-supported error
        Exception orderByEx = assertThrows(Exception.class, () -> jdbcTemplate.queryForList(
                """
                WITH RECURSIVE walk AS (
                    SELECT e.target_node_id AS node_id, 1 AS hops, (e.edge_weight * 0.85) AS score
                    FROM code_graph_edges e
                    WHERE e.repository_id = ? AND e.generation_id = ? AND e.source_node_id = 'S'
                    UNION
                    SELECT e.target_node_id, w.hops + 1, w.score * e.edge_weight * 0.85
                    FROM walk w
                    JOIN code_graph_edges e ON e.source_node_id = w.node_id
                    WHERE e.repository_id = ? AND e.generation_id = ? AND w.hops < 2
                    ORDER BY score DESC
                    LIMIT 2
                )
                SELECT * FROM walk
                """,
                targetRepo, targetGen, targetRepo, targetGen
        ));
        String msg = orderByEx.getMessage() != null ? orderByEx.getMessage() : "";
        assertTrue(msg.contains("ORDER BY in a recursive query is not implemented")
                        || msg.contains("LIMIT in a recursive query is not implemented"),
                "PG16 must reject ORDER BY/LIMIT on recursive UNION, got: " + msg);

        // 2) Wrapping ORDER BY/LIMIT in an outer query materializes the full unbounded closure BEFORE limiting,
        //    so unlike bounded best-first traversal it cannot prune work during recursive expansion.
        List<Map<String, Object>> unboundedClosureThenLimit = jdbcTemplate.queryForList(
                """
                WITH RECURSIVE walk AS (
                    SELECT e.target_node_id AS node_id, 1 AS hops, (e.edge_weight * 0.85) AS score
                    FROM code_graph_edges e
                    WHERE e.repository_id = ? AND e.generation_id = ? AND e.source_node_id = 'S'
                    UNION
                    SELECT e.target_node_id, w.hops + 1, w.score * e.edge_weight * 0.85
                    FROM walk w
                    JOIN code_graph_edges e ON e.source_node_id = w.node_id
                    WHERE e.repository_id = ? AND e.generation_id = ? AND w.hops < 2
                )
                SELECT node_id, MAX(score) AS best_score
                FROM walk
                GROUP BY node_id
                ORDER BY best_score DESC, node_id ASC
                LIMIT 2
                """,
                targetRepo, targetGen, targetRepo, targetGen
        );
        assertEquals(2, unboundedClosureThenLimit.size());
    }

    @Test
    @DisplayName("PostgreSQL 16: Operator sequence (additive schema, reindex v3+purge, toggle graph off without reindex, failed migration isolation) in BOTH pipelines")
    void testOperatorSequenceAcrossBothPipelinesToggleWithoutReindexAndFailedMigrationIsolation() throws Exception {
        Path fixtureV1 = writeFixtureProject(tempDir.resolve("op-seq-v1"));

        // Seed an unrelated untouched repository
        indexingService.indexProject(fixtureV1.toString(), "op-seq-unrelated", true);
        GraphGenerationRecord unrelatedGen = codeGraphStore.getActiveGeneration("op-seq-unrelated").orElseThrow();

        // 1. Apply additive schema idempotently (simulate v2 schema lacking edge_tier/edge_weight, then reapply initializeSchema)
        jdbcTemplate.execute("ALTER TABLE code_graph_edges DROP COLUMN IF EXISTS edge_tier");
        jdbcTemplate.execute("ALTER TABLE code_graph_edges DROP COLUMN IF EXISTS edge_weight");
        codeGraphStore.initializeSchema();
        Integer colCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = ? AND table_name = 'code_graph_edges' AND column_name IN ('edge_tier', 'edge_weight')
                """,
                Integer.class,
                testSchema
        );
        assertEquals(2, colCount, "Additive schema must add edge_tier and edge_weight cleanly");

        for (boolean streaming : new boolean[]{false, true}) {
            String repo = streaming ? "op-seq-stream" : "op-seq-whole";

            // Pre-populate legacy v2/stale vector row inside this repo before v3 reindex
            String staleLegacyId = UUID.nameUUIDFromBytes(("legacy-v2-" + repo).getBytes(StandardCharsets.UTF_8)).toString();
            Document staleLegacyDoc = new Document(staleLegacyId, "legacy v2 method content",
                    Map.of("repositoryId", repo, "filePath", "src/LegacyV2.java", "type", "METHOD", "chunkId", "LEGACY::v2"));
            vectorStore.add(List.of(staleLegacyDoc));

            // 2. Reindex repository in the selected pipeline (whole-repo or streaming)
            if (!streaming) {
                indexingService.indexProject(fixtureV1.toString(), repo, true);
            } else {
                List<Path> files = new JavaSourceDiscovery().discover(fixtureV1);
                streamingIndexingService.index(repo, fixtureV1, files);
                structuralEnrichmentService.enrichWithWorkspace(repo, fixtureV1);
            }

            // 3. Verify v3 dense, Lucene sparse, call-sites, and active code-graph generation alignment
            String activeSparseGen = luceneStore.getCurrentGeneration(repo).orElseThrow();
            GraphGenerationRecord activeGraph = codeGraphStore.getActiveGeneration(repo).orElseThrow();
            assertEquals(GraphGenerationStatus.ACTIVE, activeGraph.status());
            assertTrue(activeGraph.coherent());
            assertEquals(activeSparseGen, activeGraph.sparseGenerationId());
            assertTrue(callSiteIndexStore.inspectRepository(repo).isReady());

            // 4. Verify superseded legacy v2 dense IDs & superseded graph generations are purged within this repo
            Integer staleLeftover = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM vector_store WHERE id = ?::uuid", Integer.class, staleLegacyId);
            assertEquals(0, staleLeftover, "Superseded v2 dense row must be purged after reindex of " + repo);
            Integer activeGenCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM code_graph_generations WHERE repository_id = ?", Integer.class, repo);
            assertEquals(1, activeGenCount, "Only the active v3 generation should remain after purge");

            // 5. Enable graph reads -> COHERENT graph retrieval works
            retrievalConfig.setGraphEnabled(true);
            codeGraphStore.clearCache();
            RetrievalService.RetrievalDiagnostics enabledDiag = retrievalService.retrieveWithDiagnostics(
                    "CheckoutCoordinator run SafeHandler handle", 8, repo, ChatMode.WORKFLOW, RetrievalStrategy.HYBRID);
            assertEquals("COHERENT", enabledDiag.graphStatus());
            assertFalse(enabledDiag.documents().isEmpty());

            // 6. Disable graph reads WITHOUT reindexing -> graph reads suppressed seamlessly, then re-enable
            retrievalConfig.setGraphEnabled(false);
            RetrievalService.RetrievalDiagnostics disabledDiag = retrievalService.retrieveWithDiagnostics(
                    "CheckoutCoordinator run SafeHandler handle", 8, repo, ChatMode.WORKFLOW, RetrievalStrategy.HYBRID);
            boolean anyGraphRoute = disabledDiag.documents().stream().anyMatch(d -> {
                Object routes = d.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
                return routes instanceof Collection<?> c && c.contains(RetrievalConstants.ROUTE_GRAPH);
            });
            assertFalse(anyGraphRoute, "Disabling graphEnabled without reindexing must emit zero graph routes");
            assertFalse(disabledDiag.documents().isEmpty(), "Retrieval must continue serving dense/sparse without reindex");

            retrievalConfig.setGraphEnabled(true);
            RetrievalService.RetrievalDiagnostics reEnabledDiag = retrievalService.retrieveWithDiagnostics(
                    "CheckoutCoordinator run SafeHandler handle", 8, repo, ChatMode.WORKFLOW, RetrievalStrategy.HYBRID);
            assertEquals("COHERENT", reEnabledDiag.graphStatus(), "Re-enabling graph reads without reindex restores COHERENT graph");

            // 7. Exercise a failed migration / dangling generation without admitting mixed graph generations
            GraphStagingSession badMigration = codeGraphStore.beginStaging(repo, "bad-mig-" + repo, "job-bad-mig", "bad-mig-" + repo, "rev-bad");
            codeGraphStore.upsertStagedNodes(badMigration, List.of(
                    pgNode(repo, badMigration.getGenerationId(), "PARTIAL_NODE", "Partial", "p")
            ));
            codeGraphStore.upsertStagedEdges(badMigration, List.of(
                    pgEdge(repo, badMigration.getGenerationId(), "e-dangling", "PARTIAL_NODE", "MISSING_TARGET", GraphEdgeKind.CALLS, "EXACT", 1, 1.0)
            ));
            assertThrows(IllegalStateException.class, () -> codeGraphStore.publishGeneration(badMigration),
                    "Failed coherence / migration must reject publish");
            codeGraphStore.discardStagingGeneration(badMigration, "Aborted migration");

            GraphGenerationRecord stillActive = codeGraphStore.getActiveGeneration(repo).orElseThrow();
            assertEquals(activeGraph.generationId(), stillActive.generationId(), "Prior active generation must stay sole ACTIVE");
            assertTrue(codeGraphStore.getActiveNodes(repo).stream().noneMatch(n -> "PARTIAL_NODE".equals(n.nodeId())),
                    "Mixed/partial migration nodes must never become visible");
        }

        // Unrelated sibling repository remains untouched throughout all operations
        GraphGenerationRecord unrelatedAfter = codeGraphStore.getActiveGeneration("op-seq-unrelated").orElseThrow();
        assertEquals(unrelatedGen.generationId(), unrelatedAfter.generationId());
    }

    private static GraphNodeRecord pgNode(String repo, String gen, String id, String cls, String elem) {
        return new GraphNodeRecord(
                repo, gen, id, id + "::CHUNK", id + "::LOG", null,
                "METHOD", "com.acme.pg", cls, elem, elem + "()", elem + "()",
                "src/main/java/com/acme/pg/" + cls + ".java", 1, 20, null, List.of(), List.of("public"));
    }

    private static GraphEdgeRecord pgEdge(String repo, String gen, String edgeId, String src, String dst,
                                          GraphEdgeKind kind, String mode, int tier, double weight) {
        return new GraphEdgeRecord(
                repo, gen, edgeId, src, dst, kind, mode,
                src + "::CHUNK", dst + "::CHUNK",
                "src/main/java/com/acme/pg/Caller.java", 10, 4, "com.acme.pg." + dst, dst + "()", null,
                tier, weight);
    }

    private LuceneGenerationStore.StagingSession stageSingleSparseDoc(String repoId, String symbol) throws IOException {
        LuceneGenerationStore.StagingSession s = luceneStore.stageGeneration(repoId);
        s.writeDocuments(List.of(new Document(UUID.randomUUID().toString(),
                "public class " + symbol + " { public void pay() {} }",
                Map.of("repositoryId", repoId, "type", "CLASS", "elementName", symbol, "chunkId", symbol + "::CLASS"))));
        return s;
    }

    private static Set<String> canonicalEdgeSpecs(List<GraphEdgeRecord> edges) {
        Set<String> specs = new TreeSet<>();
        for (GraphEdgeRecord e : edges) {
            specs.add(String.join("|",
                    e.sourceChunkId(),
                    e.targetChunkId(),
                    e.edgeKind().name(),
                    e.resolutionMode(),
                    e.filePath() != null ? e.filePath() : "",
                    String.valueOf(e.callLine()),
                    String.valueOf(e.callColumn())));
        }
        return specs;
    }

    private Path writeFixtureProject(Path root) throws IOException {
        Path pkg = root.resolve("src/main/java/com/acme/pg");
        Files.createDirectories(pkg);

        Files.writeString(pkg.resolve("PaymentGateway.java"), """
                package com.acme.pg;

                public interface PaymentGateway {
                    void pay(int cents);
                    void pay(String token);
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("CardGateway.java"), """
                package com.acme.pg;

                public class CardGateway implements PaymentGateway {
                    @Override
                    public void pay(int cents) {
                        StaticUtil.trace("card:" + cents);
                    }

                    @Override
                    public void pay(String token) {
                        StaticUtil.trace("token:" + token);
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("BankGateway.java"), """
                package com.acme.pg;

                public class BankGateway implements PaymentGateway {
                    @Override
                    public void pay(int cents) {
                        StaticUtil.trace("bank:" + cents);
                    }

                    @Override
                    public void pay(String token) {
                        StaticUtil.trace("bank-token:" + token);
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("StaticUtil.java"), """
                package com.acme.pg;

                public class StaticUtil {
                    public StaticUtil step(String s) {
                        return this;
                    }

                    public static StaticUtil trace(String msg) {
                        System.out.println(msg);
                        return new StaticUtil();
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("BaseHandler.java"), """
                package com.acme.pg;

                public class BaseHandler {
                    public String handle(String key) {
                        return audit(key);
                    }

                    public String audit(String key) {
                        return key;
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("SafeHandler.java"), """
                package com.acme.pg;

                public class SafeHandler extends BaseHandler {
                    @Override
                    public String handle(String key) {
                        return "safe:" + super.handle(key);
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(pkg.resolve("CheckoutCoordinator.java"), """
                package com.acme.pg;

                import java.util.List;

                public class CheckoutCoordinator {
                    public void run(PaymentGateway gateway) {
                        gateway.pay(100);
                        gateway.pay("tok");
                        var handler = new SafeHandler();
                        String audited = handler.handle("ord");
                        StaticUtil.trace(audited).step("a").step("b");
                        List.of("ext").size();
                    }
                }
                """, StandardCharsets.UTF_8);

        return root;
    }

    private static ObjectProvider<EmbeddingModel> singleBeanProvider(EmbeddingModel model) {
        return new ObjectProvider<>() {
            @Override public EmbeddingModel getObject(Object... args) { return model; }
            @Override public EmbeddingModel getIfAvailable() { return model; }
            @Override public EmbeddingModel getIfUnique() { return model; }
            @Override public EmbeddingModel getObject() { return model; }
        };
    }

    private static final class DeterministicTestEmbeddingModel implements EmbeddingModel {
        private final int dimensions;

        private DeterministicTestEmbeddingModel(int dimensions) {
            this.dimensions = dimensions;
        }

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            List<String> texts = request.getInstructions();
            List<Embedding> embeddings = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i++) {
                embeddings.add(new Embedding(embed(texts.get(i)), i));
            }
            return new EmbeddingResponse(embeddings);
        }

        @Override
        public float[] embed(Document document) {
            return embed(document.getText() != null ? document.getText() : "");
        }

        @Override
        public float[] embed(String text) {
            float[] vec = new float[dimensions];
            int seed = text != null ? text.hashCode() : 0;
            Random rnd = new Random(seed);
            double norm = 0.0;
            for (int i = 0; i < dimensions; i++) {
                vec[i] = (float) (rnd.nextGaussian());
                norm += vec[i] * vec[i];
            }
            float inv = (float) (1.0 / Math.max(1e-6, Math.sqrt(norm)));
            for (int i = 0; i < dimensions; i++) {
                vec[i] *= inv;
            }
            return vec;
        }

        @Override
        public int dimensions() {
            return dimensions;
        }
    }

    private static boolean hasCauseContaining(Throwable t, String needle) {
        Throwable cursor = t;
        while (cursor != null) {
            if (cursor.getMessage() != null && cursor.getMessage().contains(needle)) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean hasEndpointIndexCond(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null) {
            return false;
        }
        if (node.isArray()) {
            for (var el : node) {
                if (hasEndpointIndexCond(el)) {
                    return true;
                }
            }
            return false;
        }
        if (node.isObject()) {
            if (node.has("Plan") && hasEndpointIndexCond(node.get("Plan"))) {
                return true;
            }
            String nodeType = node.has("Node Type") ? node.get("Node Type").asText("") : "";
            String indexCond = node.has("Index Cond") ? node.get("Index Cond").asText("") : "";
            if ((nodeType.contains("Index Scan") || nodeType.contains("Index Only Scan"))
                    && (indexCond.contains("source_node_id") || indexCond.contains("target_node_id"))) {
                return true;
            }
            if (node.has("Plans") && hasEndpointIndexCond(node.get("Plans"))) {
                return true;
            }
        }
        return false;
    }
}
