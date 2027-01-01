package com.shravan.astra.cli.commands;

import com.shravan.astra.cli.client.ApiClient;
import com.shravan.astra.cli.client.ApiException;
import com.shravan.astra.cli.shell.CommandDispatcher;
import com.shravan.astra.cli.shell.CommandResult;
import com.shravan.astra.cli.shell.ShellContext;
import com.shravan.astra.cli.ui.ConsoleUI;
import com.shravan.astra.dto.request.BenchmarkRequest;
import com.shravan.astra.dto.request.EnrichRequest;
import com.shravan.astra.dto.response.BenchmarkGenerationSummaryDTO;
import com.shravan.astra.dto.response.BenchmarkResponse;
import com.shravan.astra.dto.response.BenchmarkSummaryDTO;
import com.shravan.astra.dto.response.CitationValidationDTO;
import com.shravan.astra.dto.response.CutoffMetricsDTO;
import com.shravan.astra.dto.response.EnrichResponse;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.RetrievedChunkDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO;
import com.shravan.astra.dto.response.QueryGenerationResultDTO;
import com.shravan.astra.dto.response.RepositoryStatsDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.shravan.astra.controller.BenchmarkController.AblationComparison;
import com.shravan.astra.controller.BenchmarkController.ArmComparison;
import com.shravan.astra.dto.request.AblationRequest;
import com.shravan.astra.service.evaluation.ablation.AblationExperimentService.Export;
import java.nio.file.Path;
import java.nio.file.Files;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BenchmarkCommandTest {

    private ShellContext context;
    private ConsoleUI consoleUI;

    @BeforeEach
    void setUp() {
        context = new ShellContext();
        consoleUI = new ConsoleUI();
    }

    private String outputOf(BenchmarkCommand cmd, String... args) {
        var bytes = new ByteArrayOutputStream();
        var original = System.out;
        try {
            System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(args)));
        } finally {
            System.setOut(original);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("benchmark --ablation interactive default flow uses temp dir, runs verify then analyze, cleans up, and returns SUCCESS")
    void interactiveAblationDefaultStatelessFlowCreatesAndCleansTempDir(@TempDir Path root) throws Exception {
        Path exportSource = Files.createDirectory(root.resolve("server-export"));
        Files.writeString(exportSource.resolve("experiment-manifest.json"), "{\"comparisons\":[]}", StandardCharsets.UTF_8);
        Files.writeString(exportSource.resolve("queries-0.json"), "{}", StandardCharsets.UTF_8);
        Path scriptsDir = Files.createDirectories(root.resolve("eval"));
        Files.createFile(scriptsDir.resolve("verify_manifests.py"));
        Files.createFile(scriptsDir.resolve("analyze_ablation.py"));
        Files.createFile(scriptsDir.resolve("power_analysis.py"));

        AtomicReference<AblationRequest> capturedReq = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("jp-local");
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setEnrichmentStatus("READY");
                dto.setSourceLocation("https://github.com/javaparser/javaparser.git");
                dto.setSourceType("GIT");
                dto.setCommitSha("622b7aa123");
                dto.setGraphNodeCount(12000L);
                dto.setGraphEdgeCount(45000L);
                return dto;
            }

            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                capturedReq.set(request);
                return new AblationComparison(new Export(exportSource.toString(), 1, 2), List.of(
                        new ArmComparison("A6", .4375, .6, .23, .8, 12L, 51L),
                        new ArmComparison("A9", .8125, .7, .3, .9, 13L, 77L)));
            }
        };

        List<List<String>> executedCommands = new ArrayList<>();
        List<Path> observedRunDirs = new ArrayList<>();
        List<Boolean> manifestPresentDuringExec = new ArrayList<>();
        String stdin = String.join("\n",
                "1",  // [1] JavaParser
                "",   // Preset [1] graph-impact
                "",   // Top-K 50
                "",   // Verify & analyze Y
                "",   // Power N
                ""    // Save artifacts N
        ) + "\n";

        var bytes = new ByteArrayOutputStream();
        var origOut = System.out;
        CommandResult result;
        try {
            System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = new BenchmarkCommand(
                    client, context, consoleUI,
                    new Scanner(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8))),
                    command -> {
                        executedCommands.add(command);
                        Path runDir = Path.of(command.get(3));
                        observedRunDirs.add(runDir);
                        manifestPresentDuringExec.add(Files.isRegularFile(runDir.resolve("experiment-manifest.json")));
                        return 0;
                    });
            result = cmd.execute(List.of("--ablation", "--scripts-dir", scriptsDir.toString()));
        } finally {
            System.setOut(origOut);
        }

        assertEquals(CommandResult.SUCCESS, result);
        assertNotNull(capturedReq.get());
        assertEquals("jp-local", capturedReq.get().repositoryId());
        assertEquals("javaparser-graph-rag", capturedReq.get().suiteName());
        assertEquals("A6,A9", capturedReq.get().arms());
        assertEquals("STRUCTURED", capturedReq.get().scoring());
        assertEquals(50, capturedReq.get().topK());
        assertEquals(com.shravan.astra.dto.response.AblationReport.WarmColdState.WARM,
                capturedReq.get().cacheMode());
        assertEquals(1, capturedReq.get().cycles());

        assertEquals(2, executedCommands.size());
        assertTrue(executedCommands.get(0).get(2).endsWith("verify_manifests.py"));
        assertTrue(executedCommands.get(1).get(2).endsWith("analyze_ablation.py"));
        assertEquals(List.of(true, true), manifestPresentDuringExec);

        Path tempRunDir = observedRunDirs.get(0);
        assertTrue(tempRunDir.getFileName().toString().startsWith("astra-ablation-"));
        assertFalse(Files.exists(tempRunDir), "Stateless temp directory must be deleted after completion");

        String out = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("Running: repo=jp-local | suite=javaparser-graph-rag.json | preset=graph-impact | topK=50 | verify=ON | analyze=ON"), out);
        assertTrue(out.contains("Reproducible command: benchmark --ablation --repo jp-local --suite javaparser-graph-rag --preset graph-impact --top-k 50 --verify --analyze"), out);
        assertTrue(out.contains("0.8125"));
    }

    @Test
    @DisplayName("Stateless verify failure skips analysis, cleans temp dir, and returns ERROR; API and interrupt errors also return ERROR")
    void statelessVerificationFailureSkipsAnalysisDeletesTempDirAndReturnsError(@TempDir Path root) throws Exception {
        Path exportSource = Files.createDirectory(root.resolve("server-export-fail"));
        Files.writeString(exportSource.resolve("experiment-manifest.json"), "{}", StandardCharsets.UTF_8);
        Path scriptsDir = Files.createDirectories(root.resolve("eval"));
        Files.createFile(scriptsDir.resolve("verify_manifests.py"));
        Files.createFile(scriptsDir.resolve("analyze_ablation.py"));

        ApiClient okClient = new ApiClient("http://localhost:8080") {
            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                return new AblationComparison(new Export(exportSource.toString(), 1, 1), List.of(
                        new ArmComparison("A6", .4, .5, .2, .7, 10L, 20L)));
            }
        };

        List<List<String>> cmds = new ArrayList<>();
        List<Path> tempDirs = new ArrayList<>();
        BenchmarkCommand verifyFailCmd = new BenchmarkCommand(okClient, context, consoleUI, new Scanner(""), cmd -> {
            cmds.add(cmd);
            tempDirs.add(Path.of(cmd.get(3)));
            return 2;
        });

        CommandResult verifyFailResult = verifyFailCmd.execute(List.of(
                "--ablation", "--repo", "jp-local", "--preset", "graph-impact",
                "--scripts-dir", scriptsDir.toString()));
        assertEquals(CommandResult.ERROR, verifyFailResult);
        assertEquals(1, cmds.size(), "Verification failure must skip analyze_ablation.py");
        assertTrue(cmds.get(0).get(2).endsWith("verify_manifests.py"));
        assertFalse(Files.exists(tempDirs.get(0)), "Temp directory must be deleted even on verification failure");

        // API error propagates CommandResult.ERROR
        ApiClient apiErrorClient = new ApiClient("http://localhost:8080") {
            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                throw new ApiException("Server unreachable", 503);
            }
        };
        BenchmarkCommand apiErrCmd = new BenchmarkCommand(apiErrorClient, context, consoleUI, new Scanner(""));
        assertEquals(CommandResult.ERROR, apiErrCmd.execute(List.of(
                "--ablation", "--repo", "jp-local", "--preset", "graph-impact", "--no-verify", "--no-analyze")));

        // InterruptedException cleans up temp dir, re-interrupts thread, and returns CommandResult.ERROR
        List<Path> interruptedDirs = new ArrayList<>();
        BenchmarkCommand interruptedCmd = new BenchmarkCommand(okClient, context, consoleUI, new Scanner(""), cmd -> {
            interruptedDirs.add(Path.of(cmd.get(3)));
            throw new InterruptedException("cancelled");
        });
        try {
            CommandResult intRes = interruptedCmd.execute(List.of(
                    "--ablation", "--repo", "jp-local", "--preset", "graph-impact",
                    "--scripts-dir", scriptsDir.toString()));
            assertEquals(CommandResult.ERROR, intRes);
            assertTrue(Thread.currentThread().isInterrupted(), "Interrupted status must be restored");
            assertFalse(Files.exists(interruptedDirs.get(0)), "Temp directory must be deleted on interruption");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("Artifact persistence with --output-dir retains manifests/CSVs and runs power analysis when enabled")
    void artifactPersistenceRetainsExportedFiles(@TempDir Path root) throws Exception {
        Path exportSource = Files.createDirectory(root.resolve("server-export-save"));
        Files.writeString(exportSource.resolve("experiment-manifest.json"), "{\"comparisons\":[]}", StandardCharsets.UTF_8);
        Files.writeString(exportSource.resolve("queries-0.json"), "{}", StandardCharsets.UTF_8);
        Path scriptsDir = Files.createDirectories(root.resolve("eval"));
        Files.createFile(scriptsDir.resolve("verify_manifests.py"));
        Files.createFile(scriptsDir.resolve("analyze_ablation.py"));
        Files.createFile(scriptsDir.resolve("power_analysis.py"));
        Path saveDir = root.resolve("saved-ablation");

        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                return new AblationComparison(new Export(exportSource.toString(), 1, 2), List.of(
                        new ArmComparison("A6", .45, .6, .3, .8, 11L, 25L),
                        new ArmComparison("A9", .75, .8, .5, .9, 14L, 32L)));
            }
        };

        List<List<String>> cmds = new ArrayList<>();
        BenchmarkCommand cmd = new BenchmarkCommand(client, context, consoleUI, new Scanner(""), command -> {
            cmds.add(command);
            return 0;
        });

        CommandResult res = cmd.execute(List.of(
                "--ablation", "--repo", "jp-local", "--preset", "graph-impact",
                "--power", "--output-dir", saveDir.toString(), "--scripts-dir", scriptsDir.toString()));
        assertEquals(CommandResult.SUCCESS, res);
        assertEquals(3, cmds.size());
        assertTrue(cmds.get(0).get(2).endsWith("verify_manifests.py"));
        assertTrue(cmds.get(1).get(2).endsWith("analyze_ablation.py"));
        assertTrue(cmds.get(2).get(2).endsWith("power_analysis.py"));
        assertEquals(saveDir.toAbsolutePath().normalize().toString(), cmds.get(0).get(3));

        assertTrue(Files.isRegularFile(saveDir.resolve("experiment-manifest.json")));
        assertTrue(Files.isRegularFile(saveDir.resolve("queries-0.json")));
        assertTrue(Files.isRegularFile(saveDir.resolve("ablation-summary.csv")));
    }

    @Test
    @DisplayName("Ablation presets and non-interactive CLI flags map cleanly and reject invalid/conflicting combinations")
    void ablationPresetsAndNonInteractiveFlagParity(@TempDir Path root) throws Exception {
        Path scriptsDir = Files.createDirectories(root.resolve("eval"));
        Files.createFile(scriptsDir.resolve("verify_manifests.py"));
        Files.createFile(scriptsDir.resolve("analyze_ablation.py"));

        AtomicReference<AblationRequest> captured = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                captured.set(request);
                return new AblationComparison(new Export(root.resolve("none").toString(), 1, 1), List.of());
            }
        };
        List<List<String>> executed = new ArrayList<>();
        BenchmarkCommand cmd = new BenchmarkCommand(client, context, consoleUI, new Scanner(""), c -> {
            executed.add(c);
            return 0;
        });

        // 1. ranking-mode preset -> A9 with BOTH scoring, cross-comparison analysis
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                "--ablation", "--repo", "jp-local", "--preset", "ranking-mode",
                "--scripts-dir", scriptsDir.toString())));
        assertEquals("A9", captured.get().arms());
        assertEquals("BOTH", captured.get().scoring());
        assertEquals(2, executed.size());
        assertTrue(executed.get(1).containsAll(List.of("--arms", "A9,A9", "--comparison", "0", "--comparison-b", "1")));

        // 2. full-matrix preset -> standard arms with BOTH scoring
        executed.clear();
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                "--ablation", "--repo", "jp-local", "--preset", "full-matrix",
                "--no-verify", "--no-analyze")));
        assertEquals("standard", captured.get().arms());
        assertEquals("BOTH", captured.get().scoring());
        assertTrue(executed.isEmpty());

        // 3. custom arms + cache-mode COLD + repeats + top-k
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                "--ablation", "--repo", "jp-local", "--preset", "custom",
                "--arms", "core", "--cache-mode", "COLD", "--repeats", "3", "--top-k", "25",
                "--no-verify", "--no-analyze")));
        assertEquals("A4,A5,A6,A9", captured.get().arms());
        assertEquals(com.shravan.astra.dto.response.AblationReport.WarmColdState.COLD,
                captured.get().cacheMode());
        assertEquals(3, captured.get().cycles());
        assertEquals(25, captured.get().topK());

        // 4. Conflicting/invalid flags and removed decoupled subcommands return CommandResult.ERROR
        assertEquals(CommandResult.ERROR, cmd.execute(List.of("--ablation", "--repo", "r", "--verify", "--no-verify")));
        assertEquals(CommandResult.ERROR, cmd.execute(List.of("--ablation", "--repo", "r", "--analyze", "--no-analyze")));
        assertEquals(CommandResult.ERROR, cmd.execute(List.of("--ablation", "--repo", "r", "--power", "--no-analyze")));
        assertEquals(CommandResult.ERROR, cmd.execute(List.of("--ablation", "--repo", "r", "--preset", "graph-impact", "--arms", "A6,A9")));
        assertEquals(CommandResult.ERROR, cmd.execute(List.of("--ablation", "--repo", "r", "--suite", "s1", "--dataset", "d1")));
        assertEquals(CommandResult.ERROR, cmd.execute(List.of("--ablation", "--repo", "r", "--repeats", "0")));
        assertEquals(CommandResult.ERROR, cmd.execute(List.of("--ablation", "--repo", "r", "--unknown-flag")));
        for (String legacy : List.of("ablation", "verify", "analyze", "power")) {
            assertEquals(CommandResult.ERROR, cmd.execute(List.of(legacy)));
        }
    }

    @Test
    @DisplayName("drainAndWait separates stdout and stderr concurrently and emits lifecycle telemetry logs")
    void drainAndWaitSeparatesStreamsAndEmitsTelemetry(@TempDir Path root) throws Exception {
        ch.qos.logback.classic.Logger cmdLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(BenchmarkCommand.class);
        boolean prevAdditive = cmdLogger.isAdditive();
        cmdLogger.setAdditive(false);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        cmdLogger.addAppender(appender);
        try {
            // 1. Success exit: stdout rendered cleanly to terminal, stderr forwarded at INFO without leaking to stdout
            byte[] stdoutBytes = "Verification: PASS\n".getBytes(StandardCharsets.UTF_8);
            byte[] stderrBytes = ("2026-12-26 11:46:00 INFO [verify_manifests] started\n"
                    + "2026-12-26 11:46:00 INFO [verify_manifests] completed status=PASS durationMs=12.3\n")
                    .getBytes(StandardCharsets.UTF_8);
            Process okProc = mockProcess(0, stdoutBytes, stderrBytes);

            ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
            PrintStream orig = System.out;
            int exit0;
            try {
                System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
                exit0 = BenchmarkCommand.drainAndWait(okProc, "verify_manifests.py");
            } finally {
                System.setOut(orig);
            }
            assertEquals(0, exit0);
            assertEquals("Verification: PASS\n", capturedOut.toString(StandardCharsets.UTF_8));
            assertTrue(appender.list.stream().anyMatch(ev ->
                    ev.getLevel() == ch.qos.logback.classic.Level.INFO
                            && ev.getFormattedMessage().contains("[verify_manifests.py]")
                            && ev.getFormattedMessage().contains("durationMs=12.3")));

            // 2. Non-zero exit: stderr forwarded at WARN
            appender.list.clear();
            Process failProc = mockProcess(1,
                    "Verification: FAIL\n".getBytes(StandardCharsets.UTF_8),
                    "2026-12-26 11:46:01 WARNING [verify_manifests] hash mismatch\n".getBytes(StandardCharsets.UTF_8));
            int exit1;
            PrintStream orig2 = System.out;
            try {
                System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
                exit1 = BenchmarkCommand.drainAndWait(failProc, "verify_manifests.py");
            } finally {
                System.setOut(orig2);
            }
            assertEquals(1, exit1);
            assertTrue(appender.list.stream().anyMatch(ev ->
                    ev.getLevel() == ch.qos.logback.classic.Level.WARN
                            && ev.getFormattedMessage().contains("[verify_manifests.py] 2026-12-26 11:46:01 WARNING [verify_manifests] hash mismatch")));

            // 3. Full ablation command emits [EVAL PYTHON START], [EVAL PYTHON END], and [EVAL TEMP CLEANUP]
            appender.list.clear();
            ch.qos.logback.classic.Level prevLevel = cmdLogger.getLevel();
            cmdLogger.setLevel(ch.qos.logback.classic.Level.DEBUG);
            try {
                Path scriptsDir = Files.createDirectories(root.resolve("eval"));
                Files.createFile(scriptsDir.resolve("verify_manifests.py"));
                Files.createFile(scriptsDir.resolve("analyze_ablation.py"));
                ApiClient client = new ApiClient("http://localhost:8080") {
                    @Override
                    public AblationComparison compareAblation(AblationRequest request) {
                        return new AblationComparison(new Export(root.resolve("none").toString(), 1, 1), List.of());
                    }
                };
                BenchmarkCommand cmd = new BenchmarkCommand(client, context, consoleUI, new Scanner(""), c -> 0);
                assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                        "--ablation", "--repo", "jp-local", "--preset", "graph-impact",
                        "--scripts-dir", scriptsDir.toString())));
                assertTrue(appender.list.stream().anyMatch(ev ->
                        ev.getFormattedMessage().contains("[EVAL PYTHON START] script=verify_manifests.py staging=ephemeral")));
                assertTrue(appender.list.stream().anyMatch(ev ->
                        ev.getFormattedMessage().contains("[EVAL PYTHON END] script=verify_manifests.py exitCode=0")));
                assertTrue(appender.list.stream().anyMatch(ev ->
                        ev.getLevel() == ch.qos.logback.classic.Level.DEBUG
                                && ev.getFormattedMessage().contains("[EVAL TEMP CLEANUP] removed=")));
            } finally {
                cmdLogger.setLevel(prevLevel);
            }
        } finally {
            cmdLogger.detachAppender(appender);
            cmdLogger.setAdditive(prevAdditive);
        }
    }

    @Test
    @DisplayName("Box-drawing tables keep aligned borders with ANSI colors and group dividers")
    void ablationBoxBordersAlignWithAnsiColorsAndDividers(@TempDir Path root) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream orig = System.out;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = new BenchmarkCommand(new ApiClient("http://localhost:8080"), context, consoleUI, new Scanner(""));

            // 1. Arm matrix separates LEGACY and STRUCTURED blocks with a horizontal divider
            cmd.renderAblationMatrix(List.of(
                    new ArmComparison("A6/LEGACY/policy/fixed", .40, .50, .35, .70, 12L, 22L),
                    new ArmComparison("A9/LEGACY/policy/fixed", .52, .62, .45, .78, 18L, 35L),
                    new ArmComparison("A6/STRUCTURED/policy/fixed", .44, .54, .38, .72, 13L, 24L),
                    new ArmComparison("A9/STRUCTURED/policy/fixed", .68, .75, .58, .85, 21L, 40L)));

            String matrixOut = stripAnsi(out.toString(StandardCharsets.UTF_8));
            assertAllTableBordersAligned(matrixOut);
            int legacyIdx = matrixOut.indexOf("A9/LEGACY/policy/fixed");
            int structuredIdx = matrixOut.indexOf("A6/STRUCTURED/policy/fixed");
            int dividerIdx = matrixOut.indexOf("├─", legacyIdx);
            assertTrue(legacyIdx > 0 && dividerIdx > legacyIdx && structuredIdx > dividerIdx, matrixOut);

            // 2. Paired analysis separates quality and cost metrics, renders <0.001, and keeps borders aligned with ANSI
            out.reset();
            String verifyPayload = """
                    {"status":"PASS","durationMs":1870.5,"manifests":1,"comparisons":2,"queryRows":4860,"repository":"javaparser","commit":"abc1234567890","sparseGeneration":"s1","callSiteGeneration":"c1","graphGeneration":"g1","datasetSha256":"deadbeef1234567890","verifiedArms":["A6","A9"],"errors":[]}
                    """;
            cmd.renderManifestVerification(new BenchmarkCommand.ProcessOutput(0, verifyPayload, List.of()));

            String analysisPayload = """
                    {
                      "armA":"A6","armB":"A9","seed":42,"repos":["javaparser"],"pairedQueries":10,"holmScope":"displayed","scoringMode":"STRUCTURED",
                      "metrics":[
                        {"metric":"answerReciprocalRank@10","n":10,"baseline":0.4000,"candidate":0.6000,"delta":0.2000,"wins":6,"losses":1,"ties":3,"signFlipP":0.0002,"holmP":0.0004,"ciLow":0.0500,"ciHigh":0.3500,"niVerdict":"NON_INFERIOR","lowerIsBetter":false},
                        {"metric":"answerHitRate@10","n":10,"baseline":0.5000,"candidate":0.7000,"delta":0.2000,"wins":3,"losses":0,"ties":7,"signFlipP":0.1250,"holmP":0.2500,"ciLow":0.0000,"ciHigh":0.4000,"niVerdict":"INCONCLUSIVE","lowerIsBetter":false},
                        {"metric":"ndcg@10","n":10,"baseline":0.0000,"candidate":0.1500,"delta":0.1500,"wins":2,"losses":0,"ties":8,"signFlipP":0.2500,"holmP":0.5000,"ciLow":0.0000,"ciHigh":0.3000,"niVerdict":"INFERIOR","lowerIsBetter":false},
                        {"metric":"ms.endToEnd","n":10,"baseline":20.00,"candidate":25.00,"delta":5.00,"wins":8,"losses":2,"ties":0,"signFlipP":0.0600,"holmP":0.1200,"ciLow":-1.00,"ciHigh":11.00,"niVerdict":null,"lowerIsBetter":true},
                        {"metric":"ms.graphTraversal","n":10,"baseline":0.00,"candidate":2.50,"delta":2.50,"wins":10,"losses":0,"ties":0,"signFlipP":0.0010,"holmP":0.0040,"ciLow":1.10,"ciHigh":3.90,"niVerdict":null,"lowerIsBetter":true},
                        {"metric":"fusionRerankLossCount","n":10,"baseline":0.20,"candidate":1.50,"delta":1.30,"wins":7,"losses":1,"ties":2,"signFlipP":0.0186,"holmP":0.0372,"ciLow":0.20,"ciHigh":2.40,"niVerdict":null,"lowerIsBetter":true}
                      ],
                      "resources":[
                        {"repo":"javaparser","arm":"A6","p50Ms":18.5,"p95Ms":31.2,"heapMiB":512.0,"graphCacheMiB":0.0},
                        {"repo":"javaparser","arm":"A9","p50Ms":24.0,"p95Ms":42.7,"heapMiB":640.0,"graphCacheMiB":48.5}
                      ]
                    }
                    """;
            var analysisJson = cmd.renderPairedAnalysis(new BenchmarkCommand.ProcessOutput(0, analysisPayload, List.of()));

            String powerPayload = """
                    {"metric":"answerReciprocalRank@10","seed":42,"n":10,"meanDelta":0.2000,"sampleSd":0.3000,"targetPower":0.8,"tests":[{"test":"Nominal","alpha":0.05,"normalN":36,"pairedTN":45},{"test":"Holm worst case","alpha":0.05,"normalN":36,"pairedTN":45}]}
                    """;
            var powerJson = cmd.renderPowerAnalysis(new BenchmarkCommand.ProcessOutput(0, powerPayload, List.of()));
            cmd.renderSummaryAndKeyDeltas(analysisJson, powerJson, "STRUCTURED");

            String rawColored = out.toString(StandardCharsets.UTF_8);
            assertTrue(rawColored.contains(com.shravan.astra.cli.ui.ColorPalette.SUCCESS));
            assertTrue(rawColored.contains(com.shravan.astra.cli.ui.ColorPalette.WARNING));
            assertTrue(rawColored.contains(com.shravan.astra.cli.ui.ColorPalette.ERROR));

            String plain = stripAnsi(rawColored);
            assertAllTableBordersAligned(plain);
            assertTrue(plain.contains("MANIFEST VERIFICATION"), plain);
            assertTrue(plain.contains("4,860 query rows across 2 comparisons"), plain);
            assertTrue(plain.contains("javaparser @ abc1234 | SHA-256: deadbeef1234"), plain);
            assertTrue(plain.contains("<0.001"), plain);

            int ndcgIdx = plain.indexOf("ndcg@10");
            int msEndIdx = plain.indexOf("ms.endToEnd");
            int qualityCostSep = plain.indexOf("├─", ndcgIdx);
            assertTrue(ndcgIdx > 0 && qualityCostSep > ndcgIdx && msEndIdx > qualityCostSep, plain);

            assertTrue(plain.contains("SUMMARY & KEY DELTAS"), plain);
            assertTrue(plain.contains("underpowered at n=10, need ~45 queries for 80% power"), plain);
            assertTrue(plain.contains("answerReciprocalRank@10  0.4000 -> 0.6000 (+0.2000 / +50.0%) [6W / 1L / 3T]"), plain);
            assertTrue(plain.contains("answerHitRate@10         0.5000 -> 0.7000 (+0.2000 / +20.0 pp) [3W / 0L / 7T]"), plain);
            assertTrue(plain.contains("ndcg@10                  0.0000 -> 0.1500 (+0.1500) [2W / 0L / 8T]"), plain);
            assertTrue(plain.contains("End-to-end 20.00 -> 25.00 ms (+5.00 ms) (traversal: +2.50 ms) | Graph cache 0.0 -> 48.5 MiB (+48.5 MiB)"), plain);
            assertTrue(plain.contains("Watch-outs:"), plain);
            assertTrue(plain.contains("fusionRerankLossCount +1.30 (Holm p=0.0372)"), plain);
        } finally {
            System.setOut(orig);
        }
    }

    @Test
    @DisplayName("Python stderr INFO lines stay hidden by default, surface with --verbose or non-zero exit, and non-JSON stdout falls back cleanly")
    void ablationStderrSuppressionVerboseAndFallback(@TempDir Path root) throws Exception {
        Path scriptsDir = Files.createDirectories(root.resolve("eval"));
        Files.createFile(scriptsDir.resolve("verify_manifests.py"));
        Files.createFile(scriptsDir.resolve("analyze_ablation.py"));
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                return new AblationComparison(new Export(root.resolve("none").toString(), 1, 1), List.of());
            }
        };

        BenchmarkCommand.ProcessResultExecutor mockExec = cmd -> {
            if (cmd.get(2).endsWith("verify_manifests.py")) {
                assertTrue(cmd.contains("--format") && cmd.contains("json"));
                return new BenchmarkCommand.ProcessOutput(0, "plain-fallback-stdout\n", List.of("2026-12-26 INFO [verify] hidden-by-default"));
            }
            return new BenchmarkCommand.ProcessOutput(0, "{\"armA\":\"A6\",\"armB\":\"A9\",\"pairedQueries\":1,\"repos\":[\"r\"],\"holmScope\":\"displayed\",\"metrics\":[],\"resources\":[]}",
                    List.of("2026-12-26 INFO [analyze] hidden-by-default"));
        };

        ByteArrayOutputStream silentOut = new ByteArrayOutputStream();
        PrintStream orig = System.out;
        try {
            System.setOut(new PrintStream(silentOut, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = BenchmarkCommand.withProcessOutputExecutor(
                    client, context, consoleUI, new Scanner(""), mockExec);
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                    "--ablation", "--repo", "jp", "--preset", "graph-impact", "--scripts-dir", scriptsDir.toString())));
        } finally {
            System.setOut(orig);
        }
        String silentText = stripAnsi(silentOut.toString(StandardCharsets.UTF_8));
        assertFalse(silentText.contains("hidden-by-default"), silentText);
        assertTrue(silentText.contains("plain-fallback-stdout"), "Non-JSON stdout should fall back gracefully");

        // With --verbose, stderr lines are surfaced cleanly
        ByteArrayOutputStream verboseOut = new ByteArrayOutputStream();
        PrintStream orig2 = System.out;
        try {
            System.setOut(new PrintStream(verboseOut, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = BenchmarkCommand.withProcessOutputExecutor(
                    client, context, consoleUI, new Scanner(""), mockExec);
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                    "--ablation", "--repo", "jp", "--preset", "graph-impact", "--verbose", "--scripts-dir", scriptsDir.toString())));
        } finally {
            System.setOut(orig2);
        }
        String verboseText = stripAnsi(verboseOut.toString(StandardCharsets.UTF_8));
        assertTrue(verboseText.contains("[verify_manifests.py] 2026-12-26 INFO [verify] hidden-by-default"), verboseText);
        assertTrue(verboseText.contains("--verbose"), verboseText);

        // Non-zero exit prints stderr diagnostics even without --verbose
        BenchmarkCommand.ProcessResultExecutor failExec = cmd -> new BenchmarkCommand.ProcessOutput(
                2, "{\"status\":\"FAIL\",\"durationMs\":5.0,\"manifests\":0,\"comparisons\":0,\"queryRows\":0,\"verifiedArms\":[],\"errors\":[\"bad digest\"]}",
                List.of("2026-12-26 WARNING [verify_manifests] hash mismatch"));
        ByteArrayOutputStream failOut = new ByteArrayOutputStream();
        PrintStream orig3 = System.out;
        try {
            System.setOut(new PrintStream(failOut, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = BenchmarkCommand.withProcessOutputExecutor(
                    client, context, consoleUI, new Scanner(""), failExec);
            assertEquals(CommandResult.ERROR, cmd.execute(List.of(
                    "--ablation", "--repo", "jp", "--preset", "graph-impact", "--scripts-dir", scriptsDir.toString())));
        } finally {
            System.setOut(orig3);
        }
        String failText = stripAnsi(failOut.toString(StandardCharsets.UTF_8));
        assertTrue(failText.contains("hash mismatch"), failText);
        assertTrue(failText.contains("bad digest"), failText);
    }

    @Test
    @DisplayName("Interactive official picker binds selected suite even when --strategy skips configuration prompts")
    void interactivePickerWithStrategyFlagStillBindsSelectedOfficialSuite() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("jp-local", "r4j-local");
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setEnrichmentStatus("READY");
                if ("jp-local".equals(repositoryId)) {
                    dto.setSourceLocation("https://github.com/javaparser/javaparser.git");
                } else {
                    dto.setSourceLocation("https://github.com/resilience4j/resilience4j.git");
                }
                return dto;
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                captured.set(request);
                return new BenchmarkResponse();
            }
        };

        // Pick option [2] (Resilience4j) while passing --strategy DENSE_ONLY so promptForSuite is false
        BenchmarkCommand cmd = new BenchmarkCommand(client, context, consoleUI, new Scanner("2\n"));
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("--strategy", "DENSE_ONLY")));
        assertNotNull(captured.get());
        assertEquals("r4j-local", captured.get().getRepositoryId());
        assertEquals("resilience4j-graph-rag", captured.get().getSuiteName());
        assertEquals("DENSE_ONLY", captured.get().getRetrievalConfiguration());
    }

    @Test
    @DisplayName("Reproducible command preserves scoring/cache/repeats/candidateCap with quoting, and cleans unpersisted backend exports")
    void reproducibleCommandAndStatelessBackendExportCleanup(@TempDir Path root) throws Exception {
        AtomicReference<AblationRequest> captured = new AtomicReference<>();
        AtomicReference<Path> lastBackendExport = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                captured.set(request);
                try {
                    Path dir = Files.createTempDirectory(root, "backend-export-");
                    Files.writeString(dir.resolve("experiment-manifest.json"), "{}", StandardCharsets.UTF_8);
                    lastBackendExport.set(dir);
                    return new AblationComparison(new Export(dir.toString(), 1, 1), List.of());
                } catch (java.io.IOException e) {
                    throw new RuntimeException(e);
                }
            }
        };

        // 1. Non-interactive overrides (--cache-mode COLD, --repeats 3, --candidate-cap 75, --scoring LEGACY, spaced --dataset)
        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        PrintStream orig = System.out;
        try {
            System.setOut(new PrintStream(out1, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = new BenchmarkCommand(client, context, consoleUI, new Scanner(""), c -> 0);
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                    "--ablation", "--repo", "jp-local", "--dataset", "suites/my suite.json",
                    "--preset", "graph-impact", "--cache-mode", "COLD", "--repeats", "3",
                    "--candidate-cap", "75", "--scoring", "LEGACY", "--no-verify", "--no-analyze")));
        } finally {
            System.setOut(orig);
        }
        String text1 = stripAnsi(out1.toString(StandardCharsets.UTF_8));
        assertTrue(text1.contains("--dataset \"suites/my suite.json\""), text1);
        assertTrue(text1.contains("--scoring LEGACY"), text1);
        assertTrue(text1.contains("--cache-mode COLD"), text1);
        assertTrue(text1.contains("--repeats 3"), text1);
        assertTrue(text1.contains("--candidate-cap 75"), text1);
        assertFalse(captured.get().persistExport());
        assertFalse(Files.exists(lastBackendExport.get()), "Unpersisted backend export must be cleaned on success");

        // 2. Failing stateless run also removes backend export
        Path scriptsDir = Files.createDirectories(root.resolve("eval"));
        Files.createFile(scriptsDir.resolve("verify_manifests.py"));
        BenchmarkCommand failCmd = new BenchmarkCommand(client, context, consoleUI, new Scanner(""), c -> 2);
        assertEquals(CommandResult.ERROR, failCmd.execute(List.of(
                "--ablation", "--repo", "jp-local", "--preset", "graph-impact", "--scripts-dir", scriptsDir.toString())));
        assertFalse(Files.exists(lastBackendExport.get()), "Unpersisted backend export must be cleaned on verification failure");

        // 3. Explicit --output-dir (with spaces) persists backend export, sets persist=true, and quotes --output-dir
        Path spacedSaveDir = root.resolve("saved runs");
        ByteArrayOutputStream out3 = new ByteArrayOutputStream();
        PrintStream orig3 = System.out;
        try {
            System.setOut(new PrintStream(out3, true, StandardCharsets.UTF_8));
            BenchmarkCommand saveCmd = new BenchmarkCommand(client, context, consoleUI, new Scanner(""), c -> 0);
            assertEquals(CommandResult.SUCCESS, saveCmd.execute(List.of(
                    "--ablation", "--repo", "jp-local", "--preset", "graph-impact",
                    "--no-verify", "--no-analyze", "--output-dir", spacedSaveDir.toString())));
        } finally {
            System.setOut(orig3);
        }
        String text3 = stripAnsi(out3.toString(StandardCharsets.UTF_8));
        assertTrue(text3.contains("--output-dir \"" + spacedSaveDir + "\""), text3);
        assertTrue(captured.get().persistExport());
        assertTrue(Files.exists(lastBackendExport.get()), "Backend export should remain when --output-dir is set");

        // 4. Multi-manifest verification details and multi-family holmByFamily render cleanly without min collapse
        ByteArrayOutputStream renderOut = new ByteArrayOutputStream();
        PrintStream orig4 = System.out;
        try {
            System.setOut(new PrintStream(renderOut, true, StandardCharsets.UTF_8));
            BenchmarkCommand renderCmd = new BenchmarkCommand(client, context, consoleUI, new Scanner(""));
            renderCmd.renderManifestVerification(new BenchmarkCommand.ProcessOutput(0, """
                    {"status":"PASS","durationMs":500.0,"manifests":2,"comparisons":2,"queryRows":60,"repository":"r1, r2","commit":null,"datasetSha256":null,"manifestDetails":[{"repository":"r1","commit":"aaaa1111","datasetSha256":"1111222233334444"},{"repository":"r2","commit":"bbbb2222","datasetSha256":"5555666677778888"}],"verifiedArms":["A6","A9"],"errors":[]}
                    """, List.of()));
            var aNode = renderCmd.renderPairedAnalysis(new BenchmarkCommand.ProcessOutput(0, """
                    {"armA":"A6","armB":"A9","seed":42,"repos":["r1","r2"],"pairedQueries":60,"holmScope":"f1, f2","metrics":[{"metric":"answerReciprocalRank@10","n":60,"baseline":0.4,"candidate":0.3,"delta":-0.1,"wins":5,"losses":15,"ties":40,"signFlipP":0.01,"holmP":null,"holmByFamily":{"f1":0.02,"f2":0.08},"ciLow":-0.18,"ciHigh":-0.02,"niVerdict":"INFERIOR","lowerIsBetter":false}],"resources":[]}
                    """, List.of()));
            renderCmd.renderSummaryAndKeyDeltas(aNode, null, "STRUCTURED");
        } finally {
            System.setOut(orig4);
        }
        String rendered = stripAnsi(renderOut.toString(StandardCharsets.UTF_8));
        assertTrue(rendered.contains("r1 @ aaaa111 | SHA-256: 111122223333"), rendered);
        assertTrue(rendered.contains("r2 @ bbbb222 | SHA-256: 555566667777"), rendered);
        assertTrue(rendered.contains("f1: 0.0200, f2: 0.0800"), rendered);
        assertTrue(rendered.contains("Holm f1=0.0200"), rendered);
    }

    private static String stripAnsi(String text) {
        return text.replaceAll("\u001B\\[[;\\d]*[mK]", "");
    }

    private static void assertAllTableBordersAligned(String plainText) {
        List<String> tableLines = new ArrayList<>();
        for (String line : plainText.split("\r?\n", -1)) {
            if (line.startsWith("┌") || line.startsWith("├") || line.startsWith("│") || line.startsWith("└")) {
                tableLines.add(line);
                if (line.startsWith("└")) {
                    int expectedLen = tableLines.get(0).length();
                    for (String rowLine : tableLines) {
                        assertEquals(expectedLen, rowLine.length(), "Misaligned table row:\n" + String.join("\n", tableLines));
                    }
                    tableLines.clear();
                }
            }
        }
        assertTrue(tableLines.isEmpty(), "Unclosed box table encountered");
    }

    private static Process mockProcess(int exitCode, byte[] stdout, byte[] stderr) {
        return new Process() {
            private final java.io.InputStream outStream = new ByteArrayInputStream(stdout);
            private final java.io.InputStream errStream = new ByteArrayInputStream(stderr);

            @Override
            public java.io.OutputStream getOutputStream() {
                return java.io.OutputStream.nullOutputStream();
            }

            @Override
            public java.io.InputStream getInputStream() {
                return outStream;
            }

            @Override
            public java.io.InputStream getErrorStream() {
                return errStream;
            }

            @Override
            public int waitFor() {
                return exitCode;
            }

            @Override
            public int exitValue() {
                return exitCode;
            }

            @Override
            public void destroy() {
            }
        };
    }

    @Test
    @DisplayName("Ablation binds matched official suite automatically when prompts are skipped and honors explicit --suite override")
    void ablationBindsOfficialSuiteUnlessExplicitSuiteProvided() {
        AtomicReference<AblationRequest> captured = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setEnrichmentStatus("DEGRADED");
                dto.setSourceLocation("https://github.com/resilience4j/resilience4j.git");
                dto.setSourceType("GIT");
                return dto;
            }

            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                captured.set(request);
                return new AblationComparison(new Export("runs/r4j", 1, 1), List.of());
            }
        };

        BenchmarkCommand cmd = new BenchmarkCommand(client, context, consoleUI, new Scanner(""));
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                "--ablation", "--repo", "r4j-local", "--preset", "graph-impact", "--no-verify", "--no-analyze")));
        assertEquals("resilience4j-graph-rag", captured.get().suiteName());
        assertNull(captured.get().datasetPath());

        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of(
                "--ablation", "--repo", "r4j-local", "--preset", "graph-impact",
                "--suite", "custom-suite.json", "--no-verify", "--no-analyze")));
        assertEquals("custom-suite.json", captured.get().datasetPath());
        assertNull(captured.get().suiteName());
    }

    @Test
    void resolveScriptLocatesScriptsOrFailsCleanly(@TempDir Path root) throws Exception {
        Path module = Files.createDirectory(root.resolve("module"));
        Path scripts = Files.createDirectories(root.resolve("eval"));
        Path file = Files.createFile(scripts.resolve("verify_manifests.py"));
        assertEquals(file, BenchmarkCommand.resolveScript(root, null, null, "verify_manifests.py"));
        assertEquals(file, BenchmarkCommand.resolveScript(module, null, null, "verify_manifests.py"));
        assertEquals(file, BenchmarkCommand.resolveScript(module, null, scripts.toString(), "verify_manifests.py"));
        assertEquals(file, BenchmarkCommand.resolveScript(module, scripts.toString(), "missing", "verify_manifests.py"));
        assertThrows(IllegalArgumentException.class,
                () -> BenchmarkCommand.resolveScript(module, module.toString(), null, "verify_manifests.py"));
    }

    @Test
    void exportSummaryUsesAnswerRankAndNearestRankPercentiles() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var arm = mapper.createObjectNode();
        var cuts = arm.putObject("metrics").putObject("cutoffMetrics");
        cuts.putObject("5").put("hitRate", .6);
        cuts.putObject("10").put("answerReciprocalRank", .125).put("reciprocalRank", .99).put("ndcg", .33);
        cuts.putObject("25").put("recall", .8);
        var queries = arm.putArray("queryResults");
        for (long ms : List.of(19L, 7L, 4L, 113L)) {
            queries.addObject().putObject("operationalMetrics").put("totalLatencyMs", ms);
        }
        assertEquals(new ArmComparison("A6", .125, .6, .33, .8, 7L, 113L),
                com.shravan.astra.controller.BenchmarkController.comparisonRow("A6", arm));
    }

    @Test
    @DisplayName("Command name and description are properly defined")
    void testCommandMetadata() {
        BenchmarkCommand cmd = new BenchmarkCommand(null, context, consoleUI);
        assertEquals("benchmark", cmd.name());
        assertFalse(cmd.description().isBlank());
    }

    @Test
    @DisplayName("Executes custom questions from CLI arguments")
    void testExecuteWithCustomQuestionsArgs() {
        AtomicReference<BenchmarkRequest> capturedRequest = new AtomicReference<>();
        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                capturedRequest.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(2);
                summary.setSuccessfulQueries(2);
                summary.setHasGroundTruth(false);
                return new BenchmarkResponse(request.getRepositoryName(), "custom", "DENSE_ONLY", 5, summary,
                        List.of());
            }
        };

        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        CommandResult result = cmd.execute(List.of("javaparser", "Where is parser?", "How are errors handled?"));

        assertEquals(CommandResult.SUCCESS, result);
        assertNotNull(capturedRequest.get());
        assertEquals("javaparser", capturedRequest.get().getRepositoryName());
        assertEquals(2, capturedRequest.get().getQuestions().size());
        assertEquals("Where is parser?", capturedRequest.get().getQuestions().get(0));
        assertEquals("How are errors handled?", capturedRequest.get().getQuestions().get(1));
    }

    @Test
    @DisplayName("Executes predefined suite from CLI arguments")
    void testExecuteWithSuiteArg() {
        AtomicReference<BenchmarkRequest> capturedRequest = new AtomicReference<>();
        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                capturedRequest.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(50);
                summary.setSuccessfulQueries(50);
                summary.setHasGroundTruth(true);
                summary.setHitRateAt5(0.95);
                return new BenchmarkResponse(request.getRepositoryName(), request.getSuiteName(), "DENSE_ONLY", 5,
                        summary, List.of());
            }
        };

        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        CommandResult result = cmd.execute(List.of("javaparser", "--suite", "javaparser-graph-rag"));

        assertEquals(CommandResult.SUCCESS, result);
        assertNotNull(capturedRequest.get());
        assertEquals("javaparser", capturedRequest.get().getRepositoryName());
        assertEquals("javaparser-graph-rag", capturedRequest.get().getSuiteName());
        assertTrue(capturedRequest.get().getQuestions().isEmpty());
    }

    @Test
    @DisplayName("Interactive official repository picker supports 0, 1, and multiple matched local indexes")
    void testInteractiveExecutionWithCustomQuestions() {
        AtomicReference<BenchmarkRequest> capturedRequest = new AtomicReference<>();
        Map<String, RepositoryStatsDTO> statsMap = new java.util.LinkedHashMap<>();
        RepositoryStatsDTO r4jOne = new RepositoryStatsDTO();
        r4jOne.setEnrichmentStatus("READY");
        r4jOne.setSourceLocation("https://github.com/resilience4j/resilience4j.git");
        r4jOne.setSourceType("GIT");
        r4jOne.setCommitSha("abc1234567");
        statsMap.put("r4j-primary", r4jOne);

        RepositoryStatsDTO r4jTwo = new RepositoryStatsDTO();
        r4jTwo.setEnrichmentStatus("READY");
        r4jTwo.setSourceLocation("git@github.com:resilience4j/resilience4j.git");
        r4jTwo.setSourceType("GIT");
        r4jTwo.setCommitSha("def8901234");
        statsMap.put("r4j-alt", r4jTwo);

        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.copyOf(statsMap.keySet());
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                return statsMap.get(repositoryId);
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                capturedRequest.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(30);
                summary.setSuccessfulQueries(30);
                summary.setHasGroundTruth(true);
                return new BenchmarkResponse(request.getRepositoryName(), request.getSuiteName(),
                        request.getRetrievalConfiguration(), request.getTopK(), summary, List.of());
            }
        };

        // Case 1: 0 matches for JavaParser -> shows not indexed message and aborts cleanly
        String zeroMatchOut = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream("1\n".getBytes(StandardCharsets.UTF_8)))));
        assertNull(capturedRequest.get());
        assertTrue(zeroMatchOut.contains("OFFICIAL BENCHMARK REPOSITORIES"));
        assertTrue(zeroMatchOut.contains("(not indexed)"));
        assertTrue(zeroMatchOut.contains("javaparser/javaparser"));
        assertTrue(zeroMatchOut.contains("not indexed yet"));

        // Case 2: 2+ matches for Resilience4j -> shows (2 indexes available), sub-picker selects [2] r4j-alt
        String multiInput = String.join("\n",
                "2",    // Resilience4j
                "2",    // Local index [2] r4j-alt
                "1",    // HYBRID_RRF
                "y",    // Use Graph RAG
                "",     // Top-K default 50
                "n"     // Customize advanced options = N
        ) + "\n";
        String multiOut = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(multiInput.getBytes(StandardCharsets.UTF_8)))));
        assertNotNull(capturedRequest.get());
        assertEquals("r4j-alt", capturedRequest.get().getRepositoryName());
        assertEquals("resilience4j-graph-rag", capturedRequest.get().getSuiteName());
        assertEquals("HYBRID_RRF", capturedRequest.get().getRetrievalConfiguration());
        assertEquals(Boolean.TRUE, capturedRequest.get().getGraphEnabled());
        assertEquals(50, capturedRequest.get().getTopK());
        assertEquals("STRUCTURED", capturedRequest.get().getHeuristicRankingMode());
        assertFalse(capturedRequest.get().isEvaluateGeneration());
        assertTrue(multiOut.contains("(2 indexes available)"));
        assertTrue(multiOut.contains("Suite: resilience4j-graph-rag.json (30 questions)"));
        assertTrue(multiOut.contains("Running: repo=r4j-alt | suite=resilience4j-graph-rag.json | strategy=HYBRID_RRF | graph=ON | topK=50 | ranking=STRUCTURED | genEval=OFF"));
    }

    @Test
    @DisplayName("Interactive single-arg repository resolves official suite by provenance and defaults topK=50")
    void testInteractiveExecutionUsesContextRepo() {
        AtomicReference<BenchmarkRequest> capturedRequest = new AtomicReference<>();
        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setEnrichmentStatus("READY");
                dto.setSourceLocation("https://github.com/NationalSecurityAgency/ghidra.git");
                dto.setSourceType("GIT");
                return dto;
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                capturedRequest.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(30);
                summary.setSuccessfulQueries(30);
                return new BenchmarkResponse(request.getRepositoryName(), request.getSuiteName(),
                        request.getRetrievalConfiguration(), request.getTopK(), summary, List.of());
            }
        };

        // benchmark ghidra-local -> skips picker, resolves ghidra suite, uses defaults (HYBRID_RRF, Y, 50, advanced=N)
        String simulatedInput = String.join("\n", "", "", "", "") + "\n";
        Scanner scanner = new Scanner(new ByteArrayInputStream(simulatedInput.getBytes(StandardCharsets.UTF_8)));
        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI, scanner);

        CommandResult result = cmd.execute(List.of("ghidra-local"));

        assertEquals(CommandResult.SUCCESS, result);
        assertNotNull(capturedRequest.get());
        assertEquals("ghidra-local", capturedRequest.get().getRepositoryName());
        assertEquals("ghidra-graph-rag", capturedRequest.get().getSuiteName());
        assertEquals(50, capturedRequest.get().getTopK());
        assertEquals(Boolean.TRUE, capturedRequest.get().getGraphEnabled());
        assertEquals("STRUCTURED", capturedRequest.get().getHeuristicRankingMode());
    }

    @Test
    @DisplayName("Handles API connection failure gracefully without throwing exception")
    void testApiFailureHandledGracefully() {
        ApiClient failingClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                throw new ApiException("Backend is unavailable (Connection refused).");
            }
        };

        BenchmarkCommand cmd = new BenchmarkCommand(failingClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        CommandResult result = cmd.execute(List.of("javaparser", "--suite", "javaparser-graph-rag"));

        assertEquals(CommandResult.SUCCESS, result);
    }

    @Test
    @DisplayName("Executes benchmark with --generate and --source-root flags")
    void testExecuteWithGenerateAndSourceRoot() {
        AtomicReference<BenchmarkRequest> capturedRequest = new AtomicReference<>();
        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                capturedRequest.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(1);
                summary.setSuccessfulQueries(1);
                return new BenchmarkResponse(request.getRepositoryName(), "javaparser-graph-rag", "DENSE_ONLY", 5, summary, List.of());
            }
        };

        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        CommandResult result = cmd.execute(List.of("javaparser", "--suite", "javaparser-graph-rag", "--generate", "--source-root", "C:/repos/javaparser"));

        assertEquals(CommandResult.SUCCESS, result);
        assertNotNull(capturedRequest.get());
        assertTrue(capturedRequest.get().isEvaluateGeneration());
        assertEquals("C:/repos/javaparser", capturedRequest.get().getSourceRoot());
    }

    @Test
    @DisplayName("Interactive direct LEGACY ranking mode and generation evaluation with source root")
    void testInteractiveGenerationPromptYes() {
        AtomicReference<BenchmarkRequest> capturedRequest = new AtomicReference<>();
        ApiClient mockClient = officialJavaParserClient(capturedRequest, "READY");

        // Inputs: official repo [1], strategy (default HYBRID_RRF), graph (default Y), topK (default 50),
        // ranking mode [2] LEGACY, evaluateGen (y), sourceRoot.
        String simulatedInput = String.join("\n",
                "1",
                "",
                "",
                "",
                "2",
                "y",
                "C:/repos/javaparser") + "\n";

        Scanner scanner = new Scanner(new ByteArrayInputStream(simulatedInput.getBytes(StandardCharsets.UTF_8)));
        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI, scanner);

        CommandResult result = cmd.execute(List.of());

        assertEquals(CommandResult.SUCCESS, result);
        assertNotNull(capturedRequest.get());
        assertEquals("jp-local", capturedRequest.get().getRepositoryName());
        assertEquals("LEGACY", capturedRequest.get().getHeuristicRankingMode());
        assertTrue(capturedRequest.get().isEvaluateGeneration());
        assertEquals("C:/repos/javaparser", capturedRequest.get().getSourceRoot());
    }

    @Test
    @DisplayName("Interactive mode defaults to STRUCTURED ranking and no generation evaluation")
    void testInteractiveGenerationPromptDefaultsNo() {
        AtomicReference<BenchmarkRequest> capturedRequest = new AtomicReference<>();
        ApiClient mockClient = officialJavaParserClient(capturedRequest, "READY");

        // Inputs: official repo [1], strategy (default), graph (default Y), topK (50), ranking (default 1), evalGen (N)
        String simulatedInput = String.join("\n",
                "1",
                "",
                "",
                "",
                "",
                "") + "\n";

        Scanner scanner = new Scanner(new ByteArrayInputStream(simulatedInput.getBytes(StandardCharsets.UTF_8)));
        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI, scanner);

        CommandResult result = cmd.execute(List.of());

        assertEquals(CommandResult.SUCCESS, result);
        assertNotNull(capturedRequest.get());
        assertEquals(50, capturedRequest.get().getTopK());
        assertEquals("STRUCTURED", capturedRequest.get().getHeuristicRankingMode());
        assertFalse(capturedRequest.get().isEvaluateGeneration());
    }

    @Test
    @DisplayName("Displays generation quality and citation verification tables when generation evaluation is present")
    void testDisplayResultsWithGenerationSummary() {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setTotalQueries(1);
        summary.setSuccessfulQueries(1);
        summary.setHasGroundTruth(false);

        BenchmarkGenerationSummaryDTO genSummary = new BenchmarkGenerationSummaryDTO();
        genSummary.setTotalQueriesEvaluated(1);
        genSummary.setSuccessfulGenerations(1);
        genSummary.setFailedGenerations(0);
        genSummary.setBatchCount(1);
        genSummary.setAverageGenerationLatencyMs(250.0);
        genSummary.setAverageJudgeLatencyMs(180.0);
        genSummary.setTotalTokens(500L);
        genSummary.setAverageTokensPerQuery(500.0);
        genSummary.setAverageFaithfulness(0.95);
        genSummary.setAverageRelevancy(0.90);
        genSummary.setAverageCorrectness(0.85);
        genSummary.setAverageCitationPrecision(1.0);
        genSummary.setTotalUngroundedClaims(0);
        genSummary.setAverageCitationCorrectness(1.0);
        genSummary.setAverageExpectedSourceRecall(1.0);
        genSummary.setTotalCitationsAttempted(2);
        genSummary.setTotalCitationsValidSyntax(2);
        genSummary.setTotalCitationsStructurallyValid(2);
        genSummary.setRevisionStatus("MATCHED");
        summary.setGenerationSummary(genSummary);

        QueryBenchmarkResultDTO qr = new QueryBenchmarkResultDTO();
        qr.setQueryId("q1");
        qr.setQuery("Where is LexicalPreservingPrinter?");
        qr.setStatus("SUCCESS");
        qr.setGenerationLatencyMs(250L);
        qr.setJudgeLatencyMs(180L);
        qr.setTotalTokens(500);

        QueryGenerationResultDTO genResult = new QueryGenerationResultDTO();
        genResult.setStatus("SUCCESS");
        genResult.setGeneratedAnswer("It is in LexicalPreservingPrinter.java [cite: LexicalPreservingPrinter.java:10-25].");
        genResult.setFaithfulness(0.95);
        genResult.setRelevancy(0.90);
        genResult.setCorrectness(0.85);
        genResult.setCitationPrecision(1.0);
        qr.setGenerationResult(genResult);

        CitationValidationDTO citeVal = new CitationValidationDTO();
        citeVal.setTotalCitations(1);
        citeVal.setValidSyntaxCitations(1);
        citeVal.setStructurallyValidCitations(1);
        citeVal.setCitationCorrectness(1.0);
        citeVal.setExpectedSourceRecall(1.0);
        citeVal.setRevisionStatus("MATCHED");
        qr.setCitationValidation(citeVal);

        BenchmarkResponse response = new BenchmarkResponse("javaparser", "javaparser-graph-rag", "DENSE_ONLY", 5, summary, List.of(qr));

        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                return response;
            }
        };

        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        PrintStream origOut = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CommandResult result;
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            result = cmd.execute(List.of("javaparser", "--suite", "javaparser-graph-rag", "--generate", "--details"));
        } finally {
            System.setOut(origOut);
        }

        assertEquals(CommandResult.SUCCESS, result);
        String out = baos.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("Generation Quality & Semantic Evaluation"));
        assertTrue(out.contains("Question Results (1-1 of 1)"));
        assertTrue(out.contains("Generation Status: SUCCESS"));
        assertTrue(out.contains("Faithfulness: 95.0%"));
        assertTrue(out.contains("Citations: 1 attempted, 1 valid syntax, 1 structurally valid"));
    }

    @Test
    @DisplayName("Executes benchmark with topK=50 and fewer retrieved chunks without indexing errors")
    void testBenchmarkExecutionWithTopK50AndFewerRetrievedChunks() {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setTotalQueries(1);
        summary.setSuccessfulQueries(1);
        summary.setHasGroundTruth(true);
        summary.setHitRateAt5(1.0);

        // Filename length 44 reproducing the exact path truncation condition
        String path44 = "com/github/javaparser/ast/visitor/GenericVisitorWithDefaultsPrintVisitor.java";
        List<RetrievedChunkDTO> chunks = new ArrayList<>();
        for (int i = 1; i <= 5; i++) { // 5 chunks returned, topK is 50
            chunks.add(new RetrievedChunkDTO(
                    "c" + i,
                    path44,
                    "GenericVisitorWithDefaultsPrintVisitor",
                    "visit",
                    "METHOD",
                    i,
                    true,
                    3
            ));
        }

        QueryBenchmarkResultDTO qr = new QueryBenchmarkResultDTO(
                "Q1", "How are visitors printed?", "visitor", "EXPLAIN_METHOD",
                "EXPLAIN_METHOD", true, "SUCCESS", null,
                chunks, null, null
        );
        qr.setHasGroundTruth(true);

        BenchmarkResponse response = new BenchmarkResponse("javaparser", "javaparser-graph-rag", "HYBRID", 50, summary, List.of(qr));

        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                return response;
            }
        };

        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));

        // topK = 50 specified in CLI arguments with --details to verify Question Results table rendering
        PrintStream origOut = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CommandResult result;
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            result = cmd.execute(List.of("javaparser", "--suite", "javaparser-graph-rag", "--top-k", "50", "--details"));
        } finally {
            System.setOut(origOut);
        }

        assertEquals(CommandResult.SUCCESS, result);
        String out = baos.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("Question Results (1-1 of 1)"));
        assertTrue(out.contains("How are visitors printed?"));
        assertTrue(out.contains("PrintVisitor.java"));
        assertTrue(out.contains("visit"));
    }

    @Test
    @DisplayName("Executes benchmark with topK=50 on DifferenceApplyRemovedRulesCompleteTest in Q01 and Q18")
    void testBenchmarkExecutionWithTopK50OnExactQ01AndQ18Files() {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setTotalQueries(2);
        summary.setSuccessfulQueries(2);
        summary.setHasGroundTruth(true);
        summary.setHitRateAt5(1.0);

        String path44 = "C:\\Users\\Shravan\\AppData\\Local\\Temp\\astra-repo-12345\\javaparser-core-testing\\src\\test\\java\\com\\github\\javaparser\\printer\\lexicalpreservation\\DifferenceApplyRemovedRulesCompleteTest.java";
        List<RetrievedChunkDTO> chunks = new ArrayList<>();
        for (int i = 1; i <= 28; i++) {
            chunks.add(new RetrievedChunkDTO(
                    "c" + i,
                    path44,
                    "DifferenceApplyRemovedRulesCompleteTest",
                    "print",
                    "CLASS",
                    i,
                    i == 1,
                    i == 1 ? 3 : 0
            ));
        }

        QueryBenchmarkResultDTO q1 = new QueryBenchmarkResultDTO(
                "Q01", "Where is LexicalPreservingPrinter implemented?", "Class identification", "CLASS",
                "CLASS", true, "SUCCESS", null,
                chunks, null, null
        );
        q1.setHasGroundTruth(true);

        QueryBenchmarkResultDTO q18 = new QueryBenchmarkResultDTO(
                "Q18", "Trace the LexicalPreservingPrinter setup and print workflow", "Workflow", "WORKFLOW",
                "WORKFLOW", true, "SUCCESS", null,
                chunks, null, null
        );
        q18.setHasGroundTruth(true);

        BenchmarkResponse response = new BenchmarkResponse("jp2", "javaparser-graph-rag", "HYBRID_RRF", 50, summary, List.of(q1, q18));

        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                return response;
            }
        };

        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));

        PrintStream origOut = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CommandResult result;
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            result = cmd.execute(List.of("jp2", "--suite", "javaparser-graph-rag", "--top-k", "50", "--details"));
        } finally {
            System.setOut(origOut);
        }

        assertEquals(CommandResult.SUCCESS, result);
        String out = baos.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("Question Results (1-2 of 2)"));
        assertTrue(out.contains("[1/2] Where is LexicalPreservingPrinter implemented?"));
        assertTrue(out.contains("[2/2] Trace the LexicalPreservingPrinter setup and print workflow"));
        assertTrue(out.contains("CompleteTest.java"));
        assertTrue(out.contains("print"));
    }

    @Test
    @DisplayName("Interactive HYBRID_RRF Graph RAG toggle supports Y/n, defaults Y, and still prompts ranking mode directly")
    void testInteractiveHybridRrfPromptsGraphYesAndNo() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient mockClient = officialJavaParserClient(captured, "READY");

        // Non-graph selection: repo [1], strategy="HYBRID_RRF", graph="n", topK="", ranking="2" (LEGACY), evalGen=""
        String inputNoGraph = String.join("\n", "1", "HYBRID_RRF", "n", "", "2", "") + "\n";
        String outNoGraph = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(inputNoGraph.getBytes(StandardCharsets.UTF_8)))));
        assertEquals("HYBRID_RRF", captured.get().getRetrievalConfiguration());
        assertEquals(Boolean.FALSE, captured.get().getGraphEnabled());
        assertEquals("LEGACY", captured.get().getHeuristicRankingMode());
        assertTrue(outNoGraph.contains("Select heuristic ranking mode:"));

        // With-graph selection: graph="y", topK="", ranking="" (STRUCTURED)
        String inputWithGraph = String.join("\n", "1", "HYBRID_RRF", "y", "", "", "") + "\n";
        BenchmarkCommand cmdYes = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(inputWithGraph.getBytes(StandardCharsets.UTF_8))));
        assertEquals(CommandResult.SUCCESS, cmdYes.execute(List.of()));
        assertEquals("HYBRID_RRF", captured.get().getRetrievalConfiguration());
        assertEquals(Boolean.TRUE, captured.get().getGraphEnabled());
        assertEquals("STRUCTURED", captured.get().getHeuristicRankingMode());

        // Blank Enter selection on [Y/n] defaults to Graph RAG ON
        String inputDefault = String.join("\n", "1", "HYBRID_RRF", "", "", "", "") + "\n";
        BenchmarkCommand cmdDefault = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(inputDefault.getBytes(StandardCharsets.UTF_8))));
        assertEquals(CommandResult.SUCCESS, cmdDefault.execute(List.of()));
        assertEquals("HYBRID_RRF", captured.get().getRetrievalConfiguration());
        assertEquals(Boolean.TRUE, captured.get().getGraphEnabled(),
                "Blank answer to [Y/n] prompt must default to Graph RAG enabled");
        assertEquals("STRUCTURED", captured.get().getHeuristicRankingMode());
    }

    @Test
    @DisplayName("Supports --graph, --no-graph, --strategy, and --top-k CLI flags without adding numeric args as questions")
    void testCliGraphFlagsAndStrategyOptions() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                captured.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(1);
                summary.setSuccessfulQueries(1);
                return new BenchmarkResponse(request.getRepositoryName(), "javaparser-graph-rag",
                        request.getRetrievalConfiguration(), request.getTopK(), summary, List.of());
            }
        };

        BenchmarkCommand cmdNoGraph = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        cmdNoGraph.execute(List.of("repo-a", "--suite", "javaparser-graph-rag", "--top-k", "15", "--no-graph"));
        assertEquals("HYBRID_RRF", captured.get().getRetrievalConfiguration());
        assertEquals(Boolean.FALSE, captured.get().getGraphEnabled());
        assertEquals(15, captured.get().getTopK());
        assertTrue(captured.get().getQuestions().isEmpty());

        BenchmarkCommand cmdGraph = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        cmdGraph.execute(List.of("repo-a", "--suite", "javaparser-graph-rag", "--strategy", "HYBRID_RRF", "--graph"));
        assertEquals("HYBRID_RRF", captured.get().getRetrievalConfiguration());
        assertEquals(Boolean.TRUE, captured.get().getGraphEnabled());
        assertNull(captured.get().getHeuristicRankingMode());

        BenchmarkCommand cmdStructured = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        cmdStructured.execute(List.of("repo-a", "--suite", "javaparser-graph-rag", "--strategy", "HYBRID_RRF", "--graph", "--ranking-mode", "STRUCTURED"));
        assertEquals("STRUCTURED", captured.get().getHeuristicRankingMode());

        String interactiveStructured = String.join("\n", "repo-a", "1", "10", "HYBRID_RRF", "y", "n", "STRUCTURED") + "\n";
        BenchmarkCommand cmdInteractive = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(interactiveStructured.getBytes(StandardCharsets.UTF_8))));
        assertEquals(CommandResult.SUCCESS, cmdInteractive.execute(List.of()));
        assertEquals("STRUCTURED", captured.get().getHeuristicRankingMode());
    }

    @ParameterizedTest
    @CsvSource({
            "--ranking, 1, LEGACY",
            "--ranking, 2, STRUCTURED",
            "--ranking-mode, structured, STRUCTURED",
            "--ranking-mode, unsupported,",
            "--ranking-mode,,"
    })
    void rankingFlagPreservesFollowingOptionsAndCustomQuestions(String flag, String value, String expectedMode) {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                captured.set(request);
                return new BenchmarkResponse(request.getRepositoryName(), "custom",
                        request.getRetrievalConfiguration(), request.getTopK(), new BenchmarkSummaryDTO(), List.of());
            }
        };
        List<String> args = new ArrayList<>(List.of("repo-a", flag));
        if (value != null) {
            args.add(value);
        }
        String question = "Who calls Parser.parse()?";
        args.addAll(List.of("--top-k", "7", question));

        try (Scanner input = new Scanner("")) {
            var command = new BenchmarkCommand(client, context, consoleUI, input);
            assertEquals(CommandResult.SUCCESS, command.execute(args));
        }

        BenchmarkRequest request = captured.get();
        assertNotNull(request);
        assertEquals(expectedMode, request.getHeuristicRankingMode());
        assertEquals(7, request.getTopK());
        assertEquals(List.of(question), request.getQuestions());
    }

    @Test
    @DisplayName("Truncates Question Results behind collapsed dropdown by default and expands via prompt or benchmark details subcommand")
    void testQuestionResultsCollapsedAndExpandableViaDetailsSubcommand() {
        List<QueryBenchmarkResultDTO> results = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            List<RetrievedChunkDTO> chunks = List.of(new RetrievedChunkDTO(
                    "chunk-" + i,
                    "src/main/java/com/acme/Service" + i + ".java",
                    "Service" + i,
                    "process" + i,
                    "METHOD",
                    1,
                    i % 2 == 0,
                    3
            ));
            QueryBenchmarkResultDTO qr = new QueryBenchmarkResultDTO(
                    "Q" + i,
                    "How does Service" + i + " process requests?",
                    "Category",
                    "EXPLAIN_METHOD",
                    "EXPLAIN_METHOD",
                    true,
                    "SUCCESS",
                    null,
                    chunks,
                    null,
                    null
            );
            qr.setHasGroundTruth(true);
            results.add(qr);
        }

        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setTotalQueries(12);
        summary.setSuccessfulQueries(12);
        summary.setHasGroundTruth(true);
        summary.setHitRateAt5(0.5);

        BenchmarkResponse response = new BenchmarkResponse("repo-x", "javaparser-graph-rag", "HYBRID_RRF", 5, summary, results);
        response.setGraphEnabled(true);

        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                return response;
            }
        };

        PrintStream origOut = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI,
                    new Scanner(new ByteArrayInputStream(new byte[0])));
            cmd.execute(List.of("repo-x", "--suite", "javaparser-graph-rag", "--strategy", "HYBRID_RRF", "--graph"));

            String collapsedOut = baos.toString(StandardCharsets.UTF_8);
            assertTrue(collapsedOut.contains("12 total, collapsed preview: first 5"));
            assertTrue(collapsedOut.contains("7 more question(s) hidden"));
            assertFalse(collapsedOut.contains("[12/12]"));
            assertSame(response, context.getLastBenchmarkResponse());

            // Expand specific range via subcommand: benchmark details 7-8
            baos.reset();
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("details", "7-8")));
            String expandedOut = baos.toString(StandardCharsets.UTF_8);
            assertTrue(expandedOut.contains("Question Results (7-8 of 12)"));
            assertTrue(expandedOut.contains("[7/12] How does Service7"));
            assertTrue(expandedOut.contains("[8/12] How does Service8"));
            assertFalse(expandedOut.contains("[9/12]"));
        } finally {
            System.setOut(origOut);
        }
    }

    @Test
    @DisplayName("Allows 'results' as repository name with benchmark args and avoids consuming stdin after argument-driven preview")
    void testResultsRepoNameDispatchAndNonBlockingPreviewAndRangeClamping() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        List<QueryBenchmarkResultDTO> results = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            QueryBenchmarkResultDTO qr = new QueryBenchmarkResultDTO(
                    "Q" + i, "Query " + i, "Cat", "CLASS", "CLASS", true, "SUCCESS", null, List.of(), null, null);
            qr.setGraphStatus("NOT_INDEXED");
            qr.setGraphFallbackReason("No active graph");
            results.add(qr);
        }
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setTotalQueries(6);
        summary.setSuccessfulQueries(6);
        summary.setHasGroundTruth(false);

        BenchmarkResponse response = new BenchmarkResponse("results", "javaparser-graph-rag", "HYBRID_RRF", 5, summary, results);
        response.setEffectiveStrategy("HYBRID");
        response.setGraphEnabled(true);
        response.setGraphStatus("NOT_INDEXED");
        response.setGraphFallbackReason("No active graph");

        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                captured.set(request);
                return response;
            }
        };

        // Pre-populate scanner with a subsequent shell command that MUST NOT be consumed by preview prompt
        Scanner sharedScanner = new Scanner(new ByteArrayInputStream(
                "next-shell-command\n".getBytes(StandardCharsets.UTF_8)));
        BenchmarkCommand cmd = new BenchmarkCommand(mockClient, context, consoleUI, sharedScanner);

        PrintStream origOut = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            CommandResult res = cmd.execute(List.of("results", "--suite", "javaparser-graph-rag", "--strategy", "HYBRID_RRF", "--graph"));
            assertEquals(CommandResult.SUCCESS, res);
            assertEquals("results", captured.get().getRepositoryName());
            assertEquals("next-shell-command", sharedScanner.nextLine(),
                    "Argument-driven preview must return without consuming stdin");

            String out = baos.toString(StandardCharsets.UTF_8);
            assertTrue(out.contains("Enabled (NOT_INDEXED)"));
            assertTrue(out.contains("Graph RAG fallback (NOT_INDEXED): No active graph"));

            baos.reset();
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("--repo", "details", "--suite", "javaparser-graph-rag")));
            assertEquals("details", captured.get().getRepositoryName());

            baos.reset();
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("details", "1")));
            assertTrue(baos.toString(StandardCharsets.UTF_8).contains("Graph: NOT_INDEXED - No active graph"));
        } finally {
            System.setOut(origOut);
        }

        // Range clamping: reversed range preserved & negative extreme avoids Integer.MIN_VALUE - 1 overflow
        assertArrayEquals(new int[] { 0, 4 }, BenchmarkCommand.parseQuestionRange("5-1", 10));
        assertArrayEquals(new int[] { 0, 0 }, BenchmarkCommand.parseQuestionRange("1-" + Integer.MIN_VALUE, 5));
        assertArrayEquals(new int[] { 1, 4 }, BenchmarkCommand.parseQuestionRange("2-999", 5));
    }

    @Test
    @DisplayName("Interactive non-READY graph status warns and requires explicit confirmation before continuing with Graph RAG")
    void testInteractiveUnenrichedPreFlightAndInlineEnrich() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient mockClient = officialJavaParserClient(captured, "ABSENT");

        // Case 1: User declines Graph RAG ('n') on ABSENT repo -> proceeds with graphEnabled=false
        String inputNoGraph = String.join("\n", "1", "HYBRID_RRF", "n", "", "") + "\n";
        String outNoGraph = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(inputNoGraph.getBytes(StandardCharsets.UTF_8)))));
        assertNotNull(captured.get());
        assertEquals(Boolean.FALSE, captured.get().getGraphEnabled());
        assertTrue(outNoGraph.contains("ABSENT"));

        // Case 2: User requests Graph RAG ('y') on ABSENT repo, then leaves confirmation blank [y/N] -> cancelled
        captured.set(null);
        String inputAbort = String.join("\n", "1", "HYBRID_RRF", "y", "") + "\n";
        String outAbort = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(inputAbort.getBytes(StandardCharsets.UTF_8)))));
        assertNull(captured.get(), "Benchmark must cancel when non-READY confirmation is declined");
        assertTrue(outAbort.contains("Benchmark cancelled"));

        // Case 3: User confirms ('y') at confirmation prompt -> proceeds with graphEnabled=true
        String inputConfirm = String.join("\n", "1", "HYBRID_RRF", "y", "y", "", "") + "\n";
        BenchmarkCommand cmdConfirm = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(inputConfirm.getBytes(StandardCharsets.UTF_8))));
        assertEquals(CommandResult.SUCCESS, cmdConfirm.execute(List.of()));
        assertNotNull(captured.get());
        assertEquals(Boolean.TRUE, captured.get().getGraphEnabled());
    }

    @Test
    @DisplayName("Interactive DEGRADED repository prints partial-coverage note and runs Graph RAG without READY blocker or re-confirmation")
    void testInteractiveDegradedRepoRunsGraphWithoutBlocker() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient degradedClient = officialJavaParserClient(captured, "DEGRADED");

        // Pressing Enter at Use Graph RAG? [Y/n], topK, and advanced options proceeds directly without Proceed anyway? prompt
        String simulatedInput = String.join("\n", "1", "HYBRID_RRF", "", "", "") + "\n";
        String out = outputOf(new BenchmarkCommand(degradedClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(simulatedInput.getBytes(StandardCharsets.UTF_8)))));

        assertNotNull(captured.get());
        assertEquals(Boolean.TRUE, captured.get().getGraphEnabled());
        assertEquals("STRUCTURED", captured.get().getHeuristicRankingMode());
        assertTrue(out.contains("is DEGRADED (partial file coverage); the published graph is still usable for Graph RAG."));
        assertFalse(out.contains("Graph RAG requires"));
        assertFalse(out.contains("Proceed with Graph RAG anyway?"));
    }

    @Test
    @DisplayName("HTTP 400 guardrail error from benchmark endpoint shows actionable enrich / --no-graph tip")
    void testBadRequestGuardrailErrorTip() {
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                throw new ApiException("Stage 2 structural enrichment has not been built for repository 'repo-s1'", 400);
            }
        };

        PrintStream origOut = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = new BenchmarkCommand(client, context, consoleUI,
                    new Scanner(new ByteArrayInputStream(new byte[0])));
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("repo-s1", "--suite", "javaparser-graph-rag", "--graph")));
        } finally {
            System.setOut(origOut);
        }

        String out = baos.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("Stage 2 structural enrichment has not been built"));
        assertTrue(out.contains("\n") && out.contains("Tip: Run 'enrich repo-s1' first, or re-run with '--no-graph'."));
        assertTrue(out.indexOf("\n") <= out.indexOf("Tip: Run 'enrich repo-s1'"));

        // Non-enrichment 400 OR --no-graph must NOT print the enrich tip
        ApiClient nonEnrichClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                throw new ApiException("Unknown benchmark suite 'missing'", 400);
            }
        };
        baos.reset();
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = new BenchmarkCommand(nonEnrichClient, context, consoleUI,
                    new Scanner(new ByteArrayInputStream(new byte[0])));
            cmd.execute(List.of("repo-s1", "--suite", "javaparser-graph-rag", "--graph"));
            cmd.execute(List.of("repo-s1", "--suite", "javaparser-graph-rag", "--no-graph"));
        } finally {
            System.setOut(origOut);
        }
        assertFalse(baos.toString(StandardCharsets.UTF_8).contains("Tip: Run 'enrich repo-s1'"));
    }

    @Test
    @DisplayName("Enrich tip prints on new line only when useGraph=true and response is skipped/unenriched (not Enabled (COHERENT))")
    void testEnrichTipShownOnlyWhenGraphRequestedAndUnenriched() {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setTotalQueries(1);
        summary.setSuccessfulQueries(1);
        summary.setHasGroundTruth(false);

        AtomicReference<BenchmarkResponse> responseRef = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                return responseRef.get();
            }
        };

        PrintStream origOut = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            BenchmarkCommand cmd = new BenchmarkCommand(client, context, consoleUI,
                    new Scanner(new ByteArrayInputStream(new byte[0])));

            // 1. useGraph=true and SKIPPED_UNENRICHED -> prints tip on a new line
            BenchmarkResponse skippedResp = new BenchmarkResponse("repo-s1", "javaparser-graph-rag", "HYBRID_RRF", 20, summary, List.of());
            skippedResp.setEffectiveStrategy("HYBRID");
            skippedResp.setGraphEnabled(true);
            skippedResp.setGraphStatus("SKIPPED_UNENRICHED");
            skippedResp.setGraphFallbackReason("Stage 2 enrichment absent");
            responseRef.set(skippedResp);
            cmd.execute(List.of("repo-s1", "--suite", "javaparser-graph-rag", "--graph"));
            String skippedOut = baos.toString(StandardCharsets.UTF_8);
            assertTrue(skippedOut.contains("Tip: Run 'enrich repo-s1' first, or re-run with '--no-graph'."));
            int tipIdx = skippedOut.indexOf("Tip: Run 'enrich repo-s1'");
            assertTrue(tipIdx > 0);
            String beforeTip = skippedOut.substring(0, tipIdx);
            assertTrue(beforeTip.endsWith("\n") || beforeTip.matches("(?s).*\\n\\x1b\\[[0-9;]*m$"),
                    "Enrich tip must start on a new line");

            // 2. useGraph=true and Enabled (COHERENT) -> does NOT print tip
            baos.reset();
            BenchmarkResponse coherentResp = new BenchmarkResponse("repo-s1", "javaparser-graph-rag", "HYBRID_RRF", 20, summary, List.of());
            coherentResp.setEffectiveStrategy("HYBRID");
            coherentResp.setGraphEnabled(true);
            coherentResp.setGraphStatus("COHERENT");
            responseRef.set(coherentResp);
            cmd.execute(List.of("repo-s1", "--suite", "javaparser-graph-rag", "--graph"));
            String coherentOut = baos.toString(StandardCharsets.UTF_8);
            assertTrue(coherentOut.contains("Enabled (COHERENT)"));
            assertFalse(coherentOut.contains("Tip: Run 'enrich repo-s1'"));

            // 3. --no-graph (useGraph=false) even with SKIPPED_UNENRICHED -> does NOT print tip
            baos.reset();
            responseRef.set(skippedResp);
            cmd.execute(List.of("repo-s1", "--suite", "javaparser-graph-rag", "--no-graph"));
            assertFalse(baos.toString(StandardCharsets.UTF_8).contains("Tip: Run 'enrich repo-s1'"));
        } finally {
            System.setOut(origOut);
        }
    }

    @Test
    @DisplayName("Supports structural suite selection via --suite, --dataset, and interactive mode option [1]")
    void testStructuralSuiteCliAndInteractiveSelection() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                captured.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(30);
                summary.setSuccessfulQueries(30);
                return new BenchmarkResponse(request.getRepositoryName(), request.getSuiteName(),
                        request.getRetrievalConfiguration(), request.getTopK(), summary, List.of());
            }
        };

        // 1. CLI --suite javaparser-graph-rag
        BenchmarkCommand cliSuiteCmd = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        assertEquals(CommandResult.SUCCESS,
                cliSuiteCmd.execute(List.of("jpAftGraphImpl", "--suite", "javaparser-graph-rag", "--top-k", "20", "--graph")));
        assertEquals("jpAftGraphImpl", captured.get().getRepositoryName());
        assertEquals("javaparser-graph-rag", captured.get().getSuiteName());
        assertEquals(20, captured.get().getTopK());
        assertEquals(Boolean.TRUE, captured.get().getGraphEnabled());

        // 2. CLI --dataset javaparser
        BenchmarkCommand cliDatasetCmd = new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(new byte[0])));
        assertEquals(CommandResult.SUCCESS,
                cliDatasetCmd.execute(List.of("jpAftGraphImpl", "--dataset", "javaparser", "--no-graph")));
        assertEquals("javaparser", captured.get().getSuiteName());
        assertEquals(Boolean.FALSE, captured.get().getGraphEnabled());

        // 3. Interactive mode via official picker [1] JavaParser -> auto-binds javaparser-graph-rag
        String interactiveInput = String.join("\n",
                "1",
                "HYBRID_RRF",
                "y",
                "20",
                "") + "\n";
        BenchmarkCommand interactiveCmd = new BenchmarkCommand(
                officialJavaParserClient(captured, "READY"), context, consoleUI,
                new Scanner(new ByteArrayInputStream(interactiveInput.getBytes(StandardCharsets.UTF_8))));
        assertEquals(CommandResult.SUCCESS, interactiveCmd.execute(List.of()));
        assertEquals("jp-local", captured.get().getRepositoryName());
        assertEquals("javaparser-graph-rag", captured.get().getSuiteName());
        assertEquals(20, captured.get().getTopK());
        assertEquals("HYBRID_RRF", captured.get().getRetrievalConfiguration());
        assertEquals(Boolean.TRUE, captured.get().getGraphEnabled());
    }

    @Test
    void v2MenuDefaultsAndExplicitSuiteOverrides() {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setHasGroundTruth(false);
        CommandCapture interactive = runOfficialBenchmarkCommand("1\n\n\n\n\n", summary);
        assertEquals("javaparser-graph-rag", interactive.request().getSuiteName());
        assertEquals("HYBRID_RRF", interactive.request().getRetrievalConfiguration());
        assertEquals(50, interactive.request().getTopK());
        assertEquals("STRUCTURED", interactive.request().getHeuristicRankingMode());
        assertTrue(interactive.output().contains("Suite: javaparser-graph-rag.json (30 questions)"));
        assertFalse(interactive.output().contains("Select benchmark mode:"));
        assertFalse(interactive.output().contains("Custom questions"));

        CommandCapture nonInteractive = runBenchmarkCommand(List.of("repo", "--top-k", "10"), "", summary);
        assertEquals("javaparser-graph-rag", nonInteractive.request().getSuiteName());
        assertEquals("HYBRID_RRF", nonInteractive.request().getRetrievalConfiguration());
        assertEquals(10, nonInteractive.request().getTopK());
        assertFalse(nonInteractive.output().contains("Select benchmark mode:"));
        for (String suite : List.of("javaparser-graph-rag", "resilience4j-graph-rag", "ghidra-graph-rag")) {
            CommandCapture explicit = runBenchmarkCommand(List.of("repo", "--suite", suite), "", summary);
            assertEquals(suite, explicit.request().getSuiteName());
            assertEquals("HYBRID_RRF", explicit.request().getRetrievalConfiguration());
        }
    }

    @Test
    void numberedAndNamedRetrievalStrategiesWorkInteractivelyAndViaFlags() {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setHasGroundTruth(false);
        Map<String, String> cases = Map.of("", "HYBRID_RRF", "1", "HYBRID_RRF", "2", "DENSE_ONLY",
                "3", "SPARSE_ONLY", "dense", "DENSE_ONLY", "SPARSE_ONLY", "SPARSE_ONLY",
                "hybrid_rrf", "HYBRID_RRF", "HYBRID", "HYBRID_RRF", "sparse", "SPARSE_ONLY");
        cases.forEach((choice, expected) -> {
            String stdin = switch (expected) {
                case "HYBRID_RRF" -> "1\n" + choice + "\ny\n\n\n\n";
                case "DENSE_ONLY" -> "1\n" + choice + "\n\n\n\n";
                default -> "1\n" + choice + "\n\n\n";
            };
            CommandCapture interactive = runOfficialBenchmarkCommand(stdin, summary);
            assertEquals(expected, interactive.request().getRetrievalConfiguration(), choice);
            assertTrue(interactive.output().contains("[1] HYBRID_RRF (Dense + BM25)"));
            assertTrue(interactive.output().contains("[2] DENSE_ONLY (Vector search only)"));
            assertTrue(interactive.output().contains("[3] SPARSE_ONLY (BM25 keyword search only)"));
            assertFalse(interactive.output().contains("Enter retrieval strategy ["));
            if ("SPARSE_ONLY".equals(expected)) {
                assertFalse(interactive.output().contains("Select heuristic ranking mode:"));
                assertEquals("LEGACY", interactive.request().getHeuristicRankingMode());
                assertTrue(interactive.output().contains("ranking=LEGACY"));
            } else {
                assertTrue(interactive.output().contains("Select heuristic ranking mode:"));
                assertEquals("STRUCTURED", interactive.request().getHeuristicRankingMode());
            }

            CommandCapture flag = runBenchmarkCommand(List.of("repo", "--strategy", choice), "", summary);
            assertEquals(expected, flag.request().getRetrievalConfiguration(), choice);
            assertEquals("javaparser-graph-rag", flag.request().getSuiteName());
            assertFalse(flag.output().contains("Select retrieval strategy:"));
        });
        assertEquals("EXPLAIN_CLASS", runBenchmarkCommand(List.of("repo", "--mode", "explain_class"), "", summary)
                .request().getRetrievalConfiguration());
    }

    @Test
    void invalidSelectionsWarnAndUseDefaults() {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setHasGroundTruth(false);
        CommandCapture interactive = runOfficialBenchmarkCommand("9\ninvalid\n\n\n\n", summary);
        assertEquals("javaparser-graph-rag", interactive.request().getSuiteName());
        assertEquals("HYBRID_RRF", interactive.request().getRetrievalConfiguration());
        assertTrue(interactive.output().contains("Invalid repository selection '9'"));
        assertTrue(interactive.output().contains("Invalid retrieval strategy 'invalid'"));
        CommandCapture flag = runBenchmarkCommand(List.of("repo", "--strategy", "99"), "", summary);
        assertEquals("HYBRID_RRF", flag.request().getRetrievalConfiguration());
        assertTrue(flag.output().contains("Invalid retrieval strategy '99'"));
        CommandCapture missing = runBenchmarkCommand(List.of("repo", "--strategy", "--suite", "javaparser-graph-rag"), "", summary);
        assertEquals("javaparser-graph-rag", missing.request().getSuiteName());
        assertEquals("HYBRID_RRF", missing.request().getRetrievalConfiguration());
        assertTrue(missing.output().contains("Missing retrieval strategy"));
    }

    @Test
    void rendersV2CutoffMetricsAndLegacyUnavailableValues() {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setHasGroundTruth(true);
        summary.setCutoffMetrics(Map.of(
                5, new CutoffMetricsDTO(0.9, 0.7, 0.4, 0.6, 0.8, 0.1234, 0.75, 0.2345, 0.3456),
                20, new CutoffMetricsDTO(1.0, 0.8, 0.2, 0.6, 0.9, 0.4321, 0.95, 0.5432, 0.6543)));
        String output = runBenchmarkCommand(List.of("repo", "--suite", "javaparser-graph-rag"), "", summary).output();
        assertTrue(metricRow(output, "MAP@K").contains("0.1234"));
        assertTrue(metricRow(output, "MAP@K").contains("0.4321"));
        assertTrue(metricRow(output, "Answer-only Hit Rate").contains("75.0%"));
        assertTrue(metricRow(output, "Answer-only Hit Rate").contains("95.0%"));
        assertTrue(metricRow(output, "Answer-only MRR").contains("0.2345"));
        assertTrue(metricRow(output, "Answer-only MRR").contains("0.5432"));
        assertTrue(metricRow(output, "Answer-only NDCG").contains("0.3456"));
        assertTrue(metricRow(output, "Answer-only NDCG").contains("0.6543"));
        assertTrue(metricRow(output, "MAP@K").contains("N/A"));

        assertTrue(output.contains("@50"));
        assertTrue(output.contains("Anchor-only MRR"));

        BenchmarkSummaryDTO legacy = new BenchmarkSummaryDTO();
        legacy.setHasGroundTruth(true);
        legacy.setHitRateAt5(1.0);
        String legacyOutput = runBenchmarkCommand(List.of("repo", "--suite", "javaparser-graph-rag"), "", legacy).output();
        for (String metric : List.of("MAP@K", "Answer-only Hit Rate", "Answer-only MRR", "Answer-only NDCG")) {
            assertEquals(6, metricRow(legacyOutput, metric).split("N/A", -1).length - 1, metric);
        }
    }

    @Test
    void benchmarkHelpListsV2SuitesAndHybridDefault() {
        BenchmarkCommand command = new BenchmarkCommand(null, context, consoleUI, new Scanner(""));
        HelpCommand help = new HelpCommand(new CommandDispatcher(List.of(command), consoleUI), consoleUI);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream original = System.out;
        try {
            System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
            assertEquals(CommandResult.SUCCESS, command.execute(List.of("--help")));
            assertEquals(CommandResult.SUCCESS, help.execute(List.of()));
        } finally {
            System.setOut(original);
        }
        String text = output.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("benchmark --ablation"));
        assertTrue(text.contains("benchmark --list-suites"));
        assertTrue(text.contains("astra-control-path-complete-v2"));
        assertTrue(text.contains("--list-suites, --suites"));
        assertTrue(text.contains("graph-impact"));
        assertTrue(text.contains("ranking-mode"));
        assertTrue(text.contains("full-matrix"));
        assertTrue(text.contains("custom"));
        assertTrue(text.contains("--verify / --no-verify"));
        assertTrue(text.contains("--analyze / --no-analyze"));
        assertTrue(text.contains("--power"));
        assertTrue(text.contains("--cache-mode"));
        assertTrue(text.contains("--repeats"));
        assertTrue(text.contains("--output-dir"));
        assertTrue(text.contains("Examples:"));
        assertFalse(text.contains("benchmark ablation"));
        assertFalse(text.contains("benchmark verify"));
        assertFalse(text.contains("benchmark analyze"));
        assertFalse(text.contains("benchmark power"));
        assertFalse(text.contains("--matched-budget"));
    }

    private static String metricRow(String output, String label) {
        return output.lines().filter(line -> line.contains("│ " + label)).findFirst().orElseThrow();
    }

    private record CommandCapture(BenchmarkRequest request, String output) {}

    private static ApiClient officialJavaParserClient(AtomicReference<BenchmarkRequest> captured, String status) {
        return new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("jp-local");
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setTotalChunks(50);
                dto.setEnrichmentStatus(status);
                dto.setSourceLocation("https://github.com/javaparser/javaparser.git");
                dto.setSourceType("GIT");
                return dto;
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                captured.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(30);
                summary.setSuccessfulQueries(30);
                return new BenchmarkResponse(request.getRepositoryName(), request.getSuiteName(),
                        request.getRetrievalConfiguration(), request.getTopK(), summary, List.of());
            }
        };
    }

    private CommandCapture runOfficialBenchmarkCommand(String stdin, BenchmarkSummaryDTO summary) {
        AtomicReference<BenchmarkRequest> request = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("jp-local");
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setEnrichmentStatus("READY");
                dto.setSourceLocation("https://github.com/javaparser/javaparser.git");
                dto.setSourceType("GIT");
                return dto;
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest value) {
                request.set(value);
                return new BenchmarkResponse(value.getRepositoryName(), value.getSuiteName(),
                        value.getRetrievalConfiguration(), value.getTopK(), summary, List.of());
            }
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream original = System.out;
        try {
            System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
            BenchmarkCommand command = new BenchmarkCommand(client, context, consoleUI, new Scanner(stdin));
            assertEquals(CommandResult.SUCCESS, command.execute(List.of()));
        } finally {
            System.setOut(original);
        }
        assertNotNull(request.get());
        return new CommandCapture(request.get(), output.toString(StandardCharsets.UTF_8));
    }

    private CommandCapture runBenchmarkCommand(List<String> args, String stdin, BenchmarkSummaryDTO summary) {
        AtomicReference<BenchmarkRequest> request = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest value) {
                request.set(value);
                return new BenchmarkResponse(value.getRepositoryName(), value.getSuiteName(),
                        value.getRetrievalConfiguration(), value.getTopK(), summary, List.of());
            }
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream original = System.out;
        try {
            System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
            BenchmarkCommand command = new BenchmarkCommand(client, context, consoleUI, new Scanner(stdin));
            assertEquals(CommandResult.SUCCESS, command.execute(args));
        } finally {
            System.setOut(original);
        }
        assertNotNull(request.get());
        return new CommandCapture(request.get(), output.toString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("PROVENANCE_MISSING shows Stage 1 re-index guidance instead of inline enrich while keeping no-graph available")
    void testProvenanceMissingShowsReindexGuidanceAndAllowsNoGraph() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        AtomicReference<String> enrichedRepo = new AtomicReference<>();

        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setTotalChunks(50);
                dto.setEnrichmentStatus("PROVENANCE_MISSING");
                return dto;
            }

            @Override
            public EnrichResponse enrichRepository(String repositoryId, EnrichRequest request) {
                enrichedRepo.set(repositoryId);
                return new EnrichResponse(repositoryId, "READY", "s1", "cs1", "g1", 10, 20, 30, 100L, "OK");
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                captured.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(1);
                summary.setSuccessfulQueries(1);
                return new BenchmarkResponse(request.getRepositoryName(), "javaparser-graph-rag", "HYBRID_RRF", 5, summary, List.of());
            }
        };

        PrintStream origOut = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));

            // Case 1: User requests Graph RAG ('y') on PROVENANCE_MISSING and declines confirmation -> must show Stage 1 re-index guidance
            String inputYes = String.join("\n", "HYBRID_RRF", "y", "") + "\n";
            BenchmarkCommand cmdYes = new BenchmarkCommand(mockClient, context, consoleUI,
                    new Scanner(new ByteArrayInputStream(inputYes.getBytes(StandardCharsets.UTF_8))));
            assertEquals(CommandResult.SUCCESS, cmdYes.execute(List.of("repo-pm")));
            assertNull(enrichedRepo.get(), "PROVENANCE_MISSING must not trigger inline enrich");
            assertNull(captured.get(), "Benchmark should not proceed with Graph RAG when provenance is missing");
            String outYes = baos.toString(StandardCharsets.UTF_8);
            assertTrue(outYes.contains("PROVENANCE_MISSING"));
            assertTrue(outYes.contains("Re-index Stage 1 with 'index <path_or_url> repo-pm'"));
            assertTrue(outYes.contains("--no-graph"));
            assertFalse(outYes.contains("Run 'enrich repo-pm' now before benchmarking?"));

            // Case 2: User chooses 'n' -> proceeds cleanly with graphEnabled=false (no-graph)
            baos.reset();
            String inputNoGraph = String.join("\n", "HYBRID_RRF", "n", "", "") + "\n";
            BenchmarkCommand cmdNoGraph = new BenchmarkCommand(mockClient, context, consoleUI,
                    new Scanner(new ByteArrayInputStream(inputNoGraph.getBytes(StandardCharsets.UTF_8))));
            assertEquals(CommandResult.SUCCESS, cmdNoGraph.execute(List.of("repo-pm")));
            assertNotNull(captured.get());
            assertEquals(Boolean.FALSE, captured.get().getGraphEnabled());
            assertNull(enrichedRepo.get());
        } finally {
            System.setOut(origOut);
        }
    }

    @Test
    @DisplayName("ApiClient uses separate configurable timeout for compareAblation while preserving benchmarkTimeout")
    void testApiClientSeparateAblationTimeout() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/api/benchmark/run", exchange -> {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] resp = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            server.createContext("/api/benchmark/ablation/compare", exchange -> {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] resp = "{\"export\":{\"directory\":\"runs/ablation\",\"executionOrder\":0,\"files\":0},\"rows\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ApiClient defaultClient = new ApiClient(baseUrl);
            assertEquals(java.time.Duration.ofMinutes(30), defaultClient.getAblationTimeout());

            ApiClient client = new ApiClient(
                    baseUrl,
                    java.time.Duration.ofSeconds(5),
                    java.time.Duration.ofMinutes(25),
                    java.time.Duration.ofMillis(80),
                    java.time.Duration.ofMinutes(30),
                    java.time.Duration.ofMinutes(25),
                    java.time.Duration.ofSeconds(5));
            assertEquals(java.time.Duration.ofSeconds(5), client.getAblationTimeout());

            BenchmarkRequest benchReq = new BenchmarkRequest("repo", "javaparser-graph-rag", 5, "HYBRID_RRF", false);
            ApiException timeoutEx = assertThrows(ApiException.class, () -> client.runBenchmark(benchReq));
            assertTrue(timeoutEx.getMessage().contains("timed out"), timeoutEx.getMessage());

            var ablationReq = new com.shravan.astra.dto.request.AblationRequest(
                    "repo", "unit", null, "A6,A9", null, 1, 1L, null, null, null, null, null, null, null, null);
            var ablationResp = client.compareAblation(ablationReq);
            assertNotNull(ablationResp);
            assertNotNull(ablationResp.export());
            assertEquals("runs/ablation", ablationResp.export().directory());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Fresh user with no official benchmark repos sees onboarding guidance and can run custom questions on own repo")
    void testFreshUserFallbackToCustomRepoAndQuestions() {
        AtomicReference<BenchmarkRequest> capturedRequest = new AtomicReference<>();

        // Case 1: Zero repositories indexed at all -> prints clear onboarding instructions and aborts
        ApiClient emptyClient = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of();
            }
        };
        String emptyOut = outputOf(new BenchmarkCommand(emptyClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream("4\n".getBytes(StandardCharsets.UTF_8)))));
        assertTrue(emptyOut.contains("No repositories are indexed yet."));
        assertTrue(emptyOut.contains("index <path_or_url> <repoId>"));

        // Case 2: User has their own repo indexed (not JavaParser/Resilience4j/Ghidra).
        // Selecting unindexed [1] JavaParser suggests 'index ... javaparser' and offers fallback [y/N] -> 'y' enters custom questions flow.
        context.setCurrentRepository("my-spring-app");
        ApiClient customRepoClient = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("my-spring-app");
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setTotalChunks(240);
                dto.setEnrichmentStatus("READY");
                dto.setSourceLocation("/workspace/my-spring-app");
                dto.setSourceType("LOCAL");
                return dto;
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                capturedRequest.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(request.getQuestions().size());
                summary.setSuccessfulQueries(request.getQuestions().size());
                summary.setHasGroundTruth(false);
                return new BenchmarkResponse(request.getRepositoryName(), "custom",
                        request.getRetrievalConfiguration(), request.getTopK(), summary, List.of());
            }
        };

        String simulatedInput = String.join("\n",
                "1",                             // Pick unindexed [1] JavaParser
                "y",                             // Confirm fallback to own indexed repository
                "",                              // Default active repo [1] my-spring-app
                "1",                             // [1] Custom questions
                "How does AuthFilter validate JWTs?",
                "",                              // End custom questions
                "1",                             // HYBRID_RRF
                "y",                             // Graph RAG ON
                "15",                            // topK
                "n"                              // Advanced options = N
        ) + "\n";

        String out = outputOf(new BenchmarkCommand(customRepoClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(simulatedInput.getBytes(StandardCharsets.UTF_8)))));

        assertNotNull(capturedRequest.get());
        assertEquals("my-spring-app", capturedRequest.get().getRepositoryName());
        assertEquals(List.of("How does AuthFilter validate JWTs?"), capturedRequest.get().getQuestions());
        assertEquals(15, capturedRequest.get().getTopK());
        assertEquals("HYBRID_RRF", capturedRequest.get().getRetrievalConfiguration());
        assertEquals(Boolean.TRUE, capturedRequest.get().getGraphEnabled());
        assertEquals("STRUCTURED", capturedRequest.get().getHeuristicRankingMode());
        assertTrue(out.contains("index https://github.com/javaparser/javaparser.git javaparser"));
        assertTrue(out.replaceAll("\u001B\\[[;\\d]*m", "").contains("[4] Custom repository & questions"));
        assertTrue(out.contains("Suite: Custom questions (1 question)"));
        assertTrue(out.contains("suite=custom (1q)"));

        // Case 3: Hitting Enter immediately when no official repo is indexed defaults straight to [4] Custom repository & questions
        capturedRequest.set(null);
        String defaultToCustomInput = String.join("\n",
                "",                              // Default option -> [4] Custom repository & questions
                "1",                             // Select my-spring-app
                "",                              // Default mode -> [1] Custom questions
                "Where are orders persisted?",
                "",                              // End custom questions
                "",                              // HYBRID_RRF
                "n",                             // Graph OFF
                "",                              // Top-K 50
                ""                               // Advanced = N
        ) + "\n";
        outputOf(new BenchmarkCommand(customRepoClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(defaultToCustomInput.getBytes(StandardCharsets.UTF_8)))));
        assertNotNull(capturedRequest.get());
        assertEquals("my-spring-app", capturedRequest.get().getRepositoryName());
        assertEquals(List.of("Where are orders persisted?"), capturedRequest.get().getQuestions());
        assertEquals(50, capturedRequest.get().getTopK());
        assertEquals(Boolean.FALSE, capturedRequest.get().getGraphEnabled());
    }

    @Test
    @DisplayName("Official picker displays compact graph counts, Selected line shows exact comma-formatted counts, and missing counts degrade cleanly")
    void testInteractivePickerAndSelectedLineDisplayGraphCounts() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        Map<String, RepositoryStatsDTO> statsMap = new java.util.LinkedHashMap<>();

        RepositoryStatsDTO ghidraStats = new RepositoryStatsDTO();
        ghidraStats.setEnrichmentStatus("DEGRADED");
        ghidraStats.setSourceLocation("https://github.com/NationalSecurityAgency/ghidra.git");
        ghidraStats.setSourceType("GIT");
        ghidraStats.setCommitSha("5cf2bde999");
        ghidraStats.setGraphNodeCount(306355L);
        ghidraStats.setGraphEdgeCount(1497276L);
        statsMap.put("ghidra", ghidraStats);

        RepositoryStatsDTO jpStatsNoCounts = new RepositoryStatsDTO();
        jpStatsNoCounts.setEnrichmentStatus("ABSENT");
        jpStatsNoCounts.setSourceLocation("https://github.com/javaparser/javaparser.git");
        jpStatsNoCounts.setSourceType("GIT");
        statsMap.put("jp-no-counts", jpStatsNoCounts);

        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("ghidra", "jp-no-counts");
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                return statsMap.get(repositoryId);
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                captured.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(30);
                summary.setSuccessfulQueries(30);
                return new BenchmarkResponse(request.getRepositoryName(), request.getSuiteName(),
                        request.getRetrievalConfiguration(), request.getTopK(), summary, List.of());
            }
        };

        String simulatedInput = String.join("\n",
                "3",          // [3] Ghidra
                "1",          // HYBRID_RRF
                "",           // Use Graph RAG default Y
                "50",         // Top-K
                "n"           // Advanced = N
        ) + "\n";

        String out = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(simulatedInput.getBytes(StandardCharsets.UTF_8)))));
        String plain = out.replaceAll("\u001B\\[[;\\d]*m", "");

        assertNotNull(captured.get());
        assertEquals("ghidra", captured.get().getRepositoryName());
        assertTrue(plain.contains("[graph: DEGRADED | 306.4K nodes, 1.5M edges | @5cf2bde]"), plain);
        assertTrue(plain.contains("Selected: Ghidra (local index: ghidra, graph: DEGRADED, 306,355 nodes, 1,497,276 edges)"), plain);
        assertTrue(plain.contains("-> jp-no-counts [graph: ABSENT]"), plain);
        assertFalse(plain.contains("null"), plain);
    }

    @Test
    @DisplayName("Direct heuristic ranking mode prompt appears for HYBRID_RRF and DENSE_ONLY and skips for SPARSE_ONLY")
    void testDirectHeuristicRankingModePromptForHybridDenseAndSkippedForSparse() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient mockClient = officialJavaParserClient(captured, "READY");

        // 1. HYBRID_RRF: prompts directly, selecting [2] sends LEGACY
        String hybridLegacyOut = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(
                        String.join("\n", "1", "1", "y", "50", "2", "n").getBytes(StandardCharsets.UTF_8)))));
        assertEquals("HYBRID_RRF", captured.get().getRetrievalConfiguration());
        assertEquals("LEGACY", captured.get().getHeuristicRankingMode());
        assertTrue(hybridLegacyOut.contains("[1] STRUCTURED (default - provenance & structural evidence)"));
        assertTrue(hybridLegacyOut.contains("[2] LEGACY (historical baseline)"));
        assertTrue(hybridLegacyOut.contains("ranking=LEGACY"));

        // 2. DENSE_ONLY: prompts directly, Enter defaults to STRUCTURED, and [2] sends LEGACY
        String denseDefaultOut = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(
                        String.join("\n", "1", "2", "50", "", "n").getBytes(StandardCharsets.UTF_8)))));
        assertEquals("DENSE_ONLY", captured.get().getRetrievalConfiguration());
        assertEquals("STRUCTURED", captured.get().getHeuristicRankingMode());
        assertTrue(denseDefaultOut.contains("Select heuristic ranking mode:"));
        assertTrue(denseDefaultOut.contains("ranking=STRUCTURED"));

        outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(
                        String.join("\n", "1", "2", "50", "2", "n").getBytes(StandardCharsets.UTF_8)))));
        assertEquals("DENSE_ONLY", captured.get().getRetrievalConfiguration());
        assertEquals("LEGACY", captured.get().getHeuristicRankingMode());

        // 3. SPARSE_ONLY: skips heuristic ranking mode prompt entirely and sets ranking=LEGACY
        String sparseOut = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                new Scanner(new ByteArrayInputStream(
                        String.join("\n", "1", "3", "50", "n").getBytes(StandardCharsets.UTF_8)))));
        assertEquals("SPARSE_ONLY", captured.get().getRetrievalConfiguration());
        assertEquals("LEGACY", captured.get().getHeuristicRankingMode());
        assertFalse(sparseOut.contains("Select heuristic ranking mode:"));
        assertTrue(sparseOut.contains("ranking=LEGACY"));
    }

    @Test
    @DisplayName("Selecting SPARSE_ONLY allows only LEGACY ranking and never falls back to STRUCTURED across interactive and CLI invocations")
    void testSparseOptionEnforcesLegacyOnlyWithNoStructuredFallback() {
        AtomicReference<BenchmarkRequest> captured = new AtomicReference<>();
        ApiClient mockClient = officialJavaParserClient(captured, "READY");

        // 1. Interactive SPARSE_ONLY across all accepted strategy inputs: defaults cleanly to LEGACY with no STRUCTURED option/fallback
        for (String sparseChoice : List.of("3", "SPARSE_ONLY", "sparse")) {
            captured.set(null);
            String out = outputOf(new BenchmarkCommand(mockClient, context, consoleUI,
                    new Scanner(new ByteArrayInputStream(
                            String.join("\n", "1", sparseChoice, "", "").getBytes(StandardCharsets.UTF_8)))));
            assertNotNull(captured.get());
            assertEquals("SPARSE_ONLY", captured.get().getRetrievalConfiguration());
            assertEquals("LEGACY", captured.get().getHeuristicRankingMode(),
                    "SPARSE_ONLY must always use LEGACY for choice '" + sparseChoice + "'");
            assertNotEquals("STRUCTURED", captured.get().getHeuristicRankingMode());
            assertFalse(out.contains("Select heuristic ranking mode:"));
            assertFalse(out.contains("STRUCTURED"),
                    "Interactive SPARSE_ONLY output must not advertise or fall back to STRUCTURED");
            assertTrue(out.contains("ranking=LEGACY"));
        }

        // 2. Non-interactive CLI '--strategy SPARSE_ONLY' (without --ranking-mode) -> explicitly sets LEGACY instead of null/server STRUCTURED
        captured.set(null);
        CommandResult cliRes = new BenchmarkCommand(mockClient, context, consoleUI, new Scanner(""))
                .execute(List.of("jp-local", "--strategy", "sparse"));
        assertEquals(CommandResult.SUCCESS, cliRes);
        assertEquals("SPARSE_ONLY", captured.get().getRetrievalConfiguration());
        assertEquals("LEGACY", captured.get().getHeuristicRankingMode());

        // 3. Passing '--strategy SPARSE_ONLY --ranking-mode STRUCTURED' -> warns and overrides to LEGACY (never sends STRUCTURED)
        captured.set(null);
        String warnOut = outputOf(
                new BenchmarkCommand(mockClient, context, consoleUI, new Scanner("")),
                "jp-local", "--strategy", "SPARSE_ONLY", "--ranking-mode", "STRUCTURED");
        assertEquals("SPARSE_ONLY", captured.get().getRetrievalConfiguration());
        assertEquals("LEGACY", captured.get().getHeuristicRankingMode());
        assertTrue(warnOut.contains("not applicable to SPARSE_ONLY; using LEGACY"));
    }

    @Test
    @DisplayName("CLI lists, selects, auto-binds, and validates astra-control-path-complete-v2 cleanly")
    void v2ControlSuiteCliDiscoverySelectionAndValidation(@TempDir Path tempDir) throws Exception {
        AtomicReference<BenchmarkRequest> capturedBench = new AtomicReference<>();
        AtomicReference<AblationRequest> capturedAblation = new AtomicReference<>();
        ApiClient mockClient = new ApiClient("http://localhost:8080") {
            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setEnrichmentStatus("READY");
                dto.setSourceLocation("https://github.com/shravan606756/ASTra.git");
                dto.setSourceType("GIT");
                return dto;
            }

            @Override
            public BenchmarkResponse runBenchmark(BenchmarkRequest request) {
                capturedBench.set(request);
                BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
                summary.setTotalQueries(18);
                summary.setSuccessfulQueries(18);
                return new BenchmarkResponse(request.getRepositoryName(), request.getSuiteName(),
                        request.getRetrievalConfiguration(), request.getTopK(), summary, List.of());
            }

            @Override
            public AblationComparison compareAblation(AblationRequest request) {
                capturedAblation.set(request);
                return new AblationComparison(new Export(tempDir.resolve("astra-v2").toString(), 1, 2), List.of());
            }
        };

        // 1. --list-suites renders table with astra-control-path-complete-v2 and all v1 suites
        String listOut = stripAnsi(outputOf(new BenchmarkCommand(null, context, consoleUI, new Scanner("")), "--list-suites"));
        assertTrue(listOut.contains("BUILT-IN BENCHMARK SUITES"), listOut);
        assertTrue(listOut.contains("astra-control-path-complete-v2"), listOut);
        assertTrue(listOut.contains("astra-control-path-complete-v2.json"), listOut);
        assertTrue(listOut.contains("2.1.0"), listOut);
        assertTrue(listOut.contains("18"), listOut);
        assertTrue(listOut.contains("javaparser-graph-rag"), listOut);

        String listAliasOut = stripAnsi(outputOf(new BenchmarkCommand(null, context, consoleUI, new Scanner("")), "--ablation", "--suites"));
        assertTrue(listAliasOut.contains("astra-control-path-complete-v2"), listAliasOut);

        // 2. Standard benchmark with --suite astra-control-path-complete-v2 and auto-binding for repo 'astra'
        BenchmarkCommand stdCmd = new BenchmarkCommand(mockClient, context, consoleUI, new Scanner(""));
        assertEquals(CommandResult.SUCCESS, stdCmd.execute(List.of("astra", "--suite", "astra-control-path-complete-v2")));
        assertEquals("astra-control-path-complete-v2", capturedBench.get().getSuiteName());

        capturedBench.set(null);
        assertEquals(CommandResult.SUCCESS, stdCmd.execute(List.of("astra", "--top-k", "20")));
        assertEquals("astra-control-path-complete-v2", capturedBench.get().getSuiteName());

        // 3. Ablation with explicit --suite astra-control-path-complete-v2 and paired A6,A9 graph-impact
        ByteArrayOutputStream ablationBytes = new ByteArrayOutputStream();
        PrintStream orig = System.out;
        CommandResult ablResult;
        try {
            System.setOut(new PrintStream(ablationBytes, true, StandardCharsets.UTF_8));
            ablResult = stdCmd.execute(List.of(
                    "--ablation", "--repo", "astra", "--suite", "astra-control-path-complete-v2",
                    "--preset", "graph-impact", "--top-k", "50", "--no-verify", "--no-analyze"));
        } finally {
            System.setOut(orig);
        }
        assertEquals(CommandResult.SUCCESS, ablResult);
        assertEquals("astra", capturedAblation.get().repositoryId());
        assertEquals("astra-control-path-complete-v2", capturedAblation.get().suiteName());
        assertNull(capturedAblation.get().datasetPath());
        String ablText = stripAnsi(ablationBytes.toString(StandardCharsets.UTF_8));
        assertTrue(ablText.contains("suite=astra-control-path-complete-v2.json"), ablText);
        assertTrue(ablText.contains("Reproducible command: benchmark --ablation --repo astra --suite astra-control-path-complete-v2 --preset graph-impact --top-k 50 --no-verify --no-analyze"), ablText);

        // 4. Ablation with --dataset astra-control-path-complete-v2 or omitted suite on repo 'astra-local' binds built-in suite
        capturedAblation.set(null);
        assertEquals(CommandResult.SUCCESS, stdCmd.execute(List.of(
                "--ablation", "--repo", "astra-local", "--dataset", "astra-control-path-complete-v2",
                "--preset", "graph-impact", "--no-verify", "--no-analyze")));
        assertEquals("astra-control-path-complete-v2", capturedAblation.get().suiteName());
        assertNull(capturedAblation.get().datasetPath());

        capturedAblation.set(null);
        assertEquals(CommandResult.SUCCESS, stdCmd.execute(List.of(
                "--ablation", "--repo", "astra-local", "--preset", "graph-impact", "--no-verify", "--no-analyze")));
        assertEquals("astra-control-path-complete-v2", capturedAblation.get().suiteName());

        // Existing regular local file without .json suffix stays in datasetPath for upload instead of suite alias conversion
        Path noExtLocalFile = Files.createTempFile(Path.of("").toAbsolutePath(), ".tmp-dataset-upload-", "");
        String noExtName = noExtLocalFile.getFileName().toString();
        try {
            Files.writeString(noExtLocalFile, "{}", StandardCharsets.UTF_8);
            capturedAblation.set(null);
            assertEquals(CommandResult.SUCCESS, stdCmd.execute(List.of(
                    "--ablation", "--repo", "astra", "--dataset", noExtName,
                    "--preset", "graph-impact", "--no-verify", "--no-analyze")));
            assertNull(capturedAblation.get().suiteName());
            assertEquals(noExtName, capturedAblation.get().datasetPath());
        } finally {
            Files.deleteIfExists(noExtLocalFile);
        }

        // 5. Unknown built-in suite returns ERROR and reports available suites cleanly
        ByteArrayOutputStream errOut = new ByteArrayOutputStream();
        PrintStream origErr = System.out;
        CommandResult unknownStd;
        CommandResult unknownAbl;
        try {
            System.setOut(new PrintStream(errOut, true, StandardCharsets.UTF_8));
            unknownStd = stdCmd.execute(List.of("astra", "--suite", "nonexistent-v99"));
            unknownAbl = stdCmd.execute(List.of("--ablation", "--repo", "astra", "--suite", "nonexistent-v99"));
        } finally {
            System.setOut(origErr);
        }
        assertEquals(CommandResult.ERROR, unknownStd);
        assertEquals(CommandResult.ERROR, unknownAbl);
        String errText = stripAnsi(errOut.toString(StandardCharsets.UTF_8));
        assertTrue(errText.contains("Unknown benchmark suite 'nonexistent-v99'"), errText);
        assertTrue(errText.contains("astra-control-path-complete-v2"), errText);
    }
}
