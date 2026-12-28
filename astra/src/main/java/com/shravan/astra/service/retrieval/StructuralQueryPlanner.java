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

    private static final Set<String> QUESTION_WORDS = Set.of("what", "which", "who", "where", "when");
    private static final Set<String> OUTGOING_VERBS = Set.of("call", "invoke", "use", "reference");
    private static final Set<String> OUTGOING_AUX_REJECT_NEXT = Set.of(
            "not", "i", "we", "you", "they", "one", "someone",
            "call", "calls", "invoke", "invokes", "use", "uses",
            "reference", "references", "depend", "depends");
    private static final Set<String> CLAUSE_BREAKS = Set.of(
            "because", "if", "when", "where", "while", "that", "who", "which", "and", "or");
    private static final Set<String> CALLER_VERBS = Set.of(
            "calls", "use", "uses", "used",
            "throw", "throws", "thrown",
            "invoke", "invokes",
            "reference", "references");
    private static final Set<String> CALL_NOUN_MODIFIERS = Set.of(
            "a", "an", "the", "method", "static", "constructor", "function",
            "interface", "recursive", "virtual", "direct", "indirect", "nested", "chained");
    private static final Set<String> WORKFLOW_EXACT_TOKENS = Set.of(
            "workflow", "pipeline", "trace", "delegate", "delegates", "delegated", "delegation");
    private static final Set<String> WORKFLOW_HOW_VERBS = Set.of(
            "compute", "computes", "computed",
            "resolve", "resolves", "resolved",
            "execute", "executes", "executed");
    private static final int MAX_CLAUSE_LOOKAHEAD = 12;
    private static final int MAX_CALLER_WINDOW = 16;

    private static final Pattern IMPLEMENTATIONS_PATTERN = Pattern.compile(
            "\\b(implements?|implementations|implementing)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern INHERITANCE_PATTERN = Pattern.compile(
            "\\b(extends?|extending|extended|hierarch\\w*|subclass\\w*|subtype\\w*|inherit\\w*|overrid\\w*|superclass\\w*|supertype\\w*)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern RESOLUTION_LOGIC_PATTERN = Pattern.compile(
            "\\bexplain\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern RESOLUTION_LOGIC_TARGET_PATTERN = Pattern.compile(
            "\\bresolution\\s+logic\\s+in\\s+[A-Z][\\w$]*",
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
        List<String> tokens = tokenizeLowerWords(text);
        if (matchesOutgoingCallee(tokens)) {
            found.add(Relation.CALLEES);
        } else if (matchesIncomingCaller(tokens)) {
            found.add(Relation.CALLERS);
        }
        if (IMPLEMENTATIONS_PATTERN.matcher(text).find()) {
            found.add(Relation.IMPLEMENTATIONS);
        }
        if (INHERITANCE_PATTERN.matcher(text).find()) {
            found.add(Relation.INHERITANCE);
        }
        boolean namedResolutionExplanation = (intent == QueryIntent.CLASS || intent == QueryIntent.METHOD)
                && RESOLUTION_LOGIC_PATTERN.matcher(text).find()
                && RESOLUTION_LOGIC_TARGET_PATTERN.matcher(text).find();
        if ((found.isEmpty() && allowIntentWorkflowFallback && intent == QueryIntent.WORKFLOW)
                || namedResolutionExplanation || matchesWorkflow(tokens)) {
            found.add(Relation.WORKFLOW);
        }
        return found;
    }

    /** Linear-time word tokenizer over ASCII letters, digits, underscores, and {@code $}. */
    private static List<String> tokenizeLowerWords(String text) {
        List<String> tokens = new ArrayList<>();
        int n = text.length();
        int i = 0;
        while (i < n) {
            while (i < n && !isWordChar(text.charAt(i))) {
                i++;
            }
            int start = i;
            while (i < n && isWordChar(text.charAt(i))) {
                i++;
            }
            if (start < i) {
                tokens.add(text.substring(start, i).toLowerCase(Locale.ROOT));
            }
        }
        return tokens;
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /**
     * Linear-time check for genuine subject-driven outgoing callee queries such as
     * {@code "Which dependencies does OrderService.submit use?"} or {@code "dependencies of X"}.
     * Rejects emphatic direct caller forms ({@code "Which methods do call X?"}) and
     * first/second-person auxiliary subjects ({@code "Which methods do I need to change because they call X?"}).
     */
    private static boolean matchesOutgoingCallee(List<String> tokens) {
        int size = tokens.size();
        for (int i = 0; i < size; i++) {
            String tok = tokens.get(i);
            if ("callee".equals(tok) || "callees".equals(tok)) {
                return true;
            }
            if (("dependencies".equals(tok) || "collaborators".equals(tok))
                    && i + 1 < size && "of".equals(tokens.get(i + 1))) {
                return true;
            }
        }
        int lastQuestion = -1;
        for (int i = 0; i < size; i++) {
            String tok = tokens.get(i);
            if ("what".equals(tok) || "which".equals(tok)) {
                lastQuestion = i;
                continue;
            }
            if (!"does".equals(tok) && !"do".equals(tok)) {
                continue;
            }
            if (lastQuestion < 0 || i - lastQuestion > MAX_CLAUSE_LOOKAHEAD) {
                continue;
            }
            if (i + 1 >= size) {
                continue;
            }
            String next = tokens.get(i + 1);
            if (OUTGOING_AUX_REJECT_NEXT.contains(next)) {
                continue;
            }
            int limit = Math.min(size, i + 2 + MAX_CLAUSE_LOOKAHEAD);
            for (int k = i + 2; k < limit; k++) {
                String cand = tokens.get(k);
                if (CLAUSE_BREAKS.contains(cand)) {
                    break;
                }
                if (OUTGOING_VERBS.contains(cand)) {
                    return true;
                }
                if ("depend".equals(cand) && k + 1 < size && "on".equals(tokens.get(k + 1))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Linear-time check for incoming caller questions with zero regex backtracking. */
    private static boolean matchesIncomingCaller(List<String> tokens) {
        int size = tokens.size();
        int lastQuestion = -1;
        for (int i = 0; i < size; i++) {
            String tok = tokens.get(i);
            if ("caller".equals(tok) || "callers".equals(tok)) {
                return true;
            }
            if (("call".equals(tok) || "calls".equals(tok))
                    && i + 1 < size && "to".equals(tokens.get(i + 1))) {
                return true;
            }
            if (QUESTION_WORDS.contains(tok)) {
                lastQuestion = i;
                continue;
            }
            boolean isCallerVerb = CALLER_VERBS.contains(tok)
                    || ("call".equals(tok) && (i == 0 || !CALL_NOUN_MODIFIERS.contains(tokens.get(i - 1))));
            if (lastQuestion >= 0 && i - lastQuestion <= MAX_CALLER_WINDOW && isCallerVerb) {
                return true;
            }
        }
        return false;
    }

    /** Linear-time check for workflow/pipeline/delegation phrasing with zero regex backtracking. */
    private static boolean matchesWorkflow(List<String> tokens) {
        int size = tokens.size();
        int lastExpand = -1;
        int lastHow = -1;
        for (int i = 0; i < size; i++) {
            String tok = tokens.get(i);
            if (WORKFLOW_EXACT_TOKENS.contains(tok)) {
                return true;
            }
            if (("relate".equals(tok) || "relates".equals(tok) || "related".equals(tok))
                    && i + 1 < size && "to".equals(tokens.get(i + 1))) {
                return true;
            }
            if ("expand".equals(tok)) {
                lastExpand = i;
            } else if ("using".equals(tok) && lastExpand >= 0 && i - lastExpand <= MAX_CLAUSE_LOOKAHEAD) {
                return true;
            }
            if ("how".equals(tok)) {
                lastHow = i;
            } else if (WORKFLOW_HOW_VERBS.contains(tok) && lastHow >= 0 && i - lastHow <= MAX_CLAUSE_LOOKAHEAD) {
                return true;
            }
        }
        return false;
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
