package com.shravan.jcode_intelligence.service.calls;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.shravan.jcode_intelligence.config.IntentRetrievalConfig;
import com.shravan.jcode_intelligence.enrichment.RepositoryEnrichmentStateStore;
import com.shravan.jcode_intelligence.dto.request.ChatRequest;
import com.shravan.jcode_intelligence.dto.response.CallEvidenceItem;
import com.shravan.jcode_intelligence.dto.response.CallLookupResponse;
import com.shravan.jcode_intelligence.dto.response.ChatResponse;
import com.shravan.jcode_intelligence.dto.response.ChunkResponse;
import com.shravan.jcode_intelligence.dto.response.GroupedSourceResponse;
import com.shravan.jcode_intelligence.llm.LLMClient;
import com.shravan.jcode_intelligence.llm.LLMResponse;
import com.shravan.jcode_intelligence.llm.ResponseFormatter;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import com.shravan.jcode_intelligence.model.calls.CallTarget;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentStatus;
import com.shravan.jcode_intelligence.model.enrichment.RepositoryEnrichmentState;
import com.shravan.jcode_intelligence.sparse.store.CallSiteIndexStore;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Dedicated backend service for repository-scoped, call-site-backed {@code ChatMode.CALLS} lookups.
 *
 * <p>Caller existence and locations come deterministically from {@link CallSiteIndexStore};
 * {@link LLMClient} is used solely to narrate already-verified structured results and never
 * determines whether callers exist.
 */
@Service
public class CallsService {

    private static final Logger log = LoggerFactory.getLogger(CallsService.class);
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_SUPPORTING_CHUNKS = 12;
    private static final Type MAP_TYPE = new TypeToken<Map<String, Object>>() {}.getType();

    private final CallSiteIndexStore callSiteIndexStore;
    private final LuceneGenerationStore luceneGenerationStore;
    private final JdbcTemplate jdbcTemplate;
    private final LLMClient llmClient;
    private final ResponseFormatter responseFormatter;
    private final IntentRetrievalConfig intentRetrievalConfig;
    private final RepositoryEnrichmentStateStore repositoryEnrichmentStateStore;
    private final Gson gson = new Gson();
    private final String vectorTableName;

    @Autowired
    public CallsService(
            CallSiteIndexStore callSiteIndexStore,
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore,
            @Autowired(required = false) JdbcTemplate jdbcTemplate,
            @Autowired(required = false) LLMClient llmClient,
            @Autowired(required = false) ResponseFormatter responseFormatter,
            @Autowired(required = false) IntentRetrievalConfig intentRetrievalConfig,
            @Value("${spring.ai.vectorstore.pgvector.table-name:vector_store}") String vectorTableName,
            @Autowired(required = false) RepositoryEnrichmentStateStore repositoryEnrichmentStateStore) {
        this.callSiteIndexStore = Objects.requireNonNull(callSiteIndexStore, "callSiteIndexStore must not be null");
        this.luceneGenerationStore = luceneGenerationStore;
        this.jdbcTemplate = jdbcTemplate;
        this.llmClient = llmClient;
        this.responseFormatter = responseFormatter;
        this.intentRetrievalConfig = intentRetrievalConfig;
        this.vectorTableName = validateTableName(vectorTableName);
        this.repositoryEnrichmentStateStore = repositoryEnrichmentStateStore;
    }

    public CallsService(
            CallSiteIndexStore callSiteIndexStore,
            LuceneGenerationStore luceneGenerationStore,
            JdbcTemplate jdbcTemplate,
            LLMClient llmClient,
            ResponseFormatter responseFormatter,
            IntentRetrievalConfig intentRetrievalConfig,
            String vectorTableName) {
        this(callSiteIndexStore, luceneGenerationStore, jdbcTemplate, llmClient,
                responseFormatter, intentRetrievalConfig, vectorTableName, null);
    }

