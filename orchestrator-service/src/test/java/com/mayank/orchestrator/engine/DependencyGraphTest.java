package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mayank.orchestrator.engine.domain.Stage;
import com.mayank.orchestrator.engine.domain.StageResult;
import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.graph.CyclicDependencyException;
import com.mayank.orchestrator.engine.graph.DependencyGraph;
import com.mayank.orchestrator.engine.graph.UnknownStageException;
import java.util.List;
import org.junit.jupiter.api.Test;

class DependencyGraphTest {

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static Stage stub(String id, String... deps) {
        return new Stage() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public List<String> dependsOn() {
                return List.of(deps);
            }

            @Override
            public StageResult execute(WorkflowContext ctx) {
                return StageResult.Success.empty();
            }
        };
    }

    // -----------------------------------------------------------------------
    // Topological ordering
    // -----------------------------------------------------------------------

    /** REQUIRED: 3-stage graph executes in dependency order (A→B→C). */
    @Test
    void topologicalOrder_linearChain_respectsDependencyOrder() {
        Stage a = stub("A");
        Stage b = stub("B", "A");
        Stage c = stub("C", "B");

        // Deliberately pass stages out of alphabetical order to prove it's not sort-based
        var graph = new DependencyGraph(List.of(c, a, b));

        assertThat(graph.topologicalOrder()).containsExactly("A", "B", "C");
    }

    @Test
    void topologicalOrder_diamondDependency_firstAndLastRespected() {
        // A → B, A → C, B+C → D
        Stage a = stub("A");
        Stage b = stub("B", "A");
        Stage c = stub("C", "A");
        Stage d = stub("D", "B", "C");

        var graph = new DependencyGraph(List.of(d, b, c, a));
        List<String> order = graph.topologicalOrder();

        assertThat(order.indexOf("A")).isLessThan(order.indexOf("B"));
        assertThat(order.indexOf("A")).isLessThan(order.indexOf("C"));
        assertThat(order.indexOf("B")).isLessThan(order.indexOf("D"));
        assertThat(order.indexOf("C")).isLessThan(order.indexOf("D"));
    }

    @Test
    void topologicalOrder_noEdges_allStagesPresent() {
        var graph = new DependencyGraph(List.of(stub("X"), stub("Y"), stub("Z")));
        assertThat(graph.topologicalOrder()).containsExactlyInAnyOrder("X", "Y", "Z");
    }

    // -----------------------------------------------------------------------
    // Cycle detection — REQUIRED
    // -----------------------------------------------------------------------

    /** REQUIRED: cyclic graph is rejected at construction with a typed exception. */
    @Test
    void construction_cyclicGraph_throwsCyclicDependencyException() {
        Stage a = stub("A", "C");
        Stage b = stub("B", "A");
        Stage c = stub("C", "B");

        assertThatThrownBy(() -> new DependencyGraph(List.of(a, b, c)))
                .isInstanceOf(CyclicDependencyException.class)
                .hasMessageContaining("Cycle detected")
                .satisfies(ex -> {
                    java.util.Set<String> participants =
                            ((CyclicDependencyException) ex).cycleParticipants();
                    assertThat(participants).containsExactlyInAnyOrder("A", "B", "C");
                });
    }

    @Test
    void construction_selfLoop_throwsCyclicDependencyException() {
        assertThatThrownBy(() -> new DependencyGraph(List.of(stub("A", "A"))))
                .isInstanceOf(CyclicDependencyException.class);
    }

    // -----------------------------------------------------------------------
    // Input validation
    // -----------------------------------------------------------------------

    @Test
    void construction_unknownDependency_throwsUnknownStageException() {
        assertThatThrownBy(() -> new DependencyGraph(List.of(stub("B", "GHOST"))))
                .isInstanceOf(UnknownStageException.class)
                .hasMessageContaining("GHOST");
    }

    @Test
    void construction_duplicateStageId_throwsIllegalArgumentException() {
        assertThatThrownBy(() -> new DependencyGraph(List.of(stub("A"), stub("A"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate stage id: 'A'");
    }

    // -----------------------------------------------------------------------
    // Transitive dependents (drives re-planning staleness)
    // -----------------------------------------------------------------------

    @Test
    void transitiveDependents_returnsAllDownstream_excludingTheSeed() {
        // A → B → C, A → D, E → F
        var graph = new DependencyGraph(List.of(
                stub("A"), stub("B", "A"), stub("C", "B"), stub("D", "A"),
                stub("E"), stub("F", "E")));

        assertThat(graph.transitiveDependents(java.util.Set.of("A")))
                .containsExactlyInAnyOrder("B", "C", "D");
        assertThat(graph.transitiveDependents(java.util.Set.of("C"))).isEmpty(); // leaf
        assertThat(graph.transitiveDependents(java.util.Set.of("E")))
                .containsExactly("F");
    }

    @Test
    void transitiveDependents_unknownStage_throwsUnknownStageException() {
        var graph = new DependencyGraph(List.of(stub("A")));
        assertThatThrownBy(() -> graph.transitiveDependents(java.util.Set.of("GHOST")))
                .isInstanceOf(UnknownStageException.class)
                .hasMessageContaining("GHOST");
    }
}
