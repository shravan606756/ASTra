package com.shravan.astra.model.retrieval;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable structural query plan capturing coupled {@link QualifiedTarget}s, ordered
 * {@link RelationshipClause}s, and generation-scoped distinct declaration counts.
 */
public record StructuralQueryPlan(String query, QueryIntent intent, List<QualifiedTarget> targets,
                                  List<RelationshipClause> clauses, Map<String, Integer> declarationCounts) {
    public enum Relation { LOCALIZATION, CALLERS, CALLEES, IMPLEMENTATIONS, INHERITANCE, WORKFLOW, UNCERTAIN }
    public enum Direction { NONE, INCOMING, OUTGOING, BOTH }

    public record RelationshipClause(List<QualifiedTarget> anchors, Relation relation, Direction direction,
                                     Set<QualifiedTarget.EntityKind> answerKinds, double confidence, String reason) {
        public RelationshipClause {
            anchors = (anchors == null) ? List.of() : List.copyOf(anchors);
            relation = (relation != null) ? relation : Relation.UNCERTAIN;
            direction = (direction != null) ? direction : Direction.NONE;
            answerKinds = (answerKinds == null) ? Set.of() : Set.copyOf(answerKinds);
            reason = (reason == null) ? "" : reason;
        }
    }

    public StructuralQueryPlan {
        query = (query == null) ? "" : query;
        intent = (intent != null) ? intent : QueryIntent.UNKNOWN;
        targets = (targets == null) ? List.of() : List.copyOf(targets);
        clauses = (clauses == null) ? List.of() : List.copyOf(clauses);
        declarationCounts = (declarationCounts == null) ? Map.of() : Map.copyOf(declarationCounts);
    }

    public StructuralQueryPlan(String query, QueryIntent intent, List<QualifiedTarget> targets,
                               List<RelationshipClause> clauses) {
        this(query, intent, targets, clauses, Map.of());
    }

    public Relation primaryRelation() {
        if (clauses.isEmpty()) {
            return Relation.UNCERTAIN;
        }
        return clauses.get(0).relation();
    }

    public boolean isUncertain() {
        return clauses.isEmpty() || clauses.stream()
                .allMatch(c -> c.relation() == Relation.UNCERTAIN || c.confidence() < 0.5);
    }

    public boolean supportsSelectiveExpansion() {
        return clauses.stream().anyMatch(c -> c.confidence() >= 0.8
                && c.relation() != Relation.LOCALIZATION
                && c.relation() != Relation.UNCERTAIN);
    }

    /**
     * Returns {@code true} when this plan contains at least one non-localization,
     * non-uncertain structural clause with high confidence ({@code >= 0.8}) and at least
     * one anchor carrying a non-null {@link QualifiedTarget#owner()} (qualified callables
     * or type anchors). Unqualified bare-method anchors fall through to
     * {@link #hasAmbiguousOrUnboundStructuralClause()} ({@code SELECTIVE}).
     */
    public boolean hasConfidentBoundStructuralClause() {
        return clauses.stream().anyMatch(c -> c.confidence() >= 0.8
                && c.relation() != Relation.LOCALIZATION
                && c.relation() != Relation.UNCERTAIN
                && c.anchors().stream().anyMatch(a -> a.owner() != null));
    }

    /**
     * Returns {@code true} when this plan expresses structural intent that should remain
     * bounded ({@code SELECTIVE}) rather than fully promoted: a high-confidence structural
     * clause lacking any owned anchor (unbound or unqualified method only), or a
     * medium-confidence ({@code >= 0.5 && < 0.8}) ambiguous structural clause.
     */
    public boolean hasAmbiguousOrUnboundStructuralClause() {
        return !hasConfidentBoundStructuralClause()
                && clauses.stream().anyMatch(c -> c.relation() != Relation.LOCALIZATION
                        && c.relation() != Relation.UNCERTAIN
                        && c.confidence() >= 0.5);
    }

    /**
     * Returns {@code true} when all clauses are explicit localization/definition lookups
     * ({@link Relation#LOCALIZATION} with reason {@code "PURE_LOCALIZATION"}) and no
     * structural expansion clauses are present. Fallback {@code DEFAULT_LOCALIZATION}
     * clauses for unparsed symbols do not suppress explicit intent-based policies.
     */
    public boolean isExplicitLocalization() {
        return !clauses.isEmpty()
                && clauses.stream().allMatch(c -> c.relation() == Relation.LOCALIZATION
                        && "PURE_LOCALIZATION".equals(c.reason()));
    }

    /**
     * Returns {@code true} when every high-confidence structural clause is
     * {@link Relation#WORKFLOW}.
     */
    public boolean isWorkflowOnly() {
        List<RelationshipClause> structural = clauses.stream()
                .filter(c -> c.confidence() >= 0.8
                        && c.relation() != Relation.LOCALIZATION
                        && c.relation() != Relation.UNCERTAIN)
                .toList();
        return !structural.isEmpty()
                && structural.stream().allMatch(c -> c.relation() == Relation.WORKFLOW);
    }
}
