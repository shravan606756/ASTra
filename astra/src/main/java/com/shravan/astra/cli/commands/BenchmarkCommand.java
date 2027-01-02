package com.shravan.astra.cli.commands;

import com.shravan.astra.cli.client.ApiClient;
import com.shravan.astra.cli.client.ApiException;
import com.shravan.astra.cli.shell.CommandResult;
import com.shravan.astra.cli.shell.ShellContext;
import com.shravan.astra.cli.ui.BenchmarkTableFormatter;
import com.shravan.astra.cli.ui.BunnyState;
import com.shravan.astra.cli.ui.ColorPalette;
import com.shravan.astra.cli.ui.ConsoleUI;
import com.shravan.astra.cli.ui.TableRenderer;
import com.shravan.astra.dto.request.BenchmarkRequest;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.dto.response.BenchmarkGenerationSummaryDTO;
import com.shravan.astra.dto.response.BenchmarkResponse;
import com.shravan.astra.dto.response.BenchmarkSummaryDTO;
import com.shravan.astra.dto.response.CitationValidationDTO;
import com.shravan.astra.dto.response.CutoffMetricsDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.RetrievedChunkDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO;
import com.shravan.astra.dto.response.QueryGenerationResultDTO;
import com.shravan.astra.dto.response.RepositoryStatsDTO;
import com.shravan.astra.model.benchmark.BenchmarkSuiteCatalog;
import com.shravan.astra.model.benchmark.BenchmarkSuiteCatalog.BuiltInSuiteSummary;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry.MatchedLocalIndex;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry.OfficialBenchmarkSuite;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.astra.dto.request.AblationRequest;
import com.shravan.astra.dto.response.AblationReport.WarmColdState;
import com.shravan.astra.service.evaluation.BenchmarkDatasetProvider;
import com.shravan.astra.service.evaluation.ablation.AblationArm;
import com.shravan.astra.service.evaluation.ablation.AblationRunOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * CLI command to execute deterministic retrieval benchmarks against an indexed
 * repository.
 * Supports both predefined ground-truth benchmark suites and developer-provided
 * custom questions.
 */
public class BenchmarkCommand implements Command {

    private static final Logger log = LoggerFactory.getLogger(BenchmarkCommand.class);
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final int COLLAPSED_PREVIEW_LIMIT = 5;
    private static final int MAX_PREVIEW_QUERY_CHARS = 42;
    private static final String DETAILS_SUBCOMMAND = "details";
    private static final String DEFAULT_SUITE = BenchmarkDatasetProvider.DEFAULT_SUITE;
    private static final String DEFAULT_STRATEGY = "HYBRID_RRF";

    private final ApiClient apiClient;
    private final ShellContext context;
    private final ConsoleUI consoleUI;
    private final Scanner scanner;
    private final ProcessResultExecutor executor;

