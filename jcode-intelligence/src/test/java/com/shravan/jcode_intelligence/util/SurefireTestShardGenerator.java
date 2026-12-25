package com.shravan.jcode_intelligence.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Discovers Maven Surefire test classes, balances them across a configured number of shards using
 * historical execution durations, and writes anchored {@code .includes} files for CI workers.
 */
public final class SurefireTestShardGenerator {

    static final long DEFAULT_DURATION_MILLIS = 1_000L;
    static final String EMPTY_SHARD_INCLUDE_PATTERN = "%regex[^__EMPTY_SHARD_NO_MATCH__$]";
    private static final Pattern REGEX_METACHARACTERS = Pattern.compile("[\\\\.^$|?*+()\\[\\]{}]");

    private SurefireTestShardGenerator() {
    }

    /**
     * Generates balanced Surefire shard include files from compiled test classes and optional CSV
     * duration history.
     *
     * @param args {@code <test-classes-dir> <output-dir> <shard-count> <durations-file>}
     * @throws IOException if reading classes/durations or writing include files fails
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            throw new IllegalArgumentException(
                    "Usage: SurefireTestShardGenerator <test-classes-dir> <output-dir> <shard-count> <durations-file>");
        }

        Path testClassesDirectory = Path.of(args[0]);
        Path outputDirectory = Path.of(args[1]);
        int shardCount = Integer.parseInt(args[2]);
        Map<String, Long> durations = loadDurations(Path.of(args[3]));
        List<TestClass> testClasses = discoverTestClasses(testClassesDirectory, durations);
        List<Shard> shards = balance(testClasses, shardCount);
        writeIncludeFiles(shards, outputDirectory);

        System.out.printf("Generated %d Surefire shards for %d test classes.%n", shards.size(), testClasses.size());
    }

    /**
     * Loads historical test durations from {@code durationsFile}, returning an empty map when the
     * file does not exist.
     */
    static Map<String, Long> loadDurations(Path durationsFile) throws IOException {
        if (!Files.isRegularFile(durationsFile)) {
            return Map.of();
        }
        return parseDurations(Files.readAllLines(durationsFile, StandardCharsets.UTF_8));
    }

