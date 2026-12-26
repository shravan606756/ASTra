package com.shravan.astra.cli.ui;

import com.shravan.astra.cli.util.Ansi;
import com.shravan.astra.cli.util.TerminalUtils;

public class ConsoleUI {
    private static final String ANSI_M = "\u001b[35m";
    private static final String ANSI_BM = "\u001b[95m";
    private static final String ANSI_G = "\u001b[37m";
    private static final String ANSI_BGM = "\u001b[45m";
    private static final String ANSI_RESET = "\u001b[0m";

    private static final String[] ASTRA_LOGO = {
            "\u001b[0;95;49m▀█\u001b[0;95;45m▀▀▀▀\u001b[0;90;49m▄\u001b[0;35;49m    \u001b[0;37;49m \u001b[0;95;49m▄\u001b[0;95;45m▀▀▀▀▀▀▀\u001b[0;90;45m▄\u001b[0;37;49m \u001b[0;95;49m█\u001b[0;95;45m▀▀▀▀▀▀▀\u001b[0;90;45m▄\u001b[0;37;49m \u001b[0;95;49m█\u001b[0;95;45m▀▀▀▀▀▀▀\u001b[0;90;49m▄\u001b[0;37;49m \u001b[0;95;49m▀█\u001b[0;95;45m▀▀▀▀\u001b[0;90;49m▄\u001b[0;35;49m    \u001b[0m",
            "\u001b[0;35;49m  \u001b[0;90;49m▀▀\u001b[0;95;45m▄  \u001b[0;90;49m█\u001b[0;35;49m   \u001b[0;37;49m \u001b[0;35;49m▀\u001b[0;90;49m▀▀▀▀▀▀▀▀\u001b[0;37;49m \u001b[0;35;49m▀\u001b[0;90;49m▀▀▀▀▀▀▀▀\u001b[0;37;49m \u001b[0;35;49m▀\u001b[0;90;49m▀▀▀▀▀▀▀▀\u001b[0;37;49m \u001b[0;35;49m  \u001b[0;90;49m▀▀\u001b[0;95;45m▄  \u001b[0;90;49m█\u001b[0;35;49m   \u001b[0m",
            "\u001b[0;35;49m \u001b[0;95;49m█\u001b[0;95;45m▀\u001b[0;90;45m▄\u001b[0;35;49m \u001b[0;95;49m█\u001b[0;95;45m  \u001b[0;90;49m█\u001b[0;35;49m  \u001b[0;37;49m \u001b[0;35;49m \u001b[0;95;49m▀\u001b[0;95;45m▀▀▀▀▀▀\u001b[0;90;49m▄\u001b[0;37;49m \u001b[0;35;49m   \u001b[0;95;49m█\u001b[0;95;45m▀\u001b[0;90;45m▄\u001b[0;35;49m   \u001b[0;37;49m \u001b[0;95;49m█\u001b[0;95;45m▀▀▀▀▀▀▀\u001b[0;90;45m▄\u001b[0;37;49m \u001b[0;35;49m \u001b[0;95;49m█\u001b[0;95;45m▀\u001b[0;90;45m▄\u001b[0;35;49m \u001b[0;95;49m█\u001b[0;95;45m  \u001b[0;90;49m█\u001b[0;35;49m  \u001b[0m",
            "\u001b[0;35;49m \u001b[0;95;49m█\u001b[0;95;45m \u001b[0;90;49m█\u001b[0;35;49m  \u001b[0;95;49m█\u001b[0;95;45m  \u001b[0;90;49m█\u001b[0;35;49m \u001b[0;37;49m \u001b[0;95;49m▄▄▄▄▄▄▄\u001b[0;35;49m█\u001b[0;90;49m█\u001b[0;37;49m \u001b[0;35;49m   \u001b[0;95;49m█\u001b[0;95;45m \u001b[0;90;49m█\u001b[0;35;49m   \u001b[0;37;49m \u001b[0;95;49m█\u001b[0;95;45m \u001b[0;90;45m█\u001b[0;90;49m▀\u001b[0;90;45m▄ ▀\u001b[0;90;49m█\u001b[0;35;49m \u001b[0;37;49m \u001b[0;35;49m \u001b[0;95;49m█\u001b[0;95;45m \u001b[0;90;49m█\u001b[0;35;49m  \u001b[0;95;49m█\u001b[0;95;45m  \u001b[0;90;49m█\u001b[0;35;49m \u001b[0m",
            "\u001b[0;35;49m \u001b[0;95;45m▀\u001b[0;90;45m▄\u001b[0;90;49m█\u001b[0;35;49m   \u001b[0;95;45m▀\u001b[0;90;45m▄▄\u001b[0;90;49m█\u001b[0;37;49m \u001b[0;95;45m▀\u001b[0;90;45m▄▄▄▄▄▄▄\u001b[0;90;49m▀\u001b[0;37;49m \u001b[0;35;49m   \u001b[0;95;49m█\u001b[0;90;45m▄\u001b[0;90;49m█\u001b[0;35;49m   \u001b[0;37;49m \u001b[0;95;45m▀\u001b[0;90;45m▄█\u001b[0;35;49m  \u001b[0;90;49m▀\u001b[0;90;45m▄▄█\u001b[0;37;49m \u001b[0;35;49m \u001b[0;95;45m▀\u001b[0;90;45m▄\u001b[0;90;49m█\u001b[0;35;49m   \u001b[0;95;45m▀\u001b[0;90;45m▄▄\u001b[0;90;49m█\u001b[0m" };

