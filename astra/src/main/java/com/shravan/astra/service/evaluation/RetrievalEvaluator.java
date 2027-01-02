package com.shravan.astra.service.evaluation;

import com.shravan.astra.dto.response.BenchmarkSummaryDTO;
import com.shravan.astra.dto.response.CutoffMetricsDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.QueryQualityMetricsDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO.RetrievedChunkDTO;
import com.shravan.astra.dto.response.QueryBenchmarkResultDTO;
import com.shravan.astra.model.benchmark.BenchmarkQueryDefinition;
import com.shravan.astra.model.benchmark.EvidenceRole;
import com.shravan.astra.model.benchmark.ExpectedEdgeDefinition;
import com.shravan.astra.model.benchmark.RelevantChunkDefinition;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphPathStep;
import com.shravan.astra.service.retrieval.GraphEvidenceMerger;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import com.shravan.astra.util.DocumentIdGenerator;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic Information Retrieval evaluation engine.
 * Computes standard IR ranking metrics (Hit Rate, Recall, Precision, MRR, NDCG, Context Precision/Recall)
 * against ground-truth relevance annotations without external LLM dependencies.
 *
 * <p>Supports dynamic file-path normalization, symbol & signature stripping for overloaded methods,
 * interval line-range overlap, and configurable relevance thresholds.
 */
@Component
public class RetrievalEvaluator {

    public static final List<Integer> CUTOFFS = List.of(3, 5, 10, 20, 25, 50);
    public static final int MAX_CUTOFF = CUTOFFS.getLast();

    private static final Pattern TEMP_PATH_PREFIX_PATTERN = Pattern.compile("(?i)(?:astra-repo-[^/\\\\]+|Temp[/\\\\]astra-[^/\\\\]+|AppData[/\\\\]Local[/\\\\]Temp|/tmp)[/\\\\](.*)");
    private static final Pattern JAVA_SRC_PATTERN = Pattern.compile("(?i)(?:src[/\\\\](?:main|test)[/\\\\]java[/\\\\])(.*)");

    private int relevanceThreshold = 1;

    public RetrievalEvaluator() {
        this(1);
    }

    public RetrievalEvaluator(int relevanceThreshold) {
        this.relevanceThreshold = (relevanceThreshold > 0) ? relevanceThreshold : 1;
    }

    public int getRelevanceThreshold() {
        return relevanceThreshold;
    }

    public void setRelevanceThreshold(int relevanceThreshold) {
        this.relevanceThreshold = (relevanceThreshold > 0) ? relevanceThreshold : 1;
    }

    /**
     * Evaluates a ranked list of retrieved documents against expected relevant chunks for a query.
     */
    public QueryQualityMetricsDTO evaluateQuery(List<Document> documents,
                                                List<RelevantChunkDefinition> groundTruths,
                                                List<RetrievedChunkDTO> retrievedChunks) {
        return evaluateQuery(documents, groundTruths, retrievedChunks, documents != null ? documents.size() : 0);
    }

    /**
     * Evaluates all ranked documents against expected relevant chunks.
     * Graded relevance is preserved per chunk while metric consumption strictly credits each
     * ground-truth item at most once to prevent duplicate score inflation.
     *
     * @param documents ranked documents; null is treated as empty
     * @param groundTruths expected relevant chunks with graded relevance
     * @param retrievedChunks optional list to append chunk representations to
     * @param maxDisplayChunks maximum chunks to append; zero or less includes all
     * @return per-query quality metrics, or null when ground truth is null or empty
     */
    public QueryQualityMetricsDTO evaluateQuery(List<Document> documents,
                                                List<RelevantChunkDefinition> groundTruths,
                                                List<RetrievedChunkDTO> retrievedChunks,
                                                int maxDisplayChunks) {
        if (documents == null) {
            documents = List.of();
        }
        if (groundTruths == null || groundTruths.isEmpty()) {
            populateRetrievedChunks(documents, retrievedChunks, maxDisplayChunks);
            return null;
        }

        QueryQualityMetricsDTO metrics = new QueryQualityMetricsDTO();
        groundTruths = uniqueV2Judgments(groundTruths);

        List<Integer> anchorGrades = new ArrayList<>(documents.size());
        List<Integer> answerGrades = new ArrayList<>(documents.size());
        List<Integer> relevanceGrades = new ArrayList<>(documents.size());
        Set<RelevantChunkDefinition> satisfiedGts = new LinkedHashSet<>();
        Set<RelevantChunkDefinition> satisfiedRelevantGts = new LinkedHashSet<>();
        Set<RelevantChunkDefinition> remainingGts = new LinkedHashSet<>(groundTruths);
        Set<String> creditedV2Documents = new HashSet<>();

        int displayLimit = (maxDisplayChunks > 0) ? Math.min(maxDisplayChunks, documents.size()) : documents.size();

        for (int i = 0; i < documents.size(); i++) {
            Document doc = documents.get(i);

            // 1. Check matching against all ground truths for chunk evidence reporting
            RelevantChunkDefinition chunkBestGt = null;
            int chunkBestGrade = 0;
            String chunkMatchReason = null;

            for (RelevantChunkDefinition gt : groundTruths) {
                if (matches(doc, gt)) {
                    if (gt.getRelevance() > chunkBestGrade) {
                        chunkBestGrade = gt.getRelevance();
                        chunkBestGt = gt;
                        chunkMatchReason = getMatchReason(doc, gt);
                    }
                }
            }

            // 2. Consume from remaining ground truths for metric calculations (prevents duplicate inflation)
            RelevantChunkDefinition metricMatchedGt = null;
            int metricGrade = 0;

            for (RelevantChunkDefinition gt : remainingGts) {
                if (matches(doc, gt) && (!isV2Annotation(gt) || !creditedV2Documents.contains(doc.getId()))) {
                    if (gt.getRelevance() > metricGrade) {
                        metricGrade = gt.getRelevance();
                        metricMatchedGt = gt;
                    }
                }
            }

            if (metricMatchedGt != null && metricGrade > 0) {
                satisfiedGts.add(metricMatchedGt);
                if (metricMatchedGt.getRelevance() >= relevanceThreshold) {
                    satisfiedRelevantGts.add(metricMatchedGt);
                }
                remainingGts.remove(metricMatchedGt);
                if (isV2Annotation(metricMatchedGt)) {
                    creditedV2Documents.add(doc.getId());
                }
            }

            relevanceGrades.add(metricGrade);
            anchorGrades.add(metricMatchedGt != null && metricMatchedGt.getRole() == EvidenceRole.ANCHOR
                    && metricGrade >= relevanceThreshold ? metricGrade : 0);
            answerGrades.add(metricMatchedGt != null && metricMatchedGt.getRole() == EvidenceRole.ANSWER
                    && metricGrade >= relevanceThreshold ? metricGrade : 0);

            // Populate display chunk
            if (retrievedChunks != null && i < displayLimit) {
                Map<String, Object> meta = (doc != null) ? doc.getMetadata() : Map.of();
                String chunkId = String.valueOf(meta.getOrDefault("chunkId", ""));
                String filePath = String.valueOf(meta.getOrDefault("filePath", ""));
                String className = String.valueOf(meta.getOrDefault("className", ""));
                String elementName = String.valueOf(meta.getOrDefault("elementName", ""));
                String type = String.valueOf(meta.getOrDefault("type", ""));

                boolean isRel = (chunkBestGrade >= relevanceThreshold);
                String reason = chunkMatchReason;
                if (chunkBestGt != null && metricMatchedGt == null) {
                    reason = (reason != null ? reason : "MATCH") + " (DUPLICATE_OF_PREVIOUS_CHUNK)";
                }

                retrievedChunks.add(new RetrievedChunkDTO(
                        chunkId, filePath, className, elementName, type,
                        i + 1, isRel, chunkBestGrade > 0 ? chunkBestGrade : 0, reason
                ));
            }
        }

        int totalRelevantGt = (int) groundTruths.stream()
                .filter(gt -> gt.getRelevance() >= relevanceThreshold)
                .count();

        boolean hasRoles = groundTruths.stream().anyMatch(gt -> gt.getRole() != null);
        List<RelevantChunkDefinition> answers = hasRoles ? groundTruths.stream()
                .filter(gt -> gt.getRole() == EvidenceRole.ANSWER && gt.getRelevance() >= relevanceThreshold)
                .toList() : null;
        Map<Integer, CutoffMetricsDTO> cutoffMetrics = new LinkedHashMap<>();
        for (int cutoff : CUTOFFS) {
            List<Integer> prefix = relevanceGrades.subList(0, Math.min(cutoff, relevanceGrades.size()));
            List<Integer> answerPrefix = answerGrades.subList(0, Math.min(cutoff, answerGrades.size()));
            cutoffMetrics.put(cutoff, new CutoffMetricsDTO(
                    computeHitRate(prefix, cutoff),
                    computeRecallFromLedger(prefix, totalRelevantGt),
                    computePrecision(prefix, cutoff),
                    computeReciprocalRank(prefix),
                    computeNdcg(prefix, cutoff, groundTruths),
                    // AP@K is normalized by the smaller of K and the number of eligible judgments.
                    computeAveragePrecision(prefix, Math.min(cutoff, totalRelevantGt)),
                    hasRoles ? computeHitRate(answerPrefix, cutoff) : null,
                    hasRoles ? computeReciprocalRank(answerPrefix) : null,
                    hasRoles ? computeNdcg(answerPrefix, cutoff, answers) : null,
                    hasRoles ? computeReciprocalRank(anchorGrades.subList(0, prefix.size())) : null
            ));
        }
        metrics.setCutoffMetrics(cutoffMetrics);
        metrics.setReciprocalRank(computeReciprocalRank(relevanceGrades));
        metrics.setFirstRelevantRank(computeFirstRelevantRank(relevanceGrades));
        metrics.setContextPrecision(computeContextPrecision(relevanceGrades));
        metrics.setContextRecall(totalRelevantGt > 0 ? (double) satisfiedRelevantGts.size() / totalRelevantGt : 0.0);
        metrics.setAllEvidenceHit(totalRelevantGt > 0 && satisfiedRelevantGts.size() == totalRelevantGt ? 1.0 : 0.0);
        metrics.setAveragePrecision(computeAveragePrecision(relevanceGrades, totalRelevantGt));
        return metrics;
    }

