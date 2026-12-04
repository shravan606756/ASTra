package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.client.ApiException;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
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
        return new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return repos;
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
    @DisplayName("Exact repository ID switches active repository")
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
}
