package com.shravan.astra.service.retrieval;

import com.shravan.astra.model.calls.CallSiteEvidence;
import com.shravan.astra.model.graph.GraphPath;
import com.shravan.astra.model.graph.GraphTraversalHit;
import org.springframework.ai.document.Document;

import java.util.*;

/**
 * Shared request-local evidence merger keyed by {@code (repositoryId, generationId, canonicalEntityOrChunkId)}
 * used across graph hydration, Reciprocal Rank Fusion, deduplication, parent enrichment, and reranking.
 *
 * <p>Runtime evidence stays strictly in request-local metadata maps and is never persisted back into
 * indexed vector metadata. Identical paths are deduplicated while retaining bounded distinct supporting
 * paths/seeds, {@code edge_tier} is populated strictly from the selected best path (never injecting
 * fake defaults when absent), and distinct categorized call-site occurrences are preserved without
 * flattening.
 */
public final class GraphEvidenceMerger {

    public static final int MAX_RETAINED_PATHS_PER_ENTITY = 6;

    public record EvidenceKey(String repositoryId, String generationId, String canonicalEntityOrChunkId) {
        public EvidenceKey {
            repositoryId = normalizePart(repositoryId);
            generationId = normalizePart(generationId);
            canonicalEntityOrChunkId = normalizePart(canonicalEntityOrChunkId);
        }

        private static String normalizePart(String value) {
            return (value != null && !value.isBlank()) ? value.trim() : "";
        }
    }

    private GraphEvidenceMerger() {
    }

    public static EvidenceKey keyForDocument(String repositoryId, String generationId, Document doc) {
        String repo = firstNonBlank(repositoryId,
                doc != null && doc.getMetadata() != null ? stringVal(doc.getMetadata().get("repositoryId")) : null);
        String gen = firstNonBlank(generationId,
                doc != null && doc.getMetadata() != null ? stringVal(doc.getMetadata().get(RetrievalConstants.METADATA_GENERATION_ID)) : null);
        String entityId = canonicalEntityId(doc);
        return new EvidenceKey(repo, gen, entityId);
    }

    public static String canonicalEntityId(Document doc) {
        if (doc == null) {
            return "";
        }
        Map<String, Object> meta = doc.getMetadata();
        if (meta != null) {
            String chunkId = stringVal(meta.get("chunkId"));
            if (chunkId != null) {
                return chunkId;
            }
            String path = stringVal(meta.get("filePath"));
            String start = stringVal(meta.get("startLine"));
            String end = stringVal(meta.get("endLine"));
            String symbol = firstNonBlank(stringVal(meta.get("identityKey")), firstNonBlank(stringVal(meta.get("signature")), stringVal(meta.get("elementName"))));
            if (path != null && start != null && end != null && symbol != null) {
                return String.join("|", path.replace('\\', '/'), start, end,
                        Objects.toString(meta.get("type"), ""), Objects.toString(meta.get("className"), ""), symbol);
            }
            if (doc.getId() != null && !doc.getId().isBlank()) return doc.getId().trim();
            String pkg = stringVal(meta.get("packageName"));
            String cls = stringVal(meta.get("className"));
            String elem = stringVal(meta.get("elementName"));
            String idKey = stringVal(meta.get("identityKey"));
            if (cls != null || elem != null) {
                return (pkg != null ? pkg : "") + "::" + (cls != null ? cls : "") + "::"
                        + (idKey != null ? idKey : (elem != null ? elem : ""));
            }
        }
        return doc.getId() != null && !doc.getId().isBlank() ? doc.getId().trim() : "doc@" + System.identityHashCode(doc);
    }

    /** Scoped logical identity for alias merging. Older unscoped records retain their physical identity. */
    public static String fusionIdentity(Document doc) {
        EvidenceKey key = keyForDocument(null, null, doc);
        if (!key.repositoryId().isBlank() && !key.generationId().isBlank()) {
            return key.toString();
        }
        return key.repositoryId() + "|" + key.generationId() + "|" + doc.getId();
    }

