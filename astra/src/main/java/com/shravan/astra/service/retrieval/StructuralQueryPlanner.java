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

    private static final Pattern OUTGOING_IMPLEMENTATION = Pattern.compile(
            "\\b(?:(?:what|which)\\s+(?:interfaces?\\s+)?does|does\\s+[a-z_$][\\w$.]*+)\\s+"
                    + "(?:[a-z_$][\\w$.]*+\\s+)?implement\\b|\\binterfaces?\\s+(?:are\\s+)?implemented\\s+by\\b");
    private static final Pattern INCOMING_INHERITANCE = Pattern.compile(
            "\\b(?:subclasses?|subtypes?|extending|classes\\s+(?:that\\s+)?(?:extend|inherit\\s+from))\\b");
    private static final Pattern OUTGOING_INHERITANCE = Pattern.compile(
            "\\b(?:superclasses?|supertypes?|parent class)\\b");
    private static final Pattern EXTENSION_QUESTION = Pattern.compile("\\b(?:what|which)\\s+does");

    private static final List<Relation> RELATION_PRIORITY = List.of(Relation.CALLERS, Relation.CALLEES,
            Relation.IMPLEMENTATIONS, Relation.INHERITANCE, Relation.WORKFLOW, Relation.LOCALIZATION, Relation.UNCERTAIN);
    private static final Set<String> QUESTION_WORDS = Set.of("what", "which", "who", "where", "when");
    private static final Set<String> OUTGOING_VERBS = Set.of("call", "invoke", "use", "reference");
    private static final Set<String> OUTGOING_AUX_REJECT_NEXT = Set.of(
            "not", "i", "we", "you", "he", "she", "it", "they", "one", "someone",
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
    private static final Pattern SENTENCE_END = Pattern.compile("[?!;]|\\.(?=\\s|$)");
    private static final Set<String> STRUCTURAL_WORDS = Set.of(
            "dependency", "dependencies", "relationship", "relationships",
            "thrown", "throws", "used", "uses", "invoke", "invokes", "reference", "references");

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

    /** Returns true for definition or location requests that contain no structural question. */
    public static boolean isPureDefinitionOrLocation(String query) {
        if (query == null || query.isBlank()) {
            return false;
        }
        String normalized = query.trim();
        String phrase = normalized.toLowerCase(Locale.ROOT).replaceAll("\\s++", " ");
        if (phrase.endsWith("?")) {
            phrase = phrase.substring(0, phrase.length() - 1);
        }
        if (!isDefinitionPhrase(phrase)) {
            return false;
        }
        String masked = maskQualifiedSymbols(normalized);
        for (String sentence : SENTENCE_END.split(masked)) {
            String previous = "";
            for (String word : tokenizeLowerWords(sentence)) {
                if (STRUCTURAL_WORDS.contains(word) || ("call".equals(previous) && "graph".equals(word))) {
                    return false;
                }
                previous = word;
            }
            if (!detectRelations(sentence, QueryIntent.UNKNOWN, false).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDefinitionPhrase(String phrase) {
        return phrase.startsWith("what is ") || phrase.startsWith("which class represents ")
                || (phrase.startsWith("where is ") && (phrase.endsWith(" located")
                        || phrase.endsWith(" implemented") || phrase.endsWith(" defined")))
                || (phrase.startsWith("explain ") && (phrase.endsWith(" class responsibilities")
                        || phrase.endsWith(" method implementation")))
                || (phrase.startsWith("how is ") && phrase.endsWith(" implemented"))
                || (phrase.startsWith("find where ") && (phrase.endsWith(" defined") || phrase.endsWith(" located")));
    }

    /** Builds ordered clauses with sentence-local relation matching and immutable target lists. */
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
        List<RelationshipClause> rawClauses = new ArrayList<>();
        String[] sentences = SENTENCE_END.split(text);
        for (String sentence : sentences) {
            List<QualifiedTarget> sentenceTargets = sentences.length == 1 ? allTargets : extractor.extractTargets(sentence);
            String[] segments = sentence.split("\\band\\b|\\bthen\\b");
            Set<QualifiedTarget> anchors = new LinkedHashSet<>();
            List<Relation> pending = List.of();
            String reason = sentence;
            int start = rawClauses.size();
            for (String part : segments) {
                String segment = part.strip();
                if (segment.isEmpty()) {
                    continue;
                }
                List<Relation> matched = detectRelations(maskQualifiedSymbols(segment), intent, segments.length == 1);
                if (!matched.isEmpty()) {
                    appendClauses(rawClauses, pending, anchors, reason);
                    anchors.clear();
                    pending = matched;
                    reason = segment;
                }
                if (!pending.isEmpty()) {
                    List<QualifiedTarget> local = segments.length == 1
                            ? sentenceTargets : extractor.extractTargets(segment);
                    // Only a targetless relation inherits the complete sentence.
                    anchors.addAll(!matched.isEmpty() && local.isEmpty() ? sentenceTargets : local);
                }
            }
            appendClauses(rawClauses, pending, anchors, reason);
            if (rawClauses.size() == start && segments.length > 1) {
                for (Relation relation : detectRelations(maskQualifiedSymbols(sentence), intent, true)) {
                    rawClauses.add(buildClause(sentenceTargets, relation, 0.9, sentence));
                }
            }
        }
        if (rawClauses.stream().anyMatch(c -> c.relation() == Relation.WORKFLOW)
                && rawClauses.stream().noneMatch(c -> c.relation() != Relation.WORKFLOW)) {
            // A workflow question has one flow spanning its coordinated participants.
            return List.of(buildClause(allTargets, Relation.WORKFLOW, 0.9, text));
        }
        if (rawClauses.size() > 1) {
            // A fixed number of stable passes preserves query order within each priority.
            List<RelationshipClause> ordered = new ArrayList<>(rawClauses.size());
            for (Relation relation : RELATION_PRIORITY) {
                for (RelationshipClause clause : rawClauses) {
                    if (clause.relation() == relation) {
                        ordered.add(clause);
                    }
                }
            }
            return ordered;
        }
        return rawClauses;
    }

    private static void appendClauses(List<RelationshipClause> clauses, List<Relation> relations,
                                      Set<QualifiedTarget> anchors, String reason) {
        List<QualifiedTarget> bound = List.copyOf(anchors);
        for (Relation relation : relations) {
            clauses.add(buildClause(bound, relation, 0.9, reason));
        }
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

    /** Linear-time word tokenizer preserving commas for relative clauses. */
    private static List<String> tokenizeLowerWords(String text) {
        List<String> tokens = new ArrayList<>();
        int n = text.length();
        int i = 0;
        while (i < n) {
            while (i < n && !isWordChar(text.charAt(i))) {
                if (text.charAt(i) == ',') {
                    tokens.add(",");
                }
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
        boolean question = false;
        boolean subject = false;
        boolean relative = false;
        for (int i = 0; i < size; i++) {
            String word = tokens.get(i);
            if (",".equals(word)) {
                relative = subject && !relative && i + 1 < size
                        && Set.of("which", "who", "that").contains(tokens.get(i + 1));
                continue;
            }
            if (relative) {
                continue;
            }
            if (CLAUSE_BREAKS.contains(word)) {
                subject = false;
            }
            if ("what".equals(word) || "which".equals(word)) {
                question = true;
            } else if (question && ("do".equals(word) || "does".equals(word))) {
                subject = i + 1 < size && !OUTGOING_AUX_REJECT_NEXT.contains(tokens.get(i + 1));
            } else if (subject && (OUTGOING_VERBS.contains(word)
                    || ("depend".equals(word) && i + 1 < size && "on".equals(tokens.get(i + 1))))) {
                return true;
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
            if (lastQuestion >= 0 && isCallerVerb) {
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
            } else if ("using".equals(tok) && lastExpand >= 0) {
                return true;
            }
            if ("how".equals(tok)) {
                lastHow = i;
            } else if (WORKFLOW_HOW_VERBS.contains(tok) && lastHow >= 0) {
                return true;
            }
        }
        return false;
    }

    private static String maskQualifiedSymbols(String text) {
        return text.replaceAll("\\b(?:[a-zA-Z_$][\\w$]*\\.)*[A-Z][\\w$]*(?:\\.|::)[a-zA-Z_$][\\w$]*(?:\\([^)]*\\))?", "TARGET")
                .replaceAll("\\b[a-z_$][\\w$]*\\([^)]*\\)", "TARGET");
    }

    private static RelationshipClause buildClause(List<QualifiedTarget> anchors,
                                                    Relation relation,
                                                    double confidence,
                                                    String reason) {
        Direction direction = switch (relation) {
            case CALLERS -> Direction.INCOMING;
            case IMPLEMENTATIONS -> {
                String lower = reason.toLowerCase(Locale.ROOT);
                if (OUTGOING_IMPLEMENTATION.matcher(lower).find()) {
                    yield Direction.OUTGOING;
                }
                yield Direction.INCOMING;
            }
            case CALLEES, WORKFLOW -> Direction.OUTGOING;
            case INHERITANCE -> {
                String lower = reason.toLowerCase(Locale.ROOT);
                if (INCOMING_INHERITANCE.matcher(lower).find()) {
                    yield Direction.INCOMING;
                }
                var question = EXTENSION_QUESTION.matcher(lower);
                if (OUTGOING_INHERITANCE.matcher(lower).find()
                        || (question.find() && lower.indexOf("extend", question.end()) >= 0)) {
                    yield Direction.OUTGOING;
                }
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
