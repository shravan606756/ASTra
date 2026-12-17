package com.shravan.jcode_intelligence.enrichment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingQueueConfig;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.config.LargeRepoIndexingConfig;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.config.VectorStoreConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.RetrievalStrategy;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CallSiteExtractor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.EmbeddingBudgetValidator;
import com.shravan.jcode_intelligence.parser.IndexingStatisticsCalculator;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.PackageSummaryGenerator;
import com.shravan.jcode_intelligence.service.ArchitectureContextBuilder;
import com.shravan.jcode_intelligence.service.BatchEmbeddingHelper;
import com.shravan.jcode_intelligence.service.EmbeddingQueue;
import com.shravan.jcode_intelligence.service.GitService;
import com.shravan.jcode_intelligence.service.QueryIntentClassifier;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.RepositoryManagementService;
import com.shravan.jcode_intelligence.service.RetrievalConstants;
import com.shravan.jcode_intelligence.service.RetrievalReranker;
import com.shravan.jcode_intelligence.service.RetrievalService;
import com.shravan.jcode_intelligence.service.RetrievalStrategySelector;
import com.shravan.jcode_intelligence.service.SymbolExtractor;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.IndexingServiceImpl;
import com.shravan.jcode_intelligence.service.impl.RetrievalServiceImpl;
import com.shravan.jcode_intelligence.service.streaming.StreamingIndexingService;
import com.shravan.jcode_intelligence.sparse.fusion.ReciprocalRankFusion;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies default Stage 1 cutover isolation (no inline Stage 2 work during NORMAL or STREAMING indexing)
 * and Section 25.3 no-graph query isolation across DENSE, SPARSE, and HYBRID strategies.
 */
