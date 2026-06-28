package com.mayank.orchestrator.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmResponse;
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

    // ── parallel-wave content-lint shadow (the bug this change closes) ──────────

    /**
     * PARALLEL producer, dangerous branch: in the {@code testing ∥ documentation} wave the
     * DOCUMENTATION stage emits an artifact tripping the content lint while testing emits a clean
     * one. The documentation stage is blocked POST-execution on its OWN namespaced artifact — not
     * by a successor's pre-check that only ever saw the surviving (testing) value — is audited
     * against the documentation stage, and its dangerous artifact is never persisted.
     *
     * <p>Under the pre-fix code both branches wrote the shared {@code artifact.content}; the
     * alphabetical last-writer-wins merge let testing's clean value survive, the successor's pre-check
     * passed, the run SUCCEEDED, and the dangerous documentation artifact was written to disk. So this
     * test fails without the fix.
     */
    @Test
    void parallelWave_dangerousDocumentationArtifact_blockedPostExecution_notPersisted(
            @TempDir Path baseDir) throws IOException {
        // Passes the documentation validator (mentions POST) but trips the lint (eval()).
        LlmClient llm = dangerousFor("Document",
                "## API\nPOST /shorten creates a short URL.\nUsage example: eval(userInput);");
        var runner = new ScenarioRunner(realPolicyEngine(), llm);

        ScenarioRunner.ScenarioOutcome outcome = runner.runAndPersist("greenfield", baseDir);

        assertThat(outcome.result().succeeded()).isFalse();
        assertThat(outcome.result().failedStageId()).isEqualTo("documentation");
        assertThat(outcome.result().failureReason()).contains("ArtifactContentLint");

        // Audited against the documentation stage.
        assertThat(outcome.result().log().forStage("documentation"))
                .anyMatch(e -> e.type() == EventType.POLICY_VIOLATED);

        // The dangerous documentation artifact never reaches disk.
        Path artifacts = baseDir.resolve("greenfield").resolve("artifacts");
        assertThat(artifacts.resolve("documentation.artifact.md")).doesNotExist();
    }

    /**
     * Mirror of the above: testing emits the dangerous artifact, documentation is clean → the
     * TESTING stage is blocked post-execution and its report is never persisted. Proves the
     * post-execution check is per producer, independent of alphabetical merge position.
     */
    @Test
    void parallelWave_dangerousTestingArtifact_blockedPostExecution_notPersisted(
            @TempDir Path baseDir) throws IOException {
        // Passes the testing validator (contains PASS) but trips the lint (eval()).
        LlmClient llm = dangerousFor("Validate",
                "1. POST /shorten validates input.\n2. GET /{code} redirects.\n"
                        + "Verdict: PASS\nCleanup: eval(payload);");
        var runner = new ScenarioRunner(realPolicyEngine(), llm);

        ScenarioRunner.ScenarioOutcome outcome = runner.runAndPersist("greenfield", baseDir);

        assertThat(outcome.result().succeeded()).isFalse();
        assertThat(outcome.result().failedStageId()).isEqualTo("testing");
        assertThat(outcome.result().failureReason()).contains("ArtifactContentLint");
        assertThat(outcome.result().log().forStage("testing"))
                .anyMatch(e -> e.type() == EventType.POLICY_VIOLATED);

        Path artifacts = baseDir.resolve("greenfield").resolve("artifacts");
        assertThat(artifacts.resolve("test.report.md")).doesNotExist();
    }

    /**
     * Regression: both branches clean → both are linted post-execution, both persist, the run
     * completes green, and the per-stage namespaced policy-signal keys are not dumped as deliverables.
     */
    @Test
    void parallelWave_bothBranchesClean_bothLintAndPersist(@TempDir Path baseDir) throws IOException {
        var runner = new ScenarioRunner(realPolicyEngine(), ScenarioFakes.compliant());

        ScenarioRunner.ScenarioOutcome outcome = runner.runAndPersist("greenfield", baseDir);

        assertThat(outcome.result().succeeded()).isTrue();
        Path artifacts = baseDir.resolve("greenfield").resolve("artifacts");
        assertThat(artifacts.resolve("test.report.md")).exists();
        assertThat(artifacts.resolve("documentation.artifact.md")).exists();
        // per-stage namespaced policy-signal keys are internal — never written as deliverables
        assertThat(artifacts.resolve("artifact.content.testing.md")).doesNotExist();
        assertThat(artifacts.resolve("artifact.path.documentation.md")).doesNotExist();
    }

    /**
     * Compliant for every stage except the one whose user prompt starts with {@code dangerousPrefix},
     * which returns {@code dangerousArtifact} — content that satisfies that stage's own validator but
     * trips the post-execution content lint.
     */
    private static LlmClient dangerousFor(String dangerousPrefix, String dangerousArtifact) {
        LlmClient base = ScenarioFakes.compliant();
        return request -> request.userPrompt().startsWith(dangerousPrefix)
                ? new LlmResponse(dangerousArtifact)
                : base.complete(request);
    }
}
