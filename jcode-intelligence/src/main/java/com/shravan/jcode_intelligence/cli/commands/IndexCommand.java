package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.ui.BunnyDialogue;
import com.shravan.jcode_intelligence.cli.ui.BunnyState;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.cli.ui.TableRenderer;
import com.shravan.jcode_intelligence.dto.request.IndexRequest;
import com.shravan.jcode_intelligence.dto.response.IndexResponse;

import java.util.List;
import java.util.Locale;

/**
 * Commands the backend to index a local or remote Git repository.
 */
public class IndexCommand implements Command {

    private static final String USAGE =
            "Usage: index <path_or_url> [repositoryId] [--with-graph] [--branch <branch>]";

    private final ApiClient apiClient;
    private final ConsoleUI consoleUI;

    public IndexCommand(ApiClient apiClient, ConsoleUI consoleUI) {
        this.apiClient = apiClient;
        this.consoleUI = consoleUI;
    }

    @Override
    public String name() {
        return "index";
    }

    @Override
    public String description() {
        return "Index a repository (local path or git url; optional --with-graph, --branch)";
    }

    @Override
    public CommandResult execute(List<String> args) {
        if (args == null || args.isEmpty()) {
            consoleUI.printError(USAGE);
            return CommandResult.SUCCESS;
        }

        String target = null;
        String repositoryId = null;
        String branch = null;
        boolean includeGraph = false;

        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg == null || arg.isBlank()) {
                continue;
            }
            if ("--with-graph".equalsIgnoreCase(arg) || "--graph".equalsIgnoreCase(arg)) {
                includeGraph = true;
            } else if ("--branch".equalsIgnoreCase(arg) || "-b".equalsIgnoreCase(arg)) {
                if (i + 1 >= args.size() || args.get(i + 1) == null || args.get(i + 1).isBlank()
                        || args.get(i + 1).startsWith("-")) {
                    consoleUI.printError("Missing value for " + arg + ". " + USAGE);
                    return CommandResult.SUCCESS;
                }
                branch = args.get(++i).trim();
            } else if (arg.toLowerCase(Locale.ROOT).startsWith("--branch=")) {
                String val = arg.substring("--branch=".length()).trim();
                if (val.isEmpty()) {
                    consoleUI.printError("Missing value for --branch=. " + USAGE);
                    return CommandResult.SUCCESS;
                }
                branch = val;
            } else if (arg.startsWith("-")) {
                consoleUI.printError("Unknown option '" + arg + "'. " + USAGE);
                return CommandResult.SUCCESS;
            } else if (target == null) {
                target = arg.trim();
            } else if (repositoryId == null) {
                repositoryId = arg.trim();
            } else {
                consoleUI.printError("Unexpected argument '" + arg + "'. " + USAGE);
                return CommandResult.SUCCESS;
            }
        }

        if (target == null || target.isBlank()) {
            consoleUI.printError(USAGE);
            return CommandResult.SUCCESS;
        }

        IndexRequest request = new IndexRequest();
        if (target.startsWith("http://") || target.startsWith("https://") || target.startsWith("git@")) {
            request.setGitUrl(target);
        } else {
            request.setProjectPath(target);
        }
        request.setRepositoryId(repositoryId);
        if (branch != null) {
            request.setBranch(branch);
        }
        request.setIncludeGraph(includeGraph);

        consoleUI.startProgressAnimation(BunnyState.DIGGING, BunnyDialogue.getIndexingAnimation());

        try {
            IndexResponse response = apiClient.index(request);
            consoleUI.stopProgressAnimation();

            if (response != null && "SUCCESS".equalsIgnoreCase(response.getStatus())) {
                String rawEnrich = response.getEnrichmentStatus();
                String enrichStatus = (rawEnrich != null && !rawEnrich.isBlank())
                        ? rawEnrich.trim().toUpperCase(Locale.ROOT)
                        : null;
                String displayEnrich = (enrichStatus != null) ? enrichStatus : "ABSENT (Stage 1)";
                String effectiveRepo = (response.getRepositoryId() != null && !response.getRepositoryId().isBlank())
                        ? response.getRepositoryId()
                        : (repositoryId != null ? repositoryId : "<repositoryId>");

                consoleUI.showSignBunny("Repository mapped!", BunnyState.SUCCESS);

                TableRenderer table = new TableRenderer("Repository ID", "Indexed Chunks", "Enrichment");
                table.addRow(effectiveRepo, String.valueOf(response.getIndexedChunksCount()), displayEnrich);
                consoleUI.printTable(table);

                if (enrichStatus == null || "ABSENT".equals(enrichStatus)) {
                    consoleUI.printInfo("Stage 1 complete (semantic, BM25, and hybrid retrieval ready). "
                            + "Run 'enrich " + effectiveRepo + "' to enable 'calls' and Graph RAG.");
                } else if ("FAILED".equals(enrichStatus) || "DEGRADED".equals(enrichStatus)) {
                    String msg = (response.getEnrichmentMessage() != null && !response.getEnrichmentMessage().isBlank())
                            ? response.getEnrichmentMessage()
                            : "Stage 2 structural enrichment did not fully complete.";
                    consoleUI.printWarning("Stage 1 indexed " + response.getIndexedChunksCount()
                            + " chunks, but Stage 2 enrichment " + enrichStatus + ": " + msg
                            + " You can retry with 'enrich " + effectiveRepo + "'.");
                }
            } else {
                String reason = (response != null && response.getMessage() != null && !response.getMessage().isBlank())
                        ? response.getMessage()
                        : "Unknown backend error.";
                consoleUI.printError("Indexing failed: " + reason);
            }
        } catch (ApiException e) {
            consoleUI.stopProgressAnimation();
            String prefix = e.getStatusCode() == 409 ? "Indexing blocked: " : "Indexing failed: ";
            consoleUI.printError(prefix + e.getMessage());
        } finally {
            consoleUI.stopProgressAnimation();
        }

        return CommandResult.SUCCESS;
    }
}
