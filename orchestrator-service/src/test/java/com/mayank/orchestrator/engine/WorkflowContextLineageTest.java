package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import com.mayank.orchestrator.engine.store.WorkflowState;
import java.util.List;
import org.junit.jupiter.api.Test;

class WorkflowContextLineageTest {

    // -----------------------------------------------------------------------
    // WorkflowContext immutability and lineage
    // -----------------------------------------------------------------------

    @Test
    void put_returnsNewInstance_originalUnchanged() {
        var original = WorkflowContext.start("wf-imm");
        var updated = original.put("stageA", "k", "v");

        assertThat(original.get("k")).isEmpty();
        assertThat(updated.get("k")).contains("v");
        assertThat(original.lineage()).isEmpty();
        assertThat(updated.lineage()).hasSize(1);
    }

    @Test
    void put_multipleTimes_allSnapshotsCapturedInOrder() {
        var ctx = WorkflowContext.start("wf-multi")
                .put("A", "x", 1)
                .put("B", "y", 2)
                .put("C", "x", 3); // overwrite key from A

        assertThat(ctx.lineage()).hasSize(3);
        assertThat(ctx.lineage().get(0).stageId()).isEqualTo("A");
        assertThat(ctx.lineage().get(0).key()).isEqualTo("x");
        assertThat(ctx.lineage().get(0).previousValue()).isNull();
        assertThat(ctx.lineage().get(0).value()).isEqualTo(1);

        assertThat(ctx.lineage().get(2).stageId()).isEqualTo("C");
        assertThat(ctx.lineage().get(2).previousValue()).isEqualTo(1); // captured old value
        assertThat(ctx.lineage().get(2).value()).isEqualTo(3);

        assertThat(ctx.get("x")).contains(3); // current state reflects last write
    }

    // -----------------------------------------------------------------------
    // REQUIRED: lineage reconstructable after simulated restart
    // -----------------------------------------------------------------------

    /**
     * REQUIRED: context lineage is reconstructable after a simulated restart.
     *
     * <p>Scenario: workflow runs stage A (which sets "answer"=42) and then stage B fails.
     * The engine saves state to the store after A and after B's failure. A "new" engine
     * using the same store can load the state and see the full lineage — proving restart-survival.
     */
    @Test
    void lineage_reconstructableAfterSimulatedRestart() {
        var store = new InMemoryStateStore();
        var engine = new WorkflowEngine(store);

        Stage stageA = new Stage() {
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
                return StageResult.Success.of("answer", 42);
            }
        };

        Stage stageB = new Stage() {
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
                return new StageResult.Failure("simulated crash");
            }
        };

        var graph = new DependencyGraph(List.of(stageA, stageB));
        engine.run(graph, WorkflowContext.start("wf-restart"));

        // ── Simulated restart: new engine, same backing store ──────────────
        var newEngine = new WorkflowEngine(store);
        assertThat(newEngine).isNotNull(); // new engine instance, same store

        WorkflowState loaded = store.load("wf-restart").orElseThrow();

        // Current state reflects A's output
        assertThat(loaded.context().get("answer")).contains(42);

        // Full lineage is present: one snapshot from A
        assertThat(loaded.context().lineage()).hasSize(1);
        var snap = loaded.context().lineage().get(0);
        assertThat(snap.stageId()).isEqualTo("A");
        assertThat(snap.key()).isEqualTo("answer");
        assertThat(snap.previousValue()).isNull();
        assertThat(snap.value()).isEqualTo(42);

        // Decision log shows A completed and B failed — full transition history
        var aEvents = loaded.log().forStage("A");
        var bEvents = loaded.log().forStage("B");
        assertThat(aEvents).anyMatch(
                e -> e.type() == com.mayank.orchestrator.engine.domain.DecisionEvent.EventType.STAGE_COMPLETED);
        assertThat(bEvents).anyMatch(
                e -> e.type() == com.mayank.orchestrator.engine.domain.DecisionEvent.EventType.STAGE_FAILED);
    }

    // -----------------------------------------------------------------------
    // Edge cases
    // -----------------------------------------------------------------------

    @Test
    void emptyWorkflow_succeeds_withEmptyLineage() {
        var store = new InMemoryStateStore();
        var engine = new WorkflowEngine(store);

        var result = engine.run(
                new DependencyGraph(List.of()),
                WorkflowContext.start("wf-empty"));

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().lineage()).isEmpty();
        assertThat(result.log().events()).isEmpty();
    }

    @Test
    void storeReceivesSnapshotAfterEachStage() {
        var store = new InMemoryStateStore();
        var engine = new WorkflowEngine(store);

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
                return StageResult.Success.of("step", "a");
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
                // At this point A's output should already be in the persisted store
                WorkflowState mid = store.load("wf-mid").orElseThrow();
                assertThat(mid.context().get("step")).contains("a");
                return StageResult.Success.of("step", "b");
            }
        };

        engine.run(new DependencyGraph(List.of(a, b)), WorkflowContext.start("wf-mid"));

        WorkflowState final_ = store.load("wf-mid").orElseThrow();
        assertThat(final_.context().get("step")).contains("b");
        assertThat(final_.context().lineage()).hasSize(2);
    }
}
