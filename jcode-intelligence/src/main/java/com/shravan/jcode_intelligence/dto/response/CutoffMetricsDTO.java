package com.shravan.jcode_intelligence.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Ranking metrics at one cutoff. In a summary, each value is the mean across applicable queries. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CutoffMetricsDTO(
        Double hitRate,
        Double recall,
        Double precision,
        Double reciprocalRank,
        Double ndcg,
        Double averagePrecision,
        Double answerHitRate,
        Double answerReciprocalRank,
        Double answerNdcg,
        Double anchorOnlyMrr
) {
    public CutoffMetricsDTO(Double hitRate, Double recall, Double precision, Double reciprocalRank,
                            Double ndcg, Double averagePrecision, Double answerHitRate,
                            Double answerReciprocalRank, Double answerNdcg) {
        this(hitRate, recall, precision, reciprocalRank, ndcg, averagePrecision, answerHitRate,
                answerReciprocalRank, answerNdcg, null);
    }
}