    public CallsService(CallSiteIndexStore callSiteIndexStore,
                        LuceneGenerationStore luceneGenerationStore,
                        JdbcTemplate jdbcTemplate,
                        LLMClient llmClient) {
        this(callSiteIndexStore, luceneGenerationStore, jdbcTemplate, llmClient,
                new ResponseFormatter(), null, "vector_store");
    }

    public ChatResponse lookup(ChatRequest request) {
        long startNs = System.nanoTime();
        CallLookupResponse lookup = new CallLookupResponse();
        ChatResponse response = new ChatResponse();
        response.setSources(List.of());
        response.setGroupedSources(List.of());
        response.setCallLookup(lookup);

        if (request == null) {
            lookup.setStatus("INVALID_TARGET");
            lookup.setStatusMessage("Request must not be null.");
            response.setAnswer(lookup.getStatusMessage());
            lookup.setQueryLatencyMs(elapsedMs(startNs));
            return response;
        }

        String rawTarget = firstNonBlank(request.getCallTarget(), request.getQuery());
        String displayQuery = firstNonBlank(request.getQuery(), rawTarget);
        response.setQuery(displayQuery);
        lookup.setTarget(rawTarget);

        String repoId = request.getRepositoryId();
        lookup.setRepositoryId(repoId);

        CallTarget parsedTarget;
        try {
            parsedTarget = CallTargetParser.parse(rawTarget);
        } catch (IllegalArgumentException e) {
            lookup.setStatus("INVALID_TARGET");
            lookup.setStatusMessage(e.getMessage());
            response.setAnswer(e.getMessage());
            lookup.setQueryLatencyMs(elapsedMs(startNs));
            return response;
        }

        lookup.setNormalizedTarget(parsedTarget.displayTarget());
        lookup.setTargetKind(parsedTarget.kind().name());

        if (repoId == null || repoId.isBlank()) {
            lookup.setStatus("NOT_INDEXED");
            lookup.setStatusMessage("No active repository specified. Run 'use <repository>' first.");
            response.setAnswer(lookup.getStatusMessage());
            lookup.setQueryLatencyMs(elapsedMs(startNs));
            return response;
        }

        Integer rawTopK = request.getRawTopK();
        int bound = rawTopK == null
                ? DEFAULT_LIMIT
                : Math.max(1, Math.min(rawTopK, MAX_LIMIT));

        Boolean knownInVectorStore = checkRepositoryInVectorStore(repoId);
        CallSiteIndexStore.SearchResult result = callSiteIndexStore.search(
                repoId, parsedTarget, bound, knownInVectorStore);

        CallSiteIndexStore.IndexInspection inspection = result.inspection();
        lookup.setRepositoryId(inspection.repositoryId());
        lookup.setGenerationId(inspection.generationId());
        lookup.setSparseGenerationId(inspection.sparseGenerationId());
        if (inspection.schemaVersion() > 0) {
            lookup.setSchemaVersion(inspection.schemaVersion());
        }

        String enrichmentRequiredMessage = resolveEnrichmentRequiredMessage(repoId, inspection);
        if (enrichmentRequiredMessage != null) {
            lookup.setStatus(CallSiteIndexStore.IndexStatus.ENRICHMENT_REQUIRED.name());
            lookup.setStatusMessage(enrichmentRequiredMessage);
            response.setAnswer(enrichmentRequiredMessage);
            lookup.setQueryLatencyMs(elapsedMs(startNs));
            return response;
        }

        if (!inspection.isReady()) {
            lookup.setStatus(inspection.status().name());
            lookup.setStatusMessage(inspection.message());
            response.setAnswer(inspection.message());
            lookup.setQueryLatencyMs(elapsedMs(startNs));
            return response;
        }

        lookup.setConfirmedCalls(mapItems(result.confirmedCalls()));
        lookup.setInterfaceDispatchCandidates(mapItems(result.interfaceDispatchCandidates()));
        lookup.setMethodReferences(mapItems(result.methodReferences()));
        lookup.setUnresolvedCandidates(mapItems(result.unresolvedCandidates()));
        lookup.setRelatedSpringUsages(mapItems(result.relatedSpringUsages()));
        lookup.setTruncated(result.truncated());

        List<ChunkResponse> supportingChunks = fetchSupportingChunks(
                inspection.repositoryId(), inspection.revision(), result);
        List<GroupedSourceResponse> groupedSources = groupSupportingChunks(supportingChunks);
        response.setSources(supportingChunks);
        response.setGroupedSources(groupedSources);

        List<String> limits = buildAnalysisLimits(result, bound);
        lookup.setAnalysisLimits(limits);

        if (result.isEmpty()) {
            lookup.setStatus("NO_CALLERS");
            lookup.setStatusMessage("No direct callers, method references, interface dispatch candidates, or Spring usages found for '"
                    + parsedTarget.displayTarget() + "' in indexed repository '" + inspection.repositoryId() + "'.");
            response.setAnswer(lookup.getStatusMessage());
            long latency = elapsedMs(startNs);
            lookup.setQueryLatencyMs(latency);
            populateDebugMetricsIfEnabled(response, 0, latency);
            return response;
        }

        lookup.setStatus("FOUND");
        String deterministicSummary = buildFoundSummary(parsedTarget, result);
        lookup.setStatusMessage(deterministicSummary);
        response.setAnswer(deterministicSummary);

        if (!Boolean.FALSE.equals(request.getIncludeExplanation()) && llmClient != null) {
            try {
                String prompt = buildGroundedExplanationPrompt(parsedTarget, inspection.repositoryId(), result, supportingChunks);
                LLMResponse llmResp = llmClient.generate(prompt);
                String explanation = (llmResp != null) ? llmResp.text() : null;
                if (explanation != null && !explanation.isBlank()) {
                    response.setAnswer(explanation.trim());
                }
            } catch (Exception e) {
                log.warn("Optional LLM explanation failed for target '{}': {}", parsedTarget.displayTarget(), e.getMessage());
                limits.add("Optional LLM narrative was skipped because the LLM call failed: " + e.getMessage());
            }
        }

        long latency = elapsedMs(startNs);
        lookup.setQueryLatencyMs(latency);
        populateDebugMetricsIfEnabled(response, supportingChunks.size(), latency);
        return response;
    }

