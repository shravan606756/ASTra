package com.shravan.astra.service.retrieval;

import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphPathStep;
import com.shravan.astra.model.retrieval.QualifiedTarget;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.evaluation.ablation.QueryObservation;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests confirming {@link StructuralEvidenceAssessment} records exact bounded rejection
 * counters without changing verification outcomes.
 */
class StructuralEvidenceAssessmentTelemetryTest {

    private static StructuralQueryPlan callersPlan(double confidence) {
        QualifiedTarget anchor = QualifiedTarget.parseTargetKey("com.example.Target.work()");
        var clause = new StructuralQueryPlan.RelationshipClause(
                List.of(anchor),
                StructuralQueryPlan.Relation.CALLERS,
                StructuralQueryPlan.Direction.INCOMING,
                Set.of(QualifiedTarget.EntityKind.METHOD),
                confidence,
                "unit");
        return new StructuralQueryPlan(
                "who calls Target.work",
                QueryIntent.RELATIONSHIP,
                List.of(anchor),
                List.of(clause));
    }

    private static Document candidateDoc(String docId, GraphPath path) {
        Map<String, Object> meta = Map.of(
                "type", "METHOD",
                "repositoryId", "repo",
                RetrievalConstants.METADATA_GRAPH_GENERATION_ID, "g1",
                RetrievalConstants.METADATA_GRAPH_STATUS, "coherent",
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(path),
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, List.of(RetrievalConstants.ROUTE_GRAPH)
        );
        return new Document(docId, "unrelated body", meta);
    }

    private static GraphPath singleStepPath(String seedNodeId, String targetNodeId, String targetBinding,
                                            GraphEdgeKind kind, String resolutionMode, int tier) {
        GraphPathStep step = new GraphPathStep(
                "e1", kind, "INCOMING", resolutionMode, tier, 0.9,
                targetNodeId, seedNodeId, "Caller#go()", "Target#work()",
                "Caller#go()", targetBinding);
        return new GraphPath("seed1", "EXPLICIT", 1.0, "g1", List.of(step), 1, 0.9, 0.9, tier, "repo");
    }

    @Test
    void recordsExactRejectionReasonsAndSkipsVerifiedCandidates() {
        StructuralQueryPlan plan = callersPlan(0.95);
        int tierCeiling = 2;

        // 1. Uncertain plan
        var uncertainCounters = new EvaluationScope.GraphTraceCounters();
        StructuralQueryPlan lowPlan = callersPlan(0.4);
        Document validDoc = candidateDoc("n1", singleStepPath(
                "seed1", "n1", "com.example.Target.work()", GraphEdgeKind.CALLS, "DIRECT", 1));
        assertFalse(StructuralEvidenceAssessment.assess(validDoc, lowPlan, tierCeiling, true, true, uncertainCounters).verified());
        assertEquals(1, uncertainCounters.snapshotAdmission().rejectedUncertainPlan());

        // 2. Unverified resolution mode
        var modeCounters = new EvaluationScope.GraphTraceCounters();
        Document badMode = candidateDoc("n1", singleStepPath(
                "seed1", "n1", "com.example.Target.work()", GraphEdgeKind.CALLS, "NAME_GUESS", 1));
        assertFalse(StructuralEvidenceAssessment.assess(badMode, plan, tierCeiling, true, true, modeCounters).verified());
        assertEquals(1, modeCounters.snapshotAdmission().rejectedUnverifiedMode());

        // 3. METHOD_REF edge
        var refCounters = new EvaluationScope.GraphTraceCounters();
        Document methodRef = candidateDoc("n1", singleStepPath(
                "seed1", "n1", "com.example.Target.work()", GraphEdgeKind.METHOD_REF, "METHOD_REF", 1));
        assertFalse(StructuralEvidenceAssessment.assess(methodRef, plan, tierCeiling, true, true, refCounters).verified());
        assertEquals(1, refCounters.snapshotAdmission().rejectedMethodRef());

        // 4. Anchor mismatch
        var anchorCounters = new EvaluationScope.GraphTraceCounters();
        Document wrongAnchor = candidateDoc("n1", singleStepPath(
                "seed1", "n1", "com.example.Other.other()", GraphEdgeKind.CALLS, "DIRECT", 1));
        assertFalse(StructuralEvidenceAssessment.assess(wrongAnchor, plan, tierCeiling, true, true, anchorCounters).verified());
        assertEquals(1, anchorCounters.snapshotAdmission().rejectedAnchorMismatch());

        // 5. Uncorroborated tier-2 path
        var tier2Counters = new EvaluationScope.GraphTraceCounters();
        Document uncorrTier2 = candidateDoc("n1", singleStepPath(
                "seed1", "n1", "com.example.Target.work()", GraphEdgeKind.CALLS, "INHERITED", 2));
        assertFalse(StructuralEvidenceAssessment.assess(uncorrTier2, plan, tierCeiling, true, true, tier2Counters).verified());
        assertEquals(1, tier2Counters.snapshotAdmission().rejectedUncorroboratedTier2());

        // 6. Verified candidate increments zero rejection counters
        var okCounters = new EvaluationScope.GraphTraceCounters();
        assertTrue(StructuralEvidenceAssessment.assess(validDoc, plan, tierCeiling, true, true, okCounters).verified());
        assertEquals(QueryObservation.StructuralAdmissionCounters.ZERO, okCounters.snapshotAdmission());

        // 7. Short-circuit in RetrievalReranker.assessStructuralEvidence records rejectedUncertainPlan once
        var rerankerUncertainCounters = new EvaluationScope.GraphTraceCounters();
        assertFalse(RetrievalReranker.assessStructuralEvidence(
                validDoc, lowPlan, List.of("Target"), tierCeiling, true, true, rerankerUncertainCounters).verified());
        assertEquals(1, rerankerUncertainCounters.snapshotAdmission().rejectedUncertainPlan());
        assertEquals(0, rerankerUncertainCounters.snapshotAdmission().rejectedUnverifiedMode());

        // Null document does not increment rejectedUncertainPlan
        var nullDocCounters = new EvaluationScope.GraphTraceCounters();
        assertFalse(RetrievalReranker.assessStructuralEvidence(
                null, lowPlan, List.of("Target"), tierCeiling, true, true, nullDocCounters).verified());
        assertEquals(QueryObservation.StructuralAdmissionCounters.ZERO, nullDocCounters.snapshotAdmission());
    }
}
