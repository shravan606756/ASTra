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
        return singleStepPath(seedNodeId, targetNodeId, targetBinding, kind, resolutionMode, tier, null);
    }

    private static GraphPath singleStepPath(String seedNodeId, String targetNodeId, String targetBinding,
                                            GraphEdgeKind kind, String resolutionMode, int tier, Integer count) {
        GraphPathStep step = new GraphPathStep(
                "e1", kind, "INCOMING", resolutionMode, tier, 0.9,
                targetNodeId, seedNodeId, "Caller#go()", "Target#work()",
                "Caller#go()", targetBinding, count);
        return new GraphPath(seedNodeId, "EXPLICIT", 1.0, "g1", List.of(step), 1, 0.9, 0.9, tier, "repo");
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

        // 3. METHOD_REF edge: rejected for non-call relations (IMPLEMENTATIONS / INHERITANCE),
        // admitted at reduced compatibility (0.80) for CALLERS / CALLEES / WORKFLOW.
        var refCounters = new EvaluationScope.GraphTraceCounters();
        Document methodRef = candidateDoc("n1", singleStepPath(
                "seed1", "n1", "com.example.Target.work()", GraphEdgeKind.METHOD_REF, "METHOD_REF", 1));
        StructuralEvidenceAssessment callersRef = StructuralEvidenceAssessment.assess(
                methodRef, plan, tierCeiling, true, true, refCounters);
        assertTrue(callersRef.verified());
        assertEquals(StructuralEvidenceAssessment.METHOD_REF_COMPATIBILITY, callersRef.relation(), 1e-9);
        assertEquals(0, refCounters.snapshotAdmission().rejectedMethodRef());

        QualifiedTarget typeAnchor = QualifiedTarget.parseTargetKey("com.example.Target");
        StructuralQueryPlan implPlan = new StructuralQueryPlan(
                "which classes implement Target",
                QueryIntent.RELATIONSHIP,
                List.of(typeAnchor),
                List.of(new StructuralQueryPlan.RelationshipClause(
                        List.of(typeAnchor),
                        StructuralQueryPlan.Relation.IMPLEMENTATIONS,
                        StructuralQueryPlan.Direction.INCOMING,
                        Set.of(QualifiedTarget.EntityKind.TYPE),
                        0.95,
                        "unit")));
        Document typeMethodRef = new Document("c1", "class Impl implements Target {}", Map.of(
                "type", "CLASS",
                "repositoryId", "repo",
                RetrievalConstants.METADATA_GRAPH_GENERATION_ID, "g1",
                RetrievalConstants.METADATA_GRAPH_STATUS, "coherent",
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(singleStepPath(
                        "seed1", "c1", "com.example.Target", GraphEdgeKind.METHOD_REF, "METHOD_REF", 1)),
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, List.of(RetrievalConstants.ROUTE_GRAPH)));
        var implRefCounters = new EvaluationScope.GraphTraceCounters();
        assertFalse(StructuralEvidenceAssessment.assess(typeMethodRef, implPlan, tierCeiling, true, true, implRefCounters).verified());
        assertEquals(1, implRefCounters.snapshotAdmission().rejectedMethodRef());

        StructuralQueryPlan inheritPlan = new StructuralQueryPlan(
                "which classes extend Target",
                QueryIntent.RELATIONSHIP,
                List.of(typeAnchor),
                List.of(new StructuralQueryPlan.RelationshipClause(
                        List.of(typeAnchor),
                        StructuralQueryPlan.Relation.INHERITANCE,
                        StructuralQueryPlan.Direction.INCOMING,
                        Set.of(QualifiedTarget.EntityKind.TYPE),
                        0.95,
                        "unit")));
        var inheritRefCounters = new EvaluationScope.GraphTraceCounters();
        assertFalse(StructuralEvidenceAssessment.assess(typeMethodRef, inheritPlan, tierCeiling, true, true, inheritRefCounters).verified());
        assertEquals(1, inheritRefCounters.snapshotAdmission().rejectedMethodRef());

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

    @Test
    void verifiesConstructorChainingAndMethodRefForCalleesAndWorkflow() {
        int tierCeiling = 2;
        QualifiedTarget anchor = QualifiedTarget.parseTargetKey("com.example.Target.work()");

        StructuralQueryPlan calleesPlan = new StructuralQueryPlan(
                "what does Target.work call",
                QueryIntent.RELATIONSHIP,
                List.of(anchor),
                List.of(new StructuralQueryPlan.RelationshipClause(
                        List.of(anchor),
                        StructuralQueryPlan.Relation.CALLEES,
                        StructuralQueryPlan.Direction.OUTGOING,
                        Set.of(QualifiedTarget.EntityKind.METHOD),
                        0.95,
                        "unit")));
        GraphPathStep outRefStep = new GraphPathStep(
                "e-ref", GraphEdgeKind.METHOD_REF, "OUTGOING", "METHOD_REF", 1, 0.9,
                "seed1", "n2", "Target#work()", "Helper#apply()",
                "com.example.Target.work()", "com.example.Helper.apply()");
        Document outMethodRef = candidateDoc("n2", new GraphPath(
                "seed1", "EXPLICIT", 1.0, "g1", List.of(outRefStep), 1, 0.9, 0.9, 1, "repo"));
        StructuralEvidenceAssessment calleeRef = StructuralEvidenceAssessment.assess(outMethodRef, calleesPlan, tierCeiling);
        assertTrue(calleeRef.verified());
        assertEquals(StructuralEvidenceAssessment.METHOD_REF_COMPATIBILITY, calleeRef.relation(), 1e-9);

        StructuralQueryPlan workflowPlan = new StructuralQueryPlan(
                "trace workflow from Target.work",
                QueryIntent.WORKFLOW,
                List.of(anchor),
                List.of(new StructuralQueryPlan.RelationshipClause(
                        List.of(anchor),
                        StructuralQueryPlan.Relation.WORKFLOW,
                        StructuralQueryPlan.Direction.BOTH,
                        Set.of(QualifiedTarget.EntityKind.METHOD, QualifiedTarget.EntityKind.CONSTRUCTOR),
                        0.95,
                        "unit")));
        StructuralEvidenceAssessment wfRef = StructuralEvidenceAssessment.assess(outMethodRef, workflowPlan, tierCeiling);
        assertTrue(wfRef.verified());
        assertEquals(StructuralEvidenceAssessment.METHOD_REF_COMPATIBILITY, wfRef.relation(), 1e-9);

        // Constructor chaining modes (THIS_CONSTRUCTOR / SUPER_CONSTRUCTOR) verify like CONSTRUCTOR
        for (String ctorMode : List.of("THIS_CONSTRUCTOR", "SUPER_CONSTRUCTOR")) {
            GraphPathStep ctorStep = new GraphPathStep(
                    "e-" + ctorMode, GraphEdgeKind.CONSTRUCTOR_CALL, "OUTGOING", ctorMode, 1, 0.9,
                    "seed1", "c-target", "Target#work()", "Target#Target()",
                    "com.example.Target.work()", "com.example.Target#Target()");
            Document ctorDoc = new Document("c-target", "Target() {}", Map.of(
                    "type", "CONSTRUCTOR",
                    "repositoryId", "repo",
                    RetrievalConstants.METADATA_GRAPH_GENERATION_ID, "g1",
                    RetrievalConstants.METADATA_GRAPH_STATUS, "coherent",
                    RetrievalConstants.METADATA_GRAPH_PATHS, List.of(new GraphPath(
                            "seed1", "EXPLICIT", 1.0, "g1", List.of(ctorStep), 1, 0.9, 0.9, 1, "repo")),
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, List.of(RetrievalConstants.ROUTE_GRAPH)));
            var counters = new EvaluationScope.GraphTraceCounters();
            assertTrue(StructuralEvidenceAssessment.assess(ctorDoc, workflowPlan, tierCeiling, true, true, counters).verified(),
                    ctorMode + " must verify as resolved structural evidence");
            assertEquals(0, counters.snapshotAdmission().rejectedUnverifiedMode());
        }
    }

    @Test
    void admitsConstrainedTier2DispatchAndRejectsAmbiguousUncorroboratedTier2() {
        StructuralQueryPlan plan = callersPlan(0.95);
        int tierCeiling = 2;
        GraphPath tier2Path = singleStepPath(
                "seed1", "n1", "com.example.Target.work()", GraphEdgeKind.CALLS, "INHERITED", 2);

        for (int fanOut : List.of(1, 2)) {
            Document constrained = new Document("n1", "unrelated body", Map.of(
                    "type", "METHOD",
                    "repositoryId", "repo",
                    RetrievalConstants.METADATA_GRAPH_GENERATION_ID, "g1",
                    RetrievalConstants.METADATA_GRAPH_STATUS, "coherent",
                    RetrievalConstants.METADATA_GRAPH_PATHS, List.of(singleStepPath(
                            "seed1", "n1", "com.example.Target.work()", GraphEdgeKind.CALLS, "INHERITED", 2, fanOut)),
                    RetrievalConstants.METADATA_RETRIEVAL_ROUTES, List.of(RetrievalConstants.ROUTE_GRAPH)));
            var counters = new EvaluationScope.GraphTraceCounters();
            assertTrue(StructuralEvidenceAssessment.assess(constrained, plan, tierCeiling, true, true, counters).verified(),
                    "Tier-2 dispatch with fan-out " + fanOut + " should not require lexical corroboration");
            assertEquals(0, counters.snapshotAdmission().rejectedUncorroboratedTier2());
        }

        // Broad fan-out (>= 3) or missing fan-out remains conservative and requires corroboration
        Document broad = new Document("n1", "unrelated body", Map.of(
                "type", "METHOD",
                "repositoryId", "repo",
                RetrievalConstants.METADATA_GRAPH_GENERATION_ID, "g1",
                RetrievalConstants.METADATA_GRAPH_STATUS, "coherent",
                RetrievalConstants.METADATA_GRAPH_PATHS, List.of(tier2Path),
                RetrievalConstants.METADATA_DISPATCH_FANOUT_COUNT, 3,
                RetrievalConstants.METADATA_RETRIEVAL_ROUTES, List.of(RetrievalConstants.ROUTE_GRAPH)));
        var broadCounters = new EvaluationScope.GraphTraceCounters();
        assertFalse(StructuralEvidenceAssessment.assess(broad, plan, tierCeiling, true, true, broadCounters).verified());
        assertEquals(1, broadCounters.snapshotAdmission().rejectedUncorroboratedTier2());

        Document unknown = candidateDoc("n1", tier2Path);
        var unknownCounters = new EvaluationScope.GraphTraceCounters();
        assertFalse(StructuralEvidenceAssessment.assess(unknown, plan, tierCeiling, true, true, unknownCounters).verified());
        assertEquals(1, unknownCounters.snapshotAdmission().rejectedUncorroboratedTier2());
    }

    @Test
    void rejectsStaleCountsAndConflictingGenerations() {
        var path = singleStepPath("seed1", "n1", "com.example.Target.work()", GraphEdgeKind.CALLS, "INHERITED", 2, 1);
        var meta = new java.util.HashMap<>(candidateDoc("n1", path).getMetadata());
        meta.put(RetrievalConstants.METADATA_GENERATION_ID, "g2");
        assertFalse(StructuralEvidenceAssessment.assess(new Document("n1", "body", meta), callersPlan(0.95),
                2, true, true, new EvaluationScope.GraphTraceCounters()).verified());
        meta.remove(RetrievalConstants.METADATA_GRAPH_GENERATION_ID);
        var hit = new com.shravan.astra.model.graph.GraphTraversalHit("n1", 1, 1, null, List.of(),
                List.of(path), 1, 2, "g1");
        var before = Map.copyOf(meta);
        GraphEvidenceMerger.applyTraversalHit(meta, hit);
        assertEquals(before, meta);

        var unknown = singleStepPath("seed1", "n1", "com.example.Target.work()", GraphEdgeKind.CALLS, "INHERITED", 2);
        for (Object value : List.of(4294967297L, 2.9, "1", 0, -1, 1)) {
            var stale = new java.util.HashMap<>(candidateDoc("n1", unknown).getMetadata());
            stale.put(RetrievalConstants.METADATA_DISPATCH_FANOUT_COUNT, value);
            var doc = new Document("n1", "body", stale);
            assertFalse(StructuralEvidenceAssessment.assess(doc, callersPlan(0.95), 2, true, true,
                    new EvaluationScope.GraphTraceCounters()).verified());
            var stripped = GraphEvidenceMerger.stripGraphEvidence(doc).getMetadata();
            assertFalse(stripped.containsKey(RetrievalConstants.METADATA_DISPATCH_FANOUT_COUNT));
            assertFalse(stripped.containsKey(RetrievalConstants.METADATA_GRAPH_PATHS));
        }
    }

    @Test
    void unrelatedNarrowDispatchCannotCertifyBroadClause() {
        var narrow = singleStepPath("other", "n1", "com.example.Other.run()", GraphEdgeKind.CALLS, "INHERITED", 2, 1);
        var broad = singleStepPath("seed1", "n1", "com.example.Target.work()", GraphEdgeKind.CALLS, "INHERITED", 2, 3);
        var meta = new java.util.HashMap<>(candidateDoc("n1", narrow).getMetadata());
        GraphEvidenceMerger.mergeEvidence(meta, candidateDoc("n1", broad).getMetadata());
        assertEquals(2, GraphEvidenceMerger.extractPaths(meta).size());
        assertFalse(StructuralEvidenceAssessment.assess(new Document("n1", "body", meta), callersPlan(0.95),
                2, true, true, new EvaluationScope.GraphTraceCounters()).verified());
    }
}