    private static final int STARTUP_BLOCK_GAP = 4;

    private final ProgressRenderer progress = new ProgressRenderer();
    private final ProgressAnimator animator = new ProgressAnimator();
    private final AnswerFormatter answerFormatter = new AnswerFormatter();

    private final Object renderLock = new Object();

    private Thread idleThread;
    private volatile boolean idleRunning;

    private static final String[] BIG_BUNNY_ASCII = { "      ___/~~=-,_", "   |~~  |       ~~=--,,_      _,,-=~)",
            "   |    |    /_         ~~=--/_    /", "   \\    |   |__~~=--,_            /",
            "    \\   |   /  ~~=-,_ ~~=-,__,,-=~", "    \\  |   /         ~=-,__,-=~", "     \\ |  /", "      \\|_/",
            "     ( / )", "    _)/_\\(_            I've seen worse. Show me.", "  /       _ \\          ",
            " /  _   /'_  \\", "/  (*\\   /*)  \\", "/  =\"\"=,=\"\"=  \\", "<    ::|::    >", " \"=--\\_^_,--=\"",
            "    |    |" };

    public void printBanner() {
        clearScreen();

        // Disable line wrap for ASCII art to gracefully clip on narrow screens rather
        // than break
        System.out.print("\u001b[?7l");

        try {
            // 1. ASTra Logo Block
            int logoMaxWidth = 0;
            for (String line : ASTRA_LOGO) {
                String clean = line.replaceAll("\u001b\\[[;\\d]*[mK]", "");
                if (clean.length() > logoMaxWidth) {
                    logoMaxWidth = clean.length();
                }
            }
            int logoPad = Math.max(0, (TerminalUtils.getTerminalWidth() - logoMaxWidth) / 2);
            String logoOffset = " ".repeat(logoPad);

            System.out.println();
            for (String logoLine : ASTRA_LOGO) {
                System.out.println(logoOffset + logoLine);
            }

            System.out.println();

            // 2. Mascot Block + Project Info Column
            int bunnyMaxWidth = 0;
            for (String line : BIG_BUNNY_ASCII) {
                if (line.length() > bunnyMaxWidth) {
                    bunnyMaxWidth = line.length();
                }
            }

            String[] projectInfo = { "Files are just the surface.", "", "ASTra sees the", "structure underneath.", "",
                    "Classes. Methods. Dependencies.", "Searchable. Understandable." };
            int infoMaxWidth = 0;
            for (String s : projectInfo) {
                if (s.length() > infoMaxWidth) {
                    infoMaxWidth = s.length();
                }
            }

            int termWidth = TerminalUtils.getTerminalWidth();
            int gap = 8;
            int combinedWidth = bunnyMaxWidth + gap + infoMaxWidth;

            if (termWidth >= combinedWidth + 4) {
                int startX = Math.max(0, (termWidth - combinedWidth) / 2);
                String padX = " ".repeat(startX);
                String gapStr = " ".repeat(gap);

                int infoStartRow = 3;

                for (int i = 0; i < BIG_BUNNY_ASCII.length; i++) {
                    String bunnyLine = BIG_BUNNY_ASCII[i];
                    String infoLine = "";
                    if (i >= infoStartRow && i < infoStartRow + projectInfo.length) {
                        infoLine = projectInfo[i - infoStartRow];
                    }

                    int missingPad = bunnyMaxWidth - bunnyLine.length();
                    System.out.print(padX + ColorPalette.MUTED + bunnyLine + " ".repeat(Math.max(0, missingPad))
                            + ColorPalette.RESET);
                    if (!infoLine.isEmpty()) {
                        System.out.print(gapStr + ColorPalette.TEXT + infoLine + ColorPalette.RESET);
                    }
                    System.out.println();
                }
            } else {
                int bunnyPad = Math.max(0, (termWidth - bunnyMaxWidth) / 2);
                String bunnyOffset = " ".repeat(bunnyPad);
                for (String bunnyLine : BIG_BUNNY_ASCII) {
                    System.out.println(bunnyOffset + ColorPalette.MUTED + bunnyLine + ColorPalette.RESET);
                }

                System.out.println();
                for (String s : projectInfo) {
                    if (s.isEmpty()) {
                        System.out.println();
                    } else {
                        System.out.println(TerminalUtils.center(ColorPalette.TEXT + s + ColorPalette.RESET, termWidth));
                    }
                }
            }
        } finally {
            // Re-enable line wrap for normal text blocks and interactive prompts
            System.out.print("\u001b[?7h");
        }

        System.out.println();
        System.out.println();

        // 3. Action Row (Help Box + GitHub)
        String[] box = { "┌───────────────────────────────┐", "│  Type 'help' to see commands  │",
                "└───────────────────────────────┘" };
        String githubText = "[ GitHub ]";
        String githubStr = Ansi.hyperlink(githubText, "https://github.com/shravan606756/ASTra");
        int actionGap = 5;
        int actionTermWidth = TerminalUtils.getTerminalWidth();
        int boxWidth = 33; // Visible
                           // width
                           // of
                           // the
                           // 3-line
                           // box
        int totalActionWidth = boxWidth + actionGap + githubText.length();

        if (actionTermWidth >= totalActionWidth + 4) {
            int startActionX = Math.max(0, (actionTermWidth - totalActionWidth) / 2);
            String actionPadX = " ".repeat(startActionX);
            String actionGapStr = " ".repeat(actionGap);

            for (int i = 0; i < box.length; i++) {
                System.out.print(actionPadX + ColorPalette.ACCENT + box[i] + ColorPalette.RESET);
                if (i == 1) {
                    System.out.print(actionGapStr + ColorPalette.TEXT + githubStr + ColorPalette.RESET);
                }
                System.out.println();
            }
        } else {
            for (String boxLine : box) {
                System.out.println(
                        TerminalUtils.center(ColorPalette.ACCENT + boxLine + ColorPalette.RESET, actionTermWidth));
            }
            System.out.println();
            System.out
                    .println(TerminalUtils.center(ColorPalette.TEXT + githubStr + ColorPalette.RESET, actionTermWidth));
        }
        System.out.println();
        System.out.println(TerminalUtils.renderSeparator(""));
        System.out.println();
    }

