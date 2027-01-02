package com.shravan.astra.service.retrieval;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("SymbolExtractor Regression Tests")
class SymbolExtractorTest {

    private SymbolExtractor extractor;

    @BeforeEach
    void setUp() {
        extractor = new SymbolExtractor();
    }

    @Test
    @DisplayName("Q10: Extracts method with parens even when class is prefixed")
    void testQ10MethodWithParens() {
        Optional<String> symbol = extractor.extract("How does JavaParser.parse() work?");
        assertTrue(symbol.isPresent());
        assertEquals("parse", symbol.get(), "Method with parens 'parse()' must be extracted instead of 'JavaParser'");
    }

    @Test
    @DisplayName("Q11: Extracts camelCase method findFirst")
    void testQ11CamelCaseMethod() {
        Optional<String> symbol = extractor.extract("Find where findFirst method is defined");
        assertTrue(symbol.isPresent());
        assertEquals("findFirst", symbol.get());
    }

    @Test
    @DisplayName("Q12: Extracts camelCase method getParentNode")
    void testQ12CamelCaseMethod() {
        Optional<String> symbol = extractor.extract("Explain getParentNode implementation");
        assertTrue(symbol.isPresent());
        assertEquals("getParentNode", symbol.get());
    }

    @Test
    @DisplayName("Q13: Extracts method with parens 'remove()' over enclosing class 'Node'")
    void testQ13RemoveInNode() {
        Optional<String> symbol = extractor.extract("Explain remove() method in Node");
        assertTrue(symbol.isPresent());
        assertEquals("remove", symbol.get(), "Must extract 'remove' rather than enclosing class 'Node'");
    }

    @Test
    @DisplayName("Q14: Extracts method with parens 'replace()' over enclosing class 'Node'")
    void testQ14ReplaceInNode() {
        Optional<String> symbol = extractor.extract("How does replace() work in Node?");
        assertTrue(symbol.isPresent());
        assertEquals("replace", symbol.get(), "Must extract 'replace' rather than enclosing class 'Node'");
    }

    @Test
    @DisplayName("Q15: Extracts method with parens 'clone()' over enclosing class 'Node'")
    void testQ15CloneInNode() {
        Optional<String> symbol = extractor.extract("Explain clone() implementation on Node");
        assertTrue(symbol.isPresent());
        assertEquals("clone", symbol.get(), "Must extract 'clone' rather than enclosing class 'Node'");
    }

    @Test
    @DisplayName("Q16: Extracts method with parens 'walk()' over enclosing class 'Node'")
    void testQ16WalkInNode() {
        Optional<String> symbol = extractor.extract("Explain walk() method in Node");
        assertTrue(symbol.isPresent());
        assertEquals("walk", symbol.get(), "Must extract 'walk' rather than enclosing class 'Node'");
    }

    @Test
    @DisplayName("Q02: Extracts class 'Node' when query targets class responsibilities")
    void testQ02NodeClass() {
        Optional<String> symbol = extractor.extract("Explain Node class responsibilities");
        assertTrue(symbol.isPresent());
        assertEquals("Node", symbol.get(), "Must extract class 'Node'");
    }

    @ParameterizedTest(name = "Query: {0} -> Expected symbol: {1}")
    @CsvSource({
            "'Where is LexicalPreservingPrinter implemented?', LexicalPreservingPrinter",
            "'What is the purpose of AstObserver?', AstObserver",
            "'Explain CompilationUnit structure', CompilationUnit",
            "'How does doFragment split large methods?', doFragment",
            "'Trace indexProject execution', indexProject"
    })
    @DisplayName("Parameterized test for standard class and method queries")
    void testStandardQueries(String query, String expectedSymbol) {
        Optional<String> symbol = extractor.extract(query);
        assertTrue(symbol.isPresent(), "Expected symbol for query: " + query);
        assertEquals(expectedSymbol, symbol.get());
    }

