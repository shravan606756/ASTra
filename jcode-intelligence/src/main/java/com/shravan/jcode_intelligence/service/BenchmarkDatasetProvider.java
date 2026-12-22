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
                    JsonNode json = objectMapper.readTree(is);
                    suiteName = json == null ? null : json.path("suiteName").asText(null);
                    BenchmarkSuite suite = readAndValidate(json);
                    loadedSuites.put(suite.getSuiteName().toLowerCase(Locale.ROOT), suite);
                    // Also register with filename base (e.g. "default-benchmark" from "default-benchmark.json")
                    String filename = resource.getFilename();
                    if (filename != null && filename.endsWith(".json")) {
                        String baseName = filename.substring(0, filename.length() - 5).toLowerCase(Locale.ROOT);
                        loadedSuites.putIfAbsent(baseName, suite);
                        if ("default-benchmark".equals(baseName)) {
                            loadedSuites.putIfAbsent("default", suite);
                        } else if ("structural-benchmark".equals(baseName)) {
                            loadedSuites.putIfAbsent("structural", suite);
                        }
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

    /**
     * Retrieves a benchmark suite by name.
     *
     * @param suiteName the suite name or filename base without {@code .json}, matched
     *                  case-insensitively; null or blank selects {@code default}
     * @return the loaded {@link BenchmarkSuite}
     * @throws IllegalArgumentException if the suite is not found
     */
    public BenchmarkSuite getSuite(String suiteName) {
        if (suiteName == null || suiteName.isBlank()) {
            suiteName = "default";
        }
        String key = suiteName.trim().toLowerCase(Locale.ROOT);
        BenchmarkSuite suite = loadedSuites.get(key);
        if (suite == null) {
            // Try reloading once in case resources were added dynamically
            loadClasspathSuites();
            suite = loadedSuites.get(key);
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

    /**
     * Registers a suite directly into the provider (useful for testing).
     */
    public void registerSuite(BenchmarkSuite suite) {
        validateSuite(suite);
        loadedSuites.put(suite.getSuiteName().toLowerCase(Locale.ROOT), suite);
    }

    BenchmarkSuite readAndValidate(JsonNode json) throws JsonProcessingException {
        BenchmarkSuite suite = readSuite(json);
        validateSuite(suite);
        return suite;
    }

    private BenchmarkSuite readSuite(JsonNode json) throws JsonProcessingException {
        if (json == null) {
            return null;
        }
        String version = json.path("version").asText("1.0.0");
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
            require(chunks.stream().anyMatch(chunk -> chunk.getRole() == EvidenceRole.ANSWER),
                    queryContext, "relevantChunks must contain at least one ANSWER role");
        }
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