    public static boolean compatibleScope(Document first, Document second) {
        EvidenceKey a = keyForDocument(null, null, first);
        EvidenceKey b = keyForDocument(null, null, second);
        return compatiblePart(a.repositoryId(), b.repositoryId()) && compatiblePart(a.generationId(), b.generationId())
                && compatiblePart(Objects.toString(first.getMetadata().get(RetrievalConstants.METADATA_GRAPH_GENERATION_ID), ""),
                        Objects.toString(second.getMetadata().get(RetrievalConstants.METADATA_GRAPH_GENERATION_ID), ""));
    }

    private static boolean compatiblePart(String a, String b) {
        return a.isBlank() || b.isBlank() || a.equals(b);
    }

    public static boolean sameLogicalEntity(Document first, Document second) {
        if (!compatibleScope(first, second)) return false;
        EvidenceKey a = keyForDocument(null, null, first);
        EvidenceKey b = keyForDocument(null, null, second);
        if (first.getId().equals(second.getId())) {
            if (a.generationId().isBlank() && b.generationId().isBlank()) return true;
            return compatibleCoordinates(first, second)
                    && compatiblePart(Objects.toString(first.getMetadata().get("chunkId"), ""),
                            Objects.toString(second.getMetadata().get("chunkId"), ""));
        }
        return !a.repositoryId().isBlank() && !a.generationId().isBlank()
                && a.equals(b) && compatibleCoordinates(first, second);
    }

    private static boolean compatibleCoordinates(Document first, Document second) {
        for (String field : List.of("filePath", "startLine", "endLine", "type", "identityKey", "signature", "className", "elementName")) {
            String a = Objects.toString(first.getMetadata().get(field), "").replace('\\', '/');
            String b = Objects.toString(second.getMetadata().get(field), "").replace('\\', '/');
            if (!compatiblePart(a, b) && !(field.equals("filePath") && (a.endsWith("/" + b) || b.endsWith("/" + a)))) return false;
        }
        return true;
    }

    /**
     * Attaches traversal hit path provenance, path confidence, best path tier (or leaves {@code edge_tier}
     * absent when unknown), and derived triplets onto a hydrated document metadata map.
     * Conflicting document, graph and hit generations leave the map untouched.
     */
    public static void applyTraversalHit(Map<String, Object> targetMeta, GraphTraversalHit hit) {
        if (targetMeta == null || hit == null) {
            return;
        }
        String repository = Objects.toString(targetMeta.get("repositoryId"), "");
        String generation = Objects.toString(targetMeta.get(RetrievalConstants.METADATA_GRAPH_GENERATION_ID), "");
        String documentGeneration = Objects.toString(targetMeta.get(RetrievalConstants.METADATA_GENERATION_ID), "");
        if (!compatiblePart(documentGeneration, generation)
                || !compatiblePart(documentGeneration, Objects.toString(hit.generationId(), ""))
                || !compatiblePart(generation, Objects.toString(hit.generationId(), ""))
                || (hit.node() != null && !repository.isBlank() && !compatiblePart(repository, Objects.toString(hit.node().repositoryId(), "")))) {
            return;
        }
        for (GraphPath path : hit.paths()) {
            if (!compatiblePart(documentGeneration, Objects.toString(path.generationId(), ""))
                    || !compatiblePart(Objects.toString(hit.generationId(), ""), Objects.toString(path.generationId(), ""))) {
                return;
            }
        }
        targetMeta.put(RetrievalConstants.METADATA_GRAPH_STATUS, "coherent");
        Set<String> nodeIds = collectRoutes(targetMeta.get(RetrievalConstants.METADATA_GRAPH_NODE_IDS));
        if (hit.nodeId() != null && !hit.nodeId().isBlank()) nodeIds.add(hit.nodeId());
        targetMeta.put(RetrievalConstants.METADATA_GRAPH_NODE_IDS, nodeIds);
        targetMeta.put(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE, Boolean.TRUE);
        targetMeta.put(RetrievalConstants.METADATA_GRAPH_SCORE, hit.score());
        targetMeta.put("graph_score", hit.score());
        targetMeta.put(RetrievalConstants.METADATA_GRAPH_HOP, hit.hops());
        if (hit.generationId() != null && !hit.generationId().isBlank()) {
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_GENERATION_ID, hit.generationId().trim());
        }
        targetMeta.remove(RetrievalConstants.METADATA_DISPATCH_FANOUT_COUNT);

