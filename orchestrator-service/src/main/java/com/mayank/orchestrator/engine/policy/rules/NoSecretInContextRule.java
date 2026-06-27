package com.mayank.orchestrator.engine.policy.rules;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.policy.PolicyRule;
import com.mayank.orchestrator.engine.policy.PolicyVerdict;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Blocks any stage from executing if the pipeline context contains secret-shaped content.
 *
 * <p>Two checks, each sufficient for a violation:
 * <ol>
 *   <li><strong>Key-name heuristic</strong> — a context key whose lower-cased name contains one of
 *       the known secret-field substrings (password, secret, private_key, credential, …) indicates
 *       that a secret escaped into the shared context and must be remediated before the pipeline
 *       continues.
 *   <li><strong>Value pattern</strong> — a context value matching a known secret pattern
 *       (AWS access-key {@code AKIA…}, PEM private-key header) regardless of the key name.
 * </ol>
 *
 * <p>Intentionally conservative: false positives are preferable to silently passing secrets
 * through the pipeline.
 */
public final class NoSecretInContextRule implements PolicyRule {

    private static final List<String> SECRET_KEY_SUBSTRINGS = List.of(
            "password", "passwd", "secret", "private_key", "privatekey", "api_key", "apikey",
            "credential");

    private static final Pattern AWS_ACCESS_KEY = Pattern.compile("AKIA[0-9A-Z]{16}");
    private static final Pattern PEM_PRIVATE_KEY =
            Pattern.compile("-----BEGIN .{0,20}PRIVATE KEY-----");

    @Override
    public String name() {
        return "NoSecretInContext";
    }

    @Override
    public PolicyVerdict evaluate(WorkflowContext ctx, Stage stage) {
        for (Map.Entry<String, Object> entry : ctx.state().entrySet()) {
            String key = entry.getKey().toLowerCase(Locale.ROOT);

            // Check 1: key name resembles a secret field
            for (String sub : SECRET_KEY_SUBSTRINGS) {
                if (key.contains(sub)) {
                    return PolicyVerdict.violation(name(),
                            "context key '" + entry.getKey() + "' resembles a secret field");
                }
            }

            // Check 2: value contains a known secret pattern
            String value = String.valueOf(entry.getValue());
            if (AWS_ACCESS_KEY.matcher(value).find()) {
                return PolicyVerdict.violation(name(),
                        "context key '" + entry.getKey() + "' contains an AWS access key pattern");
            }
            if (PEM_PRIVATE_KEY.matcher(value).find()) {
                return PolicyVerdict.violation(name(),
                        "context key '" + entry.getKey() + "' contains a PEM private key");
            }
        }
        return PolicyVerdict.pass();
    }
}