    public void startIdleAnimation(int linesUp) {
        // Idle animation disabled to preserve the new static layout
    }

    public void stopIdleAnimation() {
        // Idle animation disabled
    }

    public void printFarewell() {
        stopIdleAnimation();
        System.out.println();
        showSignBunny(BunnyDialogue.getDialogue(BunnyState.GOODBYE), BunnyState.GOODBYE);
        System.out.println();
    }

    public void showBunny(BunnyState state) {
        stopProgressAnimation();
        System.out.println(BunnyRenderer.renderSmall(state));
        System.out.println("  " + ColorPalette.TEXT + BunnyDialogue.getDialogue(state) + ColorPalette.RESET);
        System.out.println();
    }

    public void showSignBunny(String message, BunnyState state) {
        stopProgressAnimation();
        System.out.println(BunnyRenderer.renderBubble(state, message));
    }

    public void printInfo(String message) {
        System.out.println(ColorPalette.TEXT + message + ColorPalette.RESET);
    }

    public void startProgressAnimation(BunnyState state, String[] messages) {
        animator.start(state, messages);
    }

    public void stopProgressAnimation() {
        animator.stop();
    }

    public void printSuccess(String message) {
        stopProgressAnimation();
        if (message != null && !message.isBlank()) {
            System.out.println(BunnyRenderer.renderSmall(BunnyState.SUCCESS));
            System.out.println("  " + ColorPalette.SUCCESS + message + ColorPalette.RESET);
            System.out.println();
        } else {
            showBunny(BunnyState.SUCCESS);
        }
    }

