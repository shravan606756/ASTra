package com.shravan.astra.service.retrieval;

import com.shravan.astra.model.retrieval.QualifiedTarget;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.retrieval.StructuralQueryPlan;
import com.shravan.astra.model.graph.EdgeTraversalProfile;
import org.junit.jupiter.api.DisplayName;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.model.retrieval.RetrievalStrategy;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("StructuralQueryPlanner & Plan Unit Tests")
class StructuralQueryPlannerTest {

    @Test
    @DisplayName("Plans callers, callees, implementations, inheritance, workflow, localization, and uncertain fallback without ID hardcoding")
    void testPlansAllRelationsAndUncertainFallback() {
        StructuralQueryPlan callers = StructuralQueryPlanner.plan("Who calls Node.accept()?", QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.CALLERS, callers.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, callers.clauses().get(0).direction());
        assertTrue(callers.supportsSelectiveExpansion());
        assertEquals(EdgeTraversalProfile.CALLERS, EdgeTraversalProfile.resolve(callers, false));

        StructuralQueryPlan whatCalls = StructuralQueryPlanner.plan("What calls run?", QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.CALLERS, whatCalls.primaryRelation());

        StructuralQueryPlan callees = StructuralQueryPlanner.plan("What does JavaParser.parse call?", QueryIntent.WORKFLOW);
        assertEquals(StructuralQueryPlan.Relation.CALLEES, callees.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.OUTGOING, callees.clauses().get(0).direction());
        assertEquals(EdgeTraversalProfile.WORKFLOW_FLOW, EdgeTraversalProfile.resolve(callees, false));

        StructuralQueryPlan impls = StructuralQueryPlanner.plan("Which classes implement TypeSolver?", QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.IMPLEMENTATIONS, impls.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, impls.clauses().get(0).direction());
        assertEquals(EdgeTraversalProfile.HIERARCHY, EdgeTraversalProfile.resolve(impls, true));

        StructuralQueryPlan inheritance = StructuralQueryPlanner.plan("Which subclasses extend AbstractVisitor?", QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.INHERITANCE, inheritance.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, inheritance.clauses().get(0).direction());
        assertEquals(EdgeTraversalProfile.HIERARCHY, EdgeTraversalProfile.resolve(inheritance, false));

        StructuralQueryPlan workflow = StructuralQueryPlanner.plan("Trace AST parsing pipeline in JavaParser", QueryIntent.WORKFLOW);
        assertEquals(StructuralQueryPlan.Relation.WORKFLOW, workflow.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.OUTGOING, workflow.clauses().get(0).direction());

        StructuralQueryPlan localization = StructuralQueryPlanner.plan("Where is LexicalPreservingPrinter implemented?", QueryIntent.CLASS);
        assertEquals(StructuralQueryPlan.Relation.LOCALIZATION, localization.primaryRelation());
        assertFalse(localization.supportsSelectiveExpansion());
        assertEquals(EdgeTraversalProfile.BALANCED, EdgeTraversalProfile.resolve(localization, false));

        StructuralQueryPlan uncertain = StructuralQueryPlanner.plan("some general prose question", QueryIntent.UNKNOWN);
        assertEquals(StructuralQueryPlan.Relation.UNCERTAIN, uncertain.primaryRelation());
        assertTrue(uncertain.isUncertain());
        assertFalse(uncertain.supportsSelectiveExpansion());
        assertEquals(EdgeTraversalProfile.BALANCED, EdgeTraversalProfile.resolve(uncertain, false));
    }

