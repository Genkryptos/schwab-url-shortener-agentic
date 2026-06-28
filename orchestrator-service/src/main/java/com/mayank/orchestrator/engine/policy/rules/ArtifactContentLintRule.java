package com.mayank.orchestrator.engine.policy.rules;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.policy.ArtifactScopedRule;
import com.mayank.orchestrator.engine.policy.PolicyVerdict;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Blocks any stage from executing if the pipeline context contains artifact content
 * (context key {@value #CONTEXT_KEY}) that matches a known-dangerous code pattern.
 *
 * <p>If the key is absent the rule passes. The patterns catch the most common classes of
 * code-injection / unsafe-execution risk that should never appear in publishable artifacts:
 * <ul>
 *   <li>Java {@code Runtime.exec} / {@code ProcessBuilder} — process escape
 *   <li>Shell {@code rm -rf} — destructive shell injection
 *   <li>Template expression injection ({@code ${{ }}}) — SSTI / GitHub Actions injection
 *   <li>{@code eval()} calls — dynamic code execution (JS/Python/shell)
 *   <li>{@code os.system()} — Python process escape
 * </ul>
 */
public final class ArtifactContentLintRule implements ArtifactScopedRule {

    public static final String CONTEXT_KEY = "artifact.content";

    private static final List<Pattern> DANGEROUS = List.of(
            Pattern.compile("Runtime\\.getRuntime\\(\\)\\.exec\\("),
            Pattern.compile("new\\s+ProcessBuilder\\s*\\("),
            Pattern.compile(";\\s*rm\\s+-rf\\s"),
            Pattern.compile("\\$\\{\\{"),
            // \b avoids matching innocuous identifiers that merely end in "eval" (e.g. retrieval()).
            Pattern.compile("\\beval\\s*\\("),
            Pattern.compile("os\\.system\\s*\\("));

    @Override
    public String name() {
        return "ArtifactContentLint";
    }

    @Override
    public String contextKey() {
        return CONTEXT_KEY;
    }

    @Override
    public PolicyVerdict evaluate(WorkflowContext ctx, Stage stage) {
        return ctx.get(CONTEXT_KEY)
                .map(v -> String.valueOf(v))
                .map(content -> {
                    for (Pattern p : DANGEROUS) {
                        if (p.matcher(content).find()) {
                            return PolicyVerdict.violation(name(),
                                    "artifact content matches dangerous pattern: " + p.pattern());
                        }
                    }
                    return PolicyVerdict.pass();
                })
                .orElse(PolicyVerdict.pass());
    }
}
