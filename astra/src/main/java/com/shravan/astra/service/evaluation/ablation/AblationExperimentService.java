package com.shravan.astra.service.evaluation.ablation;

import com.shravan.astra.config.RetrievalConfig.HeuristicRankingMode;
import com.shravan.astra.config.RetrievalConfig;
import com.shravan.astra.dto.request.AblationRequest;
import com.shravan.astra.dto.response.RepositoryStatsDTO;
import com.shravan.astra.model.benchmark.BenchmarkSuite;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry.MatchedLocalIndex;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry.OfficialBenchmarkSuite;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry;
import com.shravan.astra.service.evaluation.BenchmarkDatasetProvider;
import com.shravan.astra.dto.response.AblationReport.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/**
 * Runs generation-pinned multi-arm ablation experiments and writes manifest and per-comparison
 * query exports under the configured output root.
 */
@Service
public class AblationExperimentService {
    private final AblationBenchmarkRunner runner;
    private final BenchmarkDatasetProvider datasets;
    private final RetrievalConfig config;
    private final GenerationPin.Reader publications;
    private final ObjectMapper mapper;
    private final Path datasetRoot;
    private final Path outputRoot;
    private final String gitSha;
    @Value("${astra.ablation.dirty-tree:false}")
    private boolean buildDirty;

    public AblationExperimentService(AblationBenchmarkRunner runner, BenchmarkDatasetProvider datasets,
            RetrievalConfig config, GenerationPin.Reader publications, ObjectMapper mapper,
            @Value("${astra.ablation.dataset-root:benchmarks}") String datasetRoot,
            @Value("${astra.ablation.output-root:target/benchmark-runs}") String outputRoot,
            @Value("${astra.ablation.git-sha:}") String gitSha) {
        this.runner = runner;
        this.datasets = datasets;
        this.config = config;
        this.publications = publications;
        this.mapper = mapper;
        this.datasetRoot = Path.of(datasetRoot);
        this.outputRoot = Path.of(outputRoot);
        this.gitSha = gitSha;
    }

    public record Export(String directory, int comparisons, int executions) {}
    record Dataset(BenchmarkSuite suite, String sha256) {}
    record Comparison(AblationRunOptions options, List<AblationArm> arms, AblationSuiteReport report) {}

    private Dataset load(AblationRequest request) throws IOException {
        if (request.datasetPath() == null) {
            var suite = datasets.getSuite(request.suiteName());
            return new Dataset(suite, datasets.fingerprint(suite));
        }
        Path file = confined(datasetRoot, request.datasetPath());
        if (!file.toString().endsWith(".json") || !Files.isRegularFile(file))
            throw new IllegalArgumentException("Expected a JSON suite");
        if (Files.size(file) > 64L * 1024 * 1024)
            throw new IllegalArgumentException("Dataset exceeds 64 MiB");
        byte[] bytes = Files.readAllBytes(file);
        return new Dataset(datasets.readAndValidate(mapper.readTree(bytes)), BenchmarkDatasetProvider.digest(bytes));
    }

    // Request paths are relative to server-configured roots. Reject existing symlink components.
    static Path confined(Path root, String relative) {
        Path path = root.toAbsolutePath().normalize();
        if (relative.isBlank() || Path.of(relative).isAbsolute()) throw new IllegalArgumentException("Relative path required");
        for (Path part : Path.of(relative)) {
            path = path.resolve(part);
            if (part.toString().equals("..") || Files.isSymbolicLink(path))
                throw new IllegalArgumentException("Path outside configured root");
        }
        return path;
    }

    private List<HeuristicRankingMode> modes(String mode) {
        if (mode.equalsIgnoreCase("both")) return List.of(HeuristicRankingMode.LEGACY, HeuristicRankingMode.STRUCTURED);
        return List.of(mode.equalsIgnoreCase("configured") ? config.resolveHeuristicRankingMode()
                : HeuristicRankingMode.valueOf(mode.toUpperCase(Locale.ROOT)));
    }