    public void printWarning(String message) {
        System.out.println();
        System.out.println(ColorPalette.WARNING + message + ColorPalette.RESET);
        System.out.println();
    }

    public void printError(String message) {
        stopProgressAnimation();
        System.out.println(BunnyRenderer.renderSmall(BunnyState.ERROR));
        System.out.println("  " + ColorPalette.ERROR + message + ColorPalette.RESET);
        System.out.println();
    }

    public void printProgress(String message) {
        System.out.println(progress.renderSpinnerMessage(message));
    }

    public void printHeader(String title) {
        System.out.println();
        System.out.println(TerminalUtils.renderSeparator(title));
        System.out.println();
    }

    public void printSection(String sectionTitle) {
        System.out.println();
        System.out.println(progress.renderBanner(sectionTitle));
    }

    public void printPrompt(String prompt) {
        System.out.print(ColorPalette.ACCENT + prompt + ColorPalette.RESET + " ");
    }

    public void printTable(TableRenderer table) {
        System.out.print(ColorPalette.TEXT + table.render() + ColorPalette.RESET + "\n\n");
    }

    /**
     * Renders a chat response to the terminal, including question, formatted answer,
     * and consolidated file sources or granular fallback sources labeled with supplied
     * and retrieved chunk counts.
     *
     * @param response the chat response containing query, answer, and source attribution
     */
    public void printChatResponse(com.shravan.astra.dto.response.ChatResponse response) {
        stopProgressAnimation();
        if (response != null && response.getCallLookup() != null) {
            printCallsChatResponse(response);
            return;
        }
        printSection("Question");
        printInfo(response.getQuery());

        printSection("Answer");
        printInfo(answerFormatter.format(response.getAnswer()));

        if (response.getGroupedSources() != null && !response.getGroupedSources().isEmpty()) {
            java.util.List<com.shravan.astra.dto.response.GroupedSourceResponse> citedGroups = new java.util.ArrayList<>();
            java.util.List<com.shravan.astra.dto.response.GroupedSourceResponse> uncitedGroups = new java.util.ArrayList<>();
            for (com.shravan.astra.dto.response.GroupedSourceResponse group : response.getGroupedSources()) {
                if (group.getCitationIndex() != null) {
                    citedGroups.add(group);
                } else {
                    uncitedGroups.add(group);
                }
            }

            if (!citedGroups.isEmpty()) {
                citedGroups.sort(java.util.Comparator.comparingInt(
                        com.shravan.astra.dto.response.GroupedSourceResponse::getCitationIndex));
                if (response.getSuppliedChunkCount() != null && response.getRetrievedChunkCount() != null) {
                    printSection(String.format("Sources (%d cited / %d chunks supplied / %d chunks retrieved)",
                            citedGroups.size(), response.getSuppliedChunkCount(), response.getRetrievedChunkCount()));
                } else {
                    printSection(String.format("Sources (%d cited)", citedGroups.size()));
                }

                for (com.shravan.astra.dto.response.GroupedSourceResponse group : citedGroups) {
                    printInfo(String.format("  [%d] %s", group.getCitationIndex(), formatGroupedSourceEntry(group)));
                }

                if (!uncitedGroups.isEmpty()) {
                    int additionalChunks = 0;
                    for (com.shravan.astra.dto.response.GroupedSourceResponse group : uncitedGroups) {
                        additionalChunks += (group.getChunks() != null && !group.getChunks().isEmpty())
                                ? group.getChunks().size()
                                : 1;
                    }
                    printInfo(String.format("  (+%d additional context chunk%s supplied)",
                            additionalChunks, additionalChunks == 1 ? "" : "s"));
                }
            } else {
                if (response.getSuppliedChunkCount() != null && response.getRetrievedChunkCount() != null) {
                    printSection(String.format("Sources (%d chunks supplied / %d chunks retrieved)",
                            response.getSuppliedChunkCount(), response.getRetrievedChunkCount()));
                } else {
                    printSection("Sources (context supplied)");
                }

                for (com.shravan.astra.dto.response.GroupedSourceResponse group : response.getGroupedSources()) {
                    printInfo("  • " + formatGroupedSourceEntry(group));
                }
            }
        } else if (response.getSources() != null && !response.getSources().isEmpty()) {
            if (response.getSuppliedChunkCount() != null && response.getRetrievedChunkCount() != null) {
                printSection(String.format("Sources (%d chunks supplied / %d chunks retrieved)",
                        response.getSuppliedChunkCount(), response.getRetrievedChunkCount()));
            } else {
                printSection("Sources (context supplied)");
            }

            for (com.shravan.astra.dto.response.ChunkResponse source : response.getSources()) {
                printInfo("  • " + formatFlatSourceEntry(source));
            }
        }

        System.out.println();
    }

