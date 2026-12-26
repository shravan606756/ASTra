package com.shravan.jcode_intelligence.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkSuite;
import com.shravan.jcode_intelligence.model.benchmark.ExpectedEdgeDefinition;
import com.shravan.jcode_intelligence.model.benchmark.EvidenceRole;
import com.shravan.jcode_intelligence.model.benchmark.RelevantChunkDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class BenchmarkDatasetProviderTest {

    private BenchmarkDatasetProvider provider;

    @BeforeEach
    void setUp() {
        provider = new BenchmarkDatasetProvider(new ObjectMapper());
        provider.init();
    }

    @Test
    @DisplayName("Loads default benchmark suite with 50 questions across 7 core categories")
    void testLoadDefaultSuite() {
        BenchmarkSuite suite = provider.getSuite("default");
        assertNotNull(suite, "Default suite should be discovered and loaded");
        assertEquals("default", suite.getSuiteName());
        assertEquals(50, suite.getQueries().size(), "Should contain exactly 50 benchmark queries");

        // Verify all 7 required query categories are represented
        Set<String> categories = suite.getQueries().stream()
                .map(BenchmarkQueryDefinition::getCategory)
                .collect(Collectors.toSet());

        Set<String> expectedCategories = Set.of(
                "Class identification",
                "Method implementation",
                "Multi-class execution flows",
                "Dependencies and caller relationships",
                "Exception handling",
                "Business logic",
                "Configuration and initialization"
        );

        assertTrue(categories.containsAll(expectedCategories),
                "Dataset must cover all 7 required categories: " + categories);

        // Verify ground truth annotations exist for every query
        for (BenchmarkQueryDefinition query : suite.getQueries()) {
            assertNotNull(query.getQueryId(), "queryId must not be null");
            assertNotNull(query.getQuery(), "query must not be null");
            assertNotNull(query.getCategory(), "category must not be null");
            assertNotNull(query.getExpectedIntent(), "expectedIntent must not be null");
            assertFalse(query.getRelevantChunks().isEmpty(),
                    "query " + query.getQueryId() + " must have at least one relevant ground-truth chunk");
        }
    }

    @Test
    @DisplayName("Throws IllegalArgumentException when requesting nonexistent suite")
    void testNonexistentSuiteThrows() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> provider.getSuite("non-existent-suite-404"));

        assertTrue(ex.getMessage().contains("Benchmark suite 'non-existent-suite-404' not found"));
    }

    @Test
    @DisplayName("Loads structural multi-hop suite with 30 validated RELATIONSHIP/WORKFLOW/ARCHITECTURE queries and leaves default untouched")
    void testLoadStructuralSuite() {
        // Default resolution remains unchanged when suiteName is omitted/blank
        BenchmarkSuite defaultFromNull = provider.getSuite(null);
        BenchmarkSuite defaultFromBlank = provider.getSuite("   ");
        assertEquals("default", defaultFromNull.getSuiteName());
        assertEquals(50, defaultFromNull.getQueries().size());
        assertEquals(50, defaultFromBlank.getQueries().size());

        BenchmarkSuite structural = provider.getSuite("structural");
        assertNotNull(structural, "Structural suite should be discovered from structural-benchmark.json");
        assertSame(structural, provider.getSuite("structural-benchmark"));
        assertEquals("structural", structural.getSuiteName());
        assertEquals("1.0.0", structural.getVersion());
        assertEquals("javaparser", structural.getDefaultRepositoryId());
        assertEquals(30, structural.getQueries().size(), "Structural suite must contain exactly 30 queries");

        Map<String, Integer> intentCounts = new HashMap<>();
        Set<String> seenIds = new HashSet<>();
        for (BenchmarkQueryDefinition query : structural.getQueries()) {
            assertNotNull(query.getQueryId());
            assertFalse(query.getQueryId().isBlank());
            assertTrue(seenIds.add(query.getQueryId()), "Duplicate queryId: " + query.getQueryId());
            assertNotNull(query.getQuery());
            assertFalse(query.getQuery().isBlank());
            assertNotNull(query.getCategory());
            assertFalse(query.getCategory().isBlank());
            assertNotNull(query.getExpectedIntent());
            QueryIntent parsedIntent = QueryIntent.valueOf(query.getExpectedIntent());
            assertTrue(Set.of(QueryIntent.RELATIONSHIP, QueryIntent.WORKFLOW, QueryIntent.ARCHITECTURE).contains(parsedIntent),
                    "Unexpected intent in structural suite: " + parsedIntent);
            intentCounts.merge(query.getExpectedIntent(), 1, Integer::sum);

            assertNotNull(query.getRelevantChunks(), "relevantChunks must not be null for " + query.getQueryId());
            assertFalse(query.getRelevantChunks().isEmpty(), "relevantChunks must not be empty for " + query.getQueryId());
            if (parsedIntent == QueryIntent.RELATIONSHIP) {
                assertTrue(query.getRelevantChunks().size() >= 4 && query.getRelevantChunks().size() <= 8,
                        "RELATIONSHIP query " + query.getQueryId() + " must have 4-8 relevantChunks, got " + query.getRelevantChunks().size());
            }
            for (RelevantChunkDefinition chunk : query.getRelevantChunks()) {
                assertNotNull(chunk, "Null chunk in " + query.getQueryId());
                assertNotNull(chunk.getFilePath(), "filePath must not be null in " + query.getQueryId());
                assertFalse(chunk.getFilePath().isBlank(), "filePath must not be blank in " + query.getQueryId());
                assertTrue(chunk.getFilePath().endsWith(".java"), "Expected Java filePath in " + query.getQueryId() + ": " + chunk.getFilePath());
                assertNotNull(chunk.getSymbol(), "symbol must not be null in " + query.getQueryId());
                assertFalse(chunk.getSymbol().isBlank(), "symbol must not be blank in " + query.getQueryId());
                assertTrue(chunk.getRelevance() >= 1, "relevance must be >= 1 in " + query.getQueryId());
            }
            assertNotNull(query.getReferenceAnswer());
            assertFalse(query.getReferenceAnswer().isBlank());
            assertNotNull(query.getExpectedCitations());
            assertFalse(query.getExpectedCitations().isEmpty());
        }

        assertEquals(12, intentCounts.getOrDefault("RELATIONSHIP", 0));
        assertEquals(10, intentCounts.getOrDefault("WORKFLOW", 0));
        assertEquals(8, intentCounts.getOrDefault("ARCHITECTURE", 0));
    }

    @Test
    @DisplayName("Supports registering custom benchmark suites dynamically")
    void testRegisterCustomSuite() {
        BenchmarkSuite custom = new BenchmarkSuite(
                "custom-test-suite",
                "Custom test description",
                "1.0.0",
                "test-repo",
                List.of(new BenchmarkQueryDefinition("Q1", "Test query?", "Class identification", "test-repo", "CLASS", List.of(), "ans", List.of()))
        );

        provider.registerSuite(custom);

        BenchmarkSuite retrieved = provider.getSuite("custom-test-suite");
        assertNotNull(retrieved);
        assertEquals("custom-test-suite", retrieved.getSuiteName());
        assertEquals(1, retrieved.getQueries().size());
    }

    @Test
    void loadsV2UsingJacksonAndPreservesLegacySuites() throws Exception {
        BenchmarkSuite suite = new ObjectMapper().readValue("""
                {
                  "suiteName": "v2-test", "version": "2.0.0", "defaultRepositoryId": "javaparser",
                  "queries": [{
                    "queryId": "S23", "query": "Observer notification", "category": "Architecture",
                    "expectedIntent": "ARCHITECTURE",
                    "relevantChunks": [{
                      "filePath": "core/src/main/java/p/Printer.java", "owner": "p.Printer.Observer",
                      "symbol": "propertyChange", "chunkType": "METHOD",
                      "signature": "propertyChange(int)", "evidenceForm": "BODY", "role": "ANSWER",
                      "startLine": 12, "endLine": 20, "relevance": 3
                    }]
                  }]
                }
                """, BenchmarkSuite.class);
        provider.registerSuite(suite);
        RelevantChunkDefinition gt = provider.getSuite("V2-TEST").getQueries().getFirst().getRelevantChunks().getFirst();
        assertEquals("p.Printer.Observer", gt.getOwner());
        assertEquals("METHOD", gt.getChunkType());
        assertEquals("propertyChange(int)", gt.getSignature());
        assertEquals("BODY", gt.getEvidenceForm());
        assertEquals(EvidenceRole.ANSWER, gt.getRole());
        assertEquals(12, gt.getStartLine());
        assertEquals(20, gt.getEndLine());

        for (String suiteName : List.of("default", "javaparser-3.28.2-validated")) {
            BenchmarkQueryDefinition q38 = query(provider.getSuite(suiteName), "Q38");
            assertEquals("TypeSolver", q38.getRelevantChunks().getFirst().getSymbol());
            assertNull(q38.getRelevantChunks().getFirst().getOwner());
            assertNull(q38.getRelevantChunks().getFirst().getRole());
        }
        assertEquals(7, query(provider.getSuite("structural"), "S06").getRelevantChunks().size());
        assertEquals("Observer", query(provider.getSuite("structural"), "S23")
                .getRelevantChunks().getLast().getSymbol());
    }

    @Test
    void loadsBothPinnedV2SuitesWithCanonicalJudgmentsAndRoles() {
        BenchmarkSuite defaults = provider.getSuite("default-v2");
        BenchmarkSuite structural = provider.getSuite("structural-v2");
        assertEquals(50, defaults.getQueries().size());
        assertEquals(30, structural.getQueries().size());

        for (BenchmarkSuite suite : List.of(defaults, structural)) {
            assertEquals("2.0.0", suite.getVersion());
            assertEquals(BenchmarkV2Validator.PINNED_REVISION, suite.getSourceRevision());
            assertEquals("jpAftGraphImpl", suite.getDefaultRepositoryId());
            for (BenchmarkQueryDefinition query : suite.getQueries()) {
                assertEquals(suite.getSourceRevision(), query.getSourceRevision(), query.getQueryId());
                assertTrue(query.getRelevantChunks().stream().anyMatch(gt -> gt.getRole() == EvidenceRole.ANSWER),
                        query.getQueryId());
                for (RelevantChunkDefinition gt : query.getRelevantChunks()) {
                    assertNotNull(gt.getOwner());
                    assertNotNull(gt.getRole());
                    assertNotNull(gt.getStartLine());
                    assertNotNull(gt.getEndLine());
                    assertFalse(gt.getFilePath().contains("/src/test/"), gt.getFilePath());
                    if ("METHOD".equals(gt.getChunkType()) || "CONSTRUCTOR".equals(gt.getChunkType())) {
                        assertTrue(gt.getSignature().startsWith(gt.getSymbol() + "("), gt.getSignature());
                    }
                }
            }
        }

        var q38 = query(defaults, "Q38").getRelevantChunks();
        assertTrue(q38.stream().anyMatch(gt -> "com.github.javaparser.resolution.TypeSolver".equals(gt.getOwner())
                && "INTERFACE".equals(gt.getChunkType()) && gt.getRole() == EvidenceRole.ANSWER));
        assertTrue(q38.stream().anyMatch(gt -> "solveWithCache(java.lang.String,java.util.function.Function)"
                .equals(gt.getSignature())));
        assertTrue(q38.stream().noneMatch(gt -> gt.getFilePath().contains("/symbolsolver/model/resolution/")));

        var s06 = query(structural, "S06").getRelevantChunks();
        assertEquals(EvidenceRole.ANCHOR, s06.stream().filter(gt -> "GenericVisitor".equals(gt.getSymbol()))
                .findFirst().orElseThrow().getRole());
        assertEquals(Set.of("CloneVisitor", "EqualsVisitor", "HashCodeVisitor", "GenericVisitorAdapter",
                        "GenericListVisitorAdapter", "GenericVisitorWithDefaults", "ModifierVisitor", "DefaultVisitorAdapter"),
                s06.stream().filter(gt -> gt.getRole() == EvidenceRole.ANSWER)
                        .map(RelevantChunkDefinition::getSymbol).collect(Collectors.toSet()));

        var s23 = query(structural, "S23").getRelevantChunks();
        String observer = "com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter.Observer";
        assertTrue(s23.stream().anyMatch(gt -> observer.equals(gt.getOwner())
                && "CLASS".equals(gt.getChunkType()) && "Observer".equals(gt.getSymbol())));
        assertTrue(s23.stream().anyMatch(gt -> observer.equals(gt.getOwner())
                && "concretePropertyChange".equals(gt.getSymbol()) && "BODY".equals(gt.getEvidenceForm())));
    }

    @Test
    void classpathDiscoveryRejectsMalformedV2AndLoadsValidSibling() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String valid = mapper.writeValueAsString(v2Suite(List.of(validV2Annotation())));
        String invalid = valid.replace("v2-test", "invalid-suite").replace("\"startLine\":10", "\"startLine\":10.5");
        assertNotEquals(valid, invalid);
        BenchmarkDatasetProvider isolated = loadResources(mapper,
                resource("invalid-file.json", invalid), resource("valid-file.json", valid));
        assertSame(isolated.getSuite("v2-test"), isolated.getSuite("valid-file"));
        assertFalse(isolated.getAvailableSuites().contains("invalid-suite"));
        assertFalse(isolated.getAvailableSuites().contains("invalid-file"));
        for (String name : List.of("invalid-suite", "invalid-file")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> isolated.getSuite(name));
            assertTrue(error.getMessage().contains("invalid-suite"));
            assertTrue(error.getMessage().contains("Q38"));
            assertTrue(error.getMessage().contains("relevantChunks[0]"));
            assertTrue(error.getMessage().contains("startLine"));
        }
    }

    @Test
    void legacyEdgeFieldsRemainReadableInBothSuiteVersions() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        BenchmarkSuite modern = v2Suite(List.of(validV2Annotation()));
        ExpectedEdgeDefinition edge = new ExpectedEdgeDefinition("Outer.work", "CALLS", "Helper.run");
        modern.getQueries().getFirst().setExpectedEdges(List.of(edge));
        BenchmarkSuite legacy = new BenchmarkSuite("v1-edges", "Legacy edges", "1.0.0", "test",
                List.of(new BenchmarkQueryDefinition("Q1", "What calls run?", "Method implementation",
                        null, "METHOD", List.of(new RelevantChunkDefinition("Outer.java", "work", 3)),
                        "Answer", List.of())));
        legacy.getQueries().getFirst().setExpectedEdges(List.of(edge));

        BenchmarkDatasetProvider isolated = loadResources(mapper,
                resource("v1-edges.json", mapper.writeValueAsString(legacy)),
                resource("v2-edges.json", mapper.writeValueAsString(modern)));
        assertEquals(List.of(edge), isolated.getSuite("v1-edges").getQueries().getFirst().getExpectedEdges());
        assertEquals(List.of(edge), isolated.getSuite("v2-test").getQueries().getFirst().getExpectedEdges());
    }

    private static BenchmarkDatasetProvider loadResources(ObjectMapper mapper, Resource... resources) {
        ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver() {
            @Override
            public Resource[] getResources(String locationPattern) {
                return resources;
            }
        };
        BenchmarkDatasetProvider isolated = new BenchmarkDatasetProvider(mapper, resolver);
        isolated.init();
        return isolated;
    }

    private static Resource resource(String filename, String json) {
        return new ByteArrayResource(json.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
    }

    @Test
    void rejectsInvalidV2BeforeRegistrationWithAnnotationContext() {
        Map<String, java.util.function.Consumer<RelevantChunkDefinition>> invalid = Map.of(
                "role", gt -> gt.setRole(null),
                "owner", gt -> gt.setOwner(null),
                "filePath", gt -> gt.setFilePath(" "),
                "chunkType", gt -> gt.setChunkType("UNKNOWN"),
                "signature", gt -> gt.setSignature("work"),
                "evidenceForm", gt -> gt.setEvidenceForm("UNKNOWN"),
                "relevance", gt -> gt.setRelevance(4),
                "startLine", gt -> gt.setStartLine(0),
                "endLine", gt -> gt.setEndLine(null)
        );
        invalid.forEach((field, mutation) -> {
            RelevantChunkDefinition gt = validV2Annotation();
            mutation.accept(gt);
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> provider.registerSuite(v2Suite(List.of(gt))));
            assertTrue(error.getMessage().contains("v2-test"), error.getMessage());
            assertTrue(error.getMessage().contains("Q38"), error.getMessage());
            assertTrue(error.getMessage().contains("relevantChunks[0]"), error.getMessage());
            assertTrue(error.getMessage().contains(field), error.getMessage());
            assertFalse(provider.getAvailableSuites().contains("v2-test"));
        });
    }

    @Test
    void rejectsDuplicateAndOverlappingJudgmentsButAllowsDifferentOverloads() {
        RelevantChunkDefinition first = validV2Annotation();
        RelevantChunkDefinition second = validV2Annotation();
        assertThrows(IllegalArgumentException.class, () -> provider.registerSuite(v2Suite(List.of(first, second))));
        second.setStartLine(15);
        second.setEndLine(25);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> provider.registerSuite(v2Suite(List.of(first, second))));
        assertTrue(error.getMessage().contains("relevantChunks[1]"), error.getMessage());
        assertTrue(error.getMessage().contains("relevantChunks[0]"), error.getMessage());
        second.setSignature("work(long)");
        provider.registerSuite(v2Suite(List.of(first, second)));
        assertEquals(2, provider.getSuite("v2-test").getQueries().getFirst().getRelevantChunks().size());
    }

    @Test
    void v2RoleValuesMustBeExplicitAndQueriesNeedAnAnswer() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String valid = mapper.writeValueAsString(v2Suite(List.of(validV2Annotation())));
        for (String malformed : List.of("\"role\":\"UNKNOWN\"", "\"role\":0", "\"role\":null",
                "\"role\":\"answer\"", "\"role\":\"\"")) {
            String invalid = valid.replace("\"role\":\"ANSWER\"", malformed);
            assertNotEquals(valid, invalid);
            BenchmarkDatasetProvider isolated = loadResources(mapper, resource("invalid-role.json", invalid));
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> isolated.getSuite("v2-test"));
            assertTrue(error.getMessage().contains("Q38"), error.getMessage());
            assertTrue(error.getMessage().contains("relevantChunks[0]"), error.getMessage());
            assertTrue(error.getMessage().contains("role must be ANCHOR or ANSWER"), error.getMessage());
        }
        String missingRole = valid.replace(",\"role\":\"ANSWER\"", "");
        assertNotEquals(valid, missingRole);
        BenchmarkDatasetProvider missing = loadResources(mapper, resource("missing-role.json", missingRole));
        assertFalse(missing.getAvailableSuites().contains("v2-test"));
        RelevantChunkDefinition anchor = validV2Annotation();
        anchor.setRole(EvidenceRole.ANCHOR);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> provider.registerSuite(v2Suite(List.of(anchor))));
        assertTrue(error.getMessage().contains("at least one ANSWER"), error.getMessage());
    }

    @Test
    void v2RelationshipTargetsAreAnchorsAndVerifiedAnswersAreExplicit() throws Exception {
        BenchmarkSuite suite = new BenchmarkSuite("role-examples", "Role examples", "2.0.0", "javaparser", List.of(
                relationship("S01", roleJudgment("javaparser-core", "com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter",
                                "setup", "METHOD", "setup(com.github.javaparser.ast.Node)", EvidenceRole.ANCHOR),
                        roleJudgment("javaparser-core", "com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter",
                                "print", "METHOD", "print(com.github.javaparser.ast.Node)", EvidenceRole.ANCHOR),
                        roleJudgment("javaparser-core", "com.github.javaparser.printer.lexicalpreservation.ChildTextElement",
                                "expand", "METHOD", "expand()", EvidenceRole.ANSWER),
                        roleJudgment("javaparser-core", "com.github.javaparser.ParserConfiguration",
                                "ParserConfiguration", "CONSTRUCTOR", "ParserConfiguration()", EvidenceRole.ANSWER)),
                relationship("S02", roleJudgment("javaparser-symbol-solver-core", "com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade",
                                "get", "METHOD", "get(com.github.javaparser.resolution.TypeSolver)", EvidenceRole.ANCHOR),
                        roleJudgment("javaparser-symbol-solver-core", "com.github.javaparser.symbolsolver.JavaSymbolSolver",
                                "resolveDeclaration", "METHOD", "resolveDeclaration(com.github.javaparser.ast.Node,java.lang.Class)", EvidenceRole.ANSWER)),
                relationship("S06", roleJudgment("javaparser-core", "com.github.javaparser.ast.visitor.GenericVisitor",
                                "GenericVisitor", "INTERFACE", null, EvidenceRole.ANCHOR),
                        roleJudgment("javaparser-core", "com.github.javaparser.ast.visitor.CloneVisitor",
                                "CloneVisitor", "CLASS", null, EvidenceRole.ANSWER)),
                new BenchmarkQueryDefinition("Q38", "Explain TypeSolver", "Class identification", null, "CLASS",
                        List.of(roleJudgment("javaparser-core", "com.github.javaparser.resolution.TypeSolver",
                                "TypeSolver", "INTERFACE", null, EvidenceRole.ANSWER)), "Answer", List.of())
        ));
        ObjectMapper mapper = new ObjectMapper();
        BenchmarkDatasetProvider isolated = loadResources(mapper, resource("roles.json", mapper.writeValueAsString(suite)));
        BenchmarkSuite loaded = isolated.getSuite("role-examples");
        for (String id : List.of("S01", "S02", "S06")) {
            var judgments = query(loaded, id).getRelevantChunks();
            assertEquals(EvidenceRole.ANCHOR, judgments.getFirst().getRole());
            assertEquals(EvidenceRole.ANSWER, judgments.getLast().getRole());
        }
        assertEquals(EvidenceRole.ANSWER, query(loaded, "Q38").getRelevantChunks().getFirst().getRole());
    }

    private BenchmarkQueryDefinition relationship(String id, RelevantChunkDefinition... judgments) {
        BenchmarkQueryDefinition legacy = query(provider.getSuite("structural"), id);
        return new BenchmarkQueryDefinition(id, legacy.getQuery(), legacy.getCategory(),
                null, "RELATIONSHIP", List.of(judgments), legacy.getReferenceAnswer(), legacy.getExpectedCitations());
    }

    private static RelevantChunkDefinition roleJudgment(String module, String owner, String symbol, String type,
                                                         String signature, EvidenceRole role) {
        RelevantChunkDefinition gt = new RelevantChunkDefinition(module + "/src/main/java/" + owner.replace('.', '/') + ".java",
                symbol, 3);
        gt.setOwner(owner);
        gt.setChunkType(type);
        gt.setSignature(signature);
        gt.setEvidenceForm(signature == null ? "DECLARATION" : "BODY");
        gt.setRole(role);
        return gt;
    }

    @Test
    void rejectsDuplicateQueryIds() {
        BenchmarkSuite suite = v2Suite(List.of(validV2Annotation()));
        suite.setQueries(List.of(suite.getQueries().getFirst(), suite.getQueries().getFirst()));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> provider.registerSuite(suite));
        assertTrue(error.getMessage().contains("Q38"));
        assertTrue(error.getMessage().contains("duplicate queryId"));
    }

    @Test
    void rejectsV2AnnotationFieldsWhenSuiteDoesNotDeclareVersion2() {
        ObjectMapper mapper = new ObjectMapper();
        List<String> v2Fields = List.of(
                "\"owner\":\"com.acme.Sample\"",
                "\"chunkType\":\"UNKNOWN\"",
                "\"signature\":\"work()\"",
                "\"evidenceForm\":\"BODY\"",
                "\"role\":\"ANSWER\""
        );
        for (String versionClause : List.of("", "\"version\":\"1.0.0\",", "\"version\":\"1.1.0\",")) {
            for (String v2Field : v2Fields) {
                String json = """
                        {
                          "suiteName": "legacy-with-v2",
                          %s
                          "defaultRepositoryId": "test",
                          "queries": [{
                            "queryId": "Q1",
                            "query": "Where is Sample?",
                            "category": "Class identification",
                            "expectedIntent": "CLASS",
                            "relevantChunks": [{
                              "filePath": "src/main/java/com/acme/Sample.java",
                              "symbol": "Sample",
                              %s,
                              "relevance": 3
                            }]
                          }]
                        }
                        """.formatted(versionClause, v2Field);
                BenchmarkDatasetProvider isolated = loadResources(mapper, resource("legacy-with-v2.json", json));
                assertFalse(isolated.getAvailableSuites().contains("legacy-with-v2"));
                IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                        () -> isolated.getSuite("legacy-with-v2"));
                assertTrue(error.getMessage().contains("legacy-with-v2"), error.getMessage());
                assertTrue(error.getMessage().contains("Q1"), error.getMessage());
                assertTrue(error.getMessage().contains("v2 annotation fields require version 2.x"), error.getMessage());
            }
        }

        // Direct registerSuite must also reject v1 suites carrying v2 fields
        RelevantChunkDefinition gt = new RelevantChunkDefinition("src/main/java/com/acme/Sample.java", "Sample", 3);
        gt.setOwner("com.acme.Sample");
        BenchmarkSuite v1WithOwner = new BenchmarkSuite("direct-v1-v2", "desc", "1.0.0", "test",
                List.of(new BenchmarkQueryDefinition("Q1", "Where is Sample?", "Class identification",
                        null, "CLASS", List.of(gt), "Answer", List.of())));
        IllegalArgumentException directErr = assertThrows(IllegalArgumentException.class,
                () -> provider.registerSuite(v1WithOwner));
        assertTrue(directErr.getMessage().contains("direct-v1-v2"), directErr.getMessage());
        assertTrue(directErr.getMessage().contains("Q1"), directErr.getMessage());
        assertTrue(directErr.getMessage().contains("v2 annotation fields require version 2.x"), directErr.getMessage());

        // Legacy v1 suites without v2 fields continue to load cleanly
        assertEquals(50, provider.getSuite("default").getQueries().size());
        assertEquals(30, provider.getSuite("structural").getQueries().size());
        assertEquals(50, provider.getSuite("javaparser-3.28.2-validated").getQueries().size());

        // Legacy unversioned suite without v2 fields continues to load cleanly
        String validUnversioned = """
                {
                  "suiteName": "legacy-unversioned",
                  "defaultRepositoryId": "test",
                  "queries": [{
                    "queryId": "Q1",
                    "query": "Where is Sample?",
                    "category": "Class identification",
                    "expectedIntent": "CLASS",
                    "relevantChunks": [{
                      "filePath": "src/main/java/com/acme/Sample.java",
                      "symbol": "Sample",
                      "relevance": 3
                    }]
                  }]
                }
                """;
        BenchmarkDatasetProvider validIsolated = loadResources(mapper, resource("legacy-unversioned.json", validUnversioned));
        assertEquals(1, validIsolated.getSuite("legacy-unversioned").getQueries().size());
    }

    private static BenchmarkQueryDefinition query(BenchmarkSuite suite, String id) {
        return suite.getQueries().stream().filter(q -> id.equals(q.getQueryId())).findFirst().orElseThrow();
    }

    private static BenchmarkSuite v2Suite(List<RelevantChunkDefinition> chunks) {
        return new BenchmarkSuite("v2-test", "Test", "2.0.0", "test",
                List.of(new BenchmarkQueryDefinition("Q38", "How does work execute?", "Method implementation",
                        null, "METHOD", chunks, "Answer", List.of())));
    }

    private static RelevantChunkDefinition validV2Annotation() {
        RelevantChunkDefinition gt = new RelevantChunkDefinition("src/main/java/p/Outer.java", "work", 10, 20, 3);
        gt.setOwner("p.Outer.Inner");
        gt.setChunkType("METHOD");
        gt.setSignature("work(int)");
        gt.setEvidenceForm("BODY");
        gt.setRole(EvidenceRole.ANSWER);
        return gt;
    }
}

