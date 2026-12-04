package com.shravan.jcode_intelligence.dto.request;

import jakarta.validation.constraints.AssertTrue;

public class ChatRequest {

    private String query;

    private Integer topK;

    private String repositoryId;

    private ChatMode mode;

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

    @AssertTrue(message = "Query must not be blank")
    public boolean isQueryOrCallTargetValid() {
        if (mode == ChatMode.CALLS) {
            return (callTarget != null && !callTarget.isBlank())
                    || (query != null && !query.isBlank());
        }
        return query != null && !query.isBlank();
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
