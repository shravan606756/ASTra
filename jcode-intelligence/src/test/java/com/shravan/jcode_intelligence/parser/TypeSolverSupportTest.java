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
}
