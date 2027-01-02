package com.shravan.astra.model.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.dto.response.RepositoryStatsDTO;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Dynamic classpath catalog of all built-in benchmark suites (v1 and v2), supplying deterministic
 * metadata summaries, selector resolution, and repository matching without mutating suite schemas.
 */
public final class BenchmarkSuiteCatalog {

    public static final String DEFAULT_SUITE = "javaparser-graph-rag";
    private static final String GRAPH_SUFFIX = "-graph-rag";
    private static final Set<String> EXTERNAL_DEFAULT_REPOS =
            Set.of("javaparser", "jpaftgraphimpl", "resilience4j", "ghidra");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static volatile List<BuiltInSuiteSummary> cachedSuites;

    private BenchmarkSuiteCatalog() {
    }

    /**
     * Immutable metadata summary describing a built-in benchmark suite discovered on the classpath.
     *
     * @param suiteName           canonical suite identifier declared in JSON
     * @param suiteFile           resource filename (for example {@code astra-control-path-complete-v2.json})
     * @param version             declared suite format version
     * @param defaultRepositoryId default target repository identifier (optional)
     * @param description         human-readable cohort summary (optional)
     * @param queryCount          number of curated queries in the suite
     * @param sourceRevision      pinned VCS commit SHA, or {@code null} for workspace cohorts
     */
    public record BuiltInSuiteSummary(
            String suiteName,
            String suiteFile,
            String version,
            String defaultRepositoryId,
            String description,
            int queryCount,
            String sourceRevision
    ) {
    }

    /**
     * Returns all built-in benchmark suites discovered under {@code classpath*:benchmarks/*.json},
     * sorted deterministically by {@link BuiltInSuiteSummary#suiteName()}.
     */
    public static List<BuiltInSuiteSummary> builtInSuites() {
        List<BuiltInSuiteSummary> existing = cachedSuites;
        if (existing != null) {
            return existing;
        }
        List<BuiltInSuiteSummary> discovered = loadSuites(new PathMatchingResourcePatternResolver());
        cachedSuites = discovered;
        return discovered;
    }

    static List<BuiltInSuiteSummary> loadSuites(ResourcePatternResolver resolver) {
        Map<String, BuiltInSuiteSummary> byName = new LinkedHashMap<>();
        try {
            Resource[] resources = resolver.getResources("classpath*:benchmarks/*.json");
            for (Resource resource : resources) {
                if (resource == null) {
                    continue;
                }
                try (InputStream is = resource.getInputStream()) {
                    JsonNode root = MAPPER.readTree(is);
                    if (root == null || !root.isObject()) {
                        continue;
                    }
                    String suiteName = nonBlankOrNull(root.path("suiteName").asText(null));
                    if (suiteName == null) {
                        continue;
                    }
                    String filename = resource.getFilename();
                    String suiteFile = (filename != null && !filename.isBlank()) ? filename : suiteName + ".json";
                    String version = nonBlankOrNull(root.path("version").asText(null));
                    String defaultRepo = nonBlankOrNull(root.path("defaultRepositoryId").asText(null));
                    String description = nonBlankOrNull(root.path("description").asText(null));
                    JsonNode queriesNode = root.path("queries");
                    int queryCount = queriesNode.isArray() ? queriesNode.size() : 0;
                    String sourceRevision = nonBlankOrNull(root.path("sourceRevision").asText(null));
                    String key = suiteName.toLowerCase(Locale.ROOT);
                    byName.putIfAbsent(key, new BuiltInSuiteSummary(
                            suiteName, suiteFile, version, defaultRepo, description, queryCount, sourceRevision));
                } catch (Exception ignored) {
                    // Malformed suites remain excluded from the built-in catalog.
                }
            }
        } catch (Exception ignored) {
            // Return empty list if classpath resources cannot be enumerated.
        }
        return byName.values().stream()
                .sorted(Comparator.comparing(BuiltInSuiteSummary::suiteName))
                .toList();
    }

    /**
     * Resolves a built-in suite selector against discovered classpath suites, accepting exact
     * suite names, {@code .json} filenames (case-insensitively), and v1 {@code -graph-rag} short aliases.
     *
     * @param selector candidate built-in suite identifier
     * @return matching suite summary when recognized, or empty if unknown/blank
     */
    public static Optional<BuiltInSuiteSummary> findSuite(String selector) {
        return findSuite(selector, builtInSuites());
    }

    static Optional<BuiltInSuiteSummary> findSuite(String selector, List<BuiltInSuiteSummary> catalog) {
        if (selector == null || selector.isBlank() || catalog == null || catalog.isEmpty()) {
            return Optional.empty();
        }
        String key = selector.trim().toLowerCase(Locale.ROOT);
        if (key.endsWith(".json")) {
            key = key.substring(0, key.length() - 5);
        }
        for (BuiltInSuiteSummary suite : catalog) {
            if (suite.suiteName().equalsIgnoreCase(key)) {
                return Optional.of(suite);
            }
        }
        if (!key.endsWith(GRAPH_SUFFIX)) {
            String aliased = key + GRAPH_SUFFIX;
            for (BuiltInSuiteSummary suite : catalog) {
                if (suite.suiteName().equalsIgnoreCase(aliased)) {
                    return Optional.of(suite);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Returns whether {@code selector} denotes a local/external dataset file path rather than a
     * built-in suite name.
     */
    public static boolean isDatasetPath(String selector) {
        if (selector == null || selector.isBlank()) {
            return false;
        }
        if (selector.contains("/") || selector.contains("\\")) {
            return true;
        }
        String lower = selector.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".json")
                && (Files.isRegularFile(Path.of(selector.trim()))
                || BenchmarkSuiteCatalog.class.getResource("/benchmarks/" + lower) == null);
    }

    /**
     * Returns a comma-separated list of all built-in suite identifiers sorted deterministically.
     */
    public static String formatBuiltInSuiteNames() {
        List<String> names = builtInSuites().stream()
                .map(BuiltInSuiteSummary::suiteName)
                .toList();
        return names.isEmpty()
                ? "astra-control-path-complete-v2, ghidra-graph-rag, javaparser-graph-rag, resilience4j-graph-rag"
                : String.join(", ", names);
    }

    /**
     * Resolves a workspace built-in suite (such as {@code astra-control-path-complete-v2}) when
     * the target repository ID or its source provenance matches the suite's default repository.
     */
    public static Optional<BuiltInSuiteSummary> matchBuiltInSuiteForRepository(
            String repositoryId,
            RepositoryStatsDTO stats) {
        for (BuiltInSuiteSummary candidate : builtInSuites()) {
            String defaultRepo = candidate.defaultRepositoryId();
            if (defaultRepo == null || defaultRepo.isBlank()
                    || EXTERNAL_DEFAULT_REPOS.contains(defaultRepo.trim().toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (repositoryId != null && repositoryId.trim().equalsIgnoreCase(defaultRepo)) {
                return Optional.of(candidate);
            }
            if (stats != null && OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(
                    stats.getSourceLocation(), defaultRepo)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    private static String nonBlankOrNull(String value) {
        return (value != null && !value.isBlank()) ? value.trim() : null;
    }
}