    private double computeRecallFromLedger(List<Integer> grades, int totalRelevant) {
        return totalRelevant == 0 ? 0.0 : (double) grades.stream()
                .filter(grade -> grade >= relevanceThreshold).count() / totalRelevant;
    }

    private double computeAveragePrecision(List<Integer> grades, int totalRelevant) {
        if (totalRelevant == 0) {
            return 0.0;
        }
        int hits = 0;
        double precisionSum = 0;
        for (int i = 0; i < grades.size(); i++) {
            if (grades.get(i) >= relevanceThreshold) {
                hits++;
                precisionSum += (double) hits / (i + 1);
            }
        }
        return precisionSum / totalRelevant;
    }

    /**
     * V2 gold uses declaration identity and optional span as its judgment key.
     * Keep the highest grade if a caller supplies the same judgment more than once.
     */
    private static List<RelevantChunkDefinition> uniqueV2Judgments(List<RelevantChunkDefinition> groundTruths) {
        if (groundTruths.stream().noneMatch(gt -> isV2Annotation(gt) || gt.getRole() != null)) {
            return groundTruths;
        }
        Map<JudgmentIdentity, RelevantChunkDefinition> unique = new LinkedHashMap<>();
        for (RelevantChunkDefinition gt : groundTruths) {
            JudgmentIdentity key = new JudgmentIdentity(DocumentIdGenerator.normalizeFilePath(gt.getFilePath()),
                    gt.getOwner(), gt.getChunkType(), gt.getSymbol(), gt.getSignature(), gt.getStartLine(), gt.getEndLine());
            unique.merge(key, gt, (first, second) -> first.getRelevance() >= second.getRelevance() ? first : second);
        }
        return new ArrayList<>(unique.values());
    }

    private record JudgmentIdentity(String filePath, String owner, String chunkType, String symbol,
                                    String signature, Integer startLine, Integer endLine) {
    }

    /**
     * Evaluates post-trim supplied span coverage (counting signature-only evidence ONLY for shown spans)
     * and code-graph edge precision &amp; recall against {@code expectedEdges}.
     */
    public SuppliedAndEdgeMetrics evaluateSuppliedAndEdges(List<Document> suppliedDocuments,
                                                           List<RelevantChunkDefinition> groundTruths,
                                                           List<ExpectedEdgeDefinition> expectedEdges) {
        return evaluateSuppliedAndEdges(suppliedDocuments, null, groundTruths, expectedEdges, null);
    }

    /**
     * Evaluates post-trim supplied span coverage and code-graph edge precision &amp; recall against
     * {@code expectedEdges}. A non-null rendered triplet list is authoritative for any prompt size,
     * including an empty section. Only callers without rendering information use document metadata.
     */
    public SuppliedAndEdgeMetrics evaluateSuppliedAndEdges(List<Document> suppliedDocuments,
                                                           List<String> renderedTriplets,
                                                           List<RelevantChunkDefinition> groundTruths,
                                                           List<ExpectedEdgeDefinition> expectedEdges) {
        return evaluateSuppliedAndEdges(suppliedDocuments, renderedTriplets, groundTruths, expectedEdges, null);
    }

    /**
     * Evaluates post-trim supplied span coverage and code-graph edge precision &amp; recall across
     * primary {@code expectedEdges} and any {@code alternativeExpectedEdgePaths}, matching the
     * best-F1 path scoring semantics used by {@link #scoreEvidence}.
     */
    public SuppliedAndEdgeMetrics evaluateSuppliedAndEdges(List<Document> suppliedDocuments,
                                                           List<String> renderedTriplets,
                                                           List<RelevantChunkDefinition> groundTruths,
                                                           List<ExpectedEdgeDefinition> expectedEdges,
                                                           List<List<ExpectedEdgeDefinition>> alternativeExpectedEdgePaths) {
        List<Document> shown = suppliedDocuments != null ? suppliedDocuments : List.of();
        Double suppliedSpanFraction = null;
        Double suppliedAllEvidenceHit = null;
        int signatureOnlyMatches = 0;

        if (groundTruths != null && !groundTruths.isEmpty()) {
            List<RelevantChunkDefinition> required = groundTruths.stream()
                    .filter(gt -> gt != null && gt.getRelevance() >= relevanceThreshold)
                    .toList();
            if (!required.isEmpty()) {
                int matchedCount = 0;
                for (RelevantChunkDefinition gt : required) {
                    boolean matchedFull = false;
                    boolean matchedSigOnly = false;
                    for (Document doc : shown) {
                        if (matchesShownDocument(doc, gt)) {
                            if (isSignatureOnlyDoc(doc) || gt.isSignatureOnly() || "SIGNATURE".equals(gt.getEvidenceForm())) {
                                matchedSigOnly = true;
                            } else {
                                matchedFull = true;
                                break;
                            }
                        }
                    }
                    if (matchedFull) {
                        matchedCount++;
                    } else if (matchedSigOnly) {
                        matchedCount++;
                        signatureOnlyMatches++;
                    }
                }
                suppliedSpanFraction = (double) matchedCount / required.size();
                suppliedAllEvidenceHit = matchedCount == required.size() ? 1.0 : 0.0;
            }
        }

        List<List<ExpectedEdgeDefinition>> paths = collectExpectedEdgePaths(expectedEdges, alternativeExpectedEdgePaths);
        BestEdgePathScore bestEdges = paths.isEmpty()
                ? BestEdgePathScore.EMPTY
                : scoreBestEdgePath(paths, extractPredictedTriplets(shown, renderedTriplets));

        return new SuppliedAndEdgeMetrics(suppliedSpanFraction, suppliedAllEvidenceHit,
                bestEdges.precision(), bestEdges.recall(), signatureOnlyMatches);
    }

    private record BestEdgePathScore(Double precision, Double recall) {
        private static final BestEdgePathScore EMPTY = new BestEdgePathScore(null, null);
    }

    private static List<List<ExpectedEdgeDefinition>> collectExpectedEdgePaths(
            List<ExpectedEdgeDefinition> expectedEdges,
            List<List<ExpectedEdgeDefinition>> alternativeExpectedEdgePaths) {
        List<List<ExpectedEdgeDefinition>> paths = new ArrayList<>();
        if (expectedEdges != null && !expectedEdges.isEmpty()
                && expectedEdges.stream().anyMatch(Objects::nonNull)) {
            paths.add(expectedEdges);
        }
        if (alternativeExpectedEdgePaths != null) {
            for (List<ExpectedEdgeDefinition> alt : alternativeExpectedEdgePaths) {
                if (alt != null && !alt.isEmpty() && alt.stream().anyMatch(Objects::nonNull)) {
                    paths.add(alt);
                }
            }
        }
        return paths;
    }

    private static BestEdgePathScore scoreBestEdgePath(List<List<ExpectedEdgeDefinition>> paths,
                                                       List<String> triples) {
        if (paths == null || paths.isEmpty()) {
            return BestEdgePathScore.EMPTY;
        }
        List<String> distinctTriples = (triples == null) ? List.of() : triples.stream()
                .filter(t -> t != null && !t.isBlank())
                .distinct()
                .toList();
        Double precision = null;
        Double recall = null;
        double bestF1 = -1;
        for (var path : paths) {
            if (path == null || path.isEmpty()) {
                continue;
            }
            long matches = distinctTriples.stream()
                    .filter(t -> path.stream().anyMatch(e -> e != null && e.matchesTriplet(t)))
                    .count();
            double p = distinctTriples.isEmpty() ? 0.0 : (double) matches / distinctTriples.size();
            double r = path.stream()
                    .filter(e -> e != null && distinctTriples.stream().anyMatch(e::matchesTriplet))
                    .count() / (double) path.size();
            double f1 = (p + r == 0.0) ? 0.0 : 2.0 * p * r / (p + r);
            if (f1 > bestF1) {
                bestF1 = f1;
                precision = p;
                recall = r;
            }
        }
        return new BestEdgePathScore(precision, recall);
    }

