package com.shravan.astra.model.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.dto.response.RepositoryStatsDTO;

import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Registry of the three official ASTra benchmark repositories, dynamically reading question counts
 * and pinned revisions from classpath suites and matching local indexed repositories via normalized
 * Git remote slugs with pinned revision SHA fallback.
 */
public final class OfficialBenchmarkRegistry {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<OfficialSuiteDefinition> DEFINITIONS = List.of(
            new OfficialSuiteDefinition("JavaParser", "javaparser/javaparser",
                    "javaparser-graph-rag.json", "javaparser-graph-rag"),
            new OfficialSuiteDefinition("Resilience4j", "resilience4j/resilience4j",
                    "resilience4j-graph-rag.json", "resilience4j-graph-rag"),
            new OfficialSuiteDefinition("Ghidra", "NationalSecurityAgency/ghidra",
                    "ghidra-graph-rag.json", "ghidra-graph-rag")
    );

    private static volatile List<OfficialBenchmarkSuite> cachedSuites;

    private OfficialBenchmarkRegistry() {
    }

    private record OfficialSuiteDefinition(
            String displayName,
            String gitSlug,
            String suiteFile,
            String suiteName
    ) {}

    /**
     * Metadata for one official benchmark repository derived from its classpath suite JSON.
     */
    public record OfficialBenchmarkSuite(
            String displayName,
            String gitSlug,
            String suiteFile,
            String suiteName,
            int questionCount,
            String pinnedRevision
    ) {}

    /**
     * Matched local index candidate tied to an official benchmark suite.
     */
    public record MatchedLocalIndex(
            String repositoryId,
            RepositoryStatsDTO stats,
            MatchSource matchSource
    ) {
        public enum MatchSource {
            REMOTE_SLUG,
            REVISION_SHA
        }

        public String shortCommitSha() {
            String sha = stats != null ? stats.getCommitSha() : null;
            if (sha == null || sha.isBlank()) {
                return "unknown";
            }
            String trimmed = sha.trim();
            return trimmed.length() > 7 ? trimmed.substring(0, 7) : trimmed;
        }

        public String graphStatusLabel() {
            String status = stats != null ? stats.getEnrichmentStatus() : null;
            return (status != null && !status.isBlank()) ? status.trim().toUpperCase(Locale.ROOT) : "UNKNOWN";
        }
    }

    /**
     * Returns the three official benchmark suites with question counts and pinned revisions read
     * from classpath resources.
     */
    public static List<OfficialBenchmarkSuite> officialSuites() {
        List<OfficialBenchmarkSuite> existing = cachedSuites;
        if (existing != null) {
            return existing;
        }
        List<OfficialBenchmarkSuite> resolved = new ArrayList<>(DEFINITIONS.size());
        for (OfficialSuiteDefinition def : DEFINITIONS) {
            resolved.add(loadSuiteMetadata(def));
        }
        List<OfficialBenchmarkSuite> immutable = List.copyOf(resolved);
        cachedSuites = immutable;
        return immutable;
    }

    private static OfficialBenchmarkSuite loadSuiteMetadata(OfficialSuiteDefinition def) {
        String resourcePath = "/benchmarks/" + def.suiteFile();
        try (InputStream is = OfficialBenchmarkRegistry.class.getResourceAsStream(resourcePath)) {
            if (is != null) {
                JsonNode root = MAPPER.readTree(is);
                int count = root.path("queries").isArray() ? root.path("queries").size() : 0;
                String revision = root.path("sourceRevision").asText(null);
                if (revision != null && revision.isBlank()) {
                    revision = null;
                }
                return new OfficialBenchmarkSuite(
                        def.displayName(), def.gitSlug(), def.suiteFile(), def.suiteName(), count, revision);
            }
        } catch (Exception ignored) {
            // Fall through to zero/null metadata if resource is unavailable
        }
        return new OfficialBenchmarkSuite(
                def.displayName(), def.gitSlug(), def.suiteFile(), def.suiteName(), 0, null);
    }