    private String resolveEnrichmentRequiredMessage(String repoId, CallSiteIndexStore.IndexInspection inspection) {
        if (inspection != null && inspection.status() == CallSiteIndexStore.IndexStatus.LEGACY_INDEX) {
            return null;
        }
        if (inspection != null && inspection.status() == CallSiteIndexStore.IndexStatus.ENRICHMENT_REQUIRED) {
            return inspection.message();
        }
        String liveSparseGen = resolveLiveSparseGeneration(repoId);
        if (repositoryEnrichmentStateStore != null) {
            try {
                java.util.Optional<RepositoryEnrichmentState> stateOpt =
                        repositoryEnrichmentStateStore.findByRepositoryId(repoId.trim());
                if (stateOpt.isPresent()) {
                    RepositoryEnrichmentState state = stateOpt.get();
                    boolean sameGeneration = (liveSparseGen == null || liveSparseGen.isBlank())
                            || liveSparseGen.equals(state.sparseGenerationId());
                    EnrichmentStatus effectiveStatus = repositoryEnrichmentStateStore.getEffectiveStatus(
                            repoId.trim(), liveSparseGen);
                    if (!sameGeneration) {
                        // A Stage 1 re-index advanced sparse_generation_id without Stage 2 being built for it yet
                        if (effectiveStatus == EnrichmentStatus.PROVENANCE_MISSING) {
                            return "Stage 1 source provenance is missing for repository '" + repoId
                                    + "'. Re-index Stage 1 to restore provenance.";
                        }
                        if (effectiveStatus == EnrichmentStatus.ABSENT
                                || effectiveStatus == EnrichmentStatus.FAILED
                                || effectiveStatus == EnrichmentStatus.BUILDING) {
                            return "Call-site index has not been built for repository '" + repoId
                                    + "'. Run structural enrichment first.";
                        }
                        // Otherwise state still claims READY/DEGRADED for a different sparseGenerationId -> genuine mismatch
                        return null;
                    }
                    if (effectiveStatus == EnrichmentStatus.PROVENANCE_MISSING) {
                        return "Stage 1 source provenance is missing for repository '" + repoId
                                + "'. Re-index Stage 1 to restore provenance.";
                    }
                    if (effectiveStatus == EnrichmentStatus.ABSENT
                            || effectiveStatus == EnrichmentStatus.FAILED
                            || effectiveStatus == EnrichmentStatus.BUILDING) {
                        return "Call-site index has not been built for repository '" + repoId
                                + "'. Run structural enrichment first.";
                    }
                    if (state.callSitesGenerationId() == null || state.callSitesGenerationId().isBlank()) {
                        return "Call-site index has not been built for repository '" + repoId
                                + "'. Run structural enrichment first.";
                    }
                    if (inspection != null && inspection.isReady()
                            && state.sparseGenerationId() != null && inspection.sparseGenerationId() != null
                            && !state.sparseGenerationId().equals(inspection.sparseGenerationId())) {
                        return "Call-site index generation (" + inspection.sparseGenerationId()
                                + ") is out of sync with enriched generation (" + state.sparseGenerationId()
                                + ") for repository '" + repoId + "'. Run structural enrichment first.";
                    }
                } else if (liveSparseGen != null && !liveSparseGen.isBlank()
                        && (inspection == null || !inspection.isReady())) {
                    return "Call-site index has not been built for repository '" + repoId
                            + "'. Run structural enrichment first.";
                }
            } catch (Exception e) {
                log.debug("Unable to check RepositoryEnrichmentStateStore during CallsService lookup for '{}': {}",
                        repoId, e.getMessage());
            }
        }
        return null;
    }