    @Test
    @DisplayName("Preserves multiple coupled owner-member targets and multi-clause relationships without flattening")
    void testPreservesMultipleTargetsAndClausesImmutably() {
        StructuralQueryPlan multiTarget = StructuralQueryPlanner.plan(
                "Which classes call LexicalPreservingPrinter.setup and LexicalPreservingPrinter.print?",
                QueryIntent.RELATIONSHIP);
        assertEquals(2, multiTarget.targets().size());
        assertEquals("LexicalPreservingPrinter", multiTarget.targets().get(0).owner());
        assertEquals("setup", multiTarget.targets().get(0).member());
        assertEquals("LexicalPreservingPrinter", multiTarget.targets().get(1).owner());
        assertEquals("print", multiTarget.targets().get(1).member());

        StructuralQueryPlan multiClause = StructuralQueryPlanner.plan(
                "Which classes implement GenericVisitor and who calls CloneVisitor.visit(Node)?",
                QueryIntent.RELATIONSHIP);
        assertTrue(multiClause.clauses().size() >= 2);
        assertTrue(multiClause.clauses().stream().anyMatch(c -> c.relation() == StructuralQueryPlan.Relation.CALLERS));
        assertTrue(multiClause.clauses().stream().anyMatch(c -> c.relation() == StructuralQueryPlan.Relation.IMPLEMENTATIONS));

        // Immutability check with defensive copy verification
        List<QualifiedTarget> mutableTargets = new ArrayList<>(multiTarget.targets());
        Map<String, Integer> mutableCounts = new HashMap<>();
        mutableCounts.put("print", 10);
        StructuralQueryPlan immutable = new StructuralQueryPlan(
                multiTarget.query(), multiTarget.intent(), mutableTargets, multiTarget.clauses(), mutableCounts);
        mutableTargets.clear();
        mutableCounts.clear();
        assertEquals(2, immutable.targets().size());
        assertEquals(10, immutable.declarationCounts().get("print"));
        assertThrows(UnsupportedOperationException.class, () -> immutable.targets().clear());
        assertThrows(UnsupportedOperationException.class, () -> immutable.clauses().clear());
        assertThrows(UnsupportedOperationException.class, () -> immutable.declarationCounts().put("x", 1));
    }
    @Test
    void representativeQueriesBindTargetsAndAvoidSpuriousRelations() {
        record Fixture(String query, QueryIntent intent, StructuralQueryPlan.Relation relation) {}
        List<Fixture> fixtures = List.of(
                new Fixture("Which classes call LexicalPreservingPrinter.setup and LexicalPreservingPrinter.print across parsing and metamodel generation?", QueryIntent.RELATIONSHIP, StructuralQueryPlan.Relation.CALLERS),
                new Fixture("What callers invoke JavaParserFacade.get across the symbol solver and AST context classes?", QueryIntent.CLASS, StructuralQueryPlan.Relation.CALLERS),
                new Fixture("Which classes call Node.getChildNodes for AST traversal, comment attribution, and printing?", QueryIntent.RELATIONSHIP, StructuralQueryPlan.Relation.CALLERS),
                new Fixture("Which visitors and printers invoke Node.accept to dispatch across AST nodes?", QueryIntent.RELATIONSHIP, StructuralQueryPlan.Relation.CALLERS),
                new Fixture("Which components call TypeSolver.solveType and TypeSolver.tryToSolveType during symbol resolution?", QueryIntent.RELATIONSHIP, StructuralQueryPlan.Relation.CALLERS),
                new Fixture("Which classes implement GenericVisitor across core AST utilities and symbol solver adapters?", QueryIntent.CLASS, StructuralQueryPlan.Relation.IMPLEMENTATIONS),
                new Fixture("Which classes implement or extend VoidVisitor and VoidVisitorAdapter?", QueryIntent.CLASS, StructuralQueryPlan.Relation.IMPLEMENTATIONS),
                new Fixture("How does ModifierVisitor relate to GenericVisitor and sibling transformation or structural visitor classes?", QueryIntent.CLASS, StructuralQueryPlan.Relation.WORKFLOW),
                new Fixture("What concrete TypeSolver implementations exist in javaparser-symbol-solver-core?", QueryIntent.CLASS, StructuralQueryPlan.Relation.IMPLEMENTATIONS),
                new Fixture("Which concrete AST node classes extend Statement?", QueryIntent.CLASS, StructuralQueryPlan.Relation.INHERITANCE),
                new Fixture("Which concrete AST expression classes inherit from Expression?", QueryIntent.CLASS, StructuralQueryPlan.Relation.INHERITANCE),
                new Fixture("Which classes call JavaParser.parse across static facades, source roots, and symbol solvers?", QueryIntent.RELATIONSHIP, StructuralQueryPlan.Relation.CALLERS),
                new Fixture("Trace the execution workflow when MethodCallExpr.resolve resolves a method call via JavaSymbolSolver and JavaParserFacade", QueryIntent.WORKFLOW, StructuralQueryPlan.Relation.WORKFLOW),
                new Fixture("Trace the lexical preservation mutation workflow across LexicalPreservingPrinter, PropagatingAstObserver, LexicalDifferenceCalculator, and Difference", QueryIntent.WORKFLOW, StructuralQueryPlan.Relation.WORKFLOW),
                new Fixture("How does LexicalPreservingPrinter.print expand NodeText and ChildTextElement instances using ConcreteSyntaxModel?", QueryIntent.WORKFLOW, StructuralQueryPlan.Relation.WORKFLOW),
                new Fixture("Trace the post-parsing validation and post-processor workflow triggered during JavaParser.parse", QueryIntent.WORKFLOW, StructuralQueryPlan.Relation.WORKFLOW),
                new Fixture("Trace how constructor calls and object creations are resolved across JavaParserFacade, ObjectCreationContext, and ConstructorResolutionLogic", QueryIntent.WORKFLOW, StructuralQueryPlan.Relation.WORKFLOW),
                new Fixture("Trace the delegation chain when CombinedTypeSolver resolves a type across source and classpath solvers", QueryIntent.WORKFLOW, StructuralQueryPlan.Relation.WORKFLOW),
                new Fixture("Explain the observer notification pipeline connecting Node, NodeList, AstObserver, PropagatingAstObserver, and LexicalPreservingPrinter", QueryIntent.WORKFLOW, StructuralQueryPlan.Relation.WORKFLOW)
        );
        for (Fixture fixture : fixtures) {
            var plan = StructuralQueryPlanner.plan(fixture.query(), fixture.intent());
            assertEquals(fixture.relation(), plan.primaryRelation(), fixture.query());
            assertTrue(plan.supportsSelectiveExpansion(), fixture.query());
        }
        for (String query : List.of(
                "Explain the comment attribution architecture across ParserConfiguration, CommentsInserter, CommentsCollection, Comment, and Node",
                "Describe the cross-module architecture bridging core AST nodes to symbol solver resolution contexts and declarations",
                "Explain the Concrete Syntax Model and lexical differencing subsystem architecture",
                "How does javaparser-symbol-solver-core unify source AST, Java reflection, and Javassist bytecode declarations under a shared resolution model?",
                "Explain the visitor double-dispatch and AST traversal architecture across Visitable, GenericVisitor, VoidVisitor, TreeVisitor, and CloneVisitor",
                "Describe the modular project discovery and batch source parsing architecture across ProjectRoot, CollectionStrategy, SymbolSolverCollectionStrategy, and SourceRoot",
                "Explain the language-level AST validation and post-processing subsystem architecture")) {
            var plan = StructuralQueryPlanner.plan(query, QueryIntent.ARCHITECTURE);
            assertEquals(StructuralQueryPlan.Relation.UNCERTAIN, plan.primaryRelation(), query);
            assertFalse(plan.supportsSelectiveExpansion(), query);
        }
        for (String query : List.of("Where is JavaParser.parse(String) defined?", "Where is parse defined?",
                "What is ClassOrInterfaceDeclaration?", "Explain findAll() method implementation",
                "Where is parseTest() defined?", "Where is MethodCallExpr.resolve implemented?",
                "What is the parse operation?")) {
            var plan = StructuralQueryPlanner.plan(query, QueryIntent.METHOD);
            assertEquals(StructuralQueryPlan.Relation.LOCALIZATION, plan.primaryRelation(), query);
            assertFalse(plan.supportsSelectiveExpansion(), query);
        }
        var repeated = StructuralQueryPlanner.plan("Who calls A.one and who calls B.two?", QueryIntent.CLASS);
        assertEquals(2, repeated.clauses().size());
        assertEquals("A.one", repeated.clauses().get(0).anchors().getFirst().symbol());
        assertEquals("B.two", repeated.clauses().get(1).anchors().getFirst().symbol());
        var coordinated = StructuralQueryPlanner.plan("Which classes call A.one and B.two?", QueryIntent.CLASS);
        assertEquals(List.of("A.one", "B.two"), coordinated.clauses().getFirst().anchors().stream().map(QualifiedTarget::symbol).toList());
        var inheritance = StructuralQueryPlanner.plan("Which concrete classes extend Statement?", QueryIntent.CLASS);
        assertEquals(EdgeTraversalProfile.TraversalRelationPolicy.INHERITANCE_SUBTYPES,
                EdgeTraversalProfile.resolveRelationPolicy(inheritance));
        var shortType = StructuralQueryPlanner.plan("Which concrete classes extend X?", QueryIntent.CLASS);
        assertEquals("X", shortType.clauses().getFirst().anchors().getFirst().owner());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, shortType.clauses().getFirst().direction());
        var workflow = StructuralQueryPlanner.plan("Trace MethodCallExpr.resolve workflow", QueryIntent.WORKFLOW);
        assertTrue(workflow.clauses().getFirst().answerKinds().contains(QualifiedTarget.EntityKind.TYPE));
        assertTrue(workflow.targets().stream().anyMatch(t -> "MethodCallExpr.resolve".equals(t.symbol())));
        var lowercase = StructuralQueryPlanner.plan("Where is parse defined?", QueryIntent.METHOD);
        assertTrue(lowercase.targets().stream().anyMatch(t -> "parse".equals(t.member())));

