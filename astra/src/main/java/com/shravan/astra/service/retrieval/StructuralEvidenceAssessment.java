package com.shravan.astra.service.retrieval;

import com.shravan.astra.model.retrieval.QualifiedTarget;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.model.calls.CallSiteEvidence;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphPathStep;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import org.springframework.ai.document.Document;

import java.util.*;

/**
 * Request-local evidence eligibility and the three path features shared by
 * candidate admission and ranking. Scalar graph metadata is display-only.
 */
record StructuralEvidenceAssessment(double relation, double confidence, double seedSupport, double role,
                                    Set<String> pathKeys, Set<String> coverage) {
    static final StructuralEvidenceAssessment EMPTY =
            new StructuralEvidenceAssessment(0, 0, 0, 0, Set.of(), Set.of());

    boolean verified() {
        return relation > 0;
    }

    private static final Set<String> VERIFIED_RESOLUTION_MODES = Set.of(
            "SYMBOL", "DIRECT", "STATIC", "SUPER_CALL", "CHAIN", "VAR", "INTERFACE_DISPATCH",
            "INHERITED", "OVERLOAD", "HIERARCHY", "OVERRIDE", "FAN_OUT", "OVERRIDE_FAN_OUT",
            "CONSTRUCTOR", "THIS_CONSTRUCTOR", "SUPER_CONSTRUCTOR", "METHOD_REF");
    private static final Set<String> CORROBORATION_MODES = Set.of("FAN_OUT", "OVERRIDE_FAN_OUT", "INHERITED");
    static final double METHOD_REF_COMPATIBILITY = 0.80;
    static final int CONSTRAINED_DISPATCH_MAX_FANOUT = 2;

    private record Witness(GraphPath path, String seed, String binding, double compatibility) {}

    private enum RejectionReason {
        UNVERIFIED_MODE,
        METHOD_REF,
        UNCORROBORATED_TIER2,
        ANCHOR_MISMATCH,
        UNCERTAIN_PLAN
    }

    static StructuralEvidenceAssessment assess(Document doc, StructuralQueryPlan plan, int tierCeiling) {
        return assess(doc, plan, tierCeiling, true, true, null);
    }

    static StructuralEvidenceAssessment assess(Document doc, StructuralQueryPlan plan, int tierCeiling,
                                                boolean graphPermitted, boolean callSitesPermitted) {
        return assess(doc, plan, tierCeiling, graphPermitted, callSitesPermitted, null);
    }

    static StructuralEvidenceAssessment assess(Document doc, StructuralQueryPlan plan, int tierCeiling,
                                                boolean graphPermitted, boolean callSitesPermitted,
                                                EvaluationScope.GraphTraceCounters counters) {
        if (doc == null || plan == null) return EMPTY;
        if (!plan.supportsSelectiveExpansion()) {
            if (counters != null) counters.addRejectedUncertainPlan(1);
            return EMPTY;
        }
        EnumSet<RejectionReason> reasons = counters != null ? EnumSet.noneOf(RejectionReason.class) : null;
        Map<String, Object> meta = doc.getMetadata();
        String type = String.valueOf(meta.getOrDefault("type", ""));
        Map<String, String> seeds = new HashMap<>();
        Set<String> keys = new HashSet<>();
        Set<String> coverage = new HashSet<>();
        double relation = 0;
        double confidence = 0;
        double bestConfidence = -1;
        double bestRole = 0;
        Set<String> coveredClauses = new HashSet<>();
        for (var clause : plan.clauses()) {
            if (clause.confidence() < 0.8) {
                if (reasons != null) reasons.add(RejectionReason.UNCERTAIN_PLAN);
                continue;
            }
            if (!eligibleForClause(type, clause)) continue;
            var policy = EdgeTraversalProfile.resolveRelationPolicy(plan, clause);
            if (policy == EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT) continue;
            List<CallSiteEvidence> calls = callSitesPermitted ? GraphEvidenceMerger.extractCallSiteEvidence(meta).stream()
                    .filter(ev -> verifiedCall(ev, doc, clause)).toList() : List.of();
            List<Witness> compatible = new ArrayList<>();
            List<GraphPath> paths = graphPermitted ? GraphEvidenceMerger.extractPaths(meta) : List.of();
            for (GraphPath path : paths) {
                if (path.pathTier() == null || path.pathTier() > tierCeiling || path.pathConfidence() <= 0) continue;
                if (!validPath(path, doc, reasons)) continue;
                GraphPathStep first = path.steps().get(0);
                String seedBinding = incoming(first) ? first.targetBinding() : first.sourceBinding();
                String binding = boundTarget(seedBinding, clause.anchors(), clause.relation());
                if (binding == null && clause.anchors().isEmpty()
                        && clause.relation() == StructuralQueryPlan.Relation.WORKFLOW
                        && "DENSE_SPARSE_CONSENSUS".equals(path.seedOrigin())) {
                    binding = seedBinding;
                }
                if (binding == null) {
                    if (reasons != null) reasons.add(RejectionReason.ANCHOR_MISMATCH);
                    continue;
                }
                double compatibility = pathCompatibility(path, policy, reasons);
                if (compatibility > 0) {
                    compatible.add(new Witness(path, path.canonicalSeedKey(), binding, compatibility));
                }
            }

            boolean covered = false;
            for (Witness witness : compatible) {
                GraphPath path = witness.path();
                if (path.pathTier() > 1) {
                    boolean independent = compatible.stream().anyMatch(other -> other != witness
                            && other.path().pathTier() == 1 && !other.seed().isBlank()
                            && !witness.seed().isBlank() && !other.seed().equals(witness.seed())
                            && !other.path().seedNodeId().equals(path.seedNodeId()));
                    boolean callCorroboration = calls.stream().anyMatch(call ->
                            Objects.equals(witness.binding(), boundTarget(call.targetDisplay(), clause.anchors(), clause.relation())));
                    boolean constrainedDispatch = isConstrainedTier2Dispatch(path);
                    if (!independent && !callCorroboration && !constrainedDispatch && !textCorroborates(doc, witness.binding())) {
                        if (reasons != null) reasons.add(RejectionReason.UNCORROBORATED_TIER2);
                        continue;
                    }
                }
                covered = true;
                bestRole = Math.max(bestRole, pathRole(path, clause.relation()));
                if (!witness.seed().isBlank()) seeds.merge(path.seedNodeId(), witness.seed(),
                        (a, b) -> a.compareTo(b) <= 0 ? a : b);
                keys.add(path.canonicalEdgeSequenceKey());
                coverage.add(clause.relation() + "|" + witness.binding());
                // Take the highest confidence verified witness; its direction determines
                // relation credit, with direction breaking equal-confidence ties.
                double pathWeight = EvaluationScope.mechanisms().edgeConfidenceAndCallSiteCategoryEnabled()
                        ? path.pathConfidence() : 1.0;
                if (pathWeight > bestConfidence
                        || (pathWeight == bestConfidence && witness.compatibility() > relation)) {
                    bestConfidence = pathWeight;
                    relation = witness.compatibility();
                    confidence = pathWeight;
                }
            }
            for (CallSiteEvidence call : calls) {
                covered = true;
                bestRole = Math.max(bestRole, 0.85);
                coverage.add(clause.relation() + "|" + boundTarget(call.targetDisplay(), clause.anchors(), clause.relation()));
                double reliability = !EvaluationScope.mechanisms().edgeConfidenceAndCallSiteCategoryEnabled()
                        || call.category() == CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL ? 1.0 : 0.85;
                // A call occurrence is an alternative witness. It contributes no independent
                // graph seed and cannot stack another confidence or relation bonus.
                if (reliability > bestConfidence || (reliability == bestConfidence && relation < 1)) {
                    bestConfidence = reliability;
                    relation = 1;
                    confidence = reliability;
                }
            }
            if (covered) coveredClauses.add(clause.relation() + "|" + clause.direction() + "|"
                    + clause.anchors().stream().map(QualifiedTarget::symbol).sorted().toList());
        }
        if (coveredClauses.isEmpty()) {
            recordRejections(counters, reasons);
            return EMPTY;
        }
        double role = coveredClauses.size() > 1 && coverage.size() > 1 ? 1.0 : bestRole;
        return new StructuralEvidenceAssessment(relation, confidence, seedSupport(new HashSet<>(seeds.values()).size()), role,
                Set.copyOf(keys), Set.copyOf(coverage));
    }

    private static void recordRejections(EvaluationScope.GraphTraceCounters counters,
                                         EnumSet<RejectionReason> reasons) {
        if (counters == null || reasons == null || reasons.isEmpty()) {
            return;
        }
        for (RejectionReason reason : reasons) {
            switch (reason) {
                case UNVERIFIED_MODE -> counters.addRejectedUnverifiedMode(1);
                case METHOD_REF -> counters.addRejectedMethodRef(1);
                case UNCORROBORATED_TIER2 -> counters.addRejectedUncorroboratedTier2(1);
                case ANCHOR_MISMATCH -> counters.addRejectedAnchorMismatch(1);
                case UNCERTAIN_PLAN -> counters.addRejectedUncertainPlan(1);
            }
        }
    }

    private static double pathRole(GraphPath path, StructuralQueryPlan.Relation relation) {
        if (relation == StructuralQueryPlan.Relation.WORKFLOW) return 0.75;
        if (relation == StructuralQueryPlan.Relation.CALLERS || relation == StructuralQueryPlan.Relation.CALLEES) {
            long calls = path.steps().stream().filter(step -> switch (step.edgeKind()) {
                case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, INTERFACE_DISPATCH, METHOD_REF -> true;
                default -> false;
            }).count();
            if (calls > 1) return 0.55; // transitive caller/callee is contextual evidence
        }
        return 0.85;
    }

    /**
     * Returns {@code true} when a Tier-2 dispatch path is established by every Tier-2 step as uniquely or
     * tightly constrained ({@code dispatchFanOutCount} in {@code [1, CONSTRAINED_DISPATCH_MAX_FANOUT]}).
     * Broad or unknown fan-out continues to require independent, call-site, or lexical corroboration.
     */
    private static boolean isConstrainedTier2Dispatch(GraphPath path) {
        if (path == null || path.pathTier() == null || path.pathTier() != 2) {
            return false;
        }
        boolean hasCorroborationStep = false;
        for (GraphPathStep step : path.steps()) {
            if (step.edgeTier() != null && step.edgeTier() == 2) {
                String mode = step.resolutionMode().toUpperCase(Locale.ROOT);
                Integer count = step.dispatchFanOutCount();
                if (!CORROBORATION_MODES.contains(mode) || count == null || count < 1
                        || count > CONSTRAINED_DISPATCH_MAX_FANOUT) {
                    return false;
                }
                hasCorroborationStep = true;
            }
        }
        return hasCorroborationStep;
    }

    static StructuralEvidenceAssessment workflowDeclaration(Document doc, StructuralQueryPlan plan) {
        Map<String, Object> meta = doc.getMetadata();
        String type = String.valueOf(meta.getOrDefault("type", ""));
        for (var clause : plan.clauses()) {
            if (clause.relation() != StructuralQueryPlan.Relation.WORKFLOW || !answerKind(type, clause.answerKinds())) continue;
            for (QualifiedTarget anchor : clause.anchors()) {
                boolean declaration = anchor.member() == null
                        ? answerKind(type, Set.of(QualifiedTarget.EntityKind.TYPE))
                        : answerKind(type, Set.of(QualifiedTarget.EntityKind.METHOD, QualifiedTarget.EntityKind.CONSTRUCTOR));
                if (declaration && anchor.matchesOwner(meta) && anchor.matchesMember(meta) && anchor.matchesSignature(meta)) {
                    return new StructuralEvidenceAssessment(0, 0, 0, 0.70, Set.of(), Set.of());
                }
            }
        }
        return EMPTY;
    }

    static double seedSupport(int distinctSeeds) {
        return Math.min(1.0, Math.log1p(Math.max(0, distinctSeeds)) / Math.log(4));
    }

    /** Weakest directional transition determines compatibility of the whole path. */
    static double pathCompatibility(GraphPath path, EdgeTraversalProfile.TraversalRelationPolicy policy) {
        return pathCompatibility(path, policy, null);
    }

    private static double pathCompatibility(GraphPath path, EdgeTraversalProfile.TraversalRelationPolicy policy,
                                            EnumSet<RejectionReason> reasons) {
        if (path.steps().isEmpty()) return 0;
        double minimum = 1;
        for (GraphPathStep step : path.steps()) {
            if (step.edgeKind() == null || (!incoming(step) && !"OUTGOING".equalsIgnoreCase(step.direction()))) return 0;
            if (step.edgeKind() == com.shravan.astra.model.graph.GraphEdgeKind.METHOD_REF) {
                boolean callOrWorkflowPolicy = policy == EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING
                        || policy == EdgeTraversalProfile.TraversalRelationPolicy.CALLEES_OUTGOING
                        || policy == EdgeTraversalProfile.TraversalRelationPolicy.WORKFLOW_MIXED
                        || policy == EdgeTraversalProfile.TraversalRelationPolicy.PROFILE_DEFAULT;
                if (!callOrWorkflowPolicy) {
                    if (reasons != null) reasons.add(RejectionReason.METHOD_REF);
                    return 0;
                }
                double refDirMult = EdgeTraversalProfile.BALANCED.directionalMultiplier(step.edgeKind(), incoming(step), policy);
                if (refDirMult <= 0) {
                    if (reasons != null) reasons.add(RejectionReason.METHOD_REF);
                    return 0;
                }
                minimum = Math.min(minimum, Math.min(refDirMult, METHOD_REF_COMPATIBILITY));
                continue;
            }
            minimum = Math.min(minimum, EdgeTraversalProfile.BALANCED.directionalMultiplier(step.edgeKind(), incoming(step), policy));
        }
        if (policy == EdgeTraversalProfile.TraversalRelationPolicy.CALLERS_INCOMING
                || policy == EdgeTraversalProfile.TraversalRelationPolicy.CALLEES_OUTGOING) {
            boolean containsCall = path.steps().stream().anyMatch(step -> switch (step.edgeKind()) {
                case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, INTERFACE_DISPATCH, METHOD_REF -> true;
                default -> false;
            });
            if (!containsCall) return 0;
        }
        if (policy == EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_OUTGOING) {
            boolean containsImplements = path.steps().stream()
                    .anyMatch(step -> step.edgeKind() == com.shravan.astra.model.graph.GraphEdgeKind.IMPLEMENTS);
            if (!containsImplements) return 0;
        }
        return minimum;
    }

    private static boolean validPath(GraphPath path, Document doc, EnumSet<RejectionReason> reasons) {
        Map<String, Object> meta = doc.getMetadata();
        Object documentGeneration = meta.get(RetrievalConstants.METADATA_GENERATION_ID);
        Object graphGeneration = meta.get(RetrievalConstants.METADATA_GRAPH_GENERATION_ID);
        if (documentGeneration != null && !documentGeneration.toString().equals(path.generationId())) return false;
        if (graphGeneration != null && !graphGeneration.toString().equals(path.generationId())) return false;
        if (path.repositoryId() != null && meta.get("repositoryId") != null
                && !path.repositoryId().equals(meta.get("repositoryId").toString())) return false;
        Object status = meta.get(RetrievalConstants.METADATA_GRAPH_STATUS);
        if (status != null && !"coherent".equalsIgnoreCase(status.toString())) return false;
        String cursor = path.seedNodeId();
        String cursorFragmentGroup = path.seedFragmentGroup();
        for (GraphPathStep step : path.steps()) {
            String mode = step.resolutionMode().toUpperCase(Locale.ROOT);
            if (step.edgeId().isBlank() || !VERIFIED_RESOLUTION_MODES.contains(mode)) {
                if (reasons != null) reasons.add(RejectionReason.UNVERIFIED_MODE);
                return false;
            }
            if (CORROBORATION_MODES.contains(mode) && step.edgeTier() < 2) {
                if (reasons != null) reasons.add(RejectionReason.UNVERIFIED_MODE);
                return false;
            }
            boolean isIncoming = incoming(step);
            String start = isIncoming ? step.targetNodeId() : step.sourceNodeId();
            String startFragmentGroup = isIncoming ? step.targetFragmentGroup() : step.sourceFragmentGroup();
            if (start.isBlank()) return false;
            if (!cursor.isBlank() && !cursor.equals(start)) {
                if (cursorFragmentGroup == null || cursorFragmentGroup.isBlank()
                        || !cursorFragmentGroup.equals(startFragmentGroup)) {
                    return false;
                }
            }
            cursor = isIncoming ? step.sourceNodeId() : step.targetNodeId();
            cursorFragmentGroup = isIncoming ? step.sourceFragmentGroup() : step.targetFragmentGroup();
        }
        Object aliases = meta.get(RetrievalConstants.METADATA_GRAPH_NODE_IDS);
        return !cursor.isBlank() && (cursor.equals(doc.getId()) || cursor.equals(meta.get("chunkId"))
                || aliases instanceof Collection<?> ids && ids.contains(cursor));
    }

    private static boolean incoming(GraphPathStep step) {
        return "INCOMING".equalsIgnoreCase(step.direction());
    }

    private static String boundTarget(String identity, List<QualifiedTarget> anchors) {
        return boundTarget(identity, anchors, null);
    }

    /**
     * Binds a path seed binding or call target display string to a matching query anchor.
     *
     * <p>Execution relations ({@code WORKFLOW}, {@code CALLEES}, {@code CALLERS}) allow a
     * type-only anchor ({@code owner != null && member == null}) to bind owned member paths
     * when the normalized owner matches, whereas hierarchy/type relations and member-specific
     * anchors remain strictly restricted to their declared member scope.
     */
    static String boundTarget(String identity,
                              List<QualifiedTarget> anchors,
                              StructuralQueryPlan.Relation relation) {
        if (identity == null || identity.isBlank()) return null;
        QualifiedTarget parsed = QualifiedTarget.parseTargetKey(identity);
        if (parsed == null) {
            return null;
        }
        String sigIdentity = parsed.member() != null && parsed.erasedSignature() != null
                ? parsed.member() + "(" + String.join(",", parsed.erasedSignature()) + ")"
                : null;
        boolean allowTypeOwnedMember = relation == StructuralQueryPlan.Relation.WORKFLOW
                || relation == StructuralQueryPlan.Relation.CALLEES
                || relation == StructuralQueryPlan.Relation.CALLERS;
        for (QualifiedTarget anchor : anchors) {
            if (anchor.owner() != null && !ownerMatches(anchor.owner(), parsed.owner())) continue;
            if (anchor.member() != null && !anchor.member().equals(parsed.member())) continue;
            if (anchor.member() == null && parsed.member() != null) {
                if (!allowTypeOwnedMember || anchor.owner() == null) continue;
            }
            if (anchor.erasedSignature() != null) {
                if (sigIdentity == null) continue;
                if (!anchor.matchesSignature(Map.of("identityKey", sigIdentity))) continue;
            }
            return anchor.symbol();
        }
        return null;
    }

    private static boolean ownerMatches(String expected, String actual) {
        return QualifiedTarget.ownerMatches(expected, actual);
    }

    private static boolean verifiedCall(CallSiteEvidence call, Document doc, StructuralQueryPlan.RelationshipClause clause) {
        if (clause.relation() != StructuralQueryPlan.Relation.CALLERS
                || !call.resolved() || !call.verified()
                || call.answerClassification() != CallSiteEvidence.AnswerClassification.DIRECT_ANSWER
                || (call.category() != CallSiteEvidence.CallSiteCategory.CONFIRMED_CALL
                    && call.category() != CallSiteEvidence.CallSiteCategory.INTERFACE_DISPATCH)) return false;
        return callBindsToDocument(call, doc, clause);
    }

    static boolean hasBoundSupportingCallSite(Document doc, StructuralQueryPlan plan) {
        return plan.clauses().stream().filter(c -> c.relation() == StructuralQueryPlan.Relation.CALLERS)
                .anyMatch(clause -> GraphEvidenceMerger.extractCallSiteEvidence(doc.getMetadata()).stream()
                        .anyMatch(call -> call.category() != CallSiteEvidence.CallSiteCategory.UNRESOLVED_CANDIDATE
                                && call.answerClassification() == CallSiteEvidence.AnswerClassification.SUPPORTING_EVIDENCE
                                && callBindsToDocument(call, doc, clause)));
    }

    private static boolean callBindsToDocument(CallSiteEvidence call, Document doc, StructuralQueryPlan.RelationshipClause clause) {
        Map<String, Object> meta = doc.getMetadata();
        if (call.repositoryId() != null && meta.get("repositoryId") != null
                && !call.repositoryId().equals(meta.get("repositoryId"))) return false;
        if (call.sparseGenerationId() != null && meta.get(RetrievalConstants.METADATA_GENERATION_ID) != null
                && !call.sparseGenerationId().equals(meta.get(RetrievalConstants.METADATA_GENERATION_ID))) return false;
        boolean callerMatches = !call.callerChunkId().isBlank()
                && (call.callerChunkId().equals(doc.getId()) || call.callerChunkId().equals(meta.get("chunkId")));
        if (!callerMatches && call.callerChunkId().equals(meta.get("parentCallableId"))
                && meta.get("startLine") instanceof Number start && meta.get("endLine") instanceof Number end) {
            callerMatches = call.callLine() >= start.intValue() && call.callLine() <= end.intValue();
        }
        if (!callerMatches) return false;
        String binding = boundTarget(call.targetDisplay(), clause.anchors(), clause.relation());
        return binding != null && clause.anchors().stream().anyMatch(anchor -> anchor.symbol().equals(binding)
                && (anchor.owner() == null || ownerMatches(anchor.owner(), call.canonicalTargetOwner()))
                && (anchor.member() == null || anchor.member().equals(call.canonicalTargetMember()))
                && (anchor.erasedSignature() == null || call.actualTargetSignature() == null
                    && call.repositoryId() == null // restricted historical in-memory evidence representation
                    || call.actualTargetSignature() != null
                        && anchor.matchesSignature(Map.of("identityKey", call.actualTargetSignature()))));
    }

    private static boolean textCorroborates(Document doc, String binding) {
        Object routes = doc.getMetadata().get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        Collection<?> collection = routes instanceof Collection<?> values ? values
                : routes instanceof String route ? List.of(route) : List.of();
        if (!collection.contains(RetrievalConstants.ROUTE_VECTOR) && !collection.contains(RetrievalConstants.ROUTE_SPARSE)) return false;
        // Require the actual target token in retrieved text, not merely the presence of a text route.
        return doc.getText() != null && java.util.regex.Pattern.compile("(?<![\\w$])"
                + java.util.regex.Pattern.quote(binding) + "(?![\\w$])").matcher(doc.getText()).find();
    }

    private static boolean eligibleForClause(String type, StructuralQueryPlan.RelationshipClause clause) {
        if (!answerKind(type, clause.answerKinds())) {
            return false;
        }
        if (clause.relation() == StructuralQueryPlan.Relation.IMPLEMENTATIONS
                && clause.direction() == StructuralQueryPlan.Direction.OUTGOING) {
            return "INTERFACE".equalsIgnoreCase(type);
        }
        return true;
    }

    private static boolean answerKind(String type, Set<QualifiedTarget.EntityKind> kinds) {
        if (kinds.isEmpty()) return true;
        return switch (type.toUpperCase(Locale.ROOT)) {
            case "CLASS", "INTERFACE", "ENUM", "RECORD", "ANNOTATION" -> kinds.contains(QualifiedTarget.EntityKind.TYPE);
            case "METHOD", "METHOD_FRAGMENT" -> kinds.contains(QualifiedTarget.EntityKind.METHOD) || kinds.contains(QualifiedTarget.EntityKind.MEMBER);
            case "CONSTRUCTOR" -> kinds.contains(QualifiedTarget.EntityKind.CONSTRUCTOR) || kinds.contains(QualifiedTarget.EntityKind.METHOD);
            case "FIELD" -> kinds.contains(QualifiedTarget.EntityKind.FIELD);
            default -> false;
        };
    }
}