    private String resolveLiveSparseGeneration(String repoId) {
        if (luceneGenerationStore == null || !LuceneGenerationStore.isValidRepositoryId(repoId)) {
            return null;
        }
        try {
            return luceneGenerationStore.getCurrentGeneration(repoId.trim()).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private void populateDebugMetricsIfEnabled(ChatResponse response, int sourceCount, long latencyMs) {
        if (intentRetrievalConfig != null && intentRetrievalConfig.isDebugIntentEnabled()) {
            response.setClassifiedIntent("CALLS");
            response.setRetrievalStrategy("CALL_SITE_INDEX");
            response.setRetrievalLatencyMs(latencyMs);
            response.setRetrievedChunkCount(sourceCount);
            response.setSuppliedChunkCount(sourceCount);
            response.setOmittedChunkCount(0);
        }
    }

    private List<GroupedSourceResponse> groupSupportingChunks(List<ChunkResponse> sources) {
        if (sources == null || sources.isEmpty()) {
            return List.of();
        }
        if (responseFormatter != null) {
            return responseFormatter.groupSourcesByFile(sources);
        }
        return List.of();
    }

    private List<CallEvidenceItem> mapItems(List<CallSiteRecord> records) {
        if (records == null || records.isEmpty()) {
            return new ArrayList<>();
        }
        List<CallEvidenceItem> items = new ArrayList<>(records.size());
        for (CallSiteRecord r : records) {
            CallEvidenceItem item = new CallEvidenceItem();
            item.setKind(r.kind().name());
            item.setFilePath(r.callerFilePath());
            item.setLine(r.callLine());
            item.setCallerClass(r.callerClass());
            item.setCallerMethod(r.callerMethod());
            item.setCallerSignature(r.callerSignature());
            item.setCallerChunkId(r.callerChunkId());
            item.setCallerStartLine(r.callerStartLine());
            item.setCallerEndLine(r.callerEndLine());
            item.setInLambda(r.inLambda());
            item.setRecursive(r.recursive());
            item.setCalleeOwner(firstNonBlank(r.calleeOwnerSimple(), r.calleeOwnerFqn()));
            item.setCalleeName(r.calleeName());
            item.setCalleeSignature(r.calleeSignature());
            item.setReceiverExpression(r.receiverExpression());
            item.setReceiverType(firstNonBlank(r.receiverTypeSimple(), r.receiverTypeFqn()));
            item.setSnippet(r.snippet());
            item.setSpringBeanName(r.springBeanName());
            item.setSpringAnnotation(r.springAnnotation());
            item.setResolved(r.resolved());
            item.setSpringWiringVerified(r.springWiringVerified());
            item.setNote(r.resolutionNote());
            items.add(item);
        }
        return items;
    }

    private List<ChunkResponse> fetchSupportingChunks(String repositoryId,
                                                      String expectedRevision,
                                                      CallSiteIndexStore.SearchResult result) {
        Map<String, List<Integer>> callLinesByChunkId = new LinkedHashMap<>();
        collectChunkIds(result.confirmedCalls(), callLinesByChunkId);
        collectChunkIds(result.interfaceDispatchCandidates(), callLinesByChunkId);
        collectChunkIds(result.methodReferences(), callLinesByChunkId);
        collectChunkIds(result.relatedSpringUsages(), callLinesByChunkId);
        collectChunkIds(result.unresolvedCandidates(), callLinesByChunkId);

        if (callLinesByChunkId.isEmpty()) {
            return List.of();
        }

        List<String> boundedIds = callLinesByChunkId.keySet().stream().limit(MAX_SUPPORTING_CHUNKS).toList();
        Map<String, Document> byExactChunkId = new LinkedHashMap<>();
        Map<String, List<Document>> byParentCallableId = new LinkedHashMap<>();

        if (luceneGenerationStore != null) {
            try {
                for (Document doc : luceneGenerationStore.lookupByChunkIds(repositoryId, boundedIds)) {
                    indexRetrievedSupportingDoc(doc, expectedRevision, byExactChunkId, byParentCallableId);
                }
            } catch (Exception e) {
                log.debug("Sparse caller chunk lookup failed for '{}': {}", repositoryId, e.getMessage());
            }
        }

        if (jdbcTemplate != null) {
            List<String> missing = new ArrayList<>();
            for (String id : boundedIds) {
                if (needsDatabaseFallback(id, byExactChunkId, byParentCallableId, callLinesByChunkId)) {
                    missing.add(id);
                }
            }
            if (!missing.isEmpty()) {
                for (Document doc : lookupVectorStoreChunks(repositoryId, missing)) {
                    indexRetrievedSupportingDoc(doc, expectedRevision, byExactChunkId, byParentCallableId);
                }
            }
        }

        List<Document> orderedDocs = new ArrayList<>();
        Set<String> addedDocIds = new LinkedHashSet<>();
        for (String id : boundedIds) {
            Document exact = byExactChunkId.get(id);
            if (exact != null) {
                if (addedDocIds.add(docKey(exact))) {
                    orderedDocs.add(exact);
                }
                continue;
            }
            List<Document> fragments = byParentCallableId.get(id);
            if (fragments != null && !fragments.isEmpty()) {
                List<Integer> callLines = callLinesByChunkId.getOrDefault(id, List.of());
                List<Document> lineMatched = collectLineMatchedFragments(fragments, callLines);
                List<Document> selectedFragments = lineMatched.isEmpty() ? fragments : lineMatched;
                for (Document frag : selectedFragments) {
                    if (addedDocIds.add(docKey(frag))) {
                        orderedDocs.add(frag);
                    }
                }
            }
        }
        if (responseFormatter != null) {
            return responseFormatter.formatChunks(orderedDocs);
        }
        List<ChunkResponse> chunks = new ArrayList<>(orderedDocs.size());
        for (Document doc : orderedDocs) {
            chunks.add(toChunkResponse(doc, repositoryId));
        }
        return chunks;
    }

    private boolean needsDatabaseFallback(String chunkId,
                                          Map<String, Document> byExactChunkId,
                                          Map<String, List<Document>> byParentCallableId,
                                          Map<String, List<Integer>> callLinesByChunkId) {
        if (byExactChunkId.containsKey(chunkId)) {
            return false;
        }
        List<Document> fragments = byParentCallableId.get(chunkId);
        if (fragments == null || fragments.isEmpty()) {
            return true;
        }
        List<Integer> callLines = callLinesByChunkId.getOrDefault(chunkId, List.of());
        if (callLines.isEmpty()) {
            return false;
        }
        return !areAllCallLinesCovered(fragments, callLines);
    }

    private boolean areAllCallLinesCovered(List<Document> fragments, List<Integer> callLines) {
        for (int line : callLines) {
            if (fragments.stream().noneMatch(frag -> fragmentCoversLine(frag, line))) {
                return false;
            }
        }
        return true;
    }

    private List<Document> collectLineMatchedFragments(List<Document> fragments, List<Integer> callLines) {
        List<Document> lineMatched = new ArrayList<>();
        for (Document frag : fragments) {
            if (callLines.stream().anyMatch(line -> fragmentCoversLine(frag, line))) {
                lineMatched.add(frag);
            }
        }
        return lineMatched;
    }

    private boolean fragmentCoversLine(Document frag, int line) {
        int start = metaInt(frag.getMetadata(), "startLine");
        int end = metaInt(frag.getMetadata(), "endLine");
        return start > 0 && end >= start && line >= start && line <= end;
    }

    private void indexRetrievedSupportingDoc(Document doc,
                                             String expectedRevision,
                                             Map<String, Document> byExactChunkId,
                                             Map<String, List<Document>> byParentCallableId) {
        if (doc == null || !matchesRevision(doc.getMetadata(), expectedRevision)) {
            return;
        }
        String cid = metaString(doc.getMetadata(), "chunkId");
        if (cid != null && !cid.isBlank()) {
            byExactChunkId.putIfAbsent(cid, doc);
        }
        String parentCallableId = metaString(doc.getMetadata(), "parentCallableId");
        if ((parentCallableId == null || parentCallableId.isBlank()) && cid != null && cid.contains("::METHOD_FRAGMENT::")) {
            parentCallableId = cid.replace("::METHOD_FRAGMENT::", "::").replaceAll("#fragment\\d+$", "");
        }
        if (parentCallableId != null && !parentCallableId.isBlank()) {
            List<Document> list = byParentCallableId.computeIfAbsent(parentCallableId, k -> new ArrayList<>());
            String key = docKey(doc);
            if (list.stream().noneMatch(existing -> Objects.equals(docKey(existing), key))) {
                list.add(doc);
            }
        }
    }

    private static String docKey(Document doc) {
        String cid = metaString(doc.getMetadata(), "chunkId");
        return cid != null && !cid.isBlank() ? cid : doc.getId();
    }

    private void collectChunkIds(List<CallSiteRecord> records, Map<String, List<Integer>> target) {
        for (CallSiteRecord r : records) {
            if (r.callerChunkId() != null && !r.callerChunkId().isBlank()) {
                List<Integer> lines = target.computeIfAbsent(r.callerChunkId(), k -> new ArrayList<>());
                if (r.callLine() > 0) {
                    lines.add(r.callLine());
                }
            }
        }
    }

    private List<Document> lookupVectorStoreChunks(String repositoryId, Collection<String> chunkIds) {
        if (jdbcTemplate == null || chunkIds.isEmpty()) {
            return List.of();
        }
        try {
            String sql = "SELECT id, content, metadata FROM " + vectorTableName
                    + " WHERE (metadata->>'chunkId' = ANY (?) OR metadata->>'parentCallableId' = ANY (?))"
                    + " AND metadata->>'repositoryId' = ?";
            String[] idArray = chunkIds.toArray(new String[0]);
            return jdbcTemplate.query(sql, ps -> {
                var arr = ps.getConnection().createArrayOf("text", idArray);
                ps.setArray(1, arr);
                ps.setArray(2, arr);
                ps.setString(3, repositoryId);
            }, (rs, rowNum) -> {
                String id = rs.getString("id");
                String content = rs.getString("content");
                String metadataJson = rs.getString("metadata");
                Map<String, Object> metadata = new HashMap<>();
                if (metadataJson != null && !metadataJson.isBlank()) {
                    Map<String, Object> parsed = gson.fromJson(metadataJson, MAP_TYPE);
                    if (parsed != null) {
                        metadata.putAll(parsed);
                    }
                }
                return new Document(id != null ? id : "", content != null ? content : "", metadata);
            });
        } catch (Exception e) {
            log.debug("Vector store caller chunk lookup unavailable for '{}': {}", repositoryId, e.getMessage());
            return List.of();
        }
    }

    private Boolean checkRepositoryInVectorStore(String repositoryId) {
        if (jdbcTemplate == null || repositoryId == null || repositoryId.isBlank()) {
            return null;
        }
        try {
            return jdbcTemplate.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM " + vectorTableName + " WHERE metadata->>'repositoryId' = ?)",
                    Boolean.class,
                    repositoryId
            );
        } catch (Exception e) {
            return null;
        }
    }

