package com.shravan.astra.repository;

import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;

import com.shravan.astra.model.*;
import com.shravan.astra.service.evaluation.ablation.*;
import com.shravan.astra.config.IntentRetrievalConfig;
import org.junit.jupiter.api.Test;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AblationGraphMechanismTest {
    private static EvaluationScope scope(AblationArm arm) {
        var scope = new EvaluationScope(new AblationRunOptions(1, 83, 50, false, false, null), 10, 5000, 0);
        scope.select(arm, 0.2);
        return scope;
    }

    private double weight(GraphEdgeKind kind, double weight) {
        var incident = mock(CodeGraphStore.IncidentEdge.class);
        var edge = mock(GraphEdgeRecord.class);
        when(incident.edge()).thenReturn(edge);
        when(edge.edgeKind()).thenReturn(kind);
        when(edge.edgeWeight()).thenReturn(weight);
        return CodeGraphStore.computeEffectiveEdgeWeight(incident, 1);
    }

    @Test void edgeKindsAndConfidenceChangeOnlyInTheirOwnScope() {
        double original = weight(GraphEdgeKind.CALLS, 0.25);
        assertTrue(original > 0);
        try (var e = scope(AblationArm.A9)) {
            assertEquals(original, weight(GraphEdgeKind.CALLS, 0.25));
            e.select(AblationArm.UNIFORM_CONFIDENCE, 0.2);
            assertEquals(weight(GraphEdgeKind.CALLS, 1), weight(GraphEdgeKind.CALLS, 0.25));
            assertTrue(weight(GraphEdgeKind.CALLS, 0.25) > original);
            for (var arm : List.of(AblationArm.CALLS_ONLY, AblationArm.NO_OVERRIDE, AblationArm.NO_INHERITANCE)) {
                e.select(arm, 0.2);
                for (var kind : GraphEdgeKind.values()) {
                    assertEquals(EvaluationScope.mechanisms().excludedEdges().contains(kind), weight(kind, 1) == 0.0);
                }
                assertEquals(original, weight(GraphEdgeKind.CALLS, 0.25));
            }
        }
        assertEquals(original, weight(GraphEdgeKind.CALLS, 0.25));
    }

}
