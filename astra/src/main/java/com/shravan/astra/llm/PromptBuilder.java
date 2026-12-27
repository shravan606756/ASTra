package com.shravan.astra.llm;

import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.model.architecture.ArchitectureContext;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.service.evaluation.ablation.EvaluationScope;
import com.shravan.astra.service.retrieval.RetrievalConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Builds LLM prompts by combining intent-specific templates with
 * structured, hierarchically-organized code context.
 *
 * <p>Context is organized into sections:
 * <pre>
 *   === REPOSITORY OVERVIEW ===       (PACKAGE chunks)
 *   === RELEVANT CLASSES ===          (CLASS + INTERFACE + ENUM + RECORD chunks)
 *   === RELEVANT METHODS ===          (METHOD + CONSTRUCTOR + METHOD_FRAGMENT chunks)
 *   === SUPPORTING FIELDS ===         (FIELD chunks — only if present)
 * </pre>
 */
@Component
public class PromptBuilder {

    private static final Logger log = LoggerFactory.getLogger(PromptBuilder.class);

    public static final int GRAPH_MAX_CONTEXT_DOCUMENTS = 20;
    public static final int GRAPH_MAX_RENDERED_CONTEXT_CHARS = 16_000;
    private static final String EMPTY_CONTEXT_MESSAGE = "No relevant code chunks were found in the indexed repository.";
    private static final String LIVE_FILE_CITATION_INSTRUCTION =
            "- Cite supporting evidence immediately after claims using format: "
                    + "[cite: path/File.java:start-end#Symbol] "
                    + "(or [cite: path/File.java:start-end] if not tied to a specific symbol).\n";
    private static final String LIVE_PACKAGE_CITATION_INSTRUCTION =
            "- When citing a PACKAGE summary chunk that has no file path, cite "
                    + "[cite: package:<packageName>] and never fabricate file paths or 1-1 line numbers.\n";

    private final ThreadLocal<Boolean> benchmarkUniformBudgetOverride = new ThreadLocal<>();

    private final PromptRouter router;
    private final PromptTemplateLoader templateLoader;
    private final com.shravan.astra.service.architecture.ArchitectureContextBuilder architectureContextBuilder;
    private final com.shravan.astra.service.architecture.ArchitectureAnalyzer architectureAnalyzer;

    @Value("${astra.prompt.max-context-documents:20}")
    private int maxContextDocuments = 20;

    @Value("${astra.prompt.max-context-size:18000}")
    private int maxContextSize = 18000;

    @Value("${astra.prompt.reserved-response-size:2000}")
    private int reservedResponseSize = 2000;

    public PromptBuilder(PromptRouter router,
                         PromptTemplateLoader templateLoader,
                         com.shravan.astra.service.architecture.ArchitectureContextBuilder architectureContextBuilder,
                         com.shravan.astra.service.architecture.ArchitectureAnalyzer architectureAnalyzer) {
        this.router = router;
        this.templateLoader = templateLoader;
        this.architectureContextBuilder = architectureContextBuilder;
        this.architectureAnalyzer = architectureAnalyzer;
    }

    // ── Intent-Aware Entry Points ─────────────────────────────

    /**
     * Builds a prompt context result containing the assembled prompt string,
     * the budgeted documents, and all omitted documents. Architecture intent further
     * filters and deduplicates the budgeted documents for source attribution and queries
     * repository statistics; other intents format all budgeted documents.
     * The character budget is an estimate, not a limit on the final prompt length.
     *
     * @param query            the user query; null is rendered as an empty string
     * @param contextDocuments candidate documents in priority order; null means no context;
     *                         entries must be non-null
     * @param repositoryId     target repository; null or blank uses the first budgeted
     *                         document's repository metadata, then defaults to "default"
     * @param intent           the classified query intent
     * @return the prompt context result aligning prompt text with supplied context
     * @throws NullPointerException if intent is null or a candidate document is null
     */
    public PromptContextResult buildPromptContext(String query, List<Document> contextDocuments,
                                                  String repositoryId, QueryIntent intent) {
        return buildPromptContext(query, contextDocuments, repositoryId, intent, false);
    }

    /**
     * Builds a prompt context result containing the assembled prompt string,
     * the budgeted documents, and all omitted documents, with an opt-in citation flag.
     * When {@code includeCitations} is true, the citation template requesting
     * {@code [cite: path/File.java:start-end#Symbol]} is used.
     *
     * @param query            the user query; null is rendered as an empty string
     * @param contextDocuments candidate documents in priority order; null means no context;
     *                         entries must be non-null
     * @param repositoryId     target repository; null or blank uses the first budgeted
     *                         document's repository metadata, then defaults to "default"
     * @param intent           the classified query intent
     * @param includeCitations whether to request citation annotations
     * @return the prompt context result aligning prompt text with supplied context
     * @throws NullPointerException if intent is null or a candidate document is null
     */
    public PromptContextResult buildPromptContext(String query, List<Document> contextDocuments,
                                                  String repositoryId, QueryIntent intent,
                                                  boolean includeCitations) {
        String templateName = includeCitations ? "citation.st" : router.route(intent);
        String rawTemplate = templateLoader.getTemplate(templateName);

        boolean architectureMode = (intent == QueryIntent.ARCHITECTURE);
        return assemblePromptContext(query, contextDocuments, repositoryId, rawTemplate, architectureMode, includeCitations);
    }