    private boolean matchesRevision(Map<String, Object> metadata, String expectedRevision) {
        if (expectedRevision == null || expectedRevision.isBlank()) {
            return true;
        }
        String chunkRev = metaString(metadata, "revision");
        return chunkRev == null || chunkRev.isBlank() || expectedRevision.equals(chunkRev);
    }

    private ChunkResponse toChunkResponse(Document doc, String fallbackRepoId) {
        Map<String, Object> m = doc.getMetadata();
        return new ChunkResponse(
                metaString(m, "type"),
                firstNonBlank(metaString(m, "repositoryId"), fallbackRepoId),
                metaString(m, "packageName"),
                metaString(m, "className"),
                metaString(m, "elementName"),
                metaString(m, "signature"),
                metaString(m, "filePath"),
                metaInt(m, "startLine"),
                metaInt(m, "endLine"),
                doc.getText()
        );
    }

    private List<String> buildAnalysisLimits(CallSiteIndexStore.SearchResult result, int bound) {
        List<String> limits = new ArrayList<>();
        if (result.isEmpty()) {
            limits.add("Static AST call-site index covers indexed Java sources; reflective invocations, dynamic proxies, and external runtime callbacks are not traced.");
            return limits;
        }
        if (!result.interfaceDispatchCandidates().isEmpty()) {
            limits.add("Interface/polymorphic dispatch candidates are resolved statically to the declared interface/supertype; concrete runtime receiver selection is not resolved statically.");
        }
        if (!result.unresolvedCandidates().isEmpty()) {
            limits.add("Unresolved candidates could not be bound to a concrete declaring type statically (e.g., missing dependency types or unresolvable receivers).");
        }
        if (!result.relatedSpringUsages().isEmpty()) {
            limits.add("Spring DI (@Bean, constructor/field injection, @Async) wiring is statically inferred from annotations and types and is not verified against a running Spring context.");
        }
        if (result.truncated()) {
            limits.add("One or more evidence categories reached the per-category limit (" + bound + "); refine the target or increase limit.");
        }
        return limits;
    }