    @Test
    @DisplayName("Common English stop words are ignored")
    void testStopWordsIgnored() {
        assertTrue(extractor.extract("How does this work?").isEmpty());
        assertTrue(extractor.extract("What should be done?").isEmpty());
        assertTrue(extractor.extract("Where can we find it?").isEmpty());
        assertTrue(extractor.extract("").isEmpty());
        assertTrue(extractor.extract(null).isEmpty());
    }

    @Test
    @DisplayName("extractAll extracts multiple distinct symbols preserving order")
    void testExtractAllMultipleSymbols() {
        var symbols = extractor.extractAll("How does ApiClient call execute() in Command?");
        assertNotNull(symbols);
        assertTrue(symbols.contains("execute"), "Should contain method symbol 'execute'");
        assertTrue(symbols.contains("ApiClient"), "Should contain class symbol 'ApiClient'");
        assertTrue(symbols.contains("Command"), "Should contain class symbol 'Command'");
        assertEquals(3, symbols.size());
    }

    @Test
    @DisplayName("extractDetailed partitions symbols into methods, classes, and primary")
    void testExtractDetailedRoles() {
        SymbolExtractor.ExtractedSymbols detailed =
                extractor.extractDetailed("How does JavaParser.parse() create a CompilationUnit?");

        assertTrue(detailed.hasMultiple());
        assertTrue(detailed.primarySymbol().isPresent());
        assertEquals("parse", detailed.primarySymbol().get());

        assertTrue(detailed.methodSymbols().contains("parse"));
        assertTrue(detailed.classSymbols().contains("JavaParser"));
        assertTrue(detailed.classSymbols().contains("CompilationUnit"));
    }

    @Test
    @DisplayName("extractDetailed handles multi-symbol workflow queries without parens")
    void testExtractDetailedWorkflowWithoutParens() {
        SymbolExtractor.ExtractedSymbols detailed =
                extractor.extractDetailed("Trace data flow from ChunkGenerator to MethodFragmenter");

        assertTrue(detailed.hasMultiple());
        assertEquals(Optional.of("ChunkGenerator"), detailed.primarySymbol());
        assertEquals(List.of("ChunkGenerator", "MethodFragmenter"), detailed.classSymbols());
        assertTrue(detailed.methodSymbols().isEmpty());
    }

    @Test
    @DisplayName("extractDetailed handles standalone camelCase method and container class")
    void testExtractDetailedCamelCaseAndClass() {
        SymbolExtractor.ExtractedSymbols detailed =
                extractor.extractDetailed("How does doFragment work in MethodFragmenter?");

        assertTrue(detailed.hasMultiple());
        assertEquals(Optional.of("MethodFragmenter"), detailed.primarySymbol());
        assertTrue(detailed.classSymbols().contains("MethodFragmenter"));
        assertTrue(detailed.methodSymbols().contains("doFragment"));
    }

    @Test
    @DisplayName("Qualified call Node.remove() extracts 'remove' as primarySymbol and retains both in allSymbols")
    void testQualifiedCallNodeRemove() {
        SymbolExtractor.ExtractedSymbols detailedWithParens =
                extractor.extractDetailed("Explain Node.remove() method");

        assertTrue(detailedWithParens.hasMultiple());
        assertEquals(Optional.of("remove"), detailedWithParens.primarySymbol(),
                "Primary symbol must be 'remove' (method callable) rather than 'Node' (container class)");
        assertEquals(List.of("Node", "remove"), detailedWithParens.allSymbols());
        assertEquals(List.of("Node"), detailedWithParens.classSymbols());
        assertEquals(List.of("remove"), detailedWithParens.methodSymbols());
        assertEquals(Optional.of("remove"), extractor.extract("Explain Node.remove() method"));

        // Without parens: "Explain Node.remove method"
        SymbolExtractor.ExtractedSymbols detailedNoParens =
                extractor.extractDetailed("Explain Node.remove method");

        assertTrue(detailedNoParens.hasMultiple());
        assertEquals(Optional.of("remove"), detailedNoParens.primarySymbol());
        assertEquals(List.of("Node", "remove"), detailedNoParens.allSymbols());
        assertEquals(Optional.of("remove"), extractor.extract("Explain Node.remove method"));
    }

