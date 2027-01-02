package com.shravan.astra.service.retrieval;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.model.graph.GraphTraversalHit;
import com.shravan.astra.service.evaluation.ablation.AblationRunOptions;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.evaluation.ablation.QueryObservation;
import com.shravan.astra.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying {@link RetrievalStrategySelector#executeHydrateGraphHits} classifies
 * stale-generation drops under {@code generationMismatch} without inflating {@code missingDocument}.
 */
class RetrievalStrategySelectorHydrationTelemetryTest {

    @Test
    void staleGenerationRowsIncrementGenerationMismatchNotMissingDocument() {
        String repo = "repo";
        String staleId = UUID.randomUUID().toString();
        String mismatchId = UUID.randomUUID().toString();
        String missingId = UUID.randomUUID().toString();

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        LuceneGenerationStore lucene = mock(LuceneGenerationStore.class);
        when(lucene.isGenerationReady(repo)).thenReturn(true);
        when(lucene.getCurrentGeneration(repo)).thenReturn(Optional.of("gen-active"));
        when(lucene.isStaleGeneration(repo, "gen-stale")).thenReturn(true);
        when(lucene.isStaleGeneration(repo, "gen-other")).thenReturn(false);

        Document staleDoc = new Document(staleId, "stale body",
                Map.of("repositoryId", repo, RetrievalConstants.METADATA_GENERATION_ID, "gen-stale"));
        Document otherGenDoc = new Document(mismatchId, "other body",
                Map.of("repositoryId", repo, RetrievalConstants.METADATA_GENERATION_ID, "gen-other"));
        when(jdbc.query(anyString(), any(Object[].class), any(RowMapper.class)))
                .thenReturn(List.of(staleDoc, otherGenDoc));

        RetrievalStrategySelector selector = new RetrievalStrategySelector(
                null, jdbc, null, new IntentRetrievalConfig(), null,
                null, null, lucene, null, new RetrievalConfig(), null, null, null, null, null);

        List<GraphTraversalHit> hits = List.of(
                new GraphTraversalHit(staleId, 0.9, 1, null, List.of()),
                new GraphTraversalHit(mismatchId, 0.8, 1, null, List.of()),
                new GraphTraversalHit(missingId, 0.7, 1, null, List.of()));

        var opts = new AblationRunOptions(1, 1, 50, false, false, null);
        try (var scope = new EvaluationScope(opts, 10, 10000, 0)) {
            scope.trace = new EvaluationScope.Trace();
            List<Document> hydrated = selector.executeHydrateGraphHits(
                    repo, "gen-active", "gen-active", hits, Set.of(), null);
            assertTrue(hydrated.isEmpty());
            QueryObservation.HydrationMissCounters counters = scope.trace.graphCounters.snapshotHydration();
            assertEquals(2, counters.generationMismatch());
            assertEquals(1, counters.missingDocument());
            assertEquals(0, counters.missingUuid());
        }

        // All rows filtered as stale (fetched becomes empty after filterStaleRevisions)
        when(jdbc.query(anyString(), any(Object[].class), any(RowMapper.class)))
                .thenReturn(List.of(staleDoc));
        try (var scope = new EvaluationScope(opts, 10, 10000, 0)) {
            scope.trace = new EvaluationScope.Trace();
            List<Document> hydrated = selector.executeHydrateGraphHits(
                    repo, "gen-active", "gen-active",
                    List.of(new GraphTraversalHit(staleId, 0.9, 1, null, List.of())),
                    Set.of(), null);
            assertTrue(hydrated.isEmpty());
            QueryObservation.HydrationMissCounters counters = scope.trace.graphCounters.snapshotHydration();
            assertEquals(1, counters.generationMismatch());
            assertEquals(0, counters.missingDocument());
        }
    }
}
