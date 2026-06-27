package com.mayank.orchestrator.engine.policy;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import java.util.List;

/**
 * Evaluates an ordered list of {@link PolicyRule}s against the current context and stage.
 * Fails fast: returns the first {@link PolicyVerdict.Violation} found; returns
 * {@link PolicyVerdict.Pass} only if all rules pass.
 *
 * <p>The rule list is fixed at construction — compose different engines for different
 * environments (e.g., strict prod vs. permissive dev).
 */
public final class PolicyEngine {

    private final List<PolicyRule> rules;

    public PolicyEngine(List<PolicyRule> rules) {
        this.rules = List.copyOf(rules);
    }

    /** Allows everything — used when no policy rules are configured. */
    public static PolicyEngine allowAll() {
        return new PolicyEngine(List.of());
    }

    public PolicyVerdict evaluate(WorkflowContext ctx, Stage stage) {
        for (PolicyRule rule : rules) {
            PolicyVerdict verdict = rule.evaluate(ctx, stage);
            if (verdict instanceof PolicyVerdict.Violation) return verdict;
        }
        return PolicyVerdict.pass();
    }

    public List<PolicyRule> rules() {
        return rules;
    }
}
