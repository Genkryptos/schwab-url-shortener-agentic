package com.mayank.orchestrator.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.governance.Sleeper;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import org.junit.jupiter.api.Test;

/**
 * Each scenario runs the governed DAG with a fake LLM (auto-approving engine), and the
 * scenario-specific acceptance criteria are enforced by the stages' validators.
 */
class ScenarioCatalogTest {

    private WorkflowResult run(String scenario, com.mayank.orchestrator.engine.llm.LlmClient llm) {
        // auto-approves release-readiness; noOp sleeper keeps retry backoff instant
        var engine = new WorkflowEngine(new InMemoryStateStore(), Sleeper.noOp());
        return engine.run(ScenarioCatalog.forName(scenario, llm),
                WorkflowContext.start(scenario + "-test"));
    }

    @Test
    void greenfield_runsAllStages_andProducesArtifactSet() {
        WorkflowResult result = run("greenfield", ScenarioFakes.compliant());

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().get("requirements.artifact")).isPresent();
        assertThat(result.finalContext().get("design.artifact")).isPresent();
        assertThat(result.finalContext().get("implementation.artifact")).isPresent();
        assertThat(result.finalContext().get("test.report")).isPresent();
        assertThat(result.finalContext().get("documentation.artifact")).isPresent();
        assertThat(result.finalContext().get("release")).contains("approved");
    }

    @Test
    void brownfield_succeedsWhenDesignReasonsAboutCodebase() {
        WorkflowResult result = run("brownfield", ScenarioFakes.compliant());

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().get("design.artifact")).isPresent();
    }

    @Test
    void brownfield_designWithoutCodebaseReasoning_isBlocked() {
        // Design stage returns an artifact lacking impacted-modules / data-flow / invalidation.
        WorkflowResult result =
                run("brownfield", ScenarioFakes.nonCompliantFor("impacted modules"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("design");
    }

    @Test
    void ambiguous_succeedsWhenRequirementsSurfaceAmbiguitiesAndAssumptions() {
        WorkflowResult result = run("ambiguous", ScenarioFakes.compliant());

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().get("requirements.artifact")).isPresent();
    }

    @Test
    void ambiguous_requirementsWithoutSurfacedAmbiguities_isBlockedBeforeDownstream() {
        WorkflowResult result =
                run("ambiguous", ScenarioFakes.nonCompliantFor("Surface the ambiguities"));

        assertThat(result.succeeded()).isFalse();
        assertThat(result.failedStageId()).isEqualTo("requirements");
        // Downstream must not have proceeded.
        assertThat(result.finalContext().get("design.artifact")).isEmpty();
    }
}
