package com.shravan.jcode_intelligence.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shravan.jcode_intelligence.model.ChunkType;
import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.jcode_intelligence.model.benchmark.BenchmarkSuite;
import com.shravan.jcode_intelligence.model.benchmark.EvidenceRole;
import com.shravan.jcode_intelligence.model.benchmark.RelevantChunkDefinition;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Discovers, validates, and loads curated ground-truth benchmark suites from externalized JSON files.
 */
@Component
public class BenchmarkDatasetProvider {
    public static final String DEFAULT_SUITE = "javaparser-graph-rag";
    private static final String GRAPH_SUFFIX = "-graph-rag";


    private static final Logger log = LoggerFactory.getLogger(BenchmarkDatasetProvider.class);

    private final ObjectMapper objectMapper;
    private final ResourcePatternResolver resourceResolver;
    private final Map<String, BenchmarkSuite> loadedSuites = new ConcurrentHashMap<>();
    private final Map<String, String> rejectedSuites = new ConcurrentHashMap<>();

    public BenchmarkDatasetProvider() {
        this(null);
    }

    @Autowired
    public BenchmarkDatasetProvider(@Autowired(required = false) ObjectMapper objectMapper) {
        this(objectMapper, new PathMatchingResourcePatternResolver());
    }

    BenchmarkDatasetProvider(ObjectMapper objectMapper, ResourcePatternResolver resourceResolver) {
        this.objectMapper = (objectMapper != null) ? objectMapper : new ObjectMapper();
        this.resourceResolver = resourceResolver;
    }

    @PostConstruct
    public void init() {
        loadClasspathSuites();
    }

