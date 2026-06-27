package com.mayank.orchestrator.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.policy.PolicyEngine;
import com.mayank.orchestrator.engine.policy.rules.ArtifactContentLintRule;
import com.mayank.orchestrator.engine.policy.rules.ArtifactPathAllowlistRule;
import com.mayank.orchestrator.engine.policy.rules.NoSecretInContextRule;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScenarioRunnerTest {

    /** Engine wired with the real three-rule policy + the docs/scenarios path allowlist. */
    private static WorkflowEngine realPolicyEngine() {
        PolicyEngine policy = new PolicyEngine(List.of(
                new NoSecretInContextRule(),
                new ArtifactPathAllowlistRule(Set.of("docs/scenarios")),
                new ArtifactContentLintRule()));
        return new WorkflowEngine(
                new InMemoryStateStore(), Sleeper.noOp(), ApprovalProvider.autoApprove(), policy);
    }

    @Test
    void runAndPersist_writesArtifactSet_auditTrace_andMetrics(@TempDir Path baseDir)
            throws IOException {
        var runner = new ScenarioRunner(
                new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp()),
                ScenarioFakes.compliant());

        ScenarioRunner.ScenarioOutcome outcome = runner.runAndPersist("greenfield", baseDir);

        assertThat(outcome.result().succeeded()).isTrue();

        Path dir = baseDir.resolve("greenfield");
        assertThat(outcome.directory()).isEqualTo(dir);

        // Artifact set — one file per produced context output.
        Path artifacts = dir.resolve("artifacts");
        assertThat(artifacts.resolve("requirements.artifact.md")).exists();
        assertThat(artifacts.resolve("design.artifact.md")).exists();
        assertThat(artifacts.resolve("implementation.artifact.md")).exists();
        assertThat(artifacts.resolve("test.report.md")).exists();
        assertThat(artifacts.resolve("documentation.artifact.md")).exists();
        assertThat(artifacts.resolve("release.md")).exists();

        // Reconstructable audit log.
        Path trace = dir.resolve("audit-trace.txt");
        assertThat(trace).exists();
        assertThat(Files.readString(trace))
                .contains("=== Audit trace: " + outcome.runId())
                .contains("STAGE_COMPLETED")
                .contains("APPROVAL_GRANTED");

        // Metrics summary.
        Path metrics = dir.resolve("metrics.txt");
        assertThat(metrics).exists();
        assertThat(Files.readString(metrics))
                .contains("=== Metrics: " + outcome.runId())
                .contains("success rate: 100.0%");
    }

    /**
     * No regression with the REAL policy active (artifacts now publish content/path that the policy
     * phase evaluates): a clean run still succeeds and writes its deliverables — and the internal
     * policy-signal keys are NOT dumped as artifact files.
     */
    @Test
    void runAndPersist_withRealPolicy_succeeds_andSkipsInternalKeys(@TempDir Path baseDir)
            throws IOException {
        var runner = new ScenarioRunner(realPolicyEngine(), ScenarioFakes.compliant());

        ScenarioRunner.ScenarioOutcome outcome = runner.runAndPersist("greenfield", baseDir);

        assertThat(outcome.result().succeeded()).isTrue();
        Path artifacts = baseDir.resolve("greenfield").resolve("artifacts");
        assertThat(artifacts.resolve("requirements.artifact.md")).exists();
        assertThat(artifacts.resolve("release.md")).exists();
        // artifact.content / artifact.path are policy signals, not deliverables → not written
        assertThat(artifacts.resolve("artifact.content.md")).doesNotExist();
        assertThat(artifacts.resolve("artifact.path.md")).doesNotExist();
    }

    /**
     * The file-write guard: when the intended artifact path is outside the allowlist, the write is
     * rejected (not performed) — exercised by injecting an allowlist that doesn't match the
     * docs/scenarios intended paths. The workflow itself still succeeds; only the writes are blocked.
     */
    @Test
    void persist_rejectsArtifactWrites_whenIntendedPathOutsideAllowlist(@TempDir Path baseDir)
            throws IOException {
        var runner = new ScenarioRunner(
                realPolicyEngine(), ScenarioFakes.compliant(), Set.of("/forbidden"));

        ScenarioRunner.ScenarioOutcome outcome = runner.runAndPersist("greenfield", baseDir);

        assertThat(outcome.result().succeeded()).isTrue(); // engine policy is independent of the write guard
        Path artifacts = baseDir.resolve("greenfield").resolve("artifacts");
        // every intended path is outside the injected allowlist → nothing written
        assertThat(artifacts.resolve("requirements.artifact.md")).doesNotExist();
        assertThat(artifacts.resolve("design.artifact.md")).doesNotExist();
        assertThat(artifacts.resolve("release.md")).doesNotExist();
        // observability outputs are not artifact-guarded and are still written
        assertThat(baseDir.resolve("greenfield").resolve("audit-trace.txt")).exists();
    }
}
