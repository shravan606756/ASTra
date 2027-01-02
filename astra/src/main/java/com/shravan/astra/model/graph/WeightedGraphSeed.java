package com.shravan.astra.model.graph;

/**
 * Canonical scored graph seed admitted into bounded traversal frontier.
 */
public record WeightedGraphSeed(
        String seedKey,
        String nodeId,
        String symbol,
        String targetKey,
        String ownerKey,
        SeedOrigin origin,
        double weight,
        boolean explicitQueryAnchor
) {
    /**
     * Ordered seed prior provenance tiers: exact qualified declaration > dense/sparse consensus
     * > verified call site > synthetic type-owned entry method > single-branch text match
     * > supplementary metadata > symbol fallback.
     */
    public enum SeedOrigin {
        EXACT_QUALIFIED_DECLARATION(1, 1.00),
        DENSE_SPARSE_CONSENSUS(2, 0.92),
        VERIFIED_CALL_SITE(3, 0.84),
        TYPE_OWNED_ENTRY_METHOD(4, 0.78),
        SINGLE_BRANCH_TEXT_MATCH(5, 0.72),
        SUPPLEMENTARY_METADATA(6, 0.68),
        SYMBOL_FALLBACK(7, 0.60);

        private final int rankOrder;
        private final double baseWeight;

        SeedOrigin(int rankOrder, double baseWeight) {
            this.rankOrder = rankOrder;
            this.baseWeight = baseWeight;
        }

        public int rankOrder() {
            return rankOrder;
        }

        public double baseWeight() {
            return baseWeight;
        }

        /**
         * Returns {@code true} when this origin denotes synthetic declaration ownership expansion
         * from a type node to one of its owned entry methods rather than a direct AST call site.
         */
        public boolean isSyntheticOwnership() {
            return this == TYPE_OWNED_ENTRY_METHOD;
        }
    }

    public WeightedGraphSeed {
        seedKey = seedKey != null ? seedKey.trim() : "";
        nodeId = (nodeId != null && !nodeId.isBlank()) ? nodeId.trim() : null;
        symbol = (symbol != null && !symbol.isBlank()) ? symbol.trim() : null;
        targetKey = (targetKey != null && !targetKey.isBlank()) ? targetKey.trim() : null;
        ownerKey = (ownerKey != null && !ownerKey.isBlank()) ? ownerKey.trim() : null;
        origin = origin != null ? origin : SeedOrigin.SYMBOL_FALLBACK;
        if (Double.isNaN(weight) || weight <= 0.0) {
            weight = 0.0;
        } else if (weight > 1.0) {
            weight = 1.0;
        }
    }

    public WeightedGraphSeed(String nodeId, double weight) {
        this(nodeId, nodeId, null, null, null, SeedOrigin.EXACT_QUALIFIED_DECLARATION, weight, false);
    }

    public String canonicalCacheToken() {
        return java.util.Arrays.asList(seedKey, nodeId, symbol, targetKey, ownerKey, origin.name(),
                Double.toString(weight), Boolean.toString(explicitQueryAnchor)).stream()
                .map(value -> value == null ? "-1:" : value.length() + ":" + value)
                .collect(java.util.stream.Collectors.joining());
    }
}