    /**
     * Builds a prompt context result using both classified {@link QueryIntent} and explicit
     * {@link ChatMode}, keeping architectural retrieval for {@link ChatMode#PROJECT_SUMMARY}
     * while routing it to {@code summarize-project.st} and optionally injecting live citation
     * instructions without altering the intent-specific template structure.
     */
    public PromptContextResult buildPromptContext(String query, List<Document> contextDocuments,
                                                  String repositoryId, QueryIntent intent,
                                                  ChatMode mode, boolean includeCitations) {
        String templateName = router.route(intent, mode);
        String rawTemplate = templateLoader.getTemplate(templateName);
        if (includeCitations && !rawTemplate.contains("[cite:")) {
            boolean includePackageCitationRule = hasPackageChunks(contextDocuments);
            rawTemplate = injectCitationInstructions(rawTemplate, includePackageCitationRule);
        }

        boolean architectureMode = (intent == QueryIntent.ARCHITECTURE
                || mode == ChatMode.ARCHITECTURE
                || mode == ChatMode.PROJECT_SUMMARY);
        return assemblePromptContext(query, contextDocuments, repositoryId, rawTemplate, architectureMode, includeCitations);
    }

    /**
     * Builds a prompt context result using a specific {@link ChatMode}.
     * Architecture and project summary modes filter and deduplicate budgeted documents
     * for source attribution and query repository statistics. Other modes format all
     * budgeted documents, even when automatic routing selects an architecture template.
     * The character budget is an estimate, not a limit on the final prompt length.
     *
     * @param query            the user query; null is rendered as an empty string
     * @param contextDocuments candidate documents in priority order; null means no context;
     *                         entries must be non-null
     * @param repositoryId     target repository; null or blank uses the first budgeted
     *                         document's repository metadata, then defaults to "default"
     * @param mode             the chat mode; null or AUTO selects a template from query text
     * @return the prompt context result aligning prompt text with supplied context
     * @throws NullPointerException if a candidate document is null
     */
    public PromptContextResult buildPromptContext(String query, List<Document> contextDocuments,
                                                  String repositoryId, ChatMode mode) {
        return buildPromptContext(query, contextDocuments, repositoryId, mode, false);
    }

    /**
     * Builds a prompt context result using a specific {@link ChatMode} with an opt-in citation flag.
     */
    public PromptContextResult buildPromptContext(String query, List<Document> contextDocuments,
                                                  String repositoryId, ChatMode mode,
                                                  boolean includeCitations) {
        String templateName;
        if (includeCitations) {
            templateName = "citation.st";
        } else if (mode == null || mode == ChatMode.AUTO) {
            templateName = router.route(query);
        } else {
            templateName = getTemplateForMode(mode);
        }

        String rawTemplate = templateLoader.getTemplate(templateName);
        boolean architectureMode = (mode == ChatMode.ARCHITECTURE || mode == ChatMode.PROJECT_SUMMARY);
        return assemblePromptContext(query, contextDocuments, repositoryId, rawTemplate, architectureMode, includeCitations);
    }

    public PromptContextResult buildBenchmarkPromptContext(String query, List<Document> contextDocuments,
                                                            String repositoryId, QueryIntent intent,
                                                            boolean includeCitations) {
        Boolean prev = benchmarkUniformBudgetOverride.get();
        benchmarkUniformBudgetOverride.set(Boolean.TRUE);
        try {
            return buildPromptContext(query, contextDocuments, repositoryId, intent, includeCitations);
        } finally {
            setBenchmarkUniformBudgetOverride(prev);
        }
    }

    public Boolean getBenchmarkUniformBudgetOverride() {
        return benchmarkUniformBudgetOverride.get();
    }

    public void setBenchmarkUniformBudgetOverride(Boolean enabled) {
        if (enabled == null) {
            benchmarkUniformBudgetOverride.remove();
        } else {
            benchmarkUniformBudgetOverride.set(enabled);
        }
    }

    private PromptContextResult assemblePromptContext(String query,
                                                      List<Document> contextDocuments,
                                                      String repositoryId,
                                                      String rawTemplate,
                                                      boolean architectureMode,
                                                      boolean includeCitations) {
        boolean graphPrompt = isGraphPrompt(contextDocuments);
        if (graphPrompt || Boolean.TRUE.equals(benchmarkUniformBudgetOverride.get())) {
            return assembleBoundedRenderedPromptContext(
                    query, contextDocuments, repositoryId, rawTemplate, architectureMode, graphPrompt);
        }

        BudgetResult budgetResult = applyContextBudget(contextDocuments);
        String effectiveRepoId = resolveRepositoryId(repositoryId, budgetResult.budgetedDocuments());

        String contextText;
        List<Document> suppliedDocuments;
        List<Document> omittedDocuments;

        if (architectureMode) {
            ArchitectureContext archContext =
                    architectureContextBuilder.buildBudgetedContext(effectiveRepoId, budgetResult.budgetedDocuments());
            contextText = architectureAnalyzer.analyzeAndFormat(archContext);
            suppliedDocuments = (archContext != null) ? archContext.toFlatDocumentList() : List.of();

            Set<Document> suppliedSet = Collections.newSetFromMap(new IdentityHashMap<>());
            suppliedSet.addAll(suppliedDocuments);

            omittedDocuments = new ArrayList<>();
            if (contextDocuments != null) {
                for (Document doc : contextDocuments) {
                    if (!suppliedSet.contains(doc)) {
                        omittedDocuments.add(doc);
                    }
                }
            }
        } else {
            suppliedDocuments = budgetResult.budgetedDocuments();
            omittedDocuments = budgetResult.omittedDocuments();
            contextText = formatStructuredContext(suppliedDocuments);
        }

        String promptText = rawTemplate
                .replace("{{repository}}", effectiveRepoId)
                .replace("{{question}}", query != null ? query : "")
                .replace("{{context}}", contextText);

        return new PromptContextResult(promptText, suppliedDocuments, omittedDocuments);
    }