    public record SuppliedAndEdgeMetrics(
            Double suppliedSpanFraction,
            Double suppliedAllEvidenceHit,
            Double edgePrecision,
            Double edgeRecall,
            int signatureOnlyMatchedCount
    ) {
    }

    /**
     * Checks whether a shown document satisfies {@code gt}. For signature-only documents or
     * signature-only ground truths, evidence is credited ONLY if the target symbol signature/declaration
     * appears in non-omission lines of the shown document text and overlaps any shown line bounds.
     */
    public boolean matchesShownDocument(Document shownDoc, RelevantChunkDefinition gt) {
        if (shownDoc == null || gt == null || shownDoc.getText() == null || shownDoc.getText().isBlank()) {
            return false;
        }
        if (isV2Annotation(gt)) {
            return matches(shownDoc, gt) && ("BODY".equals(gt.getEvidenceForm())
                    || shownTextContainsSymbolSignature(shownDoc.getText(), gt.getSymbol()));
        }
        if (isSignatureOnlyDoc(shownDoc) || gt.isSignatureOnly()) {
            return matchesShownSpanSignatureOnly(shownDoc, gt);
        }
        return matches(shownDoc, gt);
    }

    /**
     * Strictly verifies signature-only evidence against the rendered/shown text and span of {@code shownDoc}.
     * Never credits omitted summary signatures (e.g. {@code // ... additional method signatures omitted})
     * or spans outside {@code [startLine, endLine]}.
     */
    public boolean matchesShownSpanSignatureOnly(Document shownDoc, RelevantChunkDefinition gt) {
        if (shownDoc == null || gt == null || shownDoc.getText() == null || shownDoc.getText().isBlank()) {
            return false;
        }
        if (isV2Annotation(gt)) {
            return matchesShownDocument(shownDoc, gt);
        }
        Map<String, Object> meta = shownDoc.getMetadata();
        if (meta == null) {
            return false;
        }
        String rawGtPath = gt.getFilePath();
        String rawDocPath = String.valueOf(meta.getOrDefault("filePath", ""));
        if (rawGtPath != null && !rawGtPath.isBlank()) {
            if (!pathsMatch(cleanPath(rawDocPath), cleanPath(rawGtPath))) {
                return false;
            }
        }
        if (gt.getStartLine() != null || gt.getEndLine() != null) {
            Object docStartObj = meta.get("startLine");
            Object docEndObj = meta.get("endLine");
            if (docStartObj == null || docEndObj == null) {
                return false;
            }
            try {
                int docStart = Integer.parseInt(String.valueOf(docStartObj));
                int docEnd = Integer.parseInt(String.valueOf(docEndObj));
                if (!linesOverlap(docStart, docEnd, gt.getStartLine(), gt.getEndLine())) {
                    return false;
                }
            } catch (NumberFormatException e) {
                return false;
            }
        }
        String gtSym = gt.getSymbol();
        if (gtSym == null || gtSym.isBlank()) {
            return rawGtPath != null && !rawGtPath.isBlank();
        }
        String expectedOwner = extractExpectedOwner(gtSym);
        if (expectedOwner != null && !expectedOwner.isBlank()) {
            String docClass = stripSignature(String.valueOf(meta.getOrDefault("className", "")));
            boolean ownerOk = (!docClass.isBlank())
                    ? expectedOwner.equalsIgnoreCase(docClass)
                    : containsWholeIdentifier(shownDoc.getText(), expectedOwner);
            if (!ownerOk) {
                return false;
            }
        }
        return shownTextContainsSymbolSignature(shownDoc.getText(), stripSignature(gtSym));
    }

    private static boolean isSignatureOnlyDoc(Document doc) {
        if (doc == null || doc.getMetadata() == null) {
            return false;
        }
        Map<String, Object> meta = doc.getMetadata();
        Object sigOnly = meta.get("signatureOnly");
        if (Boolean.TRUE.equals(sigOnly) || "true".equalsIgnoreCase(String.valueOf(sigOnly))) {
            return true;
        }
        String type = String.valueOf(meta.getOrDefault("type", "")).toUpperCase(Locale.ROOT);
        return "SIGNATURE".equals(type);
    }

    private static boolean shownTextContainsSymbolSignature(String shownText, String baseSymbol) {
        if (shownText == null || shownText.isBlank() || baseSymbol == null || baseSymbol.isBlank()) {
            return false;
        }
        return containsWholeIdentifier(shownText, baseSymbol);
    }