    public BenchmarkCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI) {
        this(apiClient, context, consoleUI, new Scanner(System.in));
    }

    public BenchmarkCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI, Scanner scanner) {
        this(apiClient, context, consoleUI, scanner, BenchmarkCommand::runProcessOutput, true);
    }

    BenchmarkCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI, Scanner scanner,
                     ProcessExecutor executor) {
        this(apiClient, context, consoleUI, scanner,
                command -> new ProcessOutput(executor.run(command), "", List.of()), true);
    }

    static BenchmarkCommand withProcessOutputExecutor(
            ApiClient apiClient,
            ShellContext context,
            ConsoleUI consoleUI,
            Scanner scanner,
            ProcessResultExecutor executor) {
        return new BenchmarkCommand(apiClient, context, consoleUI, scanner, executor, true);
    }

    private BenchmarkCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI, Scanner scanner,
                             ProcessResultExecutor executor, boolean ignored) {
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
        return "Run single retrieval benchmark or multi-arm ablation evaluation (--ablation)";
    }

    @Override
    public CommandResult execute(List<String> args) {
        if (!args.isEmpty()) {
            String first = args.getFirst().toLowerCase(Locale.ROOT);
            if ("help".equals(first) || "--help".equals(first) || "-h".equals(first)
                    || args.contains("--help") || args.contains("-h")) {
                printUsage();
                return CommandResult.SUCCESS;
            }
            if ("--list-suites".equals(first) || "--suites".equals(first)
                    || args.contains("--list-suites") || args.contains("--suites")) {
                return listBuiltInSuites();
            }
            if (Set.of("ablation", "verify", "analyze", "power", "export").contains(first)) {
                consoleUI.printError("Standalone 'benchmark " + first
                        + "' subcommand has been replaced by the unified 'benchmark --ablation' workflow.");
                consoleUI.printInfo("Run 'benchmark --ablation' for guided ablation, or 'benchmark --help' for all options.");
                return CommandResult.ERROR;
            }
            if (args.contains("--ablation")) {
                return executeAblation(args);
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
            OfficialRepoSelection selection = selectOfficialRepositoryInteractively(false);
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
        BuiltInSuiteSummary selectedBuiltInSuite = null;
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
                    selectedOfficialSuite = resolveMatchedOfficialSuite(officialSuites, repositoryName, boundRepoStats);
                    if (selectedOfficialSuite == null) {
                        selectedBuiltInSuite = resolveMatchedBuiltInSuiteForRepository(repositoryName, boundRepoStats);
                    }
                    if (selectedOfficialSuite == null && selectedBuiltInSuite == null) {
                        selectedOfficialSuite = resolveOfficialSuiteForRepository(officialSuites, repositoryName, boundRepoStats);
                    }
                }
                if (selectedOfficialSuite != null) {
                    suiteName = selectedOfficialSuite.suiteName();
                    consoleUI.printInfo("Suite: " + selectedOfficialSuite.suiteFile()
                            + " (" + selectedOfficialSuite.questionCount() + " questions)");
                } else if (selectedBuiltInSuite != null) {
                    suiteName = selectedBuiltInSuite.suiteName();
                    consoleUI.printInfo("Suite: " + selectedBuiltInSuite.suiteFile()
                            + " (" + selectedBuiltInSuite.queryCount() + " questions)");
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

        // Bind picked official suite even when configuration prompts were skipped (--strategy / --top-k / --no-graph).
        if (suiteName == null && customQuestions.isEmpty() && selectedOfficialSuite != null) {
            suiteName = selectedOfficialSuite.suiteName();
        } else if (suiteName == null && customQuestions.isEmpty() && selectedBuiltInSuite != null) {
            suiteName = selectedBuiltInSuite.suiteName();
        }
        if (suiteName == null && customQuestions.isEmpty() && repositoryName != null) {
            BuiltInSuiteSummary repoMatchedBuiltIn = resolveMatchedBuiltInSuiteForRepository(repositoryName, boundRepoStats);
            if (repoMatchedBuiltIn != null) {
                selectedBuiltInSuite = repoMatchedBuiltIn;
                suiteName = repoMatchedBuiltIn.suiteName();
            }
        }

        BuiltInSuiteSummary validatedBuiltInSuite = null;
        if (customQuestions.isEmpty() && suiteName != null && !suiteName.isBlank()
                && !BenchmarkSuiteCatalog.isDatasetPath(suiteName)) {
            try {
                validatedBuiltInSuite = validateAndResolveBuiltInSuite(suiteName);
            } catch (IllegalArgumentException e) {
                consoleUI.printError("Cannot load benchmark suite: " + e.getMessage());
                return CommandResult.ERROR;
            }
        }
        BuiltInSuiteSummary displayBuiltInSuite = validatedBuiltInSuite != null ? validatedBuiltInSuite : selectedBuiltInSuite;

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
                            : (displayBuiltInSuite != null
                                    ? displayBuiltInSuite.suiteFile()
                                    : (request.getSuiteName() != null ? request.getSuiteName() : "custom")));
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
        return selectOfficialRepositoryInteractively(false);
    }

    private OfficialRepoSelection selectOfficialRepositoryInteractively(boolean ablationMode) {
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
        String customTitle = ColorPalette.SECONDARY
                + (ablationMode ? "Custom repository & suite" : "Custom repository & questions")
                + ColorPalette.RESET;
        String customHint = indexedRepos.isEmpty()
                ? ColorPalette.MUTED + " (index a repository first)" + ColorPalette.RESET
                : ColorPalette.MUTED + " (use one of " + indexedRepos.size()
                        + (indexedRepos.size() == 1 ? " indexed repo" : " indexed repos")
                        + (ablationMode ? " with a suite)" : " with custom questions)")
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
                consoleUI.printInfo("  or choose [" + customOptionNum + "] to benchmark your own indexed repository"
                        + (ablationMode ? "." : " with custom questions."));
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
            return selectCustomRepositoryAndQuestions(suites, indexedRepos, ablationMode);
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
                    return selectCustomRepositoryAndQuestions(suites, indexedRepos, ablationMode);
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
            Map<String, RepositoryStatsDTO> indexedRepos,
            boolean ablationMode) {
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

        if (ablationMode) {
            OfficialBenchmarkSuite matchedOfficial = resolveMatchedOfficialSuite(officialSuites, chosenRepoId, chosenStats);
            BuiltInSuiteSummary matchedBuiltIn = matchedOfficial == null
                    ? resolveMatchedBuiltInSuiteForRepository(chosenRepoId, chosenStats)
                    : null;
            String defaultSuite = matchedOfficial != null
                    ? matchedOfficial.suiteName()
                    : (matchedBuiltIn != null ? matchedBuiltIn.suiteName() : DEFAULT_SUITE);
            consoleUI.printInfo("Built-in suites: " + BenchmarkSuiteCatalog.formatBuiltInSuiteNames());
            String enteredSuite = prompt("Enter suite name or JSON path (default: " + defaultSuite + "): ");
            if (enteredSuite.isBlank()) {
                return new OfficialRepoSelection(chosenRepoId, matchedOfficial, chosenStats, List.of(), defaultSuite);
            }
            return new OfficialRepoSelection(chosenRepoId, null, chosenStats, List.of(), enteredSuite.trim());
        }

        consoleUI.printInfo("Select benchmark mode for '" + chosenRepoId + "':");
        consoleUI.printInfo("  [1] Custom questions (enter your own questions interactively)");
        consoleUI.printInfo("  [2] Predefined suite or local JSON file");
        String modeChoice = prompt("Selection [1/2] (default: 1): ");

        if ("2".equals(modeChoice)) {
            OfficialBenchmarkSuite matchedOfficial = resolveMatchedOfficialSuite(officialSuites, chosenRepoId, chosenStats);
            BuiltInSuiteSummary matchedBuiltIn = matchedOfficial == null
                    ? resolveMatchedBuiltInSuiteForRepository(chosenRepoId, chosenStats)
                    : null;
            String defaultSuite = matchedOfficial != null
                    ? matchedOfficial.suiteName()
                    : (matchedBuiltIn != null ? matchedBuiltIn.suiteName() : DEFAULT_SUITE);
            consoleUI.printInfo("Built-in suites: " + BenchmarkSuiteCatalog.formatBuiltInSuiteNames());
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

    private OfficialBenchmarkSuite resolveMatchedOfficialSuite(
            List<OfficialBenchmarkSuite> suites,
            String repositoryId,
            RepositoryStatsDTO stats) {
        if (stats != null && repositoryId != null && !repositoryId.isBlank()) {
            Map<OfficialBenchmarkSuite, List<MatchedLocalIndex>> matched =
                    OfficialBenchmarkRegistry.matchRepositories(suites, Map.of(repositoryId, stats));
            for (OfficialBenchmarkSuite suite : suites) {
                if (!matched.getOrDefault(suite, List.of()).isEmpty()) {
                    return suite;
                }
            }
        }
        return null;
    }

    private OfficialBenchmarkSuite resolveOfficialSuiteForRepository(
            List<OfficialBenchmarkSuite> suites,
            String repositoryId,
            RepositoryStatsDTO stats) {
        OfficialBenchmarkSuite matched = resolveMatchedOfficialSuite(suites, repositoryId, stats);
        if (matched != null) {
            return matched;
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
                || "--ablation".equals(norm)
                || "--repo".equals(norm)
                || "--repository".equals(norm)
                || "--suite".equals(norm)
                || "--dataset".equals(norm)
                || "--list-suites".equals(norm)
                || "--suites".equals(norm)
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
                || "--source-root".equals(norm)
                || "--preset".equals(norm)
                || "--arms".equals(norm)
                || "--cache-mode".equals(norm)
                || "--scoring".equals(norm)
                || "--repeats".equals(norm)
                || "--cycles".equals(norm)
                || "--candidate-cap".equals(norm)
                || "--verify".equals(norm)
                || "--no-verify".equals(norm)
                || "--analyze".equals(norm)
                || "--no-analyze".equals(norm)
                || "--power".equals(norm)
                || "--verbose".equals(norm)
                || "--output-dir".equals(norm)
                || "--scripts-dir".equals(norm);
    }

    private CommandResult listBuiltInSuites() {
        List<BuiltInSuiteSummary> suites = BenchmarkSuiteCatalog.builtInSuites();
        consoleUI.printHeader("BUILT-IN BENCHMARK SUITES");
        if (suites.isEmpty()) {
            consoleUI.printWarning("No built-in benchmark suites found on classpath.");
            return CommandResult.SUCCESS;
        }
        var table = new TableRenderer("Suite Name", "File", "Version", "Default Repo", "Queries", "Pinned Revision")
                .rightAlign(4);
        for (BuiltInSuiteSummary suite : suites) {
            String rev = suite.sourceRevision() != null && !suite.sourceRevision().isBlank()
                    ? shortHex(suite.sourceRevision(), 7)
                    : "workspace";
            table.addRow(
                    suite.suiteName(),
                    suite.suiteFile(),
                    suite.version() != null ? suite.version() : "-",
                    suite.defaultRepositoryId() != null ? suite.defaultRepositoryId() : "-",
                    String.valueOf(suite.queryCount()),
                    rev);
        }
        consoleUI.printTable(table);
        consoleUI.printInfo("Use '--suite <name>' for a built-in suite or '--dataset <path>' for a local JSON file.");
        return CommandResult.SUCCESS;
    }

    private static BuiltInSuiteSummary validateAndResolveBuiltInSuite(String selector) {
        if (selector == null || selector.isBlank() || BenchmarkSuiteCatalog.isDatasetPath(selector)) {
            return null;
        }
        return BenchmarkSuiteCatalog.findSuite(selector)
                .orElseThrow(() -> new IllegalArgumentException("Unknown benchmark suite '" + selector
                        + "'. Available built-in suites: " + BenchmarkSuiteCatalog.formatBuiltInSuiteNames()
                        + ". Pass a local .json file path (for example via --dataset path/to/suite.json) to load a custom dataset."));
    }

    private static BuiltInSuiteSummary resolveMatchedBuiltInSuiteForRepository(
            String repositoryId,
            RepositoryStatsDTO stats) {
        return BenchmarkSuiteCatalog.matchBuiltInSuiteForRepository(repositoryId, stats).orElse(null);
    }

    private static boolean isLocalRegularFile(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        try {
            return Files.isRegularFile(Path.of(candidate.trim()));
        } catch (java.nio.file.InvalidPathException ignored) {
            return false;
        }
    }

    private void printUsage() {
        String builtInNames = BenchmarkSuiteCatalog.formatBuiltInSuiteNames();
        consoleUI.printInfo("Usage:");
        System.out.print("""
                  benchmark [options]
                  benchmark <repository> [options]
                  benchmark --ablation [options]
                  benchmark --list-suites
                  benchmark details [all|<#>|<start-end>]

                  Standard Benchmark Options:
                    --repo, --repository <id>        Target repository ID
                    --suite, --dataset <name|path>   Built-in suite (%s)
                                                     or local JSON file path
                    --list-suites, --suites          List built-in suites, versions, and question counts
                    --strategy, --mode <mode>        HYBRID_RRF (default), DENSE_ONLY, SPARSE_ONLY, AUTO, or ChatMode
                    --graph / --no-graph             Enable or disable Code Graph expansion (HYBRID_RRF/AUTO)
                    --ranking-mode <mode>            STRUCTURED or LEGACY (SPARSE_ONLY always uses LEGACY)
                    --top-k <n>                      Override retrieval topK (CLI default: 5; interactive default: 50)
                    --details                        Expand all Question Results tables immediately
                    --generate                       Opt-in generation and citation evaluation
                    --source-root <path>             Repository source root for citation validation

                  Ablation Mode (--ablation) Presets & Options:
                    Presets (--preset):
                      graph-impact                   HYBRID_RRF: Graph OFF vs Graph ON (STRUCTURED) [default]
                      ranking-mode                   HYBRID_RRF + Graph ON: LEGACY vs STRUCTURED
                      full-matrix                    SPARSE, DENSE, HYBRID (OFF / LEGACY / STRUCTURED)
                      custom                         Choose arms, cache mode (WARM/COLD), repeats

                    Options:
                      --repo <id>                    Target repository ID (omit for interactive official picker)
                      --suite, --dataset <name|path> Built-in suite (%s) or local JSON file path
                      --list-suites, --suites        List built-in suites, versions, and question counts
                      --preset <name>                graph-impact | ranking-mode | full-matrix | custom
                      --arms <list>                  Comma-separated arms (e.g. A6,A9) or group (requires custom/omitted preset)
                      --scoring <STRUCTURED|LEGACY|BOTH>  Override heuristic ranking mode (default per preset)
                      --cache-mode <WARM|COLD>       Graph cache mode (default: WARM)
                      --repeats <1..100>             Experiment repetition cycles (default: 1)
                      --candidate-cap <1..10000>     Override Stage 1/2 merged candidate cap
                      --top-k <1..1000>              Retrieval cutoff depth (default: 50)
                      --verify / --no-verify         Verify exported manifests (default: enabled)
                      --analyze / --no-analyze       Run paired statistical analysis (default: enabled)
                      --power                        Include paired pilot power analysis (requires analysis)
                      --verbose                      Echo captured Python stderr telemetry during evaluation
                      --output-dir <path>            Save exported JSON/CSV artifacts to disk (omit for stateless temp run)
                      --scripts-dir <path>           Override evaluation script directory (default: eval)

                  Examples:
                    benchmark
                    benchmark --list-suites
                    benchmark --ablation
                    benchmark --ablation --repo ghidra --preset graph-impact --top-k 50 --verify --analyze
                    benchmark --ablation --repo astra --suite astra-control-path-complete-v2 --preset graph-impact --top-k 50 --verify --analyze
                    benchmark --ablation --repo javaparser --preset ranking-mode --output-dir runs/jp-ranking
                """.formatted(builtInNames, builtInNames));
    }

    @FunctionalInterface
    interface ProcessExecutor {
        int run(List<String> command) throws IOException, InterruptedException;
    }

    record ProcessOutput(int exitCode, String stdout, List<String> stderrLines) {
    }

    @FunctionalInterface
    interface ProcessResultExecutor {
        ProcessOutput run(List<String> command) throws IOException, InterruptedException;
    }

    private static ProcessOutput runProcessOutput(List<String> command) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(false);
        String scriptName = extractScriptName(command);
        Process process = pb.start();
        return drainStreams(process, scriptName, false);
    }

    static int drainAndWait(Process process, String scriptName) throws IOException, InterruptedException {
        return drainStreams(process, scriptName, true).exitCode();
    }

    /**
     * Concurrently drains {@code stdout} and {@code stderr} from an evaluation subprocess,
     * forwarding {@code stderr} to SLF4J so telemetry never corrupts structured {@code stdout}.
     */
    private static ProcessOutput drainStreams(Process process, String scriptName, boolean echoStdoutToConsole)
            throws IOException, InterruptedException {
        List<String> stderrLines = Collections.synchronizedList(new ArrayList<>());
        ByteArrayOutputStream stdoutBuffer = echoStdoutToConsole ? null : new ByteArrayOutputStream();
        AtomicReference<IOException> stdoutError = new AtomicReference<>();
        AtomicReference<IOException> stderrError = new AtomicReference<>();

        Thread stdoutThread = new Thread(() -> {
            try (InputStream out = process.getInputStream()) {
                if (echoStdoutToConsole) {
                    out.transferTo(System.out);
                    System.out.flush();
                } else {
                    out.transferTo(stdoutBuffer);
                }
            } catch (IOException e) {
                stdoutError.compareAndSet(null, e);
            }
        }, "eval-stdout-" + scriptName);
        stdoutThread.setDaemon(true);

        Thread stderrThread = new Thread(() -> {
            try (BufferedReader err = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = err.readLine()) != null) {
                    stderrLines.add(line);
                }
            } catch (IOException e) {
                stderrError.compareAndSet(null, e);
            }
        }, "eval-stderr-" + scriptName);
        stderrThread.setDaemon(true);

        stdoutThread.start();
        stderrThread.start();

        int exitCode;
        try {
            exitCode = process.waitFor();
            stdoutThread.join();
            stderrThread.join();
        } catch (InterruptedException ie) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw ie;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }

        if (stdoutError.get() != null) {
            throw stdoutError.get();
        }
        if (stderrError.get() != null) {
            throw stderrError.get();
        }

        List<String> capturedStderr;
        synchronized (stderrLines) {
            capturedStderr = List.copyOf(stderrLines);
        }
        for (String line : capturedStderr) {
            if (exitCode == 0) {
                log.info("[{}] {}", scriptName, line);
            } else {
                log.warn("[{}] {}", scriptName, line);
            }
        }
        String capturedStdout = stdoutBuffer != null ? stdoutBuffer.toString(StandardCharsets.UTF_8) : "";
        return new ProcessOutput(exitCode, capturedStdout, capturedStderr);
    }

    private static String extractScriptName(List<String> command) {
        if (command == null || command.isEmpty()) {
            return "python";
        }
        for (String token : command) {
            if (token != null && token.endsWith(".py")) {
                return Path.of(token).getFileName().toString();
            }
        }
        return Path.of(command.getFirst()).getFileName().toString();
    }

    private enum AblationPreset {
        GRAPH_IMPACT("graph-impact"),
        RANKING_MODE("ranking-mode"),
        FULL_MATRIX("full-matrix"),
        CUSTOM("custom");

        private final String cliName;

        AblationPreset(String cliName) {
            this.cliName = cliName;
        }

        String cliName() {
            return cliName;
        }

        static AblationPreset parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Preset cannot be empty");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "1", "graph-impact" -> GRAPH_IMPACT;
                case "2", "ranking-mode" -> RANKING_MODE;
                case "3", "full-matrix" -> FULL_MATRIX;
                case "4", "custom" -> CUSTOM;
                default -> throw new IllegalArgumentException(
                        "Invalid preset '" + raw + "'. Choose graph-impact, ranking-mode, full-matrix, or custom.");
            };
        }
    }

    private CommandResult executeAblation(List<String> args) {
        String repoFlag = null;
        String suiteFlag = null;
        String datasetFlag = null;
        String presetFlag = null;
        String armsFlag = null;
        String scoringFlag = null;
        String cacheModeFlag = null;
        Integer repeatsFlag = null;
        Integer candidateCapFlag = null;
        Integer topKFlag = null;
        Boolean verifyFlag = null;
        Boolean analyzeFlag = null;
        boolean powerFlag = false;
        boolean verboseFlag = false;
        String outputDirFlag = null;
        String scriptsDirFlag = null;

        try {
            for (int i = 0; i < args.size(); i++) {
                String arg = args.get(i);
                String norm = arg.toLowerCase(Locale.ROOT);
                switch (norm) {
                    case "--ablation" -> { }
                    case "--repo", "--repository" -> repoFlag = requireFlagValue(args, ++i, arg);
                    case "--suite" -> suiteFlag = requireFlagValue(args, ++i, arg);
                    case "--dataset" -> datasetFlag = requireFlagValue(args, ++i, arg);
                    case "--preset" -> presetFlag = requireFlagValue(args, ++i, arg);
                    case "--arms" -> armsFlag = requireFlagValue(args, ++i, arg);
                    case "--scoring" -> scoringFlag = requireFlagValue(args, ++i, arg);
                    case "--cache-mode", "--cache" -> cacheModeFlag = requireFlagValue(args, ++i, arg);
                    case "--repeats", "--cycles" -> repeatsFlag = parsePositiveBoundedInt(
                            requireFlagValue(args, ++i, arg), "--repeats", 1, 100);
                    case "--candidate-cap" -> candidateCapFlag = parsePositiveBoundedInt(
                            requireFlagValue(args, ++i, arg), "--candidate-cap", 1, 10000);
                    case "--top-k", "--topk" -> topKFlag = parsePositiveBoundedInt(
                            requireFlagValue(args, ++i, arg), "--top-k", 1, 1000);
                    case "--verify" -> {
                        if (Boolean.FALSE.equals(verifyFlag)) {
                            throw new IllegalArgumentException("Cannot combine --verify and --no-verify.");
                        }
                        verifyFlag = Boolean.TRUE;
                    }
                    case "--no-verify" -> {
                        if (Boolean.TRUE.equals(verifyFlag)) {
                            throw new IllegalArgumentException("Cannot combine --verify and --no-verify.");
                        }
                        verifyFlag = Boolean.FALSE;
                    }
                    case "--analyze" -> {
                        if (Boolean.FALSE.equals(analyzeFlag)) {
                            throw new IllegalArgumentException("Cannot combine --analyze and --no-analyze.");
                        }
                        analyzeFlag = Boolean.TRUE;
                    }
                    case "--no-analyze" -> {
                        if (Boolean.TRUE.equals(analyzeFlag)) {
                            throw new IllegalArgumentException("Cannot combine --analyze and --no-analyze.");
                        }
                        analyzeFlag = Boolean.FALSE;
                    }
                    case "--list-suites", "--suites" -> { }
                    case "--power" -> powerFlag = true;
                    case "--verbose" -> verboseFlag = true;
                    case "--output-dir", "--output" -> outputDirFlag = requireFlagValue(args, ++i, arg);
                    case "--scripts-dir" -> scriptsDirFlag = requireFlagValue(args, ++i, arg);
                    default -> throw new IllegalArgumentException(
                            "Unknown or unsupported option with --ablation: " + arg + ". Run 'benchmark --help'.");
                }
            }

            if (suiteFlag != null && datasetFlag != null) {
                throw new IllegalArgumentException("Specify either --suite or --dataset, not both.");
            }
            if (powerFlag && Boolean.FALSE.equals(analyzeFlag)) {
                throw new IllegalArgumentException("--power cannot be combined with --no-analyze.");
            }

            AblationPreset explicitPreset = presetFlag != null ? AblationPreset.parse(presetFlag) : null;
            if (explicitPreset != null && explicitPreset != AblationPreset.CUSTOM && armsFlag != null) {
                throw new IllegalArgumentException(
                        "--arms cannot be combined with preset '" + explicitPreset.cliName()
                                + "'. Omit --preset or use '--preset custom'.");
            }
            if (explicitPreset == null && armsFlag != null) {
                explicitPreset = AblationPreset.CUSTOM;
            }

            String parsedScoringFlag = null;
            if (scoringFlag != null) {
                String normScoring = scoringFlag.trim().toUpperCase(Locale.ROOT);
                if (!List.of("STRUCTURED", "LEGACY", "BOTH").contains(normScoring)) {
                    throw new IllegalArgumentException(
                            "Invalid --scoring '" + scoringFlag + "'. Expected STRUCTURED, LEGACY, or BOTH.");
                }
                parsedScoringFlag = normScoring;
            }

            WarmColdState parsedCacheFlag = null;
            if (cacheModeFlag != null) {
                try {
                    parsedCacheFlag = WarmColdState.valueOf(cacheModeFlag.trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(
                            "Invalid --cache-mode '" + cacheModeFlag + "'. Expected WARM or COLD.");
                }
            }

            // 1. Repository & Suite selection
            String repositoryId = repoFlag != null ? repoFlag.trim() : null;
            OfficialBenchmarkSuite matchedOfficialSuite = null;
            BuiltInSuiteSummary matchedBuiltInSuite = null;
            RepositoryStatsDTO repoStats = null;
            String interactiveSuiteChoice = null;
            boolean pickedInteractively = false;

            List<OfficialBenchmarkSuite> officialSuites = OfficialBenchmarkRegistry.officialSuites();
            if (repositoryId == null || repositoryId.isBlank()) {
                pickedInteractively = true;
                OfficialRepoSelection selection = selectOfficialRepositoryInteractively(true);
                if (selection == null) {
                    return CommandResult.SUCCESS;
                }
                repositoryId = selection.repositoryId();
                matchedOfficialSuite = selection.suite();
                repoStats = selection.stats();
                interactiveSuiteChoice = selection.customSuiteName();
            } else {
                repoStats = fetchRepositoryStatsBestEffort(repositoryId);
                matchedOfficialSuite = resolveMatchedOfficialSuite(officialSuites, repositoryId, repoStats);
            }
            if (matchedOfficialSuite == null) {
                matchedBuiltInSuite = resolveMatchedBuiltInSuiteForRepository(repositoryId, repoStats);
            }

            String suiteName = suiteFlag;
            String datasetPath = datasetFlag;
            if (suiteName != null && BenchmarkDatasetProvider.isDatasetPath(suiteName)) {
                datasetPath = suiteName;
                suiteName = null;
            } else if (datasetPath != null && !isLocalRegularFile(datasetPath)
                    && !BenchmarkDatasetProvider.isDatasetPath(datasetPath)) {
                suiteName = datasetPath;
                datasetPath = null;
            }
            if (suiteName == null && datasetPath == null) {
                if (interactiveSuiteChoice != null && !interactiveSuiteChoice.isBlank()) {
                    if (BenchmarkDatasetProvider.isDatasetPath(interactiveSuiteChoice)) {
                        datasetPath = interactiveSuiteChoice;
                    } else {
                        suiteName = interactiveSuiteChoice;
                    }
                } else if (matchedOfficialSuite != null) {
                    suiteName = matchedOfficialSuite.suiteName();
                } else if (matchedBuiltInSuite != null) {
                    suiteName = matchedBuiltInSuite.suiteName();
                } else {
                    suiteName = DEFAULT_SUITE;
                }
            }
            BuiltInSuiteSummary validatedBuiltInSuite = null;
            if (suiteName != null && !suiteName.isBlank()) {
                validatedBuiltInSuite = validateAndResolveBuiltInSuite(suiteName);
            }

            boolean interactiveConfig = pickedInteractively || explicitPreset == null;

            // Graph status guard for ablation runs
            String knownGraphStatus = normalizeGraphStatus(repoStats);
            if ("DEGRADED".equals(knownGraphStatus)) {
                consoleUI.printInfo("Note: Stage 2 enrichment for '" + repositoryId
                        + "' is DEGRADED (partial file coverage); the published graph is still usable for Graph RAG.");
            } else if (knownGraphStatus != null && !"READY".equals(knownGraphStatus)) {
                consoleUI.printWarning("Stage 2 graph enrichment status is " + knownGraphStatus
                        + " for '" + repositoryId + "'; Graph RAG arms require an enriched graph (READY or usable DEGRADED).");
                if (interactiveConfig) {
                    String proceed = prompt("Proceed with ablation anyway? [y/N]: ");
                    if (!("y".equalsIgnoreCase(proceed) || "yes".equalsIgnoreCase(proceed))) {
                        consoleUI.printInfo("Ablation cancelled. Run 'enrich " + repositoryId + "' first.");
                        return CommandResult.SUCCESS;
                    }
                }
            }

            if (pickedInteractively && matchedOfficialSuite != null && suiteFlag == null && datasetFlag == null) {
                consoleUI.printInfo("Suite: " + matchedOfficialSuite.suiteFile()
                        + " (" + matchedOfficialSuite.questionCount() + " questions)");
            } else if (pickedInteractively && matchedBuiltInSuite != null && suiteFlag == null && datasetFlag == null
                    && matchedBuiltInSuite.suiteName().equalsIgnoreCase(suiteName)) {
                consoleUI.printInfo("Suite: " + matchedBuiltInSuite.suiteFile()
                        + " (" + matchedBuiltInSuite.queryCount() + " questions)");
            } else if (pickedInteractively) {
                consoleUI.printInfo("Suite: " + (datasetPath != null ? datasetPath : suiteName));
            }

            // 2. Preset & Custom parameters
            AblationPreset preset = explicitPreset;
            if (preset == null) {
                consoleUI.printInfo("Select ablation preset:");
                consoleUI.printInfo("  [1] Graph RAG Impact (default)  - HYBRID_RRF: Graph OFF vs Graph ON (STRUCTURED)");
                consoleUI.printInfo("  [2] Ranking Mode Comparison     - HYBRID_RRF + Graph ON: LEGACY vs STRUCTURED");
                consoleUI.printInfo("  [3] Full Retrieval Matrix       - SPARSE, DENSE, HYBRID (OFF / LEGACY / STRUCTURED)");
                consoleUI.printInfo("  [4] Custom experiment           - Choose arms, cache mode (WARM/COLD), repeats");
                String presetChoice = prompt("Selection [1-4] (default: 1): ");
                preset = presetChoice.isBlank() ? AblationPreset.GRAPH_IMPACT : AblationPreset.parse(presetChoice);
            }

            String arms;
            String scoring;
            WarmColdState cacheMode = parsedCacheFlag != null ? parsedCacheFlag : WarmColdState.WARM;
            int repeats = repeatsFlag != null ? repeatsFlag : 1;
            Integer topK = topKFlag;

            switch (preset) {
                case GRAPH_IMPACT -> {
                    arms = "A6,A9";
                    scoring = "STRUCTURED";
                }
                case RANKING_MODE -> {
                    arms = "A9";
                    scoring = "BOTH";
                }
                case FULL_MATRIX -> {
                    arms = "standard";
                    scoring = "BOTH";
                }
                case CUSTOM -> {
                    String rawArms = armsFlag;
                    if (rawArms == null) {
                        String armInput = prompt("Arms (e.g. A6,A9, core, standard, matched) [default: A6,A9]: ");
                        rawArms = armInput.isBlank() ? "A6,A9" : armInput;
                    }
                    arms = normalizeAblationArms(rawArms);
                    AblationRunOptions.arms(arms);
                    if (parsedScoringFlag != null) {
                        scoring = parsedScoringFlag;
                    } else if (interactiveConfig && armsFlag == null) {
                        consoleUI.printInfo("Select scoring mode:");
                        consoleUI.printInfo("  [1] STRUCTURED (default)");
                        consoleUI.printInfo("  [2] LEGACY");
                        consoleUI.printInfo("  [3] BOTH");
                        scoring = parseAblationScoring(prompt("Selection [1/2/3] (default: 1): "));
                    } else {
                        scoring = "legacy-vs-structured".equalsIgnoreCase(arms) || "scoring".equalsIgnoreCase(arms)
                                ? "BOTH"
                                : "STRUCTURED";
                    }
                    if (parsedCacheFlag == null && interactiveConfig) {
                        consoleUI.printInfo("Select cache mode:");
                        consoleUI.printInfo("  [1] WARM (default)");
                        consoleUI.printInfo("  [2] COLD");
                        String cacheChoice = prompt("Selection [1/2] (default: 1): ");
                        if ("2".equals(cacheChoice) || "COLD".equalsIgnoreCase(cacheChoice)) {
                            cacheMode = WarmColdState.COLD;
                        } else if (!cacheChoice.isBlank() && !"1".equals(cacheChoice)
                                && !"WARM".equalsIgnoreCase(cacheChoice)) {
                            consoleUI.printWarning("Invalid cache mode '" + cacheChoice + "', using default WARM.");
                        }
                    }
                    if (repeatsFlag == null && interactiveConfig) {
                        String repInput = prompt("Repeats/cycles [1-100] (default: 1): ");
                        if (!repInput.isBlank()) {
                            repeats = parsePositiveBoundedInt(repInput, "repeats", 1, 100);
                        }
                    }
                    if (topK == null && interactiveConfig) {
                        topK = promptAblationTopK();
                    }
                }
                default -> throw new IllegalStateException("Unsupported preset: " + preset);
            }

            if (parsedScoringFlag != null) {
                scoring = parsedScoringFlag;
            }
            if (topK == null) {
                topK = interactiveConfig ? promptAblationTopK() : 50;
            }

            // 3. Inline verify, analysis, power, and artifact persistence toggles
            boolean verifyEnabled;
            boolean analyzeEnabled;
            if (verifyFlag == null && analyzeFlag == null && interactiveConfig) {
                String vaChoice = prompt("Verify manifests & run statistical analysis after run? [Y/n] (default: Y): ");
                if ("n".equalsIgnoreCase(vaChoice) || "no".equalsIgnoreCase(vaChoice)) {
                    verifyEnabled = false;
                    analyzeEnabled = false;
                } else {
                    if (!vaChoice.isBlank() && !"y".equalsIgnoreCase(vaChoice) && !"yes".equalsIgnoreCase(vaChoice)) {
                        consoleUI.printWarning("Invalid selection '" + vaChoice + "', using default Y.");
                    }
                    verifyEnabled = true;
                    analyzeEnabled = true;
                }
            } else {
                verifyEnabled = verifyFlag != null ? verifyFlag : true;
                analyzeEnabled = analyzeFlag != null ? analyzeFlag : true;
            }

            boolean powerEnabled = powerFlag;
            if (!powerFlag && analyzeEnabled && interactiveConfig) {
                String powerChoice = prompt("Include power analysis? [y/N] (default: N): ");
                powerEnabled = "y".equalsIgnoreCase(powerChoice) || "yes".equalsIgnoreCase(powerChoice);
            }

            String outputDir = outputDirFlag;
            if (outputDir == null && interactiveConfig) {
                String saveChoice = prompt("Save exported JSON/CSV artifacts to disk? [y/N] (default: N): ");
                if ("y".equalsIgnoreCase(saveChoice) || "yes".equalsIgnoreCase(saveChoice)) {
                    String enteredDir = prompt("Output directory (default: runs/ablation): ");
                    outputDir = enteredDir.isBlank() ? "runs/ablation" : enteredDir.trim();
                }
            }

            // 4. Summary & Reproducible command
            String suiteDisplay = matchedOfficialSuite != null && datasetPath == null
                    && matchedOfficialSuite.suiteName().equals(suiteName)
                    ? matchedOfficialSuite.suiteFile()
                    : (datasetPath != null ? datasetPath
                            : (validatedBuiltInSuite != null ? validatedBuiltInSuite.suiteFile() : suiteName));
            consoleUI.printInfo(String.format(
                    "Running: repo=%s | suite=%s | preset=%s | topK=%d | verify=%s | analyze=%s",
                    repositoryId, suiteDisplay, preset.cliName(), topK,
                    verifyEnabled ? "ON" : "OFF", analyzeEnabled ? "ON" : "OFF"));
            consoleUI.printInfo("Reproducible command: " + buildReproducibleAblationCommand(
                    repositoryId, suiteName, datasetPath, preset, arms, scoring, cacheMode, repeats,
                    candidateCapFlag, topK, verifyEnabled, analyzeEnabled, powerEnabled, verboseFlag, outputDir));

            // 5. Execute backend ablation request
            if (apiClient == null) {
                consoleUI.printError("Benchmark client is not initialized.");
                return CommandResult.ERROR;
            }
            boolean saveToDisk = outputDir != null && !outputDir.isBlank();
            String requestOutputDir = (outputDir != null && !Path.of(outputDir).isAbsolute()
                    && !outputDir.contains("..")) ? outputDir : "runs";
            var request = new AblationRequest(
                    repositoryId, suiteName, datasetPath, arms,
                    cacheMode, repeats, 83L, candidateCapFlag, topK, 20, 16000,
                    requestOutputDir, scoring, "policy", "fixed", saveToDisk);
            request.fixedTraversalModes();
            request.productionDepthModes();

            consoleUI.startProgressAnimation(BunnyState.THINKING, new String[] { "Running ablation experiment..." });
            var report = apiClient.runAblation(request);
            consoleUI.stopProgressAnimation();

            var rows = apiClient.comparisonRows(report);
            if (rows != null && !rows.isEmpty()) {
                renderAblationMatrix(rows);
            } else {
                consoleUI.printInfo("Ablation run completed (no comparison rows returned).");
            }

            // 6. Post-run verification, statistical analysis, power analysis & artifact persistence / cleanup
            boolean needsEvalScripts = verifyEnabled || analyzeEnabled || powerEnabled;
            Path tempDir = null;
            Path backendExportDir = (!saveToDisk && report != null && report.directory() != null
                    && !report.directory().isBlank())
                    ? Path.of(report.directory()).toAbsolutePath().normalize()
                    : null;
            try {
                Path workingDir = null;
                if (saveToDisk) {
                    workingDir = Path.of(outputDir).toAbsolutePath().normalize();
                    stageAblationArtifacts(report != null ? report.directory() : null, workingDir, rows, true);
                } else if (needsEvalScripts) {
                    tempDir = Files.createTempDirectory("astra-ablation-");
                    workingDir = tempDir;
                    stageAblationArtifacts(report != null ? report.directory() : null, workingDir, rows, false);
                }

                JsonNode analysisJson = null;
                JsonNode powerJson = null;
                if (needsEvalScripts && workingDir != null) {
                    String runDirArg = workingDir.toString();
                    String stagingMode = saveToDisk ? "persistent" : "ephemeral";
                    Path cwd = Path.of("").toAbsolutePath();
                    String envScripts = System.getenv("ASTRA_BENCHMARK_SCRIPTS_DIR");

                    if (verifyEnabled) {
                        Path verifyScript = resolveScript(cwd, scriptsDirFlag, envScripts, "verify_manifests.py");
                        ProcessOutput verifyOut = runEvalPythonScript("verify_manifests.py", stagingMode,
                                List.of("python3", "-B", verifyScript.toString(), runDirArg,
                                        "--seed", "42", "--format", "json"),
                                verboseFlag);
                        renderManifestVerification(verifyOut);
                        if (verifyOut.exitCode() != 0) {
                            consoleUI.printError("Manifest verification failed (exit code " + verifyOut.exitCode()
                                    + "). Skipping statistical analysis.");
                            return CommandResult.ERROR;
                        }
                    }

                    AnalysisSpec analysisSpec = resolveAnalysisSpec(preset, arms, scoring);
                    if (analyzeEnabled) {
                        if (analysisSpec == null) {
                            consoleUI.printInfo("Skipping paired statistical analysis: requires two distinct arms or BOTH scoring.");
                        } else {
                            Path analyzeScript = resolveScript(cwd, scriptsDirFlag, envScripts, "analyze_ablation.py");
                            List<String> analyzeCmd = new ArrayList<>(List.of(
                                    "python3", "-B", analyzeScript.toString(), runDirArg,
                                    "--seed", "42",
                                    "--arms", analysisSpec.armsPair(),
                                    "--comparison", String.valueOf(analysisSpec.comparisonA())));
                            if (analysisSpec.comparisonB() != null) {
                                analyzeCmd.addAll(List.of("--comparison-b", String.valueOf(analysisSpec.comparisonB())));
                            }
                            analyzeCmd.addAll(List.of("--nim", "0.02", "--format", "json"));
                            ProcessOutput analyzeOut = runEvalPythonScript(
                                    "analyze_ablation.py", stagingMode, List.copyOf(analyzeCmd), verboseFlag);
                            if (analyzeOut.exitCode() != 0) {
                                fallbackPrintRawStdout(analyzeOut.stdout());
                                consoleUI.printError("Statistical analysis failed (exit code " + analyzeOut.exitCode() + ").");
                                return CommandResult.ERROR;
                            }
                            analysisJson = renderPairedAnalysis(analyzeOut);
                        }
                    }

                    if (powerEnabled) {
                        if (analysisSpec == null) {
                            consoleUI.printInfo("Skipping power analysis: requires two distinct arms.");
                        } else if (analysisSpec.comparisonB() != null) {
                            consoleUI.printInfo("Skipping power analysis: cross-comparison ranking comparison is not supported by power_analysis.py.");
                        } else {
                            Path powerScript = resolveScript(cwd, scriptsDirFlag, envScripts, "power_analysis.py");
                            ProcessOutput powerOut = runEvalPythonScript("power_analysis.py", stagingMode, List.of(
                                    "python3", "-B", powerScript.toString(), runDirArg,
                                    "--seed", "42", "--m", "1",
                                    "--arms", analysisSpec.armsPair(),
                                    "--comparison", String.valueOf(analysisSpec.comparisonA()),
                                    "--format", "json"),
                                    verboseFlag);
                            if (powerOut.exitCode() != 0) {
                                fallbackPrintRawStdout(powerOut.stdout());
                                consoleUI.printError("Power analysis failed (exit code " + powerOut.exitCode() + ").");
                                return CommandResult.ERROR;
                            }
                            powerJson = renderPowerAnalysis(powerOut);
                        }
                    }
                }

                if (analysisJson != null) {
                    renderSummaryAndKeyDeltas(analysisJson, powerJson, scoring);
                }
                if (saveToDisk && workingDir != null) {
                    consoleUI.printInfo("Artifacts saved to: " + workingDir);
                }
                return CommandResult.SUCCESS;
            } finally {
                if (tempDir != null) {
                    deleteRecursivelyQuietly(tempDir);
                }
                if (backendExportDir != null && !backendExportDir.equals(tempDir)) {
                    deleteRecursivelyQuietly(backendExportDir);
                }
            }
        } catch (InterruptedException e) {
            consoleUI.stopProgressAnimation();
            Thread.currentThread().interrupt();
            consoleUI.printError("Ablation benchmark interrupted.");
            return CommandResult.ERROR;
        } catch (IOException e) {
            consoleUI.stopProgressAnimation();
            consoleUI.printError("Ablation execution/verification I/O error: " + e.getMessage());
            return CommandResult.ERROR;
        } catch (IllegalArgumentException | ApiException e) {
            consoleUI.stopProgressAnimation();
            consoleUI.printError("Ablation benchmark failed: " + e.getMessage());
            return CommandResult.ERROR;
        } catch (Exception e) {
            consoleUI.stopProgressAnimation();
            consoleUI.printError("Unexpected error during ablation benchmark: " + e.getMessage());
            return CommandResult.ERROR;
        }
    }

    private record AnalysisSpec(String armsPair, int comparisonA, Integer comparisonB) {
    }

    private static AnalysisSpec resolveAnalysisSpec(AblationPreset preset, String arms, String scoring) {
        if (preset == AblationPreset.GRAPH_IMPACT) {
            return new AnalysisSpec("A6,A9", 0, null);
        }
        if (preset == AblationPreset.RANKING_MODE) {
            return new AnalysisSpec("A9,A9", 0, 1);
        }
        if (preset == AblationPreset.FULL_MATRIX) {
            return new AnalysisSpec("A6,A9", 1, null);
        }
        List<AblationArm> resolved = AblationRunOptions.arms(arms);
        if ("BOTH".equalsIgnoreCase(scoring)) {
            if (resolved.contains(AblationArm.A6) && resolved.contains(AblationArm.A9)) {
                return new AnalysisSpec("A6,A9", 1, null);
            }
            if (!resolved.isEmpty()) {
                String armName = resolved.getLast().name();
                return new AnalysisSpec(armName + "," + armName, 0, 1);
            }
            return null;
        }
        if (resolved.size() < 2) {
            return null;
        }
        if (resolved.contains(AblationArm.A6) && resolved.contains(AblationArm.A9)) {
            return new AnalysisSpec("A6,A9", 0, null);
        }
        return new AnalysisSpec(resolved.getFirst().name() + "," + resolved.getLast().name(), 0, null);
    }

    private static String normalizeAblationArms(String raw) {
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "CORE" -> "A4,A5,A6,A9";
            case "STANDARD", "MECHANISMS", "LEGACY-VS-STRUCTURED", "MATCHED", "SCORING" ->
                    upper.toLowerCase(Locale.ROOT);
            default -> String.join(",", java.util.Arrays.stream(upper.split(",", -1))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList());
        };
    }

    private String parseAblationScoring(String input) {
        String norm = input == null ? "" : input.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "", "1", "STRUCTURED" -> "STRUCTURED";
            case "2", "LEGACY" -> "LEGACY";
            case "3", "BOTH" -> "BOTH";
            default -> {
                consoleUI.printWarning("Invalid scoring mode '" + input + "', using default STRUCTURED.");
                yield "STRUCTURED";
            }
        };
    }

    private int promptAblationTopK() {
        String input = prompt("Top-K (default: 50): ");
        if (input.isBlank()) {
            return 50;
        }
        try {
            int parsed = Integer.parseInt(input.trim());
            if (parsed >= 1 && parsed <= 1000) {
                return parsed;
            }
            consoleUI.printWarning("Invalid topK value '" + input + "' (expected 1..1000), using default 50.");
        } catch (NumberFormatException e) {
            consoleUI.printWarning("Invalid topK value '" + input + "', using default 50.");
        }
        return 50;
    }

    private static String requireFlagValue(List<String> args, int idx, String flag) {
        if (idx >= args.size() || args.get(idx).isBlank() || args.get(idx).startsWith("--")) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args.get(idx).trim();
    }

    private static int parsePositiveBoundedInt(String raw, String name, int min, int max) {
        try {
            int val = Integer.parseInt(raw.trim());
            if (val < min || val > max) {
                throw new IllegalArgumentException(
                        name + " must be between " + min + " and " + max + ", got: " + raw);
            }
            return val;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid numeric value for " + name + ": " + raw);
        }
    }

    private static String buildReproducibleAblationCommand(
            String repo,
            String suiteName,
            String datasetPath,
            AblationPreset preset,
            String arms,
            String scoring,
            WarmColdState cacheMode,
            int repeats,
            Integer candidateCap,
            int topK,
            boolean verify,
            boolean analyze,
            boolean power,
            boolean verbose,
            String outputDir) {
        StringBuilder sb = new StringBuilder("benchmark --ablation --repo ").append(repo);
        if (datasetPath != null && !datasetPath.isBlank()) {
            sb.append(" --dataset ").append(quoteCliArg(datasetPath));
        } else if (suiteName != null && !suiteName.isBlank()) {
            sb.append(" --suite ").append(quoteCliArg(suiteName));
        }
        sb.append(" --preset ").append(preset.cliName());
        if (preset == AblationPreset.CUSTOM) {
            sb.append(" --arms ").append(arms);
        }
        String defaultScoring = switch (preset) {
            case GRAPH_IMPACT -> "STRUCTURED";
            case RANKING_MODE, FULL_MATRIX -> "BOTH";
            case CUSTOM -> ("legacy-vs-structured".equalsIgnoreCase(arms) || "scoring".equalsIgnoreCase(arms))
                    ? "BOTH"
                    : "STRUCTURED";
        };
        if (scoring != null && !scoring.isBlank() && !defaultScoring.equalsIgnoreCase(scoring)) {
            sb.append(" --scoring ").append(scoring.toUpperCase(Locale.ROOT));
        }
        if (cacheMode != WarmColdState.WARM) {
            sb.append(" --cache-mode ").append(cacheMode.name());
        }
        if (repeats != 1) {
            sb.append(" --repeats ").append(repeats);
        }
        if (candidateCap != null) {
            sb.append(" --candidate-cap ").append(candidateCap);
        }
        sb.append(" --top-k ").append(topK);
        sb.append(verify ? " --verify" : " --no-verify");
        sb.append(analyze ? " --analyze" : " --no-analyze");
        if (power) {
            sb.append(" --power");
        }
        if (verbose) {
            sb.append(" --verbose");
        }
        if (outputDir != null && !outputDir.isBlank()) {
            sb.append(" --output-dir ").append(quoteCliArg(outputDir));
        }
        return sb.toString();
    }

    private static String quoteCliArg(String value) {
        if (value == null || value.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuotes = value.chars().anyMatch(Character::isWhitespace) || value.contains("\"");
        if (!needsQuotes) {
            return value;
        }
        return "\"" + value.replace("\"", "\\\"") + "\"";
    }

    private static void stageAblationArtifacts(
            String exportDirectory,
            Path targetDir,
            List<com.shravan.astra.controller.BenchmarkController.ArmComparison> rows,
            boolean writeSummaryCsv) throws IOException {
        Files.createDirectories(targetDir);
        if (exportDirectory != null && !exportDirectory.isBlank()) {
            Path srcDir = Path.of(exportDirectory).toAbsolutePath().normalize();
            if (Files.isDirectory(srcDir) && !srcDir.equals(targetDir)) {
                try (Stream<Path> walk = Files.walk(srcDir)) {
                    for (Path src : walk.toList()) {
                        Path rel = srcDir.relativize(src);
                        Path dest = targetDir.resolve(rel);
                        if (Files.isDirectory(src)) {
                            Files.createDirectories(dest);
                        } else {
                            if (dest.getParent() != null) {
                                Files.createDirectories(dest.getParent());
                            }
                            Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
            }
        }
        if (writeSummaryCsv && rows != null && !rows.isEmpty()) {
            StringBuilder csv = new StringBuilder("arm,answerMrr10,hit5,ndcg10,recall25,p50Ms,p95Ms\n");
            for (var row : rows) {
                csv.append(row.arm()).append(',')
                        .append(row.answerMrr() != null ? row.answerMrr() : "").append(',')
                        .append(row.hit5() != null ? row.hit5() : "").append(',')
                        .append(row.ndcg10() != null ? row.ndcg10() : "").append(',')
                        .append(row.recall25() != null ? row.recall25() : "").append(',')
                        .append(row.p50() != null ? row.p50() : "").append(',')
                        .append(row.p95() != null ? row.p95() : "").append('\n');
            }
            Files.writeString(targetDir.resolve("ablation-summary.csv"), csv.toString(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Executes an evaluation Python script with lifecycle logging and suppresses {@code stderr}
     * telemetry from terminal output unless {@code verbose} is enabled or the script fails.
     */
    private ProcessOutput runEvalPythonScript(String scriptName, String stagingMode, List<String> command, boolean verbose)
            throws IOException, InterruptedException {
        String argsSummary = formatCommandArgsForLog(command);
        log.info("[EVAL PYTHON START] script={} staging={} args={}", scriptName, stagingMode, argsSummary);
        long startNanos = System.nanoTime();
        ProcessOutput output = executor.run(command);
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
        if (output.exitCode() == 0) {
            log.info("[EVAL PYTHON END] script={} exitCode={} durationMs={}", scriptName, output.exitCode(), durationMs);
        } else {
            log.warn("[EVAL PYTHON END] script={} exitCode={} durationMs={}", scriptName, output.exitCode(), durationMs);
        }
        if ((verbose || output.exitCode() != 0) && output.stderrLines() != null && !output.stderrLines().isEmpty()) {
            for (String line : output.stderrLines()) {
                if (output.exitCode() != 0) {
                    consoleUI.printInfo("  " + ColorPalette.WARNING + "[" + scriptName + "] " + line + ColorPalette.RESET);
                } else {
                    consoleUI.printInfo("  " + ColorPalette.MUTED + "[" + scriptName + "] " + line + ColorPalette.RESET);
                }
            }
        }
        return output;
    }

    /**
     * Renders the arm comparison matrix, inserting a divider between {@code LEGACY} and
     * {@code STRUCTURED} blocks when both ranking modes appear in {@code BOTH} runs.
     */
    void renderAblationMatrix(List<com.shravan.astra.controller.BenchmarkController.ArmComparison> rows) {
        var table = new TableRenderer("Arm", "Answer MRR@10", "Hit@5", "NDCG@10", "Recall@25", "p50 ms", "p95 ms")
                .rightAlign(1, 2, 3, 4, 5, 6);
        List<com.shravan.astra.controller.BenchmarkController.ArmComparison> legacyRows = new ArrayList<>();
        List<com.shravan.astra.controller.BenchmarkController.ArmComparison> structuredRows = new ArrayList<>();
        List<com.shravan.astra.controller.BenchmarkController.ArmComparison> otherRows = new ArrayList<>();
        for (var row : rows) {
            String upper = row.arm() == null ? "" : row.arm().toUpperCase(Locale.ROOT);
            if (upper.contains("LEGACY")) {
                legacyRows.add(row);
            } else if (upper.contains("STRUCTURED")) {
                structuredRows.add(row);
            } else {
                otherRows.add(row);
            }
        }
        boolean splitBlocks = !legacyRows.isEmpty() && !structuredRows.isEmpty();
        List<com.shravan.astra.controller.BenchmarkController.ArmComparison> ordered = splitBlocks
                ? combineWithBlocks(legacyRows, structuredRows, otherRows)
                : rows;
        boolean addedStructuredDivider = false;
        boolean sawLegacy = false;
        for (var row : ordered) {
            String upper = row.arm() == null ? "" : row.arm().toUpperCase(Locale.ROOT);
            if (splitBlocks && !addedStructuredDivider && sawLegacy && upper.contains("STRUCTURED")) {
                table.addSeparator();
                addedStructuredDivider = true;
            }
            if (upper.contains("LEGACY")) {
                sawLegacy = true;
            }
            table.addRow(row.arm(), formatNum(row.answerMrr()), formatNum(row.hit5()),
                    formatNum(row.ndcg10()), formatNum(row.recall25()),
                    row.p50() == null ? "-" : row.p50().toString(),
                    row.p95() == null ? "-" : row.p95().toString());
        }
        consoleUI.printTable(table);
    }

    private static List<com.shravan.astra.controller.BenchmarkController.ArmComparison> combineWithBlocks(
            List<com.shravan.astra.controller.BenchmarkController.ArmComparison> legacyRows,
            List<com.shravan.astra.controller.BenchmarkController.ArmComparison> structuredRows,
            List<com.shravan.astra.controller.BenchmarkController.ArmComparison> otherRows) {
        List<com.shravan.astra.controller.BenchmarkController.ArmComparison> ordered =
                new ArrayList<>(legacyRows.size() + structuredRows.size() + otherRows.size());
        ordered.addAll(legacyRows);
        ordered.addAll(structuredRows);
        ordered.addAll(otherRows);
        return ordered;
    }

    /** Renders the {@code MANIFEST VERIFICATION} summary from JSON, falling back to raw output if unparseable. */
    void renderManifestVerification(ProcessOutput out) {
        JsonNode root = parseJsonOrNull(out != null ? out.stdout() : null);
        if (root == null || !root.isObject()) {
            fallbackPrintRawStdout(out != null ? out.stdout() : null);
            return;
        }
        consoleUI.printSection("MANIFEST VERIFICATION");
        String status = root.path("status").asText("PASS");
        String coloredStatus = "PASS".equalsIgnoreCase(status)
                ? ColorPalette.SUCCESS + status + ColorPalette.RESET
                : ColorPalette.ERROR + status + ColorPalette.RESET;
        double durationMs = root.path("durationMs").asDouble(0.0);
        long queryRows = root.path("queryRows").asLong(0L);
        int comparisons = root.path("comparisons").asInt(0);
        String durationText = String.format(Locale.ROOT, "%.2fs", durationMs / 1000.0);
        consoleUI.printInfo("  Status: " + coloredStatus + " (" + durationText + ") | "
                + formatInteger(queryRows) + (queryRows == 1 ? " query row" : " query rows")
                + " across " + comparisons + (comparisons == 1 ? " comparison" : " comparisons"));

        JsonNode details = root.path("manifestDetails");
        if (root.path("manifests").asInt(1) > 1 && details.isArray() && !details.isEmpty()) {
            for (JsonNode entry : details) {
                String mRepo = entry.path("repository").asText("-");
                String mCommit = shortHex(entry.path("commit").asText(null), 7);
                String mSha = shortHex(entry.path("datasetSha256").asText(null), 12);
                consoleUI.printInfo("  Repository: " + mRepo + " @ " + mCommit + " | SHA-256: " + mSha);
            }
        } else {
            String repo = root.path("repository").isMissingNode() || root.path("repository").isNull()
                    ? "-" : root.path("repository").asText("-");
            String shortCommit = shortHex(root.path("commit").asText(null), 7);
            String shortSha = shortHex(root.path("datasetSha256").asText(null), 12);
            consoleUI.printInfo("  Repository: " + repo + " @ " + shortCommit + " | SHA-256: " + shortSha);
        }

        List<String> arms = new ArrayList<>();
        for (JsonNode armNode : root.path("verifiedArms")) {
            arms.add(armNode.asText());
        }
        consoleUI.printInfo("  Arms: " + (arms.isEmpty() ? "-" : String.join(", ", arms)));

        JsonNode errorsNode = root.path("errors");
        if (errorsNode.isArray() && !errorsNode.isEmpty()) {
            for (JsonNode err : errorsNode) {
                consoleUI.printInfo("  " + ColorPalette.ERROR + "Error: " + err.asText() + ColorPalette.RESET);
            }
        }
        System.out.println();
    }

    /**
     * Renders the {@code PAIRED ANALYSIS} box-drawing table (separating quality and cost metrics)
     * and the Latency & Memory summary table, returning the parsed JSON payload for downstream summary use.
     */
    JsonNode renderPairedAnalysis(ProcessOutput out) {
        JsonNode root = parseJsonOrNull(out != null ? out.stdout() : null);
        if (root == null || !root.isObject() || !root.path("metrics").isArray()) {
            fallbackPrintRawStdout(out != null ? out.stdout() : null);
            return null;
        }
        String armA = root.path("armA").asText("A");
        String armB = root.path("armB").asText("B");
        int pairedQueries = root.path("pairedQueries").asInt(0);
        String holmScope = root.path("holmScope").asText("displayed");

        consoleUI.printSection("PAIRED ANALYSIS (" + armA + " vs " + armB + ", n=" + pairedQueries + ")");

        List<JsonNode> qualityRows = new ArrayList<>();
        List<JsonNode> costRows = new ArrayList<>();
        for (JsonNode m : root.path("metrics")) {
            if (m.path("lowerIsBetter").asBoolean(false)) {
                costRows.add(m);
            } else {
                qualityRows.add(m);
            }
        }

        var table = new TableRenderer(
                "Metric", "Baseline", "Candidate", "Delta", "W/L/T", "p-val", "Holm p", "95% Bootstrap CI", "Verdict")
                .rightAlign(1, 2, 3, 5, 6);
        for (JsonNode row : qualityRows) {
            addPairedMetricRow(table, row, false);
        }
        if (!qualityRows.isEmpty() && !costRows.isEmpty()) {
            table.addSeparator();
        }
        for (JsonNode row : costRows) {
            addPairedMetricRow(table, row, true);
        }
        consoleUI.printTable(table);
        consoleUI.printInfo("  Holm scope: " + holmScope + " | Delta = Candidate - Baseline");
        System.out.println();

        JsonNode resources = root.path("resources");
        if (resources.isArray() && !resources.isEmpty()) {
            Set<String> distinctRepos = new java.util.LinkedHashSet<>();
            for (JsonNode res : resources) {
                distinctRepos.add(res.path("repo").asText(""));
            }
            boolean multiRepo = distinctRepos.size() > 1;
            var resTable = new TableRenderer("Arm", "p50 (ms)", "p95 (ms)", "Heap", "Graph Cache")
                    .rightAlign(1, 2, 3, 4);
            for (JsonNode res : resources) {
                String armLabel = multiRepo
                        ? res.path("repo").asText() + " " + res.path("arm").asText()
                        : res.path("arm").asText();
                resTable.addRow(
                        armLabel,
                        formatNullableFixed(res.path("p50Ms"), "%.2f", ""),
                        formatNullableFixed(res.path("p95Ms"), "%.2f", ""),
                        formatNullableFixed(res.path("heapMiB"), "%.1f", " MiB"),
                        formatNullableFixed(res.path("graphCacheMiB"), "%.1f", " MiB"));
            }
            consoleUI.printInfo("  Latency & Memory:");
            consoleUI.printTable(resTable);
        }
        return root;
    }

    private void addPairedMetricRow(TableRenderer table, JsonNode row, boolean lowerIsBetter) {
        String metric = row.path("metric").asText();
        double baseline = row.path("baseline").asDouble(0.0);
        double candidate = row.path("candidate").asDouble(0.0);
        double delta = row.path("delta").asDouble(0.0);
        int wins = row.path("wins").asInt(0);
        int losses = row.path("losses").asInt(0);
        int ties = row.path("ties").asInt(0);
        Double signFlipP = row.path("signFlipP").isNumber() ? row.path("signFlipP").asDouble() : null;
        Double holmP = row.path("holmP").isNumber() ? row.path("holmP").asDouble() : null;
        JsonNode holmByFamily = row.path("holmByFamily");
        String holmCell = formatHolmCell(holmP, holmByFamily);
        double ciLow = row.path("ciLow").asDouble(0.0);
        double ciHigh = row.path("ciHigh").asDouble(0.0);
        String verdict = row.path("niVerdict").isTextual() ? row.path("niVerdict").asText() : "-";

        String deltaStr = colorizeDelta(formatSignedMetric(delta, lowerIsBetter), delta, holmP, lowerIsBetter);
        String ciStr = "[" + formatSignedMetric(ciLow, lowerIsBetter) + ", "
                + formatSignedMetric(ciHigh, lowerIsBetter) + "]";
        String verdictStr = colorizeVerdict(verdict);

        table.addRow(
                metric,
                formatUnsignedMetric(baseline, lowerIsBetter),
                formatUnsignedMetric(candidate, lowerIsBetter),
                deltaStr,
                wins + "/" + losses + "/" + ties,
                formatPValue(signFlipP),
                holmCell,
                ciStr,
                verdictStr);
    }

    /** Renders the {@code POWER ANALYSIS} sample-size table and highlights underpowered sample sizes. */
    JsonNode renderPowerAnalysis(ProcessOutput out) {
        JsonNode root = parseJsonOrNull(out != null ? out.stdout() : null);
        if (root == null || !root.isObject() || !root.path("tests").isArray()) {
            fallbackPrintRawStdout(out != null ? out.stdout() : null);
            return null;
        }
        consoleUI.printSection("POWER ANALYSIS");
        String metric = root.path("metric").asText("answerReciprocalRank@10");
        double meanDelta = root.path("meanDelta").asDouble(0.0);
        double sampleSd = root.path("sampleSd").asDouble(0.0);
        double targetPower = root.path("targetPower").asDouble(0.8);
        Integer sampleN = root.path("n").isInt() ? root.path("n").asInt() : null;

        consoleUI.printInfo(String.format(Locale.ROOT,
                "  Metric: %s | Mean shift: %s (SD: %.4f) | Target power: %.0f%%",
                metric, formatSignedMetric(meanDelta, false), sampleSd, targetPower * 100.0));

        var table = new TableRenderer("Test", "Alpha", "Normal N", "Paired t N").rightAlign(1, 2, 3);
        for (JsonNode testRow : root.path("tests")) {
            String testName = testRow.path("test").asText();
            double alpha = testRow.path("alpha").asDouble(0.05);
            int normalN = testRow.path("normalN").asInt(0);
            int pairedTN = testRow.path("pairedTN").asInt(0);
            String pairedTStr = String.valueOf(pairedTN);
            if (sampleN != null && pairedTN > 0) {
                pairedTStr = (sampleN < pairedTN ? ColorPalette.WARNING : ColorPalette.SUCCESS)
                        + pairedTStr + ColorPalette.RESET;
            }
            table.addRow(
                    testName,
                    String.format(Locale.ROOT, "%.4f", alpha),
                    String.valueOf(normalN),
                    pairedTStr);
        }
        consoleUI.printTable(table);
        return root;
    }

    /**
     * Renders the final {@code SUMMARY & KEY DELTAS} section highlighting the primary NI/significance
     * verdict, power adequacy, headline metric shifts, latency/memory costs, and Holm watch-outs.
     */
    void renderSummaryAndKeyDeltas(JsonNode analysisJson, JsonNode powerJson, String fallbackScoring) {
        if (analysisJson == null || !analysisJson.isObject()) {
            return;
        }
        consoleUI.printSection("SUMMARY & KEY DELTAS");
        String armA = analysisJson.path("armA").asText("A");
        String armB = analysisJson.path("armB").asText("B");
        int n = analysisJson.path("pairedQueries").asInt(0);
        List<String> repos = new ArrayList<>();
        for (JsonNode repoNode : analysisJson.path("repos")) {
            repos.add(repoNode.asText());
        }
        String repoLabel = repos.isEmpty() ? "-" : String.join(", ", repos);
        String scoringLabel = analysisJson.path("scoringMode").isTextual()
                && !analysisJson.path("scoringMode").asText().isBlank()
                ? analysisJson.path("scoringMode").asText()
                : fallbackScoring;

        consoleUI.printInfo(String.format(Locale.ROOT,
                "  Comparison:  %s (Baseline) -> %s (Candidate) on %s (n=%d%s)",
                armA, armB, repoLabel, n,
                (scoringLabel != null && !scoringLabel.isBlank()) ? ", " + scoringLabel : ""));

        Map<String, JsonNode> byMetric = new LinkedHashMap<>();
        for (JsonNode row : analysisJson.path("metrics")) {
            byMetric.put(row.path("metric").asText(), row);
        }

        JsonNode primaryRow = byMetric.get("answerReciprocalRank@10");
        if (primaryRow == null) {
            primaryRow = byMetric.values().stream()
                    .filter(node -> !node.path("lowerIsBetter").asBoolean(false))
                    .findFirst()
                    .orElse(byMetric.isEmpty() ? null : byMetric.values().iterator().next());
        }
        StringBuilder verdictLine = new StringBuilder("  Verdict:     ");
        if (primaryRow != null) {
            String primaryName = primaryRow.path("metric").asText();
            String verdictText = primaryRow.path("niVerdict").isTextual()
                    ? primaryRow.path("niVerdict").asText()
                    : "-";
            Double pVal = primaryRow.path("holmP").isNumber()
                    ? primaryRow.path("holmP").asDouble()
                    : (primaryRow.path("signFlipP").isNumber() ? primaryRow.path("signFlipP").asDouble() : null);
            verdictLine.append(primaryName).append(" = ").append(colorizeVerdict(verdictText));
            JsonNode primaryByFamily = primaryRow.path("holmByFamily");
            if (!primaryRow.path("holmP").isNumber() && primaryByFamily.isObject() && primaryByFamily.size() > 1) {
                verdictLine.append(" (Holm ").append(formatHolmCell(null, primaryByFamily)).append(")");
            } else if (pVal != null) {
                verdictLine.append(" (Holm p=").append(formatPValue(pVal)).append(")");
            }
        } else {
            verdictLine.append("-");
        }
        if (powerJson != null && powerJson.path("tests").isArray() && !powerJson.path("tests").isEmpty()) {
            int pairedTN = powerJson.path("tests").get(0).path("pairedTN").asInt(0);
            int targetPct = (int) Math.round(powerJson.path("targetPower").asDouble(0.8) * 100.0);
            int sampleN = powerJson.path("n").isInt() && powerJson.path("n").asInt() > 0
                    ? powerJson.path("n").asInt()
                    : n;
            if (sampleN > 0 && pairedTN > 0) {
                verdictLine.append(" | ");
                if (sampleN < pairedTN) {
                    verdictLine.append(ColorPalette.WARNING)
                            .append("underpowered at n=").append(sampleN)
                            .append(", need ~").append(pairedTN)
                            .append(" queries for ").append(targetPct).append("% power")
                            .append(ColorPalette.RESET);
                } else {
                    verdictLine.append(ColorPalette.SUCCESS)
                            .append("powered at n=").append(sampleN)
                            .append(ColorPalette.RESET);
                }
            }
        }
        consoleUI.printInfo(verdictLine.toString());

        List<String> headlineKeys = List.of("answerReciprocalRank@10", "answerHitRate@10", "answerNdcg@10", "ndcg@10");
        boolean printedQualityHeader = false;
        for (String key : headlineKeys) {
            JsonNode row = byMetric.get(key);
            if (row == null) {
                continue;
            }
            double baseline = row.path("baseline").asDouble(0.0);
            double candidate = row.path("candidate").asDouble(0.0);
            double delta = row.path("delta").asDouble(0.0);
            int wins = row.path("wins").asInt(0);
            int losses = row.path("losses").asInt(0);
            int ties = row.path("ties").asInt(0);
            String changeSuffix = formatQualityRelativeSuffix(key, baseline, delta);
            String signedWithRel = formatSignedMetric(delta, false) + changeSuffix;
            String coloredShift = colorizeDelta(signedWithRel, delta, null, false);
            String prefix = !printedQualityHeader ? "  Quality:     " : "               ";
            printedQualityHeader = true;
            consoleUI.printInfo(String.format(Locale.ROOT,
                    "%s%-24s %.4f -> %.4f (%s) [%dW / %dL / %dT]",
                    prefix, key, baseline, candidate, coloredShift, wins, losses, ties));
        }

        JsonNode latencyRow = byMetric.get("ms.endToEnd");
        if (latencyRow == null) {
            latencyRow = byMetric.get("queryLatencyMs");
        }
        StringBuilder costLine = new StringBuilder("  Cost:        ");
        boolean hasCost = false;
        if (latencyRow != null) {
            double latBase = latencyRow.path("baseline").asDouble(0.0);
            double latCand = latencyRow.path("candidate").asDouble(0.0);
            double latDelta = latencyRow.path("delta").asDouble(0.0);
            Double latHolmP = latencyRow.path("holmP").isNumber() ? latencyRow.path("holmP").asDouble() : null;
            costLine.append(String.format(Locale.ROOT, "End-to-end %.2f -> %.2f ms (%s)",
                    latBase, latCand, colorizeDelta(formatSignedMetric(latDelta, true) + " ms", latDelta, latHolmP, true)));
            List<String> breakdown = new ArrayList<>();
            JsonNode trav = byMetric.get("ms.graphTraversal");
            if (trav != null) {
                breakdown.add("traversal: " + formatSignedMetric(trav.path("delta").asDouble(0.0), true) + " ms");
            }
            JsonNode hyd = byMetric.get("ms.graphHydration");
            if (hyd != null) {
                breakdown.add("hydration: " + formatSignedMetric(hyd.path("delta").asDouble(0.0), true) + " ms");
            }
            if (!breakdown.isEmpty()) {
                costLine.append(" (").append(String.join(", ", breakdown)).append(")");
            }
            hasCost = true;
        }
        JsonNode resources = analysisJson.path("resources");
        if (resources.isArray() && resources.size() >= 2) {
            Double cacheA = null;
            Double cacheB = null;
            for (JsonNode res : resources) {
                String rArm = res.path("arm").asText("");
                if (armA.equals(rArm) && cacheA == null && res.path("graphCacheMiB").isNumber()) {
                    cacheA = res.path("graphCacheMiB").asDouble();
                } else if (armB.equals(rArm) && cacheB == null && res.path("graphCacheMiB").isNumber()) {
                    cacheB = res.path("graphCacheMiB").asDouble();
                }
            }
            if (cacheA != null && cacheB != null) {
                double cacheDelta = cacheB - cacheA;
                if (hasCost) {
                    costLine.append(" | ");
                }
                costLine.append(String.format(Locale.ROOT, "Graph cache %.1f -> %.1f MiB (%+.1f MiB)",
                        cacheA, cacheB, Math.abs(cacheDelta) < 1e-9 ? 0.0 : cacheDelta));
                hasCost = true;
            }
        }
        if (hasCost) {
            consoleUI.printInfo(costLine.toString());
        }

        List<String> watchOuts = new ArrayList<>();
        for (JsonNode row : analysisJson.path("metrics")) {
            boolean lowerIsBetter = row.path("lowerIsBetter").asBoolean(false);
            double delta = row.path("delta").asDouble(0.0);
            boolean unfavorable = (lowerIsBetter && delta > 1e-12) || (!lowerIsBetter && delta < -1e-12);
            if (!unfavorable) {
                continue;
            }
            Double holmP = row.path("holmP").isNumber() ? row.path("holmP").asDouble() : null;
            if (holmP != null && holmP < 0.05) {
                watchOuts.add(row.path("metric").asText() + " " + formatSignedMetric(delta, lowerIsBetter)
                        + " (Holm p=" + formatPValue(holmP) + ")");
                continue;
            }
            JsonNode holmByFamily = row.path("holmByFamily");
            if (holmP == null && holmByFamily.isObject() && holmByFamily.size() > 1) {
                List<String> sigFamilies = new ArrayList<>();
                holmByFamily.fields().forEachRemaining(entry -> {
                    if (entry.getValue().isNumber() && entry.getValue().asDouble() < 0.05) {
                        sigFamilies.add(entry.getKey() + "=" + formatPValue(entry.getValue().asDouble()));
                    }
                });
                if (!sigFamilies.isEmpty()) {
                    watchOuts.add(row.path("metric").asText() + " " + formatSignedMetric(delta, lowerIsBetter)
                            + " (Holm " + String.join(", ", sigFamilies) + ")");
                }
            }
        }
        if (watchOuts.isEmpty()) {
            consoleUI.printInfo("  Watch-outs:  " + ColorPalette.SUCCESS + "None" + ColorPalette.RESET);
        } else {
            consoleUI.printInfo("  Watch-outs:  " + ColorPalette.ERROR + String.join("; ", watchOuts)
                    + ColorPalette.RESET);
        }
        System.out.println();
    }

    private static String formatQualityRelativeSuffix(String metric, double baseline, double delta) {
        if (metric != null && metric.toLowerCase(Locale.ROOT).contains("hitrate")) {
            double pp = delta * 100.0;
            return String.format(Locale.ROOT, " / %+.1f pp", Math.abs(pp) < 1e-9 ? 0.0 : pp);
        }
        if (Math.abs(baseline) <= 1e-12) {
            return "";
        }
        double pct = (delta / baseline) * 100.0;
        return String.format(Locale.ROOT, " / %+.1f%%", Math.abs(pct) < 1e-9 ? 0.0 : pct);
    }

    private static JsonNode parseJsonOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return JSON_MAPPER.readTree(raw.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static void fallbackPrintRawStdout(String stdout) {
        if (stdout != null && !stdout.isBlank()) {
            System.out.print(stdout);
            if (!stdout.endsWith("\n")) {
                System.out.println();
            }
        }
    }

    private static String formatUnsignedMetric(double value, boolean twoDecimals) {
        double normalized = Math.abs(value) < 1e-12 ? 0.0 : value;
        return String.format(Locale.ROOT, twoDecimals ? "%.2f" : "%.4f", normalized);
    }

    private static String formatSignedMetric(double value, boolean twoDecimals) {
        double threshold = twoDecimals ? 0.005 : 0.00005;
        double normalized = Math.abs(value) < 1e-12 ? 0.0 : (Math.abs(value) < threshold && value < 0 ? 0.0 : value);
        return String.format(Locale.ROOT, twoDecimals ? "%+.2f" : "%+.4f", normalized);
    }

    private static String formatHolmCell(Double holmP, JsonNode holmByFamily) {
        if (holmP != null) {
            return formatPValue(holmP);
        }
        if (holmByFamily != null && holmByFamily.isObject() && !holmByFamily.isEmpty()) {
            List<String> parts = new ArrayList<>();
            holmByFamily.fields().forEachRemaining(entry -> {
                Double val = entry.getValue().isNumber() ? entry.getValue().asDouble() : null;
                parts.add(entry.getKey() + ": " + formatPValue(val));
            });
            return String.join(", ", parts);
        }
        return "-";
    }

    private static String formatPValue(Double p) {
        if (p == null) {
            return "-";
        }
        if (p < 0.0005) {
            return "<0.001";
        }
        return String.format(Locale.ROOT, "%.4f", p);
    }

    private static String formatNullableFixed(JsonNode node, String pattern, String suffix) {
        if (node == null || !node.isNumber()) {
            return "-";
        }
        return String.format(Locale.ROOT, pattern, node.asDouble()) + suffix;
    }

    private static String colorizeDelta(String formatted, double delta, Double holmP, boolean lowerIsBetter) {
        if (Math.abs(delta) <= 1e-12) {
            return ColorPalette.WARNING + formatted + ColorPalette.RESET;
        }
        boolean favorable = (!lowerIsBetter && delta > 0) || (lowerIsBetter && delta < 0);
        if (favorable) {
            return ColorPalette.SUCCESS + formatted + ColorPalette.RESET;
        }
        if (lowerIsBetter && (holmP == null || holmP >= 0.05)) {
            return ColorPalette.WARNING + formatted + ColorPalette.RESET;
        }
        return ColorPalette.ERROR + formatted + ColorPalette.RESET;
    }

    private static String colorizeVerdict(String verdict) {
        if (verdict == null || verdict.isBlank() || "-".equals(verdict)) {
            return "-";
        }
        if ("NON_INFERIOR".equalsIgnoreCase(verdict) || "PASS".equalsIgnoreCase(verdict)) {
            return ColorPalette.SUCCESS + verdict + ColorPalette.RESET;
        }
        if ("INCONCLUSIVE".equalsIgnoreCase(verdict)) {
            return ColorPalette.WARNING + verdict + ColorPalette.RESET;
        }
        if ("INFERIOR".equalsIgnoreCase(verdict) || "FAIL".equalsIgnoreCase(verdict)) {
            return ColorPalette.ERROR + verdict + ColorPalette.RESET;
        }
        return verdict;
    }

    private static String shortHex(String hex, int len) {
        if (hex == null || hex.isBlank()) {
            return "-";
        }
        String trimmed = hex.trim();
        return trimmed.substring(0, Math.min(len, trimmed.length()));
    }

    private static String formatInteger(long value) {
        return NumberFormat.getIntegerInstance(Locale.US).format(value);
    }

    private static String formatCommandArgsForLog(List<String> command) {
        if (command == null || command.size() <= 3) {
            return "";
        }
        return String.join(" ", command.subList(3, command.size()));
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path entry : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
            log.debug("[EVAL TEMP CLEANUP] removed={}", dir);
        } catch (IOException e) {
            log.warn("[EVAL TEMP CLEANUP] failed path={} error={}", dir, e.getMessage(), e);
        }
    }

    static Path resolveScript(Path cwd, String override, String environment, String script) {
        String directory = override != null ? override : environment;
        var roots = new ArrayList<Path>();
        if (directory != null && !directory.isBlank()) {
            roots.add(cwd.resolve(directory));
        } else {
            roots.add(cwd.resolve("eval"));
            if (cwd.getParent() != null) roots.add(cwd.getParent().resolve("eval"));
        }
        for (Path root : roots) {
            var file = root.resolve(script).normalize();
            if (Files.isRegularFile(file) && Files.isReadable(file)) return file;
        }
        throw new IllegalArgumentException("Cannot find " + script + ". Set --scripts-dir or ASTRA_BENCHMARK_SCRIPTS_DIR.");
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
