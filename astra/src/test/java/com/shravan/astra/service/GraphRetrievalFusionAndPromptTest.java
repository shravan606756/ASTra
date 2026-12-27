package com.shravan.astra.service;

import com.shravan.astra.model.graph.GraphCoherenceResult;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.model.graph.GraphTraversalOptions;
import com.shravan.astra.service.architecture.ArchitectureAnalyzer;
import com.shravan.astra.service.architecture.ArchitectureContextBuilder;
import com.shravan.astra.service.evaluation.RetrievalEvaluator;
import com.shravan.astra.service.retrieval.GraphEvidenceMerger;
import com.shravan.astra.service.retrieval.QueryIntentClassifier;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import com.shravan.astra.service.retrieval.RetrievalReranker;
import com.shravan.astra.service.retrieval.RetrievalStrategySelector;
import com.shravan.astra.service.retrieval.SymbolExtractor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.graph.*;
import com.shravan.astra.llm.PromptBuilder;
import com.shravan.astra.llm.PromptContextResult;
import com.shravan.astra.llm.PromptRouter;
import com.shravan.astra.llm.PromptTemplateLoader;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import com.shravan.astra.service.impl.RetrievalServiceImpl;
import com.shravan.astra.service.reranking.CrossEncoderReranker;
import com.shravan.astra.sparse.fusion.ReciprocalRankFusion;
import com.shravan.astra.sparse.mapper.LuceneDocumentMapper;
import com.shravan.astra.sparse.query.LuceneQueryBuilder;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Verifies:
 * - Graph disabled & empty-list equivalence with existing 2-list fusion & prompt behavior
 * - 3-list RRF score & reranker compatibility
 * - Stale generation & degraded branch handling
 * - Single query embedding & single semantic batch invocation across hybrid+graph+rerank
 * - Bounded graph & citation prompt rendering (20 docs, 16,000 rendered chars, tighter budgets,
 *   headings, source labels, unsplit triplets, no omitted-as-supplied, and ARCHITECTURE mode)
 */
class GraphRetrievalFusionAndPromptTest {

    @TempDir
    Path tempDir;

