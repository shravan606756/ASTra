package com.shravan.astra.service.retrieval;

import com.shravan.astra.model.retrieval.QualifiedTarget;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.model.retrieval.StructuralQueryPlan.*;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Deterministic planner transforming a user query and {@link QueryIntent} into an immutable
 * {@link StructuralQueryPlan} with coupled {@link QualifiedTarget}s and ordered
 * {@link RelationshipClause}s.
 */
public final class StructuralQueryPlanner {

    private static final Pattern PURE_DEFINITION_OR_LOCATION_PATTERN = Pattern.compile(
            "^\\s*(?:"
                    + "where\\s+is\\s+.+?\\s+(?:located|implemented|defined)\\??"
                    + "|what\\s+is\\s+.+?\\??"
                    + "|explain\\s+.+?\\s+class\\s+responsibilities\\??"
                    + "|which\\s+class\\s+represents\\s+.+?\\??"
                    + "|explain\\s+.+?\\s+method\\s+implementation\\??"
                    + "|how\\s+is\\s+.+?\\s+implemented\\??"
                    + "|find\\s+where\\s+.+?\\s+(?:is\\s+)?(?:defined|located)\\??"
                    + ")\\s*$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern CALLEES_PATTERN = Pattern.compile(
            "\\bcallees?\\b"
                    + "|\\b(?:what|which)\\b[^?]*\\b(?:does|do)\\b(?!\\s+not\\b)[^?]*\\b(?:call|invoke|use|reference|depend\\s+on)\\b"
                    + "|\\b(?:dependencies|collaborators)\\s+of\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern CALLERS_PATTERN = Pattern.compile(
            "\\b(callers?|who\\s+calls?|what\\s+calls?|which\\b[^?]*\\bcalls?|calls?\\s+to|(?:which|who|where|what|when)\\b[^?]*\\b(?:uses?|used|throws?|thrown|invokes?|references?))\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern IMPLEMENTATIONS_PATTERN = Pattern.compile(
            "\\b(implements?|implementations|implementing)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern INHERITANCE_PATTERN = Pattern.compile(
            "\\b(extends?|extending|extended|hierarch\\w*|subclass\\w*|subtype\\w*|inherit\\w*|overrid\\w*|superclass\\w*|supertype\\w*)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern WORKFLOW_PATTERN = Pattern.compile(
            "\\b(?:workflow|pipeline|trace|delegat(?:e|es|ed|ion)|relat(?:e|es|ed)\\s+to)\\b"
                    + "|\\bexpand\\b[^?]*\\busing\\b"
                    + "|\\bhow\\b[^?]*\\b(?:comput(?:e|es|ed)|resolv(?:e|es|ed)|execut(?:e|es|ed))\\b",
            Pattern.CASE_INSENSITIVE
    );

    private StructuralQueryPlanner() {
    }

    public static boolean isPureDefinitionOrLocation(String query) {
        if (query == null || query.isBlank()) {
            return false;
        }
        String normalized = query.trim();
        if (!PURE_DEFINITION_OR_LOCATION_PATTERN.matcher(normalized).matches()) {
            return false;
        }
        // Guard against "where is X defined and when is it thrown?" matching greedy "where is .+ defined"
        String masked = maskQualifiedSymbols(normalized);
        return detectRelations(masked, QueryIntent.UNKNOWN, false).isEmpty()
                && !masked.matches("(?i).*\\b(?:thrown|throws|used|uses|invokes?|references?)\\b.*");
    }