    private String buildFoundSummary(CallTarget target, CallSiteIndexStore.SearchResult result) {
        return String.format(
                "Call-site lookup for '%s': %d confirmed, %d interface dispatch, %d method reference(s), %d unresolved, %d Spring/DI usage(s).",
                target.displayTarget(),
                result.confirmedCalls().size(),
                result.interfaceDispatchCandidates().size(),
                result.methodReferences().size(),
                result.unresolvedCandidates().size(),
                result.relatedSpringUsages().size()
        );
    }

    private String buildGroundedExplanationPrompt(CallTarget target,
                                                  String repositoryId,
                                                  CallSiteIndexStore.SearchResult result,
                                                  List<ChunkResponse> supportingChunks) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are summarizing verified static call-site evidence for ASTra.\n");
        sb.append("Repository: ").append(repositoryId).append('\n');
        sb.append("Target: ").append(target.displayTarget()).append(" (").append(target.kind()).append(")\n\n");
        sb.append("Instructions:\n");
        sb.append("- Summarize ONLY the verified callers and usages listed below.\n");
        sb.append("- Do NOT invent additional callers or claim runtime Spring wiring/dispatch certainty where labeled static.\n");
        sb.append("- Keep confirmed calls, interface dispatch candidates, method references, unresolved candidates, and Spring usages clearly distinguished.\n\n");

