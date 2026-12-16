package com.shravan.jcode_intelligence.parser;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TypeSolverSupportStreamingTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("forEachFileWithPerWorkerContext streams files with isolated per-thread WorkerContext and continues healthy files when per-file LinkageError is caught")
    void testStreamingWorkerIsolationAndPerFileLinkageHandling() throws IOException {
        Path srcRoot = tempDir.resolve("src/main/java");
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Path f = srcRoot.resolve("com/example/Item" + i + ".java");
            Files.createDirectories(f.getParent());
            Files.writeString(f,
                    "package com.example;\npublic class Item" + i + " { public int v() { return " + i + "; } }\n",
                    StandardCharsets.UTF_8);
            files.add(f);
        }

        Set<TypeSolverSupport.WorkerContext> distinctContexts = ConcurrentHashMap.newKeySet();
        Set<String> processedFiles = ConcurrentHashMap.newKeySet();
        AtomicInteger linkageErrors = new AtomicInteger(0);

        TypeSolverSupport.forEachFileWithPerWorkerContext(
                "stream-test",
                "repo-stream",
                files,
                4,
                () -> {
                    var solver = TypeSolverSupport.createTypeSolver(TypeSolverSupport.inferSourceRoots(tempDir, files));
                    var ctx = new TypeSolverSupport.WorkerContext(tempDir, solver, TypeSolverSupport.createJavaParser(solver));
                    distinctContexts.add(ctx);
                    return ctx;
                },
                (ctx, file) -> {
                    try {
                        if (file.getFileName().toString().equals("Item5.java")) {
                            throw new NoClassDefFoundError("javax/cache/annotation/MissingType");
                        }
                        var parsed = ctx.javaParser().parse(file);
                        assertTrue(parsed.isSuccessful());
                        processedFiles.add(file.getFileName().toString());
                    } catch (IOException ioe) {
                        throw new java.io.UncheckedIOException(ioe);
                    } catch (LinkageError le) {
                        linkageErrors.incrementAndGet();
                    }
                });

        int expectedMaxWorkers = Math.min(4, Math.min(files.size(), Math.max(1, Runtime.getRuntime().availableProcessors())));
        assertEquals(1, linkageErrors.get());
        assertEquals(11, processedFiles.size(), "All 11 healthy files must still complete");
        assertTrue(distinctContexts.size() >= 1 && distinctContexts.size() <= expectedMaxWorkers,
                "Expected bounded per-worker contexts matching CPU cap (" + expectedMaxWorkers + "), got: " + distinctContexts.size());
    }

    @Test
    @DisplayName("forEachFileWithPerWorkerContext isolates per-thread WorkerContext across parallel workers when multiple CPUs are available")
    void testParallelWorkerIsolationWhenMultipleCpusAvailable() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Runtime.getRuntime().availableProcessors() >= 2,
                "Requires at least 2 CPUs to exercise parallel worker threads");

        Path srcRoot = tempDir.resolve("parallel/src/main/java");
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Path f = srcRoot.resolve("com/example/ParallelItem" + i + ".java");
            Files.createDirectories(f.getParent());
            Files.writeString(f,
                    "package com.example;\npublic class ParallelItem" + i + " {}\n",
                    StandardCharsets.UTF_8);
            files.add(f);
        }

        Set<TypeSolverSupport.WorkerContext> distinctContexts = ConcurrentHashMap.newKeySet();
        Set<Long> workerThreadIds = ConcurrentHashMap.newKeySet();

        TypeSolverSupport.forEachFileWithPerWorkerContext(
                "parallel-isolation-test",
                "repo-parallel",
                files,
                4,
                () -> {
                    var solver = TypeSolverSupport.createTypeSolver(TypeSolverSupport.inferSourceRoots(tempDir.resolve("parallel"), files));
                    var ctx = new TypeSolverSupport.WorkerContext(tempDir.resolve("parallel"), solver, TypeSolverSupport.createJavaParser(solver));
                    distinctContexts.add(ctx);
                    return ctx;
                },
                (ctx, file) -> {
                    workerThreadIds.add(Thread.currentThread().threadId());
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });

        int expectedMaxWorkers = Math.min(4, Math.min(files.size(), Runtime.getRuntime().availableProcessors()));
        assertTrue(distinctContexts.size() >= 2 && distinctContexts.size() <= expectedMaxWorkers,
                "Expected multiple per-worker contexts on multi-CPU host, got: " + distinctContexts.size());
        assertEquals(workerThreadIds.size(), distinctContexts.size(),
                "Each worker thread must receive exactly one isolated WorkerContext");
    }

    @Test
    @DisplayName("forEachFileWithPerWorkerContext cancels remaining queued files promptly on fatal error and propagates Error unmasked")
    void testFatalErrorCancelsWorkersAndPropagatesErrors() throws IOException {
        Path srcRoot = tempDir.resolve("cancel/src/main/java");
        List<Path> files = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Path f = srcRoot.resolve("com/example/F" + i + ".java");
            Files.createDirectories(f.getParent());
            Files.writeString(f, "package com.example;\npublic class F" + i + " {}\n", StandardCharsets.UTF_8);
            files.add(f);
        }

        AtomicInteger visited = new AtomicInteger(0);
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                TypeSolverSupport.forEachFileWithPerWorkerContext(
                        tempDir.resolve("cancel"),
                        files,
                        2,
                        (ctx, file) -> {
                            int n = visited.incrementAndGet();
                            if (n == 2) {
                                throw new IllegalStateException("fatal stop");
                            }
                            try {
                                Thread.sleep(25);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                        }));
        assertEquals("fatal stop", thrown.getMessage());
        assertTrue(visited.get() < 20, "Fatal error must abort queued files early instead of scanning all 20");

        Error err = assertThrows(AssertionError.class, () ->
                TypeSolverSupport.forEachFileWithPerWorkerContext(
                        tempDir.resolve("cancel"),
                        files,
                        4,
                        (ctx, file) -> {
                            throw new AssertionError("unmasked error");
                        }));
        assertEquals("unmasked error", err.getMessage());
    }
}
