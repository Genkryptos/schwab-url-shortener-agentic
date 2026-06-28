package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmResponse;
import com.mayank.orchestrator.engine.policy.ArtifactScopedRule;
import com.mayank.orchestrator.engine.policy.PolicyEngine;
import com.mayank.orchestrator.engine.policy.rules.ArtifactContentLintRule;
import com.mayank.orchestrator.engine.policy.rules.ArtifactPathAllowlistRule;
import com.mayank.orchestrator.engine.policy.rules.NoSecretInContextRule;
import com.mayank.orchestrator.engine.stages.LlmArtifactStage;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Policy guardrail tests. Each test wires one specific rule so the violation is unambiguous.
 * All tests use injected providers — no stdin, no network.
 */
class PolicyEngineTest {

    // ── helpers ──────────────────────────────────────────────────────────────

    private static WorkflowEngine engineWith(PolicyEngine policy) {
        return new WorkflowEngine(
                new InMemoryStateStore(), Sleeper.noOp(), ApprovalProvider.autoApprove(), policy);
    }

    private static Stage alwaysSucceeds(String id, List<String> deps, AtomicBoolean executed) {
        return new Stage() {
            @Override public String id() { return id; }
            @Override public List<String> dependsOn() { return deps; }
            @Override public StageResult execute(WorkflowContext ctx) {
                executed.set(true);
                return StageResult.Success.of("ran", id);
            }
        };
    }

