package com.shravan.jcode_intelligence.model;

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
}
