package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.BenchmarkTableFormatter;
import com.shravan.jcode_intelligence.cli.ui.BunnyState;
import com.shravan.jcode_intelligence.cli.ui.ColorPalette;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.cli.ui.TableRenderer;
import com.shravan.jcode_intelligence.dto.request.BenchmarkRequest;
import com.shravan.jcode_intelligence.dto.request.ChatMode;
import com.shravan.jcode_intelligence.dto.response.BenchmarkGenerationSummaryDTO;
import com.shravan.jcode_intelligence.dto.response.BenchmarkResponse;
import com.shravan.jcode_intelligence.dto.response.BenchmarkSummaryDTO;
import com.shravan.jcode_intelligence.dto.response.CitationValidationDTO;
import com.shravan.jcode_intelligence.dto.response.CutoffMetricsDTO;
import com.shravan.jcode_intelligence.dto.response.QueryBenchmarkResultDTO;
import com.shravan.jcode_intelligence.dto.response.QueryBenchmarkResultDTO.RetrievedChunkDTO;
import com.shravan.jcode_intelligence.dto.response.QueryGenerationResultDTO;
import com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO;
import com.shravan.jcode_intelligence.model.benchmark.OfficialBenchmarkRegistry;
import com.shravan.jcode_intelligence.model.benchmark.OfficialBenchmarkRegistry.MatchedLocalIndex;
import com.shravan.jcode_intelligence.model.benchmark.OfficialBenchmarkRegistry.OfficialBenchmarkSuite;

import com.shravan.jcode_intelligence.service.BenchmarkDatasetProvider;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationRunOptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationRequest;
import com.shravan.jcode_intelligence.service.evaluation.ablation.AblationReport.WarmColdState;
import java.util.Set;

/**
 * CLI command to execute deterministic retrieval benchmarks against an indexed
 * repository.
 * Supports both predefined ground-truth benchmark suites and developer-provided
 * custom questions.
 */
public class BenchmarkCommand implements Command {

    private static final int COLLAPSED_PREVIEW_LIMIT = 5;
    private static final int MAX_PREVIEW_QUERY_CHARS = 42;
    private static final String DETAILS_SUBCOMMAND = "details";
    private static final String DEFAULT_SUITE = BenchmarkDatasetProvider.DEFAULT_SUITE;
    private static final String DEFAULT_STRATEGY = "HYBRID_RRF";

    private final ApiClient apiClient;
    private final ShellContext context;
    private final ConsoleUI consoleUI;
    private final Scanner scanner;
    private final ProcessExecutor executor;