    /**
     * Loads suites found under {@code classpath*:benchmarks/*.json}. Discovery and
     * resource loading errors are caught and do not propagate to the caller.
     */
    public synchronized void loadClasspathSuites() {
        try {
            Resource[] resources = resourceResolver.getResources("classpath*:benchmarks/*.json");
            for (Resource resource : resources) {
                String suiteName = null;
                try (InputStream is = resource.getInputStream()) {
                    byte[] bytes = is.readAllBytes();
                    JsonNode json = objectMapper.readTree(bytes);
                    suiteName = json == null ? null : json.path("suiteName").asText(null);
                    BenchmarkSuite suite = readAndValidate(json);
                    fingerprints.put(suite, digest(bytes));
                    loadedSuites.put(suite.getSuiteName().toLowerCase(Locale.ROOT), suite);
                    // Also resolve a suite by its classpath filename.
                    String filename = resource.getFilename();
                    if (filename != null && filename.endsWith(".json")) {
                        String baseName = filename.substring(0, filename.length() - 5).toLowerCase(Locale.ROOT);
                        loadedSuites.putIfAbsent(baseName, suite);
                    }
                    log.info("Loaded benchmark suite '{}' with {} queries from {}",
                            suite.getSuiteName(), suite.getQueries().size(), resource.getFilename());
                } catch (Exception e) {
                    String filename = resource.getFilename();
                    if (filename != null && filename.endsWith(".json")) {
                        rejectedSuites.put(filename.substring(0, filename.length() - 5).toLowerCase(Locale.ROOT), e.toString());
                    }
                    if (suiteName != null) {
                        rejectedSuites.put(suiteName.toLowerCase(Locale.ROOT), e.toString());
                    }
                    log.warn("Failed to load benchmark resource '{}': {}", resource.getFilename(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("Error discovering benchmark resources on classpath: {}", e.getMessage());
        }
    }

    public static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private final Map<BenchmarkSuite, String> fingerprints = Collections.synchronizedMap(new WeakHashMap<>());

    public String fingerprint(BenchmarkSuite suite) {
        return Optional.ofNullable(fingerprints.get(suite)).orElseThrow(() ->
                new IllegalArgumentException("Dataset bytes unavailable for " + suite.getSuiteName()));
    }

    public static boolean isDatasetPath(String selector) {
        if (selector.contains("/") || selector.contains("\\")) return true;
        return selector.toLowerCase(Locale.ROOT).endsWith(".json")
                && (java.nio.file.Files.isRegularFile(java.nio.file.Path.of(selector))
                    || BenchmarkDatasetProvider.class.getResource("/benchmarks/" + selector.toLowerCase(Locale.ROOT)) == null);
    }

    /** A CLI upload is visible only during its synchronous experiment. */
    public <T> T withUploadedSuite(String name, byte[] bytes, java.util.concurrent.Callable<T> operation)
            throws Exception {
        if (bytes.length > 64 * 1024 * 1024) throw new IllegalArgumentException("Suite exceeds 64 MiB");
        var suite = readAndValidate(objectMapper.readTree(bytes));
        fingerprints.put(suite, digest(bytes));
        if (loadedSuites.putIfAbsent(name, suite) != null) throw new IllegalArgumentException("Suite already registered");
        try {
            return operation.call();
        } finally {
            loadedSuites.remove(name, suite);
        }
    }

    /**
     * Retrieves a benchmark suite by name.
     *
     * @param suiteName the suite name or filename base without {@code .json}, matched
     *                  case-insensitively; null or blank selects {@value #DEFAULT_SUITE}
     * @return the loaded {@link BenchmarkSuite}
     * @throws IllegalArgumentException if the suite is not found
     */
    public BenchmarkSuite getSuite(String suiteName) {
        if (suiteName == null || suiteName.isBlank()) {
            suiteName = DEFAULT_SUITE;
        }
        String key = suiteName.trim().toLowerCase(Locale.ROOT);
        if (key.endsWith(".json")) {
            key = key.substring(0, key.length() - 5);
        }
        BenchmarkSuite suite = resolveSuite(key);
        if (suite == null) {
            // Try reloading once in case resources were added dynamically
            loadClasspathSuites();
            suite = resolveSuite(key);
        }
        if (suite == null) {
            String rejection = rejectedSuites.get(key);
            if (rejection != null) {
                throw new IllegalArgumentException("Benchmark suite '" + suiteName + "' rejected: " + rejection);
            }
            throw new IllegalArgumentException("Benchmark suite '" + suiteName + "' not found. Available suites: " + getAvailableSuites());
        }
        return suite;
    }

    private BenchmarkSuite resolveSuite(String key) {
        BenchmarkSuite exact = loadedSuites.get(key);
        return exact != null || key.endsWith(GRAPH_SUFFIX) ? exact : loadedSuites.get(key + GRAPH_SUFFIX);
    }

    /**
     * Registers a suite directly into the provider (useful for testing).
     */
    public void registerSuite(BenchmarkSuite suite) {
        validateSuite(suite);
        loadedSuites.put(suite.getSuiteName().toLowerCase(Locale.ROOT), suite);
    }

    public BenchmarkSuite readAndValidate(JsonNode json) throws JsonProcessingException {
        BenchmarkSuite suite = readSuite(json);
        validateSuite(suite);
        return suite;
    }

    private BenchmarkSuite readSuite(JsonNode json) throws JsonProcessingException {
        if (json == null) {
            return null;
        }
        String version = json.path("version").asText("1.0.0");
        for (JsonNode query : json.path("queries")) {
            for (String key : List.of("requiredEvidenceGroups", "alternativeExpectedEdgePaths", "expectedPlan")) {
                if (!query.has(key)) continue;
                JsonNode value = query.get(key);
                require(isV2(version) && (key.equals("expectedPlan") ? value.isObject()
                        : value.isArray() && !value.isEmpty()), query.path("queryId").asText(),
                        key + " requires a non-empty v2 annotation");
            }
            if (query.has("expectedPlan")) {
                JsonNode plan = query.get("expectedPlan");
                require(plan.path("targets").isArray() && plan.path("clauses").isArray(),
                        "expectedPlan", "targets and clauses must be arrays");
                for (JsonNode symbol : plan.path("targets")) require(symbol.isTextual(), "expectedPlan", "text target required");
                for (JsonNode clause : plan.path("clauses")) {
                    require(clause.path("relation").isTextual() && clause.path("direction").isTextual()
                            && clause.path("anchors").isArray(), "expectedPlan", "relation, direction and anchors required");
                    for (JsonNode anchor : clause.path("anchors")) require(anchor.isTextual(), "expectedPlan", "text anchor required");
                }
            }
            for (JsonNode path : query.path("alternativeExpectedEdgePaths")) {
                require(path.isArray() && !path.isEmpty(), "path", "non-empty array required");
                for (JsonNode edge : path) {
                    require(edge.path("sourceSymbol").isTextual() && edge.path("targetSymbol").isTextual()
                            && edge.path("edgeKind").isTextual(), "path", "edge fields must be text");
                }
            }
            for (JsonNode group : query.path("requiredEvidenceGroups")) {
                require(group.path("groupId").isTextual() && group.path("alternativeEvidenceSets").isArray()
                        && (!group.hasNonNull("description") || group.path("description").isTextual()),
                        "evidence group", "string groupId and alternativeEvidenceSets array required");
                for (JsonNode set : group.path("alternativeEvidenceSets")) {
                    require(set.isArray(), "evidence group", "array of references required");
                    for (JsonNode ref : set) {
                        require(ref.isIntegralNumber() && ref.canConvertToInt(), "evidence group", "integer reference required");
                    }
                }
            }
        }
        if (!isV2(version)) {
            String violationContext = findV2AnnotationViolationContext(json);
            if (violationContext != null) {
                throw new IllegalArgumentException(violationContext + ": v2 annotation fields require version 2.x");
            }
        }
        if (isV2(version)) {
            // Validate numeric JSON values before Jackson can coerce fractional or string values.
            JsonNode queries = json.path("queries");
            if (queries.isArray()) {
                for (JsonNode query : queries) {
                    JsonNode chunks = query.path("relevantChunks");
                    if (!chunks.isArray()) {
                        continue;
                    }
                    for (int i = 0; i < chunks.size(); i++) {
                        JsonNode chunk = chunks.get(i);
                        String context = "Suite '" + json.path("suiteName").asText() + "', query '"
                                + query.path("queryId").asText() + "', relevantChunks[" + i + "]";
                        JsonNode role = chunk.path("role");
                        require(role.isTextual() && Arrays.stream(EvidenceRole.values())
                                        .anyMatch(value -> value.name().equals(role.textValue())),
                                context, "role must be ANCHOR or ANSWER");
                        for (String field : List.of("startLine", "endLine", "relevance")) {
                            JsonNode value = chunk.get(field);
                            if (value != null && (!value.isNull() || "relevance".equals(field))) {
                                require(value.isIntegralNumber() && value.canConvertToInt(),
                                        context, field + " must be an integer");
                            }
                        }
                    }
                }
            }
        }
        try {
            return objectMapper.treeToValue(json, BenchmarkSuite.class);
        } catch (JsonMappingException e) {
            String context = "Suite '" + json.path("suiteName").asText() + "'";
            List<JsonMappingException.Reference> path = e.getPath();
            for (int i = 0; i + 1 < path.size(); i++) {
                if ("queries".equals(path.get(i).getFieldName()) && path.get(i + 1).getIndex() >= 0) {
                    int queryIndex = path.get(i + 1).getIndex();
                    context += ", query '" + json.path("queries").path(queryIndex).path("queryId").asText() + "'";
                }
            }
            throw new IllegalArgumentException(context + ": " + e.getMessage(), e);
        }
    }

    private static boolean isV2(String version) {
        return version != null && version.matches("2(?:\\.\\d+){0,2}");
    }

    private static boolean hasV2AnnotationField(JsonNode json) {
        return findV2AnnotationViolationContext(json) != null;
    }

    private static String findV2AnnotationViolationContext(JsonNode json) {
        JsonNode queries = json.path("queries");
        if (!queries.isArray()) {
            return null;
        }
        String suiteName = json.path("suiteName").asText();
        for (int qIdx = 0; qIdx < queries.size(); qIdx++) {
            JsonNode query = queries.get(qIdx);
            JsonNode chunks = query.path("relevantChunks");
            if (!chunks.isArray()) {
                continue;
            }
            String queryId = query.path("queryId").asText("queries[" + qIdx + "]");
            for (int cIdx = 0; cIdx < chunks.size(); cIdx++) {
                JsonNode chunk = chunks.get(cIdx);
                for (String field : List.of("owner", "chunkType", "signature", "evidenceForm", "role")) {
                    if (chunk.hasNonNull(field)) {
                        return "Suite '" + suiteName + "', query '" + queryId + "', relevantChunks[" + cIdx + "]";
                    }
                }
            }
        }
        return null;
    }

    private void validateSuite(BenchmarkSuite suite) {
        require(suite != null, "Benchmark suite", "must be a JSON object");
        String context = "Suite '" + suite.getSuiteName() + "'";
        require(hasText(suite.getSuiteName()), context, "suiteName is required");
        require(suite.getQueries() != null, context, "queries must be a list of query objects");
        String version = suite.getVersion();
        require(version != null && version.matches("[12](?:\\.\\d+){0,2}"),
                context, "version must identify a supported v1 or v2 suite");
        if (!isV2(version)) {
            require(suite.getQueries().stream().noneMatch(Objects::isNull), context, "queries must not contain null");
            for (int qIdx = 0; qIdx < suite.getQueries().size(); qIdx++) {
                BenchmarkQueryDefinition query = suite.getQueries().get(qIdx);
                if (query.getRelevantChunks() != null) {
                    String queryId = hasText(query.getQueryId()) ? query.getQueryId() : "queries[" + qIdx + "]";
                    for (int cIdx = 0; cIdx < query.getRelevantChunks().size(); cIdx++) {
                        RelevantChunkDefinition chunk = query.getRelevantChunks().get(cIdx);
                        if (chunk != null && (chunk.getOwner() != null || chunk.getChunkType() != null
                                || chunk.getSignature() != null || chunk.getEvidenceForm() != null
                                || chunk.getRole() != null)) {
                            throw new IllegalArgumentException(context + ", query '" + queryId + "', relevantChunks["
                                    + cIdx + "]: v2 annotation fields require version 2.x");
                        }
                    }
                }
            }
            return;
        }
        require(!suite.getQueries().isEmpty(), context, "queries must not be empty");
        Set<String> queryIds = new HashSet<>();
        for (int queryIndex = 0; queryIndex < suite.getQueries().size(); queryIndex++) {
            BenchmarkQueryDefinition query = suite.getQueries().get(queryIndex);
            require(query != null, context + ", queries[" + queryIndex + "]", "query must be an object");
            String queryContext = context + ", query '" + query.getQueryId() + "'";
            require(hasText(query.getQueryId()), queryContext, "queryId is required");
            require(queryIds.add(query.getQueryId()), queryContext, "duplicate queryId");
            require(hasText(query.getQuery()), queryContext, "query is required");
            require(hasText(query.getCategory()), queryContext, "category is required");
            require(hasText(query.getRepositoryId()) || hasText(suite.getDefaultRepositoryId()),
                    queryContext, "repositoryId or defaultRepositoryId is required");
            require(Arrays.stream(QueryIntent.values()).anyMatch(i -> i.name().equals(query.getExpectedIntent())),
                    queryContext, "expectedIntent must be a valid QueryIntent");
            List<RelevantChunkDefinition> chunks = query.getRelevantChunks();
            require(chunks != null && !chunks.isEmpty(), queryContext, "relevantChunks must not be empty");
            for (int i = 0; i < chunks.size(); i++) {
                RelevantChunkDefinition chunk = chunks.get(i);
                String annotationContext = queryContext + ", relevantChunks[" + i + "]";
                validateAnnotation(chunk, annotationContext);
                for (int j = 0; j < i; j++) {
                    RelevantChunkDefinition previous = chunks.get(j);
                    if (sameIdentity(previous, chunk) && spansOverlap(previous, chunk)) {
                        throw new IllegalArgumentException(annotationContext
                                + ": duplicate or overlapping judgment with relevantChunks[" + j + "]");
                    }
                }
            }
            validateEvidence(query, queryContext);
            require(chunks.stream().anyMatch(chunk -> chunk.getRole() == EvidenceRole.ANSWER),
                    queryContext, "relevantChunks must contain at least one ANSWER role");
        }
    }

    private static void validateEvidence(BenchmarkQueryDefinition query, String context) {
        if (query.getRequiredEvidenceGroups() != null) {
            Set<String> ids = new HashSet<>();
            require(!query.getRequiredEvidenceGroups().isEmpty(), context, "empty evidence groups");
            for (var group : query.getRequiredEvidenceGroups()) {
                require(group != null && hasText(group.groupId()) && ids.add(group.groupId().trim()),
                        context, "unique nonblank groupId required");
                require(group.alternativeEvidenceSets() != null && !group.alternativeEvidenceSets().isEmpty(),
                        context, "alternatives required");
                for (var set : group.alternativeEvidenceSets()) {
                    require(set != null && !set.isEmpty() && new HashSet<>(set).size() == set.size()
                            && set.stream().allMatch(i -> i != null && i > 0 && i <= query.getRelevantChunks().size()
                            && query.getRelevantChunks().get(i - 1).getRelevance() > 0), context, "invalid evidence references");
                }
            }
        }
        if (query.getAlternativeExpectedEdgePaths() != null) {
            require(!query.getAlternativeExpectedEdgePaths().isEmpty(), context, "empty paths");
            for (var path : query.getAlternativeExpectedEdgePaths()) {
                require(path != null && !path.isEmpty(), context, "empty edge path");
                String previous = null;
                for (var edge : path) {
                    require(edge != null && hasText(edge.sourceSymbol()) && hasText(edge.targetSymbol())
                            && hasText(edge.edgeKind()) && (previous == null || previous.equals(edge.sourceSymbol())),
                            context, "invalid or disconnected edge path");
                    previous = edge.targetSymbol();
                }
            }
        }
        if (query.getAlternativeExpectedEdgePaths() != null && query.getExpectedEdges() != null) {
            for (var edge : query.getExpectedEdges()) {
                require(edge != null && hasText(edge.sourceSymbol()) && hasText(edge.targetSymbol())
                        && hasText(edge.edgeKind()), context, "invalid primary edge");
            }
        }
        var plan = query.getExpectedPlan();
        if (plan != null) {
            require(validSymbols(plan.targets()) && plan.clauses() != null && !plan.clauses().isEmpty(),
                    context, "plan requires targets and clauses");
            for (var clause : plan.clauses()) {
                require(clause != null && clause.relation() != null && clause.direction() != null
                        && validSymbols(clause.anchors()), context, "invalid plan clause");
            }
        }
    }

    private static boolean validSymbols(List<String> symbols) {
        return symbols != null && !symbols.isEmpty() && symbols.stream().allMatch(BenchmarkDatasetProvider::hasText);
    }

    private void validateAnnotation(RelevantChunkDefinition chunk, String context) {
        require(chunk != null, context, "annotation must be an object");
        require(chunk.getRole() != null, context, "role must be ANCHOR or ANSWER");
        require(hasText(chunk.getFilePath()), context, "filePath is required");
        String path = chunk.getFilePath().replace('\\', '/');
        require(!path.startsWith("/") && !path.contains(":")
                && Arrays.stream(path.split("/", -1)).noneMatch(part -> part.isBlank() || ".".equals(part) || "..".equals(part)),
                context, "filePath must be repository-relative");
        require(hasText(chunk.getOwner()) && chunk.getOwner().matches(
                "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*(?:\\.\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*)*"),
                context, "owner must be a qualified Java type name");
        require(hasText(chunk.getSymbol()) && chunk.getSymbol().matches(
                "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*"), context, "symbol must be a Java identifier");
        require(chunk.getRelevance() >= 0 && chunk.getRelevance() <= 3, context, "relevance must be between 0 and 3");
        ChunkType type;
        try {
            type = ChunkType.valueOf(chunk.getChunkType());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException(context + ": chunkType must be a valid declaration or member kind");
        }
        require(type.isTypeDeclaration() || type == ChunkType.METHOD || type == ChunkType.CONSTRUCTOR
                || type == ChunkType.FIELD, context, "chunkType must identify a declaration or member");
        require(chunk.getEvidenceForm() != null && Set.of("DECLARATION", "SIGNATURE", "BODY").contains(chunk.getEvidenceForm()),
                context, "evidenceForm must be DECLARATION, SIGNATURE or BODY");
        require(!chunk.isSignatureOnly() || "SIGNATURE".equals(chunk.getEvidenceForm()),
                context, "signatureOnly conflicts with evidenceForm");
        if (type == ChunkType.METHOD || type == ChunkType.CONSTRUCTOR) {
            require(hasText(chunk.getSignature()) && chunk.getSignature().matches(
                    java.util.regex.Pattern.quote(chunk.getSymbol()) + "\\([^()]*\\)"),
                    context, "signature must be a callable identity such as " + chunk.getSymbol() + "()");
        } else {
            require(chunk.getSignature() == null, context, "signature is only supported for methods and constructors");
        }
        if (type.isTypeDeclaration() || type == ChunkType.CONSTRUCTOR) {
            require(chunk.getOwner().substring(chunk.getOwner().lastIndexOf('.') + 1).equals(chunk.getSymbol()),
                    context, "symbol must equal the simple owner name for a type or constructor");
        }
        require(!"BODY".equals(chunk.getEvidenceForm()) || type == ChunkType.METHOD || type == ChunkType.CONSTRUCTOR,
                context, "BODY evidence requires a method or constructor");
        Integer start = chunk.getStartLine();
        Integer end = chunk.getEndLine();
        require((start == null && end == null) || (start != null && end != null && start > 0 && end >= start),
                context, "startLine and endLine must both be absent or a positive ordered span");
    }

    private boolean sameIdentity(RelevantChunkDefinition a, RelevantChunkDefinition b) {
        return DocumentIdGenerator.normalizeFilePath(a.getFilePath()).equals(DocumentIdGenerator.normalizeFilePath(b.getFilePath()))
                && a.getOwner().equals(b.getOwner())
                && a.getChunkType().equals(b.getChunkType())
                && a.getSymbol().equals(b.getSymbol())
                && Objects.equals(a.getSignature(), b.getSignature());
    }

    private boolean spansOverlap(RelevantChunkDefinition a, RelevantChunkDefinition b) {
        return a.getStartLine() == null || b.getStartLine() == null
                || (a.getStartLine() <= b.getEndLine() && b.getStartLine() <= a.getEndLine());
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void require(boolean condition, String context, String message) {
        if (!condition) {
            throw new IllegalArgumentException(context + ": " + message);
        }
    }

    /**
     * Returns the list of all available suite names.
     */
    public List<String> getAvailableSuites() {
        return new ArrayList<>(loadedSuites.keySet());
    }
}

