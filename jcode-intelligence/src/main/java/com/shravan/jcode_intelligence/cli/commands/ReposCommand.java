package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.BunnyState;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.cli.ui.TableRenderer;
import com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO;

import java.util.List;

/**
 * Lists all distinct repository IDs indexed in the backend.
 */
public class ReposCommand implements Command {

    private final ApiClient apiClient;
    private final ConsoleUI consoleUI;
    private final ShellContext context;

    public ReposCommand(ApiClient apiClient, ConsoleUI consoleUI) {
        this(apiClient, consoleUI, new ShellContext());
    }

    public ReposCommand(ApiClient apiClient, ConsoleUI consoleUI, ShellContext context) {
        this.apiClient = apiClient;
        this.consoleUI = consoleUI;
        this.context = context;
    }

    @Override
    public String name() {
        return "repos";
    }

    @Override
    public String description() {
        return "List all indexed repositories (optional: --status)";
    }

    @Override
    public CommandResult execute(List<String> args) {
        boolean includeStatus = false;
        if (args != null) {
            for (String arg : args) {
                if (arg == null || arg.isBlank()) {
                    continue;
                }
                if ("--status".equalsIgnoreCase(arg) || "-s".equalsIgnoreCase(arg)) {
                    includeStatus = true;
                } else {
                    consoleUI.printError("Unknown option '" + arg + "'. Usage: repos [--status]");
                    return CommandResult.SUCCESS;
                }
            }
        }

        consoleUI.startProgressAnimation(BunnyState.SEARCHING,
                new String[] { "Looking through my burrows..." });
        try {
            List<String> repos = apiClient.listRepositories();
            if (repos == null || repos.isEmpty()) {
                consoleUI.showBunny(BunnyState.CONFUSED);
                consoleUI.printInfo("  No repositories indexed.");
            } else {
                String activeRepo = context != null ? context.getCurrentRepository() : null;
                consoleUI.stopProgressAnimation();
                consoleUI.printHeader("Indexed Repositories");
                if (includeStatus) {
                    TableRenderer table = new TableRenderer("Repository ID", "Active", "Total Chunks", "Enrichment");
                    for (String repo : repos) {
                        String activeMark = repo.equals(activeRepo) ? "*" : "";
                        String chunks = "-";
                        String enrichment = "UNKNOWN";
                        try {
                            RepositoryStatsDTO stats = apiClient.getRepositoryStats(repo);
                            if (stats != null) {
                                chunks = String.valueOf(stats.getTotalChunks());
                                enrichment = (stats.getEnrichmentStatus() != null && !stats.getEnrichmentStatus().isBlank())
                                        ? stats.getEnrichmentStatus()
                                        : "ABSENT";
                            }
                        } catch (Exception ignored) {
                            // Preserve partial listing when individual repo stats fail
                        }
                        table.addRow(repo, activeMark, chunks, enrichment);
                    }
                    consoleUI.printTable(table);
                } else {
                    TableRenderer table = new TableRenderer("Repository ID", "Active");
                    for (String repo : repos) {
                        String activeMark = repo.equals(activeRepo) ? "*" : "";
                        table.addRow(repo, activeMark);
                    }
                    consoleUI.printTable(table);
                }
            }
        } catch (ApiException e) {
            consoleUI.printError("Failed to list repositories: " + e.getMessage());
        } finally {
            consoleUI.stopProgressAnimation();
        }
        return CommandResult.SUCCESS;
    }
}
