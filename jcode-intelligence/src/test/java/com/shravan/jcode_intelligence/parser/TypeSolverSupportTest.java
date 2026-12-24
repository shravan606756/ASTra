package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TypeSolverSupportTest {

    @TempDir
    Path tempDir;

    @Test
    void inferSourceRootsExcludesIgnoredFixturesAndKeepsProjectRoots() throws Exception {
        Path project = tempDir.resolve("repo");
        Path mainFile = project.resolve("module-a/src/main/java/com/acme/App.java");
        Path fixtureFile = project.resolve("module-a/src/test/test_sourcecode/old/Fake.java");
        Path mvnWrapper = project.resolve(".mvn/wrapper/MavenWrapperDownloader.java");

        Files.createDirectories(mainFile.getParent());
        Files.createDirectories(fixtureFile.getParent());
        Files.createDirectories(mvnWrapper.getParent());

        Files.writeString(mainFile, "package com.acme;\npublic class App {}\n");
        Files.writeString(fixtureFile, "package com.old;\npublic class Fake {}\n");
        Files.writeString(mvnWrapper, "public class MavenWrapperDownloader {}\n");

        Set<Path> roots = TypeSolverSupport.inferSourceRoots(project, List.of(mainFile, fixtureFile, mvnWrapper));
        Path expectedMainRoot = project.resolve("module-a/src/main/java").toAbsolutePath().normalize();
        assertEquals(Set.of(expectedMainRoot), roots);
    }

    @Test
    void inferSourceRootsFallsBackWhenAllFilesUnderIgnoredDirectory() throws Exception {
        Path project = tempDir.resolve("only-fixtures");
        Path fixtureFile = project.resolve("src/test/resources/com/fixture/Sample.java");
        Files.createDirectories(fixtureFile.getParent());
        Files.writeString(fixtureFile, "package com.fixture;\npublic class Sample {}\n");

        Set<Path> roots = TypeSolverSupport.inferSourceRoots(project, List.of(fixtureFile));
        assertTrue(roots.contains(project.resolve("src/test/resources").toAbsolutePath().normalize()));
    }

    @Test
    void inferSourceRootsRejectsCandidatesOutsideProjectRoot() throws Exception {
        Path project = tempDir.resolve("bounded-project").toAbsolutePath().normalize();
        Path shallowMisplaced = project.resolve("Loose.java");
        Path validInProject = project.resolve("src/main/java/com/ok/Valid.java");
        Files.createDirectories(validInProject.getParent());
        Files.writeString(shallowMisplaced, "package com.outside.deep;\npublic class Loose {}\n");
        Files.writeString(validInProject, "package com.ok;\npublic class Valid {}\n");

        // shallowMisplaced's declared 3-segment package walks 4 parents above project -> outside project
        Set<Path> rootsOnlyShallow = TypeSolverSupport.inferSourceRoots(project, List.of(shallowMisplaced));
        assertTrue(rootsOnlyShallow.stream().allMatch(r -> r.startsWith(project)),
                "Inferred roots must never escape projectRoot: " + rootsOnlyShallow);
        assertTrue(rootsOnlyShallow.contains(project.resolve("src/main/java")));

        Set<Path> rootsWithValid = TypeSolverSupport.inferSourceRoots(project, List.of(shallowMisplaced, validInProject));
        assertTrue(rootsWithValid.stream().allMatch(r -> r.startsWith(project)),
                "All inferred roots must remain inside projectRoot: " + rootsWithValid);
        assertTrue(rootsWithValid.contains(project.resolve("src/main/java")));
    }

    @Test
    void mapFilesPreservesOrderUsesPerWorkerContextsAndPropagatesErrors() {
        List<Path> inputs = List.of(
                Path.of("a.java"),
                Path.of("b.java"),
                Path.of("c.java"),
                Path.of("d.java"),
                Path.of("e.java"),
                Path.of("f.java")
        );

        AtomicInteger workerCount = new AtomicInteger();
        Set<Integer> seenContexts = ConcurrentHashMap.newKeySet();
        List<String> outputs = TypeSolverSupport.mapFilesWithPerWorkerContext(
                "unit-test",
                "repo",
                inputs,
                4,
                workerCount::incrementAndGet,
                (ctxId, file) -> {
                    seenContexts.add(ctxId);
                    return file.getFileName().toString();
                });

        assertEquals(List.of("a.java", "b.java", "c.java", "d.java", "e.java", "f.java"), outputs);
        assertFalse(seenContexts.isEmpty());

        assertThrows(OutOfMemoryError.class, () -> TypeSolverSupport.mapFilesWithPerWorkerContext(
                "oom-test",
                "repo",
                inputs,
                2,
                () -> 1,
                (ctx, file) -> {
                    if ("d.java".equals(file.getFileName().toString())) {
                        throw new OutOfMemoryError("simulated oom");
                    }
                    return file.toString();
                }));
    }

    @Test
    void cachingTypeSolverCachesSolvedAndUnsolvedLookupsDeterministically() throws Exception {
        Path project = tempDir.resolve("cache-repo");
        Path cls = project.resolve("src/main/java/com/acme/Demo.java");
        Files.createDirectories(cls.getParent());
        Files.writeString(cls, "package com.acme;\npublic class Demo {}\n");

        Set<Path> roots = TypeSolverSupport.inferSourceRoots(project, List.of(cls));
        var solver = TypeSolverSupport.createTypeSolver(roots);

        SymbolReference<ResolvedReferenceTypeDeclaration> found1 = solver.tryToSolveType("com.acme.Demo");
        SymbolReference<ResolvedReferenceTypeDeclaration> found2 = solver.tryToSolveType("com.acme.Demo");
        assertTrue(found1.isSolved());
        assertSame(found1, found2);

        SymbolReference<ResolvedReferenceTypeDeclaration> missing1 = solver.tryToSolveType("com.acme.DoesNotExist");
        SymbolReference<ResolvedReferenceTypeDeclaration> missing2 = solver.tryToSolveType("com.acme.DoesNotExist");
        assertFalse(missing1.isSolved());
        assertFalse(missing2.isSolved());
    }

    @Test
    void inferSourceRootsHandlesCommentsBeforePackageAndLongHeadersUnderCustomRoot() throws Exception {
        Path project = tempDir.resolve("repo");
        Path customFile = project.resolve("custom/com/acme/LongHeader.java");
        Files.createDirectories(customFile.getParent());

        StringBuilder content = new StringBuilder();
        content.append("/*\n");
        content.append(" * Multi-line header comment mentioning fake declarations:\n");
        content.append("public class FakeBeforePackage {\n");
        content.append("protected interface IgnoredInterface {}\n");
        for (int i = 0; i < 160; i++) {
            content.append(" * License line ").append(i).append('\n');
        }
        content.append(" */\n");
        content.append("// public class SingleLineCommentType\n");
        content.append("package com.acme;\n");
        content.append("public class LongHeader {}\n");
        Files.writeString(customFile, content.toString());

        Set<Path> roots = TypeSolverSupport.inferSourceRoots(project, List.of(customFile));
        Path expectedCustomRoot = project.resolve("custom").toAbsolutePath().normalize();
        assertTrue(roots.contains(expectedCustomRoot),
                "Expected nonstandard root " + expectedCustomRoot + " but inferred " + roots);
    }

    @Test
    void mapFilesCancelsBlockedWorkersImmediatelyOnFirstWorkerFailure() throws Exception {
        List<Path> inputs = List.of(
                Path.of("block.java"), Path.of("fail.java"), Path.of("third.java"), Path.of("fourth.java"));
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        AtomicBoolean blockerWasInterrupted = new AtomicBoolean(false);

        long startNanos = System.nanoTime();
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                TypeSolverSupport.mapFilesWithPerWorkerContext(
                        "fail-fast-test",
                        "repo",
                        inputs,
                        2,
                        () -> 1,
                        (ctx, file) -> {
                            String name = file.getFileName().toString();
                            if ("block.java".equals(name)) {
                                blockerEntered.countDown();
                                try {
                                    releaseBlocker.await(30, TimeUnit.SECONDS);
                                } catch (InterruptedException ie) {
                                    blockerWasInterrupted.set(true);
                                    Thread.currentThread().interrupt();
                                }
                                return "blocked";
                            }
                            if ("fail.java".equals(name)) {
                                try {
                                    assertTrue(blockerEntered.await(5, TimeUnit.SECONDS));
                                } catch (InterruptedException ignored) {
                                    Thread.currentThread().interrupt();
                                }
                                throw new IllegalStateException("worker boom");
                            }
                            return name;
                        }));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertTrue(thrown.getMessage().contains("worker boom"));
        assertTrue(elapsedMs < 5_000, "Coordinator must cancel blocked workers without waiting, took " + elapsedMs + "ms");
        releaseBlocker.countDown();
    }

    @Test
    void inferSourceRootsRetainsMainRootForBuildNamedPackageAndResolvesCrossFileTypes() throws Exception {
        Path project = tempDir.resolve("repo-build-pkg");
        Path mainRoot = project.resolve("src/main/java");
        Path buildPkgHelper = mainRoot.resolve("com/acme/build/BuildHelper.java");
        Path buildPkgCaller = mainRoot.resolve("com/acme/build/BuildCaller.java");
        Path otherMain = mainRoot.resolve("com/acme/Main.java");

        Files.createDirectories(buildPkgHelper.getParent());
        Files.writeString(buildPkgHelper, "package com.acme.build;\npublic class BuildHelper { public void run() {} }\n");
        Files.writeString(buildPkgCaller, "package com.acme.build;\npublic class BuildCaller { void go(BuildHelper h) { h.run(); } }\n");
        Files.writeString(otherMain, "package com.acme;\npublic class Main {}\n");

        Set<Path> roots = TypeSolverSupport.inferSourceRoots(project, List.of(buildPkgHelper, buildPkgCaller, otherMain));
        assertTrue(roots.contains(mainRoot.toAbsolutePath().normalize()),
                "Package named 'build' must not exclude main source root: " + roots);

        var solver = TypeSolverSupport.createTypeSolver(roots);
        assertTrue(solver.tryToSolveType("com.acme.build.BuildHelper").isSolved());
        assertTrue(solver.tryToSolveType("com.acme.build.BuildCaller").isSolved());
    }

    @Test
    void createTypeSolverIsolatesHostClasspathWithJreOnly() {
        com.github.javaparser.resolution.TypeSolver solver = TypeSolverSupport.createTypeSolver(Set.of());
        org.junit.jupiter.api.Assertions.assertTrue(solver.tryToSolveType("java.util.List").isSolved());
        org.junit.jupiter.api.Assertions.assertFalse(
                solver.tryToSolveType("org.springframework.context.ApplicationContext").isSolved());
        org.junit.jupiter.api.Assertions.assertFalse(
                solver.tryToSolveType("org.apache.lucene.index.IndexWriter").isSolved());
        org.junit.jupiter.api.Assertions.assertFalse(
                solver.tryToSolveType("com.shravan.jcode_intelligence.parser.TypeSolverSupport").isSolved());
    }

    @Test
    void cachingTypeSolverCatchesLinkageErrorWithoutMaskingVirtualMachineError() {
        java.util.concurrent.atomic.AtomicInteger delegateCalls = new java.util.concurrent.atomic.AtomicInteger();
        com.github.javaparser.resolution.TypeSolver delegate = new com.github.javaparser.resolution.TypeSolver() {
            private com.github.javaparser.resolution.TypeSolver parent;

            @Override
            public com.github.javaparser.resolution.TypeSolver getParent() {
                return parent;
            }

            @Override
            public void setParent(com.github.javaparser.resolution.TypeSolver parent) {
                this.parent = parent;
            }

            @Override
            public com.github.javaparser.resolution.model.SymbolReference<
                    com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
                delegateCalls.incrementAndGet();
                if ("com.example.MissingJCacheDetails".equals(name)) {
                    throw new NoClassDefFoundError("javax/cache/annotation/CacheMethodDetails");
                }
                if ("com.example.SyntheticOom".equals(name)) {
                    throw new OutOfMemoryError("synthetic-oom");
                }
                return com.github.javaparser.resolution.model.SymbolReference.unsolved();
            }

            @Override
            public com.github.javaparser.resolution.model.SymbolReference<
                    com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration> tryToSolveTypeInModule(
                    String qualifiedModuleName, String simpleTypeName) {
                return com.github.javaparser.resolution.model.SymbolReference.unsolved();
            }
        };

        TypeSolverSupport.CachingTypeSolver cached = new TypeSolverSupport.CachingTypeSolver(delegate, 16, 16);
        org.junit.jupiter.api.Assertions.assertFalse(cached.tryToSolveType("com.example.MissingJCacheDetails").isSolved());
        // Negative-cached on second lookup after LinkageError
        org.junit.jupiter.api.Assertions.assertFalse(cached.tryToSolveType("com.example.MissingJCacheDetails").isSolved());
        org.junit.jupiter.api.Assertions.assertEquals(1, delegateCalls.get());

        org.junit.jupiter.api.Assertions.assertThrows(
                OutOfMemoryError.class,
                () -> cached.tryToSolveType("com.example.SyntheticOom"));
    }

    @Test
    void stage2SolverSharesParsedFileLruUsesNoOpDirCacheAndSupportsPackageFallback() throws Exception {
        Path project = tempDir.resolve("stage2-shared-lru");
        Path rootA = project.resolve("mod-a/src/main/java");
        Path rootB = project.resolve("mod-b/src/main/java");

        Path a1 = rootA.resolve("com/acme/Alpha.java");
        Path a2 = rootA.resolve("com/acme/Beta.java");
        Path b1 = rootB.resolve("com/acme/GammaHost.java");
        Path broken = rootA.resolve("com/acme/Broken.java");
        Files.createDirectories(a1.getParent());
        Files.createDirectories(b1.getParent());

        Files.writeString(a1, "package com.acme;\npublic class Alpha { public Beta b; }\n");
        Files.writeString(a2, "package com.acme;\npublic class Beta {}\n");
        // HelperInSameFile is declared inside GammaHost.java -> exercises package-directory fallback without caching dir list
        Files.writeString(b1, "package com.acme;\npublic class GammaHost {}\nclass HelperInSameFile {}\n");
        Files.writeString(broken, "package com.acme;\npublic class Broken { %%% }\n");

        List<String> capturedDigests = new java.util.ArrayList<>();
        AtomicBoolean warnLogged = new AtomicBoolean(false);
        AtomicBoolean rotSuppressed = new AtomicBoolean(false);
        try (TypeSolverSupport.WorkerSolverHandle handle = TypeSolverSupport.createStage2SolverHandle(
                Set.of(rootA, rootB),
                project,
                entry -> capturedDigests.add(entry.relativePath()),
                2,
                warnLogged,
                rotSuppressed)) {
            var solver = handle.typeSolver();
            assertTrue(solver.tryToSolveType("com.acme.Alpha").isSolved());
            assertTrue(solver.tryToSolveType("com.acme.Beta").isSolved());
            // Package-directory fallback resolves non-primary top-level class without retaining parsedDirectories
            assertTrue(solver.tryToSolveType("com.acme.HelperInSameFile").isSolved());
            assertFalse(solver.tryToSolveType("com.acme.Broken").isSolved());
            // Re-probing Broken must hit cached Optional.empty without re-digesting Broken.java
            int digestsBeforeReprobe = capturedDigests.size();
            assertFalse(solver.tryToSolveType("com.acme.Broken").isSolved());
            assertEquals(digestsBeforeReprobe, capturedDigests.size(),
                    "Failed captured parse must stay cached as present-empty so JavaParser does not reopen file");

            assertTrue(handle.getPeakParsedFilesOccupancy() <= 2,
                    "Shared parsedFiles LRU across all roots must remain capped at 2, got: "
                            + handle.getPeakParsedFilesOccupancy());
            assertFalse(warnLogged.get());
            assertFalse(rotSuppressed.get());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void softSymbolCachesEvictClearedReferencesWithoutConvertingToNegativeHits() throws Exception {
        TypeSolverSupport.SoftSymbolReferenceCache<String> cache =
                new TypeSolverSupport.SoftSymbolReferenceCache<>(2);
        var decl1 = org.mockito.Mockito.mock(
                com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration.class);
        var decl2 = org.mockito.Mockito.mock(
                com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration.class);
        var decl3 = org.mockito.Mockito.mock(
                com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration.class);

        var solved1 = com.github.javaparser.resolution.model.SymbolReference.solved(decl1);
        var solved2 = com.github.javaparser.resolution.model.SymbolReference.solved(decl2);
        var solved3 = com.github.javaparser.resolution.model.SymbolReference.solved(decl3);
        cache.put("A", solved1);
        cache.put("U", com.github.javaparser.resolution.model.SymbolReference.unsolved());
        cache.put("B", solved2);
        assertEquals(2, cache.size(), "LRU cap=2 must evict oldest entry A when B and U fill capacity");
        assertFalse(cache.contains("A"));
        assertTrue(cache.contains("U"));
        assertTrue(cache.contains("B"));

        // Clear SoftReference inside map for key B and confirm contains/get handle it safely without NoSuchElementException
        var mapField = TypeSolverSupport.SoftSymbolReferenceCache.class.getDeclaredField("map");
        mapField.setAccessible(true);
        java.util.Map<String, Object> backing = (java.util.Map<String, Object>) mapField.get(cache);
        ((java.lang.ref.SoftReference<?>) backing.get("B")).clear();
        assertFalse(cache.contains("B"), "Cleared SoftReference must not report present");
        assertTrue(cache.get("B").isEmpty(), "Cleared SoftReference must return empty Optional and remove stale key");
        assertFalse(backing.containsKey("B"));

        // Verify CachingTypeSolver also treats cleared SoftReference positive entry as miss, NOT negative hit
        AtomicInteger calls = new AtomicInteger(0);
        com.github.javaparser.resolution.TypeSolver delegate = new com.github.javaparser.resolution.TypeSolver() {
            private com.github.javaparser.resolution.TypeSolver parent;
            @Override public com.github.javaparser.resolution.TypeSolver getParent() { return parent; }
            @Override public void setParent(com.github.javaparser.resolution.TypeSolver parent) { this.parent = parent; }
            @Override public com.github.javaparser.resolution.model.SymbolReference<
                    com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
                calls.incrementAndGet();
                return solved3;
            }
            @Override public com.github.javaparser.resolution.model.SymbolReference<
                    com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration> tryToSolveTypeInModule(
                    String qm, String st) {
                return com.github.javaparser.resolution.model.SymbolReference.unsolved();
            }
        };
        TypeSolverSupport.CachingTypeSolver outer = new TypeSolverSupport.CachingTypeSolver(delegate, 8, 8);
        assertTrue(outer.tryToSolveType("com.acme.C").isSolved());
        assertEquals(1, calls.get());
        var posField = TypeSolverSupport.CachingTypeSolver.class.getDeclaredField("positiveCache");
        posField.setAccessible(true);
        java.util.Map<String, java.lang.ref.SoftReference<?>> posMap =
                (java.util.Map<String, java.lang.ref.SoftReference<?>>) posField.get(outer);
        posMap.get("com.acme.C").clear();

        assertTrue(outer.tryToSolveType("com.acme.C").isSolved(),
                "Cleared soft entry in CachingTypeSolver must re-solve as solved rather than turning into negative hit");
        assertEquals(2, calls.get());
    }

    @Test
    void facadeCacheAdapterEvictsOnlyWorkerTrackedRootsAndSuppressesUnsafeRotation() throws Exception {
        TypeSolverSupport.JavaParserFacadeCacheAdapter.verifyAvailableStrict();

        // Missing or incompatible facade field must fail strict verification
        assertThrows(IllegalStateException.class, () ->
                TypeSolverSupport.JavaParserFacadeCacheAdapter.resolveInstancesMapStrict(
                        DummyMissingFacade.class, "instances"));
        assertThrows(IllegalStateException.class, () ->
                TypeSolverSupport.JavaParserFacadeCacheAdapter.resolveInstancesMapStrict(
                        DummyWrongTypeFacade.class, "instances"));

        // Runtime path with incompatible field logs WARN once and suppresses rotation without throwing
        AtomicBoolean warned = new AtomicBoolean(false);
        AtomicBoolean suppressed = new AtomicBoolean(false);
        int evicted = TypeSolverSupport.JavaParserFacadeCacheAdapter.evictTrackedRootsSafely(
                DummyWrongTypeFacade.class, "instances", List.of(new Object()), warned, suppressed);
        assertEquals(0, evicted);
        assertTrue(warned.get());
        assertTrue(suppressed.get());

        // Real eviction removes only worker 1's facade entry while leaving concurrent worker 2 untouched
        Path p1 = tempDir.resolve("w1/src/main/java/com/w1/A.java");
        Path p2 = tempDir.resolve("w2/src/main/java/com/w2/B.java");
        Files.createDirectories(p1.getParent());
        Files.createDirectories(p2.getParent());
        Files.writeString(p1, "package com.w1;\npublic class A {}\n");
        Files.writeString(p2, "package com.w2;\npublic class B {}\n");

        var h1 = TypeSolverSupport.createStage2SolverHandle(
                Set.of(p1.getParent().getParent().getParent()), null, null, 16, new AtomicBoolean(), new AtomicBoolean());
        var h2 = TypeSolverSupport.createStage2SolverHandle(
                Set.of(p2.getParent().getParent().getParent()), null, null, 16, new AtomicBoolean(), new AtomicBoolean());
        try {
            assertTrue(h1.typeSolver().tryToSolveType("com.w1.A").isSolved());
            assertTrue(h2.typeSolver().tryToSolveType("com.w2.B").isSolved());

            java.util.Map<?, ?> instances = TypeSolverSupport.JavaParserFacadeCacheAdapter.resolveInstancesMapStrict(
                    com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade.class, "instances");
            assertTrue(instances.containsKey(h1.typeSolver()));
            assertTrue(instances.containsKey(h2.typeSolver()));

            h1.close();
            assertEquals(1, h1.getLastEvictionCount());
            assertFalse(instances.containsKey(h1.typeSolver()), "Closed worker root must be evicted from JavaParserFacade");
            assertTrue(instances.containsKey(h2.typeSolver()), "Concurrent worker root must remain untouched");
        } finally {
            h1.close();
            h2.close();
        }
    }

    private static final class DummyMissingFacade {
    }

    private static final class DummyWrongTypeFacade {
        @SuppressWarnings("unused")
        private static final String instances = "not-a-map";
    }
}
