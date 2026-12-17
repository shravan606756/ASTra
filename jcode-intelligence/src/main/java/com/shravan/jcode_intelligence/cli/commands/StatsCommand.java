package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO;

import java.util.List;

/**
 * Retrieves chunk count and type breakdown statistics for a given repository.
 */
public class StatsCommand implements Command {

    private final ApiClient apiClient;
    private final ConsoleUI consoleUI;
    private final ShellContext context;

    public StatsCommand(ApiClient apiClient, ConsoleUI consoleUI) {
        this(apiClient, consoleUI, new ShellContext());
    }

    public StatsCommand(ApiClient apiClient, ConsoleUI consoleUI, ShellContext context) {
        this.apiClient = apiClient;
        this.consoleUI = consoleUI;
        this.context = context;
    }

    @Override
    public String name() {
        return "stats";
    }

    @Override
    public String description() {
        return "Show indexing and enrichment statistics for a repository";
    }

    @Override
    public CommandResult execute(List<String> args) {
        String repoId = (args != null && !args.isEmpty() && args.get(0) != null && !args.get(0).isBlank())
                ? args.get(0).trim()
                : (context != null ? context.getCurrentRepository() : null);

        if (repoId == null || repoId.isBlank()) {
            consoleUI.printError("Usage: stats [repositoryId]");
            return CommandResult.SUCCESS;
        }

        try {
            RepositoryStatsDTO stats = apiClient.getRepositoryStats(repoId);

            if (stats == null || stats.getTotalChunks() == 0) {
                consoleUI.printInfo("Repository '" + repoId + "' not found or contains no indexed chunks.");
                return CommandResult.SUCCESS;
            }

            consoleUI.printStats(repoId, stats);
        } catch (ApiException e) {
            consoleUI.printError("Failed to get stats: " + e.getMessage());
        }
        return CommandResult.SUCCESS;
    }
}
