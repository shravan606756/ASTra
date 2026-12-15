package com.shravan.jcode_intelligence.graph;

import com.shravan.jcode_intelligence.model.QueryIntent;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Query-aware directional and edge-kind weighting profile for bounded code-graph traversal.
 */
public enum EdgeTraversalProfile {

    /**
     * Default balanced profile: favors outgoing calls and hierarchy links over incoming callers/subtypes.
     */
    BALANCED(1.00, 0.55, 1.00, 0.35, 1.00, 0.35),

    /**
     * Favors inheritance and interface relationships (both outgoing and incoming IMPLEMENTS/EXTENDS/OVERRIDES)
     * while damping CALLS/INTERFACE_DISPATCH weights without pruning 1-hop call edges below threshold.
     */
    HIERARCHY(0.45, 0.40, 1.00, 0.95, 1.00, 0.95),

    /**
     * Favors incoming call sites and constructors (CALLS, STATIC_CALL, CONSTRUCTOR_CALL, METHOD_REF,
     * INTERFACE_DISPATCH) while damping EXTENDS/IMPLEMENTS/OVERRIDES edges without pruning 1-hop links below threshold.
     */
    CALLERS(0.75, 1.00, 0.40, 0.32, 0.40, 0.35),

    /**
     * Prioritizes execution pipelines (CALLS, INTERFACE_DISPATCH, CONSTRUCTOR_CALL, METHOD_REF, STATIC_CALL)
     * while retaining 1-hop outgoing hierarchy and overrides and keeping AST EXTENDS subtype flood damped.
     */
    WORKFLOW_FLOW(1.00, 0.50, 0.32, 0.10, 0.35, 0.32);

    private static final Pattern HIERARCHY_QUERY_PATTERN = Pattern.compile(
            "\\b(implements?|implementing|implemented|extends?|extending|extended|interfaces?|subtyp\\w*|subclass\\w*|inherit\\w*|overrid\\w*)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern CALLER_QUERY_PATTERN = Pattern.compile(
            "\\b(callers?|uses|use|used|thrown|throws|throw|calls|invokes?|reference\\w*)\\b|\\bwhich\\b[^?]*\\bcall\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern EXECUTION_BEHAVIOR_PATTERN = Pattern.compile(
            "\\b(comput\\w*|resolv\\w*|resolution|delegat\\w*|contain\\w*|execut\\w*)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private final double outgoingCallMultiplier;
    private final double incomingCallMultiplier;
    private final double outgoingHierarchyMultiplier;
    private final double incomingHierarchyMultiplier;
    private final double outgoingOverrideMultiplier;
    private final double incomingOverrideMultiplier;

    EdgeTraversalProfile(double outgoingCallMultiplier,
                         double incomingCallMultiplier,
                         double outgoingHierarchyMultiplier,
                         double incomingHierarchyMultiplier,
                         double outgoingOverrideMultiplier,
                         double incomingOverrideMultiplier) {
        this.outgoingCallMultiplier = outgoingCallMultiplier;
        this.incomingCallMultiplier = incomingCallMultiplier;
        this.outgoingHierarchyMultiplier = outgoingHierarchyMultiplier;
        this.incomingHierarchyMultiplier = incomingHierarchyMultiplier;
        this.outgoingOverrideMultiplier = outgoingOverrideMultiplier;
        this.incomingOverrideMultiplier = incomingOverrideMultiplier;
    }

    /**
     * Returns the deterministic edge-kind & direction multiplier for this traversal profile.
     */
    public double directionalMultiplier(GraphEdgeKind kind, boolean incoming) {
        if (kind == null) {
            return incoming ? incomingCallMultiplier : outgoingCallMultiplier;
        }
        return switch (kind) {
            case EXTENDS, IMPLEMENTS -> incoming ? incomingHierarchyMultiplier : outgoingHierarchyMultiplier;
            case OVERRIDES -> incoming ? incomingOverrideMultiplier : outgoingOverrideMultiplier;
            case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, INTERFACE_DISPATCH, METHOD_REF ->
                    incoming ? incomingCallMultiplier : outgoingCallMultiplier;
        };
    }

    /**
     * Resolves an explicit traversal profile deterministically from query text, classified intent,
     * and whether primary seeds represent an interface or abstract type.
     */
    public static EdgeTraversalProfile resolve(String query,
                                               QueryIntent intent,
                                               boolean seedsInterfaceOrAbstractType) {
        String normalized = (query != null) ? query.trim().toLowerCase(Locale.ROOT) : "";
        if (!normalized.isEmpty() && CALLER_QUERY_PATTERN.matcher(normalized).find()) {
            return CALLERS;
        }
        if (!normalized.isEmpty() && HIERARCHY_QUERY_PATTERN.matcher(normalized).find()) {
            return HIERARCHY;
        }
        if (intent == QueryIntent.WORKFLOW) {
            return WORKFLOW_FLOW;
        }
        if (seedsInterfaceOrAbstractType) {
            return HIERARCHY;
        }
        if (!normalized.isEmpty() && EXECUTION_BEHAVIOR_PATTERN.matcher(normalized).find()) {
            return WORKFLOW_FLOW;
        }
        return BALANCED;
    }
}
