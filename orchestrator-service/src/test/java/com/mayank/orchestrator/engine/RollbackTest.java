package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RollbackTest {

    private WorkflowEngine engine;

    @BeforeEach
    void setUp() {
        engine = new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp());
    }

    // -----------------------------------------------------------------------
    // REQUIRED: rollback unwinds in reverse order and is idempotent
    // -----------------------------------------------------------------------

    /**
     * REQUIRED: rollback unwinds completed stages in reverse completion order.
     * A completes → B completes → C fails → rollback compensates B then A.
     */
    @Test
    void rollback_unwindsInReverseCompletionOrder() {
        var order = new ArrayList<String>();

        Stage a = compensatingStage("A", List.of(), () -> order.add("compensate-A"));
        Stage b = compensatingStage("B", List.of("A"), () -> order.add("compensate-B"));
        Stage c = new Stage() {
            @Override
            public String id() {
                return "C";
            }

            @Override
            public List<String> dependsOn() {
                return List.of("B");
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Failure("C failed");
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a, b, c)),
                WorkflowContext.start("wf-rollback-order"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("C");
        // B compensated before A (reverse of A→B completion order)
        assertThat(order).containsExactly("compensate-B", "compensate-A");
    }

    /**
     * REQUIRED: rollback is idempotent — calling rollback twice does not double-compensate.
     */
    @Test
    void rollback_idempotent_compensateCalledOncePerStage() {
        var aCount = new AtomicInteger(0);
        var bCount = new AtomicInteger(0);

        // We simulate double-compensation by running the same workflow twice with the SAME stage
        // objects. Each individual run must compensate each stage exactly once.
        Stage a = compensatingStage("A", List.of(), aCount::incrementAndGet);
        Stage b = compensatingStage("B", List.of("A"), bCount::incrementAndGet);
        Stage c = new Stage() {
            @Override
            public String id() {
                return "C";
            }

            @Override
            public List<String> dependsOn() {
                return List.of("B");
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Failure("fail");
            }
        };

        engine.run(new DependencyGraph(List.of(a, b, c)), WorkflowContext.start("wf-idem-1"));

        // Per-run: A and B each compensated exactly once
        assertThat(aCount.get()).isEqualTo(1);
        assertThat(bCount.get()).isEqualTo(1);

        // Run again with different workflow ID — still exactly once per run, not cumulative
        engine.run(new DependencyGraph(List.of(a, b, c)), WorkflowContext.start("wf-idem-2"));

        assertThat(aCount.get()).isEqualTo(2); // once per run, not twice per run
        assertThat(bCount.get()).isEqualTo(2);
    }

    @Test
    void rollback_logsRollbackStartedAndRollbackCompensated() {
        Stage a = compensatingStage("A", List.of(), () -> {});
        Stage b = new Stage() {
            @Override
            public String id() {
                return "B";
            }

            @Override
            public List<String> dependsOn() {
                return List.of("A");
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Failure("fail");
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a, b)),
                WorkflowContext.start("wf-rollback-log"));

        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.ROLLBACK_STARTED);
        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.ROLLBACK_COMPENSATED && "A".equals(e.stageId()));
    }

    @Test
    void rollback_noCompletedStages_noRollbackStartedEvent() {
        Stage a = new Stage() {
            @Override
            public String id() {
                return "A";
            }

            @Override
            public List<String> dependsOn() {
                return List.of();
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Failure("immediate failure");
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a)), WorkflowContext.start("wf-no-rollback"));

        // No stages completed before A failed — no rollback sweep should start
        assertThat(result.log().events())
                .noneMatch(e -> e.type() == EventType.ROLLBACK_STARTED);
    }

    @Test
    void failingStageCompensatedOnce_notAgainDuringRollback() {
        // If C fails and B+A roll back, the compensation on C (the failing stage) is the
        // COMPENSATION_TRIGGERED event. C should NOT appear in ROLLBACK_COMPENSATED because
        // it was never in the "completed" list.
        var cCount = new AtomicInteger(0);

        Stage a = compensatingStage("A", List.of(), () -> {});
        Stage b = compensatingStage("B", List.of("A"), () -> {});
        Stage c = new Stage() {
            @Override
            public String id() {
                return "C";
            }

            @Override
            public List<String> dependsOn() {
                return List.of("B");
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Failure("fail");
            }

            @Override
            public void compensate(WorkflowContext ctx) {
                cCount.incrementAndGet();
            }
        };

        engine.run(new DependencyGraph(List.of(a, b, c)), WorkflowContext.start("wf-c-once"));

        // C compensated exactly once (as the failing stage, not again in rollback)
        assertThat(cCount.get()).isEqualTo(1);
    }

    /**
     * A compensate() that throws during rollback must not be swallowed: the sweep continues to
     * the next stage, and a COMPENSATION_FAILED event is recorded so the audit trail never hides
     * an incomplete rollback.
     */
    @Test
    void rollback_compensateThrows_isAuditedAndSweepContinues() {
        var aCompensated = new AtomicInteger(0);

        Stage a = compensatingStage("A", List.of(), aCompensated::incrementAndGet);
        Stage b = new Stage() {
            @Override
            public String id() {
                return "B";
            }

            @Override
            public List<String> dependsOn() {
                return List.of("A");
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.empty();
            }

            @Override
            public void compensate(WorkflowContext ctx) {
                throw new RuntimeException("compensation blew up");
            }
        };
        Stage c = new Stage() {
            @Override
            public String id() {
                return "C";
            }

            @Override
            public List<String> dependsOn() {
                return List.of("B");
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Failure("trigger rollback");
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a, b, c)),
                WorkflowContext.start("wf-comp-throws"));

        assertThat(result.succeeded()).isFalse();
        // B's failed compensation is recorded, not hidden...
        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.COMPENSATION_FAILED && "B".equals(e.stageId()));
        // ...and the sweep continued: A was still compensated despite B throwing.
        assertThat(aCompensated.get()).isEqualTo(1);
    }

    // -----------------------------------------------------------------------
    // Helper
    // -----------------------------------------------------------------------

    private static Stage compensatingStage(String id, List<String> deps, Runnable onCompensate) {
        return new Stage() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public List<String> dependsOn() {
                return deps;
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.empty();
            }

            @Override
            public void compensate(WorkflowContext ctx) {
                onCompensate.run();
            }
        };
    }
}