        var outgoingImpl = StructuralQueryPlanner.plan("Which interfaces does Foo implement?", QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.IMPLEMENTATIONS, outgoingImpl.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.OUTGOING, outgoingImpl.clauses().getFirst().direction());
        assertEquals(EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_OUTGOING,
                EdgeTraversalProfile.resolveRelationPolicy(outgoingImpl));

        var incomingImpl = StructuralQueryPlanner.plan("Which classes implement Foo?", QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.IMPLEMENTATIONS, incomingImpl.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, incomingImpl.clauses().getFirst().direction());
        assertEquals(EdgeTraversalProfile.TraversalRelationPolicy.IMPLEMENTATIONS_INCOMING,
                EdgeTraversalProfile.resolveRelationPolicy(incomingImpl));

        // Direction disambiguation for outgoing subject-driven queries vs incoming queries
        var outgoingUse = StructuralQueryPlanner.plan("Which dependencies does OrderService.submit use?", QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.CALLEES, outgoingUse.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.OUTGOING, outgoingUse.clauses().getFirst().direction());
        assertTrue(outgoingUse.hasConfidentBoundStructuralClause());

        var outgoingInvoke = StructuralQueryPlanner.plan("What does Parser.parse invoke?", QueryIntent.WORKFLOW);
        assertEquals(StructuralQueryPlan.Relation.CALLEES, outgoingInvoke.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.OUTGOING, outgoingInvoke.clauses().getFirst().direction());

