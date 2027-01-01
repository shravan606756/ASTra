package com.shravan.astra.model.benchmark;

import com.shravan.astra.dto.response.RepositoryStatsDTO;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry.MatchedLocalIndex;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry.MatchedLocalIndex.MatchSource;
import com.shravan.astra.model.benchmark.OfficialBenchmarkRegistry.OfficialBenchmarkSuite;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OfficialBenchmarkRegistryTest {

    @Test
    void loadsDynamicQuestionCountsAndPinnedRevisionsFromClasspathSuites() {
        List<OfficialBenchmarkSuite> suites = OfficialBenchmarkRegistry.officialSuites();
        assertEquals(3, suites.size());

        OfficialBenchmarkSuite jp = suites.get(0);
        assertEquals("JavaParser", jp.displayName());
        assertEquals("javaparser/javaparser", jp.gitSlug());
        assertEquals("javaparser-graph-rag.json", jp.suiteFile());
        assertEquals("javaparser-graph-rag", jp.suiteName());
        assertEquals(30, jp.questionCount());
        assertNotNull(jp.pinnedRevision());
        assertFalse(jp.pinnedRevision().isBlank());

        OfficialBenchmarkSuite r4j = suites.get(1);
        assertEquals("Resilience4j", r4j.displayName());
        assertEquals("resilience4j/resilience4j", r4j.gitSlug());
        assertEquals("resilience4j-graph-rag.json", r4j.suiteFile());
        assertEquals("resilience4j-graph-rag", r4j.suiteName());
        assertEquals(30, r4j.questionCount());
        assertNotNull(r4j.pinnedRevision());
        assertFalse(r4j.pinnedRevision().isBlank());

        OfficialBenchmarkSuite ghidra = suites.get(2);
        assertEquals("Ghidra", ghidra.displayName());
        assertEquals("NationalSecurityAgency/ghidra", ghidra.gitSlug());
        assertEquals("ghidra-graph-rag.json", ghidra.suiteFile());
        assertEquals("ghidra-graph-rag", ghidra.suiteName());
        assertEquals(30, ghidra.questionCount());
        assertNotNull(ghidra.pinnedRevision());
        assertFalse(ghidra.pinnedRevision().isBlank());
    }

    @Test
    void normalizesHttpsSshAndScpGitSlugs() {
        assertEquals("javaparser/javaparser",
                OfficialBenchmarkRegistry.normalizeGitSlug("https://github.com/javaparser/javaparser.git"));
        assertEquals("nationalsecurityagency/ghidra",
                OfficialBenchmarkRegistry.normalizeGitSlug("git@github.com:NationalSecurityAgency/ghidra.git"));
        assertEquals("resilience4j/resilience4j",
                OfficialBenchmarkRegistry.normalizeGitSlug("ssh://git@github.com/resilience4j/resilience4j.git/"));
        assertEquals("javaparser/javaparser",
                OfficialBenchmarkRegistry.normalizeGitSlug("javaparser/javaparser"));
        assertNull(OfficialBenchmarkRegistry.normalizeGitSlug("/tmp/local-checkout/jp"));
    }

    @Test
    void matchesByGitSlugFirstThenPinnedRevisionAndRejectsRawIndexNamePrefixFalsePositives() {
        List<OfficialBenchmarkSuite> suites = OfficialBenchmarkRegistry.officialSuites();
        OfficialBenchmarkSuite jp = suites.get(0);
        OfficialBenchmarkSuite r4j = suites.get(1);
        OfficialBenchmarkSuite ghidra = suites.get(2);

        RepositoryStatsDTO jpSlugMatch = stats("jpAftGraphImpl", 12000, "READY",
                "https://github.com/javaparser/javaparser.git", "deadbeef");
        RepositoryStatsDTO jpShaMatch = stats("local-jp-copy", 12000, "ABSENT",
                "/Users/dev/src/custom-folder", jp.pinnedRevision());
        RepositoryStatsDTO r4jMultiA = stats("r4j-main", 4500, "READY",
                "git@github.com:resilience4j/resilience4j.git", r4j.pinnedRevision());
        RepositoryStatsDTO r4jMultiB = stats("resilience4j-eval", 4500, "FAILED",
                "https://github.com/resilience4j/resilience4j", "1234567890");
        // Deliberately named like Ghidra but with an unrelated remote URL and SHA -> must NOT match
        RepositoryStatsDTO misleadingName = stats("ghidra-fork-experiment", 900, "READY",
                "https://github.com/someone/unrelated-repo.git", "000000000000");

        Map<String, RepositoryStatsDTO> indexed = new LinkedHashMap<>();
        indexed.put("jpAftGraphImpl", jpSlugMatch);
        indexed.put("local-jp-copy", jpShaMatch);
        indexed.put("r4j-main", r4jMultiA);
        indexed.put("resilience4j-eval", r4jMultiB);
        indexed.put("ghidra-fork-experiment", misleadingName);

        Map<OfficialBenchmarkSuite, List<MatchedLocalIndex>> matched =
                OfficialBenchmarkRegistry.matchRepositories(suites, indexed);

        List<MatchedLocalIndex> jpMatches = matched.get(jp);
        assertEquals(2, jpMatches.size());
        assertEquals("jpAftGraphImpl", jpMatches.get(0).repositoryId());
        assertEquals(MatchSource.REMOTE_SLUG, jpMatches.get(0).matchSource());
        assertEquals("local-jp-copy", jpMatches.get(1).repositoryId());
        assertEquals(MatchSource.REVISION_SHA, jpMatches.get(1).matchSource());

        List<MatchedLocalIndex> r4jMatches = matched.get(r4j);
        assertEquals(2, r4jMatches.size());
        assertEquals("r4j-main", r4jMatches.get(0).repositoryId());
        assertEquals("resilience4j-eval", r4jMatches.get(1).repositoryId());

        assertTrue(matched.get(ghidra).isEmpty(),
                "Index name prefixes without matching slug or pinned revision must not match Ghidra");
    }

    @Test
    void matchesRepositorySlugOrDirectoryHandlesRemotesAndLocalPathsWithoutFalsePositives() {
        assertTrue(OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(
                "https://github.com/shravan606756/ASTra.git", "astra"));
        assertTrue(OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(
                "git@github.com:org/ASTra.git", "astra"));
        assertTrue(OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(
                "/home/user/Projects/ASTra/", "astra"));
        assertTrue(OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(
                "C:\\workspace\\ASTra", "astra"));

        assertFalse(OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(
                "https://github.com/javaparser/javaparser.git", "astra"));
        assertFalse(OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(
                "/home/user/Projects/ASTra-fork", "astra"));
        assertFalse(OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(".", "astra"));
        assertFalse(OfficialBenchmarkRegistry.matchesRepositorySlugOrDirectory(null, "astra"));
    }

    private static RepositoryStatsDTO stats(String repoId, int totalChunks, String enrichmentStatus,
                                            String sourceLocation, String commitSha) {
        RepositoryStatsDTO dto = new RepositoryStatsDTO();
        dto.setTotalChunks(totalChunks);
        dto.setEnrichmentStatus(enrichmentStatus);
        dto.setSourceLocation(sourceLocation);
        dto.setSourceType("GIT");
        dto.setCommitSha(commitSha);
        return dto;
    }
}