    public static StructuralQueryPlan plan(String query, QueryIntent intent) {
        String text = query == null ? "" : query.trim();
        QueryIntent effectiveIntent = intent != null ? intent : QueryIntent.UNKNOWN;
        SymbolExtractor extractor = new SymbolExtractor();
        List<QualifiedTarget> targets = extractor.extractTargets(text);

        if (isPureDefinitionOrLocation(text)) {
            return new StructuralQueryPlan(text, effectiveIntent, targets,
                    List.of(buildClause(targets, Relation.LOCALIZATION, 0.9, "PURE_LOCALIZATION")));
        }

        List<RelationshipClause> clauses = extractClauses(text, effectiveIntent, targets, extractor);
        if (clauses.isEmpty()) {
            if (effectiveIntent == QueryIntent.ARCHITECTURE || effectiveIntent == QueryIntent.DESIGN) {
                clauses = List.of(buildClause(targets, Relation.UNCERTAIN, 0.25, "UNCERTAIN"));
            } else if (!targets.isEmpty() || effectiveIntent == QueryIntent.CLASS
                    || effectiveIntent == QueryIntent.METHOD || effectiveIntent == QueryIntent.SEARCH) {
                clauses = List.of(buildClause(targets, Relation.LOCALIZATION,
                        targets.isEmpty() ? 0.6 : 0.9, "DEFAULT_LOCALIZATION"));
            } else {
                clauses = List.of(buildClause(targets, Relation.UNCERTAIN, 0.25, "UNCERTAIN"));
            }
        }
        return new StructuralQueryPlan(text, effectiveIntent, targets, clauses);
    }

    private static List<RelationshipClause> extractClauses(String text,
                                                            QueryIntent intent,
                                                            List<QualifiedTarget> allTargets,
                                                            SymbolExtractor extractor) {
        String[] segments = text.split("\\s*(?:;|\\band\\b|\\bthen\\b)\\s*");
        List<RelationshipClause> rawClauses = new ArrayList<>();
        int previousSegmentStart = 0;

        for (String segment : segments) {
            if (segment.isBlank()) {
                continue;
            }
            List<QualifiedTarget> segmentTargets = extractor.extractTargets(segment);
            List<QualifiedTarget> anchors = !segmentTargets.isEmpty() ? segmentTargets : allTargets;
            List<Relation> matched = detectRelations(maskQualifiedSymbols(segment), intent, segments.length == 1);
            if (matched.isEmpty() && !segmentTargets.isEmpty() && !rawClauses.isEmpty()) {
                // Coordinated targets inherit each relation expressed in the preceding segment.
                for (int i = previousSegmentStart; i < rawClauses.size(); i++) {
                    RelationshipClause previous = rawClauses.get(i);
                    Set<QualifiedTarget> combined = new LinkedHashSet<>(previous.anchors());
                    combined.addAll(segmentTargets);
                    rawClauses.set(i, new RelationshipClause(List.copyOf(combined), previous.relation(),
                            previous.direction(), previous.answerKinds(), previous.confidence(), previous.reason()));
                }
            }
            if (!matched.isEmpty()) {
                previousSegmentStart = rawClauses.size();
            }
            for (Relation relation : matched) {
                rawClauses.add(buildClause(anchors, relation, 0.9, segment));
            }
        }
        if (rawClauses.isEmpty() && segments.length > 1) {
            for (Relation relation : detectRelations(maskQualifiedSymbols(text), intent, true)) {
                rawClauses.add(buildClause(allTargets, relation, 0.9, text));
            }
        }
        if (rawClauses.stream().anyMatch(c -> c.relation() == Relation.WORKFLOW)
                && rawClauses.stream().noneMatch(c -> c.relation() != Relation.WORKFLOW)) {
            // A workflow question has one flow spanning its coordinated participants.
            return List.of(buildClause(allTargets, Relation.WORKFLOW, 0.9, text));
        }
        if (rawClauses.size() > 1) {
            rawClauses.sort(Comparator.comparingInt(c -> priorityOrder(c.relation())));
        }
        return rawClauses;
    }

