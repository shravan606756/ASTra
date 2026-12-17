package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Sets the active repository for subsequent commands after verifying it exists and has a usable index in the backend.
 *
 * <p>Usage: {@code use <repositoryId>}
 */
public class UseCommand implements Command {

    static final int MAX_SUGGESTION_INPUT_LENGTH = 128;
    static final int MAX_SUGGESTION_CANDIDATE_COUNT = 1_000;
    static final int MAX_SUGGESTION_CANDIDATE_LENGTH = 128;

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

        List<?> rawRepositories;
        try {
            rawRepositories = apiClient.listRepositories();
        } catch (ApiException e) {
            consoleUI.printError("Could not verify repository '" + repoId + "': " + e.getMessage());
            return CommandResult.SUCCESS;
        } catch (RuntimeException e) {
            consoleUI.printError("Could not verify repository '" + repoId + "': " + e.getMessage());
            return CommandResult.SUCCESS;
        }

        Set<String> availableRepos = parseValidatedRepositoryList(rawRepositories);
        if (availableRepos == null) {
            consoleUI.printError("Could not verify repository '" + repoId + "': backend returned an invalid response.");
            return CommandResult.SUCCESS;
        }

        if (availableRepos.contains(repoId)) {
            boolean usable;
            try {
                usable = apiClient.hasUsableIndex(repoId);
            } catch (ApiException e) {
                consoleUI.printError("Could not verify repository '" + repoId + "': " + e.getMessage());
                return CommandResult.SUCCESS;
            } catch (RuntimeException e) {
                consoleUI.printError("Could not verify repository '" + repoId + "': " + e.getMessage());
                return CommandResult.SUCCESS;
            }

            if (usable) {
                context.setCurrentRepository(repoId);
                consoleUI.printSuccess("Switched to repository: " + repoId);
                printEnrichmentNoticeBestEffort(repoId);
            } else {
                consoleUI.printWarning("Repository '" + repoId + "' does not have a usable index (indexing may have failed or be incomplete). "
                        + "Run 'stats " + repoId + "' or 'repos' for details.");
            }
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

    static Set<String> parseValidatedRepositoryList(List<?> rawRepositories) {
        if (rawRepositories == null) {
            return null;
        }
        Set<String> availableRepos = new LinkedHashSet<>();
        for (Object element : rawRepositories) {
            if (!(element instanceof String candidate)) {
                return null;
            }
            if (!candidate.isBlank()) {
                availableRepos.add(candidate.trim());
            }
        }
        return availableRepos;
    }

    private void printEnrichmentNoticeBestEffort(String repoId) {
        try {
            RepositoryStatsDTO stats = apiClient.getRepositoryStats(repoId);
            if (stats == null || stats.getEnrichmentStatus() == null || stats.getEnrichmentStatus().isBlank()) {
                return;
            }
            String status = stats.getEnrichmentStatus().trim().toUpperCase(Locale.ROOT);
            if ("PROVENANCE_MISSING".equals(status)) {
                consoleUI.printWarning("Note: Stage 1 source provenance is missing (re-index '" + repoId
                        + "' to restore provenance before running 'enrich').");
            } else if ("ABSENT".equals(status) || "FAILED".equals(status)
                    || "BUILDING".equals(status) || "DEGRADED".equals(status)) {
                consoleUI.printInfo("Note: Stage 2 structural enrichment is " + status
                        + " (semantic/BM25/hybrid Q&A ready; run 'enrich " + repoId
                        + "' to enable 'calls' and Graph RAG).");
            }
        } catch (Exception ignored) {
            // Best-effort check: older servers or minimal test stubs should not fail 'use'
        }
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
     * returning empty when input/list bounds are exceeded, when no candidate is close enough,
     * or when multiple candidates tie.
     */
    static Optional<String> findUnambiguousSuggestion(String target, Set<String> candidates) {
        if (target == null || target.isBlank() || candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        if (target.length() > MAX_SUGGESTION_INPUT_LENGTH || candidates.size() > MAX_SUGGESTION_CANDIDATE_COUNT) {
            return Optional.empty();
        }

        String targetLower = target.toLowerCase(Locale.ROOT);
        int targetLen = targetLower.length();
        int bestDist = Integer.MAX_VALUE;
        List<String> bestMatches = new ArrayList<>();

        for (String candidate : candidates) {
            if (candidate == null || candidate.length() > MAX_SUGGESTION_CANDIDATE_LENGTH) {
                continue;
            }
            String candidateLower = candidate.toLowerCase(Locale.ROOT);
            int candLen = candidateLower.length();
            int maxLen = Math.max(targetLen, candLen);
            int maxAllowed = maxLen <= 2 ? 0 : (maxLen <= 5 ? 1 : 2);
            int effectiveCap = Math.min(maxAllowed, maxLen / 2);

            if (Math.abs(targetLen - candLen) > effectiveCap) {
                continue;
            }

            int dist = boundedOptimalStringAlignmentDistance(targetLower, candidateLower, effectiveCap);
            if (dist <= effectiveCap) {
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

    private static int boundedOptimalStringAlignmentDistance(String a, String b, int maxDistance) {
        int m = a.length();
        int n = b.length();
        if (Math.abs(m - n) > maxDistance) {
            return maxDistance + 1;
        }
        if (m == 0) {
            return n;
        }
        if (n == 0) {
            return m;
        }

        int[] prevPrev = new int[n + 1];
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];

        for (int j = 0; j <= n; j++) {
            prev[j] = j;
        }

        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            int rowMin = curr[0];
            char ai = a.charAt(i - 1);

            for (int j = 1; j <= n; j++) {
                char bj = b.charAt(j - 1);
                int cost = (ai == bj) ? 0 : 1;
                int val = Math.min(
                        Math.min(prev[j] + 1, curr[j - 1] + 1),
                        prev[j - 1] + cost
                );
                if (i > 1 && j > 1
                        && ai == b.charAt(j - 2)
                        && a.charAt(i - 2) == bj) {
                    val = Math.min(val, prevPrev[j - 2] + 1);
                }
                curr[j] = val;
                if (val < rowMin) {
                    rowMin = val;
                }
            }

            if (rowMin > maxDistance) {
                return maxDistance + 1;
            }

            int[] tmp = prevPrev;
            prevPrev = prev;
            prev = curr;
            curr = tmp;
        }

        return prev[n];
    }
}