    /**
     * Normalizes a Git remote URL or slug to lower-case {@code owner/repo} form, stripping protocol,
     * host, SSH user, trailing slashes, and {@code .git}. Returns {@code null} for local paths.
     */
    public static String normalizeGitSlug(String rawLocation) {
        if (rawLocation == null || rawLocation.isBlank()) {
            return null;
        }
        String value = rawLocation.trim();
        // SCP-like SSH remote: git@github.com:owner/repo.git
        if (!value.contains("://") && value.contains(":") && value.indexOf('@') >= 0) {
            int at = value.indexOf('@');
            int colon = value.indexOf(':', at);
            if (colon > at && colon + 1 < value.length()) {
                value = value.substring(colon + 1);
                return cleanOwnerRepoPath(value);
            }
        }
        // Standard URL: https://github.com/owner/repo.git, ssh://git@github.com/owner/repo
        if (value.contains("://")) {
            try {
                URI uri = URI.create(value);
                if ("file".equalsIgnoreCase(uri.getScheme())) {
                    return null;
                }
                String path = uri.getPath();
                return cleanOwnerRepoPath(path);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        // Windows drive path (C:\...) or POSIX absolute/relative path (/..., ./..., ../...) is not a remote slug
        if (value.startsWith("/") || value.startsWith("\\") || value.startsWith(".")
                || value.contains("\\") || (value.length() >= 2 && value.charAt(1) == ':')) {
            return null;
        }
        return cleanOwnerRepoPath(value);
    }

    private static String cleanOwnerRepoPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String cleaned = rawPath.trim();
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.toLowerCase(Locale.ROOT).endsWith(".git")) {
            cleaned = cleaned.substring(0, cleaned.length() - 4);
        }
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        String[] parts = cleaned.split("/");
        if (parts.length < 2) {
            return null;
        }
        String owner = parts[parts.length - 2].trim();
        String repo = parts[parts.length - 1].trim();
        if (owner.isEmpty() || repo.isEmpty()) {
            return null;
        }
        return (owner + "/" + repo).toLowerCase(Locale.ROOT);
    }

    /**
     * Matches backend indexed repositories against the official suites using normalized remote slug
     * first, falling back to pinned commit SHA comparison when remote metadata is unavailable.
     */
    public static Map<OfficialBenchmarkSuite, List<MatchedLocalIndex>> matchRepositories(
            List<OfficialBenchmarkSuite> suites,
            Map<String, RepositoryStatsDTO> indexedRepos) {
        Objects.requireNonNull(suites, "suites must not be null");
        Map<OfficialBenchmarkSuite, List<MatchedLocalIndex>> grouped = new LinkedHashMap<>();
        for (OfficialBenchmarkSuite suite : suites) {
            grouped.put(suite, new ArrayList<>());
        }
        if (indexedRepos == null || indexedRepos.isEmpty()) {
            return grouped;
        }

        for (Map.Entry<String, RepositoryStatsDTO> entry : indexedRepos.entrySet()) {
            String repoId = entry.getKey();
            RepositoryStatsDTO stats = entry.getValue();
            if (repoId == null || repoId.isBlank() || stats == null) {
                continue;
            }
            String slug = normalizeGitSlug(stats.getSourceLocation());
            OfficialBenchmarkSuite slugMatch = null;
            if (slug != null) {
                for (OfficialBenchmarkSuite suite : suites) {
                    if (slug.equals(suite.gitSlug().toLowerCase(Locale.ROOT))) {
                        slugMatch = suite;
                        break;
                    }
                }
            }
            if (slugMatch != null) {
                grouped.get(slugMatch).add(
                        new MatchedLocalIndex(repoId, stats, MatchedLocalIndex.MatchSource.REMOTE_SLUG));
                continue;
            }

            // Fallback to pinned commit SHA only when remote slug did not match any official repo
            String commitSha = stats.getCommitSha();
            if (commitSha != null && !commitSha.isBlank()) {
                for (OfficialBenchmarkSuite suite : suites) {
                    if (revisionsMatch(commitSha, suite.pinnedRevision())) {
                        grouped.get(suite).add(
                                new MatchedLocalIndex(repoId, stats, MatchedLocalIndex.MatchSource.REVISION_SHA));
                        break;
                    }
                }
            }
        }
        return grouped;
    }

    static boolean revisionsMatch(String actualSha, String expectedSha) {
        if (actualSha == null || expectedSha == null) {
            return false;
        }
        String a = actualSha.trim().toLowerCase(Locale.ROOT);
        String e = expectedSha.trim().toLowerCase(Locale.ROOT);
        if (a.isEmpty() || e.isEmpty()) {
            return false;
        }
        if (a.equals(e)) {
            return true;
        }
        return (a.length() >= 7 && e.startsWith(a)) || (e.length() >= 7 && a.startsWith(e));
    }

    /**
     * Returns whether a local path or Git remote location corresponds to the expected short
     * repository name (for example matching {@code .../ASTra.git} or {@code /work/ASTra} to
     * {@code "astra"}).
     */
    public static boolean matchesRepositorySlugOrDirectory(String sourceLocation, String expectedRepoName) {
        if (sourceLocation == null || sourceLocation.isBlank()
                || expectedRepoName == null || expectedRepoName.isBlank()) {
            return false;
        }
        String target = expectedRepoName.trim().toLowerCase(Locale.ROOT);
        String slug = normalizeGitSlug(sourceLocation);
        if (slug != null) {
            return slug.equals(target) || slug.endsWith("/" + target);
        }
        String normalized = sourceLocation.trim().replace('\\', '/');
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return !leaf.isEmpty() && !".".equals(leaf) && !"..".equals(leaf) && leaf.equalsIgnoreCase(target);
    }
}
