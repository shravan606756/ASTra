package com.shravan.jcode_intelligence.cli.commands;

import com.shravan.jcode_intelligence.cli.client.ApiClient;
import com.shravan.jcode_intelligence.cli.shell.CommandResult;
import com.shravan.jcode_intelligence.cli.shell.ShellContext;
import com.shravan.jcode_intelligence.cli.ui.ConsoleUI;
import com.shravan.jcode_intelligence.dto.response.RepositoryStatsDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StatsCommandTest {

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
    @DisplayName("Falls back to active ShellContext repository when args are omitted")
    void testStatsUsesActiveContextRepository() {
        context.setCurrentRepository("repo-active");
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                assertEquals("repo-active", repositoryId);
                RepositoryStatsDTO dto = new RepositoryStatsDTO(2, 5, 1, 0, 0, 3, 2, 10, 0, 23, "Main", "run", 1200L);
                dto.setEnrichmentStatus("ABSENT");
                return dto;
            }
        };

        StatsCommand cmd = new StatsCommand(client, consoleUI, context);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of()));

        String out = outContent.toString();
        assertTrue(out.contains("repo-active"));
        assertTrue(out.contains("Stage 2 Enrichment"));
        assertTrue(out.contains("ABSENT"));
        assertTrue(out.contains("Tip: Run 'enrich repo-active' to build call-site and code-graph indexes."));
    }

    @Test
    @DisplayName("Prints usage when no repository argument or active ShellContext is set")
    void testStatsMissingRepoAndContextPrintsUsage() {
        StatsCommand cmd = new StatsCommand(new ApiClient("http://localhost:8080"), consoleUI, context);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of()));
        assertTrue(outContent.toString().contains("Usage: stats [repositoryId]"));
    }
}
