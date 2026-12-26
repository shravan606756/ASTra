package com.shravan.astra.cli.ui;

import com.shravan.astra.dto.response.CallLookupResponse;
import com.shravan.astra.dto.response.ChatResponse;
import com.shravan.astra.dto.response.ChunkResponse;
import com.shravan.astra.dto.response.GroupedSourceResponse;
import com.shravan.astra.dto.response.RepositoryStatsDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests verifying CLI rendering of chat responses, consolidated grouped source headers,
 * line ranges, fallback formatting, and attribution counts in {@link ConsoleUI}.
 */
class ConsoleUITest {

    private final ConsoleUI consoleUI = new ConsoleUI();
    private final ByteArrayOutputStream outContent = new ByteArrayOutputStream();
    private PrintStream originalOut;

    @BeforeEach
    void setUp() {
        originalOut = System.out;
        System.setOut(new PrintStream(outContent));
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
    }

    @Test
    @DisplayName("printChatResponse displays consolidated file source headers with chunk counts and combined line ranges")
    void testPrintChatResponse_groupedSources() {
        GroupedSourceResponse g1 = new GroupedSourceResponse();
        g1.setFilePath("src/OrderService.java");
        g1.setClassName("OrderService");
        g1.setLineRanges(List.of("10-25", "40-65"));

        GroupedSourceResponse g2 = new GroupedSourceResponse();
        g2.setFilePath("src/PaymentService.java");
        g2.setClassName("PaymentService");
        g2.setLineRanges(List.of("1-50"));

        ChatResponse response = new ChatResponse("What is the order workflow?", "Here is the explanation.", List.of());
        response.setGroupedSources(List.of(g1, g2));
        response.setSuppliedChunkCount(3);
        response.setRetrievedChunkCount(8);

        consoleUI.printChatResponse(response);

        String output = outContent.toString();
        assertTrue(output.contains("Sources (3 chunks supplied / 8 chunks retrieved)"), "Must display attribution chunk count in header");
        assertTrue(output.contains("OrderService.java (lines 10-25, 40-65)"), "Must display consolidated file and line ranges");
        assertTrue(output.contains("PaymentService.java (lines 1-50)"), "Must display payment service line range");
    }

    @Test
    @DisplayName("printChatResponse renders files without line range suffix when lineRanges is null or empty")
    void testPrintChatResponse_groupedSources_nullAndEmptyLineRanges() {
        GroupedSourceResponse g1 = new GroupedSourceResponse();
        g1.setFilePath("src/OrderService.java");
        g1.setClassName("OrderService");
        g1.setLineRanges(null);

        GroupedSourceResponse g2 = new GroupedSourceResponse();
        g2.setFilePath("src/PaymentService.java");
        g2.setClassName("PaymentService");
        g2.setLineRanges(List.of());

        ChatResponse response = new ChatResponse("Query", "Answer", List.of());
        response.setGroupedSources(List.of(g1, g2));
        response.setSuppliedChunkCount(2);
        response.setRetrievedChunkCount(4);

        consoleUI.printChatResponse(response);

        String output = outContent.toString();
        assertTrue(output.contains("Sources (2 chunks supplied / 4 chunks retrieved)"));
        assertTrue(output.contains("OrderService.java"));
        assertFalse(output.contains("OrderService.java (lines"));
        assertTrue(output.contains("PaymentService.java"));
        assertFalse(output.contains("PaymentService.java (lines"));
    }

    @Test
    @DisplayName("printChatResponse renders class name or package summary when file path is blank")
    void testPrintChatResponse_groupedSources_blankFilePaths() {
        GroupedSourceResponse gWithClass = new GroupedSourceResponse();
        gWithClass.setFilePath("   ");
        gWithClass.setClassName("OrderService");
        gWithClass.setLineRanges(List.of("10-20"));

        GroupedSourceResponse gWithoutClass = new GroupedSourceResponse();
        gWithoutClass.setFilePath("");
        gWithoutClass.setClassName(null);
        gWithoutClass.setLineRanges(null);

        ChatResponse response = new ChatResponse("Query", "Answer", List.of());
        response.setGroupedSources(List.of(gWithClass, gWithoutClass));

        consoleUI.printChatResponse(response);

        String output = outContent.toString();
        assertTrue(output.contains("OrderService (lines 10-20)"), "Must fallback to class name when file path is blank");
        assertTrue(output.contains("unknown package (package summary)"), "Must label missing package cleanly without Package Summary (lines 1-1)");
        assertFalse(output.contains("Package Summary"));
        assertFalse(output.contains("lines 1-1"));
    }

