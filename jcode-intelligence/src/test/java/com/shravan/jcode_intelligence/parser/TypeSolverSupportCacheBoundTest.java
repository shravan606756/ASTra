package com.shravan.jcode_intelligence.parser;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.cache.Cache;
import com.github.javaparser.symbolsolver.cache.NoCache;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.enrichment.Stage1ChunkHydrator;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import com.shravan.jcode_intelligence.graph.CodeGraphExtractor;
import com.shravan.jcode_intelligence.graph.CodeGraphService;
import com.shravan.jcode_intelligence.service.RepositoryConcurrencyManager;
import com.shravan.jcode_intelligence.service.enrichment.StructuralEnrichmentService;
import com.shravan.jcode_intelligence.service.impl.GitServiceImpl;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class TypeSolverSupportCacheBoundTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Aggregate default (192) and custom parsedFiles LRU bounds and evictions across >= 201 real source roots, plus < 1 rejection")
    @SuppressWarnings("unchecked")
    void testParsedFilesLruBoundsAndEvictionsAcross205Roots() throws Exception {
        assertEquals(192, TypeSolverSupport.DEFAULT_SOLVER_PARSED_FILES_CACHE_LIMIT);
        assertEquals(500, TypeSolverSupport.DEFAULT_SOLVER_ROTATION_FILES);

        Path project = tempDir.resolve("multi-root-205");
        Set<Path> roots = new LinkedHashSet<>();
        List<Path> files = new ArrayList<>();
        int rootCount = 205; // >= 201 distinct source roots
        for (int i = 0; i < rootCount; i++) {
            Path srcRoot = project.resolve("mod-" + i + "/src/main/java");
            Path javaFile = srcRoot.resolve("com/root" + i + "/Item" + i + ".java");
            Files.createDirectories(javaFile.getParent());
            Files.writeString(javaFile,
                    "package com.root" + i + ";\npublic class Item" + i + " { public int v() { return " + i + "; } }\n",
                    StandardCharsets.UTF_8);
            roots.add(srcRoot);
            files.add(javaFile);
        }

        // Reject < 1 parsedFilesCacheLimit on both TypeSolverSupport and StructuralEnrichmentService
        assertThrows(IllegalArgumentException.class, () ->
                TypeSolverSupport.createStage2SolverHandle(roots, project, null, 0, null, null));
        assertThrows(IllegalArgumentException.class, () ->
                TypeSolverSupport.createStage2SolverHandle(roots, project, null, -5, null, null));

        StructuralEnrichmentService configService = newMinimalService();
        assertThrows(IllegalArgumentException.class, () -> configService.setSolverParsedFilesCacheLimit(0));
        assertThrows(IllegalArgumentException.class, () -> configService.setSolverParsedFilesCacheLimit(-1));

        // 1. Default bound (192) across 205 real source roots
        List<String> digestedDefault = new ArrayList<>();
        try (TypeSolverSupport.WorkerSolverHandle handle = TypeSolverSupport.createStage2SolverHandle(
                roots,
                project,
                entry -> digestedDefault.add(entry.relativePath()),
                TypeSolverSupport.DEFAULT_SOLVER_PARSED_FILES_CACHE_LIMIT,
                new AtomicBoolean(false),
                new AtomicBoolean(false))) {
            for (int i = 0; i < rootCount; i++) {
                assertTrue(handle.typeSolver().tryToSolveType("com.root" + i + ".Item" + i).isSolved());
            }
            assertEquals(192, handle.getPeakParsedFilesOccupancy(),
                    "Aggregate parsedFiles cache across 205 roots must stay bounded at default limit 192");
            assertEquals(rootCount, digestedDefault.size());

            // Verify shared singleton parsedFilesCache and LRU eviction of oldest entries (0..12) vs retained MRU (13..204)
            Object sharedParsedCache = reflectField(handle, "parsedFilesCache");
            Cache<Path, ?> sharedCacheView = (Cache<Path, ?>) sharedParsedCache;
            assertEquals(192L, sharedCacheView.size());
            assertFalse(sharedCacheView.contains(files.get(0)), "Oldest root file 0 must be LRU-evicted");
            assertFalse(sharedCacheView.contains(files.get(12)), "Root file 12 (205 - 192 - 1) must be LRU-evicted");
            assertTrue(sharedCacheView.contains(files.get(13)), "Root file 13 must remain in MRU window of 192");
            assertTrue(sharedCacheView.contains(files.get(rootCount - 1)), "Most recent root file must remain cached");

            List<TypeSolverSupport.IndexedJavaParserTypeSolver> childSolvers = handle.trackedRootIdentities().stream()
                    .filter(TypeSolverSupport.IndexedJavaParserTypeSolver.class::isInstance)
                    .map(TypeSolverSupport.IndexedJavaParserTypeSolver.class::cast)
                    .toList();
            assertEquals(1, childSolvers.size());
            assertSame(sharedParsedCache, reflectField(childSolvers.getFirst(), "parsedFiles"));
        }

        // 2. Custom bound (e.g., 7) across 205 real source roots
        try (TypeSolverSupport.WorkerSolverHandle custom = TypeSolverSupport.createStage2SolverHandle(
                roots,
                project,
                null,
                7,
                new AtomicBoolean(false),
                new AtomicBoolean(false))) {
            for (int i = 0; i < rootCount; i++) {
                assertTrue(custom.typeSolver().tryToSolveType("com.root" + i + ".Item" + i).isSolved());
            }
            assertEquals(7, custom.getPeakParsedFilesOccupancy(),
                    "Custom parsedFilesCacheLimit=7 must bound aggregate occupancy to 7");
            Cache<Path, ?> customCache = (Cache<Path, ?>) reflectField(custom, "parsedFilesCache");
            assertEquals(7L, customCache.size());
            assertFalse(customCache.contains(files.get(rootCount - 8)));
            assertTrue(customCache.contains(files.get(rootCount - 7)));
            assertTrue(customCache.contains(files.get(rootCount - 1)));
        }
    }

    @Test
    @DisplayName("Duplicate FQNs honor source-root order and package fallback resolves secondary declarations")
    void testRootOrderAndPackageFallback() throws Exception {
        Path project = tempDir.resolve("root-qualified");
        Path rootA = project.resolve("mod-a/src/main/java");
        Path rootB = project.resolve("mod-b/src/main/java");
        Files.createDirectories(rootA.resolve("com/shared"));
        Files.createDirectories(rootB.resolve("com/shared"));

        // Same FQN in two separate source roots with distinct members
        Files.writeString(rootA.resolve("com/shared/DualType.java"), """
                package com.shared;
                public class DualType {
                    public String fromRootA() { return "A"; }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(rootB.resolve("com/shared/DualType.java"), """
                package com.shared;
                public class DualType {
                    public int fromRootB() { return 2; }
                }
                """, StandardCharsets.UTF_8);

        // Non-canonical top-level class inside PrimaryInB.java triggers JavaParser directory fallback
        Files.writeString(rootB.resolve("com/shared/PrimaryInB.java"), """
                package com.shared;
                public class PrimaryInB {}
                class SecondaryPackageFallback {}
                """, StandardCharsets.UTF_8);

        Set<Path> orderedRoots = new LinkedHashSet<>();
        orderedRoots.add(rootA);
        orderedRoots.add(rootB);

        try (TypeSolverSupport.WorkerSolverHandle handle = TypeSolverSupport.createStage2SolverHandle(
                orderedRoots, project, null, 32, new AtomicBoolean(false), new AtomicBoolean(false))) {
            // Duplicate FQN in canonical Root 1 beats Root 2; Secondary in Root 2 resolves cleanly
            var duplicate = handle.typeSolver().tryToSolveType("com.shared.DualType").getCorrespondingDeclaration();
            assertTrue(duplicate.getDeclaredMethods().stream().anyMatch(m -> m.getName().equals("fromRootA")));
            assertFalse(duplicate.getDeclaredMethods().stream().anyMatch(m -> m.getName().equals("fromRootB")));
            assertTrue(handle.typeSolver().tryToSolveType("com.shared.SecondaryPackageFallback").isSolved());
        }
    }

    @Test
    @DisplayName("Earlier source root's secondary declaration is not shadowed by later root's canonical file")
    void testEarlierRootSecondaryDeclarationNotShadowedByLaterRootCanonical() throws Exception {
        Path project = tempDir.resolve("secondary-precedence");
        Path root1 = project.resolve("mod-1/src/main/java");
        Path root2 = project.resolve("mod-2/src/main/java");
        Files.createDirectories(root1.resolve("pkg"));
        Files.createDirectories(root2.resolve("pkg"));

        // Root 1 defines pkg.Shared as a secondary declaration inside Container.java
        Files.writeString(root1.resolve("pkg/Container.java"), """
                package pkg;
                public class Container {}
                class Shared {
                    public String fromFirstRootSecondary() { return "r1"; }
                }
                """, StandardCharsets.UTF_8);
        // Root 2 defines pkg.Shared canonically in pkg/Shared.java
        Files.writeString(root2.resolve("pkg/Shared.java"), """
                package pkg;
                public class Shared {
                    public int fromSecondRootCanonical() { return 2; }
                }
                """, StandardCharsets.UTF_8);

        Set<Path> root1First = new LinkedHashSet<>();
        root1First.add(root1);
        root1First.add(root2);
        try (var handle = TypeSolverSupport.createStage2SolverHandle(
                root1First, project, null, 16, new AtomicBoolean(false), new AtomicBoolean(false))) {
            var resolved = handle.typeSolver().tryToSolveType("pkg.Shared").getCorrespondingDeclaration();
            assertTrue(resolved.getDeclaredMethods().stream().anyMatch(m -> m.getName().equals("fromFirstRootSecondary")),
                    "Root 1 secondary declaration must not be shadowed by Root 2 canonical file");
            assertFalse(resolved.getDeclaredMethods().stream().anyMatch(m -> m.getName().equals("fromSecondRootCanonical")));
        }

        // Reversed root order selects Root 2's canonical declaration immediately
        Set<Path> root2First = new LinkedHashSet<>();
        root2First.add(root2);
        root2First.add(root1);
        try (var handle = TypeSolverSupport.createStage2SolverHandle(
                root2First, project, null, 16, new AtomicBoolean(false), new AtomicBoolean(false))) {
            var resolved = handle.typeSolver().tryToSolveType("pkg.Shared").getCorrespondingDeclaration();
            assertTrue(resolved.getDeclaredMethods().stream().anyMatch(m -> m.getName().equals("fromSecondRootCanonical")));
            assertFalse(resolved.getDeclaredMethods().stream().anyMatch(m -> m.getName().equals("fromFirstRootSecondary")));
        }
    }

    @Test
    @DisplayName("Stage 2 resolves dependencies in excluded .java files under source roots while preserving LRU bounds")
    void testExcludedJavaDependenciesResolveWithoutEnteringExtraction() throws Exception {
        Path project = tempDir.resolve("excluded-dep-proj");
        Path srcRoot = project.resolve("src/main/java");
        Path pkg = Files.createDirectories(srcRoot.resolve("com/dep"));
        Path caller = pkg.resolve("Caller.java");
        Path excludedDep = pkg.resolve("ExcludedDep.java");

        Files.writeString(caller, """
                package com.dep;
                public class Caller {
                    public String run(ExcludedDep dep) { return dep.greet(); }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(excludedDep, """
                package com.dep;
                public class ExcludedDep {
                    public String greet() { return "hello"; }
                }
                """, StandardCharsets.UTF_8);

        List<Path> extractedFiles = List.of(caller);
        Set<Path> inferredRoots = TypeSolverSupport.inferSourceRoots(project, extractedFiles);
        var sources = TypeSolverSupport.indexStage2SourcesFromRoots(inferredRoots, extractedFiles);

        Map<String, WorkspaceFingerprint.FileEntry> digested = new ConcurrentHashMap<>();
        try (var handle = TypeSolverSupport.createIndexedStage2SolverHandle(
                sources, project, entry -> digested.put(entry.relativePath(), entry),
                192, new AtomicBoolean(false), new AtomicBoolean(false))) {
            var resolved = handle.typeSolver().tryToSolveType("com.dep.ExcludedDep");
            assertTrue(resolved.isSolved(), "Excluded .java dependency under sourceRoot must resolve");
            assertTrue(resolved.getCorrespondingDeclaration().getDeclaredMethods().stream()
                    .anyMatch(m -> m.getName().equals("greet")));

            CallSiteExtractor extractor = new CallSiteExtractor();
            var ctx = extractor.createContextWithSolver(
                    project, handle.typeSolver(), "repo-excluded", "gen-1", "rev-1");
            List<com.shravan.jcode_intelligence.model.calls.CallSiteRecord> records =
                    extractor.extractFromFile(ctx, caller);
            assertTrue(records.stream().anyMatch(r -> r.resolved()
                            && "com.dep.ExcludedDep".equals(r.calleeOwnerFqn())
                            && "greet".equals(r.calleeName())),
                    "Caller invocation of ExcludedDep.greet() must resolve cleanly: " + records);
            assertTrue(handle.getPeakParsedFilesOccupancy() <= 192);
            assertTrue(digested.containsKey("src/main/java/com/dep/ExcludedDep.java"),
                    "Resolving ExcludedDep must capture its byte digest for parity checks");
        }
    }

    @Test
    @DisplayName("Overlapping source roots retain package-qualified and packageless candidates (no-package file inside package dir)")
    void testOverlappingSourceRootsRetainAllRootCandidates() throws Exception {
        Path project = tempDir.resolve("overlapping-roots");
        Path srcMain = project.resolve("src/main/java");
        Path pDir = Files.createDirectories(srcMain.resolve("p"));
        Path loose = pDir.resolve("Loose.java");
        Path target = pDir.resolve("Target.java");
        Path container = pDir.resolve("Container.java");

        Files.writeString(loose, "public class Loose {}\n", StandardCharsets.UTF_8);
        Files.writeString(target, """
                package p;
                public class Target {
                    public String ping() { return "ok"; }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(container, """
                package p;
                public class Container {}
                class SecondaryInP {}
                """, StandardCharsets.UTF_8);

        List<Path> files = List.of(loose, target, container);
        Set<Path> inferred = TypeSolverSupport.inferSourceRoots(project, files);
        assertTrue(inferred.contains(srcMain.toAbsolutePath().normalize()));
        assertTrue(inferred.contains(pDir.toAbsolutePath().normalize()));

        var index = TypeSolverSupport.indexStage2SourcesFromRoots(inferred, files);
        try (var handle = TypeSolverSupport.createIndexedStage2SolverHandle(
                index, project, null, 32, new AtomicBoolean(false), new AtomicBoolean(false))) {
            assertTrue(handle.typeSolver().tryToSolveType("p.Target").isSolved(),
                    "Overlapping nested no-package root must not shadow p.Target under src/main/java");
            assertTrue(handle.typeSolver().tryToSolveType("p.SecondaryInP").isSolved(),
                    "Secondary declaration in package p must still resolve via package fallback");
            assertTrue(handle.typeSolver().tryToSolveType("Loose").isSolved(),
                    "Packageless Loose.java under nested root must still resolve");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void splitPackageMissesDoNotReparseAcross205RootsOrWorkerRotations() throws Exception {
        Path project = tempDir.resolve("split-package");
        Set<Path> roots = new LinkedHashSet<>();
        List<Path> files = new ArrayList<>();
        int rootCount = 205;
        for (int i = 0; i < rootCount; i++) {
            Path root = project.resolve("module-" + i);
            Path dir = Files.createDirectories(root.resolve("split/shared"));
            Path file = dir.resolve("Item" + i + ".java");
            Files.writeString(file, "package split.shared; class Item" + i + " { static class Nested {} }"
                    + (i == rootCount - 1 ? " class Secondary { static class Nested {} }" : ""));
            roots.add(root);
            files.add(file);
        }
        var index = TypeSolverSupport.indexStage2Sources(roots, files);
        int limit = TypeSolverSupport.DEFAULT_SOLVER_PARSED_FILES_CACHE_LIMIT;
        String prefix = "split.shared.";
        // Recreate the old Stage 2 children with the same read/digest path, 192-entry LRU
        // and NoCache for directory AST lists. Distinct names bypass negative symbol caches.
        AtomicInteger before = new AtomicInteger();
        try (var handle = TypeSolverSupport.createIndexedStage2SolverHandle(
                index, project, entry -> before.incrementAndGet(), limit, null, null)) {
            Cache<Path, Optional<CompilationUnit>> oldParsedFiles =
                    (Cache<Path, Optional<CompilationUnit>>) reflectField(handle, "parsedFilesCache");
            CombinedTypeSolver old = new CombinedTypeSolver();
            old.setParent(handle.typeSolver());
            roots.forEach(root -> old.add(new JavaParserTypeSolver(root, new JavaParser(), oldParsedFiles,
                    NoCache.create(), new TypeSolverSupport.SoftSymbolReferenceCache<>(16_384))));
            for (int i = 0; i < 3; i++) {
                assertFalse(old.tryToSolveType(prefix + "External" + i).isSolved());
            }
            assertEquals(615, before.get());
        }

        Map<String, WorkspaceFingerprint.FileEntry> digests = new HashMap<>();
        AtomicInteger reads = new AtomicInteger();
        var after = TypeSolverSupport.createIndexedStage2SolverHandle(index, project, entry -> {
            reads.incrementAndGet();
            digests.put(entry.relativePath(), entry);
        }, limit, null, null);
        try (after) {
            TypeSolver solver = after.typeSolver();
            for (int i = 0; i < 3; i++) {
                assertFalse(solver.tryToSolveType("unindexed.external.Type" + i).isSolved());
            }
            assertEquals(0, reads.get(), "Absent packages must cause no source reads");
            for (int i = 0; i < 3; i++) {
                assertFalse(solver.tryToSolveType(prefix + "External" + i).isSolved());
            }
            assertEquals(205, reads.get(), "One cold scan of a real split package; zero reparses on subsequent misses");
            for (Path file : files) {
                var expected = WorkspaceFingerprint.digestBytes(project, file, Files.readAllBytes(file));
                assertEquals(expected, digests.get(expected.relativePath()));
            }
            assertEquals(0, after.getParsedFilesOccupancy(), "Declaration indexing must not fill the AST LRU");
            assertEquals(prefix + "Item0", solver.solveType(prefix + "Item0").getQualifiedName());
            assertEquals(prefix + "Item0.Nested", solver.solveType(prefix + "Item0.Nested").getQualifiedName());
            assertEquals(prefix + "Secondary.Nested", solver.solveType(prefix + "Secondary.Nested").getQualifiedName());
            assertEquals("java.lang.String", solver.solveType("java.lang.String").getQualifiedName());
            assertTrue(after.getPeakParsedFilesOccupancy() <= limit);
        }
        assertEquals(1, after.getLastEvictionCount(), "The indexed solver facade must be evicted on retirement");
        var instances = TypeSolverSupport.JavaParserFacadeCacheAdapter.resolveInstancesMapStrict(JavaParserFacade.class, "instances");
        assertFalse(instances.containsKey(after.typeSolver()));

        int readsBeforeReplacement = reads.get();
        try (var replacement = TypeSolverSupport.createIndexedStage2SolverHandle(
                index, project, entry -> reads.incrementAndGet(), limit, null, null)) {
            assertFalse(replacement.typeSolver().tryToSolveType(prefix + "AnotherExternal").isSolved());
            assertFalse(replacement.typeSolver().tryToSolveType("unindexed.external.Other").isSolved());
            assertEquals(readsBeforeReplacement, reads.get(), "Replacing the worker must not rebuild package indexes");
        }
    }

    @Test
    @DisplayName("Direct SoftReference clearing on solved symbol caches & MetadataExtractor triggers miss+refill while negative hits persist cleanly")
    @SuppressWarnings("unchecked")
    void testDirectSoftReferenceClearingMissAndRefillWithPersistentNegativeHits() throws Exception {
        // 1. SoftSymbolReferenceCache
        TypeSolverSupport.SoftSymbolReferenceCache<String> softCache = new TypeSolverSupport.SoftSymbolReferenceCache<>(4);
        ResolvedReferenceTypeDeclaration decl = mock(ResolvedReferenceTypeDeclaration.class);
        softCache.put("K_SOLVED", SymbolReference.solved(decl));
        softCache.put("K_UNSOLVED", SymbolReference.unsolved());

        Map<String, Object> backing = (Map<String, Object>) reflectField(softCache, "map");
        assertInstanceOf(SoftReference.class, backing.get("K_SOLVED"));
        assertFalse(backing.get("K_UNSOLVED") instanceof SoftReference<?>,
                "Unsolved negative sentinel must not be evicted as SoftReference");

        ((SoftReference<?>) backing.get("K_SOLVED")).clear();
        assertFalse(softCache.contains("K_SOLVED"));
        assertEquals(Optional.empty(), softCache.get("K_SOLVED"));
        assertTrue(softCache.contains("K_UNSOLVED"));
        assertFalse(softCache.get("K_UNSOLVED").orElseThrow().isSolved());

        // 2. CachingTypeSolver: cleared solved SoftReference refills while negativeCache continues to hit
        AtomicInteger solvedCalls = new AtomicInteger(0);
        AtomicInteger unsolvedCalls = new AtomicInteger(0);
        TypeSolver delegate = new TypeSolver() {
            private TypeSolver parent;
            @Override public TypeSolver getParent() { return parent; }
            @Override public void setParent(TypeSolver parent) { this.parent = parent; }
            @Override public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
                if ("com.acme.Solved".equals(name)) {
                    solvedCalls.incrementAndGet();
                    return SymbolReference.solved(decl);
                }
                unsolvedCalls.incrementAndGet();
                return SymbolReference.unsolved();
            }
            @Override public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveTypeInModule(String m, String s) {
                return SymbolReference.unsolved();
            }
        };

        TypeSolverSupport.CachingTypeSolver outer = new TypeSolverSupport.CachingTypeSolver(delegate, 8, 8);
        assertTrue(outer.tryToSolveType("com.acme.Solved").isSolved());
        assertFalse(outer.tryToSolveType("com.acme.Missing").isSolved());
        assertEquals(1, solvedCalls.get());
        assertEquals(1, unsolvedCalls.get());

        Map<String, SoftReference<?>> posMap = (Map<String, SoftReference<?>>) reflectField(outer, "positiveCache");
        posMap.get("com.acme.Solved").clear();

        // Cleared solved entry triggers miss + refill; negative entry still hits without calling delegate
        assertFalse(outer.tryToSolveType("com.acme.Missing").isSolved());
        assertEquals(1, unsolvedCalls.get(), "Negative entry must continue hitting without delegate call");

        SymbolReference<ResolvedReferenceTypeDeclaration> refilled = outer.tryToSolveType("com.acme.Solved");
        assertTrue(refilled.isSolved(), "Cleared SoftReference must miss and refill from delegate");
        assertEquals(2, solvedCalls.get());
        assertTrue(outer.tryToSolveType("com.acme.Solved").isSolved());
        assertEquals(2, solvedCalls.get(), "Refilled entry must hit cache cleanly");

        // 3. MetadataExtractor.PARSED_CU_CACHE
        Path helper = tempDir.resolve("src/main/java/com/meta/Sample.java");
        Files.createDirectories(helper.getParent());
        Files.writeString(helper, "package com.meta;\npublic class Sample { public void go() {} }\n", StandardCharsets.UTF_8);

        var cacheField = MetadataExtractor.class.getDeclaredField("PARSED_CU_CACHE");
        cacheField.setAccessible(true);
        Map<Path, Object> cuCache = (Map<Path, Object>) cacheField.get(null);
        cuCache.remove(helper.toAbsolutePath().normalize());

        var parseCached = MetadataExtractor.class.getDeclaredMethod("parseCachedCu", Path.class);
        parseCached.setAccessible(true);
        CompilationUnit cu1 = (CompilationUnit) parseCached.invoke(null, helper);
        assertNotNull(cu1);

        Object entry = cuCache.get(helper.toAbsolutePath().normalize());
        assertNotNull(entry);
        var cuRefMethod = entry.getClass().getDeclaredMethod("cuRef");
        cuRefMethod.setAccessible(true);
        ((SoftReference<?>) cuRefMethod.invoke(entry)).clear();

        CompilationUnit cu2 = (CompilationUnit) parseCached.invoke(null, helper);
        assertNotNull(cu2, "Cleared MetadataExtractor SoftReference must refill cleanly");
        assertNotSame(cu1, cu2);
    }

    @Test
    @DisplayName("Parent-chain identity verification holds against pinned JavaParser 3.28.2 and rejects broken parent links")
    void testParentChainIdentityAgainstJavaParser3282() throws Exception {
        Path root = tempDir.resolve("parent-chain/src/main/java");
        Path file = root.resolve("com/pc/Demo.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "package com.pc;\npublic class Demo {}\n", StandardCharsets.UTF_8);

        try (TypeSolverSupport.WorkerSolverHandle handle = TypeSolverSupport.createStage2SolverHandle(
                Set.of(root), tempDir.resolve("parent-chain"), null, 16, new AtomicBoolean(), new AtomicBoolean())) {
            TypeSolver outer = handle.typeSolver();
            CombinedTypeSolver combined = handle.combinedTypeSolver();
            assertNull(outer.getParent());
            assertSame(outer, outer.getRoot());
            assertSame(outer, combined.getParent());
            assertSame(outer, combined.getRoot());

            List<TypeSolver> children = handle.trackedRootIdentities().stream()
                    .filter(s -> s != outer && s != combined)
                    .toList();
            assertTrue(children.stream().anyMatch(TypeSolverSupport.IndexedJavaParserTypeSolver.class::isInstance));
            assertTrue(children.stream().anyMatch(ReflectionTypeSolver.class::isInstance));
            for (TypeSolver child : children) {
                assertSame(combined, child.getParent());
                assertSame(outer, child.getRoot());
            }

            // Broken parent link detection
            CombinedTypeSolver detachedCombined = new CombinedTypeSolver();
            assertThrows(IllegalStateException.class, () ->
                    TypeSolverSupport.verifySolverParentChain(outer, detachedCombined, List.of()));
            JavaParserTypeSolver orphanChild = new JavaParserTypeSolver(root);
            assertThrows(IllegalStateException.class, () ->
                    TypeSolverSupport.verifySolverParentChain(outer, combined, List.of(orphanChild)));
        }
    }

    @Test
    @DisplayName("Exact facade root eviction on normal completion, failure, and rotation preserves concurrent worker's facade entry")
    void testExactFacadeRootEvictionAcrossNormalFailureAndRotation() throws Exception {
        Path pA = tempDir.resolve("facade-a/src/main/java/com/fa/WorkerA.java");
        Path pB = tempDir.resolve("facade-b/src/main/java/com/fb/WorkerB.java");
        Files.createDirectories(pA.getParent());
        Files.createDirectories(pB.getParent());
        Files.writeString(pA, "package com.fa;\npublic class WorkerA {}\n", StandardCharsets.UTF_8);
        Files.writeString(pB, "package com.fb;\npublic class WorkerB {}\n", StandardCharsets.UTF_8);

        Set<Path> rootA = Set.of(pA.getParent().getParent().getParent());
        Set<Path> rootB = Set.of(pB.getParent().getParent().getParent());

        var concurrentWorker = TypeSolverSupport.createStage2SolverHandle(
                rootB, tempDir.resolve("facade-b"), null, 16, new AtomicBoolean(), new AtomicBoolean());
        try {
            // Register concurrentWorker in JavaParserFacade.instances
            JavaParserFacade concurrentFacade = JavaParserFacade.get(concurrentWorker.typeSolver());
            assertNotNull(concurrentFacade);
            Map<?, ?> instances = TypeSolverSupport.JavaParserFacadeCacheAdapter.resolveInstancesMapStrict(
                    JavaParserFacade.class, "instances");
            assertTrue(instances.containsKey(concurrentWorker.typeSolver()));

            // 1. Normal completion eviction
            var normalHandle = TypeSolverSupport.createStage2SolverHandle(
                    rootA, tempDir.resolve("facade-a"), null, 16, new AtomicBoolean(), new AtomicBoolean());
            JavaParserFacade.get(normalHandle.typeSolver());
            assertTrue(instances.containsKey(normalHandle.typeSolver()));
            normalHandle.close();
            assertEquals(1, normalHandle.getLastEvictionCount());
            assertFalse(instances.containsKey(normalHandle.typeSolver()));
            assertTrue(instances.containsKey(concurrentWorker.typeSolver()),
                    "Concurrent worker facade entry must survive normal close of another handle");

            // 2. Failure path eviction via try-with-resources unwind
            var failHandle = TypeSolverSupport.createStage2SolverHandle(
                    rootA, tempDir.resolve("facade-a"), null, 16, new AtomicBoolean(), new AtomicBoolean());
            assertThrows(IllegalStateException.class, () -> {
                try (failHandle) {
                    JavaParserFacade.get(failHandle.typeSolver());
                    assertTrue(instances.containsKey(failHandle.typeSolver()));
                    throw new IllegalStateException("simulated worker extraction failure");
                }
            });
            assertFalse(instances.containsKey(failHandle.typeSolver()));
            assertTrue(instances.containsKey(concurrentWorker.typeSolver()),
                    "Concurrent worker facade entry must survive failed handle unwind");

            // 3. Rotation eviction across multiple files (1 worker rotating every 2 files)
            List<TypeSolver> rotatedOutSolvers = new ArrayList<>();
            List<Path> multiFiles = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Path f = pA.getParent().resolve("Rot" + i + ".java");
                Files.writeString(f, "package com.fa;\npublic class Rot" + i + " {}\n", StandardCharsets.UTF_8);
                multiFiles.add(f);
            }
            AtomicInteger processed = new AtomicInteger(0);
            TypeSolverSupport.WorkerSolverHandle[] active = new TypeSolverSupport.WorkerSolverHandle[1];
            try {
                active[0] = TypeSolverSupport.createStage2SolverHandle(
                        rootA, tempDir.resolve("facade-a"), null, 16, new AtomicBoolean(), new AtomicBoolean());
                for (Path f : multiFiles) {
                    if (processed.get() > 0 && processed.get() % 2 == 0) {
                        rotatedOutSolvers.add(active[0].typeSolver());
                        active[0].close();
                        active[0] = TypeSolverSupport.createStage2SolverHandle(
                                rootA, tempDir.resolve("facade-a"), null, 16, new AtomicBoolean(), new AtomicBoolean());
                    }
                    JavaParserFacade.get(active[0].typeSolver());
                    assertTrue(instances.containsKey(active[0].typeSolver()));
                    processed.incrementAndGet();
                }
            } finally {
                if (active[0] != null) {
                    rotatedOutSolvers.add(active[0].typeSolver());
                    active[0].close();
                }
            }
            for (TypeSolver retired : rotatedOutSolvers) {
                assertFalse(instances.containsKey(retired), "Rotated solver must not linger in JavaParserFacade.instances");
            }
            assertTrue(instances.containsKey(concurrentWorker.typeSolver()),
                    "Concurrent worker facade entry must survive solver rotation");
        } finally {
            concurrentWorker.close();
        }
    }

    @Test
    @DisplayName("Strict adapter fails fast on incompatible facade shape while runtime emits single WARN and suppresses rotation")
    void testStrictFacadeAdapterVsRuntimeSingleWarnAndRotationSuppression() {
        TypeSolverSupport.JavaParserFacadeCacheAdapter.verifyAvailableStrict();

        assertThrows(IllegalStateException.class, () ->
                TypeSolverSupport.JavaParserFacadeCacheAdapter.resolveInstancesMapStrict(
                        IncompatibleMissingFieldFacade.class, "instances"));
        assertThrows(IllegalStateException.class, () ->
                TypeSolverSupport.JavaParserFacadeCacheAdapter.resolveInstancesMapStrict(
                        IncompatibleWrongTypeFacade.class, "instances"));

        Logger tsLogger = (Logger) LoggerFactory.getLogger(TypeSolverSupport.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        tsLogger.addAppender(appender);
        try {
            AtomicBoolean warned = new AtomicBoolean(false);
            AtomicBoolean suppressed = new AtomicBoolean(false);
            List<Object> roots = List.of(new Object());

            assertEquals(0, TypeSolverSupport.JavaParserFacadeCacheAdapter.evictTrackedRootsSafely(
                    IncompatibleWrongTypeFacade.class, "instances", roots, warned, suppressed));
            assertEquals(0, TypeSolverSupport.JavaParserFacadeCacheAdapter.evictTrackedRootsSafely(
                    IncompatibleWrongTypeFacade.class, "instances", roots, warned, suppressed));

            assertTrue(warned.get());
            assertTrue(suppressed.get(), "Incompatible facade map must suppress further solver rotation");

            long evictWarns = appender.list.stream()
                    .filter(ev -> ev.getLevel() == Level.WARN
                            && ev.getFormattedMessage().contains("[STAGE-2 SOLVER EVICT WARN]"))
                    .count();
            assertEquals(1L, evictWarns,
                    "Runtime facade eviction mismatch must log WARN at most once per attempt");
        } finally {
            tsLogger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("Solver rotation boundary timing, zero empty trailing context at EOF, <0 rejection, 0 disable, and digest parity across rotations")
    void testSolverRotationBoundaryTimingZeroTrailingContextAndDigestParity() throws Exception {
        StructuralEnrichmentService svc = newMinimalService();
        assertThrows(IllegalArgumentException.class, () -> svc.setSolverRotationFiles(-1));
        svc.setSolverRotationFiles(0);

        Path project = tempDir.resolve("rot-parity");
        Path root = project.resolve("src/main/java");
        Files.createDirectories(root.resolve("com/rot"));
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Path f = root.resolve("com/rot/Item" + i + ".java");
            Files.writeString(f,
                    "package com.rot;\npublic class Item" + i + " { public void f" + i + "() {} }\n",
                    StandardCharsets.UTF_8);
            files.add(f);
        }

        // Compare digest parity across no-rotation (threshold=0) vs threshold=2 across 4 files, plus 5-file boundary
        Map<String, String> baselineDigests = runWorkerDigestPass(project, root, files, 0);
        assertEquals(4, baselineDigests.size());

        AtomicInteger createdContexts4 = new AtomicInteger(0);
        AtomicInteger rotations4 = new AtomicInteger(0);
        Map<String, String> rotatedDigests4 = runWorkerDigestPassWithCounts(project, root, files, 2, createdContexts4, rotations4);
        assertEquals(baselineDigests, rotatedDigests4, "Captured workspace digests must match identically across solver rotations");
        assertEquals(1, rotations4.get(), "4 files with threshold=2 must rotate once (after file 2, before file 3)");
        assertEquals(2, createdContexts4.get(), "4 files with threshold=2 must allocate 2 contexts total (zero empty trailing EOF context)");

        // Add 5th file: rotates at boundary before file 5 -> 2 rotations, 3 contexts
        Path file5 = root.resolve("com/rot/Item4.java");
        Files.writeString(file5, "package com.rot;\npublic class Item4 { public void f4() {} }\n", StandardCharsets.UTF_8);
        List<Path> fiveFiles = new ArrayList<>(files);
        fiveFiles.add(file5);

        AtomicInteger createdContexts5 = new AtomicInteger(0);
        AtomicInteger rotations5 = new AtomicInteger(0);
        Map<String, String> rotatedDigests5 = runWorkerDigestPassWithCounts(project, root, fiveFiles, 2, createdContexts5, rotations5);
        assertEquals(5, rotatedDigests5.size());
        assertEquals(2, rotations5.get(), "5 files with threshold=2 must rotate twice");
        assertEquals(3, createdContexts5.get());
    }

    private static Map<String, String> runWorkerDigestPass(Path project, Path root, List<Path> files, int rotationThreshold) {
        return runWorkerDigestPassWithCounts(project, root, files, rotationThreshold, new AtomicInteger(), new AtomicInteger());
    }

    private static Map<String, String> runWorkerDigestPassWithCounts(Path project,
                                                                     Path root,
                                                                     List<Path> files,
                                                                     int rotationThreshold,
                                                                     AtomicInteger contextsCreated,
                                                                     AtomicInteger rotations) {
        Map<String, String> digests = new ConcurrentHashMap<>();
        AtomicBoolean warnLogged = new AtomicBoolean(false);
        AtomicBoolean suppressed = new AtomicBoolean(false);
        var sourceIndex = TypeSolverSupport.indexStage2Sources(Set.of(root), files);

        class RotatingHolder implements AutoCloseable {
            TypeSolverSupport.WorkerSolverHandle handle;
            JavaParser parser;
            int sinceRotation = 0;
            boolean pendingRotate = false;

            RotatingHolder() {
                openFresh();
            }

            void openFresh() {
                contextsCreated.incrementAndGet();
                this.handle = TypeSolverSupport.createIndexedStage2SolverHandle(
                        sourceIndex,
                        project,
                        entry -> digests.put(entry.relativePath(), entry.sha256Hex()),
                        16,
                        warnLogged,
                        suppressed);
                this.parser = TypeSolverSupport.createJavaParser(this.handle.typeSolver());
            }

            JavaParser acquireParser() {
                if (pendingRotate && rotationThreshold > 0 && !suppressed.get()) {
                    pendingRotate = false;
                    handle.close();
                    openFresh();
                    sinceRotation = 0;
                    rotations.incrementAndGet();
                }
                return parser;
            }

            void markProcessed() {
                sinceRotation++;
                if (rotationThreshold > 0 && !suppressed.get() && sinceRotation >= rotationThreshold) {
                    pendingRotate = true;
                }
            }

            @Override
            public void close() {
                if (handle != null) {
                    handle.close();
                }
            }
        }

        TypeSolverSupport.forEachFileWithPerWorkerContext(
                "cache-bound-rot",
                "repo-rot",
                project,
                files,
                1,
                RotatingHolder::new,
                (holder, file) -> {
                    JavaParser jp = holder.acquireParser();
                    String simple = file.getFileName().toString().replace(".java", "");
                    assertTrue(holder.handle.typeSolver().tryToSolveType("com.rot." + simple).isSolved());
                    try {
                        CompilationUnit cu = TypeSolverSupport.parseAndDigestFile(jp, project, file, null).getResult().orElseThrow();
                        assertFalse(cu.findAll(ClassOrInterfaceDeclaration.class).isEmpty());
                    } catch (java.io.IOException ioe) {
                        throw new java.io.UncheckedIOException(ioe);
                    }
                    holder.markProcessed();
                },
                TypeSolverSupport.WorkerExecutionOptions.defaults());
        return new LinkedHashMap<>(digests);
    }

    private static StructuralEnrichmentService newMinimalService() {
        return new StructuralEnrichmentService(
                new RepositoryConcurrencyManager(),
                mock(RepositoryEnrichmentStateStore.class),
                mock(LuceneGenerationStore.class),
                mock(Stage1ChunkHydrator.class),
                new CallSiteExtractor(),
                mock(CallSiteIndexStore.class),
                new CodeGraphExtractor(),
                mock(CodeGraphService.class),
                new GitServiceImpl(),
                new JavaSourceDiscovery());
    }

    private static Object reflectField(Object target, String fieldName) throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName + " on " + target.getClass().getName());
    }

    @SuppressWarnings("unused")
    private static final class IncompatibleMissingFieldFacade {
        private IncompatibleMissingFieldFacade() {}
    }

    @SuppressWarnings("unused")
    private static final class IncompatibleWrongTypeFacade {
        static final String instances = "not-a-map";
        private IncompatibleWrongTypeFacade() {}
    }
}