    private String formatGroupedSourceEntry(com.shravan.astra.dto.response.GroupedSourceResponse group) {
        String rawPath = group.getFilePath() != null ? group.getFilePath().trim().replace("\\", "/") : "";
        while (rawPath.startsWith("./")) {
            rawPath = rawPath.substring(2);
        }
        String className = group.getClassName() != null ? group.getClassName().trim() : "";
        String packageName = group.getPackageName() != null ? group.getPackageName().trim() : "";
        boolean isPackage = "PACKAGE".equalsIgnoreCase(group.getSourceType())
                || (rawPath.isEmpty() && className.isEmpty());

        if (isPackage) {
            return packageName.isEmpty()
                    ? "unknown package (package summary)"
                    : packageName + " (package summary)";
        }

        String label = !rawPath.isEmpty() ? rawPath : className;
        StringBuilder sb = new StringBuilder(label);
        if (group.getLineRanges() != null && !group.getLineRanges().isEmpty()) {
            sb.append(" (lines ").append(String.join(", ", group.getLineRanges())).append(")");
        }
        String symbols = formatSymbolSummary(group.getSymbols());
        if (!symbols.isEmpty()) {
            sb.append(" — ").append(symbols);
        }
        return sb.toString();
    }

    private String formatFlatSourceEntry(com.shravan.astra.dto.response.ChunkResponse source) {
        String rawPath = source.getFilePath() != null ? source.getFilePath().trim().replace("\\", "/") : "";
        while (rawPath.startsWith("./")) {
            rawPath = rawPath.substring(2);
        }
        boolean isPackage = "PACKAGE".equalsIgnoreCase(source.getType()) || rawPath.isEmpty();
        if (isPackage) {
            String pkg = source.getPackageName() != null ? source.getPackageName().trim() : "";
            if (pkg.isEmpty() && source.getElementName() != null) {
                pkg = source.getElementName().trim();
            }
            return pkg.isEmpty()
                    ? "unknown package (package summary)"
                    : pkg + " (package summary)";
        }
        StringBuilder sb = new StringBuilder(rawPath);
        if (source.getStartLine() > 0) {
            sb.append(":").append(source.getStartLine());
        }
        String elem = source.getElementName() != null ? source.getElementName().trim() : "";
        if (!elem.isEmpty()) {
            sb.append(" — ").append(elem);
        }
        return sb.toString();
    }

