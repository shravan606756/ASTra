package com.shravan.jcode_intelligence.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkSuite;
import com.shravan.jcode_intelligence.model.benchmark.RelevantChunkDefinition;
import com.shravan.jcode_intelligence.parser.AstVisitor;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.ChunkGenerator;
import com.shravan.jcode_intelligence.parser.ClassSummaryBuilder;
import com.shravan.jcode_intelligence.parser.JavaProjectParser;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.MethodFragmenter;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.FSDirectory;
import org.springframework.ai.document.Document;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Offline source and indexed-inventory validation for curated v2 benchmark suites.
 * Run explicitly with a pinned checkout and the active Lucene repository or generation directory.
 */
public final class BenchmarkV2Validator {
    public static final String PINNED_REVISION = "6b7c17ec4b97509f36a88e651f6c95272164227c";
    private static final String INVALID_LEGACY_REVISION = "d8c5f6e80b435b6dfaa79148db9d6d34bbf37c68";

    private final ObjectMapper mapper = new ObjectMapper();
    private final BenchmarkDatasetProvider provider = new BenchmarkDatasetProvider(mapper);
    private final RetrievalEvaluator evaluator = new RetrievalEvaluator();

    public record AnnotationError(String queryId, int annotationIndex, String message) {}

    public record SuiteResult(String suiteFile, String suiteName, String schemaStatus,
                              String sourceStatus, String inventoryStatus,
                              int queryCount, int judgmentCount,
                              List<AnnotationError> sourceErrors, List<AnnotationError> inventoryErrors,
                              List<AnnotationError> sourceValidUnreachableItems,
                              String error) {
        @JsonProperty("accepted")
        public boolean accepted() {
            return "PASS".equals(schemaStatus) && "PASS".equals(sourceStatus) && "PASS".equals(inventoryStatus);
        }
    }

    public record ValidationReport(String expectedRevision, String invalidLegacyRevision, String legacyPinDetail,
                                   String checkout, String actualRevision, String sourceStatus, String sourceDetail, String inventory,
                                   String inventoryRevision, String inventoryStatus, String inventoryDetail,
                                   List<SuiteResult> suites) {}

