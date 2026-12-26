package com.shravan.astra.cli.shell;

public class ShellPrompt {
    public static String getPrompt(ShellContext context) {
        if (context.getCurrentRepository() == null || context.getCurrentRepository().isEmpty()) {
            return "astra >";
        } else {
            return "astra(" + context.getCurrentRepository() + ") >";
        }
    }
}
