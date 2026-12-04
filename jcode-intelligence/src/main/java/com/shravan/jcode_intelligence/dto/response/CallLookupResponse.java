package com.shravan.jcode_intelligence.dto.response;

import java.util.ArrayList;
import java.util.List;

/**
 * Structured caller-lookup payload attached to {@link ChatResponse#getCallLookup()}
 * when {@link com.shravan.jcode_intelligence.dto.request.ChatMode#CALLS} is used.
 */
public class CallLookupResponse {

    private String target;
    private String normalizedTarget;
    private String targetKind;
    private String repositoryId;
    private String generationId;
    private String sparseGenerationId;
    private Integer schemaVersion;
    private String status;
    private String statusMessage;

    private List<CallEvidenceItem> confirmedCalls = new ArrayList<>();
    private List<CallEvidenceItem> interfaceDispatchCandidates = new ArrayList<>();
    private List<CallEvidenceItem> methodReferences = new ArrayList<>();
    private List<CallEvidenceItem> unresolvedCandidates = new ArrayList<>();
    private List<CallEvidenceItem> relatedSpringUsages = new ArrayList<>();
    private List<String> analysisLimits = new ArrayList<>();
    private boolean truncated;
    private long queryLatencyMs;

    public CallLookupResponse() {
    }

    public String getTarget() {
        return target;
    }

    public void setTarget(String target) {
        this.target = target;
    }

    public String getNormalizedTarget() {
        return normalizedTarget;
    }

    public void setNormalizedTarget(String normalizedTarget) {
        this.normalizedTarget = normalizedTarget;
    }

    public String getTargetKind() {
        return targetKind;
    }

    public void setTargetKind(String targetKind) {
        this.targetKind = targetKind;
    }

    public String getRepositoryId() {
        return repositoryId;
    }

    public void setRepositoryId(String repositoryId) {
        this.repositoryId = repositoryId;
    }

    public String getGenerationId() {
        return generationId;
    }

    public void setGenerationId(String generationId) {
        this.generationId = generationId;
    }

    public String getSparseGenerationId() {
        return sparseGenerationId;
    }

    public void setSparseGenerationId(String sparseGenerationId) {
        this.sparseGenerationId = sparseGenerationId;
    }

    public Integer getSchemaVersion() {
        return schemaVersion;
    }

    public void setSchemaVersion(Integer schemaVersion) {
        this.schemaVersion = schemaVersion;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getStatusMessage() {
        return statusMessage;
    }

    public void setStatusMessage(String statusMessage) {
        this.statusMessage = statusMessage;
    }

    public List<CallEvidenceItem> getConfirmedCalls() {
        return confirmedCalls;
    }

    public void setConfirmedCalls(List<CallEvidenceItem> confirmedCalls) {
        this.confirmedCalls = confirmedCalls != null ? confirmedCalls : new ArrayList<>();
    }

    public List<CallEvidenceItem> getInterfaceDispatchCandidates() {
        return interfaceDispatchCandidates;
    }

    public void setInterfaceDispatchCandidates(List<CallEvidenceItem> interfaceDispatchCandidates) {
        this.interfaceDispatchCandidates = interfaceDispatchCandidates != null
                ? interfaceDispatchCandidates : new ArrayList<>();
    }

    public List<CallEvidenceItem> getMethodReferences() {
        return methodReferences;
    }

    public void setMethodReferences(List<CallEvidenceItem> methodReferences) {
        this.methodReferences = methodReferences != null ? methodReferences : new ArrayList<>();
    }

    public List<CallEvidenceItem> getUnresolvedCandidates() {
        return unresolvedCandidates;
    }

    public void setUnresolvedCandidates(List<CallEvidenceItem> unresolvedCandidates) {
        this.unresolvedCandidates = unresolvedCandidates != null ? unresolvedCandidates : new ArrayList<>();
    }

    public List<CallEvidenceItem> getRelatedSpringUsages() {
        return relatedSpringUsages;
    }

    public void setRelatedSpringUsages(List<CallEvidenceItem> relatedSpringUsages) {
        this.relatedSpringUsages = relatedSpringUsages != null ? relatedSpringUsages : new ArrayList<>();
    }

    public List<String> getAnalysisLimits() {
        return analysisLimits;
    }

    public void setAnalysisLimits(List<String> analysisLimits) {
        this.analysisLimits = analysisLimits != null ? analysisLimits : new ArrayList<>();
    }

    public boolean isTruncated() {
        return truncated;
    }

    public void setTruncated(boolean truncated) {
        this.truncated = truncated;
    }

    public long getQueryLatencyMs() {
        return queryLatencyMs;
    }

    public void setQueryLatencyMs(long queryLatencyMs) {
        this.queryLatencyMs = queryLatencyMs;
    }

    public boolean hasAnyEvidence() {
        return !confirmedCalls.isEmpty()
                || !interfaceDispatchCandidates.isEmpty()
                || !methodReferences.isEmpty()
                || !unresolvedCandidates.isEmpty()
                || !relatedSpringUsages.isEmpty();
    }
}
