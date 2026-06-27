package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Realises the SDLC DAG:
 *
 * <pre>
 * requirements → design → implementation → testing         ┐
 *                                        → documentation   ┘ → release-readiness
 * </pre>
 *
 * Wave 3 ({@code testing} ∥ {@code documentation}) is the concurrent pair under test.
 */
class SdlcWorkflowTest {

    private WorkflowEngine engine;

    @BeforeEach
    void setUp() {
        engine = new WorkflowEngine(new InMemoryStateStore());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static Stage constant(String id, List<String> deps, StageResult result) {
        return constant(id, deps, result, () -> {});
    }

    private static Stage constant(
            String id, List<String> deps, StageResult result, Runnable onCompensate) {
        return new Stage() {
            @Override public String id() { return id; }
            @Override public List<String> dependsOn() { return deps; }
            @Override public StageResult execute(WorkflowContext ctx) { return result; }
            @Override public void compensate(WorkflowContext ctx) { onCompensate.run(); }
        };
    }

    // ── REQUIRED tests ───────────────────────────────────────────────────────

    /**
     * REQUIRED: happy path — all five stages succeed, release-readiness (the JOIN) receives
     * context written by both the testing and documentation branches.
     */
    @Test
    void sdlc_happyPath_releaseReadinessSeesOutputsFromBothBranches() {
        Stage requirements = constant("requirements", List.of(),
                StageResult.Success.of("req", "done"));
        Stage design = constant("design", List.of("requirements"),
                StageResult.Success.of("design", "done"));
        Stage implementation = constant("implementation", List.of("design"),
                StageResult.Success.of("impl", "done"));
        Stage testing = constant("testing", List.of("implementation"),
                StageResult.Success.of("tests", "green"));
        Stage documentation = constant("documentation", List.of("implementation"),
                StageResult.Success.of("docs", "complete"));
        Stage releaseReadiness = new Stage() {
            @Override public String id() { return "release-readiness"; }
            @Override public List<String> dependsOn() { return List.of("testing", "documentation"); }
            @Override public StageResult execute(WorkflowContext ctx) {
                // JOIN: both branches' outputs must be visible
                assertThat(ctx.get("tests")).contains("green");
                assertThat(ctx.get("docs")).contains("complete");
                return StageResult.Success.of("release", "approved");
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(
                        requirements, design, implementation,
                        testing, documentation, releaseReadiness)),
                WorkflowContext.start("sdlc-happy"));

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().get("release")).contains("approved");
        assertThat(result.finalContext().get("tests")).contains("green");
        assertThat(result.finalContext().get("docs")).contains("complete");
    }

    /**
     * REQUIRED: CyclicBarrier concurrency proof — testing and documentation are proven to run
     * on separate threads, not sequentially.
     *
     * <p>Both stages call {@code barrier.await(5 s)}. A barrier of parties=2 requires exactly two
     * threads to be waiting simultaneously before either can proceed. If the engine runs them
     * sequentially the first stage blocks for 5 seconds, times out, returns
     * {@code StageResult.Failure}, and the assertion below fails. If the engine runs them on
     * separate threads both arrive at the barrier within microseconds and both succeed — no timing
     * dependency, purely structural.
     */
    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void sdlc_testingAndDocumentation_provenConcurrentViaCyclicBarrier() {
        CyclicBarrier barrier = new CyclicBarrier(2);

        Stage requirements = constant("requirements", List.of(), StageResult.Success.empty());
        Stage design = constant("design", List.of("requirements"), StageResult.Success.empty());
        Stage implementation = constant("implementation", List.of("design"), StageResult.Success.empty());

        Stage testing = new Stage() {
            @Override public String id() { return "testing"; }
            @Override public List<String> dependsOn() { return List.of("implementation"); }
            @Override public StageResult execute(WorkflowContext ctx) {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    return StageResult.Success.of("tests", "green");
                } catch (TimeoutException | InterruptedException | BrokenBarrierException e) {
                    return new StageResult.Failure(
                            "Not concurrent — barrier timed out: " + e.getClass().getSimpleName());
                }
            }
        };