    @Test
    @DisplayName("printChatResponse renders numbered cited file and package sources with full paths, symbols, and compact uncited count")
    void testPrintChatResponse_citedFileAndPackageSources() {
        GroupedSourceResponse citedFile = new GroupedSourceResponse();
        citedFile.setSourceType("FILE");
        citedFile.setFilePath("src/main/java/com/shravan/backup/BackupServiceImpl.java");
        citedFile.setClassName("BackupServiceImpl");
        citedFile.setLineRanges(List.of("42-78", "80-110"));
        citedFile.setSymbols(List.of("createBackup", "restoreBackup", "verifyChecksum", "cleanup"));
        citedFile.setCitationIndex(1);

        GroupedSourceResponse citedPackage = new GroupedSourceResponse();
        citedPackage.setSourceType("PACKAGE");
        citedPackage.setPackageName("com.shravan.resilientdb_engine.backup.strategy");
        citedPackage.setFilePath("");
        citedPackage.setLineRanges(List.of());
        citedPackage.setCitationIndex(2);

        GroupedSourceResponse uncited = new GroupedSourceResponse();
        uncited.setSourceType("FILE");
        uncited.setFilePath("src/main/java/com/shravan/backup/Helper.java");
        uncited.setChunks(List.of(
                new ChunkResponse("CLASS", "repo-1", "com.shravan.backup", "Helper", "Helper", "", "src/main/java/com/shravan/backup/Helper.java", 1, 10, ""),
                new ChunkResponse("METHOD", "repo-1", "com.shravan.backup", "Helper", "run", "", "src/main/java/com/shravan/backup/Helper.java", 12, 20, "")
        ));

        ChatResponse response = new ChatResponse("Explain backup", "Backups run here [1] using strategies [2].", List.of());
        response.setGroupedSources(List.of(citedPackage, uncited, citedFile));
        response.setSuppliedChunkCount(4);
        response.setRetrievedChunkCount(10);

        consoleUI.printChatResponse(response);

        String output = outContent.toString();
        int idx1 = output.indexOf("[1] src/main/java/com/shravan/backup/BackupServiceImpl.java (lines 42-78, 80-110) — createBackup, restoreBackup, verifyChecksum, +1 more");
        int idx2 = output.indexOf("[2] com.shravan.resilientdb_engine.backup.strategy (package summary)");
        assertTrue(idx1 >= 0, "Expected numbered repo-relative file entry with lines and capped symbols, got:\n" + output);
        assertTrue(idx2 >= 0, "Expected numbered package entry without lines 1-1, got:\n" + output);
        assertTrue(idx1 < idx2, "Cited sources must be ordered by citationIndex ascending");
        assertTrue(output.contains("(+2 additional context chunks supplied)"), "Must summarize uncited chunks compactly");
        assertFalse(output.contains("Helper.java"), "Uncited files must not be dumped individually when cited sources exist");
        assertFalse(output.contains("Package Summary"));
        assertFalse(output.contains("lines 1-1"));
    }

    @Test
    @DisplayName("printChatResponse falls back to context-supplied header when no inline citations exist")
    void testPrintChatResponse_noCitationsFallback() {
        GroupedSourceResponse pkg = new GroupedSourceResponse();
        pkg.setSourceType("PACKAGE");
        pkg.setPackageName("com.example.core");
        pkg.setFilePath("");
        pkg.setLineRanges(List.of());

        GroupedSourceResponse file = new GroupedSourceResponse();
        file.setSourceType("FILE");
        file.setFilePath("src/main/java/com/example/core/Engine.java");
        file.setLineRanges(List.of("10-40"));
        file.setSymbols(List.of("start"));

        ChatResponse response = new ChatResponse("Query", "Answer without citations", List.of());
        response.setGroupedSources(List.of(pkg, file));

        consoleUI.printChatResponse(response);

        String output = outContent.toString();
        assertTrue(output.contains("Sources (context supplied)"));
        assertTrue(output.contains("com.example.core (package summary)"));
        assertTrue(output.contains("src/main/java/com/example/core/Engine.java (lines 10-40) — start"));
        assertFalse(output.contains("Package Summary"));
        assertFalse(output.contains("lines 1-1"));
    }

