package com.shravan.jcode_intelligence.service.impl;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class GitServiceImplTest {
    @TempDir
    Path tempDir;

    @Test
    void shallowCheckoutPinsOlderCommitAfterBranchAdvances() throws Exception {
        Remote remote = createRemote(true);
        GitServiceImpl service = new GitServiceImpl();
        Path checkout = service.cloneRepositoryAtCommit(remote.url(), "master",
                "  " + remote.firstCommit().toUpperCase(Locale.ROOT) + "  ");
        try {
            assertPinnedTree(remote, service, checkout);
            assertTrue(Files.isRegularFile(checkout.resolve(".git/shallow")));
        } finally {
            service.cleanupRepository(checkout, true);
        }
    }

    @Test
    void fetchesBranchHistoryWhenServerRejectsDirectSha() throws Exception {
        Remote remote = createRemote(false);
        GitServiceImpl service = spy(new GitServiceImpl() {
            @Override
            void fetchExactCommit(Git git, String sha) throws GitAPIException {
                // Native git with protocol.version=0 enforces allowReachableSHA1InWant=false locally
                // and emits the server-side unadvertised-object rejection cleanly.
                ProcessBuilder pb = new ProcessBuilder(
                        "git", "-C", git.getRepository().getWorkTree().toString(),
                        "-c", "protocol.version=0",
                        "fetch", "--depth=1", "--no-tags", "origin", sha);
                pb.redirectErrorStream(true);
                try {
                    Process proc = pb.start();
                    String output = new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    int exit = proc.waitFor();
                    if (exit != 0) {
                        throw new org.eclipse.jgit.api.errors.TransportException(output.trim());
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new org.eclipse.jgit.api.errors.TransportException("Interrupted native git fetch", ie);
                } catch (IOException ioe) {
                    throw new org.eclipse.jgit.api.errors.TransportException("Failed native git fetch", ioe);
                }
            }
        });
        Path checkout = service.cloneRepositoryAtCommit(remote.url(), "master", remote.firstCommit());
        try {
            assertPinnedTree(remote, service, checkout);
            verify(service).cleanupRepository(any(Path.class), eq(true));
            assertFalse(Files.exists(checkout.resolve(".git/shallow")));
        } finally {
            service.cleanupRepository(checkout, true);
        }
    }

    @Test
    void rejectsMalformedShaBeforeGitOrTempCheckout() {
        GitServiceImpl service = spy(new GitServiceImpl());
        for (String malformed : new String[]{"--upload-pack=malicious", "refs/heads/master", "", "a".repeat(41), null}) {
            // URL validation must not be reached, so the exception identifies the SHA.
            var failure = assertThrows(IllegalArgumentException.class, () ->
                    service.cloneRepositoryAtCommit("https://user:password@example.invalid/repo", "master", malformed));
            assertTrue(failure.getMessage().startsWith("Commit SHA"));
        }
        verify(service, never()).cleanupRepository(any(Path.class), anyBoolean());
    }

    @Test
    void nonexistentCommitCleansEveryTemporaryCheckout() throws Exception {
        Remote remote = createRemote(false);
        GitServiceImpl service = spy(new GitServiceImpl());
        var cleaned = org.mockito.ArgumentCaptor.forClass(Path.class);
        assertThrows(IOException.class, () ->
                service.cloneRepositoryAtCommit(remote.url(), "master", "f".repeat(40)));
        verify(service, atLeastOnce()).cleanupRepository(cleaned.capture(), eq(true));
        for (Path path : cleaned.getAllValues()) {
            assertFalse(Files.exists(path), () -> "Leaked temporary checkout " + path);
        }
    }

    @Test
    void nonRejectionTransportAndEofErrorsFailFastWithoutFullCloneFallback() throws Exception {
        Remote remote = createRemote(true);
        GitServiceImpl service = spy(new GitServiceImpl() {
            @Override
            void fetchExactCommit(Git git, String sha) throws GitAPIException {
                throw new org.eclipse.jgit.api.errors.TransportException(
                        "connection reset", new java.io.EOFException("Unexpected end of input"));
            }
        });
        assertThrows(IOException.class, () ->
                service.cloneRepositoryAtCommit(remote.url(), "master", remote.firstCommit()));
        verify(service, never()).resolveTargetRef(any(), any(), anyString());
        verify(service, times(1)).cleanupRepository(any(Path.class), eq(true));
    }

    private void assertPinnedTree(Remote remote, GitServiceImpl service, Path checkout) throws Exception {
        assertEquals(remote.firstCommit(), service.resolveRepositoryOrigin(checkout).commitSha());
        try (Git git = Git.open(checkout.toFile())) {
            assertFalse(git.getRepository().exactRef(Constants.HEAD).isSymbolic());
        }
        assertEquals("Commit A", Files.readString(checkout.resolve("version.txt")));
        assertEquals("Common to both commits", Files.readString(checkout.resolve("common.txt")));
    }

    private Remote createRemote(boolean allowDirectSha) throws Exception {
        Path bareDir = tempDir.resolve("remote.git");
        try (Git bare = Git.init().setBare(true).setInitialBranch("master").setDirectory(bareDir.toFile()).call()) {
            var config = bare.getRepository().getConfig();
            config.setBoolean("uploadpack", null, "allowReachableSHA1InWant", allowDirectSha);
            config.setBoolean("uploadpack", null, "allowAnySHA1InWant", allowDirectSha);
            config.save();
        }
        String url = bareDir.toUri().toString();
        Path source = tempDir.resolve("source");
        try (Git git = Git.init().setInitialBranch("master").setDirectory(source.toFile()).call()) {
            Files.writeString(source.resolve("common.txt"), "Common to both commits");
            git.add().addFilepattern("common.txt").call();
            String firstCommit = commit(git, source, "Commit A");
            commit(git, source, "Commit B");
            git.push().setRemote(url).add("refs/heads/master").call();
            return new Remote(url, firstCommit);
        }
    }

    private static String commit(Git git, Path source, String content) throws Exception {
        Files.writeString(source.resolve("version.txt"), content);
        git.add().addFilepattern("version.txt").call();
        return git.commit().setMessage(content)
                .setAuthor("Test", "test@example.invalid").setCommitter("Test", "test@example.invalid")
                .call().getName();
    }

    private record Remote(String url, String firstCommit) {}
}
