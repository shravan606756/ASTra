package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.dto.request.ChatRequest;
import com.shravan.jcode_intelligence.dto.response.ChatResponse;
import com.shravan.jcode_intelligence.model.calls.CallTarget;
import com.shravan.jcode_intelligence.service.calls.CallTargetParser;

import java.util.List;

public class CallsCommand implements Command {
    private final ApiClient apiClient;
    private final ShellContext context;
    private final ConsoleUI consoleUI;

    public CallsCommand(ApiClient apiClient, ShellContext context, ConsoleUI consoleUI) {
        this.apiClient = apiClient;
        this.context = context;
        this.consoleUI = consoleUI;
    }

    @Override
    public String name() {
        return "calls";
    }

    @Override
    public String description() {
        return "Find indexed callers and usages of a method, constructor, or type";
    }

    @Override
    public CommandResult execute(List<String> args) {
        if (context.getCurrentRepository() == null) {
            consoleUI.printError("No active repository selected. Use: use <repository>");
            return CommandResult.SUCCESS;
        }
        if (args == null || args.isEmpty()) {
            consoleUI.printError("Usage: calls <target>  (e.g. execute, execute(BackupJob, ProcessHolder), BackupStrategy.execute, BackupStrategy::execute, ThreadPoolTaskExecutor)");
            return CommandResult.SUCCESS;
        }

        String rawTarget = String.join(" ", args).trim();
        CallTarget parsed;
        try {
            parsed = CallTargetParser.parse(rawTarget);
        } catch (IllegalArgumentException e) {
            consoleUI.printError(e.getMessage());
            return CommandResult.SUCCESS;
        }

        ChatRequest request = ChatRequest.forCalls(parsed.rawInput(), context.getCurrentRepository());
        consoleUI.startProgressAnimation(
                com.shravan.jcode_intelligence.cli.ui.BunnyState.SEARCHING,
                new String[]{"Querying indexed call sites for " + parsed.displayTarget() + "..."}
        );

        try {
            ChatResponse response = apiClient.ask(request);
            consoleUI.printChatResponse(response);
        } catch (ApiException e) {
            consoleUI.printError("Failed to look up callers. Reason: " + e.getMessage());
        } finally {
            consoleUI.stopProgressAnimation();
        }
        return CommandResult.SUCCESS;
    }
}
