package com.mayank.orchestrator.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.StalenessDetector;
import org.junit.jupiter.api.Test;

class StalenessDetectorTest {

    /**
     * A changed value is attributed to the stage that originally produced the key (via prior
     * lineage), NOT to whatever label applied the edit — proving detection is lineage-derived.
     */
    @Test
    void changedValue_attributedToOriginalProducer_notEditorLabel() {
        WorkflowContext prior = WorkflowContext.start("wf")
                .put("A", "A.out", "v1")
                .put("B", "B.out", "b");

        // Edit A's output with a neutral, non-"A" label.
        WorkflowContext current = prior.put("external-edit", "A.out", "v2");

        assertThat(StalenessDetector.changedStages(prior, current)).containsExactly("A");
    }

    @Test
    void multipleChangedKeys_returnAllProducers() {
        WorkflowContext prior = WorkflowContext.start("wf")
                .put("A", "A.out", "a")
                .put("B", "B.out", "b")
                .put("C", "C.out", "c");

        WorkflowContext current = prior
                .put("edit", "A.out", "a2")
                .put("edit", "C.out", "c2");

        assertThat(StalenessDetector.changedStages(prior, current))
                .containsExactlyInAnyOrder("A", "C");
    }

    @Test
    void noChange_returnsEmpty() {
        WorkflowContext ctx = WorkflowContext.start("wf").put("A", "A.out", "a");
        assertThat(StalenessDetector.changedStages(ctx, ctx)).isEmpty();
    }

    @Test
    void newKeyWithoutPriorProducer_isIgnored() {
        WorkflowContext prior = WorkflowContext.start("wf").put("A", "A.out", "a");
        WorkflowContext current = prior.put("X", "brand.new", "z");
        assertThat(StalenessDetector.changedStages(prior, current)).isEmpty();
    }
}
