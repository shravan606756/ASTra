package com.shravan.astra.graph;

import com.shravan.astra.config.ChunkingConfig;
import com.shravan.astra.config.JavaParserConfig;
import com.shravan.astra.converter.DocumentConverter;
import com.shravan.astra.model.CodeChunk;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphNodeRecord;
import com.shravan.astra.parser.AstVisitor;
import com.shravan.astra.parser.CharBasedBudgetEstimator;
import com.shravan.astra.parser.ChunkGenerator;
import com.shravan.astra.parser.ClassSummaryBuilder;
import com.shravan.astra.parser.JavaProjectParser;
import com.shravan.astra.parser.JavaSourceDiscovery;
import com.shravan.astra.parser.MetadataExtractor;
import com.shravan.astra.parser.MethodFragmenter;
import com.shravan.astra.parser.TypeSolverSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests verifying {@link CodeGraphExtractor} preserves nested enclosing-type ownership
 * ({@code Outer$Inner}) on extracted nodes and prevents cross-binding across sibling nested types
 * sharing the same simple class name.
 */
class CodeGraphExtractorNestedTypeTest {

    @Test
    @DisplayName("toGraphNodes preserves full enclosing chain on inner types without altering top-level or package nodes")
    void toGraphNodesPreservesNestedEnclosingClassNameChain() {
        Document innerType = new Document("doc-alpha-builder", "static class Builder { Builder build() { return this; } }", Map.of(
                "type", "CLASS",
                "packageName", "com.example",
                "className", "Builder",
                "outerClassName", "Alpha",
                "elementName", "Builder",
                "chunkId", "com.example.Alpha.Builder::CLASS",
                "parentChunkId", "com.example.Alpha::CLASS",
                "filePath", "src/main/java/com/example/Alpha.java",
                "startLine", 10,
                "endLine", 20
        ));
        Document deepNestedMethod = new Document("doc-deep-run", "void run() {}", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("packageName", "com.example"),
                Map.entry("className", "Leaf"),
                Map.entry("outerClassName", "Mid"),
                Map.entry("elementName", "run"),
                Map.entry("identityKey", "run()"),
                Map.entry("chunkId", "com.example.Outer.Mid.Leaf::METHOD::run()"),
                Map.entry("parentChunkId", "com.example.Outer.Mid.Leaf::CLASS"),
                Map.entry("filePath", "src/main/java/com/example/Outer.java"),
                Map.entry("startLine", 30),
                Map.entry("endLine", 35)
        ));
        Document topLevel = new Document("doc-top", "class Alpha {}", Map.of(
                "type", "CLASS",
                "packageName", "com.example",
                "className", "Alpha",
                "elementName", "Alpha",
                "chunkId", "com.example.Alpha::CLASS",
                "filePath", "src/main/java/com/example/Alpha.java",
                "startLine", 1,
                "endLine", 40
        ));
        Document pkgNode = new Document("doc-pkg", "package summary", Map.of(
                "type", "PACKAGE",
                "packageName", "com.example",
                "className", "",
                "elementName", "com.example",
                "chunkId", "com.example::PACKAGE",
                "startLine", 1,
                "endLine", 1
        ));

        CodeGraphExtractor extractor = new CodeGraphExtractor();
        List<GraphNodeRecord> nodes = extractor.toGraphNodes(
                "repo-nested", "gen-1", List.of(innerType, deepNestedMethod, topLevel, pkgNode));
        assertEquals(4, nodes.size());