    public BenchmarkCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI) {
        this(apiClient, context, consoleUI, new Scanner(System.in));
    }

    public BenchmarkCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI, Scanner scanner) {
        this(apiClient, context, consoleUI, scanner, BenchmarkCommand::runProcess);
    }

    BenchmarkCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI, Scanner scanner,
                     ProcessExecutor executor) {
        this.executor = executor;
        this.apiClient = apiClient;
        this.context = context;
        this.consoleUI = consoleUI;
        this.scanner = scanner;
    }

    @Override
    public String name() {
        return "benchmark";
    }

    @Override
    public String description() {
        return "Run retrieval evaluation benchmark against an indexed repository";
    }

    @Override
    public CommandResult execute(List<String> args) {
        if (!args.isEmpty()) {
            String action = args.getFirst().toLowerCase(Locale.ROOT);
            boolean subcommand = "ablation".equals(action) || SCRIPTS.containsKey(action);
            if ("help".equals(action) || "--help".equals(action) || "-h".equals(action)
                    || (subcommand && (args.contains("--help") || args.contains("-h")))) {
                printUsage();
                return CommandResult.SUCCESS;
            }
            if (subcommand) {
                var options = args.subList(1, args.size());
                try {
                    if ("ablation".equals(action)) executeAblation(options);
                    else offline(action, options);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    consoleUI.printError("Benchmark interrupted.");
                } catch (IOException e) {
                    consoleUI.printError("Check python3 on PATH and output permissions: " + e.getMessage());
                } catch (IllegalArgumentException | ApiException e) {
                    consoleUI.printError("Benchmark " + action + " failed: " + e.getMessage());
                }
                return CommandResult.SUCCESS;
            }
        }
        if (!args.isEmpty() && DETAILS_SUBCOMMAND.equalsIgnoreCase(args.get(0))
                && (args.size() == 1 || (args.size() == 2 && !isBenchmarkOption(args.get(1))))) {
            String selector = args.size() > 1 ? args.get(1) : "all";
            return handleDetailsSubcommand(selector);
        }

        String repositoryName = null;
        List<String> customQuestions = new ArrayList<>();
        String suiteName = null;
        int topK = 5;
        String retrievalStrategy = DEFAULT_STRATEGY;
        boolean strategyFlagPassed = false;
        Boolean graphEnabled = null;
        boolean graphFlagPassed = false;
        String rankingMode = null;
        boolean rankingModeFlagPassed = false;
        boolean showDetails = false;
        boolean evaluateGeneration = false;
        boolean generateFlagPassed = false;
        String sourceRoot = null;

        // Parse command line arguments if provided
        if (!args.isEmpty()) {
            int i = 0;
            while (i < args.size()) {
                String arg = args.get(i);
                if ("--generate".equalsIgnoreCase(arg)) {
                    evaluateGeneration = true;
                    generateFlagPassed = true;
                    i++;
                } else if ("--graph".equalsIgnoreCase(arg)) {
                    graphEnabled = Boolean.TRUE;
                    graphFlagPassed = true;
                    i++;
                } else if ("--no-graph".equalsIgnoreCase(arg)) {
                    graphEnabled = Boolean.FALSE;
                    graphFlagPassed = true;
                    i++;
                } else if ("--ranking-mode".equalsIgnoreCase(arg) || "--ranking".equalsIgnoreCase(arg)) {
                    rankingModeFlagPassed = true;
                    if (i + 1 < args.size() && !args.get(i + 1).startsWith("--")) {
                        rankingMode = parseHeuristicRankingMode(args.get(i + 1));
                        i += 2;
                    } else {
                        consoleUI.printWarning("Missing heuristic ranking mode, keeping server default.");
                        i++;
                    }
                } else if ("--repo".equalsIgnoreCase(arg) || "--repository".equalsIgnoreCase(arg)) {
                    if (i + 1 < args.size() && !args.get(i + 1).startsWith("--")) {
                        repositoryName = args.get(i + 1).trim();
                        i += 2;
                    } else {
                        i++;
                    }
                } else if ("--details".equalsIgnoreCase(arg)
                        || "--expand".equalsIgnoreCase(arg)
                        || "--show-questions".equalsIgnoreCase(arg)) {
                    showDetails = true;
                    i++;
                } else if ("--strategy".equalsIgnoreCase(arg) || "--mode".equalsIgnoreCase(arg)) {
                    strategyFlagPassed = true;
                    if (i + 1 < args.size() && !args.get(i + 1).startsWith("--")) {
                        retrievalStrategy = parseRetrievalStrategy(args.get(i + 1));
                        i += 2;
                    } else {
                        consoleUI.printWarning("Missing retrieval strategy, using " + DEFAULT_STRATEGY + ".");
                        retrievalStrategy = DEFAULT_STRATEGY;
                        i++;
                    }
                } else if ("--top-k".equalsIgnoreCase(arg) || "--topk".equalsIgnoreCase(arg)) {
                    if (i + 1 < args.size()) {
                        try {
                            int parsed = Integer.parseInt(args.get(i + 1).trim());
                            if (parsed > 0) {
                                topK = parsed;
                            } else {
                                consoleUI.printWarning("Invalid --top-k value '" + args.get(i + 1) + "', using default 5.");
                            }
                        } catch (NumberFormatException e) {
                            consoleUI.printWarning("Invalid --top-k value '" + args.get(i + 1) + "', using default 5.");
                        }
                        i += 2;
                    } else {
                        i++;
                    }
                } else if ("--source-root".equalsIgnoreCase(arg)) {
                    if (i + 1 < args.size()) {
                        sourceRoot = args.get(i + 1);
                        i += 2;
                    } else {
                        i++;
                    }
                } else if ("--suite".equalsIgnoreCase(arg) || "--dataset".equalsIgnoreCase(arg)) {
                    if (i + 1 < args.size() && !args.get(i + 1).startsWith("--")) {
                        suiteName = args.get(i + 1).trim();
                        i += 2;
                    } else {
                        suiteName = DEFAULT_SUITE;
                        i++;
                    }
                } else {
                    if (repositoryName == null) {
                        repositoryName = arg;
                    } else {
                        String q = arg.trim();
                        if (!q.isEmpty()) {
                            customQuestions.add(q);
                        }
                    }
                    i++;
                }
            }
        }

        boolean hasExecutionOptions = args.stream().anyMatch(arg -> arg.startsWith("--")
                && !"--repo".equalsIgnoreCase(arg) && !"--repository".equalsIgnoreCase(arg));
        boolean promptForSuite = suiteName == null && customQuestions.isEmpty() && !hasExecutionOptions;
        boolean interactiveRun = promptForSuite;
        OfficialBenchmarkSuite selectedOfficialSuite = null;
        RepositoryStatsDTO boundRepoStats = null;

        // Interactive picker when no repository was provided on the command line
        if (repositoryName == null || repositoryName.isBlank()) {
            interactiveRun = true;
            OfficialRepoSelection selection = selectOfficialRepositoryInteractively();
            if (selection == null) {
                return CommandResult.SUCCESS;
            }
            repositoryName = selection.repositoryId();
            selectedOfficialSuite = selection.suite();
            boundRepoStats = selection.stats();
            if (selection.customQuestions() != null && !selection.customQuestions().isEmpty()) {
                customQuestions.addAll(selection.customQuestions());
            }
            if (selection.customSuiteName() != null && !selection.customSuiteName().isBlank()) {
                suiteName = selection.customSuiteName();
            }
        }

        if (repositoryName.isBlank()) {
            consoleUI.printError("Repository name cannot be empty. Aborting benchmark.");
            return CommandResult.SUCCESS;
        }

        // Interactive configuration prompts for suite, strategy, graph toggle, top-K, and advanced options.
        if (promptForSuite) {
            List<OfficialBenchmarkSuite> officialSuites = OfficialBenchmarkRegistry.officialSuites();
            if (!customQuestions.isEmpty()) {
                consoleUI.printInfo("Suite: Custom questions (" + customQuestions.size()
                        + (customQuestions.size() == 1 ? " question)" : " questions)"));
            } else if (suiteName != null && !suiteName.isBlank()) {
                consoleUI.printInfo("Suite: " + suiteName);
            } else {
                if (selectedOfficialSuite == null) {
                    boundRepoStats = fetchRepositoryStatsBestEffort(repositoryName);
                    selectedOfficialSuite = resolveOfficialSuiteForRepository(officialSuites, repositoryName, boundRepoStats);
                }
                if (selectedOfficialSuite != null) {
                    suiteName = selectedOfficialSuite.suiteName();
                    consoleUI.printInfo("Suite: " + selectedOfficialSuite.suiteFile()
                            + " (" + selectedOfficialSuite.questionCount() + " questions)");
                } else {
                    suiteName = DEFAULT_SUITE;
                    consoleUI.printInfo("Suite: " + suiteName);
                }
            }

            if (!strategyFlagPassed) {
                consoleUI.printInfo("Select retrieval strategy:");
                consoleUI.printInfo("  [1] HYBRID_RRF (Dense + BM25)");
                consoleUI.printInfo("  [2] DENSE_ONLY (Vector search only)");
                consoleUI.printInfo("  [3] SPARSE_ONLY (BM25 keyword search only)");
                retrievalStrategy = parseRetrievalStrategy(prompt("Selection [1/2/3] (default: 1): "));
            }

            if (!graphFlagPassed && supportsGraphToggle(retrievalStrategy)) {
                String knownGraphStatus = normalizeGraphStatus(boundRepoStats);
                boolean usablePartialGraph = "DEGRADED".equals(knownGraphStatus);
                boolean graphUnavailable = knownGraphStatus != null
                        && !"READY".equals(knownGraphStatus)
                        && !usablePartialGraph;
                if (usablePartialGraph) {
                    consoleUI.printInfo("Note: Stage 2 enrichment for '" + repositoryName
                            + "' is DEGRADED (partial file coverage); the published graph is still usable for Graph RAG.");
                } else if (graphUnavailable) {
                    if ("PROVENANCE_MISSING".equals(knownGraphStatus)) {
                        consoleUI.printWarning("Stage 1 source provenance is missing (PROVENANCE_MISSING) for '"
                                + repositoryName + "'; inline 'enrich' cannot repair this until Stage 1 is re-indexed.");
                    } else {
                        consoleUI.printWarning("Stage 2 graph enrichment status is " + knownGraphStatus
                                + " for '" + repositoryName + "'; Graph RAG requires an enriched graph (READY or usable DEGRADED).");
                    }
                }
                String graphChoice = prompt("Use Graph RAG? [Y/n] (default: Y): ");
                if ("n".equalsIgnoreCase(graphChoice) || "no".equalsIgnoreCase(graphChoice)) {
                    graphEnabled = Boolean.FALSE;
                } else {
                    if (!graphChoice.isBlank() && !"y".equalsIgnoreCase(graphChoice) && !"yes".equalsIgnoreCase(graphChoice)) {
                        consoleUI.printWarning("Invalid Graph RAG selection '" + graphChoice + "', using default Y.");
                    }
                    if (graphUnavailable) {
                        if ("PROVENANCE_MISSING".equals(knownGraphStatus)) {
                            String proceed = prompt("Proceed with Graph RAG anyway? [y/N]: ");
                            if (!("y".equalsIgnoreCase(proceed) || "yes".equalsIgnoreCase(proceed))) {
                                consoleUI.printInfo("Re-index Stage 1 with 'index <path_or_url> " + repositoryName
                                        + "' to restore provenance, or re-run with Graph RAG disabled ('--no-graph').");
                                return CommandResult.SUCCESS;
                            }
                            graphEnabled = Boolean.TRUE;
                        } else {
                            String proceed = prompt("Proceed with Graph RAG anyway? [y/N]: ");
                            if (!("y".equalsIgnoreCase(proceed) || "yes".equalsIgnoreCase(proceed))) {
                                consoleUI.printInfo("Benchmark cancelled. Run 'enrich " + repositoryName
                                        + "' first, or re-run with '--no-graph'.");
                                return CommandResult.SUCCESS;
                            }
                            graphEnabled = Boolean.TRUE;
                        }
                    } else {
                        graphEnabled = Boolean.TRUE;
                    }
                }
            }

            topK = 50;
            String topKInput = prompt("Top-K (default: 50): ");
            if (!topKInput.isBlank()) {
                try {
                    int parsed = Integer.parseInt(topKInput.trim());
                    if (parsed > 0) {
                        topK = parsed;
                    } else {
                        consoleUI.printWarning("Invalid topK value '" + topKInput + "', using default 50.");
                    }
                } catch (NumberFormatException e) {
                    consoleUI.printWarning("Invalid topK value '" + topKInput + "', using default 50.");
                }
            }

            if (!rankingModeFlagPassed) {
                if (supportsRankingModePrompt(retrievalStrategy)) {
                    consoleUI.printInfo("Select heuristic ranking mode:");
                    consoleUI.printInfo("  [1] STRUCTURED (default - provenance & structural evidence)");
                    consoleUI.printInfo("  [2] LEGACY (historical baseline)");
                    rankingMode = parseInteractiveRankingMode(prompt("Selection [1/2] (default: 1): "));
                } else {
                    rankingMode = "LEGACY";
                }
            }

            if (!generateFlagPassed) {
                String genChoice = prompt("Evaluate generation quality? [y/N]: ");
                if ("y".equalsIgnoreCase(genChoice) || "yes".equalsIgnoreCase(genChoice)) {
                    evaluateGeneration = true;
                    if (sourceRoot == null || sourceRoot.isBlank()) {
                        String sr = prompt("Enter repository source root (optional): ");
                        if (!sr.isBlank()) {
                            sourceRoot = sr.trim();
                        }
                    }
                }
            }
        }

        // SPARSE_ONLY has no dense/graph fusion and must always run LEGACY without falling back to STRUCTURED.
        if ("SPARSE_ONLY".equalsIgnoreCase(retrievalStrategy)) {
            if ("STRUCTURED".equalsIgnoreCase(rankingMode)) {
                consoleUI.printWarning("STRUCTURED ranking mode is not applicable to SPARSE_ONLY; using LEGACY.");
            }
            rankingMode = "LEGACY";
        }

        // Build BenchmarkRequest
        BenchmarkRequest request;
        if (!customQuestions.isEmpty()) {
            request = new BenchmarkRequest(repositoryName, customQuestions);
        } else {
            request = new BenchmarkRequest(repositoryName, suiteName != null && !suiteName.isBlank() ? suiteName : DEFAULT_SUITE, topK,
                    retrievalStrategy, false);
        }
        request.setTopK(topK);
        request.setRetrievalConfiguration(retrievalStrategy);
        if (graphEnabled != null) {
            request.setGraphEnabled(graphEnabled);
        }
        if (rankingMode != null) {
            request.setHeuristicRankingMode(rankingMode);
        }
        request.setEvaluateGeneration(evaluateGeneration);
        if (sourceRoot != null && !sourceRoot.isBlank()) {
            request.setSourceRoot(sourceRoot.trim());
        }

        if (interactiveRun) {
            String suiteDisplay = !customQuestions.isEmpty()
                    ? "custom (" + customQuestions.size() + "q)"
                    : (selectedOfficialSuite != null
                            ? selectedOfficialSuite.suiteFile()
                            : (request.getSuiteName() != null ? request.getSuiteName() : "custom"));
            String graphSummary = supportsGraphToggle(retrievalStrategy)
                    ? (Boolean.TRUE.equals(graphEnabled) ? "ON" : "OFF")
                    : "N/A";
            String rankingSummary = rankingMode != null ? rankingMode : "default";
            String genSummary = evaluateGeneration ? "ON" : "OFF";
            consoleUI.printInfo(String.format(
                    "Running: repo=%s | suite=%s | strategy=%s | graph=%s | topK=%d | ranking=%s | genEval=%s",
                    repositoryName, suiteDisplay, retrievalStrategy, graphSummary, topK, rankingSummary, genSummary));
        }

        consoleUI.startProgressAnimation(BunnyState.THINKING, new String[] { "Running retrieval benchmark..." });

        try {
            if (suiteName != null && BenchmarkDatasetProvider.isDatasetPath(suiteName)) {
                Path file = Path.of(suiteName);
                if (!Files.isRegularFile(file) || !Files.isReadable(file))
                    throw new IllegalArgumentException("Cannot read benchmark suite: " + file);
                if (Files.size(file) > 64L * 1024 * 1024)
                    throw new IllegalArgumentException("Suite exceeds 64 MiB");
                request.setSuiteBase64(java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
            }
            BenchmarkResponse response = apiClient.runBenchmark(request);
            consoleUI.stopProgressAnimation();
            if (context != null) {
                context.setLastBenchmarkResponse(response);
            }
            displayBenchmarkResults(response, showDetails, interactiveRun, Boolean.TRUE.equals(graphEnabled));
        } catch (IOException | IllegalArgumentException e) {
            consoleUI.stopProgressAnimation();
            consoleUI.printError("Cannot load benchmark suite: " + e.getMessage());
        } catch (ApiException e) {
            consoleUI.stopProgressAnimation();
            consoleUI.printError("Benchmark execution failed: " + e.getMessage());
            boolean useGraph = Boolean.TRUE.equals(graphEnabled) && supportsGraphToggle(retrievalStrategy);
            if (e.getStatusCode() == 400 && useGraph && isEnrichmentSkippedMessage(e.getMessage())) {
                System.out.println();
                consoleUI.printInfo("Tip: Run 'enrich " + repositoryName + "' first, or re-run with '--no-graph'.");
            }
        } catch (Exception e) {
            consoleUI.stopProgressAnimation();
            consoleUI.printError("Unexpected error during benchmark execution: " + e.getMessage());
        }

        return CommandResult.SUCCESS;
    }

    private record OfficialRepoSelection(
            String repositoryId,
            OfficialBenchmarkSuite suite,
            RepositoryStatsDTO stats,
            List<String> customQuestions,
            String customSuiteName) {
    }

    private OfficialRepoSelection selectOfficialRepositoryInteractively() {
        List<OfficialBenchmarkSuite> suites = OfficialBenchmarkRegistry.officialSuites();
        Map<String, RepositoryStatsDTO> indexedRepos = fetchIndexedRepositoryStats();
        if (indexedRepos == null) {
            return null;
        }
        Map<OfficialBenchmarkSuite, List<MatchedLocalIndex>> matchesBySuite =
                OfficialBenchmarkRegistry.matchRepositories(suites, indexedRepos);

        consoleUI.printHeader("OFFICIAL BENCHMARK REPOSITORIES");
        int firstIndexedOfficialOneBased = -1;
        for (int i = 0; i < suites.size(); i++) {
            OfficialBenchmarkSuite suite = suites.get(i);
            List<MatchedLocalIndex> matches = matchesBySuite.getOrDefault(suite, List.of());
            if (!matches.isEmpty() && firstIndexedOfficialOneBased < 0) {
                firstIndexedOfficialOneBased = i + 1;
            }
            String numberBadge = ColorPalette.ACCENT + "[" + (i + 1) + "]" + ColorPalette.RESET;
            String title = ColorPalette.PRIMARY + suite.displayName() + ColorPalette.RESET;
            String revisionTag = suite.pinnedRevision() != null && !suite.pinnedRevision().isBlank()
                    ? "@" + suite.pinnedRevision().substring(0, Math.min(7, suite.pinnedRevision().length()))
                    : "";
            String detail = ColorPalette.MUTED + " (" + suite.suiteFile() + ", "
                    + suite.questionCount() + " questions"
                    + (revisionTag.isEmpty() ? "" : ", " + revisionTag) + ")" + ColorPalette.RESET;

            String matchSummary;
            if (matches.isEmpty()) {
                matchSummary = ColorPalette.WARNING + " (not indexed)" + ColorPalette.RESET;
            } else if (matches.size() == 1) {
                MatchedLocalIndex only = matches.get(0);
                String shaSuffix = hasCommitSha(only.stats()) ? " | @" + only.shortCommitSha() : "";
                String countsSuffix = formatPickerGraphCounts(only.stats());
                matchSummary = ColorPalette.SUCCESS + " -> " + only.repositoryId() + ColorPalette.RESET
                        + ColorPalette.MUTED + " [graph: " + only.graphStatusLabel() + countsSuffix + shaSuffix + "]"
                        + ColorPalette.RESET;
            } else {
                matchSummary = ColorPalette.SECONDARY + " (" + matches.size() + " indexes available)" + ColorPalette.RESET;
            }
            consoleUI.printInfo("  " + numberBadge + " " + title + detail + matchSummary);
        }

        int customOptionNum = suites.size() + 1;
        String customBadge = ColorPalette.ACCENT + "[" + customOptionNum + "]" + ColorPalette.RESET;
        String customTitle = ColorPalette.SECONDARY + "Custom repository & questions" + ColorPalette.RESET;
        String customHint = indexedRepos.isEmpty()
                ? ColorPalette.MUTED + " (index a repository first)" + ColorPalette.RESET
                : ColorPalette.MUTED + " (use one of " + indexedRepos.size()
                        + (indexedRepos.size() == 1 ? " indexed repo" : " indexed repos") + " with custom questions)"
                        + ColorPalette.RESET;
        consoleUI.printInfo("  " + customBadge + " " + customTitle + customHint);

        if (firstIndexedOfficialOneBased < 0) {
            if (indexedRepos.isEmpty()) {
                consoleUI.printInfo("Tip: No official or custom repositories are indexed yet.");
                consoleUI.printInfo("  - Index an official benchmark repo: index https://github.com/javaparser/javaparser.git javaparser");
                consoleUI.printInfo("  - Or index your own codebase:        index <path_or_url> <repoId>");
            } else {
                consoleUI.printInfo("Note: None of the official benchmark repositories are indexed yet.");
                consoleUI.printInfo("  Index an official repo (e.g. 'index https://github.com/javaparser/javaparser.git javaparser') to use official suites later,");
                consoleUI.printInfo("  or choose [" + customOptionNum + "] to benchmark your own indexed repository with custom questions.");
            }
        }

        int defaultOption = firstIndexedOfficialOneBased > 0
                ? firstIndexedOfficialOneBased
                : (!indexedRepos.isEmpty() ? customOptionNum : 1);
        String repoChoice = prompt("Select repository [1-" + customOptionNum + "] (default: " + defaultOption + "): ");
        int selectedChoice = defaultOption;
        if (!repoChoice.isBlank()) {
            try {
                int parsed = Integer.parseInt(repoChoice.trim());
                if (parsed >= 1 && parsed <= customOptionNum) {
                    selectedChoice = parsed;
                } else {
                    consoleUI.printWarning("Invalid repository selection '" + repoChoice + "', using default "
                            + defaultOption + ".");
                }
            } catch (NumberFormatException e) {
                consoleUI.printWarning("Invalid repository selection '" + repoChoice + "', using default "
                        + defaultOption + ".");
            }
        }

        if (selectedChoice == customOptionNum) {
            return selectCustomRepositoryAndQuestions(suites, indexedRepos);
        }

        OfficialBenchmarkSuite chosenSuite = suites.get(selectedChoice - 1);
        List<MatchedLocalIndex> matches = matchesBySuite.getOrDefault(chosenSuite, List.of());
        if (matches.isEmpty()) {
            String rev = chosenSuite.pinnedRevision() != null ? chosenSuite.pinnedRevision() : "unknown";
            String suggestedId = chosenSuite.displayName().toLowerCase(Locale.ROOT);
            consoleUI.printError("Official repository '" + chosenSuite.displayName()
                    + "' is not indexed yet (expected repository: " + chosenSuite.gitSlug()
                    + ", pinned revision: " + rev + ").");
            consoleUI.printInfo("To use this official suite later, index it first: index https://github.com/"
                    + chosenSuite.gitSlug() + ".git " + suggestedId);
            if (!indexedRepos.isEmpty()) {
                String fallbackChoice = prompt(
                        "Run custom benchmark against your own indexed repository instead? [y/N]: ");
                if ("y".equalsIgnoreCase(fallbackChoice) || "yes".equalsIgnoreCase(fallbackChoice)) {
                    return selectCustomRepositoryAndQuestions(suites, indexedRepos);
                }
            } else {
                consoleUI.printInfo("No other repositories are currently indexed. Index an official repo above or run 'index <path_or_url> <repoId>' first.");
            }
            return null;
        }
        if (matches.size() == 1) {
            MatchedLocalIndex match = matches.get(0);
            consoleUI.printInfo("Selected: " + chosenSuite.displayName()
                    + " (local index: " + match.repositoryId() + ", graph: " + match.graphStatusLabel()
                    + formatSelectedGraphCounts(match.stats()) + ")");
            return new OfficialRepoSelection(match.repositoryId(), chosenSuite, match.stats(), List.of(), null);
        }

        consoleUI.printInfo("Multiple local indexes matched " + chosenSuite.displayName() + ":");
        for (int i = 0; i < matches.size(); i++) {
            MatchedLocalIndex match = matches.get(i);
            String sha = match.shortCommitSha() != null ? match.shortCommitSha() : "unknown";
            consoleUI.printInfo("  " + ColorPalette.ACCENT + "[" + (i + 1) + "]" + ColorPalette.RESET
                    + " " + match.repositoryId()
                    + ColorPalette.MUTED + " (commit: " + sha + ", graph: " + match.graphStatusLabel()
                    + formatPickerGraphCounts(match.stats()) + ")"
                    + ColorPalette.RESET);
        }
        String indexChoice = prompt("Select local index [1-" + matches.size() + "] (default: 1): ");
        int matchIdx = 0;
        if (!indexChoice.isBlank()) {
            try {
                int parsed = Integer.parseInt(indexChoice.trim());
                if (parsed >= 1 && parsed <= matches.size()) {
                    matchIdx = parsed - 1;
                } else {
                    consoleUI.printWarning("Invalid local index selection '" + indexChoice + "', using default 1.");
                }
            } catch (NumberFormatException e) {
                consoleUI.printWarning("Invalid local index selection '" + indexChoice + "', using default 1.");
            }
        }
        MatchedLocalIndex chosenIndex = matches.get(matchIdx);
        consoleUI.printInfo("Selected: " + chosenSuite.displayName()
                + " (local index: " + chosenIndex.repositoryId() + ", graph: " + chosenIndex.graphStatusLabel()
                + formatSelectedGraphCounts(chosenIndex.stats()) + ")");
        return new OfficialRepoSelection(chosenIndex.repositoryId(), chosenSuite, chosenIndex.stats(), List.of(), null);
    }

    private OfficialRepoSelection selectCustomRepositoryAndQuestions(
            List<OfficialBenchmarkSuite> officialSuites,
            Map<String, RepositoryStatsDTO> indexedRepos) {
        if (indexedRepos.isEmpty()) {
            consoleUI.printError("No repositories are indexed yet. Cannot run a custom benchmark.");
            consoleUI.printInfo("Index your own codebase with: index <path_or_url> <repoId>");
            consoleUI.printInfo("Or index an official benchmark repo (JavaParser, Resilience4j, Ghidra) to use an official suite.");
            return null;
        }

        List<String> repoIds = new ArrayList<>(indexedRepos.keySet());
        String activeRepo = context != null ? context.getCurrentRepository() : null;
        int defaultRepoIdx = 1;
        consoleUI.printInfo("Your indexed repositories:");
        for (int i = 0; i < repoIds.size(); i++) {
            String repoId = repoIds.get(i);
            boolean isActive = activeRepo != null && activeRepo.equals(repoId);
            if (isActive) {
                defaultRepoIdx = i + 1;
            }
            RepositoryStatsDTO stats = indexedRepos.get(repoId);
            String graphLabel = normalizeGraphStatus(stats);
            String chunksSuffix = stats != null ? ", chunks: " + stats.getTotalChunks() : "";
            String graphSuffix = graphLabel != null ? ", graph: " + graphLabel : "";
            String countsSuffix = formatSelectedGraphCounts(stats);
            String activeTag = isActive ? ColorPalette.SUCCESS + " (active)" + ColorPalette.RESET : "";
            consoleUI.printInfo("  " + ColorPalette.ACCENT + "[" + (i + 1) + "]" + ColorPalette.RESET
                    + " " + repoId + activeTag
                    + ColorPalette.MUTED + " (" + (chunksSuffix.isEmpty() ? "indexed" : chunksSuffix.substring(2))
                    + graphSuffix + countsSuffix + ")" + ColorPalette.RESET);
        }

        String repoInput = prompt("Select indexed repository [1-" + repoIds.size() + "] (default: "
                + defaultRepoIdx + "): ");
        int chosenIdx = defaultRepoIdx - 1;
        if (!repoInput.isBlank()) {
            try {
                int parsed = Integer.parseInt(repoInput.trim());
                if (parsed >= 1 && parsed <= repoIds.size()) {
                    chosenIdx = parsed - 1;
                } else {
                    consoleUI.printWarning("Invalid repository selection '" + repoInput + "', using default "
                            + defaultRepoIdx + ".");
                }
            } catch (NumberFormatException e) {
                // Also accept typing a listed repository ID directly
                int byName = repoIds.indexOf(repoInput.trim());
                if (byName >= 0) {
                    chosenIdx = byName;
                } else {
                    consoleUI.printWarning("Invalid repository selection '" + repoInput + "', using default "
                            + defaultRepoIdx + ".");
                }
            }
        }

        String chosenRepoId = repoIds.get(chosenIdx);
        RepositoryStatsDTO chosenStats = indexedRepos.get(chosenRepoId);

        consoleUI.printInfo("Select benchmark mode for '" + chosenRepoId + "':");
        consoleUI.printInfo("  [1] Custom questions (enter your own questions interactively)");
        consoleUI.printInfo("  [2] Predefined suite or local JSON file");
        String modeChoice = prompt("Selection [1/2] (default: 1): ");

        if ("2".equals(modeChoice)) {
            OfficialBenchmarkSuite matchedOfficial = null;
            if (chosenStats != null) {
                Map<OfficialBenchmarkSuite, List<MatchedLocalIndex>> matched =
                        OfficialBenchmarkRegistry.matchRepositories(officialSuites, Map.of(chosenRepoId, chosenStats));
                for (OfficialBenchmarkSuite s : officialSuites) {
                    if (!matched.getOrDefault(s, List.of()).isEmpty()) {
                        matchedOfficial = s;
                        break;
                    }
                }
            }
            String defaultSuite = matchedOfficial != null ? matchedOfficial.suiteName() : DEFAULT_SUITE;
            String enteredSuite = prompt("Enter suite name or JSON path (default: " + defaultSuite + "): ");
            if (enteredSuite.isBlank()) {
                return new OfficialRepoSelection(chosenRepoId, matchedOfficial, chosenStats, List.of(), defaultSuite);
            }
            return new OfficialRepoSelection(chosenRepoId, null, chosenStats, List.of(), enteredSuite.trim());
        }

        if (!modeChoice.isBlank() && !"1".equals(modeChoice)) {
            consoleUI.printWarning("Invalid benchmark mode '" + modeChoice + "', using default 1 (Custom questions).");
        }

        consoleUI.printInfo("Enter custom questions (one per line, press Enter on an empty line to finish):");
        List<String> enteredQuestions = new ArrayList<>();
        while (true) {
            String q = prompt("? ");
            if (q.isBlank()) {
                break;
            }
            enteredQuestions.add(q);
        }
        if (enteredQuestions.isEmpty()) {
            consoleUI.printError("No questions entered. Aborting benchmark.");
            return null;
        }
        return new OfficialRepoSelection(chosenRepoId, null, chosenStats, enteredQuestions, null);
    }

    private Map<String, RepositoryStatsDTO> fetchIndexedRepositoryStats() {
        if (apiClient == null) {
            consoleUI.printError("Benchmark client is not initialized.");
            return null;
        }
        try {
            List<String> repoIds = apiClient.listRepositories();
            Map<String, RepositoryStatsDTO> result = new LinkedHashMap<>();
            if (repoIds != null) {
                for (String repoId : repoIds) {
                    if (repoId == null || repoId.isBlank()) {
                        continue;
                    }
                    result.put(repoId, fetchRepositoryStatsBestEffort(repoId));
                }
            }
            return result;
        } catch (ApiException e) {
            consoleUI.printError("Failed to list indexed repositories: " + e.getMessage());
            return null;
        }
    }

    private RepositoryStatsDTO fetchRepositoryStatsBestEffort(String repositoryId) {
        if (apiClient == null || repositoryId == null || repositoryId.isBlank()) {
            return null;
        }
        try {
            return apiClient.getRepositoryStats(repositoryId);
        } catch (Exception ignored) {
            return null;
        }
    }

    private OfficialBenchmarkSuite resolveOfficialSuiteForRepository(
            List<OfficialBenchmarkSuite> suites,
            String repositoryId,
            RepositoryStatsDTO stats) {
        if (stats != null) {
            Map<OfficialBenchmarkSuite, List<MatchedLocalIndex>> matched =
                    OfficialBenchmarkRegistry.matchRepositories(suites, Map.of(repositoryId, stats));
            for (OfficialBenchmarkSuite suite : suites) {
                if (!matched.getOrDefault(suite, List.of()).isEmpty()) {
                    return suite;
                }
            }
        }
        for (OfficialBenchmarkSuite suite : suites) {
            if (DEFAULT_SUITE.equals(suite.suiteName())) {
                return suite;
            }
        }
        return suites.isEmpty() ? null : suites.get(0);
    }

    private static boolean hasCommitSha(RepositoryStatsDTO stats) {
        return stats != null && stats.getCommitSha() != null && !stats.getCommitSha().isBlank();
    }

    private static String formatCompactGraphCounts(RepositoryStatsDTO stats) {
        if (stats == null || stats.getGraphNodeCount() == null || stats.getGraphEdgeCount() == null) {
            return "";
        }
        return formatCompactCount(stats.getGraphNodeCount()) + " nodes, "
                + formatCompactCount(stats.getGraphEdgeCount()) + " edges";
    }

    private static String formatPickerGraphCounts(RepositoryStatsDTO stats) {
        String compact = formatCompactGraphCounts(stats);
        return compact.isEmpty() ? "" : " | " + compact;
    }

    private static String formatSelectedGraphCounts(RepositoryStatsDTO stats) {
        if (stats == null || stats.getGraphNodeCount() == null || stats.getGraphEdgeCount() == null) {
            return "";
        }
        NumberFormat integerFormat = NumberFormat.getIntegerInstance(Locale.US);
        return ", " + integerFormat.format(stats.getGraphNodeCount()) + " nodes, "
                + integerFormat.format(stats.getGraphEdgeCount()) + " edges";
    }

    private static String formatCompactCount(long value) {
        NumberFormat compact = NumberFormat.getCompactNumberInstance(Locale.US, NumberFormat.Style.SHORT);
        compact.setMaximumFractionDigits(1);
        return compact.format(value);
    }

    private static String normalizeGraphStatus(RepositoryStatsDTO stats) {
        if (stats == null || stats.getEnrichmentStatus() == null || stats.getEnrichmentStatus().isBlank()) {
            return null;
        }
        return stats.getEnrichmentStatus().trim().toUpperCase(Locale.ROOT);
    }

    private static boolean supportsRankingModePrompt(String retrievalStrategy) {
        if (retrievalStrategy == null || retrievalStrategy.isBlank()) {
            return false;
        }
        String norm = retrievalStrategy.trim().toUpperCase(Locale.ROOT);
        return "HYBRID_RRF".equals(norm) || "DENSE_ONLY".equals(norm);
    }

    private String parseInteractiveRankingMode(String input) {
        if (input == null || input.isBlank()) {
            return "STRUCTURED";
        }
        String norm = input.trim().toUpperCase(Locale.ROOT);
        if ("1".equals(norm) || "STRUCTURED".equals(norm)) {
            return "STRUCTURED";
        }
        if ("2".equals(norm) || "LEGACY".equals(norm)) {
            return "LEGACY";
        }
        consoleUI.printWarning("Invalid ranking mode '" + input + "', using default STRUCTURED.");
        return "STRUCTURED";
    }

    private String parseHeuristicRankingMode(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        String norm = input.trim().toUpperCase(Locale.ROOT);
        if ("1".equals(norm) || "LEGACY".equals(norm)) {
            return "LEGACY";
        }
        if ("2".equals(norm) || "STRUCTURED".equals(norm)) {
            return "STRUCTURED";
        }
        consoleUI.printWarning("Invalid ranking mode '" + input + "', using server default.");
        return null;
    }

    private String parseRetrievalStrategy(String input) {
        String normalized = input.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "", "1", "HYBRID_RRF", "HYBRID" -> DEFAULT_STRATEGY;
            case "2", "DENSE_ONLY", "DENSE" -> "DENSE_ONLY";
            case "3", "SPARSE_ONLY", "SPARSE" -> "SPARSE_ONLY";
            default -> {
                // Keep the existing explicit ChatMode and AUTO options available to CLI callers.
                try {
                    yield ChatMode.valueOf(normalized).name();
                } catch (IllegalArgumentException e) {
                    consoleUI.printWarning("Invalid retrieval strategy '" + input + "', using default "
                            + DEFAULT_STRATEGY + " (1).");
                    yield DEFAULT_STRATEGY;
                }
            }
        };
    }

    private String prompt(String message) {
        System.out.print(message);
        System.out.flush();
        if (scanner != null && scanner.hasNextLine()) {
            return scanner.nextLine().trim();
        }
        return "";
    }

    private static boolean isBenchmarkOption(String arg) {
        if (arg == null) {
            return false;
        }
        String norm = arg.trim().toLowerCase(Locale.ROOT);
        return norm.startsWith("-")
                || "--repo".equals(norm)
                || "--repository".equals(norm)
                || "--suite".equals(norm)
                || "--dataset".equals(norm)
                || "--strategy".equals(norm)
                || "--mode".equals(norm)
                || "--top-k".equals(norm)
                || "--topk".equals(norm)
                || "--graph".equals(norm)
                || "--no-graph".equals(norm)
                || "--ranking-mode".equals(norm)
                || "--ranking".equals(norm)
                || "--details".equals(norm)
                || "--expand".equals(norm)
                || "--show-questions".equals(norm)
                || "--generate".equals(norm)
                || "--source-root".equals(norm);
    }

    private void printUsage() {
        consoleUI.printInfo("Usage:");
        System.out.print("""
                  benchmark ablation --repo ID [--suite NAME|PATH] [--output DIR]
                    --repo defaults to the current repository. Output is relative to the server export root (runs).
                    --suite javaparser-graph-rag (default), javaparser, another repository name,
                            a local JSON file, or --dataset PATH under the server dataset root
                    --arms core (A4,A5,A6,A9), standard (default), mechanisms, legacy-vs-structured,
                           matched (A5,A6,A9), or a comma-separated list such as A6,A9
                    --scoring STRUCTURED|LEGACY|BOTH (default: configured, both for legacy-vs-structured)
                    --cache-mode WARM|COLD (default WARM)  --cycles 1..100 (default 1)  --seed N (default 83)
                    --matched-budget  Share a candidate cap (100 unless --candidate-cap N overrides it)
                    --uniform-context Share context limits (20 documents, 16000 characters)
                    --candidate-cap 1..10000  --top-k 1..1000 (default 50)
                    --context-documents 1..20  --context-characters 1..16000
                    --depth-mode PRODUCTION|FIXED|BOTH (default FIXED)  --traversal policy|fixed|both (default policy)
                    Aliases: --cache, --depth. The table uses answer MRR@10 and overall hit, NDCG and recall.
                  Local evaluation (no backend):
                    benchmark verify --dir RUN [--verbose] [--output FILE] [--multi-repo]   Terminal status; --verbose prints JSON
                    benchmark analyze --dir RUN [--nim 0.02] [--metrics CSV | --all-metrics] [--output DIR]
                      Terminal highlights by default; --output writes analysis.json and analysis.md
                      [--family NAME=metric,metric] [--families FILE] [--tol N] [--comparison-b N] [--localization CSV]
                    benchmark power --dir RUN [--m 1] [--metric NAME] [--output FILE.md|FILE.json]
                      Terminal table by default; --output writes only the selected file
                    Analyze and power: --baseline A6 --candidate A9 --comparison 0 (defaults)
                    Repeat --dir for verify/analyze and --family for multiple hypothesis families.
                    All local commands: --seed 42 (default), --scripts-dir DIR or ASTRA_BENCHMARK_SCRIPTS_DIR.
                """);
        consoleUI.printInfo("  benchmark                                                    Interactive official repository picker");
        consoleUI.printInfo("  benchmark <repository>                                       Interactive execution for repository");
        consoleUI.printInfo("  benchmark <repository> --suite <name> [--generate]            Run predefined suite");
        consoleUI.printInfo("  benchmark <repository> --strategy hybrid                     Run default benchmark suite without prompts");
        consoleUI.printInfo("  benchmark <repository> \"<q1>\" [\"<q2>\" ...] [--generate]           Run custom questions");
        consoleUI.printInfo("  benchmark details [all|<#>|<start-end>]                          Inspect Question Results from last run");
        consoleUI.printInfo("  Options:");
        consoleUI.printInfo("    --repo, --repository <id>  Target repository name (disambiguates from subcommands)");
        consoleUI.printInfo("    --suite, --dataset <name|path>  javaparser-graph-rag (default, 30 queries), resilience4j-graph-rag, or ghidra-graph-rag");
        consoleUI.printInfo("                              Loads <name>.json or <name>-graph-rag.json from benchmarks/ or a local JSON path.");
        consoleUI.printInfo("    --strategy, --mode <mode>  1/hybrid/HYBRID_RRF (default), 2/dense/DENSE_ONLY, 3/sparse/SPARSE_ONLY");
        consoleUI.printInfo("                              AUTO or ChatMode also accepted");
        consoleUI.printInfo("    --graph / --no-graph       Enable or disable Code Graph expansion (HYBRID_RRF/AUTO)");
        consoleUI.printInfo("    --ranking-mode <mode>      Override heuristic ranking mode: LEGACY or STRUCTURED");
        consoleUI.printInfo("    --top-k <n>                Override retrieval topK (CLI default: 5; interactive default: 50)");
        consoleUI.printInfo("    --details                  Expand all Question Results tables immediately");
        consoleUI.printInfo("    --generate                 Opt-in generation and citation evaluation");
        consoleUI.printInfo("    --source-root <path>       Repository source root directory for citation validation");
    }

    private static final Map<String, String> SCRIPTS = Map.of(
            "verify", "verify_manifests.py", "analyze", "analyze_ablation.py", "power", "power_analysis.py");
    private static final Map<String, String> ALIASES = Map.of(
            "--cache-mode", "--cache", "--depth-mode", "--depth");
    private static final Set<String> SWITCHES = Set.of("--matched-budget", "--uniform-context", "--multi-repo", "--verbose", "--all-metrics");

    @FunctionalInterface
    interface ProcessExecutor {
        int run(List<String> command) throws IOException, InterruptedException;
    }

    private static int runProcess(List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (var output = process.getInputStream()) {
            output.transferTo(System.out);
            return process.waitFor();
        } finally {
            if (process.isAlive()) process.destroy();
        }
    }

    private static Map<String, String> options(List<String> args, Set<String> allowed) {
        return options(args, allowed, Map.of());
    }

    private static Map<String, String> options(List<String> args, Set<String> allowed,
                                                Map<String, List<String>> repeated) {
        var flags = new HashMap<String, String>();
        for (int i = 0; i < args.size(); i++) {
            String key = args.get(i);
            if (!allowed.contains(key)) throw new IllegalArgumentException("Unknown option: " + key);
            key = ALIASES.getOrDefault(key, key);
            if (flags.containsKey(key)) throw new IllegalArgumentException("Duplicate option: " + key);
            if (SWITCHES.contains(key)) {
                flags.put(key, "true");
            } else {
                if (++i >= args.size() || args.get(i).isBlank() || args.get(i).startsWith("--"))
                    throw new IllegalArgumentException("Missing value for " + key);
                if (repeated.containsKey(key)) repeated.get(key).add(args.get(i));
                else flags.put(key, args.get(i));
            }
        }
        return flags;
    }

    private void executeAblation(List<String> args) {
        var flags = options(args, Set.of("--repo", "--suite", "--dataset", "--arms", "--cache", "--cache-mode",
                "--cycles", "--seed", "--candidate-cap", "--top-k", "--context-documents", "--context-characters",
                "--output", "--scoring", "--traversal", "--depth", "--depth-mode", "--matched-budget", "--uniform-context"));
        String repo = flags.getOrDefault("--repo", context == null ? null : context.getCurrentRepository());
        if (repo == null || repo.isBlank()) throw new IllegalArgumentException("Specify --repo <id>");
        String suite = flags.get("--suite");
        String file = flags.get("--dataset");
        if (suite != null && file != null) throw new IllegalArgumentException("Select either --suite or --dataset");
        if (suite != null && BenchmarkDatasetProvider.isDatasetPath(suite)) {
            file = suite;
            suite = null;
        }
        String arms = flags.getOrDefault("--arms", "standard").trim().toUpperCase(Locale.ROOT);
        arms = switch (arms) {
            case "CORE" -> "A4,A5,A6,A9";
            case "STANDARD", "MECHANISMS", "LEGACY-VS-STRUCTURED", "MATCHED", "SCORING" ->
                    arms.toLowerCase(Locale.ROOT);
            default -> String.join(",", java.util.Arrays.stream(arms.split(",", -1)).map(String::trim).toList());
        };
        AblationRunOptions.arms(arms);
        String scoring = flags.get("--scoring");
        if (scoring != null) {
            scoring = scoring.toUpperCase(Locale.ROOT);
            if (!Set.of("STRUCTURED", "LEGACY", "BOTH").contains(scoring))
                throw new IllegalArgumentException("Choose STRUCTURED, LEGACY or BOTH for --scoring");
        }
        if (flags.containsKey("--matched-budget")) flags.putIfAbsent("--candidate-cap", "100");
        if (flags.containsKey("--uniform-context")) {
            flags.putIfAbsent("--context-documents", "20");
            flags.putIfAbsent("--context-characters", "16000");
        }
        var request = new AblationRequest(repo, suite, file, arms,
                WarmColdState.valueOf(flags.getOrDefault("--cache", "WARM").toUpperCase(Locale.ROOT)),
                number(flags, "--cycles"), Long.valueOf(flags.getOrDefault("--seed", "83")),
                number(flags, "--candidate-cap"), number(flags, "--top-k"),
                number(flags, "--context-documents"), number(flags, "--context-characters"),
                flags.get("--output"), scoring, flags.get("--traversal"), flags.get("--depth"));
        request.fixedTraversalModes();
        request.productionDepthModes();
        var report = apiClient.runAblation(request);
        var rows = apiClient.comparisonRows(report);
        if (rows == null || rows.isEmpty()) {
            System.out.println("Export: " + report.directory() + " (no comparison rows returned)");
            return;
        }
        var table = new TableRenderer("Arm", "Answer MRR@10", "Hit@5", "NDCG@10", "Recall@25", "p50 ms", "p95 ms");
        for (var row : rows) {
            table.addRow(row.arm(), formatNum(row.answerMrr()), formatNum(row.hit5()), formatNum(row.ndcg10()),
                    formatNum(row.recall25()), row.p50() == null ? "-" : row.p50().toString(),
                    row.p95() == null ? "-" : row.p95().toString());
        }
        consoleUI.printTable(table);
        System.out.println("Export: " + report.directory());
    }

    static Path resolveScript(Path cwd, String override, String environment, String script) {
        String directory = override != null ? override : environment;
        var roots = new ArrayList<Path>();
        if (directory != null && !directory.isBlank()) {
            roots.add(cwd.resolve(directory));
        } else {
            roots.add(cwd.resolve("scripts/benchmark_eval"));
            if (cwd.getParent() != null) roots.add(cwd.getParent().resolve("scripts/benchmark_eval"));
        }
        for (Path root : roots) {
            var file = root.resolve(script).normalize();
            if (Files.isRegularFile(file) && Files.isReadable(file)) return file;
        }
        throw new IllegalArgumentException("Cannot find " + script + ". Set --scripts-dir or ASTRA_BENCHMARK_SCRIPTS_DIR.");
    }

    private void offline(String action, List<String> args) throws IOException, InterruptedException {
        var allowed = new HashSet<>(List.of("--dir", "--scripts-dir", "--seed", "--output"));
        if ("verify".equals(action)) allowed.addAll(List.of("--multi-repo", "--verbose"));
        else allowed.addAll(List.of("--baseline", "--candidate", "--comparison"));
        if ("analyze".equals(action)) allowed.addAll(List.of("--nim", "--tol", "--metrics", "--all-metrics", "--comparison-b",
                "--family", "--families", "--localization"));
        if ("power".equals(action)) allowed.addAll(List.of("--m", "--metric"));
        var directories = new ArrayList<String>();
        var families = new ArrayList<String>();
        var flags = options(args, allowed, Map.of("--dir", directories, "--family", families));
        if (directories.isEmpty()) throw new IllegalArgumentException("Specify --dir <existing run directory>");
        if ("power".equals(action) && directories.size() != 1)
            throw new IllegalArgumentException("Power accepts a single --dir");
        for (String directory : directories) {
            if (!Files.isDirectory(Path.of(directory)))
                throw new IllegalArgumentException("Missing --dir directory: " + directory);
        }
        Path script = resolveScript(Path.of("").toAbsolutePath(), flags.get("--scripts-dir"),
                System.getenv("ASTRA_BENCHMARK_SCRIPTS_DIR"), SCRIPTS.get(action));
        var command = new ArrayList<>(List.of("python3", "-B", script.toString()));
        command.addAll(directories);
        command.addAll(List.of("--seed", flags.getOrDefault("--seed", "42")));
        for (var family : families) command.addAll(List.of("--family", family));
        if (!"verify".equals(action)) {
            String baseline = flags.getOrDefault("--baseline", "A6");
            String candidate = flags.getOrDefault("--candidate", "A9");
            if (baseline.equalsIgnoreCase(candidate) || baseline.contains(",") || candidate.contains(","))
                throw new IllegalArgumentException("Select two distinct single arms");
            command.addAll(List.of("--arms", baseline + "," + candidate));
        }
        if ("analyze".equals(action)) command.addAll(List.of("--nim", flags.getOrDefault("--nim", "0.02")));
        if ("power".equals(action)) command.addAll(List.of("--m", flags.getOrDefault("--m", "1")));
        for (var key : List.of("--metric", "--metrics", "--tol", "--comparison", "--comparison-b",
                "--families", "--localization")) {
            if (flags.containsKey(key)) command.addAll(List.of(key, flags.get(key)));
        }
        for (var key : List.of("--multi-repo", "--verbose", "--all-metrics")) {
            if (flags.containsKey(key)) command.add(key);
        }
        String output = flags.get("--output");
        if (output != null) command.addAll(List.of("--output", output));
        int exit = executor.run(List.copyOf(command));
        if (exit != 0) {
            consoleUI.printError("benchmark " + action + " exited with code " + exit);
        } else if (output != null && !flags.containsKey("--verbose")) {
            System.out.println("Output: " + output);
        }
    }

    private static Integer number(java.util.Map<String, String> options, String key) {
        return options.containsKey(key) ? Integer.valueOf(options.get(key)) : null;
    }

    private CommandResult handleDetailsSubcommand(String selector) {
        BenchmarkResponse last = (context != null) ? context.getLastBenchmarkResponse() : null;
        if (last == null) {
            consoleUI.printWarning("No benchmark results available in this session. Run 'benchmark' first.");
            return CommandResult.SUCCESS;
        }
        List<QueryBenchmarkResultDTO> results = last.getResults();
        if (results == null || results.isEmpty()) {
            consoleUI.printInfo("Last benchmark run has no per-question results to display.");
            return CommandResult.SUCCESS;
        }
        int[] range = parseQuestionRange(selector, results.size());
        if (range == null) {
            consoleUI.printWarning("Invalid question selector '" + selector
                    + "'. Use 'all', a question number (e.g. '3'), or a range (e.g. '1-10').");
            return CommandResult.SUCCESS;
        }
        printQuestionDetails(last, range[0], range[1]);
        return CommandResult.SUCCESS;
    }

    private static boolean shouldPrintEnrichmentTip(boolean useGraph,
                                                      String effStrategy,
                                                      String graphLabel,
                                                      BenchmarkResponse response) {
        if (!useGraph || !supportsGraphToggle(effStrategy) || response == null) {
            return false;
        }
        if ("Enabled (COHERENT)".equalsIgnoreCase(graphLabel)) {
            return false;
        }
        String status = response.getGraphStatus() != null
                ? response.getGraphStatus().trim().toUpperCase(Locale.ROOT)
                : "";
        if ("COHERENT".equals(status)
                || "COHERENT_NO_HITS".equals(status)
                || "SKIPPED_BY_INTENT".equals(status)
                || "DISABLED".equals(status)) {
            return false;
        }
        if ("SKIPPED_UNENRICHED".equals(status)
                || "NOT_INDEXED".equals(status)
                || "ABSENT".equals(status)
                || "UNENRICHED".equals(status)
                || "UNAVAILABLE".equals(status)) {
            return true;
        }
        return isEnrichmentSkippedMessage(response.getGraphFallbackReason());
    }

    private static boolean isEnrichmentSkippedMessage(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("enrich")
                || lower.contains("not indexed")
                || lower.contains("no active graph")
                || lower.contains("skipped_unenriched")
                || lower.contains("status=absent");
    }

    private static boolean supportsGraphToggle(String retrievalStrategy) {
        if (retrievalStrategy == null || retrievalStrategy.isBlank()) {
            return false;
        }
        String norm = retrievalStrategy.trim().toUpperCase(Locale.ROOT);
        return !"DENSE_ONLY".equals(norm) && !"SPARSE_ONLY".equals(norm);
    }

    private void displayBenchmarkResults(BenchmarkResponse response, boolean showDetails, boolean interactiveRun,
            boolean useGraph) {
        BenchmarkSummaryDTO summary = response.getSummary();
        boolean hasFailures = summary != null && summary.getFailedQueries() > 0;

        consoleUI.printHeader("RETRIEVAL BENCHMARK RESULTS");

        if (hasFailures) {
            consoleUI.printWarning(
                    "[FAILED] Benchmark execution completed with " + summary.getFailedQueries() + " failure(s).");
        } else {
            consoleUI.printSuccess("[SUCCESS] Benchmark execution completed successfully.");
        }

        System.out.println();

        // 1. Overview Table
        TableRenderer overviewTable = new TableRenderer("Repo", "Mode", "Queries", "Success", "Failed", "Avg Latency",
                "Avg Chunks");
        overviewTable.addRow(
                response.getRepositoryName() != null ? response.getRepositoryName() : response.getRepositoryId(),
                response.getMode() != null ? response.getMode() : response.getSuiteName(),
                String.valueOf(summary != null ? summary.getTotalQueries() : 0),
                String.valueOf(summary != null ? summary.getSuccessfulQueries() : 0),
                String.valueOf(summary != null ? summary.getFailedQueries() : 0),
                String.format("%.1f ms", summary != null ? summary.getAvgTotalLatencyMs() : 0.0),
                String.format("%.2f", summary != null ? summary.getAvgRetrievedChunks() : 0.0));
        consoleUI.printTable(overviewTable);
        System.out.println();

        // 1.5. Operational Performance Metrics Table
        if (summary != null) {
            TableRenderer perfTable = new TableRenderer("Strategy", "Graph RAG", "Avg Latency", "p50 Latency",
                    "p95 Latency", "Max Latency", "Timeouts");
            String effStrategy = response.getEffectiveStrategy() != null ? response.getEffectiveStrategy()
                    : response.getRetrievalConfiguration();
            String graphLabel = formatGraphLabel(effStrategy, response.getGraphEnabled(), response.getGraphStatus());
            perfTable.addRow(
                    effStrategy != null ? effStrategy : "-",
                    graphLabel,
                    String.format("%.1f ms", summary.getAvgTotalLatencyMs()),
                    String.format("%.1f ms", summary.getP50LatencyMs()),
                    String.format("%.1f ms", summary.getP95LatencyMs()),
                    String.format("%.1f ms", summary.getMaxLatencyMs()),
                    String.valueOf(summary.getTimeoutCount()));
            consoleUI.printTable(perfTable);
            if (response.getGraphFallbackReason() != null && !response.getGraphFallbackReason().isBlank()) {
                consoleUI.printWarning("Graph RAG fallback (" + response.getGraphStatus() + "): "
                        + response.getGraphFallbackReason());
            } else if ("COHERENT_NO_HITS".equalsIgnoreCase(response.getGraphStatus())) {
                consoleUI.printInfo("Graph RAG: Coherent graph traversed with 0 additional chunk hits.");
            } else if ("NOT_RUN".equalsIgnoreCase(response.getGraphStatus())) {
                consoleUI.printInfo("Graph RAG: Graph traversal did not execute for this run.");
            }
            if (shouldPrintEnrichmentTip(useGraph, effStrategy, graphLabel, response)) {
                String targetRepo = response.getRepositoryName() != null
                        ? response.getRepositoryName()
                        : (response.getRepositoryId() != null ? response.getRepositoryId() : "");
                if (!targetRepo.isBlank()) {
                    System.out.println();
                    consoleUI.printInfo("Tip: Run 'enrich " + targetRepo + "' first, or re-run with '--no-graph'.");
                }
            }
            System.out.println();
        }

        // 2. Retrieval Quality Metrics Table (if ground truth available)
        if (summary != null && summary.isHasGroundTruth()) {
            consoleUI.printSection("Retrieval Quality Metrics (Ground Truth)");
            TableRenderer qualityTable = new TableRenderer("Metric", "Cutoff @ 3", "Cutoff @ 5", "Cutoff @ 25");
            qualityTable.addRow("Hit Rate", formatPct(summary.getHitRateAt3()), formatPct(summary.getHitRateAt5()),
                    formatPct(summary.getHitRateAt25()));
            qualityTable.addRow("Recall", formatPct(summary.getRecallAt3()), formatPct(summary.getRecallAt5()),
                    formatPct(summary.getRecallAt25()));
            qualityTable.addRow("Precision", formatPct(summary.getPrecisionAt3()), formatPct(summary.getPrecisionAt5()),
                    formatPct(summary.getPrecisionAt25()));
            qualityTable.addRow("NDCG", formatNum(summary.getNdcgAt3()), formatNum(summary.getNdcgAt5()),
                    formatNum(summary.getNdcgAt25()));
            consoleUI.printTable(qualityTable);
            printCutoffMetrics(summary);

            TableRenderer globalTable = new TableRenderer("MRR", "Context Precision", "Context Recall");
            globalTable.addRow(formatNum(summary.getMrr()), formatNum(summary.getContextPrecision()),
                    formatNum(summary.getContextRecall()));
            consoleUI.printTable(globalTable);
            System.out.println();
        } else {
            consoleUI.printInfo(
                    "Note: Retrieval quality metrics (Recall, Precision, MRR, NDCG) are omitted because no ground truth relevance annotations were provided.");
            System.out.println();
        }

        // 2.5 Generation Evaluation & Citation Summary (if generation evaluation was enabled)
        BenchmarkGenerationSummaryDTO genSummary = summary != null ? summary.getGenerationSummary() : null;
        if (genSummary != null) {
            consoleUI.printSection("Generation Quality & Semantic Evaluation");

            TableRenderer genOverview = new TableRenderer("Evaluated", "Success", "Failed", "Batches",
                    "Avg Gen Latency", "Avg Judge Latency", "Total Tokens", "Avg Tokens");
            genOverview.addRow(
                    String.valueOf(genSummary.getTotalQueriesEvaluated()),
                    String.valueOf(genSummary.getSuccessfulGenerations()),
                    String.valueOf(genSummary.getFailedGenerations()),
                    String.valueOf(genSummary.getBatchCount()),
                    genSummary.getAverageGenerationLatencyMs() != null ? String.format("%.1f ms", genSummary.getAverageGenerationLatencyMs()) : "N/A",
                    genSummary.getAverageJudgeLatencyMs() != null ? String.format("%.1f ms", genSummary.getAverageJudgeLatencyMs()) : "N/A",
                    genSummary.getTotalTokens() != null ? String.valueOf(genSummary.getTotalTokens()) : "N/A",
                    genSummary.getAverageTokensPerQuery() != null ? String.format("%.1f", genSummary.getAverageTokensPerQuery()) : "N/A"
            );
            consoleUI.printTable(genOverview);
            System.out.println();

            TableRenderer genQuality = new TableRenderer("Faithfulness", "Relevancy", "Correctness (Approx)",
                    "Citation Precision", "Ungrounded Claims");
            genQuality.addRow(
                    formatPct(genSummary.getAverageFaithfulness()),
                    formatPct(genSummary.getAverageRelevancy()),
                    formatPct(genSummary.getAverageCorrectness()),
                    formatPct(genSummary.getAverageCitationPrecision()),
                    genSummary.getTotalUngroundedClaims() != null ? String.valueOf(genSummary.getTotalUngroundedClaims()) : "0"
            );
            consoleUI.printTable(genQuality);
            System.out.println();

            consoleUI.printSection("Citation Verification Summary");
            TableRenderer citeTable = new TableRenderer("Citation Correctness", "Expected Source Recall",
                    "Attempted", "Valid Syntax", "Structurally Valid", "Revision Status");
            citeTable.addRow(
                    formatPct(genSummary.getAverageCitationCorrectness()),
                    formatPct(genSummary.getAverageExpectedSourceRecall()),
                    String.valueOf(genSummary.getTotalCitationsAttempted()),
                    String.valueOf(genSummary.getTotalCitationsValidSyntax()),
                    String.valueOf(genSummary.getTotalCitationsStructurallyValid()),
                    genSummary.getRevisionStatus() != null ? genSummary.getRevisionStatus() : "N/A"
            );
            consoleUI.printTable(citeTable);
            System.out.println();
        }

        // 3. Per-Question Detailed Results (collapsed dropdown by default)
        List<QueryBenchmarkResultDTO> results = response.getResults();
        if (results != null && !results.isEmpty()) {
            if (showDetails) {
                printQuestionDetails(response, 0, results.size() - 1);
            } else {
                printCollapsedQuestionPreview(results);
                if (interactiveRun && scanner != null && scanner.hasNextLine()) {
                    String expandChoice = prompt(
                            "Expand detailed Question Results? [y/N / # / start-end]: ");
                    if (!expandChoice.isBlank()
                            && !"n".equalsIgnoreCase(expandChoice)
                            && !"no".equalsIgnoreCase(expandChoice)) {
                        int[] range = parseQuestionRange(expandChoice, results.size());
                        if (range != null) {
                            printQuestionDetails(response, range[0], range[1]);
                        } else {
                            consoleUI.printWarning("Invalid selection '" + expandChoice
                                    + "'. Run 'benchmark details [all|<#>|<start-end>]' to view Question Results.");
                        }
                    } else {
                        consoleUI.printInfo(
                                "Tip: Run 'benchmark details' (or 'benchmark details <#|start-end>') anytime to inspect full Question Results.");
                    }
                } else {
                    consoleUI.printInfo(
                            "Tip: Run 'benchmark details' (or 'benchmark details <#|start-end>') to expand full Question Results.");
                }
            }
        }
    }

    private void printCollapsedQuestionPreview(List<QueryBenchmarkResultDTO> results) {
        int total = results.size();
        int shown = Math.min(total, COLLAPSED_PREVIEW_LIMIT);
        consoleUI.printSection("[>] Question Results (" + total + " total, collapsed preview: first " + shown + ")");

        TableRenderer previewTable = new TableRenderer("#", "Query", "Status", "Latency", "Chunks", "Hits");
        for (int i = 0; i < shown; i++) {
            QueryBenchmarkResultDTO qr = results.get(i);
            long latency = qr.getOperationalMetrics() != null ? qr.getOperationalMetrics().getTotalLatencyMs() : 0L;
            int chunkCount = qr.getRetrievedChunks() != null ? qr.getRetrievedChunks().size() : 0;
            String hits = formatHitSummary(qr);
            previewTable.addRow(
                    String.valueOf(i + 1),
                    truncateQuery(qr.getQuery()),
                    qr.getStatus() != null ? qr.getStatus() : "-",
                    latency + " ms",
                    String.valueOf(chunkCount),
                    hits);
        }
        consoleUI.printTable(previewTable);
        if (total > shown) {
            consoleUI.printInfo("   ... " + (total - shown) + " more question(s) hidden.");
        }
        System.out.println();
    }

    private void printQuestionDetails(BenchmarkResponse response, int startIdx, int endIdx) {
        List<QueryBenchmarkResultDTO> results = response.getResults();
        int total = results.size();
        consoleUI.printSection("[v] Question Results (" + (startIdx + 1) + "-" + (endIdx + 1) + " of " + total + ")");
        for (int i = startIdx; i <= endIdx; i++) {
            QueryBenchmarkResultDTO qr = results.get(i);
            String qStatus = qr.getStatus();
            long latency = qr.getOperationalMetrics() != null ? qr.getOperationalMetrics().getTotalLatencyMs() : 0;
            int chunkCount = qr.getRetrievedChunks() != null ? qr.getRetrievedChunks().size() : 0;

            System.out.printf("[%d/%d] %s (%s, %d ms, %d chunks)%n",
                    i + 1, total, qr.getQuery(), qStatus, latency, chunkCount);

            if (qr.getGraphStatus() != null && !qr.getGraphStatus().isBlank()) {
                StringBuilder graphLine = new StringBuilder("   Graph: ").append(qr.getGraphStatus());
                if ("COHERENT".equalsIgnoreCase(qr.getGraphStatus()) && qr.getGraphCandidateCount() != null) {
                    graphLine.append(" (").append(qr.getGraphCandidateCount()).append(" hit(s))");
                }
                if (qr.getGraphFallbackReason() != null && !qr.getGraphFallbackReason().isBlank()) {
                    graphLine.append(" - ").append(qr.getGraphFallbackReason());
                }
                System.out.println(graphLine);
            }

            if ("FAILED".equalsIgnoreCase(qStatus)) {
                consoleUI.printError("   Error: " + qr.getErrorMessage());
            } else if (qr.getRetrievedChunks() != null && !qr.getRetrievedChunks().isEmpty()) {
                List<RetrievedChunkDTO> displayChunks = qr.getRetrievedChunks();
                if (response.getTopK() > 0 && displayChunks.size() > response.getTopK()) {
                    displayChunks = displayChunks.subList(0, Math.min(displayChunks.size(), response.getTopK()));
                }
                try {
                    TableRenderer chunkTable = BenchmarkTableFormatter.formatChunksTable(displayChunks,
                            qr.isHasGroundTruth());
                    consoleUI.printTable(chunkTable);
                } catch (Exception e) {
                    consoleUI.printWarning("   Could not render chunks table: " + e.getMessage());
                }

                for (RetrievedChunkDTO chunk : displayChunks) {
                    if (chunk != null && Boolean.TRUE.equals(chunk.getRelevant()) && chunk.getMatchReason() != null) {
                        System.out.printf("   [#%d] Matched: %s%n", chunk.getRank(), chunk.getMatchReason());
                    }
                }

                if (qr.getUnmatchedGroundTruths() != null && !qr.getUnmatchedGroundTruths().isEmpty()) {
                    System.out.println("   Unmatched Ground Truths (" + qr.getUnmatchedGroundTruths().size() + "):");
                    for (var ugt : qr.getUnmatchedGroundTruths()) {
                        System.out.printf("     - %s (%s) [Grade %d]%s%n",
                                ugt.getFilePath() != null ? ugt.getFilePath() : "-",
                                ugt.getSymbol() != null ? ugt.getSymbol() : "-",
                                ugt.getRelevance(),
                                (ugt.getStartLine() != null && ugt.getEndLine() != null)
                                        ? String.format(" [Lines %d-%d]", ugt.getStartLine(), ugt.getEndLine())
                                        : "");
                    }
                }
            }

            if (qr.getGenerationResult() != null) {
                QueryGenerationResultDTO gen = qr.getGenerationResult();
                System.out.println("   Generation Status: " + gen.getStatus()
                        + (qr.getGenerationLatencyMs() != null ? ", Gen Latency: " + qr.getGenerationLatencyMs() + " ms" : "")
                        + (qr.getJudgeLatencyMs() != null ? ", Judge Latency: " + qr.getJudgeLatencyMs() + " ms" : "")
                        + (qr.getTotalTokens() != null ? ", Tokens: " + qr.getTotalTokens() : ""));
                if (gen.getGeneratedAnswer() != null && !gen.getGeneratedAnswer().isBlank()) {
                    System.out.println("   Answer: " + gen.getGeneratedAnswer().trim());
                }
                if ("FAILED".equalsIgnoreCase(gen.getStatus())) {
                    consoleUI.printWarning("   Generation Error: " + gen.getFailureReason());
                } else {
                    System.out.printf("   Faithfulness: %s | Relevancy: %s | Correctness: %s | Citation Precision: %s%n",
                            formatPct(gen.getFaithfulness()),
                            formatPct(gen.getRelevancy()),
                            formatPct(gen.getCorrectness()),
                            formatPct(gen.getCitationPrecision()));
                }
            }

            if (qr.getCitationValidation() != null) {
                CitationValidationDTO cite = qr.getCitationValidation();
                System.out.printf("   Citations: %d attempted, %d valid syntax, %d structurally valid (Correctness: %s, Expected Recall: %s, Revision: %s)%n",
                        cite.getTotalCitations(),
                        cite.getValidSyntaxCitations(),
                        cite.getStructurallyValidCitations(),
                        formatPct(cite.getCitationCorrectness()),
                        formatPct(cite.getExpectedSourceRecall()),
                        cite.getRevisionStatus() != null ? cite.getRevisionStatus() : "N/A");
            }
            System.out.println();
        }
    }

    static int[] parseQuestionRange(String selector, int total) {
        if (total <= 0) {
            return null;
        }
        String raw = selector != null ? selector.trim().toLowerCase(Locale.ROOT) : "";
        if (raw.isEmpty() || "all".equals(raw) || "y".equals(raw) || "yes".equals(raw)) {
            return new int[] { 0, total - 1 };
        }
        int dashIdx = raw.indexOf('-');
        if (dashIdx > 0 && dashIdx < raw.length() - 1) {
            try {
                int start = Integer.parseInt(raw.substring(0, dashIdx).trim());
                int end = Integer.parseInt(raw.substring(dashIdx + 1).trim());
                if (start > end) {
                    int tmp = start;
                    start = end;
                    end = tmp;
                }
                int clampedStart = Math.max(1, Math.min(total, start));
                int clampedEnd = Math.max(1, Math.min(total, end));
                return new int[] { clampedStart - 1, clampedEnd - 1 };
            } catch (NumberFormatException e) {
                return null;
            }
        }
        try {
            int single = Integer.parseInt(raw);
            if (single < 1 || single > total) {
                return null;
            }
            return new int[] { single - 1, single - 1 };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String truncateQuery(String query) {
        if (query == null) {
            return "-";
        }
        String singleLine = query.replaceAll("\\s+", " ").trim();
        if (singleLine.length() <= MAX_PREVIEW_QUERY_CHARS) {
            return singleLine;
        }
        return singleLine.substring(0, MAX_PREVIEW_QUERY_CHARS - 3) + "...";
    }

    private static String formatHitSummary(QueryBenchmarkResultDTO qr) {
        if (qr == null) {
            return "-";
        }
        if ("FAILED".equalsIgnoreCase(qr.getStatus())) {
            return "FAILED";
        }
        if (!qr.isHasGroundTruth() || qr.getRetrievedChunks() == null) {
            return "-";
        }
        long matches = qr.getRetrievedChunks().stream()
                .filter(c -> c != null && Boolean.TRUE.equals(c.getRelevant()))
                .count();
        return matches + " match(es)";
    }

    private static String formatGraphLabel(String strategy, Boolean graphEnabled, String graphStatus) {
        if ("DENSE".equalsIgnoreCase(strategy) || "SPARSE".equalsIgnoreCase(strategy)
                || "DENSE_ONLY".equalsIgnoreCase(strategy) || "SPARSE_ONLY".equalsIgnoreCase(strategy)) {
            return "N/A (" + strategy + ")";
        }
        String base = graphEnabled == null ? "Default" : (graphEnabled ? "Enabled" : "Disabled");
        if (graphStatus == null || graphStatus.isBlank()) {
            return base;
        }
        String norm = graphStatus.trim().toUpperCase(Locale.ROOT);
        if ("DISABLED".equals(norm)) {
            return "Disabled";
        }
        if ("COHERENT_NO_HITS".equals(norm)) {
            return base + " (COHERENT, 0 hits)";
        }
        return base + " (" + norm + ")";
    }

    private void printCutoffMetrics(BenchmarkSummaryDTO summary) {
        var at50 = summary.getCutoffMetrics() == null ? null : summary.getCutoffMetrics().get(50);
        TableRenderer metrics = new TableRenderer("Metric", "@3", "@5", "@10", "@20", "@25", "@50");
        metrics.addRow("MAP@K", formatNum(mapAt(summary, 3)), formatNum(mapAt(summary, 5)),
                formatNum(mapAt(summary, 10)), formatNum(mapAt(summary, 20)), formatNum(mapAt(summary, 25)), formatNum(mapAt(summary, 50)));
        metrics.addRow("Answer-only Hit Rate", formatPct(summary.getAnswerHitRateAt3()),
                formatPct(summary.getAnswerHitRateAt5()), formatPct(summary.getAnswerHitRateAt10()),
                formatPct(summary.getAnswerHitRateAt20()), formatPct(summary.getAnswerHitRateAt25()),
                formatPct(at50 == null ? null : at50.answerHitRate()));
        metrics.addRow("Answer-only MRR", formatNum(summary.getAnswerMrrAt3()),
                formatNum(summary.getAnswerMrrAt5()), formatNum(summary.getAnswerMrrAt10()),
                formatNum(summary.getAnswerMrrAt20()), formatNum(summary.getAnswerMrrAt25()),
                formatNum(at50 == null ? null : at50.answerReciprocalRank()));
        metrics.addRow("Answer-only NDCG", formatNum(summary.getAnswerNdcgAt3()),
                formatNum(summary.getAnswerNdcgAt5()), formatNum(summary.getAnswerNdcgAt10()),
                formatNum(summary.getAnswerNdcgAt20()), formatNum(summary.getAnswerNdcgAt25()),
                formatNum(at50 == null ? null : at50.answerNdcg()));
        var anchors = new ArrayList<String>();
        anchors.add("Anchor-only MRR");
        for (int k : List.of(3, 5, 10, 20, 25, 50)) {
            var value = summary.getCutoffMetrics() == null ? null : summary.getCutoffMetrics().get(k);
            anchors.add(formatNum(value == null ? null : value.anchorOnlyMrr()));
        }
        metrics.addRow(anchors.toArray(String[]::new));
        consoleUI.printTable(metrics);
    }

    private static Double mapAt(BenchmarkSummaryDTO summary, int cutoff) {
        CutoffMetricsDTO metrics = summary.getCutoffMetrics() == null ? null : summary.getCutoffMetrics().get(cutoff);
        return metrics == null ? null : metrics.averagePrecision();
    }

    private String formatPct(Double val) {
        if (val == null)
            return "N/A";
        return String.format("%.1f%%", val * 100.0);
    }

    private String formatNum(Double val) {
        if (val == null)
            return "N/A";
        return String.format("%.4f", val);
    }
}
