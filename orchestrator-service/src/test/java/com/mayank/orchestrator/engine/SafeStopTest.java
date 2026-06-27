package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.governance.StopSignal;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SafeStopTest {

    private WorkflowEngine engine;
    private InMemoryStateStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryStateStore();
        engine = new WorkflowEngine(store, Sleeper.noOp());
    }

    // -----------------------------------------------------------------------
    // REQUIRED: safe-stop preserves context and is distinguishable from failure
    // -----------------------------------------------------------------------

    /**
     * REQUIRED: safe-stop halts cleanly at the next safe point and PRESERVES context.
     * A runs to completion (context updated). Stop is requested. B never starts.
     */
    @Test
    void safeStop_haltsBetweenStages_preservesContextFromCompletedStages() {
        var signal = new StopSignal();
        var bExecuted = new AtomicBoolean(false);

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
                // Request stop AFTER this stage executes — safe-stop is cooperative
                signal.requestStop();
                return StageResult.Success.of("a_done", true);
            }
        };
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
                bExecuted.set(true);
                return StageResult.Success.empty();
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a, b)),
                WorkflowContext.start("wf-safe-stop"),
                signal);

        // Context from A is preserved
        assertThat(result.finalContext().get("a_done")).contains(true);
        // B never ran
        assertThat(bExecuted).isFalse();
        // Outcome is SAFE_STOPPED, not FAILED
        assertThat(result.outcome()).isEqualTo(WorkflowResult.Outcome.SAFE_STOPPED);
        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isNull();
    }

    /**
     * REQUIRED: safe-stop is distinguishable from failure in the audit trail.
     * Log must contain SAFE_STOPPED, not STAGE_FAILED.
     */
    @Test
    void safeStop_distinguishableFromFailure_inDecisionLog() {
        var signal = new StopSignal();
        signal.requestStop(); // fire immediately before any stage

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
                return StageResult.Success.empty();
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a)),
                WorkflowContext.start("wf-safe-stop-log"),
                signal);

        assertThat(result.outcome()).isEqualTo(WorkflowResult.Outcome.SAFE_STOPPED);
        assertThat(result.log().events())
                .anyMatch(e -> e.type() == EventType.SAFE_STOPPED);
        assertThat(result.log().events())
                .noneMatch(e -> e.type() == EventType.STAGE_FAILED);
        // No compensation triggered — this is not a failure
        assertThat(result.log().events())
                .noneMatch(e -> e.type() == EventType.COMPENSATION_TRIGGERED);
        assertThat(result.log().events())
                .noneMatch(e -> e.type() == EventType.ROLLBACK_STARTED);
    }

    @Test
    void safeStop_currentStageAlwaysCompletes_stopIsCooperative() {
        // A requests stop inside execute(). The engine checks the signal BEFORE starting the
        // NEXT stage — so A runs to full completion, B is never started.
        var signal = new StopSignal();
        var bExecuted = new AtomicBoolean(false);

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
                signal.requestStop();
                return StageResult.Success.of("completed_by", "A");
            }
        };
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
                bExecuted.set(true);
                return StageResult.Success.empty();
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a, b)),
                WorkflowContext.start("wf-cooperative"),
                signal);

        // A completed fully (stop fires AFTER execute() returns, BEFORE B starts)
        assertThat(result.finalContext().get("completed_by")).contains("A");
        assertThat(result.log().forStage("A"))
                .anyMatch(e -> e.type() == EventType.STAGE_COMPLETED);
        // B was never started
        assertThat(bExecuted).isFalse();
        assertThat(result.outcome()).isEqualTo(WorkflowResult.Outcome.SAFE_STOPPED);
    }

    @Test
    void safeStop_statePersistedToStore_beforeHalt() {
        var signal = new StopSignal();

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
                signal.requestStop();
                return StageResult.Success.of("key", "value");
            }
        };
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
        };

        engine.run(new DependencyGraph(List.of(a, b)),
                WorkflowContext.start("wf-persist"),
                signal);

        var saved = store.load("wf-persist").orElseThrow();
        assertThat(saved.context().get("key")).contains("value");
        assertThat(saved.log().events())
                .anyMatch(e -> e.type() == EventType.SAFE_STOPPED);
    }

    @Test
    void noStopRequested_workflowRunsToCompletion() {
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
                return StageResult.Success.empty();
            }
        };

        WorkflowResult result = engine.run(
                new DependencyGraph(List.of(a)),
                WorkflowContext.start("wf-no-stop"),
                new StopSignal()); // signal exists but never signalled

        assertThat(result.outcome()).isEqualTo(WorkflowResult.Outcome.SUCCEEDED);
    }
}