    @Test
    @DisplayName("printChatResponse displays unadorned Sources header when attribution counts are missing")
    void testPrintChatResponse_groupedSources_missingAttributionCounts() {
        GroupedSourceResponse g = new GroupedSourceResponse();
        g.setFilePath("src/OrderService.java");
        g.setClassName("OrderService");
        g.setLineRanges(List.of("1-10"));

        ChatResponse response = new ChatResponse("Query", "Answer", List.of());
        response.setGroupedSources(List.of(g));
        response.setSuppliedChunkCount(null);
        response.setRetrievedChunkCount(null);

        consoleUI.printChatResponse(response);

        String output = outContent.toString();
        assertTrue(output.contains("Sources"));
        assertFalse(output.contains("chunks supplied"), "Must not display chunk count template when counts are missing");
        assertTrue(output.contains("OrderService.java (lines 1-10)"));
    }

    @Test
    @DisplayName("printChatResponse gracefully falls back to flat sources when groupedSources is empty")
    void testPrintChatResponse_flatSourcesFallback() {
        ChunkResponse chunk = new ChunkResponse("METHOD", "repo-1", "com.example", "OrderService",
                "createOrder", "createOrder()", "src/OrderService.java", 15, 30, "code");

        ChatResponse response = new ChatResponse("Query", "Answer", List.of(chunk));

        consoleUI.printChatResponse(response);

        String output = outContent.toString();
        assertTrue(output.contains("Sources"));
        assertTrue(output.contains("OrderService.java:15"));
    }

    @Test
    @DisplayName("printChatResponse displays chunk counts with flat sources fallback when counts are present")
    void testPrintChatResponse_flatSourcesWithChunkCounts() {
        ChunkResponse chunk = new ChunkResponse("METHOD", "repo-1", "com.example", "OrderService",
                "createOrder", "createOrder()", "src/OrderService.java", 15, 30, "code");

        ChatResponse response = new ChatResponse("Query", "Answer", List.of(chunk));
        response.setSuppliedChunkCount(1);
        response.setRetrievedChunkCount(5);

        consoleUI.printChatResponse(response);

        String output = outContent.toString();
        assertTrue(output.contains("Sources (1 chunks supplied / 5 chunks retrieved)"));
        assertTrue(output.contains("OrderService.java:15"));
    }

    @Test
    @DisplayName("printStats shows Index Status, Stage 2 Enrichment, and enrich tip for ABSENT/FAILED repos")
    void testPrintStats_displaysEnrichmentStatusAndTip() {
        RepositoryStatsDTO absent = new RepositoryStatsDTO(1, 2, 0, 0, 0, 1, 1, 5, 0, 10, "A", "m", 400L);
        absent.setEnrichmentStatus("ABSENT");
        consoleUI.printStats("repo-stage1", absent);

        String absentOut = outContent.toString();
        assertTrue(absentOut.contains("Index Status"));
        assertTrue(absentOut.contains("CONSISTENT"));
        assertTrue(absentOut.contains("Stage 2 Enrichment"));
        assertTrue(absentOut.contains("ABSENT"));
        assertTrue(absentOut.contains("Tip: Run 'enrich repo-stage1' to build call-site and code-graph indexes."));

        outContent.reset();
        RepositoryStatsDTO ready = new RepositoryStatsDTO(1, 2, 0, 0, 0, 1, 1, 5, 0, 10, "A", "m", 400L);
        ready.setEnrichmentStatus("READY");
        consoleUI.printStats("repo-ready", ready);
        String readyOut = outContent.toString();
        assertTrue(readyOut.contains("READY"));
        assertFalse(readyOut.contains("Tip: Run 'enrich"));
    }

    @Test
    @DisplayName("printCallsChatResponse handles ENRICHMENT_REQUIRED with single warning and enrich tip")
    void testPrintCallsChatResponse_enrichmentRequired() {
        String msg = "Call-site index has not been built for repository 'repo-1'. Run structural enrichment first.";
        CallLookupResponse lookup = new CallLookupResponse();
        lookup.setRepositoryId("repo-1");
        lookup.setTarget("foo");
        lookup.setNormalizedTarget("foo");
        lookup.setTargetKind("METHOD_NAME");
        lookup.setStatus("ENRICHMENT_REQUIRED");
        lookup.setStatusMessage(msg);

        ChatResponse response = new ChatResponse("calls foo", msg, List.of());
        response.setCallLookup(lookup);

        consoleUI.printChatResponse(response);

        String out = outContent.toString();
        int firstIdx = out.indexOf(msg);
        assertTrue(firstIdx >= 0, "Expected ENRICHMENT_REQUIRED message");
        assertEquals(-1, out.indexOf(msg, firstIdx + 1), "Must not print message twice via Summary");
        assertTrue(out.contains("Tip: Run 'enrich repo-1' to enable call-site lookup."));
    }
}