    public ValidationReport validate(Path checkout, Path inventory, List<Path> suitePaths) {
        String revision = null;
        String sourceDetail = null;
        try {
            revision = git(checkout, "rev-parse", "HEAD");
            if (!PINNED_REVISION.equals(revision)) {
                sourceDetail = "Expected pinned commit " + PINNED_REVISION + ", found " + revision;
            } else if (!git(checkout, "status", "--porcelain", "--untracked-files=no").isEmpty()) {
                sourceDetail = "Pinned checkout contains tracked modifications";
            } else if (!Path.of(git(checkout, "rev-parse", "--show-toplevel")).toRealPath().equals(checkout.toRealPath())) {
                sourceDetail = "Checkout must be the repository root";
            }
        } catch (Exception e) {
            sourceDetail = e.getMessage();
        }

        String inventoryRevision = null;
        String inventoryDetail = inventory == null ? "No indexed inventory supplied" : null;
        Path generation = null;
        if (inventory != null) {
            try {
                generation = resolveGeneration(inventory);
                Properties properties = new Properties();
                try (var stream = Files.newInputStream(generation.resolve("generation.properties"))) {
                    properties.load(stream);
                }
                inventoryRevision = properties.getProperty("revision");
                if (!PINNED_REVISION.equals(inventoryRevision)) {
                    inventoryDetail = "Inventory revision must be " + PINNED_REVISION + ", found " + inventoryRevision;
                }
            } catch (Exception e) {
                inventoryDetail = e.getMessage();
            }
        }

        List<SuiteResult> results = new ArrayList<>();
        for (Path suitePath : suitePaths) {
            if (!Files.isRegularFile(suitePath)) {
                results.add(new SuiteResult(suitePath.toString(), null, "OUTSTANDING", "OUTSTANDING",
                        "OUTSTANDING", 0, 0, List.of(), List.of(), List.of(), "V2 suite file is unavailable"));
                continue;
            }
            BenchmarkSuite suite;
            try {
                suite = provider.readAndValidate(mapper.readTree(suitePath.toFile()));
                if (!suite.getVersion().matches("2(?:\\.\\d+){0,2}")) {
                    throw new IllegalArgumentException("Expected a v2 suite");
                }
                if (!matchesRevision(suite.getSourceRevision())) {
                    throw new IllegalArgumentException("Suite sourceRevision must identify " + PINNED_REVISION);
                }
                for (BenchmarkQueryDefinition query : suite.getQueries()) {
                    if (query.getSourceRevision() != null && !matchesRevision(query.getSourceRevision())) {
                        throw new IllegalArgumentException("Query " + query.getQueryId() + " has a different sourceRevision");
                    }
                }
            } catch (Exception e) {
                results.add(new SuiteResult(suitePath.toString(), null, "FAIL", "OUTSTANDING",
                        "OUTSTANDING", 0, 0, List.of(), List.of(), List.of(), e.getMessage()));
                continue;
            }
            List<AnnotationError> sourceErrors = List.of();
            List<AnnotationError> inventoryErrors = List.of();
            String suiteSourceStatus = "OUTSTANDING";
            String suiteInventoryStatus = "OUTSTANDING";
            String error = null;
            if (sourceDetail == null) {
                try {
                    sourceErrors = validateJudgments(suite, parseSource(checkout, suite), true);
                    suiteSourceStatus = sourceErrors.isEmpty() ? "PASS" : "FAIL";
                } catch (Exception e) {
                    suiteSourceStatus = "FAIL";
                    error = "Source: " + e.getMessage();
                }
            }
            if (inventoryDetail == null) {
                try {
                    inventoryErrors = validateJudgments(suite, readInventory(generation, suite), false);
                    suiteInventoryStatus = inventoryErrors.isEmpty() ? "PASS" : "FAIL";
                } catch (Exception e) {
                    suiteInventoryStatus = "FAIL";
                    error = (error == null ? "" : error + "\n") + "Inventory: " + e.getMessage();
                }
            }
            List<AnnotationError> unreachable = new ArrayList<>();
            if ("PASS".equals(suiteSourceStatus) || ("FAIL".equals(suiteSourceStatus) && error == null)) {
                for (AnnotationError missing : inventoryErrors) {
                    if (sourceErrors.stream().noneMatch(sourceError -> sourceError.queryId().equals(missing.queryId())
                            && sourceError.annotationIndex() == missing.annotationIndex())) {
                        unreachable.add(missing);
                    }
                }
            }
            int judgmentCount = suite.getQueries().stream().mapToInt(query -> query.getRelevantChunks().size()).sum();
            results.add(new SuiteResult(suitePath.toString(), suite.getSuiteName(), "PASS", suiteSourceStatus,
                    suiteInventoryStatus, suite.getQueries().size(), judgmentCount, sourceErrors, inventoryErrors,
                    unreachable, error));
        }
        return new ValidationReport(PINNED_REVISION, INVALID_LEGACY_REVISION,
                "Legacy pin is unavailable upstream (Git fetch: not our ref; GitHub commit API: 422). V1 files retain their original metadata.",
                checkout.toString(), revision,
                sourceDetail == null ? "AVAILABLE" : "OUTSTANDING", sourceDetail,
                inventory != null ? inventory.toString() : null, inventoryRevision,
                inventoryDetail == null ? "AVAILABLE" : "OUTSTANDING", inventoryDetail, results);
    }

    private static boolean matchesRevision(String revision) {
        return PINNED_REVISION.equals(revision) || (revision != null && revision.endsWith("@" + PINNED_REVISION));
    }

    private static String git(Path checkout, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-C", checkout.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (process.waitFor() != 0) throw new IOException(output);
        return output;
    }

    private static Path resolveGeneration(Path inventory) throws IOException {
        if (!Files.isRegularFile(inventory.resolve("CURRENT"))) return inventory;
        String name = Files.readString(inventory.resolve("CURRENT")).trim();
        if (!name.matches("gen_[A-Za-z0-9_]+")) throw new IOException("Invalid CURRENT generation pointer");
        return inventory.resolve(name);
    }

    private static Set<String> paths(BenchmarkSuite suite) {
        return suite.getQueries().stream().flatMap(query -> query.getRelevantChunks().stream())
                .map(gt -> gt.getFilePath().replace('\\', '/')).collect(Collectors.toSet());
    }

    private List<Document> parseSource(Path root, BenchmarkSuite suite) throws IOException, InterruptedException {
        List<Path> files = new ArrayList<>();
        for (String path : paths(suite)) {
            Path file = root.resolve(path);
            if (Files.isRegularFile(file) && !git(root, "ls-files", "--", path).isEmpty()) {
                files.add(file);
            }
        }
        // Source validation needs intact declarations and their original ranges, independent of embedding budgets.
        var budget = new CharBasedBudgetEstimator(new ChunkingConfig() {
            @Override public int getMaxMethodChars() { return Integer.MAX_VALUE / 4; }
            @Override public int getMaxFieldChars() { return Integer.MAX_VALUE / 4; }
            @Override public int getMaxDocumentChars() { return Integer.MAX_VALUE / 4; }
        });
        var extractor = new MetadataExtractor();
        var generator = new ChunkGenerator(extractor, new ClassSummaryBuilder(budget),
                new MethodFragmenter(extractor, budget), budget);
        var parser = new JavaProjectParser(new JavaParserConfig().javaParser(), new AstVisitor(generator));
        return new DocumentConverter().convert(parser.parse(root, files));
    }