    @Test
    @DisplayName("Distinguishes source-file suffix .java from qualified methods, retaining class symbol for MethodFragmenter.java")
    void testSourceFileSuffixDistinguishedFromQualifiedMethod() {
        // Query naming only MethodFragmenter.java
        Optional<String> symbolExact = extractor.extract("MethodFragmenter.java");
        assertTrue(symbolExact.isPresent());
        assertEquals("MethodFragmenter", symbolExact.get(),
                "Must extract capitalized class name 'MethodFragmenter' rather than suffix 'java'");

        // Query with natural language referencing MethodFragmenter.java
        Optional<String> symbolNL = extractor.extract("How does MethodFragmenter.java work?");
        assertTrue(symbolNL.isPresent());
        assertEquals("MethodFragmenter", symbolNL.get());

        // Detailed extraction for MethodFragmenter.java
        SymbolExtractor.ExtractedSymbols detailed = extractor.extractDetailed("How does MethodFragmenter.java work?");
        assertEquals(Optional.of("MethodFragmenter"), detailed.primarySymbol());
        assertEquals(List.of("MethodFragmenter"), detailed.classSymbols());
        assertTrue(detailed.methodSymbols().isEmpty(), "Source-file suffix 'java' must not be recorded as a method symbol");
        assertEquals(List.of("MethodFragmenter"), detailed.allSymbols());

        // Detailed extraction when query references both a source file and an explicit method call
        SymbolExtractor.ExtractedSymbols detailedWithMethod =
                extractor.extractDetailed("In MethodFragmenter.java, explain doFragment() implementation");
        assertTrue(detailedWithMethod.hasMultiple());
        assertEquals(Optional.of("doFragment"), detailedWithMethod.primarySymbol(),
                "Explicit method call doFragment() must take priority over file's class name");
        assertTrue(detailedWithMethod.classSymbols().contains("MethodFragmenter"));
        assertTrue(detailedWithMethod.methodSymbols().contains("doFragment"));
        assertFalse(detailedWithMethod.methodSymbols().contains("java"), "Suffix 'java' must never be in methodSymbols");

        // Other source-file suffixes (.class, .kt)
        assertEquals(Optional.of("AstObserver"), extractor.extract("AstObserver.class"));
        assertEquals(Optional.of("KotlinService"), extractor.extract("KotlinService.kt"));
    }

    @Test
    @DisplayName("Explicit parenthesized method takes priority over unparenthesized dotted member regardless of scan order")
    void testExplicitParenthesizedMethodPrioritizedOverUnparenthesizedDottedMember() {
        // Form 1: Dotted member first, then explicit parenthesized method
        String query1 = "How does Node.remove call unlink()?";
        assertEquals(Optional.of("unlink"), extractor.extract(query1),
                "Explicit parenthesized method unlink() must take priority over unparenthesized Node.remove");

        SymbolExtractor.ExtractedSymbols detailed1 = extractor.extractDetailed(query1);
        assertEquals(Optional.of("unlink"), detailed1.primarySymbol());
        assertTrue(detailed1.classSymbols().contains("Node"));
        assertTrue(detailed1.methodSymbols().contains("remove"));
        assertTrue(detailed1.methodSymbols().contains("unlink"));
        assertTrue(detailed1.allSymbols().containsAll(List.of("Node", "remove", "unlink")));

        // Form 2: Explicit parenthesized method first, then dotted member
        String query2 = "In unlink(), why does Node.remove fail?";
        assertEquals(Optional.of("unlink"), extractor.extract(query2),
                "Explicit parenthesized method unlink() must take priority regardless of scan order");

        SymbolExtractor.ExtractedSymbols detailed2 = extractor.extractDetailed(query2);
        assertEquals(Optional.of("unlink"), detailed2.primarySymbol());
        assertTrue(detailed2.allSymbols().containsAll(List.of("Node", "remove", "unlink")));

        // Sole unparenthesized dotted member still resolves to that member when no parens exist
        String query3 = "Explain Node.remove method";
        assertEquals(Optional.of("remove"), extractor.extract(query3));
    }

