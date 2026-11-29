package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.model.QueryIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("QueryIntentClassifier Intent Precedence and False Positive Tests")
class QueryIntentClassifierTest {

    private QueryIntentClassifier classifier;

    @BeforeEach
    void setUp() {
        classifier = new QueryIntentClassifier();
    }

    @Test
    @DisplayName("Workflow signals take precedence over method-call parentheses")
    void testWorkflowPrecedenceOverMethodParens() {
        // Query mentions parse() but asks for multi-step execution flow
        QueryIntent intent1 = classifier.classify("What happens when parse() is called from start to finish?");
        assertEquals(QueryIntent.WORKFLOW, intent1, "Multi-step flow with start to finish must be WORKFLOW");

        QueryIntent intent2 = classifier.classify("Trace execution flow of doFragment() in ChunkGenerator");
        assertEquals(QueryIntent.WORKFLOW, intent2, "Execution flow trace must be WORKFLOW");

        QueryIntent intent3 = classifier.classify("Step by step data flow of execute() in Command");
        assertEquals(QueryIntent.WORKFLOW, intent3, "Step by step data flow must be WORKFLOW");

        QueryIntent intent4 = classifier.classify("Trace the setup() and print() workflow");
        assertEquals(QueryIntent.WORKFLOW, intent4, "Workflow phrase must be WORKFLOW");
    }

    @Test
    @DisplayName("Relationship signals take precedence over method-call parentheses")
    void testRelationshipPrecedenceOverMethodParens() {
        QueryIntent intent = classifier.classify("What are the callers of getChildNodes()?");
        assertEquals(QueryIntent.RELATIONSHIP, intent, "Callers of method must be RELATIONSHIP");

        QueryIntent intent2 = classifier.classify("Which classes call execute()?");
        assertEquals(QueryIntent.RELATIONSHIP, intent2, "Which classes call method must be RELATIONSHIP");
    }

    @Test
    @DisplayName("Architecture signals take precedence over method parentheses")
    void testArchitecturePrecedenceOverMethodParens() {
        QueryIntent intent = classifier.classify("Architecture and system design of parse() pipeline");
        assertEquals(QueryIntent.ARCHITECTURE, intent);
    }

    @Test
    @DisplayName("Single-method explanations resolve to METHOD without false positives")
    void testMethodQueriesResolveCorrectly() {
        assertEquals(QueryIntent.METHOD, classifier.classify("Explain findAll() method implementation"));
        assertEquals(QueryIntent.METHOD, classifier.classify("How is parse() implemented in JavaParser?"));
        assertEquals(QueryIntent.METHOD, classifier.classify("How does JavaParser.parse() work?"));
        assertEquals(QueryIntent.METHOD, classifier.classify("Explain remove() method in Node"));
        assertEquals(QueryIntent.METHOD, classifier.classify("How does replace() work in Node?"));
        assertEquals(QueryIntent.METHOD, classifier.classify("Explain clone() implementation on Node"));
        assertEquals(QueryIntent.METHOD, classifier.classify("Explain walk() method in Node"));
    }

    @ParameterizedTest(name = "Query: {0} -> Expected Intent: {1}")
    @CsvSource({
            "'Where is LexicalPreservingPrinter implemented?', CLASS",
            "'Explain Node class responsibilities', CLASS",
            "'Which class represents a compilation unit in JavaParser?', CLASS",
            "'How does JavaParser parse a Java source file from start to finish?', WORKFLOW",
            "'Which classes use or extend Node?', RELATIONSHIP",
            "'Package structure of the parser module', PACKAGE",
            "'Design pattern used in Visitor', DESIGN",
            "'Where is doFragment located?', METHOD"
    })
    @DisplayName("Benchmark canonical query intent classifications")
    void testCanonicalQueries(String query, QueryIntent expectedIntent) {
        assertEquals(expectedIntent, classifier.classify(query));
    }

    @Test
    @DisplayName("Method names containing factory, lifecycle, or pattern signals resolve to METHOD")
    void testMethodNamesContainingSignalsResolveToMethod() {
        assertEquals(QueryIntent.METHOD, classifier.classify("Explain createFactory()"));
        assertEquals(QueryIntent.METHOD, classifier.classify("Explain lifecycle()"));
        assertEquals(QueryIntent.METHOD, classifier.classify("How does processPipeline() work?"));
        assertEquals(QueryIntent.METHOD, classifier.classify("What does getPackages() return?"));
    }

    @Test
    @DisplayName("Gracefully handles null and blank queries")
    void testNullAndBlank() {
        assertEquals(QueryIntent.UNKNOWN, classifier.classify(null));
        assertEquals(QueryIntent.UNKNOWN, classifier.classify(""));
        assertEquals(QueryIntent.UNKNOWN, classifier.classify("   "));
    }
}
