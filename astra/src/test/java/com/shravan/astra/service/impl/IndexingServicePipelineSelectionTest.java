package com.shravan.astra.service.impl;

import com.shravan.astra.config.ChunkingConfig;
import com.shravan.astra.converter.DocumentConverter;
import com.shravan.astra.dto.response.EnrichResponse;
import com.shravan.astra.model.CodeChunk;
import com.shravan.astra.model.indexing.IndexingStatistics;
import com.shravan.astra.model.enrichment.EnrichmentStatus;
import com.shravan.astra.parser.EmbeddingBudgetValidator;
import com.shravan.astra.parser.IndexingStatisticsCalculator;
import com.shravan.astra.parser.JavaProjectParser;
import com.shravan.astra.parser.PackageSummaryGenerator;
import com.shravan.astra.repository.RepositoryEnrichmentStateStore;
import com.shravan.astra.service.GitService;
import com.shravan.astra.service.IndexingService;
import com.shravan.astra.service.RepositoryManagementService;
import com.shravan.astra.service.embedding.EmbeddingQueue;
import com.shravan.astra.service.indexing.RepositoryConcurrencyManager;
import com.shravan.astra.service.classification.*;
import com.shravan.astra.service.enrichment.StructuralEnrichmentService;
import com.shravan.astra.service.streaming.StreamingIndexingService;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class IndexingServicePipelineSelectionTest {

    private JavaProjectParser mockParser;
    private DocumentConverter mockConverter;
    private VectorStore mockVectorStore;
    private GitService mockGitService;
    private JdbcTemplate mockJdbcTemplate;
    private PackageSummaryGenerator mockSummaryGenerator;
    private IndexingStatisticsCalculator mockStatsCalculator;
    private EmbeddingBudgetValidator mockBudgetValidator;
    private ChunkingConfig chunkingConfig;
    private RepositoryManagementService mockRepoMgmtService;
    private RepositoryConcurrencyManager concurrencyManager;
    private RepositoryClassifier mockClassifier;
    private IndexingPipelineSelector mockSelector;
    private StreamingIndexingService mockStreamingService;
    private EmbeddingQueue mockQueue;
    private ObjectProvider<EmbeddingModel> mockModelProvider;
    private EmbeddingModel mockModel;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws IOException {
        mockParser = mock(JavaProjectParser.class);
        mockConverter = mock(DocumentConverter.class);
        mockVectorStore = mock(VectorStore.class);
        mockGitService = mock(GitService.class);
        mockJdbcTemplate = mock(JdbcTemplate.class);
        mockSummaryGenerator = mock(PackageSummaryGenerator.class);
        mockStatsCalculator = mock(IndexingStatisticsCalculator.class);
        mockBudgetValidator = mock(EmbeddingBudgetValidator.class);
        chunkingConfig = new ChunkingConfig();
        mockRepoMgmtService = mock(RepositoryManagementService.class);
        concurrencyManager = new RepositoryConcurrencyManager();
        mockClassifier = mock(RepositoryClassifier.class);
        mockSelector = mock(IndexingPipelineSelector.class);
        mockStreamingService = mock(StreamingIndexingService.class);
        mockQueue = mock(EmbeddingQueue.class);
        mockModelProvider = mock(ObjectProvider.class);
        mockModel = mock(EmbeddingModel.class);
        when(mockModel.embed(anyList())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            List<float[]> embeddings = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                embeddings.add(new float[]{0.1f, 0.2f});
            }
            return embeddings;
        });
        when(mockModelProvider.getIfAvailable()).thenReturn(mockModel);

        when(mockSummaryGenerator.generatePackageSummaries(any())).thenReturn(List.of());
        when(mockConverter.convert(anyList())).thenAnswer(inv -> {
            List<CodeChunk> inputChunks = inv.getArgument(0);
            List<Document> resultDocs = new ArrayList<>();
            for (CodeChunk c : inputChunks) {
                resultDocs.add(new Document(c.getContent() != null ? c.getContent() : "",
                        Map.of("chunkId", c.getId() != null ? c.getId() : "")));
            }
            return resultDocs;
        });
        when(mockStatsCalculator.calculate(any(), anyLong())).thenReturn(mock(IndexingStatistics.class));
    }

    private CodeChunk createChunk(String id, String content) {
        CodeChunk chunk = new CodeChunk();
        chunk.setId(id);
        chunk.setContent(content);
        chunk.setType("CLASS");
        return chunk;
    }

    @Test
    @DisplayName("NORMAL classification passes exact eligibleFiles list to parser and produces expected chunks")
    void testNormalClassificationUsesExactListParsing() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/User.java"), Path.of("src/UserService.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.NORMAL,
                200L,
                eligibleFiles.size(),
                eligibleFiles,
                1_000_000_000L,
                400_000_000L,
                120_000L,
                false
        );

        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), eq("repo-normal")))
                .thenReturn(new PipelineSelection(IndexingPipeline.EXISTING, IndexingPipeline.EXISTING, false, null));

        List<CodeChunk> chunks = List.of(createChunk("c1", "User"), createChunk("c2", "UserService"));
        when(mockParser.parse(any(Path.class), eq(eligibleFiles))).thenReturn(chunks);

        List<Document> docs = List.of(
                new Document("User", Map.of("chunkId", "c1")),
                new Document("UserService", Map.of("chunkId", "c2"))
        );
        when(mockConverter.convert(anyList())).thenReturn(docs);

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, null, null,
                mockClassifier, mockSelector
        );

        int indexedCount = service.indexProject(".", "repo-normal");

        assertEquals(2, indexedCount);
        verify(mockParser).parse(Path.of("."), eligibleFiles);
        verify(mockParser, never()).parse(any(Path.class));
        verify(mockJdbcTemplate).update(argThat(sql -> sql != null && sql.contains("DELETE FROM vector_store") && sql.contains("metadata->>'repositoryId'")), eq("repo-normal"));
        verify(mockVectorStore).add(docs);
        assertFalse(concurrencyManager.isLocked("repo-normal"), "Lock must be released");
    }

    @Test
    @DisplayName("LARGE classification requests STREAMING, falls back to EXISTING, and parses exact eligibleFiles")
    void testLargeClassificationFallsBackToExistingListParsing() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/Large1.java"), Path.of("src/Large2.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.LARGE,
                50_000L,
                eligibleFiles.size(),
                eligibleFiles,
                100_000_000L,
                40_000_000L,
                60_000_000L,
                false
        );

        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), eq("repo-large")))
                .thenReturn(new PipelineSelection(
                        IndexingPipeline.STREAMING,
                        IndexingPipeline.EXISTING,
                        true,
                        "streaming pipeline (#31) is not yet available; falling back to existing pipeline"));

        List<CodeChunk> chunks = List.of(createChunk("c1", "Large1"), createChunk("c2", "Large2"));
        when(mockParser.parse(any(Path.class), eq(eligibleFiles))).thenReturn(chunks);

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, null, null,
                mockClassifier, mockSelector
        );

        int indexedCount = service.indexProject(".", "repo-large");

        assertEquals(2, indexedCount);
        verify(mockParser).parse(Path.of("."), eligibleFiles);
        verify(mockParser, never()).parse(any(Path.class));
        verify(mockJdbcTemplate).update(argThat(sql -> sql != null && sql.contains("DELETE FROM vector_store") && sql.contains("metadata->>'repositoryId'")), eq("repo-large"));
        assertFalse(concurrencyManager.isLocked("repo-large"), "Lock must be released");
    }

    @Test
    @DisplayName("LARGE classification dispatches to STREAMING service when available")
    void testLargeClassificationDispatchesToStreamingService() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/Stream1.java"), Path.of("src/Stream2.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.LARGE,
                100_000L,
                eligibleFiles.size(),
                eligibleFiles,
                100_000_000L,
                40_000_000L,
                60_000_000L,
                false
        );

        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), eq("repo-streaming")))
                .thenReturn(new PipelineSelection(IndexingPipeline.STREAMING, IndexingPipeline.STREAMING, false, null));
        when(mockStreamingService.index(eq("repo-streaming"), any(Path.class), eq(eligibleFiles))).thenReturn(50);

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, mockQueue, mockModelProvider,
                mockClassifier, mockSelector, mockStreamingService
        );

        int indexedCount = service.indexProject(".", "repo-streaming");

        assertEquals(50, indexedCount);
        verify(mockStreamingService).index("repo-streaming", Path.of("."), eligibleFiles);
        verify(mockParser, never()).parse(any(Path.class), anyList());
        verify(mockParser, never()).parse(any(Path.class));
        verify(mockJdbcTemplate, never()).update(anyString(), anyString());
        verify(mockVectorStore, never()).add(anyList());
        assertFalse(concurrencyManager.isLocked("repo-streaming"), "Lock must be released");
    }

    @Test
    @DisplayName("LARGE classification with STREAMING selected falls back to EXISTING when streaming service unavailable")
    void testLargeClassificationStreamingFallbackWhenUnavailable() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/Stream1.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.LARGE,
                100_000L,
                eligibleFiles.size(),
                eligibleFiles,
                100_000_000L,
                40_000_000L,
                60_000_000L,
                false
        );

        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), eq("repo-streaming-fallback")))
                .thenReturn(new PipelineSelection(IndexingPipeline.STREAMING, IndexingPipeline.STREAMING, false, null));

        List<CodeChunk> chunks = List.of(createChunk("c1", "Stream1"));
        when(mockParser.parse(any(Path.class), eq(eligibleFiles))).thenReturn(chunks);

        // streamingIndexingService is null, so it falls back to EXISTING pipeline with eligibleFiles
        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, mockQueue, mockModelProvider,
                mockClassifier, mockSelector, null
        );

        int indexedCount = service.indexProject(".", "repo-streaming-fallback");

        assertEquals(1, indexedCount);
        verify(mockParser).parse(Path.of("."), eligibleFiles);
        verify(mockParser, never()).parse(any(Path.class));
        verify(mockJdbcTemplate).update(argThat(sql -> sql != null && sql.contains("DELETE FROM vector_store") && sql.contains("metadata->>'repositoryId'")), eq("repo-streaming-fallback"));
        assertFalse(concurrencyManager.isLocked("repo-streaming-fallback"), "Lock must be released");
    }

    @Test
    @DisplayName("LARGE classification with STREAMING selected falls back to EXISTING when queue is null")
    void testLargeClassificationQueueUnavailableFallsBackToExisting() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/StreamQueue.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.LARGE,
                100_000L,
                eligibleFiles.size(),
                eligibleFiles,
                100_000_000L,
                40_000_000L,
                60_000_000L,
                false
        );

        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), eq("repo-queue-fallback")))
                .thenReturn(new PipelineSelection(IndexingPipeline.STREAMING, IndexingPipeline.STREAMING, false, null));

        List<CodeChunk> chunks = List.of(createChunk("c1", "StreamQueue"));
        when(mockParser.parse(any(Path.class), eq(eligibleFiles))).thenReturn(chunks);

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, null, mockModelProvider,
                mockClassifier, mockSelector, mockStreamingService
        );

        int indexedCount = service.indexProject(".", "repo-queue-fallback");

        assertEquals(1, indexedCount);
        verify(mockStreamingService, never()).index(anyString(), any(Path.class), anyList());
        verify(mockParser).parse(Path.of("."), eligibleFiles);
        verify(mockJdbcTemplate).update(argThat(sql -> sql != null && sql.contains("DELETE FROM vector_store") && sql.contains("metadata->>'repositoryId'")), eq("repo-queue-fallback"));
        assertFalse(concurrencyManager.isLocked("repo-queue-fallback"), "Lock must be released");
    }

    @Test
    @DisplayName("LARGE classification with STREAMING selected falls back to EXISTING when model is null")
    @SuppressWarnings("unchecked")
    void testLargeClassificationModelUnavailableFallsBackToExisting() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/StreamModel.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.LARGE,
                100_000L,
                eligibleFiles.size(),
                eligibleFiles,
                100_000_000L,
                40_000_000L,
                60_000_000L,
                false
        );

        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), eq("repo-model-fallback")))
                .thenReturn(new PipelineSelection(IndexingPipeline.STREAMING, IndexingPipeline.STREAMING, false, null));

        ObjectProvider<EmbeddingModel> emptyModelProvider = mock(ObjectProvider.class);
        when(emptyModelProvider.getIfAvailable()).thenReturn(null);

        List<CodeChunk> chunks = List.of(createChunk("c1", "StreamModel"));
        when(mockParser.parse(any(Path.class), eq(eligibleFiles))).thenReturn(chunks);

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, mockQueue, emptyModelProvider,
                mockClassifier, mockSelector, mockStreamingService
        );

        int indexedCount = service.indexProject(".", "repo-model-fallback");

        assertEquals(1, indexedCount);
        verify(mockStreamingService, never()).index(anyString(), any(Path.class), anyList());
        verify(mockParser).parse(Path.of("."), eligibleFiles);
        verify(mockJdbcTemplate).update(argThat(sql -> sql != null && sql.contains("DELETE FROM vector_store") && sql.contains("metadata->>'repositoryId'")), eq("repo-model-fallback"));
        assertFalse(concurrencyManager.isLocked("repo-model-fallback"), "Lock must be released");
    }

    @Test
    @DisplayName("Lock is released after streaming pipeline IOException failure")
    void testLockReleasedAfterStreamingIOExceptionFailure() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/StreamFail.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.LARGE,
                100_000L,
                eligibleFiles.size(),
                eligibleFiles,
                100_000_000L,
                40_000_000L,
                60_000_000L,
                false
        );

        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), eq("repo-stream-ioe")))
                .thenReturn(new PipelineSelection(IndexingPipeline.STREAMING, IndexingPipeline.STREAMING, false, null));
        when(mockStreamingService.index(eq("repo-stream-ioe"), any(Path.class), eq(eligibleFiles)))
                .thenThrow(new IOException("Streaming disk fault"));

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, mockQueue, mockModelProvider,
                mockClassifier, mockSelector, mockStreamingService
        );

        IOException ex = assertThrows(IOException.class, () -> service.indexProject(".", "repo-stream-ioe"));
        assertEquals("Streaming disk fault", ex.getMessage());
        assertFalse(concurrencyManager.isLocked("repo-stream-ioe"), "Lock must be released on failure");
    }

    @Test
    @DisplayName("Lock is released after streaming pipeline RuntimeException failure")
    void testLockReleasedAfterStreamingRuntimeExceptionFailure() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/StreamFailRuntime.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.LARGE,
                100_000L,
                eligibleFiles.size(),
                eligibleFiles,
                100_000_000L,
                40_000_000L,
                60_000_000L,
                false
        );

        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), eq("repo-stream-re")))
                .thenReturn(new PipelineSelection(IndexingPipeline.STREAMING, IndexingPipeline.STREAMING, false, null));
        when(mockStreamingService.index(eq("repo-stream-re"), any(Path.class), eq(eligibleFiles)))
                .thenThrow(new RuntimeException("Queue buffer overflow"));

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, mockQueue, mockModelProvider,
                mockClassifier, mockSelector, mockStreamingService
        );

        RuntimeException ex = assertThrows(RuntimeException.class, () -> service.indexProject(".", "repo-stream-re"));
        assertEquals("Queue buffer overflow", ex.getMessage());
        assertFalse(concurrencyManager.isLocked("repo-stream-re"), "Lock must be released on failure");
    }

    @Test
    @DisplayName("Classification failure falls back to path parsing and allows indexing to complete")
    void testClassificationFailureFallsBackToPathParsing() throws Exception {
        when(mockClassifier.classify(any(Path.class)))
                .thenThrow(new IOException("Simulated disk error during classification"));
        when(mockSelector.selectFailure(anyString()))
                .thenReturn(new PipelineSelection(IndexingPipeline.EXISTING, IndexingPipeline.EXISTING, true, "classification failed"));

        List<CodeChunk> chunks = List.of(createChunk("c1", "FallbackChunk"));
        when(mockParser.parse(any(Path.class))).thenReturn(chunks);

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, null, null,
                mockClassifier, mockSelector
        );

        int indexedCount = service.indexProject(".", "repo-fallback");

        assertEquals(1, indexedCount);
        verify(mockParser).parse(Path.of("."));
        verify(mockParser, never()).parse(anyList());
        verify(mockSelector).selectFailure(eq("classification failed"));
        assertFalse(concurrencyManager.isLocked("repo-fallback"), "Lock must be released");
    }

    @Test
    @DisplayName("Classification failure followed by fallback parse failure propagates and releases lock without downstream execution")
    void testClassificationAndFallbackParseFailurePropagates() throws Exception {
        when(mockClassifier.classify(any(Path.class)))
                .thenThrow(new RuntimeException("Simulated classification error"));
        when(mockSelector.selectFailure(anyString()))
                .thenReturn(new PipelineSelection(IndexingPipeline.EXISTING, IndexingPipeline.EXISTING, true, "classification failed"));
        when(mockParser.parse(any(Path.class)))
                .thenThrow(new IOException("Simulated parser disk failure"));

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, null, null,
                mockClassifier, mockSelector
        );

        IOException ex = assertThrows(IOException.class, () -> service.indexProject(".", "repo-fail-propagate"));
        assertEquals("Simulated parser disk failure", ex.getMessage());

        assertFalse(concurrencyManager.isLocked("repo-fail-propagate"), "Lock must be released on failure");
        verify(mockSummaryGenerator, never()).generatePackageSummaries(any());
        verify(mockConverter, never()).convert(anyList());
        verify(mockVectorStore, never()).add(anyList());
        verify(mockStatsCalculator, never()).calculate(any(), anyLong());
    }

    @Test
    @DisplayName("Legacy constructors without classifier or selector call parse(Path) directly")
    void testLegacyConstructorsCallPathParsing() throws Exception {
        when(mockParser.parse(any(Path.class))).thenReturn(List.of(createChunk("legacy", "LegacyChunk")));

        // 13-argument constructor
        IndexingServiceImpl service13 = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, null, null
        );

        int count13 = service13.indexProject(".", "repo-legacy-13");
        assertEquals(1, count13);
        verify(mockParser).parse(Path.of("."));
        assertFalse(concurrencyManager.isLocked("repo-legacy-13"));

        // 10-argument constructor
        IndexingServiceImpl service10 = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService
        );

        int count10 = service10.indexProject(".", "repo-legacy-10");
        assertEquals(1, count10);
        verify(mockParser, times(2)).parse(Path.of("."));
        verify(mockParser, never()).parse(anyList());
    }

    @Test
    @DisplayName("Finding 8: STREAMING includeGraph uses published generation ID from indexWithOutcome and never falls back to unfenced enrichWithWorkspace")
    void testStreamingInlineEnrichmentUsesOutcomeGenerationIdAndFailsWithoutUnfencedFallback() throws Exception {
        List<Path> eligibleFiles = List.of(Path.of("src/StreamA.java"));
        RepositoryClassificationResult result = new RepositoryClassificationResult(
                RepositoryClass.LARGE,
                100_000L,
                eligibleFiles.size(),
                eligibleFiles,
                100_000_000L,
                40_000_000L,
                60_000_000L,
                false
        );
        when(mockClassifier.classify(any(Path.class))).thenReturn(result);
        when(mockSelector.select(eq(result), anyString()))
                .thenReturn(new PipelineSelection(IndexingPipeline.STREAMING, IndexingPipeline.STREAMING, false, null));

        LuceneGenerationStore mockLuceneStore = mock(LuceneGenerationStore.class);
        // Simulate drifted CURRENT in Lucene while streaming published gen-stream-published
        when(mockLuceneStore.getCurrentGeneration(anyString())).thenReturn(java.util.Optional.of("gen-drifted-other"));
        StructuralEnrichmentService mockEnrich = mock(StructuralEnrichmentService.class);
        RepositoryEnrichmentStateStore mockStateStore = mock(RepositoryEnrichmentStateStore.class);

        IndexingServiceImpl service = new IndexingServiceImpl(
                mockParser, mockConverter, mockVectorStore, mockGitService,
                mockJdbcTemplate, mockSummaryGenerator, mockStatsCalculator,
                mockBudgetValidator, chunkingConfig, mockRepoMgmtService,
                concurrencyManager, mockQueue, mockModelProvider,
                mockClassifier, mockSelector, mockStreamingService,
                mockLuceneStore, null, null, null, mockStateStore, mockEnrich);

        when(mockStreamingService.indexWithOutcome(eq("repo-stream-fence"), any(Path.class), eq(eligibleFiles)))
                .thenReturn(new StreamingIndexingService.StreamingIndexResult(42, "gen-stream-published"));
        when(mockEnrich.enrichWithWorkspace(eq("repo-stream-fence"), any(Path.class), eq("gen-stream-published")))
                .thenReturn(new EnrichResponse("repo-stream-fence", "READY", "gen-stream-published", "cs-1", "g-1", 1, 2, 3, 5L, "OK"));

        IndexingService.IndexExecutionResult res = service.indexProject(".", "repo-stream-fence", true);
        assertEquals(42, res.indexedChunksCount());
        assertEquals("READY", res.enrichmentStatus());
        verify(mockEnrich).enrichWithWorkspace("repo-stream-fence", Path.of("."), "gen-stream-published");
        verify(mockEnrich, never()).enrichWithWorkspace(anyString(), any(Path.class));
        verify(mockLuceneStore, never()).getCurrentGeneration("repo-stream-fence");

        // When Stage 1 does not return a published generation ID, preserve chunks count, report FAILED, and never call unfenced overload
        when(mockStreamingService.indexWithOutcome(eq("repo-stream-nogen"), any(Path.class), eq(eligibleFiles)))
                .thenReturn(new StreamingIndexingService.StreamingIndexResult(17, null));
        IndexingService.IndexExecutionResult noGenRes = service.indexProject(".", "repo-stream-nogen", true);
        assertEquals(17, noGenRes.indexedChunksCount());
        assertEquals(EnrichmentStatus.FAILED.name(), noGenRes.enrichmentStatus());
        assertTrue(noGenRes.enrichmentMessage().contains("did not return a published sparse generation ID"));
        verify(mockEnrich, never()).enrichWithWorkspace(eq("repo-stream-nogen"), any(Path.class));
        verify(mockEnrich, never()).enrichWithWorkspace(eq("repo-stream-nogen"), any(Path.class), anyString());
    }
}