    @Test
    @DisplayName("Nested type references such as Map.Entry and ParserConfiguration.LanguageLevel are treated as class symbols")
    void testNestedTypeReferencesTreatedAsClassSymbols() {
        SymbolExtractor.ExtractedSymbols detailedEntry =
                extractor.extractDetailed("How to use Map.Entry in HashMap?");

        assertTrue(detailedEntry.classSymbols().contains("Map"));
        assertTrue(detailedEntry.classSymbols().contains("Entry"));
        assertFalse(detailedEntry.methodSymbols().contains("Entry"),
                "Entry must not be classified as a method symbol");
        assertEquals(Optional.of("Map"), detailedEntry.primarySymbol());

        SymbolExtractor.ExtractedSymbols detailedLangLevel =
                extractor.extractDetailed("Configure ParserConfiguration.LanguageLevel for Java 17");

        assertTrue(detailedLangLevel.classSymbols().contains("ParserConfiguration"));
        assertTrue(detailedLangLevel.classSymbols().contains("LanguageLevel"));
        assertFalse(detailedLangLevel.methodSymbols().contains("LanguageLevel"),
                "LanguageLevel must not be classified as a method symbol");
        assertEquals(Optional.of("ParserConfiguration"), detailedLangLevel.primarySymbol());
    }

    @Test
    @DisplayName("Interrogative words Who/Whom/Whose are excluded while signature params and method references are extracted")
    void testWhoCallsAndMethodReferences() {
        SymbolExtractor.ExtractedSymbols whoCalls = extractor.extractDetailed("Who calls execute()?");
        assertFalse(whoCalls.allSymbols().contains("Who"));
        assertEquals(Optional.of("execute"), whoCalls.primarySymbol());

        SymbolExtractor.ExtractedSymbols withArgs = extractor.extractDetailed("Who calls execute(BackupJob, ProcessHolder)?");
        assertFalse(withArgs.allSymbols().contains("Who"));
        assertEquals(Optional.of("execute"), withArgs.primarySymbol());

        SymbolExtractor.ExtractedSymbols methodRef = extractor.extractDetailed("Find BackupStrategy::execute usages");
        assertTrue(methodRef.classSymbols().contains("BackupStrategy"));
        assertTrue(methodRef.methodSymbols().contains("execute"));
        assertEquals(Optional.of("execute"), methodRef.primarySymbol());
    }

    @Test
    @DisplayName("extractTargets couples multi-owner members, signatures, constructors, and same-name targets")
    void testExtractTargetsPreservesOwnerCouplingAndSignatures() {
        var multi = extractor.extractTargets(
                "Compare OwnerA.parse(String) with OwnerB.parse(int) and BackupStrategy::new");
        assertTrue(multi.stream().anyMatch(t -> "OwnerA".equals(t.owner())
                && "parse".equals(t.member()) && List.of("String").equals(t.erasedSignature())));
        assertTrue(multi.stream().anyMatch(t -> "OwnerB".equals(t.owner())
                && "parse".equals(t.member()) && List.of("int").equals(t.erasedSignature())));
        assertTrue(multi.stream().anyMatch(t -> "BackupStrategy".equals(t.owner())
                && "<init>".equals(t.member())
                && t.kind() == com.shravan.astra.model.retrieval.QualifiedTarget.EntityKind.CONSTRUCTOR));

        var standaloneSig = extractor.extractTargets("Who calls parse(String)?");
        assertEquals(1, standaloneSig.size());
        assertNull(standaloneSig.get(0).owner());
        assertEquals("parse", standaloneSig.get(0).member());
        assertEquals(List.of("String"), standaloneSig.get(0).erasedSignature());

        var mixedOverloads = extractor.extractTargets("Compare OwnerA.parse(String) with parse(int)");
        assertTrue(mixedOverloads.stream().anyMatch(t -> "OwnerA".equals(t.owner())
                && "parse".equals(t.member()) && List.of("String").equals(t.erasedSignature())));
        assertTrue(mixedOverloads.stream().anyMatch(t -> t.owner() == null
                && "parse".equals(t.member()) && List.of("int").equals(t.erasedSignature())),
                "Distinct unqualified overload parse(int) must be preserved alongside OwnerA.parse(String): " + mixedOverloads);
    }