    private static List<Document> readInventory(Path generation, BenchmarkSuite suite) throws IOException {
        Set<String> paths = paths(suite);
        LuceneDocumentMapper mapper = new LuceneDocumentMapper();
        List<Document> documents = new ArrayList<>();
        Properties properties = new Properties();
        try (var stream = Files.newInputStream(generation.resolve("generation.properties"))) {
            properties.load(stream);
        }
        if (!PINNED_REVISION.equals(properties.getProperty("revision"))) {
            throw new IOException("Inventory revision changed before validation");
        }
        try (var directory = FSDirectory.open(generation); var reader = DirectoryReader.open(directory)) {
            if (Integer.parseInt(properties.getProperty("documentCount", "-1")) != reader.numDocs()) {
                throw new IOException("Indexed document count differs from generation metadata");
            }
            for (var context : reader.leaves()) {
                var leaf = context.reader();
                var live = leaf.getLiveDocs();
                var stored = leaf.storedFields();
                for (int i = 0; i < leaf.maxDoc(); i++) {
                    if (live != null && !live.get(i)) continue;
                    var raw = stored.document(i);
                    String path = raw.get("filePath");
                    if (path != null && paths.contains(path.replace('\\', '/'))) {
                        documents.add(mapper.toSpringAiDocument(raw, 0));
                    }
                }
            }
        }
        return documents;
    }

    /** Validates against actual parsed or indexed documents. Used by offline and regression validation. */
    List<AnnotationError> validateJudgments(BenchmarkSuite suite, List<Document> documents, boolean source) {
        Map<String, List<Document>> byPath = new LinkedHashMap<>();
        for (Document doc : documents) {
            String path = String.valueOf(doc.getMetadata().get("filePath")).replace('\\', '/');
            byPath.computeIfAbsent(path, ignored -> new ArrayList<>()).add(doc);
        }
        List<AnnotationError> errors = new ArrayList<>();
        for (BenchmarkQueryDefinition query : suite.getQueries()) {
            for (int i = 0; i < query.getRelevantChunks().size(); i++) {
                RelevantChunkDefinition gt = query.getRelevantChunks().get(i);
                boolean callable = "METHOD".equals(gt.getChunkType()) || "CONSTRUCTOR".equals(gt.getChunkType());
                if (source && callable && (gt.getStartLine() == null || gt.getEndLine() == null)) {
                    errors.add(new AnnotationError(query.getQueryId(), i, "Callable requires its canonical source span"));
                    continue;
                }
                List<Document> candidates = byPath.getOrDefault(gt.getFilePath().replace('\\', '/'), List.of());
                boolean matched = candidates.stream().anyMatch(doc -> evaluator.matches(doc, gt)
                        && (!source || exactSpan(doc, gt)));
                if (!matched) {
                    errors.add(new AnnotationError(query.getQueryId(), i,
                            (source ? "Source declaration or canonical span" : "Indexed evidence") + " missing: "
                                    + gt.getFilePath() + " " + gt.getOwner() + "#" + gt.getSymbol()
                                    + " " + gt.getChunkType() + " " + gt.getSignature()
                                    + " [" + gt.getStartLine() + "," + gt.getEndLine() + "]"));
                }
            }
        }
        return errors;
    }

    private static boolean exactSpan(Document doc, RelevantChunkDefinition gt) {
        return gt.getStartLine() == null || (String.valueOf(gt.getStartLine()).equals(String.valueOf(doc.getMetadata().get("startLine")))
                && String.valueOf(gt.getEndLine()).equals(String.valueOf(doc.getMetadata().get("endLine"))));
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 4) {
            throw new IllegalArgumentException("Usage: BenchmarkV2Validator <checkout> <inventory-or-> <report.json> <suite.json>...");
        }
        var validator = new BenchmarkV2Validator();
        Path reportPath = Path.of(args[2]).toAbsolutePath();
        Files.createDirectories(reportPath.getParent());
        List<Path> suites = java.util.Arrays.stream(args).skip(3).map(Path::of).toList();
        ValidationReport report = validator.validate(Path.of(args[0]), "-".equals(args[1]) ? null : Path.of(args[1]), suites);
        validator.mapper.writerWithDefaultPrettyPrinter().writeValue(reportPath.toFile(), report);
        if (report.suites().stream().anyMatch(result -> !result.accepted())) System.exit(1);
    }
}
