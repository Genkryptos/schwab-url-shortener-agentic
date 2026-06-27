package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.DecisionEvent;
import com.mayank.orchestrator.engine.domain.DecisionEvent.EventType;
import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Dynamic re-planning (P2.8). Graph:
 *
 * <pre>
 *   A → B → C
 *   A → D
 *   E → F           (E, F independent of A)
 * </pre>
 *
 * Changing A's artifact must re-run exactly its transitive dependents {B, C, D} and leave A, E, F
 * untouched.
 */
class ReplanTest {

    private WorkflowEngine engine;

    private final AtomicInteger aRuns = new AtomicInteger();
    private final AtomicInteger bRuns = new AtomicInteger();
    private final AtomicInteger cRuns = new AtomicInteger();
    private final AtomicInteger dRuns = new AtomicInteger();
    private final AtomicInteger eRuns = new AtomicInteger();
    private final AtomicInteger fRuns = new AtomicInteger();

    private DependencyGraph graph;

    @BeforeEach
    void setUp() {
        engine = new WorkflowEngine(new InMemoryStateStore());
        Stage a = recording("A", List.of(), aRuns);
        Stage b = recording("B", List.of("A"), bRuns);
        Stage c = recording("C", List.of("B"), cRuns);
        Stage d = recording("D", List.of("A"), dRuns);
        Stage e = recording("E", List.of(), eRuns);
        Stage f = recording("F", List.of("E"), fRuns);
        graph = new DependencyGraph(List.of(a, b, c, d, e, f));
    }

    @Test
    void replan_onUpstreamChange_reRunsOnlyTransitiveDependents() {
        WorkflowResult initial = engine.run(graph, WorkflowContext.start("wf-replan"));
        assertThat(initial.succeeded()).isTrue();
        resetCounters();

        // Simulate A's artifact changing, then re-plan from the prior context + log.
        WorkflowContext changedCtx = initial.finalContext().put("A", "A.out", "v2");
        WorkflowResult replanned =
                engine.replan(graph, changedCtx, initial.log(), Set.of("A"));

        assertThat(replanned.succeeded()).isTrue();

        // Exactly the transitive dependents of A re-ran...
        assertThat(bRuns.get()).isEqualTo(1);
        assertThat(cRuns.get()).isEqualTo(1);
        assertThat(dRuns.get()).isEqualTo(1);
        // ...and nothing else.
        assertThat(aRuns.get()).isZero();
        assertThat(eRuns.get()).isZero();
        assertThat(fRuns.get()).isZero();
    }

