package com.mayank.orchestrator.workflow;

import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.observability.AuditReport;
import com.mayank.orchestrator.engine.policy.rules.ArtifactContentLintRule;
import com.mayank.orchestrator.engine.policy.rules.ArtifactPathAllowlistRule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Executes a named governed scenario DAG and persists its deliverables under
 * {@code <baseDir>/<scenario>/}: one file per produced artifact, the reconstructable audit trace,
 * and the metrics summary. All three derive from the single run, so they always reconcile.
 *
 * <p>Every artifact file write is routed through the same {@link ArtifactPathAllowlistRule} allowlist
 * ({@code docs/scenarios/**}) used by the engine's pre-execution policy phase: a write whose intended
 * path is outside the allowlist is rejected (logged, not performed) rather than escaping the
 * sanctioned output tree.
 */
@Component
public class ScenarioRunner {

    private static final Logger log = LoggerFactory.getLogger(ScenarioRunner.class);

    /** Artifacts may only be written under here — same prefix the policy phase enforces. */
    static final Set<String> WRITE_ALLOWLIST = Set.of("docs/scenarios");

    /**
     * Per-producer policy-contract key prefixes (published for the lint/allowlist rules under
     * namespaced keys like {@code artifact.content.testing}) — internal signals, not deliverables.
     */
    private static final Set<String> INTERNAL_KEY_PREFIXES =
            Set.of(ArtifactContentLintRule.CONTEXT_KEY, ArtifactPathAllowlistRule.CONTEXT_KEY);

    private final WorkflowEngine engine;
    private final LlmClient llm;
    private final ArtifactPathAllowlistRule writeGuard;

    public ScenarioRunner(WorkflowEngine engine, LlmClient llm) {
        this(engine, llm, WRITE_ALLOWLIST);
    }

    /** Test seam: inject the write allowlist to exercise rejection of out-of-allowlist paths. */
    ScenarioRunner(WorkflowEngine engine, LlmClient llm, Set<String> writeAllowlist) {
        this.engine = engine;
        this.llm = llm;
        this.writeGuard = new ArtifactPathAllowlistRule(writeAllowlist);
    }

    public record ScenarioOutcome(String runId, Path directory, WorkflowResult result) {}

    public ScenarioOutcome runAndPersist(String scenario, Path baseDir) throws IOException {
        DependencyGraph graph = ScenarioCatalog.forName(scenario, llm);
        String runId = scenario + "-" + Instant.now().toEpochMilli();

        WorkflowResult result = engine.run(graph, WorkflowContext.start(runId));

        Path dir = baseDir.resolve(scenario);
        persist(scenario, dir, runId, result);
        return new ScenarioOutcome(runId, dir, result);
    }

    private void persist(String scenario, Path dir, String runId, WorkflowResult result)
            throws IOException {
        Path artifacts = dir.resolve("artifacts");
        Files.createDirectories(artifacts);

        for (Map.Entry<String, Object> entry : result.finalContext().state().entrySet()) {
            String key = entry.getKey();
            if (isInternalKey(key)) {
                continue; // policy-signal keys (incl. per-stage namespaced), not deliverable artifacts
            }
            String fileName = sanitize(key) + ".md";
            String intendedPath = "docs/scenarios/" + scenario + "/artifacts/" + fileName;
            if (!writeGuard.allows(intendedPath)) {
                log.warn("artifact_write_rejected scenario={} key={} path={} reason=outside-allowlist",
                        scenario, key, intendedPath);
                continue; // rejected by the allowlist — not written
            }
            Files.writeString(artifacts.resolve(fileName), String.valueOf(entry.getValue()),
                    StandardCharsets.UTF_8);
        }

        Files.writeString(dir.resolve("audit-trace.txt"),
                AuditReport.renderTrace(runId, result.log()), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("metrics.txt"),
                AuditReport.renderMetrics(runId, result.log()), StandardCharsets.UTF_8);
    }

    /** True for the policy-signal keys (the bare contract key or any per-stage namespaced form). */
    private static boolean isInternalKey(String key) {
        for (String prefix : INTERNAL_KEY_PREFIXES) {
            if (key.equals(prefix) || key.startsWith(prefix + ".")) {
                return true;
            }
        }
        return false;
    }

    private static String sanitize(String key) {
        return key.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
