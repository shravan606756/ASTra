package com.shravan.jcode_intelligence.service.impl;

import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
import com.shravan.jcode_intelligence.service.GitService;
import org.eclipse.jgit.api.CloneCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheCheckout;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.URIish;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Implementation of {@link GitService} leveraging Eclipse JGit for local repository operations.
 * <p>
 * Employs shallow cloning (depth 1, single branch, no tags) to dramatically accelerate repository
 * acquisition for AST parsing and vector indexing. Also manages repository lifecycles and fail-safe
 * cleanup on Windows and POSIX filesystems.
 */
@Service
public class GitServiceImpl implements GitService {

    private static final Pattern FULL_COMMIT_SHA = Pattern.compile("^[0-9a-fA-F]{40}([0-9a-fA-F]{24})?$");
    private static final Logger log = LoggerFactory.getLogger(GitServiceImpl.class);

    /**
     * {@inheritDoc}
     */
    @Override
    public Path cloneRepository(String gitUrl) throws IOException {
        return cloneRepository(gitUrl, null);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Configures JGit {@link CloneCommand} with:
     * <ul>
     *   <li>{@code .setDepth(1)}: limits commit history to the latest commit</li>
     *   <li>{@code .setCloneAllBranches(false)}: restricts acquisition to the target/default branch</li>
     *   <li>{@code .setNoTags()}: avoids fetching unneeded git tags</li>
     *   <li>{@code .setBranch(selectedRef)}: targets the resolved branch or release tag</li>
     *   <li>{@code .setBranchesToClone(List.of(selectedRef))}: restricts remote fetch refspecs strictly to
     *       the selected branch or release tag, avoiding downloading unrequested branch tips</li>
     * </ul>
     * If an error occurs during cloning (e.g. nonexistent branch or unreachable remote), any
     * partially created temporary directory is cleaned up immediately before re-throwing {@link IOException}.
     */
    @Override
    public Path cloneRepository(String gitUrl, String branch) throws IOException {
        Stage1Provenance.rejectEmbeddedCredentials(gitUrl);
        Path tempDir = Files.createTempDirectory("astra-repo-");
        return cloneRepository(gitUrl, branch, tempDir);
    }

    /**
     * Internal implementation of repository cloning into a designated target directory.
     *
     * @param gitUrl  the remote Git repository URL
     * @param branch  the target branch, tag, or {@code null}/blank for default branch
     * @param tempDir the destination directory for the clone
     * @return the destination directory
     * @throws IOException if cloning fails
     */
    public Path cloneRepository(String gitUrl, String branch, Path tempDir) throws IOException {
        Stage1Provenance.rejectEmbeddedCredentials(gitUrl);
        long startTime = System.currentTimeMillis();
        String branchDisplay = (branch != null && !branch.isBlank()) ? branch.trim() : "DEFAULT";
        try {
            log.info("Clone Started - URL: {}, Branch: {}, Directory: {}", gitUrl, branchDisplay, tempDir);

            // Step 1: Query remote refs via lsRemote to discover HEAD and available branches/tags
            java.util.Map<String, org.eclipse.jgit.lib.Ref> remoteRefs = Git.lsRemoteRepository()
                    .setRemote(gitUrl)
                    .callAsMap();

            // Step 2: Resolve the target ref (branch or tag) to clone
            String selectedRef = resolveTargetRef(remoteRefs, branch, gitUrl);

            CloneCommand cloneCommand = Git.cloneRepository()
                    .setURI(gitUrl)
                    .setDirectory(tempDir.toFile())
                    .setDepth(1)
                    .setCloneAllBranches(false)
                    .setNoTags()
                    .setBranch(selectedRef)
                    .setBranchesToClone(java.util.Collections.singletonList(selectedRef));

            try (Git git = cloneCommand.call()) {
                // Ensure JGit repository handle is closed immediately
            }

            long duration = System.currentTimeMillis() - startTime;
            log.info("Clone Completed - URL: {}, Branch: {}, Elapsed Time: {} ms", gitUrl, branchDisplay, duration);
            return tempDir;
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            log.error("Clone Failed - URL: {}, Branch: {}, Elapsed Time: {} ms, Error: {}",
                    gitUrl, branchDisplay, duration, e.getMessage());
            cleanupRepository(tempDir);
            String branchInfo = (branch != null && !branch.isBlank()) ? " (branch: " + branch.trim() + ")" : "";
            throw new IOException("Failed to clone git repository: " + gitUrl + branchInfo, e);
        }
    }

    @Override
    public Path cloneRepositoryAtCommit(String gitUrl, String branch, String commitSha) throws IOException {
        String sha = commitSha == null ? "" : commitSha.trim();
        if (!FULL_COMMIT_SHA.matcher(sha).matches()) {
            throw new IllegalArgumentException("Commit SHA must contain exactly 40 or 64 hexadecimal characters.");
        }
        sha = sha.toLowerCase(Locale.ROOT);
        Stage1Provenance.rejectEmbeddedCredentials(gitUrl);
        if (!ObjectId.isId(sha)) {
            throw new IOException("The bundled JGit transport does not support SHA-256 repository checkout.");
        }

        Path tempDir = Files.createTempDirectory("astra-repo-");
        boolean complete = false;
        try {
            try {
                try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
                    git.remoteAdd().setName("origin").setUri(new URIish(gitUrl)).call();
                    fetchExactCommit(git, sha);
                    checkoutExactCommit(git, sha);
                }
            } catch (TransportException e) {
                if (!exactFetchRejected(e)) {
                    throw e;
                }
                log.info("Exact shallow fetch unavailable for commit {}; fetching selected ref history", sha);
                cleanupRepository(tempDir, true);
                if (Files.exists(tempDir)) {
                    throw new IOException("Could not clean temporary checkout before fetching branch history", e);
                }
                tempDir = Files.createTempDirectory("astra-repo-");
                try {
                    Map<String, Ref> remoteRefs = Git.lsRemoteRepository().setRemote(gitUrl).callAsMap();
                    String selectedRef = resolveTargetRef(remoteRefs, branch, gitUrl);
                    try (Git git = Git.cloneRepository().setURI(gitUrl).setDirectory(tempDir.toFile())
                            .setCloneAllBranches(false).setNoTags().setNoCheckout(true)
                            .setBranch(selectedRef).setBranchesToClone(List.of(selectedRef)).call()) {
                        checkoutExactCommit(git, sha);
                    }
                } catch (GitAPIException | IOException fallbackFailure) {
                    fallbackFailure.addSuppressed(e);
                    throw fallbackFailure;
                }
            }
            complete = true;
            return tempDir;
        } catch (GitAPIException | JGitInternalException | URISyntaxException | IOException e) {
            throw new IOException("Failed to check out Git commit " + sha + " from " + gitUrl, e);
        } finally {
            if (!complete) {
                cleanupRepository(tempDir, true);
            }
        }
    }

