package com.mayank.orchestrator.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.mayank.orchestrator.engine.domain.WorkflowContext;
import com.mayank.orchestrator.engine.execution.WorkflowEngine;
import com.mayank.orchestrator.engine.execution.WorkflowResult;
import com.mayank.orchestrator.engine.llm.LlmClient;
import com.mayank.orchestrator.engine.llm.LlmResponse;
import com.mayank.orchestrator.engine.store.InMemoryStateStore;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test of the wired SDLC DAG built by {@link SdlcWorkflow}. Uses a thread-safe fake
 * LLM (the testing and documentation stages run concurrently) and the default auto-approving
 * engine, so the whole assembled workflow executes without network or stdin.
 */
class SdlcWorkflowTest {

    private static final String VALID_TEST_REPORT =
            "1. POST /shorten validates input.\n2. GET /{code} redirects.\n"
            + "3. Bad input returns 400.\nVerdict: PASS";

    private static final String VALID_DOCS =
            "## API\nPOST /shorten creates a short URL.\nGET /{code} redirects.";

    /** Deterministic by prompt content — safe under concurrent calls (no shared mutable state). */
    private static final LlmClient FAKE = request -> {
        String prompt = request.userPrompt();
        if (prompt.startsWith("Validate")) {
            return new LlmResponse(VALID_TEST_REPORT);
        }
        if (prompt.startsWith("Document")) {
            return new LlmResponse(VALID_DOCS);
        }
        throw new IllegalArgumentException("unexpected prompt: " + prompt);
    };

    @Test
    void wiredSdlcGraph_runsAllStages_andProducesValidatedArtifacts() {
        var engine = new WorkflowEngine(new InMemoryStateStore()); // auto-approves release-readiness

        WorkflowResult result =
                engine.run(new SdlcWorkflow(FAKE).graph(), WorkflowContext.start("sdlc-wired"));

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalContext().get("requirements.summary")).isPresent();
        assertThat(result.finalContext().get("design.summary")).isPresent();
        assertThat(result.finalContext().get("implementation.summary")).isPresent();
        assertThat(result.finalContext().get("test.report")).contains(VALID_TEST_REPORT);
        assertThat(result.finalContext().get("documentation.artifact")).contains(VALID_DOCS);
        assertThat(result.finalContext().get("release")).contains("approved");
    }
}