    @Test
    @DisplayName("extractTargets handles nested $ and dotted types without leaking inner or outer simple names")
    void testExtractTargetsHandlesNestedEnclosingTypesWithoutLeaks() {
        var standaloneDollar = extractor.extractTargets("Who extends Alpha$Builder?");
        assertEquals(1, standaloneDollar.size(), "Must not leak spurious Alpha or Builder targets: " + standaloneDollar);
        assertEquals("Alpha$Builder", standaloneDollar.getFirst().owner());
        assertNull(standaloneDollar.getFirst().member());

        var dottedAndDollarMembers = extractor.extractTargets(
                "How does Alpha$Builder.build(int) relate to Beta.Builder.build(String)?");
        assertEquals(2, dottedAndDollarMembers.size(),
                "Qualified nested member calls must not leak simple Builder targets: " + dottedAndDollarMembers);
        assertTrue(dottedAndDollarMembers.stream().anyMatch(t -> "Alpha$Builder".equals(t.owner())
                && "build".equals(t.member()) && List.of("int").equals(t.erasedSignature())));
        assertTrue(dottedAndDollarMembers.stream().anyMatch(t -> "Beta.Builder".equals(t.owner())
                && "build".equals(t.member()) && List.of("String").equals(t.erasedSignature())));

        var outerAlsoExplicit = extractor.extractTargets("Compare Alpha$Builder with Alpha");
        assertTrue(outerAlsoExplicit.stream().anyMatch(t -> "Alpha$Builder".equals(t.owner())));
        assertTrue(outerAlsoExplicit.stream().anyMatch(t -> "Alpha".equals(t.owner())),
                "Explicit standalone outer type alongside Alpha$Builder must still be preserved: " + outerAlsoExplicit);

        // Suffix-matched leaf type Builder alongside Alpha$Builder.build(int) must stay preserved when explicit
        var leafAlsoExplicit = extractor.extractTargets("Compare Alpha$Builder.build(int) and Builder");
        assertTrue(leafAlsoExplicit.stream().anyMatch(t -> "Alpha$Builder".equals(t.owner())
                && "build".equals(t.member()) && List.of("int").equals(t.erasedSignature())));
        assertTrue(leafAlsoExplicit.stream().anyMatch(t -> "Builder".equals(t.owner()) && t.member() == null),
                "Explicit standalone Builder alongside Alpha$Builder.build(int) must not be suppressed: " + leafAlsoExplicit);

        // Sentence-ending period after standalone outer/simple type must retain both targets
        for (String q : List.of("Trace Alpha.Builder and Alpha.", "Trace Alpha.Builder and Alpha")) {
            var targets = extractor.extractTargets(q);
            assertTrue(targets.stream().anyMatch(t -> "Alpha.Builder".equals(t.owner())),
                    "Expected Alpha.Builder for query: " + q + " got " + targets);
            assertTrue(targets.stream().anyMatch(t -> "Alpha".equals(t.owner()) && t.member() == null),
                    "Expected standalone Alpha for query: " + q + " got " + targets);
        }

        // Trailing period on nested type without standalone outer occurrence must still not leak Alpha
        var nestedSentenceEnd = extractor.extractTargets("Explain Alpha.Builder.");
        assertEquals(1, nestedSentenceEnd.size(),
                "Trailing period on Alpha.Builder. alone must not leak Alpha: " + nestedSentenceEnd);
        assertEquals("Alpha.Builder", nestedSentenceEnd.getFirst().owner());
    }
}