    /**
     * Executes all requested comparison configurations against a validated benchmark suite while
     * verifying that repository index/enrichment generations remain unchanged throughout the run.
     */
    public synchronized Export run(AblationRequest request) throws IOException {
        Dataset dataset = load(request);
        var suite = dataset.suite();
        String repo = request.repositoryId();
        var arms = AblationRunOptions.arms(request.arms());
        var rankings = modes(request.scoring());
        var traversals = request.fixedTraversalModes();
        var depths = request.productionDepthModes();
        if (suite.getQueries() == null || suite.getQueries().isEmpty())
            throw new IllegalArgumentException("Empty evaluation suite");
        if (new HashSet<>(arms).size() != arms.size()) throw new IllegalArgumentException("Duplicate arm");
        Path directory = confined(outputRoot, request.outputDirectory());
        int cap = request.candidateCap() == null ? config.getMaxCandidateDepth() : request.candidateCap();
        if (cap < 1) throw new IllegalStateException("A positive candidate budget is required");
        var pin = publications.capture(repo);
        if (pin.commitSha() == null || !pin.commitSha().matches("(?i)[0-9a-f]{40}"))
            throw new IllegalStateException("Repository must have a pinned commit");
        if (suite.getSourceRevision() != null && !matchesRevision(suite.getSourceRevision(), pin.commitSha()))
            throw new IllegalArgumentException("Suite revision differs from published commit");
        String matchedOfficialRepo = resolveMatchedOfficialCanonicalRepo(repo, suite, pin);
        for (var query : suite.getQueries()) {
            if (query.getQueryId() == null || query.getQueryId().isBlank() || query.getQuery() == null
                    || query.getQuery().isBlank()) throw new IllegalArgumentException("Missing query identity or text");
            String repoId = query.getRepositoryId() == null || query.getRepositoryId().isBlank()
                    ? suite.getDefaultRepositoryId() : query.getRepositoryId();
            if (repoId != null && !repo.equals(repoId)
                    && (matchedOfficialRepo == null || !matchedOfficialRepo.equalsIgnoreCase(repoId))) {
                throw new IllegalArgumentException("Repository mismatch: " + repoId);
            }
            if (query.getSourceRevision() != null && !matchesRevision(query.getSourceRevision(), pin.commitSha()))
                throw new IllegalArgumentException("Revision mismatch: " + query.getQueryId());
        }
        if (suite.getQueries().stream().map(q -> q.getQueryId()).distinct().count() != suite.getQueries().size())
            throw new IllegalArgumentException("Paired arms require unique query IDs");
        var invariants = new ArmInvariantConfig(repo, pin.sparseGenerationId(), "heuristic", request.topK(),
                request.contextDocuments(), request.contextCharacters(), 0, null, pin.commitSha(),
                null, null, null, request.cacheMode(), 0L, 0L, false);
        String revision = gitSha.isBlank() ? git("rev-parse", "HEAD") : gitSha;
        if (!revision.matches("(?i)[a-f0-9]{40}")) throw new IllegalStateException("Invalid executable Git SHA");
        boolean dirty = gitSha.isBlank() ? !git("status", "--porcelain").isBlank() : buildDirty;
        List<Comparison> runs = new ArrayList<>();
        // Mode comparisons share the order seed so each observed pair has the same arm/query/slot.
        for (var mode : rankings) {
            for (boolean fixed : traversals) {
                for (boolean production : depths) {
                    var options = new AblationRunOptions(
                            request.cycles(), request.seed(), cap, fixed, production, mode, request.isLegacyRankOnly());
                    pin.assertSame(publications.capture(repo));
                    var report = runner.runArms(suite, arms, invariants, options);
                    pin.assertSame(publications.capture(repo));
                    runs.add(new Comparison(options, arms, report));
                }
            }
        }
        if (gitSha.isBlank() && (!revision.equals(git("rev-parse", "HEAD"))
                || dirty == git("status", "--porcelain").isBlank())) {
            throw new IllegalStateException("Executable workspace changed during evaluation");
        }
        return export(directory, request, dataset, revision, dirty, pin, publications.capture(repo), runs);
    }

    private String resolveMatchedOfficialCanonicalRepo(String localRepo, BenchmarkSuite suite, GenerationPin pin) {
        if (publications == null || pin == null) {
            return null;
        }
        RepositoryStatsDTO stats = new RepositoryStatsDTO();
        stats.setCommitSha(pin.commitSha());
        try {
            if (publications.states() != null) {
                publications.states().findByRepositoryId(localRepo).ifPresent(state -> {
                    if (state.sourceLocation() != null && !state.sourceLocation().isBlank()) {
                        stats.setSourceLocation(state.sourceLocation().trim());
                    }
                    if (state.commitSha() != null && !state.commitSha().isBlank()) {
                        stats.setCommitSha(state.commitSha().trim());
                    }
                });
            }
            if ((stats.getSourceLocation() == null || stats.getSourceLocation().isBlank())
                    && publications.sparse() != null) {
                publications.sparse().readActiveProvenance(localRepo).ifPresent(prov -> {
                    if (prov.location() != null && !prov.location().isBlank()) {
                        stats.setSourceLocation(prov.location().trim());
                    }
                });
            }
        } catch (Exception ignored) {
            // Fall through with available commitSha from GenerationPin
        }
        List<OfficialBenchmarkSuite> officialSuites = OfficialBenchmarkRegistry.officialSuites();
        Map<OfficialBenchmarkSuite, List<MatchedLocalIndex>> matches =
                OfficialBenchmarkRegistry.matchRepositories(officialSuites, Map.of(localRepo, stats));
        for (OfficialBenchmarkSuite candidate : officialSuites) {
            if (!matches.getOrDefault(candidate, List.of()).isEmpty()) {
                if (suite != null && suite.getSuiteName() != null && !suite.getSuiteName().isBlank()
                        && OfficialBenchmarkRegistry.officialSuites().stream()
                                .anyMatch(s -> s.suiteName().equalsIgnoreCase(suite.getSuiteName()))
                        && !candidate.suiteName().equalsIgnoreCase(suite.getSuiteName())) {
                    return null;
                }
                return candidate.displayName().toLowerCase(Locale.ROOT);
            }
        }
        String suiteDefaultRepo = suite != null ? suite.getDefaultRepositoryId() : null;
        if (suiteDefaultRepo != null && !suiteDefaultRepo.isBlank()
                && officialSuites.stream().noneMatch(s -> s.suiteName().equalsIgnoreCase(suite.getSuiteName()))
                && OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(stats.getSourceLocation(), suiteDefaultRepo)) {
            return suiteDefaultRepo.trim().toLowerCase(Locale.ROOT);
        }
        return null;
    }

