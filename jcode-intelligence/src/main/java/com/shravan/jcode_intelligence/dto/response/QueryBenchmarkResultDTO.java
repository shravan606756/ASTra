package com.shravan.jcode_intelligence.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.shravan.jcode_intelligence.model.benchmark.ExpectedQueryPlan;
import com.shravan.jcode_intelligence.service.RetrievalEvaluator.EvidenceScore;
import com.shravan.jcode_intelligence.service.evaluation.ablation.QueryObservation;
import com.shravan.jcode_intelligence.model.benchmark.RelevantChunkDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Collections;

/**
 * Detailed evaluation and operational result for a single benchmark query.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class QueryBenchmarkResultDTO {

    private EvidenceScore rankedEvidence;
    public EvidenceScore getRankedEvidence() { return rankedEvidence; }
    public void setRankedEvidence(EvidenceScore value) { rankedEvidence = value; }

    private ExpectedQueryPlan expectedPlan;
    private ExpectedQueryPlan predictedPlan;
    public void setPlanEvaluation(ExpectedQueryPlan expected, ExpectedQueryPlan predicted) {
        expectedPlan = expected;
        predictedPlan = predicted;
    }
    public ExpectedQueryPlan getExpectedPlan() { return expectedPlan; }
    public ExpectedQueryPlan getPredictedPlan() { return predictedPlan; }
    public Boolean getPlanCorrect() { return expectedPlan == null ? null : expectedPlan.equals(predictedPlan); }

    private Integer returnedDepth;
    public Integer getReturnedDepth() { return returnedDepth; }
    public void setReturnedDepth(Integer value) { returnedDepth = value; }

    private QueryObservation observation;
    public QueryObservation getObservation() { return observation; }
    public void setObservation(QueryObservation value) { observation = value; }

    private String queryId;
    private String query;
    private String category;
    private String expectedIntent;
    private String classifiedIntent;
    private boolean intentMatch;
    private boolean hasGroundTruth = true;
    private String status; // "SUCCESS" or "FAILED"
    private String errorMessage;
    private String graphStatus;
    private String graphFallbackReason;
    private Integer graphCandidateCount;
    private List<RetrievedChunkDTO> retrievedChunks = new ArrayList<>();
    private QueryQualityMetricsDTO qualityMetrics;
    private QueryOperationalMetricsDTO operationalMetrics;
    private Integer candidateCount;
    private Long generationLatencyMs;
    private Long judgeLatencyMs;
    private Integer promptTokens;
    private Integer completionTokens;
    private Integer totalTokens;
    private QueryGenerationResultDTO generationResult;
    private CitationValidationDTO citationValidation;
    private List<RelevantChunkDefinition> unmatchedGroundTruths;

    public QueryBenchmarkResultDTO() {
    }

    public QueryBenchmarkResultDTO(String queryId, String query, String category, String expectedIntent,
            String classifiedIntent, boolean intentMatch, String status,
            String errorMessage, List<RetrievedChunkDTO> retrievedChunks,
            QueryQualityMetricsDTO qualityMetrics,
            QueryOperationalMetricsDTO operationalMetrics) {
        this.queryId = queryId;
        this.query = query;
        this.category = category;
        this.expectedIntent = expectedIntent;
        this.classifiedIntent = classifiedIntent;
        this.intentMatch = intentMatch;
        this.hasGroundTruth = (qualityMetrics != null);
        this.status = status;
        this.errorMessage = errorMessage;
        this.retrievedChunks = (retrievedChunks != null) ? retrievedChunks : new ArrayList<>();
        this.qualityMetrics = qualityMetrics;
        this.operationalMetrics = operationalMetrics;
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

    public String getExpectedIntent() {
        return expectedIntent;
    }

    public void setExpectedIntent(String expectedIntent) {
        this.expectedIntent = expectedIntent;
    }

    public String getClassifiedIntent() {
        return classifiedIntent;
    }

    public void setClassifiedIntent(String classifiedIntent) {
        this.classifiedIntent = classifiedIntent;
    }

    public boolean isIntentMatch() {
        return intentMatch;
    }

    public void setIntentMatch(boolean intentMatch) {
        this.intentMatch = intentMatch;
    }

    public boolean isHasGroundTruth() {
        return hasGroundTruth;
    }

    public void setHasGroundTruth(boolean hasGroundTruth) {
        this.hasGroundTruth = hasGroundTruth;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public List<RetrievedChunkDTO> getRetrievedChunks() {
        return retrievedChunks;
    }

    public void setRetrievedChunks(List<RetrievedChunkDTO> retrievedChunks) {
        this.retrievedChunks = retrievedChunks;
    }

    public QueryQualityMetricsDTO getQualityMetrics() {
        return qualityMetrics;
    }

    public void setQualityMetrics(QueryQualityMetricsDTO qualityMetrics) {
        this.qualityMetrics = qualityMetrics;
    }

    public QueryOperationalMetricsDTO getOperationalMetrics() {
        return operationalMetrics;
    }

    public void setOperationalMetrics(QueryOperationalMetricsDTO operationalMetrics) {
        this.operationalMetrics = operationalMetrics;
    }

    public Integer getCandidateCount() {
        return candidateCount;
    }

    public void setCandidateCount(Integer candidateCount) {
        this.candidateCount = candidateCount;
    }

    public Long getGenerationLatencyMs() {
        return generationLatencyMs;
    }

    public void setGenerationLatencyMs(Long generationLatencyMs) {
        this.generationLatencyMs = generationLatencyMs;
    }

    public Long getJudgeLatencyMs() {
        return judgeLatencyMs;
    }

    public void setJudgeLatencyMs(Long judgeLatencyMs) {
        this.judgeLatencyMs = judgeLatencyMs;
    }

    public Integer getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(Integer promptTokens) {
        this.promptTokens = promptTokens;
    }

    public Integer getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(Integer completionTokens) {
        this.completionTokens = completionTokens;
    }

    public Integer getTotalTokens() {
        return totalTokens;
    }

    public void setTotalTokens(Integer totalTokens) {
        this.totalTokens = totalTokens;
    }

    public QueryGenerationResultDTO getGenerationResult() {
        return generationResult;
    }

    public void setGenerationResult(QueryGenerationResultDTO generationResult) {
        this.generationResult = generationResult;
    }

    public CitationValidationDTO getCitationValidation() {
        return citationValidation;
    }

    public void setCitationValidation(CitationValidationDTO citationValidation) {
        this.citationValidation = citationValidation;
    }

    public List<RelevantChunkDefinition> getUnmatchedGroundTruths() {
        return unmatchedGroundTruths;
    }

    public void setUnmatchedGroundTruths(List<RelevantChunkDefinition> unmatchedGroundTruths) {
        this.unmatchedGroundTruths = unmatchedGroundTruths;
    }

    public String getGraphStatus() {
        return graphStatus;
    }

    public void setGraphStatus(String graphStatus) {
        this.graphStatus = graphStatus;
    }

    public String getGraphFallbackReason() {
        return graphFallbackReason;
    }

    public void setGraphFallbackReason(String graphFallbackReason) {
        this.graphFallbackReason = graphFallbackReason;
    }

    public Integer getGraphCandidateCount() {
        return graphCandidateCount;
    }

    public void setGraphCandidateCount(Integer graphCandidateCount) {
        this.graphCandidateCount = graphCandidateCount;
    }

    // ── Nested DTOs ──────────────────────────────────────────

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class RetrievedChunkDTO {
        private String chunkId;
        private String filePath;
        private String className;
        private String elementName;
        private String type;
        private int rank;
        private Boolean relevant;
        private Integer relevanceGrade;
        private String matchReason;

        public RetrievedChunkDTO() {
        }

        public RetrievedChunkDTO(String chunkId, String filePath, String className, String elementName,
                String type, int rank, Boolean relevant, Integer relevanceGrade) {
            this(chunkId, filePath, className, elementName, type, rank, relevant, relevanceGrade, null);
        }

        public RetrievedChunkDTO(String chunkId, String filePath, String className, String elementName,
                String type, int rank, Boolean relevant, Integer relevanceGrade, String matchReason) {
            this.chunkId = chunkId;
            this.filePath = filePath;
            this.className = className;
            this.elementName = elementName;
            this.type = type;
            this.rank = rank;
            this.relevant = relevant;
            this.relevanceGrade = relevanceGrade;
            this.matchReason = matchReason;
        }

        public String getChunkId() {
            return chunkId;
        }

        public void setChunkId(String chunkId) {
            this.chunkId = chunkId;
        }

        public String getFilePath() {
            return filePath;
        }

        public void setFilePath(String filePath) {
            this.filePath = filePath;
        }

        public String getClassName() {
            return className;
        }

        public void setClassName(String className) {
            this.className = className;
        }

        public String getElementName() {
            return elementName;
        }

        public void setElementName(String elementName) {
            this.elementName = elementName;
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public int getRank() {
            return rank;
        }

        public void setRank(int rank) {
            this.rank = rank;
        }

        public boolean isRelevant() {
            return relevant != null && relevant;
        }

        public Boolean getRelevant() {
            return relevant;
        }

        public void setRelevant(Boolean relevant) {
            this.relevant = relevant;
        }

        public Integer getRelevanceGrade() {
            return relevanceGrade;
        }

        public void setRelevanceGrade(Integer relevanceGrade) {
            this.relevanceGrade = relevanceGrade;
        }

        public String getMatchReason() {
            return matchReason;
        }

        public void setMatchReason(String matchReason) {
            this.matchReason = matchReason;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class QueryQualityMetricsDTO {
        private Map<Integer, CutoffMetricsDTO> cutoffMetrics;
        private double hitRateAt3;
        private double hitRateAt5;
        private double hitRateAt25;
        private double recallAt3;
        private double recallAt5;
        private double recallAt25;
        private double precisionAt3;
        private double precisionAt5;
        private double precisionAt25;
        private double reciprocalRank;
        private double ndcgAt3;
        private double ndcgAt5;
        private double ndcgAt25;
        private double contextPrecision;
        private double contextRecall;
        private Integer firstRelevantRank;
        private double hitRateAt10;
        private double hitRateAt20;
        private double recallAt10;
        private double recallAt20;
        private double ndcgAt10;
        private double allEvidenceHit;
        private Double suppliedSpanFraction;
        private Double suppliedAllEvidenceHit;
        private Double edgePrecision;
        private Double edgeRecall;
        private Integer signatureOnlyMatchedCount;
        private Double answerHitRateAt3;
        private Double answerHitRateAt5;
        private Double answerHitRateAt10;
        private Double answerHitRateAt20;
        private Double answerHitRateAt25;
        private Double answerReciprocalRankAt3;
        private Double answerReciprocalRankAt5;
        private Double answerReciprocalRankAt10;
        private Double answerReciprocalRankAt20;
        private Double answerReciprocalRankAt25;
        private Double answerNdcgAt3;
        private Double answerNdcgAt5;
        private Double answerNdcgAt10;
        private Double answerNdcgAt20;
        private Double answerNdcgAt25;
        private Double averagePrecision;

        public QueryQualityMetricsDTO() {
        }

        public Integer getFirstRelevantRank() {
            return firstRelevantRank;
        }

        public void setFirstRelevantRank(Integer firstRelevantRank) {
            this.firstRelevantRank = firstRelevantRank;
        }

        public Map<Integer, CutoffMetricsDTO> getCutoffMetrics() { return cutoffMetrics; }
        public void setCutoffMetrics(Map<Integer, CutoffMetricsDTO> cutoffMetrics) {
            this.cutoffMetrics = cutoffMetrics == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(cutoffMetrics));
            if (cutoffMetrics == null) return;
            cutoffMetrics.forEach((k, values) -> {
                switch (k) {
                    case 3 -> {
                        if (values.hitRate() != null) hitRateAt3 = values.hitRate();
                        if (values.recall() != null) recallAt3 = values.recall();
                        if (values.precision() != null) precisionAt3 = values.precision();
                        if (values.ndcg() != null) ndcgAt3 = values.ndcg();
                        answerHitRateAt3 = values.answerHitRate();
                        answerReciprocalRankAt3 = values.answerReciprocalRank();
                        answerNdcgAt3 = values.answerNdcg();
                    }
                    case 5 -> {
                        if (values.hitRate() != null) hitRateAt5 = values.hitRate();
                        if (values.recall() != null) recallAt5 = values.recall();
                        if (values.precision() != null) precisionAt5 = values.precision();
                        if (values.ndcg() != null) ndcgAt5 = values.ndcg();
                        answerHitRateAt5 = values.answerHitRate();
                        answerReciprocalRankAt5 = values.answerReciprocalRank();
                        answerNdcgAt5 = values.answerNdcg();
                    }
                    case 10 -> {
                        if (values.hitRate() != null) hitRateAt10 = values.hitRate();
                        if (values.recall() != null) recallAt10 = values.recall();
                        if (values.ndcg() != null) ndcgAt10 = values.ndcg();
                        answerHitRateAt10 = values.answerHitRate();
                        answerReciprocalRankAt10 = values.answerReciprocalRank();
                        answerNdcgAt10 = values.answerNdcg();
                    }
                    case 20 -> {
                        if (values.hitRate() != null) hitRateAt20 = values.hitRate();
                        if (values.recall() != null) recallAt20 = values.recall();
                        answerHitRateAt20 = values.answerHitRate();
                        answerReciprocalRankAt20 = values.answerReciprocalRank();
                        answerNdcgAt20 = values.answerNdcg();
                    }
                    case 25 -> {
                        if (values.hitRate() != null) hitRateAt25 = values.hitRate();
                        if (values.recall() != null) recallAt25 = values.recall();
                        if (values.precision() != null) precisionAt25 = values.precision();
                        if (values.ndcg() != null) ndcgAt25 = values.ndcg();
                        answerHitRateAt25 = values.answerHitRate();
                        answerReciprocalRankAt25 = values.answerReciprocalRank();
                        answerNdcgAt25 = values.answerNdcg();
                    }
                    default -> { }
                }
            });
        }

        public CutoffMetricsDTO metricsAt(int k) {
            if (cutoffMetrics != null && cutoffMetrics.containsKey(k)) return cutoffMetrics.get(k);
            return switch (k) {
                case 3 -> new CutoffMetricsDTO(hitRateAt3, recallAt3, precisionAt3, null, ndcgAt3, null, answerHitRateAt3, answerReciprocalRankAt3, answerNdcgAt3);
                case 5 -> new CutoffMetricsDTO(hitRateAt5, recallAt5, precisionAt5, null, ndcgAt5, null, answerHitRateAt5, answerReciprocalRankAt5, answerNdcgAt5);
                case 10 -> new CutoffMetricsDTO(hitRateAt10, recallAt10, null, null, ndcgAt10, null, answerHitRateAt10, answerReciprocalRankAt10, answerNdcgAt10);
                case 20 -> new CutoffMetricsDTO(hitRateAt20, recallAt20, null, null, null, null, answerHitRateAt20, answerReciprocalRankAt20, answerNdcgAt20);
                case 25 -> new CutoffMetricsDTO(hitRateAt25, recallAt25, precisionAt25, null, ndcgAt25, null, answerHitRateAt25, answerReciprocalRankAt25, answerNdcgAt25);
                default -> null;
            };
        }

        public double getHitRateAt3() {
            return hitRateAt3;
        }

        public void setHitRateAt3(double hitRateAt3) {
            this.hitRateAt3 = hitRateAt3;
        }

        public double getHitRateAt5() {
            return hitRateAt5;
        }

        public void setHitRateAt5(double hitRateAt5) {
            this.hitRateAt5 = hitRateAt5;
        }

        public double getHitRateAt25() {
            return hitRateAt25;
        }

        public void setHitRateAt25(double hitRateAt25) {
            this.hitRateAt25 = hitRateAt25;
        }

        public double getRecallAt3() {
            return recallAt3;
        }

        public void setRecallAt3(double recallAt3) {
            this.recallAt3 = recallAt3;
        }

        public double getRecallAt5() {
            return recallAt5;
        }

        public void setRecallAt5(double recallAt5) {
            this.recallAt5 = recallAt5;
        }

        public double getRecallAt25() {
            return recallAt25;
        }

        public void setRecallAt25(double recallAt25) {
            this.recallAt25 = recallAt25;
        }

        public double getPrecisionAt3() {
            return precisionAt3;
        }

        public void setPrecisionAt3(double precisionAt3) {
            this.precisionAt3 = precisionAt3;
        }

        public double getPrecisionAt5() {
            return precisionAt5;
        }

        public void setPrecisionAt5(double precisionAt5) {
            this.precisionAt5 = precisionAt5;
        }

        public double getPrecisionAt25() {
            return precisionAt25;
        }

        public void setPrecisionAt25(double precisionAt25) {
            this.precisionAt25 = precisionAt25;
        }

        public double getReciprocalRank() {
            return reciprocalRank;
        }

        public void setReciprocalRank(double reciprocalRank) {
            this.reciprocalRank = reciprocalRank;
        }

        public double getNdcgAt3() {
            return ndcgAt3;
        }

        public void setNdcgAt3(double ndcgAt3) {
            this.ndcgAt3 = ndcgAt3;
        }

        public double getNdcgAt5() {
            return ndcgAt5;
        }

        public void setNdcgAt5(double ndcgAt5) {
            this.ndcgAt5 = ndcgAt5;
        }

        public double getNdcgAt25() {
            return ndcgAt25;
        }

        public void setNdcgAt25(double ndcgAt25) {
            this.ndcgAt25 = ndcgAt25;
        }

        public double getContextPrecision() {
            return contextPrecision;
        }

        public void setContextPrecision(double contextPrecision) {
            this.contextPrecision = contextPrecision;
        }

        public double getContextRecall() {
            return contextRecall;
        }

        public void setContextRecall(double contextRecall) {
            this.contextRecall = contextRecall;
        }

        public double getHitRateAt10() { return hitRateAt10; }
        public void setHitRateAt10(double hitRateAt10) { this.hitRateAt10 = hitRateAt10; }
        public double getHitRateAt20() { return hitRateAt20; }
        public void setHitRateAt20(double hitRateAt20) { this.hitRateAt20 = hitRateAt20; }
        public double getRecallAt10() { return recallAt10; }
        public void setRecallAt10(double recallAt10) { this.recallAt10 = recallAt10; }
        public double getRecallAt20() { return recallAt20; }
        public void setRecallAt20(double recallAt20) { this.recallAt20 = recallAt20; }
        public double getNdcgAt10() { return ndcgAt10; }
        public void setNdcgAt10(double ndcgAt10) { this.ndcgAt10 = ndcgAt10; }
        public double getAllEvidenceHit() { return allEvidenceHit; }
        public void setAllEvidenceHit(double allEvidenceHit) { this.allEvidenceHit = allEvidenceHit; }
        public Double getSuppliedSpanFraction() { return suppliedSpanFraction; }
        public void setSuppliedSpanFraction(Double suppliedSpanFraction) { this.suppliedSpanFraction = suppliedSpanFraction; }
        public Double getSuppliedAllEvidenceHit() { return suppliedAllEvidenceHit; }
        public void setSuppliedAllEvidenceHit(Double suppliedAllEvidenceHit) { this.suppliedAllEvidenceHit = suppliedAllEvidenceHit; }
        public Double getEdgePrecision() { return edgePrecision; }
        public void setEdgePrecision(Double edgePrecision) { this.edgePrecision = edgePrecision; }
        public Double getEdgeRecall() { return edgeRecall; }
        public void setEdgeRecall(Double edgeRecall) { this.edgeRecall = edgeRecall; }
        public Double getAnswerHitRateAt3() { return answerHitRateAt3; }
        public void setAnswerHitRateAt3(Double answerHitRateAt3) { this.answerHitRateAt3 = answerHitRateAt3; }
        public Double getAnswerHitRateAt5() { return answerHitRateAt5; }
        public void setAnswerHitRateAt5(Double answerHitRateAt5) { this.answerHitRateAt5 = answerHitRateAt5; }
        public Double getAnswerHitRateAt10() { return answerHitRateAt10; }
        public void setAnswerHitRateAt10(Double answerHitRateAt10) { this.answerHitRateAt10 = answerHitRateAt10; }
        public Double getAnswerHitRateAt20() { return answerHitRateAt20; }
        public void setAnswerHitRateAt20(Double answerHitRateAt20) { this.answerHitRateAt20 = answerHitRateAt20; }
        public Double getAnswerHitRateAt25() { return answerHitRateAt25; }
        public void setAnswerHitRateAt25(Double answerHitRateAt25) { this.answerHitRateAt25 = answerHitRateAt25; }
        public Double getAnswerReciprocalRankAt3() { return answerReciprocalRankAt3; }
        public void setAnswerReciprocalRankAt3(Double answerReciprocalRankAt3) { this.answerReciprocalRankAt3 = answerReciprocalRankAt3; }
        public Double getAnswerReciprocalRankAt5() { return answerReciprocalRankAt5; }
        public void setAnswerReciprocalRankAt5(Double answerReciprocalRankAt5) { this.answerReciprocalRankAt5 = answerReciprocalRankAt5; }
        public Double getAnswerReciprocalRankAt10() { return answerReciprocalRankAt10; }
        public void setAnswerReciprocalRankAt10(Double answerReciprocalRankAt10) { this.answerReciprocalRankAt10 = answerReciprocalRankAt10; }
        public Double getAnswerReciprocalRankAt20() { return answerReciprocalRankAt20; }
        public void setAnswerReciprocalRankAt20(Double answerReciprocalRankAt20) { this.answerReciprocalRankAt20 = answerReciprocalRankAt20; }
        public Double getAnswerReciprocalRankAt25() { return answerReciprocalRankAt25; }
        public void setAnswerReciprocalRankAt25(Double answerReciprocalRankAt25) { this.answerReciprocalRankAt25 = answerReciprocalRankAt25; }
        public Double getAnswerNdcgAt3() { return answerNdcgAt3; }
        public void setAnswerNdcgAt3(Double answerNdcgAt3) { this.answerNdcgAt3 = answerNdcgAt3; }
        public Double getAnswerNdcgAt5() { return answerNdcgAt5; }
        public void setAnswerNdcgAt5(Double answerNdcgAt5) { this.answerNdcgAt5 = answerNdcgAt5; }
        public Double getAnswerNdcgAt10() { return answerNdcgAt10; }
        public void setAnswerNdcgAt10(Double answerNdcgAt10) { this.answerNdcgAt10 = answerNdcgAt10; }
        public Double getAnswerNdcgAt20() { return answerNdcgAt20; }
        public void setAnswerNdcgAt20(Double answerNdcgAt20) { this.answerNdcgAt20 = answerNdcgAt20; }
        public Double getAnswerNdcgAt25() { return answerNdcgAt25; }
        public void setAnswerNdcgAt25(Double answerNdcgAt25) { this.answerNdcgAt25 = answerNdcgAt25; }
        public Double getAveragePrecision() { return averagePrecision; }
        public void setAveragePrecision(Double averagePrecision) { this.averagePrecision = averagePrecision; }
        public Integer getSignatureOnlyMatchedCount() { return signatureOnlyMatchedCount; }
        public void setSignatureOnlyMatchedCount(Integer signatureOnlyMatchedCount) { this.signatureOnlyMatchedCount = signatureOnlyMatchedCount; }
    }

    public static class QueryOperationalMetricsDTO {
        private long totalLatencyMs;
        private long embeddingLatencyMs;
        private long vectorSearchLatencyMs;
        private long rerankingLatencyMs;
        private int retrievedChunkCount;
        private Integer candidateCount;

        public QueryOperationalMetricsDTO() {
        }

        public QueryOperationalMetricsDTO(long totalLatencyMs, long embeddingLatencyMs,
                long vectorSearchLatencyMs, long rerankingLatencyMs,
                int retrievedChunkCount) {
            this(totalLatencyMs, embeddingLatencyMs, vectorSearchLatencyMs, rerankingLatencyMs, retrievedChunkCount, null);
        }

        public QueryOperationalMetricsDTO(long totalLatencyMs, long embeddingLatencyMs,
                long vectorSearchLatencyMs, long rerankingLatencyMs,
                int retrievedChunkCount, Integer candidateCount) {
            this.totalLatencyMs = totalLatencyMs;
            this.embeddingLatencyMs = embeddingLatencyMs;
            this.vectorSearchLatencyMs = vectorSearchLatencyMs;
            this.rerankingLatencyMs = rerankingLatencyMs;
            this.retrievedChunkCount = retrievedChunkCount;
            this.candidateCount = candidateCount;
        }

        public long getTotalLatencyMs() {
            return totalLatencyMs;
        }

        public void setTotalLatencyMs(long totalLatencyMs) {
            this.totalLatencyMs = totalLatencyMs;
        }

        public long getEmbeddingLatencyMs() {
            return embeddingLatencyMs;
        }

        public void setEmbeddingLatencyMs(long embeddingLatencyMs) {
            this.embeddingLatencyMs = embeddingLatencyMs;
        }

        public long getVectorSearchLatencyMs() {
            return vectorSearchLatencyMs;
        }

        public void setVectorSearchLatencyMs(long vectorSearchLatencyMs) {
            this.vectorSearchLatencyMs = vectorSearchLatencyMs;
        }

        public long getRerankingLatencyMs() {
            return rerankingLatencyMs;
        }

        public void setRerankingLatencyMs(long rerankingLatencyMs) {
            this.rerankingLatencyMs = rerankingLatencyMs;
        }

        public int getRetrievedChunkCount() {
            return retrievedChunkCount;
        }

        public void setRetrievedChunkCount(int retrievedChunkCount) {
            this.retrievedChunkCount = retrievedChunkCount;
        }

        public Integer getCandidateCount() {
            return candidateCount;
        }

        public void setCandidateCount(Integer candidateCount) {
            this.candidateCount = candidateCount;
        }
    }
}
