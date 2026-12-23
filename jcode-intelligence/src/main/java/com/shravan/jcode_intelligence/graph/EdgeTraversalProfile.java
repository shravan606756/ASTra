package com.shravan.jcode_intelligence.graph;

import com.shravan.jcode_intelligence.model.QueryIntent;
import com.shravan.jcode_intelligence.model.StructuralQueryPlan;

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

    private static final Pattern SUBTYPE_HINT = Pattern.compile(
            "\\b(subclass\\w*|subtype\\w*|subtypes|extending|classes\\s+(?:that\\s+)?extend)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SUPERTYPE_HINT = Pattern.compile(
            "\\b(superclass\\w*|supertype\\w*|parent\\s+class|what\\s+does\\b[^?]*\\bextend)\\b",
            Pattern.CASE_INSENSITIVE);

    /**
     * Explicit plan-conditioned directional and edge-kind policy layered cleanly onto {@link EdgeTraversalProfile}.
     */
    public enum TraversalRelationPolicy {
        /** Fallback to {@link EdgeTraversalProfile} defaults without extra plan filtering. */
        PROFILE_DEFAULT,
        /** CALLERS: incoming call edges + verified incoming overrides only; outgoing callees blocked. */
        CALLERS_INCOMING,
        /** CALLEES: outgoing call edges + verified outgoing hierarchy/dispatch only; incoming callers blocked. */
        CALLEES_OUTGOING,
        /** IMPLEMENTATIONS: inverse IMPLEMENTS (and subtype EXTENDS); outgoing hierarchy and calls blocked. */
        IMPLEMENTATIONS_INCOMING,
        /** IMPLEMENTATIONS outgoing: outgoing IMPLEMENTS and intermediate EXTENDS/OVERRIDES; incoming hierarchy and calls blocked. */
        IMPLEMENTATIONS_OUTGOING,
        /** INHERITANCE subtypes: incoming EXTENDS/IMPLEMENTS/OVERRIDES only. */
        INHERITANCE_SUBTYPES,
        /** INHERITANCE supertypes: outgoing EXTENDS/IMPLEMENTS/OVERRIDES only. */
        INHERITANCE_SUPERTYPES,
        /** INHERITANCE bidirectional: both outgoing and incoming hierarchy/override links; calls blocked. */
        INHERITANCE_BOTH,
        /** WORKFLOW: constrained mixed paths permitting verified calls, interface dispatch, outgoing hierarchy, and overrides within configured maxTier while suppressing subtype flood. */
        WORKFLOW_MIXED
    }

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
     * Computes deterministic directional multiplier under an explicit {@link TraversalRelationPolicy},
     * falling back cleanly to {@link #directionalMultiplier(GraphEdgeKind, boolean)} for {@code PROFILE_DEFAULT}.
     */
    public double directionalMultiplier(GraphEdgeKind kind, boolean incoming, TraversalRelationPolicy policy) {
        if (policy == null || policy == TraversalRelationPolicy.PROFILE_DEFAULT) {
            return directionalMultiplier(kind, incoming);
        }
        if (kind == null) {
            return directionalMultiplier(null, incoming);
        }
        return switch (policy) {
            case CALLERS_INCOMING -> switch (kind) {
                case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, METHOD_REF -> incoming ? 1.00 : 0.0;
                case INTERFACE_DISPATCH -> incoming ? 0.90 : 0.0;
                case OVERRIDES -> incoming ? 0.40 : 0.0;
                case EXTENDS, IMPLEMENTS -> 0.0;
            };
            case CALLEES_OUTGOING -> switch (kind) {
                case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, METHOD_REF, INTERFACE_DISPATCH -> incoming ? 0.0 : 1.00;
                case OVERRIDES -> incoming ? 0.0 : 0.35;
                case EXTENDS, IMPLEMENTS -> incoming ? 0.0 : 0.32;
            };
            case IMPLEMENTATIONS_INCOMING -> switch (kind) {
                case IMPLEMENTS -> incoming ? 1.00 : 0.0;
                case EXTENDS -> incoming ? 0.85 : 0.0;
                case OVERRIDES -> incoming ? 0.80 : 0.0;
                case INTERFACE_DISPATCH, CALLS, STATIC_CALL, CONSTRUCTOR_CALL, METHOD_REF -> 0.0;
            };
            case IMPLEMENTATIONS_OUTGOING -> switch (kind) {
                case IMPLEMENTS -> incoming ? 0.0 : 1.00;
                case EXTENDS -> incoming ? 0.0 : 0.85;
                case OVERRIDES -> incoming ? 0.0 : 0.80;
                case INTERFACE_DISPATCH, CALLS, STATIC_CALL, CONSTRUCTOR_CALL, METHOD_REF -> 0.0;
            };
            case INHERITANCE_SUBTYPES -> switch (kind) {
                case EXTENDS, IMPLEMENTS -> incoming ? 1.00 : 0.0;
                case OVERRIDES -> incoming ? 0.85 : 0.0;
                case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, INTERFACE_DISPATCH, METHOD_REF -> 0.0;
            };
            case INHERITANCE_SUPERTYPES -> switch (kind) {
                case EXTENDS, IMPLEMENTS -> incoming ? 0.0 : 1.00;
                case OVERRIDES -> incoming ? 0.0 : 0.85;
                case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, INTERFACE_DISPATCH, METHOD_REF -> 0.0;
            };
            case INHERITANCE_BOTH -> switch (kind) {
                case EXTENDS, IMPLEMENTS -> incoming ? 0.95 : 1.00;
                case OVERRIDES -> incoming ? 0.90 : 0.95;
                case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, INTERFACE_DISPATCH, METHOD_REF -> 0.0;
            };
            case WORKFLOW_MIXED -> switch (kind) {
                case CALLS, STATIC_CALL, CONSTRUCTOR_CALL, METHOD_REF -> incoming ? 0.45 : 1.00;
                case INTERFACE_DISPATCH -> incoming ? 0.0 : 0.95;
                case OVERRIDES -> incoming ? 0.35 : 0.40;
                case EXTENDS, IMPLEMENTS -> incoming ? 0.0 : 0.40;
            };
            case PROFILE_DEFAULT -> directionalMultiplier(kind, incoming);
        };
    }

    public static TraversalRelationPolicy resolveRelationPolicy(StructuralQueryPlan plan) {
        if (plan == null) {
            return TraversalRelationPolicy.PROFILE_DEFAULT;
        }
        StructuralQueryPlan.RelationshipClause primaryClause = plan.clauses().isEmpty() ? null : plan.clauses().get(0);
        return resolveRelationPolicy(plan, primaryClause);
    }

    public static TraversalRelationPolicy resolveRelationPolicy(StructuralQueryPlan plan,
                                                                 StructuralQueryPlan.RelationshipClause primaryClause) {
        StructuralQueryPlan.Relation relation = primaryClause != null ? primaryClause.relation() : plan.primaryRelation();
        return switch (relation) {
            case CALLERS -> TraversalRelationPolicy.CALLERS_INCOMING;
            case CALLEES -> TraversalRelationPolicy.CALLEES_OUTGOING;
            case IMPLEMENTATIONS -> {
                StructuralQueryPlan.Direction dir = primaryClause != null
                        ? primaryClause.direction()
                        : StructuralQueryPlan.Direction.INCOMING;
                yield dir == StructuralQueryPlan.Direction.OUTGOING
                        ? TraversalRelationPolicy.IMPLEMENTATIONS_OUTGOING
                        : TraversalRelationPolicy.IMPLEMENTATIONS_INCOMING;
            }
            case INHERITANCE -> {
                StructuralQueryPlan.Direction dir = primaryClause != null
                        ? primaryClause.direction()
                        : StructuralQueryPlan.Direction.BOTH;
                if (dir == StructuralQueryPlan.Direction.INCOMING) {
                    yield TraversalRelationPolicy.INHERITANCE_SUBTYPES;
                }
                if (dir == StructuralQueryPlan.Direction.OUTGOING) {
                    yield TraversalRelationPolicy.INHERITANCE_SUPERTYPES;
                }
                String query = plan.clauses().size() > 1 && primaryClause != null
                        ? primaryClause.reason().toLowerCase(Locale.ROOT)
                        : plan.query().toLowerCase(Locale.ROOT);
                boolean asksSub = SUBTYPE_HINT.matcher(query).find();
                boolean asksSuper = SUPERTYPE_HINT.matcher(query).find();
                if (asksSub && !asksSuper) {
                    yield TraversalRelationPolicy.INHERITANCE_SUBTYPES;
                }
                if (asksSuper && !asksSub) {
                    yield TraversalRelationPolicy.INHERITANCE_SUPERTYPES;
                }
                yield TraversalRelationPolicy.INHERITANCE_BOTH;
            }
            case WORKFLOW -> TraversalRelationPolicy.WORKFLOW_MIXED;
            default -> TraversalRelationPolicy.PROFILE_DEFAULT;
        };
    }

    /**
     * Resolves an explicit traversal profile deterministically from query text, classified intent,
     * and whether primary seeds represent an interface or abstract type.
     */
    public static EdgeTraversalProfile resolve(String query,
                                               QueryIntent intent,
                                               boolean seedsInterfaceOrAbstractType) {
        return resolve(com.shravan.jcode_intelligence.service.StructuralQueryPlanner.plan(query, intent),
                seedsInterfaceOrAbstractType);
    }

    public static EdgeTraversalProfile resolve(StructuralQueryPlan plan,
                                               boolean seedsInterfaceOrAbstractType) {
        if (plan == null) {
            return seedsInterfaceOrAbstractType ? HIERARCHY : BALANCED;
        }
        return switch (plan.primaryRelation()) {
            case CALLERS -> CALLERS;
            case IMPLEMENTATIONS, INHERITANCE -> HIERARCHY;
            case CALLEES, WORKFLOW -> (plan.intent() == QueryIntent.WORKFLOW || !seedsInterfaceOrAbstractType)
                    ? WORKFLOW_FLOW
                    : HIERARCHY;
            default -> seedsInterfaceOrAbstractType ? HIERARCHY : BALANCED;
        };
    }
}