    void fetchExactCommit(Git git, String sha) throws GitAPIException {
        git.fetch().setRemote("origin").setRefSpecs(sha).setDepth(1).setTagOpt(TagOpt.NO_TAGS).call();
    }

    private static void checkoutExactCommit(Git git, String sha) throws IOException {
        Repository repo = git.getRepository();
        ObjectId expected = ObjectId.fromString(sha);
        try (RevWalk walk = new RevWalk(repo)) {
            // Parse the object ID directly so branch names or tag peeling cannot redirect it.
            RevCommit commit = walk.parseCommit(expected);
            if (!expected.equals(commit.getId())) {
                throw new IOException("Object " + sha + " is not a commit");
            }
            DirCache index = repo.lockDirCache();
            try {
                // Populate the fresh index from one tree, even after a no-checkout clone.
                new DirCacheCheckout(repo, index, commit.getTree()).checkout();
            } finally {
                index.unlock();
            }
        }
        RefUpdate update = repo.updateRef(Constants.HEAD, true);
        update.setNewObjectId(expected);
        update.forceUpdate();
        Ref head = repo.exactRef(Constants.HEAD);
        if (head == null || head.isSymbolic() || !expected.equals(head.getObjectId())) {
            throw new IOException("Git checkout did not produce detached HEAD at " + sha);
        }
    }