    private static Document doc(String id, String text, Map<String, Object> extraMeta) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("repositoryId", "repo-1");
        meta.put("type", "METHOD");
        meta.put("className", "Service");
        meta.put("elementName", id);
        meta.put("filePath", "src/main/java/com/acme/" + id + ".java");
        meta.put("startLine", 10);
        meta.put("endLine", 25);
        meta.put("chunkId", id);
        if (extraMeta != null) {
            meta.putAll(extraMeta);
        }
        return new Document(id, text, meta);
    }

    @Test
    @DisplayName("Disabled graph and empty graph lists produce identical results to 2-list RRF and prompt behavior")
    void testGraphDisabledAndEmptyListEquivalence() {
        Document d1 = new Document("id-1", "void a() {}", Map.of("type", "METHOD", "chunkId", "id-1"));
        Document d2 = new Document("id-2", "void b() {}", Map.of("type", "METHOD", "chunkId", "id-2"));
        Document s1 = new Document("id-2", "void b() {}", Map.of("type", "METHOD", "chunkId", "id-2"));
        Document s2 = new Document("id-3", "void c() {}", Map.of("type", "METHOD", "chunkId", "id-3"));
        Document g1 = new Document("id-4", "void d() {}", Map.of("type", "METHOD", "chunkId", "id-4"));

        RetrievalConfig enabledCfg = new RetrievalConfig();
        enabledCfg.setGraphEnabled(true);
        ReciprocalRankFusion enabledRrf = new ReciprocalRankFusion(enabledCfg);

        List<Document> twoList = enabledRrf.fuse(List.of(d1, d2), List.of(s1, s2), QueryIntent.METHOD, 10);
        List<Document> threeEmpty = enabledRrf.fuse(List.of(d1, d2), List.of(s1, s2), List.of(), QueryIntent.METHOD, 10);
        List<Document> threeNull = enabledRrf.fuse(List.of(d1, d2), List.of(s1, s2), null, QueryIntent.METHOD, 10);

        RetrievalConfig disabledCfg = new RetrievalConfig();
        disabledCfg.setGraphEnabled(false);
        ReciprocalRankFusion disabledRrf = new ReciprocalRankFusion(disabledCfg);
        List<Document> threeDisabled = disabledRrf.fuse(List.of(d1, d2), List.of(s1, s2), List.of(g1), QueryIntent.METHOD, 10);

        assertEquals(twoList.size(), threeEmpty.size());
        assertEquals(twoList.size(), threeNull.size());
        assertEquals(twoList.size(), threeDisabled.size());
        for (int i = 0; i < twoList.size(); i++) {
            assertEquals(twoList.get(i).getId(), threeEmpty.get(i).getId());
            assertEquals(twoList.get(i).getScore(), threeEmpty.get(i).getScore());
            assertEquals(twoList.get(i).getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE),
                    threeEmpty.get(i).getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
            assertEquals(twoList.get(i).getId(), threeDisabled.get(i).getId());
            assertEquals(twoList.get(i).getScore(), threeDisabled.get(i).getScore());
            assertEquals(twoList.get(i).getMetadata(), threeDisabled.get(i).getMetadata());
        }

        PromptBuilder pb = createPromptBuilder();
        PromptContextResult pTwo = pb.buildPromptContext("Explain b", twoList, "repo-1", QueryIntent.METHOD);
        PromptContextResult pEmpty = pb.buildPromptContext("Explain b", threeEmpty, "repo-1", QueryIntent.METHOD);
        assertEquals(pTwo.promptText(), pEmpty.promptText());
        assertEquals(pTwo.suppliedDocuments(), pEmpty.suppliedDocuments());
        assertEquals(pTwo.omittedDocuments(), pEmpty.omittedDocuments());
    }

    @Test
    @DisplayName("3-list RRF score, provenance, and RetrievalReranker score compatibility")
    void testThreeListFusionScoreAndRerankerCompatibility() {
        Document denseOnly = doc("d1", "void alpha() {}", Map.of());
        Document overlapAllThree = doc("shared", "void shared() {}", Map.of());
        Document graphOverlap = doc("shared", "void shared() {}", Map.of(
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.85,
                RetrievalConstants.METADATA_GRAPH_HOP, 1,
                RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("Controller.entry -[CALLS]-> Service.shared")
        ));
        Document graphOnly = doc("g1", "void neighbor() {}", Map.of(
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.7225,
                RetrievalConstants.METADATA_GRAPH_HOP, 2,
                RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of(
                        "Controller.entry -[CALLS]-> Service.shared",
                        "Service.shared -[CALLS]-> Service.neighbor"
                )
        ));

        RetrievalConfig cfg = new RetrievalConfig();
        cfg.setGraphEnabled(true);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(cfg);

        List<Document> fused = rrf.fuse(
                List.of(denseOnly, overlapAllThree),
                List.of(overlapAllThree),
                List.of(graphOverlap, graphOnly),
                QueryIntent.RELATIONSHIP,
                10
        );

        assertEquals(3, fused.size());
        Document top = fused.get(0);
        assertEquals("shared", top.getId());
        assertEquals(RetrievalConstants.PROVENANCE_DENSE_SPARSE_AND_GRAPH,
                top.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));
        double expectedRrf = cfg.getDenseWeight(QueryIntent.RELATIONSHIP) / 62.0
                + cfg.getSparseWeight(QueryIntent.RELATIONSHIP) / 61.0
                + cfg.getGraphWeight(QueryIntent.RELATIONSHIP) / 61.0;
        assertEquals(expectedRrf,
                ((Number) top.getMetadata().get(RetrievalConstants.METADATA_RRF_SCORE)).doubleValue(),
                1e-9);
        assertNotNull(top.getMetadata().get(RetrievalConstants.METADATA_GRAPH_RANK));
        assertNotNull(top.getMetadata().get(RetrievalConstants.METADATA_GRAPH_TRIPLETS));
        @SuppressWarnings("unchecked")
        Set<String> routes = (Set<String>) top.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        assertTrue(routes.containsAll(Set.of(RetrievalConstants.ROUTE_VECTOR, RetrievalConstants.ROUTE_SPARSE, RetrievalConstants.ROUTE_GRAPH)));

        Document gOnlyOut = fused.stream().filter(d -> "g1".equals(d.getId())).findFirst().orElseThrow();
        assertEquals(RetrievalConstants.PROVENANCE_GRAPH_ONLY,
                gOnlyOut.getMetadata().get(RetrievalConstants.METADATA_FUSION_PROVENANCE));

        // Verify RetrievalReranker consumes RRF & graph scores smoothly
        RetrievalReranker reranker = new RetrievalReranker(new IntentRetrievalConfig());
        List<Document> reranked = reranker.rerankWithSymbols(fused, QueryIntent.RELATIONSHIP, "shared", List.of("shared"), 5);
        assertEquals("shared", reranked.get(0).getId());
        assertEquals(3, reranked.size());
    }

    @Test
    @DisplayName("Stale generation, degraded branch behavior, single embedding, and single semantic batch")
    void testStaleDegradedAndSingleEmbeddingSingleSemanticBatch() throws Exception {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setSparseEnabled(true);
        retConfig.setGraphEnabled(true);
        retConfig.setGraphWeight(QueryIntent.METHOD, 0.4);
        retConfig.setIndexDir(tempDir.resolve("sparse-pipeline").toString());
        LuceneGenerationStore lucene = new LuceneGenerationStore(retConfig, new LuceneDocumentMapper(), new LuceneQueryBuilder(retConfig));

        String repo = "pipeline-repo";
        var sparseSess = lucene.stageGeneration(repo);
        String liveGen = sparseSess.getGenerationName();
        Document seedDoc = doc("seed-1", "void entry() { service.work(); }", Map.of(
                RetrievalConstants.METADATA_GENERATION_ID, liveGen,
                "elementName", "entry",
                "className", "Controller"
        ));
        sparseSess.writeDocuments(List.of(seedDoc));
        lucene.publishGeneration(sparseSess);

        Document graphNeighborDoc = doc("graph-1", "void work() {}", Map.of(
                "repositoryId", repo,
                RetrievalConstants.METADATA_GENERATION_ID, liveGen,
                "elementName", "work",
                "className", "Service"
        ));

        // 1. Stale generation graph outcome -> graceful fallback to dense+sparse without graph docs
        CodeGraphService staleGraphService = mock(CodeGraphService.class);
        when(staleGraphService.expandConnectedNodes(eq(repo), any(), any(), any(GraphTraversalOptions.class)))
                .thenReturn(new CodeGraphService.GraphRetrievalOutcome(
                        GraphCoherenceResult.mismatch("old-gen-0", liveGen, "Stale graph generation old-gen-0"),
                        List.of(), List.of()));

        AtomicInteger vectorSearchCalls = new AtomicInteger(0);
        VectorStore countingVectorStore = new VectorStore() {
            @Override public void add(List<Document> documents) {}
            @Override public void delete(List<String> idList) {}
            @Override public void delete(Filter.Expression filterExpression) {}
            @Override public List<Document> similaritySearch(SearchRequest request) {
                vectorSearchCalls.incrementAndGet();
                return List.of(seedDoc);
            }
        };

        JdbcTemplate neighborJdbc = new JdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, PreparedStatementSetter pss, RowMapper<T> rowMapper) {
                return List.of();
            }
        };

        RetrievalStrategySelector staleSelector = new RetrievalStrategySelector(
                countingVectorStore, neighborJdbc, new SymbolExtractor(), new IntentRetrievalConfig(),
                new ArchitectureContextBuilder(neighborJdbc), new ObjectMapper(), null,
                lucene, new ReciprocalRankFusion(retConfig), retConfig, null, null, null, staleGraphService);

        List<Document> staleRes = staleSelector.retrieve("entry", QueryIntent.METHOD, repo, RetrievalStrategy.HYBRID);
        assertEquals(1, vectorSearchCalls.get(), "Exactly one embedding/vector search call per query");
        assertEquals("GENERATION_MISMATCH", staleSelector.getLastGraphOutcome(repo).coherence().status());
        assertFalse(staleRes.isEmpty());
        assertEquals("seed-1", staleRes.get(0).getId());

        // 2. Degraded dense branch + coherent graph -> preserves STATUS_DEGRADED_DENSE_FAILED & still fuses graph
        CodeGraphService coherentGraphService = mock(CodeGraphService.class);
        GraphTraversalHit hit = new GraphTraversalHit(
                "graph-1", 0.85, 1, null, List.of("Controller.entry -[CALLS]-> Service.work"));
        when(coherentGraphService.expandConnectedNodes(eq(repo), any(), any(), any(GraphTraversalOptions.class)))
                .thenReturn(new CodeGraphService.GraphRetrievalOutcome(
                        GraphCoherenceResult.coherent("graph-gen-live", liveGen),
                        List.of("graph-1"), List.of(hit)));

        VectorStore failingVectorStore = mock(VectorStore.class);
        when(failingVectorStore.similaritySearch(any(SearchRequest.class)))
                .thenThrow(new RuntimeException("pgvector offline"));

        JdbcTemplate workingJdbc = mock(JdbcTemplate.class);
        when(workingJdbc.query(anyString(), any(Object[].class), any(RowMapper.class)))
                .thenAnswer(inv -> {
                    String sql = inv.getArgument(0);
                    Object[] params = inv.getArgument(1);
                    if (sql != null && sql.contains("code_graph_nodes") && params != null && params.length >= 4
                            && params[0] instanceof String[] hitIds && Arrays.asList(hitIds).contains("graph-1")
                            && repo.equals(params[1]) && repo.equals(params[2]) && "graph-gen-live".equals(params[3])) {
                        return List.of(graphNeighborDoc);
                    }
                    return List.of();
                });
        when(workingJdbc.query(anyString(), any(RowMapper.class), any()))
                .thenReturn(List.of());

        RetrievalStrategySelector degradedSelector = new RetrievalStrategySelector(
                failingVectorStore, workingJdbc, new SymbolExtractor(), new IntentRetrievalConfig(),
                new ArchitectureContextBuilder(workingJdbc), new ObjectMapper(), null,
                lucene, new ReciprocalRankFusion(retConfig), retConfig, null, null, null, coherentGraphService);

        List<Document> degradedRes = degradedSelector.retrieve("entry", QueryIntent.METHOD, repo, RetrievalStrategy.HYBRID);
        assertTrue(degradedRes.stream().anyMatch(d -> "graph-1".equals(d.getId())));
        assertEquals(RetrievalConstants.STATUS_DEGRADED_DENSE_FAILED,
                degradedRes.get(0).getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_STATUS));

        // 3. One embedding + one semantic batch end-to-end through RetrievalServiceImpl + CrossEncoderReranker
        vectorSearchCalls.set(0);
        AtomicInteger semanticBatchCalls = new AtomicInteger(0);
        AtomicInteger semanticBatchSize = new AtomicInteger(0);
        Set<String> capturedBatchIds = new LinkedHashSet<>();
        RetrievalReranker heuristicReranker = new RetrievalReranker(new IntentRetrievalConfig());
        CrossEncoderReranker countingCrossEncoder = new CrossEncoderReranker(
                heuristicReranker, true, "unused.onnx", "unused.json", 512, 10) {
            @Override
            protected synchronized boolean ensureInitialized() {
                return true;
            }

            @Override
            protected float[] scoreBatch(String query, List<Document> docs) {
                semanticBatchCalls.incrementAndGet();
                semanticBatchSize.set(docs.size());
                capturedBatchIds.clear();
                for (Document d : docs) {
                    capturedBatchIds.add(d.getId());
                }
                float[] scores = new float[docs.size()];
                for (int i = 0; i < docs.size(); i++) {
                    scores[i] = 10.0f - i;
                }
                return scores;
            }
        };

        RetrievalStrategySelector healthySelector = new RetrievalStrategySelector(
                countingVectorStore, workingJdbc, new SymbolExtractor(), new IntentRetrievalConfig(),
                new ArchitectureContextBuilder(workingJdbc), new ObjectMapper(), null,
                lucene, new ReciprocalRankFusion(retConfig), retConfig, null, null, null, coherentGraphService);

        RetrievalServiceImpl retrievalService = new RetrievalServiceImpl(
                new QueryIntentClassifier(),
                healthySelector,
                heuristicReranker,
                new SymbolExtractor(),
                new IntentRetrievalConfig(),
                retConfig,
                List.of(heuristicReranker, countingCrossEncoder)
        );

        RetrievalService.RetrievalDiagnostics diag = retrievalService.retrieveWithDiagnostics(
                "How does entry call work", 5, repo, ChatMode.EXPLAIN_METHOD, RetrievalStrategy.HYBRID, "cross-encoder");

        assertEquals(1, vectorSearchCalls.get(), "Must embed query once");
        assertEquals(1, semanticBatchCalls.get(), "Must run exactly one semantic cross-encoder batch");
        assertTrue(semanticBatchSize.get() >= 2, "Semantic batch must contain both seed and graph documents");
        assertTrue(capturedBatchIds.contains("seed-1"), "scoreBatch must receive seed-1");
        assertTrue(capturedBatchIds.contains("graph-1"), "scoreBatch must receive graph-1");
        assertEquals("COHERENT", diag.graphStatus());
        assertEquals("cross-encoder", diag.actualReranker());
        assertTrue(diag.documents().stream().anyMatch(d ->
                d.getMetadata().containsKey(RetrievalConstants.METADATA_GRAPH_TRIPLETS)));

        lucene.close();
    }

    @Test
    @DisplayName("Graph prompts enforce <= 20 docs, <= 16,000 rendered chars, unsplit triplets, source labels, and omitted accuracy")
    void testGraphPromptLimitsTripletsAndCitationsIncludingArchitectureMode() throws Exception {
        PromptBuilder pb = createPromptBuilder();

        // 1. 25 graph documents with > 16,000 chars total -> capped <= 20 docs AND rendered context <= 16,000 chars
        List<Document> manyGraphDocs = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            String triplet = "Caller" + i + ".run -[CALLS]-> Target" + i + ".exec";
            manyGraphDocs.add(doc("G" + i, "X".repeat(900), Map.of(
                    "type", i == 0 ? "CLASS" : "METHOD",
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH),
                    RetrievalConstants.METADATA_GRAPH_SCORE, 0.9 - (i * 0.01),
                    RetrievalConstants.METADATA_GRAPH_HOP, (i % 2) + 1,
                    RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of(triplet)
            )));
        }

        PromptContextResult defaultRes = pb.buildPromptContext(
                "Explain call graph", manyGraphDocs, "repo-1", QueryIntent.RELATIONSHIP, true);

        assertTrue(defaultRes.suppliedDocuments().size() <= 20, "Must enforce max 20 documents");
        String renderedCtx = extractRenderedContext(defaultRes.promptText());
        assertTrue(renderedCtx.length() <= 16_000, "Rendered context must be <= 16,000 chars, was " + renderedCtx.length());
        assertTrue(renderedCtx.contains("=== RELEVANT CLASSES ===") || renderedCtx.contains("=== RELEVANT METHODS ==="));
        assertTrue(renderedCtx.contains("=== CODE GRAPH RELATIONSHIPS ==="));
        assertTrue(renderedCtx.contains("Source: src/main/java/com/acme/G0.java:10-25#G0"));
        assertTrue(defaultRes.promptText().contains("[cite: path/File.java:start-end#Symbol]"));

        // Ensure zero omitted docs or their exclusive triplets appear in supplied/rendered prompt
        Set<Document> suppliedSet = Collections.newSetFromMap(new IdentityHashMap<>());
        suppliedSet.addAll(defaultRes.suppliedDocuments());
        for (Document omitted : defaultRes.omittedDocuments()) {
            assertFalse(suppliedSet.contains(omitted), "Omitted document must not be reported as supplied");
            assertFalse(renderedCtx.contains("Caller" + omitted.getId().substring(1) + ".run"),
                    "Omitted document triplet must not leak into rendered context");
        }
        assertEquals(manyGraphDocs.size(), defaultRes.suppliedDocuments().size() + defaultRes.omittedDocuments().size());

        // Every triplet line rendered under === CODE GRAPH RELATIONSHIPS === is complete (no mid-line split)
        String[] lines = renderedCtx.split("\n");
        for (String line : lines) {
            if (line.startsWith("- Caller")) {
                assertTrue(line.matches("- Caller\\d+\\.run -\\[CALLS\\]-> Target\\d+\\.exec"),
                        "Triplet line must never be split: " + line);
            }
        }

        // 2. Honor tighter configured limits and reservedResponseSize (e.g., maxDocs=5, maxContextSize=2500, reserve=500 -> 2000)
        PromptBuilder tightPb = createPromptBuilder();
        setField(tightPb, "maxContextDocuments", 5);
        setField(tightPb, "maxContextSize", 2500);
        setField(tightPb, "reservedResponseSize", 500);

        PromptContextResult tightRes = tightPb.buildPromptContext(
                "Explain flow", manyGraphDocs, "repo-1", QueryIntent.METHOD, false);
        assertTrue(tightRes.suppliedDocuments().size() <= 5);
        String tightCtx = extractRenderedContext(tightRes.promptText());
        assertTrue(tightCtx.length() <= 2000, "Tighter budget (2500 - 500 = 2000) must be enforced, got " + tightCtx.length());
        assertEquals(manyGraphDocs.size(), tightRes.suppliedDocuments().size() + tightRes.omittedDocuments().size());

        // 3. Unsplit triplet check on tight budget when a single doc has many triplets exceeding budget
        PromptBuilder tripletPb = createPromptBuilder();
        setField(tripletPb, "maxContextSize", 1100);
        setField(tripletPb, "reservedResponseSize", 200); // 900 budget
        List<String> longTriplets = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            longTriplets.add("Node" + i + ".alpha -[CALLS]-> Node" + (i + 1) + ".beta");
        }
        Document heavyTripletDoc = doc("Heavy", "void heavy() {}", Map.of(
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH),
                RetrievalConstants.METADATA_GRAPH_SCORE, 0.9,
                RetrievalConstants.METADATA_GRAPH_TRIPLETS, longTriplets
        ));
        PromptContextResult heavyRes = tripletPb.buildPromptContext(
                "Explain heavy", List.of(heavyTripletDoc), "repo-1", QueryIntent.METHOD, false);
        assertTrue(heavyRes.suppliedDocuments().stream().anyMatch(d -> "Heavy".equals(d.getId())),
                "Heavy document must be supplied in tight-budget fallback");
        String heavyCtx = extractRenderedContext(heavyRes.promptText());
        assertTrue(heavyCtx.length() <= 900 && !heavyCtx.isEmpty());
        int renderedNodeTripletLines = 0;
        for (String line : heavyCtx.split("\n")) {
            if (line.startsWith("- Node")) {
                assertTrue(line.matches("- Node\\d+\\.alpha -\\[CALLS\\]-> Node\\d+\\.beta"),
                        "Overflowed triplet list must stop cleanly on line boundary without splitting: " + line);
                renderedNodeTripletLines++;
            }
        }
        assertTrue(renderedNodeTripletLines >= 1 && renderedNodeTripletLines < 20,
                "Expected at least 1 and fewer than 20 complete rendered triplet lines, got " + renderedNodeTripletLines);
        assertEquals(renderedNodeTripletLines, heavyRes.renderedTriplets().size());

        // Evaluator must credit only the rendered triplets on single-document tight-budget fallback
        var expectedHeavyEdges = List.of(
                new com.shravan.astra.model.benchmark.ExpectedEdgeDefinition(
                        "Node0.alpha", "CALLS", "Node1.beta"),
                new com.shravan.astra.model.benchmark.ExpectedEdgeDefinition(
                        "Node19.alpha", "CALLS", "Node20.beta"));
        var tightEdgeMetrics = new RetrievalEvaluator().evaluateSuppliedAndEdges(
                heavyRes.suppliedDocuments(), heavyRes.renderedTriplets(), List.of(), expectedHeavyEdges);
        assertEquals(0.5, tightEdgeMetrics.edgeRecall(), 1e-6,
                "Only the rendered subset of edges should receive recall credit");

        // 4. ARCHITECTURE mode with graph docs + citations + FIELD exclusion + strict char limit
        List<Document> archDocs = new ArrayList<>();
        archDocs.add(doc("PKG", "package summary", Map.of(
                "type", "PACKAGE",
                "packageName", "com.acme",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH),
                RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("AppController.go -[CALLS]-> OrderService.place")
        )));
        archDocs.add(doc("FLD", "private int count;", Map.of(
                "type", "FIELD",
                "elementName", "count",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH),
                RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("ExcludedField -[CALLS]-> NeverRendered")
        )));
        for (int i = 0; i < 10; i++) {
            archDocs.add(doc("Cls" + i, "public class Cls" + i + " { " + "A".repeat(400) + " }", Map.of(
                    "type", "CLASS",
                    "className", "Cls" + i,
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH),
                    RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.of("Cls" + i + ".init -[EXTENDS]-> BaseCls.init")
            )));
        }

        PromptBuilder archPb = createPromptBuilder();
        setField(archPb, "maxContextSize", 3200);
        setField(archPb, "reservedResponseSize", 400); // 2800 rendered context budget
        PromptContextResult archRes = archPb.buildPromptContext(
                "Explain architecture", archDocs, "repo-1", ChatMode.ARCHITECTURE, true);

        String archCtx = extractRenderedContext(archRes.promptText());
        assertTrue(archCtx.length() <= 2800, "Architecture graph context must obey tight 2800-char limit, got " + archCtx.length());
        assertTrue(archRes.promptText().contains("[cite: path/File.java:start-end#Symbol]"));
        assertTrue(archCtx.contains("=== SOURCE LOCATIONS ==="));
        assertTrue(archCtx.contains("=== CODE GRAPH RELATIONSHIPS ==="));
        assertFalse(archCtx.contains("NeverRendered"), "Excluded FIELD triplets must never appear in architecture prompt");
        assertTrue(archRes.suppliedDocuments().stream().noneMatch(d -> "FLD".equals(d.getId())));
        assertTrue(archRes.omittedDocuments().stream().anyMatch(d -> "FLD".equals(d.getId())));
        assertEquals(archDocs.size(), archRes.suppliedDocuments().size() + archRes.omittedDocuments().size());
    }

    @Test
    @DisplayName("Validates overload preservation in ArchitectureContext, {{repository}} substitution order, zero-weight degraded fallback, and overload ambiguity fix")
    void testOverloadsStatsCachingPlaceholderOrderAndRrfDisambiguation() {
        // 1. Overloads with same span but distinct chunkIds stay distinct in ArchitectureContext
        Document ov1 = doc("ov-1", "void handle(String s) {}", Map.of(
                "filePath", "src/main/java/com/acme/Svc.java",
                "type", "METHOD",
                "startLine", 10,
                "endLine", 12,
                "chunkId", "com.acme.Svc::METHOD::handle(java.lang.String)"
        ));
        Document ov2 = doc("ov-2", "void handle(Integer i) {}", Map.of(
                "filePath", "src/main/java/com/acme/Svc.java",
                "type", "METHOD",
                "startLine", 10,
                "endLine", 12,
                "chunkId", "com.acme.Svc::METHOD::handle(java.lang.Integer)"
        ));
        var archCtx = new com.shravan.astra.model.architecture.ArchitectureContext("repo-1");
        archCtx.setOrchestrationMethods(List.of(ov1, ov2));
        assertEquals(2, archCtx.toFlatDocumentList().size());

        // 2. Placeholder replacement order: literal {{repository}} inside code must not be rewritten after context insertion
        PromptBuilder pb = createPromptBuilder();
        Document literalPlaceholderDoc = doc("lit-1", "String t = \"{{repository}}\";", Map.of(
                "repositoryId", "my-repo",
                "filePath", "src/main/java/com/acme/Literal.java",
                "type", "METHOD",
                "startLine", 1,
                "endLine", 3,
                "graphScore", 0.9
        ));
        PromptContextResult litPrompt = pb.buildPromptContext(
                "Explain", List.of(literalPlaceholderDoc), "my-repo", QueryIntent.METHOD, false);
        assertTrue(litPrompt.promptText().contains("{{repository}}"),
                "{{repository}} inside supplied code context must stay literal and unexpanded");

        // 3. ReciprocalRankFusion null intent overload disambiguation + fuseWithGraph
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(new RetrievalConfig());
        List<Document> nullIntentFused = rrf.fuse(List.of(ov1), List.of(ov2), null, 10);
        assertEquals(2, nullIntentFused.size());
        assertEquals(3, rrf.fuseWithGraph(List.of(ov1), List.of(ov2), List.of(literalPlaceholderDoc), 10).size());

        // 4. RetrievalEvaluator whole-identifier + owner checks and edge-only summary

        RetrievalEvaluator eval = new RetrievalEvaluator();
        Document sigDoc = doc("sig-target", "public class Service {\n    public void target();\n}", Map.of(
                "filePath", "src/main/java/com/acme/Service.java",
                "className", "Service",
                "startLine", 1,
                "endLine", 3,
                "signatureOnly", true
        ));
        var gtGet = new com.shravan.astra.model.benchmark.RelevantChunkDefinition(
                "src/main/java/com/acme/Service.java", "Service.get()", 1, 3, 2);
        gtGet.setSignatureOnly(true);
        assertFalse(eval.matchesShownSpanSignatureOnly(sigDoc, gtGet),
                "Target 'get' must not substring-match 'public void target();'");
        var gtWork = new com.shravan.astra.model.benchmark.RelevantChunkDefinition(
                "src/main/java/com/acme/Service.java", "Service#target()", 1, 3, 2);
        gtWork.setSignatureOnly(true);
        assertTrue(eval.matchesShownSpanSignatureOnly(sigDoc, gtWork));
        var gtWrongOwner = new com.shravan.astra.model.benchmark.RelevantChunkDefinition(
                "src/main/java/com/acme/Service.java", "Other.target()", 1, 3, 2);
        gtWrongOwner.setSignatureOnly(true);
        assertFalse(eval.matchesShownSpanSignatureOnly(sigDoc, gtWrongOwner));

        // 5. Edge-only query publishes edgePrecision and edgeRecall even when annotated chunk GT count is 0
        var edgeOnlyQm = new com.shravan.astra.dto.response.QueryBenchmarkResultDTO.QueryQualityMetricsDTO();
        edgeOnlyQm.setEdgePrecision(0.75);
        edgeOnlyQm.setEdgeRecall(0.5);
        var edgeOnlyResult = new com.shravan.astra.dto.response.QueryBenchmarkResultDTO(
                "Q-edge", "q", "Cat", "RELATIONSHIP", "RELATIONSHIP", true, "SUCCESS", null,
                List.of(), edgeOnlyQm, null);
        edgeOnlyResult.setHasGroundTruth(false);
        var failedChunkGt = new com.shravan.astra.dto.response.QueryBenchmarkResultDTO(
                "Q-fail", "q2", "Cat", "METHOD", "METHOD", true, "FAILED", "err", List.of(), null, null);
        failedChunkGt.setHasGroundTruth(true);
        var edgeSummary = eval.aggregateSummary(List.of(failedChunkGt, edgeOnlyResult), 10L, 0);
        assertEquals(0.75, edgeSummary.getEdgePrecision(), 1e-6);
        assertEquals(0.5, edgeSummary.getEdgeRecall(), 1e-6);
    }

    @Test
    @DisplayName("Architecture prompt prefix shrinking caches repository statistics once per repository ID")
    void testArchitectureStatsCachedPerDistinctRepoAcrossPrefixLoop() throws Exception {
        AtomicInteger packageCountQueries = new AtomicInteger(0);
        AtomicInteger repoStatsQueries = new AtomicInteger(0);
        JdbcTemplate countingJdbc = new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T queryForObject(String sql, Object[] args, Class<T> requiredType) {
                packageCountQueries.incrementAndGet();
                return requiredType == Integer.class ? (T) Integer.valueOf(1) : null;
            }

            @Override
            public void query(String sql, Object[] args, org.springframework.jdbc.core.RowCallbackHandler rch) {
                repoStatsQueries.incrementAndGet();
            }

            @Override
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                return List.of();
            }
        };

        PromptBuilder pb = new PromptBuilder(
                new PromptRouter(),
                new PromptTemplateLoader(new DefaultResourceLoader()),
                new ArchitectureContextBuilder(countingJdbc),
                new ArchitectureAnalyzer());
        setField(pb, "maxContextSize", 1050);
        setField(pb, "reservedResponseSize", 200);

        // Multiple classes exceed the 850-char rendered architecture budget together, forcing multiple prefix attempts.
        List<Document> docs = List.of(
                doc("c1", "public class ComponentAlpha {}", Map.of(
                        "type", "CLASS", "repositoryId", "repo-cache-a", "className", "ComponentAlphaServiceImpl",
                        "graphScore", 0.9)),
                doc("c2", "public class ComponentBeta {}", Map.of(
                        "type", "CLASS", "repositoryId", "repo-cache-a", "className", "ComponentBetaServiceImpl")),
                doc("c3", "public class ComponentGamma {}", Map.of(
                        "type", "CLASS", "repositoryId", "repo-cache-a", "className", "ComponentGammaServiceImpl")),
                doc("c4", "public class ComponentDelta {}", Map.of(
                        "type", "CLASS", "repositoryId", "repo-cache-a", "className", "ComponentDeltaServiceImpl")),
                doc("c5", "public class ComponentEpsilon {}", Map.of(
                        "type", "CLASS", "repositoryId", "repo-cache-a", "className", "ComponentEpsilonServiceImpl"))
        );

        PromptContextResult result = pb.buildPromptContext(
                "Describe the architecture", docs, "repo-cache-a", QueryIntent.ARCHITECTURE, false);

        assertFalse(result.suppliedDocuments().isEmpty());
        assertFalse(result.omittedDocuments().isEmpty(),
                "At least one prefix shrink iteration should occur under the 850-char context budget");
        assertEquals(1, packageCountQueries.get(),
                "Package count SQL must execute only once per repository ID across prefix loop attempts");
        assertEquals(1, repoStatsQueries.get(),
                "Repository statistics SQL must execute only once per repository ID across prefix loop attempts");
    }

    @Test
    @DisplayName("GenerationBenchmarkRunner averages prompt tokens over prompt-specific count and single graph pass excludes 2-hop C")
    void testPromptTokenCountSeparationAndSingleHopGraphExpansion() {
        PromptBuilder pb = createPromptBuilder();
        AtomicInteger callSeq = new AtomicInteger(0);
        com.shravan.astra.llm.LLMClient tokenLlm =
                new com.shravan.astra.llm.LLMClient(null) {
                    @Override
                    public com.shravan.astra.llm.LLMResponse generateWithUsage(
                            String prompt, org.springframework.ai.chat.prompt.ChatOptions options) {
                        int n = callSeq.incrementAndGet();
                        if (prompt.contains("CLAIM VERIFICATION") || prompt.contains("INLINE CITATIONS")) {
                            return new com.shravan.astra.llm.LLMResponse(
                                    "{\"claims\":[{\"claim\":\"ok\",\"verdict\":\"SUPPORTED\"}],\"relevancyRating\":5,\"correctnessRating\":5,\"citationVerdicts\":[]}",
                                    50, 20, 5L, "judge-m");
                        }
                        if (n == 1) {
                            return new com.shravan.astra.llm.LLMResponse("Ans 1", 100, 40, 10L, "gen-m");
                        }
                        // Completion-only response (promptTokens == null, completionTokens == 30)
                        return new com.shravan.astra.llm.LLMResponse("Ans 2", null, 30, 10L, "gen-m");
                    }
                };
        var tplLoader = new PromptTemplateLoader(new DefaultResourceLoader());
        var retry = new com.shravan.astra.service.evaluation.generation.LlmRetryHelper(1, 0, 1.0, 0, 0);
        var genRunner = new com.shravan.astra.service.evaluation.generation.GenerationBenchmarkRunner(
                pb, tokenLlm, retry,
                new com.shravan.astra.service.evaluation.citation.CitationParser(),
                new com.shravan.astra.service.evaluation.citation.CitationValidator(),
                new com.shravan.astra.service.evaluation.citation.CitationMetricsCalculator(),
                new com.shravan.astra.service.evaluation.generation.GenerationEvaluator(tokenLlm, retry, tplLoader),
                10);
        var bq1 = new com.shravan.astra.model.benchmark.BenchmarkQueryDefinition("Q1", "q1", "M", "repo", "METHOD", List.of(), null, List.of());
        var bq2 = new com.shravan.astra.model.benchmark.BenchmarkQueryDefinition("Q2", "q2", "M", "repo", "METHOD", List.of(), null, List.of());
        var qr1 = new com.shravan.astra.dto.response.QueryBenchmarkResultDTO("Q1", "q1", "M", "METHOD", "METHOD", true, "SUCCESS", null, List.of(), null, null);
        var qr2 = new com.shravan.astra.dto.response.QueryBenchmarkResultDTO("Q2", "q2", "M", "METHOD", "METHOD", true, "SUCCESS", null, List.of(), null, null);
        var req = new com.shravan.astra.dto.request.BenchmarkRequest("repo", "s", 5, "HYBRID", false);
        req.setEvaluateGeneration(true);
        var genSum = genRunner.runGenerationEvaluation(List.of(
                new com.shravan.astra.service.evaluation.generation.GenerationBenchmarkRunner.RetainedBenchmarkQuery(bq1, qr1, List.of(), QueryIntent.METHOD, "repo"),
                new com.shravan.astra.service.evaluation.generation.GenerationBenchmarkRunner.RetainedBenchmarkQuery(bq2, qr2, List.of(), QueryIntent.METHOD, "repo")),
                req, null);
        assertEquals(100.0, genSum.getAveragePromptTokens(), 1e-6,
                "Average prompt tokens must divide by prompt-specific observation count (1), not total-token count (2)");
    }

    @Test
    @DisplayName("Default RetrievalConfig disables graph expansion for CLASS/METHOD/SEARCH while keeping WORKFLOW/RELATIONSHIP/DESIGN/ARCHITECTURE active")
    void testDefaultIntentGraphGatingSingleEntityVsMultiHop() {
        String repo = "intent-gate-repo";
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setGraphEnabled(true);
        retConfig.setSparseEnabled(false);

        Document docA = doc("doc-a", "class OrderService { void process() {} }",
                Map.of("repositoryId", repo, "type", "CLASS", "chunkId", "CA"));
        VectorStore vs = mock(VectorStore.class);
        when(vs.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(docA));

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(Object[].class), any(RowMapper.class))).thenReturn(List.of());
        when(jdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(List.of());

        CodeGraphService mockGraph = mock(CodeGraphService.class);
        when(mockGraph.expandConnectedNodes(eq(repo), any(), any(), any(GraphTraversalOptions.class)))
                .thenReturn(new CodeGraphService.GraphRetrievalOutcome(
                        GraphCoherenceResult.coherent("g1", "g1"), List.of(), List.of()));

        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                vs, jdbc, new SymbolExtractor(), new IntentRetrievalConfig(),
                new ArchitectureContextBuilder(jdbc), new ObjectMapper(), Runnable::run,
                null, new ReciprocalRankFusion(retConfig), retConfig, null, null, null, mockGraph);

        for (QueryIntent singleEntity : List.of(QueryIntent.CLASS, QueryIntent.METHOD, QueryIntent.SEARCH)) {
            org.mockito.Mockito.clearInvocations(mockGraph);
            RetrievalStrategySelector.RetrievalOutcome outcome = selector.retrieveWithOutcome(
                    "how does system handle flow", singleEntity, repo, RetrievalStrategy.HYBRID);
            org.mockito.Mockito.verify(mockGraph, never()).expandConnectedNodes(any(), any(), any(), any());
            assertNotNull(outcome.graphOutcome());
            assertEquals("SKIPPED_BY_INTENT", outcome.graphOutcome().coherence().status(),
                    "Single-entity intent " + singleEntity + " must record SKIPPED_BY_INTENT");
        }

        for (QueryIntent multiHop : List.of(
                QueryIntent.WORKFLOW, QueryIntent.RELATIONSHIP, QueryIntent.DESIGN, QueryIntent.ARCHITECTURE)) {
            org.mockito.Mockito.clearInvocations(mockGraph);
            assertTrue(retConfig.getGraphWeight(multiHop) > 0.0,
                    "Multi-hop intent " + multiHop + " must retain positive graph weight");
            RetrievalStrategySelector.RetrievalOutcome outcome = selector.retrieveWithOutcome(
                    "how does checkout workflow coordinate payment", multiHop, repo, RetrievalStrategy.HYBRID);
            org.mockito.Mockito.verify(mockGraph, times(1)).expandConnectedNodes(eq(repo), any(), any(), any());
            assertEquals("COHERENT", outcome.graphOutcome().coherence().status());
        }
    }

    @Test
    @DisplayName("3-list RRF followed by diversity reranking admits graph collaborators in top-10 despite 60 anchor-class helpers")
    void testThreeListFusionAndRerankerAdmitGraphCollaboratorsDespiteAnchorSaturation() {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setGraphEnabled(true);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(retConfig);

        List<Document> dense = new ArrayList<>();
        List<Document> sparse = new ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            Document d = doc("anchor-" + i, "void helper" + i + "() {}", Map.of(
                    "className", "LexicalPreservingPrinter",
                    "packageName", "com.github.javaparser.printer.lexicalpreservation",
                    "elementName", "helper" + i,
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.90 - (i * 0.005)));
            dense.add(d);
            sparse.add(d);
        }

        List<Document> graph = List.of(
                doc("collab-csm", "class ConcreteSyntaxModel {}", Map.of(
                        "type", "CLASS",
                        "className", "ConcreteSyntaxModel",
                        "packageName", "com.github.javaparser.printer",
                        "elementName", "ConcreteSyntaxModel",
                        RetrievalConstants.METADATA_GRAPH_SCORE, 0.85,
                        RetrievalConstants.METADATA_GRAPH_HOP, 1)),
                doc("collab-dpp", "class DefaultPrettyPrinter {}", Map.of(
                        "type", "CLASS",
                        "className", "DefaultPrettyPrinter",
                        "packageName", "com.github.javaparser.printer",
                        "elementName", "DefaultPrettyPrinter",
                        RetrievalConstants.METADATA_GRAPH_SCORE, 0.72,
                        RetrievalConstants.METADATA_GRAPH_HOP, 1))
        );

        List<Document> fused = rrf.fuse(dense, sparse, graph, QueryIntent.WORKFLOW, 80);

        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        intentConfig.setDiversityEnabled(true);
        intentConfig.setMaxSiblingChunks(2);
        intentConfig.setMaxClassHelperChunks(3);
        intentConfig.setMaxGraphEvidenceSlots(5);
        RetrievalReranker reranker = new RetrievalReranker(intentConfig);

        List<Document> top10 = reranker.rerankWithSymbols(
                fused, QueryIntent.WORKFLOW, "LexicalPreservingPrinter", List.of("LexicalPreservingPrinter"), 10);
        assertEquals(10, top10.size());
        List<String> top10Ids = top10.stream().map(Document::getId).toList();
        assertTrue(top10Ids.contains("collab-csm"), "Expected collab-csm in top-10: " + top10Ids);
        assertTrue(top10Ids.contains("collab-dpp"), "Expected collab-dpp in top-10: " + top10Ids);

        List<Document> top50 = reranker.rerankWithSymbols(
                fused, QueryIntent.WORKFLOW, "LexicalPreservingPrinter", List.of("LexicalPreservingPrinter"), 50);
        List<String> top50Ids = top50.stream().map(Document::getId).toList();
        assertTrue(top50Ids.contains("collab-csm"));
        assertTrue(top50Ids.contains("collab-dpp"));
    }

    @Test
    @DisplayName("(b) WORKFLOW calibrated graphWeight (0.30 < sparseWeight 0.40) never displaces rank 5-10 consensus hits past rank 10")
    void testWorkflowConsensusRank5To10NotDisplacedByLowerConfidenceGraphOnlyNeighbors() {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setGraphEnabled(true);
        assertTrue(retConfig.getGraphWeight(QueryIntent.WORKFLOW) < retConfig.getSparseWeight(QueryIntent.WORKFLOW),
                "WORKFLOW graph weight must sit strictly below WORKFLOW sparse weight");

        ReciprocalRankFusion rrf = new ReciprocalRankFusion(retConfig);
        List<Document> dense = new ArrayList<>();
        List<Document> sparse = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            Document hit = doc("wf-hit-" + i, "void workflowStep" + i + "() {}", Map.of(
                    "className", "ParseProblem" + i,
                    "packageName", "com.github.javaparser.wf" + i,
                    "elementName", "workflowStep" + i,
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.90 - i * 0.02));
            dense.add(hit);
            sparse.add(hit);
        }
        // Rank-10 consensus ground truth in ProblemReporter (similar to Q23/Q32 2nd ground-truth chunk at rank 5-10)
        // vs 10 lower-confidence GRAPH_ONLY hub neighbors
        List<Document> graph = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            graph.add(doc("graph-hub-" + i, "class AstHub" + i + " {}", Map.of(
                    "type", "CLASS",
                    "className", "AstHub" + i,
                    "packageName", "com.github.javaparser.ast" + i,
                    "elementName", "AstHub" + i,
                    RetrievalConstants.METADATA_GRAPH_SCORE, 0.85 - i * 0.02,
                    RetrievalConstants.METADATA_GRAPH_HOP, 1)));
        }

        List<Document> fused = rrf.fuse(dense, sparse, graph, QueryIntent.WORKFLOW, 25);

        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        intentConfig.setDiversityEnabled(true);
        intentConfig.setMaxSiblingChunks(2);
        intentConfig.setMaxClassHelperChunks(3);
        intentConfig.setMaxGraphEvidenceSlots(5);
        RetrievalReranker reranker = new RetrievalReranker(intentConfig);

        List<Document> top10 = reranker.rerankWithSymbols(fused, QueryIntent.WORKFLOW, null, List.of(), 10);
        List<String> top10Ids = top10.stream().map(Document::getId).toList();

        // All rank 1..10 DENSE_AND_SPARSE consensus hits must remain in both fused RRF top-10 and reranked top-10
        List<String> fusedTop10Ids = fused.subList(0, 10).stream().map(Document::getId).toList();
        for (int i = 1; i <= 10; i++) {
            assertTrue(fusedTop10Ids.contains("wf-hit-" + i),
                    "Fused RRF top-10 must keep consensus hit wf-hit-" + i + ", got " + fusedTop10Ids);
            assertTrue(top10Ids.contains("wf-hit-" + i),
                    "Reranked top-10 must keep consensus hit wf-hit-" + i + ", got " + top10Ids);
        }
    }

    @Test
    @DisplayName("Pass 2: Mixed-tier paths flow end-to-end through traversal, RRF, dedup, reranker promotion gating, and prompt triplets")
    void testPass2MixedTierPathProvenanceEndToEndPipeline() {
        RetrievalConfig retConfig = new RetrievalConfig();
        retConfig.setGraphEnabled(true);
        ReciprocalRankFusion rrf = new ReciprocalRankFusion(retConfig);

        // Build real GraphPaths for tier-1, tier-2, and missing/unknown tier
        com.shravan.astra.model.graph.GraphPath pTier1 = com.shravan.astra.model.graph.GraphPath.of(
                "seed-1", "EXACT_QUALIFIED_DECLARATION", 0.95, "gen-2",
                List.of(new com.shravan.astra.model.graph.GraphPathStep(
                        "e1", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "DIRECT",
                        1, 0.95, "seed-1", "tier1-node", "Anchor.entry", "VerifiedCollab.step")),
                0.85, 0.85);
        com.shravan.astra.model.graph.GraphPath pTier2 = com.shravan.astra.model.graph.GraphPath.of(
                "seed-1", "EXACT_QUALIFIED_DECLARATION", 0.95, "gen-2",
                List.of(
                        new com.shravan.astra.model.graph.GraphPathStep(
                                "e2a", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "DIRECT",
                                1, 0.95, "seed-1", "mid", "Anchor.entry", "Mid.relay"),
                        new com.shravan.astra.model.graph.GraphPathStep(
                                "e2b", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "INHERITED",
                                2, 0.90, "mid", "tier2-node", "Mid.relay", "InheritedCollab.handle")),
                0.80, 0.85);
        com.shravan.astra.model.graph.GraphPath pMissing = com.shravan.astra.model.graph.GraphPath.of(
                "seed-1", "EXACT_QUALIFIED_DECLARATION", 0.95, "gen-2",
                List.of(new com.shravan.astra.model.graph.GraphPathStep(
                        "e3", com.shravan.astra.model.graph.GraphEdgeKind.CALLS, "OUTGOING", "DIRECT",
                        null, 0.95, "seed-1", "missing-tier-node", "Anchor.entry", "UnknownTier.help")),
                0.88, 0.85);

        assertEquals(1, pTier1.pathTier());
        assertEquals(2, pTier2.pathTier(), "Weakest link max(edge.tier) across 2-hop path must be 2");
        assertNull(pMissing.pathTier(), "Missing step tier must keep pathTier null");

        Document dTier1 = doc("tier1-node", "void step() {}", Map.of(
                "repositoryId", "repo-p2", "generationId", "gen-2", "className", "VerifiedCollab", "elementName", "step",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));
        Map<String, Object> mTier1 = new LinkedHashMap<>(dTier1.getMetadata());
        GraphEvidenceMerger.applyTraversalHit(mTier1, new GraphTraversalHit(
                "tier1-node", 0.85, 1, null, null, List.of(pTier1), pTier1.pathConfidence(), pTier1.pathTier(), "gen-2"));
        dTier1 = dTier1.mutate().metadata(mTier1).build();

        Document dTier2 = doc("tier2-node", "void handle() {}", Map.of(
                "repositoryId", "repo-p2", "generationId", "gen-2", "className", "InheritedCollab", "elementName", "handle",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));
        Map<String, Object> mTier2 = new LinkedHashMap<>(dTier2.getMetadata());
        GraphEvidenceMerger.applyTraversalHit(mTier2, new GraphTraversalHit(
                "tier2-node", 0.80, 2, null, null, List.of(pTier2), pTier2.pathConfidence(), pTier2.pathTier(), "gen-2"));
        dTier2 = dTier2.mutate().metadata(mTier2).build();

        Document dMissing = doc("missing-tier-node", "void help() {}", Map.of(
                "repositoryId", "repo-p2", "generationId", "gen-2", "className", "UnknownTier", "elementName", "help",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));
        Map<String, Object> mMissing = new LinkedHashMap<>(dMissing.getMetadata());
        GraphEvidenceMerger.applyTraversalHit(mMissing, new GraphTraversalHit(
                "missing-tier-node", 0.88, 1, null, null, List.of(pMissing), pMissing.pathConfidence(), null, "gen-2"));
        dMissing = dMissing.mutate().metadata(mMissing).build();

        assertEquals(1, dTier1.getMetadata().get(RetrievalConstants.METADATA_EDGE_TIER));
        assertEquals(2, dTier2.getMetadata().get(RetrievalConstants.METADATA_EDGE_TIER));
        assertFalse(dMissing.getMetadata().containsKey(RetrievalConstants.METADATA_EDGE_TIER),
                "Hydration must never inject fake default edge_tier when missing");

        Map<String, Object> aliasMeta = new LinkedHashMap<>(dTier1.getMetadata());
        aliasMeta.put("chunkId", "logical-step");
        GraphEvidenceMerger.applyCallSiteEvidence(aliasMeta, List.of(new com.shravan.astra.model.calls.CallSiteEvidence(
                com.shravan.astra.model.calls.CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL,
                com.shravan.astra.model.calls.CallSiteEvidence.AnswerClassification.DIRECT_ANSWER,
                "Anchor.entry", "Anchor", "entry", "logical-step", "VerifiedCollab", "step", "VerifiedCollab.java",
                12, true, true, "DIRECT")));
        Document aliasGraph = dTier1.mutate().metadata(aliasMeta).build();
        Document aliasText = doc("physical-alias", "void step() {}", Map.of(
                "repositoryId", "repo-p2", "generationId", "gen-2", "chunkId", "logical-step",
                "className", "VerifiedCollab", "elementName", "step",
                "filePath", dTier1.getMetadata().get("filePath"),
                RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER, 0.75));
        var aliased = rrf.fuse(List.of(aliasText), List.of(), List.of(aliasGraph), QueryIntent.WORKFLOW, 5);
        assertEquals(1, aliased.size());
        assertEquals(List.of(pTier1), GraphEvidenceMerger.extractPaths(aliased.getFirst().getMetadata()));
        assertEquals(1, aliased.getFirst().getMetadata().get(RetrievalConstants.METADATA_EDGE_TIER));
        assertEquals(pTier1.pathConfidence(), (Double) aliased.getFirst().getMetadata().get(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE), 1e-10);
        assertEquals(1, GraphEvidenceMerger.extractCallSiteEvidence(aliased.getFirst().getMetadata()).size());
        assertEquals(0.75, aliased.getFirst().getMetadata().get(RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER));
        // An incomplete dense representation cannot bridge conflicting sparse and graph coordinates.
        Map<String, Object> incompleteDense = new LinkedHashMap<>(aliasText.getMetadata());
        incompleteDense.remove("filePath");
        Map<String, Object> conflictingSparse = new LinkedHashMap<>(aliasText.getMetadata());
        conflictingSparse.put("filePath", "src/main/java/Other.java");
        assertEquals(2, rrf.fuse(List.of(aliasText.mutate().metadata(incompleteDense).build()),
                List.of(new Document("other-physical", "void step() {}", conflictingSparse)),
                List.of(aliasGraph), QueryIntent.WORKFLOW, 5).size());
        aliasMeta.put("generationId", "other-generation");
        assertEquals(2, rrf.fuse(List.of(aliasText), List.of(), List.of(aliasGraph.mutate().metadata(aliasMeta).build()),
                QueryIntent.WORKFLOW, 5).size());

        // Primary consensus docs saturating ranks 1..6 + dense intersection with tier1-node to prove RRF preservation
        List<Document> dense = new ArrayList<>();
        List<Document> sparse = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            Document p = doc("primary-" + i, "void primary" + i + "() {}", Map.of(
                    "repositoryId", "repo-p2", "generationId", "gen-2",
                    "className", "Primary" + i, "elementName", "primary" + i,
                    RetrievalConstants.METADATA_DENSE_SCORE, 0.90 - i * 0.02));
            dense.add(p);
            sparse.add(p);
        }

        List<Document> fused = rrf.fuse(dense, sparse, List.of(dMissing, dTier1, dTier2), QueryIntent.WORKFLOW, 20);
        Document fusedTier1 = fused.stream().filter(d -> "tier1-node".equals(d.getId())).findFirst().orElseThrow();
        assertEquals(1, fusedTier1.getMetadata().get(RetrievalConstants.METADATA_EDGE_TIER));
        assertNotNull(fusedTier1.getMetadata().get(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE));

        IntentRetrievalConfig intentConfig = new IntentRetrievalConfig();
        intentConfig.setDiversityEnabled(true);
        intentConfig.setMaxSiblingChunks(2);
        intentConfig.setMaxClassHelperChunks(3);
        intentConfig.setMaxGraphEvidenceSlots(2);
        RetrievalReranker reranker = new RetrievalReranker(intentConfig);

        // Top-8 should admit primary 1..5 plus verified tier1-node; missing-tier-node and tier2-node must NOT qualify as strong verified discoveries
        List<Document> reranked = reranker.rerankWithSymbols(fused, QueryIntent.WORKFLOW, null, List.of(), 7);
        List<String> rerankedIds = reranked.stream().map(Document::getId).toList();
        assertTrue(rerankedIds.contains("tier1-node"), "Verified tier-1 collaborator must be promoted: " + rerankedIds);
        assertFalse(rerankedIds.contains("missing-tier-node"),
                "Missing-tier hit must remain ineligible for verified promotion even with graphScore=0.88: " + rerankedIds);

        // PromptBuilder must render the triplets derived from GraphPath directly
        PromptBuilder pb = createPromptBuilder();
        var promptResult = pb.buildPromptContext(
                "How does Anchor.entry work?", reranked, "repo-p2", QueryIntent.WORKFLOW);
        assertTrue(promptResult.promptText().contains("Anchor.entry -[CALLS]-> VerifiedCollab.step"),
                "Prompt must render GraphPath-derived triplets: " + promptResult.promptText());

        // Mid-request coherence failure discards all graph evidence cleanly via GraphEvidenceMerger.stripGraphEvidence
        Document stripped = GraphEvidenceMerger.stripGraphEvidence(fusedTier1);
        assertFalse(stripped.getMetadata().containsKey(RetrievalConstants.METADATA_EDGE_TIER));
        assertFalse(stripped.getMetadata().containsKey(RetrievalConstants.METADATA_GRAPH_PATHS));
        assertFalse(stripped.getMetadata().containsKey(RetrievalConstants.METADATA_GRAPH_TRIPLETS));
    }

    @Test
    @DisplayName("PromptBuilder renders inline ownerContext on graph-only method without consuming an extra document slot")
    void testPromptBuilderRendersInlineOwnerContextWithoutExtraSlot() {
        PromptBuilder pb = createPromptBuilder();
        Document methodWithInlineOwner = doc("graph-m1", "public void resolve() {}", Map.of(
                "filePath", "src/main/java/com/acme/Resolver.java",
                "startLine", 25,
                "endLine", 40,
                "type", "METHOD",
                "packageName", "com.acme",
                "className", "Resolver",
                "elementName", "resolve",
                RetrievalConstants.METADATA_OWNER_CONTEXT, "com.acme.Resolver | public class Resolver",
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, Set.of(RetrievalConstants.ROUTE_GRAPH)));

        PromptContextResult result = pb.buildPromptContext(
                "How does Resolver work?", List.of(methodWithInlineOwner), "repo-p3", QueryIntent.RELATIONSHIP);
        assertEquals(1, result.suppliedDocuments().size());
        assertTrue(result.promptText().contains("Owner Context: com.acme.Resolver | public class Resolver"),
                "PromptBuilder should render inline owner context: " + result.promptText());
    }

    private static String extractRenderedContext(String fullPrompt) {
        int start = fullPrompt.indexOf("--- RETRIEVED JAVA CODE CONTEXT ---");
        if (start >= 0) {
            start = fullPrompt.indexOf('\n', start) + 1;
        } else {
            start = 0;
        }
        int end = fullPrompt.indexOf("--- END OF CONTEXT ---", start);
        if (end < 0) {
            return fullPrompt.substring(start).trim();
        }
        return fullPrompt.substring(start, end).trim();
    }

    private static PromptBuilder createPromptBuilder() {
        PromptRouter router = new PromptRouter();
        PromptTemplateLoader loader = new PromptTemplateLoader(new DefaultResourceLoader());
        JdbcTemplate stubJdbc = new JdbcTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                return requiredType == Integer.class ? (T) Integer.valueOf(1) : null;
            }

            @Override
            public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
                return List.of();
            }
        };
        return new PromptBuilder(router, loader, new ArchitectureContextBuilder(stubJdbc), new ArchitectureAnalyzer());
    }

    private static void setField(Object target, String name, int val) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.setInt(target, val);
    }
}
