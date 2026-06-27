package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.EntryGate;
import com.mayank.orchestrator.engine.domain.ExitGate;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WorkflowEngineTest {

    private InMemoryStateStore store;
    private WorkflowEngine engine;

    @BeforeEach
    void setUp() {
        store = new InMemoryStateStore();
        engine = new WorkflowEngine(store);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static Stage recordingStage(String id, List<String> deps, List<String> executionLog) {
        return recordingStage(id, deps, executionLog, Map.of());
    }

    private static Stage recordingStage(
            String id, List<String> deps, List<String> executionLog, Map<String, Object> outputs) {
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
                executionLog.add(id);
                return new StageResult.Success(outputs);
            }
        };
    }

    // -----------------------------------------------------------------------
    // Happy path — REQUIRED
    // -----------------------------------------------------------------------

    /**
     * REQUIRED: 3-stage graph executes in dependency order; context outputs from earlier stages
     * are visible to later ones.
     */
    @Test
    void run_threeLinearStages_executesInOrderAndPropagatesContext() {
        var executionOrder = new ArrayList<String>();

        Stage a = recordingStage("A", List.of(), executionOrder, Map.of("a_result", "done"));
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
                // Verify A's output is visible in context
                assertThat(ctx.get("a_result")).contains("done");
                executionOrder.add("B");
                return StageResult.Success.of("b_result", "done");
            }
        };
        Stage c = recordingStage("C", List.of("B"), executionOrder);

        var graph = new DependencyGraph(List.of(a, b, c));
        WorkflowResult result = engine.run(graph, WorkflowContext.start("wf-order"));

        assertThat(result.succeeded()).isTrue();
        assertThat(executionOrder).containsExactly("A", "B", "C");
        assertThat(result.finalContext().get("a_result")).contains("done");
        assertThat(result.finalContext().get("b_result")).contains("done");
    }

    // -----------------------------------------------------------------------
    // Failure semantics
    // -----------------------------------------------------------------------

    @Test
    void run_failedStage_compensatesAndHalts() {
        var compensated = new AtomicBoolean(false);
        var cExecuted = new AtomicBoolean(false);

        Stage a = recordingStage("A", List.of(), new ArrayList<>());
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
                return new StageResult.Failure("intentional failure");
            }

            @Override
            public void compensate(WorkflowContext ctx) {
                compensated.set(true);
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
                cExecuted.set(true);
                return StageResult.Success.empty();
            }
        };

        WorkflowResult result =
                engine.run(new DependencyGraph(List.of(a, b, c)), WorkflowContext.start("wf-fail"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("B");
        assertThat(result.failureReason()).isEqualTo("intentional failure");
        assertThat(compensated).isTrue();
        assertThat(cExecuted).isFalse();
    }

    @Test
    void run_stageThrowsException_treatedAsFailureAndCompensates() {
        var compensated = new AtomicBoolean(false);
        Stage throwing = new Stage() {
            @Override
            public String id() {
                return "E";
            }

            @Override
            public List<String> dependsOn() {
                return List.of();
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                throw new RuntimeException("unexpected error");
            }

            @Override
            public void compensate(WorkflowContext ctx) {
                compensated.set(true);
            }
        };

        WorkflowResult result =
                engine.run(new DependencyGraph(List.of(throwing)), WorkflowContext.start("wf-ex"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("E");
        // The exception goes through the default fallback path, which wraps the original message.
        assertThat(result.failureReason()).contains("unexpected error");
        assertThat(compensated).isTrue();
    }

    @Test
    void run_exitGateRejects_compensatesAndHalts() {
        Stage strict = new Stage() {
            @Override
            public String id() {
                return "S";
            }

            @Override
            public List<String> dependsOn() {
                return List.of();
            }

            @Override
            public ExitGate exitGate() {
                return (ctx, result) -> false; // always reject
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.empty();
            }
        };

        WorkflowResult result =
                engine.run(new DependencyGraph(List.of(strict)), WorkflowContext.start("wf-exit"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failureReason()).isEqualTo("exit gate rejected");
    }

    // -----------------------------------------------------------------------
    // Entry gate
    // -----------------------------------------------------------------------

    @Test
    void run_entryGateBlocked_stageSkippedButWorkflowContinues() {
        var bExecuted = new AtomicBoolean(false);
        var cExecuted = new AtomicBoolean(false);

        Stage a = recordingStage("A", List.of(), new ArrayList<>());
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
            public EntryGate entryGate() {
                return ctx -> false; // never allow
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                bExecuted.set(true);
                return StageResult.Success.empty();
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
                cExecuted.set(true);
                return StageResult.Success.empty();
            }
        };

        WorkflowResult result =
                engine.run(new DependencyGraph(List.of(a, b, c)), WorkflowContext.start("wf-gate"));

        assertThat(result.succeeded()).isTrue();
        assertThat(bExecuted).isFalse();
        assertThat(cExecuted).isTrue();
        assertThat(result.log().forStage("B"))
                .anyMatch(e -> e.type() == EventType.STAGE_SKIPPED);
    }

    // -----------------------------------------------------------------------
    // Decision log
    // -----------------------------------------------------------------------

    @Test
    void run_successfulStage_logsEnteredAndCompleted() {
        Stage a = recordingStage("A", List.of(), new ArrayList<>());
        WorkflowResult result =
                engine.run(new DependencyGraph(List.of(a)), WorkflowContext.start("wf-log"));

        var aEvents = result.log().forStage("A");
        assertThat(aEvents)
                .extracting(e -> e.type())
                .containsExactly(EventType.STAGE_ENTERED, EventType.STAGE_COMPLETED);
    }

    @Test
    void run_compensationTriggered_logsCompensationEvent() {
        Stage failing = new Stage() {
            @Override
            public String id() {
                return "F";
            }

            @Override
            public List<String> dependsOn() {
                return List.of();
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return new StageResult.Failure("bad");
            }
        };

        WorkflowResult result =
                engine.run(new DependencyGraph(List.of(failing)), WorkflowContext.start("wf-comp"));

        assertThat(result.log().forStage("F"))
                .extracting(e -> e.type())
                .containsExactly(
                        EventType.STAGE_ENTERED,
                        EventType.STAGE_FAILED,
                        EventType.COMPENSATION_TRIGGERED);
    }
}
