package com.shravan.jcode_intelligence.model.benchmark;

import com.shravan.jcode_intelligence.model.StructuralQueryPlan;
import java.util.List;

public record ExpectedQueryPlan(List<String> targets, List<Clause> clauses) {
    public record Clause(StructuralQueryPlan.Relation relation, StructuralQueryPlan.Direction direction,
                         List<String> anchors) {}

    public static ExpectedQueryPlan from(StructuralQueryPlan plan) {
        return new ExpectedQueryPlan(plan.targets().stream().map(t -> t.symbol()).toList(),
                plan.clauses().stream().map(c -> new Clause(c.relation(), c.direction(),
                        c.anchors().stream().map(a -> a.symbol()).toList())).toList());
    }
}