    private String formatSymbolSummary(java.util.List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return "";
        }
        java.util.List<String> clean = new java.util.ArrayList<>();
        for (String sym : symbols) {
            if (sym != null && !sym.isBlank() && !clean.contains(sym.trim())) {
                clean.add(sym.trim());
            }
        }
        if (clean.isEmpty()) {
            return "";
        }
        final int maxSymbols = 3;
        if (clean.size() <= maxSymbols) {
            return String.join(", ", clean);
        }
        return String.join(", ", clean.subList(0, maxSymbols)) + ", +" + (clean.size() - maxSymbols) + " more";
    }

    /**
     * Renders a chat response containing structured call-site lookup evidence, keeping
     * confirmed direct calls, interface/polymorphic dispatch candidates, method references,
     * unresolved candidates, and static Spring/DI usages clearly separated from supporting sources.
     */
    public void printCallsChatResponse(com.shravan.astra.dto.response.ChatResponse response) {
        stopProgressAnimation();
        if (response == null || response.getCallLookup() == null) {
            printError("No response received from call-site lookup.");
            return;
        }
        com.shravan.astra.dto.response.CallLookupResponse lookup = response.getCallLookup();

        printSection("Call Lookup Target");
        String targetLabel = (lookup.getNormalizedTarget() != null && !lookup.getNormalizedTarget().isBlank())
                ? lookup.getNormalizedTarget()
                : lookup.getTarget();
        String kindLabel = (lookup.getTargetKind() != null && !lookup.getTargetKind().isBlank())
                ? " [" + lookup.getTargetKind() + "]"
                : "";
        printInfo(targetLabel + kindLabel + "  (repo: " + lookup.getRepositoryId()
                + (lookup.getSchemaVersion() != null ? ", schema v" + lookup.getSchemaVersion() : "")
                + ", " + lookup.getQueryLatencyMs() + " ms)");

        String status = lookup.getStatus();
        if ("INVALID_TARGET".equals(status) || "LOOKUP_FAILED".equals(status)) {
            printError(lookup.getStatusMessage());
            return;
        }
        if ("ENRICHMENT_REQUIRED".equals(status) || "LEGACY_INDEX".equals(status)
                || "GENERATION_MISMATCH".equals(status) || "NOT_INDEXED".equals(status)) {
            printWarning(lookup.getStatusMessage());
            if ("ENRICHMENT_REQUIRED".equals(status)
                    && lookup.getRepositoryId() != null && !lookup.getRepositoryId().isBlank()) {
                printInfo("Tip: Run 'enrich " + lookup.getRepositoryId() + "' to enable call-site lookup.");
            }
            return;
        }

        if ("NO_CALLERS".equals(status) || !lookup.hasAnyEvidence()) {
            printSection("Result");
            printInfo(lookup.getStatusMessage());
        } else {
            printEvidenceSection("Confirmed Direct Calls", lookup.getConfirmedCalls());
            printEvidenceSection("Interface / Polymorphic Dispatch Candidates", lookup.getInterfaceDispatchCandidates());
            printEvidenceSection("Method References", lookup.getMethodReferences());
            printEvidenceSection("Unresolved Candidates", lookup.getUnresolvedCandidates());
            printEvidenceSection("Related Spring / DI Usages (Static Inference)", lookup.getRelatedSpringUsages());
        }

        if (response.getAnswer() != null && !response.getAnswer().isBlank()) {
            printSection("Summary");
            printInfo(answerFormatter.format(response.getAnswer()));
        }

        if (response.getSources() != null && !response.getSources().isEmpty()) {
            printSection("Supporting Sources (" + response.getSources().size() + ")");
            for (com.shravan.astra.dto.response.ChunkResponse src : response.getSources()) {
                String path = src.getFilePath() != null ? src.getFilePath().replace("\\", "/") : "<unknown>";
                String owner = (src.getClassName() != null && !src.getClassName().isBlank())
                        ? src.getClassName() + "." + (src.getElementName() != null ? src.getElementName() : "")
                        : src.getElementName();
                printInfo("  • " + path + ":" + src.getStartLine() + "-" + src.getEndLine()
                        + (owner != null && !owner.isBlank() ? " (" + owner + ")" : ""));
            }
        }

        if (lookup.getAnalysisLimits() != null && !lookup.getAnalysisLimits().isEmpty()) {
            printSection("Analysis Notes");
            for (String note : lookup.getAnalysisLimits()) {
                printInfo("  - " + note);
            }
        }

        System.out.println();
    }

    private void printEvidenceSection(
            String title,
            java.util.List<com.shravan.astra.dto.response.CallEvidenceItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        printSection(title + " (" + items.size() + ")");
        for (com.shravan.astra.dto.response.CallEvidenceItem item : items) {
            StringBuilder line = new StringBuilder("  • ");
            String path = item.getFilePath() != null ? item.getFilePath().replace("\\", "/") : "<unknown>";
            line.append(path).append(":").append(item.getLine());
            if (item.getCallerClass() != null && !item.getCallerClass().isBlank()) {
                line.append(" — ").append(item.getCallerClass());
                if (item.getCallerMethod() != null && !item.getCallerMethod().isBlank()) {
                    line.append(".").append(item.getCallerMethod());
                }
            }
            if (item.isInLambda()) {
                line.append(" [lambda]");
            }
            if (item.isRecursive()) {
                line.append(" [recursive]");
            }
            if (item.getKind() != null) {
                line.append(" [").append(item.getKind()).append("]");
            }
            printInfo(line.toString());
            if (item.getSnippet() != null && !item.getSnippet().isBlank()) {
                printInfo("      call: " + item.getSnippet());
            }
            if (item.getNote() != null && !item.getNote().isBlank()) {
                printInfo("      note: " + item.getNote());
            }
        }
    }

    public void clearScreen() {
        System.out.print("\033[H\033[2J");
        System.out.flush();
    }

    public void printStats(String repositoryId, com.shravan.astra.dto.response.RepositoryStatsDTO stats) {
        printHeader("Repository Statistics");

        TableRenderer structureTable = new TableRenderer("Code Structure", "Value");
        structureTable.addRow("Repository", repositoryId);
        structureTable.addRow("Packages", String.valueOf(stats.getPackages()));
        structureTable.addRow("Classes", String.valueOf(stats.getClasses()));
        structureTable.addRow("Interfaces", String.valueOf(stats.getInterfaces()));
        structureTable.addRow("Enums", String.valueOf(stats.getEnums()));
        structureTable.addRow("Records", String.valueOf(stats.getRecords()));
        printTable(structureTable);

        TableRenderer membersTable = new TableRenderer("Members", "Value");
        membersTable.addRow("Fields", String.valueOf(stats.getFields()));
        membersTable.addRow("Constructors", String.valueOf(stats.getConstructors()));
        membersTable.addRow("Methods", String.valueOf(stats.getMethods()));
        membersTable.addRow("Fragments", String.valueOf(stats.getFragments()));
        printTable(membersTable);

        String indexStatus = (stats.getStatus() != null && !stats.getStatus().isBlank())
                ? stats.getStatus()
                : "UNKNOWN";
        String enrichmentStatus = (stats.getEnrichmentStatus() != null && !stats.getEnrichmentStatus().isBlank())
                ? stats.getEnrichmentStatus()
                : "ABSENT";

        TableRenderer summaryTable = new TableRenderer("Summary", "Value");
        summaryTable.addRow("Total Chunks", String.valueOf(stats.getTotalChunks()));
        summaryTable.addRow("Largest Class", stats.getLargestClass() != null ? stats.getLargestClass() : "N/A");
        summaryTable.addRow("Largest Method", stats.getLargestMethod() != null ? stats.getLargestMethod() : "N/A");
        summaryTable.addRow("Indexing Time", String.format("%.1f s", stats.getIndexingTimeMs() / 1000.0));
        summaryTable.addRow("Index Status", indexStatus);
        summaryTable.addRow("Stage 2 Enrichment", enrichmentStatus);
        printTable(summaryTable);

        if ("PROVENANCE_MISSING".equalsIgnoreCase(enrichmentStatus)) {
            printWarning("Stage 1 source provenance is missing; re-index '" + repositoryId + "' before running 'enrich'.");
        } else if ("ABSENT".equalsIgnoreCase(enrichmentStatus) || "FAILED".equalsIgnoreCase(enrichmentStatus)) {
            printInfo("Tip: Run 'enrich " + repositoryId + "' to build call-site and code-graph indexes.");
        }
    }

    private int getStartupBlockHeight() {
        return ASTRA_LOGO.length;
    }

    private int getBunnyWidth(String[] bunnyFrame) {
        int max = 0;
        for (String line : bunnyFrame) {
            if (line.length() > max) {
                max = line.length();
            }
        }
        return max;
    }

    private int getLogoWidth() {
        int max = 0;
        for (String line : ASTRA_LOGO) {
            String clean = line.replaceAll("\u001b\\[[;\\d]*[mK]", "");
            if (clean.length() > max) {
                max = clean.length();
            }
        }
        return max;
    }

    private String padRight(String text, int width) {
        if (text.length() >= width) {
            return text;
        }
        return text + " ".repeat(width - text.length());
    }

    private void renderStartupBlock(String[] bunnyFrame) {
        int logoHeight = ASTRA_LOGO.length;
        int bunnyHeight = bunnyFrame.length;
        int bunnyTop = (logoHeight - bunnyHeight) / 2;
        int bunnyWidth = getBunnyWidth(bunnyFrame);
        int logoWidth = getLogoWidth();

        int blockWidth = bunnyWidth + STARTUP_BLOCK_GAP + logoWidth;
        int leftPad = Math.max(0, (TerminalUtils.getTerminalWidth() - blockWidth) / 2);
        String pad = " ".repeat(leftPad);

        synchronized (renderLock) {
            for (int row = 0; row < logoHeight; row++) {
                int bunnyIndex = row - bunnyTop;
                String bunnyLine = (bunnyIndex >= 0 && bunnyIndex < bunnyHeight) ? bunnyFrame[bunnyIndex] : "";
                String logoLine = ASTRA_LOGO[row];
                String line = pad + ColorPalette.MUTED + padRight(bunnyLine, bunnyWidth) + ColorPalette.RESET
                        + " ".repeat(STARTUP_BLOCK_GAP) + ColorPalette.ACCENT + logoLine + ColorPalette.RESET;

                System.out.print("\033[2K\r");
                System.out.println(line);
            }
            System.out.flush();
        }
    }
}