        var incomingInvoke = StructuralQueryPlanner.plan("Which components invoke PaymentProcessor.authorize?", QueryIntent.CLASS);
        assertEquals(StructuralQueryPlan.Relation.CALLERS, incomingInvoke.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, incomingInvoke.clauses().getFirst().direction());
        assertTrue(incomingInvoke.hasConfidentBoundStructuralClause());

        var incomingWhatCalls = StructuralQueryPlanner.plan("What calls OrderService.submit?", QueryIntent.METHOD);
        assertEquals(StructuralQueryPlan.Relation.CALLERS, incomingWhatCalls.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, incomingWhatCalls.clauses().getFirst().direction());

        var incomingWhoUses = StructuralQueryPlanner.plan("Who uses X?", QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.CALLERS, incomingWhoUses.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, incomingWhoUses.clauses().getFirst().direction());

        var designLoc = StructuralQueryPlanner.plan("Where is InvoiceFactory defined?", QueryIntent.DESIGN);
        assertTrue(designLoc.isExplicitLocalization());
        assertFalse(designLoc.supportsSelectiveExpansion());

        // Emphatic direct caller and first/second-person auxiliary subject must remain incoming CALLERS
        var indirectHumanAux = StructuralQueryPlanner.plan(
                "Which methods do I need to change because they call OrderService.submit?",
                QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.CALLERS, indirectHumanAux.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, indirectHumanAux.clauses().getFirst().direction());

        var emphaticDoCall = StructuralQueryPlanner.plan(
                "Which methods do call OrderService.submit?",
                QueryIntent.RELATIONSHIP);
        assertEquals(StructuralQueryPlan.Relation.CALLERS, emphaticDoCall.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, emphaticDoCall.clauses().getFirst().direction());

        var multiComponentInvoke = StructuralQueryPlanner.plan(
                "Which components invoke PaymentProcessor.authorize and AccountingService.record?",
                QueryIntent.CLASS);
        assertEquals(StructuralQueryPlan.Relation.CALLERS, multiComponentInvoke.primaryRelation());
        assertEquals(StructuralQueryPlan.Direction.INCOMING, multiComponentInvoke.clauses().getFirst().direction());
        assertTrue(multiComponentInvoke.hasConfidentBoundStructuralClause());

