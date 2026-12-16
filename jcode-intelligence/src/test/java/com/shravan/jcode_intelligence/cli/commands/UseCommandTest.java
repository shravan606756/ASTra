package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class UseCommandTest {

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

    private ApiClient stubClient(List<String> repos) {
        return stubClient(repos, repos == null ? Set.of() : Set.copyOf(repos));
    }

    private ApiClient stubClient(List<String> repos, Set<String> usableRepos) {
        return new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return repos;
            }

            @Override
            public boolean hasUsableIndex(String repositoryId) {
                return usableRepos.contains(repositoryId);
            }
        };
    }

    @Test
    @DisplayName("Command metadata is properly defined")
    void testCommandMetadata() {
        UseCommand cmd = new UseCommand(stubClient(List.of()), context, consoleUI);
        assertEquals("use", cmd.name());
        assertFalse(cmd.description().isBlank());
    }

    @Test
    @DisplayName("No arguments reports current selection without querying backend")
    void testNoArgsPreservesBehavior() {
        AtomicInteger calls = new AtomicInteger();
        ApiClient countingClient = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                calls.incrementAndGet();
                return List.of("resi1");
            }

            @Override
            public boolean hasUsableIndex(String repositoryId) {
                calls.incrementAndGet();
                return true;
            }
        };
        UseCommand cmd = new UseCommand(countingClient, context, consoleUI);

        CommandResult first = cmd.execute(List.of());
        assertEquals(CommandResult.SUCCESS, first);
        assertNull(context.getCurrentRepository());
        assertTrue(outContent.toString().contains("No repository selected."));

        outContent.reset();
        context.setCurrentRepository("resi1");
        CommandResult second = cmd.execute(List.of());
        assertEquals(CommandResult.SUCCESS, second);
        assertEquals("resi1", context.getCurrentRepository());
        assertTrue(outContent.toString().contains("Current repository: resi1"));
        assertEquals(0, calls.get());
    }

    @Test
    @DisplayName("Exact repository ID switches active repository only when usable")
    void testValidExactRepositoryIdSwitches() {
        UseCommand cmd = new UseCommand(stubClient(List.of("resi1", "javaparser")), context, consoleUI);

        CommandResult result = cmd.execute(List.of("resi1"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("resi1", context.getCurrentRepository());
        assertTrue(outContent.toString().contains("Switched to repository: resi1"));
    }

    @Test
    @DisplayName("Typo res1 suggests unambiguous match resi1 and preserves current repository")
    void testTypoSuggestsUnambiguousMatchAndKeepsCurrentSelection() {
        context.setCurrentRepository("javaparser");
        UseCommand cmd = new UseCommand(stubClient(List.of("resi1", "javaparser")), context, consoleUI);

        CommandResult result = cmd.execute(List.of("res1"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("javaparser", context.getCurrentRepository());
        String output = outContent.toString();
        assertTrue(output.contains("Repository 'res1' is not indexed."));
        assertTrue(output.contains("Did you mean 'resi1'?"));
        assertTrue(output.contains("Run 'repos' to see available repository IDs."));
    }

    @Test
    @DisplayName("Adjacent transposition typo suggests unambiguous match with rolling-row OSA distance")
    void testTranspositionTypoSuggestsMatch() {
        context.setCurrentRepository("javaparser");
        UseCommand cmd = new UseCommand(stubClient(List.of("resi1", "javaparser")), context, consoleUI);

        CommandResult result = cmd.execute(List.of("rsei1"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("javaparser", context.getCurrentRepository());
        assertTrue(outContent.toString().contains("Did you mean 'resi1'?"));
    }

    @Test
    @DisplayName("Ambiguous close matches do not guess and point user to repos")
    void testAmbiguousMatchDoesNotSuggestAndKeepsCurrentSelection() {
        context.setCurrentRepository("resi1");
        UseCommand cmd = new UseCommand(stubClient(List.of("resi1", "resi2")), context, consoleUI);

        CommandResult result = cmd.execute(List.of("resi"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("resi1", context.getCurrentRepository());
        String output = outContent.toString();
        assertTrue(output.contains("Repository 'resi' is not indexed."));
        assertFalse(output.contains("Did you mean"));
        assertTrue(output.contains("Run 'repos' to see available repository IDs."));
    }

    @Test
    @DisplayName("Unknown repository ID with no close match points to repos and keeps current selection")
    void testNoClearMatchPointsToReposAndKeepsCurrentSelection() {
        context.setCurrentRepository("resi1");
        UseCommand cmd = new UseCommand(stubClient(List.of("resi1", "javaparser")), context, consoleUI);

        CommandResult result = cmd.execute(List.of("completely-unrelated"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("resi1", context.getCurrentRepository());
        String output = outContent.toString();
        assertTrue(output.contains("Repository 'completely-unrelated' is not indexed."));
        assertFalse(output.contains("Did you mean"));
        assertTrue(output.contains("Run 'repos' to see available repository IDs."));
    }

    @Test
    @DisplayName("Backend unavailable reports verification failure without claiming repository is unindexed")
    void testBackendUnavailableKeepsSelectionAndDoesNotSayUnindexed() {
        context.setCurrentRepository("resi1");
        ApiClient failingClient = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                throw new ApiException("Backend is unavailable (Connection refused).");
            }
        };
        UseCommand cmd = new UseCommand(failingClient, context, consoleUI);

        CommandResult result = cmd.execute(List.of("res1"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("resi1", context.getCurrentRepository());
        String output = outContent.toString();
        assertTrue(output.contains("Could not verify repository 'res1'"));
        assertTrue(output.contains("Backend is unavailable"));
        assertFalse(output.toLowerCase().contains("not indexed"));
        assertFalse(output.toLowerCase().contains("unindexed"));
    }

    @Test
    @DisplayName("Null backend repository list keeps selection and reports verification failure")
    void testNullRepositoryListKeepsSelection() {
        context.setCurrentRepository("resi1");
        UseCommand cmd = new UseCommand(stubClient(null), context, consoleUI);

        CommandResult result = cmd.execute(List.of("res1"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("resi1", context.getCurrentRepository());
        String output = outContent.toString();
        assertTrue(output.contains("Could not verify repository 'res1'"));
        assertFalse(output.toLowerCase().contains("not indexed"));
    }

    @Test
    @DisplayName("Mixed-type backend list is rejected safely without throwing ClassCastException and keeps selection")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void testMixedTypeRepositoryListRejectedSafely() {
        context.setCurrentRepository("resi1");
        ApiClient mixedClient = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return (List) Arrays.asList("resi1", 42);
            }

            @Override
            public boolean hasUsableIndex(String repositoryId) {
                return true;
            }
        };
        UseCommand cmd = new UseCommand(mixedClient, context, consoleUI);

        CommandResult result = assertDoesNotThrow(() -> cmd.execute(List.of("resi1")));
        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("resi1", context.getCurrentRepository());
        assertTrue(outContent.toString().contains("backend returned an invalid response"));
    }

    @Test
    @DisplayName("ApiClient rejects mixed-type JSON array from HTTP endpoint and UseCommand preserves selection")
    void testApiClientRejectsMixedTypeJsonArrayFromHttpServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/api/v1/repositories", exchange -> {
                byte[] body = "[\"resi1\", 123]".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ApiClient realClient = new ApiClient(baseUrl);

            context.setCurrentRepository("resi1");
            UseCommand cmd = new UseCommand(realClient, context, consoleUI);
            CommandResult result = cmd.execute(List.of("javaparser"));

            assertEquals(CommandResult.SUCCESS, result);
            assertEquals("resi1", context.getCurrentRepository());
            assertTrue(outContent.toString().contains("Could not verify repository 'javaparser'"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Repository ID in list without usable index (e.g. failed/inconsistent index) is rejected and selection stays unchanged")
    void testUnusableListedRepositoryRejectedAndKeepsCurrentSelection() {
        context.setCurrentRepository("resi1");
        UseCommand cmd = new UseCommand(
                stubClient(List.of("resi1", "broken-repo"), Set.of("resi1")),
                context,
                consoleUI
        );

        CommandResult result = cmd.execute(List.of("broken-repo"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("resi1", context.getCurrentRepository());
        assertTrue(outContent.toString().contains("does not have a usable index"));
    }

    @Test
    @DisplayName("Failure during authoritative usability check reports verification error without claiming unindexed")
    void testUsabilityCheckFailurePreservesSelection() {
        context.setCurrentRepository("resi1");
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("resi1", "javaparser");
            }

            @Override
            public boolean hasUsableIndex(String repositoryId) {
                throw new ApiException("Backend usability endpoint timed out.");
            }
        };
        UseCommand cmd = new UseCommand(client, context, consoleUI);

        CommandResult result = cmd.execute(List.of("javaparser"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("resi1", context.getCurrentRepository());
        String output = outContent.toString();
        assertTrue(output.contains("Could not verify repository 'javaparser'"));
        assertFalse(output.toLowerCase().contains("not indexed"));
    }

    @Test
    @DisplayName("Suggestion matching skips overlong input and oversized candidate sets while still warning cleanly")
    void testSuggestionBoundsPreserveWarningAndSelection() {
        context.setCurrentRepository("resi1");

        String hugeInput = "r".repeat(UseCommand.MAX_SUGGESTION_INPUT_LENGTH + 10);
        UseCommand smallListCmd = new UseCommand(stubClient(List.of("resi1", "javaparser")), context, consoleUI);
        assertEquals(CommandResult.SUCCESS, smallListCmd.execute(List.of(hugeInput)));
        assertEquals("resi1", context.getCurrentRepository());
        assertTrue(outContent.toString().contains("is not indexed."));
        assertFalse(outContent.toString().contains("Did you mean"));

        outContent.reset();
        List<String> oversizedList = new ArrayList<>(UseCommand.MAX_SUGGESTION_CANDIDATE_COUNT + 5);
        oversizedList.add("resi1");
        for (int i = 0; i < UseCommand.MAX_SUGGESTION_CANDIDATE_COUNT + 4; i++) {
            oversizedList.add("repo-" + i);
        }
        UseCommand bigListCmd = new UseCommand(stubClient(oversizedList), context, consoleUI);
        assertEquals(CommandResult.SUCCESS, bigListCmd.execute(List.of("res1")));
        assertEquals("resi1", context.getCurrentRepository());
        assertTrue(outContent.toString().contains("Repository 'res1' is not indexed."));
        assertFalse(outContent.toString().contains("Did you mean"));
    }

    @Test
    @DisplayName("Switching to usable repository prints Stage 2 enrichment notice when status is ABSENT or FAILED")
    void testSwitchToUnenrichedRepositoryPrintsNotice() {
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("repo-stage1", "repo-ready");
            }

            @Override
            public boolean hasUsableIndex(String repositoryId) {
                return true;
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setTotalChunks(20);
                dto.setEnrichmentStatus("repo-stage1".equals(repositoryId) ? "ABSENT" : "READY");
                return dto;
            }
        };

        UseCommand cmd = new UseCommand(client, context, consoleUI);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("repo-stage1")));
        assertEquals("repo-stage1", context.getCurrentRepository());
        String outStage1 = outContent.toString();
        assertTrue(outStage1.contains("Switched to repository: repo-stage1"));
        assertTrue(outStage1.contains("Stage 2 structural enrichment is ABSENT"));
        assertTrue(outStage1.contains("run 'enrich repo-stage1'"));

        outContent.reset();
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("repo-ready")));
        assertEquals("repo-ready", context.getCurrentRepository());
        assertFalse(outContent.toString().contains("Stage 2 structural enrichment is"));
    }
}
