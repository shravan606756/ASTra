package com.shravan.jcode_intelligence.cli.shell;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Parses raw user input into a {@link ParsedCommand}.
 *
 * <p>Sits between {@link InteractiveShell} (which reads raw strings)
 * and {@link CommandDispatcher} (which only accepts parsed commands).
 */
public class CommandParser {

    /**
     * Parse a raw input line into a command name and argument list.
     * Supports single- and double-quoted tokens (including quoted option values such as
     * {@code --path "/my repo"} and {@code --path="/my repo"}) while preserving
     * unquoted whitespace-delimited tokens.
     *
     * @param rawInput the trimmed, non-empty input from the user
     * @return a {@link ParsedCommand} with lowercased command name and args
     */
    public ParsedCommand parse(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return new ParsedCommand("", List.of());
        }

        List<String> tokens = tokenize(rawInput);
        if (tokens.isEmpty()) {
            return new ParsedCommand("", List.of());
        }

        String command = tokens.get(0).toLowerCase(Locale.ROOT);
        List<String> args = tokens.size() > 1
                ? Collections.unmodifiableList(new ArrayList<>(tokens.subList(1, tokens.size())))
                : List.of();

        return new ParsedCommand(command, args);
    }

    private static List<String> tokenize(String rawInput) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inToken = false;
        char activeQuote = 0;

        for (int i = 0; i < rawInput.length(); i++) {
            char c = rawInput.charAt(i);
            if (activeQuote != 0) {
                if (c == activeQuote) {
                    activeQuote = 0;
                } else {
                    current.append(c);
                }
            } else if (Character.isWhitespace(c)) {
                if (inToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    inToken = false;
                }
            } else if ((c == '"' || c == '\'')
                    && (!inToken || current.toString().matches("--[\\w-]+="))) {
                activeQuote = c;
                inToken = true;
            } else {
                current.append(c);
                inToken = true;
            }
        }

        if (inToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }
}