    private static List<Relation> detectRelations(String text, QueryIntent intent, boolean allowIntentWorkflowFallback) {
        List<Relation> found = new ArrayList<>();
        if (CALLEES_PATTERN.matcher(text).find()) {
            found.add(Relation.CALLEES);
        } else if (CALLERS_PATTERN.matcher(text).find()) {
            found.add(Relation.CALLERS);
        }
        if (IMPLEMENTATIONS_PATTERN.matcher(text).find()) {
            found.add(Relation.IMPLEMENTATIONS);
        }
        if (INHERITANCE_PATTERN.matcher(text).find()) {
            found.add(Relation.INHERITANCE);
        }
        boolean namedResolutionExplanation = (intent == QueryIntent.CLASS || intent == QueryIntent.METHOD)
                && text.matches("(?i).*\\bexplain\\b[^?]*\\bresolution logic\\s+in\\s+[A-Z][\\w$]*.*");
        if ((found.isEmpty() && allowIntentWorkflowFallback && intent == QueryIntent.WORKFLOW)
                || namedResolutionExplanation || WORKFLOW_PATTERN.matcher(text).find()) {
            found.add(Relation.WORKFLOW);
        }
        return found;
    }

    private static String maskQualifiedSymbols(String text) {
        return text.replaceAll("\\b(?:[a-zA-Z_$][\\w$]*\\.)*[A-Z][\\w$]*(?:\\.|::)[a-zA-Z_$][\\w$]*(?:\\([^)]*\\))?", "TARGET")
                .replaceAll("\\b[a-z_$][\\w$]*\\([^)]*\\)", "TARGET");
    }

    private static int priorityOrder(Relation r) {
        return switch (r) {
            case CALLERS -> 0;
            case CALLEES -> 1;
            case IMPLEMENTATIONS -> 2;
            case INHERITANCE -> 3;
            case WORKFLOW -> 4;
            case LOCALIZATION -> 5;
            case UNCERTAIN -> 6;
        };
    }

    private static RelationshipClause buildClause(List<QualifiedTarget> anchors,
                                                    Relation relation,
                                                    double confidence,
                                                    String reason) {
        Direction direction = switch (relation) {
            case CALLERS -> Direction.INCOMING;
            case IMPLEMENTATIONS -> {
                String lower = reason.toLowerCase(Locale.ROOT);
                if (lower.matches(".*\\b(?:(?:what|which)\\s+(?:interfaces?\\s+)?does|does\\s+[A-Za-z_$][\\w$.]*)\\s+(?:[A-Za-z_$][\\w$.]*\\s+)?implement\\b.*")
                        || lower.matches(".*\\binterfaces?\\s+(?:are\\s+)?implemented\\s+by\\b.*")) {
                    yield Direction.OUTGOING;
                }
                yield Direction.INCOMING;
            }
            case CALLEES, WORKFLOW -> Direction.OUTGOING;
            case INHERITANCE -> {
                String lower = reason.toLowerCase(Locale.ROOT);
                if (lower.matches(".*\\b(?:subclasses?|subtypes?|extending|classes\\s+(?:that\\s+)?(?:extend|inherit\\s+from))\\b.*")) yield Direction.INCOMING;
                if (lower.matches(".*\\b(?:superclasses?|supertypes?|parent class|(?:what|which)\\s+does.*extend)\\b.*")) yield Direction.OUTGOING;
                yield Direction.BOTH;
            }
            default -> Direction.NONE;
        };
        Set<QualifiedTarget.EntityKind> kinds = switch (relation) {
            case IMPLEMENTATIONS, INHERITANCE -> Set.of(QualifiedTarget.EntityKind.TYPE, QualifiedTarget.EntityKind.METHOD);
            case WORKFLOW -> Set.of(QualifiedTarget.EntityKind.TYPE, QualifiedTarget.EntityKind.METHOD, QualifiedTarget.EntityKind.CONSTRUCTOR);
            case CALLERS, CALLEES -> Set.of(QualifiedTarget.EntityKind.METHOD, QualifiedTarget.EntityKind.CONSTRUCTOR);
            default -> Set.of(QualifiedTarget.EntityKind.TYPE, QualifiedTarget.EntityKind.MEMBER, QualifiedTarget.EntityKind.FIELD);
        };
        return new RelationshipClause(anchors, relation, direction, kinds, confidence, reason);
    }
}
