package com.shravan.astra.service.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.astra.model.benchmark.BenchmarkSuite;
import com.shravan.astra.model.benchmark.EvidenceRole;
import com.shravan.astra.model.benchmark.ExpectedEdgeDefinition;
import com.shravan.astra.model.benchmark.RelevantChunkDefinition;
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
    void loadsExactJavaParserGraphRagSuite() throws Exception {
        var suite = provider.getSuite("javaparser-graph-rag.json");
        assertEquals("javaparser-graph-rag", suite.getSuiteName());
        assertEquals(Set.of("javaparser-graph-rag", "resilience4j-graph-rag", "ghidra-graph-rag",
                        "astra-control-path-complete-v2"),
                Set.copyOf(provider.getAvailableSuites()));
        var v2Control = provider.getSuite("astra-control-path-complete-v2");
        assertEquals("astra-control-path-complete-v2", v2Control.getSuiteName());
        assertEquals("2.1.0", v2Control.getVersion());
        assertEquals(30, suite.getQueries().size());
        assertEquals("79e3304f08baac72e2519300cfd174d80712ec7e5b51b7cc9e192afe8ee12254", provider.fingerprint(suite));
        assertSame(suite, provider.getSuite(null));
        assertSame(suite, provider.getSuite("  "));
        assertSame(suite, provider.getSuite("javaparser"));
        assertSame(suite, provider.getSuite("JAVAPARSER-GRAPH-RAG"));
        try (var input = getClass().getResourceAsStream("/benchmarks/javaparser-graph-rag.json")) {
            assertNotNull(input);
            var validated = provider.readAndValidate(new ObjectMapper().readTree(input));
            assertEquals(suite.getQueries().stream().map(BenchmarkQueryDefinition::getQueryId).toList(),
                    validated.getQueries().stream().map(BenchmarkQueryDefinition::getQueryId).toList());
        }
    }

    @Test
    void loadsResilience4jAndGhidraGraphRagSuitesWithStrictParity() throws Exception {
        Map<String, String> expectedRevisions = Map.of(
                "resilience4j", "2671d78c7b9852f9947199a932b26e050c0c6d65",
                "ghidra", "5cf2bde4c2de5dcbd386e259a25d49e812e56846"
        );
        for (var entry : expectedRevisions.entrySet()) {
            String repo = entry.getKey();
            String revision = entry.getValue();
            String suiteId = repo + "-graph-rag";
            var suite = provider.getSuite(suiteId + ".json");
            assertEquals(suiteId, suite.getSuiteName());
            assertEquals("2.0.0", suite.getVersion());
            assertEquals(repo, suite.getDefaultRepositoryId());
            assertEquals(revision, suite.getSourceRevision());
            assertEquals(30, suite.getQueries().size());
            assertSame(suite, provider.getSuite(repo));
            assertSame(suite, provider.getSuite(suiteId.toUpperCase(java.util.Locale.ROOT)));

            Map<String, Long> intents = suite.getQueries().stream()
                    .collect(java.util.stream.Collectors.groupingBy(BenchmarkQueryDefinition::getExpectedIntent,
                            java.util.stream.Collectors.counting()));
            assertEquals(Map.of("RELATIONSHIP", 12L, "WORKFLOW", 10L, "ARCHITECTURE", 8L), intents);

            Map<String, Long> categories = suite.getQueries().stream()
                    .collect(java.util.stream.Collectors.groupingBy(BenchmarkQueryDefinition::getCategory,
                            java.util.stream.Collectors.counting()));
            assertEquals(Map.of(
                    "Dependencies and caller relationships", 12L,
                    "Multi-class execution flows", 10L,
                    "Architectural and subsystem design", 8L), categories);

            Set<String> seenIds = new java.util.HashSet<>();
            for (var q : suite.getQueries()) {
                assertTrue(seenIds.add(q.getQueryId()), "Duplicate queryId: " + q.getQueryId());
                assertEquals(repo, q.getRepositoryId());
                assertEquals(revision, q.getSourceRevision());
                assertFalse(q.getRelevantChunks().isEmpty());
                assertFalse(q.getExpectedCitations().isEmpty());
                assertTrue(q.getRelevantChunks().stream().anyMatch(c -> c.getRole() == EvidenceRole.ANSWER), q.getQueryId());
                if ("RELATIONSHIP".equals(q.getExpectedIntent())) {
                    assertTrue(q.getRelevantChunks().stream().anyMatch(c -> c.getRole() == EvidenceRole.ANCHOR), q.getQueryId());
                }
            }

            try (var input = getClass().getResourceAsStream("/benchmarks/" + suiteId + ".json")) {
                assertNotNull(input);
                var validated = provider.readAndValidate(new ObjectMapper().readTree(input));
                assertEquals(suite.getQueries().stream().map(BenchmarkQueryDefinition::getQueryId).toList(),
                        validated.getQueries().stream().map(BenchmarkQueryDefinition::getQueryId).toList());
            }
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
    void validatesGraphRagQueryIntentsAndEvidence() {
        BenchmarkSuite graphRag = provider.getSuite("javaparser");

        Map<String, Integer> intentCounts = new HashMap<>();
        Set<String> seenIds = new HashSet<>();
        for (BenchmarkQueryDefinition query : graphRag.getQueries()) {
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
                    "Unexpected intent in graphRag suite: " + parsedIntent);
            intentCounts.merge(query.getExpectedIntent(), 1, Integer::sum);

            assertNotNull(query.getRelevantChunks(), "relevantChunks must not be null for " + query.getQueryId());
            assertFalse(query.getRelevantChunks().isEmpty(), "relevantChunks must not be empty for " + query.getQueryId());
            assertTrue(query.getRelevantChunks().stream().anyMatch(chunk -> chunk.getRole() == EvidenceRole.ANSWER),
                    query.getQueryId());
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
    void loadsV2UsingJackson() throws Exception {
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

    }

    @Test
    void loadsPinnedGraphRagWithCanonicalJudgmentsAndRoles() {
        BenchmarkSuite suite = provider.getSuite("javaparser-graph-rag");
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
        var s06 = query(suite, "S06").getRelevantChunks();
        assertEquals(EvidenceRole.ANCHOR, s06.stream().filter(gt -> "GenericVisitor".equals(gt.getSymbol()))
                .findFirst().orElseThrow().getRole());
        assertEquals(Set.of("CloneVisitor", "EqualsVisitor", "HashCodeVisitor", "GenericVisitorAdapter",
                        "GenericListVisitorAdapter", "GenericVisitorWithDefaults", "ModifierVisitor", "DefaultVisitorAdapter"),
                s06.stream().filter(gt -> gt.getRole() == EvidenceRole.ANSWER)
                        .map(RelevantChunkDefinition::getSymbol).collect(Collectors.toSet()));

        var s23 = query(suite, "S23").getRelevantChunks();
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
        BenchmarkQueryDefinition source = query(provider.getSuite("javaparser"), id);
        return new BenchmarkQueryDefinition(id, source.getQuery(), source.getCategory(),
                null, "RELATIONSHIP", List.of(judgments), source.getReferenceAnswer(), source.getExpectedCitations());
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

    @Test
    void rejectsBlankPrimaryExpectedEdgesEvenWithoutAlternativePaths() {
        BenchmarkSuite blankPrimary = v2Suite(List.of(validV2Annotation()));
        blankPrimary.setVersion("2.1.0");
        blankPrimary.getQueries().getFirst().setAlternativeExpectedEdgePaths(null);
        blankPrimary.getQueries().getFirst().setExpectedEdges(List.of(
                new ExpectedEdgeDefinition("  ", "CALLS", "Target.work")));
        IllegalArgumentException blankSrcErr = assertThrows(IllegalArgumentException.class,
                () -> provider.registerSuite(blankPrimary));
        assertTrue(blankSrcErr.getMessage().contains("invalid primary edge"), blankSrcErr.getMessage());

        blankPrimary.getQueries().getFirst().setExpectedEdges(List.of(
                new ExpectedEdgeDefinition("Source.run", "CALLS", "")));
        IllegalArgumentException blankTgtErr = assertThrows(IllegalArgumentException.class,
                () -> provider.registerSuite(blankPrimary));
        assertTrue(blankTgtErr.getMessage().contains("invalid primary edge"), blankTgtErr.getMessage());

        blankPrimary.getQueries().getFirst().setExpectedEdges(List.of(
                new ExpectedEdgeDefinition("Source.run", "CALLS", "Target.work")));
        BenchmarkDatasetProvider isolated = new BenchmarkDatasetProvider(new ObjectMapper());
        assertDoesNotThrow(() -> isolated.registerSuite(blankPrimary));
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