    /**
     * Builds prompt context with {@link ChatMode#AUTO} and an inferred repository ID.
     *
     * @param query            user query
     * @param contextDocuments candidate documents
     * @return prompt context result
     */
    public PromptContextResult buildPromptContext(String query, List<Document> contextDocuments) {
        return buildPromptContext(query, contextDocuments, null);
    }

    /**
     * Builds prompt context with {@link ChatMode#AUTO}, selecting a template from query text.
     *
     * @param query            user query
     * @param contextDocuments candidate documents
     * @param repositoryId     target repository ID
     * @return prompt context result
     */
    public PromptContextResult buildPromptContext(String query, List<Document> contextDocuments, String repositoryId) {
        return buildPromptContext(query, contextDocuments, repositoryId, ChatMode.AUTO);
    }

    // ── Legacy Entry Points (backward compatibility) ──────────

    /**
     * Builds a prompt string using the classified {@link QueryIntent}.
     *
     * @param query            the user query
     * @param contextDocuments the retrieved documents
     * @param repositoryId     the target repository
     * @param intent           the classified query intent
     * @return the assembled prompt string
     * @deprecated use {@link #buildPromptContext(String, List, String, QueryIntent)} to obtain supplied context
     */
    @Deprecated
    public String buildPrompt(String query, List<Document> contextDocuments,
                               String repositoryId, QueryIntent intent) {
        return buildPromptContext(query, contextDocuments, repositoryId, intent).promptText();
    }

    /**
     * Legacy entry point without repository ID.
     *
     * @param query            the user query
     * @param contextDocuments candidate documents
     * @return prompt text
     * @deprecated use {@link #buildPromptContext(String, List)}
     */
    @Deprecated
    public String buildPrompt(String query, List<Document> contextDocuments) {
        return buildPromptContext(query, contextDocuments).promptText();
    }

    /**
     * Legacy entry point with repository ID.
     *
     * @param query            the user query
     * @param contextDocuments candidate documents
     * @param repositoryId     target repository ID
     * @return prompt text
     * @deprecated use {@link #buildPromptContext(String, List, String)}
     */
    @Deprecated
    public String buildPrompt(String query, List<Document> contextDocuments, String repositoryId) {
        return buildPromptContext(query, contextDocuments, repositoryId).promptText();
    }

    /**
     * Legacy entry point with chat mode.
     *
     * @param query            the user query
     * @param contextDocuments candidate documents
     * @param repositoryId     target repository ID
     * @param mode             chat mode
     * @return prompt text
     * @deprecated use {@link #buildPromptContext(String, List, String, ChatMode)}
     */
    @Deprecated
    public String buildPrompt(String query, List<Document> contextDocuments, String repositoryId, ChatMode mode) {
        return buildPromptContext(query, contextDocuments, repositoryId, mode).promptText();
    }

    // ── Structured Context Formatting ─────────────────────────

    /**
     * Formats documents into hierarchically organized sections.
     * Separates PACKAGE → CLASS/INTERFACE → METHOD → FIELD for optimal LLM comprehension.
     */
    @SuppressWarnings("unchecked")
    private String formatStructuredContext(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            log.warn("No documents available for prompt context");
            return "No relevant code chunks were found in the indexed repository.";
        }

        // Categorize documents by type
        List<Document> packageDocs = new ArrayList<>();
        List<Document> classDocs = new ArrayList<>();   // CLASS + INTERFACE + ENUM + RECORD
        List<Document> methodDocs = new ArrayList<>();   // METHOD + CONSTRUCTOR + METHOD_FRAGMENT
        List<Document> fieldDocs = new ArrayList<>();

        for (Document doc : documents) {
            String type = String.valueOf(doc.getMetadata().getOrDefault("type", ""));
            switch (type) {
                case "PACKAGE" -> packageDocs.add(doc);
                case "CLASS", "INTERFACE", "ENUM", "RECORD" -> classDocs.add(doc);
                case "METHOD", "CONSTRUCTOR", "METHOD_FRAGMENT" -> methodDocs.add(doc);
                case "FIELD" -> fieldDocs.add(doc);
                default -> methodDocs.add(doc); // Fallback
            }
        }

        StringBuilder sb = new StringBuilder();

        if (!packageDocs.isEmpty()) {
            sb.append("=== REPOSITORY OVERVIEW ===\n\n");
            for (Document doc : packageDocs) {
                appendDocumentBlock(sb, doc);
            }
        }

        if (!classDocs.isEmpty()) {
            sb.append("=== RELEVANT CLASSES ===\n\n");
            for (Document doc : classDocs) {
                appendDocumentBlock(sb, doc);
            }
        }

        if (!methodDocs.isEmpty()) {
            sb.append("=== RELEVANT METHODS ===\n\n");
            for (Document doc : methodDocs) {
                appendDocumentBlock(sb, doc);
            }
        }

        if (!fieldDocs.isEmpty()) {
            sb.append("=== SUPPORTING FIELDS ===\n\n");
            for (Document doc : fieldDocs) {
                appendDocumentBlock(sb, doc);
            }
        }

