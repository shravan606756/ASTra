package com.shravan.jcode_intelligence.model.benchmark;

import java.util.List;

/** Any one complete set satisfies a group. References are one-based relevantChunks positions. */
public record RequiredEvidenceGroup(String groupId, String description, List<List<Integer>> alternativeEvidenceSets) {}
