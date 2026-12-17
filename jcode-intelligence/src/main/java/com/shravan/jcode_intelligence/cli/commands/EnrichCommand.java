package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.BunnyState;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.cli.ui.TableRenderer;
import com.shravan.jcode_intelligence.dto.request.EnrichRequest;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;

import java.util.List;
import java.util.Locale;

/**
 * Triggers Stage 2 structural enrichment (Call-Site Index and Code Graph) for an already-indexed repository.
 */
public class EnrichCommand implements Command {

    private static final String USAGE =
            "Usage: enrich [repositoryId] [--path <projectPath>] (or select an active repo with 'use <id>')";

    private final ApiClient apiClient;
    private final ConsoleUI consoleUI;
    private final ShellContext context;

    public EnrichCommand(ApiClient apiClient, ConsoleUI consoleUI, ShellContext context) {
        this.apiClient = apiClient;
        this.consoleUI = consoleUI;
        this.context = context;
    }

    @Override
    public String name() {
        return "enrich";
    }

    @Override
    public String description() {
        return "Build Call-Site Index and Code Graph for an indexed repository";
    }

    @Override
    public CommandResult execute(List<String> args) {
        String repositoryId = null;
        String projectPath = null;

        if (args != null) {
            for (int i = 0; i < args.size(); i++) {
                String arg = args.get(i);
                if (arg == null || arg.isBlank()) {
                    continue;
                }
                if ("--path".equalsIgnoreCase(arg) || "-p".equalsIgnoreCase(arg)) {
                    if (i + 1 >= args.size() || args.get(i + 1) == null || args.get(i + 1).isBlank()
                            || args.get(i + 1).startsWith("-")) {
                        consoleUI.printError("Missing value for " + arg + ". " + USAGE);
                        return CommandResult.SUCCESS;
                    }
                    projectPath = args.get(++i).trim();
                } else if (arg.toLowerCase(Locale.ROOT).startsWith("--path=")) {
                    String val = arg.substring("--path=".length()).trim();
                    if (val.isEmpty()) {
                        consoleUI.printError("Missing value for --path=. " + USAGE);
                        return CommandResult.SUCCESS;
                    }
                    projectPath = val;
                } else if (arg.startsWith("-")) {
                    consoleUI.printError("Unknown option '" + arg + "'. " + USAGE);
                    return CommandResult.SUCCESS;
                } else if (repositoryId == null) {
                    repositoryId = arg.trim();
                } else {
                    consoleUI.printError("Unexpected argument '" + arg + "'. " + USAGE);
                    return CommandResult.SUCCESS;
                }
            }
        }

        if (repositoryId == null || repositoryId.isBlank()) {
            repositoryId = (context != null) ? context.getCurrentRepository() : null;
        }
        if (repositoryId == null || repositoryId.isBlank()) {
            consoleUI.printError(USAGE);
            return CommandResult.SUCCESS;
        }

        EnrichRequest request = new EnrichRequest(projectPath);
        consoleUI.startProgressAnimation(
                BunnyState.DIGGING,
                new String[]{
                        "Running Stage 2 structural enrichment for '" + repositoryId + "'...",
                        "Extracting call sites and resolving symbol graph...",
                        "Almost there..."
                }
        );

        try {
            EnrichResponse response = apiClient.enrichRepository(repositoryId, request);
            consoleUI.stopProgressAnimation();

            if (response == null) {
                consoleUI.printError("Enrichment failed: empty response from backend.");
                return CommandResult.SUCCESS;
            }

            String status = response.getStatus() != null
                    ? response.getStatus().trim().toUpperCase(Locale.ROOT)
                    : "UNKNOWN";
            String effectiveRepo = (response.getRepositoryId() != null && !response.getRepositoryId().isBlank())
                    ? response.getRepositoryId()
                    : repositoryId;

            if ("READY".equals(status)) {
                consoleUI.showSignBunny("Structural enrichment ready!", BunnyState.SUCCESS);
                renderMetricsTable(effectiveRepo, status, response);
                printGenerationLinks(response);
            } else if ("DEGRADED".equals(status)) {
                String msg = (response.getMessage() != null && !response.getMessage().isBlank())
                        ? response.getMessage()
                        : "Code graph construction degraded.";
                consoleUI.printWarning("Structural enrichment completed in DEGRADED state: " + msg);
                renderMetricsTable(effectiveRepo, status, response);
                printGenerationLinks(response);
                consoleUI.printInfo("Note: Call-site lookup ('calls') is ready, while Graph RAG traversal is unavailable.");
            } else {
                String msg = (response.getMessage() != null && !response.getMessage().isBlank())
                        ? response.getMessage()
                        : "Enrichment ended with status " + status + ".";
                consoleUI.printError("Enrichment failed (" + status + "): " + msg);
            }
        } catch (ApiException e) {
            consoleUI.stopProgressAnimation();
            consoleUI.printError(formatApiError(repositoryId, e));
        } finally {
            consoleUI.stopProgressAnimation();
        }

        return CommandResult.SUCCESS;
    }

    private void renderMetricsTable(String repoId, String status, EnrichResponse response) {
        TableRenderer table = new TableRenderer(
                "Repository", "Status", "Call Sites", "Graph Nodes", "Graph Edges", "Duration"
        );
        table.addRow(
                repoId,
                status,
                String.valueOf(response.getCallSiteCount()),
                String.valueOf(response.getGraphNodeCount()),
                String.valueOf(response.getGraphEdgeCount()),
                formatDuration(response.getDurationMs())
        );
        consoleUI.printTable(table);
    }

    private void printGenerationLinks(EnrichResponse response) {
        consoleUI.printInfo("Generations: sparse=" + valueOrDash(response.getSparseGenerationId())
                + ", callSites=" + valueOrDash(response.getCallSitesGenerationId())
                + ", graph=" + valueOrDash(response.getGraphGenerationId()));
    }

    private static String valueOrDash(String value) {
        return (value != null && !value.isBlank()) ? value : "-";
    }

    private static String formatDuration(long durationMs) {
        if (durationMs < 1000L) {
            return durationMs + " ms";
        }
        return String.format(Locale.ROOT, "%.1f s", durationMs / 1000.0);
    }

    private static String formatApiError(String repoId, ApiException e) {
        int code = e.getStatusCode();
        String msg = (e.getMessage() != null && !e.getMessage().isBlank()) ? e.getMessage() : "Unknown error";
        String errorCode = e.getErrorCode() != null ? e.getErrorCode().trim().toUpperCase(Locale.ROOT) : null;
        return switch (code) {
            case 404 -> "Repository '" + repoId + "' is not indexed yet. Run 'index <path_or_url> " + repoId + "' first.";
            case 409 -> {
                if ("SOURCE_DRIFT_DETECTED".equals(errorCode)
                        || (errorCode == null && msg.contains("Re-run 'index'"))) {
                    yield "Workspace modified since Stage 1 indexing for '" + repoId + "'. Re-run 'index' before 'enrich'.";
                }
                if ("WORKSPACE_MISMATCH".equals(errorCode)
                        || (errorCode == null && msg.toLowerCase(Locale.ROOT).contains("does not match"))) {
                    yield "Workspace mismatch for '" + repoId + "': " + msg + " Re-index Stage 1 to analyze different source.";
                }
                yield "Enrichment blocked: " + msg + " (wait for active indexing/enrichment to finish, or retry).";
            }
            case 422 -> "Source unavailable: " + msg + ". Re-run with: enrich " + repoId + " --path <local_project_path>";
            default -> "Enrichment failed: " + msg;
        };
    }
}