    static boolean matchesRevision(String revision, String commit) {
        return revision.equalsIgnoreCase(commit) || revision.toLowerCase(Locale.ROOT)
                .endsWith("@" + commit.toLowerCase(Locale.ROOT));
    }

    private static String git(String... command) throws IOException {
        var args = new ArrayList<>(List.of("git", "--no-optional-locks"));
        args.addAll(List.of(command));
        Process process = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var stdout = process.getInputStream()) {
            String result = new String(stdout.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            if (process.waitFor() != 0) throw new IllegalStateException("Cannot verify Git workspace provenance");
            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during revision capture", ex);
        }
    }

    Export export(Path root, AblationRequest request, Dataset dataset, String sha, boolean dirty,
                  GenerationPin before, GenerationPin after, List<Comparison> runs) throws IOException {
        before.assertSame(after);
        Path run;
        if (request.persistExport()) {
            Files.createDirectories(root);
            run = Files.createTempDirectory(root, "ablation-");
        } else {
            run = Files.createTempDirectory("astra-ablation-export-");
            run.toFile().deleteOnExit();
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("timestamp", Instant.now().toString());
        manifest.put("astraGitSha", sha);
        manifest.put("dirtyTree", dirty);
        manifest.put("revisionSource", gitSha.isBlank() ? "workspace" : "build");
        manifest.put("graphCacheEstimate", "256 bytes/node + 96 bytes/incident edge, active repository snapshots");
        manifest.put("heapMeasurement", "JVM-wide used bytes sampled at query entry, rerank and prompt completion");
        manifest.put("evidenceIndexBase", 1);
        manifest.put("latencyUnit", "milliseconds; totals are per-query, overlapping branches can run concurrently");
        manifest.put("percentileEstimator", "nearest rank including zeros for bypassed stages");
        manifest.put("deliveryTokenEstimator", "ceil(context UTF-16 length / 4)");
        manifest.put("orderAlgorithm", "java.util.Random shuffle per cycle; rotate by query ordinal and repetition");
        manifest.put("graphCacheMode", request.cacheMode());
        manifest.put("graphFusion", "LEGACY: production-faithful by default, or rank-only RRF when legacyRankOnly=true; STRUCTURED: protected baseline + evidence admission");
        manifest.put("comparisonKey", "options except scoring/depth/traversal under comparison, arm, queryId, repetition");
        manifest.put("seedPurpose", "execution order; retrieval and heuristic reranking are deterministic");
        manifest.put("datasetSha256", dataset.sha256());
        manifest.put("datasetVersion", dataset.suite().getVersion());
        manifest.put("suiteName", dataset.suite().getSuiteName());
        manifest.put("request", request);
        manifest.put("before", before);
        manifest.put("after", after);
        manifest.put("generationsEqual", true);
        List<Map<String, Object>> comparisons = new ArrayList<>();
        int executions = 0;
        for (var comparison : runs) {
            var report = comparison.report();
            String file = "queries-" + comparisons.size() + ".json";
            mapper.writeValue(run.resolve(file).toFile(), report);
            var policies = new LinkedHashMap<String, Object>();
            for (var arm : comparison.arms()) {
                policies.put(arm.name(), runner.effectivePolicy(arm, comparison.arms(), comparison.options(),
                        report.invariants()));
            }
            comparisons.add(Map.of("report", file, "fileSha256", BenchmarkDatasetProvider.digest(Files.readAllBytes(run.resolve(file))), "options", comparison.options(), "policies", policies,
                    "invariants", report.invariants(), "executionOrder", report.executionOrder()));
            executions += report.executionOrder().size();
        }
        manifest.put("comparisons", comparisons);
        // Publish the completion marker last, so a partial export cannot be mistaken for a finished run.
        Path staging = run.resolve("manifest.partial");
        mapper.writerWithDefaultPrettyPrinter().writeValue(staging.toFile(), manifest);
        Files.move(staging, run.resolve("experiment-manifest.json"));
        return new Export(run.toString(), comparisons.size(), executions);
    }
}