    @Test
    void replan_isAuditedDistinctly_withStaleMarkingForAffectedStagesOnly() {
        WorkflowResult initial = engine.run(graph, WorkflowContext.start("wf-replan-audit"));
        WorkflowResult replanned = engine.replan(
                graph, initial.finalContext(), initial.log(), Set.of("A"));

        List<DecisionEvent> events = replanned.log().events();

        // Distinct re-plan event, recorded once, naming the changed and stale sets.
        assertThat(events).filteredOn(e -> e.type() == EventType.REPLAN_TRIGGERED)
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.detail()).contains("changed=[A]");
                    assertThat(e.detail()).contains("B").contains("C").contains("D");
                });

        // STAGE_STALE only for the affected downstream subset.
        assertThat(staleStages(events)).containsExactlyInAnyOrder("B", "C", "D");

        // The re-run stages re-entered and re-completed after the re-plan marker.
        int replanIdx = indexOfFirst(events, EventType.REPLAN_TRIGGERED);
        assertThat(events.subList(replanIdx, events.size()))
                .filteredOn(e -> e.type() == EventType.STAGE_COMPLETED)
                .extracting(DecisionEvent::stageId)
                .containsExactlyInAnyOrder("B", "C", "D");
    }

    @Test
    void replan_autoDetectsChangedStage_fromContextDiff_withoutNamingIt() {
        WorkflowResult initial = engine.run(graph, WorkflowContext.start("wf-replan-auto"));
        resetCounters();

        // Edit A's output with a neutral label — the engine must figure out "A" changed itself.
        WorkflowContext changedCtx = initial.finalContext().put("external-edit", "A.out", "v2");
        WorkflowResult replanned = engine.replan(graph, initial.finalContext(), changedCtx, initial.log());

        assertThat(replanned.succeeded()).isTrue();
        // Detector attributed the change to A → its dependents re-ran, nothing else.
        assertThat(bRuns.get()).isEqualTo(1);
        assertThat(cRuns.get()).isEqualTo(1);
        assertThat(dRuns.get()).isEqualTo(1);
        assertThat(aRuns.get()).isZero();
        assertThat(eRuns.get()).isZero();
        assertThat(fRuns.get()).isZero();

        assertThat(replanned.log().events())
                .filteredOn(e -> e.type() == EventType.REPLAN_TRIGGERED)
                .singleElement()
                .satisfies(e -> assertThat(e.detail()).contains("changed=[A]"));
    }

    @Test
    void replan_autoDetect_noChange_reRunsNothing() {
        WorkflowResult initial = engine.run(graph, WorkflowContext.start("wf-replan-nochange"));
        resetCounters();

        // Same context, nothing edited → no stage detected as changed → nothing re-runs.
        WorkflowResult replanned = engine.replan(
                graph, initial.finalContext(), initial.finalContext(), initial.log());

        assertThat(replanned.succeeded()).isTrue();
        assertThat(aRuns.get() + bRuns.get() + cRuns.get()
                + dRuns.get() + eRuns.get() + fRuns.get()).isZero();
        assertThat(staleStages(replanned.log().events())).isEmpty();
    }

    @Test
    void replan_changedStageHasNoDependents_reRunsNothing() {
        WorkflowResult initial = engine.run(graph, WorkflowContext.start("wf-replan-leaf"));
        resetCounters();

        // C and F are leaves — nothing depends on them.
        WorkflowResult replanned = engine.replan(
                graph, initial.finalContext(), initial.log(), Set.of("C"));

        assertThat(replanned.succeeded()).isTrue();
        assertThat(aRuns.get() + bRuns.get() + cRuns.get()
                + dRuns.get() + eRuns.get() + fRuns.get()).isZero();
        assertThat(replanned.log().events())
                .anyMatch(e -> e.type() == EventType.REPLAN_TRIGGERED);
        assertThat(staleStages(replanned.log().events())).isEmpty();
    }

    @Test
    void replan_preservesUnaffectedOutputs_andCarriesChangedUpstream() {
        WorkflowResult initial = engine.run(graph, WorkflowContext.start("wf-replan-ctx"));
        WorkflowContext changedCtx = initial.finalContext().put("A", "A.out", "v2");

        WorkflowResult replanned =
                engine.replan(graph, changedCtx, initial.log(), Set.of("A"));

        // Unaffected stage output survived the re-plan untouched.
        assertThat(replanned.finalContext().get("E.out")).contains("E");
        // The changed upstream artifact is visible to the re-run downstream.
        assertThat(replanned.finalContext().get("A.out")).contains("v2");
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private Stage recording(String id, List<String> deps, AtomicInteger counter) {
        return new Stage() {
            @Override public String id() { return id; }
            @Override public List<String> dependsOn() { return deps; }
            @Override public StageResult execute(WorkflowContext ctx) {
                counter.incrementAndGet();
                return new StageResult.Success(Map.of(id + ".out", id));
            }
        };
    }

    private void resetCounters() {
        aRuns.set(0);
        bRuns.set(0);
        cRuns.set(0);
        dRuns.set(0);
        eRuns.set(0);
        fRuns.set(0);
    }

    private static List<String> staleStages(List<DecisionEvent> events) {
        return events.stream()
                .filter(e -> e.type() == EventType.STAGE_STALE)
                .map(DecisionEvent::stageId)
                .toList();
    }

    private static int indexOfFirst(List<DecisionEvent> events, EventType type) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).type() == type) {
                return i;
            }
        }
        return -1;
    }
}
