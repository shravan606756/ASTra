package com.shravan.astra.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

@ValidChatRequestTarget
public class ChatRequest {

    @Schema(description = "A non-blank query is required unless mode is CALLS and callTarget is non-blank.")
    private String query;

    @Schema(description = "Number of results. When omitted, defaults to 50 for mode=CALLS and 5 for all other modes.", example = "5")
    private Integer topK;

    private String repositoryId;

    private ChatMode mode;

    @Schema(description = "Symbol to look up in calls mode.", example = "parse")
    private String callTarget;

    private Boolean includeExplanation;

    public ChatRequest() {
    }

    public ChatRequest(String query, Integer topK, String repositoryId) {
        this.query = query;
        this.topK = topK;
        this.repositoryId = repositoryId;
    }

    public static ChatRequest forCalls(String callTarget, String repositoryId) {
        ChatRequest request = new ChatRequest(callTarget, 50, repositoryId);
        request.setMode(ChatMode.CALLS);
        request.setCallTarget(callTarget);
        request.setIncludeExplanation(Boolean.TRUE);
        return request;
    }

    public String getQuery() {
        return query;
    }

    public void setQuery(String query) {
        this.query = query;
    }

    public Integer getTopK() {
        return topK != null ? topK : 5;
    }

    @Schema(accessMode = Schema.AccessMode.READ_ONLY)
    public Integer getRawTopK() {
        return topK;
    }

    public void setTopK(Integer topK) {
        this.topK = topK;
    }

    public String getRepositoryId() {
        return repositoryId;
    }

    public void setRepositoryId(String repositoryId) {
        this.repositoryId = repositoryId;
    }

    public ChatMode getMode() {
        return mode != null ? mode : ChatMode.AUTO;
    }

    public void setMode(ChatMode mode) {
        this.mode = mode;
    }

    public String getCallTarget() {
        return callTarget;
    }

    public void setCallTarget(String callTarget) {
        this.callTarget = callTarget;
    }

    public Boolean getIncludeExplanation() {
        return includeExplanation;
    }

    public void setIncludeExplanation(Boolean includeExplanation) {
        this.includeExplanation = includeExplanation;
    }
}