    private static boolean containsWholeIdentifier(String shownText, String identifier) {
        if (shownText == null || shownText.isBlank() || identifier == null || identifier.isBlank()) {
            return false;
        }
        Pattern idPattern = Pattern.compile(
                "(?<![A-Za-z0-9_$])" + Pattern.quote(identifier) + "(?![A-Za-z0-9_$])",
                Pattern.CASE_INSENSITIVE);
        String[] lines = shownText.split("\\R");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || (trimmed.startsWith("//") && trimmed.contains("omitted"))) {
                continue;
            }
            if (idPattern.matcher(trimmed).find()) {
                return true;
            }
        }
        return false;
    }

    private static String extractExpectedOwner(String rawGtSymbol) {
        if (rawGtSymbol == null || rawGtSymbol.isBlank()) {
            return null;
        }
        String clean = rawGtSymbol.trim();
        int parenIdx = clean.indexOf('(');
        if (parenIdx >= 0) {
            clean = clean.substring(0, parenIdx).trim();
        }
        int hashIdx = clean.lastIndexOf('#');
        if (hashIdx > 0) {
            String owner = clean.substring(0, hashIdx).trim();
            int dot = owner.lastIndexOf('.');
            return dot >= 0 && dot < owner.length() - 1 ? owner.substring(dot + 1) : owner;
        }
        if (!clean.endsWith(".java")) {
            int dotIdx = clean.lastIndexOf('.');
            if (dotIdx > 0) {
                String owner = clean.substring(0, dotIdx).trim();
                int prevDot = owner.lastIndexOf('.');
                return prevDot >= 0 && prevDot < owner.length() - 1 ? owner.substring(prevDot + 1) : owner;
            }
        }
        return null;
    }

    public record EvidenceScore(Set<Integer> evidenceIds, Set<Integer> answerIds,
                                Double requiredEvidenceGroupCoverage, Boolean completePathSuccess,
                                Double edgePrecision, Double edgeRecall) {
        @com.fasterxml.jackson.annotation.JsonProperty("allGroupsHit")
        public Boolean allGroupsHit() {
            return requiredEvidenceGroupCoverage == null ? null : requiredEvidenceGroupCoverage == 1.0;
        }
    }

    public EvidenceScore scoreEvidence(BenchmarkQueryDefinition query,
                                       List<Document> documents, List<String> renderedTriplets) {
        if (documents == null) documents = List.of();
        List<Document> shown = documents == null ? List.of() : documents;
        Set<Integer> evidence = new TreeSet<>();
        Set<Integer> answers = new TreeSet<>();
        var chunks = query.getRelevantChunks();
        for (int i = 0; chunks != null && i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            if (chunk == null || chunk.getRelevance() < relevanceThreshold) continue;
            if (shown.stream().anyMatch(d -> renderedTriplets == null ? matches(d, chunk)
                    : matchesShownDocument(d, chunk))) {
                evidence.add(i + 1);
                if (chunk.getRole() == EvidenceRole.ANSWER) answers.add(i + 1);
            }
        }
        var groups = query.getRequiredEvidenceGroups();
        Double coverage = groups == null || groups.isEmpty() ? null : groups.stream()
                .filter(g -> g.alternativeEvidenceSets().stream().anyMatch(evidence::containsAll))
                .count() / (double) groups.size();
        List<List<ExpectedEdgeDefinition>> paths = collectExpectedEdgePaths(
                query.getExpectedEdges(), query.getAlternativeExpectedEdgePaths());
        List<String> triples = renderedTriplets == null ? extractPredictedTriplets(shown, null) : renderedTriplets;
        Boolean success = evaluateCompletePathSuccess(paths, shown, renderedTriplets, triples);
        // Compare precision/recall to the best matching valid path (F1, then original order).
        BestEdgePathScore bestEdges = scoreBestEdgePath(paths, triples);
        return new EvidenceScore(evidence, answers, coverage, success, bestEdges.precision(), bestEdges.recall());
    }

    private record PredictedEdge(
            String key,
            String triplet,
            String sourceNodeId,
            String targetNodeId,
            String sourceEndpoint,
            String targetEndpoint,
            String sourceFragmentGroup,
            String targetFragmentGroup
    ) {}

    /**
     * Evaluates whether at least one expected path is satisfied by a connected chain of predicted
     * edges, preferring structured {@link GraphPath} steps from retrieved documents (filtered by
     * {@code renderedTriplets} when present) and falling back to parsed triplet strings.
     */
    private static Boolean evaluateCompletePathSuccess(List<List<ExpectedEdgeDefinition>> paths,
                                                       List<Document> shown,
                                                       List<String> renderedTriplets,
                                                       List<String> triples) {
        if (paths == null || paths.isEmpty()) {
            return null;
        }
        Set<String> renderedFilter = null;
        if (renderedTriplets != null) {
            renderedFilter = new HashSet<>();
            for (String t : renderedTriplets) {
                if (t != null && !t.isBlank()) {
                    renderedFilter.add(t.trim());
                }
            }
        }
        Map<String, PredictedEdge> structured = new LinkedHashMap<>();
        boolean hasStructuredPaths = false;
        if (shown != null) {
            for (Document doc : shown) {
                if (doc == null || doc.getMetadata() == null) {
                    continue;
                }
                List<GraphPath> graphPaths = GraphEvidenceMerger.extractPaths(doc.getMetadata());
                if (!graphPaths.isEmpty()) {
                    hasStructuredPaths = true;
                }
                for (GraphPath gp : graphPaths) {
                    for (GraphPathStep step : gp.steps()) {
                        String triplet = step.toTriplet();
                        if (renderedFilter != null && !renderedFilter.contains(triplet.trim())) {
                            continue;
                        }
                        String sourceEndpoint = firstNonBlank(step.sourceBinding(), step.sourceLabel());
                        String targetEndpoint = firstNonBlank(step.targetBinding(), step.targetLabel());
                        String key = step.edgeId() + "|" + step.sourceNodeId() + "|" + step.targetNodeId() + "|" + triplet;
                        structured.putIfAbsent(key, new PredictedEdge(
                                key,
                                triplet,
                                step.sourceNodeId(),
                                step.targetNodeId(),
                                sourceEndpoint,
                                targetEndpoint,
                                step.sourceFragmentGroup(),
                                step.targetFragmentGroup()
                        ));
                    }
                }
            }
        }
        List<PredictedEdge> predictedEdges;
        if (hasStructuredPaths) {
            predictedEdges = List.copyOf(structured.values());
        } else {
            List<PredictedEdge> parsedTriplets = new ArrayList<>();
            if (triples != null) {
                for (String t : triples) {
                    ExpectedEdgeDefinition parsed = ExpectedEdgeDefinition.parseTriplet(t);
                    if (parsed != null) {
                        parsedTriplets.add(new PredictedEdge(
                                t, t, "", "", parsed.sourceSymbol(), parsed.targetSymbol(), null, null));
                    }
                }
            }
            predictedEdges = parsedTriplets;
        }
        if (predictedEdges.isEmpty()) {
            return false;
        }
        return paths.stream().anyMatch(path ->
                path != null && !path.isEmpty() && matchesConnectedChain(path, 0, null, predictedEdges, new boolean[predictedEdges.size()]));
    }

    /**
     * Verifies recursively that consecutive predicted edges matching {@code expectedPath} connect at
     * identical endpoints without reusing the same edge entry.
     */
    private static boolean matchesConnectedChain(List<ExpectedEdgeDefinition> expectedPath,
                                                 int index,
                                                 PredictedEdge previous,
                                                 List<PredictedEdge> predictedEdges,
                                                 boolean[] used) {
        if (index == expectedPath.size()) {
            return true;
        }
        ExpectedEdgeDefinition expected = expectedPath.get(index);
        if (expected == null) {
            return false;
        }
        for (int i = 0; i < predictedEdges.size(); i++) {
            if (used[i]) {
                continue;
            }
            PredictedEdge candidate = predictedEdges.get(i);
            if (!expected.matchesTriplet(candidate.triplet())) {
                continue;
            }
            if (previous != null && !consecutiveEndpointsMatch(previous, candidate)) {
                continue;
            }
            used[i] = true;
            if (matchesConnectedChain(expectedPath, index + 1, candidate, predictedEdges, used)) {
                return true;
            }
            used[i] = false;
        }
        return false;
    }

    /**
     * Compares the target endpoint of {@code previous} and the source endpoint of {@code next},
     * accepting identical node IDs, matching nonblank scoped fragment-group keys across physical
     * fragments of the same callable, or (when node IDs are absent) exact normalized binding/label equality.
     */
    private static boolean consecutiveEndpointsMatch(PredictedEdge previous, PredictedEdge next) {
        String prevNode = previous.targetNodeId();
        String nextNode = next.sourceNodeId();
        if (prevNode != null && !prevNode.isBlank() && nextNode != null && !nextNode.isBlank()) {
            if (prevNode.trim().equals(nextNode.trim())) {
                return true;
            }
            return matchingFragmentGroup(previous.targetFragmentGroup(), next.sourceFragmentGroup());
        }
        if (matchingFragmentGroup(previous.targetFragmentGroup(), next.sourceFragmentGroup())) {
            return true;
        }
        String prevSymbol = normalizeEndpoint(previous.targetEndpoint());
        String nextSymbol = normalizeEndpoint(next.sourceEndpoint());
        return !prevSymbol.isEmpty() && prevSymbol.equals(nextSymbol);
    }

    private static boolean matchingFragmentGroup(String prevGroup, String nextGroup) {
        return prevGroup != null && !prevGroup.isBlank()
                && nextGroup != null && !nextGroup.isBlank()
                && prevGroup.trim().equals(nextGroup.trim());
    }

    private static String normalizeEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.trim().replace('#', '.').replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return fallback != null ? fallback : "";
    }

    static List<String> extractPredictedTriplets(List<Document> docs, List<String> renderedTriplets) {
        if (renderedTriplets != null) {
            Set<String> renderedUnique = new LinkedHashSet<>();
            for (String t : renderedTriplets) {
                if (t != null && !t.isBlank()) {
                    renderedUnique.add(t.trim());
                }
            }
            return List.copyOf(renderedUnique);
        }
        if (docs == null || docs.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (Document doc : docs) {
            if (doc == null || doc.getMetadata() == null) {
                continue;
            }
            Object raw = doc.getMetadata().get(RetrievalConstants.METADATA_GRAPH_TRIPLETS);
            if (raw instanceof Collection<?> coll) {
                for (Object o : coll) {
                    if (o != null && !o.toString().isBlank()) {
                        unique.add(o.toString().trim());
                    }
                }
            } else if (raw instanceof String s && !s.isBlank()) {
                for (String part : s.split("\\R")) {
                    if (!part.isBlank()) {
                        unique.add(part.trim());
                    }
                }
            }
        }
        return List.copyOf(unique);
    }

    /**
     * Evaluates quality metrics specifically for the delivered context boundary
     * (e.g. topK budgeted documents).
     */
    public QueryQualityMetricsDTO evaluateDeliveredContext(List<Document> deliveredDocuments,
                                                           List<RelevantChunkDefinition> groundTruths) {
        return evaluateQuery(deliveredDocuments, groundTruths, null, deliveredDocuments != null ? deliveredDocuments.size() : 0);
    }

    private Integer computeFirstRelevantRank(List<Integer> grades) {
        if (grades == null || grades.isEmpty()) {
            return 0;
        }
        for (int i = 0; i < grades.size(); i++) {
            if (grades.get(i) >= relevanceThreshold) {
                return i + 1;
            }
        }
        return 0;
    }

    /**
     * Populates retrieved chunk representations when ground truth is not provided.
     */
    public void populateRetrievedChunks(List<Document> documents, List<RetrievedChunkDTO> retrievedChunks) {
        populateRetrievedChunks(documents, retrievedChunks, documents != null ? documents.size() : 0);
    }

    public void populateRetrievedChunks(List<Document> documents, List<RetrievedChunkDTO> retrievedChunks, int maxDisplayChunks) {
        if (documents == null || retrievedChunks == null) return;
        int displayLimit = (maxDisplayChunks > 0) ? Math.min(maxDisplayChunks, documents.size()) : documents.size();
        for (int i = 0; i < displayLimit; i++) {
            Document doc = documents.get(i);
            Map<String, Object> meta = (doc != null) ? doc.getMetadata() : Map.of();
            String chunkId = String.valueOf(meta.getOrDefault("chunkId", ""));
            String filePath = String.valueOf(meta.getOrDefault("filePath", ""));
            String className = String.valueOf(meta.getOrDefault("className", ""));
            String elementName = String.valueOf(meta.getOrDefault("elementName", ""));
            String type = String.valueOf(meta.getOrDefault("type", ""));

            retrievedChunks.add(new RetrievedChunkDTO(
                    chunkId, filePath, className, elementName, type,
                    i + 1, null, null, null
            ));
        }
    }

    /**
     * Returns the list of ground-truth chunks that were not matched by any retrieved document.
     */
    public List<RelevantChunkDefinition> findUnmatchedGroundTruths(List<Document> documents, List<RelevantChunkDefinition> groundTruths) {
        if (groundTruths == null || groundTruths.isEmpty()) {
            return List.of();
        }
        if (documents == null || documents.isEmpty()) {
            return new ArrayList<>(groundTruths);
        }
        List<RelevantChunkDefinition> unmatched = new ArrayList<>();
        for (RelevantChunkDefinition gt : groundTruths) {
            boolean found = false;
            for (Document doc : documents) {
                if (matches(doc, gt)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                unmatched.add(gt);
            }
        }
        return unmatched;
    }

    /**
     * Aggregates query results into a summary.
     */
    public BenchmarkSummaryDTO aggregateSummary(List<QueryBenchmarkResultDTO> results,
                                               long totalDurationMs,
                                               int timeoutCount) {
        BenchmarkSummaryDTO summary = new BenchmarkSummaryDTO();
        summary.setTotalQueries(results.size());
        summary.setTotalDurationMs(totalDurationMs);
        summary.setTimeoutCount(timeoutCount);

        if (results.isEmpty()) {
            return summary;
        }

        int successCount = 0;
        int failureCount = 0;
        List<QueryQualityMetricsDTO> annotatedMetrics = new ArrayList<>();
        List<QueryQualityMetricsDTO> edgeMetrics = new ArrayList<>();

        long sumTotalLatency = 0;
        long sumEmbeddingLatency = 0;
        long sumVectorSearchLatency = 0;
        long sumRerankingLatency = 0;
        long sumRetrievedChunks = 0;
        List<Long> totalLatencies = new ArrayList<>();

        for (QueryBenchmarkResultDTO r : results) {
            boolean success = "SUCCESS".equalsIgnoreCase(r.getStatus());
            if (success) {
                successCount++;
            } else {
                failureCount++;
            }
            QueryQualityMetricsDTO qm = success ? r.getQualityMetrics() : failedMetrics(r);
            if (r.isHasGroundTruth()) {
                annotatedMetrics.add(qm != null ? qm : failedMetrics(r));
            }
            if (qm != null) {
                edgeMetrics.add(qm);
            }

            if (r.getOperationalMetrics() != null) {
                long totalLatency = r.getOperationalMetrics().getTotalLatencyMs();
                sumTotalLatency += totalLatency;
                totalLatencies.add(totalLatency);
                sumEmbeddingLatency += r.getOperationalMetrics().getEmbeddingLatencyMs();
                sumVectorSearchLatency += r.getOperationalMetrics().getVectorSearchLatencyMs();
                sumRerankingLatency += r.getOperationalMetrics().getRerankingLatencyMs();
                sumRetrievedChunks += r.getOperationalMetrics().getRetrievedChunkCount();
            } else {
                totalLatencies.add(0L);
            }
        }

        summary.setSuccessfulQueries(successCount);
        summary.setFailedQueries(failureCount);
        summary.setFailureCount(failureCount);

        summary.setHasGroundTruth(!annotatedMetrics.isEmpty());
        if (!annotatedMetrics.isEmpty()) {
            Map<Integer, CutoffMetricsDTO> cutoffs = new LinkedHashMap<>();
            for (int cutoff : CUTOFFS) {
                List<CutoffMetricsDTO> values = annotatedMetrics.stream().map(qm -> qm.metricsAt(cutoff))
                        .filter(Objects::nonNull).toList();
                cutoffs.put(cutoff, new CutoffMetricsDTO(
                        mean(values, CutoffMetricsDTO::hitRate),
                        mean(values, CutoffMetricsDTO::recall),
                        mean(values, CutoffMetricsDTO::precision),
                        mean(values, CutoffMetricsDTO::reciprocalRank),
                        mean(values, CutoffMetricsDTO::ndcg),
                        mean(values, CutoffMetricsDTO::averagePrecision),
                        mean(values, CutoffMetricsDTO::answerHitRate),
                        mean(values, CutoffMetricsDTO::answerReciprocalRank),
                        mean(values, CutoffMetricsDTO::answerNdcg),
                        mean(values, CutoffMetricsDTO::anchorOnlyMrr)
                ));
            }
            summary.setCutoffMetrics(cutoffs);
            summary.setMrr(mean(annotatedMetrics, QueryQualityMetricsDTO::getReciprocalRank));
            summary.setMap(mean(annotatedMetrics, QueryQualityMetricsDTO::getAveragePrecision));
            summary.setContextPrecision(mean(annotatedMetrics, QueryQualityMetricsDTO::getContextPrecision));
            summary.setContextRecall(mean(annotatedMetrics, QueryQualityMetricsDTO::getContextRecall));
            summary.setAllEvidenceHitRate(mean(annotatedMetrics, QueryQualityMetricsDTO::getAllEvidenceHit));
            summary.setSuppliedSpanFraction(mean(annotatedMetrics, QueryQualityMetricsDTO::getSuppliedSpanFraction));
            summary.setSuppliedAllEvidenceHitRate(mean(annotatedMetrics, QueryQualityMetricsDTO::getSuppliedAllEvidenceHit));
        }
        summary.setEdgePrecision(mean(edgeMetrics, QueryQualityMetricsDTO::getEdgePrecision));
        summary.setEdgeRecall(mean(edgeMetrics, QueryQualityMetricsDTO::getEdgeRecall));

        int nTotal = results.size();
        summary.setAvgTotalLatencyMs(round((double) sumTotalLatency / nTotal));
        summary.setAvgEmbeddingLatencyMs(round((double) sumEmbeddingLatency / nTotal));
        summary.setAvgVectorSearchLatencyMs(round((double) sumVectorSearchLatency / nTotal));
        summary.setAvgRerankingLatencyMs(round((double) sumRerankingLatency / nTotal));
        summary.setAvgRetrievedChunks(round((double) sumRetrievedChunks / nTotal));

        Collections.sort(totalLatencies);
        summary.setP50LatencyMs(round(computePercentile(totalLatencies, 50.0)));
        summary.setP95LatencyMs(round(computePercentile(totalLatencies, 95.0)));
        summary.setMaxLatencyMs(round(totalLatencies.isEmpty() ? 0.0 : (double) totalLatencies.get(totalLatencies.size() - 1)));

        return summary;
    }

    private QueryQualityMetricsDTO failedMetrics(QueryBenchmarkResultDTO result) {
        QueryQualityMetricsDTO recorded = result.getQualityMetrics();
        boolean hasRoles = recorded != null && recorded.getAnswerHitRateAt3() != null;
        List<RelevantChunkDefinition> unmatched = result.getUnmatchedGroundTruths();
        hasRoles |= unmatched != null && unmatched.stream().anyMatch(gt -> gt != null && gt.getRole() != null);
        QueryQualityMetricsDTO zero = zeroMetrics(hasRoles);
        if (recorded != null) {
            if (recorded.getSuppliedSpanFraction() != null) zero.setSuppliedSpanFraction(0.0);
            if (recorded.getSuppliedAllEvidenceHit() != null) zero.setSuppliedAllEvidenceHit(0.0);
            if (recorded.getEdgePrecision() != null) zero.setEdgePrecision(0.0);
            if (recorded.getEdgeRecall() != null) zero.setEdgeRecall(0.0);
        }
        return zero;
    }

    /**
     * Builds zeroed retrieval quality metrics from non-null ground truths without re-running
     * document evaluation (safe to call from failure handlers when annotations are malformed).
     */
    public static QueryQualityMetricsDTO zeroMetricsForGroundTruths(List<RelevantChunkDefinition> safeGroundTruths) {
        boolean hasRoles = safeGroundTruths != null
                && safeGroundTruths.stream().anyMatch(gt -> gt != null && gt.getRole() != null);
        return zeroMetrics(hasRoles);
    }

    private static QueryQualityMetricsDTO zeroMetrics(boolean hasRoles) {
        QueryQualityMetricsDTO zero = new QueryQualityMetricsDTO();
        Map<Integer, CutoffMetricsDTO> cutoffs = new LinkedHashMap<>();
        Double answerZero = hasRoles ? 0.0 : null;
        for (int cutoff : CUTOFFS) {
            cutoffs.put(cutoff, new CutoffMetricsDTO(0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                    answerZero, answerZero, answerZero, answerZero));
        }
        zero.setCutoffMetrics(cutoffs);
        zero.setReciprocalRank(0.0);
        zero.setContextPrecision(0.0);
        zero.setContextRecall(0.0);
        zero.setAllEvidenceHit(0.0);
        zero.setAveragePrecision(0.0);
        return zero;
    }

    private <T> Double mean(List<T> metrics, java.util.function.Function<T, Double> getter) {
        OptionalDouble average = metrics.stream().map(getter).filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue).average();
        return average.isPresent() ? round(average.getAsDouble()) : null;
    }

    public double computePercentile(List<Long> sortedValues, double percentile) {
        if (sortedValues == null || sortedValues.isEmpty()) {
            return 0.0;
        }
        int n = sortedValues.size();
        int index = (int) Math.ceil((percentile / 100.0) * n) - 1;
        if (index < 0) index = 0;
        if (index >= n) index = n - 1;
        return sortedValues.get(index);
    }

    // ── Metric Calculation Helpers ────────────────────────────

    public double computeHitRate(List<Integer> grades, int k) {
        if (grades == null || grades.isEmpty() || k <= 0) return 0.0;
        int limit = Math.min(k, grades.size());
        for (int i = 0; i < limit; i++) {
            if (grades.get(i) >= relevanceThreshold) {
                return 1.0;
            }
        }
        return 0.0;
    }

    public double computeRecall(List<Integer> grades, int k, int totalRelevantGt,
                                List<Document> documents, List<RelevantChunkDefinition> groundTruths) {
        if (grades == null || k <= 0) return 0.0;
        return computeRecallFromLedger(grades.subList(0, Math.min(k, grades.size())), totalRelevantGt);
    }

    public double computePrecision(List<Integer> grades, int k) {
        if (k <= 0 || grades == null || grades.isEmpty()) return 0.0;
        int limit = Math.min(k, grades.size());
        long relevantCount = 0;
        for (int i = 0; i < limit; i++) {
            if (grades.get(i) >= relevanceThreshold) {
                relevantCount++;
            }
        }
        return (double) relevantCount / k;
    }

    public double computeReciprocalRank(List<Integer> grades) {
        if (grades == null || grades.isEmpty()) return 0.0;
        for (int i = 0; i < grades.size(); i++) {
            if (grades.get(i) >= relevanceThreshold) {
                return 1.0 / (i + 1);
            }
        }
        return 0.0;
    }

    public double computeNdcg(List<Integer> grades, int k, List<RelevantChunkDefinition> groundTruths) {
        if (k <= 0 || grades == null || grades.isEmpty() || groundTruths == null || groundTruths.isEmpty()) return 0.0;
        int limit = Math.min(k, grades.size());

        // DCG@K using graded relevance: gain = 2^grade - 1
        double dcg = 0.0;
        for (int i = 0; i < limit; i++) {
            int grade = grades.get(i);
            if (grade > 0) {
                double gain = Math.pow(2.0, grade) - 1.0;
                double discount = Math.log(i + 2) / Math.log(2.0); // log2(rank + 1)
                dcg += gain / discount;
            }
        }

        // Ideal DCG@K (IDCG) using all positive ground-truth grades sorted descending
        List<Integer> idealGrades = new ArrayList<>();
        for (RelevantChunkDefinition gt : groundTruths) {
            if (gt.getRelevance() > 0) {
                idealGrades.add(gt.getRelevance());
            }
        }
        idealGrades.sort(Collections.reverseOrder());

        double idcg = 0.0;
        int idcgLimit = Math.min(k, idealGrades.size());
        for (int i = 0; i < idcgLimit; i++) {
            int grade = idealGrades.get(i);
            double gain = Math.pow(2.0, grade) - 1.0;
            double discount = Math.log(i + 2) / Math.log(2.0);
            idcg += gain / discount;
        }

        if (idcg == 0.0) {
            return 0.0;
        }

        return Math.min(1.0, dcg / idcg);
    }

    public double computeContextPrecision(List<Integer> grades) {
        if (grades == null || grades.isEmpty()) return 0.0;

        int totalRelevant = 0;
        double sumPrecision = 0.0;

        for (int k = 1; k <= grades.size(); k++) {
            if (grades.get(k - 1) >= relevanceThreshold) {
                totalRelevant++;
                double precisionAtK = (double) totalRelevant / k;
                sumPrecision += precisionAtK;
            }
        }

        if (totalRelevant == 0) {
            return 0.0;
        }

        return sumPrecision / totalRelevant;
    }

    // ── Matching Engine ────────────────────────────────────────

    /**
     * Determines whether a retrieved document matches the specified ground-truth chunk definition.
     */
    public boolean matches(Document doc, RelevantChunkDefinition gt) {
        return getMatchReason(doc, gt) != null;
    }

    /**
     * Evaluates matching between doc and ground truth, returning a descriptive reason
     * string when matched or {@code null} when not matched.
     */
    public String getMatchReason(Document doc, RelevantChunkDefinition gt) {
        if (doc == null || gt == null) return null;
        if (isV2Annotation(gt)) {
            return matchesV2(doc, gt) ? "V2_IDENTITY_AND_EVIDENCE_MATCH" : null;
        }

        Map<String, Object> meta = doc.getMetadata();
        if (meta == null) return null;

        String rawDocPath = String.valueOf(meta.getOrDefault("filePath", ""));
        String rawGtPath = gt.getFilePath();

        boolean hasGtPath = (rawGtPath != null && !rawGtPath.isBlank());
        boolean hasGtSymbol = (gt.getSymbol() != null && !gt.getSymbol().isBlank());

        if (!hasGtPath && !hasGtSymbol) {
            return null; // Definition with neither path nor symbol matches nothing
        }

        // 1. Path Matching
        if (hasGtPath) {
            String cleanDoc = cleanPath(rawDocPath);
            String cleanGt = cleanPath(rawGtPath);
            if (!pathsMatch(cleanDoc, cleanGt)) {
                return null;
            }
        }

        // 2. Symbol Matching
        String symbolReason = null;
        if (hasGtSymbol) {
            String docElem = String.valueOf(meta.getOrDefault("elementName", ""));
            String docClass = String.valueOf(meta.getOrDefault("className", ""));
            String docMethod = String.valueOf(meta.getOrDefault("methodName", ""));
            String docType = String.valueOf(meta.getOrDefault("type", "")).toUpperCase(Locale.ROOT);

            symbolReason = checkSymbolMatch(meta, docElem, docClass, docMethod, docType, gt.getSymbol(), hasGtPath);
            if (symbolReason == null) {
                return null;
            }
        }

        // 3. Line Range Overlap
        boolean hasGtLines = (gt.getStartLine() != null || gt.getEndLine() != null);
        if (hasGtLines) {
            Object docStartObj = meta.get("startLine");
            Object docEndObj = meta.get("endLine");
            if (docStartObj != null && docEndObj != null) {
                try {
                    int docStart = Integer.parseInt(String.valueOf(docStartObj));
                    int docEnd = Integer.parseInt(String.valueOf(docEndObj));
                    if (!linesOverlap(docStart, docEnd, gt.getStartLine(), gt.getEndLine())) {
                        return null;
                    }
                } catch (NumberFormatException ignored) {
                    // Non-integer line boundaries skip strict line rejection
                }
            }
        }

        // Build descriptive match reason
        if (hasGtPath && hasGtSymbol && hasGtLines) {
            return "PATH_SYMBOL_LINE_MATCH (" + symbolReason + ")";
        } else if (hasGtPath && hasGtSymbol) {
            return "PATH_AND_SYMBOL_MATCH (" + symbolReason + ")";
        } else if (hasGtPath) {
            return "PATH_ONLY_MATCH";
        } else {
            return "SYMBOL_ONLY_MATCH (" + symbolReason + ")";
        }
    }

    private static boolean isV2Annotation(RelevantChunkDefinition gt) {
        return gt.getOwner() != null || gt.getChunkType() != null
                || gt.getSignature() != null || gt.getEvidenceForm() != null;
    }

    private boolean matchesV2(Document doc, RelevantChunkDefinition gt) {
        Map<String, Object> meta = doc.getMetadata();
        String expectedPath = DocumentIdGenerator.normalizeFilePath(gt.getFilePath());
        String actualPath = DocumentIdGenerator.normalizeFilePath(firstMetaText(meta, "filePath"));
        if (expectedPath.isBlank() || !actualPath.equals(expectedPath)) {
            return false;
        }
        String chunkId = firstMetaText(meta, "chunkId");
        if (chunkId == null || !chunkId.contains("::") || gt.getOwner() == null
                || !chunkId.substring(0, chunkId.indexOf("::")).equals(gt.getOwner())) {
            return false;
        }
        String type = firstMetaText(meta, "type");
        String expectedType = gt.getChunkType();
        if (expectedType == null) {
            return false;
        }
        boolean fragment = "METHOD_FRAGMENT".equals(type);
        if (fragment) {
            String parentCallableId = firstMetaText(meta, "parentCallableId");
            if (parentCallableId == null || !parentCallableId.contains("::" + expectedType + "::")) {
                return false;
            }
        } else if (!expectedType.equals(type)) {
            return false;
        }
        boolean callable = "METHOD".equals(expectedType) || "CONSTRUCTOR".equals(expectedType);
        if (callable) {
            if (gt.getSignature() == null || gt.getSymbol() == null
                    || !gt.getSignature().startsWith(gt.getSymbol() + "(")
                    || !gt.getSignature().equals(firstMetaText(meta, "identityKey"))) {
                return false;
            }
        } else if (gt.getSymbol() == null || !gt.getSymbol().equals(firstMetaText(meta, "elementName"))) {
            if (!"FIELD".equals(expectedType) || !declaresField(meta, gt.getSymbol())) {
                return false;
            }
        }
        Integer start = gt.getStartLine();
        Integer end = gt.getEndLine();
        if (start != null || end != null) {
            if (start == null || end == null || start <= 0 || end < start) {
                return false;
            }
            try {
                int docStart = Integer.parseInt(String.valueOf(meta.get("startLine")));
                int docEnd = Integer.parseInt(String.valueOf(meta.get("endLine")));
                if (docStart <= 0 || docEnd < docStart || !linesOverlap(docStart, docEnd, start, end)) {
                    return false;
                }
            } catch (NumberFormatException e) {
                return false;
            }
        }
        String form = gt.getEvidenceForm();
        if ("BODY".equals(form)) {
            return callable && !isSignatureOnlyDoc(doc)
                    && !"true".equalsIgnoreCase(String.valueOf(meta.get("summarized")))
                    && (fragment || containsCallableBody(doc.getText(), gt.getSymbol()));
        }
        return "DECLARATION".equals(form) || "SIGNATURE".equals(form);
    }

    private static boolean containsCallableBody(String text, String symbol) {
        if (text == null || symbol == null) {
            return false;
        }
        // Compact record constructors omit the parameter list.
        Pattern body = Pattern.compile("(?<![\\p{javaJavaIdentifierPart}])" + Pattern.quote(symbol)
                + "\\s*(?:\\([^;{}]*\\)\\s*(?:throws\\s+[^;{}]+)?)?\\{");
        return body.matcher(text).find();
    }

    private static boolean declaresField(Map<String, Object> meta, String symbol) {
        return meta.get("relationships") instanceof Map<?, ?> relationships
                && relationships.get("declaresVariables") instanceof Collection<?> variables
                && variables.contains(symbol);
    }

    /**
     * Checks if cleanDocPath and cleanGtPath represent the same file location.
     * Uses normalized forward slashes, case-insensitive suffix matching on directory boundaries,
     * and Java package path alignment.
     */
    public boolean pathsMatch(String cleanDoc, String cleanGt) {
        if (cleanDoc == null || cleanDoc.isBlank() || cleanGt == null || cleanGt.isBlank()) {
            return false;
        }

        cleanDoc = cleanDoc.toLowerCase(Locale.ROOT);
        cleanGt = cleanGt.toLowerCase(Locale.ROOT);

        // Direct equality
        if (cleanDoc.equals(cleanGt)) {
            return true;
        }

        // Slash-boundary suffix matching (bidirectional)
        if (cleanDoc.endsWith("/" + cleanGt) || cleanGt.endsWith("/" + cleanDoc)) {
            return true;
        }

        // Package path extraction after src/main/java or src/test/java
        String docPkg = extractPackagePath(cleanDoc);
        String gtPkg = extractPackagePath(cleanGt);
        if (!docPkg.isBlank() && !gtPkg.isBlank() && docPkg.equals(gtPkg)) {
            return true;
        }

        // If gt is a simple filename (no slashes), check if doc ends with it
        if (!cleanGt.contains("/") && cleanDoc.endsWith("/" + cleanGt)) {
            return true;
        }

        return false;
    }

    /**
     * Extracts canonical Java package path from a file path (after src/main/java/ or src/test/java/).
     */
    private String extractPackagePath(String path) {
        if (path == null) return "";
        Matcher m = JAVA_SRC_PATTERN.matcher(path);
        if (m.find()) {
            return m.group(1);
        }
        return path;
    }

    /**
     * Evaluates symbol matching between doc metadata and ground-truth symbol.
     * Handles overloaded methods, parameters, qualified names (Class#method or Class.method),
     * and chunk types.
     */
    public String checkSymbolMatch(String docElem, String docClass, String docMethod, String docType, String rawGtSymbol) {
        return checkSymbolMatch(docElem, docClass, docMethod, docType, rawGtSymbol, true);
    }

    public String checkSymbolMatch(String docElem, String docClass, String docMethod, String docType, String rawGtSymbol, boolean pathMatched) {
        return checkSymbolMatch(null, docElem, docClass, docMethod, docType, rawGtSymbol, pathMatched);
    }

    private String checkSymbolMatch(Map<String, Object> docMeta,
                                  String docElem,
                                  String docClass,
                                  String docMethod,
                                  String docType,
                                  String rawGtSymbol,
                                  boolean pathMatched) {
        if (rawGtSymbol == null || rawGtSymbol.isBlank()) {
            return "BLANK_GT_SYMBOL";
        }

        String gtSym = rawGtSymbol.trim();
        String baseGt = stripSignature(gtSym);

        String baseElem = stripSignature(docElem);
        String baseMethod = stripSignature(docMethod);
        String baseClass = stripSignature(docClass);

        // 1. Qualified GT symbol: ClassName#methodName or ClassName.methodName (including qualified FQN prefixes)
        int parenStart = gtSym.indexOf('(');
        String qualifiedHead = parenStart >= 0 ? gtSym.substring(0, parenStart).trim() : gtSym;
        if (qualifiedHead.contains("#") || (qualifiedHead.contains(".") && !qualifiedHead.endsWith(".java"))) {
            int hashIdx = qualifiedHead.lastIndexOf('#');
            int dotIdx = qualifiedHead.lastIndexOf('.');
            int sepIdx = Math.max(hashIdx, dotIdx);
            if (sepIdx > 0 && sepIdx < qualifiedHead.length() - 1) {
                String rawExpectedClass = qualifiedHead.substring(0, sepIdx).trim();
                String expectedClass = stripSignature(rawExpectedClass);
                String expectedMethod = stripSignature(qualifiedHead.substring(sepIdx + 1));

                boolean classOk = expectedClass.equalsIgnoreCase(baseClass);
                if (!classOk) {
                    boolean qualifiedMatch = matchesExpectedTypeQualifier(
                            docMeta, docClass, qualifiedHead, expectedClass, baseClass);
                    boolean isTypeChunk = "CLASS".equals(docType) || "INTERFACE".equals(docType)
                            || "RECORD".equals(docType) || "ENUM".equals(docType);
                    if (qualifiedMatch && isTypeChunk && !baseGt.isBlank() && baseGt.equalsIgnoreCase(baseClass)) {
                        return "CLASS_DECLARATION_MATCH";
                    }
                    if (qualifiedMatch && "CONSTRUCTOR".equals(docType) && !baseGt.isBlank() && baseGt.equalsIgnoreCase(baseClass)) {
                        return "CONSTRUCTOR_MATCH";
                    }
                    return null;
                }
                if (rawExpectedClass.contains(".")) {
                    int ownerSep = Math.max(rawExpectedClass.lastIndexOf('#'), rawExpectedClass.lastIndexOf('.'));
                    String parentQualifier = ownerSep > 0
                            ? stripSignature(rawExpectedClass.substring(0, ownerSep))
                            : "";
                    if (!matchesExpectedTypeQualifier(docMeta, docClass, rawExpectedClass, parentQualifier, baseClass)) {
                        return null;
                    }
                }
                boolean methodOk = !expectedMethod.isBlank()
                        && (expectedMethod.equalsIgnoreCase(baseElem) || expectedMethod.equalsIgnoreCase(baseMethod));
                if (methodOk) {
                    return "QUALIFIED_METHOD_MATCH";
                }
                if (!expectedMethod.isBlank() && docElem != null
                        && docElem.toLowerCase(Locale.ROOT).startsWith(expectedMethod.toLowerCase(Locale.ROOT) + "#")) {
                    return "FRAGMENT_MATCH";
                }
                return null;
            }
        }

        // 2. Exact element or method name match (case-insensitive)
        if (!baseGt.isBlank()) {
            if (baseGt.equalsIgnoreCase(baseElem) || baseGt.equalsIgnoreCase(docElem)) {
                return "EXACT_ELEMENT_MATCH";
            }
            if (baseGt.equalsIgnoreCase(baseMethod) || baseGt.equalsIgnoreCase(docMethod)) {
                return "EXACT_METHOD_MATCH";
            }
        }

        // 3. Class/Interface/Record/Enum chunk match
        boolean isTypeChunk = "CLASS".equals(docType) || "INTERFACE".equals(docType)
                || "RECORD".equals(docType) || "ENUM".equals(docType);
        if (isTypeChunk && !baseGt.isBlank() && baseGt.equalsIgnoreCase(baseClass)) {
            return "CLASS_DECLARATION_MATCH";
        }

        // 4. Constructor chunk match
        if ("CONSTRUCTOR".equals(docType) && !baseGt.isBlank() && baseGt.equalsIgnoreCase(baseClass)) {
            return "CONSTRUCTOR_MATCH";
        }

        // 5. Fragment match (e.g., element "doFragment#0" for symbol "doFragment")
        if (!baseGt.isBlank() && docElem != null && docElem.toLowerCase(Locale.ROOT).startsWith(baseGt.toLowerCase(Locale.ROOT) + "#")) {
            return "FRAGMENT_MATCH";
        }

        return null;
    }

    private static boolean matchesExpectedTypeQualifier(Map<String, Object> docMeta,
                                                        String docClass,
                                                        String expectedType,
                                                        String qualifierSimple,
                                                        String baseClass) {
        String normExpected = expectedType.replace('#', '.');
        boolean expectedPkgQualified = isPackageQualified(normExpected);
        if (docClass != null && docClass.contains(".")) {
            String normDocClass = docClass.replace('#', '.');
            if (expectedPkgQualified) {
                if (!normDocClass.equalsIgnoreCase(normExpected)) {
                    return false;
                }
            } else if (isPackageQualified(normDocClass)) {
                if (!normDocClass.toLowerCase(Locale.ROOT).endsWith("." + normExpected.toLowerCase(Locale.ROOT))) {
                    return false;
                }
            } else if (!normDocClass.equalsIgnoreCase(normExpected)) {
                return false;
            }
        }
        return docMeta == null || matchesQualifiedTypeIdentity(docMeta, expectedType, qualifierSimple, baseClass);
    }

    private static boolean matchesQualifiedTypeIdentity(Map<String, Object> meta,
                                                        String qualifiedHead,
                                                        String qualifierSimple,
                                                        String docBaseClass) {
        if (qualifierSimple == null || qualifierSimple.isBlank()) {
            return true;
        }
        String normHead = qualifiedHead.replace('#', '.');
        boolean packageQualified = isPackageQualified(normHead);
        String fqn = firstMetaText(meta, "fqn", "qualifiedName");
        if (fqn != null) {
            String normFqn = fqn.replace('#', '.');
            if (packageQualified) {
                return matchesExactTypeOrMemberFqn(normFqn, normHead);
            }
            if (normFqn.equalsIgnoreCase(normHead)
                    || normFqn.toLowerCase(Locale.ROOT).endsWith("." + normHead.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        String chunkId = firstMetaText(meta, "chunkId");
        String chunkOwner = (chunkId != null && chunkId.contains("::"))
                ? chunkId.substring(0, chunkId.indexOf("::"))
                : null;
        if (chunkOwner != null) {
            String normOwner = chunkOwner.replace('#', '.');
            if (packageQualified) {
                if (isPackageQualified(normOwner)) {
                    return matchesExactTypeOrMemberFqn(normOwner, normHead);
                }
            } else if (normOwner.equalsIgnoreCase(normHead)
                    || normOwner.toLowerCase(Locale.ROOT).endsWith("." + normHead.toLowerCase(Locale.ROOT))) {
                return true;
            }
        } else if (packageQualified && chunkId != null && !chunkId.contains(":")
                && !chunkId.contains("/") && !chunkId.contains("\\") && isPackageQualified(chunkId)) {
            return matchesExactTypeOrMemberFqn(chunkId.replace('#', '.'), normHead);
        }
        String rawClassName = firstMetaText(meta, "className");
        if (rawClassName != null && isPackageQualified(rawClassName) && packageQualified) {
            return rawClassName.equalsIgnoreCase(normHead);
        }
        if (packageQualified) {
            String expectedPkg = extractPackagePrefix(normHead);
            String pkg = firstMetaText(meta, "packageName");
            if (pkg != null) {
                if (!pkg.equalsIgnoreCase(expectedPkg)) {
                    return false;
                }
                String nestedOuter = extractNestedOuterQualifier(normHead, expectedPkg);
                if (nestedOuter != null) {
                    return matchesEnclosingQualifier(meta, normHead, nestedOuter);
                }
                return true;
            }
            if (chunkOwner != null && docBaseClass != null) {
                return chunkOwner.equalsIgnoreCase(normHead);
            }
            return true;
        }
        // Enclosing-type qualifier (uppercase identifier such as Outer.Inner): require enclosing identity in metadata
        if (Character.isUpperCase(qualifierSimple.charAt(0))) {
            return matchesEnclosingQualifier(meta, normHead, qualifierSimple);
        }
        int lastSep = normHead.lastIndexOf('.');
        String expectedPkg = (lastSep > 0) ? normHead.substring(0, lastSep) : "";
        String pkg = firstMetaText(meta, "packageName");
        if (pkg != null) {
            return pkg.equalsIgnoreCase(expectedPkg);
        }
        if (chunkOwner != null && docBaseClass != null) {
            return chunkOwner.equalsIgnoreCase(normHead);
        }
        return true;
    }

    private static boolean matchesEnclosingQualifier(Map<String, Object> meta,
                                                     String normHead,
                                                     String enclosingQualifier) {
        String rawClassName = firstMetaText(meta, "className");
        if (rawClassName != null && (rawClassName.equalsIgnoreCase(normHead)
                || rawClassName.toLowerCase(Locale.ROOT).endsWith("." + normHead.toLowerCase(Locale.ROOT)))) {
            return true;
        }
        String enclosing = firstMetaText(meta, "enclosingClass", "enclosingType", "ownerClass");
        if (enclosing != null && (enclosing.equalsIgnoreCase(enclosingQualifier)
                || enclosing.toLowerCase(Locale.ROOT).endsWith("." + enclosingQualifier.toLowerCase(Locale.ROOT)))) {
            return true;
        }
        String parentChunkId = firstMetaText(meta, "parentChunkId");
        if (parentChunkId != null) {
            String parentOwner = parentChunkId.contains("::")
                    ? parentChunkId.substring(0, parentChunkId.indexOf("::"))
                    : parentChunkId;
            if (parentOwner.equalsIgnoreCase(enclosingQualifier)
                    || parentOwner.toLowerCase(Locale.ROOT).endsWith("." + enclosingQualifier.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPackageQualified(String typeName) {
        return typeName != null && typeName.contains(".") && Character.isLowerCase(typeName.charAt(0));
    }

    private static boolean matchesExactTypeOrMemberFqn(String normCandidate, String expectedTypeFqn) {
        if (normCandidate.equalsIgnoreCase(expectedTypeFqn)) {
            return true;
        }
        if (normCandidate.length() > expectedTypeFqn.length() + 1
                && normCandidate.regionMatches(true, 0, expectedTypeFqn, 0, expectedTypeFqn.length())
                && normCandidate.charAt(expectedTypeFqn.length()) == '.'
                && Character.isLowerCase(normCandidate.charAt(expectedTypeFqn.length() + 1))) {
            return true;
        }
        return false;
    }

    private static String extractPackagePrefix(String normHead) {
        String[] parts = normHead.split("\\.");
        StringBuilder pkg = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (parts[i].isEmpty() || !Character.isLowerCase(parts[i].charAt(0))) {
                break;
            }
            if (pkg.length() > 0) {
                pkg.append('.');
            }
            pkg.append(parts[i]);
        }
        if (pkg.length() > 0) {
            return pkg.toString();
        }
        int lastSep = normHead.lastIndexOf('.');
        return (lastSep > 0) ? normHead.substring(0, lastSep) : "";
    }

    private static String extractNestedOuterQualifier(String normHead, String expectedPkg) {
        if (expectedPkg == null || expectedPkg.isBlank()
                || normHead.length() <= expectedPkg.length() + 1) {
            return null;
        }
        String typeTail = normHead.substring(expectedPkg.length() + 1);
        int lastDot = typeTail.lastIndexOf('.');
        return lastDot > 0 ? typeTail.substring(0, lastDot) : null;
    }

    private static String firstMetaText(Map<String, Object> meta, String... keys) {
        if (meta == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            Object val = meta.get(key);
            if (val != null) {
                String s = String.valueOf(val).trim();
                if (!s.isBlank()) {
                    return s;
                }
            }
        }
        return null;
    }

    /**
     * Strips parameters, parentheses, and qualification to extract the base symbol identifier.
     */
    public String stripSignature(String s) {
        if (s == null || s.isBlank()) return "";
        String clean = s.trim();
        // Remove trailing or inline parentheses and parameter lists: e.g. "findFirst(Class<T>)" -> "findFirst"
        int parenIdx = clean.indexOf('(');
        if (parenIdx >= 0) {
            clean = clean.substring(0, parenIdx).trim();
        }
        // If qualified with #, e.g. "Node#findFirst", take the method part
        int hashIdx = clean.lastIndexOf('#');
        if (hashIdx >= 0 && hashIdx < clean.length() - 1) {
            clean = clean.substring(hashIdx + 1).trim();
        }
        // If dot-qualified (and not a file name), take the trailing member identifier
        if (!clean.endsWith(".java")) {
            int dotIdx = clean.lastIndexOf('.');
            if (dotIdx >= 0 && dotIdx < clean.length() - 1) {
                clean = clean.substring(dotIdx + 1).trim();
            }
        }
        return clean;
    }

    /**
     * Checks whether doc interval [docStart, docEnd] intersects ground truth interval [gtStart, gtEnd].
     */
    public boolean linesOverlap(int docStart, int docEnd, Integer gtStart, Integer gtEnd) {
        if (gtStart == null && gtEnd == null) return true;
        if (gtStart != null && gtEnd != null) {
            int start = Math.max(docStart, gtStart);
            int end = Math.min(docEnd, gtEnd);
            return start <= end;
        }
        if (gtStart != null) {
            return docEnd >= gtStart;
        }
        return docStart <= gtEnd;
    }

    /**
     * Normalizes slashes, trims whitespace, and strips known temporary extraction directory prefixes.
     */
    public String cleanPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return "";
        String path = rawPath.replace('\\', '/').trim();

        Matcher m = TEMP_PATH_PREFIX_PATTERN.matcher(path);
        if (m.find()) {
            path = m.group(1);
        }

        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}
