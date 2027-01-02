package com.shravan.astra.model.benchmark;

import com.shravan.astra.dto.response.RepositoryStatsDTO;
import com.shravan.astra.model.benchmark.BenchmarkSuiteCatalog.BuiltInSuiteSummary;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BenchmarkSuiteCatalogTest {

    @Test
    void discoversBuiltInSuitesResolvesSelectorsAndMatchesWorkspaceRepos() {
        List<BuiltInSuiteSummary> suites = BenchmarkSuiteCatalog.builtInSuites();
        assertEquals(List.of("astra-control-path-complete-v2", "ghidra-graph-rag", "javaparser-graph-rag",
                        "resilience4j-graph-rag"),
                suites.stream().map(BuiltInSuiteSummary::suiteName).toList());

        BuiltInSuiteSummary v2 = suites.stream()
                .filter(s -> "astra-control-path-complete-v2".equals(s.suiteName()))
                .findFirst().orElseThrow();
        assertEquals("astra-control-path-complete-v2.json", v2.suiteFile());
        assertEquals("2.1.0", v2.version());
        assertEquals("astra", v2.defaultRepositoryId());
        assertEquals(18, v2.queryCount());
        assertNull(v2.sourceRevision());

        assertTrue(BenchmarkSuiteCatalog.findSuite("astra-control-path-complete-v2").isPresent());
        assertTrue(BenchmarkSuiteCatalog.findSuite("ASTRA-CONTROL-PATH-COMPLETE-V2.json").isPresent());
        assertEquals("resilience4j-graph-rag",
                BenchmarkSuiteCatalog.findSuite("resilience4j").orElseThrow().suiteName());
        assertTrue(BenchmarkSuiteCatalog.findSuite("javaparser").isPresent());
        assertTrue(BenchmarkSuiteCatalog.findSuite("nonexistent-v99").isEmpty());
        assertTrue(BenchmarkSuiteCatalog.findSuite("  ").isEmpty());

        assertFalse(BenchmarkSuiteCatalog.isDatasetPath(null));
        assertFalse(BenchmarkSuiteCatalog.isDatasetPath("   "));
        assertFalse(BenchmarkSuiteCatalog.isDatasetPath("astra-control-path-complete-v2"));
        assertFalse(BenchmarkSuiteCatalog.isDatasetPath("astra-control-path-complete-v2.json"));
        assertTrue(BenchmarkSuiteCatalog.isDatasetPath("suites/custom.json"));
        assertTrue(BenchmarkSuiteCatalog.isDatasetPath("custom-suite.json"));

        assertEquals("astra-control-path-complete-v2",
                BenchmarkSuiteCatalog.matchBuiltInSuiteForRepository("astra", null).orElseThrow().suiteName());
        RepositoryStatsDTO astraRemote = new RepositoryStatsDTO();
        astraRemote.setSourceLocation("https://github.com/shravan606756/ASTra.git");
        assertEquals("astra-control-path-complete-v2",
                BenchmarkSuiteCatalog.matchBuiltInSuiteForRepository("astra-local", astraRemote)
                        .orElseThrow().suiteName());
        RepositoryStatsDTO jpRemote = new RepositoryStatsDTO();
        jpRemote.setSourceLocation("https://github.com/javaparser/javaparser.git");
        assertTrue(BenchmarkSuiteCatalog.matchBuiltInSuiteForRepository("jp-local", jpRemote).isEmpty());
    }
}