    private static boolean exactFetchRejected(TransportException failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 32; cause = cause.getCause(), depth++) {
            String message = cause.getMessage();
            if (message == null) {
                continue;
            }
            String lower = message.toLowerCase(Locale.ROOT);
            if (lower.contains("not our ref")
                    || lower.contains("unadvertised object")
                    || lower.contains("allowreachablesha1inwant")
                    || lower.contains("allowanysha1inwant")
                    || lower.contains("server does not allow request")
                    || lower.contains("server does not support shallow")
                    || (lower.contains("want ") && lower.contains(" not valid"))) {
                return true;
            }
        }
        return false;
    }

    String resolveTargetRef(java.util.Map<String, org.eclipse.jgit.lib.Ref> remoteRefs,
                                    String branch,
                                    String gitUrl) throws IOException {
        if (remoteRefs == null || remoteRefs.isEmpty()) {
            throw new IOException("Remote repository has no refs available: " + gitUrl);
        }

        if (branch == null || branch.isBlank()) {
            // Default branch request: resolve remote HEAD
            org.eclipse.jgit.lib.Ref headRef = remoteRefs.get("HEAD");
            if (headRef != null) {
                if (headRef.isSymbolic()) {
                    return headRef.getTarget().getName();
                }
                // If HEAD is direct ObjectId, find the matching branch ref
                for (java.util.Map.Entry<String, org.eclipse.jgit.lib.Ref> entry : remoteRefs.entrySet()) {
                    if (entry.getKey().startsWith("refs/heads/")
                            && entry.getValue().getObjectId() != null
                            && entry.getValue().getObjectId().equals(headRef.getObjectId())) {
                        return entry.getKey();
                    }
                }
            }
            return "refs/heads/main";
        }

        String trimmed = branch.trim();

        // Check if already a full ref name
        if (remoteRefs.containsKey(trimmed)) {
            return trimmed;
        }

        // Check branch: refs/heads/<trimmed>
        String branchRef = "refs/heads/" + trimmed;
        if (remoteRefs.containsKey(branchRef)) {
            return branchRef;
        }

        // Check release tag: refs/tags/<trimmed>
        String tagRef = "refs/tags/" + trimmed;
        if (remoteRefs.containsKey(tagRef)) {
            return tagRef;
        }

        // If not found in lsRemote, return branchRef so JGit triggers appropriate ref-not-found error
        return branchRef;
    }

    @Override
    public GitOriginMetadata resolveRepositoryOrigin(Path directory) {
        return inspectGitOrigin(directory);
    }

    @Override
    public GitWorktreeStatus resolveWorktreeStatus(Path directory) {
        return inspectGitWorktreeStatus(directory);
    }

    /**
     * Best-effort inspection of checked-out branch and HEAD commit SHA when {@code directory}
     * itself contains a Git metadata entry ({@code .git}). Closed cleanly for Windows safety.
     */
    public static GitOriginMetadata inspectGitOrigin(Path directory) {
        GitWorktreeStatus status = inspectGitWorktreeStatus(directory, false);
        return new GitOriginMetadata(status.gitBranch(), status.commitSha());
    }

    /**
     * Inspects checked-out branch, HEAD commit SHA, and whether the Git working tree has
     * uncommitted modifications or untracked files.
     */
    public static GitWorktreeStatus inspectGitWorktreeStatus(Path directory) {
        return inspectGitWorktreeStatus(directory, true);
    }

    private static GitWorktreeStatus inspectGitWorktreeStatus(Path directory, boolean checkDirty) {
        if (directory == null || !Files.isDirectory(directory)) {
            return GitWorktreeStatus.unknown();
        }
        Path gitMarker = directory.resolve(".git");
        if (!Files.exists(gitMarker)) {
            return GitWorktreeStatus.unknown();
        }
        try (Repository repo = new FileRepositoryBuilder()
                .setWorkTree(directory.toFile())
                .setMustExist(true)
                .build()) {
            ObjectId headId = repo.resolve(Constants.HEAD);
            String commitSha = headId != null ? headId.getName() : null;
            Ref headRef = repo.exactRef(Constants.HEAD);
            String branch = null;
            if (headRef != null && headRef.isSymbolic() && headRef.getTarget() != null) {
                branch = Repository.shortenRefName(headRef.getTarget().getName());
            }
            boolean dirty = false;
            if (checkDirty) {
                try (Git git = new Git(repo)) {
                    Status st = git.status().call();
                    dirty = !st.isClean();
                }
            }
            return new GitWorktreeStatus(branch, commitSha, dirty);
        } catch (Exception e) {
            log.debug("Unable to inspect Git metadata for '{}': {}", directory, e.getMessage());
            return GitWorktreeStatus.unknown();
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Performs a recursive walk across the target directory, marking each file writable before
     * deletion to avoid access violations on read-only git index / pack files (especially on Windows).
     */
    @Override
    public void cleanupRepository(Path directory) {
        cleanupRepository(directory, false);
    }

    @Override
    public void cleanupRepository(Path directory, boolean quiet) {
        if (directory != null && Files.exists(directory)) {
            String repoName = directory.getFileName() != null ? directory.getFileName().toString() : "unknown";
            if (!quiet) {
                log.info("\n=========================================================\n" +
                         "Git Repository Cleanup\n\n" +
                         "Repository Id : {}\n" +
                         "Directory     : {}\n\n" +
                         "Cleanup Started...", repoName, directory);
            }

            long startTime = System.currentTimeMillis();
            try {
                java.nio.file.Files.walkFileTree(directory, new java.nio.file.SimpleFileVisitor<Path>() {
                    @Override
                    public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws java.io.IOException {
                        file.toFile().setWritable(true);
                        java.nio.file.Files.delete(file);
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                    @Override
                    public java.nio.file.FileVisitResult postVisitDirectory(Path dir, java.io.IOException exc) throws java.io.IOException {
                        dir.toFile().setWritable(true);
                        java.nio.file.Files.delete(dir);
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                });
                long duration = System.currentTimeMillis() - startTime;

                if (!quiet) {
                    log.info("\nCleanup Completed\n\n" +
                             "Elapsed Time : {} ms\n" +
                             "Status       : SUCCESS\n" +
                             "=========================================================", duration);
                }
            } catch (Exception e) {
                long duration = System.currentTimeMillis() - startTime;

                String exceptionName = e.getClass().getSimpleName();
                String lockedFile = e.getMessage(); // In AccessDeniedException, message is often the locked file

                if (quiet) {
                    log.warn("[STAGE-2 CLEANUP] Cleanup failed for dir='{}' elapsedMs={} error='{}: {}'",
                            directory, duration, exceptionName, lockedFile);
                } else {
                    log.error("\n=========================================================\n" +
                              "Git Repository Cleanup\n\n" +
                              "Status : FAILED\n\n" +
                              "Exception : {}\n\n" +
                              "Locked File:\n" +
                              "{}\n\n" +
                              "Elapsed Time : {} ms\n" +
                              "=========================================================", exceptionName, lockedFile, duration);
                }
            }
        }
    }
}

