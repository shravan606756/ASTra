package com.shravan.jcode_intelligence.service;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Service responsible for Git repository acquisition and lifecycle cleanup.
 * <p>
 * Implementations use shallow cloning (depth 1, single branch, no tags) to minimize
 * network transfer overhead, disk consumption, and acquisition latency during indexing.
 */
public interface GitService {

    /**
     * Lightweight source-origin metadata extracted from a Git checkout.
     */
    record GitOriginMetadata(String gitBranch, String commitSha) {
        public static GitOriginMetadata empty() {
            return new GitOriginMetadata(null, null);
        }
    }

    /**
     * Worktree metadata including resolved branch, HEAD commit SHA, and cleanliness flag.
     */
    record GitWorktreeStatus(String gitBranch, String commitSha, boolean dirty) {
        public static GitWorktreeStatus unknown() {
            return new GitWorktreeStatus(null, null, false);
        }
    }

    /**
     * Best-effort inspection of checked-out branch and HEAD commit SHA for a repository directory.
     */
    default GitOriginMetadata resolveRepositoryOrigin(Path directory) {
        return GitOriginMetadata.empty();
    }

    /**
     * Best-effort inspection of checked-out branch, HEAD commit SHA, and dirty worktree status.
     */
    default GitWorktreeStatus resolveWorktreeStatus(Path directory) {
        GitOriginMetadata origin = resolveRepositoryOrigin(directory);
        return new GitWorktreeStatus(
                origin != null ? origin.gitBranch() : null,
                origin != null ? origin.commitSha() : null,
                false);
    }

    /**
     * Performs a shallow clone of the remote repository's default branch (depth 1).
     *
     * @param gitUrl the remote Git repository URL (HTTPS or file URI)
     * @return the local {@link Path} to the temporary clone directory
     * @throws IOException if cloning fails or the repository cannot be accessed
     */
    default Path cloneRepository(String gitUrl) throws IOException {
        return cloneRepository(gitUrl, null);
    }

    /**
     * Performs a shallow clone (depth 1, single branch, no tags) of the remote repository
     * at the specified branch. If {@code branch} is null, empty, or blank, JGit clones the
     * remote's default branch (HEAD).
     *
     * @param gitUrl the remote Git repository URL (HTTPS or file URI)
     * @param branch the specific branch or ref to clone, or {@code null}/blank for default branch
     * @return the local {@link Path} to the temporary clone directory
     * @throws IOException if cloning fails (e.g. invalid URL, nonexistent branch)
     */
    Path cloneRepository(String gitUrl, String branch) throws IOException;

    /**
     * Checks out a full commit ID with detached HEAD. The branch identifies the history
     * to fetch if the remote refuses a direct request for the commit.
     *
     * @throws IllegalArgumentException if the commit ID is malformed
     * @throws IOException if the exact commit cannot be checked out
     */
    default Path cloneRepositoryAtCommit(String gitUrl, String branch, String commitSha) throws IOException {
        throw new IOException("Pinned Git checkout is unavailable in this Git service");
    }

    /**
     * Recursively and safely removes the specified repository directory from disk,
     * ensuring read-only attributes are cleared before file deletion.
     *
     * @param directory the path to the repository directory to clean up
     */
    void cleanupRepository(Path directory);

    /**
     * Recursively removes the specified repository directory, optionally suppressing the
     * multi-line banner log when callers emit their own single-line cleanup telemetry.
     *
     * @param directory the path to the repository directory to clean up
     * @param quiet     if {@code true}, suppresses the multi-line cleanup banner log
     */
    default void cleanupRepository(Path directory, boolean quiet) {
        cleanupRepository(directory);
    }
}

