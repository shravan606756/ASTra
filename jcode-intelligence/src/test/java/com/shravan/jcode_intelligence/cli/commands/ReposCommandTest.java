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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ReposCommandTest {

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
    @DisplayName("Default repos listing performs single listRepositories call and marks active repo")
    void testDefaultReposSingleCall() {
        context.setCurrentRepository("repo-b");
        AtomicInteger statsCalls = new AtomicInteger();

        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("repo-a", "repo-b");
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                statsCalls.incrementAndGet();
                return new RepositoryStatsDTO();
            }
        };

        ReposCommand cmd = new ReposCommand(client, consoleUI, context);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of()));

        assertEquals(0, statsCalls.get());
        String out = outContent.toString();
        assertTrue(out.contains("repo-a"));
        assertTrue(out.contains("repo-b"));
        assertTrue(out.contains("*"));
    }

    @Test
    @DisplayName("repos --status displays per-repo chunk count and enrichment status with graceful fallback")
    void testReposStatusFlag() {
        context.setCurrentRepository("repo-a");
        ApiClient client = new ApiClient("http://localhost:8080") {
            @Override
            public List<String> listRepositories() {
                return List.of("repo-a", "repo-b");
            }

            @Override
            public RepositoryStatsDTO getRepositoryStats(String repositoryId) {
                if ("repo-b".equals(repositoryId)) {
                    throw new RuntimeException("transient failure");
                }
                RepositoryStatsDTO dto = new RepositoryStatsDTO();
                dto.setTotalChunks(42);
                dto.setEnrichmentStatus("READY");
                return dto;
            }
        };

        ReposCommand cmd = new ReposCommand(client, consoleUI, context);
        assertEquals(CommandResult.SUCCESS, cmd.execute(List.of("--status")));

        String out = outContent.toString();
        assertTrue(out.contains("Enrichment"));
        assertTrue(out.contains("42"));
        assertTrue(out.contains("READY"));
        assertTrue(out.contains("UNKNOWN"));
    }
}
