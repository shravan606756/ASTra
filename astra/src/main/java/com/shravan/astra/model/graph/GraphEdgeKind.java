package com.shravan.astra.model.graph;

/**
 * Edge kinds represented in the PostgreSQL code graph.
 */
public enum GraphEdgeKind {
    CALLS,
    STATIC_CALL,
    CONSTRUCTOR_CALL,
    INTERFACE_DISPATCH,
    METHOD_REF,
    OVERRIDES,
    EXTENDS,
    IMPLEMENTS
}
