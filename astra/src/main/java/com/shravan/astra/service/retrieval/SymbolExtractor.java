package com.shravan.astra.service.retrieval;

import com.shravan.astra.model.retrieval.QualifiedTarget;
import com.shravan.astra.service.calls.CallTargetParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts Java symbol names (class names, method names) from user queries.
 * Used by the retrieval layer to perform deterministic metadata lookups
 * when the query references explicit Java identifiers.
 *
 * <p>Supports single primary symbol extraction as well as multi-symbol extraction
 * categorized by semantic roles (method calls, class names, standalone camelCase methods).
 */
@Component
public class SymbolExtractor {

    private static final Logger log = LoggerFactory.getLogger(SymbolExtractor.class);

    // Matches method references: BackupStrategy::execute, Foo::new
    private static final Pattern METHOD_REFERENCE_PATTERN =
            Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_$.]*)::([A-Za-z_][A-Za-z0-9_]*)\\b");

    // Matches qualified calls: JavaParser.parse(), JavaParser.parse(Arg), Node.remove, ClassName.methodName
    private static final Pattern QUALIFIED_SYMBOL_PATTERN =
            Pattern.compile("\\b([A-Z][a-zA-Z0-9]+)\\.([a-zA-Z0-9]+)(?:\\([^)]*\\))?\\b");

    // Source-file suffixes that represent file extensions rather than qualified method invocations
    private static final Set<String> SOURCE_FILE_SUFFIXES = Set.of(
            "java", "class", "kt", "groovy", "scala"
    );

    // Matches PascalCase identifiers: PromptRouter, ChatServiceImpl, CodeChunk, MethodFragmenter, etc.
    private static final Pattern CLASS_NAME_PATTERN =
            Pattern.compile("\\b([A-Z][a-zA-Z0-9]{2,})\\b");

    // Matches method-style identifiers with parentheses: buildPrompt(), route(), execute(BackupJob, ProcessHolder)
    private static final Pattern METHOD_WITH_PARENS_PATTERN =
            Pattern.compile("\\b([a-z][a-zA-Z0-9_]+)\\s*\\([^)]*\\)");

    // Matches standalone camelCase method identifiers: doFragment, indexProject, buildSummary
    private static final Pattern CAMEL_CASE_METHOD_PATTERN =
            Pattern.compile("\\b([a-z]+[A-Z][a-zA-Z0-9]*)\\b");

    /**
     * Structured record capturing all extracted symbols partitioned by semantic role.
     */
    public record ExtractedSymbols(
            Optional<String> primarySymbol,
            List<String> allSymbols,
            List<String> methodSymbols,
            List<String> classSymbols
    ) {
        public ExtractedSymbols {
            allSymbols = List.copyOf(allSymbols);
            methodSymbols = List.copyOf(methodSymbols);
            classSymbols = List.copyOf(classSymbols);
        }

        public boolean hasMultiple() {
            return allSymbols.size() > 1;
        }

        public boolean isEmpty() {
            return allSymbols.isEmpty();
        }
    }

    public List<QualifiedTarget> extractTargets(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Set<QualifiedTarget> targets = new LinkedHashSet<>();

        // 1. Qualified invocations / references / dotted nested types using CallTargetParser:
        //    e.g. LexicalPreservingPrinter.setup, JavaParser.parse(String), TypeSolver::solveType, BackupStrategy::new
        Matcher qualMatcher = Pattern.compile(
                "\\b(?:[a-zA-Z_$][\\w$]*\\.)*[A-Z][\\w$]*(?:\\.|::)[a-zA-Z_$][\\w$]*(?:\\([^)]*\\))?")
                .matcher(query);
        while (qualMatcher.find()) {
            String candidate = qualMatcher.group();
            if (SOURCE_FILE_SUFFIXES.stream().anyMatch(suffix -> candidate.endsWith("." + suffix))) continue;
            try {
                var parsed = CallTargetParser.parse(candidate);
                if (parsed.methodName() != null) {
                    QualifiedTarget.EntityKind kind = "<init>".equals(parsed.methodName())
                            ? QualifiedTarget.EntityKind.CONSTRUCTOR
                            : (candidate.contains("(") || candidate.contains("::")
                                    ? QualifiedTarget.EntityKind.METHOD
                                    : QualifiedTarget.EntityKind.MEMBER);
                    targets.add(new QualifiedTarget(parsed.ownerType(), parsed.methodName(),
                            kind, parsed.parameterTypes()));
                } else if (parsed.ownerType() != null) {
                    targets.add(new QualifiedTarget(parsed.ownerType(), null,
                            QualifiedTarget.EntityKind.TYPE, null));
                }
            } catch (IllegalArgumentException ignored) {
                // Source paths (e.g. Foo.java) and prose may resemble qualified symbols.
            }
        }

        // 2. Unqualified parenthesized callables with optional explicit signatures: e.g. parse(String), doFragment()
        Matcher parenMatcher = Pattern.compile("\\b([a-z_$][\\w$]*)\\s*(\\([^)]*\\))").matcher(query);
        while (parenMatcher.find()) {
            int start = parenMatcher.start();
            if (start > 0 && (query.charAt(start - 1) == '.' || query.charAt(start - 1) == ':')) {
                continue; // Already handled by qualified matcher above
            }
            String candidate = parenMatcher.group(1) + parenMatcher.group(2);
            try {
                var parsed = CallTargetParser.parse(candidate);
                if (parsed.methodName() != null && !isCommonWord(parsed.methodName())) {
                    boolean alreadyQualified = targets.stream()
                            .anyMatch(t -> t.owner() != null
                                    && parsed.methodName().equals(t.member())
                                    && (parsed.parameterTypes() == null
                                            || java.util.Objects.equals(parsed.parameterTypes(), t.erasedSignature())));
                    if (!alreadyQualified) {
                        targets.add(new QualifiedTarget(null, parsed.methodName(),
                                QualifiedTarget.EntityKind.METHOD, parsed.parameterTypes()));
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // Non-signature parenthetical prose
            }
        }

        Matcher qualifiedType = Pattern.compile("\\b(?:[a-z_$][\\w$]*\\.)+[A-Z][\\w$]*(?![\\w$.])").matcher(query);
        while (qualifiedType.find()) {
            String owner = qualifiedType.group();
            if (targets.stream().noneMatch(t -> owner.equals(t.owner()))) {
                targets.add(new QualifiedTarget(owner, null, QualifiedTarget.EntityKind.TYPE, null));
            }
        }
        String queryOutsideParams = query.replaceAll("\\([^)]*\\)", "()");
        Matcher dollarNestedType = Pattern.compile(
                "\\b(?:[a-z_][A-Za-z0-9_]{0,63}\\.){0,12}(?:[A-Z][A-Za-z0-9_]{0,63}\\$){1,8}[A-Z][A-Za-z0-9_]{0,63}(?![\\w$.])")
                .matcher(queryOutsideParams);
        while (dollarNestedType.find()) {
            String owner = dollarNestedType.group();
            if (targets.stream().noneMatch(t -> owner.equals(t.owner()))) {
                targets.add(new QualifiedTarget(owner, null, QualifiedTarget.EntityKind.TYPE, null));
            }
        }
        ExtractedSymbols symbolsOutsideParams = extractDetailed(queryOutsideParams);
        for (String owner : symbolsOutsideParams.classSymbols()) {
            String canonicalOwner = QualifiedTarget.canonicalizeOwnerSeparators(owner);
            boolean ownerPresent = targets.stream().anyMatch(t -> t.owner() != null
                    && canonicalOwner.equals(QualifiedTarget.canonicalizeOwnerSeparators(t.owner())));
            if (!ownerPresent && isPartOfExistingQualifiedOwner(owner, targets, queryOutsideParams)) {
                ownerPresent = true;
            }
            if (!ownerPresent) {
                targets.add(new QualifiedTarget(owner, null, QualifiedTarget.EntityKind.TYPE, null));
            }
        }
        ExtractedSymbols symbols = extractDetailed(query);
        for (String member : symbols.methodSymbols()) {
            boolean memberPresent = targets.stream().anyMatch(t -> member.equals(t.member()));
            if (!memberPresent) {
                targets.add(new QualifiedTarget(null, member, QualifiedTarget.EntityKind.MEMBER, null));
            }
        }
        // Short Java type names (such as X or T) require explicit type context.
        Matcher shortType = Pattern.compile("(?i:\\b(?:extends?|implements?|inherit(?:s)? from|class|interface|type|what is|where is))\\s+([A-Z][A-Za-z0-9_$]?)(?![\\w$.])")
                .matcher(query);
        while (shortType.find()) {
            String owner = shortType.group(1);
            if (targets.stream().noneMatch(t -> owner.equals(t.owner()))) {
                targets.add(new QualifiedTarget(owner, null, QualifiedTarget.EntityKind.TYPE, null));
            }
        }
        // Contextual bare operations are common in localization and caller questions.
        // Constrain the grammar so general lowercase prose never becomes a symbol.
        Matcher operation = Pattern.compile(
                "(?i)\\b(?:where is|how is|who calls|what calls|find method|the method)\\s+([a-z_$][\\w$]*)(?=\\s*(?:defined|located|implemented|\\?|$))")
                .matcher(query.trim());
        while (operation.find()) {
            String member = operation.group(1);
            if (Character.isLowerCase(member.charAt(0)) && !Set.of("the", "a", "an", "it", "this", "that").contains(member)
                    && targets.stream().noneMatch(t -> member.equals(t.member()))) {
                targets.add(new QualifiedTarget(null, member, QualifiedTarget.EntityKind.MEMBER, null));
            }
        }
        return List.copyOf(targets);
    }

    private static boolean isPartOfExistingQualifiedOwner(String candidateOwner,
                                                          Collection<QualifiedTarget> targets,
                                                          String queryOutsideParams) {
        if (candidateOwner == null || candidateOwner.isBlank() || targets.isEmpty()) {
            return false;
        }
        String dotToken = "." + candidateOwner;
        String dotTokenPrefix = candidateOwner + ".";
        String wrappedToken = "." + candidateOwner + ".";
        boolean matchesAnySegment = false;
        for (QualifiedTarget t : targets) {
            if (t.owner() == null) {
                continue;
            }
            String canonical = QualifiedTarget.canonicalizeOwnerSeparators(t.owner());
            if (canonical.startsWith(dotTokenPrefix)
                    || canonical.contains(wrappedToken)
                    || canonical.endsWith(dotToken)) {
                matchesAnySegment = true;
                break;
            }
        }
        if (!matchesAnySegment) {
            return false;
        }
        return !Pattern.compile("(?<![.$])\\b" + Pattern.quote(candidateOwner) + "\\b(?!(?:\\$|\\.[\\w$]))")
                .matcher(queryOutsideParams)
                .find();
    }

    /**
     * Extracts the most prominent Java symbol from a user query.
     * Priority: method with parens > PascalCase class name > camelCase method name.
     * Method with parens is prioritized first to prevent enclosing class names (e.g. "Node" in
     * "Explain remove() method in Node") from shadowing explicit method invocations.
     *
     * @param query the user's natural-language query
     * @return the extracted symbol name, or empty if no symbol is detected
     */
    public Optional<String> extract(String query) {
        if (query == null || query.isBlank()) {
            return Optional.empty();
        }
        return extractDetailed(query).primarySymbol();
    }

    /**
     * Extracts all distinct Java symbols from a user query in order of significance.
     *
     * @param query the user's natural-language query
     * @return list of extracted symbol names
     */
    public List<String> extractAll(String query) {
        return extractDetailed(query).allSymbols();
    }

    /**
     * Performs comprehensive symbol extraction, separating method callables from class/interface types.
     * Handles qualified invocations (e.g., {@code JavaParser.parse()}), multiple referenced components,
     * and filters common English natural-language words.
     *
     * @param query user query
     * @return structured {@link ExtractedSymbols} record
     */
    public ExtractedSymbols extractDetailed(String query) {
        if (query == null || query.isBlank()) {
            return new ExtractedSymbols(Optional.empty(), List.of(), List.of(), List.of());
        }

        Set<String> seen = new LinkedHashSet<>();
        List<String> methodSymbols = new ArrayList<>();
        List<String> classSymbols = new ArrayList<>();
        Optional<String> explicitParenthesizedMethod = Optional.empty();
        Optional<String> unparenthesizedDottedMember = Optional.empty();

        // 0. Method references: BackupStrategy::execute, Foo::new
        Matcher refMatcher = METHOD_REFERENCE_PATTERN.matcher(query);
        while (refMatcher.find()) {
            String owner = refMatcher.group(1);
            String member = refMatcher.group(2);
            String simpleOwner = owner.contains(".") ? owner.substring(owner.lastIndexOf('.') + 1) : owner;
            if (!isCommonWord(simpleOwner) && seen.add(simpleOwner)) {
                classSymbols.add(simpleOwner);
            }
            if (!"new".equals(member) && !isCommonWord(member) && seen.add(member)) {
                methodSymbols.add(member);
                if (explicitParenthesizedMethod.isEmpty()) {
                    explicitParenthesizedMethod = Optional.of(member);
                }
            }
        }

        // 1. Qualified calls or source-file references: JavaParser.parse(), Node.remove, MethodFragmenter.java
        Matcher qualMatcher = QUALIFIED_SYMBOL_PATTERN.matcher(query);
        while (qualMatcher.find()) {
            String className = qualMatcher.group(1);
            String memberOrSuffix = qualMatcher.group(2);
            if (!isCommonWord(className) && seen.add(className)) {
                classSymbols.add(className);
            }
            if (isSourceFileSuffix(memberOrSuffix)) {
                // Suffix is a source-file extension (e.g. .java, .class), not a method call.
                // Retain className as class symbol; do not treat suffix as a method or primary symbol.
                continue;
            }
            if (Character.isUpperCase(memberOrSuffix.charAt(0)) && !qualMatcher.group(0).contains("()")) {
                // Nested/inner type reference (e.g. Map.Entry, ParserConfiguration.LanguageLevel)
                if (!isCommonWord(memberOrSuffix) && seen.add(memberOrSuffix)) {
                    classSymbols.add(memberOrSuffix);
                }
                continue;
            }
            if (!isCommonWord(memberOrSuffix) && seen.add(memberOrSuffix)) {
                methodSymbols.add(memberOrSuffix);
                if (unparenthesizedDottedMember.isEmpty()) {
                    unparenthesizedDottedMember = Optional.of(memberOrSuffix);
                }
            }
        }

        // 2. Methods with parentheses: parse(), execute(), getChildNodes()
        Matcher parensMatcher = METHOD_WITH_PARENS_PATTERN.matcher(query);
        while (parensMatcher.find()) {
            String method = parensMatcher.group(1);
            if (!isCommonWord(method)) {
                if (seen.add(method)) {
                    methodSymbols.add(method);
                }
                if (explicitParenthesizedMethod.isEmpty()) {
                    explicitParenthesizedMethod = Optional.of(method);
                }
            }
        }

        // 3. PascalCase class / interface names
        Matcher classMatcher = CLASS_NAME_PATTERN.matcher(query);
        while (classMatcher.find()) {
            String candidate = classMatcher.group(1);
            if (!isCommonWord(candidate) && seen.add(candidate)) {
                classSymbols.add(candidate);
            }
        }

        // 4. Standalone camelCase method identifiers
        Matcher camelMatcher = CAMEL_CASE_METHOD_PATTERN.matcher(query);
        while (camelMatcher.find()) {
            String method = camelMatcher.group(1);
            if (!isCommonWord(method) && seen.add(method)) {
                methodSymbols.add(method);
            }
        }

        // Determine primary symbol in priority order:
        // 1. Explicit parenthesized method (method() or Type.method())
        // 2. Unparenthesized dotted member (Type.member)
        // 3. First class name
        // 4. First standalone camelCase method
        Optional<String> primarySymbol;
        if (explicitParenthesizedMethod.isPresent()) {
            primarySymbol = explicitParenthesizedMethod;
        } else if (unparenthesizedDottedMember.isPresent()) {
            primarySymbol = unparenthesizedDottedMember;
        } else if (!classSymbols.isEmpty()) {
            primarySymbol = Optional.of(classSymbols.get(0));
        } else if (!methodSymbols.isEmpty()) {
            primarySymbol = Optional.of(methodSymbols.get(0));
        } else {
            primarySymbol = Optional.empty();
        }

        List<String> allSymbols = new ArrayList<>(seen);
        return new ExtractedSymbols(primarySymbol, allSymbols, methodSymbols, classSymbols);
    }

    /**
     * Returns true if the candidate suffix represents a known source-file extension.
     */
    private boolean isSourceFileSuffix(String suffix) {
        return suffix != null && SOURCE_FILE_SUFFIXES.contains(suffix.toLowerCase(Locale.ROOT));
    }

    /**
     * Returns true if the candidate is a common English word that should not
     * be treated as a Java symbol.
     */
    private boolean isCommonWord(String candidate) {
        return switch (candidate) {
            case "Architecture", "Design", "Overview", "Resolution", "Concrete", "Abstract", "Implementation",
                 "Implementations", "Inheritance", "Workflow", "Pipeline", "Classes", "Methods", "Interfaces",
                 "Relationship", "Relationships", "Components", "Component", "Please", "AST", "Syntax", "Model",
                 "Who", "Whom", "Whose", "How", "What", "Where", "When", "Why", "Which",
                 "Does", "Can", "Could", "Would", "Should",
                 "The", "This", "That", "Are", "Was", "Were",
                 "Has", "Have", "Had", "Will", "Did",
                 "Explain", "Describe", "Show", "List", "Find", "Give", "Trace",
                 "Java", "java", "Spring", "Class", "Method", "Type",
                 "File", "Line", "Code", "Project", "Repository" -> true;
            default -> false;
        };
    }
}
