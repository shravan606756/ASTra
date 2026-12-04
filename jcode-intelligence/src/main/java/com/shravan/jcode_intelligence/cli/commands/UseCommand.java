package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Sets the active repository for subsequent commands after verifying it exists in the backend.
 *
 * <p>Usage: {@code use <repositoryId>}
 */
public class UseCommand implements Command {

    private final ApiClient apiClient;
    private final ShellContext context;
    private final ConsoleUI consoleUI;

    public UseCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI) {
        this.apiClient = apiClient;
        this.context = context;
        this.consoleUI = consoleUI;
    }

    public UseCommand(ShellContext context, ConsoleUI consoleUI) {
        this(null, context, consoleUI);
    }

    @Override
    public String name() {
        return "use";
    }

    @Override
    public String description() {
        return "Set the active repository";
    }

    @Override
    public CommandResult execute(List<String> args) {
        if (args == null || args.isEmpty()) {
            printCurrentRepository();
            return CommandResult.SUCCESS;
        }

        String repoId = args.get(0) != null ? args.get(0).trim() : "";
        if (repoId.isEmpty()) {
            printCurrentRepository();
            return CommandResult.SUCCESS;
        }

        if (apiClient == null) {
            consoleUI.printError("Could not verify repository '" + repoId + "': backend client is unavailable.");
            return CommandResult.SUCCESS;
        }

        List<String> rawRepositories;
        try {
            rawRepositories = apiClient.listRepositories();
        } catch (ApiException e) {
            consoleUI.printError("Could not verify repository '" + repoId + "': " + e.getMessage());
            return CommandResult.SUCCESS;
        } catch (RuntimeException e) {
            consoleUI.printError("Could not verify repository '" + repoId + "': " + e.getMessage());
            return CommandResult.SUCCESS;
        }

        if (rawRepositories == null) {
            consoleUI.printError("Could not verify repository '" + repoId + "': backend returned an invalid response.");
            return CommandResult.SUCCESS;
        }

        Set<String> availableRepos = new LinkedHashSet<>();
        for (String candidate : rawRepositories) {
            if (candidate != null && !candidate.isBlank()) {
                availableRepos.add(candidate.trim());
            }
        }

        if (availableRepos.contains(repoId)) {
            context.setCurrentRepository(repoId);
            consoleUI.printSuccess("Switched to repository: " + repoId);
            return CommandResult.SUCCESS;
        }

        Optional<String> suggestion = findUnambiguousSuggestion(repoId, availableRepos);
        if (suggestion.isPresent()) {
            consoleUI.printWarning("Repository '" + repoId + "' is not indexed. Did you mean '"
                    + suggestion.get() + "'? Run 'repos' to see available repository IDs.");
        } else {
            consoleUI.printWarning("Repository '" + repoId + "' is not indexed. Run 'repos' to see available repository IDs.");
        }
        return CommandResult.SUCCESS;
    }

    private void printCurrentRepository() {
        if (context.getCurrentRepository() == null) {
            consoleUI.printInfo("No repository selected.");
        } else {
            consoleUI.printInfo("Current repository: " + context.getCurrentRepository());
        }
    }

    /**
     * Finds a single unambiguous close match for {@code target} among {@code candidates},
     * returning empty if no candidate is close enough or if multiple candidates tie.
     */
    static Optional<String> findUnambiguousSuggestion(String target, Set<String> candidates) {
        if (target == null || target.isBlank() || candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }

        String targetLower = target.toLowerCase(Locale.ROOT);
        int bestDist = Integer.MAX_VALUE;
        List<String> bestMatches = new ArrayList<>();

        for (String candidate : candidates) {
            String candidateLower = candidate.toLowerCase(Locale.ROOT);
            int maxLen = Math.max(targetLower.length(), candidateLower.length());
            int maxAllowed = maxLen <= 2 ? 0 : (maxLen <= 5 ? 1 : 2);
            int dist = optimalStringAlignmentDistance(targetLower, candidateLower);

            if (dist <= maxAllowed && dist * 2 <= maxLen) {
                if (dist < bestDist) {
                    bestDist = dist;
                    bestMatches.clear();
                    bestMatches.add(candidate);
                } else if (dist == bestDist) {
                    bestMatches.add(candidate);
                }
            }
        }

        return bestMatches.size() == 1 ? Optional.of(bestMatches.get(0)) : Optional.empty();
    }

    private static int optimalStringAlignmentDistance(String a, String b) {
        int m = a.length();
        int n = b.length();
        int[][] dp = new int[m + 1][n + 1];

        for (int i = 0; i <= m; i++) {
            dp[i][0] = i;
        }
        for (int j = 0; j <= n; j++) {
            dp[0][j] = j;
        }

        for (int i = 1; i <= m; i++) {
            for (int j = 1; j <= n; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                int val = Math.min(
                        Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1),
                        dp[i - 1][j - 1] + cost
                );
                if (i > 1 && j > 1
                        && a.charAt(i - 1) == b.charAt(j - 2)
                        && a.charAt(i - 2) == b.charAt(j - 1)) {
                    val = Math.min(val, dp[i - 2][j - 2] + 1);
                }
                dp[i][j] = val;
            }
        }
        return dp[m][n];
    }
}
