package com.mayank.orchestrator.engine.policy.rules;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.policy.ArtifactScopedRule;
import com.mayank.orchestrator.engine.policy.PolicyVerdict;
import java.util.Set;

/**
 * Blocks any stage from executing if the pipeline context declares an artifact write target
 * (context key {@value #CONTEXT_KEY}) whose path is not under one of the configured prefixes.
 *
 * <p>If the key is absent the rule passes — only explicitly declared paths are checked.
 * This allows stages that don't write artifacts to pass without annotation overhead.
 *
 * <p>Configure the allowlist at startup; each prefix is a path prefix, not a glob
 * (e.g. {@code "/app"} covers {@code "/app/dist"} and {@code "/app/releases/v1"}).
 */
public final class ArtifactPathAllowlistRule implements ArtifactScopedRule {

    public static final String CONTEXT_KEY = "artifact.path";

    private final Set<String> allowedPrefixes;

    public ArtifactPathAllowlistRule(Set<String> allowedPrefixes) {
        this.allowedPrefixes = Set.copyOf(allowedPrefixes);
    }

    @Override
    public String name() {
        return "ArtifactPathAllowlist";
    }

    @Override
    public String contextKey() {
        return CONTEXT_KEY;
    }

    /** True if {@code path} sits under one of the allow-listed prefixes. Reused by file-write guards. */
    public boolean allows(String path) {
        return allowedPrefixes.stream().anyMatch(path::startsWith);
    }

    @Override
    public PolicyVerdict evaluate(WorkflowContext ctx, Stage stage) {
        return ctx.get(CONTEXT_KEY)
                .map(v -> String.valueOf(v))
                .map(path -> allows(path)
                        ? PolicyVerdict.pass()
                        : PolicyVerdict.violation(name(),
                                "artifact path '" + path
                                        + "' is outside the allowlisted prefixes " + allowedPrefixes))
                .orElse(PolicyVerdict.pass());
    }
}
