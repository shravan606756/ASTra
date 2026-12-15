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
}
