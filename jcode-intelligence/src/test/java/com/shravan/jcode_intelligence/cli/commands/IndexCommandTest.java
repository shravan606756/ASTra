package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.dto.request.IndexRequest;
import com.shravan.jcode_intelligence.dto.response.IndexResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class IndexCommandTest {

    private ConsoleUI consoleUI;
    private ByteArrayOutputStream outContent;
    private PrintStream originalOut;

    @BeforeEach
    void setUp() {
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
    @DisplayName("Parses --with-graph and --branch in arbitrary order and displays READY enrichment status")
    void testFlagParsingAnyOrderAndReadyStatus() {
        AtomicReference<IndexRequest> captured = new AtomicReference<>();
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public IndexResponse index(IndexRequest request) {
                captured.set(request);
                return new IndexResponse("SUCCESS", "OK", 250, "astra", "READY", "Enrichment built");
            }
        };

        IndexCommand cmd = new IndexCommand(client, consoleUI);
        CommandResult result = cmd.execute(List.of(
                "--with-graph", "--branch", "develop", "https://github.com/org/astra.git", "astra"));

        assertEquals(CommandResult.SUCCESS, result);
        assertEquals("https://github.com/org/astra.git", captured.get().getGitUrl());
        assertEquals("astra", captured.get().getRepositoryId());
        assertEquals("develop", captured.get().getBranch());
        assertTrue(captured.get().isIncludeGraph());
        String out = outContent.toString();
        assertTrue(out.contains("READY"));
        assertFalse(out.contains("Run 'enrich"));
    }

    @Test
    @DisplayName("Default Stage 1 indexing renders ABSENT (Stage 1) and prints enrich hint")
    void testStage1AbsentPrintsEnrichHint() {
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public IndexResponse index(IndexRequest request) {
                assertFalse(request.isIncludeGraph());
                return new IndexResponse("SUCCESS", "OK", 100, "local-repo");
            }
        };

        IndexCommand cmd = new IndexCommand(client, consoleUI);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("/tmp/proj", "local-repo")));
        String out = outContent.toString();
        assertTrue(out.contains("ABSENT (Stage 1)"));
        assertTrue(out.contains("Run 'enrich local-repo' to enable 'calls' and Graph RAG."));
    }

    @Test
    @DisplayName("Partial Stage 2 failure with --with-graph surfaces warning while keeping Stage 1 success")
    void testPartialStage2FailureWarning() {
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public IndexResponse index(IndexRequest request) {
                return new IndexResponse("SUCCESS", "OK", 100, "local-repo", "FAILED", "Parse timeout");
            }
        };

        IndexCommand cmd = new IndexCommand(client, consoleUI);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("/tmp/proj", "local-repo", "--with-graph")));
        String out = outContent.toString();
        assertTrue(out.contains("FAILED"));
        assertTrue(out.contains("Stage 1 indexed 100 chunks, but Stage 2 enrichment FAILED: Parse timeout"));
        assertTrue(out.contains("You can retry with 'enrich local-repo'."));
    }

    @Test
    @DisplayName("Missing path prints a single usage error without duplicate error bunnies")
    void testMissingArgsPrintsSingleErrorBunny() {
        IndexCommand cmd = new IndexCommand(new ApiClient("http://localhost:8080"), consoleUI);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of()));
        String out = outContent.toString();
        assertTrue(out.contains("Usage: index <path_or_url> [repositoryId] [--with-graph] [--branch <branch>]"));
        int firstBunny = out.indexOf("(\\_/)");
        assertTrue(firstBunny >= 0);
        assertEquals(-1, out.indexOf("(\\_/)", firstBunny + 1), "Must render only one error bunny");
    }
}
