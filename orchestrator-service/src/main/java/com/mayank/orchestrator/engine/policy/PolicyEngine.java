package com.mayank.orchestrator.engine.policy;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import java.util.List;
import java.util.Map;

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

    /**
     * Post-execution per-producer check. Evaluates ONLY the {@link ArtifactScopedRule}s against a
     * single stage's own produced {@code outputs}, reading each rule's per-stage
     * {@linkplain ArtifactScopedRule#keyFor namespaced key}. Context-wide rules (e.g. secret
     * scanning) are intentionally excluded here — they run over the whole context in
     * {@link #evaluate}. Returns the first {@link PolicyVerdict.Violation}, else
     * {@link PolicyVerdict.Pass}.
     *
     * <p>This makes every producing stage responsible for its own artifact passing policy before
     * its outputs merge into the parent context or reach disk — correct under both sequential and
     * parallel execution, where a shared key cannot represent concurrent producers and a successor's
     * pre-check never sees a terminal producer's output.
     */
    public PolicyVerdict evaluateArtifact(Map<String, Object> outputs, Stage stage) {
        for (PolicyRule rule : rules) {
            if (rule instanceof ArtifactScopedRule scoped) {
                Object artifact = outputs.get(ArtifactScopedRule.keyFor(scoped.contextKey(), stage.id()));
                if (artifact == null) {
                    continue; // this stage produced nothing for this rule
                }
                // Expose the stage's OWN artifact under the rule's canonical key so the existing
                // rule evaluates it unchanged — no rule modification, no shared mutable key.
                WorkflowContext view =
                        WorkflowContext.start(stage.id()).put(stage.id(), scoped.contextKey(), artifact);
                PolicyVerdict verdict = rule.evaluate(view, stage);
                if (verdict instanceof PolicyVerdict.Violation) return verdict;
            }
        }
        return PolicyVerdict.pass();
    }

    public List<PolicyRule> rules() {
        return rules;
    }
}