    /** Stage A puts {@code key=value} into context, then stage B is the policy target. */
    private static Stage contextSeeder(String key, Object value) {
        return new Stage() {
            @Override public String id() { return "seeder"; }
            @Override public List<String> dependsOn() { return List.of(); }
            @Override public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Success(java.util.Map.of(key, value));
            }
        };
    }

    // ── REQUIRED: compliant stage passes ─────────────────────────────────────

    /**
     * A stage with clean context and a safe artifact path passes all three rules and executes.
     */
    @Test
    void compliantStage_passesAllRules_andExecutes() {
        PolicyEngine policy = new PolicyEngine(List.of(
                new NoSecretInContextRule(),
                new ArtifactPathAllowlistRule(Set.of("/app")),
                new ArtifactContentLintRule()));

        // Clean artifact path declared in context; stage B checks it complies
        Stage seeder = contextSeeder(ArtifactPathAllowlistRule.CONTEXT_KEY, "/app/dist/v1.jar");
        var executed = new AtomicBoolean(false);
        Stage target = alwaysSucceeds("release", List.of("seeder"), executed);

        WorkflowResult result = engineWith(policy)
                .run(new DependencyGraph(List.of(seeder, target)),
                        WorkflowContext.start("wf-compliant"));

        assertThat(result.succeeded()).isTrue();
        assertThat(executed.get()).isTrue();
        assertThat(result.log().events())
                .noneMatch(e -> e.type() == EventType.POLICY_VIOLATED);
    }

    // ── REQUIRED: violating stage is blocked pre-execution and audited ────────

    /**
     * REQUIRED: a secret-shaped key escaping into context blocks the next stage pre-execution.
     * POLICY_VIOLATED is in the log with rule name and reason; STAGE_ENTERED is absent.
     */
    @Test
    void secretInContext_blocksNextStage_audited() {
        PolicyEngine policy = new PolicyEngine(List.of(new NoSecretInContextRule()));

        // Stage A leaks a secret-shaped key into context
        Stage leaker = contextSeeder("db_password", "hunter2");
        var executed = new AtomicBoolean(false);
        Stage target = alwaysSucceeds("publish", List.of("seeder"), executed);

        WorkflowResult result = engineWith(policy)
                .run(new DependencyGraph(List.of(leaker, target)),
                        WorkflowContext.start("wf-secret"));

        // Workflow fails — policy blocked publish
        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("publish");
        assertThat(result.failureReason()).contains("NoSecretInContext");

        // publish never executed
        assertThat(executed.get()).isFalse();

        // POLICY_VIOLATED is audited with rule name + reason
        var publishEvents = result.log().forStage("publish");
        assertThat(publishEvents)
                .anyMatch(e -> e.type() == EventType.POLICY_VIOLATED);
        assertThat(publishEvents)
                .filteredOn(e -> e.type() == EventType.POLICY_VIOLATED)
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.detail()).contains("NoSecretInContext");
                    assertThat(e.detail()).contains("db_password");
                });

        // STAGE_ENTERED must be absent — the stage was blocked, not started
        assertThat(publishEvents)
                .noneMatch(e -> e.type() == EventType.STAGE_ENTERED);
    }

    /**
     * An artifact path outside the allowlist blocks the target stage pre-execution and is audited.
     */
    @Test
    void artifactPathOutsideAllowlist_blocksStage_audited() {
        PolicyEngine policy = new PolicyEngine(List.of(
                new ArtifactPathAllowlistRule(Set.of("/app", "/var/releases"))));

        Stage seeder = contextSeeder(ArtifactPathAllowlistRule.CONTEXT_KEY, "/tmp/evil/backdoor.sh");
        var executed = new AtomicBoolean(false);
        Stage target = alwaysSucceeds("deploy", List.of("seeder"), executed);

        WorkflowResult result = engineWith(policy)
                .run(new DependencyGraph(List.of(seeder, target)),
                        WorkflowContext.start("wf-path"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("deploy");
        assertThat(result.failureReason()).contains("ArtifactPathAllowlist");
        assertThat(executed.get()).isFalse();

        assertThat(result.log().forStage("deploy"))
                .filteredOn(e -> e.type() == EventType.POLICY_VIOLATED)
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.detail()).contains("ArtifactPathAllowlist");
                    assertThat(e.detail()).contains("/tmp/evil/backdoor.sh");
                });
        assertThat(result.log().forStage("deploy"))
                .noneMatch(e -> e.type() == EventType.STAGE_ENTERED);
    }

    /**
     * Artifact content containing a dangerous pattern blocks the stage and is audited.
     * Also verifies rollback of the seeder stage (a completed prior stage).
     */
    @Test
    void dangerousArtifactContent_blocksStage_rollsBackPriorStages() {
        PolicyEngine policy = new PolicyEngine(List.of(new ArtifactContentLintRule()));

        var seederCompensated = new AtomicBoolean(false);
        Stage seeder = new Stage() {
            @Override public String id() { return "build"; }
            @Override public List<String> dependsOn() { return List.of(); }
            @Override public StageResult execute(WorkflowContext ctx) {
                // Produces artifact content with an eval() call — dangerous
                return new StageResult.Success(java.util.Map.of(
                        ArtifactContentLintRule.CONTEXT_KEY,
                        "function run() { eval(userInput); }"));
            }
            @Override public void compensate(WorkflowContext ctx) {
                seederCompensated.set(true);
            }
        };
        var executed = new AtomicBoolean(false);
        Stage target = alwaysSucceeds("publish", List.of("build"), executed);

        WorkflowResult result = engineWith(policy)
                .run(new DependencyGraph(List.of(seeder, target)),
                        WorkflowContext.start("wf-content"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("publish");
        assertThat(executed.get()).isFalse();

        // Audit: POLICY_VIOLATED references the lint rule and the matching pattern
        assertThat(result.log().forStage("publish"))
                .filteredOn(e -> e.type() == EventType.POLICY_VIOLATED)
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.detail()).contains("ArtifactContentLint");
                    assertThat(e.detail()).contains("eval");
                });

        // STAGE_ENTERED absent for the blocked stage
        assertThat(result.log().forStage("publish"))
                .noneMatch(e -> e.type() == EventType.STAGE_ENTERED);

        // Rollback: the build stage (completed before policy blocked publish) is compensated
        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.ROLLBACK_STARTED);
        assertThat(seederCompensated.get()).isTrue();
    }

    // ── WIRED pipeline: a real LLM artifact stage emits dangerous content ──────

    /**
     * End-to-end proof the lint rule fires on REAL artifacts (not just hand-seeded context): a real
     * {@link LlmArtifactStage} whose model returns dangerous content is blocked POST-execution by
     * {@code ArtifactContentLint} on its OWN namespaced artifact — the producing stage self-polices
     * before its outputs merge, so the dangerous artifact never reaches the downstream stage or the
     * final context. (Previously this was caught a stage later, by the successor's pre-check; the
     * producer-side block is strictly stronger and is what makes parallel waves airtight.)
     */
    @Test
    void wiredLlmStage_dangerousArtifactContent_blocksProducerPostExecution_audited() {
        PolicyEngine policy = new PolicyEngine(List.of(
                new NoSecretInContextRule(),
                new ArtifactPathAllowlistRule(Set.of("docs/scenarios")),
                new ArtifactContentLintRule()));

        LlmClient danger = request -> new LlmResponse("function run() { eval(userInput); }");
        // emit's own validator passes, so it executes and publishes its artifact — then the
        // post-execution content lint on its OWN namespaced key blocks it.
        Stage emit = new LlmArtifactStage(
                "emit", List.of(), danger, "sys", "usr", "emit.out", a -> Optional.empty());
        var downstreamRan = new AtomicBoolean(false);
        Stage downstream = alwaysSucceeds("downstream", List.of("emit"), downstreamRan);

        WorkflowResult result = engineWith(policy).run(
                new DependencyGraph(List.of(emit, downstream)),
                WorkflowContext.start("wf-wired-lint"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("emit");
        assertThat(result.failureReason()).contains("ArtifactContentLint");
        assertThat(downstreamRan.get()).isFalse();

        // The producer is audited: it entered/executed, then its own artifact tripped the lint.
        assertThat(result.log().forStage("emit"))
                .anyMatch(e -> e.type() == EventType.STAGE_ENTERED);
        assertThat(result.log().forStage("emit"))
                .filteredOn(e -> e.type() == EventType.POLICY_VIOLATED)
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.detail()).contains("ArtifactContentLint");
                    assertThat(e.detail()).contains("eval");
                });
        // downstream never started — the dangerous artifact was blocked before merge.
        assertThat(result.log().forStage("downstream"))
                .noneMatch(e -> e.type() == EventType.STAGE_ENTERED);
        // The dangerous artifact never merged into the final context (blocked before merge).
        assertThat(result.finalContext()
                        .get(ArtifactScopedRule.keyFor(ArtifactContentLintRule.CONTEXT_KEY, "emit")))
                .isEmpty();
    }
}