        appendPromptSection(sb, "Confirmed Direct Calls", result.confirmedCalls());
        appendPromptSection(sb, "Interface / Polymorphic Dispatch Candidates", result.interfaceDispatchCandidates());
        appendPromptSection(sb, "Method References", result.methodReferences());
        appendPromptSection(sb, "Unresolved Call Candidates", result.unresolvedCandidates());
        appendPromptSection(sb, "Related Spring / DI Usages (Static Inference)", result.relatedSpringUsages());

        if (!supportingChunks.isEmpty()) {
            sb.append("Supporting Enclosing Source Chunks:\n");
            for (ChunkResponse chunk : supportingChunks) {
                sb.append("- ").append(chunk.getFilePath())
                        .append(" [").append(chunk.getClassName()).append(".").append(chunk.getElementName())
                        .append(" L").append(chunk.getStartLine()).append("-").append(chunk.getEndLine()).append("]\n");
                String text = chunk.getContent();
                if (text != null && !text.isBlank()) {
                    String clipped = text.length() > 800 ? text.substring(0, 800) + "\n..." : text;
                    sb.append("```java\n").append(clipped).append("\n```\n");
                }
            }
        }
        return sb.toString();
    }

    private void appendPromptSection(StringBuilder sb, String title, List<CallSiteRecord> records) {
        if (records.isEmpty()) {
            return;
        }
        sb.append(title).append(" (").append(records.size()).append("):\n");
        for (CallSiteRecord r : records) {
            sb.append("- ").append(r.callerFilePath()).append(":").append(r.callLine())
                    .append(" in ").append(r.callerClass()).append(".").append(r.callerMethod())
                    .append(r.inLambda() ? " [in lambda]" : "")
                    .append(r.recursive() ? " [recursive]" : "")
                    .append(" -> `").append(r.snippet()).append("`");
            if (r.resolutionNote() != null && !r.resolutionNote().isBlank()) {
                sb.append(" (").append(r.resolutionNote()).append(")");
            }
            sb.append('\n');
        }
        sb.append('\n');
    }

    private static String validateTableName(String tableName) {
        if (tableName == null || !tableName.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            return "vector_store";
        }
        return tableName;
    }

    private static String metaString(Map<String, Object> m, String key) {
        if (m == null) {
            return null;
        }
        Object v = m.get(key);
        return v == null ? null : v.toString();
    }

    private static int metaInt(Map<String, Object> m, String key) {
        if (m == null) {
            return 0;
        }
        Object v = m.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v == null) {
            return 0;
        }
        try {
            return Integer.parseInt(v.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b;
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}