        // Adversarial long non-matching query must complete well under 200ms (no backtracking)
        String adversarial = "which what does do ".repeat(600) + "target";
        assertTrue(adversarial.length() > 10_000);
        long startNanos = System.nanoTime();
        StructuralQueryPlan advPlan = StructuralQueryPlanner.plan(adversarial, QueryIntent.CLASS);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        System.out.println("Adversarial planner elapsed: " + elapsedMs + " ms (len=" + adversarial.length() + ")");
        assertTrue(elapsedMs < 200L, "Adversarial query took too long: " + elapsedMs + " ms");
        assertNotEquals(StructuralQueryPlan.Relation.CALLEES, advPlan.primaryRelation());
    }

    @Test
    void graphTermsAndSentenceBoundariesControlRouting() {
        var config = new RetrievalConfig();
        for (String query : List.of("What is the call graph of OrderService.submit?",
                "What is the dependency graph of OrderService?", "What is the relationship between Foo and Bar?")) {
            var plan = StructuralQueryPlanner.plan(query, QueryIntent.RELATIONSHIP);
            assertFalse(plan.isExplicitLocalization());
            assertEquals(RetrievalConfig.GraphActivation.ON,
                    config.resolveGraphActivation(plan, RetrievalStrategy.HYBRID).activation());
        }
        for (String name : List.of("DependencyInjector", "InvoiceFactory", "parse")) {
            var plan = StructuralQueryPlanner.plan("Where is " + name + " defined?", QueryIntent.CLASS);
            assertTrue(plan.isExplicitLocalization());
            assertEquals(RetrievalConfig.GraphActivation.OFF,
                    config.resolveGraphActivation(plan, RetrievalStrategy.HYBRID).activation());
        }
        for (String end : List.of("?", "!", ";", ".")) {
            var plan = StructuralQueryPlanner.plan("What does OrderService.submit do" + end
                    + " Explain the use of LoggingService", QueryIntent.CLASS);
            assertEquals("DEFAULT_LOCALIZATION", plan.clauses().getFirst().reason());
            assertNotEquals(RetrievalConfig.GraphActivation.ON,
                    config.resolveGraphActivation(plan, RetrievalStrategy.HYBRID).activation());
        }
    }

    @Test
    void longQuestionsAndEmbeddedSubjectsRetainDirection() {
        for (String query : List.of("Which methods in the payment processing module for transaction validation, "
                + "retry handling, auditing, reconciliation and error recovery call OrderService.submit?",
                "Which methods do I need to change because they call OrderService.submit?",
                "Which methods do call OrderService.submit?")) {
            assertEquals(StructuralQueryPlan.Relation.CALLERS,
                    StructuralQueryPlanner.plan(query, QueryIntent.CLASS).primaryRelation());
        }
        assertEquals(StructuralQueryPlan.Relation.WORKFLOW, StructuralQueryPlanner.plan(
                "How does the payment processing service inside our billing module handle concurrent transactions "
                        + "to resolve invoice conflicts in PaymentService?", QueryIntent.CLASS).primaryRelation());
        assertEquals(StructuralQueryPlan.Relation.CALLEES, StructuralQueryPlanner.plan(
                "Which methods does OrderService.submit, which handles payments, call?", QueryIntent.CLASS).primaryRelation());
    }

    @Test
    void coordinatedTargetsKeepFirstOccurrenceOrder() {
        var symbols = java.util.stream.IntStream.range(0, 150).mapToObj(i -> "Service" + i + ".submit").toList();
        String query = "Who calls " + String.join(" and ", symbols) + " and Service0.submit?";
        long start = System.nanoTime();
        var plan = StructuralQueryPlanner.plan(query, QueryIntent.CLASS);
        long millis = (System.nanoTime() - start) / 1_000_000;
        System.out.println("Coordinated targets elapsed: " + millis + " ms");
        assertTrue(millis < 200);
        assertEquals(symbols, plan.clauses().getFirst().anchors().stream().map(QualifiedTarget::symbol).toList());
        assertEquals(plan, StructuralQueryPlanner.plan(query, QueryIntent.CLASS));
    }
}