class Stage1IsolationRegressionTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Default NORMAL and STREAMING Stage 1 indexing never touch CallSiteIndexStore, CodeGraphService, or StructuralEnrichmentService")
    void testDefaultNormalAndStreamingStage1NeverInvokeStage2() throws Exception {
        Path project = tempDir.resolve("s1-proj");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path f1 = pkg.resolve("OrderService.java");
        Path f2 = pkg.resolve("OrderGateway.java");
        Files.writeString(f1, """
                package com.acme;
                public class OrderService {
                    private final OrderGateway gw = new OrderGateway();
                    public void place() { gw.send(); }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(f2, """
                package com.acme;
                public class OrderGateway {
                    public void send() {}
                }
                """, StandardCharsets.UTF_8);

        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse").toString());
        LuceneGenerationStore luceneStore = new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        CallSiteIndexStore callSiteStoreSpy = spy(new CallSiteIndexStore(tempDir.resolve("callsites"), luceneStore));
        CallSiteExtractor extractorSpy = spy(new CallSiteExtractor());
        CodeGraphService mockGraphService = mock(CodeGraphService.class);
        StructuralEnrichmentService mockEnrichmentService = mock(StructuralEnrichmentService.class);
        RepositoryEnrichmentStateStore enrichmentStateStore = mock(RepositoryEnrichmentStateStore.class);

        Map<String, RepositoryEnrichmentState> recordedStates = new ConcurrentHashMap<>();
        doAnswer(inv -> {
            String rId = inv.getArgument(0);
            String sGen = inv.getArgument(1);
            recordedStates.put(rId, new RepositoryEnrichmentState(
                    rId, sGen, inv.getArgument(2), inv.getArgument(3), inv.getArgument(4), inv.getArgument(5),
                    null, EnrichmentStatus.ABSENT, null, null, null, null, java.time.Instant.now()));
            return null;
        }).when(enrichmentStateStore).recordStage1PublishedSafely(any(), any(), any(), any(), any(), any());
        doAnswer(inv -> {
            String rId = inv.getArgument(0);
            String sGen = inv.getArgument(1);
            recordedStates.put(rId, new RepositoryEnrichmentState(
                    rId, sGen, inv.getArgument(2), inv.getArgument(3), inv.getArgument(4), inv.getArgument(5),
                    inv.getArgument(6), EnrichmentStatus.ABSENT, null, null, null, null, java.time.Instant.now()));
            return null;
        }).when(enrichmentStateStore).recordStage1PublishedSafely(any(), any(), any(), any(), any(), any(), any());

        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser parser = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        DocumentConverter converter = new DocumentConverter();
        PackageSummaryGenerator summaryGen = new PackageSummaryGenerator();
        EmbeddingBudgetValidator budgetValidator = new EmbeddingBudgetValidator(be);

        EmbeddingQueue mockQueue = mock(EmbeddingQueue.class);
        when(mockQueue.getCapacity()).thenReturn(64);
        when(mockQueue.awaitJobCompletion(anyString(), any(Duration.class))).thenReturn(Set.of());
        when(mockQueue.getPersistedRecordIds(anyString())).thenReturn(Set.of());

        @SuppressWarnings("unchecked")
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(mock(EmbeddingModel.class));

        RepositoryManagementService mockRepoMgmt = mock(RepositoryManagementService.class);
        when(mockRepoMgmt.getRepositoryVectorIds(anyString())).thenReturn(Collections.emptySet());

        StreamingIndexingService streamingService = new StreamingIndexingService(
                parser, converter, budgetValidator, summaryGen,
                new LargeRepoIndexingConfig(), cc, mockQueue, modelProvider,
                mockRepoMgmt, mock(BatchEmbeddingHelper.class), null, luceneStore,
                extractorSpy, callSiteStoreSpy, mockGraphService, enrichmentStateStore);

        VectorStore vectorStore = mock(VectorStore.class);
        List<Document> denseStored = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            denseStored.addAll(inv.getArgument(0));
            return null;
        }).when(vectorStore).add(anyList());

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        IndexingServiceImpl normalIndexer = new IndexingServiceImpl(
                parser, converter, vectorStore, mock(GitService.class), jdbc,
                summaryGen, new IndexingStatisticsCalculator(), budgetValidator, cc,
                mockRepoMgmt, new RepositoryConcurrencyManager(), null, null,
                null, null, streamingService, luceneStore,
                extractorSpy, callSiteStoreSpy, mockGraphService, enrichmentStateStore, mockEnrichmentService);

        try {
            // 1. Default NORMAL pipeline
            int normalCount = normalIndexer.indexProject(project.toString(), "repo-s1-normal");
            assertTrue(normalCount >= 4);
            assertFalse(denseStored.isEmpty());
            assertTrue(luceneStore.getCurrentGeneration("repo-s1-normal").isPresent());
            assertEquals(EnrichmentStatus.ABSENT, recordedStates.get("repo-s1-normal").enrichmentStatus());
            assertFalse(callSiteStoreSpy.hasIndex("repo-s1-normal"));

            // 2. Default STREAMING pipeline
            int streamCount = streamingService.index("repo-s1-stream", project, List.of(f1, f2), "rev-s1");
            assertTrue(streamCount >= 4);
            assertTrue(luceneStore.getCurrentGeneration("repo-s1-stream").isPresent());
            assertEquals(EnrichmentStatus.ABSENT, recordedStates.get("repo-s1-stream").enrichmentStatus());
            assertFalse(callSiteStoreSpy.hasIndex("repo-s1-stream"));

            verifyNoInteractions(extractorSpy, mockGraphService, mockEnrichmentService);
            verify(callSiteStoreSpy, never()).stageGeneration(anyString(), any(), any(), any());
            verify(callSiteStoreSpy, never()).publishGeneration(any());
        } finally {
            callSiteStoreSpy.close();
            luceneStore.close();
        }
    }

    @Test
    @DisplayName("Section 25.3 no-graph isolation: DENSE, SPARSE, and HYBRID with graphEnabled=false never touch CallSiteIndexStore or CodeGraphService")
    void testSection253NoGraphIsolationAcrossDenseSparseAndHybrid() throws Exception {
        RetrievalConfig rc = new RetrievalConfig();
        rc.setIndexDir(tempDir.resolve("sparse-nograph").toString());
        rc.setSparseEnabled(true);
        rc.setGraphEnabled(false);
        rc.setCallSitesEnabled(true);

        LuceneGenerationStore luceneStore = new LuceneGenerationStore(
                rc, new LuceneDocumentMapper(), new LuceneQueryBuilder(rc));
        Document doc = new Document(
                "doc-1",
                "public void orchestrate() { gateway.send(); }",
                Map.of(
                        "repositoryId", "repo-nograph",
                        "filePath", "src/main/java/com/acme/OrderService.java",
                        "className", "OrderService",
                        "elementName", "orchestrate",
                        "type", "METHOD",
                        "chunkId", "com.acme.OrderService::CLASS::METHOD::orchestrate()"));
        var staged = luceneStore.stageGeneration("repo-nograph");
        staged.writeDocuments(List.of(doc));
        luceneStore.publishGeneration(staged);

        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc));

        CallSiteIndexStore mockCallSiteStore = mock(CallSiteIndexStore.class);
        CodeGraphService mockGraphService = mock(CodeGraphService.class);
        RepositoryEnrichmentStateStore mockStateStore = mock(RepositoryEnrichmentStateStore.class);
        when(mockStateStore.getEffectiveStatus(eq("repo-nograph"), anyString()))
                .thenReturn(EnrichmentStatus.READY);

        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        intentConfig.setSimilarityThreshold(0.0);

        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                vectorStore,
                mock(JdbcTemplate.class),
                new SymbolExtractor(),
                intentConfig,
                mock(ArchitectureContextBuilder.class),
                new ObjectMapper(),
                Runnable::run,
                luceneStore,
                new ReciprocalRankFusion(rc),
                rc,
                new VectorStoreConfig("public", "vector_store"),
                new EmbeddingQueueConfig(),
                mockCallSiteStore,
                mockGraphService,
                mockStateStore);

        RetrievalServiceImpl retrievalService = new RetrievalServiceImpl(
                new QueryIntentClassifier() {
                    @Override
                    public QueryIntent classify(String query) {
                        return QueryIntent.RELATIONSHIP;
                    }
                },
                selector,
                new RetrievalReranker(intentConfig),
                new SymbolExtractor(),
                intentConfig,
                rc);

        try {
            for (RetrievalStrategy strategy : List.of(
                    RetrievalStrategy.DENSE, RetrievalStrategy.SPARSE, RetrievalStrategy.HYBRID)) {
                RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                        "who calls OrderGateway", 5, "repo-nograph", ChatMode.AUTO, strategy);
                assertFalse(diag.documents().isEmpty(), "Expected documents for strategy " + strategy);
                assertTrue("DISABLED".equals(diag.graphStatus()) || diag.graphStatus() == null,
                        "Expected DISABLED/null graphStatus under no-graph for " + strategy + ", got: " + diag.graphStatus());
                boolean anyGraphOrCallSiteRoute = diag.documents().stream().anyMatch(d -> {
                    Object routes = d.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
                    return routes instanceof Collection<?> c
                            && (c.contains(RetrievalConstants.ROUTE_GRAPH)
                            || c.contains(RetrievalConstants.ROUTE_CALL_SITE));
                });
                assertFalse(anyGraphOrCallSiteRoute, "no-graph mode must emit zero graph/call-site routes for " + strategy);
            }

            verifyNoInteractions(mockGraphService, mockCallSiteStore);

            // Preserve AblationArm.A6 behavior: explicit callSitesEnabledOverride=true still allows call-site lookup on relationship query
            rc.setCallSitesEnabledOverride(true);
            try {
                CallSiteIndexStore.IndexInspection readyInspection = new CallSiteIndexStore.IndexInspection(
                        CallSiteIndexStore.IndexStatus.READY, "g1", staged.getGenerationName(), "rev1", 1, "now", 1, null);
                when(mockCallSiteStore.inspectRepository("repo-nograph")).thenReturn(readyInspection);
                when(mockCallSiteStore.search(eq("repo-nograph"), any(), anyInt()))
                        .thenReturn(CallSiteIndexStore.SearchResult.unavailable(null, readyInspection));
                retrievalService.retrieveWithDiagnostics(
                        "who calls OrderGateway", 5, "repo-nograph", ChatMode.AUTO, RetrievalStrategy.HYBRID);
                verify(mockCallSiteStore, atLeastOnce()).inspectRepository("repo-nograph");
                verifyNoInteractions(mockGraphService);
            } finally {
                rc.clearCallSitesEnabledOverride();
            }
        } finally {
            luceneStore.close();
        }
    }
}