        return sb.toString().trim();
    }

    // ── Graph-Aware Bounded Prompt Rendering ──────────────────

    private boolean isGraphPrompt(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return false;
        }
        for (Document doc : documents) {
            if (doc == null) {
                continue;
            }
            Map<String, Object> meta = doc.getMetadata();
            if (meta == null || meta.isEmpty()) {
                continue;
            }
            Object routesObj = meta.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
            if (routesObj instanceof Collection<?> coll && coll.stream().filter(Objects::nonNull)
                    .anyMatch(r -> RetrievalConstants.ROUTE_GRAPH.equals(r.toString()))) {
                return true;
            }
            if (routesObj instanceof String s && RetrievalConstants.ROUTE_GRAPH.equals(s)) {
                return true;
            }
            Object triplets = meta.get(RetrievalConstants.METADATA_GRAPH_TRIPLETS);
            if (triplets instanceof Collection<?> tColl && !tColl.isEmpty()) {
                return true;
            }
            if (triplets instanceof String tStr && !tStr.isBlank()) {
                return true;
            }
            if (meta.get(RetrievalConstants.METADATA_GRAPH_SCORE) != null
                    || meta.get("graph_score") != null) {
                return true;
            }
            Object provenance = meta.get(RetrievalConstants.METADATA_FUSION_PROVENANCE);
            if (provenance != null && provenance.toString().contains("GRAPH")) {
                return true;
            }
            if ("coherent".equals(meta.get(RetrievalConstants.METADATA_GRAPH_STATUS))) {
                return true;
            }
        }
        return false;
    }

    private PromptContextResult assembleBoundedRenderedPromptContext(String query,
                                                                     List<Document> contextDocuments,
                                                                     String repositoryId,
                                                                     String rawTemplate,
                                                                     boolean architectureMode,
                                                                     boolean graphFormat) {
        List<Document> candidates = contextDocuments != null ? contextDocuments : List.of();
        int maxDocs = Math.min(GRAPH_MAX_CONTEXT_DOCUMENTS, Math.max(0, getMaxContextDocuments()));
        int configuredCharBudget = Math.max(0, getMaxContextSize() - getReservedResponseSize());
        int maxRenderedChars = Math.min(GRAPH_MAX_RENDERED_CONTEXT_CHARS, configuredCharBudget);

        String fallbackRepoId = resolveRepositoryId(repositoryId, candidates);

        if (candidates.isEmpty() || maxDocs == 0 || maxRenderedChars == 0) {
            String emptyCtx = maxRenderedChars >= EMPTY_CONTEXT_MESSAGE.length() ? EMPTY_CONTEXT_MESSAGE : "";
            String promptText = rawTemplate
                    .replace("{{repository}}", fallbackRepoId)
                    .replace("{{question}}", query != null ? query : "")
                    .replace("{{context}}", emptyCtx);
            if (EvaluationScope.trace() != null) {
                EvaluationScope.trace().renderedContextChars = emptyCtx.length();
            }
            return new PromptContextResult(promptText, List.of(), List.copyOf(candidates));
        }

        int maxCandidatePrefix = Math.min(candidates.size(), maxDocs);
        String chosenContext = null;
        List<Document> chosenSupplied = List.of();
        List<String> chosenTriplets = List.of();
        Map<String, Map<String, Integer>> statsByRepo = new java.util.HashMap<>();

        // Find the largest contiguous prefix [0..k) whose actually rendered context obeys maxDocs & maxRenderedChars
        for (int k = maxCandidatePrefix; k >= 1; k--) {
            List<Document> prefix = candidates.subList(0, k);
            String repoForPrefix = resolveRepositoryId(repositoryId, prefix);
            List<String> attemptTriplets = new ArrayList<>();

            if (architectureMode) {
                Map<String, Integer> cachedStats = statsByRepo.computeIfAbsent(
                        repoForPrefix, architectureContextBuilder::fetchRepositoryStatisticsSnapshot);
                ArchitectureContext archContext = architectureContextBuilder.buildBudgetedContext(
                        repoForPrefix, prefix, cachedStats);
                List<Document> archSupplied = archContext != null ? archContext.toFlatDocumentList() : List.of();
                if (archSupplied.size() > maxDocs) {
                    continue;
                }
                String rendered = graphFormat
                        ? renderGraphArchitectureContext(archContext, archSupplied, maxRenderedChars, k == 1, attemptTriplets)
                        : trimWithinRenderedBudget(architectureAnalyzer.analyzeAndFormat(archContext), maxRenderedChars);
                if (rendered != null && rendered.length() <= maxRenderedChars) {
                    chosenContext = rendered;
                    chosenSupplied = archSupplied;
                    chosenTriplets = List.copyOf(attemptTriplets);
                    break;
                }
            } else {
                String rendered = graphFormat
                        ? renderGraphStructuredContext(prefix, maxRenderedChars, k == 1, attemptTriplets)
                        : trimWithinRenderedBudget(formatStructuredContext(prefix), maxRenderedChars);
                if (rendered != null && rendered.length() <= maxRenderedChars) {
                    chosenContext = rendered;
                    chosenSupplied = List.copyOf(prefix);
                    chosenTriplets = List.copyOf(attemptTriplets);
                    break;
                }
            }
        }

        if (chosenContext == null) {
            chosenContext = maxRenderedChars >= EMPTY_CONTEXT_MESSAGE.length() ? EMPTY_CONTEXT_MESSAGE : "";
            chosenSupplied = List.of();
            chosenTriplets = List.of();
        }

        Set<Document> suppliedIdentity = Collections.newSetFromMap(new IdentityHashMap<>());
        suppliedIdentity.addAll(chosenSupplied);
        List<Document> omittedDocuments = new ArrayList<>();
        for (Document doc : candidates) {
            if (!suppliedIdentity.contains(doc)) {
                omittedDocuments.add(doc);
            }
        }

        String effectiveRepoId = chosenSupplied.isEmpty()
                ? fallbackRepoId
                : resolveRepositoryId(repositoryId, chosenSupplied);

        String promptText = rawTemplate
                .replace("{{repository}}", effectiveRepoId)
                .replace("{{question}}", query != null ? query : "")
                .replace("{{context}}", chosenContext);

        if (EvaluationScope.trace() != null) EvaluationScope.trace().renderedContextChars = chosenContext.length();
        return new PromptContextResult(promptText, chosenSupplied, omittedDocuments, chosenTriplets);
    }

    private static String trimWithinRenderedBudget(String rendered, int maxRenderedChars) {
        if (rendered == null) {
            return null;
        }
        String trimmed = rendered.trim();
        return trimmed.length() <= maxRenderedChars ? trimmed : null;
    }

    private String renderGraphStructuredContext(List<Document> documents,
                                                int maxRenderedChars,
                                                boolean allowWholeTripletSubset,
                                                List<String> renderedTripletsOut) {
        if (documents == null || documents.isEmpty()) {
            return maxRenderedChars >= EMPTY_CONTEXT_MESSAGE.length() ? EMPTY_CONTEXT_MESSAGE : "";
        }

        List<Document> packageDocs = new ArrayList<>();
        List<Document> classDocs = new ArrayList<>();
        List<Document> methodDocs = new ArrayList<>();
        List<Document> fieldDocs = new ArrayList<>();

        for (Document doc : documents) {
            String type = String.valueOf(doc.getMetadata().getOrDefault("type", ""));
            switch (type) {
                case "PACKAGE" -> packageDocs.add(doc);
                case "CLASS", "INTERFACE", "ENUM", "RECORD" -> classDocs.add(doc);
                case "METHOD", "CONSTRUCTOR", "METHOD_FRAGMENT" -> methodDocs.add(doc);
                case "FIELD" -> fieldDocs.add(doc);
                default -> methodDocs.add(doc);
            }
        }

        StringBuilder sb = new StringBuilder();
        if (!packageDocs.isEmpty()) {
            sb.append("=== REPOSITORY OVERVIEW ===\n\n");
            for (Document doc : packageDocs) {
                appendGraphDocumentBlock(sb, doc);
            }
        }
        if (!classDocs.isEmpty()) {
            sb.append("=== RELEVANT CLASSES ===\n\n");
            for (Document doc : classDocs) {
                appendGraphDocumentBlock(sb, doc);
            }
        }
        if (!methodDocs.isEmpty()) {
            sb.append("=== RELEVANT METHODS ===\n\n");
            for (Document doc : methodDocs) {
                appendGraphDocumentBlock(sb, doc);
            }
        }
        if (!fieldDocs.isEmpty()) {
            sb.append("=== SUPPORTING FIELDS ===\n\n");
            for (Document doc : fieldDocs) {
                appendGraphDocumentBlock(sb, doc);
            }
        }

        if (sb.length() > maxRenderedChars && trimTrailingNewlines(sb) > maxRenderedChars) {
            return null;
        }

        List<String> triplets = collectUniqueTriplets(documents);
        if (!appendTripletsSection(sb, triplets, maxRenderedChars, allowWholeTripletSubset, renderedTripletsOut)) {
            return null;
        }

        String trimmed = sb.toString().trim();
        return trimmed.length() <= maxRenderedChars ? trimmed : null;
    }

    private String renderGraphArchitectureContext(ArchitectureContext archContext,
                                                  List<Document> archSupplied,
                                                  int maxRenderedChars,
                                                  boolean allowWholeTripletSubset,
                                                  List<String> renderedTripletsOut) {
        String baseArch = architectureAnalyzer.analyzeAndFormat(archContext);
        StringBuilder sb = new StringBuilder(baseArch);

        if (!archSupplied.isEmpty()) {
            StringBuilder sourceSection = new StringBuilder("\n\n=== SOURCE LOCATIONS ===\n");
            for (Document doc : archSupplied) {
                sourceSection.append("- ").append(formatSourceLabel(doc)).append('\n');
            }
            sb.append(sourceSection);
        }

        if (trimTrailingNewlines(sb) > maxRenderedChars) {
            return null;
        }

        List<String> triplets = collectUniqueTriplets(archSupplied);
        if (!appendTripletsSection(sb, triplets, maxRenderedChars, allowWholeTripletSubset, renderedTripletsOut)) {
            return null;
        }

        String trimmed = sb.toString().trim();
        return trimmed.length() <= maxRenderedChars ? trimmed : null;
    }

    private static int trimTrailingNewlines(StringBuilder sb) {
        int len = sb.length();
        while (len > 0 && Character.isWhitespace(sb.charAt(len - 1))) {
            len--;
        }
        return len;
    }

    private boolean appendTripletsSection(StringBuilder sb,
                                          List<String> triplets,
                                          int maxRenderedChars,
                                          boolean allowWholeTripletSubset,
                                          List<String> renderedTripletsOut) {
        if (renderedTripletsOut != null) {
            renderedTripletsOut.clear();
        }
        if (triplets == null || triplets.isEmpty()) {
            return trimTrailingNewlines(sb) <= maxRenderedChars;
        }

        String heading = (trimTrailingNewlines(sb) > 0 ? "\n\n" : "") + "=== CODE GRAPH RELATIONSHIPS ===\n";
        int baseLen = trimTrailingNewlines(sb);
        sb.setLength(baseLen);

        if (baseLen + heading.length() > maxRenderedChars) {
            return false;
        }

        int added = 0;
        List<String> appended = new ArrayList<>();
        StringBuilder section = new StringBuilder(heading);
        for (String triplet : triplets) {
            String line = "- " + triplet + "\n";
            if (baseLen + section.length() + line.length() <= maxRenderedChars) {
                section.append(line);
                appended.add(triplet);
                added++;
            } else {
                if (!allowWholeTripletSubset) {
                    return false;
                }
                break;
            }
        }
        if (added == 0) {
            return false;
        }
        sb.append(section);
        if (trimTrailingNewlines(sb) <= maxRenderedChars) {
            if (renderedTripletsOut != null) {
                renderedTripletsOut.addAll(appended);
            }
            return true;
        }
        return false;
    }

    private void appendGraphDocumentBlock(StringBuilder sb, Document doc) {
        Map<String, Object> meta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();

        if (isPackageSource(meta)) {
            String pkg = resolvePackageIdentifier(meta);
            sb.append(String.format("Package: %s\n", pkg.isBlank() ? "default" : pkg));
            sb.append("Source: ").append(formatSourceLabel(doc)).append('\n');
            sb.append(String.format("Type: %s | Package: %s\n",
                    meta.getOrDefault("type", "PACKAGE"),
                    pkg.isBlank() ? "default" : pkg));
        } else {
            sb.append(String.format("File: %s (Lines %s-%s)\n",
                    meta.getOrDefault("filePath", "UNKNOWN"),
                    meta.getOrDefault("startLine", "?"),
                    meta.getOrDefault("endLine", "?")));
            sb.append("Source: ").append(formatSourceLabel(doc)).append('\n');
            sb.append(String.format("Type: %s | Package: %s | Class: %s | Element: %s\n",
                    meta.getOrDefault("type", "UNKNOWN"),
                    meta.getOrDefault("packageName", ""),
                    meta.getOrDefault("className", ""),
                    meta.getOrDefault("elementName", "")));
        }

        Object parent = meta.get("parentChunkId");
        if (parent != null) {
            sb.append(String.format("Parent Chunk: %s\n", parent));
        }
        Object ownerContext = meta.get(RetrievalConstants.METADATA_OWNER_CONTEXT);
        if (ownerContext != null && !ownerContext.toString().isBlank()) {
            sb.append(String.format("Owner Context: %s\n", ownerContext.toString().trim()));
        }
        Object superClass = meta.get("superClass");
        if (superClass != null) {
            sb.append(String.format("SuperClass: %s\n", superClass));
        }
        Object interfaces = meta.get("interfaces");
        if (interfaces != null) {
            sb.append(String.format("Interfaces: %s\n", interfaces));
        }
        Object rels = meta.get("relationships");
        if (rels instanceof Map<?, ?> relMap && !relMap.isEmpty()) {
            sb.append(String.format("Relationships: %s\n", relMap));
        }
        Object signature = meta.get("signature");
        if (signature != null && !signature.toString().isBlank()) {
            sb.append(String.format("Signature: %s\n", signature));
        }

        sb.append("Source Code:\n```java\n");
        sb.append(doc.getText() != null ? doc.getText() : "");
        sb.append("\n```\n\n");
    }

    private static String formatSourceLabel(Document doc) {
        Map<String, Object> meta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();
        String base;
        if (isPackageSource(meta)) {
            String pkg = resolvePackageIdentifier(meta);
            base = pkg.isBlank() ? "package:default" : "package:" + pkg;
        } else {
            String filePath = String.valueOf(meta.getOrDefault("filePath", "UNKNOWN"));
            String startLine = String.valueOf(meta.getOrDefault("startLine", "?"));
            String endLine = String.valueOf(meta.getOrDefault("endLine", "?"));
            String elementName = String.valueOf(meta.getOrDefault("elementName", ""));
            String className = String.valueOf(meta.getOrDefault("className", ""));
            String symbol = !elementName.isBlank() ? elementName : className;
            base = symbol.isBlank()
                    ? String.format("%s:%s-%s", filePath, startLine, endLine)
                    : String.format("%s:%s-%s#%s", filePath, startLine, endLine, symbol);
        }

        Set<String> routes = new LinkedHashSet<>();
        Object routesObj = meta.get(RetrievalConstants.METADATA_RETRIEVAL_ROUTES);
        if (routesObj instanceof Collection<?> coll) {
            for (Object r : coll) {
                if (r != null && !r.toString().isBlank()) {
                    routes.add(r.toString());
                }
            }
        } else if (routesObj instanceof String s && !s.isBlank()) {
            routes.add(s);
        }
        Object hop = meta.get(RetrievalConstants.METADATA_GRAPH_HOP);
        if (routes.isEmpty() && hop == null) {
            return base;
        }
        StringBuilder label = new StringBuilder(base).append(" [");
        boolean needSep = false;
        if (!routes.isEmpty()) {
            label.append("routes=").append(String.join(",", routes));
            needSep = true;
        }
        if (hop != null) {
            if (needSep) label.append(", ");
            label.append("hop=").append(hop);
        }
        label.append(']');
        return label.toString();
    }

    private static List<String> collectUniqueTriplets(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (Document doc : documents) {
            if (doc == null || doc.getMetadata() == null) {
                continue;
            }
            Object raw = doc.getMetadata().get(RetrievalConstants.METADATA_GRAPH_TRIPLETS);
            if (raw instanceof Collection<?> coll) {
                for (Object item : coll) {
                    if (item != null) {
                        String line = normalizeTripletLine(item.toString());
                        if (!line.isBlank()) {
                            unique.add(line);
                        }
                    }
                }
            } else if (raw instanceof String str && !str.isBlank()) {
                for (String part : str.split("\\R")) {
                    String line = normalizeTripletLine(part);
                    if (!line.isBlank()) {
                        unique.add(line);
                    }
                }
            }
        }
        return List.copyOf(unique);
    }

    private static String normalizeTripletLine(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\r', ' ').replace('\n', ' ').trim();
    }

    /**
     * Appends a formatted Markdown document block with metadata headers and source code.
     *
     * @param sb  target string builder
     * @param doc document to append
     */
    @SuppressWarnings("unchecked")
    private void appendDocumentBlock(StringBuilder sb, Document doc) {
        Map<String, Object> meta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();

        if (isPackageSource(meta)) {
            String pkg = resolvePackageIdentifier(meta);
            sb.append(String.format("Package: %s\n", pkg.isBlank() ? "default" : pkg));
            sb.append("Source: ").append(formatSourceLabel(doc)).append('\n');
            sb.append(String.format("Type: %s | Package: %s\n",
                    meta.getOrDefault("type", "PACKAGE"),
                    pkg.isBlank() ? "default" : pkg));
        } else {
            sb.append(String.format("File: %s (Lines %s-%s)\n",
                    meta.getOrDefault("filePath", "UNKNOWN"),
                    meta.getOrDefault("startLine", "?"),
                    meta.getOrDefault("endLine", "?")));
            sb.append(String.format("Type: %s | Package: %s | Class: %s | Element: %s\n",
                    meta.getOrDefault("type", "UNKNOWN"),
                    meta.getOrDefault("packageName", ""),
                    meta.getOrDefault("className", ""),
                    meta.getOrDefault("elementName", "")));
        }

        Object parent = meta.get("parentChunkId");
        if (parent != null) {
            sb.append(String.format("Parent Chunk: %s\n", parent));
        }
        Object ownerContext = meta.get(RetrievalConstants.METADATA_OWNER_CONTEXT);
        if (ownerContext != null && !ownerContext.toString().isBlank()) {
            sb.append(String.format("Owner Context: %s\n", ownerContext.toString().trim()));
        }
        Object superClass = meta.get("superClass");
        if (superClass != null) {
            sb.append(String.format("SuperClass: %s\n", superClass));
        }
        Object interfaces = meta.get("interfaces");
        if (interfaces != null) {
            sb.append(String.format("Interfaces: %s\n", interfaces));
        }
        Object rels = meta.get("relationships");
        if (rels instanceof Map<?, ?> relMap && !relMap.isEmpty()) {
            sb.append(String.format("Relationships: %s\n", relMap));
        }

        Object signature = meta.get("signature");
        if (signature != null && !signature.toString().isBlank()) {
            sb.append(String.format("Signature: %s\n", signature));
        }

        sb.append("Source Code:\n```java\n");
        sb.append(doc.getText());
        sb.append("\n```\n\n");
    }

    // ── Helpers ───────────────────────────────────────────────

    /**
     * Resolves the template resource filename corresponding to the provided chat mode.
     *
     * @param mode chat mode
     * @return template filename
     */
    private static String injectCitationInstructions(String rawTemplate, boolean includePackageRule) {
        String instructions = includePackageRule
                ? LIVE_FILE_CITATION_INSTRUCTION + LIVE_PACKAGE_CITATION_INSTRUCTION
                : LIVE_FILE_CITATION_INSTRUCTION;
        if (rawTemplate == null || rawTemplate.isBlank()) {
            return instructions;
        }
        String marker = "CRITICAL INSTRUCTIONS:\n";
        int idx = rawTemplate.indexOf(marker);
        if (idx >= 0) {
            int insertPos = idx + marker.length();
            return rawTemplate.substring(0, insertPos)
                    + instructions
                    + rawTemplate.substring(insertPos);
        }
        String contextMarker = "--- RETRIEVED JAVA CODE CONTEXT ---";
        int ctxIdx = rawTemplate.indexOf(contextMarker);
        if (ctxIdx >= 0) {
            return rawTemplate.substring(0, ctxIdx)
                    + instructions + "\n"
                    + rawTemplate.substring(ctxIdx);
        }
        return instructions + "\n" + rawTemplate;
    }

    private static boolean hasPackageChunks(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return false;
        }
        for (Document doc : documents) {
            if (doc != null && isPackageSource(doc.getMetadata())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPackageSource(Map<String, Object> meta) {
        if (meta == null || meta.isEmpty()) {
            return false;
        }
        String type = stringMeta(meta, "type");
        if ("PACKAGE".equalsIgnoreCase(type)) {
            return true;
        }
        String filePath = stringMeta(meta, "filePath");
        if (!filePath.isBlank()) {
            return false;
        }
        String packageName = stringMeta(meta, "packageName");
        String className = stringMeta(meta, "className");
        return !packageName.isBlank() && className.isBlank() && type.isBlank();
    }

    private static String resolvePackageIdentifier(Map<String, Object> meta) {
        String pkg = stringMeta(meta, "packageName");
        if (!pkg.isBlank()) {
            return pkg;
        }
        String elem = stringMeta(meta, "elementName");
        if (!elem.isBlank()) {
            return elem;
        }
        return "";
    }

    private static String stringMeta(Map<String, Object> meta, String key) {
        Object val = meta.get(key);
        return val == null ? "" : val.toString().trim();
    }

    private String getTemplateForMode(ChatMode mode) {
        return switch (mode) {
            case QUESTION_ANSWER -> "answer-question.st";
            case EXPLAIN_CLASS -> "explain-class.st";
            case EXPLAIN_METHOD -> "explain-method.st";
            case ARCHITECTURE -> "architecture.st";
            case PROJECT_SUMMARY -> "summarize-project.st";
            case WORKFLOW -> "workflow.st";
            case RELATIONSHIP, CALLS -> "relationship.st";
            case SEARCH -> "search.st";
            case DESIGN -> "design.st";
            default -> throw new IllegalArgumentException("Unsupported chat mode: " + mode);
        };
    }

    /**
     * Resolves the effective repository ID from explicit parameter or document metadata.
     *
     * @param repositoryId     explicit repository ID (nullable)
     * @param contextDocuments list of context documents (nullable)
     * @return effective repository ID
     */
    private String resolveRepositoryId(String repositoryId, List<Document> contextDocuments) {
        String effectiveRepoId = repositoryId;
        if ((effectiveRepoId == null || effectiveRepoId.isBlank()) && contextDocuments != null && !contextDocuments.isEmpty()) {
            effectiveRepoId = String.valueOf(contextDocuments.get(0).getMetadata().getOrDefault("repositoryId", "default"));
        }
        if (effectiveRepoId == null || effectiveRepoId.isBlank()) {
            effectiveRepoId = "default";
        }
        return effectiveRepoId;
    }

    /**
     * Internal container capturing the partitioned budgeted and omitted document subsets.
     *
     * @param budgetedDocuments documents admitted within budget limits
     * @param omittedDocuments  documents dropped due to budget constraints
     */
    private record BudgetResult(List<Document> budgetedDocuments, List<Document> omittedDocuments) {}

    /**
     * Admits a prefix of candidate documents in input order under the configured count
     * limit and estimated character budget, clamped to zero after reserving response space.
     * A document that exactly fills the character budget is admitted; the first document
     * that exceeds either limit and every subsequent document are omitted, even if a later
     * document would fit. The estimate includes text and fixed framing overhead, not the
     * complete rendered prompt.
     *
     * @param documents candidate documents; null or empty yields two empty lists
     * @return admitted prefix and omitted remainder, each preserving input order
     */
    private BudgetResult applyContextBudget(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return new BudgetResult(List.of(), List.of());
        }

        int availableBudget = Math.max(0, getMaxContextSize() - getReservedResponseSize());
        int currentSize = 0;
        int includedCount = 0;

        List<Document> budgetedDocuments = new ArrayList<>();
        List<Document> omittedDocuments = new ArrayList<>();
        boolean budgetExhausted = false;

        for (Document doc : documents) {
            if (budgetExhausted) {
                omittedDocuments.add(doc);
                continue;
            }

            if (includedCount >= getMaxContextDocuments()) {
                log.info("Context budget reached (max documents: {}). Remaining {} documents omitted.", 
                         maxContextDocuments, documents.size() - includedCount);
                budgetExhausted = true;
                omittedDocuments.add(doc);
                continue;
            }

            int docSize = calculateSize(doc);
            if (currentSize + docSize > availableBudget) {
                log.info("Context budget reached (size limit: {}/{}). Remaining {} documents omitted.", 
                         currentSize + docSize, availableBudget, documents.size() - includedCount);
                budgetExhausted = true;
                omittedDocuments.add(doc);
                continue;
            }

            budgetedDocuments.add(doc);
            currentSize += docSize;
            includedCount++;
        }

        log.debug("PROMPT_BUDGET_DIAGNOSTICS | inputChunks(reranked)={} | budgetedChunks={} | estimatedPromptSize={} chars | maxAllowedSize={}",
                 documents.size(), includedCount, currentSize, availableBudget);

        log.info("Budget summary - Retrieved: {}, Included: {}, Excluded: {}, Budget usage: {}/{}",
                 documents.size(), includedCount, omittedDocuments.size(), currentSize, availableBudget);

        return new BudgetResult(budgetedDocuments, omittedDocuments);
    }

    public int getMaxContextDocuments() {
        if (EvaluationScope.current() != null) return EvaluationScope.current().docs;
        return maxContextDocuments;
    }

    public void setMaxContextDocuments(int maxContextDocuments) {
        this.maxContextDocuments = maxContextDocuments;
    }

    public int getMaxContextSize() {
        if (EvaluationScope.current() != null) return EvaluationScope.current().chars;
        return maxContextSize;
    }

    public void setMaxContextSize(int maxContextSize) {
        this.maxContextSize = maxContextSize;
    }

    public int getReservedResponseSize() {
        if (EvaluationScope.current() != null) return EvaluationScope.current().reserve;
        return reservedResponseSize;
    }

    public void setReservedResponseSize(int reservedResponseSize) {
        this.reservedResponseSize = reservedResponseSize;
    }

    /**
     * Estimates document character length including block markdown framing overhead.
     *
     * @param doc document to measure
     * @return estimated character count
     */
    public int calculateSize(Document doc) {
        if (doc == null || doc.getText() == null) {
            return 0;
        }
        return doc.getText().length() + 150;
    }
}
