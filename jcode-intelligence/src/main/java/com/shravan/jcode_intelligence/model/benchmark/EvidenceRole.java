package com.shravan.jcode_intelligence.model.benchmark;

/** The role of a judged code declaration in answering a benchmark query. */
public enum EvidenceRole {
    /** Named target that establishes the relationship being investigated. */
    ANCHOR,
    /** Evidence that directly answers the query. */
    ANSWER
}