        List<GraphPath> mergedPaths = mergePaths(extractPaths(targetMeta), hit.paths());
        if (!mergedPaths.isEmpty()) {
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_PATHS, mergedPaths);
            GraphPath best = selectBestPath(mergedPaths);
            double bestConf = bestPathConfidence(mergedPaths, hit.pathConfidence());
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE, bestConf);
            if (best != null && best.pathTier() != null && best.pathTier() > 0) {
                targetMeta.put(RetrievalConstants.METADATA_EDGE_TIER, best.pathTier());
            } else {
                targetMeta.remove(RetrievalConstants.METADATA_EDGE_TIER);
                targetMeta.remove("edgeTier");
            }
            List<String> derivedTriplets = deriveTripletsFromPaths(mergedPaths);
            if (!derivedTriplets.isEmpty()) {
                targetMeta.put(RetrievalConstants.METADATA_GRAPH_TRIPLETS, derivedTriplets);
            } else if (!hit.triplets().isEmpty()) {
                mergeTripletsInto(targetMeta, hit.triplets());
            }
        } else {
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE, hit.pathConfidence());
            if (hit.edgeTier() != null && hit.edgeTier() > 0) {
                targetMeta.put(RetrievalConstants.METADATA_EDGE_TIER, hit.edgeTier());
            } else {
                targetMeta.remove(RetrievalConstants.METADATA_EDGE_TIER);
                targetMeta.remove("edgeTier");
            }
            if (!hit.triplets().isEmpty()) {
                mergeTripletsInto(targetMeta, hit.triplets());
            }
        }
    }

    /**
     * Attaches categorized call-site occurrences into request-local metadata, merging distinct
     * occurrences across caller chunks and parent callable records without flattening categories.
     */
    public static void applyCallSiteEvidence(Map<String, Object> targetMeta, Collection<CallSiteEvidence> newEvidence) {
        if (targetMeta == null || newEvidence == null || newEvidence.isEmpty()) {
            return;
        }
        List<CallSiteEvidence> existing = extractCallSiteEvidence(targetMeta);
        List<CallSiteEvidence> merged = mergeCallSiteEvidenceLists(existing, newEvidence);
        if (merged.isEmpty()) {
            return;
        }
        targetMeta.put(RetrievalConstants.METADATA_CALL_SITE_EVIDENCE, merged);

        Set<String> categoryNames = new LinkedHashSet<>();
        boolean anyDirectAnswer = false;
        boolean anyNonUnresolved = false;
        Set<String> routes = collectRoutes(targetMeta.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES));
        routes.add(RetrievalConstants.ROUTE_CALL_SITE);
        for (CallSiteEvidence ev : merged) {
            categoryNames.add(ev.category().name());
            routes.add(ev.category().routeTag());
            if (ev.answerClassification() == CallSiteEvidence.AnswerClassification.DIRECT_ANSWER) {
                anyDirectAnswer = true;
            }
            if (ev.category() != CallSiteEvidence.CallSiteCategory.UNRESOLVED_CANDIDATE) {
                anyNonUnresolved = true;
            }
        }
        targetMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);
        targetMeta.put(RetrievalConstants.METADATA_CALL_SITE_CATEGORIES, List.copyOf(categoryNames));
        targetMeta.put(RetrievalConstants.METADATA_CALL_SITE_DIRECT_ANSWER, anyDirectAnswer);
        targetMeta.put(RetrievalConstants.METADATA_CALL_SITE_UNRESOLVED_ONLY, !anyNonUnresolved);
    }

    /**
     * Merges request-local graph and call-site evidence from {@code sourceMeta} into {@code targetMeta},
     * refusing to mix mismatched repositories or generations when both sides specify one.
     */
    public static void mergeEvidence(Map<String, Object> targetMeta, Map<String, Object> sourceMeta) {
        if (targetMeta == null || sourceMeta == null || sourceMeta.isEmpty()) {
            return;
        }
        String targetRepo = stringVal(targetMeta.get("repositoryId"));
        String sourceRepo = stringVal(sourceMeta.get("repositoryId"));
        if (targetRepo != null && sourceRepo != null && !targetRepo.equals(sourceRepo)) {
            return;
        }
        String targetGen = stringVal(targetMeta.get(RetrievalConstants.METADATA_GENERATION_ID));
        String sourceGen = stringVal(sourceMeta.get(RetrievalConstants.METADATA_GENERATION_ID));
        if (targetGen != null && sourceGen != null && !targetGen.equals(sourceGen)) {
            return;
        }
        Object sourceGraphGeneration = sourceMeta.get(RetrievalConstants.METADATA_GRAPH_GENERATION_ID);
        Object targetGraphGeneration = targetMeta.get(RetrievalConstants.METADATA_GRAPH_GENERATION_ID);
        if (sourceGraphGeneration != null && targetGraphGeneration != null
                && !sourceGraphGeneration.equals(targetGraphGeneration)) return;
        String documentGeneration = targetGen != null ? targetGen : sourceGen;
        if (documentGeneration != null && (sourceGraphGeneration != null && !documentGeneration.equals(sourceGraphGeneration)
                || targetGraphGeneration != null && !documentGeneration.equals(targetGraphGeneration))) return;
        if (targetGen == null && sourceGen != null) targetMeta.put(RetrievalConstants.METADATA_GENERATION_ID, sourceGen);
        if (sourceGraphGeneration != null) targetMeta.putIfAbsent(RetrievalConstants.METADATA_GRAPH_GENERATION_ID, sourceGraphGeneration);

        Set<String> graphNodeIds = collectRoutes(targetMeta.get(RetrievalConstants.METADATA_GRAPH_NODE_IDS));
        graphNodeIds.addAll(collectRoutes(sourceMeta.get(RetrievalConstants.METADATA_GRAPH_NODE_IDS)));
        if (!graphNodeIds.isEmpty()) targetMeta.put(RetrievalConstants.METADATA_GRAPH_NODE_IDS, graphNodeIds);

        for (String field : List.of(RetrievalConstants.METADATA_OWNER_CONTEXT, RetrievalConstants.METADATA_FROZEN_HEURISTIC_SCORE,
                RetrievalConstants.METADATA_FROZEN_TEXT_SCORE, RetrievalConstants.METADATA_FROZEN_TEXT_NORM,
                RetrievalConstants.METADATA_FROZEN_REF_RANK, RetrievalConstants.METADATA_FROZEN_HYBRID_ORDER,
                RetrievalConstants.METADATA_CANDIDATE_ORIGIN)) {
            if (sourceMeta.containsKey(field)) targetMeta.putIfAbsent(field, sourceMeta.get(field));
        }
        boolean sourceHasStructured = Boolean.TRUE.equals(sourceMeta.get(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE));
        boolean targetHasStructured = Boolean.TRUE.equals(targetMeta.get(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE));
        if (sourceHasStructured || targetHasStructured) {
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE, Boolean.TRUE);
        }
        if (sourceMeta.containsKey(RetrievalConstants.METADATA_GRAPH_STATUS)
                && !targetMeta.containsKey(RetrievalConstants.METADATA_GRAPH_STATUS)) {
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_STATUS, sourceMeta.get(RetrievalConstants.METADATA_GRAPH_STATUS));
        }

        Double targetScore = finiteDouble(targetMeta.get(RetrievalConstants.METADATA_GRAPH_SCORE));
        Double sourceScore = finiteDouble(sourceMeta.get(RetrievalConstants.METADATA_GRAPH_SCORE));
        if (sourceScore != null && (targetScore == null || sourceScore > targetScore)) {
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_SCORE, sourceScore);
            targetMeta.put("graph_score", sourceScore);
        }

        Integer targetHop = integerVal(targetMeta.get(RetrievalConstants.METADATA_GRAPH_HOP));
        Integer sourceHop = integerVal(sourceMeta.get(RetrievalConstants.METADATA_GRAPH_HOP));
        if (sourceHop != null && (targetHop == null || sourceHop < targetHop)) {
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_HOP, sourceHop);
        }

        targetMeta.remove(RetrievalConstants.METADATA_DISPATCH_FANOUT_COUNT);

        List<GraphPath> targetPaths = extractPaths(targetMeta);
        List<GraphPath> sourcePaths = extractPaths(sourceMeta);
        List<GraphPath> mergedPaths = mergePaths(targetPaths, sourcePaths);
        if (!mergedPaths.isEmpty()) {
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_PATHS, mergedPaths);
            GraphPath best = selectBestPath(mergedPaths);
            Double explicitTargetConf = finiteDouble(targetMeta.get(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE));
            Double explicitSourceConf = finiteDouble(sourceMeta.get(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE));
            double floorConf = Math.max(
                    explicitTargetConf != null ? explicitTargetConf : 0.0,
                    explicitSourceConf != null ? explicitSourceConf : 0.0);
            targetMeta.put(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE, bestPathConfidence(mergedPaths, floorConf));
            if (best != null && best.pathTier() != null && best.pathTier() > 0) {
                targetMeta.put(RetrievalConstants.METADATA_EDGE_TIER, best.pathTier());
            } else {
                targetMeta.remove(RetrievalConstants.METADATA_EDGE_TIER);
                targetMeta.remove("edgeTier");
            }
            List<String> derived = deriveTripletsFromPaths(mergedPaths);
            if (!derived.isEmpty()) {
                targetMeta.put(RetrievalConstants.METADATA_GRAPH_TRIPLETS, derived);
            }
        } else {
            Double targetConf = finiteDouble(targetMeta.get(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE));
            Double sourceConf = finiteDouble(sourceMeta.get(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE));
            if (sourceConf != null && (targetConf == null || sourceConf > targetConf)) {
                targetMeta.put(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE, sourceConf);
            }
            Integer bestTier = minValidTier(
                    integerVal(firstPresent(targetMeta, RetrievalConstants.METADATA_EDGE_TIER, "edgeTier")),
                    integerVal(firstPresent(sourceMeta, RetrievalConstants.METADATA_EDGE_TIER, "edgeTier")));
            if (bestTier != null) {
                targetMeta.put(RetrievalConstants.METADATA_EDGE_TIER, bestTier);
            }
            List<String> sourceTriplets = extractTriplets(sourceMeta);
            if (!sourceTriplets.isEmpty()) {
                mergeTripletsInto(targetMeta, sourceTriplets);
            }
        }

        Set<String> routes = collectRoutes(targetMeta.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES));
        routes.addAll(collectRoutes(sourceMeta.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES)));
        if (!routes.isEmpty()) targetMeta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);
        List<CallSiteEvidence> sourceCallSites = extractCallSiteEvidence(sourceMeta);
        if (!sourceCallSites.isEmpty()) {
            applyCallSiteEvidence(targetMeta, sourceCallSites);
        }
    }

    /**
     * Strips request-local graph and call-site evidence if generation coherence fails mid-request,
     * ensuring incoherent evidence never leaks into downstream fusion, reranking, or prompt building.
     */
    public static Document stripGraphEvidence(Document doc) {
        if (doc == null || doc.getMetadata() == null || doc.getMetadata().isEmpty()) {
            return doc;
        }
        Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
        meta.remove(RetrievalConstants.METADATA_GRAPH_SCORE);
        meta.remove("graph_score");
        meta.remove("graphScore");
        meta.remove(RetrievalConstants.METADATA_GRAPH_RANK);
        meta.remove("graphRank");
        meta.remove("graph_rank");
        meta.remove(RetrievalConstants.METADATA_GRAPH_HOP);
        meta.remove("graph_hop");
        meta.remove(RetrievalConstants.METADATA_GRAPH_TRIPLETS);
        meta.remove(RetrievalConstants.METADATA_EDGE_TIER);
        meta.remove("edgeTier");
        meta.remove(RetrievalConstants.METADATA_GRAPH_PATH_CONFIDENCE);
        meta.remove(RetrievalConstants.METADATA_GRAPH_PATHS);
        meta.remove(RetrievalConstants.METADATA_DISPATCH_FANOUT_COUNT);
        meta.remove(RetrievalConstants.METADATA_GRAPH_STRUCTURED_EVIDENCE);
        meta.remove(RetrievalConstants.METADATA_GRAPH_STATUS);
        meta.remove(RetrievalConstants.METADATA_GRAPH_GENERATION_ID);
        meta.remove(RetrievalConstants.METADATA_GRAPH_NODE_IDS);
        Set<String> routes = collectRoutes(meta.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES));
        routes.remove(RetrievalConstants.ROUTE_GRAPH);
        meta.put(RetrievalConstants.METADATA_RETRIEVAL_ROUTES, routes);
        return doc.mutate().metadata(meta).build();
    }

    public static List<GraphPath> mergePaths(List<GraphPath> first, List<GraphPath> second) {
        if ((first == null || first.isEmpty()) && (second == null || second.isEmpty())) {
            return List.of();
        }
        Map<String, GraphPath> dedup = new LinkedHashMap<>();
        if (first != null) {
            for (GraphPath p : first) {
                if (p != null) {
                    dedup.merge(p.canonicalPathKey(), p, GraphEvidenceMerger::pickBetterPath);
                }
            }
        }
        if (second != null) {
            for (GraphPath p : second) {
                if (p != null) {
                    dedup.merge(p.canonicalPathKey(), p, GraphEvidenceMerger::pickBetterPath);
                }
            }
        }
        if (dedup.isEmpty()) {
            return List.of();
        }
        List<GraphPath> sorted = new ArrayList<>(dedup.values());
        sorted.sort(Comparator
                .comparingDouble(GraphPath::traversalScore).reversed()
                .thenComparing(Comparator.comparingDouble(GraphPath::pathConfidence).reversed())
                .thenComparingInt(GraphPath::hops)
                .thenComparing(GraphPath::seedNodeId)
                .thenComparing(GraphPath::canonicalPathKey));

        // Prefer distinct seed identities first, then fill bounded slots by best score/confidence
        List<GraphPath> selected = new ArrayList<>(Math.min(MAX_RETAINED_PATHS_PER_ENTITY, sorted.size()));
        Set<String> usedSeeds = new HashSet<>();
        List<GraphPath> remainder = new ArrayList<>();
        for (GraphPath p : sorted) {
            if (selected.size() >= MAX_RETAINED_PATHS_PER_ENTITY) {
                break;
            }
            if (!p.canonicalSeedKey().isBlank() && usedSeeds.add(p.canonicalSeedKey())) {
                selected.add(p);
            } else {
                remainder.add(p);
            }
        }
        for (GraphPath p : remainder) {
            if (selected.size() >= MAX_RETAINED_PATHS_PER_ENTITY) {
                break;
            }
            selected.add(p);
        }
        selected.sort(Comparator
                .comparingDouble(GraphPath::traversalScore).reversed()
                .thenComparing(Comparator.comparingDouble(GraphPath::pathConfidence).reversed())
                .thenComparingInt(GraphPath::hops)
                .thenComparing(GraphPath::canonicalPathKey));
        return List.copyOf(selected);
    }

    private static GraphPath pickBetterPath(GraphPath a, GraphPath b) {
        int scoreCmp = Double.compare(b.traversalScore(), a.traversalScore());
        if (scoreCmp != 0) {
            return scoreCmp < 0 ? a : b;
        }
        int confCmp = Double.compare(b.pathConfidence(), a.pathConfidence());
        if (confCmp != 0) {
            return confCmp < 0 ? a : b;
        }
        return a.hops() <= b.hops() ? a : b;
    }

    private static GraphPath selectBestPath(List<GraphPath> paths) {
        if (paths == null || paths.isEmpty()) {
            return null;
        }
        return paths.get(0);
    }

    private static double bestPathConfidence(List<GraphPath> paths, double floor) {
        double max = Double.isNaN(floor) ? 0.0 : Math.max(0.0, Math.min(1.0, floor));
        for (GraphPath p : paths) {
            if (p != null && p.pathConfidence() > max) {
                max = p.pathConfidence();
            }
        }
        return Math.min(1.0, max);
    }

    private static List<String> deriveTripletsFromPaths(List<GraphPath> paths) {
        Set<String> triplets = new LinkedHashSet<>();
        for (GraphPath p : paths) {
            if (p != null) {
                triplets.addAll(p.toTriplets());
            }
        }
        return triplets.isEmpty() ? List.of() : List.copyOf(triplets);
    }

    private static void mergeTripletsInto(Map<String, Object> meta, List<String> incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return;
        }
        Set<String> merged = new LinkedHashSet<>(extractTriplets(meta));
        for (String t : incoming) {
            if (t != null && !t.isBlank()) {
                merged.add(t.trim());
            }
        }
        if (!merged.isEmpty()) {
            meta.put(RetrievalConstants.METADATA_GRAPH_TRIPLETS, List.copyOf(merged));
        }
    }

    @SuppressWarnings("unchecked")
    public static List<GraphPath> extractPaths(Map<String, Object> meta) {
        if (meta == null) {
            return List.of();
        }
        Object raw = meta.get(RetrievalConstants.METADATA_GRAPH_PATHS);
        if (raw instanceof List<?> list && !list.isEmpty()) {
            List<GraphPath> out = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof GraphPath gp) {
                    out.add(gp);
                }
            }
            return out;
        }
        return List.of();
    }

    public static List<CallSiteEvidence> extractCallSiteEvidence(Map<String, Object> meta) {
        if (meta == null) {
            return List.of();
        }
        Object raw = meta.get(RetrievalConstants.METADATA_CALL_SITE_EVIDENCE);
        if (raw instanceof Collection<?> coll && !coll.isEmpty()) {
            List<CallSiteEvidence> out = new ArrayList<>(coll.size());
            for (Object item : coll) {
                if (item instanceof CallSiteEvidence cse) {
                    out.add(cse);
                }
            }
            return out;
        }
        return List.of();
    }

    private static List<CallSiteEvidence> mergeCallSiteEvidenceLists(Collection<CallSiteEvidence> first,
                                                                       Collection<CallSiteEvidence> second) {
        Map<String, CallSiteEvidence> dedup = new LinkedHashMap<>();
        if (first != null) {
            for (CallSiteEvidence ev : first) {
                if (ev != null) {
                    dedup.putIfAbsent(ev.occurrenceKey(), ev);
                }
            }
        }
        if (second != null) {
            for (CallSiteEvidence ev : second) {
                if (ev != null) {
                    dedup.putIfAbsent(ev.occurrenceKey(), ev);
                }
            }
        }
        List<CallSiteEvidence> sorted = new ArrayList<>(dedup.values());
        sorted.sort(Comparator
                .comparingInt((CallSiteEvidence e) -> e.category().rankOrder())
                .thenComparing(e -> e.answerClassification() == CallSiteEvidence.AnswerClassification.DIRECT_ANSWER ? 0 : 1)
                .thenComparing(CallSiteEvidence::callerChunkId)
                .thenComparingInt(CallSiteEvidence::callLine));
        return List.copyOf(sorted);
    }

    private static List<String> extractTriplets(Map<String, Object> meta) {
        if (meta == null) {
            return List.of();
        }
        Object raw = meta.get(RetrievalConstants.METADATA_GRAPH_TRIPLETS);
        if (raw instanceof Collection<?> coll) {
            List<String> out = new ArrayList<>(coll.size());
            for (Object o : coll) {
                if (o != null && !o.toString().isBlank()) {
                    out.add(o.toString().trim());
                }
            }
            return out;
        }
        if (raw instanceof String s && !s.isBlank()) {
            return List.of(s.trim());
        }
        return List.of();
    }

    private static Set<String> collectRoutes(Object rawRoutes) {
        Set<String> routes = new LinkedHashSet<>();
        if (rawRoutes instanceof Collection<?> coll) {
            for (Object r : coll) {
                if (r != null && !r.toString().isBlank()) {
                    routes.add(r.toString());
                }
            }
        } else if (rawRoutes instanceof String s && !s.isBlank()) {
            routes.add(s);
        }
        return routes;
    }

    private static Object firstPresent(Map<String, Object> meta, String a, String b) {
        if (meta.containsKey(a)) return meta.get(a);
        return meta.get(b);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return null;
    }

    private static String stringVal(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static Double finiteDouble(Object v) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                double d = Double.parseDouble(s.trim());
                return Double.isFinite(d) ? d : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Integer integerVal(Object v) {
        if (v instanceof Number n) {
            int val = n.intValue();
            return val > 0 ? val : null;
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                int val = Integer.parseInt(s.trim());
                return val > 0 ? val : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Integer minValidTier(Integer a, Integer b) {
        if (a != null && b != null) return Math.min(a, b);
        return a != null ? a : b;
    }
}