        Stage documentation = new Stage() {
            @Override public String id() { return "documentation"; }
            @Override public List<String> dependsOn() { return List.of("implementation"); }
            @Override public StageResult execute(WorkflowContext ctx) {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    return StageResult.Success.of("docs", "complete");
                } catch (TimeoutException | InterruptedException | BrokenBarrierException e) {
                    return new StageResult.Failure(
                            "Not concurrent — barrier timed out: " + e.getClass().getSimpleName());
                }
            }
        };

        Stage releaseReadiness = constant("release-readiness",
                List.of("testing", "documentation"), StageResult.Success.empty());

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(
                        requirements, design, implementation,
                        testing, documentation, releaseReadiness)),
                WorkflowContext.start("sdlc-concurrent"));

        assertThat(result.succeeded())
                .as("CyclicBarrier proof: both branches must arrive at the barrier simultaneously. "
                        + "Failure means the engine ran them sequentially. Reason: %s",
                        result.failureReason())
                .isTrue();
    }

    /**
     * REQUIRED: failing branch propagates to rollback without deadlock.
     *
     * <p>{@code documentation} fails while {@code testing} succeeds. The engine must:
     * 1. Wait for both branches to complete (allOf — no early exit).
     * 2. Trigger compensation for the failed branch.
     * 3. Roll back all previously completed stages in reverse order.
     * 4. Return a failed {@link WorkflowResult} — never deadlock.
     */
    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void sdlc_failingBranch_rollsBackPriorStagesWithoutDeadlock() {
        AtomicInteger reqCompensated = new AtomicInteger(0);
        AtomicInteger designCompensated = new AtomicInteger(0);
        AtomicInteger implCompensated = new AtomicInteger(0);

        Stage requirements = constant("requirements", List.of(),
                StageResult.Success.of("req", "done"), reqCompensated::incrementAndGet);
        Stage design = constant("design", List.of("requirements"),
                StageResult.Success.of("design", "done"), designCompensated::incrementAndGet);
        Stage implementation = constant("implementation", List.of("design"),
                StageResult.Success.of("impl", "done"), implCompensated::incrementAndGet);
        Stage testing = constant("testing", List.of("implementation"),
                StageResult.Success.of("tests", "green"));
        Stage documentation = new Stage() {
            @Override public String id() { return "documentation"; }
            @Override public List<String> dependsOn() { return List.of("implementation"); }
            @Override public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Failure("docs pipeline broken");
            }
        };
        Stage releaseReadiness = constant("release-readiness",
                List.of("testing", "documentation"), StageResult.Success.empty());

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(
                        requirements, design, implementation,
                        testing, documentation, releaseReadiness)),
                WorkflowContext.start("sdlc-fail"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("documentation");

        // Rollback must have swept all prior completed stages
        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.ROLLBACK_STARTED);
        assertThat(implCompensated.get()).isEqualTo(1);
        assertThat(designCompensated.get()).isEqualTo(1);
        assertThat(reqCompensated.get()).isEqualTo(1);

        // release-readiness must never have executed
        assertThat(result.log().forStage("release-readiness")).isEmpty();
    }

    /**
     * A branch that throws an unexpected exception (here, from its entry gate) must be contained
     * and converted into a branch failure that propagates to rollback — never escape the join as a
     * CompletionException and crash the engine.
     */
    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void sdlc_branchThrowsInScaffolding_propagatesToRollback_noCrash() {
        AtomicInteger implCompensated = new AtomicInteger(0);

        Stage requirements = constant("requirements", List.of(), StageResult.Success.empty());
        Stage design = constant("design", List.of("requirements"), StageResult.Success.empty());
        Stage implementation = constant("implementation", List.of("design"),
                StageResult.Success.empty(), implCompensated::incrementAndGet);
        Stage testing = constant("testing", List.of("implementation"),
                StageResult.Success.of("tests", "green"));
        Stage documentation = new Stage() {
            @Override public String id() { return "documentation"; }
            @Override public List<String> dependsOn() { return List.of("implementation"); }
            @Override public com.mayank.orchestrator.engine.domain.EntryGate entryGate() {
                return ctx -> { throw new RuntimeException("gate exploded"); };
            }
            @Override public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.empty();
            }
        };
        Stage releaseReadiness = constant("release-readiness",
                List.of("testing", "documentation"), StageResult.Success.empty());

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(
                        requirements, design, implementation,
                        testing, documentation, releaseReadiness)),
                WorkflowContext.start("sdlc-branch-throw"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("documentation");
        assertThat(result.failureReason()).contains("branch error");
        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.ROLLBACK_STARTED);
        assertThat(implCompensated.get()).isEqualTo(1);
        assertThat(result.log().forStage("release-readiness")).isEmpty();
    }
}
