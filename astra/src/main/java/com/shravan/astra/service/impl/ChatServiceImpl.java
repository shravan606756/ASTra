package com.shravan.astra.service.impl;

import com.shravan.astra.config.IntentRetrievalConfig;
import com.shravan.astra.dto.request.ChatMode;
import com.shravan.astra.dto.request.ChatRequest;
import com.shravan.astra.dto.response.ChatResponse;
import com.shravan.astra.dto.response.ChunkResponse;
import com.shravan.astra.dto.response.GroupedSourceResponse;
import com.shravan.astra.llm.LLMClient;
import com.shravan.astra.llm.LiveCitationResolver;
import com.shravan.astra.llm.PromptBuilder;
import com.shravan.astra.llm.PromptContextResult;
import com.shravan.astra.llm.ResponseFormatter;
import com.shravan.astra.model.retrieval.QueryIntent;
import com.shravan.astra.service.ChatService;
import com.shravan.astra.service.calls.CallsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * Orchestrates the end-to-end question answering pipeline: intent classification,
 * hybrid retrieval, prompt budgeting, LLM generation, and source attribution.
 */
@Service
public class ChatServiceImpl implements ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatServiceImpl.class);

    private final RetrievalServiceImpl retrievalService;
    private final PromptBuilder promptBuilder;
    private final LLMClient llmClient;
    private final ResponseFormatter responseFormatter;
    private final IntentRetrievalConfig config;
    private final CallsService callsService;
    private final LiveCitationResolver liveCitationResolver;

    @Value("${astra.chat.citations.enabled:true}")
    private boolean citationsEnabled = true;

    public ChatServiceImpl(RetrievalServiceImpl retrievalService,
                           PromptBuilder promptBuilder,
                           LLMClient llmClient,
                           ResponseFormatter responseFormatter,
                           IntentRetrievalConfig config) {
        this(retrievalService, promptBuilder, llmClient, responseFormatter, config, null, new LiveCitationResolver());
    }

    public ChatServiceImpl(RetrievalServiceImpl retrievalService,
                           PromptBuilder promptBuilder,
                           LLMClient llmClient,
                           ResponseFormatter responseFormatter,
                           IntentRetrievalConfig config,
                           CallsService callsService) {
        this(retrievalService, promptBuilder, llmClient, responseFormatter, config, callsService, new LiveCitationResolver());
    }

    @Autowired
    public ChatServiceImpl(RetrievalServiceImpl retrievalService,
                           PromptBuilder promptBuilder,
                           LLMClient llmClient,
                           ResponseFormatter responseFormatter,
                           IntentRetrievalConfig config,
                           @Autowired(required = false) CallsService callsService,
                           @Autowired(required = false) LiveCitationResolver liveCitationResolver) {
        this.retrievalService = retrievalService;
        this.promptBuilder = promptBuilder;
        this.llmClient = llmClient;
        this.responseFormatter = responseFormatter;
        this.config = config;
        this.callsService = callsService;
        this.liveCitationResolver = liveCitationResolver != null ? liveCitationResolver : new LiveCitationResolver();
    }

    public boolean isCitationsEnabled() {
        return citationsEnabled;
    }

    public void setCitationsEnabled(boolean citationsEnabled) {
        this.citationsEnabled = citationsEnabled;
    }

    /**
     * Retrieves context for the request, submits a budgeted prompt to the LLM, and returns
     * its answer with deduplicated sources drawn only from the supplied context documents.
     * When intent debugging is enabled, includes retrieval latency in milliseconds and
     * retrieved, supplied, and omitted document counts before source deduplication.
     * Retrieval, prompt assembly, and model call failures propagate to the caller;
     * an LLM response without a result or output becomes the client's fallback answer.
     *
     * @param request query, retrieval limit, repository ID, and chat mode
     * @return answer and attributed sources, with optional intent diagnostics
     * @throws NullPointerException if request is null
     */
    @Override
    public ChatResponse answer(ChatRequest request) {
        if (request != null && request.getMode() == ChatMode.CALLS) {
            if (callsService == null) {
                throw new IllegalStateException("Caller lookup service is unavailable.");
            }
            return callsService.lookup(request);
        }

        long retrievalStart = System.currentTimeMillis();

        // Step 1: Classify intent
        QueryIntent intent = retrievalService.classifyIntent(request.getQuery(), request.getMode());

        // Step 2: Retrieve documents
        List<Document> documents = retrievalService.retrieve(
                request.getQuery(),
                request.getTopK(),
                request.getRepositoryId(),
                request.getMode()
        );

        long retrievalLatency = System.currentTimeMillis() - retrievalStart;

        // Step 3: Build intent-aware prompt with budgeted context tracking
        PromptContextResult promptResult = promptBuilder.buildPromptContext(
                request.getQuery(), documents, request.getRepositoryId(), intent, request.getMode(), citationsEnabled);

        // Step 4: Generate LLM answer
        String answer = llmClient.generateAnswer(promptResult.promptText());

        // Step 5: Format sources using ONLY documents actually supplied within budget
        List<ChunkResponse> sources = responseFormatter.formatChunks(promptResult.suppliedDocuments());
        List<GroupedSourceResponse> groupedSources = responseFormatter.groupSourcesByFile(sources);

        // Step 5b: Verify and rewrite inline citations against supplied context (zero disk/JGit I/O)
        if (citationsEnabled) {
            LiveCitationResolver.ResolvedAnswer resolved = liveCitationResolver.resolve(answer, groupedSources);
            answer = resolved.answer();
            groupedSources = resolved.groupedSources();
        }

        // Step 6: Assemble response with debug info
        ChatResponse response = new ChatResponse(request.getQuery(), answer, sources);
        response.setGroupedSources(groupedSources);

        if (config.isDebugIntentEnabled()) {
            response.setClassifiedIntent(intent.name());
            response.setRetrievalStrategy(intent.name() + "_STRATEGY");
            response.setRetrievedChunkTypes(retrievalService.computeChunkTypeCounts(documents));
            response.setRetrievalLatencyMs(retrievalLatency);
            response.setRetrievedChunkCount(documents != null ? documents.size() : 0);
            response.setSuppliedChunkCount(promptResult.suppliedDocuments().size());
            response.setOmittedChunkCount(promptResult.omittedDocuments().size());
        }

        return response;
    }
}