    /**
     * Parses CSV lines formatted as {@code fully.qualified.TestClass,durationMillis}, ignoring blank
     * lines and {@code #} comments.
     */
    static Map<String, Long> parseDurations(List<String> lines) {
        Map<String, Long> durations = new LinkedHashMap<>();
        for (int lineIndex = 0; lineIndex < lines.size(); lineIndex++) {
            String line = lines.get(lineIndex).trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }

            String[] columns = line.split(",", -1);
            if (columns.length != 2 || columns[0].isBlank()) {
                throw new IllegalArgumentException("Invalid test duration at line " + (lineIndex + 1));
            }

            String className = columns[0].trim();
            long durationMillis;
            try {
                durationMillis = Long.parseLong(columns[1].trim());
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("Invalid duration at line " + (lineIndex + 1), exception);
            }
            if (durationMillis < 0) {
                throw new IllegalArgumentException("Duration must not be negative at line " + (lineIndex + 1));
            }
            if (durations.putIfAbsent(className, durationMillis) != null) {
                throw new IllegalArgumentException("Duplicate test duration for " + className);
            }
        }
        return Map.copyOf(durations);
    }

    /**
     * Walks {@code testClassesDirectory} for top-level Surefire test classes and pairs each with
     * its recorded or default duration.
     */
    static List<TestClass> discoverTestClasses(Path testClassesDirectory, Map<String, Long> durations)
            throws IOException {
        if (!Files.isDirectory(testClassesDirectory)) {
            throw new IllegalArgumentException("Test classes directory does not exist: " + testClassesDirectory);
        }

        try (Stream<Path> paths = Files.walk(testClassesDirectory)) {
            List<TestClass> testClasses = paths
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".class"))
                    .map(testClassesDirectory::relativize)
                    .map(SurefireTestShardGenerator::toClassName)
                    .filter(SurefireTestShardGenerator::isSurefireTestClass)
                    .map(className -> new TestClass(
                            className, durations.getOrDefault(className, DEFAULT_DURATION_MILLIS)))
                    .sorted(Comparator.comparing(TestClass::className))
                    .toList();

            if (testClasses.isEmpty()) {
                throw new IllegalStateException("No Surefire test classes found in " + testClassesDirectory);
            }
            return testClasses;
        }
    }

    private static String toClassName(Path relativeClassFile) {
        String path = relativeClassFile.toString().replace('\\', '/');
        return path.substring(0, path.length() - ".class".length()).replace('/', '.');
    }

    private static boolean isSurefireTestClass(String className) {
        int packageSeparator = className.lastIndexOf('.');
        String simpleName = className.substring(packageSeparator + 1);
        return !simpleName.contains("$")
                && (simpleName.startsWith("Test")
                || simpleName.endsWith("Test")
                || simpleName.endsWith("Tests")
                || simpleName.endsWith("TestCase"));
    }

    /**
     * Assigns each test class to the lightest shard in longest-duration-first order so every class
     * executes in exactly one shard.
     */
    static List<Shard> balance(List<TestClass> testClasses, int shardCount) {
        if (shardCount < 1) {
            throw new IllegalArgumentException("Shard count must be at least one");
        }
        if (testClasses.isEmpty()) {
            throw new IllegalArgumentException("At least one test class is required");
        }

        Set<String> classNames = new HashSet<>();
        for (TestClass testClass : testClasses) {
            if (!classNames.add(testClass.className())) {
                throw new IllegalArgumentException("Duplicate test class: " + testClass.className());
            }
        }

        List<MutableShard> shards = new ArrayList<>(shardCount);
        for (int index = 0; index < shardCount; index++) {
            shards.add(new MutableShard(index));
        }

        List<TestClass> longestFirst = testClasses.stream()
                .sorted(Comparator.comparingLong(TestClass::durationMillis).reversed()
                        .thenComparing(TestClass::className))
                .toList();
        Comparator<MutableShard> lightestFirst = Comparator
                .comparingLong((MutableShard shard) -> shard.estimatedDurationMillis)
                .thenComparingInt(shard -> shard.index);
        for (TestClass testClass : longestFirst) {
            MutableShard shard = shards.stream().min(lightestFirst).orElseThrow();
            shard.testClasses.add(testClass);
            shard.estimatedDurationMillis = Math.addExact(
                    shard.estimatedDurationMillis, testClass.durationMillis());
        }

        return shards.stream()
                .map(shard -> new Shard(shard.index, shard.testClasses, shard.estimatedDurationMillis))
                .toList();
    }

    /**
     * Writes one sorted {@code shard-<N>.includes} file per shard, emitting
     * {@link #EMPTY_SHARD_INCLUDE_PATTERN} when a shard has no assigned tests so Surefire never
     * falls back to running the full suite.
     */
    static void writeIncludeFiles(List<Shard> shards, Path outputDirectory) throws IOException {
        Files.createDirectories(outputDirectory);
        for (Shard shard : shards) {
            List<String> includes = shard.testClasses().stream()
                    .map(testClass -> includePattern(testClass.className()))
                    .sorted()
                    .toList();
            if (includes.isEmpty()) {
                includes = List.of(EMPTY_SHARD_INCLUDE_PATTERN);
            }
            Path includeFile = outputDirectory.resolve("shard-" + (shard.index() + 1) + ".includes");
            Files.write(includeFile, includes, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        }
    }

    /**
     * Formats an anchored, regex-escaped Surefire {@code %regex[...]} pattern matching the exact
     * relative class path across POSIX and Windows path separators.
     */
    static String includePattern(String className) {
        String[] segments = className.split("\\.", -1);
        StringBuilder pathRegex = new StringBuilder("^");
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                pathRegex.append("[/\\\\]");
            }
            pathRegex.append(REGEX_METACHARACTERS.matcher(segments[i]).replaceAll("\\\\$0"));
        }
        pathRegex.append("\\.(?:class|java)$");
        return "%regex[" + pathRegex + "]";
    }

    record TestClass(String className, long durationMillis) {
        TestClass {
            Objects.requireNonNull(className, "className");
            if (className.isBlank()) {
                throw new IllegalArgumentException("Test class name must not be blank");
            }
            if (durationMillis < 0) {
                throw new IllegalArgumentException("Test duration must not be negative");
            }
        }
    }

    record Shard(int index, List<TestClass> testClasses, long estimatedDurationMillis) {
        Shard {
            testClasses = List.copyOf(testClasses);
        }
    }

    private static final class MutableShard {
        private final int index;
        private final List<TestClass> testClasses = new ArrayList<>();
        private long estimatedDurationMillis;

        private MutableShard(int index) {
            this.index = index;
        }
    }
}
