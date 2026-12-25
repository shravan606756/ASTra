package com.shravan.jcode_intelligence.model.benchmark;

import java.util.ArrayList;
import java.util.List;

/**
 * Definition of a single ground-truth query in a benchmark suite.
 */
public class BenchmarkQueryDefinition {

    private String queryId;
    private String query;
    private String category;
    private String repositoryId;
    private String expectedIntent;
    private List<RelevantChunkDefinition> relevantChunks = new ArrayList<>();
    private String referenceAnswer;
    private String sourceRevision;
    private List<String> expectedCitations = new ArrayList<>();
    private List<ExpectedEdgeDefinition> expectedEdges = new ArrayList<>();

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private List<RequiredEvidenceGroup> requiredEvidenceGroups;

    public List<RequiredEvidenceGroup> getRequiredEvidenceGroups() { return requiredEvidenceGroups; }
    public void setRequiredEvidenceGroups(List<RequiredEvidenceGroup> value) { requiredEvidenceGroups = value; }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private List<List<ExpectedEdgeDefinition>> alternativeExpectedEdgePaths;

    public List<List<ExpectedEdgeDefinition>> getAlternativeExpectedEdgePaths() { return alternativeExpectedEdgePaths; }
    public void setAlternativeExpectedEdgePaths(List<List<ExpectedEdgeDefinition>> value) { alternativeExpectedEdgePaths = value; }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private ExpectedQueryPlan expectedPlan;

    public ExpectedQueryPlan getExpectedPlan() { return expectedPlan; }
    public void setExpectedPlan(ExpectedQueryPlan value) { expectedPlan = value; }

    public BenchmarkQueryDefinition() {
    }

    public BenchmarkQueryDefinition(String queryId, String query, String category, String repositoryId,
                                   String expectedIntent, List<RelevantChunkDefinition> relevantChunks,
                                   String referenceAnswer, List<String> expectedCitations) {
        this.queryId = queryId;
        this.query = query;
        this.category = category;
        this.repositoryId = repositoryId;
        this.expectedIntent = expectedIntent;
        this.relevantChunks = (relevantChunks != null) ? relevantChunks : new ArrayList<>();
        this.referenceAnswer = referenceAnswer;
        this.expectedCitations = (expectedCitations != null) ? expectedCitations : new ArrayList<>();
    }

    public String getQueryId() {
        return queryId;
    }

    public void setQueryId(String queryId) {
        this.queryId = queryId;
    }

    public String getQuery() {
        return query;
    }

    public void setQuery(String query) {
        this.query = query;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getRepositoryId() {
        return repositoryId;
    }

    public void setRepositoryId(String repositoryId) {
        this.repositoryId = repositoryId;
    }

    public String getExpectedIntent() {
        return expectedIntent;
    }

    public void setExpectedIntent(String expectedIntent) {
        this.expectedIntent = expectedIntent;
    }

    public List<RelevantChunkDefinition> getRelevantChunks() {
        return relevantChunks;
    }

    public void setRelevantChunks(List<RelevantChunkDefinition> relevantChunks) {
        this.relevantChunks = relevantChunks;
    }

    public String getReferenceAnswer() {
        return referenceAnswer;
    }

    public void setReferenceAnswer(String referenceAnswer) {
        this.referenceAnswer = referenceAnswer;
    }

    public String getSourceRevision() {
        return sourceRevision;
    }

    public void setSourceRevision(String sourceRevision) {
        this.sourceRevision = sourceRevision;
    }

    public List<String> getExpectedCitations() {
        return expectedCitations;
    }

    public void setExpectedCitations(List<String> expectedCitations) {
        this.expectedCitations = expectedCitations;
    }

    public List<ExpectedEdgeDefinition> getExpectedEdges() {
        return expectedEdges;
    }

    public void setExpectedEdges(List<ExpectedEdgeDefinition> expectedEdges) {
        this.expectedEdges = (expectedEdges != null) ? expectedEdges : new ArrayList<>();
    }
}

