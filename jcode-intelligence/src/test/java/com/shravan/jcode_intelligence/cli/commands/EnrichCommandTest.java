package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandParser;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ParsedCommand;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.dto.request.EnrichRequest;
import com.shravan.jcode_intelligence.dto.response.EnrichResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class EnrichCommandTest {

    private ShellContext context;
    private ConsoleUI consoleUI;
    private ByteArrayOutputStream outContent;
    private PrintStream originalOut;

    @BeforeEach
    void setUp() {
        context = new ShellContext();
        consoleUI = new ConsoleUI();
        outContent = new ByteArrayOutputStream();
        originalOut = System.out;
        System.setOut(new PrintStream(outContent));
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
    }

    @Test
    @DisplayName("Falls back to ShellContext repository and renders READY metrics table and generation IDs")
    void testActiveRepoFallbackAndReadyOutput() {
        context.setCurrentRepository("javaparser");
        AtomicReference<String> seenRepo = new AtomicReference<>();
        AtomicReference<EnrichRequest> seenReq = new AtomicReference<>();

        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public EnrichResponse enrichRepository(String repositoryId, EnrichRequest request) {
                seenRepo.set(repositoryId);
                seenReq.set(request);
                return new EnrichResponse(repositoryId, "READY", "s-1", "cs-1", "g-1", 120, 400, 950, 1450L, "OK");
            }
        };

        EnrichCommand cmd = new EnrichCommand(client, consoleUI, context);
        CommandResult result = cmd.execute(List.of());

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("javaparser", seenRepo.get());
        assertNull(seenReq.get().getProjectPath());
        String output = outContent.toString();
        assertTrue(output.contains("Structural enrichment ready!"));
        assertTrue(output.contains("READY"));
        assertTrue(output.contains("120"));
        assertTrue(output.contains("400"));
        assertTrue(output.contains("950"));
        assertTrue(output.contains("sparse=s-1, callSites=cs-1, graph=g-1"));
    }

    @Test
    @DisplayName("Parses explicit repositoryId and --path flag in any order and renders DEGRADED guidance")
    void testPathFlagOrderingAndDegradedOutput() {
        AtomicReference<String> seenRepo = new AtomicReference<>();
        AtomicReference<EnrichRequest> seenReq = new AtomicReference<>();

        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public EnrichResponse enrichRepository(String repositoryId, EnrichRequest request) {
                seenRepo.set(repositoryId);
                seenReq.set(request);
                return new EnrichResponse(repositoryId, "DEGRADED", "s-2", "cs-2", null, 55, 0, 0, 500L, "Graph skipped");
            }
        };

        EnrichCommand cmd = new EnrichCommand(client, consoleUI, context);
        CommandResult result = cmd.execute(List.of("--path", "/opt/repos/app", "my-app"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("my-app", seenRepo.get());
        assertEquals("/opt/repos/app", seenReq.get().getProjectPath());
        String output = outContent.toString();
        assertTrue(output.contains("DEGRADED"));
        assertTrue(output.contains("Graph skipped"));
        assertTrue(output.contains("calls"));
    }

    @Test
    @DisplayName("Maps 404, 409, and 422 ApiExceptions to actionable error guidance")
    void testMapsHttpErrorsToActionableGuidance() {
        int[] codes = {404, 409, 422};
        String[] expectedSnippets = {
                "is not indexed yet. Run 'index <path_or_url> repo-x' first.",
                "Enrichment blocked: Lock held",
                "Re-run with: enrich repo-x --path <local_project_path>"
        };

        for (int i = 0; i < codes.length; i++) {
            int code = codes[i];
            outContent.reset();
            ApiClient client = new ApiClient("http://localhost:8080") {
                @Override
                public EnrichResponse enrichRepository(String repositoryId, EnrichRequest request) {
                    throw new ApiException(code == 409 ? "Lock held" : "Backend failure", code);
                }
            };
            EnrichCommand cmd = new EnrichCommand(client, consoleUI, context);
            assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("repo-x")));
            assertTrue(outContent.toString().contains(expectedSnippets[i]),
                    "Expected snippet for HTTP " + code + " in: " + outContent);
        }

        // 409 with SOURCE_DRIFT_DETECTED & WORKSPACE_MISMATCH surface actionable re-index guidance
        outContent.reset();
        EnrichCommand driftCmd = new EnrichCommand(new ApiClient("http://localhost:8080") {
            @Override
            public EnrichResponse enrichRepository(String repositoryId, EnrichRequest request) {
                throw new ApiException("Local files edited", 409, "SOURCE_DRIFT_DETECTED");
            }
        }, consoleUI, context);
        assertEquals(CommandResult.SUCCESS, driftCmd.execute(List.of("repo-x")));
        assertTrue(outContent.toString().contains("Workspace modified since Stage 1 indexing for 'repo-x'. Re-run 'index' before 'enrich'."));

        outContent.reset();
        EnrichCommand mismatchCmd = new EnrichCommand(new ApiClient("http://localhost:8080") {
            @Override
            public EnrichResponse enrichRepository(String repositoryId, EnrichRequest request) {
                throw new ApiException("Wrong commit tree", 409, "WORKSPACE_MISMATCH");
            }
        }, consoleUI, context);
        assertEquals(CommandResult.SUCCESS, mismatchCmd.execute(List.of("repo-x")));
        assertTrue(outContent.toString().contains("Workspace mismatch for 'repo-x'"));
        assertTrue(outContent.toString().contains("Re-index Stage 1 to analyze different source."));
    }

    @Test
    @DisplayName("Missing repositoryId without active ShellContext prints usage error")
    void testMissingRepositoryPrintsUsage() {
        EnrichCommand cmd = new EnrichCommand(new ApiClient("http://localhost:8080"), consoleUI, context);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of()));
        assertTrue(outContent.toString().contains("Usage: enrich [repositoryId] [--path <projectPath>]"));
    }

    @Test
    @DisplayName("Raw shell input with quoted --path and --path= values passes path with spaces as a single argument")
    void testRawShellInputQuotedPathsWithSpaces() {
        AtomicReference<String> seenRepo = new AtomicReference<>();
        AtomicReference<EnrichRequest> seenReq = new AtomicReference<>();

        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public EnrichResponse enrichRepository(String repositoryId, EnrichRequest request) {
                seenRepo.set(repositoryId);
                seenReq.set(request);
                return new EnrichResponse(repositoryId, "READY", "s-1", "cs-1", "g-1", 10, 20, 30, 100L, "OK");
            }
        };

        CommandParser parser = new CommandParser();
        EnrichCommand cmd = new EnrichCommand(client, consoleUI, context);

        ParsedCommand parsedSeparate = parser.parse("enrich my-app --path \"/opt/my repos/app one\"");
        assertEquals("enrich", parsedSeparate.command());
        assertEquals(CommandResult.SUCCESS, cmd.execute(parsedSeparate.args()));
        assertEquals("my-app", seenRepo.get());
        assertEquals("/opt/my repos/app one", seenReq.get().getProjectPath());

        ParsedCommand parsedInline = parser.parse("enrich my-app --path=\"/opt/my repos/app two\"");
        assertEquals("enrich", parsedInline.command());
        assertEquals(CommandResult.SUCCESS, cmd.execute(parsedInline.args()));
        assertEquals("my-app", seenRepo.get());
        assertEquals("/opt/my repos/app two", seenReq.get().getProjectPath());

        ParsedCommand parsedUnquoted = parser.parse("enrich my-app --path=/opt/repos/plain");
        assertEquals("enrich", parsedUnquoted.command());
        assertEquals(CommandResult.SUCCESS, cmd.execute(parsedUnquoted.args()));
        assertEquals("my-app", seenRepo.get());
        assertEquals("/opt/repos/plain", seenReq.get().getProjectPath());
    }
}