        assertEquals("Alpha$Builder", nodes.get(0).className());
        assertEquals("Outer$Mid$Leaf", nodes.get(1).className());
        assertEquals("Alpha", nodes.get(2).className());
        assertEquals("", nodes.get(3).className());
    }

    @Test
    @DisplayName("Stage 1 + Stage 2 pipeline isolates Alpha$Builder and Beta$Builder without cross-binding")
    void siblingInnerTypesWithSameSimpleNameDoNotCrossBind(@TempDir Path tempDir) throws Exception {
        Path srcRoot = tempDir.resolve("src/main/java/com/example");
        Files.createDirectories(srcRoot);
        Files.writeString(srcRoot.resolve("Service.java"), """
                package com.example;
                public class Service {
                    public void run() {
                        Alpha.Builder alpha = new Alpha.Builder();
                        alpha.build();
                    }
                }
                """);
        Files.writeString(srcRoot.resolve("Alpha.java"), """
                package com.example;
                public class Alpha {
                    public static class Builder {
                        public Builder build() { return this; }
                    }
                }
                """);
        Files.writeString(srcRoot.resolve("Beta.java"), """
                package com.example;
                public class Beta {
                    public static class Builder {
                        public Builder build() { return this; }
                    }
                }
                """);

        List<Path> eligibleFiles = new JavaSourceDiscovery().discover(tempDir);
        ChunkingConfig cc = new ChunkingConfig();
        MetadataExtractor me = new MetadataExtractor();
        CharBasedBudgetEstimator be = new CharBasedBudgetEstimator(cc);
        JavaProjectParser jpp = new JavaProjectParser(
                new JavaParserConfig().javaParser(),
                new AstVisitor(new ChunkGenerator(me, new ClassSummaryBuilder(be), new MethodFragmenter(me, be), be)));
        List<CodeChunk> chunks = jpp.parse(tempDir, eligibleFiles);
        chunks.forEach(c -> c.setRepositoryId("repo"));
        List<Document> docs = new DocumentConverter().convert(chunks);

        CodeGraphExtractor extractor = new CodeGraphExtractor(me);
        List<GraphNodeRecord> nodes = extractor.toGraphNodes("repo", "g1", docs);

        GraphNodeRecord alphaBuilderMethod = nodes.stream()
                .filter(n -> "METHOD".equals(n.nodeType()) && "Alpha$Builder".equals(n.className()) && "build".equals(n.elementName()))
                .findFirst().orElseThrow();
        GraphNodeRecord betaBuilderMethod = nodes.stream()
                .filter(n -> "METHOD".equals(n.nodeType()) && "Beta$Builder".equals(n.className()) && "build".equals(n.elementName()))
                .findFirst().orElseThrow();
        GraphNodeRecord serviceRunMethod = nodes.stream()
                .filter(n -> "METHOD".equals(n.nodeType()) && "Service".equals(n.className()) && "run".equals(n.elementName()))
                .findFirst().orElseThrow();

        var roots = TypeSolverSupport.inferSourceRoots(tempDir, eligibleFiles);
        var solver = TypeSolverSupport.createTypeSolver(roots);
        var parser = TypeSolverSupport.createJavaParser(solver);
        var ctx = extractor.createContextWithParser(tempDir, solver, parser, "repo", "g1");
        List<CodeGraphExtractor.FileObservations> observations = new ArrayList<>();
        for (Path f : eligibleFiles) {
            var parsed = parser.parse(f);
            assertTrue(parsed.isSuccessful());
            observations.add(extractor.extractFromCompilationUnit(ctx, f, parsed.getResult().orElseThrow()));
        }

        List<GraphEdgeRecord> edges = extractor.resolveEdges("repo", "g1", nodes, observations);
        assertFalse(edges.isEmpty());
        assertTrue(edges.stream().anyMatch(e -> serviceRunMethod.nodeId().equals(e.sourceNodeId())
                && alphaBuilderMethod.nodeId().equals(e.targetNodeId())),
                "Service.run() -> alpha.build() must resolve to Alpha$Builder.build(): " + edges);
        assertTrue(edges.stream().noneMatch(e -> betaBuilderMethod.nodeId().equals(e.targetNodeId())),
                "Service.run() must never resolve to Beta$Builder.build(): " + edges);
    }

    @Test
    @DisplayName("resolveTransitiveInternalAncestors canonicalizes nested $ base type and registers subtype fan-out")
    void resolveTransitiveInternalAncestorsCanonicalizesNestedDollarBaseType() {
        Document outerBaseType = new Document("doc-base-type", "static class Base { void handle() {} }", Map.of(
                "type", "CLASS",
                "packageName", "com.example",
                "className", "Base",
                "outerClassName", "Handler",
                "elementName", "Base",
                "chunkId", "com.example.Handler.Base::CLASS",
                "parentChunkId", "com.example.Handler::CLASS",
                "filePath", "src/main/java/com/example/Handler.java",
                "startLine", 2,
                "endLine", 8
        ));
        Document outerBaseMethod = new Document("doc-base-method", "void handle() {}", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("packageName", "com.example"),
                Map.entry("className", "Base"),
                Map.entry("outerClassName", "Handler"),
                Map.entry("elementName", "handle"),
                Map.entry("identityKey", "handle()"),
                Map.entry("chunkId", "com.example.Handler.Base::CLASS::METHOD::handle()"),
                Map.entry("parentChunkId", "com.example.Handler.Base::CLASS"),
                Map.entry("filePath", "src/main/java/com/example/Handler.java"),
                Map.entry("startLine", 4),
                Map.entry("endLine", 6)
        ));
        Document subType = new Document("doc-sub-type", "class Sub extends Handler.Base { void handle() {} }", Map.of(
                "type", "CLASS",
                "packageName", "com.example",
                "className", "Sub",
                "elementName", "Sub",
                "chunkId", "com.example.Sub::CLASS",
                "filePath", "src/main/java/com/example/Sub.java",
                "startLine", 1,
                "endLine", 8
        ));
        Document subMethod = new Document("doc-sub-method", "void handle() {}", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("packageName", "com.example"),
                Map.entry("className", "Sub"),
                Map.entry("elementName", "handle"),
                Map.entry("identityKey", "handle()"),
                Map.entry("chunkId", "com.example.Sub::CLASS::METHOD::handle()"),
                Map.entry("parentChunkId", "com.example.Sub::CLASS"),
                Map.entry("filePath", "src/main/java/com/example/Sub.java"),
                Map.entry("startLine", 3),
                Map.entry("endLine", 5)
        ));
        Document callerMethod = new Document("doc-caller-method", "void dispatch(Handler.Base b) { b.handle(); }", Map.ofEntries(
                Map.entry("type", "METHOD"),
                Map.entry("packageName", "com.example"),
                Map.entry("className", "Caller"),
                Map.entry("elementName", "dispatch"),
                Map.entry("identityKey", "dispatch(com.example.Handler.Base)"),
                Map.entry("chunkId", "com.example.Caller::CLASS::METHOD::dispatch(com.example.Handler.Base)"),
                Map.entry("parentChunkId", "com.example.Caller::CLASS"),
                Map.entry("filePath", "src/main/java/com/example/Caller.java"),
                Map.entry("startLine", 3),
                Map.entry("endLine", 5)
        ));

        CodeGraphExtractor extractor = new CodeGraphExtractor();
        List<GraphNodeRecord> nodes = extractor.toGraphNodes(
                "repo-nested-hier", "g1", List.of(outerBaseType, outerBaseMethod, subType, subMethod, callerMethod));

        // Simulate binary/nested '$' naming on Handler$Base in TypeHierarchyObservation
        var baseHier = new CodeGraphExtractor.TypeHierarchyObservation(
                "com.example.Handler$Base", false, null, List.of(), List.of(),
                "src/main/java/com/example/Handler.java", 2);
        var subHier = new CodeGraphExtractor.TypeHierarchyObservation(
                "com.example.Sub", false, "com.example.Handler$Base", List.of(), List.of("com.example.Handler$Base"),
                "src/main/java/com/example/Sub.java", 1);
        var callObs = new CodeGraphExtractor.InvocationObservation(
                "com.example.Caller::CLASS::METHOD::dispatch(com.example.Handler.Base)",
                "com.example.Caller",
                "src/main/java/com/example/Caller.java",
                4, 10,
                com.shravan.astra.model.graph.GraphEdgeKind.CALLS,
                "DIRECT",
                "com.example.Handler$Base",
                "handle()",
                "METHOD",
                "com.example.Handler$Base",
                false, false, false, false, false,
                "b.handle()");

        var subObs = new CodeGraphExtractor.FileObservations(
                "src/main/java/com/example/Sub.java", List.of(subHier), List.of(), List.of(), List.of());
        var handlerObs = new CodeGraphExtractor.FileObservations(
                "src/main/java/com/example/Handler.java", List.of(baseHier), List.of(), List.of(), List.of());
        var callerObs = new CodeGraphExtractor.FileObservations(
                "src/main/java/com/example/Caller.java", List.of(), List.of(), List.of(callObs), List.of());

        List<GraphEdgeRecord> edges = extractor.resolveEdges(
                "repo-nested-hier", "g1", nodes, List.of(handlerObs, subObs, callerObs));

        assertTrue(edges.stream().anyMatch(e -> "doc-sub-type".equals(e.sourceNodeId())
                        && "doc-base-type".equals(e.targetNodeId())
                        && e.edgeKind() == com.shravan.astra.model.graph.GraphEdgeKind.EXTENDS),
                "EXTENDS edge to Handler$Base must resolve cleanly: " + edges);
        assertTrue(edges.stream().anyMatch(e -> "doc-sub-method".equals(e.sourceNodeId())
                        && "doc-base-method".equals(e.targetNodeId())
                        && e.edgeKind() == com.shravan.astra.model.graph.GraphEdgeKind.OVERRIDES),
                "OVERRIDES edge from Sub.handle to Handler$Base.handle requires canonicalized ancestor lookup: " + edges);
        assertTrue(edges.stream().anyMatch(e -> "doc-caller-method".equals(e.sourceNodeId())
                        && "doc-sub-method".equals(e.targetNodeId())
                        && "OVERRIDE_FAN_OUT".equals(e.resolutionMode())),
                "Subtype index keyed by Handler$Base must emit OVERRIDE_FAN_OUT to Sub.handle: " + edges);
    }
}
