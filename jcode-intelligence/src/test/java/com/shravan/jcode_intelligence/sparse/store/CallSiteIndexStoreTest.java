package com.shravan.jcode_intelligence.sparse.store;

import com.shravan.jcode_intelligence.model.calls.CallKind;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import com.shravan.jcode_intelligence.model.calls.CallTarget;
import com.shravan.jcode_intelligence.service.calls.CallTargetParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CallSiteIndexStoreTest {

    @TempDir
    Path tempDir;

    private CallSiteIndexStore store;

    @BeforeEach
    void setUp() {
        store = new CallSiteIndexStore(tempDir.resolve("call-sites"));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    @DisplayName("Qualified and signature-filtered searches find callers hidden behind 300+ non-matching candidates and avoid false truncation")
    void testQualifiedAndSignaturePaginationAcrossNoise() throws Exception {
        String repoId = "repo-paginated";
        var session = store.stageGeneration(repoId, "g1", null, "rev1");
        List<CallSiteRecord> records = new ArrayList<>();

        // Populate 320 calls to NoiseType.execute(int) before any target callers
        for (int i = 0; i < 320; i++) {
            records.add(callRecord(
                    CallKind.METHOD_CALL,
                    repoId,
                    "src/Noise" + i + ".java",
                    i + 10,
                    "NoiseCaller" + i,
                    "run",
                    "noise.execute(" + i + ")",
                    "execute",
                    "com.noise.NoiseType",
                    "NoiseType",
                    List.of("int"),
                    List.of("int"),
                    false,
                    true
            ));
        }

        // Populate 20 wrong-overload calls on TargetOwner.execute(int) before valid TargetOwner.execute(String)
        for (int i = 0; i < 20; i++) {
            records.add(callRecord(
                    CallKind.METHOD_CALL,
                    repoId,
                    "src/WrongSig" + i + ".java",
                    i + 10,
                    "WrongSigCaller" + i,
                    "runInt",
                    "target.execute(" + i + ")",
                    "execute",
                    "com.example.TargetOwner",
                    "TargetOwner",
                    List.of("int"),
                    List.of("int"),
                    false,
                    true
            ));
        }

        // Add 3 target callers appearing at the very end of the index
        for (int i = 0; i < 3; i++) {
            records.add(callRecord(
                    CallKind.METHOD_CALL,
                    repoId,
                    "src/ValidCaller" + i + ".java",
                    50 + i,
                    "ValidCaller" + i,
                    "handle",
                    "target.execute(\"ok\")",
                    "execute",
                    "com.example.TargetOwner",
                    "TargetOwner",
                    List.of("String"),
                    List.of("java.lang.String"),
                    false,
                    true
            ));
        }

        // Same simple name in a different package (should be excluded by FQN query com.example.TargetOwner.execute)
        records.add(callRecord(
                CallKind.METHOD_CALL,
                repoId,
                "src/OtherPkgCaller.java",
                88,
                "OtherPkgCaller",
                "handle",
                "other.execute(\"x\")",
                "execute",
                "com.other.TargetOwner",
                "TargetOwner",
                List.of("String"),
                List.of("java.lang.String"),
                false,
                true
        ));

        store.addRecords(session, records);
        store.publishGeneration(session);

        // With maxResults=5, all 3 valid TargetOwner.execute(String) callers must be returned despite 340+ earlier hits
        CallTarget sigTarget = CallTargetParser.parse("com.example.TargetOwner.execute(String)");
        CallSiteIndexStore.SearchResult result = store.search(repoId, sigTarget, 5);
        assertEquals(3, result.confirmedCalls().size());
        assertFalse(result.truncated(), "Exact 3 matches <= bound 5 must not be marked truncated");
        assertTrue(result.confirmedCalls().stream().allMatch(r -> "com.example.TargetOwner".equals(r.calleeOwnerFqn())));

        // When fewer than available exact matches are requested (bound=2 for 3 matches), truncated must be true
        CallSiteIndexStore.SearchResult limited = store.search(repoId, sigTarget, 2);
        assertEquals(2, limited.confirmedCalls().size());
        assertTrue(limited.truncated(), "When additional exact matches exist beyond bound, truncated must be true");
    }

    @Test
    @DisplayName("Concrete subclass qualified search paginates supertype interface dispatch across 250+ noise hits and reports truncation accurately")
    void testSupertypeInterfaceDispatchPaginationAndTruncation() throws Exception {
        String repoId = "repo-supertype";
        var session = store.stageGeneration(repoId, "g1", null, "rev1");
        List<CallSiteRecord> records = new ArrayList<>();

        records.add(new CallSiteRecord(
                CallSiteRecord.ENTRY_TYPE_HIERARCHY,
                CallKind.TYPE_HIERARCHY,
                repoId,
                "g1",
                "rev1",
                "src/MongoStrategy.java",
                5, 5, 20,
                "com.example",
                "MongoStrategy",
                "MongoStrategy",
                "MongoStrategy",
                "com.example.MongoStrategy::CLASS",
                false,
                false,
                "MongoStrategy -> Strategy",
                "MongoStrategy",
                "com.example.MongoStrategy",
                "MongoStrategy",
                null,
                List.of(),
                List.of(),
                0,
                false,
                true,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                List.of("Strategy"),
                List.of("com.example.Strategy")
        ));

        // 260 unrelated execute calls before supertype interface dispatch callers
        for (int i = 0; i < 260; i++) {
            records.add(callRecord(
                    CallKind.METHOD_CALL,
                    repoId,
                    "src/Noise" + i + ".java",
                    10,
                    "Noise" + i,
                    "run",
                    "noise.execute()",
                    "execute",
                    "com.noise.Unrelated",
                    "Unrelated",
                    List.of(),
                    List.of(),
                    false,
                    true
            ));
        }

        // 4 interface calls via Strategy.execute()
        for (int i = 0; i < 4; i++) {
            records.add(callRecord(
                    CallKind.INTERFACE_CALL,
                    repoId,
                    "src/Worker" + i + ".java",
                    30 + i,
                    "Worker" + i,
                    "dispatch",
                    "strategy.execute()",
                    "execute",
                    "com.example.Strategy",
                    "Strategy",
                    List.of(),
                    List.of(),
                    true,
                    true
            ));
        }

        store.addRecords(session, records);
        store.publishGeneration(session);

        CallTarget mongoTarget = CallTargetParser.parse("com.example.MongoStrategy.execute");

        CallSiteIndexStore.SearchResult full = store.search(repoId, mongoTarget, 10);
        assertEquals(4, full.interfaceDispatchCandidates().size());
        assertFalse(full.truncated());

        CallSiteIndexStore.SearchResult capped = store.search(repoId, mongoTarget, 3);
        assertEquals(3, capped.interfaceDispatchCandidates().size());
        assertTrue(capped.truncated());
    }

    @Test
    @DisplayName("Linked manifest treats missing/null live sparse generation as GENERATION_MISMATCH while unlinked manifest remains READY")
    void testLinkedMissingSparseGenerationRejectedAndUnlinkedStaysReady() throws Exception {
        LuceneGenerationStore mockSparse = org.mockito.Mockito.mock(LuceneGenerationStore.class);
        CallSiteIndexStore linkedStore = new CallSiteIndexStore(tempDir.resolve("linked-cs"), mockSparse);
        try {
            // 1. Linked manifest (sparseGenerationId = "sparse-gen-1") with missing/null live sparse generation -> GENERATION_MISMATCH
            org.mockito.Mockito.when(mockSparse.getCurrentGeneration("linked-repo"))
                    .thenReturn(java.util.Optional.empty());
            org.mockito.Mockito.when(mockSparse.hasIndex("linked-repo")).thenReturn(false);
            org.mockito.Mockito.when(mockSparse.isGenerationReady("linked-repo")).thenReturn(false);

            var linkedSession = linkedStore.stageGeneration("linked-repo", "cs-1", "sparse-gen-1", "rev1");
            linkedStore.publishGeneration(linkedSession);

            CallSiteIndexStore.IndexInspection linkedInspection = linkedStore.inspectRepository("linked-repo");
            assertEquals(CallSiteIndexStore.IndexStatus.GENERATION_MISMATCH, linkedInspection.status());

            // 2. Deliberately unlinked manifest (sparseGenerationId = null) -> remains READY
            org.mockito.Mockito.when(mockSparse.getCurrentGeneration("unlinked-repo"))
                    .thenReturn(java.util.Optional.empty());
            var unlinkedSession = linkedStore.stageGeneration("unlinked-repo", "cs-2", null, "rev1");
            linkedStore.publishGeneration(unlinkedSession);

            CallSiteIndexStore.IndexInspection unlinkedInspection = linkedStore.inspectRepository("unlinked-repo");
            assertEquals(CallSiteIndexStore.IndexStatus.READY, unlinkedInspection.status());
        } finally {
            linkedStore.close();
        }
    }

    @Test
    @DisplayName("Reopening store retains previously active generation across publish so rollback succeeds")
    void testReopenedStoreRetainsPriorGenerationOnPublish() throws Exception {
        String repoId = "repo-reopen-retain";
        var g1 = store.stageGeneration(repoId, "g1", null, "rev1");
        store.addRecords(g1, List.of(callRecord(
                CallKind.METHOD_CALL, repoId, "src/A.java", 10, "A", "run",
                "b.ping()", "ping", "com.example.B", "B", List.of(), List.of(), false, true)));
        store.publishGeneration(g1);
        assertEquals("gen-g1", store.getCurrentGeneration(repoId).orElse(null));

        store.close();
        CallSiteIndexStore reopened = new CallSiteIndexStore(tempDir.resolve("call-sites"));
        try {
            var g2 = reopened.stageGeneration(repoId, "g2", null, "rev2");
            reopened.addRecords(g2, List.of(callRecord(
                    CallKind.METHOD_CALL, repoId, "src/A.java", 20, "A", "run",
                    "b.pong()", "pong", "com.example.B", "B", List.of(), List.of(), false, true)));
            reopened.publishGeneration(g2);

            Path repoDir = tempDir.resolve("call-sites").resolve(repoId);
            assertTrue(java.nio.file.Files.isDirectory(repoDir.resolve("gen-g1")),
                    "Previously active generation gen-g1 must be retained across restart");
            assertTrue(java.nio.file.Files.isDirectory(repoDir.resolve("gen-g2")));
            assertEquals("gen-g2", reopened.getCurrentGeneration(repoId).orElse(null));

            assertTrue(reopened.rollbackToGeneration(repoId, "gen-g1", "g2"));
            assertEquals("gen-g1", reopened.getCurrentGeneration(repoId).orElse(null));
            assertFalse(java.nio.file.Files.exists(repoDir.resolve("gen-g2")));
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("Qualified supertype dispatch expansion matches exact FQN ancestors and excludes unrelated simple-name types")
    void testQualifiedSupertypeDispatchIgnoresUnrelatedSameSimpleName() throws Exception {
        String repoId = "repo-supertype-fqn-isolation";
        var session = store.stageGeneration(repoId, "g1", null, "rev1");
        store.addRecords(session, List.of(
                new CallSiteRecord(
                        CallSiteRecord.ENTRY_TYPE_HIERARCHY,
                        CallKind.TYPE_HIERARCHY,
                        repoId, "g1", "rev1",
                        "src/MongoStrategy.java", 5, 5, 20,
                        "com.example", "MongoStrategy", "MongoStrategy", "MongoStrategy",
                        "com.example.MongoStrategy::CLASS", false, false,
                        "MongoStrategy -> Strategy", "MongoStrategy", "com.example.MongoStrategy", "MongoStrategy",
                        null, List.of(), List.of(), 0, false, true, null,
                        null, null, null, null, null, false,
                        List.of("Strategy"), List.of("com.example.Strategy")
                ),
                callRecord(
                        CallKind.INTERFACE_CALL, repoId, "src/ExpectedCaller.java", 30,
                        "ExpectedCaller", "runExpected", "strategy.execute()",
                        "execute", "com.example.Strategy", "Strategy",
                        List.of(), List.of(), true, true
                ),
                callRecord(
                        CallKind.INTERFACE_CALL, repoId, "src/UnrelatedCaller.java", 40,
                        "UnrelatedCaller", "runOther", "otherStrategy.execute()",
                        "execute", "com.other.Strategy", "Strategy",
                        List.of(), List.of(), true, true
                )
        ));
        store.publishGeneration(session);

        CallTarget mongoTarget = CallTargetParser.parse("com.example.MongoStrategy.execute");
        CallSiteIndexStore.SearchResult result = store.search(repoId, mongoTarget, 20);
        assertEquals(1, result.interfaceDispatchCandidates().size());
        assertEquals("com.example.Strategy", result.interfaceDispatchCandidates().get(0).calleeOwnerFqn());
    }

    @Test
    @DisplayName("readPriorGenerationOrThrow propagates unreadable CURRENT pointer I/O error instead of masquerading as empty")
    void testUnreadableCurrentPointerPropagatesException() throws Exception {
        String repoId = "repo-unreadable-current";
        var g1 = store.stageGeneration(repoId, "g1", null, "rev1");
        store.publishGeneration(g1);

        Path repoDir = tempDir.resolve("call-sites").resolve(repoId);
        Path currentFile = repoDir.resolve("CURRENT");
        // Replace CURRENT regular file with a directory to deterministically force IOException on Files.readString
        java.nio.file.Files.delete(currentFile);
        java.nio.file.Files.createDirectory(currentFile);

        assertThrows(java.io.IOException.class, () -> store.readPriorGenerationOrThrow(repoId));
        var g2 = store.stageGeneration(repoId, "g2", null, "rev2");
        assertThrows(java.io.IOException.class, () -> store.publishGeneration(g2));
        store.discardGeneration(g2);
        assertTrue(java.nio.file.Files.isDirectory(repoDir.resolve("gen-g1")),
                "Failed CURRENT read must abort publish before deleting prior generation");
    }

    @Test
    @DisplayName("rollbackToGeneration returns true when CURRENT is restored even if failed generation cleanup hits an error")
    void testRollbackRestoresCurrentEvenWhenFailedGenerationCleanupBlocked() throws Exception {
        String repoId = "repo-rollback-cleanup-warn";
        var g1 = store.stageGeneration(repoId, "g1", null, "rev1");
        store.publishGeneration(g1);
        var g2 = store.stageGeneration(repoId, "g2", null, "rev2");
        store.publishGeneration(g2);

        Path g2Dir = tempDir.resolve("call-sites").resolve(repoId).resolve("gen-g2");
        // Make g2 directory non-writable/non-removable on POSIX only if supported, skip cleanly if running as root
        boolean readOnlyApplied = g2Dir.toFile().setWritable(false);
        try {
            boolean restored = store.rollbackToGeneration(repoId, "gen-g1", "g2");
            assertTrue(restored, "Restoring CURRENT to gen-g1 must still report true");
            assertEquals("gen-g1", store.getCurrentGeneration(repoId).orElse(null));
        } finally {
            if (readOnlyApplied) {
                g2Dir.toFile().setWritable(true);
            }
        }
    }

    @Test
    @DisplayName("Concurrent search leases the inspected reader generation safely across concurrent publish invalidations")
    void testConcurrentSearchAndPublishReaderLeaseSafety() throws Exception {
        String repoId = "repo-concurrent-lease";
        var g1 = store.stageGeneration(repoId, "g1", null, "rev1");
        store.addRecords(g1, List.of(callRecord(
                CallKind.METHOD_CALL, repoId, "src/A.java", 10, "A", "run",
                "b.ping()", "ping", "com.example.B", "B", List.of(), List.of(), false, true)));
        store.publishGeneration(g1);

        CallTarget target = CallTargetParser.parse("com.example.B.ping");
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.List<java.util.concurrent.Future<?>> readerFutures = new ArrayList<>();
        try {
            for (int t = 0; t < 3; t++) {
                readerFutures.add(pool.submit(() -> {
                    while (running.get()) {
                        CallSiteIndexStore.SearchResult sr = store.search(repoId, target, 10);
                        assertEquals(CallSiteIndexStore.IndexStatus.READY, sr.inspection().status(),
                                () -> "Expected READY during concurrent publish, got: " + sr.inspection().message());
                        assertFalse(sr.confirmedCalls().isEmpty());
                    }
                    return null;
                }));
            }
            for (int gen = 2; gen <= 10; gen++) {
                var next = store.stageGeneration(repoId, "g" + gen, null, "rev" + gen);
                store.addRecords(next, List.of(callRecord(
                        CallKind.METHOD_CALL, repoId, "src/A.java", gen * 10, "A", "run",
                        "b.ping()", "ping", "com.example.B", "B", List.of(), List.of(), false, true)));
                store.publishGeneration(next);
            }
            running.set(false);
            for (var f : readerFutures) {
                f.get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            running.set(false);
            pool.shutdownNow();
        }
    }

    private static CallSiteRecord callRecord(CallKind kind,
                                             String repoId,
                                             String filePath,
                                             int line,
                                             String callerClass,
                                             String callerMethod,
                                             String snippet,
                                             String calleeName,
                                             String calleeOwnerFqn,
                                             String calleeOwnerSimple,
                                             List<String> paramSimple,
                                             List<String> paramFqn,
                                             boolean interfaceTarget,
                                             boolean resolved) {
        return new CallSiteRecord(
                CallSiteRecord.ENTRY_CALL_SITE,
                kind,
                repoId,
                "g1",
                "rev1",
                filePath,
                line,
                line - 2,
                line + 2,
                "com.example",
                callerClass,
                callerMethod,
                callerMethod + "()",
                "com.example." + callerClass + "::METHOD::" + callerMethod + "()",
                false,
                false,
                snippet,
                calleeName,
                calleeOwnerFqn,
                calleeOwnerSimple,
                calleeName + "(" + String.join(", ", paramSimple) + ")",
                paramSimple,
                paramFqn,
                paramSimple.size(),
                interfaceTarget,
                resolved,
                null,
                "target",
                calleeOwnerSimple,
                calleeOwnerFqn,
                null,
                null,
                false,
                List.of(),
                List.of()
        );
    }

    @Test
    @DisplayName("Blank manifestSparseGen with non-blank live sparse generation returns GENERATION_MISMATCH")
    void testBlankManifestSparseGenWithLiveSparseReturnsGenerationMismatch() throws Exception {
        LuceneGenerationStore mockSparse = org.mockito.Mockito.mock(LuceneGenerationStore.class);
        CallSiteIndexStore linkedStore = new CallSiteIndexStore(tempDir.resolve("blank-manifest-cs"), mockSparse);
        try {
            org.mockito.Mockito.when(mockSparse.getCurrentGeneration("repo-live-sparse"))
                    .thenReturn(java.util.Optional.of("sparse-live-1"));
            org.mockito.Mockito.when(mockSparse.hasIndex("repo-live-sparse")).thenReturn(true);
            org.mockito.Mockito.when(mockSparse.isGenerationReady("repo-live-1")).thenReturn(false);

            var unlinkedSession = linkedStore.stageGeneration("repo-live-sparse", "cs-unlinked", null, "rev1");
            linkedStore.publishGeneration(unlinkedSession);

            CallSiteIndexStore.IndexInspection inspection = linkedStore.inspectRepository("repo-live-sparse");
            assertEquals(CallSiteIndexStore.IndexStatus.GENERATION_MISMATCH, inspection.status(),
                    "Blank manifestSparseGen must be rejected as GENERATION_MISMATCH when live sparse generation is non-blank");
        } finally {
            linkedStore.close();
        }
    }

    @Test
    @DisplayName("sweepOrphanedStagingDirs deletes abandoned stage-* dirs across repos without touching gen-* or CURRENT")
    void testSweepOrphanedStagingDirsPreservesLiveGenerationsAndCurrent() throws Exception {
        Path csRoot = tempDir.resolve("sweep-cs");
        CallSiteIndexStore csStore = new CallSiteIndexStore(csRoot);
        try {
            var session = csStore.stageGeneration("repo-sweep-1", "g1", "sparse-1", "rev1");
            csStore.addRecords(session, List.of(callRecord(
                    CallKind.METHOD_CALL, "repo-sweep-1", "src/A.java", 10, "A", "run",
                    "b.ping()", "ping", "com.example.B", "B", List.of(), List.of(), false, true)));
            csStore.publishGeneration(session);

            Path staleStage1 = csRoot.resolve("repo-sweep-1").resolve("stage-crashed-1");
            Path staleStage2 = csRoot.resolve("repo-sweep-2").resolve("stage-crashed-2");
            java.nio.file.Files.createDirectories(staleStage1);
            java.nio.file.Files.writeString(staleStage1.resolve("segments_1"), "partial");
            java.nio.file.Files.createDirectories(staleStage2);
            java.nio.file.Files.writeString(staleStage2.resolve("write.lock"), "");

            int swept = csStore.sweepOrphanedStagingDirs();
            assertEquals(2, swept);
            assertFalse(java.nio.file.Files.exists(staleStage1));
            assertFalse(java.nio.file.Files.exists(staleStage2));
            assertTrue(java.nio.file.Files.isDirectory(csRoot.resolve("repo-sweep-1").resolve("gen-g1")));
            assertTrue(java.nio.file.Files.exists(csRoot.resolve("repo-sweep-1").resolve("CURRENT")));
            assertEquals(CallSiteIndexStore.IndexStatus.READY, csStore.inspectRepository("repo-sweep-1").status());
        } finally {
            csStore.close();
        }
    }

    @Test
    @DisplayName("Concurrent addRecords vs discardGeneration and publishGeneration never triggers Lucene AlreadyClosedException")
    void testConcurrentAddRecordsVsDiscardAndPublishNeverThrowsAlreadyClosed() throws Exception {
        for (boolean testPublish : new boolean[]{false, true}) {
            String repoId = testPublish ? "repo-rw-publish" : "repo-rw-discard";
            var session = store.stageGeneration(repoId, "g-rw", "sparse-rw", "rev1");
            List<CallSiteRecord> batch = List.of(callRecord(
                    CallKind.METHOD_CALL, repoId, "src/A.java", 10, "A", "run",
                    "b.ping()", "ping", "com.example.B", "B", List.of(), List.of(), false, true));

            java.util.concurrent.CountDownLatch writingStarted = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<Throwable> unexpectedError = new java.util.concurrent.atomic.AtomicReference<>();

            Thread writer = new Thread(() -> {
                try {
                    for (int i = 0; i < 400 && !Thread.currentThread().isInterrupted(); i++) {
                        store.addRecords(session, batch);
                        writingStarted.countDown();
                    }
                } catch (org.apache.lucene.store.AlreadyClosedException ace) {
                    unexpectedError.set(ace);
                } catch (IllegalStateException expectedClosed) {
                    // Clean post-close fence rejection
                } catch (Throwable t) {
                    unexpectedError.set(t);
                }
            }, "callsite-writer-" + repoId);
            try {
                writer.start();
                assertTrue(writingStarted.await(5, java.util.concurrent.TimeUnit.SECONDS),
                        "Writer thread did not start adding records in time");
                java.util.concurrent.CompletableFuture<Void> closeFuture =
                        java.util.concurrent.CompletableFuture.runAsync(() -> {
                            try {
                                if (testPublish) {
                                    store.publishGeneration(session);
                                } else {
                                    store.discardGeneration(session);
                                }
                            } catch (Exception e) {
                                throw new java.util.concurrent.CompletionException(e);
                            }
                        });
                closeFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
                writer.join(5000);
                assertFalse(writer.isAlive(),
                        "Writer thread did not terminate within 5s after session close");
                assertNull(unexpectedError.get(),
                        "Concurrent addRecords must never throw AlreadyClosedException: " + unexpectedError.get());
            } finally {
                if (writer.isAlive()) {
                    writer.interrupt();
                    writer.join(1000);
                }
                store.discardGeneration(session);
            }
        }
    }

    @Test
    @DisplayName("stageGeneration acquires repo lock before creating stage-* dir so concurrent sweepOrphanedStagingDirs never deletes active staging")
    void testConcurrentStageGenerationVsSweepNeverDeletesActiveStagingDir() throws Exception {
        String repoId = "repo-stage-sweep-race";
        java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();

        Thread sweeper = new Thread(() -> {
            try {
                assertTrue(startGate.await(5, java.util.concurrent.TimeUnit.SECONDS));
                for (int i = 0; i < 30; i++) {
                    store.sweepOrphanedStagingDirs();
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "callsite-sweeper-race");

        sweeper.start();
        startGate.countDown();
        try {
            for (int i = 0; i < 15; i++) {
                var session = store.stageGeneration(repoId, "g-race-" + i, "sparse-" + i, "rev1");
                store.addRecords(session, List.of(callRecord(
                        CallKind.METHOD_CALL, repoId, "src/A.java", 10 + i, "A", "run",
                        "b.ping()", "ping", "com.example.B", "B", List.of(), List.of(), false, true)));
                store.publishGeneration(session);
            }
            sweeper.join(5000);
            assertFalse(sweeper.isAlive(), "Sweeper thread must finish within 5s");
            assertNull(failure.get());
            assertEquals(CallSiteIndexStore.IndexStatus.READY, store.inspectRepository(repoId).status());
        } finally {
            if (sweeper.isAlive()) {
                sweeper.interrupt();
                sweeper.join(1000);
            }
        }
    }

    @Test
    @DisplayName("Concurrent inspectRepository and search stay READY across rapid publishes deleting superseded generations")
    void testConcurrentInspectAndSearchAcrossRapidGenerationEvictionsNeverReturnsLookupFailed() throws Exception {
        String repoId = "repo-rapid-eviction-lease";
        var initial = store.stageGeneration(repoId, "g0", null, "rev0");
        store.addRecords(initial, List.of(callRecord(
                CallKind.METHOD_CALL, repoId, "src/A.java", 1, "A", "run",
                "b.ping()", "ping", "com.example.B", "B", List.of(), List.of(), false, true)));
        store.publishGeneration(initial);

        CallTarget target = CallTargetParser.parse("com.example.B.ping");
        java.util.concurrent.ExecutorService readers = java.util.concurrent.Executors.newFixedThreadPool(4);
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.CountDownLatch readersStarted = new java.util.concurrent.CountDownLatch(4);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                boolean inspectOnly = (i % 2 == 0);
                futures.add(readers.submit(() -> {
                    readersStarted.countDown();
                    while (running.get()) {
                        if (inspectOnly) {
                            var inspection = store.inspectRepository(repoId);
                            assertEquals(CallSiteIndexStore.IndexStatus.READY, inspection.status(),
                                    () -> "Unexpected inspectRepository status: " + inspection.message());
                        } else {
                            var result = store.search(repoId, target, 5);
                            assertEquals(CallSiteIndexStore.IndexStatus.READY, result.inspection().status(),
                                    () -> "Unexpected search status: " + result.inspection().message());
                            assertFalse(result.confirmedCalls().isEmpty());
                        }
                    }
                    return null;
                }));
            }
            assertTrue(readersStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            for (int gen = 1; gen <= 15; gen++) {
                var next = store.stageGeneration(repoId, "g" + gen, null, "rev" + gen);
                store.addRecords(next, List.of(callRecord(
                        CallKind.METHOD_CALL, repoId, "src/A.java", gen * 10, "A", "run",
                        "b.ping()", "ping", "com.example.B", "B", List.of(), List.of(), false, true)));
                store.publishGeneration(next);
            }
            running.set(false);
            for (var f : futures) {
                f.get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            running.set(false);
            readers.shutdownNow();
        }
    }
}
