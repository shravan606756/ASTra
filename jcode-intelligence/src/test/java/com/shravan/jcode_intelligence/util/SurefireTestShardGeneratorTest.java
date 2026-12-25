package com.shravan.jcode_intelligence.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SurefireTestShardGeneratorTest {

    @TempDir
    Path tempDirectory;

    @Test
    void balancesByDurationDeterministicallyAndAssignsEachClassOnce() {
        List<SurefireTestShardGenerator.TestClass> testClasses = List.of(
                new SurefireTestShardGenerator.TestClass("example.F", 50),
                new SurefireTestShardGenerator.TestClass("example.C", 80),
                new SurefireTestShardGenerator.TestClass("example.A", 100),
                new SurefireTestShardGenerator.TestClass("example.E", 60),
                new SurefireTestShardGenerator.TestClass("example.B", 90),
                new SurefireTestShardGenerator.TestClass("example.D", 70));

        List<SurefireTestShardGenerator.Shard> shards =
                SurefireTestShardGenerator.balance(testClasses, 3);
        List<SurefireTestShardGenerator.Shard> reorderedShards =
                SurefireTestShardGenerator.balance(testClasses.reversed(), 3);

        assertEquals(shards, reorderedShards);
        assertEquals(List.of(150L, 150L, 150L),
                shards.stream().map(SurefireTestShardGenerator.Shard::estimatedDurationMillis).toList());
        assertEquals(testClasses.size(),
                shards.stream().mapToInt(shard -> shard.testClasses().size()).sum());
        assertEquals(Set.of("example.A", "example.B", "example.C", "example.D", "example.E", "example.F"),
                shards.stream()
                        .flatMap(shard -> shard.testClasses().stream())
                        .map(SurefireTestShardGenerator.TestClass::className)
                        .collect(Collectors.toSet()));
    }

    @Test
    void parsesHistoricalDurationsAndRejectsInvalidRows() {
        Map<String, Long> durations = SurefireTestShardGenerator.parseDurations(List.of(
                "# class name,duration in milliseconds",
                "example.SlowTest,31400",
                "",
                "example.FastTest,250"));

        assertEquals(Map.of("example.SlowTest", 31400L, "example.FastTest", 250L), durations);
        assertThrows(IllegalArgumentException.class,
                () -> SurefireTestShardGenerator.parseDurations(List.of("example.Test,-1")));
        assertThrows(IllegalArgumentException.class,
                () -> SurefireTestShardGenerator.parseDurations(List.of("example.Test,10", "example.Test,20")));
    }

    @Test
    void treatsMissingDurationHistoryAsOptional() throws Exception {
        assertEquals(Map.of(),
                SurefireTestShardGenerator.loadDurations(tempDirectory.resolve("missing.csv")));

        Path durationsFile = tempDirectory.resolve("durations.csv");
        Files.writeString(durationsFile, "example.Test,123\n");
        assertEquals(Map.of("example.Test", 123L),
                SurefireTestShardGenerator.loadDurations(durationsFile));
    }

    @Test
    void createsAnchoredEscapedSurefireRegexIncludePatternsForFullyQualifiedClassNames() {
        String pattern = SurefireTestShardGenerator.includePattern("com.example.FastTest");
        assertEquals("%regex[^com[/\\\\]example[/\\\\]FastTest\\.(?:class|java)$]", pattern);

        String regexBody = pattern.substring("%regex[".length(), pattern.length() - 1);
        Pattern compiled = Pattern.compile(regexBody);
        assertTrue(compiled.matcher("com/example/FastTest.class").matches());
        assertTrue(compiled.matcher("com\\example\\FastTest.class").matches());
        assertTrue(compiled.matcher("com/example/FastTest.java").matches());
        assertFalse(compiled.matcher("prefix/com/example/FastTest.class").matches());
        assertFalse(compiled.matcher("com/example/FastTest2.class").matches());
        assertFalse(compiled.matcher("comXexampleYFastTest.class").matches());
    }

    @Test
    void writesExplicitNoMatchPatternForEmptyShards() throws Exception {
        List<SurefireTestShardGenerator.Shard> shards = SurefireTestShardGenerator.balance(
                List.of(new SurefireTestShardGenerator.TestClass("com.example.OnlyTest", 500)), 3);

        Path outputDir = tempDirectory.resolve("shards");
        SurefireTestShardGenerator.writeIncludeFiles(shards, outputDir);

        assertEquals(List.of(SurefireTestShardGenerator.includePattern("com.example.OnlyTest")),
                Files.readAllLines(outputDir.resolve("shard-1.includes")));
        assertEquals(List.of(SurefireTestShardGenerator.EMPTY_SHARD_INCLUDE_PATTERN),
                Files.readAllLines(outputDir.resolve("shard-2.includes")));
        assertEquals(List.of(SurefireTestShardGenerator.EMPTY_SHARD_INCLUDE_PATTERN),
                Files.readAllLines(outputDir.resolve("shard-3.includes")));
        assertFalse(Files.readString(outputDir.resolve("shard-2.includes")).isBlank());
    }
}
